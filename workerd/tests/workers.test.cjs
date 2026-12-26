'use strict';
// 协议 10：Worker 注册表 + 四层选择（Worker → Provider → Model → Effort）落库 +
// 统一运行时身份。假 CLI 不打真 Worker。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { DatabaseSync } = require('node:sqlite');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');
const { resolveRuntime, identityNote, metaOf } = require('../lib/identity.cjs');
const { getWorker } = require('../lib/workers.cjs');

function fakeBin(lines) {
  const bin = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-')), 'cli');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

async function startApi(t) {
  const home = loggedInHome(t);
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  const server = createApiServer({ version: 'test', node: 'test', store });
  const sock = path.join(os.tmpdir(), `letoy-w-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  return { sock, store, home };
}

function json(sock, method, pathname, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const req = http.request({ socketPath: sock, method, path: pathname,
      headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {} },
    (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, body: raw ? JSON.parse(raw) : null }));
    });
    req.on('error', reject);
    req.end(payload);
  });
}

function chatLines(sock, body) {
  return new Promise((resolve, reject) => {
    const payload = JSON.stringify(body);
    const req = http.request({ socketPath: sock, method: 'POST', path: '/chat',
      headers: { 'Content-Length': Buffer.byteLength(payload) } }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve(raw.trim().split('\n').map((l) => JSON.parse(l))));
    });
    req.on('error', reject);
    req.end(payload);
  });
}

test('GET /workers：注册表 + 四层视图（未配 Provider = CLI 登录）', async (t) => {
  const { sock } = await startApi(t);
  const r = await json(sock, 'GET', '/workers');
  assert.equal(r.code, 200);
  assert.deepEqual(r.body.workers.map((w) => w.id), ['claude', 'codex', 'dsh', 'agy']);
  const c = r.body.workers[0];
  assert.equal(c.label, 'Claude Code');
  // 注册表档位与 Claude Code CLI 一致（目录有该模型信息时按模型自带的算，这里是兜底）
  assert.deepEqual(c.efforts, ['low', 'medium', 'high', 'xhigh', 'max']);
  assert.deepEqual(c.selection, { providerId: null, model: '', effort: '', permissionMode: 'full' });
  // CLI 自身登录也是内置 Provider
  assert.equal(c.provider.kind, 'login');
  assert.equal(c.provider.id, null);
  assert.equal(c.provider.name, 'CLI 登录');
  assert.equal(c.provider.model, '');
  assert.equal(c.provider.effort, '');
  assert.deepEqual(c.provider.models, []);
  assert.equal(c.effective.auth, 'login');
  assert.equal(typeof c.run, 'undefined'); // 函数不外透
});

test('GET /workers：Codex CLI 登录内置 Provider 带 models_cache 的模型目录与强度', async (t) => {
  const { sock, home } = await startApi(t);
  fs.writeFileSync(path.join(home, '.codex/models_cache.json'), JSON.stringify({
    models: [
      { slug: 'gpt-hidden', display_name: 'GPT Hidden', visibility: 'hide',
        supported_reasoning_levels: [{ effort: 'high' }] },
      { slug: 'gpt-6.1-terra', display_name: 'GPT-6.1 Terra', visibility: 'list', priority: 2,
        default_reasoning_level: 'low',
        supported_reasoning_levels: ['low', 'medium', 'high', 'xhigh', 'max', 'ultra'].map((effort) => ({ effort })) },
      { slug: 'gpt-6-luna', display_name: 'GPT-6-Luna', visibility: 'list', priority: 6,
        default_reasoning_level: 'medium',
        supported_reasoning_levels: ['low', 'medium', 'high', 'xhigh', 'max'].map((effort) => ({ effort })) },
    ],
  }));
  const r = await json(sock, 'GET', '/workers');
  const cx = r.body.workers.find((w) => w.id === 'codex');
  assert.equal(cx.provider.kind, 'login');
  assert.equal(cx.selection.providerId, null);
  assert.deepEqual(cx.models.map((m) => m.id), ['gpt-6.1-terra', 'gpt-6-luna']);
  assert.deepEqual(cx.provider.models, cx.models);
  assert.deepEqual(cx.models[0], { id: 'gpt-6.1-terra', name: 'GPT-6.1 Terra',
    efforts: ['low', 'medium', 'high', 'xhigh', 'max'], defaultEffort: 'low' });
  assert.deepEqual(cx.models[1].efforts, ['low', 'medium', 'high', 'xhigh', 'max']);
  // CLI 登录 Provider 下选目录里的模型 + 该模型支持的强度（含 max）
  let sel = await json(sock, 'POST', '/workers/codex/selection', { model: 'gpt-6.1-terra', effort: 'max' });
  assert.equal(sel.code, 200);
  assert.equal(sel.body.worker.effective.model, 'gpt-6.1-terra');
  assert.equal(sel.body.worker.effective.effort, 'max');
  assert.equal(sel.body.worker.provider.kind, 'login');
  assert.equal(sel.body.worker.provider.model, 'gpt-6.1-terra');
  assert.equal(sel.body.worker.provider.effort, 'max');
  // 不在模型目录里的强度档被拒绝
  assert.equal((await json(sock, 'POST', '/workers/codex/selection', { effort: 'ultra' })).body.error, 'bad_effort');
  // 切到第三方 Provider 后，loginProvider 仍保留 CLI 登录自己的选择（不串味）
  const p = await json(sock, 'POST', '/providers', {
    name: 'OpenAI Proxy', worker: 'codex', baseUrl: 'https://proxy.example/v1', apiKey: 'sk-test',
  });
  assert.equal(p.code, 200);
  const switched = (await json(sock, 'GET', '/workers')).body.workers.find((w) => w.id === 'codex');
  assert.equal(switched.provider.id, p.body.provider.id);
  assert.equal(switched.loginProvider.model, 'gpt-6.1-terra');
  assert.equal(switched.loginProvider.effort, 'max');
  // 切回 CLI 登录同时只改强度（不传 model）：按目标 CLI 登录保存的模型校验档位（gpt-6.1-terra 支持 max）
  const back = await json(sock, 'POST', '/workers/codex/selection', { providerId: null, effort: 'max' });
  assert.equal(back.code, 200);
  assert.equal(back.body.worker.selection.providerId, null);
  assert.equal(back.body.worker.selection.model, 'gpt-6.1-terra');
  assert.equal(back.body.worker.selection.effort, 'max');
  // 反向切到第三方 Provider 同时传 max（目标 Provider 默认档不支持 max）：按目标 Provider 模型拒绝
  const toProxyBad = await json(sock, 'POST', '/workers/codex/selection', { providerId: p.body.provider.id, effort: 'max' });
  assert.equal(toProxyBad.code, 400);
  assert.equal(toProxyBad.body.error, 'bad_effort');
  // agy 只有内置登录 Provider，也带内置模型目录
  const agy = r.body.workers.find((w) => w.id === 'agy');
  assert.equal(agy.provider.kind, 'login');
  assert.ok(agy.provider.models.length > 0);
  assert.deepEqual(agy.provider.models, agy.models);
});

test('POST /workers/codex/fetch-models：内置登录 Provider 刷新 CLI 模型目录', async (t) => {
  const { sock, home } = await startApi(t);
  const cache = path.join(home, '.codex/models_cache.json');
  fs.mkdirSync(path.dirname(cache), { recursive: true });
  fs.writeFileSync(cache, JSON.stringify({
    fetched_at: '2026-01-01T00:00:00.000Z',
    models: [{ slug: 'gpt-old', display_name: 'GPT Old', visibility: 'list' }],
  }));
  const before = await json(sock, 'GET', '/workers');
  const old = before.body.workers.find((w) => w.id === 'codex');
  assert.deepEqual(old.loginProvider.models.map((m) => m.id), ['gpt-old']);
  assert.equal(old.loginProvider.fetchable, true);
  assert.equal(old.loginProvider.modelsFetchedAt, Date.parse('2026-01-01T00:00:00.000Z'));

  const fresh = {
    fetched_at: '2026-12-18T03:00:00.000Z',
    models: [
      { slug: 'gpt-hidden', display_name: 'Hidden', visibility: 'hide' },
      { slug: 'gpt-new', display_name: 'GPT New', visibility: 'list',
        default_reasoning_level: 'low',
        supported_reasoning_levels: [{ effort: 'low' }, { effort: 'high' }] },
    ],
  };
  const bin = fakeBin([
    `mkdir -p "$HOME/.codex"`,
    `cat > "$HOME/.codex/models_cache.json" <<'EOF'`,
    JSON.stringify(fresh),
    `EOF`,
    `cat "$HOME/.codex/models_cache.json"`,
  ]);
  process.env.LETOY_CODEX_BIN = bin;
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });

  const r = await json(sock, 'POST', '/workers/codex/fetch-models');
  assert.equal(r.code, 200);
  assert.deepEqual(r.body.worker.loginProvider.models.map((m) => m.id), ['gpt-new']);
  assert.deepEqual(r.body.worker.loginProvider.models[0].efforts, ['low', 'high']);
  assert.equal(r.body.worker.loginProvider.modelsFetchedAt, Date.parse('2026-12-18T03:00:00.000Z'));
  assert.equal(r.body.worker.loginProvider.fetchable, true);
  const after = await json(sock, 'GET', '/workers');
  const cx = after.body.workers.find((w) => w.id === 'codex');
  assert.deepEqual(cx.loginProvider.models.map((m) => m.id), ['gpt-new']);
  assert.deepEqual(cx.models.map((m) => m.id), ['gpt-new']);
});

test('POST /workers/codex/fetch-models：CLI 失败返回 502 且保留旧目录；其他登录方式/未知 Worker 拒绝', async (t) => {
  const { sock, home } = await startApi(t);
  const cache = path.join(home, '.codex/models_cache.json');
  fs.mkdirSync(path.dirname(cache), { recursive: true });
  fs.writeFileSync(cache, JSON.stringify({
    fetched_at: '2026-01-01T00:00:00.000Z',
    models: [{ slug: 'gpt-keep', display_name: 'Keep', visibility: 'list' }],
  }));
  const bin = fakeBin([
    `echo "upstream failed" >&2`,
    `exit 7`,
  ]);
  process.env.LETOY_CODEX_BIN = bin;
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });
  const bad = await json(sock, 'POST', '/workers/codex/fetch-models');
  assert.equal(bad.code, 502);
  assert.equal(bad.body.error, 'fetch_failed');
  assert.match(bad.body.message, /upstream failed/);
  const after = await json(sock, 'GET', '/workers');
  assert.deepEqual(after.body.workers.find((w) => w.id === 'codex').loginProvider.models.map((m) => m.id), ['gpt-keep']);

  const noFetch = await json(sock, 'POST', '/workers/claude/fetch-models');
  assert.equal(noFetch.code, 400);
  assert.equal(noFetch.body.error, 'login_models_unsupported');
  assert.equal((await json(sock, 'POST', '/workers/nope/fetch-models')).body.error, 'bad_worker');
});

test('POST /workers/<id>/selection：一次提交四层，每家记得自己的模型/强度（协议 11）', async (t) => {
  const { sock, store } = await startApi(t);
  const a = store.createProvider({ name: 'A', worker: 'claude', baseUrl: 'https://a.example', apiKey: 'k',
    model: 'a-1', models: 'a-1,a-2', wireApi: 'chat' });
  const b = store.createProvider({ name: 'B', worker: 'claude', baseUrl: 'https://b.example', apiKey: 'k',
    model: '', models: '', wireApi: 'chat' });
  // A 首条自动激活；模型+强度落 A 自己的列
  let r = await json(sock, 'POST', '/workers/claude/selection', { model: 'a-2', effort: 'high' });
  assert.equal(r.code, 200);
  assert.deepEqual(r.body.worker.selection, { providerId: a, model: 'a-2', effort: 'high', permissionMode: 'full' });
  assert.deepEqual(r.body.worker.effective, { worker: 'claude', auth: 'provider', name: 'A', model: 'a-2', effort: 'high' });
  // 换到 B → 用 B 自己的选择（默认档）；A 的选择原地保留
  r = await json(sock, 'POST', '/workers/claude/selection', { providerId: b });
  assert.deepEqual(r.body.worker.selection, { providerId: b, model: '', effort: '', permissionMode: 'full' });
  // 给 B 选一个，换回 A → A 还记得 a-2/high
  await json(sock, 'POST', '/workers/claude/selection', { model: 'b-9', effort: 'low' });
  r = await json(sock, 'POST', '/workers/claude/selection', { providerId: a });
  assert.deepEqual(r.body.worker.selection, { providerId: a, model: 'a-2', effort: 'high', permissionMode: 'full' });
  // providerId:null → 改走 CLI 自身登录（一条都不激活），选择单独存
  r = await json(sock, 'POST', '/workers/claude/selection', { providerId: null });
  assert.equal(r.body.worker.selection.providerId, null);
  assert.equal(r.body.worker.effective.auth, 'login');
  assert.equal(store.activeProvider('claude'), null);
  await json(sock, 'POST', '/workers/claude/selection', { model: 'cli-x', effort: 'low' });
  // 旧入口 /providers/<id>/activate 换家：模型不再被清（那是 A 自己的选择）
  await json(sock, 'POST', `/providers/${b}/activate`);
  assert.equal(store.selection('claude').model, 'b-9');
  await json(sock, 'POST', `/providers/${a}/activate`);
  assert.equal(store.selection('claude').model, 'a-2');
  // CLI 登录态的选择也还在
  await json(sock, 'POST', '/workers/claude/selection', { providerId: null });
  assert.equal(store.selection('claude').model, 'cli-x');
});

test('POST /workers/<id>/selection：校验（未知 Worker / 别家 Provider / 不支持的强度）', async (t) => {
  const { sock, store } = await startApi(t);
  const x = store.createProvider({ name: 'X', worker: 'codex', baseUrl: 'https://x.example', apiKey: 'k',
    model: '', models: '', wireApi: 'chat' });
  assert.equal((await json(sock, 'POST', '/workers/gemini/selection', {})).body.error, 'bad_worker');
  assert.equal((await json(sock, 'POST', '/workers/claude/selection', { providerId: x })).body.error, 'worker_mismatch');
  assert.equal((await json(sock, 'POST', '/workers/claude/selection', { effort: 'ultra' })).body.error, 'bad_effort');
  assert.equal((await json(sock, 'POST', '/workers/claude/selection',
    { providerId: '00000000-0000-0000-0000-000000000000' })).code, 404);
  assert.equal((await json(sock, 'POST', '/chat', { msg: 'hi', worker: 'gemini' })).body.error, 'bad_worker');
});

test('/chat：持久选择进 CLI 参数，本轮覆盖优先；codex 也注入身份块', async (t) => {
  const claude = fakeBin([
    // 持久选择 model=m-sel / effort=low 要进参数；身份块写明 CLI 登录 + 模型
    `case "$*" in *'--model m-sel'*'--effort low'*) ;; *) echo "no selection args: $*" >&2; exit 9;; esac`,
    `input=$(cat)`,
    `case "$input" in *'CLI 自身登录'*'模型：m-sel'*'思考强度：low'*) ;; *) echo "no identity: $input" >&2; exit 9;; esac`,
    `echo '{"type":"result","subtype":"success","session_id":"s1","result":"ok","duration_ms":1}'`,
  ]);
  const codex = fakeBin([
    `input=$(cat)`,
    `case "$input" in *'letoy 运行时身份'*'Codex'*) ;; *) echo "codex no identity: $input" >&2; exit 9;; esac`,
    `case "$*" in *'-m turn-m'*) ;; *) echo "turn override lost: $*" >&2; exit 9;; esac`,
    `echo '{"type":"thread.started","thread_id":"th"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"cx"}}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = claude;
  process.env.LETOY_CODEX_BIN = codex;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; delete process.env.LETOY_CODEX_BIN; });
  const { sock, store } = await startApi(t);
  store.setSelection('claude', { model: 'm-sel', effort: 'low' });
  let lines = await chatLines(sock, { msg: 'hi', worker: 'claude' });
  assert.equal(lines.at(-1).event, 'done', JSON.stringify(lines.at(-1)));
  assert.deepEqual(lines[0].runtime, { worker: 'claude', auth: 'login', name: '', model: 'm-sel', effort: 'low' });
  lines = await chatLines(sock, { msg: 'hi', worker: 'codex', model: 'turn-m' });
  assert.equal(lines.at(-1).event, 'done', JSON.stringify(lines.at(-1)));
  assert.equal(lines.find((l) => l.event === 'text').text, 'cx');
});

test('/chat：CLI 登录 + 默认模型时记下 CLI 自报的模型，下一轮身份块和 /workers 都用它', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `echo '{"type":"system","subtype":"init","session_id":"s","model":"claude-real-9"}'`,
    `echo '{"type":"result","subtype":"success","session_id":"s","result":"ok","duration_ms":1}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const lines = await chatLines(sock, { msg: 'hi' });
  assert.equal(lines.at(-1).runtime.model, 'claude-real-9'); // done 带上本轮观测
  const sid = lines.at(-1).session;
  assert.equal(JSON.parse(store.messages(sid)[1].meta).model, 'claude-real-9');
  const w = (await json(sock, 'GET', '/workers')).body.workers[0];
  assert.equal(w.effective.model, 'claude-real-9');
  // 默认档观测模型留在 observedModel，不污染 loginProvider.model（避免被当成显式锁定）
  assert.equal(w.loginProvider.model, '');
  assert.equal(w.loginProvider.observedModel, 'claude-real-9');
});

test('identity：四层解析与身份块口径', () => {
  const w = getWorker('claude');
  const p = { id: 'p', name: 'GLM', baseUrl: 'https://open.bigmodel.cn/api/anthropic',
    model: 'glm-4.7',
    models: [{ id: 'glm-4.7', name: 'glm-4.7', efforts: ['low', 'medium', 'high'], defaultEffort: 'high' }] };
  // 协议 11：选择空 = 默认档（provider.model 不再兜底——它就是该家的选择本身）
  let rt = resolveRuntime(w, p, { model: '', effort: '' }, {});
  assert.equal(rt.model, '');
  assert.equal(rt.modelSource, 'default');
  rt = resolveRuntime(w, p, { model: 'glm-5', effort: 'high' }, { model: 'glm-6' });
  assert.equal(rt.model, 'glm-6'); // 本轮覆盖 > 持久选择
  assert.equal(rt.effort, 'high');
  const note = identityNote(rt);
  assert.match(note, /^\n<system-reminder>\n\[letoy 运行时身份/);
  assert.match(note, /Provider「GLM」（open\.bigmodel\.cn）/);
  assert.match(note, /模型：glm-6/);
  // 模型目录里该模型不支持的档：吸附到它的默认档（不静默丢弃调强度的意图）
  rt = resolveRuntime(w, p, { model: 'glm-4.7', effort: 'xhigh' });
  assert.equal(rt.effort, 'high');
  // 目录外的自定义模型：用 Worker 注册表兜底档判定
  rt = resolveRuntime(w, p, { model: 'custom-x', effort: 'xhigh' });
  assert.equal(rt.effort, 'xhigh');
  // 走 Provider 时 CLI 自报的只是请求名，不当实际模型
  rt = resolveRuntime(w, p, {}, {}, 'claude-sonnet-x');
  assert.equal(rt.observedModel, '');
  rt = resolveRuntime(w, null, {}, {}, '');
  assert.match(identityNote(rt), /CLI 自身登录/);
  assert.deepEqual(metaOf(rt), { worker: 'claude', auth: 'login', name: '', model: '' });
  // 谁都不支持的强度不下发
  assert.equal(resolveRuntime(w, null, { effort: 'ultra' }).effort, '');
});

test('store：老库 worker CHECK 约束迁移掉，新增 Worker 的会话/Provider 能落库', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-mig-'));
  const db = new DatabaseSync(path.join(dir, 'letoy.db'));
  db.exec(`
    CREATE TABLE sessions (id TEXT PRIMARY KEY, worker TEXT NOT NULL CHECK (worker IN ('claude','codex')),
      worker_session TEXT, title TEXT NOT NULL DEFAULT '', created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL);
    CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT,
      session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
      role TEXT NOT NULL CHECK (role IN ('user','assistant')), text TEXT NOT NULL, media TEXT, meta TEXT,
      created_ms INTEGER NOT NULL);
    INSERT INTO sessions VALUES ('11111111-1111-1111-1111-111111111111','claude','s','t',1,2);
    INSERT INTO messages(session_id, role, text, created_ms) VALUES ('11111111-1111-1111-1111-111111111111','user','hi',1);
  `);
  db.close();
  const store = openStore(dir);
  try {
    assert.equal(store.get('11111111-1111-1111-1111-111111111111').title, 't'); // 数据随迁移保留
    assert.equal(store.messages('11111111-1111-1111-1111-111111111111').length, 1);
    assert.equal(store.workerSession('11111111-1111-1111-1111-111111111111'), 's');
    const s = store.create('gemini'); // 以前被 CHECK 拒收
    assert.equal(s.worker, 'gemini');
    store.createProvider({ name: 'G', worker: 'gemini', baseUrl: 'https://g', apiKey: 'k' });
    // 外键仍在：删会话级联删消息
    store.delete('11111111-1111-1111-1111-111111111111');
    assert.equal(store.messages('11111111-1111-1111-1111-111111111111').length, 0);
  } finally { store.close(); }
  // 再开一次：幂等（不重复迁移、不报错）
  openStore(dir).close();
});

for (const terminal of ['done', 'error']) {
  test(`/chat claude：多 message 文本累积 → ${terminal} 落库与历史一致`, async (t) => {
    const events = [
      { type: 'assistant', message: { id: 'm1', content: [{ type: 'text', text: '我先看看' }] } },
      { type: 'assistant', message: { id: 'm1', content: [{ type: 'text', text: '目录结构' }] } },
      { type: 'assistant', message: { id: 'm2', content: [{ type: 'tool_use', id: 't1', name: 'Read', input: {} }] } },
      { type: 'assistant', message: { id: 'm3', content: [{ type: 'text', text: '好了，改完了' }] } },
      { type: 'result', subtype: terminal === 'done' ? 'success' : 'error',
        result: terminal === 'done' ? '<system-reminder>[letoy 运行时身份] echo</system-reminder>好了，改完了' : '请求失败',
        duration_ms: 123, total_cost_usd: 0 },
    ];
    process.env.LETOY_CLAUDE_BIN = fakeBin([
      ...events.map((e) => `echo '${JSON.stringify(e)}'`),
      `exit ${terminal === 'done' ? 0 : 1}`,
    ]);
    t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
    const { sock, store } = await startApi(t);
    const lines = await chatLines(sock, { msg: '检查目录' });
    assert.equal(lines.at(-1).event, terminal);
    const full = '我先看看目录结构\n\n好了，改完了';
    assert.deepEqual(lines.filter((e) => e.event === 'text').map((e) => e.text),
      terminal === 'done' ? ['我先看看', '我先看看目录结构', full, full] : ['我先看看', '我先看看目录结构', full]);
    const sid = lines.at(-1).session;
    const messages = store.messages(sid);
    // 协议 12 §2.1：错误行落「正文+\n\n+错误文本」，meta.errorAt 指向错误文本起点
    assert.equal(messages[1].text, terminal === 'done' ? full : `${full}\n\nclaude 请求失败：请求失败`);
    assert.equal(messages[1].status, terminal === 'done' ? 'ok' : 'error');
    const meta = JSON.parse(messages[1].meta);
    assert.equal(meta.durationMs, 123);
    assert.equal(meta.costUsd, 0);
    if (terminal === 'error') {
      assert.equal(meta.errorCode, 'worker_failed');
      assert.equal(meta.errorAt, full.length + 2);
    }
    const history = await json(sock, 'GET', `/sessions/${sid}`);
    assert.equal(history.code, 200);
    assert.deepEqual(history.body.messages, messages);
  });
}

test('/chat claude：result 剥离身份块后校对更完整文本', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `echo '{"type":"assistant","message":{"id":"m1","content":[{"type":"text","text":"你好"}]}}'`,
    `echo '{"type":"result","subtype":"success","result":"<system-reminder>[letoy 运行时身份] echo</system-reminder>你好！"}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const lines = await chatLines(sock, { msg: 'hi' });
  assert.equal(lines.filter((e) => e.event === 'text').at(-1).text, '你好！');
  const message = store.messages(lines.at(-1).session)[1];
  assert.equal(message.text, '你好！');
  assert.ok(JSON.parse(message.meta).durationMs >= 0);
  assert.ok(!Object.hasOwn(JSON.parse(message.meta), 'costUsd'));
});

test('/chat codex：同 item 全量覆盖，跨 item 保留前文', async (t) => {
  process.env.LETOY_CODEX_BIN = fakeBin([
    `echo '{"type":"item.started","item":{"id":"i1","type":"agent_message","text":"先看"}}'`,
    `echo '{"type":"item.updated","item":{"id":"i1","type":"agent_message","text":"先看看目录"}}'`,
    `echo '{"type":"item.completed","item":{"id":"i1","type":"agent_message","text":"先看看目录"}}'`,
    `echo '{"type":"item.completed","item":{"id":"tool","type":"command_execution","status":"completed"}}'`,
    `echo '{"type":"item.completed","item":{"id":"i2","type":"agent_message","text":"改完了"}}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });
  const { sock, store } = await startApi(t);
  const lines = await chatLines(sock, { worker: 'codex', msg: '检查目录' });
  assert.equal(lines.at(-1).event, 'done');
  assert.deepEqual(lines.filter((e) => e.event === 'text').map((e) => e.text),
    ['先看', '先看看目录', '先看看目录', '先看看目录\n\n改完了']);
  const sid = lines.at(-1).session;
  const message = (await json(sock, 'GET', `/sessions/${sid}`)).body.messages[1];
  assert.equal(message.text, '先看看目录\n\n改完了');
  assert.deepEqual(message, store.messages(sid)[1]);
  assert.ok(JSON.parse(message.meta).durationMs >= 0);
});
