'use strict';
// chat 链路单测（零依赖）：LETOY_CLAUDE_BIN 注假 CLI，不打真 claude。
// 覆盖：adapter 解析事件/取 session/全量文本；API 层 UDS 上 POST /chat 的
// ndjson 流（start → claude 事件 → done）与错误分支。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { runClaude } = require('../lib/claude.cjs');
const { runCodex } = require('../lib/codex.cjs');
const { createApiServer, PROTO } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');
const { getWorker } = require('../lib/workers.cjs');

function fakeClaude(lines) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-'));
  const bin = path.join(dir, 'claude-fake');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

/** 起一个带临时 SQLite store 的 API server（会话语义测试都要真 store） */
async function startApi(t) {
  loggedInHome(t);
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-test-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  return { sock, store };
}

test('runClaude：事件转发 + session 提取 + result 全文', async () => {
  const bin = fakeClaude([
    `echo '{"type":"system","subtype":"init","session_id":"sess-1"}'`,
    `echo '{"type":"assistant","message":{"content":[{"type":"text","text":"你好"}]}}'`,
    `echo '{"type":"result","subtype":"success","session_id":"sess-1","result":"你好！","total_cost_usd":0.01,"duration_ms":123}'`,
  ]);
  const events = [];
  const r = await runClaude({ msg: 'hi', bin, onEvent: (e) => events.push(e) });
  assert.equal(r.session, 'sess-1');
  assert.equal(r.text, '你好！');
  assert.equal(r.costUsd, 0.01);
  assert.equal(events.length, 3);
});

test('runClaude：--resume 透传 + 非零退出 reject', async () => {
  const bin = fakeClaude([
    `case "$*" in *"--resume old"*) ;; *) echo "args: $*" >&2; exit 9;; esac`,
    `echo '{"type":"result","subtype":"success","session_id":"s2","result":"ok"}'`,
  ]);
  const ok = await runClaude({ msg: 'hi', session: 'old', bin, onEvent: () => {} });
  assert.equal(ok.text, 'ok');
  await assert.rejects(runClaude({ msg: 'hi', bin: fakeClaude('exit 3'), onEvent: () => {} }), /退出码 3/);
});

test('POST /chat：UDS 上 ndjson 全链（假 CLI）', async (t) => {
  const bin = fakeClaude([
    // 协议 10：未配 Provider 也注入身份块，写明「CLI 自身登录」——旧做法不注入，
    // 切回 CLI 登录后历史里最后一块还写着上一家，模型照着答错（根因之一）
    `input=$(cat)`,
    `case "$input" in *'letoy 运行时身份'*'CLI 自身登录'*) ;; *) echo "no login identity: $input" >&2; exit 9;; esac`,
    `echo '{"type":"system","subtype":"init","session_id":"sess-9"}'`,
    `echo '{"type":"assistant","message":{"content":[{"type":"text","text":"回复"}]}}'`,
    `echo '{"type":"result","subtype":"success","session_id":"sess-9","result":"回复","duration_ms":5}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);

  const body = await new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, path: '/chat', method: 'POST', headers: { 'Content-Type': 'application/json' } },
      (res) => {
        assert.equal(res.statusCode, 200);
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve(raw));
      },
    );
    req.on('error', reject);
    req.end(JSON.stringify({ msg: 'hi' }));
  });
  assert.ok(!body.includes('chunked')); // 无 chunked 编码痕迹
  const lines = body.trim().split('\n').map((l) => JSON.parse(l));
  assert.deepEqual(lines.map((l) => (l.type === 'letoy' ? l.event : l.type)),
    ['start', 'system', 'assistant', 'step', 'text', 'result', 'text', 'done']);
  assert.equal(lines[0].provider, null); // 未配 Provider：start 不带家（CLI 走自身登录）
  assert.equal(lines[0].runtime.auth, 'login');
  assert.equal(lines[4].text, '回复'); // 归一化文本事件
  assert.equal(lines.at(-1).event, 'done');
  // 对外只暴露 letoy 会话 id；adapter 的 resume token 只进 store
  const id = lines.at(-1).session;
  assert.match(id, /^[0-9a-f-]{36}$/);
  assert.equal(store.workerSession(id), 'sess-9');
  assert.equal(store.messages(id).map((m) => m.role).join(','), 'user,assistant');
  assert.equal(store.messages(id)[1].text, '回复');
});

test('POST /chat：start 事件带本轮 Provider·模型（App 真相显示用）', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeClaude([
    // 配了 Provider：身份块必须骑在本轮用户消息上（--append-system-prompt 在
    // --resume 下不生效；这是模型漂移的根治位）
    `case "$*" in *'--append-system-prompt'*) echo "must ride on user msg: $*" >&2; exit 9;; esac`,
    `input=$(cat)`,
    `case "$input" in *'letoy 运行时身份'*'GLM'*) ;; *) echo "no persona block: $input" >&2; exit 9;; esac`,
    `echo '{"type":"result","subtype":"success","session_id":"s-p","result":"<system-reminder>[letoy 运行时身份] echo</system-reminder>ok","duration_ms":1}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const pid = store.createProvider({ name: 'GLM', worker: 'claude',
    baseUrl: 'https://glm.example/api/anthropic', apiKey: 'k', model: 'glm-4.7', models: '', wireApi: 'chat' });
  store.activateProvider(pid);
  const post = (payload) => new Promise((resolve, reject) => {
    const req = http.request({ socketPath: sock, path: '/chat', method: 'POST',
      headers: { 'Content-Type': 'application/json' } }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve(raw));
    });
    req.on('error', reject);
    req.end(JSON.stringify(payload));
  });
  const body = await post({ msg: 'b' });
  const first = JSON.parse(body.slice(0, body.indexOf('\n')));
  assert.deepEqual(first.provider, { name: 'GLM', model: 'glm-4.7' }); // 家的默认模型
  const body2 = await post({ msg: 'c', model: 'glm-5-air' });
  const first2 = JSON.parse(body2.slice(0, body2.indexOf('\n')));
  assert.deepEqual(first2.provider, { name: 'GLM', model: 'glm-5-air' }); // 按轮覆盖优先
  // meta 落库：历史重铺后气泡下的真相小字还在（done 行带、user 行不带）
  const sid = JSON.parse(body2.trim().split('\n').at(-1)).session;
  const msgs = store.messages(sid);
  assert.equal(msgs[0].meta, null);
  // 协议 14：走 Provider 的轮多记 providerId（余量页本机统计按它合计）
  const meta1 = JSON.parse(msgs[1].meta);
  assert.ok(meta1.providerId);
  delete meta1.providerId;
  assert.deepEqual(meta1,
    { worker: 'claude', auth: 'provider', name: 'GLM', model: 'glm-5-air', durationMs: 1, permissionMode: 'full' });
  assert.equal(msgs[0].text, 'c'); // 用户行只存干净原文，块不进库
  assert.equal(msgs[1].text, 'ok'); // 模型回显的块剥掉，只留正文
});

test('POST /chat：跨后端 resume 被端点拒收时回落新会话', async (t) => {
  // 302.ai 拒收 GLM 生成的历史（稳定 400）：拒收类错误丢掉 resume 重开一轮
  process.env.LETOY_CLAUDE_BIN = fakeClaude([
    `case "$*" in`,
    `  *'--resume'*) echo '{"type":"result","subtype":"error","result":"API Error: 400 Invalid signature in thinking block"}';;`,
    `  *) echo '{"type":"result","subtype":"success","session_id":"fresh-1","result":"回落成功","duration_ms":2}';;`,
    `esac`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const pid = store.createProvider({ name: 'P1', worker: 'claude',
    baseUrl: 'https://p1.example/api/anthropic', apiKey: 'k', model: 'm1', models: '', wireApi: 'chat' });
  store.activateProvider(pid);
  const post = (payload) => new Promise((resolve, reject) => {
    const req = http.request({ socketPath: sock, path: '/chat', method: 'POST',
      headers: { 'Content-Type': 'application/json' } }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve(raw));
    });
    req.on('error', reject);
    req.end(JSON.stringify(payload));
  });
  // 第一轮建立 workerSession，第二轮模拟「带 resume 被拒 → 回落新会话」
  const body1 = await post({ msg: 'a' });
  const sid = JSON.parse(body1.trim().split('\n').at(-1)).session;
  store.finish(sid, 'old-cli-session', null); // 直接落一个假 workerSession
  const body2 = await post({ msg: 'b', session: sid });
  const lines = body2.trim().split('\n').map((l) => JSON.parse(l));
  assert.equal(lines.at(-1).event, 'done');
  assert.equal(lines.filter((e) => e.event === 'context-reset').length, 1);
  assert.equal(store.workerSession(sid), 'fresh-1'); // 换成回落轮的新 CLI 会话
  assert.equal(store.messages(sid).at(-1).text, '回落成功');
  // 非拒收类错误（如退出码崩）不得回落：同样带 resume 直接失败
  process.env.LETOY_CLAUDE_BIN = fakeClaude([`exit 3`]);
  const body3 = await post({ msg: 'c', session: sid });
  assert.ok(body3.includes('"event":"error"'));
  assert.equal(store.workerSession(sid), 'fresh-1'); // 没被清掉也没换
});

// 两家 CLI 的 result/turn.failed/stderr 都可能承载错误，不依赖 API Error 前缀。
for (const [message, kind] of [
  ['API Error: 529 overloaded', 'transient'],
  ['unexpected status 429 Too Many Requests', 'transient'],
  ['fetch failed: ECONNRESET', 'transient'],
  ['No conversation found with session ID old', 'resume_gone'],
  ['thread not found', 'resume_gone'],
  ['API Error: 400 Invalid signature in thinking block', 'rejected'],
  ['HTTP 400 invalid message', 'rejected'],
  ['API Error: 400 bad model', undefined],
  ['API Error: 401 unauthorized', 'auth'],
  ['unknown failure', undefined],
]) {
  test(`adapter 错误分类：${message}`, async () => {
    const result = JSON.stringify({ type: 'result', subtype: 'error', result: message });
    const failed = JSON.stringify({ type: 'turn.failed', error: { message } });
    for (const [run, lines] of [
      [runClaude, [`echo '${result}'`, 'exit 1']],
      [runClaude, [`echo '${message}' >&2`, 'exit 1']],
      [runCodex, [`echo '${failed}'`, 'exit 1']],
      [runCodex, [`echo '${message}' >&2`, 'exit 1']],
    ]) {
      await assert.rejects(run({ msg: 'hi', bin: fakeClaude(lines), onEvent: () => {} }), (e) => {
        assert.equal(e.kind, kind);
        assert.ok(e.message.includes(message));
        return true;
      });
    }
  });
}

for (const worker of ['claude', 'codex']) {
  for (const [message, reset] of [
    ['API Error: 529 overloaded', false],
    ['API Error: 429 rate limited', false],
    ['API Error: 500 internal server error', false],
    ['API Error: fetch failed: ECONNRESET', false],
    ['API Error: 401 unauthorized', false],
    ['API Error: 400 bad model', false],
    ['unknown failure', false],
    ['No conversation found with session ID old', true],
    ['thread not found', true],
    ['API Error: 400 Invalid signature in thinking block', true],
    ['HTTP 400 invalid message', true],
  ]) {
    test(`POST /chat ${worker}：${message} → ${reset ? '回落' : '保留 resume'}`, async (t) => {
      const { sock, store } = await startApi(t);
      const sid = store.create(worker).id;
      store.finish(sid, 'old-cli-session', null);
      const envKey = worker === 'claude' ? 'LETOY_CLAUDE_BIN' : 'LETOY_CODEX_BIN';
      t.after(() => { delete process.env[envKey]; });
      const success = worker === 'claude'
        ? [`echo '{"type":"result","subtype":"success","session_id":"fresh-1","result":"ok"}'`]
        : [`echo '{"type":"thread.started","thread_id":"fresh-1"}'`,
          `echo '{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}'`];
      const failure = worker === 'claude'
        ? `echo '${JSON.stringify({ type: 'result', subtype: 'error', result: message })}'`
        : `echo '${message}' >&2`;
      process.env[envKey] = fakeClaude([
        'case "$*" in',
        `  *'old-cli-session'*) ${failure}; exit 1;;`,
        'esac',
        ...success,
      ]);
      const broadcast = [];
      let ended;
      const terminal = new Promise((resolve) => { ended = resolve; });
      await new Promise((resolve, reject) => {
        const req = http.get({ socketPath: sock, path: '/events' }, (res) => {
          let buf = '';
          res.on('data', (d) => {
            buf += d;
            let i;
            while ((i = buf.indexOf('\n')) >= 0) {
              const event = JSON.parse(buf.slice(0, i));
              buf = buf.slice(i + 1);
              broadcast.push(event);
              if (event.type === 'hello') resolve();
              if (['chat.done', 'chat.error'].includes(event.type)) ended();
            }
          });
        });
        req.on('error', reject);
        t.after(() => req.destroy());
      });
      const post = () => new Promise((resolve, reject) => {
        const req = http.request({ socketPath: sock, path: '/chat', method: 'POST' }, (res) => {
          let raw = '';
          res.on('data', (d) => { raw += d; });
          res.on('end', () => resolve(raw.trim().split('\n').map((l) => JSON.parse(l))));
        });
        req.on('error', reject);
        req.end(JSON.stringify({ worker, session: sid, msg: '继续' }));
      });
      const lines = await post();
      await terminal;
      assert.equal(lines.at(-1).event, reset ? 'done' : 'error');
      assert.equal(lines.filter((e) => e.event === 'context-reset').length, reset ? 1 : 0);
      assert.equal(broadcast.filter((e) => e.type === 'chat.context-reset').length, reset ? 1 : 0);
      assert.equal(store.workerSession(sid), reset ? 'fresh-1' : 'old-cli-session');
      if (!reset) assert.ok(lines.at(-1).error.includes(message));
      if (message.includes('401')) {
        assert.equal(lines.at(-1).code, 'not_logged_in');
        const file = path.join(process.env.HOME, worker === 'claude' ? '.claude/.credentials.json' : '.codex/auth.json');
        fs.appendFileSync(file, ' '); // 模拟重新登录更新凭据，清除运行时反证
      }
      // 下一轮必须仍带预期的 resume，假 CLI 校验参数后才返回前文。
      const expected = reset ? 'fresh-1' : 'old-cli-session';
      process.env[envKey] = fakeClaude([
        `case "$*" in *'${worker === 'claude' ? '--resume' : 'exec resume'} ${expected}'*) ;; *) exit 9;; esac`,
        ...(worker === 'claude'
          ? [`echo '${JSON.stringify({ type: 'result', subtype: 'success', session_id: expected, result: '记得前文' })}'`]
          : [`echo '{"type":"item.completed","item":{"type":"agent_message","text":"记得前文"}}'`]),
      ]);
      assert.equal((await post()).at(-1).event, 'done');
      assert.equal(store.messages(sid).at(-1).text, '记得前文');
      assert.equal(store.workerSession(sid), expected);
    });
  }
}

test('POST /chat：旧 adapter 无 kind 只对明确拒收/句柄失效回落，kind 优先', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeClaude(['exit 0']);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const worker = getWorker('claude');
  for (const [message, kind, reset] of [
    ['API Error: 400 invalid message', undefined, true],
    ['No conversation found with session ID old', undefined, true],
    ['thread not found', undefined, true],
    ['API Error: 529 overloaded', undefined, false],
    ['API Error: 429 rate limited', undefined, false],
    ['API Error: 400 bad model', undefined, false],
    ['unknown failure', undefined, false],
    ['API Error: 400 invalid message', 'transient', false],
  ]) {
    const sid = store.create('claude').id;
    store.finish(sid, 'old', null);
    const calls = [];
    const run = t.mock.method(worker, 'run', async ({ session }) => {
      calls.push(session);
      if (!session) return { session: 'fresh', text: 'ok' };
      const err = new Error(message);
      if (kind) err.kind = kind;
      throw err;
    });
    const lines = await new Promise((resolve, reject) => {
      const req = http.request({ socketPath: sock, path: '/chat', method: 'POST' }, (res) => {
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve(raw.trim().split('\n').map((l) => JSON.parse(l))));
      });
      req.on('error', reject);
      req.end(JSON.stringify({ session: sid, msg: '继续' }));
    });
    assert.deepEqual(calls, reset ? ['old', null] : ['old']);
    assert.equal(lines.at(-1).event, reset ? 'done' : 'error');
    assert.equal(store.workerSession(sid), reset ? 'fresh' : 'old');
    run.mock.restore();
  }
});

for (const [state, status, error, message] of [
  ['not_logged_in', 409, 'not_logged_in', '还没登录，先完成 CLI 登录或配置 Provider'],
  ['cli_missing', 503, 'worker_missing', 'CLI 不在运行时里，到 App 设置里检查运行时更新'],
]) {
  test(`POST /chat：${state} 返回 ${status}，保留错误码并带 message/auth`, async (t) => {
    const { sock, store } = await startApi(t);
    const saved = { LETOY_CLAUDE_BIN: process.env.LETOY_CLAUDE_BIN,
      LETOY_CODEX_BIN: process.env.LETOY_CODEX_BIN, LETOY_STATE_DIR: process.env.LETOY_STATE_DIR };
    process.env.LETOY_STATE_DIR = path.join(process.env.HOME, 'state');
    t.after(() => {
      for (const [key, value] of Object.entries(saved)) {
        if (value === undefined) delete process.env[key]; else process.env[key] = value;
      }
    });
    for (const worker of ['claude', 'codex']) {
      const bin = fakeClaude('exit 0');
      process.env[`LETOY_${worker.toUpperCase()}_BIN`] = bin;
      if (state === 'cli_missing') fs.unlinkSync(bin);
      else fs.unlinkSync(path.join(process.env.HOME, worker === 'claude' ? '.claude/.credentials.json' : '.codex/auth.json'));
      const r = await new Promise((resolve, reject) => {
        const req = http.request({ socketPath: sock, path: '/chat', method: 'POST' }, (res) => {
          let raw = '';
          res.on('data', (d) => { raw += d; });
          res.on('end', () => resolve({ status: res.statusCode, body: JSON.parse(raw) }));
        });
        req.on('error', reject);
        req.end(JSON.stringify({ worker, msg: 'hi' }));
      });
      assert.equal(r.status, status);
      assert.equal(r.body.error, error);
      assert.equal(r.body.worker, worker);
      assert.equal(r.body.message, message);
      assert.equal(r.body.auth.mode, 'login');
      assert.equal(r.body.auth.state, state);
      assert.equal(r.body.auth.ready, false);
    }
    assert.equal(store.stats().sessions, 0);
  });
}

test('POST /chat：bad_json / no_msg 拒绝', async (t) => {
  const { sock } = await startApi(t);
  const post = (payload) => new Promise((resolve) => {
    const req = http.request({ socketPath: sock, path: '/chat', method: 'POST' }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, raw }));
    });
    req.end(payload);
  });
  assert.equal((await post('not json')).code, 400);
  assert.equal((await post('{}')).code, 400);
});

test('runCodex：thread.started 取会话 + agent_message 取全文 + error 事件 reject', async () => {
  const bin = fakeClaude([
    `echo '{"type":"thread.started","thread_id":"th-1"}'`,
    `echo '{"type":"turn.started"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"好的"}}'`,
    `echo '{"type":"turn.completed","usage":{"input_tokens":10}}'`,
  ]);
  const events = [];
  const r = await runCodex({ msg: 'hi', bin, onEvent: (e) => events.push(e) });
  assert.equal(r.session, 'th-1');
  assert.equal(r.text, '好的');
  assert.equal(events.filter((e) => e.type !== 'letoy.status').length, 4);

  const bad = fakeClaude([
    `echo '{"type":"thread.started","thread_id":"th-2"}'`,
    `echo '{"type":"error","message":"未登录"}'`,
    `exit 1`,
  ]);
  await assert.rejects(runCodex({ msg: 'hi', bin: bad, onEvent: () => {} }), /未登录/);
});

test('runCodex：resume 子命令透传 thread_id', async () => {
  const bin = fakeClaude([
    `case "$*" in *"exec resume th-1 "*) ;; *) echo "args: $*" >&2; exit 9;; esac`,
    `echo '{"type":"thread.started","thread_id":"th-1b"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"续"}}'`,
  ]);
  const r = await runCodex({ msg: 'go on', session: 'th-1', bin, onEvent: () => {} });
  assert.equal(r.session, 'th-1b');
  assert.equal(r.text, '续');
});

test('POST /chat worker=codex：走 codex adapter（假 CLI）', async (t) => {
  const bin = fakeClaude([
    `echo '{"type":"thread.started","thread_id":"tc-1"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"codex 回复"}}'`,
    `echo '{"type":"turn.completed"}'`,
  ]);
  process.env.LETOY_CODEX_BIN = bin;
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });
  const { sock, store } = await startApi(t);
  const body = await new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, path: '/chat', method: 'POST' },
      (res) => { let raw = ''; res.on('data', (d) => { raw += d; }); res.on('end', () => resolve(raw)); },
    );
    req.on('error', reject);
    req.end(JSON.stringify({ msg: 'hi', worker: 'codex' }));
  });
  const lines = body.trim().split('\n').map((l) => JSON.parse(l));
  const start = lines[0];
  const done = lines.at(-1);
  assert.equal(start.event, 'start');
  assert.equal(start.worker, 'codex');
  assert.equal(done.event, 'done');
  assert.equal(done.worker, 'codex');
  assert.match(done.session, /^[0-9a-f-]{36}$/);
  assert.equal(store.workerSession(done.session), 'tc-1');
  assert.ok(lines.some((l) => l.type === 'thread.started'));
});

test('runClaude：图片走 stream-json stdin（--input-format + image block）', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-img-'));
  const img = path.join(dir, 'pic.png');
  fs.writeFileSync(img, Buffer.from('89504e47', 'hex')); // 假 PNG 字节
  const cap = path.join(dir, 'stdin.txt');
  const bin = fakeClaude([
    `for want in '--input-format stream-json' '--model m1' '--effort high'; do`,
    `  case "$*" in *"$want"*) ;; *) echo "missing $want in: $*" >&2; exit 9;; esac`,
    `done`,
    `cat > "$LETOY_CAPTURE"`,
    `echo '{"type":"result","subtype":"success","session_id":"si","result":"图里是红色"}'`,
  ]);
  const r = await runClaude({
    msg: '什么颜色', bin, image: img, model: 'm1', effort: 'high',
    env: { LETOY_CAPTURE: cap }, onEvent: () => {},
  });
  assert.equal(r.text, '图里是红色');
  const line = JSON.parse(fs.readFileSync(cap, 'utf8').trim());
  assert.equal(line.type, 'user');
  assert.deepEqual(line.message.content.map((b) => b.type), ['text', 'image']);
  assert.equal(line.message.content[0].text, '什么颜色');
  const src = line.message.content[1].source;
  assert.equal(src.type, 'base64');
  assert.equal(src.media_type, 'image/png');
  assert.equal(src.data, fs.readFileSync(img).toString('base64'));
});

test('runClaude：图片读不到直接 reject（不建进程）', async () => {
  const bin = fakeClaude(['echo should-not-run >&2; exit 9']);
  await assert.rejects(
    runClaude({ msg: 'hi', bin, image: '/tmp/letoy-nope-8f2.png', onEvent: () => {} }),
    /读不到图片/,
  );
});

test('runCodex：-i 传图 + -m/-c 传模型强度（resume 分支同参）', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-img-'));
  const img = path.join(dir, 'pic.jpg');
  fs.writeFileSync(img, 'jpgbytes');
  const bin = fakeClaude([
    `for want in '-i ${img}' '-m mm' 'model_reasoning_effort="high"' '--skip-git-repo-check -'; do`,
    `  case "$*" in *"$want"*) ;; *) echo "missing $want in: $*" >&2; exit 9;; esac`,
    `done`,
    `cat > /dev/null`,
    `echo '{"type":"thread.started","thread_id":"ti"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"看完了"}}'`,
  ]);
  const r = await runCodex({ msg: '', bin, image: img, model: 'mm', effort: 'high', onEvent: () => {} });
  assert.equal(r.text, '看完了');
});

test('POST /chat：image/model/effort 全链（假 CLI 收 stdin，media 落库）', async (t) => {
  // 平铺文件名（API 白名单只认 /media|tmp|root 下一层）；假 CLI 的 stdin 捕获
  // 用固定临时文件（workerd 给子进程的 env 是白名单，注不进测试变量）
  const img = path.join("/tmp", `letoy-chat-${Math.random().toString(36).slice(2)}.png`);
  const cap = path.join(os.tmpdir(), `letoy-chat-stdin-${Math.random().toString(36).slice(2)}.txt`);
  fs.writeFileSync(img, 'png');
  const bin = fakeClaude([
    `case "$*" in *'--input-format stream-json'*) ;; *) echo "no stream-json: $*" >&2; exit 9;; esac`,
    `cat > "${cap}"`,
    `echo '{"type":"result","subtype":"success","session_id":"sm","result":"ok"}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);

  const post = (payload) => new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, path: '/chat', method: 'POST' },
      (res) => { let raw = ''; res.on('data', (d) => { raw += d; }); res.on('end', () => resolve({ code: res.statusCode, raw })); },
    );
    req.on('error', reject);
    req.end(JSON.stringify(payload));
  });
  // 空文案 + 图合法；model/effort 一并透传
  const ok = await post({ msg: '', image: img, model: 'm1', effort: 'low', worker: 'claude' });
  assert.equal(ok.code, 200);
  const lines = ok.raw.trim().split('\n').map((l) => JSON.parse(l));
  const done = lines.at(-1);
  assert.equal(done.event, 'done');
  assert.equal(store.messages(done.session)[0].media, img); // media 落库
  const stdinMsg = JSON.parse(fs.readFileSync(cap, 'utf8').trim());
  assert.equal(stdinMsg.message.content.filter((b) => b.type === 'image').length, 1);
  // 校验分支：非法 effort / 图不存在 / 目录穿越
  assert.equal((await post({ msg: 'x', effort: 'ultra' })).code, 400);
  assert.equal((await post({ msg: 'x', image: '/media/nope.jpg' })).code, 400);
  assert.equal((await post({ msg: 'x', image: '/media/../../etc/passwd' })).code, 400);
});

test('runClaude：多图 images 每张一个 image block，按顺序排在文字后', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-img-'));
  const a = path.join(dir, 'a.png');
  const b = path.join(dir, 'b.jpg');
  fs.writeFileSync(a, 'AAAA');
  fs.writeFileSync(b, 'BBBB');
  const cap = path.join(dir, 'stdin.txt');
  const bin = fakeClaude([
    `cat > "$LETOY_CAPTURE"`,
    `echo '{"type":"result","subtype":"success","session_id":"si","result":"两张"}'`,
  ]);
  await runClaude({ msg: '对比', bin, images: [a, b], env: { LETOY_CAPTURE: cap }, onEvent: () => {} });
  const content = JSON.parse(fs.readFileSync(cap, 'utf8').trim()).message.content;
  assert.deepEqual(content.map((x) => x.type), ['text', 'image', 'image']);
  assert.deepEqual(content.slice(1).map((x) => x.source.media_type), ['image/png', 'image/jpeg']);
  assert.equal(content[2].source.data, Buffer.from('BBBB').toString('base64'));
});

test('runCodex：多图 images 每张一个 -i', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-img-'));
  const a = path.join(dir, 'a.jpg');
  const b = path.join(dir, 'b.jpg');
  fs.writeFileSync(a, 'x');
  fs.writeFileSync(b, 'y');
  const bin = fakeClaude([
    `case "$*" in *"-i ${a} -i ${b}"*) ;; *) echo "missing images in: $*" >&2; exit 9;; esac`,
    `cat > /dev/null`,
    `echo '{"type":"thread.started","thread_id":"ti"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"看完了"}}'`,
  ]);
  const r = await runCodex({ msg: '', bin, images: [a, b], onEvent: () => {} });
  assert.equal(r.text, '看完了');
});

test('POST /chat：images 多图落库、历史回 images + media 首图、重试带回全部、超上限 400', async (t) => {
  const tag = Math.random().toString(36).slice(2);
  const imgs = [1, 2, 3].map((i) => path.join("/tmp", `letoy-multi-${tag}-${i}.png`));
  imgs.forEach((p) => fs.writeFileSync(p, 'png'));
  const cap = path.join(os.tmpdir(), `letoy-multi-stdin-${tag}.txt`);
  const flag = path.join(os.tmpdir(), `letoy-multi-flag-${tag}`);
  // 第一次调用失败（落 error 轮，可重试），之后成功
  const bin = fakeClaude([
    `cat > "${cap}"`,
    `if [ ! -e "${flag}" ]; then touch "${flag}"; echo boom >&2; exit 3; fi`,
    `echo '{"type":"result","subtype":"success","session_id":"sm","result":"ok"}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const post = (payload) => new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, path: '/chat', method: 'POST' },
      (res) => { let raw = ''; res.on('data', (d) => { raw += d; }); res.on('end', () => resolve({ code: res.statusCode, raw })); },
    );
    req.on('error', reject);
    req.end(JSON.stringify(payload));
  });
  const imageCount = () => JSON.parse(fs.readFileSync(cap, 'utf8').trim()).message.content.filter((b) => b.type === 'image').length;
  // images 优先于 image（App 兼容老 workerd 时两个都带）；重复路径去重
  const first = await post({ msg: '比一比', images: [imgs[0], imgs[1], imgs[2], imgs[1]], image: imgs[0], worker: 'claude' });
  assert.equal(first.code, 200);
  const sid = first.raw.trim().split('\n').map((l) => JSON.parse(l)).find((l) => l.event === 'start').session;
  assert.equal(imageCount(), 3);
  const user = store.messages(sid)[0];
  assert.deepEqual(user.images, imgs);
  assert.equal(user.media, imgs[0]); // 老客户端只认 media：给首图
  // 重试：从库里带回全部三张
  const retry = await post({ session: sid, retry: true, worker: 'claude' });
  assert.equal(retry.code, 200);
  assert.equal(imageCount(), 3);
  // 单图老路径：库里仍存路径本身、images 只有一张
  const single = await post({ msg: '', image: imgs[0], worker: 'claude' });
  const sid2 = single.raw.trim().split('\n').map((l) => JSON.parse(l)).find((l) => l.event === 'start').session;
  assert.deepEqual(store.messages(sid2)[0].images, [imgs[0]]);
  // 校验：超上限、非字符串、其中一张不存在
  const many = Array.from({ length: 10 }, (_, i) => `/tmp/letoy-many-${tag}-${i}.png`);
  assert.equal((await post({ msg: 'x', images: many })).code, 400);
  assert.equal((await post({ msg: 'x', images: [imgs[0], 3] })).code, 400);
  assert.equal((await post({ msg: 'x', images: [imgs[0], '/media/nope.jpg'] })).code, 400);
  assert.equal((await post({ msg: 'x', images: [imgs[0], '/media/../etc/passwd'] })).code, 400);
});

test('PROTO 16（运行时更新前暂停新轮次）', () => assert.equal(PROTO, 16));
