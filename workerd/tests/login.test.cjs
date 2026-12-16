'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { openStore } = require('../lib/store.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { runClaude } = require('../lib/claude.cjs');

const local = 'https://claude.ai/oauth/authorize?client_id=example&redirect_uri=http%3A%2F%2Flocalhost%3A54545%2Fcallback&state=state123';
const manual = 'https://console.anthropic.com/oauth/authorize?redirect_uri=https%3A%2F%2Fconsole.anthropic.com%2Foauth%2Fcode%2Fcallback&state=state123';
// 模拟 Claude CLI 授权链接，使用示例客户端 ID、PKCE 参数和状态值。
const cai = 'https://claude.com/cai/oauth/authorize?code=true&client_id=00000000-0000-4000-8000-000000000004&response_type=code&redirect_uri=https%3A%2F%2Fplatform.claude.com%2Foauth%2Fcode%2Fcallback&scope=org%3Acreate_api_key+user%3Aprofile&code_challenge=fixture_challenge_0000000000000000000000000&code_challenge_method=S256&state=fixture_state_00000000000000000000000000000';
const codex = 'https://auth.openai.com/oauth/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fauth%2Fcallback&state=state123';
const print = (s) => `printf '%s\\n' '${s}'`;
const credentials = `mkdir -p "$HOME/.claude"; printf '%s' '{"claudeAiOauth":{"accessToken":"fixture"}}' > "$HOME/.claude/.credentials.json"`;
const codexCredentials = `mkdir -p "$HOME/.codex"; printf '%s' '{"tokens":{"access_token":"fixture"}}' > "$HOME/.codex/auth.json"`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn, timeout = 10000) {
  const start = Date.now();
  while (Date.now() - start < timeout) { const value = await fn(); if (value) return value; await sleep(10); }
  assert.fail('等待登录条件超时');
}
async function fixture(t, script, loginOptions = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-login-'));
  const stateDir = path.join(dir, 'state');
  const keys = ['HOME', 'LETOY_STATE_DIR', 'LETOY_CLAUDE_BIN', 'LETOY_CODEX_BIN'];
  const old = Object.fromEntries(keys.map((key) => [key, process.env[key]]));
  process.env.HOME = dir; process.env.LETOY_STATE_DIR = stateDir;
  const bin = path.join(dir, 'fake-cli');
  process.env.LETOY_CLAUDE_BIN = process.env.LETOY_CODEX_BIN = bin;
  const writeScript = (body) => fs.writeFileSync(bin, `#!/bin/sh
if [ "$*" = 'auth status' ]; then
  test -s "$HOME/.claude/.credentials.json" || test -n "$CLAUDE_CODE_OAUTH_TOKEN"
  exit $?
fi
if [ "$*" = 'login status' ]; then test -s "$HOME/.codex/auth.json"; exit $?; fi
${body}
`, { mode: 0o755 });
  writeScript(script);
  const store = openStore(stateDir);
  // BSD script lacks util-linux -qfec. Keep the fake CLI in a real detached
  // process group and exercise the production PTY command on Linux CI.
  const spawnLogin = process.platform === 'darwin'
    ? (_, args, opts) => spawn('/bin/sh', ['-c', args[1].replace('stty cols 4000 rows 50 -echo;', '')], opts)
    : spawn;
  const server = createApiServer({ store, stateDir, loginOptions: { spawnLogin, killGraceMs: 40, ...loginOptions } });
  const sock = path.join(dir, 'api.sock');
  await new Promise((r) => server.listen(sock, r));
  const request = (method, route, body) => new Promise((resolve, reject) => {
    const req = http.request({ socketPath: sock, method, path: route }, (res) => {
      let raw = ''; res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ status: res.statusCode, ...JSON.parse(raw) }));
    });
    req.on('error', reject); req.end(body === undefined ? undefined : JSON.stringify(body));
  });
  const post = (action, body = {}) => request('POST', '/login/' + action, body);
  const get = (query) => request('GET', '/login/status?' + query);
  const jobAt = (id, state) => until(async () => {
    const result = await get('id=' + id);
    return result.job?.state === state ? result.job : false;
  });
  const events = [];
  const subscription = http.get({ socketPath: sock, path: '/events' }, (res) => {
    let buf = '';
    res.on('data', (d) => {
      buf += d;
      let at;
      while ((at = buf.indexOf('\n')) >= 0) { events.push(JSON.parse(buf.slice(0, at))); buf = buf.slice(at + 1); }
    });
  });
  subscription.on('error', () => {});
  await until(() => events.length);
  t.after(async () => {
    await post('cancel', { worker: 'claude' }); await post('cancel', { worker: 'codex' });
    subscription.destroy(); await sleep(100);
    await new Promise((r) => server.close(r)); store.close();
    for (const key of keys) { if (old[key] === undefined) delete process.env[key]; else process.env[key] = old[key]; }
    fs.rmSync(dir, { recursive: true, force: true });
  });
  return { dir, stateDir, store, server, sock, bin, post, get, request, jobAt, events, writeScript };
}

test('URL：3 行硬折行、ANSI、OSC8 分块，callback 完整；start 立即返回 starting', async (t) => {
  for (const osc of [false, true]) await t.test(osc ? 'OSC8 隐藏链接' : '折行链接', async (t) => {
    const output = osc
      ? `printf '\\033]8;;%s\\033' '${local}'; sleep 0.02; printf '\\\\点击授权\\033]8;;\\033\\\\\\n'`
      : `printf '\\033[32m%s\\n%s\\n%s\\033[0m\\n下一步请打开浏览器\\n' '${local.slice(0, 49)}' '${local.slice(49, 92)}' '${local.slice(92)}'`;
    const f = await fixture(t, output + '\nsleep 30');
    const start = await f.post('start', { worker: 'claude' });
    assert.equal(start.status, 200); assert.equal(start.job.state, 'starting');
    const job = await f.jobAt(start.job.id, 'awaiting_browser');
    assert.equal(job.url, local); assert.equal(job.callback, 'http://localhost:54545/callback');
    assert.ok(job.updatedAt >= job.startedAt);
    assert.deepEqual(Object.keys(job).sort(), ['id', 'worker', 'method', 'state', 'url', 'userCode', 'needsCode', 'callback', 'startedAt', 'updatedAt', 'expiresAt', 'account', 'error', 'tail'].sort());
    assert.ok(f.events.some((e) => e.type === 'login.update' && e.job.state === 'starting'));
  });
});

test('并发：同 worker/method reused、另一 method busy；错误 worker/method/missing', async (t) => {
  const f = await fixture(t, print(local) + '\nsleep 30');
  const first = await f.post('start', { worker: 'claude' });
  const again = await f.post('start', { worker: 'claude' });
  assert.equal(again.reused, true); assert.equal(again.job.id, first.job.id);
  const busy = await f.post('start', { worker: 'claude', method: 'token' });
  assert.equal(busy.status, 409); assert.equal(busy.error, 'login_busy'); assert.equal(busy.job.id, first.job.id);
  assert.equal((await f.post('start', { worker: 'bad' })).error, 'bad_worker');
  assert.equal((await f.post('start', { worker: 'codex', method: 'token' })).error, 'login_unsupported');
  assert.equal((await f.get('worker=bad')).status, 400);
  assert.equal((await f.get('id=missing')).error, 'login_not_found');
  process.env.LETOY_CODEX_BIN = path.join(f.dir, 'missing');
  assert.equal((await f.post('start', { worker: 'codex' })).status, 503);
});

test('已登录拒绝 start，force 起任务；hello 列出非终态任务', async (t) => {
  const f = await fixture(t, print(local) + '\nsleep 30');
  fs.mkdirSync(path.join(f.dir, '.claude'));
  fs.writeFileSync(path.join(f.dir, '.claude/.credentials.json'), '{"claudeAiOauth":{"accessToken":"test"}}');
  const denied = await f.post('start', { worker: 'claude' });
  assert.equal(denied.status, 409); assert.equal(denied.error, 'already_logged_in');
  const start = await f.post('start', { worker: 'claude', force: true });
  assert.equal(start.status, 200);
  const hello = await new Promise((resolve) => {
    const req = http.get({ socketPath: f.sock, path: '/events' }, (res) => {
      let pending = '';
      res.setEncoding('utf8');
      res.on('data', (d) => {
        pending += d;
        if (pending.includes('\n')) { req.destroy(); resolve(JSON.parse(pending.split('\n')[0])); }
      });
    });
  });
  assert.equal(hello.logins[0].id, start.job.id);
});

test('input 校验、重试 code、脱敏（包含 CLI 主动回显），不记录授权 code', async (t) => {
  const script = `${print(manual)}
printf 'Paste code here >'
read code
printf '%s\\n' "$code"
echo 'invalid code; Paste code again >'
read code
printf '%s\\n' "$code"
${credentials}
exit 0`;
  const f = await fixture(t, script);
  const { job } = await f.post('start', { worker: 'claude' });
  await f.jobAt(job.id, 'awaiting_code');
  for (const code of ['', ' ', 'a'.repeat(2049), 'a\nb', 'a\x00b', 'a\x7fb']) {
    const result = await f.post('input', { id: job.id, code });
    assert.equal(result.status, 400); assert.equal(result.error, 'bad_code');
  }
  const firstCode = 'badSecret#state';
  const input = await f.post('input', { id: job.id, code: ' ' + firstCode + ' ' });
  assert.equal(input.job.state, 'awaiting_browser'); assert.equal(input.job.needsCode, false);
  const rejected = await f.jobAt(job.id, 'awaiting_code');
  assert.equal(rejected.lastInputError, 'code_rejected'); assert.equal(rejected.error, null);
  const goodCode = 'goodSecret#state';
  await f.post('input', { id: job.id, code: goodCode });
  const done = await f.jobAt(job.id, 'succeeded');
  const conflict = await f.post('input', { id: job.id, code: 'abc' });
  assert.equal(conflict.status, 409); assert.equal(conflict.error, 'not_awaiting_code');
  assert.equal((await f.post('input', { id: 'missing', code: 'abc' })).status, 404);
  assert.ok(!JSON.stringify(done).includes(firstCode)); assert.ok(!JSON.stringify(done).includes(goodCode));
  assert.ok(!JSON.stringify(f.events).includes(firstCode)); assert.ok(!JSON.stringify(f.events).includes(goodCode));
});

test('成功后重探并切 selection；useAfterLogin:false 保留 Provider', async (t) => {
  for (const useAfterLogin of [undefined, false]) await t.test(String(useAfterLogin), async (t) => {
    const f = await fixture(t, print(local) + '\nsleep 0.1\n' + credentials);
    const provider = await f.request('POST', '/providers', { worker: 'claude', name: 'fixture', baseUrl: 'https://example.com', apiKey: 'test', activate: true });
    assert.equal(provider.status, 200);
    const pid = f.store.activeProviderId('claude'); assert.ok(pid);
    const started = await f.post('start', { worker: 'claude', useAfterLogin });
    await f.jobAt(started.job.id, 'succeeded');
    assert.equal(f.store.activeProviderId('claude'), useAfterLogin === false ? pid : null);
    await until(() => f.events.some((e) => e.type === 'login.update' && e.job.state === 'succeeded'));
    const states = f.events.filter((e) => e.type === 'login.update').map((e) => e.job.state);
    assert.ok(states.includes('verifying'));
    if (useAfterLogin !== false) assert.ok(f.events.some((e) => e.type === 'selection.changed' && e.selection.providerId === null));
  });
});

test('失败分类：verify_failed / cli_exited / network / unsupported / port_in_use / device_auth_disabled', async (t) => {
  for (const [worker, method, script, error] of [
    ['claude', 'oauth', print(local) + '\nexit 0', 'verify_failed'],
    ['claude', 'oauth', 'echo broken; exit 1', 'cli_exited'],
    ['codex', 'browser', 'echo "error sending request: network"; exit 1', 'network'],
    ['codex', 'browser', 'echo "address already in use port 1455"; exit 1', 'port_in_use'],
    ['codex', 'device', 'echo "device authentication is disabled"; exit 1', 'device_auth_disabled'],
    ['claude', 'oauth', 'echo "unknown command"; exit 2', 'unsupported'],
  ]) await t.test(error, async (t) => {
    const f = await fixture(t, script);
    const { job } = await f.post('start', { worker, method });
    const failed = await f.jobAt(job.id, 'failed'); assert.equal(failed.error.code, error);
    if (error === 'unsupported') assert.equal(failed.method, 'token');
  });
});

test('URL 超时、整体过期、终态 5 分钟回收（测试缩短时间）', async (t) => {
  for (const [options, script, state, error] of [
    [{ urlTimeoutMs: 120 }, 'sleep 30', 'failed', 'url_not_found'],
    [{ lifetimeMs: 150 }, print(local) + '\nsleep 30', 'expired', 'timeout'],
  ]) await t.test(error, async (t) => {
    const f = await fixture(t, script, { ...options, retentionMs: 100 });
    const { job } = await f.post('start', { worker: 'claude' });
    const done = await f.jobAt(job.id, state); assert.equal(done.error.code, error);
    await until(async () => (await f.get('id=' + job.id)).status === 404);
  });
});

test('cancel：任务 cancelled，整组 CLI 子孙被杀；终态/不存在 cancelled:false', async (t) => {
  const f = await fixture(t, `trap 'exit 0' TERM\n${print(local)}\nsleep 30 &\necho $! > "$HOME/grandchild"\nwait`);
  const { job } = await f.post('start', { worker: 'claude' });
  await f.jobAt(job.id, 'awaiting_browser');
  await until(() => fs.existsSync(path.join(f.dir, 'grandchild')));
  const pid = Number(fs.readFileSync(path.join(f.dir, 'grandchild'), 'utf8'));
  const cancel = await f.post('cancel', { worker: 'claude' });
  assert.equal(cancel.cancelled, true); assert.equal(cancel.job.state, 'cancelled');
  await until(() => {
    try { return fs.readFileSync(`/proc/${pid}/stat`, 'utf8').split(' ')[2] === 'Z'; } catch { return true; }
  });
  assert.equal((await f.post('cancel', { id: job.id })).cancelled, false);
  assert.equal((await f.post('cancel', { id: 'missing' })).cancelled, false);
  await until(() => JSON.parse(fs.readFileSync(path.join(f.stateDir, 'login-pgids.json'))).length === 0);
});

test('codex browser / device：URL、1455 callback、设备码三行范围、独立 worker 并行', async (t) => {
  const f = await fixture(t, `if [ "$*" = 'login --device-auth' ]; then
  echo 'ZZZZ-9999'
  echo 'https://auth.openai.com/codex/device'
  echo '在另一台设备继续'
  echo 'ABCD-12345'
else
  ${print(codex)}
fi
sleep 30`);
  const browser = await f.post('start', { worker: 'codex' });
  const job = await f.jobAt(browser.job.id, 'awaiting_browser');
  assert.equal(job.callback, 'http://localhost:1455/auth/callback');
  assert.equal(job.url, codex);
  await f.post('cancel', { id: job.id });
  const device = await f.post('start', { worker: 'codex', method: 'device' });
  const parsed = await until(async () => { const r = await f.get('id=' + device.job.id); return r.job?.userCode && r.job; });
  assert.equal(parsed.userCode, 'ABCD-12345'); assert.equal(parsed.url, 'https://auth.openai.com/codex/device');
  assert.equal(parsed.expiresAt - parsed.startedAt, 900000);
  const other = await f.post('start', { worker: 'claude' }); assert.equal(other.status, 200);
});

test('oauth 子命令 exit 2 自动 setup-token；token 0600、tail 20 行脱敏、adapter 仅登录模式注入', async (t) => {
  const token = 'sk-ant-oat01-verySecretToken';
  const f = await fixture(t, `if [ "$*" = 'auth login' ]; then echo 'unknown command'; exit 2; fi
${print(local)}
i=0; while [ "$i" -lt 25 ]; do echo "line $i"; i=$((i+1)); done
echo 'Bearer secretBearer eyJabc.def.ghi'
printf 'sk-ant-oat01-very'; sleep 0.02; printf 'SecretToken'
exit 0`);
  const { job } = await f.post('start', { worker: 'claude' });
  const done = await f.jobAt(job.id, 'succeeded');
  assert.equal(done.method, 'token');
  const file = path.join(f.stateDir, 'claude-oauth-token');
  assert.equal(fs.readFileSync(file, 'utf8'), token); assert.equal(fs.statSync(file).mode & 0o777, 0o600);
  assert.equal(done.tail.length, 20);
  assert.ok(!JSON.stringify(f.events).includes(token)); assert.ok(!JSON.stringify(done.tail).includes('secretBearer')); assert.ok(!JSON.stringify(done.tail).includes('eyJabc'));
  f.writeScript(`cat >/dev/null
if [ -n "$CLAUDE_CODE_OAUTH_TOKEN" ]; then text=token-present; else text=token-absent; fi
printf '{"type":"result","subtype":"success","result":"%s"}\\n' "$text"`);
  const login = await runClaude({ prompt: 'test', onEvent: () => {} }); assert.equal(login.text, 'token-present');
  const provider = await runClaude({ prompt: 'test', env: { ANTHROPIC_AUTH_TOKEN: 'provider-key' }, onEvent: () => {} });
  assert.equal(provider.text, 'token-absent');
});

test('logout：claude fallback 删两种凭据；codex CLI 清凭据；auth.changed', async (t) => {
  for (const worker of ['claude', 'codex']) await t.test(worker, async (t) => {
    const f = await fixture(t, worker === 'claude' ? 'echo "unknown command"; exit 2' : 'rm -f "$HOME/.codex/auth.json"');
    const file = path.join(f.dir, worker === 'claude' ? '.claude/.credentials.json' : '.codex/auth.json');
    fs.mkdirSync(path.dirname(file));
    fs.writeFileSync(file, worker === 'claude' ? '{"claudeAiOauth":{"accessToken":"test"}}' : '{"tokens":{"access_token":"test"}}');
    if (worker === 'claude') fs.writeFileSync(path.join(f.stateDir, 'claude-oauth-token'), 'sk-ant-oat01-test');
    const result = await f.post('logout', { worker });
    assert.equal(result.status, 200); assert.equal(result.auth.state, 'not_logged_in'); assert.equal(fs.existsSync(file), false);
    await until(() => f.events.some((e) => e.type === 'auth.changed' && e.worker === worker && e.auth.state === 'not_logged_in'));
  });
});

test('长轮询：更新时返回完整快照，终态立即返回', async (t) => {
  const f = await fixture(t, 'sleep 0.15\n' + print(local) + '\nsleep 30');
  const { job } = await f.post('start', { worker: 'claude' });
  const result = await f.get('id=' + job.id + '&wait=25000');
  assert.equal(result.job.state, 'awaiting_browser');
  await f.post('cancel', { id: job.id });
  assert.equal((await f.get('id=' + job.id + '&wait=25000')).job.state, 'cancelled');
});

test('启动清残留 login-pgids，内存任务丢失返回 404', async (t) => {
  const f = await fixture(t, print(local) + '\nsleep 30');
  const { job } = await f.post('start', { worker: 'claude' });
  await f.jobAt(job.id, 'awaiting_browser');
  const child = spawn('/bin/sh', ['-c', 'sleep 30 & wait'], { detached: true, stdio: 'ignore' });
  await once(child, 'spawn');
  t.after(() => { try { process.kill(-child.pid, 'SIGKILL'); } catch {} });
  const exited = once(child, 'exit');
  const file = path.join(f.stateDir, 'login-pgids.json');
  const records = JSON.parse(fs.readFileSync(file)); records.push({ id: 'orphan', pgid: child.pid });
  fs.writeFileSync(file, JSON.stringify(records));
  const restarted = createApiServer({ store: f.store, stateDir: f.stateDir });
  const sock = path.join(f.dir, 'restart.sock');
  await new Promise((r) => restarted.listen(sock, r));
  t.after(() => restarted.close());
  const [, signal] = await exited; assert.equal(signal, 'SIGKILL');
  assert.deepEqual(JSON.parse(fs.readFileSync(file)), []);
  const status = await new Promise((resolve) => {
    http.get({ socketPath: sock, path: '/login/status?id=' + job.id }, (res) => {
      let raw = ''; res.on('data', (d) => { raw += d; }); res.on('end', () => resolve({ status: res.statusCode, ...JSON.parse(raw) }));
    });
  });
  assert.equal(status.status, 404); assert.equal(status.error, 'login_not_found');
});

test('URL：英文正文截断、非法拼接回退逐行、忽略文档链接与无 state 链接', async (t) => {
  const f = await fixture(t, `${print('https://example.com/docs')}
${print('https://claude.ai/oauth/authorize?redirect_uri=http%3A%2F%2Flocalhost%2Fcallback')}
${print(local)}
echo 'Paste this link into your browser.'
echo '%not-a-valid-escape'
sleep 30`);
  const { job } = await f.post('start', { worker: 'claude' });
  const parsed = await f.jobAt(job.id, 'awaiting_browser');
  assert.equal(parsed.url, local);
});

test('URL：claude.com/cai 新格式，折行且 CLI 重打两遍粘连也能提取', async (t) => {
  // 模拟终端输出：URL 按终端宽度折行、打完一遍紧接着再打一遍（行间无空行）
  const f = await fixture(t, `echo 'Opening browser to sign in…'
echo 'If the browser didn'"'"'t open, visit:'
echo 'https://claude.com/cai/oauth/authorize?code=true&client_id=00000000-0000-4000'
echo '-8000-000000000004&response_type=code&redirect_uri=https%3A%2F%2Fplatform'
echo '.claude.com%2Foauth%2Fcode%2Fcallback&scope=org%3Acreate_api_key+user%3Aprofile'
echo '&code_challenge=fixture_challenge_0000000000000000000000000&code_challenge_method=S256'
echo '&state=fixture_state_00000000000000000000000000000'
printf '%s' 'https://claude.com/cai/oauth/authorize?code=true&client_id=00000000-0000-4000-8000-000000000004&response_type=code&redirect_uri=https%3A%2F%2Fplatform.claude.com%2Foauth%2Fcode%2Fcallback&scope=org%3Acreate_api_key+user%3Aprofile&code_challenge=fixture_challenge_0000000000000000000000000&code_challenge_method=S256&state=fixture_state_00000000000000000000000000000'
sleep 30`);
  const { job } = await f.post('start', { worker: 'claude' });
  const parsed = await f.jobAt(job.id, 'awaiting_browser');
  assert.equal(parsed.url, cai);
});

test('spawn_failed：pty 进程因 cwd 不存在无法启动', async (t) => {
  const f = await fixture(t, 'sleep 30');
  process.env.HOME = path.join(f.dir, 'missing-home');
  const result = await f.post('start', { worker: 'claude' });
  process.env.HOME = f.dir;
  assert.equal(result.status, 500); assert.equal(result.error, 'spawn_failed');
});

test('SIGTERM 被忽略时 SIGKILL 兜底；logout 先完成取消再清凭据', async (t) => {
  const f = await fixture(t, `if [ "$*" = 'auth logout' ]; then rm -f "$HOME/.claude/.credentials.json"; exit 0; fi
trap '' TERM
${print(local)}
echo $$ > "$HOME/login-pid"
while :; do sleep 1; done`);
  const { job } = await f.post('start', { worker: 'claude' });
  await f.jobAt(job.id, 'awaiting_browser');
  await until(() => fs.existsSync(path.join(f.dir, 'login-pid')));
  const pid = Number(fs.readFileSync(path.join(f.dir, 'login-pid'), 'utf8'));
  fs.mkdirSync(path.join(f.dir, '.claude'));
  fs.writeFileSync(path.join(f.dir, '.claude/.credentials.json'), '{"claudeAiOauth":{"accessToken":"fixture"}}');
  const result = await f.post('logout', { worker: 'claude' });
  assert.equal(result.status, 200); assert.equal(result.auth.state, 'not_logged_in');
  assert.equal((await f.get('id=' + job.id)).job.state, 'cancelled');
  await until(() => { try { return fs.readFileSync(`/proc/${pid}/stat`, 'utf8').split(' ')[2] === 'Z'; } catch { return true; } });
});

test('verifying 仍遵守 expiresAt；迟到的 auth 探测不能恢复 expired 或切 selection', async (t) => {
  const f = await fixture(t, `${print(local)}\n${credentials}\nexit 0`, { lifetimeMs: 350 });
  // status 单独慢返回，覆盖 CLI 已退出、仍在 verifying 的截止时间。
  fs.writeFileSync(f.bin, `#!/bin/sh
if [ "$*" = 'auth status' ]; then sleep 0.5; exit 0; fi
${print(local)}
${credentials}
`, { mode: 0o755 });
  const { job } = await f.post('start', { worker: 'claude' });
  const expired = await f.jobAt(job.id, 'expired'); assert.equal(expired.error.code, 'timeout');
  await sleep(550);
  assert.equal((await f.get('id=' + job.id)).job.state, 'expired');
  assert.ok(!f.events.some((e) => e.type === 'selection.changed'));
});

test('设备码只匹配 URL 之后三行，忽略之前及第四行的代码', async (t) => {
  const f = await fixture(t, `echo 'ZZZZ-9999 https://auth.openai.com/codex/device'
echo line1
echo line2
echo line3
echo 'ABCD-1234'
sleep 30`, { urlTimeoutMs: 400 });
  const { job } = await f.post('start', { worker: 'codex', method: 'device' });
  const failed = await f.jobAt(job.id, 'failed');
  assert.equal(failed.userCode, null); assert.equal(failed.error.code, 'url_not_found');
});

test('登录端点沿用 JSON 校验，null/数组/字符串均拒绝', async (t) => {
  const f = await fixture(t, 'sleep 30');
  for (const body of [null, [], 'code']) {
    const response = await f.post('start', body);
    assert.equal(response.status, 400); assert.equal(response.error, 'bad_json');
  }
});
