'use strict';
// 权限、目录、消息终态、重命名与无密钥端点的端到端回归。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { DatabaseSync } = require('node:sqlite');
const { runClaude } = require('../lib/claude.cjs');
const { runCodex } = require('../lib/codex.cjs');
const { claudeEnv, codexEnv, codexArgs } = require('../lib/provider.cjs');
const { openStore } = require('../lib/store.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { loggedInHome } = require('./auth-fixture.cjs');

const until = async (cond) => {
  const end = Date.now() + 10000;
  while (!cond()) {
    if (Date.now() > end) throw new Error('等待超时');
    await new Promise((r) => setTimeout(r, 10));
  }
};
const temp = (t) => {
  const dir = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'letoy-api-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
};
function fakeCli(dir, worker, code = '') {
  const bin = path.join(dir, worker);
  const event = worker === 'claude'
    ? { type: 'result', subtype: 'success', session_id: 'handle', result: 'ok' }
    : { type: 'thread.started', thread_id: 'handle' };
  fs.writeFileSync(bin, `#!${process.execPath}\nconst fs = require('node:fs');
fs.writeFileSync(${JSON.stringify(bin + '.json')}, JSON.stringify({
  argv: process.argv.slice(2), cwd: process.cwd(), sandbox: process.env.IS_SANDBOX || null }));
process.stdin.resume();
process.stdin.on('end', () => {
  ${code || `console.log(${JSON.stringify(JSON.stringify(event))});
  ${worker === 'codex' ? `console.log('{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}');` : ''}`}
});\n`);
  fs.chmodSync(bin, 0o700);
  return bin;
}
for (const worker of ['claude', 'codex']) {
  for (const provider of [false, true]) {
    for (const mode of (worker === 'claude' ? ['full', 'acceptEdits', 'readonly'] : ['full', 'readonly'])) {
      test(`${worker} ${provider ? 'Provider' : 'CLI 登录'} ${mode}：argv/env/cwd`, async (t) => {
        const dir = temp(t);
        const bin = fakeCli(dir, worker);
        const p = { name: 'p', baseUrl: 'https://example.test', apiKey: 'k' };
        const args = provider && worker === 'codex' ? codexArgs(p) : undefined;
        const env = provider ? (worker === 'codex' ? codexEnv(p) : claudeEnv(p)) : undefined;
        const run = worker === 'claude' ? runClaude : runCodex;
        await run({ bin, prompt: 'hi', args, env, cwd: dir,
          // 不传 full 验证默认档；resume 也必须带上权限覆盖。
          ...(mode === 'full' ? {} : { permissionMode: mode }),
          session: provider ? 'prior' : undefined, onEvent: () => {} });
        const capture = JSON.parse(fs.readFileSync(bin + '.json', 'utf8'));
        assert.equal(capture.cwd, dir);
        if (worker === 'claude') {
          assert.equal(capture.argv[capture.argv.indexOf('--permission-mode') + 1],
            { full: 'bypassPermissions', acceptEdits: 'acceptEdits', readonly: 'default' }[mode]);
          assert.equal(capture.argv.includes('--dangerously-skip-permissions'), false);
          assert.equal(capture.sandbox, mode === 'full' ? '1' : null);
          if (mode === 'readonly') assert.equal(capture.argv[capture.argv.indexOf('--disallowedTools') + 1], 'Bash,Edit,MultiEdit,Write,NotebookEdit');
        } else {
          assert.deepEqual(capture.argv.filter((a) => a.startsWith('sandbox_mode=')),
            [`sandbox_mode="${mode === 'readonly' ? 'read-only' : 'danger-full-access'}"`]);
          assert.equal(capture.sandbox, null);
          assert.ok(capture.argv.includes('approval_policy="never"'));
          if (provider) assert.equal(args.some((a) => a.startsWith('sandbox_mode=')), false);
        }
      });
    }
  }
}

function json(sock, method, p, body) {
  return new Promise((resolve, reject) => {
    const data = body === undefined ? '' : JSON.stringify(body);
    const req = http.request({ socketPath: sock, method, path: p,
      headers: { 'Content-Length': Buffer.byteLength(data) } }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode,
        body: raw.trim().split('\n').map((l) => JSON.parse(l)) }));
    });
    req.on('error', reject); req.end(data);
  });
}
async function start(t) {
  const dir = temp(t);
  loggedInHome(t);
  for (const worker of ['claude', 'codex']) process.env[`LETOY_${worker.toUpperCase()}_BIN`] = fakeCli(dir, worker);
  const store = openStore(path.join(dir, 'state'));
  const server = createApiServer({ store, version: 'test', node: 'test' });
  const sock = path.join(dir, 'api.sock');
  await new Promise((r) => server.listen(sock, r));
  t.after(() => {
    server.close(); store.close();
    delete process.env.LETOY_CLAUDE_BIN; delete process.env.LETOY_CODEX_BIN;
  });
  const events = [];
  await new Promise((resolve, reject) => {
    const req = http.get({ socketPath: sock, path: '/events' }, (res) => {
      let buf = '';
      res.on('data', (d) => {
        buf += d;
        let i;
        while ((i = buf.indexOf('\n')) >= 0) {
          events.push(JSON.parse(buf.slice(0, i))); buf = buf.slice(i + 1);
          if (events.length === 1) resolve();
        }
      });
    });
    req.on('error', reject);
    t.after(() => req.destroy());
  });
  const request = async (method, p, body) => {
    const r = await json(sock, method, p, body);
    return { code: r.code, body: r.body[0] };
  };
  const chat = async (body) => {
    const r = await json(sock, 'POST', '/chat', { msg: 'hi', ...body });
    assert.equal(r.code, 200);
    return r.body;
  };
  return { dir, store, events, request, chat, sock };
}

test('旧库迁移：cwd=/root、status=ok、permissionMode=full；重开幂等且保留选择', (t) => {
  const dir = temp(t);
  const db = new DatabaseSync(path.join(dir, 'letoy.db'));
  db.exec(`CREATE TABLE sessions (id TEXT PRIMARY KEY, worker TEXT NOT NULL, worker_session TEXT,
    title TEXT NOT NULL DEFAULT '', created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL);
    CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT,
      session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
      role TEXT NOT NULL, text TEXT NOT NULL, created_ms INTEGER NOT NULL);
    CREATE TABLE worker_prefs (worker TEXT PRIMARY KEY, model TEXT NOT NULL DEFAULT '',
      effort TEXT NOT NULL DEFAULT '', updated_ms INTEGER NOT NULL);
    INSERT INTO sessions VALUES ('s','claude','handle','old',1,1);
    INSERT INTO messages(session_id,role,text,created_ms) VALUES ('s','assistant','old',1);
    INSERT INTO worker_prefs VALUES ('claude','m','low',1);`);
  db.close();
  let store = openStore(dir);
  assert.equal(store.get('s').cwd, process.env.HOME || '/root');
  assert.equal(store.messages('s')[0].status, 'ok');
  assert.equal(store.permissionMode('claude'), 'full');
  store.setPermissionMode('claude', 'readonly');
  store.setSelection('claude', { effort: 'high' });
  assert.equal(store.permissionMode('claude'), 'readonly');
  assert.equal(store.selection('claude').model, 'm');
  store.close(); store = openStore(dir);
  assert.equal(store.permissionMode('claude'), 'readonly');
  assert.equal(store.get('s').cwd, process.env.HOME || '/root');
  assert.equal(store.messages('s')[0].status, 'ok');
  store.close();
});

test('Worker 权限配置：默认 full、严格字段校验、落库并广播，实际 chat 使用三档', async (t) => {
  const { store, request, chat, dir, events } = await start(t);
  const workers = (await request('GET', '/workers')).body.workers;
  assert.ok(workers.every((w) => w.selection.permissionMode === 'full'));
  for (const worker of ['claude', 'codex']) {
    for (const mode of (worker === 'claude' ? ['full', 'acceptEdits', 'readonly'] : ['full', 'readonly'])) {
      const r = await request('POST', `/workers/${worker}/selection`, { permissionMode: mode });
      assert.equal(r.code, 200); assert.equal(r.body.worker.selection.permissionMode, mode);
      assert.equal(store.permissionMode(worker), mode);
      await chat({ worker });
      const capture = JSON.parse(fs.readFileSync(path.join(dir, worker + '.json'), 'utf8'));
      assert.ok(capture.argv.includes(worker === 'claude'
        ? { full: 'bypassPermissions', acceptEdits: 'acceptEdits', readonly: 'default' }[mode]
        : `sandbox_mode="${mode === 'readonly' ? 'read-only' : 'danger-full-access'}"`));
    }
  }
  assert.equal((await request('POST', '/workers/claude/selection', { permissionMode: 'bad' })).code, 400);
  assert.equal((await request('POST', '/workers/claude/selection', { permissionMode: null })).code, 400);
  assert.equal((await request('POST', '/workers/missing/selection', { permissionMode: 'full' })).code, 400);
  await until(() => events.filter((e) => e.type === 'selection.changed').length === 5);
});

for (const worker of ['claude', 'codex']) {
  test(`${worker} cwd：建会话落库、同目录 resume、跨目录返回 409 且不改 cwd`, async (t) => {
    const { dir, request, chat, events, store } = await start(t);
    const other = path.join(dir, 'other'); fs.mkdirSync(other);
    const created = await request('POST', '/sessions', { worker, cwd: dir });
    assert.equal(created.code, 200);
    const id = created.body.session.id;
    assert.equal(created.body.session.cwd, dir);
    const first = await chat({ worker, session: id });
    assert.equal(first.at(-1).event, 'done');
    assert.equal(store.workerSession(id), 'handle');
    await chat({ worker, session: id, cwd: dir + '/' });
    let capture = JSON.parse(fs.readFileSync(path.join(dir, worker + '.json'), 'utf8'));
    assert.ok(capture.argv.includes(worker === 'claude' ? '--resume' : 'resume'));
    assert.equal(capture.cwd, dir);
    const before = store.messages(id).length;
    const rejected = await request('POST', '/chat', { worker, session: id, msg: 'hi', cwd: other });
    assert.equal(rejected.code, 409);
    assert.equal(rejected.body.code, 'cwd_mismatch');
    assert.equal(store.messages(id).length, before);
    assert.equal(store.get(id).cwd, dir);
    assert.equal((await request('GET', `/sessions/${id}`)).body.session.cwd, dir);
    const direct = await chat({ worker, cwd: dir });
    assert.equal(store.get(direct[0].session).cwd, dir);
    const defaults = await request('POST', '/sessions', { worker });
    assert.equal(defaults.body.session.cwd, process.env.HOME || '/root');
  });
}

test('cwd：不存在、相对路径、文件、错误类型返回 400 bad_cwd（已有会话 409 cwd_mismatch）；失败不改原会话', async (t) => {
  const { dir, request, store } = await start(t);
  const id = store.create('claude', dir).id;
  for (const cwd of [path.join(dir, 'missing'), 'relative', path.join(dir, 'claude'), '', 2, null]) {
    for (const p of ['/sessions', '/chat']) {
      const r = await request('POST', p, { worker: 'claude', msg: 'hi', cwd, ...(p === '/chat' ? { session: id } : {}) });
      assert.equal(r.code, p === '/sessions' ? 400 : 409); assert.equal(r.body.error, p === '/sessions' ? 'bad_cwd' : 'cwd_mismatch');
    }
  }
  assert.equal(store.get(id).cwd, dir);
  assert.equal(store.messages(id).length, 0);
});

for (const terminal of ['ok', 'error', 'stopped']) {
  test(`消息 ${terminal}：落库、GET 读回、流式和广播状态一致`, async (t) => {
    const { dir, request, chat, store, events } = await start(t);
    if (terminal === 'error') fakeCli(dir, 'claude', "process.stderr.write('failure'); process.exit(2);");
    if (terminal === 'stopped') fakeCli(dir, 'claude', 'setTimeout(() => {}, 60000);');
    const id = store.create('claude').id;
    const pending = chat({ session: id });
    if (terminal === 'stopped') {
      await until(() => fs.existsSync(path.join(dir, 'claude.json')));
      assert.equal((await request('POST', '/stop', { session: id })).body.stopped, true);
    }
    const lines = await pending;
    const event = { ok: 'done', error: 'error', stopped: 'stopped' }[terminal];
    assert.equal(lines.at(-1).event, event); assert.equal(lines.at(-1).status, terminal);
    const msgs = (await request('GET', `/sessions/${id}`)).body.messages;
    assert.equal(msgs.length, 2); assert.equal(msgs[1].status, terminal);
    if (terminal === 'stopped') assert.equal(msgs[1].text, '');
    assert.equal(store.messages(id)[1].status, terminal);
    await until(() => events.some((e) => e.type === `chat.${event}` && e.status === terminal));
  });
}

test('PATCH title：trim、80 个字、空标题拒收、广播，之后对话保留手工标题', async (t) => {
  const { request, store, events, chat } = await start(t);
  const id = store.create('claude').id;
  for (const title of ['', '  ', null, 12]) assert.equal((await request('PATCH', `/sessions/${id}`, { title })).code, 400);
  const title = '😀标题'.repeat(40);
  const r = await request('PATCH', `/sessions/${id}`, { title: '  ' + title + ' \n' });
  assert.equal(r.code, 200); assert.equal(r.body.session.title, Array.from(title).slice(0, 80).join(''));
  assert.equal((await request('GET', `/sessions/${id}`)).body.session.title, r.body.session.title);
  await chat({ session: id });
  assert.equal(store.get(id).title, r.body.session.title);
  assert.equal((await request('PATCH', '/sessions/11111111-1111-1111-1111-111111111111', { title: 'x' })).code, 404);
  await until(() => events.some((e) => e.type === 'sessions.changed' && e.session === id));
});

test('Provider：创建/更新空 apiKey 必须显式 noKey:true；省略更新保留原 key', async (t) => {
  const { request, store } = await start(t);
  const fields = { name: 'local', baseUrl: 'http://localhost:1234' };
  for (const apiKey of [undefined, '', '  ']) {
    const r = await request('POST', '/providers', { ...fields, worker: 'claude', apiKey });
    assert.equal(r.code, 400); assert.equal(r.body.error, 'api_key_required');
  }
  const made = await request('POST', '/providers', { ...fields, worker: 'claude', noKey: true });
  assert.equal(made.code, 200);
  const id = made.body.provider.id;
  for (const method of ['POST', 'PUT']) {
    const r = await request(method, `/providers/${id}`, { ...fields, apiKey: '' });
    assert.equal(r.code, 400); assert.equal(r.body.error, 'api_key_required');
    assert.equal((await request(method, `/providers/${id}`, { ...fields, apiKey: '', noKey: true })).code, 200);
  }
  await request('PUT', `/providers/${id}`, { ...fields, apiKey: 'secret' });
  assert.equal((await request('PUT', `/providers/${id}`, fields)).code, 200);
  assert.equal(store.providerAuth(id).apiKey, 'secret');
  assert.equal((await request('PUT', `/providers/${id}`, { ...fields, apiKey: '', noKey: true })).code, 200);
  assert.equal(store.providerAuth(id).apiKey, '');
});
