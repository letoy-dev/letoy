'use strict';
// 会话内容渲染：历史（GET /sessions/<id> 的 {role,text,media}）、
// 流式回复（POST /chat 的 claude stream-json / codex JSONL 事件子集画思考/工具；正文只认
// workerd 归一化的 letoy/text，见 text()）、以及跟随别的客户端写入的会话（/events 事件流 +
// 轮询补新增）。样式照 Claude Code：⏺ 条目、⎿ 工具结果、∴ 思考。
const { C, width, trunc, wrap, mdLine, mdEnd, mdPreview } = require('./term.cjs');
const { toolArg, toolTitle, tilde } = require('../../lib/steps.cjs');
const THINK_BRIEF = 6;
const RESULT_LINES = 3;

class Transcript {
  /** hooks: { onInit(o), onResult(o), changed() } */
  constructor(screen, theme, hooks = {}) {
    this.s = screen;
    this.theme = theme;
    this.hooks = hooks;
    this.thinkFull = false;
    this.stepsFull = false;
    this.reset();
  }
  reset() {
    this.steps = new Map();
    this.blocks = new Map();   // 流式：index → 块状态
    this.pending = new Map();  // 等结果的工具：id → { name, input }
    this.seenMsg = new Set();  // 流式里出现过的 API 消息 id（对应的整条 assistant 消息不再重复渲染）
    this.phase = null;         // 'thinking' | 'text' | 'tool' | null，给转圈文字用
    this.phaseTool = null;
    this.hadOutput = false;
    // 归一化正文（letoy/text）去重：流式增量已经画过的正文、同一段的重复（claude
    // 的 result 会把最后一条消息原样再报一次）都不再画
    this.textCovered = false;      // 上一条 assistant 事件的消息已流式画过
    this.streamedSinceText = false; // 上一条 text 事件之后有过流式正文增量
    this.lastText = '';
    this.shownTexts = new Set();
  }
  get cols() { return this.s.cols; }
  out(lines) { this.s.commit(lines); }
  gap() { if (this.hadOutput) this.out(''); this.hadOutput = true; }

  // ---- 整块渲染（历史 / 非流式） ----
  user(text, note) {
    this.gap();
    const lines = String(text || '').replace(/\s+$/, '').split('\n');
    const out = [];
    lines.forEach((ln, i) => out.push(...wrap(ln || ' ', this.cols, C.dim, i ? '  ' : C.dim('> '), '  ')));
    if (note) out.push(C.faint('  ' + note));
    this.out(out);
  }
  textBlock(text) {
    const lines = String(text || '').replace(/^\n+/, '').replace(/\s+$/, '').split('\n');
    if (!lines.join('').trim()) return;
    this.gap();
    const st = {};
    const out = [];
    lines.forEach((ln, i) => out.push(...mdLine(ln, st, this.cols, i === 0 ? C.white('⏺ ') : '  ', '  ')));
    out.push(...mdEnd(st, this.cols, '  '));
    this.out(out);
  }
  thinkingBlock(text, ms) {
    const lines = String(text || '').trim().split('\n').filter((l) => l.trim());
    this.gap();
    const head = C.dim(C.italic('∴ 思考' + (ms ? ` ${Math.max(1, Math.round(ms / 1000))}s` : '')));
    const out = [head];
    const shown = this.thinkFull ? lines : lines.slice(0, THINK_BRIEF);
    for (const ln of shown) out.push(...wrap(ln, this.cols, (s) => C.dim(C.italic(s)), '  ', '  '));
    if (shown.length < lines.length) out.push(C.faint(`  … 还有 ${lines.length - shown.length} 行（/thinking 展开）`));
    this.out(out);
  }
  toolLine(name, input, state) {
    const dot = state === 'ok' ? C.green('⏺') : state === 'error' ? C.red('⏺') : C.dim('⏺');
    const arg = toolArg(name, input);
    const title = C.bold(toolTitle(name));
    const room = this.cols - width(toolTitle(name)) - 4;
    return `${dot} ${title}${arg ? C.dim('(') + trunc(arg, Math.max(8, room)) + C.dim(')') : ''}`;
  }
  resultLines(isError, text) {
    const f = isError ? C.red : C.dim;
    const lines = String(text || '').replace(/\s+$/, '').split('\n');
    if (!lines.join('').trim()) return [C.dim('  ⎿  ') + f(isError ? '出错' : '完成')];
    const out = [];
    lines.slice(0, RESULT_LINES).forEach((ln, i) => out.push(C.dim(i ? '     ' : '  ⎿  ') + f(trunc(ln.replace(/\t/g, '  '), this.cols - 6))));
    if (lines.length > RESULT_LINES) out.push(C.faint(`     … +${lines.length - RESULT_LINES} 行`));
    return out;
  }
  toolBlock(name, input, result) {
    this.gap();
    if (!result) { this.out(this.toolLine(name, input, 'pending')); return; }
    this.out([this.toolLine(name, input, result.error ? 'error' : 'ok'), ...this.resultLines(result.error, result.text)]);
  }
  error(msg) {
    this.gap();
    this.out(wrap(String(msg), this.cols, C.red, C.red('⏺ '), '  '));
  }
  note(msg, f = C.dim) { this.out(wrap(String(msg), this.cols, f, '  ', '  ')); }

  /** 一整段历史（letoy 口径：{role:'user'|'assistant', text, media}，无 blocks） */
  history(msgs) {
    for (const m of msgs) this.message(m);
  }
  message(m) {
    if (m.role === 'user') return this.user(m.text + (m.media ? ' [图]' : ''));
    this.steps.clear();
    const steps = (m.steps || []).filter((s) => s.kind !== 'text').sort((a, b) => a.seq - b.seq);
    for (const step of (this.stepsFull ? steps : steps.slice(0, 12))) this.step(step, true);
    if (!this.stepsFull && steps.length > 12) this.note(`⏺ … 还有 ${steps.length - 12} 步（/steps 展开）`);
    let meta = m.meta || {};
    if (typeof meta === 'string') { try { meta = JSON.parse(meta); } catch { meta = {}; } }
    if (m.status === 'error') {
      const at = Number.isInteger(meta.errorAt) ? meta.errorAt : 0;
      this.textBlock(m.text.slice(0, at)); this.error(m.text.slice(at));
    } else this.textBlock(m.text);
    if (m.status === 'stopped') this.note('（被打断）');
  }
  block(b) {
    if (b.type === 'thinking') this.thinkingBlock(b.text, b.durationMs);
    else if (b.type === 'text') this.textBlock(b.text);
    else if (b.type === 'tool') this.toolBlock(b.name, b.input, b.result);
  }

  // ---- 流式 ----
  streamText(key, delta) {
    if (!delta) return;
    let b = this.blocks.get(key);
    if (!b || b.done) {
      b = { type: 'text', buf: '', lines: 0, md: {}, started: false };
      this.blocks.set(key, b);
    }
    this.phase = 'text';
    this.streamedSinceText = true;
    this.feed(b, delta);
    this.changed();
  }
  flushTextBlocks() {
    for (const b of this.blocks.values()) {
      if (b.done || b.type !== 'text') continue;
      if (b.buf) { this.emitLine(b, b.buf); b.buf = ''; }
      this.endBlock(b);
      b.done = true;
    }
  }
  line(o) {
    if (!o || typeof o !== 'object') return;
    if (o.event === 'step_update' && o.step_update) {
      const su = o.step_update;
      if (su.step_type === 'agent_response' && su.text_delta) {
        this.streamText(`agy#${su.step_index == null ? 0 : su.step_index}`, su.text_delta);
      }
      return;
    }
    switch (o.type) {
      case 'text':
        if (typeof o.text === 'string' && o.text) {
          this.streamText(`dsh#${o.letoyStep == null ? 0 : o.letoyStep}`, o.text);
        }
        return;
      case 'item.completed':
        if (o.item && o.item.type === 'error') this.error(o.item.message || '出错了');
        return;
      case 'system':
        if (o.subtype === 'init' && this.hooks.onInit) this.hooks.onInit(o);
        return;
      case 'stream_event': return this.streamEvent(o.event || {});
      case 'user_steer': return this.user(o.message, '插话');
      case 'result':
        if (this.hooks.onResult) this.hooks.onResult(o);
        if (o.subtype === 'interrupted' || (o.subtype === 'error_during_execution' && o.is_error)) this.interrupted();
        return; // result 的正文同样由随后的 letoy/text 交给 text() 去重后落出
      case 'error': return this.error(o.error || o.message || '出错了');
    }
  }

  /**
   * 归一化正文（workerd 协议 10：/chat 的 letoy/text、/events 的 chat.text）：每条是
   * 一段回复的全量文本（不是增量）。正文只认它，不再按 Worker 解析 claude 的
   * assistant/result、codex 的 item.completed——新增 Worker 时这里不用改。
   * 流式增量（claude/agy/dsh）提前画，画过的由这里去重；多段/累计增量只画新增部分。
   */
  text(t) {
    const covered = this.textCovered || this.streamedSinceText;
    this.textCovered = false; this.streamedSinceText = false;
    const raw = String(t || '');
    const key = raw.trim();
    if (!key) return;
    if (covered || this.shownTexts.has(key) || raw === this.lastText) {
      if (raw.length >= this.lastText.length) this.lastText = raw;
      this.shownTexts.add(key);
      return;
    }
    let toPrint = raw;
    if (this.lastText && raw.startsWith(this.lastText)) {
      toPrint = raw.slice(this.lastText.length);
    }
    this.lastText = raw;
    this.shownTexts.add(key);
    if (!toPrint.trim()) return;
    this.textBlock(toPrint);
    this.changed();
  }

  step(s, history = false) {
    if (!s || !s.id) return;
    const prior = this.steps.get(s.id);
    this.steps.set(s.id, s);
    this.pending.delete(s.id);
    if (s.kind === 'text') return;
    if (s.status === 'running') {
      if (s.kind === 'tool') this.flushTextBlocks();
      this.phase = s.kind === 'thinking' ? 'thinking' : 'tool';
      return this.changed();
    }
    if (prior && prior.status !== 'running') {
      if (s.denied && !prior.denied) this.note('权限模式拒绝', C.yellow);
      return this.changed();
    }
    if (s.kind === 'tool') this.flushTextBlocks();
    if (s.kind === 'thinking') {
      if (history) { this.gap(); this.out(C.dim(s.title)); }
      else this.thinkingBlock(s.detail && s.detail.output || s.title);
    } else {
      this.gap(); this.out(this.stepLine(s));
      if (!history) {
        const d = s.detail || {};
        if (s.denied) this.note('权限模式拒绝', C.yellow);
        else this.out(this.resultLines(s.status === 'error',
          (d.exit != null && d.exit !== 0 ? `exit ${d.exit}\n` : '') + (d.output || '')));
      }
    }
    this.phase = null;
    this.changed();
  }
  stepLine(s) {
    const f = s.status === 'ok' ? C.green : s.status === 'error' ? C.red : C.dim;
    return f('⏺') + ' ' + trunc(s.title, this.cols - 3);
  }
  streamEvent(e) {
    switch (e.type) {
      case 'message_start':
        if (e.message && e.message.id) this.seenMsg.add(e.message.id);
        this.blocks.clear();
        return;
      case 'content_block_start': {
        const cb = e.content_block || {};
        const b = { type: cb.type, buf: '', lines: 0, md: {}, id: cb.id, name: cb.name, json: '', started: false };
        this.blocks.set(e.index, b);
        if (cb.type === 'thinking' || cb.type === 'redacted_thinking') { this.phase = 'thinking'; this.gap(); this.out(C.dim(C.italic('∴ 思考'))); b.started = true; }
        else if (cb.type === 'text') this.phase = 'text';
        else if (cb.type === 'tool_use' || cb.type === 'server_tool_use') { this.phase = 'tool'; this.phaseTool = cb.name; }
        return this.changed();
      }
      case 'content_block_delta': {
        const b = this.blocks.get(e.index);
        const d = e.delta || {};
        if (!b) return;
        if (d.type === 'text_delta') { this.streamedSinceText = true; this.feed(b, d.text); }
        else if (d.type === 'thinking_delta') this.feed(b, d.thinking);
        else if (d.type === 'input_json_delta') b.json += d.partial_json || '';
        return this.changed();
      }
      case 'content_block_stop': {
        const b = this.blocks.get(e.index);
        if (!b) return;
        if (b.type === 'text' || b.type === 'thinking') { if (b.buf) { this.emitLine(b, b.buf); b.buf = ''; } this.endBlock(b); }
        else if (b.type === 'tool_use' || b.type === 'server_tool_use') {
          let input = {}; try { input = JSON.parse(b.json || '{}'); } catch {}
          this.pending.set(b.id, { name: b.name, input });
        }
        b.done = true;
        return this.changed();
      }
    }
  }
  feed(b, text) {
    if (!text) return;
    b.buf += text;
    let i;
    while ((i = b.buf.indexOf('\n')) >= 0) {
      const ln = b.buf.slice(0, i);
      b.buf = b.buf.slice(i + 1);
      this.emitLine(b, ln);
    }
  }
  emitLine(b, ln) {
    if (b.type === 'thinking') {
      if (!ln.trim()) return;
      b.lines++;
      if (!this.thinkFull && b.lines > THINK_BRIEF) return;
      this.out(wrap(ln, this.cols, (s) => C.dim(C.italic(s)), '  ', '  '));
      return;
    }
    if (!b.started) {
      if (!ln.trim()) return; // 开头的空行不要
      this.gap();
      b.started = true;
      this.out(mdLine(ln, b.md, this.cols, C.white('⏺ '), '  '));
      return;
    }
    this.out(mdLine(ln, b.md, this.cols, '  ', '  '));
  }
  endBlock(b) {
    if (b.type === 'text') this.out(mdEnd(b.md, this.cols, '  '));
    if (b.type === 'thinking' && !this.thinkFull && b.lines > THINK_BRIEF) this.out(C.faint(`  … 还有 ${b.lines - THINK_BRIEF} 行（/thinking 展开）`));
  }
  toolResult(id, isError, text) {
    const t = this.pending.get(id);
    if (!t) return;
    this.pending.delete(id);
    this.gap();
    this.out([this.toolLine(t.name, t.input, isError ? 'error' : 'ok'), ...this.resultLines(isError, text)]);
    this.phase = null;
    this.changed();
  }
  interrupted() {
    this.flushPending('已中断');
    this.out(C.dim('  ⎿  ') + C.red('已中断'));
  }
  flushPending(why = '未完成') {
    for (const [, t] of this.pending) { this.gap(); this.out([this.toolLine(t.name, t.input, 'error'), C.dim('  ⎿  ') + C.dim(why)]); }
    this.pending.clear();
  }
  /** 一轮结束：没写完的半行提交掉 */
  finish() {
    for (const b of this.blocks.values()) {
      if (b.done || (b.type !== 'text' && b.type !== 'thinking')) continue;
      if (b.buf) { this.emitLine(b, b.buf); b.buf = ''; }
      this.endBlock(b);
      b.done = true;
    }
    this.flushPending();
    for (const s of this.steps.values()) if (s.status === 'running') this.step({ ...s, status: 'error', detail: { ...s.detail, output: '未完成' } });
    this.blocks.clear();
    this.phase = null;
  }
  changed() { if (this.hooks.changed) this.hooks.changed(); }

  /** 实时区里的部分：正在打的半行 + 等结果的工具 */
  live(blink) {
    const out = [];
    for (const b of this.blocks.values()) {
      if (b.done || (!b.buf && !(b.type === 'text' && b.md.table))) continue;
      // 表格要整张排版，攒着的部分在这里预览（提交要等表格结束）
      if (b.type === 'text') out.push(...mdPreview(b.buf, b.md, this.cols, b.started ? '  ' : C.white('⏺ '), '  ').slice(b.md.table ? -Math.max(6, this.s.rows - 8) : -6));
      else if (b.type === 'thinking' && (this.thinkFull || b.lines < THINK_BRIEF)) out.push(...wrap(b.buf, this.cols, (s) => C.dim(C.italic(s)), '  ', '  ').slice(-3));
    }
    for (const s of this.steps.values()) if (s.kind === 'tool' && s.status === 'running') {
      out.push('');
      out.push(this.stepLine(s).replace(/^\S+/, blink ? C.white('⏺') : C.faint('⏺')));
    }
    for (const [, t] of this.pending) {
      out.push('');
      out.push(this.toolLine(t.name, t.input, 'pending').replace(/^\S+/, blink ? C.white('⏺') : C.faint('⏺')));
    }
    return out;
  }
  /** 转圈的文字 */
  verb() {
    const running = [...this.steps.values()].filter((s) => s.kind === 'tool' && s.status === 'running');
    if (running.length) return '执行 ' + running.at(-1).title;
    if (this.pending.size) {
      const t = [...this.pending.values()].pop();
      return '执行 ' + toolTitle(t.name);
    }
    return this.phase === 'thinking' ? '思考中' : this.phase === 'text' ? '回复中' : this.phase === 'tool' ? '准备 ' + toolTitle(this.phaseTool) : '等待中';
  }
}

function contentText(content) {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) return content.filter((b) => b && b.type === 'text').map((b) => b.text).join('\n');
  return '';
}

/**
 * 跟随别的客户端写入的会话（letoy 口径）：每次拿到完整历史 {role,text,media}，
 * 对齐旧尾巴只打印新增。assistant 整条落库才有（流式由 /events 渲染），无半截状态。
 */
class Follower {
  constructor(tr) { this.tr = tr; this.sigs = null; }
  /** 初次：整段历史已经打印过了，只记下位置 */
  mark(msgs) { this.sigs = msgs.map(sig); }
  update(msgs) {
    const next = msgs.map(sig);
    if (!this.sigs) { this.sigs = next; return; } // 没有基准（新会话）：只记位置
    // 对齐旧尾巴：从后往前找旧最后一条（历史只追加；找不到=被删/重排，不重打防重复）
    // 基准是空历史（App 先建了空会话、这边打开后那边才发第一句）时从头打全部——
    // 原来空基准也走「找不到旧尾巴」分支只记位置，跟看到的那一轮在这边整轮看不到
    let k = -1;
    if (this.sigs.length) {
      const last = this.sigs[this.sigs.length - 1];
      for (let i = next.length - 1; i >= 0; i--) if (next[i] === last) { k = i; break; }
      if (k < 0) { this.sigs = next; return; }
    }
    for (let i = k + 1; i < msgs.length; i++) this.tr.message(msgs[i]);
    this.sigs = next;
  }
}
function sig(m) {
  if (!m) return null;
  return (m.role === 'user' ? 'u:' : 'a:') + (m.text || '').slice(0, 80) + (m.media || '');
}

module.exports = { Transcript, Follower, toolTitle, tilde };
