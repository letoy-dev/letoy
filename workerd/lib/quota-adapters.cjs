'use strict';
// 各厂商余量查询适配器（协议 14，docs/provider-quota.md；字段出处见 docs/provider-quota-research.md）。
// 每个适配器：{ id, consoleUrl?, minGapMs?, none?: '查不到的原因', fetch({secret, base, fetch, now}) → quota }
// quota 只有四种形状（App 只认这些）：
//   { kind:'windows', plan?, windows:[{id, label, usedPct(0–100 已用), resetsAt(ms)|null, used?, limit?, unit?}] }
//   { kind:'balance', balance:{ total, currency, toppedUp?, granted?, available } }
//   { kind:'packs', packs:[{ name, remaining, total?, unit, expiresAt? }] }
//   { kind:'none', reason }
// fetch 抛错 = 这次没查到（上层保留上次成功值并标 stale）。
// 不刷新任何 OAuth token：refresh token 一次性，App 抢着刷会把 CLI 本体挤掉线。
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { execFile } = require('node:child_process');

const TIMEOUT_MS = 12000;

/** 窗口标签统一口径：一律使用 5h / 7d / 30d */
function windowId(seconds, fallback) {
  const s = Number(seconds);
  if (!Number.isFinite(s) || s <= 0) return fallback;
  const h = s / 3600;
  if (Math.abs(h - 5) < 0.6) return '5h';
  if (Math.abs(h - 24) < 2) return '1d';
  if (Math.abs(h - 168) < 12) return '7d';
  if (h >= 24 * 27 && h <= 24 * 32) return '30d';
  return h < 48 ? `${Math.round(h)}h` : `${Math.round(h / 24)}d`;
}

/** 秒 / 毫秒 / ISO / 数字串都认 → 毫秒；认不出 null */
function toMs(v) {
  if (v == null || v === '' || v === -1 || v === '-1') return null;
  if (typeof v === 'number') return v <= 0 ? null : v < 1e12 ? Math.round(v * 1000) : Math.round(v);
  if (/^\d+(\.\d+)?$/.test(String(v))) return toMs(Number(v));
  const t = Date.parse(v);
  return Number.isFinite(t) ? t : null;
}

const clampPct = (n) => Math.max(0, Math.min(100, Number(n)));
const num = (v) => { const n = typeof v === 'string' ? Number(v.trim()) : Number(v); return Number.isFinite(n) ? n : null; };
const round2 = (n) => Math.round(n * 100) / 100;
const win = (id, usedPct, resetsAt, extra = {}) => ({ id, label: extra.label || id, usedPct: clampPct(usedPct), resetsAt: resetsAt || null,
  ...(extra.used != null ? { used: extra.used } : {}), ...(extra.limit != null ? { limit: extra.limit } : {}), ...(extra.unit ? { unit: extra.unit } : {}) });

class QuotaHttpError extends Error {
  constructor(status, body) { super(`HTTP ${status}`); this.status = status; this.body = body; }
}

/** GET JSON：非 2xx 抛 QuotaHttpError（带 body 给各家翻译成人话），超时/网络错原样抛 */
async function getJson(fetchImpl, url, headers = {}) {
  let res;
  try {
    res = await fetchImpl(url, { headers: { Accept: 'application/json', ...headers }, signal: AbortSignal.timeout(TIMEOUT_MS) });
  } catch (e) {
    throw new Error(e && e.name === 'TimeoutError' ? '查询超时' : `连不上：${(e && e.cause && e.cause.code) || (e && e.message) || e}`);
  }
  const text = await res.text();
  let body = null;
  try { body = text ? JSON.parse(text) : null; } catch { /* 非 JSON 留 null */ }
  if (!res.ok) throw new QuotaHttpError(res.status, body || text.slice(0, 200));
  if (body == null) throw new Error('返回的不是 JSON');
  return body;
}

/** 通用 HTTP 错误 → 一句人话 */
function httpReason(e, extra = {}) {
  if (!(e instanceof QuotaHttpError)) return String(e.message || e);
  if (extra[e.status]) return extra[e.status];
  if (e.status === 401) return 'Key 无效或已过期（401）';
  if (e.status === 403) return '这把 Key 没有查询权限（403）';
  if (e.status === 404) return '这家没有这个查询接口（404）';
  if (e.status === 429) return '查得太频繁，稍后再试（429）';
  return `查询失败（HTTP ${e.status}）`;
}

const rethrow = (extra) => (e) => { throw new Error(httpReason(e, extra)); };

// ———————————————————————— 余额型 ————————————————————————

const deepseek = {
  id: 'deepseek', consoleUrl: 'https://platform.deepseek.com/usage',
  async fetch({ secret, fetch }) {
    const j = await getJson(fetch, 'https://api.deepseek.com/user/balance', { Authorization: `Bearer ${secret}` }).catch(rethrow());
    const infos = Array.isArray(j.balance_infos) ? j.balance_infos : [];
    // 人民币、美元两个钱包各一条：优先有钱的那条，都没钱取第一条
    const info = infos.find((b) => num(b.total_balance) > 0) || infos[0];
    if (!info) throw new Error('接口没有返回余额');
    return { kind: 'balance', balance: { total: round2(num(info.total_balance) || 0), currency: info.currency || 'CNY',
      toppedUp: num(info.topped_up_balance), granted: num(info.granted_balance), available: j.is_available !== false } };
  },
};

const moonshot = (intl) => ({
  id: intl ? 'moonshot-intl' : 'moonshot', consoleUrl: intl ? 'https://platform.moonshot.ai/console/info' : 'https://platform.moonshot.cn/console/info',
  async fetch({ secret, fetch }) {
    const host = intl ? 'https://api.moonshot.ai' : 'https://api.moonshot.cn';
    const j = await getJson(fetch, `${host}/v1/users/me/balance`, { Authorization: `Bearer ${secret}` })
      .catch(rethrow({ 401: intl ? 'Key 无效（国内站的 Key 要用 api.moonshot.cn）' : 'Key 无效（国际站的 Key 要用 api.moonshot.ai）' }));
    const d = j.data || {};
    const total = num(d.available_balance);
    if (total == null) throw new Error('接口没有返回余额');
    // voucher = 代金券（赠送），cash = 现金（可为负 = 欠费）
    return { kind: 'balance', balance: { total: round2(total), currency: intl ? 'USD' : 'CNY',
      toppedUp: num(d.cash_balance), granted: num(d.voucher_balance), available: total > 0 } };
  },
});

const ai302 = {
  id: '302ai', consoleUrl: 'https://dash.302.ai/apis/list',
  async fetch({ secret, base, fetch }) {
    let origin = 'https://api.302.ai';
    try { origin = new URL(base).origin; } catch {}
    const j = await getJson(fetch, `${origin}/dashboard/balance`, { Authorization: `Bearer ${secret}` })
      .catch(rethrow({ 401: '这把 Key 没开余额查询权限：302.ai 控制台 → API Keys → 编辑这把 Key，勾上「账户余额」',
        403: '这把 Key 没开余额查询权限：302.ai 控制台 → API Keys → 编辑这把 Key，勾上「账户余额」' }));
    if (j.error) throw new Error(`302.ai：${j.error.message_cn || j.error.message || j.error.err_code || '查询失败'}`);
    const total = num(j.data?.balance ?? j.balance);
    if (total == null) throw new Error('接口没有返回余额');
    // 302 的单位是 PTC，官方口径 1 PTC = 1 USD
    return { kind: 'balance', balance: { total: round2(total), currency: 'USD', available: total > 0 } };
  },
};

const openrouter = {
  id: 'openrouter', consoleUrl: 'https://openrouter.ai/settings/credits',
  async fetch({ secret, fetch }) {
    const auth = { Authorization: `Bearer ${secret}` };
    // 账户余额要 Management key；普通 Key 多半 403，那就退回这把 Key 自己的消费上限
    try {
      const c = await getJson(fetch, 'https://openrouter.ai/api/v1/credits', auth);
      const tc = num(c.data?.total_credits), tu = num(c.data?.total_usage);
      if (tc != null && tu != null) return { kind: 'balance', balance: { total: round2(tc - tu), currency: 'USD', available: tc - tu > 0 } };
    } catch (e) { if (!(e instanceof QuotaHttpError) || ![401, 403].includes(e.status)) throw new Error(httpReason(e)); }
    const k = await getJson(fetch, 'https://openrouter.ai/api/v1/key', auth).catch(rethrow());
    const d = k.data || {};
    if (d.limit != null && num(d.limit_remaining) != null) {
      return { kind: 'balance', plan: 'Key 消费上限', balance: { total: round2(num(d.limit_remaining)), currency: 'USD',
        available: num(d.limit_remaining) > 0 } };
    }
    return { kind: 'none', reason: 'OpenRouter 普通 Key 查不到账户余额（要 Management key），这把 Key 也没设消费上限。' };
  },
};

const siliconflow = (intl) => ({
  id: intl ? 'siliconflow-intl' : 'siliconflow', consoleUrl: intl ? 'https://cloud.siliconflow.com/expensebill' : 'https://cloud.siliconflow.cn/expensebill',
  async fetch({ secret, fetch }) {
    const j = await getJson(fetch, `https://api.siliconflow.${intl ? 'com' : 'cn'}/v1/user/info`, { Authorization: `Bearer ${secret}` }).catch(rethrow());
    const d = j.data || {};
    const total = num(d.totalBalance);
    if (total == null) throw new Error('接口没有返回余额');
    // 社区反映这接口近来可能恒回 0：三项全 0 时不敢说「用完了」，按查不到处理
    if (total === 0 && !num(d.balance) && !num(d.chargeBalance)) {
      return { kind: 'none', reason: '硅基流动的余额接口返回 0，可能已不再提供余额查询，请到控制台确认。' };
    }
    return { kind: 'balance', balance: { total: round2(total), currency: intl ? 'USD' : 'CNY',
      toppedUp: num(d.chargeBalance), granted: num(d.balance), available: total > 0 } };
  },
});

// ———————————————————————— 套餐窗口型 ————————————————————————

/** 智谱 GLM：先查 Coding Plan 窗口（quota/limit），这把 Key 没有套餐就改查按量余额 */
const glm = (intl) => ({
  id: intl ? 'zai' : 'glm', consoleUrl: intl ? 'https://z.ai/manage-apikey/subscription' : 'https://open.bigmodel.cn/usercenter/glm-coding/usage',
  async fetch({ secret, fetch, now }) {
    const origin = intl ? 'https://api.z.ai' : 'https://open.bigmodel.cn';
    const headers = { Authorization: secret, 'Accept-Language': 'en-US,en' }; // 官方插件口径：不带 Bearer
    const j = await getJson(fetch, `${origin}/api/monitor/usage/quota/limit`, headers).catch(rethrow());
    const limits = Array.isArray(j.data?.limits) ? j.data.limits : null;
    if (j.success === false || !limits || !limits.length) {
      // 按量账户（没买 Coding Plan）：{code:500, msg:'当前用户不存在coding plan'}
      const b = await getJson(fetch, `${origin}/api/biz/account/query-customer-account-report`, headers).catch(rethrow());
      const d = b.data || {};
      const total = num(d.availableBalance ?? d.balance);
      if (total == null) throw new Error(j.msg || '接口没有返回额度');
      return { kind: 'balance', balance: { total: round2(total), currency: intl ? 'USD' : 'CNY',
        toppedUp: num(d.rechargeAmount), granted: num(d.giveAmount), available: total > 0 } };
    }
    const t = now();
    const windows = [];
    for (const x of limits) {
      const used = x.usage != null && x.currentValue != null ? num(x.currentValue) : null;
      const limit = num(x.usage);
      const pct = num(x.percentage) ?? (used != null && limit ? used / limit * 100 : null);
      if (pct == null) continue;
      let reset = toMs(x.nextResetTime);
      if (x.type === 'TIME_LIMIT') {
        // 官方插件标「MCP usage (1 Month)」：字面 unit/number 是 1 分钟，实际按月
        windows.push(win('30d-mcp', pct, reset, { label: '30d·MCP', used, limit, unit: 'requests' }));
        continue;
      }
      const sec = { 1: 86400, 3: 3600, 5: 60, 6: 604800 }[x.unit];
      const id = x.unit === 6 ? '7d' : windowId(sec ? sec * (num(x.number) || 1) : null, '5h');
      // 国内站偶见 nextResetTime 偏 8 小时：5h 窗口的重置点超过 5h+1min 视为不可信
      if (id === '5h' && reset && reset - t > 5 * 3600e3 + 60e3) reset = null;
      windows.push(win(id, pct, reset, { used, limit, unit: x.type === 'TOKENS_LIMIT' ? 'tokens' : 'requests' }));
    }
    if (!windows.length) throw new Error('接口没有返回额度窗口');
    const level = j.data?.level ? String(j.data.level) : '';
    return { kind: 'windows', plan: level ? `Coding Plan ${level[0].toUpperCase()}${level.slice(1)}` : 'Coding Plan', windows: sortWindows(windows) };
  },
});

/** Kimi Code 会员（api.kimi.com/coding）：新旧两种返回都认 */
const kimiCode = (intl) => ({
  id: intl ? 'kimi-code-intl' : 'kimi-code', consoleUrl: 'https://www.kimi.com/code/console',
  async fetch({ secret, fetch }) {
    const j = await getJson(fetch, `https://api.kimi.${intl ? 'ai' : 'com'}/coding/v1/usages`,
      { Authorization: `Bearer ${secret}`, 'User-Agent': 'KimiCLI/1.0' }).catch(rethrow());
    const windows = [];
    const unitSec = { TIME_UNIT_SECOND: 1, TIME_UNIT_MINUTE: 60, TIME_UNIT_HOUR: 3600, TIME_UNIT_DAY: 86400 };
    for (const l of Array.isArray(j.limits) ? j.limits : []) {
      const d = l.detail || {};
      const limit = num(d.limit), used = num(d.used) ?? (limit != null && num(d.remaining) != null ? limit - num(d.remaining) : null);
      if (!limit || used == null) continue;
      const sec = (num(l.window?.duration) || 0) * (unitSec[l.window?.timeUnit] || 60);
      windows.push(win(windowId(sec, '5h'), used / limit * 100, toMs(d.resetTime), { used, limit, unit: 'requests' }));
    }
    const u = j.usages || {};
    const ratio = (o, id) => {
      if (!o || num(o.used_ratio) == null || windows.some((w) => w.id === id)) return;
      windows.push(win(id, num(o.used_ratio) * 100, toMs(o.reset_time)));
    };
    ratio(u.limit_5h, '5h');
    ratio(u.limit_7d, '7d');
    ratio(u.limit_month_total, '30d');
    // 旧格式顶层 usage = 周（或总）配额，按次数
    if (j.usage && !windows.some((w) => w.id === '7d' || w.id === '30d')) {
      const limit = num(j.usage.limit), used = num(j.usage.used);
      if (limit && used != null) windows.push(win('7d', used / limit * 100, toMs(j.usage.resetTime), { used, limit, unit: 'requests' }));
    }
    if (!windows.length) throw new Error('接口没有返回额度');
    return { kind: 'windows', plan: 'Kimi Code', windows: sortWindows(windows) };
  },
});

/** MiniMax 套餐（sk-cp- Key）：新 token_plan/remains，失败退旧 coding_plan/remains；按量 Key 查不到 */
const minimax = (intl) => ({
  id: intl ? 'minimax-intl' : 'minimax', consoleUrl: intl ? 'https://platform.minimax.io/user-center/payment/token-plan' : 'https://platform.minimaxi.com/user-center/payment/token-plan',
  async fetch({ secret, fetch }) {
    if (/^sk-api-/.test(secret)) return { kind: 'none', reason: 'MiniMax 按量 Key 没有余额查询接口，只有套餐 Key（sk-cp-）能查剩余额度。' };
    const auth = { Authorization: `Bearer ${secret}` };
    let j, legacy = false;
    try {
      j = await getJson(fetch, `https://www.minimax.${intl ? 'io' : 'cn'}/v1/token_plan/remains`, auth);
      if (!Array.isArray(j.model_remains)) throw new Error('empty');
    } catch {
      legacy = true;
      j = await getJson(fetch, `https://api.minimax${intl ? '.io' : 'i.com'}/v1/api/openplatform/coding_plan/remains`, auth).catch(rethrow());
    }
    if (j.base_resp && j.base_resp.status_code && j.base_resp.status_code !== 0) {
      throw new Error(j.base_resp.status_code === 1004 ? 'Key 无效（1004）' : `MiniMax：${j.base_resp.status_msg || j.base_resp.status_code}`);
    }
    const list = (Array.isArray(j.model_remains) ? j.model_remains : []).filter((m) => num(m.current_interval_total_count) > 0);
    if (!list.length) return { kind: 'none', reason: '这把 Key 没有在用的 MiniMax 套餐。' };
    const m = list.find((x) => /general|MiniMax-M/i.test(x.model_name || '')) || list[0];
    // usage_count 两个接口语义相反（新=已用、旧=剩余），有 remaining_percent 优先用它
    const usedPct = (remPct, total, count) => {
      if (num(remPct) != null) return 100 - num(remPct);
      if (!total) return null;
      return (legacy ? total - count : count) / total * 100;
    };
    const windows = [];
    const t5 = num(m.current_interval_total_count), c5 = num(m.current_interval_usage_count) || 0;
    const p5 = usedPct(m.current_interval_remaining_percent, t5, c5);
    if (p5 != null) windows.push(win('5h', p5, toMs(m.end_time), { limit: t5, used: legacy ? t5 - c5 : c5, unit: 'requests' }));
    const tw = num(m.current_weekly_total_count), cw = num(m.current_weekly_usage_count) || 0;
    if (tw > 0 || num(m.current_weekly_remaining_percent) != null) {
      const pw = usedPct(m.current_weekly_remaining_percent, tw, cw);
      if (pw != null) windows.push(win('7d', pw, toMs(m.weekly_end_time), tw > 0 ? { limit: tw, used: legacy ? tw - cw : cw, unit: 'requests' } : {}));
    }
    if (!windows.length) throw new Error('接口没有返回额度窗口');
    return { kind: 'windows', plan: 'Token Plan', windows };
  },
});

// ———————————————————————— 中转站兜底（new-api / one-api） ————————————————————————

const relay = {
  id: 'relay',
  async fetch({ secret, base, fetch }) {
    let origin;
    try { origin = new URL(base).origin; } catch { return { kind: 'none', reason: '端点地址不合法。' }; }
    const auth = { Authorization: `Bearer ${secret}` };
    // 1) new-api 令牌用量（原始 quota，要按站点 /api/status 的单位换算）
    try {
      const j = await getJson(fetch, `${origin}/api/usage/token/`, auth);
      const d = j.data;
      if (d && d.object === 'token_usage') {
        if (d.unlimited_quota) return { kind: 'none', reason: '这把令牌在中转站设的是不限额度，没有余量可显示。' };
        let per = 500000, type = 'USD', rate = 1;
        try {
          const s = (await getJson(fetch, `${origin}/api/status`)).data || {};
          per = num(s.quota_per_unit) || per;
          type = String(s.quota_display_type || (s.display_in_currency === false ? 'TOKENS' : 'USD')).toUpperCase();
          rate = num(s.usd_exchange_rate) || num(s.price) || 1;
        } catch {}
        const raw = num(d.total_available) || 0;
        if (type === 'TOKENS') {
          return { kind: 'packs', packs: [{ name: d.name || '令牌额度', remaining: raw, total: (num(d.total_granted) || null), unit: 'tokens',
            expiresAt: toMs(d.expires_at) }] };
        }
        const usd = raw / per;
        return { kind: 'balance', balance: { total: round2(type === 'CNY' ? usd * rate : usd), currency: type === 'CNY' ? 'CNY' : 'USD', available: raw > 0 } };
      }
    } catch {}
    // 2) OpenAI 兼容老账单接口：剩余 = hard_limit_usd − total_usage/100
    try {
      const sub = await getJson(fetch, `${origin}/v1/dashboard/billing/subscription`, auth);
      const hard = num(sub.hard_limit_usd);
      if (hard != null) {
        if (hard >= 1e8) return { kind: 'none', reason: '这把令牌在中转站设的是不限额度，没有余量可显示。' };
        const u = await getJson(fetch, `${origin}/v1/dashboard/billing/usage`, auth);
        const used = (num(u.total_usage) || 0) / 100;
        return { kind: 'balance', balance: { total: round2(hard - used), currency: 'USD', available: hard - used > 0 } };
      }
    } catch {}
    return { kind: 'none', reason: '这个端点没有 letoy 认识的余额接口（试过 new-api / one-api 与 OpenAI 兼容账单接口）。可以去它的官网看。' };
  },
};

// ———————————————————————— 查不到的已知厂商 ————————————————————————

const noneOf = (id, reason, consoleUrl) => ({ id, none: reason, consoleUrl });
const NONE = {
  anthropic: noneOf('anthropic', 'Anthropic 官方 API Key 查不到余额（只有 Admin Key 能看已花费用）。', 'https://console.anthropic.com/settings/billing'),
  openai: noneOf('openai', 'OpenAI 官方 API Key 查不到余额（只有 Admin Key 能看已花费用）。', 'https://platform.openai.com/settings/organization/billing/overview'),
  bailian: noneOf('bailian', '阿里云百炼的 API Key 查不到余额或 Coding Plan 用量（要云账号 AccessKey），请到控制台查看。', 'https://bailian.console.aliyun.com/'),
  ark: noneOf('ark', '火山方舟的 API Key 查不到余额或 Coding Plan 用量（要云账号 AK/SK），请到控制台查看。', 'https://console.volcengine.com/ark'),
  hunyuan: noneOf('hunyuan', '腾讯混元的 API Key 查不到余额或资源包（要云账号 SecretId/SecretKey），请到控制台查看。', 'https://console.cloud.tencent.com/hunyuan'),
};

const ORDER = { '5h': 0, '1d': 1, '7d': 2, '30d': 3 };
function sortWindows(ws) {
  return ws.sort((a, b) => (ORDER[a.id.split('-')[0]] ?? 9) - (ORDER[b.id.split('-')[0]] ?? 9) || a.id.localeCompare(b.id));
}

/** 按 Provider 的 baseUrl 选适配器（主机名为准，路径区分 Kimi Code 这类同域不同产品） */
function adapterForProvider({ baseUrl }) {
  let u;
  try { u = new URL(String(baseUrl || '').trim()); } catch { return null; }
  const host = u.hostname.toLowerCase();
  const p = u.pathname.toLowerCase();
  const is = (...hs) => hs.some((h) => host === h || host.endsWith('.' + h));
  if (is('deepseek.com', 'deepseek.cn')) return deepseek;
  if (is('api.kimi.com')) return kimiCode(false);
  if (is('api.kimi.ai')) return kimiCode(true);
  if (is('moonshot.cn')) return p.includes('/coding') ? kimiCode(false) : moonshot(false);
  if (is('moonshot.ai')) return p.includes('/coding') ? kimiCode(true) : moonshot(true);
  if (is('bigmodel.cn')) return glm(false);
  if (is('z.ai')) return glm(true);
  if (is('minimaxi.com', 'minimax.cn', 'minimaxi.chat')) return minimax(false);
  if (is('minimax.io', 'minimax.chat')) return minimax(true);
  if (is('302.ai', '302ai.cn')) return ai302;
  if (is('openrouter.ai')) return openrouter;
  if (is('siliconflow.cn')) return siliconflow(false);
  if (is('siliconflow.com')) return siliconflow(true);
  if (is('anthropic.com')) return NONE.anthropic;
  if (is('openai.com')) return NONE.openai;
  if (is('aliyuncs.com')) return NONE.bailian;
  if (is('volces.com', 'volcengineapi.com')) return NONE.ark;
  if (is('tencent.com', 'tencentcloudapi.com')) return NONE.hunyuan;
  return relay;
}

// ———————————————————————— CLI 自身登录 ————————————————————————

function readJson(file) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return null; }
}

/** Claude 订阅窗口：five_hour / seven_day / seven_day_opus / seven_day_sonnet（0–100，resets_at ISO 或秒） */
function claudeWindows(u) {
  if (!u || typeof u !== 'object') return [];
  const out = [];
  const add = (key, id, label) => {
    const w = u[key];
    if (!w || num(w.utilization) == null) return;
    out.push(win(id, num(w.utilization), toMs(w.resets_at), { label }));
  };
  add('five_hour', '5h');
  add('seven_day', '7d');
  add('seven_day_opus', '7d-opus', '7d·Opus');
  add('seven_day_sonnet', '7d-sonnet', '7d·Sonnet');
  return out;
}

/** Claude Code 自己缓存的额度（~/.claude.json cachedUsageUtilization，CLI 跑 /usage 时写） */
function claudeCached(home) {
  const c = readJson(path.join(home, '.claude.json'))?.cachedUsageUtilization;
  const ws = claudeWindows(c?.utilization);
  return ws.length ? { windows: ws, at: num(c.fetchedAtMs) || 0 } : null;
}

const claudePlan = (t) => ({ pro: 'Claude Pro', max: 'Claude Max', team: 'Claude Team', enterprise: 'Claude Enterprise' })[String(t || '').toLowerCase()] || null;

function claudeLogin(home, stateDir) {
  const oauth = readJson(path.join(home, '.claude/.credentials.json'))?.claudeAiOauth || null;
  let token = typeof oauth?.accessToken === 'string' ? oauth.accessToken.trim() : '';
  let expiresAt = num(oauth?.expiresAt);
  if (stateDir) {
    // letoy 登录页走 setup-token 时存的长效 token（scope 可能不含 user:profile，查不到就只能靠 CLI 缓存）
    try { const t = fs.readFileSync(path.join(stateDir, 'claude-oauth-token'), 'utf8').trim(); if (t && !token) { token = t; expiresAt = null; } } catch {}
  }
  if (!token && !claudeCached(home)) return null;
  const plan = claudePlan(oauth?.subscriptionType);
  return {
    name: 'Claude 订阅', secret: token || 'cache-only', base: 'claude-login',
    adapter: {
      id: 'claude-login', consoleUrl: 'https://claude.ai/settings/usage',
      // /api/oauth/usage 限流很严（社区观察每个 token 几次就 429）：最少 10 分钟问一次
      minGapMs: 10 * 60 * 1000,
      async fetch({ fetch, now }) {
        const cached = claudeCached(home);
        const fromCache = (why) => {
          if (cached) return { kind: 'windows', plan, windows: cached.windows, ...(cached.at ? { fetchedAt: cached.at } : {}) };
          throw new Error(why);
        };
        if (!token) return fromCache('还没有额度数据');
        if (expiresAt && expiresAt <= now()) return fromCache('登录凭据已过期，跑一轮对话后 CLI 会自动续期');
        try {
          const j = await getJson(fetch, 'https://api.anthropic.com/api/oauth/usage', {
            Authorization: `Bearer ${token}`, 'anthropic-beta': 'oauth-2025-04-20', 'User-Agent': 'claude-code/2.1',
          });
          const ws = claudeWindows(j);
          if (!ws.length) return fromCache('接口没有返回额度窗口');
          return { kind: 'windows', plan, windows: ws };
        } catch (e) {
          return fromCache(httpReason(e, { 403: '登录凭据没有查用量的权限（长效 token 缺 user:profile）' }));
        }
      },
    },
  };
}

function codexLogin(home) {
  const auth = readJson(path.join(process.env.CODEX_HOME || path.join(home, '.codex'), 'auth.json'));
  const token = auth?.tokens?.access_token;
  if (typeof token !== 'string' || !token.trim()) {
    if (typeof auth?.OPENAI_API_KEY === 'string' && auth.OPENAI_API_KEY.trim()) {
      return { name: 'OpenAI API Key', secret: auth.OPENAI_API_KEY, base: 'https://api.openai.com', adapter: NONE.openai };
    }
    return null;
  }
  let plan = null;
  try {
    const payload = JSON.parse(Buffer.from(auth.tokens.id_token.split('.')[1], 'base64url').toString());
    plan = payload['https://api.openai.com/auth']?.chatgpt_plan_type || payload['https://api.openai.com/auth.chatgpt_plan_type'] || null;
  } catch {}
  const accountId = auth.tokens.account_id || null;
  return {
    name: 'ChatGPT 订阅', secret: token, base: 'codex-login',
    adapter: {
      id: 'codex-login', consoleUrl: 'https://chatgpt.com/codex/settings/usage',
      async fetch({ fetch, now }) {
        const j = await getJson(fetch, 'https://chatgpt.com/backend-api/wham/usage', {
          Authorization: `Bearer ${token}`, ...(accountId ? { 'ChatGPT-Account-Id': accountId } : {}), 'User-Agent': 'codex-cli',
        }).catch(rethrow({ 401: '登录凭据已过期，跑一轮对话后 CLI 会自动续期' }));
        const rl = j.rate_limit || {};
        const windows = [];
        for (const [w, fb] of [[rl.primary_window, '5h'], [rl.secondary_window, '7d']]) {
          if (!w || num(w.used_percent) == null) continue;
          const reset = toMs(w.reset_at) || (num(w.reset_after_seconds) != null ? now() + num(w.reset_after_seconds) * 1000 : null);
          windows.push(win(windowId(w.limit_window_seconds, fb), num(w.used_percent), reset));
        }
        if (!windows.length) throw new Error('接口没有返回额度窗口');
        const p = j.plan_type || plan;
        return { kind: 'windows', plan: p ? `ChatGPT ${String(p)[0].toUpperCase()}${String(p).slice(1)}` : null, windows: sortWindows(windows) };
      },
    },
  };
}

/** dsh CLI 自身登录 = $DSH_HOME/.env 里的 DeepSeek Key（可选 DEEPSEEK_BASE_URL 换端点） */
function dshLogin(home) {
  let text = '';
  try { text = fs.readFileSync(path.join(process.env.DSH_HOME || path.join(home, '.dsh'), '.env'), 'utf8'); } catch { return null; }
  const val = (k) => (text.match(new RegExp(`^\\s*(?:export\\s+)?${k}\\s*=\\s*['"]?([^\\s'"#]+)`, 'm')) || [])[1] || '';
  const key = val('DEEPSEEK_API_KEY');
  if (!key) return null;
  const base = val('DEEPSEEK_BASE_URL') || 'https://api.deepseek.com';
  return { name: 'DeepSeek', secret: key, base, adapter: adapterForProvider({ baseUrl: base }) };
}

/** agy CLI 自身登录：直接跑官方 `agy usage --json`，不碰 OAuth token，也不自己刷新。 */
function agyLogin(home) {
  const cred = path.join(home, '.gemini/antigravity-cli/antigravity-oauth-token');
  let credSig = '';
  try {
    const st = fs.statSync(cred);
    if (!st.size) return null;
    // 用凭据 mtime/size 与内容哈希作缓存指纹，切换 Google 账号后立即失效旧缓存
    const raw = fs.readFileSync(cred);
    const hash = crypto.createHash('sha256').update(raw).digest('hex').slice(0, 16);
    credSig = `${st.mtimeMs}:${st.size}:${hash}`;
  } catch { return null; }
  const candidates = [
    process.env.LETOY_AGY_BIN,
    path.join(home, '.local/bin/agy'),
    '/usr/local/bin/agy',
    '/opt/node/bin/agy',
  ].filter(Boolean);
  const bin = candidates.find((p) => { try { fs.accessSync(p, fs.constants.X_OK); return true; } catch { return false; } });
  if (!bin) return null;
  return {
    name: 'Antigravity', secret: credSig, base: 'agy-login',
    adapter: {
      id: 'agy-login', consoleUrl: 'https://antigravity.google/', minGapMs: 60 * 1000,
      async fetch() {
        const stdout = await new Promise((resolve, reject) => {
          execFile(bin, ['usage', '--json'], {
            timeout: 15000, maxBuffer: 2 * 1024 * 1024, encoding: 'utf8',
            env: {
              ...process.env, HOME: home, LANG: 'C.UTF-8', NO_COLOR: '1',
              AGY_CLI_DISABLE_AUTO_UPDATE: 'true',
            },
          }, (err, out, errOut) => {
            if (err) return reject(new Error((errOut || err.message || 'agy usage 失败').trim().slice(-300)));
            resolve(out);
          });
        });
        let j;
        try { j = JSON.parse(stdout); } catch { throw new Error('agy usage 返回的不是 JSON'); }
        const groups = j && j.command && j.command.data && Array.isArray(j.command.data.groups)
          ? j.command.data.groups : [];
        const windows = [];
        for (const g of groups) {
          const short = /gemini/i.test(g.name || '') ? 'Gemini' : /claude|gpt/i.test(g.name || '') ? 'Claude/GPT' : (g.name || 'Antigravity');
          for (const b of Array.isArray(g.buckets) ? g.buckets : []) {
            const rem = num(b.remaining_fraction);
            if (rem == null) continue;
            const w = b.window === 'weekly' ? '7d' : b.window === '5h' ? '5h' : String(b.window || '');
            if (!w) continue;
            // WindowBar 的通用标题是「5h/7d 窗口」，用 · 后面的 label 补模型组，
            // 否则 Gemini 和 Claude/GPT 两组会显示成四条一模一样的窗口。
            const slug = short === 'Gemini' ? 'gemini'
              : short === 'Claude/GPT' ? '3p'
                : String(short).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '') || 'other';
            windows.push(win(`${w}-${slug}`, (1 - rem) * 100, toMs(b.reset_time), {
              label: `${w} · ${short}`,
            }));
          }
        }
        if (!windows.length) throw new Error('agy usage 没有返回额度窗口');
        return { kind: 'windows', plan: 'Antigravity', windows: sortWindows(windows) };
      },
    },
  };
}

/** Worker 的 CLI 自身登录对应的额度来源；没登录 null */
function loginAdapter(worker, { home, stateDir } = {}) {
  if (worker === 'claude') return claudeLogin(home, stateDir);
  if (worker === 'codex') return codexLogin(home);
  if (worker === 'dsh') return dshLogin(home);
  if (worker === 'agy') return agyLogin(home);
  return null;
}

module.exports = { adapterForProvider, loginAdapter, windowId, toMs, clampPct, QuotaHttpError };
