'use strict';
const { errorInfo, errorResponse } = require('./errors.cjs');
const fs = require('node:fs');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { spawn } = require('node:child_process');
const { getWorker } = require('./workers.cjs');
const { DEFAULT_BIN: CLAUDE_BIN } = require('./claude.cjs');
const { DEFAULT_BIN: CODEX_BIN, ensureCaBundle } = require('./codex.cjs');

const terminal = (job) => ['succeeded', 'failed', 'cancelled', 'expired'].includes(job.state);
const quote = (s) => "'" + String(s).replace(/'/g, "'\\''") + "'";
const homeOf = () => process.env.HOME || '/root';
const stateOf = () => process.env.LETOY_STATE_DIR || path.join(process.env.LETOY_HOME || path.join(homeOf(), '.local/state/letoy'), 'state');
const binOf = (worker) => process.env[`LETOY_${worker.toUpperCase()}_BIN`] || (worker === 'claude' ? CLAUDE_BIN : CODEX_BIN);
// App 内代登录只做 OAuth/设备码两家；dsh 是填 API Key（终端跑 login.sh），不走登录作业
const MANAGED_LOGIN = ['claude', 'codex'];
const redact = (s) => s.replace(/sk-ant-[A-Za-z0-9_-]+|Bearer\s+\S+|eyJ[\w-]+\.[\w-]+\.[\w-]+/gi, '***');
const failure = (status, error, extra = {}) => ({ status, body: errorResponse({ error, ...extra }) });

function candidates(text, worker, method) {
  // claude 的授权域有三代：claude.ai（旧）、console.anthropic.com（中间代，粘授权码）、
  // claude.com/cai（现行 CLI，redirect 到 platform.claude.com）——真机 0.19.0 冒烟实测
  const re = worker === 'claude'
    ? /https:\/\/(?:claude\.ai|console\.anthropic\.com|claude\.com\/cai)\/oauth\/authorize\?[^\s"'<>]+/g
    : method === 'device' ? /https:\/\/auth\.openai\.com\/codex\/device[^\s"'<>]*/g
      : /https:\/\/auth\.openai\.com\/oauth\/authorize\?[^\s"'<>]+/g;
  text = text.replace(/https:\/\/(?=(?:claude\.ai|console\.anthropic\.com|claude\.com\/cai)\/oauth\/authorize|auth\.openai\.com\/(?:oauth\/authorize|codex\/device))/g, '<https://');
  return (text.match(re) || []).map((s) => s.match(/^[A-Za-z0-9\-._~:/?#[\]@!$&()*+,;=%]+/)?.[0]).filter((s) => {
    try {
      const u = new URL(s);
      if (method === 'device') return u.pathname === '/codex/device';
      const redirect = new URL(u.searchParams.get('redirect_uri'));
      return !!u.searchParams.get('state') && ['http:', 'https:'].includes(redirect.protocol)
        && !/%(?![a-f\d]{2})/i.test(s);
    } catch { return false; }
  });
}
function extractUrl(text, links, worker, method) {
  const longest = (list) => list.sort((a, b) => b.length - a.length)[0] || null;
  const osc = longest(links.flatMap((s) => candidates(s, worker, method)));
  if (osc) return osc;
  // 保留 URL 折行，正文行用非法 URL 字符分隔，避免把后面的提示拼进参数。
  const compact = text.split('\n').map((line) => {
    const s = line.trim();
    return /https:\/\//.test(s) || /^[A-Za-z0-9\-._~:/?#[\]@!$&()*+,;=%]+$/.test(s) ? s.replace(/\s/g, '') : '<' + s + '>';
  }).join('').replace(/https:\/\//g, ' https://');
  // ↑ 真机 CLI 会把整条 URL 打两遍且行间无空行，折行拼接后两条会粘成一条——
  //   在每个 https:// 前插空格切开，正则的 [^\s] 截断自然丢弃粘连尾巴
  return longest(candidates(compact, worker, method)) || longest(candidates(text, worker, method));
}

function createLogin({ auth, notify, select, stateDir = stateOf(), urlTimeoutMs = 30000,
  lifetimeMs, retentionMs = 300000, killGraceMs = 2000, spawnLogin = spawn }) {
  const jobs = new Map(), runs = new Map(), waiters = new Map();
  const pgidFile = path.join(stateDir, 'login-pgids.json');
  fs.mkdirSync(stateDir, { recursive: true });
  let pgids = [];
  try {
    const saved = JSON.parse(fs.readFileSync(pgidFile, 'utf8'));
    if (Array.isArray(saved)) for (const item of saved) {
      const pgid = typeof item === 'number' ? item : item.pgid;
      if (Number.isSafeInteger(pgid) && pgid > 1 && pgid !== process.pid) {
        try { process.kill(-pgid, 'SIGKILL'); } catch {}
      }
    }
  } catch (e) { if (e.code !== 'ENOENT' && !(e instanceof SyntaxError)) throw e; }
  const save = () => {
    const tmp = pgidFile + '.' + randomUUID() + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(pgids), { mode: 0o600 });
    fs.renameSync(tmp, pgidFile);
  };
  save();
  const snapshot = (job) => JSON.parse(JSON.stringify(job));
  const publish = (job) => {
    job.updatedAt = Math.max(Date.now(), job.updatedAt + 1);
    notify({ type: 'login.update', job: snapshot(job) });
    for (const wake of waiters.get(job.id) || []) wake();
  };
  const changedAuth = async (worker, force = false) => {
    const value = force ? await auth.force(worker, null, { refresh: true }) : auth.get(worker, null);
    notify({ type: 'auth.changed', worker, auth: value });
    return value;
  };
  const track = (job, pgid) => {
    if (!pgids.some((p) => p.pgid === pgid)) { pgids.push({ id: job.id, pgid }); save(); }
  };
  const untrack = (job) => { pgids = pgids.filter((p) => p.id !== job.id); save(); };
  const signal = (job, sig) => {
    for (const { pgid } of pgids.filter((p) => p.id === job.id)) {
      try { process.kill(-pgid, sig); } catch {}
    }
  };
  const terminate = (job) => {
    const run = runs.get(job.id);
    if (run?.killing) return;
    signal(job, 'SIGTERM');
    const done = new Promise((resolve) => {
      const timer = setTimeout(() => { signal(job, 'SIGKILL'); untrack(job); resolve(); }, killGraceMs);
      timer.unref();
    });
    if (run) { run.killing = true; run.killDone = done; }
  };
  const finish = (job, state, code = null) => {
    if (terminal(job)) return;
    job.state = state;
    job.error = code ? errorInfo(code) : null;
    const run = runs.get(job.id);
    if (run) { clearTimeout(run.urlTimer); clearTimeout(run.expiryTimer); }
    publish(job);
    if (state === 'failed' || state === 'expired') changedAuth(job.worker);
    const timer = setTimeout(() => { jobs.delete(job.id); runs.delete(job.id); }, retentionMs);
    timer.unref();
  };
  const latest = ({ id, worker }) => {
    if (id) return jobs.get(id) || null;
    const list = [...jobs.values()].filter((j) => j.worker === worker).reverse();
    return list.find((j) => !terminal(j)) || list[0] || null;
  };
  const spawnJob = (job, args, onClose, logout = false) => new Promise((resolve, reject) => {
    let child;
    try {
      const env = { PATH: '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
        HOME: homeOf(), LANG: 'C.UTF-8', TERM: 'xterm-256color', COLUMNS: '4000', NO_COLOR: '1', BROWSER: '/bin/false',
        ...(job.worker === 'codex' ? { SSL_CERT_FILE: ensureCaBundle() } : {}) };
      // script 的从机另建 session；同时记录从机组长，整组清理才能覆盖 CLI 子孙。
      const command = `printf '\\036LETOY_PGID:%s\\037' "$$"; stty cols 4000 rows 50 -echo; exec ${[binOf(job.worker), ...args].map(quote).join(' ')}`;
      child = spawnLogin('script', ['-qfec', command, '/dev/null'], { env, cwd: homeOf(), detached: true });
    } catch (e) { reject(e); return; }
    const run = { child, raw: '', text: '', partial: '', links: [], secrets: [], submitted: false, killing: false };
    runs.set(job.id, run);
    child.stdin.on('error', () => {});
    const safe = (s) => {
      for (const secret of run.secrets) s = s.split(secret).join('***');
      return redact(s);
    };
    const addLine = (s) => {
      if (!s) return;
      if (!terminal(job) && job.worker === 'claude' && job.method === 'token') {
        const token = s.match(/sk-ant-oat01-[A-Za-z0-9_-]+/)?.[0];
        if (token) {
          const file = path.join(stateDir, 'claude-oauth-token');
          fs.writeFileSync(file, token, { mode: 0o600 }); fs.chmodSync(file, 0o600);
        }
      }
      job.tail.push(safe(s)); job.tail = job.tail.slice(-20);
    };
    const parse = (chunk) => {
      run.raw += chunk;
      let clean = '', i = 0;
      while (i < run.raw.length) {
        if (run.raw[i] === '\x1e') {
          const end = run.raw.indexOf('\x1f', i);
          if (end < 0) break;
          const match = run.raw.slice(i, end).match(/^\x1eLETOY_PGID:(\d+)$/);
          if (match) { track(job, Number(match[1])); if (terminal(job)) signal(job, 'SIGTERM'); }
          i = end + 1;
        } else if (run.raw[i] === '\x1b') {
          const rest = run.raw.slice(i);
          let match;
          if (rest.startsWith('\x1b]')) {
            match = rest.match(/^\x1b\]([\s\S]*?)(?:\x07|\x1b\\)/);
            if (!match) break;
            const link = match[1].match(/^8;[^;]*;(https:\/\/.+)$/);
            if (link) { run.links.push(link[1]); run.links = run.links.slice(-16); clean += link[1]; }
          } else if (rest.startsWith('\x1b[')) {
            match = rest.match(/^\x1b\[[0-?]*[ -/]*[@-~]/);
            if (!match) break;
          } else {
            match = rest.match(/^\x1b(?:[()][^\x1b]|[@-_])/);
            if (!match && rest.length < 3) break;
          }
          i += match ? match[0].length : 1;
        } else { if (run.raw[i] !== '\r') clean += run.raw[i]; i++; }
      }
      run.raw = run.raw.slice(i).slice(-16384);
      run.text = Buffer.from(run.text + clean).subarray(-8192).toString('utf8');
      run.partial += clean;
      let end;
      while ((end = run.partial.indexOf('\n')) >= 0) {
        addLine(run.partial.slice(0, end)); run.partial = run.partial.slice(end + 1);
      }
      if (logout || terminal(job)) return;
      const before = JSON.stringify([job.url, job.userCode, job.needsCode, job.state, job.lastInputError]);
      const url = extractUrl(run.text, run.links, job.worker, job.method);
      if (url && (!job.url || url.length > job.url.length)) {
        job.url = url;
        const redirect = new URL(url).searchParams.get('redirect_uri');
        if (redirect) {
          const target = new URL(redirect);
          if (['localhost', '127.0.0.1', '[::1]'].includes(target.hostname)) job.callback = redirect;
          if (target.hostname === 'console.anthropic.com') job.needsCode = true;
        }
      }
      if (job.method === 'device' && job.url) {
        const lines = run.text.split('\n');
        const at = lines.findIndex((s) => s.includes('https://auth.openai.com/codex/device'));
        if (at >= 0) {
          const afterUrl = [lines[at].slice(lines[at].indexOf('https://auth.openai.com/codex/device')), ...lines.slice(at + 1, at + 4)].join('\n');
          job.userCode = afterUrl.match(/\b[A-Z0-9]{4}-[A-Z0-9]{4,5}\b/)?.[0] || job.userCode;
        }
      }
      if (job.worker === 'claude' && /paste[^\n]*code/i.test(run.text)) {
        job.needsCode = true;
        if (run.submitted) job.lastInputError = 'code_rejected';
      }
      if (!terminal(job) && job.state !== 'verifying') {
        if (job.needsCode) job.state = 'awaiting_code';
        else if (job.url) job.state = 'awaiting_browser';
      }
      if (job.url && (job.method !== 'device' || job.userCode)) clearTimeout(run.urlTimer);
      if (before !== JSON.stringify([job.url, job.userCode, job.needsCode, job.state, job.lastInputError])) publish(job);
    };
    for (const stream of [child.stdout, child.stderr]) {
      stream.setEncoding('utf8');
      stream.on('data', (d) => { try { parse(d); } catch { terminate(job); finish(job, 'failed', 'cli_exited'); } });
    }
    child.once('spawn', () => {
      track(job, child.pid);
      // 秒取消场景：spawn 完成前已被 cancel/terminate，立刻杀掉防止后台泄漏 PTY
      if (!logout && terminal(job)) terminate(job);
      resolve();
    });
    child.once('error', (e) => { clearTimeout(run.urlTimer); clearTimeout(run.expiryTimer); reject(e); });
    child.once('close', (code) => {
      clearTimeout(run.urlTimer);
      try { addLine(run.partial); } catch { terminate(job); finish(job, 'failed', 'cli_exited'); return; }
      if (!run.killing) untrack(job);
      if (logout || !terminal(job)) onClose(code, run.text);
    });
    if (!logout) run.urlTimer = setTimeout(() => { terminate(job); finish(job, 'failed', 'url_not_found'); }, urlTimeoutMs);
    run.expiryTimer = setTimeout(() => { terminate(job); if (!logout) finish(job, 'expired', 'timeout'); }, Math.max(1, job.expiresAt - Date.now()));
  });
  const launch = (job) => {
    const args = job.worker === 'claude' ? (job.method === 'token' ? ['setup-token'] : ['auth', 'login'])
        : ['login', ...(job.method === 'device' ? ['--device-auth'] : [])];
    return spawnJob(job, args, async (code, text) => {
      if (job.worker === 'claude' && job.method === 'oauth' && (code === 2 || /unknown (?:command|subcommand)/i.test(text))) {
        job.method = 'token'; job.state = 'starting'; job.url = null; job.needsCode = false; job.callback = null; job.userCode = null;
        publish(job);
        const previous = runs.get(job.id);
        clearTimeout(previous.expiryTimer);
        try { await launch(job); runs.get(job.id).useAfterLogin = previous.useAfterLogin; }
        catch { finish(job, 'failed', 'unsupported'); }
        return;
      }
      if (code !== 0) {
        const error = /unknown (?:command|subcommand)|unrecognized (?:subcommand|option)|unexpected argument/i.test(text) || code === 2 ? 'unsupported'
          : /address already in use|port.*1455/i.test(text) ? 'port_in_use'
            : job.method === 'device' && /device.*(?:disabled|not enabled|enable|not allowed)/i.test(text) ? 'device_auth_disabled'
              : /\b(?:429|5\d\d)\b|network|fetch failed|error sending request|ECONN\w*|ENET\w*|EAI_AGAIN|ENOTFOUND|ETIMEDOUT|timed? ?out|socket hang up|connection (?:error|refused|reset|closed)/i.test(text) ? 'network' : 'cli_exited';
        finish(job, 'failed', error);
        return;
      }
      job.state = 'verifying'; publish(job);
      try {
        const result = await changedAuth(job.worker, true);
        if (terminal(job)) return;
        if (result.state !== 'ready') return finish(job, 'failed', 'verify_failed');
        job.account = result.account;
        if (runs.get(job.id).useAfterLogin !== false) await select(job.worker);
        if (terminal(job)) return;
        finish(job, 'succeeded');
      } catch { finish(job, 'failed', 'verify_failed'); }
    });
  };
  return {
    async start(body) {
      const worker = body.worker;
      if (!getWorker(worker)) return failure(400, 'bad_worker');
      if (!MANAGED_LOGIN.includes(worker)) return failure(400, 'login_unsupported');
      const method = body.method || (worker === 'claude' ? 'oauth' : 'browser');
      if (!(worker === 'claude' ? ['oauth', 'token'] : ['browser', 'device']).includes(method)) return failure(400, 'login_unsupported');
      const active = latest({ worker });
      if (active && !terminal(active)) return active.method === method
        ? { status: 200, body: { job: snapshot(active), reused: true } } : failure(409, 'login_busy', { job: snapshot(active) });
      const value = auth.get(worker, null);
      if (value.state === 'cli_missing') return failure(503, 'worker_missing');
      if (value.state === 'ready' && body.force !== true) return failure(409, 'already_logged_in', { auth: value });
      const now = Date.now();
      const job = { id: randomUUID(), worker, method, state: 'starting', url: null, userCode: null, needsCode: false,
        callback: null, startedAt: now, updatedAt: now, expiresAt: now + (lifetimeMs || (method === 'device' ? 900000 : 600000)),
        account: null, error: null, tail: [] };
      jobs.set(job.id, job); publish(job);
      try {
        if (active) await runs.get(active.id)?.killDone;
        if (terminal(job)) return { status: 200, body: { job: snapshot(job), reused: false } };
        await launch(job);
        runs.get(job.id).useAfterLogin = body.useAfterLogin !== false;
        return { status: 200, body: { job: snapshot(job), reused: false } };
      } catch (e) { finish(job, 'failed', 'cli_exited'); return failure(500, 'spawn_failed', { message: e.message }); }
    },
    async status(query, wait = 0) {
      if (!query.id && !getWorker(query.worker)) return failure(400, 'bad_worker');
      const job = latest(query);
      if (!job) return failure(404, 'login_not_found');
      if (wait > 0 && !terminal(job)) await new Promise((resolve) => {
        const set = waiters.get(job.id) || new Set();
        waiters.set(job.id, set);
        const wake = () => { clearTimeout(timer); set.delete(wake); if (!set.size) waiters.delete(job.id); resolve(); };
        const timer = setTimeout(wake, Math.min(25000, wait));
        set.add(wake);
      });
      return { status: 200, body: { job: snapshot(job) } };
    },
    input(body) {
      const code = typeof body.code === 'string' ? body.code.trim() : '';
      if (!code || code.length > 2048 || /[\x00-\x1f\x7f-\x9f]/.test(code)) return failure(400, 'bad_code');
      const job = latest({ id: body.id });
      if (!job) return failure(404, 'login_not_found');
      if (job.state !== 'awaiting_code') return failure(409, 'not_awaiting_code');
      const run = runs.get(job.id);
      run.secrets.push(code); run.submitted = true;
      job.tail = job.tail.map((s) => s.split(code).join('***'));
      // 清掉旧提示，下一次 paste 提示才能代表本次 code 被拒。
      run.text = ''; run.partial = '';
      job.state = 'awaiting_browser'; job.needsCode = false; delete job.lastInputError;
      run.child.stdin.write(code + '\n');
      publish(job);
      return { status: 200, body: { job: snapshot(job) } };
    },
    cancel(query) {
      const job = latest(query);
      const cancelled = !!job && !terminal(job);
      if (cancelled) { terminate(job); finish(job, 'cancelled'); }
      return { status: 200, body: { ok: true, cancelled, job: job ? snapshot(job) : null } };
    },
    async logout(body) {
      if (!getWorker(body.worker)) return failure(400, 'bad_worker');
      if (!MANAGED_LOGIN.includes(body.worker)) return failure(400, 'login_unsupported');
      const active = latest({ worker: body.worker });
      this.cancel({ worker: body.worker });
      if (active) await runs.get(active.id)?.killDone;
      const worker = body.worker;
      const job = { id: randomUUID(), worker, method: 'logout', state: 'starting', tail: [], expiresAt: Date.now() + 8000, updatedAt: Date.now() };
      let exitCode, output = '';
      try {
        let onClosed;
        const closeDone = new Promise((r) => { onClosed = r; });
        await spawnJob(job, worker === 'claude' ? ['auth', 'logout'] : ['logout'], (code, text) => {
          exitCode = code; output = text; onClosed();
        }, true);
        await closeDone;
      } catch (e) { return failure(500, 'spawn_failed', { message: e.message }); }
      clearTimeout(runs.get(job.id)?.expiryTimer);
      runs.delete(job.id);
      if (worker === 'claude') {
        if (exitCode === 2 || /unknown (?:command|subcommand)|unrecognized subcommand/i.test(output)) {
          fs.rmSync(path.join(homeOf(), '.claude/.credentials.json'), { force: true });
        } else if (exitCode !== 0) return failure(500, 'cli_exited');
        fs.rmSync(path.join(stateDir, 'claude-oauth-token'), { force: true });
      } else if (exitCode !== 0) return failure(500, 'cli_exited');
      const value = await changedAuth(worker, true);
      return { status: 200, body: { auth: value } };
    },
    active: () => [...jobs.values()].filter((j) => !terminal(j)).map(({ id, worker, state }) => ({ id, worker, state })),
  };
}
module.exports = { createLogin };
