'use strict';
// Provider 余量（协议 14，docs/provider-quota.md）：用各 Worker 的 CLI 登录凭据或 Provider 的 Key
// 直接问厂商还剩多少，归一成 App 只认的三种显示 + 查不到：
//   windows：额度窗口（订阅 / Coding Plan）——[{id:'5h'|'7d'|'30d'|'7d-opus'…, label, usedPct, resetsAt}]
//   balance：金额余额——{total, currency, toppedUp?, granted?, available}
//   packs：不重置的资源包——[{name, remaining, total?, unit:'tokens'|'requests', expiresAt?}]
//   none：查不到（接口不存在 / 需云账号 AK/SK）——reason + local（本机统计的 token 消耗）
// 厂商适配见 ./quota-adapters.cjs（按 baseUrl 域名分发）；这里管缓存、并发去重、失败保旧值、
// 本机统计和 quota.changed 事件。
const crypto = require('node:crypto');
const { WORKERS } = require('./workers.cjs');
const { adapterForProvider, loginAdapter, windowId, toMs, clampPct } = require('./quota-adapters.cjs');

/** 缓存多久算新鲜（App 打开页面不带 refresh 时，过了这个才在后台补查） */
const FRESH_MS = 10 * 60 * 1000;
/** refresh=1 / 轮末刷新的最小间隔：连点刷新、连发几轮不打爆厂商接口 */
const MIN_GAP_MS = 60 * 1000;
/** 失败后退避：别每分钟去撞一个坏了的认证 */
const FAIL_BACKOFF_MS = 3 * 60 * 1000;

const homeOf = () => process.env.HOME || '/root';

/** 一轮里 CLI 事件带的 token 用量（本机统计用）：claude result、codex turn.completed、dsh step_end、agy agent_response */
function tokensOf(e) {
  if (!e || typeof e !== 'object') return null;
  const n = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);
  if (e.event === 'step_update' && e.step_update && e.step_update.state === 'DONE'
    && e.step_update.step_type === 'agent_response' && e.step_update.usage && typeof e.step_update.usage === 'object') {
    const au = e.step_update.usage;
    return { in: n(au.input_tokens) + n(au.cache_read_tokens), out: n(au.output_tokens) };
  }
  if (!e.usage || typeof e.usage !== 'object') return null;
  const u = e.usage;
  if (e.type === 'result') {
    return { in: n(u.input_tokens) + n(u.cache_read_input_tokens) + n(u.cache_creation_input_tokens), out: n(u.output_tokens) };
  }
  if (e.type === 'turn.completed') return { in: n(u.input_tokens), out: n(u.output_tokens) };
  if (e.type === 'status' && e.phase === 'step_end') return { in: n(u.inputTokens), out: n(u.outputTokens) };
  return null;
}

function createQuota({ store, notify = () => {}, fetchImpl = (...a) => fetch(...a), now = Date.now,
  home = homeOf, stateDir = null, workers = WORKERS } = {}) {
  // 缓存按「适配器 + 凭据指纹」：同一把 Key 配在 claude/codex 两个 Worker 下只问一次
  const cache = new Map(); // cacheId -> { data, at, pending, error, failAt }
  const lastSent = new Map(); // item key -> 上次推给客户端的 JSON（变了才推）
  // 有客户端问过 /quota 才在轮末去问厂商：没人看余量（老 App、纯 CLI 用户、测试）就不发任何外网请求
  let armed = false;

  const fp = (s) => crypto.createHash('sha256').update(String(s)).digest('hex').slice(0, 16);

  /** 当前所有额度来源：每个 Worker 的 CLI 登录一行（有凭据或正在用时）+ 每个 Provider 一行 */
  function sources() {
    const out = [];
    const providers = store.listProviders();
    for (const w of workers) {
      const activeP = providers.find((p) => p.worker === w.id && p.active);
      const login = loginAdapter(w.id, { home: home(), stateDir });
      if (login || !activeP) {
        out.push({
          key: `login:${w.id}`, worker: w.id, providerId: null, source: 'login', active: !activeP,
          name: login?.name || w.label, adapter: login?.adapter || null, secret: login?.secret || null,
          base: login?.base || '', reason: login ? null : 'not_logged_in',
        });
      }
    }
    for (const p of providers) {
      const authInfo = store.providerAuth(p.id) || {};
      const adapter = adapterForProvider({ baseUrl: authInfo.baseUrl || p.baseUrl, name: p.name });
      out.push({
        key: `provider:${p.id}`, worker: p.worker, providerId: p.id, source: 'provider', active: !!p.active,
        name: p.name, adapter, secret: authInfo.apiKey || null, base: authInfo.baseUrl || p.baseUrl || '',
        reason: !authInfo.apiKey ? 'no_api_key' : null,
      });
    }
    return out;
  }

  const cacheIdOf = (src) => src.adapter && src.secret ? `${src.adapter.id}:${fp(src.secret + '|' + src.base)}` : null;

  /** 本机统计：近 7 天 / 今天这个来源消耗的 token 和轮数（查不到官方数字时给个参考） */
  function localOf(src) {
    if (!store.tokenStats) return null;
    const t = now();
    const day = new Date(t); day.setHours(0, 0, 0, 0);
    const q = src.providerId ? { providerId: src.providerId } : { worker: src.worker, login: true };
    try {
      return { today: store.tokenStats({ ...q, since: day.getTime() }), week: store.tokenStats({ ...q, since: t - 7 * 86400e3 }) };
    } catch { return null; }
  }

  const REASONS = {
    not_logged_in: '还没登录，登录后才能查余量。',
    no_api_key: '这个 Provider 还没填 Key。',
    unknown_host: '这个端点不在 letoy 认识的厂商里，查不到余额。可以去它的官网看。',
  };

  /** 拼给客户端的 quota 对象 */
  function view(src) {
    const id = cacheIdOf(src);
    const entry = id ? cache.get(id) : null;
    let q;
    if (!src.adapter || !src.secret) {
      const reason = src.reason ? REASONS[src.reason] : src.adapter?.none || REASONS.unknown_host;
      q = { kind: 'none', reason, consoleUrl: src.adapter?.consoleUrl || null };
    } else if (src.adapter.none) {
      // 已知厂商但没有可用接口（需要云账号 AK/SK 等）：不去问，直接说明
      q = { kind: 'none', reason: src.adapter.none, consoleUrl: src.adapter.consoleUrl || null };
    } else if (entry?.data) {
      q = { ...entry.data, fetchedAt: entry.data.fetchedAt || entry.at, consoleUrl: src.adapter.consoleUrl || null };
      if (entry.error) { q.stale = true; q.reason = entry.error; }
    } else if (entry?.error) {
      q = { kind: 'error', reason: entry.error, fetchedAt: entry.failAt, consoleUrl: src.adapter.consoleUrl || null };
    } else {
      q = { kind: 'pending' };
    }
    if (q.kind === 'none' || q.kind === 'error') { const local = localOf(src); if (local) q.local = local; }
    return q;
  }

  const itemOf = (src) => ({
    key: src.key, worker: src.worker, providerId: src.providerId, name: src.name, source: src.source,
    active: src.active, quota: view(src),
  });

  /** 问一次厂商（并发去重）；失败保留上次成功值、记原因 */
  function fetchSrc(src, { force = false } = {}) {
    const id = cacheIdOf(src);
    if (!id || src.adapter.none) return Promise.resolve(false);
    const entry = cache.get(id) || {};
    if (entry.pending) return entry.pending;
    const t = now();
    const gap = Math.max(MIN_GAP_MS, src.adapter.minGapMs || 0);
    // 手动刷新（force）在失败态缩短为 5s 短退避，避免网络抖动或刚修好认证后被长退避静默拦截
    const failGap = force ? 5000 : Math.max(gap, FAIL_BACKOFF_MS);
    if (entry.failAt && t - entry.failAt < failGap) return Promise.resolve(false);
    if (entry.at && t - entry.at < (force ? gap : Math.max(gap, FRESH_MS))) return Promise.resolve(false);
    const pending = (async () => {
      try {
        const data = await src.adapter.fetch({ secret: src.secret, base: src.base, fetch: fetchImpl, now });
        cache.set(id, { data, at: now(), pending: null, error: null, failAt: 0 });
      } catch (e) {
        const prev = cache.get(id) || {};
        cache.set(id, { ...prev, pending: null, error: String(e.message || e).slice(0, 200), failAt: now() });
      }
      return true;
    })();
    cache.set(id, { ...entry, pending });
    return pending;
  }

  /** 变了的条目推 quota.changed（partial，App 按 key 合并） */
  function publish(items) {
    const changed = items.filter((it) => {
      const s = JSON.stringify(it);
      if (lastSent.get(it.key) === s) return false;
      lastSent.set(it.key, s);
      return true;
    });
    if (changed.length) notify({ type: 'quota.changed', partial: true, items: changed });
  }

  return {
    /** GET /quota：refresh=false 直接回缓存，过期的在后台补查（查完推事件）；
     *  refresh=true 等这次查完再回（App 的刷新按钮） */
    async list({ refresh = false, key = null } = {}) {
      armed = true;
      const all = sources();
      const picked = key ? all.filter((s) => s.key === key) : all;
      const jobs = picked.map((s) => fetchSrc(s, { force: refresh }));
      if (refresh) await Promise.all(jobs);
      else {
        Promise.all(jobs).then((r) => {
          if (r.some(Boolean)) publish(sources().map(itemOf));
        }).catch(() => {});
      }
      const items = picked.map(itemOf);
      for (const it of items) lastSent.set(it.key, JSON.stringify(it));
      return items;
    },
    /** 一轮结束：刷新这个 Worker 当前在用的那家（有 1 分钟防抖），变了推事件 */
    afterTurn(worker) {
      if (!armed) return Promise.resolve();
      const src = sources().find((s) => s.worker === worker && s.active);
      if (!src) return Promise.resolve();
      return fetchSrc(src, { force: true }).then((did) => {
        if (did) publish([itemOf(src)]);
      }).catch(() => {});
    },
  };
}

module.exports = { createQuota, tokensOf, windowId, toMs, clampPct };
