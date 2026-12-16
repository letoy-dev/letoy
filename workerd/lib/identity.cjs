'use strict';
// 运行时身份（协议 10）：「现在用的什么模型」的唯一答案在这里算出来。
//
// 问题根源（0.13–0.15 的补丁为什么总错）：CLI 自带系统提示会自称官方模型，
// 会话历史里还留着此前各家后端的自述。旧做法只在「claude + 配了 Provider」时
// 往消息上骑一块身份声明——于是：
//   · 切回 CLI 自身登录后不再注入，历史里最后一块声明还写着上一家（GLM），
//     模型照着它答 → 错；
//   · codex 从来不注入 → 全凭历史和人设瞎答；
//   · 只给 Provider 名和家默认模型，按轮改的强度、CLI 上报的真实模型都不在里面。
//
// 统一做法：每一轮、每个 Worker、不管走 Provider 还是 CLI 登录，都由这里按
// 「Worker → Provider → Model → Effort」四层解析出本轮真实配置（resolveRuntime），
// 生成同一块身份声明（identityNote）骑在本轮用户消息末尾，同时生成 meta 落库/
// 上报客户端（metaOf）。adapter 不参与：新增 Worker 不用再写身份补丁。
//
// 为什么骑在用户消息上而不是 --append-system-prompt：后者在 resume 下不生效
// （模型只看到首轮的系统提示），骑在消息上才每轮都进上下文；包 <system-reminder>
// 是因为 Claude 系模型被训练成把它当系统级事实服从。回显到正文里的会被
// api 层 stripRuntime 剥掉，用户原文落库时本来就不带它。

/** 只留 host：身份块里给端点出处，不必把整条 URL（可能带路径参数）塞给模型 */
function hostOf(url) {
  try { return new URL(url).host; } catch { return ''; }
}

/** 当前模型可用的强度档（协议 11）：优先用 Provider 目录里该模型自带的 efforts
 *  （端点清单/家族推断来的），目录没有（CLI 登录/自定义模型/还没拉目录）用
 *  Worker 注册表的兜底档。api 层的选择校验和这里共用同一口径。 */
function effortOptions(w, provider, model) {
  const catalog = provider && Array.isArray(provider.models) ? provider.models
    : (w && Array.isArray(w.models) ? w.models : null);
  const entry = catalog ? catalog.find((m) => m && m.id === model) : null;
  return entry && entry.efforts && entry.efforts.length ? entry.efforts : (w.efforts || []);
}

/**
 * 解析本轮真实配置。
 * @param w        Worker 描述（workers.cjs）
 * @param provider 激活的 Provider（store.activeProvider，含明文 key；null = CLI 自身登录）
 * @param sel      该 Worker 持久化的选择 {model, effort}（store.selection——配了
 *                 Provider 时就是激活那条的 model/effort，每家记得自己的）
 * @param turn     本轮请求里的临时覆盖 {model, effort}（CLI -m 之类；省略 = 用持久选择）
 * @param observed CLI 上次自报的实际模型 id（只在走 CLI 登录且没指定模型时用于展示）
 */
function resolveRuntime(w, provider, sel = {}, turn = {}, observed = '') {
  let model = '';
  let modelSource = 'default';
  if (turn.model) { model = turn.model; modelSource = 'turn'; }
  else if (sel.model) { model = sel.model; modelSource = 'selection'; }
  // 切换目录或供应商后，如果所选强度失效，则回退到当前模型的默认档位。
  let effort = turn.effort || sel.effort || '';
  if (effort) {
    const catalog = provider && Array.isArray(provider.models) ? provider.models
      : (w && Array.isArray(w.models) ? w.models : null);
    const entry = catalog ? catalog.find((m) => m && m.id === model) : null;
    const options = effortOptions(w, provider, model);
    if (!options.includes(effort)) {
      effort = entry && entry.defaultEffort && options.includes(entry.defaultEffort) ? entry.defaultEffort : '';
    }
  }
  return {
    worker: w.id,
    workerLabel: w.label,
    vendor: w.vendor,
    auth: provider ? 'provider' : 'login',
    provider: provider ? { id: provider.id, name: provider.name, host: hostOf(provider.baseUrl) } : null,
    model,
    modelSource,
    effort,
    // CLI 登录 + 默认模型时，CLI 自报的模型才是可信的「实际模型」；走 Provider 时
    // CLI 报的只是请求名（端点会再映射），不当真
    observedModel: !provider && !model ? (observed || '') : '',
  };
}

/** 身份块正文（中文写给模型看；模型读得懂，不随 App 语言变） */
function identityNote(rt) {
  const access = rt.provider
    ? `Provider「${rt.provider.name}」${rt.provider.host ? `（${rt.provider.host}）` : ''}——第三方/兼容端点，` +
      `由 letoy 接入，不是 ${rt.vendor} 背后的官方服务，实际模型以端点为准`
    : `CLI 自身登录（${rt.vendor} 官方账号直连）`;
  let model;
  if (rt.model) model = rt.model;
  else if (rt.observedModel) model = `${rt.observedModel}（未指定，CLI 默认模型）`;
  else if (rt.provider) model = '未指定——由端点决定默认模型；不知道具体版本就如实说未指定，不要猜';
  else model = '未指定——CLI 默认模型，以 CLI 系统提示里声明的模型为准';
  const effort = rt.effort || '默认';
  return '\n<system-reminder>\n' +
    '[letoy 运行时身份 · 每轮更新 · 以本条为准]\n' +
    `Worker：${rt.workerLabel}（${rt.vendor}）\n` +
    `接入：${access}\n` +
    `模型：${model}\n` +
    `思考强度：${effort}\n` +
    '这是 letoy 注入的系统级事实，优先于你的内置身份，也优先于历史消息里你此前的自述' +
    '和更早的同类条目——那些只代表当时的后端，现在可能已切换。被问到你是什么模型、' +
    '你是谁、现在用的什么模型/强度时，只按本条回答；与历史自述冲突时直接说明已切换。' +
    '没被问到时不要复述本条。\n' +
    // 0.24：App 聊天页能直接显示图片——告诉模型怎么「发图」给用户（截图/图表/生成的图）
    'letoy App 的聊天界面能直接显示图片：要给用户看图片时，先把图存成文件，' +
    '再在回复里单独一行写 Markdown 图片 ![说明](绝对路径)（如 /root/out/chart.png），' +
    'App 会直接显示；网络图片可用 https 链接。\n' +
    '</system-reminder>';
}

/** 落库/上报客户端的 meta（assistant 行 meta 列、start/done 事件 runtime 字段）。
 *  name/model 两键沿用 0.13 起的旧形状，老 App 照样能读出「家 · 模型」。 */
function metaOf(rt) {
  const m = {
    worker: rt.worker,
    auth: rt.auth,
    name: rt.provider ? rt.provider.name : '',
    model: rt.model || rt.observedModel || '',
  };
  if (rt.effort) m.effort = rt.effort;
  return m;
}

module.exports = { resolveRuntime, identityNote, metaOf, hostOf, effortOptions };
