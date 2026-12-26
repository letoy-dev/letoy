#!/usr/bin/env node
'use strict';
// letoy-tui 和 Android App 共用同一个 workerd，由 workerd 统一写入会话。
// 终端通过 /events 事件流实时显示 App 发起的对话。
// 界面：Worker列表 → 会话列表（打字搜索，● 回复中）→ 会话（Enter 发送、Esc 打断、
// Ctrl+D 返回、Ctrl+C 两次退出）。默认内联模式（对话进终端滚动区，手机上直接
// 触摸翻），LETOY_TUI_FIXED=1 开备用屏固定布局（ssh 到 PC 时用）。
//
// 协议 10：Worker 列表、Worker → Provider → Model → Effort 四层选择都以 workerd 为准
// （GET /workers、POST /workers/<id>/selection，和 App 共用一份）；这里不再硬编码
// 有哪些 Worker，也不再在内存里「按轮覆盖」模型/强度。
const path = require('node:path');
const fs = require('node:fs');
const { C, width, trunc, pad, wrap, strip, Screen } = require('./lib/term.cjs');
const { Api, errText, connText } = require('./lib/api.cjs');
const { parseKeys, LineEditor } = require('./lib/input.cjs');
const { Transcript, Follower, tilde } = require('./lib/transcript.cjs');

const SOCK = process.env.LETOY_SOCK || '/sockets/workerd.sock';
// 只是装饰（颜色/图标）：有哪些 Worker 由 GET /workers 说了算，没登记样式的给默认
const STYLE = {
  claude: { accent: C.claude, glyph: '✻' },
  codex: { accent: C.codex, glyph: '◆' },
};
const DEFAULT_STYLE = { accent: C.white, glyph: '◇' };
const SPIN = ['·', '✢', '✳', '✶', '✻', '✽', '✽', '✻', '✶', '✳', '✢', '·'];

/** GET /workers 的一项 → TUI 用的 Worker（服务端视图 + 本地装饰） */
function decorate(v) {
  const st = STYLE[v.id] || DEFAULT_STYLE;
  return { ...v, name: v.label || v.id, accent: st.accent, glyph: st.glyph, efforts: v.efforts || [] };
}

/** 运行时（/workers 的 effective、start/done 的 runtime）→「家 · 模型 · 强度」 */
function runtimeText(rt) {
  if (!rt) return '';
  return [
    rt.auth === 'login' ? 'CLI 登录' : rt.name || 'Provider',
    rt.model || '默认模型',
    rt.effort ? '强度 ' + rt.effort : null,
  ].filter(Boolean).join(' · ');
}

/** 一轮的收尾注记：（耗时 · 费用 · 家 · 模型 · 强度），什么都没有返回 null */
function roundNote(meta, rt) {
  const parts = [];
  if (meta && meta.durationMs != null) parts.push(((meta.durationMs || 0) / 1000).toFixed(1) + 's');
  if (meta && meta.costUsd != null) parts.push('$' + (meta.costUsd || 0).toFixed(4));
  if (rt) parts.push(runtimeText(rt));
  return parts.length ? `（${parts.join(' · ')}）` : null;
}

/** 会话目录的显示名：主目录（没选项目）返回空串不显示——原来显示成「root」，
 *  避免直接显示系统账户名；其余显示目录名 */
function dirLabel(cwd) {
  const home = process.env.HOME || '/root';
  const c = String(cwd || home).replace(/\/+$/, '') || '/';
  if (c === home.replace(/\/+$/, '') || c === '/root') return '';
  return path.basename(c) || '/';
}

function ago(ms) {
  const d = Date.now() - ms;
  if (d < 60e3) return '刚刚';
  if (d < 3600e3) return Math.floor(d / 60e3) + ' 分钟前';
  if (d < 86400e3) return Math.floor(d / 3600e3) + ' 小时前';
  if (d < 2 * 86400e3) return '昨天';
  const t = new Date(ms);
  return `${t.getMonth() + 1}/${t.getDate()}`;
}

// ---------------- 事件流（一条，断了自动重连；维护在跑轮快照）----------------
class Events {
  constructor(api) {
    this.api = api;
    this.listeners = new Set();
    this.handle = null;
    this.ok = false;
    this.stopped = true;
    this.timer = null;
    this.snapshots = new Map();
    this.inflight = new Set(); // 在跑的 letoy 会话 id（hello 快照 + 增量维护）
  }
  start() { if (this.stopped) { this.stopped = false; this.connect(); } }
  stop() { this.stopped = true; clearTimeout(this.timer); if (this.handle) this.handle.abort(); this.handle = null; }
  connect() {
    if (this.stopped) return;
    this.handle = this.api.stream('GET', '/events', undefined, (o) => {
      this.ok = true;
      if (o.type === 'hello') {
        this.inflight = new Set((o.inflight || []).map((x) => x.session));
        this.snapshots = new Map((o.inflight || []).map((x) => [x.session, x]));
      } else if (o.type === 'chat.start') { this.inflight.add(o.session); this.snapshots.set(o.session, { session: o.session, steps: [], text: '' }); }
      else if (o.type === 'chat.step' || o.type === 'chat.text') {
        const snapshot = this.snapshots.get(o.session);
        if (snapshot) {
          if (o.type === 'chat.text') snapshot.text = o.text;
          else { const at = snapshot.steps.findIndex((s) => s.id === o.step.id); if (at < 0) snapshot.steps.push(o.step); else snapshot.steps[at] = o.step; }
        }
      }
      else if (o.type === 'chat.done' || o.type === 'chat.error' || o.type === 'chat.stopped') { this.inflight.delete(o.session); this.snapshots.delete(o.session); }
      for (const l of this.listeners) l(o);
    }, () => {
      this.handle = null;
      this.ok = false;
      if (!this.stopped) this.timer = setTimeout(() => this.connect(), 3000);
      for (const l of this.listeners) l({ type: 'disconnected' });
    });
  }
  on(fn) { this.listeners.add(fn); return () => this.listeners.delete(fn); }
}

// ---------------- 应用 ----------------
class App {
  constructor() {
    this.screen = new Screen();
    this.keyState = { carry: '', paste: null };
    this.handler = null;
    this.api = new Api(SOCK);
    this.events = new Events(this.api);
    this.history = [];
    this.ctrlC = 0;
    this.held = null; this.wheelAt = 0; this.wheelDir = null;
    this.workers = [];   // 最近一次 GET /workers（已 decorate）
    this.wseq = 0;       // loadWorkers 代次：并发刷新时旧响应不覆盖新的
    this.onResize = null; // 当前界面的「宽度变了要重画」钩子
    this.restored = false;
  }
  start() {
    if (!process.stdin.isTTY) { console.error('letoy TUI 需要在终端里运行（单轮发消息用 letoy -m "…"）'); process.exit(1); }
    this.grabTty();
    this.lastCols = this.screen.cols;
    process.stdout.on('resize', () => {
      this.screen.schedule();
      clearTimeout(this.resizeTimer);
      this.resizeTimer = setTimeout(() => this.resized(), 150);
    });
    const bye = () => this.exit(0);
    process.on('SIGTERM', bye); process.on('SIGHUP', bye);
    // 任何退出路径都要把终端还回去。原来只在 exit 里退备用屏：未捕获异常时
    // 括号粘贴模式留着（之后在 shell 里粘贴会多出 ^[[200~），堆栈还打在备用屏里
    // 随退屏一起消失，用户看不到崩在哪
    process.on('exit', () => this.restoreTerm());
    process.on('uncaughtException', (e) => {
      this.restoreTerm();
      console.error((e && e.stack) || e);
      process.exit(1);
    });
  }
  grabTty() {
    // 存下同一个函数引用：原来 releaseTty 用 this.onData 去 off，而注册的是匿名箭头函数，摘不掉
    this.onData = (d) => this.input(d);
    process.stdin.setRawMode(true);
    process.stdin.setEncoding('utf8');
    process.stdin.on('data', this.onData);
    process.stdin.resume();
    process.stdout.write('\x1b[?2004h'); // 括号粘贴
  }
  releaseTty() {
    process.stdout.write('\x1b[?2004l');
    process.stdin.off('data', this.onData);
    process.stdin.setRawMode(false);
    process.stdin.pause();
  }
  /** 还原终端：退备用屏/清实时区、关括号粘贴、显光标、退 raw。幂等 */
  restoreTerm() {
    if (this.restored) return;
    this.restored = true;
    try { this.screen.release(); } catch {}
    try { this.releaseTty(); } catch {}
    try { process.stdout.write('\x1b[?2004l\x1b[?25h'); } catch {}
  }
  /** 内联模式下宽度变了：终端会把旧的实时区（输入框等整行宽的线）重排成多行，
   *  按旧行数上移擦除就擦不干净，屏幕上留下一摞残框。只能清屏重画当前界面。 */
  resized() {
    const cols = this.screen.cols;
    if (this.screen.fixed || cols === this.lastCols) return;
    this.lastCols = cols;
    if (this.onResize) this.onResize();
    else this.screen.clear();
  }
  input(d) {
    clearTimeout(this.escTimer);
    for (const k of parseKeys(d, this.keyState)) {
      if (k.name !== 'up' && k.name !== 'down') this.flushHeld();
      // 固定布局开了鼠标上报时滚轮到这里：原来没人接，滚轮完全不动
      if (k.name === 'wheelup' || k.name === 'wheeldown') {
        if (this.selecting) { if (this.handler) this.handler({ name: k.name === 'wheelup' ? 'up' : 'down' }); }
        else this.screen.scroll(k.name === 'wheelup' ? 3 : -3);
        continue;
      }
      // Ctrl+T 滚轮模式 ⇄ 选择模式（屏幕底部提示里写着，原来没接上）
      if (k.name === 'ctrl-t' && this.screen.fixed) { this.screen.toggleMouse(); continue; }
      // 固定布局 PageUp：若未到滚动区顶部则只向上翻页，不再同时触发 loadEarlier 清屏重载
      if (!this.selecting && (k.name === 'pageup' || k.name === 'pagedown')) {
        const beforeOff = this.screen.off;
        this.screen.scrollPage(k.name === 'pageup' ? 1 : -1);
        if (this.screen.fixed && (k.name === 'pagedown' || this.screen.off !== beforeOff)) continue;
      }
      if (this.screen.off && ['char', 'paste', 'enter', 'backspace', 'delete'].includes(k.name)) this.screen.toBottom();
      if ((k.name === 'up' || k.name === 'down') && this.wheelArrow(k)) continue;
      if (this.handler) this.handler(k);
    }
    // 块尾单独的 ESC 被攒着（可能是被拆开的方向键）：50ms 内没后续才当 Esc
    if (this.keyState.carry) {
      this.escTimer = setTimeout(() => {
        this.keyState.flush = true;
        try { this.input(''); } finally { this.keyState.flush = false; }
      }, 50);
    }
  }
  /** 备用屏未启用鼠标时，将终端连续发送的方向键事件视为滚轮滚动。 */
  wheelArrow(k) {
    if (this.selecting || !this.screen.fixed || this.screen.mouse) return false;
    const now = Date.now(), d = k.name === 'up' ? 1 : -1;
    if (now - this.wheelAt < 120 && this.wheelDir === k.name) { this.wheelAt = now; this.screen.scroll(d); return true; }
    const h = this.held;
    if (h && h.k.name === k.name && now - h.t < 20) {
      clearTimeout(h.timer); this.held = null;
      this.wheelAt = now; this.wheelDir = k.name; this.screen.scroll(2 * d);
      return true;
    }
    this.flushHeld();
    const held = { k, t: now, timer: setTimeout(() => { if (this.held === held) { this.held = null; if (this.handler) this.handler(k); } }, 20) };
    this.held = held;
    return true;
  }
  flushHeld() {
    const h = this.held;
    if (!h) return;
    clearTimeout(h.timer); this.held = null;
    if (this.handler) this.handler(h.k);
  }
  exit(code) {
    this.events.stop();
    this.restoreTerm();
    process.exit(code);
  }
  /** Ctrl+C：连按两次退出 */
  ctrlCExit(notice) {
    if (Date.now() - this.ctrlC < 1500) this.exit(0);
    this.ctrlC = Date.now();
    notice('再按一次 Ctrl+C 退出');
  }

  /** GET /workers → this.workers（失败抛异常，调用方决定怎么显示） */
  async loadWorkers() {
    const seq = ++this.wseq;
    const r = await this.api.json('/workers');
    const list = (r.workers || []).map(decorate);
    if (seq === this.wseq) this.workers = list;
    return this.workers;
  }

  // ---- 通用选择列表（实时区里画）----
  select(opts) {
    return new Promise((resolve) => {
      let idx = opts.index || 0, filter = '', note = null, noteTimer = null;
      let pendingDelete = null, deleting = false;
      const items = () => {
        const all = typeof opts.items === 'function' ? opts.items() : opts.items;
        if (!filter) return all;
        const f = filter.toLowerCase();
        return all.filter((it) => it.pinned || (it.label + ' ' + (it.search || '')).toLowerCase().includes(f));
      };
      const showNote = (t) => { note = t; clearTimeout(noteTimer); noteTimer = setTimeout(() => { note = null; this.screen.schedule(); }, 2500); this.screen.schedule(); };
      this.selecting = true;
      const done = (v) => { this.selecting = false; clearTimeout(noteTimer); if (ticker) clearInterval(ticker); this.handler = null; this.screen.setLive(() => ({ lines: [], caret: null })); resolve(v); };
      const ticker = opts.refresh ? setInterval(() => this.screen.schedule(), opts.refresh) : null;
      this.screen.setLive(() => {
        const W = this.screen.cols;
        const list = items();
        idx = Math.max(0, Math.min(idx, list.length - 1));
        const out = [];
        if (opts.title) out.push(opts.title(W));
        if (filter) out.push(C.dim('搜索：') + filter);
        out.push('');
        const room = Math.max(3, this.screen.rows - out.length - 4);
        const start = Math.max(0, Math.min(idx - Math.floor(room / 2), list.length - room));
        const view = list.slice(start, start + room);
        if (!list.length) out.push(C.dim('  （没有）'));
        view.forEach((it, i) => {
          const sel = start + i === idx;
          const ptr = sel ? opts.accent('❯ ') : '  ';
          const right = it.right ? ' ' + trunc(it.right, Math.floor(W / 2)) : '';
          const badge = it.badge ? ' ' + it.badge : '';
          const room2 = W - 2 - width(right) - width(badge) - 1;
          const label = trunc(String(it.label).replace(/\s*\n\s*/g, ' '), Math.max(6, room2));
          const body = (sel ? C.bold(label) : it.dim ? C.dim(label) : label) + badge;
          out.push(ptr + pad(body, W - 2 - width(right)) + right);
          if (it.hint && sel) out.push('    ' + C.dim(trunc(String(it.hint).replace(/\s*\n\s*/g, ' '), W - 5)));
        });
        if (start + room < list.length) out.push(C.faint(`  … 还有 ${list.length - start - room} 个`));
        out.push('');
        out.push(note ? C.yellow(note) : C.faint(opts.footer || '↑↓ 选择 · Enter 确定 · Esc 返回 · 打字搜索'));
        return { lines: out, caret: null };
      });
      this.handler = (k) => {
        if (deleting) return;
        if (pendingDelete) {
          const item = pendingDelete;
          pendingDelete = null; note = null;
          if (k.name === 'char' && k.ch.toLowerCase() === 'y') {
            deleting = true;
            Promise.resolve().then(() => opts.onDelete(item)).then(() => showNote('已删除会话'))
              .catch((e) => showNote('删除失败：' + connText(e)))
              .finally(() => { deleting = false; this.screen.schedule(); });
          }
          this.screen.schedule();
          return;
        }
        const list = items();
        // 列表可能在两次重画之间变短（轮询/事件刷新）：先夹紧再用，免得 Enter 落空
        idx = Math.max(0, Math.min(idx, list.length - 1));
        switch (k.name) {
          case 'up': case 'ctrl-p': idx = idx > 0 ? idx - 1 : list.length - 1; break;
          case 'down': case 'ctrl-n': case 'tab': idx = idx < list.length - 1 ? idx + 1 : 0; break;
          case 'pageup': idx = Math.max(0, idx - 8); break;
          case 'pagedown': idx = Math.min(list.length - 1, idx + 8); break;
          case 'enter': if (list[idx] && !list[idx].disabled) return done(list[idx]); break;
          case 'escape': case 'left':
            if (filter) { filter = ''; idx = 0; break; }
            return done(null);
          case 'backspace': if (filter) { filter = [...filter].slice(0, -1).join(''); idx = 0; } else if (opts.backOnBackspace) return done(null); break;
          case 'ctrl-c': this.ctrlCExit(showNote); break;
          case 'ctrl-d': return done(null);
          case 'char': case 'paste':
            if (!filter && k.name === 'char' && k.ch === 'd' && opts.onDelete && list[idx] && !list[idx].pinned && !list[idx].disabled) {
              pendingDelete = list[idx];
              clearTimeout(noteTimer);
              note = `删除「${strip(list[idx].label)}」？y 确认，其他键取消`;
              break;
            }
            if (opts.filter) {
              filter += k.ch.replace(/[\n\t]/g, ' ');
              const hit = items().findIndex((it) => !it.pinned);
              idx = hit >= 0 ? hit : 0;
            }
            break;
        }
        this.screen.schedule();
      };
      if (opts.onReady) opts.onReady(() => this.screen.schedule(), showNote);
    });
  }

  banner(W) {
    const inner = Math.min(W, 56) - 2;
    const line = (s) => C.faint('│') + ' ' + pad(trunc(s, inner - 2), inner - 2) + ' ' + C.faint('│');
    return [
      C.faint('╭' + '─'.repeat(inner) + '╮'),
      line(C.claude('✻') + ' ' + C.bold('letoy')),
      line(C.dim('和 letoy App 实时同步的会话')),
      line(C.dim('sock: ' + tilde(SOCK))),
      C.faint('╰' + '─'.repeat(inner) + '╯'),
    ].join('\n');
  }

  async pickWorker(prevId) {
    let err = null;
    const counts = new Map();
    const load = async () => {
      try { await this.loadWorkers(); err = null; } catch (e) { err = e.message; }
      await Promise.all(this.workers.map(async (w) => {
        try {
          const r = await this.api.json(`/sessions?worker=${encodeURIComponent(w.id)}&limit=1`);
          counts.set(w.id, r.total != null ? r.total : (r.sessions || []).length);
        } catch {}
      }));
    };
    const items = () => {
      if (!this.workers.length) {
        return [{
          label: err ? C.red('连不上 workerd') : C.dim('加载中…'), disabled: true,
          hint: err ? `${err}（每几秒自动重试）` : null,
        }];
      }
      return this.workers.map((w) => ({
        label: w.accent(w.glyph) + ' ' + w.name, search: w.id, value: w,
        badge: err ? C.red('离线') : '',
        right: [C.dim(runtimeText(w.effective)), counts.has(w.id) ? C.dim(`${counts.get(w.id)} 会话`) : '']
          .filter(Boolean).join(C.dim('  ')),
        hint: w.effective && w.effective.auth === 'login'
          ? `走 CLI 自身登录（没登录过先在终端跑 ${w.loginCmd || w.id}）· /provider 可换 Provider`
          : null,
      }));
    };
    const showBanner = () => this.screen.commit(this.banner(this.screen.cols).split('\n'));
    showBanner();
    await load();
    const idx = Math.max(0, this.workers.findIndex((w) => w.id === prevId));
    let off = () => {}, poll = null;
    this.onResize = () => { this.screen.clear(); showBanner(); };
    const r = await this.select({
      title: () => C.bold('选择 Worker'),
      items, accent: C.claude, index: idx,
      footer: '↑↓ 选择 · Enter 进入 · Ctrl+C 退出',
      onReady: (refresh) => {
        // App 那边改了选择/Provider、开了新会话：这里的「家 · 模型」和会话数跟着变
        off = this.events.on((o) => {
          if (['selection.changed', 'providers.changed', 'chat.start', 'chat.done', 'hello'].includes(o.type)) load().then(refresh);
        });
        poll = setInterval(() => load().then(refresh), 5000);
      },
    });
    off(); clearInterval(poll); this.onResize = null;
    return r ? r.value : null;
  }

  async pickSession(worker) {
    let sessions = null, err = null;
    // 服务端分页（limit/offset/total）——循环翻页拉全量，
    // 超过一页的旧会话不再从列表里消失（本地搜索/滚动照旧）。
    const load = async () => {
      try {
        const all = [];
        let offset = 0;
        for (;;) {
          const r = await this.api.get(`/sessions?worker=${encodeURIComponent(worker.id)}&limit=100&offset=${offset}`);
          if (r.status !== 200) throw new Error(errText(r));
          const page = r.data.sessions || [];
          all.push(...page);
          const total = r.data.total != null ? r.data.total : all.length;
          offset += page.length;
          if (!page.length || offset >= total) break;
        }
        sessions = all; err = null;
      } catch (e) { err = connText(e); }
    };
    // 同一时刻只拉一份：原来每个 chat.* 事件（含逐字的 chat.event）都触发一次全量
    // 分页拉取，App 那边一回复，这里每秒几十个并发请求，旧响应还会盖掉新的
    let busy = false, again = false;
    const reload = (refresh) => {
      if (busy) { again = true; return; }
      busy = true;
      load().then(() => {
        busy = false; refresh();
        if (again) { again = false; reload(refresh); }
      });
    };
    const items = () => {
      const out = [{ label: worker.accent('+') + ' 新会话', value: 'new', pinned: true }];
      if (err) out.push({ label: C.red('读取会话失败：' + err), disabled: true, pinned: true });
      if (!sessions) { if (!err) out.push({ label: C.dim('加载中…'), disabled: true, pinned: true }); return out; }
      for (const s of sessions) {
        const badge = this.events.inflight.has(s.id) ? worker.accent('● 回复中') : '';
        out.push({
          label: (s.title || '(无标题)') + (dirLabel(s.cwd) ? C.dim(` · ${dirLabel(s.cwd)}`) : ''),
          search: s.id, badge, right: C.dim(ago(s.updatedMs)), value: s,
          hint: `${s.messages} 条 · ${s.id}`,
        });
      }
      return out;
    };
    await load();
    let off = () => {};
    let poll = null;
    this.onResize = () => this.screen.clear();
    const r = await this.select({
      title: () => worker.accent(worker.glyph) + ' ' + C.bold(worker.name) + C.dim(' · 会话'),
      items, accent: worker.accent, filter: true,
      footer: '↑↓ 选择 · Enter 打开 · d 删除 · 打字搜索 · Esc 返回',
      onDelete: async (item) => {
        const r = await this.api.request('DELETE', `/sessions/${item.value.id}`);
        if (r.status !== 200) throw new Error(errText(r));
        await load();
      },
      onReady: (refresh) => {
        off = this.events.on((o) => {
          // 只有轮的起止会改列表（标题/条数/● 回复中），逐字事件不用重拉
          if (['chat.start', 'chat.done', 'chat.error', 'chat.stopped', 'sessions.changed', 'hello'].includes(o.type)) reload(refresh);
          else if (o.type === 'disconnected') refresh();
        });
        poll = setInterval(() => reload(refresh), 4000);
      },
    });
    off(); clearInterval(poll); this.onResize = null;
    return r ? r.value : null;
  }

  async main() {
    this.start();
    this.events.start();
    let worker = null;
    let lastId = null; // Esc 回 Worker 列表时光标停在刚才那个上（原来总跳回第一个）
    while (true) {
      this.screen.clear();
      if (!worker) {
        worker = await this.pickWorker(lastId);
        if (!worker) return this.exit(0);
        lastId = worker.id;
      }
      const s = await this.pickSession(worker);
      if (!s) { worker = null; continue; } // Esc → 回Worker列表
      const r = await new ChatView(this, worker, s === 'new' ? null : s).run();
      if (r === 'exit') return this.exit(0);
      if (r && r.worker) { // /worker 直达那个Worker的会话列表
        worker = this.workers.find((e) => e.id === r.worker) || worker;
        lastId = worker.id;
        continue;
      }
      // 'back' → 会话列表
    }
  }
}

// ---------------- 会话界面 ----------------
const COMMANDS = [
  ['/help', '帮助'],
  ['/new', '新会话'],
  ['/rename', '重命名当前会话（交互输入）'],
  ['/resume', '回到会话列表'],
  ['/history', '加载更早历史（同 PageUp）'],
  ['/worker', '切换 Worker'],
  ['/provider', '选 Provider 或 CLI 自身登录（和 App 共用）'],
  ['/model', '选模型（和 App 共用，下一轮起生效）'],
  ['/effort', '选思考强度（和 App 共用）'],
  ['/image', '发图：/image /media/xx.jpg 文案'],
  ['/stop', '停止当前回复（同 Esc）'],
  ['/steps', '历史步骤：展开 / 收起'],
  ['/thinking', '思考内容：展开 / 收起'],
  ['/exit', '退出 letoy'],
];
const TERMINAL = new Set(['chat.done', 'chat.stopped', 'chat.error']);
const isDefault = (s) => /^(默认|default|-)$/i.test(s);

class ChatView {
  constructor(app, worker, session) {
    this.app = app; this.api = app.api; this.screen = app.screen;
    this.worker = worker;
    this.sessionId = session ? session.id : null;
    this.title = session ? session.title : null;
    this.cwd = session && session.cwd || process.cwd();
    this.renaming = false;
    this.historyLimit = 40; this.historyTotal = 0; this.historyLoading = false;
    this.ed = new LineEditor();
    this.ed.history = app.history;
    this.tr = new Transcript(this.screen, worker, { changed: () => this.screen.schedule() });
    this.follower = new Follower(this.tr);
    this.running = false; this.handle = null; this.runStart = 0;
    this.sending = false;
    this.viewGen = 0; // 视图代次：/new、退出后旧请求的迟到回调全部作废
    this.enterGen = 0; // enter() 代次：Ctrl+L/缩放连按、加载中退出页，旧的历史加载作废
    this.closed = false;
    this.queue = [];
    this.followed = false; // 别的客户端（App）发起的轮，实时跟看
    this.followBuf = null; // 跟看建立前（补拉历史期间）先到的事件，建立后按序补放
    this.followTexted = false; // 跟看期间画过正文（终态时据此决定补拉还是只记位置）
    this.followRt = null;  // 跟看轮的运行时（chat.start 带）
    this.ownTerm = false;  // 自己那轮在 /events 上的终态还没到（到了要吞掉，不能当别人的轮再收一次尾）
    this.stopWanted = false; // start 未到时按了 Esc：start 一到就停
    this.redrawPending = false;
    this.chain = Promise.resolve(); // 历史补拉串行（并发补拉的响应乱序会把对齐基准倒回去）
    this.notice = null; this.noticeTimer = null;
    this.sugg = 0;
    this.spinTimer = null; this.frame = 0;
    this.lastMeta = null; // 上一轮 {costUsd,durationMs}
    this.runRt = null;    // 本轮运行时（start/done 的 runtime）
    this.wseq = 0;
  }

  run() {
    return new Promise((resolve) => {
      this.resolve = (v) => this.close(v, resolve);
      this.off = this.app.events.on((o) => this.onEvent(o));
      this.app.handler = (k) => this.key(k);
      this.app.onResize = () => this.redraw();
      this.screen.setLive(() => this.live());
      this.enter();
    });
  }
  close(v, resolve) {
    this.closed = true;
    this.viewGen++; // 退出页面前 start 未到的旧请求：迟到回调全部作废
    // 排队的消息不带走：原来退出页后上一轮收尾的 drainQueue 还会从已关闭的视图发出去，
    // 回复画到会话列表上
    this.queue = [];
    if (this.handle) this.handle.abort(); // 只断自己的流，workerd 那一轮照常跑完落库
    clearInterval(this.spinTimer); clearTimeout(this.noticeTimer);
    if (this.off) this.off();
    this.app.handler = null;
    if (this.app.onResize) this.app.onResize = null;
    this.screen.setLive(() => ({ lines: [], caret: null }));
    resolve(v);
  }

  async enter() {
    const gen = ++this.enterGen;
    const stale = () => this.closed || gen !== this.enterGen;
    this.screen.clear();
    // 回复进行中（Ctrl+L / 缩放被推迟到这里之前不会进来；/new 会先清 running）不清流式状态
    if (!this.running && !this.followed) this.tr.reset();
    await this.loadWorker();
    if (stale()) return;
    this.header();
    if (!this.sessionId) { this.screen.schedule(); return; }
    const sid = this.sessionId;
    const detail = await this.api.json(`/sessions/${sid}`)
      .catch((e) => { if (!stale()) this.tr.error('加载历史失败：' + e.message); return null; });
    // 加载期间退出了页面 / 又按了 Ctrl+L：原来照样把历史打到下一个界面上、或打两遍
    if (stale() || sid !== this.sessionId) return;
    if (detail) {
      if (detail.session && detail.session.title) this.title = detail.session.title;
      if (detail.session && detail.session.cwd) this.cwd = detail.session.cwd;
      const msgs = detail.messages || [];
      this.historyTotal = msgs.length;
      const shown = msgs.slice(-this.historyLimit);
      if (msgs.length > shown.length) this.tr.note(`… 前面还有 ${msgs.length - shown.length} 条，PageUp 或 /history 加载`, C.faint);
      this.tr.history(shown);
      this.follower.mark(msgs);
      // 订阅前就开始的轮（hello 快照里有）：直接进跟看模式。自己正在发的轮不算——
      // 原来回复中按 Ctrl+L 会把自己的轮当成「另一边在回复」，轮结束后永久转圈
      if (this.app.events.inflight.has(this.sessionId) && !this.running && !this.sending) this.beginFollow(true);
    }
    this.screen.schedule();
  }
  async loadEarlier() {
    if (this.historyLoading || this.historyLimit >= this.historyTotal) return;
    if (this.running || this.followed || this.sending || this.followBuf) return this.setNotice('回复中，说完再加载历史');
    this.historyLoading = true;
    this.historyLimit += 40;
    const off = this.screen.off || 0;
    const gen = this.enterGen + 1;
    try {
      await this.enter();
      if (!this.closed && gen === this.enterGen && this.screen.fixed) { this.screen.off = off; this.screen.schedule(); }
    } finally { this.historyLoading = false; }
  }
  /** Ctrl+L / 窗口变宽变窄：清屏重铺历史。回复进行中重铺会丢掉已流式画出的半段
   *  （历史里还没有它），推迟到这一轮结束再做 */
  redraw() {
    if (this.running || this.followed || this.sending || this.followBuf) {
      this.redrawPending = true;
      return false;
    }
    this.redrawPending = false;
    this.enter();
    return true;
  }
  afterRound() {
    if (this.redrawPending && !this.closed) this.redraw();
  }

  header() {
    const W = Math.min(this.screen.cols, 64);
    const inner = W - 2;
    const line = (s) => C.faint('│') + ' ' + pad(trunc(s, inner - 2), inner - 2) + ' ' + C.faint('│');
    const dir = dirLabel(this.cwd);
    this.screen.commit([
      C.faint('╭' + '─'.repeat(inner) + '╮'),
      line(this.worker.accent(this.worker.glyph) + ' ' + C.bold(this.worker.name) + C.dim(' · ') + (this.title || '新会话')),
      ...(dir ? [line(C.dim('目录 · ' + dir))] : []),
      line(C.dim([runtimeText(this.worker.effective), '/help 查看命令'].filter(Boolean).join(' · '))),
      C.faint('╰' + '─'.repeat(inner) + '╯'),
    ]);
  }

  /** 从 workerd 刷新本 Worker 的四层视图（selection/provider/effective） */
  async loadWorker() {
    const seq = ++this.wseq;
    try {
      const ws = await this.app.loadWorkers();
      const w = ws.find((x) => x.id === this.worker.id);
      if (w && seq === this.wseq && !this.closed) this.worker = w;
    } catch {}
    this.screen.schedule();
  }
  applyView(v) {
    if (!v || v.id !== this.worker.id) return;
    this.wseq++; // 正在飞的旧 loadWorker 结果作废
    this.worker = decorate(v);
    this.screen.schedule();
  }

  // ---- 事件（/events）：跟随别的客户端 ----
  onEvent(o) {
    if (o.type === 'disconnected') {
      // 断线时跟看中的轮状态未定（done 可能在断线间隙错过），
      // 先亮「重连中」；hello 快照到了再裁决（跟看解除或继续）。
      if (this.followed) this.tr.note('（事件连接断开，重连中对齐状态…）', C.faint);
      return this.screen.schedule();
    }
    if (o.type === 'hello') {
      this.ownTerm = false; // 断线期间自己那轮的终态可能丢了：别留着吞掉下一轮的
      this.loadWorker(); // 断线期间 App 可能改过选择
      // 重连快照裁决——跟看中的轮若已不在 inflight，断线期间已结束：
      // 补拉历史收尾，不能永久假装「另一边在回复」。
      const snapshot = (o.inflight || []).find((s) => s.session === this.sessionId);
      if (this.followed && snapshot) {
        for (const step of snapshot.steps || []) this.tr.step(step);
        if (snapshot.text) { this.tr.text(snapshot.text); this.followTexted = true; }
      } else if (!this.followed && !this.running && !this.sending && this.sessionId) {
        // 断线 3 秒重连间隙内若另一端发起了新轮（还在跑或已结束），补拉历史并在必要时进入跟看
        if (snapshot) {
          this.pullDelta().then(() => {
            if (this.closed || this.running || this.sending || this.followed) return;
            this.beginFollow(true);
            for (const step of snapshot.steps || []) this.tr.step(step);
            if (snapshot.text) { this.tr.text(snapshot.text); this.followTexted = true; }
            this.screen.schedule();
          });
        } else {
          this.pullDelta();
        }
      }
      const pending = this.followed || this.followBuf;
      if (pending && this.sessionId && !this.app.events.inflight.has(this.sessionId)) {
        this.followed = false; this.followBuf = null; this.followTexted = false;
        this.tr.finish(); this.spin();
        this.pullDelta().then(() => { if (!this.closed) { this.drainQueue(); this.afterRound(); } });
        this.screen.schedule();
      }
      return;
    }
    // 四层选择变了（这边 /model 之类、或 App 里改的）：状态栏立刻跟上
    if (o.type === 'selection.changed' && o.worker === this.worker.id) {
      if (o.effective) {
        this.worker = { ...this.worker, selection: o.selection || this.worker.selection, effective: o.effective };
        this.screen.schedule();
      }
      this.loadWorker(); // Provider 名、模型目录等要整份视图
      return;
    }
    if (o.type === 'auth.changed') {
      this.app.workers = this.app.workers.map((w) => w.id === o.worker ? { ...w, auth: o.auth } : w);
      if (o.worker === this.worker.id) {
        this.wseq++;
        this.worker = { ...this.worker, auth: o.auth };
        this.screen.schedule();
      }
      return;
    }
    if (o.type === 'providers.changed' || o.type === 'workers.changed') { this.loadWorker(); return; }
    if (o.type === 'sessions.changed' && o.session === this.sessionId) {
      const sid = this.sessionId;
      this.api.json(`/sessions/${sid}`).then((d) => {
        if (this.closed || sid !== this.sessionId || !d.session) return;
        this.title = d.session.title; this.cwd = d.session.cwd || '/root';
        this.redraw();
      }).catch(() => {});
      return;
    }
    if (!this.sessionId || o.session !== this.sessionId) return;
    if (this.running || this.sending) {
      if (TERMINAL.has(o.type)) this.ownTerm = false; // 自己那轮的终态在流结束前到了
      return; // 自己的轮由 /chat 流渲染，事件流只作数别人的
    }
    // 自己那轮已由 /chat 流收尾，/events 上的同一轮事件才姗姗来迟（两条连接谁先到不一定）：
    // 原来会当成别人的轮再收一次尾——费用行打两遍、补拉把整轮历史再打一遍
    if (this.ownTerm) {
      if (o.type !== 'chat.start') { if (TERMINAL.has(o.type)) this.ownTerm = false; return; }
      this.ownTerm = false;
    }
    if (o.type === 'chat.start') {
      if (o.cwd && o.cwd !== this.cwd) { this.cwd = o.cwd; this.redrawPending = true; }
      // 别的客户端（App）发起了这一轮：先把新增历史（用户那条）补上再跟看。
      // 补拉期间轮可能已结束（快回复/慢历史），beginFollow 前核对
      // inflight——已结束就不进跟看，由 done/error 处理兜底补历史。
      // 补拉期间先到的事件攒进 followBuf，跟看建立后补放（原来直接丢，开头的正文
      // 就没了；终态时又只记位置不补拉，整段回复在这边永远看不到）。
      this.followRt = o.runtime || null;
      if (this.followed || this.followBuf) return;
      this.followBuf = [];
      this.pullDelta().then(() => {
        const buf = this.followBuf;
        this.followBuf = null;
        if (this.closed || !buf) return; // 终态先到了：那边已补拉收尾
        if (this.app.events.inflight.has(this.sessionId)) {
          this.beginFollow(false);
          for (const x of buf) this.followFeed(x);
          this.screen.schedule();
        }
      });
      return;
    }
    if (o.type === 'chat.event' || o.type === 'chat.text' || o.type === 'chat.step' || o.type === 'chat.context-reset') {
      if (this.followBuf) { this.followBuf.push(o); return; }
      if (!this.followed) {
        if (o.type === 'chat.context-reset') {
          this.tr.note(o.reason === 'cwd_changed' ? '（工作目录已改变，上下文重新开始）'
            : '（续聊被新后端拒收，已丢上下文重新开始）', C.yellow);
          this.screen.schedule();
        }
        return;
      }
      this.followFeed(o);
      return this.screen.schedule();
    }
    if (TERMINAL.has(o.type)) {
      // 终态不因「历史还没补完/跟看还没建立」被丢弃——没跟看到的
      // 正文由 pullDelta 补印（follower 增量），跟看到正文的走 rebase 只记位置。
      const showed = this.followed && this.followTexted;
      this.followed = false; this.followBuf = null; this.followTexted = false;
      this.tr.finish(); this.spin();
      if (o.type === 'chat.done') {
        this.lastMeta = o;
        const n = roundNote(o, this.followRt);
        if (n) this.tr.note(n, C.faint);
      } else if (o.type === 'chat.stopped') {
        this.tr.note('（被打断）', C.dim);
      } else {
        this.tr.error('出错了：' + o.error);
      }
      (showed ? this.rebase() : this.pullDelta()).then(() => {
        if (this.closed) return;
        this.drainQueue(); this.afterRound();
      });
      this.screen.schedule();
    }
  }
  /** 跟看轮的一条事件：原始 Worker 事件画工具/思考，归一化 chat.text 画正文 */
  followFeed(o) {
    if (o.type === 'chat.event') this.tr.line(o.evt);
    else if (o.type === 'chat.step') this.tr.step(o.step);
    else if (o.type === 'chat.text') {
      this.tr.text(o.text);
      if (String(o.text || '').trim()) this.followTexted = true;
    } else if (o.type === 'chat.context-reset') this.tr.note(o.reason === 'cwd_changed'
      ? '（工作目录已改变，上下文重新开始）' : '（续聊被新后端拒收，已丢上下文重新开始）', C.yellow);
  }
  beginFollow(silent) {
    if (this.followed) return;
    this.followed = true;
    this.followTexted = false;
    this.runStart = Date.now();
    this.tr.reset(); // 跟看轮的流式渲染状态从零开始
    const snapshot = this.app.events.snapshots?.get(this.sessionId);
    if (snapshot) {
      for (const step of snapshot.steps || []) this.tr.step(step);
      if (snapshot.text) { this.tr.text(snapshot.text); this.followTexted = true; }
    }
    if (!silent) this.tr.note('另一边正在回复这个会话（实时跟随），Esc 可打断', C.dim);
    this.spin();
  }
  /** 排队的消息在轮结束后自动发（自己发的轮和跟看的轮都算） */
  drainQueue() {
    if (this.closed || this.running || this.followed || this.sending) return;
    const q = this.queue.shift();
    if (q) this.send(q.text, q.image);
  }
  /** 串行执行历史补拉/记位置：并发时响应乱序，旧快照会把 Follower 的对齐基准倒回去，
   *  下一轮就把已经打过的回复再打一遍 */
  serial(fn) {
    const p = this.chain.then(fn);
    this.chain = p.catch(() => {});
    return p;
  }
  pullDelta() {
    return this.serial(async () => {
      const sid = this.sessionId;
      if (!sid) return;
      const d = await this.api.json(`/sessions/${sid}`).catch(() => null);
      if (d && !this.closed && sid === this.sessionId && !this.running) this.follower.update(d.messages || []);
    });
  }
  /** 流已渲染完的收尾：重取历史只记位置（不重打，防双份） */
  rebase() {
    return this.serial(async () => {
      const sid = this.sessionId;
      if (!sid) return;
      const d = await this.api.json(`/sessions/${sid}`).catch(() => null);
      if (d && !this.closed && sid === this.sessionId) this.follower.mark(d.messages || []);
    });
  }

  // ---- 发送 ----
  send(text, image) {
    this.tr.user(text + (image ? ' [图]' : ''));
    this.sending = true;
    this.stopWanted = false;
    // 协议 10：模型/强度不再每轮带（body.model/effort 现在是「仅本轮临时覆盖」），
    // 用 workerd 里和 App 共用的四层选择
    const body = { worker: this.worker.id, msg: text };
    if (this.sessionId) body.session = this.sessionId;
    else body.cwd = this.cwd;
    if (image) body.image = image;
    // 请求句柄立即挂上（原来等 start 才赋值，/new 抢在 start 前就
    // abort 不到旧流）；gen 代次让 /new、退出页之后的迟到回调全部作废，
    // 旧 start 不能把 sessionId 写回去、旧 onEnd 不能再动新视图。
    const gen = ++this.viewGen;
    let handle;
    let begun = false;
    let stopped = false;
    let finished = false; // 收到过 done/stopped/error（没收到 = 流半路断了）
    let errored = null; // HTTP 200 流内的业务 error 原来被直接 return 吞掉
    handle = this.api.stream('POST', '/chat', body, (o) => {
      if (gen !== this.viewGen) return; // 视图已换（/new/退出）：迟到事件作废
      if (o.type === 'letoy') {
        if (o.event === 'start') {
          begun = true;
          if (o.session) this.sessionId = o.session;
          if (o.cwd && o.cwd !== this.cwd) { this.cwd = o.cwd; this.redrawPending = true; }
          this.beginRun(handle, o.runtime);
          if (this.stopWanted) { this.stopWanted = false; this.stop(); }
          return;
        }
        if (o.event === 'step') { this.tr.step(o.step); return; }
        if (o.event === 'text') { this.tr.text(o.text); return; }
        if (o.event === 'done') { finished = true; this.lastMeta = o; if (o.runtime) this.runRt = o.runtime; return; }
        if (o.event === 'stopped') { finished = true; stopped = true; return; }
        if (o.event === 'context-reset') {
          this.tr.finish();
          this.tr.note(o.reason === 'cwd_changed' ? '（工作目录已改变，上下文重新开始）'
            : '（续聊被新后端拒收，已丢上下文重新开始）', C.yellow);
          return;
        }
        if (o.event === 'error') { finished = true; errored = o.error || '出错了'; return; }
        return;
      }
      this.tr.line(o);
    }, (end) => {
      if (gen !== this.viewGen) return; // 已被 /new/退出废弃：不再回写任何状态
      this.sending = false;
      this.stopWanted = false;
      const code = end.data && typeof end.data === 'object' ? end.data.error : null;
      if (end.status === 409 && code === 'session_busy') {
        // 别的客户端正占着这个会话：排队 + 跟看它那一轮
        this.tr.note('这个会话另一边正在回复，这条排队，说完自动发', C.dim);
        this.queue.push({ text, image });
        this.pullDelta().then(() => {
          if (this.closed) return;
          if (this.app.events.inflight.has(this.sessionId)) this.beginFollow(true);
          // 那一轮在 409 和补拉之间已经结束：它的 done 早过去了，没人会再 drain——
          // 原来这条就永远卡在「排队」里
          else this.drainQueue();
        });
        this.screen.schedule();
        return;
      }
      if (!begun) {
        let msg = errText(end);
        if (code === 'unknown_session') msg += '；/new 开新会话';
        this.tr.error('发送失败：' + msg);
        this.screen.schedule();
        this.afterRound();
        return;
      }
      this.endRun(end, stopped, errored, finished);
    });
    this.handle = handle; // 立即可 abort（start 未到时 /new 也要能断流）
  }
  beginRun(handle, runtime) {
    this.running = true; this.handle = handle; this.runStart = Date.now();
    this.ownTerm = true;
    this.lastMeta = null; // 上一轮的费用不能挂在这一轮（被打断时 done 不会来）
    this.runRt = runtime || null;
    this.tr.reset(); // 清流式块状态（历史行不动）
    this.spin();
  }
  endRun(end, stopped, errored, finished) {
    this.tr.finish();
    // HTTP 200 流内的服务端 error（Worker ENOENT、鉴权失败等）原来被
    // 吞成「正常结束无正文」——现在进失败终态，轮末 meta 也不再用旧值装门面。
    if (errored) {
      this.tr.error('出错了：' + errored);
      this.lastMeta = null;
    } else if (end.error) {
      // 原来只认 status 200 的传输错误；socket 被重置时走的是 status 0，静默收尾
      this.tr.error('连接中断：' + connText(end.error) + '（回复还在 workerd 里跑，重进会话可接上）');
    } else if (!finished) {
      // 流正常 EOF 却没有终态（workerd 半路重启/被杀）：原来转圈一停什么都不说
      this.tr.error('连接中断：没收到这一轮的结束（workerd 可能重启了，重进会话看结果）');
    }
    this.running = false; this.handle = null;
    if (stopped) this.tr.note('（被打断）', C.dim);
    else if (!errored && finished) {
      const n = roundNote(this.lastMeta, this.runRt);
      if (n) this.tr.note(n, C.faint);
    }
    this.spin();
    this.screen.schedule();
    this.loadWorker(); // CLI 登录 + 默认模型时，CLI 本轮自报的实际模型要等轮后才进 effective
    this.rebase().then(() => {
      if (this.closed) return;
      this.drainQueue(); this.afterRound();
    });
  }
  async stop() {
    // start 还没到（刚按 Enter 就按 Esc）：原来提示「没有在跑的回复」，这轮照样跑完
    if (this.sending && !this.running) { this.stopWanted = true; return this.setNotice('正在停止…'); }
    if (!this.running && !this.followed) return this.setNotice('现在没有在跑的回复');
    const r = await this.api.post('/stop', { session: this.sessionId }).catch(() => null);
    if (r && r.status === 200 && r.data && r.data.stopped) this.setNotice('正在停止…');
    else this.setNotice('停不了：这一轮已经结束');
  }

  spin() {
    const want = this.running || this.followed;
    if (want && !this.spinTimer) this.spinTimer = setInterval(() => { this.frame++; this.screen.schedule(); }, 120);
    if (!want && this.spinTimer) { clearInterval(this.spinTimer); this.spinTimer = null; }
  }
  setNotice(text, f = C.dim) {
    this.notice = { text, f };
    clearTimeout(this.noticeTimer);
    this.noticeTimer = setTimeout(() => { this.notice = null; this.screen.schedule(); }, 6000);
    this.screen.schedule();
  }

  // ---- 实时区 ----
  suggestions() {
    if (this.ed.hi >= 0) return [];
    const t = this.ed.text;
    if (!/^\/[\w:-]*$/.test(t)) return [];
    return COMMANDS.filter((c) => c[0].startsWith(t)).slice(0, 6);
  }
  live() {
    const W = this.screen.cols;
    const out = [];
    out.push(...this.tr.live(this.frame % 8 < 5));
    if (this.running || this.followed) {
      const g = SPIN[this.frame % SPIN.length];
      const secs = Math.floor((Date.now() - this.runStart) / 1000);
      const verb = this.running ? this.tr.verb() : '另一边在回复';
      out.push('');
      out.push(this.worker.accent(g + ' ' + verb + '…') + C.dim(` (${secs}s · Esc 打断)`));
    }
    for (const q of this.queue) out.push(C.dim('  ⎿ 排队：') + C.dim(trunc((q.text || '').replace(/\n/g, ' ') + (q.image ? ' [图]' : ''), W - 10)));
    if (this.notice) out.push(...wrap(this.notice.text, W, this.notice.f, '  ', '  '));
    out.push('');
    const ph = this.renaming ? '输入新标题，Enter 保存，Esc 取消'
      : this.running || this.followed ? '回复中，输入会排队，说完自动发' : '输入消息，/ 查看命令';
    const box = this.ed.render({ width: W, placeholder: ph });
    const caret = { row: out.length + box.caret.row, col: box.caret.col };
    out.push(...box.lines);
    const sg = this.suggestions();
    if (sg.length) {
      this.sugg = Math.min(this.sugg, sg.length - 1);
      const nameW = Math.max(...sg.map((c) => width(c[0]))) + 2;
      sg.forEach((c, i) => {
        const sel = i === this.sugg;
        out.push('  ' + (sel ? this.worker.accent(pad(c[0], nameW)) : pad(c[0], nameW)) + C.dim(trunc(c[1], W - nameW - 3)));
      });
    } else {
      out.push(this.statusLine(W));
    }
    return { lines: out, caret };
  }
  statusLine(W) {
    // 显示服务端解析好的 effective（下一轮实际会用的家/模型/强度），不自己拼
    const eff = this.worker.effective || null;
    const auth = this.worker.auth;
    let source = C.dim(eff ? (eff.auth === 'login' ? 'CLI 登录' : eff.name || 'Provider') : '…');
    if (auth && auth.mode === 'provider' && auth.state === 'no_api_key') source = C.yellow('缺 API Key');
    else if (auth && (auth.ready === false || ['not_logged_in', 'expired', 'cli_missing'].includes(auth.state))) {
      source = C.yellow(auth.state === 'cli_missing' ? 'CLI 缺失' : '未登录');
    }
    const left = [
      this.worker.accent(this.worker.name),
      dirLabel(this.cwd) ? C.dim(dirLabel(this.cwd)) : null,
      source,
      C.dim('模型 ' + ((eff && eff.model) || '默认')),
      this.worker.efforts.length ? C.dim('强度 ' + ((eff && eff.effort) || '默认')) : null,
    ].filter(Boolean).join(C.dim(' · '));
    const right = this.lastMeta && this.lastMeta.costUsd != null
      ? C.faint(`${((this.lastMeta.durationMs || 0) / 1000).toFixed(1)}s · $${(this.lastMeta.costUsd || 0).toFixed(4)}`)
      : '';
    const room = W - width(right) - 2;
    const l = room >= 8 ? trunc(left, room) : '';
    return ' ' + l + ' '.repeat(Math.max(0, W - 1 - width(l) - width(right))) + right;
  }

  // ---- 按键 ----
  key(k) {
    if (this.renaming) {
      if (k.name === 'escape' || k.name === 'ctrl-c') {
        this.renaming = false; this.ed.clear();
      } else if (k.name === 'enter') {
        const title = this.ed.text.trim();
        if (!title) return this.setNotice('标题不能为空', C.yellow);
        this.renaming = false; this.ed.clear();
        this.rename(title);
      } else if (k.name === 'paste') this.ed.insert(k.ch.replace(/[\r\n]/g, ' '));
      else if (['alt-enter', 'ctrl-j', 'up', 'down', 'ctrl-p', 'ctrl-n'].includes(k.name)) return;
      else this.ed.key(k);
      return this.screen.schedule();
    }
    const sg = this.suggestions();
    if (sg.length) {
      if (k.name === 'up' || k.name === 'ctrl-p') { this.sugg = (this.sugg + sg.length - 1) % sg.length; return this.screen.schedule(); }
      if (k.name === 'down' || k.name === 'ctrl-n') { this.sugg = (this.sugg + 1) % sg.length; return this.screen.schedule(); }
      if (k.name === 'tab') { this.ed.set(sg[this.sugg][0] + ' '); this.sugg = 0; return this.screen.schedule(); }
      if (k.name === 'enter' && sg[this.sugg] && sg[this.sugg][0] !== this.ed.text.trim()) {
        const exact = sg.find((c) => c[0] === this.ed.text.trim());
        this.ed.set((exact || sg[this.sugg])[0]);
      }
    } else this.sugg = 0;
    const busy = this.running || this.followed || this.sending;
    switch (k.name) {
      case 'pageup': this.loadEarlier(); break;
      case 'enter': {
        const raw = this.ed.text;
        // 仅当光标位于末尾且前一字符为反斜杠时做续行，避免光标在中间误删字符
        if (this.ed.pos === this.ed.buf.length && raw.endsWith('\\')) {
          this.ed.key({ name: 'backspace' });
          this.ed.insert('\n');
          break;
        }
        const text = raw.trim();
        if (!text) break;
        this.ed.remember(raw);
        this.ed.clear();
        this.submit(text);
        break;
      }
      case 'escape':
        if (busy) this.stop();
        else if (this.ed.text) this.ed.clear();
        break;
      case 'ctrl-c':
        if (this.ed.text) this.ed.clear();
        else if (busy) this.stop();
        else this.app.ctrlCExit((t) => this.setNotice(t));
        break;
      case 'ctrl-d':
        if (!this.ed.text) return this.resolve('back');
        this.ed.key({ name: 'delete' });
        break;
      case 'ctrl-l':
        if (!this.redraw()) this.setNotice('回复中，说完再重画');
        break;
      default: this.ed.key(k);
    }
    this.screen.schedule();
  }

  submit(text) {
    if (/^\/[\w:-]+(\s|$)/.test(text)) {
      const [, name, rest] = /^\/([\w:-]+)\s*([\s\S]*)$/.exec(text);
      this.tr.user(text);
      if (this.command(name, rest.trim(), text) !== false) return;
      this.tr.error(`没有这个命令：/${name}（/help 查看）`);
      return;
    }
    if (this.running || this.followed || this.sending) { this.queue.push({ text }); return; }
    this.send(text);
  }

  /** 返回 false = 不是命令 */
  command(name, arg) {
    switch (name) {
      case 'help': return this.help();
      case 'exit': case 'quit': return this.resolve('exit');
      case 'resume': case 'back': return this.resolve('back');
      case 'history': return this.loadEarlier();
      case 'rename':
        if (!this.sessionId) return this.setNotice('先发送消息创建会话');
        this.renaming = true;
        this.ed.set((this.title || '').replace(/[\r\n]/g, ' '));
        return this.screen.schedule();
      case 'new': case 'clear':
        // abort 后 Api 不再回调 onEnd——sending 若不在这里清掉，
        // 新会话的每条消息都永久排队且没人 drain。viewGen 作废旧流的迟到回调。
        this.viewGen++;
        if (this.handle) { this.handle.abort(); this.handle = null; }
        this.sessionId = null; this.title = null; this.queue = []; this.running = false;
        this.cwd = process.cwd(); this.renaming = false;
        this.historyLimit = 40; this.historyTotal = 0;
        this.followed = false; this.followBuf = null; this.sending = false; this.lastMeta = null;
        this.ownTerm = false; this.stopWanted = false; this.redrawPending = false;
        this.spin();
        return this.enter();
      case 'stop': return this.stop();
      case 'steps':
        this.tr.stepsFull = !this.tr.stepsFull;
        return this.redraw();
      case 'thinking':
        this.tr.thinkFull = !this.tr.thinkFull;
        return this.setNotice(this.tr.thinkFull ? '思考内容：完整显示' : '思考内容：只显示前几行');
      case 'worker': return this.pickWorker();
      case 'model': return this.pickModel(arg);
      case 'effort': return this.pickEffort(arg);
      case 'provider': return this.pickProvider();
      case 'image': return this.imageCommand(arg);
    }
    return false;
  }

  help() {
    const W = this.screen.cols;
    const lines = [C.bold('命令')];
    const nameW = 12;
    for (const [n, d] of COMMANDS) lines.push(...wrap(d, W, C.dim, '  ' + pad(n, nameW), ' '.repeat(nameW + 2)));
    lines.push('', C.bold('按键'),
      C.dim('  Enter 发送 · 行尾 \\ 换行 · Esc 打断回复 · ↑↓ 输入历史 · Alt+B/F 按词移动'),
      C.dim('  Ctrl+D 回会话列表 · Ctrl+C 两次退出 · Ctrl+L 重画'),
      C.dim(this.screen.fixed ? '  滚轮 / PageUp 翻历史 · Ctrl+T 切换滚轮/选择模式' : '  对话历史直接触摸滚动（内联模式）'),
      C.dim('  回复中输入的消息会排队，说完自动发；App 发起的回复这里实时跟随'),
      C.dim('  /provider /model /effort 和 App 共用一份设置，任一边改了另一边立刻跟上'));
    this.tr.gap();
    this.screen.commit(lines);
  }

  async rename(title) {
    const sid = this.sessionId;
    const r = await this.api.request('PATCH', `/sessions/${sid}`, { title })
      .catch((e) => ({ status: 0, error: e }));
    if (this.closed || sid !== this.sessionId) return;
    if (r.status !== 200) return this.setNotice('没改成：' + errText(r), C.red);
    this.title = r.data.session.title;
    this.setNotice('标题 → ' + this.title, C.green);
    this.redraw();
  }

  /** 在会话界面里弹选择列表，选完回到输入框 */
  async modal(opts) {
    const prevHandler = this.app.handler;
    const r = await this.app.select({ accent: this.worker.accent, footer: '↑↓ 选择 · Enter 确定 · Esc 取消', ...opts });
    if (this.closed) return null;
    this.app.handler = prevHandler;
    this.screen.setLive(() => this.live());
    return r;
  }

  /** 写四层选择（POST /workers/<id>/selection，和 App 共用、落库）。成功用响应里的
   *  新视图刷新状态栏；/events 的 selection.changed 也会再来一次，幂等。 */
  async setSelection(patch, okText) {
    const r = await this.api.post(`/workers/${encodeURIComponent(this.worker.id)}/selection`, patch)
      .catch((e) => ({ status: 0, error: e }));
    if (this.closed) return;
    if (r.status !== 200 || !r.data || !r.data.worker) return this.setNotice('没改成：' + errText(r), C.red);
    this.applyView(r.data.worker);
    this.setNotice(okText(this.worker), C.green);
  }

  async pickWorker() {
    await this.app.loadWorkers().catch(() => {});
    const pick = await this.modal({
      title: () => C.bold('切换 Worker'),
      items: this.app.workers.map((e) => ({
        label: e.accent(e.glyph) + ' ' + e.name, search: e.id, value: e.id,
        right: C.dim(runtimeText(e.effective)),
        badge: e.id === this.worker.id ? C.green('当前') : '',
      })),
      index: Math.max(0, this.app.workers.findIndex((e) => e.id === this.worker.id)),
    });
    if (pick && pick.value !== this.worker.id) return this.resolve({ worker: pick.value });
    if (pick) this.setNotice('已经在用这个 Worker 了');
  }

  async pickModel(arg) {
    const done = (w) => `模型 → ${(w.selection && w.selection.model) || '默认'}（实际：${runtimeText(w.effective)}）`;
    if (arg) return this.setSelection({ model: isDefault(arg) ? '' : arg.trim() }, done);
    await this.loadWorker();
    const p = this.worker.provider;
    const cur = (this.worker.selection && this.worker.selection.model) || '';
    const items = [{
      label: '默认', value: '',
      hint: p && p.kind !== 'login' ? `用 Provider「${p.name}」默认档（端点决定模型）` : 'CLI 自带的默认模型',
    }];
    const seen = new Set(['']);
    // 目录（协议 11 结构化）：每项自带 efforts/defaultEffort；选中即落该 Provider 的选择
    const add = (id, hint, badge) => { if (id && !seen.has(id)) { seen.add(id); items.push({ label: id, value: id, hint, badge }); } };
    const catalog = (p && Array.isArray(p.models) ? p.models : this.worker.models) || [];
    for (const m of catalog) {
      add(m.id, [m.name !== m.id ? m.name : '', m.efforts && m.efforts.length ? `强度 ${m.efforts.join('/')}` : '']
        .filter(Boolean).join(' · '));
    }
    add(cur, null, C.dim('自定义'));
    for (const it of items) if (it.value === cur) it.badge = C.green('当前');
    items.push({ label: C.dim('自定义…'), value: null, hint: '自定义模型名：/model glm-4.7 这样输（/model 默认 改回）；目录在 App 的 Worker 页拉取' });
    const pick = await this.modal({
      title: () => C.bold('模型') + C.dim(' · 和 App 共用，下一轮起生效'),
      items, index: Math.max(0, items.findIndex((it) => it.value === cur)),
    });
    if (!pick) return;
    if (pick.value === null) { this.ed.set('/model '); return this.setNotice('接着输模型名'); }
    if (pick.value === cur) return this.setNotice('没变');
    return this.setSelection({ model: pick.value }, done);
  }

  /** 当前模型的可用强度档：目录里该模型自带的优先（协议 11），没有用 Worker 兜底档 */
  effortOptionsNow() {
    const p = this.worker.provider;
    const model = (this.worker.selection && this.worker.selection.model) || '';
    const catalog = (p && Array.isArray(p.models) ? p.models : this.worker.models) || [];
    const entry = catalog.find((m) => m && m.id === model);
    return entry && entry.efforts && entry.efforts.length ? entry.efforts : (this.worker.efforts || []);
  }

  async pickEffort(arg) {
    const efforts = this.effortOptionsNow();
    if (!efforts.length) return this.setNotice(`${this.worker.name} 不支持选思考强度`, C.yellow);
    const done = (w) => `强度 → ${(w.selection && w.selection.effort) || '默认'}（实际：${runtimeText(w.effective)}）`;
    if (arg && (isDefault(arg) || efforts.includes(arg))) return this.setSelection({ effort: isDefault(arg) ? '' : arg }, done);
    if (arg) this.setNotice(`没有「${arg}」这一档，可选：${efforts.join(' / ')}`, C.yellow);
    const cur = (this.worker.selection && this.worker.selection.effort) || '';
    const items = [{ label: '默认', value: '' }, ...efforts.map((e) => ({ label: e, value: e }))];
    for (const it of items) if (it.value === cur) it.badge = C.green('当前');
    const pick = await this.modal({
      title: () => C.bold('思考强度') + C.dim(' · 和 App 共用，档位随当前模型'),
      items, index: Math.max(0, items.findIndex((it) => it.value === cur)),
    });
    if (!pick) return;
    if (pick.value === cur) return this.setNotice('没变');
    return this.setSelection({ effort: pick.value }, done);
  }

  async pickProvider() {
    if (this.worker.supportsProvider === false) {
      return this.setNotice(`${this.worker.name} 仅支持 CLI 自身登录，不支持第三方 Provider`, C.yellow);
    }
    let ps;
    try {
      ps = ((await this.api.json('/providers')).providers || []).filter((p) => p.worker === this.worker.id);
    } catch (e) { return this.setNotice('读取 Provider 失败：' + e.message, C.red); }
    const cur = (this.worker.selection && this.worker.selection.providerId) || null;
    const items = [
      {
        label: (cur === null ? C.green('●') : C.faint('○')) + ' CLI 自身登录', value: null,
        badge: cur === null ? C.green('使用中') : '',
        hint: `不走 Provider，用 CLI 自己登录的账号（没登录过先在终端跑 ${this.worker.loginCmd || this.worker.id}）`,
      },
      ...ps.map((p) => ({
        label: (p.id === cur ? C.green('●') : C.faint('○')) + ' ' + p.name,
        right: C.dim(p.model || p.baseUrl.replace(/^https?:\/\//, '')),
        badge: p.id === cur ? C.green('使用中') : '',
        hint: `${p.baseUrl} · key ${p.keyHint}`,
        value: p.id,
      })),
    ];
    const pick = await this.modal({
      title: () => C.bold('Provider') + C.dim(ps.length ? ' · 和 App 共用' : ' · 还没配过 Provider（去 App 的 Worker 页配置）'),
      items, index: Math.max(0, items.findIndex((it) => it.value === cur)),
    });
    if (!pick) return;
    if (pick.value === cur) return this.setNotice('已经在用了');
    // 换家时服务端把模型选择回默认（旧家的模型名到新家多半不存在），不用这边再清
    return this.setSelection({ providerId: pick.value }, (w) => `已切到 ${runtimeText(w.effective)}`);
  }

  imageCommand(arg) {
    const m = /^(\S+)\s*([\s\S]*)$/.exec(arg);
    if (!m) return this.setNotice('用法：/image /media/xx.jpg 文案', C.yellow);
    const [, img, text] = m;
    const guest = img.startsWith('/') ? img : path.join('/media', img);
    if (!fs.existsSync(guest)) return this.setNotice(`读不到 ${guest}（App 发过的图在 /media/ 下）`, C.red);
    if (this.running || this.followed || this.sending) { this.queue.push({ text: text || '看图说话', image: guest }); return; }
    this.send(text || '看图说话', guest);
  }
}

async function main() {
  const app = new App();
  app.main().catch((e) => {
    app.restoreTerm();
    console.error(e.stack || e);
    process.exit(1);
  });
}

module.exports = { main, decorate, runtimeText, roundNote, ChatView, App };

if (require.main === module) main();
