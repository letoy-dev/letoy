'use strict';
// letoy-cli 子进程级回归：-m 单轮的 error 路径必须优雅一行 ⚠
// 退出 1——曾因 chatStream 在 res.on('data') 回调里同步 throw 变
// uncaughtException，main().catch 接不到，用户看到裸堆栈。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { spawn } = require('node:child_process');

const NODE = process.execPath;
const CLI = path.join(__dirname, '..', 'cli', 'letoy.cjs');
const SERVER = path.join(__dirname, '..', 'server.cjs');

function fakeClaude(lines) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-'));
  const bin = path.join(dir, 'claude-fake');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

/** sock → workerd 子进程 pid（SIGHUP 回归要用） */
const serverPids = new Map();

/** 起真 workerd 子进程（假 claude），返回 UDS 路径 */
async function startWorkerd(t, claudeBin) {
  loggedInHome(t);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-cli-'));
  const sock = path.join(dir, 'workerd.sock');
  const p = spawn(NODE, [SERVER], {
    env: {
      ...process.env,
      LETOY_SOCK: sock,
      LETOY_STATE_DIR: path.join(dir, 'state'),
      LETOY_CLAUDE_BIN: claudeBin,
      LETOY_TCP: '',
    },
    stdio: ['ignore', 'ignore', 'ignore'],
  });
  const t0 = Date.now();
  while (!fs.existsSync(sock) && Date.now() - t0 < 5000) {
    await new Promise((r) => setTimeout(r, 50));
  }
  assert.ok(fs.existsSync(sock), 'workerd 起太慢/没起');
  serverPids.set(sock, p.pid);
  t.after(() => p.kill());
  return sock;
}

function runCli(sock, args, input = '') {
  return new Promise((resolve) => {
    const p = spawn(NODE, [CLI, ...args], { env: { ...process.env, LETOY_SOCK: sock } });
    let out = '';
    let err = '';
    p.stdout.on('data', (d) => { out += d; });
    p.stderr.on('data', (d) => { err += d; });
    p.on('close', (code) => resolve({ code, out, err }));
    p.stdin.end(input);
  });
}

async function watchEvents(t, sock) {
  const events = [];
  const r = http.get({ socketPath: sock, path: '/events' }, (res) => {
    res.setEncoding('utf8');
    let buf = '';
    res.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        events.push(JSON.parse(buf.slice(0, i)));
        buf = buf.slice(i + 1);
      }
    });
  });
  t.after(() => r.destroy());
  const waitFor = async (type) => {
    const deadline = Date.now() + 5000;
    while (Date.now() < deadline) {
      const e = events.find((e) => e.type === type);
      if (e) return e;
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.fail(`没收到 ${type}`);
  };
  await waitFor('hello');
  return waitFor;
}

for (const mode of ['SIGINT', 'stop -s', 'stop']) {
  test(`letoy ${mode}：停止后台轮、广播 chat.stopped，立即续发不报 409`, async (t) => {
    const sock = await startWorkerd(t, fakeClaude([
      'IFS= read -r input',
      `case "$input" in *长任务*) sleep 0.2; echo '{"type":"system","subtype":"init","session_id":"long"}'; exec sleep 30;; esac`,
      `echo '{"type":"result","subtype":"success","session_id":"next","result":"继续成功","duration_ms":5}'`,
    ]));
    const waitFor = await watchEvents(t, sock);
    const p = spawn(NODE, [CLI, '-m', '长任务', '-n'], { env: { ...process.env, LETOY_SOCK: sock } });
    t.after(() => p.kill());
    let err = '';
    p.stderr.on('data', (d) => { err += d; });
    const closed = new Promise((resolve) => p.on('close', (code, signal) => resolve({ code, signal })));
    const start = await waitFor('chat.start');
    await waitFor('chat.event');
    if (mode === 'SIGINT') p.kill('SIGINT');
    else {
      const args = mode === 'stop -s' ? ['stop', '-s', start.session.slice(0, 8)] : ['stop'];
      const r = await runCli(sock, args);
      assert.equal(r.code, 0, r.err);
      assert.match(r.out, /已请求停止/);
    }
    const stopped = await waitFor('chat.stopped');
    assert.equal(stopped.session, start.session);
    const exit = await closed;
    assert.equal(exit.signal, null);
    assert.equal(exit.code, mode === 'SIGINT' ? 130 : 1, err);
    const next = await runCli(sock, ['-m', '继续']);
    assert.equal(next.code, 0, next.err);
    assert.equal(next.out.trim(), '继续成功');
    const idle = await runCli(sock, ['stop', '-s', start.session]);
    assert.equal(idle.code, 0, idle.err);
    assert.match(idle.out, /没有正在回复/);
  });
}

test('letoy stop：无会话和无效参数', async (t) => {
  const sock = await startWorkerd(t, fakeClaude('exit 0'));
  let r = await runCli(sock, ['stop']);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, /还没有会话/);
  r = await runCli(sock, ['stop', '-s']);
  assert.equal(r.code, 1);
  assert.match(r.err, /-s 后面缺会话 id/);
  r = await runCli(sock, ['stop', '-s', 'ffffffff']);
  assert.equal(r.code, 1);
  assert.match(r.err, /找不到会话/);
});

test('letoy -m：worker 报错 → 一行 ⚠ 退出 1，无裸堆栈', async (t) => {
  const bin = fakeClaude([
    `echo '{"type":"result","subtype":"error","is_error":true,"session_id":"s","result":"Not logged in · Please run /login"}'`,
  ]);
  const sock = await startWorkerd(t, bin);
  const r = await runCli(sock, ['-m', 'hi', '-w', 'claude']);
  assert.equal(r.code, 1);
  assert.ok(r.err.includes('⚠'), `stderr 应有一行警告：${r.err.slice(0, 200)}`);
  assert.ok(r.err.includes('Not logged in'), 'stderr 应带原始错误信息');
  assert.ok(!r.err.includes('    at '), '不得出现堆栈帧（uncaughtException 特征）');
});

test('letoy -m：正常流 → stdout 只打回复文本，退出 0', async (t) => {
  const bin = fakeClaude([
    `echo '{"type":"system","subtype":"init","session_id":"sess-c1"}'`,
    `echo '{"type":"result","subtype":"success","session_id":"sess-c1","result":"好的","total_cost_usd":0.01,"duration_ms":50}'`,
  ]);
  const sock = await startWorkerd(t, bin);
  const r = await runCli(sock, ['-m', 'hi', '-w', 'claude', '-n']);
  assert.equal(r.code, 0, r.err);
  assert.equal(r.out.trim(), '好的');
});

test('workerd 忽略 SIGHUP（pty 挂断泄漏不致死）', async (t) => {
  const bin = fakeClaude('exit 0');
  const sock = await startWorkerd(t, bin);
  process.kill(serverPids.get(sock), 'SIGHUP');
  await new Promise((r) => setTimeout(r, 400));
  const r = await runCli(sock, ['providers']); // 任意请求验证还活着
  assert.equal(r.code, 0, r.err);
});

// ---- 交互回归（参数解析 / 会话前缀 / 错误人话）与协议 10 迁移 ----

test('letoy：未知参数、缺值都报错（原来静默忽略，-e codex 照样发给 claude）', async (t) => {
  const sock = await startWorkerd(t, fakeClaude('exit 0'));
  let r = await runCli(sock, ['-m', 'hi', '-e', 'codex']);
  assert.equal(r.code, 1);
  assert.match(r.err, /未知参数：-e/);
  r = await runCli(sock, ['-m']);
  assert.equal(r.code, 1);
  assert.match(r.err, /-m 后面缺消息/);
  r = await runCli(sock, ['sessions', '-w']);
  assert.equal(r.code, 1);
  assert.match(r.err, /-w 后面缺/);
  r = await runCli(sock, ['-n']);
  assert.equal(r.code, 1);
  assert.match(r.err, /缺 -m/);
});

test('letoy：未知 Worker 报出服务端登记的可选项', async (t) => {
  const sock = await startWorkerd(t, fakeClaude('exit 0'));
  const r = await runCli(sock, ['-m', 'hi', '-w', 'gemini']);
  assert.equal(r.code, 1);
  assert.match(r.err, /未知 Worker：gemini（可选：claude、codex、dsh、agy）/);
});

test('letoy：workerd 不在 → 一句「连不上 workerd」而不是 connect ENOENT', async () => {
  const r = await runCli(path.join(os.tmpdir(), `letoy-nosock-${process.pid}.sock`), ['sessions']);
  assert.equal(r.code, 1);
  assert.match(r.err, /连不上 workerd/);
  assert.ok(!r.err.includes('ENOENT'), r.err);
});

test('letoy -s：sessions 列出的 8 位前缀能直接续（原来必须完整 uuid，照抄一律 404）', async (t) => {
  const bin = fakeClaude([
    `echo '{"type":"system","subtype":"init","session_id":"sess-p"}'`,
    `echo '{"type":"result","subtype":"success","session_id":"sess-p","result":"嗯","duration_ms":5}'`,
  ]);
  const sock = await startWorkerd(t, bin);
  let r = await runCli(sock, ['-m', '第一句', '-n']);
  assert.equal(r.code, 0, r.err);
  await runCli(sock, ['-m', '另一个会话', '-n']); // 最新会话不是要续的那个
  r = await runCli(sock, ['sessions']);
  const line = r.out.split('\n').find((l) => l.includes('第一句'));
  assert.ok(line, r.out);
  const prefix = line.slice(0, 8);
  assert.match(line, /\[2条\]/);
  r = await runCli(sock, ['-m', '接着说', '-s', prefix]);
  assert.equal(r.code, 0, r.err);
  assert.equal(r.out.trim(), '嗯');
  r = await runCli(sock, ['sessions']);
  assert.match(r.out.split('\n').find((l) => l.startsWith(prefix)), /\[4条\]/);
  r = await runCli(sock, ['-m', 'x', '-s', 'ffffffff']);
  assert.equal(r.code, 1);
  assert.match(r.err, /找不到会话 ffffffff/);
});

test('letoy -m：回复只取归一化 letoy/text；--model/--effort 只作用本轮', async (t) => {
  const bin = fakeClaude([
    // 本轮临时覆盖要真传到 CLI 参数上
    `case "$*" in *'--model tmp-model'*'--effort high'*) ;; *) echo "no override: $*" >&2; exit 9;; esac`,
    `echo '{"type":"assistant","message":{"id":"m1","content":[{"type":"text","text":"中间一段"}]}}'`,
    `echo '{"type":"assistant","message":{"id":"m2","content":[{"type":"text","text":"最终回复"}]}}'`,
    `echo '{"type":"result","subtype":"success","session_id":"s2","result":"最终回复","duration_ms":5}'`,
  ]);
  const sock = await startWorkerd(t, bin);
  let r = await runCli(sock, ['-m', 'hi', '-n', '--model', 'tmp-model', '--effort', 'high']);
  assert.equal(r.code, 0, r.err);
  assert.equal(r.out.trim(), '中间一段\n\n最终回复');
  // 持久选择没被动（App/TUI 共用的那份）
  r = await runCli(sock, ['workers']);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, /claude {2}Claude Code/);
  assert.match(r.out, /Provider {2}CLI 自身登录/);
  assert.match(r.out, /模型 {6}默认/);
  assert.match(r.out, /强度 {6}默认（可选 low \/ medium \/ high \/ xhigh）/);
  assert.match(r.out, /实际 {6}CLI 登录 · 默认模型/);
  assert.match(r.out, /^codex/m);
});

test('letoy providers：按 Worker 分组，没激活的显示走 CLI 自身登录', async (t) => {
  const sock = await startWorkerd(t, fakeClaude('exit 0'));
  const r = await runCli(sock, ['providers']);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, /^claude/m);
  assert.match(r.out, /● CLI 自身登录（claude）/);
  assert.match(r.out, /● CLI 自身登录（codex login）/);
});

test('默认新会话、显式续最近、stdin、完整历史与删除', async (t) => {
  const sock = await startWorkerd(t, fakeClaude([
    `echo '{"type":"system","subtype":"init","session_id":"wkd12"}'`,
    `echo '{"type":"result","subtype":"success","session_id":"wkd12","result":"最终回复","duration_ms":5}'`,
  ]));
  for (const msg of ['App 的会话', '脚本的新会话']) {
    const r = await runCli(sock, ['-m', msg]);
    assert.equal(r.code, 0, r.err);
    assert.equal(r.out, '最终回复\n');
    assert.match(r.err, /会话 [0-9a-f-]+/);
    assert.match(r.err, /"type":"system"/);
  }
  let r = await runCli(sock, ['sessions']);
  assert.match(r.out, /App 的会话/);
  const prefix = r.out.split('\n').find((l) => l.includes('脚本的新会话')).slice(0, 8);
  r = await runCli(sock, ['-m', '-', '--continue'], '多行中文\n第二行\n');
  assert.equal(r.code, 0, r.err);
  r = await runCli(sock, ['show', prefix]);
  assert.equal(r.code, 0, r.err);
  const detail = JSON.parse(r.out);
  assert.equal(detail.messages.length, 4);
  assert.equal(detail.messages[2].text, '多行中文\n第二行\n');
  assert.equal(detail.messages[0].text, '脚本的新会话');
  r = await runCli(sock, ['rm', prefix]);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, /已删除会话/);
  r = await runCli(sock, ['show', prefix]);
  assert.equal(r.code, 1);
  assert.match(r.err, /找不到会话/);
  r = await runCli(sock, ['-m', '-'], ' \n');
  assert.equal(r.code, 1);
  assert.match(r.err, /消息是空的/);
  for (const args of [['show'], ['rm', prefix, '多余'], ['-m', 'hi', '--continue', '-n'], ['-m', 'hi', '--continue', '-s', prefix]]) {
    r = await runCli(sock, args);
    assert.equal(r.code, 1);
  }
});

test('status 和原始流事件只写 stderr', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-progress-'));
  const sock = path.join(dir, 'api.sock');
  const server = http.createServer((req, res) => {
    if (req.url === '/workers') return res.end(JSON.stringify({ workers: [{ id: 'claude' }] }));
    req.resume();
    res.end([
      { type: 'letoy', event: 'start', session: 'progress' },
      { type: 'letoy', event: 'status', phase: 'thinking', elapsedMs: 3000 },
      { type: 'stream_event', event: { type: 'content_block_delta', delta: { text: '流正文' } } },
      { type: 'letoy', event: 'text', text: '最终正文' },
      { type: 'letoy', event: 'done' },
    ].map((e) => JSON.stringify(e)).join('\n') + '\n');
  });
  await new Promise((r) => server.listen(sock, r));
  t.after(() => server.close());
  const r = await runCli(sock, ['-m', 'hi']);
  assert.equal(r.code, 0, r.err);
  assert.equal(r.out, '最终正文\n');
  assert.match(r.err, /\[thinking\] 3s/);
  assert.match(r.err, /流正文/);
});

test('letoy -m --cwd：目录传到 API、落库并成为 CLI spawn cwd', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-cli-cwd-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const bin = fakeClaude([
    `test "$PWD" = '${dir}' || exit 9`,
    `echo '{"type":"result","subtype":"success","result":"cwd-ok"}'`,
  ]);
  const sock = await startWorkerd(t, bin);
  const r = await runCli(sock, ['-m', 'hi', '--cwd', dir]);
  assert.equal(r.code, 0, r.err);
  assert.equal(r.out, 'cwd-ok\n');
  const shown = await runCli(sock, ['show', /会话 ([0-9a-f-]+)/.exec(r.err)[1]]);
  assert.equal(JSON.parse(shown.out).session.cwd, dir);
  const bad = await runCli(sock, ['-m', 'hi', '--cwd', path.join(dir, 'missing')]);
  assert.equal(bad.code, 1);
  assert.match(bad.err, /bad_cwd/);
});
