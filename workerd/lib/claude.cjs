'use strict';
// claude adapter：spawn rootfs 里的 claude -p，stream-json 转成事件流。
// 每轮一个进程（冷启几秒但无状态最稳）；会话连续靠 --resume 传
// session_id（第一轮从 system/init 事件就能拿到，不用等 result）。
// 图片（2.1.325 无 --image 标志）走 --input-format stream-json：stdin 喂一条
// user 消息；纯文本也走 stdin，避免前导 - 被当成参数或大消息触发 E2BIG。
// 测试注假 CLI：LETOY_CLAUDE_BIN 指到 shell 脚本即可（零依赖的单测基础）。

const { appError } = require('./errors.cjs');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { claudeMcpConfig } = require('./mcp.cjs');
const { spawn } = require('node:child_process');
const { toolchainEnv } = require('./selfhost.cjs');

const DEFAULT_BIN = '/opt/node/bin/claude';
const IDLE_MS = 15 * 60 * 1000;

const PERMISSION_ARGS = {
  full: ['--permission-mode', 'bypassPermissions'],
  acceptEdits: ['--permission-mode', 'acceptEdits'],
  readonly: ['--permission-mode', 'default', '--disallowedTools', 'Bash,Edit,MultiEdit,Write,NotebookEdit'],
};

/** 本轮图片路径列表：images（协议 15，多张）优先，单个 image 是旧名 */
const imagesOf = (images, image) => (Array.isArray(images) && images.length ? images : image ? [image] : []);

const MEDIA_TYPES = {
  '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.png': 'image/png',
  '.webp': 'image/webp', '.gif': 'image/gif',
};

/**
 * 跑一轮 claude。onEvent(evt) 收每个 stream-json 事件（已 JSON.parse）。
 * 统一 adapter 口径（协议 10，见 workers.cjs）：prompt 是 api 层拼好的本轮
 * 输入（用户原文 + 运行时身份块；身份块由 identity.cjs 统一生成，adapter 不
 * 认识它）；env 是 Provider 注入的附加环境变量（未配 Provider 时不传）。
 * image/model/effort 是本轮解析后的选择（可选）。msg 是 prompt 的旧名，兼容保留。
 * mcp 是本轮启用的 MCP 服务器（caps.forTurn，协议 13）：写临时 --mcp-config，轮末删；
 * capsEnv 是 letoy 给子进程的标识（LETOY_WORKER/LETOY_SESSION，letoy memory 记来源用）。
 * 返回 { session, text, costUsd, durationMs }；进程级失败 reject（Error.cause
 * 里的 stderr 供上层展示）。
 */
function runClaude({ prompt: promptIn, msg, session, bin, env, image, images, model, effort, mcp, capsEnv, pathPrefix = '',
  cwd = process.env.HOME || '/root', permissionMode = 'full', idleMs = IDLE_MS, onEvent, onSpawn }) {
  return new Promise((resolve, reject) => {
    if (!PERMISSION_ARGS[permissionMode]) return reject(appError('bad_permission_mode'));
    // 先拼 stdin 消息；带图时读不到/格式不认直接 reject（不建进程）
    const prompt = promptIn != null ? promptIn : (msg || '');
    const blocks = [];
    if (prompt) blocks.push({ type: 'text', text: prompt });
    // 多图（协议 15）：每张一个 image block，按选图顺序排在文字后面；image 是单图旧名
    let totalImageBytes = 0;
    for (const file of imagesOf(images, image)) {
      let buf;
      try {
        buf = fs.readFileSync(file);
      } catch (e) {
        return reject(appError('image_read_failed', { path: file, reason: e.message }));
      }
      totalImageBytes += buf.length;
      if (buf.length > 12 * 1024 * 1024 || totalImageBytes > 24 * 1024 * 1024) {
        return reject(appError('msg_too_large'));
      }
      const mediaType = MEDIA_TYPES[path.extname(file).toLowerCase()];
      if (!mediaType) return reject(appError('bad_image_format', { path: file }));
      blocks.push({
        type: 'image',
        source: { type: 'base64', media_type: mediaType, data: buf.toString('base64') },
      });
    }
    const stdinLine = JSON.stringify({ type: 'user', message: { role: 'user', content: blocks } }) + '\n';
    const args = ['-p', '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose'];
    if (session) args.push('--resume', session);
    if (model) args.push('--model', model);
    if (effort) args.push('--effort', effort);
    args.push(...PERMISSION_ARGS[permissionMode]);
    // MCP（协议 13）：按轮临时配置文件，不碰用户的 ~/.claude.json；不加 --strict-mcp-config，
    // 用户自己在 CLI 里配的服务器照常可用
    let mcpDir = null;
    if (mcp && mcp.length) {
      try {
        mcpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-claude-mcp-'));
        const file = path.join(mcpDir, 'mcp.json');
        fs.writeFileSync(file, JSON.stringify(claudeMcpConfig(mcp)), { mode: 0o600 });
        args.push('--mcp-config', file);
      } catch (e) {
        if (mcpDir) fs.rmSync(mcpDir, { recursive: true, force: true });
        return reject(appError('spawn_failed', { reason: e.message }));
      }
    }
    const cleanup = () => { if (mcpDir) { fs.rmSync(mcpDir, { recursive: true, force: true }); mcpDir = null; } };
    let oauthEnv = {};
    if (!env || !Object.keys(env).length) {
      const stateDir = process.env.LETOY_STATE_DIR || path.join(process.env.LETOY_HOME || path.join(process.env.HOME || '/root', '.local/state/letoy'), 'state');
      try {
        const token = fs.readFileSync(path.join(stateDir, 'claude-oauth-token'), 'utf8').trim();
        if (token) oauthEnv = { CLAUDE_CODE_OAUTH_TOKEN: token };
      } catch (e) { if (e.code !== 'ENOENT') { cleanup(); return reject(e); } }
    }
    const tc = toolchainEnv() || {};
    const child = spawn(bin || process.env.LETOY_CLAUDE_BIN || DEFAULT_BIN, args, {
      env: {
        ...tc,
        ...capsEnv,
        ...oauthEnv,
        ...env,
        HOME: process.env.HOME || '/root',
        LANG: 'C.UTF-8',
        NO_COLOR: '1',
        // 材料 PATH 只前置，工具链/基础 PATH 在后面；模块 env 不能整体覆盖 PATH
        PATH: [pathPrefix, tc.PATH || '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin']
          .filter(Boolean).join(':'),
        // IS_SANDBOX 放最后：Provider 的 env 不应该能覆盖它
        ...(permissionMode === 'full' ? { IS_SANDBOX: '1' } : {}),
      },
      cwd,
      detached: true, // 独立进程组：/stop 能整组杀掉 claude 的子孙（孙进程握着 stdout 管不放会让 close 迟到几十秒）
    });
    child.stdin.on('error', () => {}); // 子进程早退时 EPIPE 别炸成 uncaughtException
    child.stdin.end(stdinLine);
    if (onSpawn) onSpawn(child); // /stop 要拿子进程句柄去 kill
    let stderr = '';
    let outSession = session || null;
    let text = '';
    let result = null;
    let settled = false;
    let closed = false;
    let idleTimer = null;
    let sigkillTimer = null;
    const idleLimit = Number.isFinite(idleMs) && idleMs > 0 ? idleMs : IDLE_MS;
    const killTree = (sig) => {
      if (!child.pid) return;
      try { process.kill(-child.pid, sig); return; } catch {}
      try { child.kill(sig); } catch {}
    };
    const clearTimers = () => {
      if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; }
    };
    const clearSigkill = () => {
      if (sigkillTimer) { clearTimeout(sigkillTimer); sigkillTimer = null; }
    };
    const settle = (err, val) => {
      if (settled) return;
      settled = true;
      clearTimers();
      cleanup();
      if (err) reject(err); else resolve(val);
    };
    const resetIdle = () => {
      if (settled) return;
      if (idleTimer) clearTimeout(idleTimer);
      idleTimer = setTimeout(() => {
        if (settled) return;
        killTree('SIGTERM');
        // sigkillTimer 仅在 child 'close' 时清除，不能被 settle() 的 clearTimers() 立即取消
        clearSigkill();
        sigkillTimer = setTimeout(() => { sigkillTimer = null; if (!closed) killTree('SIGKILL'); }, 2000);
        if (sigkillTimer.unref) sigkillTimer.unref();
        const err = appError('worker_idle', {
          worker: 'claude', seconds: Math.round(idleLimit / 1000), reason: stderr.trim().slice(-200),
        });
        err.kind = 'transient';
        settle(err);
      }, idleLimit);
    };

    const onLine = (line) => {
      line = line.trim();
      if (!line) return;
      let evt;
      try { evt = JSON.parse(line); } catch { return; } // 杂散输出直接吞
      if (evt.session_id) outSession = evt.session_id;
      if (evt.type === 'assistant') {
        // assistant 事件的 content 数组取 text 段拼全量
        text = (evt.message && evt.message.content || [])
          .filter((b) => b.type === 'text').map((b) => b.text).join('');
      }
      if (evt.type === 'result') result = evt;
      onEvent(evt);
    };

    let buf = '';
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (d) => {
      resetIdle();
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) { onLine(buf.slice(0, i)); buf = buf.slice(i + 1); }
    });
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', (d) => { resetIdle(); stderr += d; if (stderr.length > 4000) stderr = stderr.slice(-4000); });
    child.on('error', (e) => settle(appError('spawn_failed', { reason: e.message }))); // ENOENT 等
    child.on('close', (code) => {
      closed = true;
      clearSigkill();
      if (buf.trim()) { onLine(buf); buf = ''; }
      if (settled) return;
      if (code === 0 && result && !result.is_error && !/^error/.test(result.subtype || '')) {
        settle(null, {
          session: outSession,
          text: result.result != null ? result.result : text,
          costUsd: result.total_cost_usd,
          durationMs: result.duration_ms,
        });
      } else {
        const err = result && result.result
          ? appError('worker_failed', { worker: 'claude', reason: String(result.result) })
          : appError('worker_exit', { worker: 'claude', exit: code, reason: stderr.trim().slice(0, 300) });
        err.stderr = stderr;
        const message = `${err.message}\n${stderr}`;
        if (/invalid api key|please run \/login|not logged in|\b401\b|unauthorized|token.*expired/i.test(message)) err.kind = 'auth';
        else if (/\b(?:429|5\d\d)\b|network|fetch failed|error sending request|ECONN\w*|ENET\w*|EAI_AGAIN|ENOTFOUND|ETIMEDOUT|timed? ?out|socket hang up|connection (?:error|refused|reset|closed)/i.test(message)) err.kind = 'transient';
        else if (/no (?:conversation|thread|session) found|(?:conversation|thread|session)\b[^\n]{0,100}\b(?:not found|does not exist)/i.test(message)) err.kind = 'resume_gone';
        else if (/\b400\b/.test(message)
          && /thinking.*signature|signature.*thinking|invalid[ _-]messages?/i.test(message)) err.kind = 'rejected';
        settle(err);
      }
    });
    resetIdle();
  });
}

module.exports = { runClaude, DEFAULT_BIN, PERMISSION_ARGS };
