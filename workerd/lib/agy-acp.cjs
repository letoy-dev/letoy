'use strict';
// agy ACP 传输：支持图片与 session/resume 续聊。
const { spawn } = require('node:child_process');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { appError } = require('./errors.cjs');
const { toolchainEnv } = require('./selfhost.cjs');

const IDLE_MS = 15 * 60 * 1000;
const MIME = { '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.webp': 'image/webp', '.gif': 'image/gif' };

function acpMcpServers(mcp) {
  if (!Array.isArray(mcp)) return [];
  return mcp.map((m) => {
    if (m.transport === 'http' || m.transport === 'sse') {
      return {
        type: m.transport,
        name: m.name,
        url: m.url,
        headers: Object.entries(m.headers || {}).map(([name, value]) => ({ name, value: String(value) })),
      };
    }
    const out = {
      name: m.name,
      command: m.command,
      args: Array.isArray(m.args) ? m.args : [],
      env: Object.entries(m.env || {}).map(([name, value]) => ({ name, value: String(value) })),
    };
    if (m.cwd) out.cwd = m.cwd;
    return out;
  });
}

function imageBlocks(images) {
  const out = [];
  let total = 0;
  for (const p of images) {
    let b;
    try { b = fs.readFileSync(p); }
    catch (e) { throw appError('image_read_failed', { path: p, reason: e.message }); }
    total += b.length;
    if (b.length > 12 * 1024 * 1024 || total > 24 * 1024 * 1024) throw appError('msg_too_large');
    out.push({ type: 'image', mimeType: MIME[path.extname(p).toLowerCase()] || 'image/jpeg', data: b.toString('base64') });
  }
  return out;
}

function classifyAcpError(err, stderr = '') {
  if (!err || err.kind) return err;
  const msg = `${err.message || ''}\n${stderr}`;
  if (/invalid api key|not logged in|please.*login|login required|authentication required|not authenticated|\b401\b|unauthorized|unauthenticated|token.*expired|oauth.*(?:expired|invalid|missing)|(?:invalid|expired|missing)[_ ]credentials?/i.test(msg)) {
    err.kind = 'auth';
  } else if (err.code === 'worker_idle' || /\b(?:429|5\d\d)\b|rate[_ ]limit|resource_exhausted|network|fetch failed|ECONN\w*|ENET\w*|EAI_AGAIN|ENOTFOUND|ETIMEDOUT|timed? ?out|socket hang up|unavailable|connection reset/i.test(msg)) {
    err.kind = 'transient';
  }
  return err;
}

/**
 * 跑一轮 ACP。返回 { session:'acp:<sessionId>', text }。
 * 文本/思考/工具都合成 letoy 现有的 step_update/result 事件，复用 agySteps/createTurn。
 */
function runAgyAcp({ bin, prompt: promptIn, session, images = [], model, effort, permissionMode = 'full',
  mcp = [], capsEnv = {}, pathPrefix = '', cwd = '/root', idleMs = IDLE_MS,
  onEvent = () => {}, onSpawn, cancelled = () => false }) {
  return new Promise((resolve, reject) => {
    // 非 acp: 的旧 headless 会话无法直接 resume：显式走 resume_gone 触发统一 context-reset 告知用户
    if (session && !String(session).startsWith('acp:')) {
      const err = appError('resume_gone', { worker: 'agy', reason: '旧会话格式不兼容 ACP' });
      err.kind = 'resume_gone';
      return reject(err);
    }
    const old = session ? String(session).slice(4) : '';
    const args = ['acp'];
    if (permissionMode === 'full') args.push('--dangerously-skip-permissions');
    const tc = toolchainEnv() || {};
    const basePath = tc.PATH || process.env.PATH || '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin';
    const child = spawn(bin, args, {
      cwd,
      detached: true, // 独立进程组：/stop、超时、重启可整组杀掉派生命令与 MCP 子进程
      env: {
        ...process.env,
        ...tc,
        ...capsEnv,
        HOME: process.env.HOME || '/root',
        PATH: [pathPrefix, basePath].filter(Boolean).join(':'),
        AGY_CLI_DISABLE_AUTO_UPDATE: 'true',
        NO_COLOR: '1',
        LANG: 'C.UTF-8',
      },
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    child.stdin.on('error', () => {}); // 子进程早退时 EPIPE 不得打崩 workerd
    if (onSpawn) onSpawn(child);

    let settled = false, stopping = false, closed = false;
    let buf = '', nextId = 1, sid = '', text = '', stderr = '';
    let idle = null;
    let killTimer = null;
    let sigkillTimer = null;
    const pending = new Map();
    const toolIndex = new Map();
    const toolMeta = new Map();
    let nextTool = 100;
    let textIndex = 0;
    let sawToolSinceText = false;

    const killTree = (sig) => {
      if (!child.pid) return;
      try { process.kill(-child.pid, sig); return; } catch {}
      try { child.kill(sig); } catch {}
    };
    const scheduleForceKill = () => {
      if (closed || sigkillTimer) return;
      sigkillTimer = setTimeout(() => { sigkillTimer = null; if (!closed) killTree('SIGKILL'); }, 2000);
      if (sigkillTimer.unref) sigkillTimer.unref();
    };
    const cleanup = () => {
      if (killTimer) { clearInterval(killTimer); killTimer = null; }
      if (idle) { clearTimeout(idle); idle = null; }
      for (const p of pending.values()) { if (p.timer) clearTimeout(p.timer); }
      pending.clear();
    };
    const finish = (err, result) => {
      if (settled) return;
      settled = true;
      cleanup();
      try { child.stdin.end(); } catch {}
      if (!closed) {
        if (err) {
          killTree('SIGTERM');
          scheduleForceKill();
        } else {
          // 正常结束先给子进程短暂优雅落盘退出窗口（600ms），未退再 SIGTERM/SIGKILL
          const grace = setTimeout(() => {
            if (!closed) {
              killTree('SIGTERM');
              scheduleForceKill();
            }
          }, 600);
          if (grace.unref) grace.unref();
          child.once('close', () => clearTimeout(grace));
        }
      }
      if (err) reject(classifyAcpError(err, stderr)); else resolve(result);
    };
    const kill = (reason) => {
      if (stopping) return;
      stopping = true;
      killTree('SIGTERM');
      scheduleForceKill();
      finish(reason);
    };
    const resetIdle = () => {
      if (idle) clearTimeout(idle);
      idle = setTimeout(() => kill(appError('worker_idle', {
        worker: 'agy', seconds: Math.round(idleMs / 1000), reason: stderr.trim().slice(-200),
      })), idleMs);
    };
    const send = (o) => { try { child.stdin.write(JSON.stringify(o) + '\n'); } catch (e) { kill(appError('spawn_failed', { reason: e.message })); } };
    function request(method, params, timeoutMs = 120000) {
      const id = nextId++;
      return new Promise((res, rej) => {
        // timeoutMs <= 0 表示无固定总时长上限（由活跃续期的 idle 定时器负责超时检测）
        const timer = timeoutMs > 0
          ? setTimeout(() => {
            pending.delete(id);
            rej(appError('worker_idle', { worker: 'agy', seconds: Math.round(timeoutMs / 1000), reason: `${method} 超时` }));
          }, timeoutMs)
          : null;
        pending.set(id, { res, rej, timer });
        send({ jsonrpc: '2.0', id, method, params });
      });
    }
    function emit(update) { onEvent({ event: 'step_update', step_update: { conversation_id: sid, ...update } }); }
    function onUpdate(u) {
      if (!u || !u.sessionUpdate) return;
      resetIdle();
      if (u.sessionUpdate === 'agent_message_chunk' && u.content) {
        if (sawToolSinceText) {
          textIndex = nextTool++;
          sawToolSinceText = false;
          if (text && !text.endsWith('\n\n')) text += text.endsWith('\n') ? '\n' : '\n\n';
        }
        if (u.content.type === 'text') {
          const chunk = u.content.text || '';
          text += chunk;
          emit({ step_index: textIndex, state: 'ACTIVE', step_type: 'agent_response', text_delta: chunk });
        } else if (u.content.type === 'image' && u.content.data) {
          const mime = String(u.content.mimeType || 'image/png').toLowerCase();
          const ext = mime.includes('jpeg') ? 'jpg' : mime.includes('webp') ? 'webp' : mime.includes('gif') ? 'gif' : 'png';
          try {
            const dir = '/media';
            fs.mkdirSync(dir, { recursive: true });
            const name = `agy-${crypto.randomUUID()}.${ext}`;
            fs.writeFileSync(path.join(dir, name), Buffer.from(u.content.data, 'base64'));
            const md = `![Antigravity 图片](/media/${name})`;
            const delta = (text && !text.endsWith('\n') ? '\n\n' : '') + md;
            text += delta;
            emit({ step_index: textIndex, state: 'ACTIVE', step_type: 'agent_response', text_delta: delta });
          } catch (e) {
            stderr += `\nimage output failed: ${e.message}`;
          }
        }
      } else if (u.sessionUpdate === 'agent_thought_chunk' && u.content && u.content.type === 'text') {
        if (sawToolSinceText) { textIndex = nextTool++; sawToolSinceText = false; }
        emit({ step_index: textIndex, state: 'ACTIVE', step_type: 'agent_response', thinking_delta: u.content.text || '' });
      } else if (u.sessionUpdate === 'tool_call' || u.sessionUpdate === 'tool_call_update') {
        sawToolSinceText = true;
        const key = u.toolCallId || u.toolCallId === 0 ? String(u.toolCallId) : (u.name || 'tool');
        if (!toolIndex.has(key)) toolIndex.set(key, nextTool++);
        const prev = toolMeta.get(key) || {};
        const name = u.name || u.title || prev.name || 'tool';
        const parameters = u.args || u.rawInput || prev.parameters || {};
        toolMeta.set(key, { name, parameters });
        const rawOut = u.rawOutput == null ? ''
          : typeof u.rawOutput === 'string' ? u.rawOutput
            : (u.rawOutput.output != null ? String(u.rawOutput.output)
              : (typeof u.rawOutput === 'object' && !u.rawOutput.error ? JSON.stringify(u.rawOutput) : ''));
        const contentOut = Array.isArray(u.content)
          ? u.content.map((c) => (c && (c.text || (c.content && c.content.text))) || '').filter(Boolean).join('\n')
          : '';
        const state = u.status === 'completed' ? 'DONE' : u.status === 'failed' || u.status === 'cancelled' ? 'ERROR' : 'ACTIVE';
        emit({ step_index: toolIndex.get(key), state, step_type: 'tool', tool_name: name,
          tool_info: { name, parameters, output: rawOut || contentOut || '', error: u.rawOutput && u.rawOutput.error } });
      }
    }
    function onMessage(m) {
      resetIdle();
      if (m && m.id != null && pending.has(m.id)) {
        const p = pending.get(m.id); pending.delete(m.id); if (p.timer) clearTimeout(p.timer);
        if (m.error) {
          const err = appError('worker_failed', { worker: 'agy', reason: m.error.message || JSON.stringify(m.error) });
          if (m.error.code != null) err.rpcCode = m.error.code;
          p.rej(err);
        } else p.res(m.result);
        return;
      }
      if (!m || !m.method) return;
      if (m.method === 'session/update') { onUpdate(m.params && m.params.update); return; }
      if (m.method === 'session/request_permission') {
        const opts = (m.params && m.params.options) || [];
        const denyOpt = () => {
          const deny = opts.find((o) => /reject|deny|cancel/i.test(String(o.optionId || o.kind || '')));
          return deny ? { outcome: 'selected', optionId: deny.optionId } : { outcome: 'cancelled' };
        };
        if (permissionMode === 'readonly') {
          send({ jsonrpc: '2.0', id: m.id, result: { outcome: denyOpt() } });
          return;
        }
        if (permissionMode === 'acceptEdits') {
          const tc = (m.params && m.params.toolCall) || {};
          const desc = String(tc.kind || tc.title || tc.name || (m.params && m.params.title) || '').toLowerCase();
          const isEdit = /\b(edit|write|patch|create|modify|replace|file)\b/.test(desc)
            && !/\b(bash|shell|exec|run|command|terminal|delete|remove)\b/.test(desc);
          if (!isEdit) {
            send({ jsonrpc: '2.0', id: m.id, result: { outcome: denyOpt() } });
            return;
          }
        }
        const pick = opts.find((o) => /allow|once|selected/i.test(String(o.optionId || o.kind || ''))) || opts[0];
        send({ jsonrpc: '2.0', id: m.id, result: { outcome: pick ? { outcome: 'selected', optionId: pick.optionId } : { outcome: 'cancelled' } } });
        return;
      }
      send({ jsonrpc: '2.0', id: m.id, error: { code: -32601, message: 'not supported' } });
    }

    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i).trim(); buf = buf.slice(i + 1);
        if (!line) continue;
        try { onMessage(JSON.parse(line)); } catch (e) { stderr += `\nbad acp line: ${e.message}`; }
      }
    });
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', (d) => { stderr = (stderr + d).slice(-4000); resetIdle(); });
    child.on('error', (e) => finish(appError('spawn_failed', { reason: e.message })));
    child.on('close', (code) => {
      closed = true;
      if (sigkillTimer) { clearTimeout(sigkillTimer); sigkillTimer = null; }
      if (buf.trim()) {
        try { onMessage(JSON.parse(buf.trim())); } catch {}
        buf = '';
      }
      if (!settled) finish(appError('worker_exit', { worker: 'agy', exit: code, reason: stderr.trim().slice(-300) }));
    });

    killTimer = setInterval(() => {
      if (cancelled()) {
        send({ jsonrpc: '2.0', method: 'session/cancel', params: { sessionId: sid } });
        kill(appError('worker_stopped', { worker: 'agy' }));
      }
    }, 300);
    resetIdle();

    (async () => {
      await request('initialize', { protocolVersion: 1, clientCapabilities: {}, clientInfo: { name: 'letoy', version: '1' } });
      const list = acpMcpServers(mcp);
      let s;
      if (old) {
        try { await request('session/resume', { sessionId: old, cwd, mcpServers: list }, 60000); s = old; }
        catch (e) {
          classifyAcpError(e, stderr);
          const reason = String(e.message || e);
          const gone = !e.kind && e.code !== 'worker_idle' && (
            e.rpcCode === -32602
            || /not found|does not exist|no such|unknown session|unknown conversation|invalid session|session\b[^\n]{0,80}\b(?:gone|expired|missing|invalid)|conversation\b[^\n]{0,80}\b(?:gone|expired|missing|invalid)/i.test(reason)
          );
          if (!gone) throw e;
          const err = appError('resume_gone', { worker: 'agy', reason });
          err.kind = 'resume_gone';
          throw err;
        }
      } else {
        const r = await request('session/new', { cwd, mcpServers: list }, 60000);
        s = r && r.sessionId;
        if (!s) throw appError('spawn_failed', { reason: 'ACP session/new 没有 sessionId' });
      }
      sid = s;
      if (model) {
        const base = String(model).replace(/-(low|medium|high|xhigh)$/, '');
        await request('session/set_config_option', { sessionId: sid, configId: 'model', value: base }).catch(() => {});
      }
      if (effort) {
        await request('session/set_config_option', { sessionId: sid, configId: 'thought_level', value: effort }).catch(() => {});
      }
      if (permissionMode === 'acceptEdits' || permissionMode === 'readonly') {
        const mode = permissionMode === 'acceptEdits' ? 'accept-edits' : 'plan';
        await request('session/set_config_option', { sessionId: sid, configId: 'mode', value: mode }).catch(() => {});
      }
      const prompt = [{ type: 'text', text: promptIn }].concat(imageBlocks(images));
      // session/prompt 不设固定总时长上限（timeoutMs=0），长任务只要持续输出就会通过 resetIdle 续期
      const result = await request('session/prompt', { sessionId: sid, prompt }, 0);
      if (!result || !['end_turn', 'max_tokens', 'max_turn_requests'].includes(result.stopReason)) {
        throw appError('worker_failed', { worker: 'agy', reason: `stopReason=${result && result.stopReason}` });
      }
      const u = result.usage || {};
      const usage = { input_tokens: u.inputTokens || 0, output_tokens: u.outputTokens || 0,
        cache_read_tokens: u.cachedReadTokens || 0, thinking_tokens: u.thoughtTokens || 0,
        total_tokens: u.totalTokens || 0 };
      onEvent({ event: 'result', type: 'result', usage, result: { conversation_id: sid, status: 'SUCCESS', response: text,
        duration_seconds: 0, num_turns: 1, usage } });
      finish(null, { session: 'acp:' + sid, text });
    })().catch((e) => finish(e));
  });
}

module.exports = { runAgyAcp, acpMcpServers };
