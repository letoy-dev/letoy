'use strict';
// PTY 网关（内嵌终端，App 终端模拟器的 shell 门）。独立 UDS（pty.sock），
// 不走 HTTP：终端是全双工字节流，用最小二进制帧——
//   客户端→服务端：'i'(输入文本 UTF-8，空帧也算=触发 spawn) / 'r'("cols,rows" 报尺寸)
//   双向：'j'(JSON 控制消息：create/attach/detach/end/list，见 README)
//   服务端→客户端：'o'(输出)
//   帧头 1B 类型 + 2B 大端长度 + payload；断开仅 detach，会话显式结束或超时回收。
// PTY 本体靠 util-linux `script -qec bash /dev/null` 分配（node 零依赖开不了
// posix_openpt，不引包）；stdout 中继即含 echo/termcap 行为。
const { errorResponse } = require('./errors.cjs');
const fs = require('node:fs');
const net = require('node:net');
const { randomUUID } = require('node:crypto');
const { spawn } = require('node:child_process');
const { toolchainEnv } = require('./selfhost.cjs');

const ENV = {
  PATH: '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
  HOME: '/root',
  LANG: 'C.UTF-8',
  TERM: 'xterm-256color', // script 下 bash/claude 都按全彩终端输出
  COLUMNS: '100',
  LINES: '40',
};

/** 编一个出口帧（'o'） */
function outFrame(chunk, type = 'o') {
  const head = Buffer.alloc(3);
  head[0] = type.charCodeAt(0);
  head.writeUInt16BE(chunk.length, 1);
  return Buffer.concat([head, chunk]);
}

/** 找 script 里 shell 的 pty 从机设备（活缩放对它 TIOCSWINSZ 用）：
 *  script 的独生子（sh -c → exec bash）的 fd/0 就是 slave。Android 内核没开
 *  PROC_CHILDREN（/proc/PID/task/PID/children 不存在），按 /proc/N/stat 的
 *  ppid 扫。此刻可能还没起或已退 → null，下次 'r' 再找。 */
function findSlave(scriptPid) {
  try {
    for (const ent of fs.readdirSync('/proc')) {
      if (!/^\d+$/.test(ent)) continue;
      let stat;
      try { stat = fs.readFileSync(`/proc/${ent}/stat`, 'utf8'); } catch { continue; }
      const rest = stat.slice(stat.lastIndexOf(')') + 2).split(' ');
      if (Number(rest[1]) !== scriptPid) continue;
      let link;
      try { link = fs.readlinkSync(`/proc/${ent}/fd/0`); } catch { continue; }
      if (link.startsWith('/dev/pts/')) return link;
    }
  } catch {}
  return null;
}

/** 起 PTY 网关：连接只持有 attach；shell 与有界回放缓冲归会话所有。 */
function createPtyServer({ shell = '/bin/bash', cli = '/usr/local/bin/letoy', maxSessions = 4,
  idleTimeoutMs = 24 * 3600 * 1000, reapIntervalMs = Math.min(idleTimeoutMs, 60000),
  cwd = ENV.HOME, spawnPty = spawn } = {}) {
  const sessions = new Map();
  const connections = new Set();
  const view = (s) => ({ id: s.id, cols: s.cols, rows: s.rows, run: s.run, ephemeral: s.ephemeral,
    createdAt: s.createdAt, lastActiveAt: s.lastActiveAt, attached: s.clients.size > 0 });
  const json = (c, obj) => {
    if (c.control && !c.socket.destroyed) c.socket.write(outFrame(Buffer.from(JSON.stringify(errorResponse(obj))), 'j'));
  };
  const output = (c, data) => {
    if (c.socket.destroyed) return;
    for (let i = 0; i < data.length; i += 65535) c.socket.write(outFrame(data.subarray(i, i + 65535)));
  };
  const detach = (c) => {
    const s = c.session;
    if (!s) return;
    s.clients.delete(c);
    s.lastActiveAt = Date.now();
    c.session = null;
    // 用完即弃（adb 接入）：最后一个连接走了就结束，不留 24h 保活的孤儿 shell——
    // App 进程被杀、adb 线被拔时，网关这边只剩「连接断开」这一个信号
    if (s.ephemeral && !s.clients.size) endSession(s, 'detached');
  };
  const endSession = (s, reason, kill = true) => {
    if (!sessions.delete(s.id)) return;
    if (kill && s.child.pid) {
      // script 的 shell 会另建进程组；按 ppid 找后代组，连同后台任务一起结束。
      const procs = [];
      try {
        for (const ent of fs.readdirSync('/proc')) {
          if (!/^\d+$/.test(ent)) continue;
          try {
            const stat = fs.readFileSync(`/proc/${ent}/stat`, 'utf8');
            const rest = stat.slice(stat.lastIndexOf(')') + 2).split(' ');
            procs.push({ pid: +ent, ppid: +rest[1], pgid: +rest[2] });
          } catch {}
        }
      } catch {}
      const pids = new Set([s.child.pid]);
      const groups = new Set([s.child.pid]);
      for (let changed = true; changed;) {
        changed = false;
        for (const p of procs) {
          if (pids.has(p.ppid) && !pids.has(p.pid)) {
            pids.add(p.pid); groups.add(p.pgid); changed = true;
          }
        }
      }
      const signal = (sig) => {
        for (const pgid of groups) {
          if (!Number.isSafeInteger(pgid) || pgid <= 1 || pgid === process.pid) continue;
          try { process.kill(-pgid, sig); } catch {}
        }
        try { s.child.kill(sig); } catch {}
      };
      const anyAlive = () => {
        for (const pgid of groups) {
          if (!Number.isSafeInteger(pgid) || pgid <= 1 || pgid === process.pid) continue;
          try { process.kill(-pgid, 0); return true; } catch (e) { if (e && e.code === 'EPERM') return true; }
        }
        return false;
      };
      signal('SIGTERM');
      const forceTimer = setTimeout(() => signal('SIGKILL'), 1000);
      if (forceTimer.unref) forceTimer.unref();
      // 外层 script 会立即 close，不能据此取消对内层后代进程组的 SIGKILL 兜底；仅确认全部进程组均已退出才清理
      s.child.once('close', () => { if (!anyAlive()) clearTimeout(forceTimer); });
      try { s.child.stdin.end(); } catch {}
    }
    for (const c of s.clients) {
      c.session = null;
      json(c, { type: 'ended', id: s.id, reason });
      if (!c.control) c.socket.end();
    }
    s.clients.clear();
    s.buffer = Buffer.alloc(0);
  };
  const collectIdle = () => {
    const now = Date.now();
    for (const s of sessions.values()) {
      if (!s.clients.size && now - s.lastActiveAt >= idleTimeoutMs) endSession(s, 'idle');
    }
  };
  const attach = (c, s) => {
    detach(c);
    c.session = s;
    s.clients.add(c);
    s.lastActiveAt = Date.now();
    json(c, { type: 'attached', session: view(s) });
    output(c, s.buffer); // 同步排队，回放一定先于随后到来的 stdout。
    if (c.sized && (s.cols !== c.cols || s.rows !== c.rows)) resize(s, c.cols, c.rows);
    else if (s.slaveTty) resize(s, s.cols, s.rows);
  };
  const resize = (s, cols, rows, attempt = 0) => {
    s.cols = cols; s.rows = rows;
    if (!sessions.has(s.id)) return;
    if (!s.slaveTty) s.slaveTty = findSlave(s.child.pid);
    if (s.slaveTty) {
      const p = spawn('stty', ['-F', s.slaveTty, 'cols', String(s.cols), 'rows', String(s.rows)], { stdio: 'ignore' });
      p.on('error', () => {});
    } else if (attempt < 5) {
      // script 刚 spawn 尚未派生打开 /dev/pts/N 的子 shell 时短退避补设，避免初始尺寸丢失
      const t = setTimeout(() => resize(s, s.cols, s.rows, attempt + 1), 60 * (attempt + 1));
      if (t.unref) t.unref();
    }
  };
  const size = (n, fallback, min, max) => Number.isFinite(+n) && +n > 0
    ? Math.min(max, Math.max(min, Math.floor(+n))) : fallback;
  const create = (c, opts = {}) => {
    collectIdle();
    while (sessions.size >= maxSessions) {
      const all = [...sessions.values()];
      const idle = all.filter((s) => !s.clients.size).sort((a, b) => a.lastActiveAt - b.lastActiveAt);
      const oldest = all.sort((a, b) => a.createdAt - b.createdAt)[0];
      endSession(idle[0] || oldest, 'evicted');
    }
    const cols = size(opts.cols, c.cols, 20, 400);
    const rows = size(opts.rows, c.rows, 4, 200);
    const now = Date.now();
    // run 白名单：shell=bash（默认）｜cli=letoy TUI（TUI 退出即会话结束）；不收任意命令
    const run = opts.run === 'cli' ? 'cli' : 'shell';
    const s = { id: randomUUID(), cols, rows, run, ephemeral: opts.ephemeral === true,
      createdAt: now, lastActiveAt: now, clients: new Set(), buffer: Buffer.alloc(0), slaveTty: null };
    const prog = run === 'cli' ? cli : shell;
    s.child = spawnPty('script', ['-qec', `stty cols ${cols} rows ${rows} 2>/dev/null; exec ${prog}`, '/dev/null'], {
      env: { ...ENV, ...toolchainEnv(), COLUMNS: String(cols), LINES: String(rows) },
      cwd, stdio: ['pipe', 'pipe', 'pipe'], detached: true,
    });
    sessions.set(s.id, s);
    attach(c, s);
    const data = (d) => {
      if (!sessions.has(s.id)) return;
      s.lastActiveAt = Date.now();
      s.buffer = Buffer.concat([s.buffer, d]);
      if (s.buffer.length > 65536) {
        let cut = s.buffer.length - 65536;
        // 跳过 UTF-8 续字节（0x80..0xBF），并优先推进到下一换行避免把 ANSI 转义切半造成花屏
        const nl = s.buffer.indexOf(10, cut);
        if (nl >= 0 && nl - cut < 4096) cut = nl + 1;
        else while (cut < s.buffer.length && (s.buffer[cut] & 0xC0) === 0x80) cut++;
        s.buffer = s.buffer.subarray(cut);
      }
      let lines = 0;
      for (let i = s.buffer.length - 1; i >= 0; i--) {
        if (s.buffer[i] === 10 && ++lines > 200) { s.buffer = s.buffer.subarray(i + 1); break; }
      }
      for (const client of s.clients) output(client, d);
    };
    s.child.stdin.on('error', () => {});
    s.child.stdout.on('data', data);
    s.child.stderr.on('data', data);
    s.child.on('error', (e) => {
      for (const client of s.clients) json(client, { type: 'error', error: 'spawn_failed', message: e.message });
      endSession(s, 'spawn_failed');
    });
    s.child.on('close', () => endSession(s, 'exit', false));
    return s;
  };
  const server = net.createServer((socket) => {
    const c = { socket, session: null, cols: 100, rows: 40, control: false };
    connections.add(c);
    let buf = Buffer.alloc(0);
    socket.on('end', () => socket.destroy());
    socket.on('error', () => {});
    socket.on('close', () => { detach(c); connections.delete(c); });
    socket.on('data', (d) => {
      buf = Buffer.concat([buf, d]);
      for (;;) {
        if (buf.length < 3) return;
        const type = String.fromCharCode(buf[0]);
        const len = buf.readUInt16BE(1);
        if (buf.length < 3 + len) return;
        const payload = buf.subarray(3, 3 + len);
        buf = buf.subarray(3 + len);
        if (type === 'j') {
          c.control = true;
          let msg;
          try { msg = JSON.parse(payload.toString('utf8')); }
          catch { json(c, { type: 'error', error: 'bad_json' }); continue; }
          if (!msg || typeof msg !== 'object') { json(c, { type: 'error', error: 'bad_message' }); continue; }
          if (msg.type === 'list') json(c, { type: 'list', sessions: [...sessions.values()].map(view) });
          else if (msg.type === 'create') create(c, msg);
          else if (msg.type === 'detach') {
            const id = c.session && c.session.id;
            detach(c); json(c, { type: 'detached', id });
          } else if (msg.type === 'attach' || msg.type === 'end') {
            const s = sessions.get(msg.id);
            if (!s) { json(c, { type: 'error', error: 'not_found', id: msg.id }); continue; }
            if (msg.type === 'attach') attach(c, s);
            else {
              const attached = s.clients.has(c);
              endSession(s, 'ended');
              if (!attached) json(c, { type: 'ended', id: s.id, reason: 'ended' });
            }
          } else json(c, { type: 'error', error: 'bad_message' });
        } else if (type === 'r') {
          const m = /^(\d+),(\d+)$/.exec(payload.toString('utf8').trim());
          if (m) {
            c.cols = size(+m[1], c.cols, 20, 400); c.rows = size(+m[2], c.rows, 4, 200);
            c.sized = true;
            if (c.session) resize(c.session, c.cols, c.rows);
          }
        } else if (type === 'i') {
          const s = c.session || create(c);
          s.lastActiveAt = Date.now();
          if (s.child.stdin.writable) s.child.stdin.write(payload);
        }
      }
    });
  });
  const timer = setInterval(collectIdle, Math.max(1, reapIntervalMs));
  timer.unref();
  const close = server.close.bind(server);
  server.close = (...args) => {
    clearInterval(timer);
    for (const s of sessions.values()) endSession(s, 'shutdown');
    for (const c of connections) c.socket.destroy();
    return close(...args);
  };
  server.sessionsActive = () => sessions.size;
  return server;
}

module.exports = { createPtyServer };
