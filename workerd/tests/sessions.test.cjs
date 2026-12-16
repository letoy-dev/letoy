'use strict';
// sessions API + /chat 会话语义：letoy 会话 id 对外、adapter resume token
// 只落库。全走真 HTTP over UDS + 临时 SQLite，CLI 用 LETOY_*_BIN 注假。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

function fakeBin(lines) {
  const bin = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-')), 'cli');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

async function startApi(t) {
  loggedInHome(t);
  if (!process.env.LETOY_CLAUDE_BIN) {
    process.env.LETOY_CLAUDE_BIN = fakeBin(['exit 0']);
    t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  }
  if (!process.env.LETOY_CODEX_BIN) {
    process.env.LETOY_CODEX_BIN = fakeBin(['exit 0']);
    t.after(() => { delete process.env.LETOY_CODEX_BIN; });
  }
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-sess-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  return { sock, store };
}

/** 普通 JSON 请求（sessions 族）；/chat 的 ndjson 流另走 chatLines */
function json(sock, method, pathname, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const req = http.request(
      {
        socketPath: sock, method, path: pathname,
        headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {},
      },
      (res) => {
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve({ code: res.statusCode, body: raw ? JSON.parse(raw) : null }));
      },
    );
    req.on('error', reject);
    req.end(payload);
  });
}

async function chatLines(sock, body, onStart = () => {}) {
  const payload = JSON.stringify(body);
  return await new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, method: 'POST', path: '/chat', headers: { 'Content-Length': Buffer.byteLength(payload) } },
      (res) => {
        assert.equal(res.statusCode, 200);
        onStart();
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve(raw.trim().split('\n').map((l) => JSON.parse(l))));
      },
    );
    req.on('error', reject);
    req.end(payload);
  });
}

test('sessions CRUD：create/list/detail/delete + worker 过滤', async (t) => {
  const { sock } = await startApi(t);
  const created = await json(sock, 'POST', '/sessions', { worker: 'claude' });
  assert.equal(created.code, 200);
  assert.equal(created.body.session.worker, 'claude');
  const id = created.body.session.id;
  assert.match(id, /^[0-9a-f-]{36}$/);

  await json(sock, 'POST', '/sessions', { worker: 'codex' });
  const list = await json(sock, 'GET', '/sessions?worker=claude');
  assert.equal(list.code, 200);
  assert.deepEqual(list.body.sessions.map((s) => s.id), [id]);
  assert.equal(list.body.sessions[0].messages, 0);

  const detail = await json(sock, 'GET', `/sessions/${id}`);
  assert.equal(detail.code, 200);
  assert.deepEqual(detail.body.messages, []);

  assert.equal((await json(sock, 'GET', '/sessions?worker=nope')).code, 400);
  assert.equal((await json(sock, 'GET', `/sessions/${id}`)).code, 200);
  assert.equal((await json(sock, 'DELETE', `/sessions/${id}`)).code, 200);
  assert.equal((await json(sock, 'GET', `/sessions/${id}`)).code, 404);
});

test('/chat 用 letoy 会话 id 续轮：worker token 只在库内 resume', async (t) => {
  const { sock, store } = await startApi(t);
  const bin = fakeBin([
    `case "$*" in`,
    `  *"--resume w-first"*) echo '{"type":"result","subtype":"success","session_id":"w-second","result":"第二轮"}' ;;`,
    `  *) echo '{"type":"system","subtype":"init","session_id":"w-first"}'; echo '{"type":"result","subtype":"success","session_id":"w-first","result":"第一轮"}' ;;`,
    `esac`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });

  const first = await chatLines(sock, { msg: '第一句', worker: 'claude' });
  const id = first[0].session;
  assert.equal(first.at(-1).event, 'done');
  assert.equal(first.at(-1).session, id);

  const second = await chatLines(sock, { msg: '第二句', worker: 'claude', session: id });
  assert.equal(second.at(-1).event, 'done');
  assert.equal(second.at(-1).session, id); // 还是同一个 letoy 会话
  assert.equal(store.workerSession(id), 'w-second');
  assert.equal(store.get(id).title, '第一句');
  const msgs = store.messages(id).map((m) => `${m.role}:${m.text}`);
  assert.deepEqual(msgs, ['user:第一句', 'assistant:第一轮', 'user:第二句', 'assistant:第二轮']);
});

test('/chat 会话错误分支：unknown / worker_mismatch / 错误也落历史', async (t) => {
  const { sock, store } = await startApi(t);
  assert.equal((await chatErr(sock, { msg: 'hi', session: '0'.repeat(32) + '----' })).code, 404);

  const made = await json(sock, 'POST', '/sessions', { worker: 'claude' });
  const id = made.body.session.id;
  assert.equal((await json(sock, 'POST', '/chat', { msg: 'hi', session: id, worker: 'codex' })).code, 409);

  const bin = fakeBin([`echo 未登录 >&2`, `exit 2`]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const lines = await chatLines(sock, { msg: '登录前问一句', session: id });
  assert.equal(lines.at(-1).event, 'error');
  assert.equal(lines.at(-1).session, id);
  assert.ok(store.messages(id).at(-1).text.includes('未登录'));
});

test('/chat 客户端早退：照常落库，UDS 服务还能接下一单', async (t) => {
  const { sock, store } = await startApi(t);
  const bin = fakeBin([
    'sleep 0.2',
    `echo '{"type":"result","subtype":"success","session_id":"w-dis","result":"断线后的回复"}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });

  await new Promise((resolve) => {
    const payload = JSON.stringify({ msg: '早退', worker: 'claude' });
    const req = http.request(
      { socketPath: sock, method: 'POST', path: '/chat', headers: { 'Content-Length': Buffer.byteLength(payload) } },
      (res) => {
        res.once('data', () => req.destroy()); // start 事件一到就拔线
        res.on('error', () => {});
      },
    );
    req.on('error', () => {});
    req.end(payload, resolve);
  });
  const deadline = Date.now() + 10000;
  while (!store.list('claude').some((row) => store.workerSession(row.id) === 'w-dis')) {
    if (Date.now() > deadline) throw new Error('CLI 未完成');
    await new Promise((r) => setTimeout(r, 10));
  }

  const health = await json(sock, 'GET', '/health');
  assert.equal(health.code, 200);
  const [row] = store.list('claude');
  assert.equal(store.workerSession(row.id), 'w-dis');
  assert.deepEqual(store.messages(row.id).map((m) => m.role), ['user', 'assistant']);
});

/** /chat 错误码（非 200）在流式协议外走普通 JSON 响应 */
function chatErr(sock, body) {
  const payload = JSON.stringify(body);
  return new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, method: 'POST', path: '/chat', headers: { 'Content-Length': Buffer.byteLength(payload) } },
      (res) => {
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve({ code: res.statusCode, body: JSON.parse(raw) }));
      },
    );
    req.on('error', reject);
    req.end(payload);
  });
}

test('OTA reserves a quiet window before shutdown, including for new CLI sessions', async (t) => {
  const { sock } = await startApi(t);
  const result = await json(sock, 'POST', '/runtime/prepare-update', {});
  assert.equal(result.body.ready, true);
  const blocked = await chatErr(sock, { msg: 'new task', worker: 'claude' });
  assert.equal(blocked.code, 409);
  assert.equal(blocked.body.error, 'runtime_updating');
});

test('/chat 同会话并发轮 409 session_busy，别的会话不受影响', async (t) => {
  const { sock } = await startApi(t);
  // 建一个会话（fake CLI 立即成功返回，拿到 letoy id）
  const quick = fakeBin([`echo '{"type":"result","subtype":"success","session_id":"w1","result":"ok"}'`]);
  process.env.LETOY_CLAUDE_BIN = quick;
  const first = await chatLines(sock, { msg: '占位', worker: 'claude' });
  const id = first[0].session;

  // 换成卡 5 秒不退出的假 CLI，发起一轮但不等它（占住会话）
  const holder = fakeBin(['sleep 5']);
  process.env.LETOY_CLAUDE_BIN = holder;
  let markStarted;
  const started = new Promise((resolve) => { markStarted = resolve; });
  const slowStream = chatLines(sock, { msg: '占住', worker: 'claude', session: id }, markStarted);
  slowStream.catch(() => {}); // 客户端侧后面会拔线/超时，不让 unhandled
  await Promise.race([started, slowStream]);

  assert.equal((await json(sock, 'POST', '/runtime/prepare-update', {})).code, 409);
  // 同会话第二辆 → 409 session_busy
  const busy = await chatErr(sock, { msg: '插队', worker: 'claude', session: id });
  assert.equal(busy.code, 409);
  assert.equal(busy.body.error, 'session_busy');

  // 别的会话不受影响
  process.env.LETOY_CLAUDE_BIN = quick;
  const other = await chatLines(sock, { msg: '别家', worker: 'claude' });
  assert.equal(other.at(-1).event, 'done');

  // 占住轮结束（杀客户端不算——要等假 CLI 进程退出才 finally 释放）；直接等 sleep 到点
  await slowStream;
  const after = await chatLines(sock, { msg: '再试', worker: 'claude', session: id });
  assert.equal(after.at(-1).event, 'done'); // in-flight 已释放（此时 fake 已换回 quick）
  const retry = await chatLines(sock, { msg: '还会忙吗', worker: 'claude', session: id });
  assert.equal(retry.at(-1).event, 'done'); // in-flight 已释放
});

test('每条消息落库都推会话 updatedMs（App 靠它发现别的客户端写过会话，出错/打断的轮也算）', async (t) => {
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  t.after(() => store.close());
  const row = store.create('claude', os.tmpdir());
  const t0 = store.get(row.id).updatedMs;
  await new Promise((r) => setTimeout(r, 5));
  store.append(row.id, 'user', '你好');
  const t1 = store.get(row.id).updatedMs;
  assert.ok(t1 > t0, '用户消息落库即推进');
  await new Promise((r) => setTimeout(r, 5));
  store.append(row.id, 'assistant', '', null, null, { status: 'stopped' });
  store.finish(row.id, null, ''); // 打断的轮：finish 不写 worker_session/标题，原来就推不动
  assert.ok(store.get(row.id).updatedMs > t1, '打断落库也推进');
});
