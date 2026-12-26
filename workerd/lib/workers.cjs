'use strict';
// Worker 注册表（协议 10）：Worker → Provider → Model → Effort 四层里最上面那层
// 的唯一事实源。api/store/客户端（App、TUI、CLI）都从这里拿「有哪些 Worker、
// 各支持什么」，不再各自硬编码 claude/codex。
//
// 新增一个 Worker（比如 DeepSeek 的 dsh、Gemini CLI）= 写一个 adapter 文件
// （spawn CLI、把它的输出逐行 JSON.parse 交给 onEvent，返回 {session,text}），
// 再在下面 WORKERS 里注册一条描述。身份声明、模型/强度解析、meta 落库、
// 归一化 text 事件都在 api 层统一做，adapter 只管「怎么跑这个 CLI」。
//
// 描述字段：
//   id         API/库里的 worker 名（小写，[a-z0-9-]）
//   label      人读名（App/TUI 显示）
//   vendor     底层 CLI 出自谁（身份声明用，例如「Anthropic Claude Code CLI」）
//   efforts    支持的思考强度档（空数组 = 不支持强度，客户端隐藏该层）
//   loginCmd   不配 Provider 时 CLI 自身登录的命令（App「CLI 登录」按钮跑它）
//   wireApis   Provider 可选的线协议（null = 不需要选）
//   endpoint   Provider 端点口径（App 表单提示用：anthropic / openai）
//   run(opts)  跑一轮：{prompt, session, env, args, images, image, model, effort, onEvent, onSpawn}
//              images 是本轮图片路径数组（协议 15）；image 是单图旧名，adapter 两个都认
//   inject(p)  激活 Provider → {env, args}（注入给 run）
//   textOf(e)  从一条原始事件里取「到目前为止的全量回复文本」，不是文本事件返回 null
//   stepsOf(e)  归一化工具/思考/正文标记步骤
//   permissionModes 支持的权限模式
//   modelOf(e) 从一条原始事件里取 CLI 自报的实际模型 id（拿不到返回 null）
//   installCmd 可选包的安装命令（不随 runtime 分发的 CLI；App「未安装」引导卡跑它）
//   mcpReady() 可选：本机这个 CLI 现在能不能挂 MCP（缺省=能）。run 的 mcp 入参是本轮启用的
//              MCP 服务器、capsEnv 是 LETOY_WORKER/LETOY_SESSION（协议 13，见 caps.cjs）
const { claudeSteps, codexSteps, dshSteps, agySteps } = require('./steps.cjs');
const { runClaude } = require('./claude.cjs');
const { runCodex, codexLoginModelsInfo, refreshCodexLoginModels } = require('./codex.cjs');
const { appError } = require('./errors.cjs');
const { runDsh, dshMcpReady } = require('./dsh.cjs');
const { runAgy, AGY_MODELS } = require('./agy.cjs');
const { claudeEnv, codexEnv, codexArgs, codexModelCatalog, dshEnv } = require('./provider.cjs');

const joinText = (content) => (Array.isArray(content) ? content : [])
  .filter((b) => b && b.type === 'text').map((b) => b.text).join('');

const WORKERS = [
  {
    id: 'claude',
    label: 'Claude Code',
    vendor: 'Anthropic Claude Code CLI',
    // 注册表档位是「目录没有该模型信息时」的兜底；配了 Provider 拉到目录后按
    // 模型自带的 efforts 算（identity.effortOptions），这里与 CLI 认的档保持一致
    efforts: ['low', 'medium', 'high', 'xhigh', 'max'],
    loginCmd: 'claude',
    wireApis: null,
    endpoint: 'anthropic',
    run: runClaude,
    stepsOf: claudeSteps,
    permissionModes: ['full', 'acceptEdits', 'readonly'],
    inject: (p) => ({ env: claudeEnv(p) }),
    textOf(e) {
      if (e.type === 'assistant') return joinText(e.message && e.message.content);
      if (e.type === 'result' && typeof e.result === 'string' && e.result) return e.result;
      return null;
    },
    // stream-json 首个事件 system/init 带 model（CLI 实际请求的模型 id）
    modelOf: (e) => (e.type === 'system' && e.subtype === 'init' && typeof e.model === 'string' ? e.model : null),
  },
  {
    id: 'codex',
    label: 'Codex',
    vendor: 'OpenAI Codex CLI',
    efforts: ['low', 'medium', 'high', 'xhigh'],
    loginCmd: 'codex login',
    // 新版 codex CLI 移除了 wire_api="chat"（openai/codex discussions/7782），只认 responses
    wireApis: ['responses'],
    endpoint: 'openai',
    run: runCodex,
    stepsOf: codexSteps,
    permissionModes: ['full', 'readonly'],
    inject: (p) => ({ env: codexEnv(p), args: codexArgs(p), modelCatalog: codexModelCatalog(p) }),
    textOf(e) {
      if (['item.started', 'item.updated', 'item.completed'].includes(e.type)
        && e.item && e.item.type === 'agent_message') return e.item.text || '';
      return null;
    },
    // codex exec --json 的事件不带模型名（实测 thread/turn/item 都没有）
    modelOf: (e) => (typeof e.model === 'string' && e.model ? e.model : null),
  },
  {
    id: 'dsh',
    label: 'DeepSeek dsh',
    vendor: 'DeepSeek Harness (dsh) CLI',
    // deepseek 路由认 off/low/high/max（dsh-llm-deepseek）；off 不进兜底档——
    // 编码 agent 关思考意义不大，且与目录家族推断（models.cjs）保持同一组
    efforts: ['low', 'high', 'max'],
    // 不配 Provider 时：login.sh 把 DeepSeek API Key 写进 dsh 自己的 $DSH_HOME/.env
    // （headless 的官方凭据回落位），等价于「CLI 自身登录」
    loginCmd: 'sh /workerd/dsh/login.sh',
    installCmd: 'sh /workerd/dsh/install.sh',
    mcpReady: dshMcpReady,
    wireApis: null,
    // deepseek-official 路由走 Anthropic Messages（https://api.deepseek.com/anthropic）
    endpoint: 'anthropic',
    run: runDsh,
    stepsOf: dshSteps,
    permissionModes: ['full', 'readonly'],
    inject: (p) => ({ env: dshEnv(p) }),
    textOf(e) {
      if ((e.type === 'text' || e.type === 'final') && typeof e.text === 'string') return e.text;
      return null;
    },
    // headless 事件不带模型；adapter 在 session 事件上补本轮实际请求的模型 id
    modelOf: (e) => (e.type === 'session' && typeof e.model === 'string' && e.model ? e.model : null),
  },
  {
    id: 'agy',
    label: 'Antigravity',
    vendor: 'Google Antigravity CLI (agy)',
    efforts: ['low', 'medium', 'high', 'xhigh'],
    loginCmd: 'AGY_CLI_DISABLE_AUTO_UPDATE=true agy',
    wireApis: null,
    endpoint: null,
    supportsProvider: false,
    models: AGY_MODELS,
    run: runAgy,
    stepsOf: agySteps,
    permissionModes: ['full', 'acceptEdits', 'readonly'],
    inject: () => ({}),
    textOf(e) {
      if (e.event === 'step_update' && e.step_update && e.step_update.step_type === 'agent_response'
        && typeof e.step_update.text_delta === 'string' && e.step_update.text_delta) {
        return e.step_update.text_delta;
      }
      if (e.event === 'result' && e.result && e.result.status === 'SUCCESS'
        && typeof e.result.response === 'string' && e.result.response) {
        return e.result.response;
      }
      return null;
    },
    modelOf: (e) => (e.event === 'init' && e.init && typeof e.init.model === 'string' && e.init.model ? e.init.model : null),
  },
];

const STATIC_WORKER_MODELS = new Map(WORKERS
  .filter((w) => Object.prototype.hasOwnProperty.call(w, 'models'))
  .map((w) => [w.id, w.models]));

// Codex 登录模型目录来自 CLI 本机缓存，随文件变化；给没有静态 models 的 Worker 挂成
// 动态 getter，这样 effortOptions()/校验与 /workers 视图读取的是同一份目录。
for (const w of WORKERS) {
  if (!STATIC_WORKER_MODELS.has(w.id)) {
    Object.defineProperty(w, 'models', { get() { return loginModels(w); }, configurable: true });
  }
}

const byId = new Map(WORKERS.map((w) => [w.id, w]));

/** 查描述；未知 worker 返回 null（调用方回 400 bad_worker） */
function getWorker(id) {
  return typeof id === 'string' ? byId.get(id) || null : null;
}

/** CLI 自身登录也是内置 Provider：模型目录取 Worker 自带（agy）或 CLI 本机缓存（Codex）。
 *  返回目录与拉取时间（静态目录时间为 0）。 */
function loginModelsInfo(w) {
  if (w.id === 'codex') return codexLoginModelsInfo();
  return { models: STATIC_WORKER_MODELS.get(w.id) || [], fetchedAt: 0 };
}

function loginModels(w) {
  return loginModelsInfo(w).models;
}

/** 登录 Provider 是否支持主动拉取模型目录（目前 Codex 通过 CLI 刷新本机缓存）。 */
function loginFetchable(w) {
  return w.id === 'codex';
}

/** 刷新登录 Provider 的模型目录。不支持的 Worker 抛 login_models_unsupported。 */
async function refreshLoginModels(w) {
  if (w.id === 'codex') return refreshCodexLoginModels();
  throw appError('login_models_unsupported');
}

/** 对外视图（/hello、/workers 用）：只给客户端要的字段，不带函数 */
function publicWorker(w) {
  const models = loginModels(w);
  return {
    id: w.id, label: w.label, vendor: w.vendor, efforts: w.efforts.slice(),
    permissionModes: w.permissionModes.slice(),
    loginCmd: w.loginCmd, wireApis: w.wireApis ? w.wireApis.slice() : null, endpoint: w.endpoint,
    supportsProvider: w.supportsProvider !== false,
    ...(models.length ? { models } : {}),
    ...(w.installCmd ? { installCmd: w.installCmd } : {}),
  };
}

module.exports = { WORKERS, getWorker, publicWorker, loginModels, loginModelsInfo, loginFetchable, refreshLoginModels };
