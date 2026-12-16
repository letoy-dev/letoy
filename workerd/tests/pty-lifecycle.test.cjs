'use strict';
// 假 PTY 使用真实独立进程组与管道，验证连接断开后的进程存活和协议时序。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const { spawn } = require('node:child_process');
const { createPtyServer } = require('../lib/pty.cjs');

const delay = (ms) => new Promise((r) => setTimeout(r, ms));
const until = async (cond) => {
  const end = Date.now() + 10000;
  while (!cond()) { if (Date.now() > end) throw new Error('等待超时'); await delay(10); }
};
const frame = (type, payload) => {
  const data = Buffer.from(payload);
  const head = Buffer.alloc(3); head[0] = type.charCodeAt(0); head.writeUInt16BE(data.length, 1);
  return Buffer.concat([head, data]);
};
async function setup(t, code, options = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-pty-'));
  const shell = path.join(dir, 'shell');
  fs.writeFileSync(shell, code || `echo boot
while IFS= read -r line; do printf 'reply:%s\\n' "$line"; done\n`);
  const children = [];
  const server = createPtyServer({ shell, ...options,
    spawnPty: (_, args, opts) => {
      const child = spawn('/bin/sh', [shell], { ...opts, cwd: dir });
      child.spawnArgs = args; children.push(child); return child;
    },
  });
  const sock = path.join(dir, 'pty.sock');
  await new Promise((r) => server.listen(sock, r));
  const clients = [];
  t.after(async () => {
    await new Promise((r) => server.close(r));
    for (const c of clients) c.socket.destroy();
    await until(() => children.every((c) => c.exitCode !== null || c.signalCode !== null));
    fs.rmSync(dir, { recursive: true, force: true });
  });
  const connect = async () => {
    const socket = net.createConnection(sock);
    const c = { socket, messages: [], output: '',
      send: (msg) => socket.write(frame('j', JSON.stringify(msg))),
      input: (text) => socket.write(frame('i', text)),
      resize: (cols, rows) => socket.write(frame('r', `${cols},${rows}`)),
    };
    clients.push(c);
    let buf = Buffer.alloc(0);
    socket.on('error', () => {});
    socket.on('data', (d) => {
      buf = Buffer.concat([buf, d]);
      while (buf.length >= 3) {
        const type = String.fromCharCode(buf[0]), len = buf.readUInt16BE(1);
        if (buf.length < len + 3) break;
        const data = buf.subarray(3, 3 + len).toString(); buf = buf.subarray(3 + len);
        if (type === 'j') c.messages.push(JSON.parse(data));
        else { assert.equal(type, 'o'); c.output += data; }
      }
    });
    await new Promise((r) => socket.once('connect', r));
    return c;
  };
  const create = async (c, opts = {}) => {
    const count = c.messages.filter((m) => m.type === 'attached').length;
    c.send({ type: 'create', ...opts });
    await until(() => c.messages.filter((m) => m.type === 'attached').length > count);
    return c.messages.filter((m) => m.type === 'attached').at(-1).session;
  };
  const list = async (c) => {
    const count = c.messages.filter((m) => m.type === 'list').length;
    c.send({ type: 'list' });
    await until(() => c.messages.filter((m) => m.type === 'list').length > count);
    return c.messages.filter((m) => m.type === 'list').at(-1).sessions;
  };
  return { dir, server, children, connect, create, list };
}

test('detach 后 shell sleep 写文件仍成功；重连按 id 先回放后续流', async (t) => {
  const e = await setup(t, `echo boot
sleep 0.2
echo detached-output
touch alive
while IFS= read -r line; do echo "reply:$line"; done\n`);
  // 假 shell 的工作目录与真 PTY 一致；写文件用临时目录的绝对路径。
  fs.writeFileSync(path.join(e.dir, 'shell'), fs.readFileSync(path.join(e.dir, 'shell'), 'utf8')
    .replace('touch alive', `touch '${path.join(e.dir, 'alive')}'`));
  const a = await e.connect();
  const session = await e.create(a, { cols: 90, rows: 30 });
  await until(() => a.output.includes('boot'));
  a.socket.end();
  await until(() => a.socket.destroyed);
  await until(() => fs.existsSync(path.join(e.dir, 'alive')));
  assert.equal(e.server.sessionsActive(), 1);
  assert.equal(e.children[0].exitCode, null);
  const b = await e.connect();
  const list = await e.list(b);
  assert.deepEqual(list, [{ ...session, lastActiveAt: list[0].lastActiveAt, attached: false }]);
  b.send({ type: 'attach', id: session.id });
  b.input('next\n');
  await until(() => b.output.includes('reply:next'));
  assert.ok(b.output.indexOf('boot') < b.output.indexOf('detached-output'));
  assert.ok(b.output.indexOf('detached-output') < b.output.indexOf('reply:next'));
  assert.equal((await e.list(b))[0].attached, true);
});

test('显式 end：结束未连接会话、杀整个进程组，清列表并确认 ended', async (t) => {
  const e = await setup(t, 'sleep 60 &\necho ready\nwait\n');
  fs.writeFileSync(path.join(e.dir, 'shell'), `sleep 60 &\necho $! > '${path.join(e.dir, 'job.pid')}'\necho ready\nwait\n`);
  const a = await e.connect(); const s = await e.create(a);
  await until(() => a.output.includes('ready'));
  a.send({ type: 'detach' });
  await until(() => a.messages.some((m) => m.type === 'detached' && m.id === s.id));
  a.send({ type: 'end', id: s.id });
  await until(() => a.messages.some((m) => m.type === 'ended' && m.id === s.id));
  await until(() => e.children[0].signalCode !== null);
  const job = Number(fs.readFileSync(path.join(e.dir, 'job.pid'), 'utf8'));
  await until(() => {
    try {
      const stat = fs.readFileSync(`/proc/${job}/stat`, 'utf8');
      return stat.slice(stat.lastIndexOf(')') + 2).startsWith('Z ');
    } catch (e) { return e.code === 'ENOENT'; }
  });
  assert.deepEqual(await e.list(a), []);
  a.send({ type: 'attach', id: s.id });
  await until(() => a.messages.some((m) => m.type === 'error' && m.error === 'not_found'));
  const error = a.messages.find((m) => m.type === 'error');
  assert.equal(error.code, 'not_found'); assert.deepEqual(error.params, {}); assert.equal(typeof error.message, 'string');
});

test('未连接时仍有 shell 输出不回收，最后一次输出停止后才计空闲', async (t) => {
  const e = await setup(t, 'while :; do echo active; sleep 0.05; done\n',
    { idleTimeoutMs: 200, reapIntervalMs: 20 });
  const a = await e.connect(); const s = await e.create(a);
  await until(() => a.output.includes('active'));
  a.send({ type: 'detach' });
  await until(() => a.messages.some((m) => m.type === 'detached'));
  await delay(400);
  const list = await e.list(a);
  assert.equal(list.length, 1); assert.equal(list[0].id, s.id); assert.equal(list[0].attached, false);
  a.send({ type: 'end', id: s.id });
  await until(() => e.server.sessionsActive() === 0);
});

test('空闲超时：仍连接的会话保活，无连接且无输出才回收', async (t) => {
  const e = await setup(t, undefined, { idleTimeoutMs: 150, reapIntervalMs: 20 });
  const a = await e.connect(); await e.create(a);
  await delay(250);
  assert.equal(e.server.sessionsActive(), 1);
  a.send({ type: 'detach' });
  await until(() => a.messages.some((m) => m.type === 'detached'));
  await until(() => e.server.sessionsActive() === 0);
});

test('默认上限 4：list 不建会话；满员先逐出未连接空闲会话', async (t) => {
  const e = await setup(t);
  const a = await e.connect();
  assert.deepEqual(await e.list(a), []);
  const first = await e.create(a);
  const b = await e.connect(); const detached = await e.create(b);
  b.send({ type: 'detach' });
  await until(() => b.messages.some((m) => m.type === 'detached'));
  const c = await e.connect(); await e.create(c);
  const d = await e.connect(); await e.create(d);
  const f = await e.connect(); await e.create(f);
  const list = await e.list(f);
  assert.equal(list.length, 4);
  assert.ok(list.some((s) => s.id === first.id));
  assert.equal(list.some((s) => s.id === detached.id), false);
});

test('全部在连才逐出最老会话，收到 evicted 事件', async (t) => {
  const e = await setup(t, undefined, { maxSessions: 1 });
  const a = await e.connect(); const first = await e.create(a);
  const b = await e.connect(); const second = await e.create(b);
  await until(() => a.messages.some((m) => m.type === 'ended' && m.id === first.id && m.reason === 'evicted'));
  assert.deepEqual((await e.list(b)).map((s) => s.id), [second.id]);
});

for (const limit of ['lines', 'bytes']) {
  test(`attach 回放缓冲限制 ${limit}，超过单帧大小也能完整传输`, async (t) => {
    const code = limit === 'lines'
      ? 'i=0; while [ "$i" -lt 250 ]; do echo "line-$i"; i=$((i+1)); done; echo READY; cat >/dev/null\n'
      : 'head -c 70000 /dev/zero | tr "\\000" x; echo READY; cat >/dev/null\n';
    const e = await setup(t, code);
    const a = await e.connect(); const s = await e.create(a);
    await until(() => a.output.includes('READY'));
    a.send({ type: 'detach' });
    await until(() => a.messages.some((m) => m.type === 'detached'));
    const b = await e.connect(); b.send({ type: 'attach', id: s.id });
    await until(() => b.output.includes('READY'));
    assert.ok(Buffer.byteLength(b.output) <= 65536);
    assert.ok((b.output.match(/\n/g) || []).length <= 200);
    assert.ok(b.output.endsWith('READY\n'));
    if (limit === 'lines') { assert.equal(b.output.includes('line-0\n'), false); assert.ok(b.output.includes('line-249\n')); }
    else assert.equal(Buffer.byteLength(b.output), 65536);
  });
}

test('adb 接入：run=cli 起 letoy TUI（白名单，未知值回落 shell），ephemeral 会话连接一断即结束', async (t) => {
  const e = await setup(t, `echo boot
while IFS= read -r line; do echo "reply:$line"; done\n`, { cli: '/opt/fake/letoy' });
  const a = await e.connect();
  const s = await e.create(a, { run: 'cli', ephemeral: true, cols: 80, rows: 24 });
  assert.equal(s.run, 'cli'); assert.equal(s.ephemeral, true);
  assert.match(e.children[0].spawnArgs[1], /exec \/opt\/fake\/letoy$/);
  await until(() => a.output.includes('boot'));
  // 保活会话对照组：同时存在、不受 ephemeral 的连接断开影响
  const b = await e.connect();
  const kept = await e.create(b, { run: 'rm -rf /' });
  assert.equal(kept.run, 'shell'); assert.equal(kept.ephemeral, false);
  assert.doesNotMatch(e.children[1].spawnArgs[1], /rm -rf/);
  a.socket.destroy();
  await until(() => e.children[0].signalCode !== null || e.children[0].exitCode !== null);
  const left = await e.list(b);
  assert.deepEqual(left.map((x) => x.id), [kept.id]);
});
