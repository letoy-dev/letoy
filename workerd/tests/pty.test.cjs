'use strict';
// PTY 网关（内嵌终端）：帧协议 + 真 PTY 中继。依赖 /dev/ptmx 与 util-linux
// script，环境不支持时跳过（设备上实机验证兜底）。
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const { createPtyServer } = require('../lib/pty.cjs');

const hasPty = (() => {
  try { fs.accessSync('/dev/ptmx'); return true; } catch { return false; }
})();
const hasScript = (() => {
  if (process.platform !== 'linux') return false;
  try { fs.accessSync('/usr/bin/script'); return true; } catch { return false; }
})();

const frame = (type, payload) => {
  const head = Buffer.alloc(3);
  head[0] = type.charCodeAt(0);
  head.writeUInt16BE(Buffer.byteLength(payload), 1);
  return Buffer.concat([head, Buffer.from(payload)]);
};

/** 连接并返回 {sock, output()}：收到 'o' 帧的 payload 全拼接 */
function connect(sock) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection(sock);
    let raw = Buffer.alloc(0);
    let text = '';
    s.on('connect', () => resolve({
      sock: s,
      output: () => text,
      send: (t) => s.write(frame('i', t)),
      sendRaw: (buf) => s.write(buf),
    }));
    s.on('data', (d) => {
      raw = Buffer.concat([raw, d]);
      for (;;) {
        if (raw.length < 3) return;
        const type = String.fromCharCode(raw[0]);
        const len = raw.readUInt16BE(1);
        if (raw.length < 3 + len) return;
        const payload = raw.subarray(3, 3 + len);
        raw = raw.subarray(3 + len);
        assert.equal(type, 'o'); // 服务端只应回 o 帧
        if (payload.length) text += payload.toString('utf8');
      }
    });
    s.on('error', reject);
  });
}

const until = (cond, ms = 8000) => new Promise((resolve, reject) => {
  const t0 = Date.now();
  const tick = () => (cond() ? resolve() : Date.now() - t0 > ms
    ? reject(new Error('等待超时')) : setTimeout(tick, 50));
  tick();
});

test('PTY 中继：echo 回显 + 命令输出 + exit 收尾', { skip: !(hasPty && hasScript) }, async (t) => {
  const sock = path.join(os.tmpdir(), `letoy-pty-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  const server = createPtyServer({ cwd: os.tmpdir(), maxSessions: 2 });
  await new Promise((r) => server.listen(sock, r));
  t.after(() => server.close());

  const c = await connect(sock);
  t.after(() => c.sock.destroy());
  c.send('echo pty-ok-$((20+3))\n');
  await until(() => c.output().includes('pty-ok-23')); // echo 回显或命令输出任一先到
  c.send('exit\n');
  await new Promise((r) => c.sock.once('close', r)); // bash 退 → script 退 → 服务端 end
  assert.ok(c.output().length > 0);
});

test('PTY 满员逐出最老，新连接永远进得来（回归：多进几次终端 pty busy）', { skip: !(hasPty && hasScript) }, async (t) => {
  const sock = path.join(os.tmpdir(), `letoy-pty2-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  const server = createPtyServer({ cwd: os.tmpdir(), maxSessions: 1 });
  await new Promise((r) => server.listen(sock, r));
  t.after(() => server.close());

  const a = await connect(sock);
  a.send('echo held\n');
  await until(() => a.output().includes('held'));

  // 满员（1/1）时 b 硬闯：不回 busy，而是逐出 a（destroy），b 正常拿到会话
  const b = await connect(sock);
  t.after(() => b.sock.destroy());
  b.send('echo fresh\n');
  await until(() => b.output().includes('fresh'));
  await until(() => a.sock.destroyed && server.sessionsActive() === 1); // a 被踢且名额只算 b
  assert.ok(a.sock.destroyed, '最老会话应被逐出');
  assert.equal(server.sessionsActive(), 1);
});

test('PTY 优雅半关仅 detach 保活，满员时新连接逐出旧会话', { skip: !(hasPty && hasScript) }, async (t) => {
  const sock = path.join(os.tmpdir(), `letoy-pty3-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  const server = createPtyServer({ cwd: os.tmpdir(), maxSessions: 1 });
  await new Promise((r) => server.listen(sock, r));
  t.after(() => server.close());

  const a = await connect(sock);
  a.send('echo half-close\n');
  await until(() => a.output().includes('half-close'));
  a.sock.end(); // 优雅关：只发 FIN（App 端 LocalSocket.close 的真实路径）

  await until(() => a.sock.destroyed);
  assert.equal(server.sessionsActive(), 1); // FIN 不结束 shell；上限满时可逐出未连接会话
  const b = await connect(sock);
  t.after(() => b.sock.destroy());
  b.send('echo recovered\n');
  await until(() => b.output().includes('recovered'));
});

test('PTY 活缩放：spawn 后再收 r 帧，从机 winsize 跟着变（回归：转屏后 TUI 仍按旧宽折行）', { skip: !(hasPty && hasScript) }, async (t) => {
  const sock = path.join(os.tmpdir(), `letoy-pty4-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  const server = createPtyServer({ cwd: os.tmpdir(), maxSessions: 2 });
  await new Promise((r) => server.listen(sock, r));
  t.after(() => server.close());

  const c = await connect(sock);
  t.after(() => c.sock.destroy());
  c.sendRaw(frame('r', '80,24')); // spawn 前定初值
  c.sendRaw(frame('i', '')); // 触发 spawn
  c.send('stty size\n');
  await until(() => /24 80/.test(c.output())); // rows cols

  c.sendRaw(frame('r', '120,40')); // spawn 后活缩放（转屏重报）
  c.send('stty size\n');
  await until(() => /40 120/.test(c.output()));

  c.sendRaw(frame('r', '60,6')); // 手机弹键盘后可见区不足 10 行（允许下探到 4 行）
  c.send('stty size\n');
  await until(() => /6 60/.test(c.output()));
});
