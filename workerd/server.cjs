#!/usr/bin/env node
'use strict';
// workerd 入口：letoy 唯一常驻 supervisor（架构见 docs/architecture.md）。
// 会话/消息/Provider 落 SQLite（单一事实源）。
// 零 npm 依赖。可选开 localhost TCP 口给 SSH/脚本党（默认关闭）。
// PTY 网关独立 UDS（内嵌终端）：/sockets/pty.sock，起不来只告警不影响主服务。
const fs = require('node:fs');
const path = require('node:path');
const { createApiServer } = require('./lib/api.cjs');
const { openStore } = require('./lib/store.cjs');
const { createPtyServer } = require('./lib/pty.cjs');

const VERSION = '0.41.19-oss';
const SOCK = process.env.LETOY_SOCK ||
  path.join(process.env.LETOY_HOME || path.join(process.env.HOME, '.local', 'state', 'letoy'), 'workerd.sock');
const STATE_DIR = process.env.LETOY_STATE_DIR ||
  path.join(process.env.LETOY_HOME || path.join(process.env.HOME, '.local', 'state', 'letoy'), 'state');
const PTY_SOCK = process.env.LETOY_PTY_SOCK ||
  path.join(path.dirname(SOCK), 'pty.sock');
const TCP = process.env.LETOY_TCP || ''; // 例：127.0.0.1:8790；空 = 不开

fs.mkdirSync(path.dirname(SOCK), { recursive: true });
try { fs.unlinkSync(SOCK); } catch {}
try { fs.unlinkSync(PTY_SOCK); } catch {}

const store = openStore(STATE_DIR);

// 实机踩坑：内嵌终端里前台跑着交互程序（readline raw mode）时断开，
// pty 挂断的 SIGHUP 会偶发经 proot 泄漏到本进程把 workerd 杀死——workerd
// 从不在前台 tty 上，挂断信号对它没有合法含义，忽略之（watchdog 只当兜底）。
process.on('SIGHUP', () => console.log('SIGHUP ignored (pty hangup leak?)'));

// 崩溃留痕：workerd 是守护进程拉起的，stderr 只在内存里；落一份到 state 方便排查
function logCrash(tag, e) {
  try {
    const fs = require('node:fs');
    const path = require('node:path');
    const dir = process.env.LETOY_STATE_DIR || path.join(process.env.HOME || '/root', '.local/state/letoy/state');
    fs.mkdirSync(dir, { recursive: true });
    fs.appendFileSync(path.join(dir, 'workerd-crash.log'),
      `${new Date().toISOString()} [${tag}] ${(e && (e.stack || e.message)) || e}\n`);
  } catch {}
}
process.on('uncaughtException', (e) => { logCrash('uncaught', e); process.exit(1); });
process.on('unhandledRejection', (e) => { logCrash('rejection', e); });

const state = {
  version: VERSION,
  node: process.version,
  store,
  stateDir: STATE_DIR,
  startedAt: Date.now(), // /health 的 uptime 用
  ptyStats: () => ({ sessions: 0 }), // pty 网关起不来时给个兜底形状
};
const server = createApiServer(state);
server.listen(SOCK, () => console.log(`workerd ${VERSION} listening on ${SOCK}`));
if (TCP) {
  const [host, port] = TCP.split(':');
  server.listen(Number(port), host, () => console.log(`also listening on tcp ${TCP}`));
}

try {
  const ptyServer = createPtyServer().listen(PTY_SOCK, () => console.log(`pty gateway listening on ${PTY_SOCK}`));
  state.ptyStats = () => ({ sessions: ptyServer.sessionsActive() }); // /health 上报活跃 PTY
} catch (e) { // dev 机没 /dev/ptmx 或 util-linux 时不挡主服务
  console.warn(`pty gateway disabled: ${e.message}`);
}
