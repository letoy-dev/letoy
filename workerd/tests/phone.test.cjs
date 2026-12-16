'use strict';
// 操作手机（docs/phone-ctrl.md）：workerd 侧的按轮门控、任务登记/续租/撤销、内置 phone MCP 注入，
// 以及 stdio 小桥 cli/phone-mcp.cjs。App 那端用一个假的抽象 socket 服务器代替。
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const net = require('node:net');
const path = require('node:path');
const http = require('node:http');
const { spawn } = require('node:child_process');
const { loggedInHome } = require('./auth-fixture.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');
const { createCaps } = require('../lib/caps.cjs');
const phone = require('../lib/phone.cjs');
const { codexMcpArgs, dshMcpPatch } = require('../lib/mcp.cjs');

const tmp = (p) => fs.mkdtempSync(path.join(os.tmpdir(), p));

/** 假 App：抽象 socket，记下收到的 hello；mcp 连接回 {"ok":true} 后把每条 JSON-RPC 原样回声 */
async function fakeApp(t, { refuse = false } = {}) {
  const name = `letoy-test-${process.pid}-${Math.random().toString(36).slice(2)}.phone`;
  const seen = [];
  const server = net.createServer((c) => {
    let buf = '';
    let role = null;
    c.on('data', (d) => {
      buf += d.toString('utf8');
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i);
        buf = buf.slice(i + 1);
        const m = JSON.parse(line);
        if (!role) {
          role = m.role;
          seen.push(m);
          if (m.role === 'admin') {
            if (refuse) c.end(JSON.stringify({ ok: false, code: 'PHONE_DISABLED', error: '手机控制已关闭' }) + '\n');
            else if (m.op === 'register') c.end(JSON.stringify({ ok: true, taskId: 'task-abcdef12' }) + '\n');
            else c.end(JSON.stringify({ ok: true }) + '\n');
          } else if (m.role === 'mcp') {
            c.write(JSON.stringify({ ok: m.taskId === 'task-abcdef12', error: 'bad task' }) + '\n');
          }
          continue;
        }
        if (m.id !== undefined) c.write(JSON.stringify({ jsonrpc: '2.0', id: m.id, result: { echo: m.method } }) + '\n');
      }
    });
  });
  await new Promise((r) => server.listen('\0' + name, r));
  t.after(() => server.close());
  return { sock: '@' + name, seen };
}

function fakeBin(lines) {
  const dir = tmp('letoy-fake-');
  const bin = path.join(dir, 'fake');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return { bin, dir };
}

function call(sock, method, p, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const r = http.request({ socketPath: sock, method, path: p,
      headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {} }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ status: res.statusCode, body: raw ? JSON.parse(raw.trim().split('\n').pop()) : null, raw }));
    });
    r.on('error', reject);
    r.end(payload);
  });
}

async function startApi(t) {
  loggedInHome(t);
  const stateDir = tmp('letoy-state-');
  const store = openStore(stateDir);
  const caps = createCaps({ stateDir, skillsDir: path.join(stateDir, 'skills'), knownWorkers: () => ['claude', 'codex', 'dsh'] });
  const server = createApiServer({ version: 'test', node: 'test', store, stateDir, caps });
  const sock = path.join(os.tmpdir(), `letoy-phone-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  return { sock, caps };
}

const wait = (ms) => new Promise((r) => setTimeout(r, ms));

test('认「操作手机」轮：phone:true 或消息前缀', () => {
  assert.equal(phone.isPhoneTurn({ phone: true }, '打开微信'), true);
  assert.equal(phone.isPhoneTurn({}, '操作手机：打开微信'), true);
  assert.equal(phone.isPhoneTurn({}, '  操作手机: 打开设置'), true);
  assert.equal(phone.isPhoneTurn({}, '帮我写个脚本操作手机'), false);
  assert.equal(phone.sockPath('@a.b.phone'), '\0a.b.phone');
  assert.equal(phone.sockPath('/tmp/x.sock'), '/tmp/x.sock');
});

test('MCP 翻译带上工具超时：codex tool_timeout_sec / dsh toolCallTimeoutMs', () => {
  const e = phone.mcpEntry('task-abcdef12', '@x.phone');
  assert.equal(e.name, 'phone');
  assert.deepEqual(e.env, { LETOY_PHONE_SOCK: '@x.phone', LETOY_PHONE_TASK: 'task-abcdef12' });
  assert.match(e.args[0], /cli\/phone-mcp\.cjs$/);
  assert.ok(codexMcpArgs([e]).includes('mcp_servers.phone.tool_timeout_sec=330'));
  assert.match(dshMcpPatch([e]).join('\n'), /"toolCallTimeoutMs":330000/);
});

const needLinuxAbstractSock = process.platform !== 'linux' ? 'abstract Unix socket is Linux-only' : false;
test('beginTurn：登记 → 续租 → 撤销；服务不在 / 拒绝时退成说明', { skip: needLinuxAbstractSock }, async (t) => {
  const app = await fakeApp(t);
  const req = (p) => phone.request(p, { sock: phone.sockPath(app.sock) });
  const ph = await phone.beginTurn({ worker: 'claude', session: 's1', req });
  assert.equal(ph.taskId, 'task-abcdef12');
  assert.match(ph.note, /mcp__phone__begin/);
  await ph.finish('USER_STOPPED');
  await ph.finish(); // 幂等
  assert.deepEqual(app.seen.map((m) => m.op), ['register', 'revoke']);
  assert.equal(app.seen[1].phase, 'USER_STOPPED');

  const off = await phone.beginTurn({ worker: 'claude', session: 's1', req: (p) => phone.request(p, { sock: '\0letoy-nobody-' + process.pid }) });
  assert.equal(off.mcp, null);
  assert.match(off.note, /手机控制现在不可用/);
  const refused = await fakeApp(t, { refuse: true });
  const no = await phone.beginTurn({ worker: 'codex', session: 's2', req: (p) => phone.request(p, { sock: phone.sockPath(refused.sock) }) });
  assert.equal(no.error, 'PHONE_DISABLED');
  assert.match(no.note, /手机控制已关闭/);
  const dsh = await phone.beginTurn({ worker: 'dsh', session: 's3', mcpSupported: false, req });
  assert.equal(dsh.mcp, null);
  assert.match(dsh.note, /MCP 插件/);
});

test('stdio 小桥：握手带任务号，之后逐行转发；连不上时按 JSON-RPC 回错', { skip: needLinuxAbstractSock }, async (t) => {
  const app = await fakeApp(t);
  const runBridge = (env, lines) => new Promise((resolve) => {
    const p = spawn(process.execPath, [path.join(__dirname, '../cli/phone-mcp.cjs')], { env: { ...process.env, ...env } });
    let out = '';
    p.stdout.on('data', (d) => { out += d; });
    p.on('close', () => resolve(out.trim().split('\n').filter(Boolean).map((l) => JSON.parse(l))));
    for (const l of lines) p.stdin.write(JSON.stringify(l) + '\n');
    setTimeout(() => p.stdin.end(), 300);
  });
  const msgs = [{ jsonrpc: '2.0', id: 1, method: 'initialize', params: {} },
    { jsonrpc: '2.0', method: 'notifications/initialized' },
    { jsonrpc: '2.0', id: 2, method: 'tools/list' }];
  let out = await runBridge({ LETOY_PHONE_SOCK: app.sock, LETOY_PHONE_TASK: 'task-abcdef12' }, msgs);
  assert.deepEqual(out.map((m) => [m.id, m.result.echo]), [[1, 'initialize'], [2, 'tools/list']]);
  assert.deepEqual(app.seen.at(-1), { role: 'mcp', taskId: 'task-abcdef12' });
  out = await runBridge({ LETOY_PHONE_SOCK: app.sock, LETOY_PHONE_TASK: 'wrong-task-1' }, msgs);
  assert.deepEqual(out.map((m) => m.id), [1, 2]);
  assert.match(out[0].error.message, /bad task/);
  out = await runBridge({ LETOY_PHONE_SOCK: '@letoy-nobody-' + process.pid, LETOY_PHONE_TASK: 'task-abcdef12' }, msgs);
  assert.match(out[1].error.message, /手机控制服务不可用/);
});

test('/chat：phone:true 落成前缀、登记任务、只本轮注入 phone MCP，轮末撤销；普通轮不给', { skip: needLinuxAbstractSock }, async (t) => {
  const app = await fakeApp(t);
  process.env.LETOY_PHONE_SOCK = app.sock;
  const { bin, dir } = fakeBin([
    'n=$(ls "$0".in.* 2>/dev/null | wc -l)',
    'cat > "$0.in.$n"',
    'echo "$MCP_TOOL_TIMEOUT" > "$0.env.$n"',
    'prev=""; for a in "$@"; do [ "$prev" = "--mcp-config" ] && cp "$a" "$0.mcp.$n"; prev="$a"; done',
    `echo '{"type":"system","subtype":"init","session_id":"cc-1"}'`,
    `echo '{"type":"result","subtype":"success","session_id":"cc-1","result":"ok"}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => {
    delete process.env.LETOY_CLAUDE_BIN; delete process.env.LETOY_PHONE_SOCK;
    fs.rmSync(dir, { recursive: true, force: true });
  });
  const { sock } = await startApi(t);
  let r = await call(sock, 'POST', '/chat', { msg: '打开设置看电池', worker: 'claude', phone: true });
  assert.equal(r.body.event, 'done', r.raw);
  const session = r.body.session;
  const input = fs.readFileSync(`${bin}.in.0`, 'utf8');
  assert.match(input, /操作手机：打开设置看电池/);
  assert.match(input, /\[letoy 操作手机 · 本轮有效\]/);
  const cfg = JSON.parse(fs.readFileSync(`${bin}.mcp.0`, 'utf8'));
  assert.deepEqual(cfg.mcpServers.phone.env, { LETOY_PHONE_SOCK: app.sock, LETOY_PHONE_TASK: 'task-abcdef12' });
  assert.equal(fs.readFileSync(`${bin}.env.0`, 'utf8').trim(), '330000');
  await wait(50);
  assert.deepEqual(app.seen.map((m) => m.op), ['register', 'revoke']);
  assert.deepEqual([app.seen[0].worker, app.seen[0].session, app.seen[1].phase], ['claude', session, 'FINISHED']);

  // 普通轮：不登记、不给 phone MCP、不带说明
  r = await call(sock, 'POST', '/chat', { msg: '随便聊聊', worker: 'claude', session });
  assert.equal(r.body.event, 'done', r.raw);
  assert.doesNotMatch(fs.readFileSync(`${bin}.in.1`, 'utf8'), /letoy 操作手机/);
  assert.ok(!fs.existsSync(`${bin}.mcp.1`));
  assert.equal(app.seen.length, 2);
  const detail = await call(sock, 'GET', `/sessions/${session}`);
  assert.deepEqual(detail.body.messages.filter((m) => m.role === 'user').map((m) => m.text), ['操作手机：打开设置看电池', '随便聊聊']);
});
