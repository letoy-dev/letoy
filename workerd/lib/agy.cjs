'use strict';
// agy adapter：Google Antigravity CLI（agy）的 headless stream-json 一次一轮模式。
//   agy --input-format stream-json --output-format stream-json
//       [--conversation <id>] [--model <id>] [--effort <level>]
//       [--dangerously-skip-permissions --mode auto | --mode accept-edits | --mode plan]
//       --settings <本轮.json> [--add-dir <本轮MCP插件目录>]
// stdin 喂一行 {"event":"user","message":{"content":"..."}}，避免前导 - 被当成参数
// 或大消息触发 E2BIG；stdout 逐行输出 init / step_update / result 事件。
//
// 沙箱：proot 环境下 Linux namespace 沙箱会 fork/exec EPERM，本轮临时 --settings
// 显式写入 {"enableTerminalSandbox":false,"trustedWorkspaces":[cwd,...]}，不动用户
// 自己的 ~/.gemini/antigravity-cli/settings.json。
//
// MCP：按轮建临时 plugin 目录（.agents/plugins/letoy-mcp/{plugin.json,mcp_config.json}）
// 经 --add-dir 挂入，不改写 ~/.gemini/config/mcp_config.json，轮末删除。
//
// 图片：stream-json 输入只发文本，图片以本地绝对路径交代给模型，由 agy 内置
// read_file / view_file 工具查看。
//
// 测试注假 CLI：LETOY_AGY_BIN（与 claude/codex/dsh 同套路）。

const { appError } = require('./errors.cjs');
const { runAgyAcp } = require('./agy-acp.cjs');
const { spawn } = require('node:child_process');
const { toolchainEnv } = require('./selfhost.cjs');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { agyMcpConfig } = require('./mcp.cjs');

const homeOf = () => process.env.HOME || '/root';

/** 探测本机 agy 可执行文件：优先环境变量，其次常见安装位；都不在回默认位让 auth 报 cli_missing */
function agyBin(home = homeOf()) {
  if (process.env.LETOY_AGY_BIN) return process.env.LETOY_AGY_BIN;
  const candidates = [
    path.join(home, '.local/bin/agy'),
    '/usr/local/bin/agy',
    '/opt/node/bin/agy',
  ];
  for (const p of candidates) {
    try {
      fs.accessSync(p, fs.constants.X_OK);
      if (fs.statSync(p).isFile()) return p;
    } catch {}
  }
  return candidates[0];
}

/** agy 的 OAuth 凭据文件位（~/.gemini/antigravity-cli/antigravity-oauth-token） */
const agyCredFile = (home = homeOf()) => path.join(home, '.gemini/antigravity-cli/antigravity-oauth-token');

/** 权限模式映射：容器即沙箱，full 跳过确认；acceptEdits 自动放行编辑；readonly 走 plan 模式 */
const PERMISSION_ARGS = {
  full: ['--dangerously-skip-permissions', '--mode', 'auto'],
  acceptEdits: ['--mode', 'accept-edits'],
  readonly: ['--mode', 'plan'],
};

const EFFORT = {
  minimal: 'low',
  low: 'low',
  medium: 'medium',
  high: 'high',
  xhigh: 'xhigh',
  max: 'max',
};

/** agy 的模型 id 自带 effort 后缀（如 gemini-4-neon-high）。模型后缀与 --effort
 *  同时传且不一致时 agy 会直接报 invalid model selection；这里统一归一：
 *  - 有后缀且 effort 不同 → 去掉后缀，改传 --effort（已验证 --model gemini-4-neon --effort medium 可用）
 *  - 后缀与 effort 相同 → 只传带后缀的 --model
 *  - 无后缀 / 无 effort → 原样传
 */
function modelEffortArgs(model, effort) {
  const e = effort && EFFORT[effort];
  if (!model) return e ? ['--effort', e] : [];
  if (!e) return ['--model', model];
  const m = model.match(/^(.*)-(low|medium|high|xhigh)$/);
  if (m && m[2] !== e) return ['--model', m[1], '--effort', e];
  if (m) return ['--model', model, '--effort', e];
  return ['--model', model, '--effort', e];
}

/** 内置模型目录（对应 `agy models` 常见档位；无第三方 Provider 时供客户端直接点选，也可自定义填写） */
const AGY_MODELS = [
  // 不再把 agy models 里带 effort 后缀的别名逐条塞给 UI：别名是「模型+强度」的
  // 预组合，和 App 的强度选择器叠加会冲突。这里只列基础模型，强度单独选。
  { id: 'gemini-4-neon', name: 'Gemini 4 Neon', efforts: ['low', 'medium', 'high', 'xhigh'], defaultEffort: 'high' },
  { id: 'gemini-4-carbon', name: 'Gemini 4 Carbon', efforts: ['low', 'medium', 'high'], defaultEffort: 'high' },
  { id: 'gemini-4-hydrogen', name: 'Gemini 4 Hydrogen', efforts: ['low', 'medium', 'high', 'xhigh'], defaultEffort: 'high' },
  { id: 'claude-opus-5-5', name: 'Claude Opus 5.5', efforts: ['low', 'medium', 'high'], defaultEffort: 'high' },
  { id: 'claude-sonnet-5-5', name: 'Claude Sonnet 5.5', efforts: ['low', 'medium', 'high'], defaultEffort: 'high' },
];

const IDLE_TIMEOUT_MS = 600000; // 无任何输出 10 分钟判死
const TOOL_IDLE_TIMEOUT_MS = 900000; // 有工具在跑最多静默 15 分钟

/** 带图时把本地路径交代给模型（agy 的 read_file / view_file 工具原生支持查看图片） */
function promptWithImage(prompt, image, images) {
  const list = Array.isArray(images) && images.length ? images : image ? [image] : [];
  if (!list.length) return prompt;
  if (list.length === 1) return `${prompt}\n\n[用户随消息附了一张图片：${list[0]}。请先用 read_file 工具查看它，再回答。]`;
  return `${prompt}\n\n[用户随消息附了 ${list.length} 张图片（按顺序）：${list.join('、')}。请先用 read_file 工具逐张查看，再回答。]`;
}

function classify(err, text) {
  if (/authentication required|not authenticated|unauthenticated|unauthorized|login required|oauth.*(?:expired|invalid|missing)|\b401\b/i.test(text)) {
    err.kind = 'auth';
  } else if (/\b(?:429|5\d\d)\b|rate[_ ]limit|resource_exhausted|network|fetch failed|ECONN\w*|ENET\w*|EAI_AGAIN|ENOTFOUND|ETIMEDOUT|timed? ?out|socket hang up|unavailable/i.test(text)) {
    err.kind = 'transient';
  } else if (/conversation\b[^\n]{0,100}\b(?:not found|does not exist|invalid)|unknown conversation|no conversation found/i.test(text)) {
    err.kind = 'resume_gone';
  }
  return err;
}

/**
 * 跑一轮 agy。统一 adapter 口径（协议 10，见 workers.cjs）：
 * prompt 是 api 层拼好的本轮输入（含运行时身份块）；onEvent 收每个原始 NDJSON 事件。
 * 返回 { session, text }。
 */
function runAgyHeadless({ prompt: promptIn, msg, session, bin, env, image, images, model, effort, mcp, capsEnv, pathPrefix = '',
  cwd = homeOf(), permissionMode = 'full',
  onEvent = () => {}, onSpawn, idleTimeoutMs = IDLE_TIMEOUT_MS, killGraceMs = 2000 }) {
  return new Promise((resolve, reject) => {
    if (!PERMISSION_ARGS[permissionMode]) return reject(appError('bad_permission_mode'));
    const prompt = promptWithImage(promptIn != null ? promptIn : (msg || ''), image, images);
    let tmpDir = null;
    let settingsFile = null;
    let mcpRoot = null;
    try {
      tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-agy-'));
      const trusted = [cwd];
      if (mcp && mcp.length) {
        mcpRoot = path.join(tmpDir, 'mcp-ws');
        const pluginDir = path.join(mcpRoot, '.agents', 'plugins', 'letoy-mcp');
        fs.mkdirSync(pluginDir, { recursive: true });
        fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({ name: 'letoy-mcp' }), { mode: 0o600 });
        fs.writeFileSync(path.join(pluginDir, 'mcp_config.json'), JSON.stringify(agyMcpConfig(mcp)), { mode: 0o600 });
        trusted.push(mcpRoot);
      }
      settingsFile = path.join(tmpDir, 'settings.json');
      fs.writeFileSync(settingsFile, JSON.stringify({
        enableTerminalSandbox: false,
        trustedWorkspaces: trusted,
      }), { mode: 0o600 });
    } catch (e) {
      if (tmpDir) fs.rmSync(tmpDir, { recursive: true, force: true });
      return reject(appError('spawn_failed', { reason: e.message }));
    }

    const args = ['--input-format', 'stream-json', '--output-format', 'stream-json', '--settings', settingsFile];
    if (session) args.push('--conversation', session);
    args.push(...modelEffortArgs(model, effort));
    args.push(...PERMISSION_ARGS[permissionMode]);
    if (mcpRoot) args.push('--add-dir', mcpRoot);

    const home = homeOf();
    const tc = toolchainEnv() || {};
    const basePath = tc.PATH || '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin';
    const localBin = path.join(home, '.local/bin');
    const fullPath = [pathPrefix, localBin, basePath].filter(Boolean).join(':');

    const child = spawn(bin || agyBin(home), args, {
      env: {
        ...tc,
        ...capsEnv,
        ...env,
        HOME: home,
        LANG: 'C.UTF-8',
        NO_COLOR: '1',
        AGY_CLI_DISABLE_AUTO_UPDATE: 'true',
        PATH: fullPath,
      },
      cwd,
      stdio: ['pipe', 'pipe', 'pipe'],
      detached: true, // 独立进程组：/stop 整组杀
    });

    const stdinLine = JSON.stringify({ event: 'user', message: { content: prompt || '\n' } }) + '\n';
    child.stdin.on('error', () => {});
    child.stdin.end(stdinLine);

    let stderr = '', outSession = session || null, finalResult = null, lastError = '';
    let settled = false, phase = 'starting', idleTimer, killTimer, heartbeat;
    const activeTools = new Set();
    const startedAt = Date.now();
    const secrets = Object.entries(env || {}).filter(([k, v]) => /key|token|secret/i.test(k) && typeof v === 'string' && v)
      .map(([, v]) => v);
    const redact = (value) => {
      let safe = String(value || '').replace(/\x1b\[[0-9;]*m/g, '');
      for (const s of secrets) safe = safe.split(s).join('***');
      return safe.replace(/Bearer\s+[^\s"']+/gi, 'Bearer ***').replace(/\bsk-[A-Za-z0-9_-]{8,}/g, 'sk-***');
    };
    const status = () => onEvent({ type: 'letoy.status', phase, elapsedMs: Date.now() - startedAt });
    const cleanup = () => {
      if (tmpDir) {
        fs.rmSync(tmpDir, { recursive: true, force: true });
        tmpDir = null;
      }
    };
    const finish = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(idleTimer); clearTimeout(killTimer); clearInterval(heartbeat);
      cleanup();
      if (!err) return resolve({ session: outSession, text: (finalResult && finalResult.response) || '' });
      err.stderr = stderr;
      reject(classify(err, `${err.message}\n${stderr}`));
    };
    const signal = (sig) => {
      if (!child.pid) return;
      try { process.kill(-child.pid, sig); } catch { try { child.kill(sig); } catch {} }
    };
    const terminate = (err) => {
      if (settled || killTimer) return;
      clearTimeout(idleTimer);
      signal('SIGTERM');
      killTimer = setTimeout(() => { signal('SIGKILL'); finish(err); }, killGraceMs);
      child.once('close', () => finish(err));
    };
    const activity = () => {
      if (settled || killTimer) return;
      clearTimeout(idleTimer);
      const timeout = activeTools.size ? Math.max(idleTimeoutMs, TOOL_IDLE_TIMEOUT_MS) : idleTimeoutMs;
      idleTimer = setTimeout(() => terminate(appError('worker_idle', {
        worker: 'agy',
        seconds: Math.round(timeout / 1000),
        reason: lastError || redact(stderr.trim().slice(-300)),
      })), timeout);
    };
    const onLine = (line) => {
      if (settled) return;
      line = line.trim();
      if (!line || line[0] !== '{') return;
      let evt;
      try { evt = JSON.parse(line); } catch { return; }
      activity();
      if (evt.conversation_id) outSession = evt.conversation_id;
      if (evt.event === 'init') {
        phase = 'waiting';
      } else if (evt.event === 'step_update' && evt.step_update) {
        const su = evt.step_update;
        if (su.conversation_id) outSession = su.conversation_id;
        if (su.step_type === 'tool') {
          const key = su.step_index != null ? su.step_index : su.tool_name;
          if (su.state === 'ACTIVE') activeTools.add(key);
          else activeTools.delete(key);
          phase = 'working';
        } else if (su.step_type === 'agent_response') {
          phase = 'working';
        }
      } else if (evt.event === 'result' && evt.result) {
        finalResult = evt.result;
        if (evt.result.conversation_id) outSession = evt.result.conversation_id;
        if (evt.result.status === 'ERROR' || evt.result.error) {
          lastError = redact(evt.result.error || 'agy error');
        }
      }
      onEvent(evt);
      status();
    };

    let buf = '';
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) { onLine(buf.slice(0, i)); buf = buf.slice(i + 1); }
    });
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', (d) => {
      stderr = (stderr + redact(d)).slice(-4000);
      activity();
    });
    child.on('error', (e) => finish(appError('spawn_failed', { reason: e.message })));
    child.on('close', (code) => {
      if (settled || killTimer) return;
      if (buf.trim()) onLine(buf);
      const ok = code === 0 && finalResult && finalResult.status === 'SUCCESS';
      if (ok) return finish();
      if (lastError) return finish(appError('worker_failed', { worker: 'agy', reason: lastError }));
      const tail = stderr.trim().split('\n').slice(-5).join('\n');
      finish(appError('worker_exit', { worker: 'agy', exit: code, reason: tail.slice(-300) }));
    });
    activity();
    heartbeat = setInterval(status, 15000);
    status();
    if (onSpawn) onSpawn(child);
  });
}

function runAgy(opts = {}) {
  const list = Array.isArray(opts.images) && opts.images.length ? opts.images
    : (opts.image ? [opts.image] : []);
  const acpSession = typeof opts.session === 'string' && opts.session.startsWith('acp:');
  // 图片只能走 ACP；一旦会话进入 ACP，后续纯文本也继续用 ACP 续聊。
  if (list.length || acpSession || (opts.acp && process.env.LETOY_AGY_ACP !== '0')) {
    return runAgyAcp({ ...opts, bin: opts.bin || agyBin(), images: list });
  }
  return runAgyHeadless(opts);
}

module.exports = { runAgy, agyBin, agyCredFile, promptWithImage, AGY_MODELS, EFFORT, modelEffortArgs, PERMISSION_ARGS };
