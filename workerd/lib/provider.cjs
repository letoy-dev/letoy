'use strict';
// Provider 注入（v3 口径：一个 Provider = 一条认证）。激活的 Provider 把
// base_url/api_key/model 翻译成各 Worker 自己的环境变量/CLI 参数；没配 Provider 时
// 一概不注入，CLI 走自身登录（claude OAuth / codex ChatGPT），两条路互不干扰。

const CODEX_PROVIDER_ID = 'letoy'; // codex config.toml 里的 model_provider 键，固定即可
const CODEX_KEY_ENV = 'LETOY_CODEX_KEY'; // codex env_key 指到的变量名，spawn 时注入

/** Claude Code 自己拼 /v1/messages，保留代理前缀并去掉误填的 API 后缀。 */
function claudeBaseUrl(baseUrl) {
  try {
    const url = new URL(baseUrl);
    url.pathname = url.pathname.replace(/\/+$/, '').replace(/\/v1(?:\/messages)?$/, '');
    return url.toString().replace(/\/$/, '');
  } catch { return baseUrl; }
}

/** GLM 官方 Responses 使用专用 /api/v1；仅纠正同站点的已知旧路径。 */
function codexBaseUrl(baseUrl) {
  try {
    const url = new URL(baseUrl);
    url.pathname = url.pathname.replace(/\/+$/, '')
      .replace(/\/(?:responses|chat\/completions)$/, '');
    if (['open.bigmodel.cn', 'api.z.ai'].includes(url.hostname)
      && /^\/api\/(?:anthropic(?:\/v1)?|(?:coding\/)?paas\/v4)$/.test(url.pathname)) {
      url.pathname = '/api/v1';
    }
    return url.toString().replace(/\/$/, '');
  } catch { return baseUrl; } // 字段校验交给 API；保留旧客户端兼容性
}

/** GLM 的 Codex 原生元数据：CLI 不能只靠 /models 里的模型名判断工具/推理能力。
 * 只声明当前选择，不写用户 ~/.codex/models.json，不替用户换模型。 */
function codexModelCatalog(p) {
  if (!/(^|\/)glm-/i.test(p.model || '')) return null;
  const entry = (p.models || []).find((m) => m.id === p.model);
  const efforts = entry?.efforts?.length ? entry.efforts : ['low', 'high', 'max'];
  const context = /(^|\/)glm-5\.3$/.test(p.model) ? 1048576 : 128000;
  return { models: [{
    slug: p.model, display_name: p.model, description: 'GLM via letoy',
    default_reasoning_level: entry?.defaultEffort || 'high',
    supported_reasoning_levels: efforts.map((effort) => ({ effort, description: effort })),
    shell_type: 'shell_command', visibility: 'list', supported_in_api: true, priority: 0,
    base_instructions: '', supports_reasoning_summaries: true, default_reasoning_summary: 'none',
    support_verbosity: false, apply_patch_tool_type: 'freeform',
    truncation_policy: { mode: 'bytes', limit: 10000 },
    context_window: context, max_context_window: context, effective_context_window_percent: 95,
    supports_parallel_tool_calls: true, experimental_supported_tools: [], input_modalities: ['text'],
  }] };
}

/** TOML 双引号字符串（codex -c 的 value 按 TOML 解析，转义反斜杠和引号） */
function tomlStr(s) {
  return '"' + String(s).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"';
}

/** claude：全部走环境变量（Claude Code 原生支持，不动配置文件） */
function claudeEnv(p) {
  const env = {
    ANTHROPIC_BASE_URL: claudeBaseUrl(p.baseUrl),
    ANTHROPIC_AUTH_TOKEN: p.apiKey,
  };
  if (p.model) env.ANTHROPIC_MODEL = p.model;
  return env;
}

/** dsh：deepseek-official 路由（Anthropic Messages）认 DEEPSEEK_API_KEY/DEEPSEEK_BASE_URL；
 *  模型不走环境变量（adapter 每轮 patch 指定）。baseUrl 规整同 claude：dsh 自己拼
 *  /v1/messages，误填的 /v1、/v1/messages 去掉，代理前缀保留。 */
function dshEnv(p) {
  return { DEEPSEEK_API_KEY: p.apiKey, DEEPSEEK_BASE_URL: claudeBaseUrl(p.baseUrl) };
}

/** codex：密钥走 env_key 指名的环境变量 */
function codexEnv(p) {
  return { [CODEX_KEY_ENV]: p.apiKey };
}

/** codex：`codex exec -c k=v` 覆盖 config.toml（不写盘，每轮拼参数） */
function codexArgs(p) {
  const k = CODEX_PROVIDER_ID;
  // 新版 codex CLI 只认 responses（chat 已移除，给了直接拒载 config）；库里的老 chat
  // 值一般已被 store 迁移/api 吸附成 responses，这里兜底再压一次
  const wireApi = 'responses';
  const args = [
    '-c', `model_provider=${tomlStr(k)}`,
    '-c', `model_providers.${k}.name=${tomlStr(p.name || k)}`,
    '-c', `model_providers.${k}.base_url=${tomlStr(codexBaseUrl(p.baseUrl))}`,
    '-c', `model_providers.${k}.env_key=${tomlStr(CODEX_KEY_ENV)}`,
    '-c', `model_providers.${k}.wire_api=${tomlStr(wireApi)}`,
    '-c', `model_providers.${k}.requires_openai_auth=false`,
    '-c', `model_providers.${k}.supports_websockets=false`,
    '-c', `model_providers.${k}.request_max_retries=1`,
    '-c', `model_providers.${k}.stream_max_retries=1`,
    '-c', `model_providers.${k}.stream_idle_timeout_ms=60000`,
  ];
  if (/(^|\/)glm-/i.test(p.model || '')) args.push('-c', 'model_reasoning_summary="none"',
    '-c', 'web_search="disabled"');
  if (p.model) args.push('-c', `model=${tomlStr(p.model)}`);
  return args;
}

module.exports = { claudeEnv, claudeBaseUrl, dshEnv, codexEnv, codexArgs, codexBaseUrl, codexModelCatalog,
  tomlStr, CODEX_PROVIDER_ID, CODEX_KEY_ENV };
