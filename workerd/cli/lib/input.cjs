'use strict';
// 按键解析（raw 模式）+ 单行/多行输入框（照 Claude Code：圆角框、> 提示符、/ 命令补全）
const { C, width, charWidth, pad, trunc } = require('./term.cjs');

/** 把一段 stdin 数据拆成按键：{ name, ch, paste } */
function parseKeys(data, state) {
  const keys = [];
  let s = state.carry + data;
  state.carry = '';
  while (s.length) {
    if (state.paste != null) {
      // 结束标记可能跨数据块到达（第一块以 ESC[20 结尾、第二块是 1~）。
      // 新块并入累积缓冲后在整个缓冲上找标记——只查新块的话跨块标记永远匹配
      // 不上，粘贴内容卡在 paste 里，后面的按键继续被吞。
      state.paste += s;
      s = '';
      const all = state.paste;
      const e = all.indexOf('\x1b[201~');
      if (e < 0) break; // 结束标记未到：继续攒，下次 data 带着全部内容重查
      // 粘贴里的控制字符（ESC、退格、NUL…）原样进输入框会让终端执行它们、把框画乱；
      // 只留换行和 Tab（代码缩进要原样发给模型，显示时再替换，见 render）
      keys.push({ name: 'paste', ch: all.slice(0, e).replace(/\r\n?/g, '\n').replace(/[\x00-\x08\x0b-\x1f\x7f]/g, '') });
      state.paste = null;
      s = all.slice(e + 6);
      continue;
    }
    if (s.startsWith('\x1b[200~')) { state.paste = ''; s = s.slice(6); continue; }
    const seq = [
      ['\x1b[A', 'up'], ['\x1b[B', 'down'], ['\x1b[C', 'right'], ['\x1b[D', 'left'],
      ['\x1bOA', 'up'], ['\x1bOB', 'down'], ['\x1bOC', 'right'], ['\x1bOD', 'left'],
      ['\x1b[H', 'home'], ['\x1b[F', 'end'], ['\x1bOH', 'home'], ['\x1bOF', 'end'],
      ['\x1b[1~', 'home'], ['\x1b[4~', 'end'], ['\x1b[3~', 'delete'], ['\x1b[5~', 'pageup'], ['\x1b[6~', 'pagedown'],
      ['\x1b[Z', 'shift-tab'], ['\x1b\r', 'alt-enter'], ['\x1b\x7f', 'alt-backspace'],
    ].find(([k]) => s.startsWith(k));
    if (seq) { keys.push({ name: seq[1] }); s = s.slice(seq[0].length); continue; }
    // SGR 鼠标上报（固定布局开了鼠标）：只认滚轮，其余点击/拖动丢掉
    const mouse = /^\x1b\[<(\d+);\d+;\d+([Mm])/.exec(s);
    if (mouse) {
      const b = +mouse[1];
      if (mouse[2] === 'M' && (b & 67) === 64) keys.push({ name: 'wheelup' });
      else if (mouse[2] === 'M' && (b & 67) === 65) keys.push({ name: 'wheeldown' });
      s = s.slice(mouse[0].length); continue;
    }
    if (s[0] === '\x1b') {
      // 不认识的序列整段丢掉：CSI（含 ? < > 等参数，如鼠标上报、终端应答）、SS3（F1-F4、小键盘）
      const m = /^\x1b\[[\x30-\x3f]*[\x20-\x2f]*[\x40-\x7e]/.exec(s) || /^\x1bO./.exec(s);
      if (m) { s = s.slice(m[0].length); continue; }
      // 单独一个 ESC 落在块尾：可能是 Esc 键，也可能是方向键等序列被 ssh/proot 拆成
      // 两块的前半——原来立刻当 Esc，回复中按 ↑ 碰上拆包就把整轮打断了，后半 `[A`
      // 还当文字进了输入框。先攒着，调用方等几十毫秒没有后续再以 flush 收成 Esc。
      if (s.length === 1) {
        if (!state.flush) { state.carry = s; break; }
        keys.push({ name: 'escape' }); s = ''; continue;
      }
      // 序列被拆成两段：只在确实还没收完时留到下一次，否则当作 Esc + 普通键，绝不能一直攒着（会吞掉所有按键）
      if (!state.flush && ((s[1] === '[' && /^\x1b\[[\x20-\x3f]*$/.test(s)) || (s[1] === 'O' && s.length === 2))) { state.carry = s; break; }
      // Alt+字母/数字（终端发 ESC+字符，macOS Option+←/→ 也是 ESC b / ESC f）：原来拆成
      // Esc + 字符，回复中按 Alt+B 想跳词，结果把回复打断了还插进一个 b
      if (/^[A-Za-z0-9]$/.test(s[1])) { keys.push({ name: 'alt-' + s[1] }); s = s.slice(2); continue; }
      keys.push({ name: 'escape' }); s = s.slice(1); continue;
    }
    const ch = String.fromCodePoint(s.codePointAt(0));
    s = s.slice(ch.length);
    const code = ch.codePointAt(0);
    if (ch === '\r' || ch === '\n') keys.push({ name: 'enter' });
    else if (ch === '\x7f' || ch === '\b') keys.push({ name: 'backspace' });
    else if (ch === '\t') keys.push({ name: 'tab' });
    else if (code < 32) keys.push({ name: 'ctrl-' + String.fromCharCode(code + 96) });
    else keys.push({ name: 'char', ch });
  }
  return keys;
}

const EDITS = new Set(['char', 'paste', 'alt-enter', 'ctrl-j', 'backspace', 'delete', 'ctrl-u', 'ctrl-k', 'ctrl-w', 'alt-backspace']);
class LineEditor {
  constructor() { this.buf = []; this.pos = 0; this.history = []; this.hi = -1; this.saved = null; }
  get text() { return this.buf.join(''); }
  set(t) { this.buf = [...t]; this.pos = this.buf.length; }
  clear() { this.buf = []; this.pos = 0; this.hi = -1; }
  insert(t) { const cs = [...t]; this.buf.splice(this.pos, 0, ...cs); this.pos += cs.length; }
  /** 处理编辑类按键；返回 true 表示已处理 */
  key(k) {
    if (EDITS.has(k.name)) this.hi = -1; // 改了内容就不再算「正在翻历史」
    switch (k.name) {
      case 'char': this.insert(k.ch); return true;
      case 'paste': this.insert(k.ch); return true;
      case 'alt-enter': case 'ctrl-j': this.insert('\n'); return true;
      case 'backspace': if (this.pos > 0) { this.buf.splice(this.pos - 1, 1); this.pos--; } return true;
      case 'delete': if (this.pos < this.buf.length) this.buf.splice(this.pos, 1); return true;
      case 'left': case 'ctrl-b': if (this.pos > 0) this.pos--; return true;
      case 'right': case 'ctrl-f': if (this.pos < this.buf.length) this.pos++; return true;
      case 'alt-b': { let i = this.pos; while (i > 0 && /\s/.test(this.buf[i - 1])) i--; while (i > 0 && !/\s/.test(this.buf[i - 1])) i--; this.pos = i; return true; }
      case 'alt-f': { let i = this.pos; const n = this.buf.length; while (i < n && /\s/.test(this.buf[i])) i++; while (i < n && !/\s/.test(this.buf[i])) i++; this.pos = i; return true; }
      case 'home': case 'ctrl-a': this.pos = this.lineStart(); return true;
      case 'end': case 'ctrl-e': this.pos = this.lineEnd(); return true;
      case 'ctrl-u': this.buf.splice(this.lineStart(), this.pos - this.lineStart()); this.pos = this.lineStart(); return true;
      case 'ctrl-k': this.buf.splice(this.pos, this.lineEnd() - this.pos); return true;
      case 'ctrl-w': case 'alt-backspace': {
        let i = this.pos;
        while (i > 0 && this.buf[i - 1] === ' ') i--;
        while (i > 0 && this.buf[i - 1] !== ' ' && this.buf[i - 1] !== '\n') i--;
        this.buf.splice(i, this.pos - i); this.pos = i; return true;
      }
      case 'up': case 'ctrl-p': return this.histMove(-1);
      case 'down': case 'ctrl-n': return this.histMove(1);
    }
    return false;
  }
  lineStart() { let i = this.pos; while (i > 0 && this.buf[i - 1] !== '\n') i--; return i; }
  lineEnd() { let i = this.pos; while (i < this.buf.length && this.buf[i] !== '\n') i++; return i; }
  histMove(d) {
    // 多行输入里上下键先在行间移动
    const t = this.text;
    if (t.includes('\n')) {
      const ls = this.lineStart();
      if (d < 0 && ls > 0) { const col = this.pos - ls; let p = ls - 1; let s = p; while (s > 0 && this.buf[s - 1] !== '\n') s--; this.pos = Math.min(s + col, p); return true; }
      if (d > 0) { const le = this.lineEnd(); if (le < this.buf.length) { const col = this.pos - ls; let s = le + 1; let e = s; while (e < this.buf.length && this.buf[e] !== '\n') e++; this.pos = Math.min(s + col, e); return true; } }
    }
    if (!this.history.length) return true;
    if (this.hi < 0) { if (d > 0) return true; this.saved = t; this.hi = this.history.length; }
    this.hi = Math.max(0, Math.min(this.history.length, this.hi + d));
    this.set(this.hi === this.history.length ? this.saved || '' : this.history[this.hi]);
    if (this.hi === this.history.length) this.hi = -1;
    return true;
  }
  remember(t) { if (t.trim() && this.history[this.history.length - 1] !== t) this.history.push(t); if (this.history.length > 200) this.history.shift(); this.hi = -1; }

  /**
   * 画输入框。返回 { lines, caret:{row,col} }（row 相对框的第一行）。
   * opts: { width, placeholder, disabled, accent }
   */
  render(opts) {
    const W = opts.width;
    const inner = W - 4;               // "│ " + 内容 + " │"
    const border = (s) => C.faint(s);
    const rows = [[]];                 // 每行：[{ch, w, idx}]
    let caret = null;
    let col = 0;
    const prefixW = 2;                 // "> " / "  "
    const room = inner - prefixW;
    this.buf.forEach((ch, idx) => {
      if (idx === this.pos) caret = { row: rows.length - 1, col };
      if (ch === '\n') { rows.push([]); col = 0; return; }
      // Tab 原样画会让终端跳到下一个制表位：框线错位、光标对不上（粘贴代码必现）。
      // 缓冲里保留 Tab（发出去的内容不变），画的时候换成两个空格
      const shown = ch === '\t' ? '  ' : ch;
      const w = ch === '\t' ? 2 : charWidth(ch.codePointAt(0));
      if (col + w > room) { rows.push([]); col = 0; if (idx === this.pos) caret = { row: rows.length - 1, col: 0 }; }
      rows[rows.length - 1].push(shown);
      col += w;
    });
    if (!caret) {
      if (col >= room) { rows.push([]); col = 0; }
      caret = { row: rows.length - 1, col };
    }
    const top = border('╭' + '─'.repeat(W - 2) + '╮');
    const bot = border('╰' + '─'.repeat(W - 2) + '╯');
    const lines = [top];
    const showPh = !this.buf.length && opts.placeholder;
    rows.forEach((r, i) => {
      const pre = i === 0 ? (opts.disabled ? C.faint('> ') : C.white('> ')) : '  ';
      let body = r.join('');
      if (i === 0 && showPh) body = C.faint(trunc(opts.placeholder, room));
      else if (opts.disabled) body = C.dim(body);
      lines.push(border('│') + ' ' + pre + pad(body, room) + ' ' + border('│'));
    });
    lines.push(bot);
    return { lines, caret: { row: 1 + caret.row, col: 2 + prefixW + caret.col } };
  }
}

module.exports = { parseKeys, LineEditor };
