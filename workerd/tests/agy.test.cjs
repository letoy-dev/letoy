'use strict';
// API e2e uses a fake headless CLI; production new sessions use ACP.
process.env.LETOY_AGY_ACP = '0';
// agy Worker（Google Antigravity CLI --output-format stream-json）：adapter 参数/沙箱设置/MCP 插件/错误归类、
// 步骤与正文归一化、token 统计、auth 探测、/workers /providers /chat 端到端。
// 事件样本遵循 agy stream-json 格式，会话 ID 为示例值。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { runAgy, promptWithImage, agyCredFile, AGY_MODELS } = require('../lib/agy.cjs');
const { agyMcpConfig } = require('../lib/mcp.cjs');
const { agySteps, createTurn } = require('../lib/steps.cjs');
const { getWorker } = require('../lib/workers.cjs');
const { probe } = require('../lib/auth.cjs');
const { tokensOf } = require('../lib/quota.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

const CID = '00000000-0000-4000-8000-000000000003';
const TOOL_RUN = [
  { event: 'init', conversation_id: CID, init: { model: 'gemini-4-neon-high', cwd: '/tmp', permission_mode: 'always-proceed' } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 0, state: 'DONE', step_type: 'user_input' } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 1, state: 'ACTIVE', step_type: 'agent_response', text_delta: '我先跑个命令。' } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 1, state: 'DONE', step_type: 'agent_response', usage: { input_tokens: 100, output_tokens: 20, cache_read_tokens: 10 } } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 2, state: 'ACTIVE', step_type: 'tool', tool_name: 'run_command', tool_info: { name: 'run_command', parameters: { CommandLine: 'echo hi' } } } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 2, state: 'DONE', step_type: 'tool', tool_name: 'run_command', tool_info: { name: 'run_command', parameters: { CommandLine: 'echo hi' }, output: 'hi\n' } } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 3, state: 'ACTIVE', step_type: 'agent_response', thinking_delta: '确认输出正常', text_delta: '跑完了，' } },
  { event: 'step_update', step_update: { conversation_id: CID, step_index: 3, state: 'DONE', step_type: 'agent_response', text_delta: '输出是 hi。', usage: { input_tokens: 50, output_tokens: 15, cache_read_tokens: 80 } } },
  { event: 'result', result: { conversation_id: CID, status: 'SUCCESS', response: '跑完了，输出是 hi。', duration_seconds: 5.2, num_turns: 1, usage: { input_tokens: 150, output_tokens: 35, cache_read_tokens: 90 } } },
];

function tmp(t, prefix) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

/** 假 agy：记下参数/stdin/settings/MCP 插件，再吐指定事件行 */
function fakeAgy(t, events, { exit = 0, stderr = '' } = {}) {
  const dir = tmp(t, 'letoy-agy-test-');
  const out = path.join(dir, 'out');
  fs.mkdirSync(out);
  const lines = events.map((e) => typeof e === 'string' ? e : JSON.stringify(e));
  fs.writeFileSync(path.join(dir, 'events'), lines.join('\n') + '\n');
  const bin = path.join(dir, 'agy');
  fs.writeFileSync(bin, `#!/bin/sh
printf '%s\\n' "$@" > '${out}/args'
cat > '${out}/stdin'
while [ $# -gt 0 ]; do
  if [ "$1" = --settings ]; then cp "$2" '${out}/settings.json'; fi
  if [ "$1" = --add-dir ]; then
    [ -f "$2/.agents/plugins/letoy-mcp/mcp_config.json" ] && cp "$2/.agents/plugins/letoy-mcp/mcp_config.json" '${out}/mcp_config.json'
  fi
  shift
done
cat '${dir}/events'
${[].concat(stderr || []).map((l) => `printf '%s\\n' '${l}' >&2`).join('\n')}
exit ${exit}
`);
  fs.chmodSync(bin, 0o755);
  const read = (name) => fs.readFileSync(path.join(out, name), 'utf8');
  return { bin, out, read, args: () => read('args').trim().split('\n') };
}

test('agy adapter：stream-json 参数、stdin 喂消息、settings 关沙箱与会话提取', async (t) => {
  const f = fakeAgy(t, TOOL_RUN);
  const seen = [];
  const cwd = tmp(t, 'letoy-agy-cwd-');
  const r = await runAgy({ bin: f.bin, prompt: '-开头也不会被当成参数', cwd, onEvent: (e) => seen.push(e) });
  assert.equal(r.session, CID);
  assert.equal(r.text, '跑完了，输出是 hi。');
  const args = f.args();
  assert.deepEqual(args.slice(0, 4), ['--input-format', 'stream-json', '--output-format', 'stream-json']);
  assert.ok(args.includes('--dangerously-skip-permissions'));
  assert.deepEqual(args.slice(args.indexOf('--mode'), args.indexOf('--mode') + 2), ['--mode', 'auto']);
  assert.ok(!args.includes('--conversation'));
  assert.deepEqual(JSON.parse(f.read('stdin').trim()), {
    event: 'user',
    message: { content: '-开头也不会被当成参数' },
  });
  const settings = JSON.parse(f.read('settings.json'));
  assert.equal(settings.enableTerminalSandbox, false);
  assert.deepEqual(settings.trustedWorkspaces, [cwd]);
  // 临时目录轮末已清理
  const settingsArg = args[args.indexOf('--settings') + 1];
  assert.equal(fs.existsSync(path.dirname(settingsArg)), false);
  assert.ok(seen.some((e) => e.type === 'letoy.status'));
});

test('agy adapter：续聊、模型/强度、权限模式与 MCP 临时插件注入', async (t) => {
  const f = fakeAgy(t, TOOL_RUN);
  const cwd = tmp(t, 'letoy-agy-cwd-');
  const mcp = [
    { name: 'phone', transport: 'stdio', command: 'node', args: ['/workerd/cli/phone-mcp.cjs'], env: { FOO: '1' }, cwd: '/root' },
    { name: 'remote', transport: 'http', url: 'https://mcp.example/mcp', headers: { Authorization: 'Bearer x' } },
  ];
  await runAgy({
    bin: f.bin, prompt: 'hi', session: CID, model: 'gemini-4-neon-xhigh', effort: 'xhigh',
    permissionMode: 'readonly', mcp, cwd,
  });
  const args = f.args();
  assert.equal(args[args.indexOf('--conversation') + 1], CID);
  assert.equal(args[args.indexOf('--model') + 1], 'gemini-4-neon-xhigh');
  assert.equal(args[args.indexOf('--effort') + 1], 'xhigh');
  assert.deepEqual(args.slice(args.indexOf('--mode'), args.indexOf('--mode') + 2), ['--mode', 'plan']);
  assert.ok(!args.includes('--dangerously-skip-permissions'));
  assert.ok(args.includes('--add-dir'));
  const mcpCfg = JSON.parse(f.read('mcp_config.json'));
  assert.deepEqual(mcpCfg, agyMcpConfig(mcp));
  assert.equal(mcpCfg.mcpServers.phone.command, 'sh');
  assert.equal(mcpCfg.mcpServers.remote.url, 'https://mcp.example/mcp');
  const settings = JSON.parse(f.read('settings.json'));
  assert.equal(settings.trustedWorkspaces.length, 2);

  await assert.rejects(
    () => runAgy({ bin: f.bin, prompt: 'x', permissionMode: 'bogus', cwd }),
    (e) => e.code === 'bad_permission_mode',
  );
});

test('agy 步骤、多段正文、图片提示与 token 累加（不重复计 result 累计值）', () => {
  const w = getWorker('agy');
  const turn = createTurn({ worker: 'agy' });
  const totalTokens = { in: 0, out: 0 };
  for (const e of TOOL_RUN) {
    turn.apply(agySteps(e));
    turn.text(e, w.textOf(e));
    const tk = tokensOf(e);
    if (tk) { totalTokens.in += tk.in; totalTokens.out += tk.out; }
  }
  assert.equal(turn.text(), '我先跑个命令。\n\n跑完了，输出是 hi。');
  const steps = turn.toJSON();
  const tool = steps.find((s) => s.kind === 'tool');
  assert.equal(tool.name, 'Bash');
  assert.equal(tool.arg, 'echo hi');
  assert.equal(tool.status, 'ok');
  assert.equal(tool.detail.output, 'hi\n');
  const thinking = steps.find((s) => s.kind === 'thinking');
  assert.ok(thinking && thinking.detail.output === '确认输出正常');
  assert.equal(w.modelOf(TOOL_RUN[0]), 'gemini-4-neon-high');
  // 仅从 step_update(agent_response DONE) 累加，不重复加 result 里的跨轮汇总
  assert.deepEqual(totalTokens, { in: 100 + 10 + 50 + 80, out: 20 + 15 });

  // MCP 工具调用映射
  const mcpOps = agySteps({
    event: 'step_update',
    step_update: {
      step_index: 5, state: 'ACTIVE', step_type: 'tool', tool_name: 'call_mcp_tool',
      tool_info: { parameters: { ServerName: 'phone', ToolName: 'tap', x: 1 } },
    },
  });
  assert.equal(mcpOps[0].step.name, 'mcp__phone__tap');

  // 图片提示
  assert.match(promptWithImage('看图', null, ['/media/a.png']), /\/media\/a\.png.*read_file/);
  assert.match(promptWithImage('对比', null, ['/media/a.png', '/media/b.png']), /2 张图片/);
});

test('agy 错误分类：auth / transient / resume_gone', async (t) => {
  const cwd = tmp(t, 'letoy-agy-err-');
  const fAuth = fakeAgy(t, [{ event: 'result', result: { status: 'ERROR', error: 'authentication required' } }], { exit: 1 });
  await assert.rejects(() => runAgy({ bin: fAuth.bin, prompt: 'x', cwd }), (e) => e.kind === 'auth');

  const fRate = fakeAgy(t, [{ event: 'result', result: { status: 'ERROR', error: 'HTTP 429 rate_limit exceeded' } }], { exit: 1 });
  await assert.rejects(() => runAgy({ bin: fRate.bin, prompt: 'x', cwd }), (e) => e.kind === 'transient');

  const fGone = fakeAgy(t, [{ event: 'result', result: { status: 'ERROR', error: 'conversation not found' } }], { exit: 1 });
  await assert.rejects(() => runAgy({ bin: fGone.bin, prompt: 'x', session: CID, cwd }), (e) => e.kind === 'resume_gone');
});

test('agy auth 探测与 API 端到端（无 Provider、模型目录、/chat 与续聊）', async (t) => {
  const home = tmp(t, 'letoy-agy-home-');
  const f = fakeAgy(t, TOOL_RUN);
  const oldHome = process.env.HOME;
  const oldBin = process.env.LETOY_AGY_BIN;
  process.env.HOME = home;
  process.env.LETOY_AGY_BIN = f.bin;
  t.after(() => {
    if (oldHome === undefined) delete process.env.HOME; else process.env.HOME = oldHome;
    if (oldBin === undefined) delete process.env.LETOY_AGY_BIN; else process.env.LETOY_AGY_BIN = oldBin;
  });

  // 未登录
  assert.equal(probe('agy', { home }).state, 'not_logged_in');
  // 写入 OAuth 凭据文件 → ready
  const cred = agyCredFile(home);
  fs.mkdirSync(path.dirname(cred), { recursive: true });
  fs.writeFileSync(cred, 'token-placeholder');
  assert.equal(probe('agy', { home }).state, 'ready');

  const store = openStore(path.join(home, 'state'));
  const server = createApiServer({ version: 'test', node: process.version, store, stateDir: path.join(home, 'state') });
  const sock = path.join(home, 'w.sock');
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });

  const req = (method, pathname, body) => new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const r = http.request({
      socketPath: sock, method, path: pathname,
      headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {},
    }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, raw }));
    });
    r.on('error', reject);
    r.end(payload);
  });

  // GET /workers 含 agy，supportsProvider=false，带内置模型目录
  const wRes = await req('GET', '/workers');
  assert.equal(wRes.code, 200);
  const agy = JSON.parse(wRes.raw).workers.find((x) => x.id === 'agy');
  assert.ok(agy);
  assert.equal(agy.supportsProvider, false);
  assert.equal(agy.models.length, AGY_MODELS.length);
  assert.equal(agy.auth.state, 'ready');

  // 禁止给 agy 创建第三方 Provider
  const pRes = await req('POST', '/providers', {
    name: 'Test', worker: 'agy', baseUrl: 'https://example.com', apiKey: 'k',
  });
  assert.equal(pRes.code, 400);
  assert.equal(JSON.parse(pRes.raw).error, 'provider_unsupported');

  // POST /chat 走 agy：收 start / step / text / done，观测到模型名，库里存 conversation_id
  const c1 = await req('POST', '/chat', { worker: 'agy', msg: '你好', cwd: home });
  assert.equal(c1.code, 200);
  const evts = c1.raw.trim().split('\n').map((l) => JSON.parse(l));
  const done = evts.find((e) => e.type === 'letoy' && e.event === 'done');
  assert.ok(done);
  assert.equal(done.runtime.worker, 'agy');
  assert.equal(done.runtime.model, 'gemini-4-neon-high');
  const sid = done.session;
  assert.equal(store.workerSession(sid), CID);

  // 续聊带 --conversation
  const c2 = await req('POST', '/chat', { worker: 'agy', session: sid, msg: '继续' });
  assert.equal(c2.code, 200);
  assert.equal(f.args()[f.args().indexOf('--conversation') + 1], CID);

  // /workers?probe=1 刷新解除 agy 误锁的 expired 状态
  const fAuth = fakeAgy(t, [{ event: 'result', result: { status: 'ERROR', error: '401 unauthorized' } }], { exit: 1 });
  process.env.LETOY_AGY_BIN = fAuth.bin;
  const c3 = await req('POST', '/chat', { worker: 'agy', msg: '触发401' });
  assert.equal(c3.code, 200);
  const wsExpired = JSON.parse((await req('GET', '/workers')).raw).workers.find((w) => w.id === 'agy');
  assert.equal(wsExpired.auth.state, 'expired');
  const wsRefreshed = JSON.parse((await req('GET', '/workers?probe=1')).raw).workers.find((w) => w.id === 'agy');
  assert.equal(wsRefreshed.auth.state, 'ready');
});

test('agy ACP：resume 临时失败不误判 resume_gone、stderr 裸词 credential 不误判 auth、max_tokens 正常收尾', async (t) => {
  const { runAgyAcp } = require('../lib/agy-acp.cjs');
  const cwd = tmp(t, 'letoy-agy-acp-');
  const makeAcp = (mode) => {
    const dir = tmp(t, 'letoy-fake-acp-');
    const bin = path.join(dir, 'agy');
    const script = `#!/usr/bin/env node
const readline = require('node:readline');
const rl = readline.createInterface({ input: process.stdin });
const mode = ${JSON.stringify(mode)};
rl.on('line', (line) => {
  const m = JSON.parse(line);
  const send = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
  if (m.method === 'initialize') return send({ jsonrpc: '2.0', id: m.id, result: { protocolVersion: 1 } });
  if (m.method === 'session/resume') {
    if (mode === 'transient') return send({ jsonrpc: '2.0', id: m.id, error: { code: -32000, message: 'HTTP 503 service unavailable' } });
    if (mode === 'gone') return send({ jsonrpc: '2.0', id: m.id, error: { code: -32602, message: 'session not found' } });
    return send({ jsonrpc: '2.0', id: m.id, result: {} });
  }
  if (m.method === 'session/new') return send({ jsonrpc: '2.0', id: m.id, result: { sessionId: 'acp-new-1' } });
  if (m.method === 'session/prompt') {
    if (mode === 'credential_stderr') {
      process.stderr.write('git credential helper warning\\n');
      return send({ jsonrpc: '2.0', id: m.id, error: { code: -32000, message: 'tool exited 1' } });
    }
    if (mode === 'max_tokens') {
      send({ jsonrpc: '2.0', method: 'session/update', params: { update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: '截断前的正文' } } } });
      return send({ jsonrpc: '2.0', id: m.id, result: { stopReason: 'max_tokens' } });
    }
  }
});
`;
    fs.writeFileSync(bin, script, { mode: 0o755 });
    return bin;
  };

  // 1) session/resume 503 临时故障归 transient，不归 resume_gone（避免清上下文）
  await assert.rejects(
    () => runAgyAcp({ bin: makeAcp('transient'), prompt: 'hi', session: 'acp:old-1', cwd }),
    (e) => e.kind === 'transient',
  );
  // 2) session/resume 真不存在才归 resume_gone
  await assert.rejects(
    () => runAgyAcp({ bin: makeAcp('gone'), prompt: 'hi', session: 'acp:old-1', cwd }),
    (e) => e.kind === 'resume_gone',
  );
  // 3) stderr 出现裸词 credential 不误判 auth
  await assert.rejects(
    () => runAgyAcp({ bin: makeAcp('credential_stderr'), prompt: 'hi', cwd }),
    (e) => e.kind !== 'auth',
  );
  // 4) max_tokens 保留会话与正文，不抛错
  const res = await runAgyAcp({ bin: makeAcp('max_tokens'), prompt: 'hi', cwd });
  assert.equal(res.session, 'acp:acp-new-1');
  assert.equal(res.text, '截断前的正文');
});
