'use strict';
const { appError } = require('./errors.cjs');
// 模型目录（协议 11）：Provider 的 baseUrl+key 配好后直接问端点要清单
// （Anthropic/OpenAI 风格的 /v1/models 都认），按统一口径：
// URL 候选（/v1 与裸路径、anthropic 端点的兄弟路径）、双认证风格、efforts
// 缺失时按模型 id 家族推断。目录是结构化 JSON 落库（providers.models），
// 每项带 efforts/defaultEffort——「这个模型支持哪些强度」从此跟着端点走，
// 不再是 Worker 注册表里一份死档位。

/** 强度档全集（端点上报与家族推断都收在这份白名单内） */
const EFFORTS = ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max'];

/** 仅接受符合此字符集的模型 ID。 */
const MODEL_ID = /^[A-Za-z0-9._:/[\]-]+$/;

/** 供应商清单不带 efforts 时按模型 id 家族补（Claude 新旗舰五档，其余四/三档） */
function inferEfforts(id) {
  id = String(id).split('/').at(-1); // 兼容 openai/gpt-* 一类命名空间
  if (/^claude/i.test(id)) {
    return /fable|mythos|5-5|5\.5|opus/i.test(id) ? ['low', 'medium', 'high', 'xhigh', 'max'] : ['low', 'medium', 'high', 'xhigh'];
  }
  if (/^(gpt|codex|o\d)/i.test(id)) return ['low', 'medium', 'high', 'xhigh'];
  // DeepSeek Anthropic 兼容端点的 output_config.effort 只认 low/high/max（另有 thinking 开关）
  if (/^deepseek/i.test(id)) return ['low', 'high', 'max'];
  if (/^gemini/i.test(id)) return ['low', 'medium', 'high', 'xhigh', 'max'];
  return ['low', 'medium', 'high'];
}

/** 兼容供应商清单与 Codex 风格的 reasoning 元数据；没有有效档位时按家族推断。 */
function fetchedModel(x) {
  const candidates = [x.effort?.supported_levels, x.supported_reasoning_levels, x.supported_reasoning_efforts,
    x.reasoning_efforts, x.efforts];
  const supported = candidates.filter(Array.isArray).map((levels) => levels.map((e) =>
    typeof e === 'string' ? e : e?.reasoning_effort || e?.effort).filter((e) => EFFORTS.includes(e)))
    .find((levels) => levels.length) || [];
  const efforts = [...new Set(supported.length ? supported : inferEfforts(x.id))];
  const preferred = x.effort?.default_level || x.default_reasoning_level || x.default_reasoning_effort || x.defaultEffort;
  const defaultEffort = efforts.includes(preferred) ? preferred
    : efforts.includes('high') ? 'high' : efforts[efforts.length - 1] || '';
  return {
    id: x.id,
    name: String(x.display_name || x.name || x.id).slice(0, 100),
    efforts,
    defaultEffort,
  };
}

/** 标准 data、代理的 models/result.data、裸数组；兼容字符串条目与 Codex slug。 */
function modelItems(json) {
  const items = [json, json?.data, json?.models, json?.result?.data, json?.data?.models]
    .find(Array.isArray) || [];
  return items.flatMap((item) => {
    if (typeof item === 'string') return [{ id: item }];
    if (!item || typeof item !== 'object') return [];
    return [{ ...item, id: item.id || item.slug || item.model }];
  });
}

/** 任意输入（拉取结果/老客户端的逗号串/手填）→ 清洗后的目录 entries，落库前必过 */
function normalizeEntries(input, worker) {
  const raw = Array.isArray(input) ? input : String(input || '').split(/[,\n]/);
  const seen = new Set();
  const out = [];
  for (const item of raw) {
    const id = String((item && item.id) || item || '').trim().slice(0, 100);
    if (!id || !MODEL_ID.test(id) || seen.has(id)) continue;
    seen.add(id);
    let efforts = Array.isArray(item && item.efforts)
      ? item.efforts.filter((e) => EFFORTS.includes(e))
      : [];
    if (!efforts.length) efforts = inferEfforts(id);
    const fallback = efforts.includes('high') ? 'high' : efforts[efforts.length - 1] || '';
    let defaultEffort = item && item.defaultEffort;
    if (!efforts.includes(defaultEffort)) defaultEffort = fallback;
    out.push({
      id,
      name: String((item && item.name) || id).slice(0, 100),
      efforts,
      defaultEffort: defaultEffort || '',
    });
    if (out.length >= 200) break; // 限制单个端点写入的模型数量
  }
  return out;
}

/** 保留代理路径前缀；兼容误填的完整 API 路径及 anthropic/openai 兄弟端点。
 * 不跨域探测，防止将 Provider 的 key 发到别的站点。 */
function modelUrls(baseUrl) {
  const parsed = new URL(baseUrl);
  if (!['http:', 'https:'].includes(parsed.protocol)) throw appError('bad_base_url');
  parsed.search = '';
  parsed.hash = '';
  const base = parsed.toString().replace(/\/+$/, '')
    .replace(/\/(?:responses|chat\/completions|messages|models)$/, '');
  const urls = [];
  const add = (root) => urls.push(...(/\/v\d+(?:beta\d*)?$/.test(root)
    ? [`${root}/models`] : [`${root}/v1/models`, `${root}/models`]));
  add(base);
  if (/\/(?:anthropic|openai)$/.test(base)) add(base.replace(/\/(?:api\/)?(?:anthropic|openai)$/, ''));
  return [...new Set(urls)];
}

// 整次探测 60 秒封顶；App 用 65 秒等待，单候选仍最多 25 秒。
const FETCH_BUDGET_MS = 60000;
async function tryFetch(url, headers, timeoutMs) {
  const res = await fetch(url, { headers, redirect: 'error', signal: AbortSignal.timeout(timeoutMs) });
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: res.status, json };
}

/**
 * 拉模型清单。每个 URL 依次试两种认证（anthropic 端点先 x-api-key、openai 端点先
 * Bearer；401/403 时换另一风格），任一候选返回可用清单即整表采用。
 * @returns 目录 entries（已 normalizeEntries）；一个都没有就 throw（附最有信息量的原因）。
 */
async function fetchModelList({ baseUrl, apiKey, endpoint }) {
  const styles = endpoint === 'anthropic'
    ? [['x-api-key', 'anthropic-version'], ['authorization']]
    : [['authorization'], ['x-api-key', 'anthropic-version']];
  const headersOf = (apiKeyv, style) => {
    const h = {};
    for (const key of style) {
      if (key === 'authorization') h.Authorization = `Bearer ${apiKeyv}`;
      else if (key === 'x-api-key') h['x-api-key'] = apiKeyv;
      else h['anthropic-version'] = '2023-06-01';
    }
    return h;
  };
  const deadline = Date.now() + FETCH_BUDGET_MS;
  let lastError = appError('bad_response');
  let errorPriority = 0;
  const rememberError = (code, priority = 2, params = {}, status) => {
    if (priority < errorPriority) return;
    lastError = Object.assign(appError(code, params), { status });
    errorPriority = priority;
  };
  for (const url of modelUrls(baseUrl)) {
    for (const style of styles) {
      let out;
      try {
        const remaining = deadline - Date.now();
        if (remaining <= 0) throw appError('models_timeout');
        out = await tryFetch(url, { Accept: 'application/json', ...headersOf(apiKey, style) }, Math.min(25000, remaining));
      } catch (e) {
        rememberError(/Timeout|Abort/.test(e.name) || e.code === 'models_timeout' ? 'models_timeout' : 'network',
          2, { reason: String((e.cause && e.cause.message) || e.message || e) });
        if (Date.now() >= deadline) throw appError('models_timeout');
        break; // 网络/超时错误：这个 URL 不用再试另一风格
      }
      if (out.status === 401 || out.status === 403) { rememberError('models_auth_failed', 3, {}, out.status); continue; }
      if (out.status === 404) { rememberError(endpoint === 'anthropic' && /\/v1\/?$/.test(baseUrl) ? 'models_not_found_v1' : 'models_not_found', 1, {}, 404); continue; }
      if (out.status !== 200) { rememberError('models_http_error', 2, { status: out.status }, out.status); break; }
      if (!out.json) { rememberError('models_bad_json', 2, {}, out.status); break; }
      const items = modelItems(out.json);
      const found = items
        .filter((x) => x && typeof x.id === 'string' && MODEL_ID.test(x.id))
        .slice(0, 200)
        .map(fetchedModel);
      if (!found.length) { rememberError('bad_response', 2, {}, out.status); continue; }
      return normalizeEntries(found);
    }
  }
  throw lastError;
}

module.exports = { EFFORTS, inferEfforts, fetchedModel, normalizeEntries, fetchModelList };
