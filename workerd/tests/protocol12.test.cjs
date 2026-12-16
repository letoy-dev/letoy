'use strict';
// 协议 12 集成：真实 HTTP/SQLite + 假 CLI，不访问外部服务。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { openStore } = require('../lib/store.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { loggedInHome } = require('./auth-fixture.cjs');
const { MESSAGES, EN, errorInfo, errorResponse, interpolate } = require('../lib/errors.cjs');
const until = async (fn) => {
  const end = Date.now() + 10000;
  while (!fn()) { if (Date.now() > end) throw new Error('等待超时'); await new Promise((r) => setTimeout(r, 10)); }
};
async function start(t) {
  loggedInHome(t);
  const dir = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'letoy-v12-'));
  const bin = path.join(dir, 'claude');
  const scenario = path.join(dir, 'scenario.json');
  const capture = path.join(dir, 'input.json');
  fs.writeFileSync(bin, `#!${process.execPath}\nconst fs = require('node:fs');
let input = ''; process.stdin.setEncoding('utf8'); process.stdin.on('data', (d) => input += d);
process.stdin.on('end', () => {
  fs.writeFileSync(${JSON.stringify(capture)}, input);
  const s = JSON.parse(fs.readFileSync(${JSON.stringify(scenario)}, 'utf8'));
  for (const e of s.events) console.log(JSON.stringify(e));
  if (s.wait) setTimeout(() => process.exit(s.exit || 0), 60000);
  else process.exitCode = s.exit || 0;
});\n`, { mode: 0o700 });
  process.env.LETOY_CLAUDE_BIN = bin;
  const oldProjects = process.env.LETOY_PROJECTS;
  process.env.LETOY_PROJECTS = path.join(dir, 'projects');
  const store = openStore(path.join(dir, 'state'));
  const server = createApiServer({ store, version: '0.22.0', node: process.version });
  const sock = path.join(dir, 'api.sock');
  await new Promise((r) => server.listen(sock, r));
  const feeds = [];
  t.after(() => {
    for (const req of feeds) req.destroy();
    server.close(); store.close(); delete process.env.LETOY_CLAUDE_BIN;
    if (oldProjects === undefined) delete process.env.LETOY_PROJECTS; else process.env.LETOY_PROJECTS = oldProjects;
    fs.rmSync(dir, { recursive: true, force: true });
  });
  const request = (method, p, body) => new Promise((resolve, reject) => {
    const req = http.request({ socketPath: sock, method, path: p }, (res) => {
      let raw = ''; res.on('data', (d) => raw += d);
      res.on('end', () => resolve({ code: res.statusCode, body: res.headers['content-type'] === 'application/x-ndjson'
        ? raw.trim().split('\n').filter(Boolean).map(JSON.parse) : JSON.parse(raw) }));
    });
    req.on('error', reject); req.end(body === undefined ? undefined : JSON.stringify(body));
  });
  const feed = () => new Promise((resolve, reject) => {
    const events = [];
    const req = http.get({ socketPath: sock, path: '/events' }, (res) => {
      let raw = ''; res.on('data', (d) => {
        raw += d; let i;
        while ((i = raw.indexOf('\n')) >= 0) { events.push(JSON.parse(raw.slice(0, i))); raw = raw.slice(i + 1); }
        resolve(events);
      });
    });
    req.on('error', reject); feeds.push(req);
  });
  const set = (events, extra = {}) => fs.writeFileSync(scenario, JSON.stringify({ events, ...extra }));
  set([{ type: 'result', subtype: 'success', result: 'ok' }]);
  return { dir, request, feed, store, set, capture };
}
const text = (id, value) => ({ type: 'assistant', message: { id, content: [{ type: 'text', text: value }] } });
const tool = { type: 'assistant', message: { id: 'm-tool', content: [{ type: 'tool_use', id: 't1', name: 'Bash', input: { command: 'ls' } }] } };

test('step 流、广播、denied/done.denials、落库、历史及 inflight 清理一致', async (t) => {
  const { request, feed, set, store } = await start(t);
  const events = await feed();
  set([text('m1', '我先看看'), tool,
    { type: 'user', message: { content: [{ type: 'tool_result', tool_use_id: 't1', is_error: true, content: 'denied' }] } },
    text('m2', '完成'), { type: 'result', subtype: 'success', result: '完成', permission_denials: [{ tool_use_id: 't1' }] }]);
  const r = await request('POST', '/chat', { msg: 'test' });
  assert.equal(r.code, 200);
  const steps = r.body.filter((e) => e.event === 'step').map((e) => e.step);
  assert.deepEqual(steps.map((s) => s.id), ['m1', 't1', 't1', 'm2', 't1']);
  assert.equal(steps.at(-1).denied, true); assert.equal(r.body.at(-1).denials, 1);
  assert.equal(r.body[0].permissionMode, 'full');
  const sid = r.body[0].session;
  const m = store.messages(sid)[1]; assert.equal(m.text, '我先看看\n\n完成'); assert.equal(m.status, 'ok');
  assert.deepEqual(m.steps.map((s) => s.seq), [0, 1, 2]); assert.equal(m.steps[1].denied, true);
  assert.equal(JSON.parse(m.meta).denials, 1);
  assert.deepEqual((await request('GET', `/sessions/${sid}`)).body.messages[1], m);
  await until(() => events.some((e) => e.type === 'chat.done'));
  assert.deepEqual(events.filter((e) => e.type === 'chat.step').map((e) => e.step), steps);
  const hello = await feed(); assert.deepEqual(hello[0].inflight, []);
});

for (const hasText of [true, false]) test(`停止 ${hasText ? '有正文' : '无正文'}：hello 快照带 steps/text，收口落 stopped，可重试且不追加 user`, async (t) => {
  const { request, feed, store, set, capture } = await start(t);
  const events = await feed();
  set([...(hasText ? [text('m1', '前文')] : []), tool], { wait: true });
  const pending = request('POST', '/chat', { msg: '原始问题' });
  await until(() => events.some((e) => e.type === 'chat.step' && e.step.id === 't1'));
  const snapshot = (await feed())[0].inflight[0];
  assert.equal(snapshot.text, hasText ? '前文' : ''); assert.equal(snapshot.steps.at(-1).status, 'running');
  const sid = snapshot.session;
  await request('POST', '/stop', { session: sid });
  const stopped = await pending; assert.equal(stopped.body.at(-1).event, 'stopped');
  const m = store.messages(sid)[1]; assert.equal(m.text, hasText ? '前文' : ''); assert.equal(m.status, 'stopped');
  assert.equal(m.steps.at(-1).detail.output, '已中断');
  set([{ type: 'result', subtype: 'success', result: 'retry ok' }]);
  const retry = await request('POST', '/chat', { session: sid, worker: 'claude', retry: true });
  assert.equal(retry.body.at(-1).event, 'done');
  const history = store.messages(sid); assert.deepEqual(history.map((x) => x.role), ['user', 'assistant', 'assistant']);
  assert.equal(history[1].status, 'stopped'); assert.equal(history[2].text, 'retry ok');
  assert.equal(JSON.parse(fs.readFileSync(capture, 'utf8')).message.content[0].text.startsWith('原始问题\n'), true);
  const again = await request('POST', '/chat', { session: sid, retry: true });
  assert.equal(again.code, 409); assert.equal(again.body.code, 'not_retryable'); assert.equal(store.messages(sid).length, 3);
});

test('错误：正文+错误，errorAt 精确定位，meta 带 code；失败行保留', async (t) => {
  const { request, store, set } = await start(t);
  set([text('m1', '已出正文'), tool, { type: 'result', subtype: 'error', result: 'broken' }], { exit: 1 });
  const r = await request('POST', '/chat', { msg: 'question' });
  const end = r.body.at(-1), sid = end.session;
  assert.equal(end.event, 'error'); assert.ok(EN[end.code]); assert.equal(typeof end.params, 'object');
  const m = store.messages(sid)[1], meta = JSON.parse(m.meta);
  assert.equal(m.status, 'error'); assert.equal(meta.errorCode, end.code); assert.equal(meta.errorAt, end.errorAt);
  assert.equal(m.text, '已出正文\n\n' + end.message); assert.equal(m.text.slice(meta.errorAt), end.message);
  assert.equal(m.steps.at(-1).detail.output, '未完成');
  set([{ type: 'result', subtype: 'success', result: 'ok' }]);
  await request('POST', '/chat', { session: sid, retry: true });
  assert.equal(store.messages(sid).length, 3); assert.deepEqual(store.messages(sid)[1], m);
});

test('重试严格校验最后两行，不接受成功、孤立 user、空历史或缺 session', async (t) => {
  const { request, store, dir } = await start(t);
  for (const roles of [[], [['user', 'q']], [['user', 'q'], ['assistant', 'ok']], [['assistant', 'e']]]) {
    const sid = store.create('claude', dir).id;
    for (const [role, value] of roles) store.append(sid, role, value);
    const r = await request('POST', '/chat', { session: sid, retry: true });
    assert.equal(r.code, 409); assert.equal(r.body.code, 'not_retryable'); assert.equal(store.messages(sid).length, roles.length);
  }
  assert.equal((await request('POST', '/chat', { retry: true })).body.code, 'not_retryable');
});

test('连续失败后可多次重试，不因两条 assistant(error) 锁死 409', async (t) => {
  const { request, store, set } = await start(t);
  set([{ type: 'result', subtype: 'error', result: 'boom1' }], { exit: 1 });
  const r1 = await request('POST', '/chat', { msg: '连错重试' });
  const sid = r1.body.at(-1).session;
  assert.equal(r1.body.at(-1).event, 'error');
  set([{ type: 'result', subtype: 'error', result: 'boom2' }], { exit: 1 });
  const r2 = await request('POST', '/chat', { session: sid, worker: 'claude', retry: true });
  assert.equal(r2.code, 200);
  assert.equal(r2.body.at(-1).event, 'error');
  set([{ type: 'result', subtype: 'success', result: 'third time ok' }]);
  const r3 = await request('POST', '/chat', { session: sid, worker: 'claude', retry: true });
  assert.equal(r3.code, 200);
  assert.equal(r3.body.at(-1).event, 'done');
  const history = store.messages(sid);
  assert.deepEqual(history.map((m) => [m.role, m.status]), [
    ['user', null], ['assistant', 'error'], ['assistant', 'error'], ['assistant', 'ok'],
  ]);
  assert.equal(history.at(-1).text, 'third time ok');
  // 成功后再次重试仍被拒
  const r4 = await request('POST', '/chat', { session: sid, worker: 'claude', retry: true });
  assert.equal(r4.code, 409);
  assert.equal(r4.body.code, 'not_retryable');
});

test('cwd：realpath 同目录、missing 不 spawn、不写历史、恢复后仍可用；GET 双过滤', async (t) => {
  const { request, store, dir, capture } = await start(t);
  const project = path.join(dir, 'project'), link = path.join(dir, 'link'); fs.mkdirSync(project); fs.symlinkSync(project, link);
  const sid = (await request('POST', '/sessions', { worker: 'claude', cwd: link })).body.session.id;
  assert.equal(store.get(sid).cwd, project);
  assert.equal((await request('POST', '/chat', { session: sid, cwd: link, msg: 'hi' })).body.at(-1).event, 'done');
  fs.rmSync(capture); const count = store.messages(sid).length;
  fs.rmdirSync(project);
  const missing = await request('POST', '/chat', { session: sid, msg: 'hi' });
  assert.equal(missing.code, 409); assert.equal(missing.body.code, 'cwd_missing'); assert.equal(missing.body.params.cwd, project);
  assert.equal(store.messages(sid).length, count); assert.equal(fs.existsSync(capture), false); assert.equal(store.get(sid).cwd, project);
  fs.mkdirSync(project);
  const list = await request('GET', `/sessions?worker=claude&cwd=${encodeURIComponent(link)}`);
  assert.equal(list.body.total, 1); assert.equal(list.body.sessions[0].id, sid);
  assert.equal((await request('GET', `/sessions?worker=codex&cwd=${encodeURIComponent(link)}`)).body.total, 0);
  assert.equal((await request('POST', '/chat', { session: sid, msg: 'hi' })).body.at(-1).event, 'done');
});

test('projects：一级目录并入其他 cwd、git 标记、会话计数、排序、名称和路径穿越校验', async (t) => {
  const { request, dir, store } = await start(t);
  const root = process.env.LETOY_PROJECTS;
  const initial = await request('GET', '/projects'); assert.equal(initial.body.root, root);
  const added = await request('POST', '/projects', { name: 'demo-1' }); assert.equal(added.code, 200);
  const project = added.body.project; assert.equal(project.path, path.join(root, 'demo-1')); assert.equal(project.sessions, 0);
  fs.mkdirSync(path.join(project.path, '.git'));
  store.create('claude', project.path); store.create('codex', project.path); store.create('claude', dir);
  const all = (await request('GET', '/projects')).body.projects;
  const p = all.find((x) => x.path === project.path); assert.equal(p.sessions, 2); assert.equal(p.git, true);
  assert.ok(all.some((x) => x.path === dir)); assert.ok(all.every((x, i) => !i || all[i - 1].updatedMs >= x.updatedMs));
  for (const name of ['.', '..', '../escape', '/abs', '', '中', 'a'.repeat(65)]) assert.equal((await request('POST', '/projects', { name })).body.code, 'bad_project_name');
  assert.equal((await request('POST', '/projects', { name: 'demo-1' })).body.code, 'project_exists');
});

test('权限选择：codex 不支持 acceptEdits，校验在任何选择写入之前，旧 PUT 路由取消', async (t) => {
  const { request, store } = await start(t);
  const before = store.selection('codex');
  const bad = await request('POST', '/workers/codex/selection', { permissionMode: 'acceptEdits', model: 'changed' });
  assert.equal(bad.code, 400); assert.equal(bad.body.code, 'bad_permission_mode'); assert.deepEqual(bad.body.params, {});
  assert.deepEqual(store.selection('codex'), before);
  assert.equal((await request('PUT', '/workers/claude', { permissionMode: 'readonly' })).code, 404);
  const workers = (await request('GET', '/workers')).body.workers;
  assert.deepEqual(workers.find((w) => w.id === 'codex').permissionModes, ['full', 'readonly']);
});

test('HTTP 错误和 login job 错误结构一致，所有目录 code 都有可插值英文', async (t) => {
  const { request } = await start(t);
  for (const [method, p, body] of [['GET', '/nope'], ['POST', '/chat', {}], ['POST', '/login/start', { worker: 'missing' }], ['POST', '/workers/claude/selection', { permissionMode: 'bad' }]]) {
    const r = await request(method, p, body); assert.ok(r.code >= 400); assert.ok(EN[r.body.code]); assert.equal(typeof r.body.params, 'object'); assert.equal(typeof r.body.message, 'string');
  }
  const large = await request('POST', '/chat', { msg: 'x'.repeat(270 * 1024) });
  assert.equal(large.code, 413); assert.equal(large.body.code, 'msg_too_large'); assert.deepEqual(large.body.params, {});
  for (const body of [null, [], 1]) {
    const invalid = await request('POST', '/stop', body);
    assert.equal(invalid.code, 400); assert.equal(invalid.body.code, 'bad_json');
  }
  for (const [code, pair] of Object.entries(MESSAGES)) {
    assert.equal(EN[code], pair[1]);
    const params = Object.fromEntries([...pair[1].matchAll(/\{(\w+)\}/g)].map((m) => [m[1], 'sample']));
    assert.ok(!/[\u4e00-\u9fff]/.test(EN[code])); assert.ok(!/\{\w+\}/.test(interpolate(EN[code], params)));
    assert.deepEqual(errorInfo(code, params).params, params);
  }
  assert.equal(errorResponse({ error: 'raw system failure' }).code, 'internal_error');
  for (const file of fs.readdirSync(path.join(__dirname, '../lib')).filter((f) => f.endsWith('.cjs') && f !== 'errors.cjs')) {
    const source = fs.readFileSync(path.join(__dirname, '../lib', file), 'utf8');
    for (const match of source.matchAll(/(?:error:\s*|err:\s*|appError\(|errorInfo\(|failure\(\d+,\s*)'([a-z_]+)'/g)) {
      assert.ok(EN[match[1]], `${file}: ${match[1]} 缺少英文映射`);
    }
  }
});
