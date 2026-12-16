'use strict';
// dsh Worker（DeepSeek Harness headless --json）：adapter 参数/补丁/错误归类、
// 步骤与正文归一化、/chat 端到端（Provider 注入 + CLI 登录态判定）。
// 事件样本模拟 dsh 0.2.2-rc.5 对测试端点的输出，会话 ID 为示例值。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { runDsh, turnPatch, promptWithImage, maxTokensFor } = require('../lib/dsh.cjs');
const { dshSteps, createTurn } = require('../lib/steps.cjs');
const { getWorker } = require('../lib/workers.cjs');
const { dshEnv } = require('../lib/provider.cjs');
const { probe } = require('../lib/auth.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');
const { loggedInHome } = require('./auth-fixture.cjs');

const SID = 'session-00000000-0000-4000-8000-000000000002';
const TOOL_RUN = [
  { type: 'session', sessionId: SID, cwd: '/tmp/w' },
  { type: 'status', phase: 'turn_start', turn: 1 },
  { type: 'status', phase: 'step_start', turn: 1, step: 1 },
  { type: 'text', text: '我先跑个命令。' },
  { type: 'tool_call', callId: 'toolu_1', tool: 'bash', input: { command: 'echo hi\nmore', description: 'test' } },
  { type: 'tool_result', callId: 'toolu_1', status: 'completed', result: 'hi\n' },
  { type: 'status', phase: 'step_end', turn: 1, step: 1, usage: { inputTokens: 1, outputTokens: 3, totalTokens: 4 } },
  { type: 'status', phase: 'step_start', turn: 1, step: 2 },
  { type: 'thinking', text: '让我想想……\n第二行' },
  { type: 'text', text: '跑完了，输出是 hi。' },
  { type: 'status', phase: 'step_end', turn: 1, step: 2 },
  { type: 'status', phase: 'turn_end', turn: 1, reason: { kind: 'completed' } },
  { type: 'final', sessionId: SID, reason: { kind: 'completed' }, text: '跑完了，输出是 hi。' },
];

function tmp(t, prefix) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

/** 假 dsh：记下参数/环境/stdin/本轮 patch，再吐指定事件行，按 exit 退出 */
function fakeDsh(t, events, { exit = 0, stderr = '' } = {}) {
  const dir = tmp(t, 'letoy-dsh-test-');
  const out = path.join(dir, 'out');
  fs.mkdirSync(out);
  const lines = events.map((e) => typeof e === 'string' ? e : JSON.stringify(e));
  fs.writeFileSync(path.join(dir, 'events'), lines.join('\n') + '\n');
  const bin = path.join(dir, 'dsh');
  fs.writeFileSync(bin, `#!/bin/sh
printf '%s\\n' "$@" > '${out}/args'
env > '${out}/env'
cat > '${out}/stdin'
while [ $# -gt 0 ]; do [ "$1" = --patch ] && cp "$2" '${out}/patch'; shift; done
cat '${dir}/events'
${[].concat(stderr || []).map((l) => `printf '%s\\n' '${l}' >&2`).join("\n")}
exit ${exit}
`);
  fs.chmodSync(bin, 0o755);
  const read = (name) => fs.readFileSync(path.join(out, name), 'utf8');
  return { bin, read, args: () => read('args').trim().split('\n') };
}

test('dsh adapter：headless --json + 权限/审批旗标，stdin 喂任务，会话与正文取自事件', async (t) => {
  const f = fakeDsh(t, TOOL_RUN);
  const seen = [];
  const r = await runDsh({ bin: f.bin, prompt: '-开头也不会被当成参数', cwd: os.tmpdir(), onEvent: (e) => seen.push(e) });
  assert.equal(r.session, SID);
  assert.equal(r.text, '跑完了，输出是 hi。');
  const args = f.args();
  assert.deepEqual(args.slice(0, 2), ['--profile', 'headless']);
  assert.ok(args.includes('--json'));
  assert.deepEqual(args.slice(args.indexOf('--permission-mode'), args.indexOf('--permission-mode') + 2), ['--permission-mode', 'danger-full-access']);
  assert.deepEqual(args.slice(args.indexOf('--approval-policy'), args.indexOf('--approval-policy') + 2), ['--approval-policy', 'never']);
  assert.equal(args.at(-1), '-');
  assert.ok(!args.includes('--session-id'));
  assert.equal(f.read('stdin'), '-开头也不会被当成参数');
  assert.match(f.read('env'), /^DSH_TELEMETRY_DISABLED=1$/m);
  // adapter 给事件补的字段：session 带本轮模型、text/thinking 带第几步
  assert.equal(seen.find((e) => e.type === 'session').model, 'deepseek-flash');
  assert.deepEqual(seen.filter((e) => e.type === 'text').map((e) => e.letoyStep), [1, 2]);
  assert.ok(seen.some((e) => e.type === 'letoy.status'));
});

test('dsh adapter：续聊带 --session-id；模型/强度写进本轮 patch，强度就近映射到 dsh 档位', async (t) => {
  const f = fakeDsh(t, TOOL_RUN);
  await runDsh({ bin: f.bin, prompt: 'x', session: SID, model: 'deepseek-v4-pro', effort: 'max', cwd: os.tmpdir() });
  const args = f.args();
  assert.equal(args[args.indexOf('--session-id') + 1], SID);
  const patch = f.read('patch');
  assert.match(patch, /- id: agent-default-model\n  config:\n    provider: "deepseek-official"\n    model: "deepseek-v4-pro"\n    reasoningEffort: "max"/);
  assert.match(patch, /- id: session-title\n  disabled: true/);
  assert.match(turnPatch({ effort: 'medium' }), /model: "deepseek-flash"\n    reasoningEffort: "high"/);
  assert.match(turnPatch({ effort: 'none' }), /reasoningEffort: "off"/);
  assert.doesNotMatch(turnPatch({}), /reasoningEffort/);
  // 模型名里有 YAML 特殊字符也只是一个双引号标量
  assert.match(turnPatch({ model: 'a: b"#c' }), /model: "a: b\\"#c"/);
});

test('dsh 输出上限：非 DeepSeek 官方端点压到 32768（GLM 拒收 >131072），官方/未注入端点沿用 dsh 默认', async (t) => {
  assert.equal(maxTokensFor('https://api.deepseek.com/anthropic'), null);
  assert.equal(maxTokensFor(''), null);
  assert.equal(maxTokensFor('https://open.bigmodel.cn/api/anthropic'), 32768);
  assert.match(turnPatch({ maxTokens: 32768 }), /- id: llm-deepseek\n  config:\n    maxTokens: 32768\n/);
  assert.doesNotMatch(turnPatch({}), /llm-deepseek/);
  const glm = fakeDsh(t, TOOL_RUN);
  await runDsh({ bin: glm.bin, prompt: 'x', env: { DEEPSEEK_API_KEY: 'k', DEEPSEEK_BASE_URL: 'https://open.bigmodel.cn/api/anthropic' }, cwd: os.tmpdir() });
  assert.match(glm.read('patch'), /maxTokens: 32768/);
  const official = fakeDsh(t, TOOL_RUN);
  await runDsh({ bin: official.bin, prompt: 'x', env: { DEEPSEEK_API_KEY: 'k', DEEPSEEK_BASE_URL: 'https://api.deepseek.com/anthropic' }, cwd: os.tmpdir() });
  assert.doesNotMatch(official.read('patch'), /maxTokens/);
  process.env.LETOY_DSH_MAX_TOKENS = '65536';
  t.after(() => { delete process.env.LETOY_DSH_MAX_TOKENS; });
  assert.equal(maxTokensFor('https://api.deepseek.com/anthropic'), 65536);
});

test('dsh adapter：只读映射 read-only；acceptEdits 不支持直接拒', async (t) => {
  const f = fakeDsh(t, TOOL_RUN);
  await runDsh({ bin: f.bin, prompt: 'x', permissionMode: 'readonly', cwd: os.tmpdir() });
  assert.equal(f.args()[f.args().indexOf('--permission-mode') + 1], 'read-only');
  await assert.rejects(runDsh({ bin: f.bin, prompt: 'x', permissionMode: 'acceptEdits' }), { code: 'bad_permission_mode' });
});

test('dsh adapter：图片以路径交给 read_image 工具', async (t) => {
  const f = fakeDsh(t, TOOL_RUN);
  await runDsh({ bin: f.bin, prompt: '这是什么', image: '/media/a.png', cwd: os.tmpdir() });
  assert.match(f.read('stdin'), /^这是什么\n\n\[用户随消息附了一张图片：\/media\/a\.png。请先用 read_image 工具查看它/);
  assert.equal(promptWithImage('x', ''), 'x');
  // 多图（协议 15）：按顺序列出全部路径
  assert.match(promptWithImage('看', undefined, ['/media/a.jpg', '/media/b.jpg']),
    /附了 2 张图片（按顺序）：\/media\/a\.jpg、\/media\/b\.jpg。请先用 read_image 工具逐张查看/);
  assert.match(promptWithImage('看', '', ['/media/a.jpg']), /附了一张图片：\/media\/a\.jpg/);
});

test('dsh adapter：401 归 auth、会话不存在归 resume_gone、Key 不进错误文本', async (t) => {
  const auth = fakeDsh(t, [
    { type: 'session', sessionId: SID, cwd: '/tmp' },
    { type: 'final', sessionId: SID, reason: { kind: 'error', error: { message: 'invalid api key sk-abcdef1234567890', code: 'AUTH', status: 401 } }, text: '' },
  ], { exit: 1, stderr: 'dsh: AUTH: invalid api key' });
  const e1 = await runDsh({ bin: auth.bin, prompt: 'x', env: { DEEPSEEK_API_KEY: 'sk-abcdef1234567890' }, cwd: os.tmpdir() }).catch((e) => e);
  assert.equal(e1.code, 'worker_failed');
  assert.equal(e1.kind, 'auth');
  assert.doesNotMatch(e1.message, /abcdef1234567890/);
  const gone = fakeDsh(t, [{ type: 'error', message: `session "${SID}" does not exist; omit --session-id to start a new Session` }], { exit: 1 });
  const e2 = await runDsh({ bin: gone.bin, prompt: 'x', session: SID, cwd: os.tmpdir() }).catch((e) => e);
  assert.equal(e2.kind, 'resume_gone');
  // 没有任何结构化事件就退出：报退出码 + stderr 尾（滤掉 dsh 自己的 warning 行）
  const crash = fakeDsh(t, [], { exit: 3, stderr: ['dsh: warning: 1 entry did not activate', 'Error: boom'] });
  const e3 = await runDsh({ bin: crash.bin, prompt: 'x', cwd: os.tmpdir() }).catch((e) => e);
  assert.equal(e3.code, 'worker_exit');
  assert.match(e3.message, /boom/);
  assert.doesNotMatch(e3.message, /warning/);
});

test('dsh 空闲超时：无输出整组结束并报 worker_idle', async (t) => {
  const dir = tmp(t, 'letoy-dsh-idle-');
  const bin = path.join(dir, 'dsh');
  fs.writeFileSync(bin, '#!/bin/sh\ncat >/dev/null\nsleep 30\n');
  fs.chmodSync(bin, 0o755);
  const e = await runDsh({ bin, prompt: 'x', cwd: os.tmpdir(), idleTimeoutMs: 200, killGraceMs: 100 }).catch((x) => x);
  assert.equal(e.code, 'worker_idle');
});

test('dsh 步骤归一化：工具名映射、思考步、结果回填；多步正文分段，final 无损替换末段', () => {
  const w = getWorker('dsh');
  const turn = createTurn({ worker: 'dsh' });
  let step = 0, text = null;
  const steps = [];
  for (const raw of TOOL_RUN) {
    if (raw.type === 'status' && raw.phase === 'step_start') step += 1;
    const e = ['text', 'thinking'].includes(raw.type) ? { ...raw, letoyStep: step } : raw;
    steps.push(...turn.apply(w.stepsOf(e)));
    const t = turn.text(e, w.textOf(e));
    if (t != null) text = t;
  }
  assert.equal(text, '我先跑个命令。\n\n跑完了，输出是 hi。');
  const tool = steps.filter((s) => s.id === 'toolu_1').at(-1);
  assert.equal(tool.name, 'Bash');
  assert.equal(tool.arg, 'echo hi');
  assert.equal(tool.title, '运行 echo hi');
  assert.equal(tool.status, 'ok');
  assert.equal(tool.detail.output, 'hi\n');
  const think = steps.find((s) => s.kind === 'thinking');
  assert.equal(think.title, '思考：让我想想……');
  assert.equal(think.detail.output, '让我想想……\n第二行');
  // text 事件被 dsh 按 8KB 截断时，final 的全文替换末段
  const t2 = createTurn({ worker: 'dsh' });
  t2.text({ type: 'text', letoyStep: 1 }, 'abc…');
  assert.equal(t2.text({ type: 'final' }, 'abcdef 全文'), 'abcdef 全文');
  assert.equal(t2.text({ type: 'final' }, ''), null);
  // web_search 的 queries 数组拼成参数
  const ws = dshSteps({ type: 'tool_call', callId: 'c', tool: 'web_search', input: { queries: ['a', 'b'] } })[0].step;
  assert.equal(ws.title, '联网搜索 a · b');
  assert.equal(w.modelOf({ type: 'session', model: 'deepseek-flash' }), 'deepseek-flash');
  assert.equal(w.modelOf({ type: 'text', text: 'x' }), null);
});

test('dsh Provider 注入：DEEPSEEK_API_KEY/BASE_URL，误填的 /v1 去掉、代理前缀保留', () => {
  assert.deepEqual(dshEnv({ apiKey: 'k', baseUrl: 'https://api.deepseek.com/anthropic/v1/' }),
    { DEEPSEEK_API_KEY: 'k', DEEPSEEK_BASE_URL: 'https://api.deepseek.com/anthropic' });
  assert.deepEqual(getWorker('dsh').inject({ apiKey: 'k', baseUrl: 'https://p.example/x/anthropic' }).env,
    { DEEPSEEK_API_KEY: 'k', DEEPSEEK_BASE_URL: 'https://p.example/x/anthropic' });
});

test('dsh 登录态：CLI 缺失 → cli_missing；$DSH_HOME/.env 有 DEEPSEEK_API_KEY → ready', (t) => {
  const home = tmp(t, 'letoy-dsh-home-');
  const old = process.env.LETOY_DSH_BIN;
  t.after(() => { if (old === undefined) delete process.env.LETOY_DSH_BIN; else process.env.LETOY_DSH_BIN = old; });
  process.env.LETOY_DSH_BIN = path.join(home, 'nope');
  assert.equal(probe('dsh', { home }).state, 'cli_missing');
  process.env.LETOY_DSH_BIN = fakeDsh(t, []).bin;
  assert.equal(probe('dsh', { home }).state, 'not_logged_in');
  fs.mkdirSync(path.join(home, '.dsh'));
  fs.writeFileSync(path.join(home, '.dsh/.env'), '# letoy\nDEEPSEEK_API_KEY=\n');
  assert.equal(probe('dsh', { home }).state, 'not_logged_in'); // 空值不算
  fs.writeFileSync(path.join(home, '.dsh/.env'), 'DEEPSEEK_API_KEY="sk-1"\n');
  assert.equal(probe('dsh', { home }).state, 'ready');
  assert.equal(probe('dsh', { home, provider: { apiKey: 'k' } }).mode, 'provider');
});

function request(sock, method, pathname, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const req = http.request({ socketPath: sock, method, path: pathname,
      headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {} },
    (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, raw }));
    });
    req.on('error', reject);
    req.end(payload);
  });
}

test('/chat 端到端：dsh 走 Provider——注入 key/端点、身份块骑消息尾、步骤/正文/meta 落库、续聊带会话', async (t) => {
  const home = loggedInHome(t);
  const f = fakeDsh(t, TOOL_RUN);
  const old = process.env.LETOY_DSH_BIN;
  process.env.LETOY_DSH_BIN = f.bin;
  t.after(() => { if (old === undefined) delete process.env.LETOY_DSH_BIN; else process.env.LETOY_DSH_BIN = old; });
  const store = openStore(tmp(t, 'letoy-dsh-store-'));
  const server = createApiServer({ version: 'test', node: 'test', store });
  const sock = path.join(os.tmpdir(), `letoy-dsh-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });

  // 未配 Provider 且没写 key 文件 → 409 引导登录
  let r = await request(sock, 'POST', '/chat', { msg: 'hi', worker: 'dsh', cwd: home });
  assert.equal(r.code, 409);
  assert.equal(JSON.parse(r.raw).error, 'not_logged_in');

  r = await request(sock, 'POST', '/providers', { worker: 'dsh', name: 'DeepSeek', baseUrl: 'https://api.deepseek.com/anthropic',
    apiKey: 'sk-test-key', activate: true });
  assert.equal(r.code, 200, r.raw);
  const pid = JSON.parse(r.raw).provider.id;
  r = await request(sock, 'POST', '/workers/dsh/selection', { providerId: pid, model: 'deepseek-v4-pro', effort: 'max' });
  assert.equal(r.code, 200, r.raw);

  r = await request(sock, 'POST', '/chat', { msg: '跑一下', worker: 'dsh', cwd: home });
  assert.equal(r.code, 200, r.raw);
  const lines = r.raw.trim().split('\n').map((l) => JSON.parse(l));
  const start = lines.find((l) => l.event === 'start');
  assert.deepEqual(start.runtime, { worker: 'dsh', auth: 'provider', name: 'DeepSeek', model: 'deepseek-v4-pro', effort: 'max' });
  const done = lines.find((l) => l.event === 'done');
  assert.equal(done.status, 'ok');
  assert.equal(lines.filter((l) => l.event === 'text').at(-1).text, '我先跑个命令。\n\n跑完了，输出是 hi。');
  assert.ok(lines.some((l) => l.event === 'step' && l.step.name === 'Bash'));
  const env = f.read('env');
  assert.match(env, /^DEEPSEEK_API_KEY=sk-test-key$/m);
  assert.match(env, /^DEEPSEEK_BASE_URL=https:\/\/api\.deepseek\.com\/anthropic$/m);
  assert.match(f.read('patch'), /model: "deepseek-v4-pro"\n    reasoningEffort: "max"/);
  const stdin = f.read('stdin');
  assert.match(stdin, /^跑一下\n<system-reminder>\n\[letoy 运行时身份/);
  assert.match(stdin, /Worker：DeepSeek dsh（DeepSeek Harness \(dsh\) CLI）/);
  assert.match(stdin, /模型：deepseek-v4-pro/);

  const session = start.session;
  const msgs = store.messages(session);
  assert.equal(msgs.at(-1).role, 'assistant');
  assert.equal(msgs.at(-1).text, '我先跑个命令。\n\n跑完了，输出是 hi。');
  assert.equal(JSON.parse(msgs.at(-1).meta).worker, 'dsh');

  r = await request(sock, 'POST', '/chat', { msg: '继续', worker: 'dsh', session });
  assert.equal(r.code, 200, r.raw);
  assert.equal(f.args()[f.args().indexOf('--session-id') + 1], SID);
});
