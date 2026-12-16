'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { probe, createAuth } = require('../lib/auth.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

function fixture(t) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-auth-test-'));
  const env = { ...process.env };
  process.env.HOME = home;
  process.env.LETOY_STATE_DIR = path.join(home, 'state');
  for (const worker of ['claude', 'codex']) {
    const bin = path.join(home, worker);
    fs.writeFileSync(bin, '#!/bin/sh\nexit 1\n', { mode: 0o755 });
    process.env[`LETOY_${worker.toUpperCase()}_BIN`] = bin;
    fs.mkdirSync(path.join(home, `.${worker}`));
  }
  t.after(() => {
    for (const key of ['HOME', 'LETOY_STATE_DIR', 'LETOY_CLAUDE_BIN', 'LETOY_CODEX_BIN']) {
      if (env[key] === undefined) delete process.env[key]; else process.env[key] = env[key];
    }
    fs.rmSync(home, { recursive: true, force: true });
  });
  return home;
}
function credentials(home, worker, value) {
  const file = path.join(home, worker === 'claude' ? '.claude/.credentials.json' : '.codex/auth.json');
  fs.writeFileSync(file, typeof value === 'string' ? value : JSON.stringify(value));
}
async function api(t) {
  const home = fixture(t);
  const store = openStore(path.join(home, 'state'));
  const server = createApiServer({ store, version: 'test', node: process.version });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  t.after(() => { server.close(); server.closeAllConnections(); store.close(); });
  const request = async (url, body) => {
    const res = await fetch(`http://127.0.0.1:${server.address().port}${url}`, body === undefined ? {} : {
      method: 'POST', body: JSON.stringify(body),
    });
    const raw = await res.text();
    return { status: res.status, body: raw.trim().split('\n').map(JSON.parse) };
  };
  return { home, store, server, request };
}

test('文件探测：缺失、空文件、损坏、有效、过期与刷新凭据', (t) => {
  const home = fixture(t);
  for (const worker of ['claude', 'codex']) {
    assert.equal(probe(worker).state, 'not_logged_in');
    credentials(home, worker, '');
    assert.equal(probe(worker).state, 'not_logged_in');
    credentials(home, worker, '{bad');
    assert.equal(probe(worker).state, 'unknown');
    assert.equal(probe(worker).ready, true);
    credentials(home, worker, worker === 'claude' ? { claudeAiOauth: { accessToken: 'test' } } : { OPENAI_API_KEY: 'test' });
    assert.equal(probe(worker).state, 'ready');
  }
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'test', expiresAt: 1 } });
  assert.equal(probe('claude').state, 'expired');
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'test', expiresAt: 0, refreshToken: ' ' } });
  assert.equal(probe('claude').state, 'expired');
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'test', expiresAt: 1, refreshToken: 'refresh' } });
  fs.writeFileSync(path.join(home, '.claude.json'), JSON.stringify({ oauthAccount: { emailAddress: 'a@b.c' } }));
  assert.equal(probe('claude').account.email, 'a@b.c');
  assert.equal(probe('claude').state, 'ready');
  fs.unlinkSync(path.join(home, '.claude/.credentials.json'));
  fs.mkdirSync(process.env.LETOY_STATE_DIR);
  fs.writeFileSync(path.join(process.env.LETOY_STATE_DIR, 'claude-oauth-token'), 'test');
  assert.equal(probe('claude').state, 'ready');
});

test('JWT 账户、Provider 和 CLI 缺失', (t) => {
  const home = fixture(t);
  const payload = Buffer.from(JSON.stringify({ email: 'a@b.c', 'https://api.openai.com/auth': { chatgpt_plan_type: 'pro' } })).toString('base64url');
  credentials(home, 'codex', { tokens: { access_token: 'test', id_token: `x.${payload}.x` } });
  assert.deepEqual(probe('codex').account, { email: 'a@b.c', plan: 'pro' });
  assert.equal(probe('claude', { provider: { apiKey: 'test' } }).state, 'ready');
  assert.equal(probe('claude', { provider: { apiKey: '' } }).state, 'no_api_key');
  fs.chmodSync(process.env.LETOY_CLAUDE_BIN, 0o644);
  assert.equal(probe('claude', { provider: { apiKey: 'test' } }).state, 'cli_missing');
  fs.unlinkSync(process.env.LETOY_CLAUDE_BIN);
  fs.mkdirSync(process.env.LETOY_CLAUDE_BIN);
  assert.equal(probe('claude').state, 'cli_missing');
});

test('/workers auth 字段与 /chat 两种预检错误，不创建会话', async (t) => {
  const { home, request, store } = await api(t);
  for (const worker of ['claude', 'codex']) {
    const view = async () => (await request('/workers')).body[0].workers.find((w) => w.id === worker).auth;
    assert.equal((await view()).state, 'not_logged_in');
    const r = await request('/chat', { worker, msg: 'hi' });
    assert.equal(r.status, 409);
    assert.equal(r.body[0].error, 'not_logged_in');
    credentials(home, worker, '{bad');
    assert.equal((await view()).state, 'unknown');
    credentials(home, worker, worker === 'claude' ? { claudeAiOauth: { accessToken: 'test' } } : { OPENAI_API_KEY: 'test' });
    assert.equal((await view()).state, 'ready');
  }
  fs.unlinkSync(process.env.LETOY_CLAUDE_BIN);
  const r = await request('/chat', { msg: 'hi' });
  assert.equal(r.status, 503);
  assert.equal(r.body[0].error, 'worker_missing');
  assert.equal(store.stats().sessions, 0);
});

test('CLI 强制复查、60s 缓存、状态变化广播与凭据变动清除反证', async (t) => {
  const home = fixture(t), events = [];
  const auth = createAuth((e) => events.push(e));
  const count = path.join(home, 'count');
  fs.writeFileSync(process.env.LETOY_CLAUDE_BIN, `#!/bin/sh\n[ "$*" = "auth status" ] || exit 9\necho x >> '${count}'\necho '{"email":"a@b.c"}'\n`);
  assert.equal(auth.get('claude').state, 'not_logged_in');
  assert.equal((await auth.force('claude')).method, 'cli');
  assert.equal((await auth.force('claude')).state, 'ready');
  assert.equal(fs.readFileSync(count, 'utf8'), 'x\n');
  assert.equal(events.length, 1);
  assert.equal(events[0].type, 'auth.changed');
  auth.invalidate('claude');
  assert.equal(auth.get('claude').state, 'expired');
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'new' } });
  assert.equal(auth.get('claude').state, 'ready');
  assert.equal((await auth.force('codex')).state, 'not_logged_in');
  fs.writeFileSync(process.env.LETOY_CODEX_BIN, '#!/bin/sh\necho "unknown command" >&2\nexit 2\n');
  const fallback = createAuth(() => {});
  assert.equal((await fallback.force('codex')).method, 'file');
});

test('/chat 运行时 auth 错误通过 /events 广播，随后探测 expired', async (t) => {
  const { home, server, request } = await api(t);
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'test' } });
  fs.writeFileSync(process.env.LETOY_CLAUDE_BIN, '#!/bin/sh\necho "Invalid API key · Please run /login" >&2\nexit 1\n');
  const events = [];
  const req = http.get(`http://127.0.0.1:${server.address().port}/events`);
  t.after(() => req.destroy());
  await new Promise((resolve) => req.on('response', (res) => {
    let buf = '';
    res.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) { events.push(JSON.parse(buf.slice(0, i))); buf = buf.slice(i + 1); }
      resolve();
    });
  }));
  const r = await request('/chat', { msg: 'hi' });
  assert.equal(r.body.at(-1).code, 'not_logged_in');
  assert.equal((await request('/workers')).body[0].workers[0].auth.state, 'expired');
  await new Promise((r) => setImmediate(r));
  assert.ok(events.some((e) => e.type === 'auth.changed' && e.auth.state === 'expired'));
  assert.ok(events.some((e) => e.type === 'chat.error' && e.code === 'not_logged_in'));
});

test('CLI 自检 8s 超时回退文件判定', async (t) => {
  const home = fixture(t);
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'test' } });
  fs.writeFileSync(process.env.LETOY_CLAUDE_BIN, '#!/bin/sh\nexec sleep 30\n');
  const auth = createAuth(() => {});
  const start = Date.now();
  const result = await auth.force('claude');
  assert.equal(result.state, 'ready');
  assert.equal(result.method, 'file');
  assert.ok(Date.now() - start < 12000);
});

test('/workers?probe=1 使用 CLI status，Provider 不被 CLI 未登录状态覆盖', async (t) => {
  const { home, request, store } = await api(t);
  credentials(home, 'claude', { claudeAiOauth: { accessToken: 'test' } });
  const r = await request('/workers?probe=1');
  assert.equal(r.body[0].workers[0].auth.method, 'cli');
  assert.equal(r.body[0].workers[0].auth.state, 'not_logged_in');
  store.createProvider({ name: 'test', worker: 'claude', baseUrl: 'https://example.test', apiKey: 'test' });
  const provider = (await request('/workers?probe=1')).body[0].workers[0].auth;
  assert.equal(provider.mode, 'provider');
  assert.equal(provider.ready, true);
  assert.equal(provider.login.state, 'not_logged_in');
  const failed = await request('/chat', { msg: 'hi' });
  assert.equal(failed.body.at(-1).event, 'error'); // Provider 模式允许启动
});

test('/chat：Provider 认证失败带 auth_failed，切回 CLI 后预检 expired', async (t) => {
  const { request, store } = await api(t);
  for (const worker of ['claude', 'codex']) {
    fs.writeFileSync(process.env[`LETOY_${worker.toUpperCase()}_BIN`], '#!/bin/sh\necho "401 unauthorized" >&2\nexit 1\n');
    store.createProvider({ name: 'test', worker, baseUrl: 'https://example.test', apiKey: 'test' });
    const r = await request('/chat', { worker, msg: 'hi' });
    assert.equal(r.status, 200);
    assert.equal(r.body.at(-1).code, 'auth_failed');
    const auth = (await request('/workers')).body[0].workers.find((w) => w.id === worker).auth;
    assert.equal(auth.state, 'ready');
    assert.equal(auth.login.state, 'expired');
    store.deactivateWorker(worker);
    const blocked = await request('/chat', { worker, msg: 'hi' });
    assert.equal(blocked.status, 409);
    assert.equal(blocked.body[0].error, 'not_logged_in');
  }
});
