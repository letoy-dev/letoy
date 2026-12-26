'use strict';
// codex adapter：spawn rootfs 里的 codex exec --json，JSONL 事件流转 ndjson。
// 会话连续用 exec resume <thread_id>（thread.started 事件即得 thread_id）。
// musl 静态二进制，glibc/musl rootfs 通吃；--skip-git-repo-check 让 /root 可当 cwd。
// 图片用 exec 原生 -i（resume 子命令也支持）；model/effort 是 -m/-c 覆盖。
// 测试注假 CLI：LETOY_CODEX_BIN（与 claude adapter 同套路）。

const { appError, MESSAGES } = require('./errors.cjs');
const { spawn, execFile } = require('node:child_process');
const { toolchainEnv } = require('./selfhost.cjs');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const tls = require('node:tls');
const { tomlStr } = require('./provider.cjs');
const { codexMcpArgs } = require('./mcp.cjs');
const { fetchedModel } = require('./models.cjs');

const DEFAULT_BIN = '/opt/node/bin/codex';
const IDLE_TIMEOUT_MS = { low: 120000, medium: 240000, high: 480000, xhigh: 600000 };

// 精简 rootfs 没有任何 CA 证书时，rustls 静态 CLI（codex）验不过服务端证书：TCP 连
// 上、TLS 握手即断，对上层只报 error sending request（node 系 CLI 自带根证书不受
// 影响）。用 node 内置的 Mozilla 根证书物化成 PEM 补齐；目标已有（完整发行版/开发
// 机）不动。LETOY_CA_FILE 可换路径（测试用）。
function ensureCaBundle() {
  const explicit = process.env.LETOY_CA_FILE;
  const file = explicit || '/etc/ssl/certs/ca-certificates.crt';
  try {
    if (fs.statSync(file).size > 0) return file;
  } catch { /* 缺失或空 → 生成 */ }
  // 非 Linux（如 macOS）若系统已有 CA 证书且未指定 LETOY_CA_FILE，直接复用
  if (!explicit) {
    try {
      if (fs.statSync('/etc/ssl/cert.pem').size > 0) return '/etc/ssl/cert.pem';
    } catch {}
  }
  const pem = tls.rootCertificates.map((c) =>
    (c.includes('BEGIN CERTIFICATE') ? c : `-----BEGIN CERTIFICATE-----\n${c}\n-----END CERTIFICATE-----`)).join('\n');
  const writeAtomic = (target) => {
    fs.mkdirSync(path.dirname(target), { recursive: true });
    const tmp = `${target}.${process.pid}.letoy-tmp`;
    fs.writeFileSync(tmp, pem, { mode: 0o644 });
    fs.renameSync(tmp, target); // 原子换入，并发读者不会看到半个文件
    return target;
  };
  try {
    return writeAtomic(file);
  } catch (e) {
    // 非 root 开发机 /etc/ssl/certs 无写权限时回落临时目录，避免污染系统路径
    if (!explicit && (e.code === 'EACCES' || e.code === 'EPERM' || e.code === 'EROFS')) {
      return writeAtomic(path.join(os.tmpdir(), 'letoy-ca-certificates.crt'));
    }
    throw e;
  }
}

/** Codex CLI 登录模式的内置模型目录（Worker 的 CLI 登录本身就是一种 Provider）。
 *  Codex CLI 会把官方可见模型与各模型支持的推理强度写到 ~/.codex/models_cache.json，
 *  读它比在 letoy 里硬编码一份模型表更准；文件缺失/损坏时回退为空目录（默认档 + 自定义）。
 *  LETOY_CODEX_MODELS_CACHE 可换路径（测试用）。 */
let loginModelsCache = { file: '', mtimeMs: 0, size: -1, models: [], fetchedAt: 0 };

function codexModelsFile() {
  return process.env.LETOY_CODEX_MODELS_CACHE
    || path.join(process.env.CODEX_HOME || path.join(process.env.HOME || '/root', '.codex'), 'models_cache.json');
}

function parseCodexCatalog(data, fallbackFetchedAt = 0) {
  const raw = Array.isArray(data && data.models) ? data.models : [];
  const seen = new Set();
  const out = [];
  for (const m of raw) {
    if (!m || typeof m.slug !== 'string' || !m.slug || m.visibility === 'hide' || seen.has(m.slug)) continue;
    seen.add(m.slug);
    out.push(fetchedModel({ ...m, id: m.slug }));
    if (out.length >= 200) break;
  }
  const parsed = Date.parse(data && data.fetched_at);
  return { models: out, fetchedAt: Number.isFinite(parsed) ? parsed : fallbackFetchedAt };
}

function codexLoginModelsInfo() {
  try {
    const file = codexModelsFile();
    const st = fs.statSync(file);
    if (loginModelsCache.file === file && loginModelsCache.mtimeMs === st.mtimeMs
      && loginModelsCache.size === st.size) {
      return { models: loginModelsCache.models, fetchedAt: loginModelsCache.fetchedAt };
    }
    const data = JSON.parse(fs.readFileSync(file, 'utf8'));
    const info = parseCodexCatalog(data, st.mtimeMs || 0);
    loginModelsCache = { file, mtimeMs: st.mtimeMs, size: st.size, ...info };
    return info;
  } catch { return { models: [], fetchedAt: 0 }; }
}

function codexLoginModels() {
  return codexLoginModelsInfo().models;
}

/** 主动刷新 Codex CLI 登录模型目录：跑 `codex debug models` 让 CLI 向官方重新拉清单
 *  并写回 models_cache.json，随后从输出/缓存取清洗后的目录。失败带原因 reject。 */
function refreshCodexLoginModels() {
  return new Promise((resolve, reject) => {
    const exe = process.env.LETOY_CODEX_BIN || DEFAULT_BIN;
    const env = {
      ...process.env,
      HOME: process.env.HOME || '/root',
      NO_COLOR: '1',
      SSL_CERT_FILE: ensureCaBundle(),
    };
    execFile(exe, ['debug', 'models'], {
      env,
      encoding: 'utf8',
      timeout: 60000,
      killSignal: 'SIGKILL',
      maxBuffer: 32 * 1024 * 1024,
    }, (err, stdout, stderr) => {
      if (err) {
        if (err.killed || err.code === 'ETIMEDOUT') return reject(appError('models_timeout'));
        if (err.code === 'ENOENT') return reject(appError('worker_missing'));
        const reason = String(stderr || err.message || '').trim()
          .split('\n').slice(-3).join(' ').slice(0, 200);
        return reject(appError('fetch_failed', { reason: reason || err.code || 'codex_failed' }));
      }
      // 命令行输出了完整目录：直接采用（真实 CLI 同时已写回 models_cache.json）；
      // 输出异常时再回退读缓存文件。
      let info = null;
      if (stdout) {
        try {
          const parsed = parseCodexCatalog(JSON.parse(stdout), Date.now());
          if (parsed.models.length) info = parsed;
        } catch {}
      }
      if (!info) {
        loginModelsCache = { file: '', mtimeMs: 0, size: -1, models: [], fetchedAt: 0 };
        info = codexLoginModelsInfo();
      } else {
        // 用当前缓存文件的 stat 标成已读：同一文件再来 GET /workers 时直接复用本次结果，
        // 文件真正变化（下次 CLI 写入）时 stat 不同会重新解析。
        try {
          const file = codexModelsFile();
          const st = fs.statSync(file);
          loginModelsCache = { file, mtimeMs: st.mtimeMs, size: st.size, ...info };
        } catch {}
      }
      if (!info.models.length) return reject(appError('bad_response', { reason: 'Codex 未返回可用模型清单' }));
      return resolve(info);
    });
  });
}

/**
 * 跑一轮 codex exec。onEvent(evt) 收每个 JSONL 事件（已解析）。
 * 统一 adapter 口径（协议 10，见 workers.cjs）：prompt 是 api 层拼好的本轮输入
 * （含运行时身份块）；env/args 是 Provider 注入：env 带密钥环境变量，args 是
 * `codex exec -c k=v` 的 config 覆盖串；未配 Provider 时都不传。
 * image/model/effort 是本轮解析后的选择（可选）。msg/extraArgs 是旧名，兼容保留。
 * mcp 是本轮启用的 MCP 服务器（协议 13）：翻成 -c mcp_servers.* 覆盖，不动 config.toml；
 * capsEnv 是 letoy 给子进程的标识（LETOY_WORKER/LETOY_SESSION）。
 * 返回 { session, text }；进程失败 reject（message 带 stderr 尾部）。
 */
function runCodex({ prompt: promptIn, msg: msgIn, session, bin, env, args: argsIn, extraArgs, image, images, model, effort, mcp, capsEnv, pathPrefix = '',
  cwd = process.env.HOME || '/root', permissionMode = 'full',
  onEvent = () => {}, onSpawn, modelCatalog, idleTimeoutMs = IDLE_TIMEOUT_MS[effort] || IDLE_TIMEOUT_MS.low, killGraceMs = 2000 }) {
  const msg = promptIn != null ? promptIn : (msgIn || '');
  return new Promise((resolve, reject) => {
    if (!['full', 'readonly'].includes(permissionMode)) return reject(appError('bad_permission_mode'));
    const base = bin || process.env.LETOY_CODEX_BIN || DEFAULT_BIN;
    const cfg = [...(argsIn || extraArgs || [])];
    // 容器本身就是沙箱；CLI 登录与 Provider 使用相同权限，readonly 明确保留只读沙箱。
    cfg.push('-c', `sandbox_mode=${tomlStr(permissionMode === 'readonly' ? 'read-only' : 'danger-full-access')}`);
    cfg.push('-c', 'approval_policy="never"');
    cfg.push(...codexMcpArgs(mcp));
    let catalogDir = null;
    if (modelCatalog) {
      catalogDir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-codex-models-'));
      const file = path.join(catalogDir, 'models.json');
      try {
        fs.writeFileSync(file, JSON.stringify(modelCatalog), { mode: 0o600 });
      } catch (e) { fs.rmSync(catalogDir, { recursive: true, force: true }); throw e; }
      cfg.push('-c', `model_catalog_json=${tomlStr(file)}`);
    }
    // 按轮覆盖：图 -i、模型 -m、强度 -c model_reasoning_effort（TOML 引号）
    // 多图（协议 15）：每张一个 -i（codex exec 的 -i 可重复）；image 是单图旧名
    const media = (Array.isArray(images) && images.length ? images : image ? [image] : []).flatMap((p) => ['-i', p]);
    const overrides = [];
    if (model) overrides.push('-m', model);
    if (effort) overrides.push('-c', `model_reasoning_effort=${tomlStr(effort)}`);
    // prompt 统一用 '-' 从 stdin 读，避免前导 - 被当成参数或大消息触发 E2BIG。
    const prompt = '-';
    // resume 子命令：codex exec resume <thread_id> -（同参数位换头）
    const args = session
      ? ['exec', 'resume', session, ...cfg, ...media, ...overrides, '--json', '--skip-git-repo-check', prompt]
      : ['exec', ...cfg, ...media, ...overrides, '--json', '--skip-git-repo-check', prompt];
    const tc = toolchainEnv() || {};
    const child = spawn(base, args, {
      env: {
        ...tc,
        ...capsEnv,
        ...env,
        HOME: process.env.HOME || '/root',
        LANG: 'C.UTF-8',
        NO_COLOR: '1',
        SSL_CERT_FILE: ensureCaBundle(), // 双保险：rootfs 只读/路径变体时 rustls 也找得到
        // 材料 PATH 只前置，不整体覆盖工具链/基础 PATH
        PATH: [pathPrefix, tc.PATH || '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin']
          .filter(Boolean).join(':'),
      },
      cwd,
      stdio: ['pipe', 'pipe', 'pipe'],
      detached: true, // 独立进程组：/stop 整组杀（孙进程握着管道会让 close 迟到）
    });
    child.stdin.on('error', () => {});
    child.stdin.end(msg || '\n');
    let stderr = '';
    let outSession = session || null;
    let text = '';
    let lastError = '';
    let terminalError = null;
    let phase = 'starting';
    const activeTools = new Set();
    let settled = false;
    let idleTimer, killTimer, heartbeat;
    const startedAt = Date.now();
    const secrets = Object.entries(env || {}).filter(([key, value]) =>
      /key|token|secret/i.test(key) && typeof value === 'string' && value).map(([, value]) => value);
    const redact = (value) => {
      let safe = String(value || '').replace(/\x1b\[[0-9;]*m/g, '');
      for (const secret of secrets) safe = safe.split(secret).join('***');
      return safe.replace(/Bearer\s+[^\s"']+/gi, 'Bearer ***');
    };
    const status = () => onEvent({ type: 'letoy.status', phase, elapsedMs: Date.now() - startedAt });
    const finish = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(idleTimer); clearTimeout(killTimer); clearInterval(heartbeat);
      if (catalogDir) fs.rmSync(catalogDir, { recursive: true, force: true });
      if (err) {
        const error = appError(MESSAGES[err.code] ? err.code : 'worker_failed',
          err.params ? Object.fromEntries(Object.entries(err.params).map(([k, v]) => [k, typeof v === 'string' ? redact(v) : v]))
            : { worker: 'codex', reason: redact(err.message || err) });
        const message = `${error.message}\n${stderr}`;
        if (/invalid api key|please run \/login|not logged in|\b401\b|unauthorized|token.*expired/i.test(message)) error.kind = 'auth';
        else if (/\b(?:429|5\d\d)\b|network|fetch failed|error sending request|ECONN\w*|ENET\w*|EAI_AGAIN|ENOTFOUND|ETIMEDOUT|timed? ?out|socket hang up|connection (?:error|refused|reset|closed)/i.test(message)) error.kind = 'transient';
        else if (/no (?:conversation|thread|session) found|(?:conversation|thread|session)\b[^\n]{0,100}\b(?:not found|does not exist)/i.test(message)) error.kind = 'resume_gone';
        else if (/\b400\b/.test(message)
          && /thinking.*signature|signature.*thinking|invalid[ _-]messages?/i.test(message)) error.kind = 'rejected';
        reject(error);
      } else resolve({ session: outSession, text });
    };
    const signal = (sig) => {
      if (!child.pid) return;
      try { process.kill(-child.pid, sig); } catch { try { child.kill(sig); } catch {} }
    };
    const terminate = (err) => {
      if (settled || killTimer) return;
      terminalError = err;
      clearTimeout(idleTimer);
      signal('SIGTERM');
      killTimer = setTimeout(() => { signal('SIGKILL'); finish(err); }, killGraceMs);
    };
    // 业务事件及 stderr 网络/心跳活动均延长等待。
    const activity = () => {
      if (settled || killTimer) return;
      clearTimeout(idleTimer);
      // 工具执行可能是编译等长任务，至少等待 15 分钟。
      const timeout = activeTools.size ? Math.max(idleTimeoutMs, 900000) : idleTimeoutMs;
      idleTimer = setTimeout(() => terminate(appError('codex_idle', { seconds: Math.round(timeout / 1000),
        reason: lastError || stderr.trim().slice(-500) || '' })), timeout);
    };
    const onLine = (line) => {
      if (settled) return;
      line = line.trim();
      if (!line || line[0] !== '{') return;
      let evt;
      try { evt = JSON.parse(line); } catch { return; }
      if (evt.type === 'thread.started' && evt.thread_id) { outSession = evt.thread_id; phase = 'waiting'; }
      if (['item.started', 'item.updated', 'item.completed'].includes(evt.type)) {
        phase = 'working';
        if (['command_execution', 'mcp_tool_call'].includes(evt.item?.type)) {
          if (evt.type === 'item.completed') activeTools.delete(evt.item.id);
          else activeTools.add(evt.item.id);
        }
        activity();
        if (evt.item?.type === 'agent_message' && typeof evt.item.text === 'string') text = evt.item.text || text;
      }
      if (evt.type === 'error') {
        lastError = redact(evt.message || 'codex error');
        evt = { ...evt, message: lastError };
        phase = 'retrying'; // error 可是重连提示；只有 turn.failed 才是业务终态
      }
      if (evt.type === 'turn.failed') {
        const message = redact(evt.error?.message || evt.message || lastError || 'codex request failed');
        evt = { ...evt, error: { ...evt.error, message } };
        onEvent(evt);
        terminate(appError('worker_failed', { worker: 'codex', reason: message }));
        return;
      }
      if (evt.type === 'turn.completed') lastError = '';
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
      if (/retry|reconnect|error|failed|timed? ?out|unsupported|401|403|404/i.test(d)) {
        phase = 'retrying';
        status();
      }
    });
    child.on('error', (e) => finish(appError('spawn_failed', { reason: e.message })));
    child.on('close', (code) => {
      if (settled) return;
      if (buf.trim()) onLine(buf); // CLI 最后一行可能没有换行
      if (terminalError) return finish(terminalError);
      if (code === 0 && !lastError && text.trim()) finish();
      else finish(lastError ? appError('worker_failed', { worker: 'codex', reason: lastError })
        : code === 0 ? appError('codex_empty') : appError('worker_exit', { worker: 'codex', exit: code, reason: stderr.trim().slice(-500) }));
    });
    activity();
    heartbeat = setInterval(status, 15000);
    status();
    if (onSpawn) onSpawn(child);
  });
}

module.exports = { runCodex, DEFAULT_BIN, ensureCaBundle, codexLoginModels, codexLoginModelsInfo, refreshCodexLoginModels };
