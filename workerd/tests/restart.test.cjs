'use strict';
// 启动对账：模拟运行时退出前留下的用户消息和 detached 进程组。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { openStore } = require('../lib/store.cjs');
const { createApiServer } = require('../lib/api.cjs');

function stateDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-restart-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

test('启动对账：未回复轮补中断状态，保留续聊句柄且可重试，重复启动不重复补', async (t) => {
  loggedInHome(t);
  const dir = stateDir(t);
  const old = openStore(dir);
  const pending = old.create('claude').id;
  old.append(pending, 'user', '还没回复');
  old.finish(pending, 'resume-old', '标题');
  const done = old.create('codex').id;
  old.append(done, 'user', '已经回复');
  old.append(done, 'assistant', '完成');
  const empty = old.create('claude').id;
  old.close();
  const store = openStore(dir);
  t.after(() => store.close());
  const server = createApiServer({ store });
  const messages = store.messages(pending);
  assert.deepEqual(messages.map((m) => m.role), ['user', 'assistant']);
  assert.equal(messages[1].text, '已中断（运行时重启）');
  assert.deepEqual(JSON.parse(messages[1].meta), { status: 'interrupted', reason: 'runtime_restart', errorCode: 'runtime_restart', errorAt: 0 });
  assert.equal(store.workerSession(pending), 'resume-old');
  assert.equal(store.messages(done).length, 2);
  assert.equal(store.messages(empty).length, 0);
  store.reconcileInflight();
  assert.equal(store.messages(pending).length, 2);
  const bin = path.join(dir, 'claude-fake');
  fs.writeFileSync(bin, `#!/bin/sh\ncat >/dev/null\necho '{"type":"result","subtype":"success","session_id":"resume-old","result":"正常回复"}'\n`, { mode: 0o755 });
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; server.close(); });
  const sock = path.join(dir, 'api.sock');
  await new Promise((r) => server.listen(sock, r));
  const result = await new Promise((resolve, reject) => {
    const req = http.request({ socketPath: sock, method: 'POST', path: '/chat' }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, raw }));
    });
    req.on('error', reject);
    req.end(JSON.stringify({ session: pending, msg: '重试' }));
  });
  assert.equal(result.code, 200);
  assert.equal(JSON.parse(result.raw.trim().split('\n').at(-1)).event, 'done');
  assert.equal(store.messages(pending).at(-1).text, '正常回复');
});

test('启动对账：读取 inflight.json 并杀残留进程组，正常收尾清掉记录', async (t) => {
  const dir = stateDir(t);
  const old = openStore(dir);
  const child = spawn('/bin/sh', ['-c', 'sleep 30 & wait'], { detached: true, stdio: 'ignore' });
  t.after(() => { try { process.kill(-child.pid, 'SIGKILL'); } catch {} });
  await once(child, 'spawn');
  const exited = once(child, 'exit');
  old.trackProcess('session', child.pid);
  const file = path.join(dir, 'inflight.json');
  assert.deepEqual(JSON.parse(fs.readFileSync(file, 'utf8')), [{ session: 'session', pgid: child.pid }]);
  old.close();
  const store = openStore(dir);
  t.after(() => store.close());
  store.reconcileInflight();
  const [code, signal] = await exited;
  assert.equal(code, null);
  assert.equal(signal, 'SIGKILL');
  assert.deepEqual(JSON.parse(fs.readFileSync(file, 'utf8')), []);
  store.trackProcess('finished', 99999999);
  store.clearProcesses('finished');
  assert.deepEqual(JSON.parse(fs.readFileSync(file, 'utf8')), []);
  store.reconcileInflight();
});
