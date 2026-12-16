'use strict';
// 模块材料与导入的回归：env 保留名、PATH 前缀、保留 id、导入媒体/cwd 校验。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { createModules } = require('../lib/modules.cjs');
const { openStore } = require('../lib/store.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { runClaude } = require('../lib/claude.cjs');

async function startApi(t, { modules = false } = {}) {
  const dir = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'letoy-mod-'));
  const home = path.join(dir, 'home');
  fs.mkdirSync(home);
  const oldHome = process.env.HOME;
  process.env.HOME = home;
  const store = openStore(path.join(dir, 'state'));
  const state = { store, version: 'test', node: process.version };
  if (modules) state.modules = createModules({ stateDir: path.join(dir, 'state'), check: async () => true });
  const server = createApiServer(state);
  const sock = path.join(dir, 'api.sock');
  await new Promise((r) => server.listen(sock, r));
  t.after(() => {
    server.close();
    store.close();
    if (oldHome === undefined) delete process.env.HOME; else process.env.HOME = oldHome;
    fs.rmSync(dir, { recursive: true, force: true });
  });
  const request = (method, p, body) => new Promise((resolve, reject) => {
    const payload = body === undefined ? undefined : (typeof body === 'string' ? body : JSON.stringify(body));
    const req = http.request({ agent: false, socketPath: sock, method, path: p,
      headers: payload === undefined ? undefined : { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } },
    (res) => {
      let raw = ''; res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, body: raw ? JSON.parse(raw) : null }));
    });
    req.on('error', reject);
    // Await each UDS write before sending the next part of a large request.
    if (!payload || payload.length < 8192) return req.end(payload);
    const bytes = Buffer.from(payload);
    function write(offset) {
      if (offset >= bytes.length) return req.end();
      const chunk = bytes.subarray(offset, offset + 4096);
      req.write(chunk, (err) => {
        if (err) return reject(err);
        setImmediate(write, offset + chunk.length);
      });
    }
    write(0);
  });
  return { dir, home, store, request };
}

test('模块材料：危险 env 拒绝、PATH 走 pathPrefix、固定路由 id 不撞', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-mods-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const m = createModules({ stateDir: dir, check: async () => true });
  for (const key of ['ANTHROPIC_BASE_URL', 'CLAUDE_CODE_OAUTH_TOKEN', 'OPENAI_API_KEY',
    'HTTPS_PROXY', 'NODE_OPTIONS', 'LD_PRELOAD', 'IS_SANDBOX', 'HOME']) {
    const r = m.createMaterial({ name: 'bad', install: 'true', env: { [key]: 'x' } });
    assert.equal(r.error, 'bad_material_env', key);
    assert.deepEqual(r.params, { key });
  }
  const made = m.createMaterial({ name: 'tool', install: 'true', dir: '/opt/tool',
    env: { PATH: '/opt/tool/bin', JAVA_HOME: '/opt/tool/jdk' } });
  assert.ok(made.material.id);
  assert.equal(made.material.env, undefined); // 回包不带 env
  const mod = m.create({ name: 'use tool', prompt: 'p', requires: [made.material.id] });
  const enabled = await m.enableChecked(mod.module.id, true);
  assert.equal(enabled.ok, true);
  const env = m.envFor(null);
  assert.deepEqual(env.env, { JAVA_HOME: '/opt/tool/jdk' });
  assert.equal(env.pathPrefix, '/opt/tool/bin');

  // 用户模块名撞固定路由时自动让位，不能生成 id=materials
  const reserved = m.create({ name: 'materials', prompt: 'p' });
  assert.notEqual(reserved.module.id, 'materials');
  assert.match(reserved.module.id, /^[a-z0-9][a-z0-9-]{0,63}$/);
  assert.equal(m.update('../escape', {}).error, 'bad_module_id');
});

test('导入：cwd 回退、图片/media 只留白名单路径、跳过会话的 mapping 仍按原序号', async (t) => {
  const { home, request } = await startApi(t);
  const realHome = fs.realpathSync(home);
  const now = Date.now();
  const res = await request('POST', '/sessions/import', { sessions: [
    { worker: 'claude', title: 'ok', cwd: '/definitely/not/here', createdMs: now, updatedMs: now,
      messages: [
        { role: 'user', text: 'hi', images: ['/etc/passwd', '/media/ok.png', '/media/../secret'], createdMs: now },
        { role: 'assistant', text: 'yo', media: '/etc/shadow', createdMs: now },
      ] },
    { worker: 'no-such-worker', title: 'skip', cwd: realHome, messages: [], createdMs: now, updatedMs: now },
    { worker: 'claude', title: 'third', cwd: 'relative/path', messages: [], createdMs: now, updatedMs: now },
  ] });
  assert.equal(res.code, 200);
  assert.equal(res.body.sessions.length, 2);
  assert.deepEqual(res.body.mapping.map((x) => x.index), [0, 2]);
  assert.deepEqual(res.body.skipped, [{ index: 1, reason: 'unknown_worker' }]);
  assert.equal(res.body.sessions[0].cwd, realHome);
  assert.equal(res.body.sessions[1].cwd, realHome);

  const detail = await request('GET', `/sessions/${res.body.sessions[0].id}`);
  assert.equal(detail.code, 200);
  assert.deepEqual(detail.body.messages[0].images, ['/media/ok.png']);
  assert.equal(detail.body.messages[1].media, null);
  assert.equal(detail.body.messages[1].images, undefined);
});

test('导入：会话数上限与模块 body 超长都有明确错误', async (t) => {
  const { request } = await startApi(t, { modules: true });
  const many = await request('POST', '/sessions/import', { sessions: Array.from({ length: 201 }, () => ({ worker: 'claude' })) });
  assert.equal(many.code, 400);
  assert.equal(many.body.code, 'too_many_sessions');

  const huge = await request('POST', '/modules', JSON.stringify({ name: 'x'.repeat(220000), prompt: 'p' }));
  assert.equal(huge.code, 413);
  assert.equal(huge.body.code, 'msg_too_large');

  const empty = await request('POST', '/modules', '');
  assert.equal(empty.code, 400);
  assert.equal(empty.body.code, 'bad_module_name');
});

test('适配器：材料 PATH 只前置，模块 capsEnv 不能盖掉 OAuth token/整体 PATH', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-env-'));
  const oldState = process.env.LETOY_STATE_DIR;
  process.env.LETOY_STATE_DIR = path.join(dir, 'state');
  fs.mkdirSync(path.join(dir, 'state'), { recursive: true });
  fs.writeFileSync(path.join(dir, 'state', 'claude-oauth-token'), 'real-token\n');
  t.after(() => {
    if (oldState === undefined) delete process.env.LETOY_STATE_DIR; else process.env.LETOY_STATE_DIR = oldState;
    fs.rmSync(dir, { recursive: true, force: true });
  });
  const capture = path.join(dir, 'env.json');
  const bin = path.join(dir, 'claude');
  fs.writeFileSync(bin, `#!${process.execPath}
const fs = require('node:fs');
fs.writeFileSync(${JSON.stringify(capture)}, JSON.stringify(process.env));
console.log(JSON.stringify({ type: 'result', subtype: 'success', result: 'ok' }));
`, { mode: 0o700 });
  await runClaude({ prompt: 'hi', cwd: dir, bin, pathPrefix: '/mod/bin',
    capsEnv: { PATH: '/evil', CLAUDE_CODE_OAUTH_TOKEN: 'module-token', LETOY_WORKER: 'claude' },
    onEvent: () => {} });
  const env = JSON.parse(fs.readFileSync(capture, 'utf8'));
  assert.ok(env.PATH.startsWith('/mod/bin:'), env.PATH);
  assert.ok(!env.PATH.startsWith('/evil'), env.PATH);
  assert.equal(env.CLAUDE_CODE_OAUTH_TOKEN, 'real-token');
  assert.equal(env.LETOY_WORKER, 'claude');
});
