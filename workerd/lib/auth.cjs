'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { execFile } = require('node:child_process');
const { DEFAULT_BIN: CLAUDE_BIN } = require('./claude.cjs');
const { DEFAULT_BIN: CODEX_BIN, ensureCaBundle } = require('./codex.cjs');
const { dshBin } = require('./dsh.cjs');
const { agyBin, agyCredFile } = require('./agy.cjs');

const binOf = (worker) => worker === 'dsh' ? dshBin()
  : worker === 'agy' ? agyBin()
    : process.env[`LETOY_${worker.toUpperCase()}_BIN`] || (worker === 'claude' ? CLAUDE_BIN : CODEX_BIN);
/** dsh headless 的凭据回落位：$DSH_HOME/.env（login.sh 写入），DSH_HOME 缺省 ~/.dsh */
const dshEnvFile = (home = homeOf()) => path.join(process.env.DSH_HOME || path.join(home, '.dsh'), '.env');
const homeOf = () => process.env.HOME || '/root';
const stateOf = () => process.env.LETOY_STATE_DIR || path.join(process.env.LETOY_HOME || path.join(homeOf(), '.local/state/letoy'), 'state');
function readJson(file) {
  try {
    const text = fs.readFileSync(file, 'utf8').trim();
    return text ? JSON.parse(text) : null;
  } catch (e) {
    if (e.code === 'ENOENT') return null;
    throw e;
  }
}
// 日常查询只读文件；坏 JSON/权限异常宁可放行，不阻断已有用户。
function probe(worker, { home = homeOf(), stateDir = stateOf(), provider = null } = {}) {
  let state = 'not_logged_in', account = null;
  try {
    if (worker === 'claude') {
      const oauth = readJson(path.join(home, '.claude/.credentials.json'))?.claudeAiOauth;
      if (typeof oauth?.accessToken === 'string' && oauth.accessToken.trim()) {
        const refreshable = typeof oauth.refreshToken === 'string' && oauth.refreshToken.trim();
        state = typeof oauth.expiresAt === 'number' && oauth.expiresAt <= Date.now() && !refreshable ? 'expired' : 'ready';
      }
      try { if (fs.readFileSync(path.join(stateDir, 'claude-oauth-token'), 'utf8').trim()) state = 'ready'; }
      catch (e) { if (e.code !== 'ENOENT') throw e; }
      try {
        const info = readJson(path.join(home, '.claude.json'))?.oauthAccount;
        if (info?.emailAddress) account = { email: info.emailAddress, plan: null };
      } catch {}
    } else if (worker === 'dsh') {
      let text = '';
      try { text = fs.readFileSync(dshEnvFile(home), 'utf8'); } catch (e) { if (e.code !== 'ENOENT') throw e; }
      if (/^\s*(?:export\s+)?DEEPSEEK_API_KEY\s*=\s*['"]?[^\s'"#]+/m.test(text)) state = 'ready';
    } else if (worker === 'agy') {
      let text = '';
      try { text = fs.readFileSync(agyCredFile(home), 'utf8').trim(); } catch (e) { if (e.code !== 'ENOENT') throw e; }
      if (text) state = 'ready';
    } else {
      const auth = readJson(path.join(home, '.codex/auth.json'));
      if ([auth?.tokens?.access_token, auth?.OPENAI_API_KEY].some((v) => typeof v === 'string' && v.trim())) state = 'ready';
      try {
        const payload = JSON.parse(Buffer.from(auth.tokens.id_token.split('.')[1], 'base64url').toString());
        account = { email: payload.email || null,
          plan: payload['https://api.openai.com/auth.chatgpt_plan_type'] || payload['https://api.openai.com/auth']?.chatgpt_plan_type || null };
      } catch {}
    }
  } catch { state = 'unknown'; }
  const login = { state, account };
  const mode = provider ? 'provider' : 'login';
  if (provider) state = provider.apiKey ? 'ready' : 'no_api_key';
  try {
    fs.accessSync(binOf(worker), fs.constants.X_OK);
    if (!fs.statSync(binOf(worker)).isFile()) state = 'cli_missing';
  }
  catch { state = 'cli_missing'; }
  return { mode, ready: state === 'ready' || state === 'unknown', state, account,
    method: provider ? 'provider' : 'file', checkedAt: Date.now(), login };
}
// CLI 不支持 status 或自检超时，调用方继续采用文件判定。
function probeCli(worker) {
  return new Promise((resolve) => {
    if (worker === 'dsh' || worker === 'agy') return resolve(null); // 无登录状态子命令，按凭据文件判定
    const env = { ...process.env, HOME: homeOf(),
      ...(worker === 'codex' ? { SSL_CERT_FILE: ensureCaBundle() } : {}) };
    if (worker === 'claude') {
      try {
        const token = fs.readFileSync(path.join(stateOf(), 'claude-oauth-token'), 'utf8').trim();
        if (token) env.CLAUDE_CODE_OAUTH_TOKEN = token;
      } catch {}
    }
    const child = execFile(binOf(worker), worker === 'claude' ? ['auth', 'status'] : ['login', 'status'],
      { detached: true, maxBuffer: 64 * 1024, env }, (err, stdout, stderr) => {
        clearTimeout(timer);
        if (err && (err.killed || typeof err.code !== 'number'
          || /unknown (?:command|subcommand)|unrecognized subcommand/i.test(stdout + stderr))) return resolve(null);
        let account = null;
        try {
          const info = JSON.parse(stdout);
          if (info.email) account = { email: info.email, plan: info.subscriptionType || null };
        } catch {}
        resolve({ state: err ? 'not_logged_in' : 'ready', account });
      });
    const timer = setTimeout(() => {
      try { process.kill(-child.pid, 'SIGKILL'); } catch { try { child.kill('SIGKILL'); } catch {} }
      resolve(null);
    }, 8000);
  });
}
function createAuth(notify) {
  // 运行时反证只在内存保留，凭据变动或 CLI 确认登录成功后清除。
  const previous = new Map(), cache = new Map(), expired = new Map();
  const signature = (worker) => {
    const files = worker === 'claude'
      ? [path.join(homeOf(), '.claude/.credentials.json'), path.join(stateOf(), 'claude-oauth-token')]
      : worker === 'dsh' ? [dshEnvFile()]
        : worker === 'agy' ? [agyCredFile()]
          : [path.join(homeOf(), '.codex/auth.json')];
    return files.map((file) => { try { const s = fs.statSync(file); return `${s.mtimeMs}:${s.ctimeMs}:${s.size}`; } catch { return ''; } }).join('|');
  };
  const get = (worker, provider, cli = null) => {
    const auth = probe(worker, { provider });
    const sig = signature(worker);
    const cached = cache.get(worker);
    if (!cli && cached && cached.signature === sig && Date.now() - cached.at < 60000) cli = cached.cli;
    if (expired.has(worker) && expired.get(worker) !== sig) expired.delete(worker);
    if (cli) {
      if (cli.state === 'ready') expired.delete(worker);
      cli = { ...cli, account: cli.account || auth.login.account };
      auth.login = cli;
      if (!provider && auth.state !== 'cli_missing') {
        auth.state = cli.state; auth.ready = cli.state === 'ready'; auth.account = cli.account; auth.method = 'cli';
      }
    }
    if (expired.has(worker)) {
      auth.login = { state: 'expired', account: auth.login.account };
      if (!provider && auth.state !== 'cli_missing') { auth.state = 'expired'; auth.ready = false; }
    }
    const key = JSON.stringify([auth.state, auth.account, auth.login]);
    if (previous.has(worker) && previous.get(worker) !== key) notify({ type: 'auth.changed', worker, auth });
    previous.set(worker, key);
    return auth;
  };
  return {
    get,
    async force(worker, provider, { refresh = false } = {}) {
      const sig = signature(worker);
      let item = cache.get(worker);
      if (refresh || !item || item.signature !== sig || Date.now() - item.at >= 60000) {
        item = { at: Date.now(), signature: sig, result: probeCli(worker) };
        cache.set(worker, item);
      }
      item.cli = await item.result;
      // dsh/agy 等无 CLI status 探测的 Worker，用户显式点刷新（refresh=true）时解除运行时误锁的 expired 标记
      if (refresh && item.cli == null) expired.delete(worker);
      return get(worker, provider, item.cli);
    },
    invalidate(worker, provider) {
      expired.set(worker, signature(worker));
      cache.delete(worker);
      return get(worker, provider);
    },
  };
}
module.exports = { probe, probeCli, createAuth };
