'use strict';
// dsh adapter：DeepSeek Harness（npm @deepseek-ai/dsh）的 headless 一次一轮模式。
//   dsh --profile headless --json [--session-id <id>] --patch <本轮.yml> -
// stdout 是逐行 JSON 事件（session/status/thinking/text/tool_call/tool_result/
// final，失败时 final.reason.kind=error 或单行 {"type":"error"}）；会话连续靠
// --session-id（首个 session 事件即得）。任务走 stdin（'-'），避免前导 - 被当成
// 参数或大消息触发 E2BIG。
//
// 模型/强度：headless 没有 -m/--effort 旗标，改由每轮临时 patch 覆盖
// agent-default-model（provider 固定 deepseek-official 这条 Anthropic Messages
// 路由，DEEPSEEK_BASE_URL 换端点）；续聊时 dsh 自己会在历史里插「模型已切换」。
// 同一 patch 关掉会话标题（每轮多一次 LLM 请求，letoy 自己起标题）。
//
// 权限：proot 里没有 bubblewrap，内核多半也不开 Landlock，dsh 的 workspace-write/
// read-only 沙箱拒跑 bash（fail closed）。letoy「完全」= danger-full-access（容器
// 本身就是沙箱，与 codex 同口径），「只读」= read-only（命令一律被拒，读文件照常）。
// 审批一律 never：headless 没有人能点「允许」。
//
// 图片：headless 只收文本，图片以路径交给模型，由 dsh 的 read_image 工具读取
// （deepseek-flash 支持图像输入；纯文本模型会如实报不支持）。
//
// 测试注假 CLI：LETOY_DSH_BIN（与 claude/codex 同套路）。

const { appError } = require('./errors.cjs');
const { spawn } = require('node:child_process');
const { toolchainEnv } = require('./selfhost.cjs');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { dshMcpPatch } = require('./mcp.cjs');

/** 可选包安装位置（install.sh 同口径）：放 /root 下，换 rootfs（OTA）不丢 */
const dshHome = () => process.env.LETOY_DSH_HOME
  || path.join(process.env.HOME || '/root', '.local/share/letoy-dsh');
const dshBin = () => process.env.LETOY_DSH_BIN || path.join(dshHome(), 'bin/dsh');
/** MCP 插件在不在（协议 13）：headless 组合不挂 dsh-mcp-client，0.27 前的安装瘦身会把它
 *  挪走；不在就不往 patch 里插（插了 dsh 会因解析不到包报错），能力页提示重装补齐 */
const dshMcpReady = () => fs.existsSync(path.join(dshHome(), 'app/node_modules/@deepseek-ai/dsh-mcp-client/package.json'));
/** dsh 未指定模型时的默认档（dsh-base agent-default-model 的出厂值） */
const DEFAULT_MODEL = 'deepseek-flash';
const PROVIDER_ROUTE = 'deepseek-official';
const PERMISSION = { full: 'danger-full-access', readonly: 'read-only' };
// letoy 强度档 → dsh deepseek 路由认的档（off/low/high/max）。目录推断/注册表只给
// low/high/max；其余是别家目录残留时的就近吸附，免得 dsh 报 UNSUPPORTED_REASONING_EFFORT
const EFFORT = { none: 'off', minimal: 'low', low: 'low', medium: 'high', high: 'high', xhigh: 'max', max: 'max' };
const IDLE_TIMEOUT_MS = 600000; // 无任何输出 10 分钟判死（dsh 自带流式空闲 5 分钟+重试）
const TOOL_IDLE_TIMEOUT_MS = 900000; // 有工具在跑（编译等）最多静默 15 分钟

// dsh 的 deepseek 路由默认每次请求 max_tokens=256000（DeepSeek 官方上限），别家 Anthropic
// 兼容端点多半更小：GLM 拒收 >131072（实测会报 [1210] max_tokens 参数非法）。
// 非 DeepSeek 官方端点一律压到 32768（Claude Code 同款默认输出上限，思考也计入）；
// 官方端点保持 dsh 默认。LETOY_DSH_MAX_TOKENS 可覆盖（正整数）。
const COMPAT_MAX_TOKENS = 32768;
const OFFICIAL_HOSTS = new Set(['api.deepseek.com']);
function maxTokensFor(baseUrl) {
  const forced = Number(process.env.LETOY_DSH_MAX_TOKENS);
  if (Number.isInteger(forced) && forced > 0) return forced;
  if (!baseUrl) return null; // 未注入端点 = 官方默认端点（或 ~/.dsh/.env 自带），沿用 dsh 默认
  try { return OFFICIAL_HOSTS.has(new URL(baseUrl).hostname) ? null : COMPAT_MAX_TOKENS; }
  catch { return COMPAT_MAX_TOKENS; }
}

/** YAML 双引号标量（JSON 字符串就是合法的 YAML 双引号串） */
const yamlStr = (s) => JSON.stringify(String(s));

/** 本轮 patch：模型/强度 + 关会话标题。返回 YAML 文本。 */
function turnPatch({ model, effort, maxTokens, mcp }) {
  const lines = [
    '- id: agent-default-model',
    '  config:',
    `    provider: ${yamlStr(PROVIDER_ROUTE)}`,
    `    model: ${yamlStr(model || DEFAULT_MODEL)}`,
  ];
  const e = effort && EFFORT[effort];
  if (e) lines.push(`    reasoningEffort: ${yamlStr(e)}`);
  // llm-deepseek 这一行在 dsh-base 里没有 config，整段替换不会丢别的字段
  if (maxTokens) lines.push('- id: llm-deepseek', '  config:', `    maxTokens: ${Math.floor(maxTokens)}`);
  lines.push('- id: session-title', '  disabled: true', '- id: session-title-llm', '  disabled: true');
  // MCP（协议 13）：每台服务器插一行 dsh-mcp-client（docs/capabilities-memory.md §2.2）
  lines.push(...dshMcpPatch(mcp));
  return lines.join('\n') + '\n';
}

/** 带图时把路径交代给模型（read_image 工具读） */
function promptWithImage(prompt, image, images) {
  const list = Array.isArray(images) && images.length ? images : image ? [image] : [];
  if (!list.length) return prompt;
  if (list.length === 1) return `${prompt}\n\n[用户随消息附了一张图片：${list[0]}。请先用 read_image 工具查看它，再回答。]`;
  return `${prompt}\n\n[用户随消息附了 ${list.length} 张图片（按顺序）：${list.join('、')}。请先用 read_image 工具逐张查看，再回答。]`;
}

function classify(err, text) {
  if (/\bAUTH\b|invalid api key|no API key|MISSING_CREDENTIAL|\b401\b|unauthorized/i.test(text)) err.kind = 'auth';
  else if (/\b(?:429|5\d\d)\b|RATE_LIMIT|TRANSPORT|network|fetch failed|ECONN\w*|ENET\w*|EAI_AGAIN|ENOTFOUND|ETIMEDOUT|timed? ?out|socket hang up/i.test(text)) err.kind = 'transient';
  else if (/session\b[^\n]{0,100}\b(?:not found|does not exist)/i.test(text)) err.kind = 'resume_gone';
  return err;
}

/**
 * 跑一轮 dsh。统一 adapter 口径（协议 10，见 workers.cjs）：prompt 是 api 层拼好的
 * 本轮输入（含运行时身份块）；env 是 Provider 注入（DEEPSEEK_API_KEY/BASE_URL），
 * 未配 Provider 时不传——dsh 自己读 $DSH_HOME/.env（login.sh 写的 key）。
 * onEvent 收每个原始事件；adapter 给 text/thinking 事件补 letoyStep（第几步），
 * 给 session 事件补 model（本轮实际请求的模型 id）。返回 { session, text }。
 */
function runDsh({ prompt: promptIn, msg, session, bin, env, image, images, model, effort, mcp, capsEnv, pathPrefix = '',
  cwd = process.env.HOME || '/root', permissionMode = 'full',
  onEvent = () => {}, onSpawn, idleTimeoutMs = IDLE_TIMEOUT_MS, killGraceMs = 2000 }) {
  return new Promise((resolve, reject) => {
    if (!PERMISSION[permissionMode]) return reject(appError('bad_permission_mode'));
    const prompt = promptWithImage(promptIn != null ? promptIn : (msg || ''), image, images);
    let patchDir;
    try {
      patchDir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-dsh-'));
      fs.writeFileSync(path.join(patchDir, 'turn.yml'), turnPatch({ model, effort,
        maxTokens: maxTokensFor(env && env.DEEPSEEK_BASE_URL),
        mcp: mcp && mcp.length && dshMcpReady() ? mcp : [] }), { mode: 0o600 });
    } catch (e) {
      if (patchDir) fs.rmSync(patchDir, { recursive: true, force: true });
      return reject(appError('spawn_failed', { reason: e.message }));
    }
    const args = ['--profile', 'headless', '--patch', path.join(patchDir, 'turn.yml'), '--json',
      '--permission-mode', PERMISSION[permissionMode], '--approval-policy', 'never'];
    if (session) args.push('--session-id', session);
    args.push('-');
    const tc = toolchainEnv() || {};
    const child = spawn(bin || dshBin(), args, {
      env: {
        ...tc,
        ...capsEnv,
        ...env,
        HOME: process.env.HOME || '/root',
        LANG: 'C.UTF-8',
        NO_COLOR: '1',
        DSH_TELEMETRY_DISABLED: '1', // 开源 App 不替用户往 dsh 遥测端点上报
        // 材料 PATH 只前置，不整体覆盖工具链/基础 PATH
        PATH: [pathPrefix, tc.PATH || '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin']
          .filter(Boolean).join(':'),
      },
      cwd,
      stdio: ['pipe', 'pipe', 'pipe'],
      detached: true, // 独立进程组：/stop 整组杀
    });
    child.stdin.on('error', () => {});
    child.stdin.end(prompt || '\n');
    const effectiveModel = model || DEFAULT_MODEL;
    let stderr = '', outSession = session || null, final = null, lastError = '';
    let step = 0, settled = false, phase = 'starting', idleTimer, killTimer, heartbeat;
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
    const finish = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(idleTimer); clearTimeout(killTimer); clearInterval(heartbeat);
      fs.rmSync(patchDir, { recursive: true, force: true });
      if (!err) return resolve({ session: outSession, text: final.text || '' });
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
      idleTimer = setTimeout(() => terminate(appError('worker_idle', { worker: 'dsh',
        seconds: Math.round(timeout / 1000), reason: lastError || redact(stderr.trim().slice(-300)) })), timeout);
    };
    const onLine = (line) => {
      if (settled) return;
      line = line.trim();
      if (!line || line[0] !== '{') return;
      let evt;
      try { evt = JSON.parse(line); } catch { return; }
      activity();
      switch (evt.type) {
        case 'session':
          if (evt.sessionId) outSession = evt.sessionId;
          evt = { ...evt, model: effectiveModel };
          phase = 'waiting';
          break;
        case 'status':
          if (evt.phase === 'step_start') { step += 1; phase = 'working'; }
          break;
        case 'thinking': case 'text':
          evt = { ...evt, letoyStep: step };
          phase = 'working';
          break;
        case 'tool_call': activeTools.add(evt.callId); break;
        case 'tool_result': activeTools.delete(evt.callId); break;
        case 'final':
          final = evt;
          if (evt.sessionId) outSession = evt.sessionId;
          if (evt.reason && evt.reason.kind === 'error') {
            const e = evt.reason.error || {};
            lastError = redact([e.code, e.message].filter(Boolean).join(': ') || 'dsh error');
          }
          break;
        case 'error':
          lastError = redact(evt.message || 'dsh error');
          evt = { ...evt, message: lastError };
          break;
        default: break;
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
      // headless 把「dsh: reasoning:」思考流和诊断写 stderr；只留尾巴做错误原因
      stderr = (stderr + redact(d)).slice(-4000);
      activity();
    });
    child.on('error', (e) => finish(appError('spawn_failed', { reason: e.message })));
    child.on('close', (code) => {
      if (settled || killTimer) return;
      if (buf.trim()) onLine(buf);
      const kind = final && final.reason && final.reason.kind;
      if (code === 0 && final && kind !== 'error' && kind !== 'aborted') return finish();
      if (lastError) return finish(appError('worker_failed', { worker: 'dsh', reason: lastError }));
      const tail = stderr.trim().split('\n').filter((l) => !/^dsh: (?:warning|reasoning)|\(waiting for service/.test(l)).slice(-5).join('\n');
      finish(appError('worker_exit', { worker: 'dsh', exit: code, reason: tail.slice(-300) }));
    });
    activity();
    heartbeat = setInterval(status, 15000);
    status();
    if (onSpawn) onSpawn(child);
  });
}

module.exports = { runDsh, dshBin, dshHome, dshMcpReady, turnPatch, maxTokensFor, promptWithImage, DEFAULT_MODEL, EFFORT, PERMISSION };
