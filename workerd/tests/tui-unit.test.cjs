'use strict';
// TUI 逻辑回归（不起 pty）：注入假 Api/屏幕/事件流，直接驱动 ChatView、Transcript、
// 按键解析与终端工具函数。覆盖交互过程中可能出现的竞态/状态问题和协议 10 迁移
// （四层选择写 /workers/<id>/selection、归一化 letoy/text 取正文）。
const test = require('node:test');
const assert = require('node:assert');
const { ChatView, App, decorate, runtimeText } = require('../cli/tui.cjs');
const { Transcript } = require('../cli/lib/transcript.cjs');
const { parseKeys, LineEditor } = require('../cli/lib/input.cjs');
const { trunc, width, C, strip } = require('../cli/lib/term.cjs');

const SID = '11111111-2222-3333-4444-555555555555';
const VIEW = {
  id: 'claude', label: 'Claude Code', efforts: ['low', 'medium', 'high'], loginCmd: 'claude',
  selection: { providerId: null, model: '', effort: '' }, provider: null,
  effective: { worker: 'claude', auth: 'login', name: '', model: '' },
};
const tick = async (n = 10) => { for (let i = 0; i < n; i++) await new Promise((r) => setImmediate(r)); };

function fakeScreen() {
  const s = {
    cols: 80, rows: 24, fixed: false, lines: [], cleared: 0, live: null,
    commit(l) { for (const x of [].concat(l)) s.lines.push(...strip(String(x)).split('\n')); },
    schedule() {}, clear() { s.cleared++; }, setLive(b) { s.live = b; },
  };
  return s;
}

/** 假环境：routes.get(path) / routes.post(path, body) 返回（或 Promise）响应 */
function env({ messages = [], view = VIEW, get, post } = {}) {
  const screen = fakeScreen();
  const state = { messages, view, posts: [], streams: [] };
  const api = {
    async json(p) {
      if (get) { const r = await get(p); if (r !== undefined) return r; }
      if (p === '/workers') return { workers: [state.view] };
      if (p.startsWith('/sessions/')) return { session: { id: SID, title: 't' }, messages: state.messages.slice() };
      if (p === '/providers') return { providers: [] };
      throw new Error('unexpected GET ' + p);
    },
    async post(p, body) {
      state.posts.push([p, body]);
      if (post) { const r = await post(p, body); if (r !== undefined) return r; }
      return { status: 200, data: { ok: true, stopped: true } };
    },
    stream(method, p, body, onObj, onEnd) {
      const h = { p, body, onObj, onEnd, aborted: false, abort() { h.aborted = true; } };
      state.streams.push(h);
      return h;
    },
  };
  const listeners = new Set();
  const app = {
    api, screen, history: [], handler: null, onResize: null, workers: [decorate(view)],
    events: { inflight: new Set(), on(fn) { listeners.add(fn); return () => listeners.delete(fn); } },
    async loadWorkers() { const r = await api.json('/workers'); this.workers = r.workers.map(decorate); return this.workers; },
    select: async () => null,
    ctrlCExit() {},
  };
  const emit = (o) => { for (const l of [...listeners]) l(o); };
  const count = (re) => screen.lines.filter((l) => re.test(l)).length;
  return { screen, api, app, state, emit, count };
}

// 每个用例结束关掉视图：转圈 setInterval 不停的话测试进程退不出
const views = [];
test.afterEach(() => { for (const v of views.splice(0)) if (!v.closed) v.resolve('exit'); });

async function open(e, session = { id: SID, title: 't' }) {
  const cv = new ChatView(e.app, decorate(e.state.view), session);
  views.push(cv);
  cv.done = cv.run();
  await tick();
  return cv;
}

/** 自己发一轮并正常收尾 */
async function ownRound(e, cv, text, reply) {
  cv.send(text);
  const h = e.state.streams.at(-1);
  h.onObj({ type: 'letoy', event: 'start', session: SID, runtime: VIEW.effective });
  h.onObj({ type: 'letoy', event: 'text', text: reply });
  h.onObj({ type: 'letoy', event: 'done', session: SID, costUsd: 0.01, durationMs: 1000 });
  e.state.messages.push({ role: 'user', text }, { role: 'assistant', text: reply });
  h.onEnd({ status: 200 });
  await tick();
  return h;
}

test('自己那轮的 chat.done 比 /chat 流结束晚到：不再当别人的轮重复收尾', async () => {
  const e = env();
  const cv = await open(e);
  await ownRound(e, cv, '问', '答复内容');
  e.emit({ type: 'chat.done', session: SID, costUsd: 0.01, durationMs: 1000 });
  await tick();
  assert.equal(e.count(/0\.0100/), 1, '费用行只应一次：\n' + e.screen.lines.join('\n'));
  assert.equal(e.count(/答复内容/), 1, '回复只应一次');
  // 下一轮 App 发起的轮照常跟看
  e.app.events.inflight.add(SID);
  e.emit({ type: 'chat.start', session: SID });
  await tick();
  assert.equal(cv.followed, true);
});

test('409 后那一轮在补拉前已结束：排队消息自动发出（原来永远卡在排队）', async () => {
  const e = env();
  const cv = await open(e);
  cv.send('排我');
  e.state.streams[0].onEnd({ status: 409, data: { error: 'session_busy' } });
  await tick();
  assert.equal(e.state.streams.length, 2, '应自动重发');
  assert.equal(e.state.streams[1].body.msg, '排我');
  assert.equal(cv.queue.length, 0);
});

test('跟看：补拉历史期间先到的正文先攒着，建立跟看后补放；终态不重打', async () => {
  let release;
  const gate = new Promise((r) => { release = r; });
  let slow = false;
  const e = env({ get: async (p) => { if (slow && p.startsWith('/sessions/')) await gate; } });
  const cv = await open(e);
  slow = true;
  e.app.events.inflight.add(SID);
  e.state.messages.push({ role: 'user', text: 'App 发的' });
  e.emit({ type: 'chat.start', session: SID, runtime: { auth: 'provider', name: 'GLM', model: 'glm-5' } });
  e.emit({ type: 'chat.text', session: SID, text: '另一边的回复' });
  await tick();
  assert.equal(e.count(/另一边的回复/), 0, '补拉完成前不画');
  release();
  await tick();
  assert.equal(cv.followed, true);
  assert.equal(e.count(/另一边的回复/), 1, '补放攒下的正文');
  assert.equal(e.count(/App 发的/), 1, '空历史基准也要补出那边的用户消息');
  e.state.messages.push({ role: 'assistant', text: '另一边的回复' });
  e.app.events.inflight.delete(SID);
  e.emit({ type: 'chat.done', session: SID, costUsd: 0.02, durationMs: 2000 });
  await tick();
  assert.equal(cv.followed, false);
  assert.equal(e.count(/另一边的回复/), 1, '终态只记位置不重打');
  assert.equal(e.count(/GLM · glm-5/), 1, '收尾注记带本轮实际的家 · 模型');
});

test('跟看到终态都没画过正文：终态补拉历史把回复打出来', async () => {
  const e = env();
  const cv = await open(e);
  cv.beginFollow(true); // 例如 409 后加入、或 hello 快照里就在跑
  e.state.messages.push({ role: 'user', text: 'u' }, { role: 'assistant', text: '漏掉的回复' });
  e.emit({ type: 'chat.done', session: SID });
  await tick();
  assert.equal(e.count(/漏掉的回复/), 1);
});

test('回复中 Ctrl+L：推迟到轮结束再重画，不把自己的轮当成另一边在回复', async () => {
  const e = env();
  const cv = await open(e);
  cv.send('长回复');
  const h = e.state.streams[0];
  h.onObj({ type: 'letoy', event: 'start', session: SID });
  e.app.events.inflight.add(SID); // /events 已报这轮在跑
  const cleared = e.screen.cleared;
  cv.key({ name: 'ctrl-l' });
  await tick();
  assert.equal(cv.followed, false, '自己的轮不能进跟看');
  assert.equal(e.screen.cleared, cleared, '回复中不清屏');
  h.onObj({ type: 'letoy', event: 'done', session: SID });
  e.app.events.inflight.delete(SID);
  h.onEnd({ status: 200 });
  await tick();
  assert.equal(cv.followed, false);
  assert.ok(e.screen.cleared > cleared, '轮结束后补做重画');
});

test('历史还在加载时退出页面：迟到的历史不打到下一个界面', async () => {
  let release;
  const gate = new Promise((r) => { release = r; });
  const e = env({ messages: [{ role: 'user', text: '旧历史' }], get: async (p) => { if (p.startsWith('/sessions/')) await gate; } });
  const cv = new ChatView(e.app, decorate(VIEW), { id: SID, title: 't' });
  const done = cv.run();
  await tick();
  cv.key({ name: 'ctrl-d' });
  assert.equal(await done, 'back');
  release();
  await tick();
  assert.equal(e.count(/旧历史/), 0);
});

test('流正常 EOF 却没有终态（workerd 半路重启）：明说连接中断', async () => {
  const e = env();
  const cv = await open(e);
  cv.send('hi');
  const h = e.state.streams[0];
  h.onObj({ type: 'letoy', event: 'start', session: SID });
  h.onEnd({ status: 200 });
  await tick();
  assert.equal(e.count(/连接中断/), 1);
  assert.equal(cv.running, false);
});

test('start 未到就按 Esc：start 一到就 /stop（原来提示「没有在跑」照样跑完）', async () => {
  const e = env();
  const cv = await open(e);
  cv.send('hi');
  cv.key({ name: 'escape' });
  assert.equal(e.state.posts.length, 0);
  e.state.streams[0].onObj({ type: 'letoy', event: 'start', session: SID });
  await tick();
  assert.deepEqual(e.state.posts.at(-1), ['/stop', { session: SID }]);
});

test('协议 10：/effort、/model 写 /workers/<id>/selection，/chat 不再每轮带 model/effort', async () => {
  const sel = { ...VIEW.selection };
  const e = env({
    post: (p, body) => {
      if (p !== '/workers/claude/selection') return undefined;
      Object.assign(sel, body);
      return { status: 200, data: { worker: { ...VIEW, selection: { ...sel }, effective: { ...VIEW.effective, model: sel.model, effort: sel.effort } } } };
    },
  });
  const cv = await open(e);
  await cv.command('effort', 'high');
  await cv.command('model', 'opus-x');
  assert.deepEqual(e.state.posts.map((x) => x[1]), [{ effort: 'high' }, { model: 'opus-x' }]);
  const status = strip(cv.statusLine(80));
  assert.match(status, /模型 opus-x/);
  assert.match(status, /强度 high/);
  await cv.command('effort', 'turbo'); // 不在该 Worker 的 efforts 里：不写，弹选择
  assert.equal(e.state.posts.length, 2);
  await cv.command('model', '默认');
  assert.deepEqual(e.state.posts.at(-1)[1], { model: '' });
  cv.send('hi');
  const body = e.state.streams.at(-1).body;
  assert.equal(body.model, undefined);
  assert.equal(body.effort, undefined);
});

test('协议 10：App 改了选择（selection.changed）状态栏立刻跟上', async () => {
  const e = env();
  const cv = await open(e);
  const eff = { worker: 'claude', auth: 'provider', name: 'GLM', model: 'glm-5', effort: 'low' };
  e.state.view = { ...VIEW, selection: { providerId: 'p1', model: 'glm-5', effort: 'low' }, provider: { id: 'p1', name: 'GLM', model: '', models: [] }, effective: eff };
  e.emit({ type: 'selection.changed', worker: 'claude', selection: e.state.view.selection, effective: eff });
  const status = strip(cv.statusLine(80));
  assert.match(status, /GLM · 模型 glm-5 · 强度 low/);
  e.emit({ type: 'selection.changed', worker: 'codex', selection: {}, effective: { auth: 'login' } });
  assert.match(strip(cv.statusLine(80)), /GLM/, '别的 Worker 的变更不影响这里');
});

test('状态栏：未就绪显示黄色登录态，40 列不超宽，就绪保持原样', async () => {
  const e = env();
  const cv = await open(e);
  for (const [auth, label] of [
    [{ mode: 'login', ready: false, state: 'not_logged_in' }, '未登录'],
    [{ mode: 'login', state: 'not_logged_in' }, '未登录'],
    [{ mode: 'login', state: 'expired' }, '未登录'],
    [{ mode: 'login', state: 'cli_missing' }, 'CLI 缺失'],
    [{ mode: 'login', ready: false, state: 'unknown' }, '未登录'],
    [{ mode: 'provider', ready: false, state: 'no_api_key' }, '缺 API Key'],
    [{ mode: 'provider', state: 'no_api_key' }, '缺 API Key'],
  ]) {
    cv.worker = { ...cv.worker, auth };
    for (const cols of [80, 40]) {
      const line = cv.statusLine(cols);
      assert.ok(line.includes(C.yellow(label)), `${auth.state} 应显示黄色 ${label}`);
      assert.ok(!strip(line).includes('CLI 登录'));
      assert.equal(width(line), cols);
    }
  }
  cv.worker.auth = { mode: 'login', ready: true, state: 'ready' };
  assert.match(strip(cv.statusLine(80)), /CLI 登录/);
  cv.worker.auth = { mode: 'provider', ready: true, state: 'ready' };
  cv.worker.effective = { auth: 'provider', name: 'GLM', model: 'glm-5' };
  assert.match(strip(cv.statusLine(80)), /GLM · 模型 glm-5/);
});

test('auth.changed：更新 Worker 缓存并幂等重画状态栏，支持恢复就绪', async () => {
  const e = env();
  const cv = await open(e);
  e.app.workers.push(decorate({ id: 'codex' }));
  const auth = { mode: 'login', ready: false, state: 'expired' };
  let redraws = 0;
  e.screen.schedule = () => { redraws++; };
  for (let i = 0; i < 2; i++) e.emit({ type: 'auth.changed', worker: 'claude', auth });
  assert.equal(redraws, 2);
  assert.equal(cv.worker.auth, auth);
  assert.equal(e.app.workers.find((w) => w.id === 'claude').auth, auth);
  assert.match(strip(cv.statusLine(80)), /未登录/);
  const other = { mode: 'login', ready: false, state: 'cli_missing' };
  e.emit({ type: 'auth.changed', worker: 'codex', auth: other });
  assert.equal(e.app.workers.find((w) => w.id === 'codex').auth, other);
  assert.equal(cv.worker.auth, auth, '别的 Worker 的变更不影响当前状态栏');
  const ready = { mode: 'login', ready: true, state: 'ready' };
  e.emit({ type: 'auth.changed', worker: 'claude', auth: ready });
  assert.equal(e.app.workers.find((w) => w.id === 'claude').auth, ready);
  assert.match(strip(cv.statusLine(80)), /CLI 登录/);
});

test('发送被 409/503 拒绝：优先显示响应 message', async () => {
  const e = env();
  const cv = await open(e);
  for (const [status, error, message] of [
    [409, 'not_logged_in', '还没登录，先完成 CLI 登录或配置 Provider'],
    [503, 'worker_missing', 'CLI 不在运行时里，到 App 设置里检查运行时更新'],
  ]) {
    cv.send('hi');
    e.state.streams.at(-1).onEnd({ status, data: { error, message } });
    await tick();
    assert.equal(e.screen.lines.filter((line) => line.includes('发送失败：' + message)).length, 1);
    assert.equal(cv.sending, false);
    assert.equal(cv.queue.length, 0);
  }
});

test('协议 10：/provider 列表有「CLI 自身登录」，选它写 providerId:null', async () => {
  const e = env({ view: { ...VIEW, selection: { providerId: 'p1', model: '', effort: '' }, effective: { auth: 'provider', name: 'GLM', model: '' } } });
  let offered;
  e.app.select = async (opts) => { offered = opts.items; return opts.items.find((it) => it.value === null); };
  e.api.json = (orig => async (p) => (p === '/providers'
    ? { providers: [{ id: 'p1', name: 'GLM', worker: 'claude', baseUrl: 'https://x', model: 'glm-5', keyHint: '••••1234', active: true }] }
    : orig(p)))(e.api.json);
  const cv = await open(e);
  await cv.command('provider', '');
  assert.ok(offered.some((it) => /CLI 自身登录/.test(strip(it.label))));
  assert.deepEqual(e.state.posts.at(-1), ['/workers/claude/selection', { providerId: null }]);
});

test('Worker 装饰：未知 id 给默认样式；runtimeText 口径', () => {
  const w = decorate({ id: 'gemini', label: 'Gemini CLI', efforts: [] });
  assert.equal(w.glyph, '◇');
  assert.equal(w.name, 'Gemini CLI');
  assert.equal(runtimeText({ auth: 'login', model: '' }), 'CLI 登录 · 默认模型');
  assert.equal(runtimeText({ auth: 'provider', name: 'GLM', model: 'glm-5', effort: 'high' }), 'GLM · glm-5 · 强度 high');
});

test('Worker 装饰：保留 /workers 的完整 auth 对象', () => {
  const auth = { mode: 'login', ready: false, state: 'not_logged_in',
    account: { email: 'test@example.com', plan: 'pro' }, method: 'file', checkedAt: 123 };
  assert.equal(decorate({ ...VIEW, auth }).auth, auth);
});

// ---- Transcript：正文只认归一化 text，去重 ----
function tr() {
  const s = fakeScreen();
  return { t: new Transcript(s, {}, {}), s, n: (re) => s.lines.filter((l) => re.test(l)).length };
}

test('Transcript：claude 流式画过的正文，紧随的 text / result 的 text 不再重画', () => {
  const { t, n } = tr();
  t.line({ type: 'stream_event', event: { type: 'message_start', message: { id: 'm1' } } });
  t.line({ type: 'stream_event', event: { type: 'content_block_start', index: 0, content_block: { type: 'text' } } });
  t.line({ type: 'stream_event', event: { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: '流式正文\n' } } });
  t.line({ type: 'stream_event', event: { type: 'content_block_stop', index: 0 } });
  t.line({ type: 'assistant', message: { id: 'm1', content: [{ type: 'text', text: '流式正文' }] } });
  t.text('流式正文');
  t.line({ type: 'result', subtype: 'success', result: '流式正文' });
  t.text('流式正文');
  t.finish();
  assert.equal(n(/流式正文/), 1);
});

test('Transcript：没有 message_start 的流式增量（不带消息 id）也不被随后的 text 重画', () => {
  const { t, n } = tr();
  t.line({ type: 'stream_event', event: { type: 'content_block_start', index: 0, content_block: { type: 'text' } } });
  t.line({ type: 'stream_event', event: { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: '半句' } } });
  t.line({ type: 'assistant', message: { id: 'x', content: [{ type: 'text', text: '半句' }] } });
  t.text('半句');
  t.finish();
  assert.equal(n(/半句/), 1);
});

test('Transcript：codex / 未知 Worker 的正文都靠 text 落出（不按 Worker 解析）', () => {
  const { t, n } = tr();
  t.line({ type: 'item.completed', item: { type: 'agent_message', text: 'codex 回复' } });
  t.text('codex 回复');
  t.line({ type: 'something.new', foo: 1 }); // 未来的 Worker：认不出的原始事件忽略
  t.text('新 Worker 回复');
  t.text('新 Worker 回复'); // 同一段重复报：不重画
  assert.equal(n(/codex 回复/), 1);
  assert.equal(n(/新 Worker 回复/), 1);
});

test('Transcript：agy/dsh 流式增量 + 累计 letoy/text 不重复刷屏，codex 多段累计只画新增段', () => {
  const { t, s, n } = tr();
  let acc = '';
  for (const ch of ['我', '先', '查', '一', '下']) {
    acc += ch;
    t.line({ event: 'step_update', step_update: { step_index: 1, state: 'ACTIVE', step_type: 'agent_response', text_delta: ch } });
    t.text(acc);
  }
  t.step({ id: 't1', seq: 1, kind: 'tool', name: 'Bash', title: '运行 ls', status: 'running' });
  t.step({ id: 't1', seq: 1, kind: 'tool', name: 'Bash', title: '运行 ls', status: 'ok', detail: { output: 'ok' } });
  acc += '\n\n';
  for (const ch of ['查', '到', '了']) {
    acc += ch;
    t.line({ event: 'step_update', step_update: { step_index: 3, state: 'ACTIVE', step_type: 'agent_response', text_delta: ch } });
    t.text(acc);
  }
  t.finish();
  assert.equal(n(/我先查一下/), 1, `got: ${JSON.stringify(s.lines)}`);
  assert.equal(n(/查到了/), 1, `got: ${JSON.stringify(s.lines)}`);
  assert.equal(n(/我先/), 1);

  // 多段累计 letoy/text（如 codex 或跨端跟看）：第二段不重印第一段
  const { t: t2, n: n2 } = tr();
  t2.text('第一段结论');
  t2.text('第一段结论\n\n第二段结论');
  t2.text('第一段结论\n\n第二段结论\n\n第三段结论');
  assert.equal(n2(/第一段结论/), 1);
  assert.equal(n2(/第二段结论/), 1);
  assert.equal(n2(/第三段结论/), 1);
});

// ---- 按键 / 输入框 / 终端工具 ----
test('parseKeys：块尾单独 ESC 先攒着，flush 才算 Esc；被拆开的方向键不误判', () => {
  const st = { carry: '', paste: null };
  assert.deepEqual(parseKeys('\x1b', st), []);
  assert.deepEqual(parseKeys('[A', st), [{ name: 'up' }]);
  assert.deepEqual(parseKeys('\x1b', st), []);
  st.flush = true;
  assert.deepEqual(parseKeys('', st), [{ name: 'escape' }]);
  st.flush = false;
  assert.deepEqual(parseKeys('\x1bb', st), [{ name: 'alt-b' }]);
  assert.deepEqual(parseKeys('\x1b\x1b', st), [{ name: 'escape' }]);
  st.flush = true;
  assert.deepEqual(parseKeys('', st), [{ name: 'escape' }]);
});

test('parseKeys：粘贴里的控制字符剥掉，Tab 和换行保留', () => {
  const st = { carry: '', paste: null };
  const k = parseKeys('\x1b[200~a\tb\x1b[31m\x07c\r\nd\x1b[201~', st);
  assert.deepEqual(k, [{ name: 'paste', ch: 'a\tb[31mc\nd' }]);
});

test('LineEditor：Tab 画成空格，框线不错位；Alt+B/F 按词移动', () => {
  const ed = new LineEditor();
  ed.insert('if x:\n\treturn 1');
  const { lines } = ed.render({ width: 40 });
  for (const l of lines) assert.equal(width(l), 40, JSON.stringify(strip(l)));
  assert.ok(!lines.some((l) => l.includes('\t')));
  assert.equal(ed.text, 'if x:\n\treturn 1', '缓冲里 Tab 原样保留');
  ed.set('hello big world');
  ed.key({ name: 'alt-b' });
  assert.equal(ed.pos, 10);
  ed.key({ name: 'alt-b' });
  assert.equal(ed.pos, 6);
  ed.key({ name: 'alt-f' });
  assert.equal(ed.pos, 9);
});

test('trunc：带颜色的串按可见宽度截，不从转义序列中间截断，结尾复位颜色', () => {
  const s = trunc(C.dim('abcdefghij') + ' 中文', 6);
  assert.equal(strip(s), 'abcde…');
  assert.equal(width(s), 6);
  assert.ok(!/\x1b\[[0-9;]*…/.test(s), JSON.stringify(s));
  assert.ok(s.includes('\x1b[0m'));
  assert.equal(trunc('中文中文', 5), '中文…');
  assert.equal(trunc('short', 10), 'short');
});

test('内联模式宽度变了：交给当前界面清屏重画（终端重排过的旧实时区按旧行数擦不干净）', () => {
  const app = new App();
  const s = fakeScreen();
  app.screen = s;
  app.lastCols = 80;
  let n = 0;
  app.onResize = () => { n++; };
  app.resized();
  assert.equal(n, 0, '宽度没变不重画');
  s.cols = 50;
  app.resized();
  assert.equal(n, 1);
  s.fixed = true; s.cols = 70;
  app.resized();
  assert.equal(n, 1, '固定布局自己整屏重画，不用管');
});

for (const cols of [40, 45, 50]) {
  test(`列表在 ${cols} 列下限制左右内容，连续重画不超宽`, async () => {
    const screen = fakeScreen();
    screen.cols = cols - 1;
    const app = { screen, ctrlCExit() {} };
    const done = App.prototype.select.call(app, {
      accent: C.claude,
      items: [
        { label: '✻ Claude Code', right: C.dim('很长的 Provider · claude-opus-4-6 · high · 100 会话') },
        { label: '● 很长的供应商名字'.repeat(3), badge: C.green('使用中'), right: C.dim('https://very-long-provider.example/api/anthropic/v1') },
        { label: '会话标题'.repeat(10), badge: C.green('● 回复中'), right: '2026-11-20 12:00:00' },
      ],
    });
    for (let i = 0; i < 60; i++) {
      app.handler({ name: 'down' });
      const lines = screen.live().lines;
      for (const line of lines.slice(1, 4)) assert.ok(width(line) <= screen.cols, `${width(line)} > ${screen.cols}: ${strip(line)}`);
    }
    app.handler({ name: 'escape' });
    await done;
  });

  test(`内联 flush 在 ${cols} 列下裁剪实时区和待提交行`, () => {
    const { Screen } = require('../cli/lib/term.cjs');
    const frames = [];
    const screen = new Screen({ columns: cols, rows: 24, write(s) { frames.push(s); } });
    screen.fixed = false;
    screen.build = () => ({ lines: [C.green('中'.repeat(100)), 'plain'.repeat(30)], caret: null });
    screen.pending = [C.bold('待提交'.repeat(30))];
    for (let i = 0; i < 60; i++) screen.flush();
    for (const frame of frames) {
      for (const line of strip(frame).split(/[\r\n]+/)) assert.ok(width(line) <= screen.cols, `${width(line)} > ${screen.cols}`);
    }
    assert.equal(screen.caretRow, 1);
  });
}

test('PageUp 分批显示更早历史，重画保留范围，/new 重置', async () => {
  const messages = Array.from({ length: 85 }, (_, i) => ({ role: i % 2 ? 'assistant' : 'user', text: `历史编号-${i}` }));
  const e = env({ messages });
  const cv = await open(e);
  assert.equal(e.count(/^.*历史编号-0$/), 0);
  assert.equal(cv.historyTotal, 85);
  cv.key({ name: 'pageup' });
  await tick();
  assert.equal(cv.historyLimit, 80);
  assert.ok(e.count(/历史编号-5$/));
  await cv.command('history', '');
  assert.ok(e.count(/历史编号-0$/));
  cv.redraw();
  await tick();
  assert.equal(cv.historyLimit, 120);
  await cv.command('new', '');
  assert.equal(cv.historyLimit, 40);
  assert.equal(cv.historyTotal, 0);
});

test('会话列表 d 后 y 确认删除，其他键取消，失败显示原因', async () => {
  const app = new App();
  app.screen = fakeScreen();
  const sessions = [{ id: SID, title: '待删除', messages: 2, updatedMs: Date.now() }];
  const calls = [];
  let fail = false;
  app.api = {
    async get() { return { status: 200, data: { sessions: sessions.slice(), total: sessions.length } }; },
    async request(method, p) {
      calls.push([method, p]);
      if (fail) return { status: 409, data: { error: 'session_busy' } };
      sessions.splice(0);
      return { status: 200, data: { ok: true } };
    },
  };
  app.events = { inflight: new Set(), on() { return () => {}; } };
  const done = app.pickSession(decorate(VIEW));
  await tick();
  app.handler({ name: 'down' });
  app.handler({ name: 'char', ch: 'd' });
  assert.match(strip(app.screen.live().lines.join('\n')), /y 确认/);
  app.handler({ name: 'escape' });
  assert.equal(calls.length, 0);
  fail = true;
  app.handler({ name: 'char', ch: 'd' });
  app.handler({ name: 'char', ch: 'y' });
  await tick();
  assert.equal(sessions.length, 1);
  assert.match(strip(app.screen.live().lines.join('\n')), /删除失败/);
  fail = false;
  app.handler({ name: 'char', ch: 'd' });
  app.handler({ name: 'char', ch: 'y' });
  await tick();
  assert.deepEqual(calls.at(-1), ['DELETE', `/sessions/${SID}`]);
  assert.equal(sessions.length, 0);
  app.handler({ name: 'escape' });
  assert.equal(await done, null);
});

test('会话顶栏显示 cwd 尾段；/rename 交互式一行输入，保存 PATCH 或 Esc 取消', async () => {
  const e = env({ get: (p) => p.startsWith('/sessions/')
    ? { session: { id: SID, title: '原名', cwd: '/root/projects/demo' }, messages: [] } : undefined });
  const calls = [];
  e.api.request = async (method, p, body) => {
    calls.push([method, p, body]);
    return { status: 200, data: { session: { id: SID, title: body.title } } };
  };
  const cv = await open(e, { id: SID, title: '原名', cwd: '/root/projects/demo' });
  assert.ok(e.screen.lines.some((l) => l.includes('目录 · demo')));
  cv.command('rename', '');
  assert.equal(cv.renaming, true);
  cv.ed.set(''); cv.key({ name: 'paste', ch: '  新\n标题  ' });
  assert.equal(cv.ed.text.includes('\n'), false);
  cv.key({ name: 'enter' }); await tick();
  assert.deepEqual(calls, [['PATCH', `/sessions/${SID}`, { title: '新 标题' }]]);
  cv.command('rename', ''); cv.key({ name: 'escape' });
  assert.equal(cv.renaming, false); assert.equal(calls.length, 1);
});

test('会话列表显示 cwd 尾段', async () => {
  const e = env();
  const app = Object.assign(new App(), { api: e.api, screen: e.screen, events: e.app.events });
  e.api.get = async () => ({ status: 200, data: {
    sessions: [{ id: SID, title: '项目', cwd: '/root/projects/demo', updatedMs: Date.now(), messages: 2 }], total: 1,
  } });
  app.select = async (opts) => {
    assert.match(strip(opts.items()[1].label), /项目 · demo/);
    return null;
  };
  await app.pickSession(decorate(VIEW));
});

// ---- 协议 12：工具和思考只认步骤快照 ----
test('Transcript step：running 实时区、ok/error/denied/exit、重复快照和断流收口', () => {
  const { t, n, s } = tr();
  const step = { id: 't1', seq: 0, kind: 'tool', name: 'Bash', arg: 'npm test', title: '运行 npm test', status: 'running' };
  t.step(step);
  assert.match(strip(t.live(true).join('\n')), /运行 npm test/); assert.match(t.verb(), /执行 运行 npm test/);
  t.step({ ...step, status: 'error', detail: { exit: 1, output: 'failed' } });
  assert.equal(n(/运行 npm test/), 1); assert.equal(n(/exit 1/), 1); assert.equal(n(/failed/), 1);
  t.step({ ...step, status: 'error', denied: true }); assert.equal(n(/权限模式拒绝/), 1);
  t.step({ ...step, status: 'error', denied: true }); assert.equal(n(/权限模式拒绝/), 1);
  t.step({ ...step, id: 't2', title: '运行 next', status: 'running' }); t.finish();
  assert.equal(n(/未完成/), 1); assert.ok(!t.live(true).some((l) => /next/.test(l)));
  t.step({ ...step, id: 't3', kind: 'thinking', status: 'ok', title: '思考：看看', detail: { output: '分析思路' } });
  assert.equal(n(/分析思路/), 1);
  t.step({ ...step, id: 'text', kind: 'text', status: 'ok', title: '正文标记' });
  assert.equal(n(/正文标记/), 0);
  t.line({ type: 'assistant', message: { content: [{ type: 'tool_use', id: 'raw', name: 'Read', input: {} }] } });
  t.line({ type: 'item.started', item: { type: 'mcp_tool_call', id: 'raw2', server: 's', tool: 't' } });
  assert.equal(t.pending.size, 0); assert.ok(!s.lines.some((l) => /raw/.test(l)));
});

test('Transcript 历史：步骤按 seq 排序、只画标题、超过 12 步折叠，errorAt 和 stopped', () => {
  const { t, n } = tr();
  const steps = Array.from({ length: 15 }, (_, i) => ({ id: `h${i}`, seq: i, kind: 'tool', status: 'ok', title: `历史步骤-${i}`, detail: { output: '不画的结果' } })).reverse();
  t.message({ role: 'assistant', text: '正文\n\n出错文本', status: 'error', meta: JSON.stringify({ errorAt: 4 }), steps });
  assert.equal(n(/历史步骤-/), 12); assert.equal(n(/还有 3 步/), 1); assert.equal(n(/不画的结果/), 0); assert.equal(n(/出错文本/), 1);
  t.stepsFull = true; t.message({ role: 'assistant', text: '', status: 'stopped', steps });
  assert.equal(n(/历史步骤-/), 27); assert.equal(n(/被打断/), 1);
});

test('TUI 中途跟看：hello 快照补 steps/text，chat.step 更新同 id，/steps 切换历史', async () => {
  const e = env();
  const step = { id: 't', seq: 0, kind: 'tool', name: 'Bash', title: '运行 ls', status: 'running' };
  e.app.events.snapshots = new Map([[SID, { session: SID, text: '快照正文', steps: [step] }]]);
  e.app.events.inflight.add(SID);
  const cv = await open(e, { id: SID });
  assert.ok(e.screen.lines.some((l) => /快照正文/.test(l))); assert.equal(cv.tr.steps.get('t').status, 'running');
  e.emit({ type: 'chat.step', session: SID, worker: 'claude', step: { ...step, status: 'ok' } });
  assert.equal(cv.tr.steps.get('t').status, 'ok');
  await cv.command('steps', ''); assert.equal(cv.tr.stepsFull, true);
});

test('会话搜索输入含 d 的关键词（如 docker/debug）不误触发删除确认', async () => {
  const app = new App();
  app.screen = fakeScreen();
  let deleted = 0;
  const items = [
    { id: '1', label: 'docker 构建排查' },
    { id: '2', label: 'nginx 配置' },
  ];
  const p = app.select({
    items: () => items,
    filter: true,
    onDelete: async () => { deleted++; },
  });
  // 先输入 'b' 再输入 'd'（filter 非空）：'d' 应追加到搜索词而不进删除确认
  app.handler({ name: 'char', ch: 'n' });
  app.handler({ name: 'char', ch: 'g' });
  app.handler({ name: 'backspace' });
  app.handler({ name: 'backspace' });
  // 清空后再输 'o' + 'd'（测试有 filter 时输 'd'）
  app.handler({ name: 'char', ch: 'o' });
  app.handler({ name: 'char', ch: 'c' });
  app.handler({ name: 'char', ch: 'd' });
  // 紧接着按 'y' 如果误触发删除确认就会调 onDelete；正常情况下只是追加到 filter
  app.handler({ name: 'char', ch: 'y' });
  assert.equal(deleted, 0, '搜索过滤态下按 d+y 不得触发删除');
  app.handler({ name: 'escape' }); // 清空 filter
  app.handler({ name: 'escape' }); // 关闭列表
  assert.equal(await p, null);
});
