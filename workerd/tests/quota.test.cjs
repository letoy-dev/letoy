'use strict';
// 余量（协议 14）单测：各厂商适配器的字段归一（假 fetch，不打外网）+ 缓存/防抖/保旧值/事件 + /quota 路由 + 本机统计。
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { adapterForProvider, loginAdapter, windowId, toMs } = require('../lib/quota-adapters.cjs');
const { createQuota, tokensOf } = require('../lib/quota.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

const NOW = Date.parse('2026-11-25T08:00:00Z');
const now = () => NOW;

/** 假 fetch：routes = { 'URL 子串': 响应 | (url, opts) => 响应 }；响应 = {status?, json} */
function fakeFetch(routes, calls = []) {
  return async (url, opts = {}) => {
    calls.push({ url, headers: opts.headers || {} });
    const k = Object.keys(routes).find((r) => url.includes(r));
    if (!k) return { ok: false, status: 404, text: async () => '{"error":"nf"}' };
    let r = routes[k];
    if (typeof r === 'function') r = r(url, opts);
    const status = r.status || 200;
    return { ok: status >= 200 && status < 300, status, text: async () => JSON.stringify(r.json ?? {}) };
  };
}

const run = (baseUrl, routes, secret = 'sk-test', calls) =>
  adapterForProvider({ baseUrl }).fetch({ secret, base: baseUrl, fetch: fakeFetch(routes, calls), now });

test('窗口标签统一 5h / 7d / 30d；时间戳秒/毫秒/ISO 都归毫秒', () => {
  assert.equal(windowId(18000), '5h');
  assert.equal(windowId(604800), '7d');
  assert.equal(windowId(30 * 86400), '30d');
  assert.equal(windowId(86400), '1d');
  assert.equal(windowId(null, '5h'), '5h');
  assert.equal(toMs(1795600000), 1795600000000);
  assert.equal(toMs(1796930618983), 1796930618983);
  assert.equal(toMs('2026-11-25T10:00:00Z'), Date.parse('2026-11-25T10:00:00Z'));
  assert.equal(toMs(-1), null);
});

test('DeepSeek：余额字符串转数、优先有钱的钱包、拆充值/赠送', async () => {
  const q = await run('https://api.deepseek.com/anthropic', { '/user/balance': { json: { is_available: true, balance_infos: [
    { currency: 'USD', total_balance: '0.00', granted_balance: '0', topped_up_balance: '0' },
    { currency: 'CNY', total_balance: '23.50', granted_balance: '3.50', topped_up_balance: '20.00' }] } } });
  assert.deepEqual(q, { kind: 'balance', balance: { total: 23.5, currency: 'CNY', toppedUp: 20, granted: 3.5, available: true } });
});

test('Moonshot：国内人民币 / 国际美元，代金券=赠送、现金=充值', async () => {
  const body = { json: { code: 0, data: { available_balance: 49.58894, voucher_balance: 46.58893, cash_balance: 3.00001 } } };
  const cn = await run('https://api.moonshot.cn/anthropic', { 'api.moonshot.cn/v1/users/me/balance': body });
  assert.equal(cn.balance.currency, 'CNY');
  assert.equal(cn.balance.total, 49.59);
  const intl = await run('https://api.moonshot.ai/v1', { 'api.moonshot.ai/v1/users/me/balance': body });
  assert.equal(intl.balance.currency, 'USD');
});

test('Kimi Code：旧格式（次数，limits=5h、usage=7d）与新格式（比例）都认', async () => {
  const old = await run('https://api.kimi.com/coding/', { '/coding/v1/usages': { json: {
    usage: { limit: '2048', used: '214', remaining: '1834', resetTime: '2026-11-30T15:23:13Z' },
    limits: [{ window: { duration: 300, timeUnit: 'TIME_UNIT_MINUTE' }, detail: { limit: '200', used: '139', remaining: '61', resetTime: '2026-11-25T10:00:00Z' } }],
  } } });
  assert.equal(old.kind, 'windows');
  assert.deepEqual(old.windows.map((w) => [w.id, Math.round(w.usedPct), w.used, w.limit]), [['5h', 70, 139, 200], ['7d', 10, 214, 2048]]);
  const neu = await run('https://api.kimi.com/coding/', { '/coding/v1/usages': { json: {
    usages: { limit_5h: { used_ratio: 0.25, reset_time: '2026-11-25T10:00:00Z' }, limit_month_total: { used_ratio: 0.6, reset_time: '2026-12-01T00:00:00Z' } },
  } } });
  assert.deepEqual(neu.windows.map((w) => [w.id, w.usedPct]), [['5h', 25], ['30d', 60]]);
});

test('GLM Coding Plan：5h/7d 窗口 + MCP 按月；Authorization 不带 Bearer；偏 8 小时的 5h 重置点丢掉', async () => {
  const calls = [];
  const q = await run('https://open.bigmodel.cn/api/anthropic', { '/quota/limit': { json: { code: 200, success: true, data: { level: 'pro', limits: [
    { type: 'CREDIT_LIMIT', unit: 3, number: 5, usage: 2000, currentValue: 15, remaining: 1984, percentage: 1, nextResetTime: NOW + 13 * 3600e3 },
    { type: 'CREDIT_LIMIT', unit: 6, number: 1, usage: 10000, currentValue: 873, remaining: 9126, percentage: 8, nextResetTime: NOW + 3 * 86400e3 },
    { type: 'TIME_LIMIT', unit: 5, number: 1, usage: 4000, currentValue: 3, remaining: 3997, percentage: 1, nextResetTime: NOW + 20 * 86400e3 },
  ] } } } }, 'glm-key', calls);
  assert.equal(calls[0].headers.Authorization, 'glm-key');
  assert.equal(q.plan, 'Coding Plan Pro');
  assert.deepEqual(q.windows.map((w) => [w.id, w.label, w.usedPct]), [['5h', '5h', 1], ['7d', '7d', 8], ['30d-mcp', '30d·MCP', 1]]);
  assert.equal(q.windows[0].resetsAt, null, '5h 窗口重置点超过 5h 视为不可信');
  assert.equal(q.windows[1].used, 873);
});

test('GLM 按量账户（没有 Coding Plan）自动改查余额', async () => {
  const q = await run('https://open.bigmodel.cn/api/paas/v4', {
    '/quota/limit': { json: { code: 500, msg: '当前用户不存在coding plan', success: false } },
    '/query-customer-account-report': { json: { success: true, data: { balance: 12, availableBalance: 11.5 } } },
  });
  assert.deepEqual(q.balance, { total: 11.5, currency: 'CNY', toppedUp: null, granted: null, available: true });
});

test('MiniMax：新接口优先 remaining_percent；旧接口 usage_count 当剩余；按量 Key 直接查不到', async () => {
  const neu = await run('https://api.minimaxi.com/anthropic', { 'www.minimax.cn/v1/token_plan/remains': { json: { model_remains: [{
    model_name: 'MiniMax-M*', end_time: NOW + 3600e3, current_interval_total_count: 1500, current_interval_usage_count: 151,
    current_interval_remaining_percent: 90, current_weekly_total_count: 0, current_weekly_usage_count: 0 }], base_resp: { status_code: 0 } } } }, 'sk-cp-x');
  assert.deepEqual(neu.windows.map((w) => [w.id, w.usedPct]), [['5h', 10]]);
  const old = await run('https://api.minimax.io/anthropic', {
    'www.minimax.io/v1/token_plan/remains': { status: 404, json: {} },
    'coding_plan/remains': { json: { model_remains: [{ model_name: 'general', end_time: NOW + 3600e3, current_interval_total_count: 1500,
      current_interval_usage_count: 1349, current_weekly_total_count: 10000, current_weekly_usage_count: 9000, weekly_end_time: NOW + 86400e3 }],
    base_resp: { status_code: 0 } } } }, 'sk-cp-y');
  assert.deepEqual(old.windows.map((w) => [w.id, Math.round(w.usedPct), w.used]), [['5h', 10, 151], ['7d', 10, 1000]]);
  const payg = await run('https://api.minimaxi.com/v1', {}, 'sk-api-zzz');
  assert.equal(payg.kind, 'none');
});

test('302.ai：没开余额权限给出操作指引；正常返回美元', async () => {
  await assert.rejects(run('https://api.302.ai', { '/dashboard/balance': { status: 403, json: {} } }), /勾上「账户余额」/);
  const q = await run('https://api.302.ai/v1', { '/dashboard/balance': { json: { data: { balance: '1.01' } } } });
  assert.deepEqual(q.balance, { total: 1.01, currency: 'USD', available: true });
});

test('OpenRouter：普通 Key 查 credits 被拒 → 退回 Key 消费上限 → 都没有就查不到', async () => {
  const withLimit = await run('https://openrouter.ai/api/v1', {
    '/credits': { status: 403, json: {} }, '/api/v1/key': { json: { data: { limit: 10, limit_remaining: 7.25 } } } });
  assert.equal(withLimit.balance.total, 7.25);
  const none = await run('https://openrouter.ai/api/v1', {
    '/credits': { status: 403, json: {} }, '/api/v1/key': { json: { data: { limit: null, limit_remaining: null } } } });
  assert.equal(none.kind, 'none');
  const mgmt = await run('https://openrouter.ai/api/v1', { '/credits': { json: { data: { total_credits: 100.5, total_usage: 25.75 } } } });
  assert.equal(mgmt.balance.total, 74.75);
});

test('官方 Key / 云厂商推理 Key：已知查不到，不发请求', () => {
  for (const u of ['https://api.anthropic.com', 'https://api.openai.com/v1', 'https://dashscope.aliyuncs.com/apps/anthropic',
    'https://ark.cn-beijing.volces.com/api/v3', 'https://api.hunyuan.cloud.tencent.com/v1']) {
    const a = adapterForProvider({ baseUrl: u });
    assert.ok(a.none, u);
  }
});

test('未知中转站：new-api 令牌用量按站点单位换算；老账单接口；都不行就查不到', async () => {
  const newApi = await run('https://relay.example.com/v1', {
    '/api/usage/token/': { json: { code: true, data: { object: 'token_usage', total_available: 2500000, unlimited_quota: false } } },
    '/api/status': { json: { data: { quota_per_unit: 500000, quota_display_type: 'CNY', usd_exchange_rate: 7.2 } } },
  });
  assert.deepEqual(newApi.balance, { total: 36, currency: 'CNY', available: true });
  const billing = await run('https://relay2.example.com', {
    '/dashboard/billing/subscription': { json: { hard_limit_usd: 20 } },
    '/dashboard/billing/usage': { json: { total_usage: 550 } },
  });
  assert.equal(billing.balance.total, 14.5);
  const none = await run('https://relay3.example.com', {});
  assert.equal(none.kind, 'none');
});

function tmpHome(files) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-quota-home-'));
  for (const [rel, content] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(home, rel)), { recursive: true });
    fs.writeFileSync(path.join(home, rel), typeof content === 'string' ? content : JSON.stringify(content));
  }
  return home;
}

test('Claude 订阅：oauth/usage 正常 → 窗口；429 → 退回 CLI 缓存；凭据过期 → 只读缓存不发请求', async () => {
  const home = tmpHome({
    '.claude/.credentials.json': { claudeAiOauth: { accessToken: 'sk-ant-oat01-x', refreshToken: 'r', expiresAt: NOW + 3600e3, subscriptionType: 'max' } },
    '.claude.json': { cachedUsageUtilization: { fetchedAtMs: NOW - 600e3, utilization: { five_hour: { utilization: 50, resets_at: 1795600000 } } } },
  });
  const login = loginAdapter('claude', { home });
  assert.equal(login.adapter.minGapMs, 600000);
  const calls = [];
  const ok = await login.adapter.fetch({ fetch: fakeFetch({ '/api/oauth/usage': { json: {
    five_hour: { utilization: 38, resets_at: '2026-11-25T10:00:00Z' }, seven_day: { utilization: 19, resets_at: '2026-11-30T03:00:00Z' },
    seven_day_opus: { utilization: 55, resets_at: '2026-11-30T03:00:00Z' }, seven_day_sonnet: null } } }, calls), now });
  assert.equal(calls[0].headers['anthropic-beta'], 'oauth-2025-04-20');
  assert.equal(ok.plan, 'Claude Max');
  assert.deepEqual(ok.windows.map((w) => [w.id, w.label, w.usedPct]), [['5h', '5h', 38], ['7d', '7d', 19], ['7d-opus', '7d·Opus', 55]]);
  const limited = await login.adapter.fetch({ fetch: fakeFetch({ '/api/oauth/usage': { status: 429, json: {} } }), now });
  assert.equal(limited.windows[0].usedPct, 50);
  assert.equal(limited.fetchedAt, NOW - 600e3);

  const home2 = tmpHome({ '.claude/.credentials.json': { claudeAiOauth: { accessToken: 'old', expiresAt: NOW - 1 } } });
  const calls2 = [];
  await assert.rejects(loginAdapter('claude', { home: home2 }).adapter.fetch({ fetch: fakeFetch({}, calls2), now }), /过期/);
  assert.equal(calls2.length, 0);
});

test('Codex 订阅：wham/usage 带 ChatGPT-Account-Id；窗口按时长归 5h/7d', async () => {
  const payload = Buffer.from(JSON.stringify({ 'https://api.openai.com/auth': { chatgpt_plan_type: 'plus' } })).toString('base64url');
  const home = tmpHome({ '.codex/auth.json': { tokens: { access_token: 'at', account_id: 'acc-1', id_token: `h.${payload}.s` } } });
  const prev = process.env.CODEX_HOME; delete process.env.CODEX_HOME;
  try {
    const calls = [];
    const q = await loginAdapter('codex', { home }).adapter.fetch({ fetch: fakeFetch({ '/wham/usage': { json: { plan_type: 'plus', rate_limit: {
      primary_window: { used_percent: 12, limit_window_seconds: 18000, reset_at: 1795600000 },
      secondary_window: { used_percent: 86, limit_window_seconds: 604800, reset_at: 1795900000 } } } } }, calls), now });
    assert.equal(calls[0].headers['ChatGPT-Account-Id'], 'acc-1');
    assert.equal(q.plan, 'ChatGPT Plus');
    assert.deepEqual(q.windows.map((w) => [w.id, w.usedPct, w.resetsAt]), [['5h', 12, 1795600000000], ['7d', 86, 1795900000000]]);
  } finally { if (prev !== undefined) process.env.CODEX_HOME = prev; }
});

test('dsh 登录：~/.dsh/.env 的 DeepSeek Key 走 DeepSeek 余额', () => {
  const home = tmpHome({ '.dsh/.env': 'DEEPSEEK_API_KEY="sk-ds"\n' });
  const prev = process.env.DSH_HOME; delete process.env.DSH_HOME;
  try {
    const l = loginAdapter('dsh', { home });
    assert.equal(l.secret, 'sk-ds');
    assert.equal(l.adapter.id, 'deepseek');
  } finally { if (prev !== undefined) process.env.DSH_HOME = prev; }
});

test('tokensOf：claude result（含缓存读写）/ codex turn.completed / dsh step_end', () => {
  assert.deepEqual(tokensOf({ type: 'result', usage: { input_tokens: 10, cache_read_input_tokens: 100, cache_creation_input_tokens: 5, output_tokens: 7 } }), { in: 115, out: 7 });
  assert.deepEqual(tokensOf({ type: 'turn.completed', usage: { input_tokens: 20, cached_input_tokens: 15, output_tokens: 3 } }), { in: 20, out: 3 });
  assert.deepEqual(tokensOf({ type: 'status', phase: 'step_end', usage: { inputTokens: 1, outputTokens: 3 } }), { in: 1, out: 3 });
  assert.equal(tokensOf({ type: 'assistant' }), null);
});

function storeWith() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-quota-store-'));
  return openStore(dir);
}

test('createQuota：缓存 + 防抖 + 失败保旧值标 stale + 轮末刷新推 partial 事件 + 查不到带本机统计', async (t) => {
  const store = storeWith();
  t.after(() => store.close());
  const home = tmpHome({});
  const ds = store.createProvider({ name: 'DeepSeek', worker: 'dsh', baseUrl: 'https://api.deepseek.com/anthropic', apiKey: 'sk-1', activate: true });
  const glmId = store.createProvider({ name: 'GLM', worker: 'claude', baseUrl: 'https://api.anthropic.com', apiKey: 'sk-2', activate: true });
  let balance = '30.00', fail = false, t0 = NOW;
  const calls = [];
  const events = [];
  const quota = createQuota({ store, home: () => home, now: () => t0, notify: (e) => events.push(e),
    fetchImpl: fakeFetch({ '/user/balance': () => (fail ? { status: 500, json: {} }
      : { json: { is_available: true, balance_infos: [{ currency: 'CNY', total_balance: balance }] } }) }, calls) });

  // 没人问过 /quota：轮末不发请求
  await quota.afterTurn('dsh');
  assert.equal(calls.length, 0);

  const items = await quota.list({ refresh: true });
  const dsItem = items.find((i) => i.key === `provider:${ds}`);
  assert.equal(dsItem.quota.kind, 'balance');
  assert.equal(dsItem.quota.balance.total, 30);
  assert.equal(dsItem.active, true);
  const anth = items.find((i) => i.key === `provider:${glmId}`);
  assert.equal(anth.quota.kind, 'none');
  assert.match(anth.quota.reason, /Anthropic/);
  assert.deepEqual(anth.quota.local, { today: { tokens: 0, turns: 0 }, week: { tokens: 0, turns: 0 } });
  // CLI 登录没凭据、Worker 又在用 Provider 的：不列「未登录」行
  assert.ok(!items.some((i) => i.key === 'login:dsh'));
  assert.ok(items.some((i) => i.key === 'login:codex' && i.quota.kind === 'none'), '没 Provider 的 Worker 照样列出登录行（未登录）');
  assert.equal(calls.length, 1);

  // 1 分钟内再刷：防抖不发
  await quota.list({ refresh: true });
  assert.equal(calls.length, 1);

  // 轮末：过了 1 分钟、余额变了 → 推 partial 事件
  t0 += 61e3; balance = '8.00';
  await quota.afterTurn('dsh');
  assert.equal(calls.length, 2);
  assert.equal(events.length, 1);
  assert.equal(events[0].type, 'quota.changed');
  assert.equal(events[0].partial, true);
  assert.equal(events[0].items[0].quota.balance.total, 8);

  // 失败：保旧值 + stale + 原因
  t0 += 61e3; fail = true;
  const after = await quota.list({ refresh: true, key: `provider:${ds}` });
  assert.equal(after.length, 1);
  assert.equal(after[0].quota.balance.total, 8);
  assert.equal(after[0].quota.stale, true);
  assert.match(after[0].quota.reason, /HTTP 500/);
});

test('store.tokenStats：按 Provider / CLI 登录分别合计 meta.tokens', (t) => {
  const store = storeWith();
  t.after(() => store.close());
  const s = store.create('claude');
  store.append(s.id, 'assistant', 'a', null, JSON.stringify({ worker: 'claude', auth: 'provider', providerId: 'p1', tokens: { in: 100, out: 20 } }));
  store.append(s.id, 'assistant', 'b', null, JSON.stringify({ worker: 'claude', auth: 'login', tokens: { in: 5, out: 5 } }));
  store.append(s.id, 'assistant', 'c', null, JSON.stringify({ worker: 'claude', auth: 'login' }));
  assert.deepEqual(store.tokenStats({ providerId: 'p1', since: 0 }), { tokens: 120, turns: 1 });
  assert.deepEqual(store.tokenStats({ worker: 'claude', since: 0 }), { tokens: 10, turns: 1 });
  assert.deepEqual(store.tokenStats({ worker: 'claude', since: Date.now() + 1000 }), { tokens: 0, turns: 0 });
});

test('GET /quota 路由 + hello 带 quota 特性', async (t) => {
  const store = storeWith();
  const items = [{ key: 'login:claude', worker: 'claude', quota: { kind: 'pending' } }];
  const seen = [];
  const server = createApiServer({ version: 'test', node: 'test', store,
    quota: { list: async (o) => { seen.push(o); return items; }, afterTurn: async () => {} } });
  const sock = path.join(os.tmpdir(), `letoy-quota-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  const get = (p) => new Promise((resolve, reject) => {
    http.get({ socketPath: sock, path: p }, (res) => {
      let d = ''; res.on('data', (c) => { d += c; }); res.on('end', () => resolve({ code: res.statusCode, body: JSON.parse(d) }));
    }).on('error', reject);
  });
  const r = await get('/quota?refresh=1&key=login%3Aclaude');
  assert.equal(r.code, 200);
  assert.deepEqual(r.body.items, items);
  assert.deepEqual(seen[0], { refresh: true, key: 'login:claude' });
  const hello = await get('/hello');
  assert.equal(hello.body.proto, 16);
  assert.ok(hello.body.features.includes('quota'));
});

test('/chat 轮末：meta 记 tokens（本机统计），问过 /quota 后轮末刷新当前那家', async (t) => {
  const { loggedInHome } = require('./auth-fixture.cjs');
  loggedInHome(t);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-'));
  const bin = path.join(dir, 'claude-fake');
  fs.writeFileSync(bin, `#!/bin/sh\ncat >/dev/null\necho '{"type":"system","subtype":"init","session_id":"s-q"}'\n`
    + `echo '{"type":"result","subtype":"success","session_id":"s-q","result":"ok","usage":{"input_tokens":10,"cache_read_input_tokens":90,"output_tokens":5}}'\n`);
  fs.chmodSync(bin, 0o755);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const store = storeWith();
  const turns = [];
  const server = createApiServer({ version: 'test', node: 'test', store,
    quota: { list: async () => [], afterTurn: async (w) => { turns.push(w); } } });
  const sock = path.join(os.tmpdir(), `letoy-quota-chat-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  const body = await new Promise((resolve, reject) => {
    const req = http.request({ socketPath: sock, path: '/chat', method: 'POST', headers: { 'Content-Type': 'application/json' } }, (res) => {
      let d = ''; res.on('data', (c) => { d += c; }); res.on('end', () => resolve(d));
    });
    req.on('error', reject);
    req.end(JSON.stringify({ msg: 'hi', worker: 'claude' }));
  });
  const sid = JSON.parse(body.trim().split('\n').at(-1)).session;
  const meta = JSON.parse(store.messages(sid)[1].meta);
  assert.deepEqual(meta.tokens, { in: 100, out: 5 });
  assert.deepEqual(store.tokenStats({ worker: 'claude', since: 0 }), { tokens: 105, turns: 1 });
  assert.deepEqual(turns, ['claude']);
});
