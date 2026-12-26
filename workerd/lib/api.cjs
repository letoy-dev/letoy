'use strict';
// workerd API 层：HTTP/1.1 over UDS。
// 客户端连接后先通过 /hello 交换协议版本和支持的功能。
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const { WORKERS, getWorker, publicWorker, loginModelsInfo, loginFetchable, refreshLoginModels } = require('./workers.cjs');
const { resolveRuntime, identityNote, metaOf, effortOptions } = require('./identity.cjs');
const { createAuth } = require('./auth.cjs');
const { createLogin } = require('./login.cjs');
const { createTurn } = require('./steps.cjs');
const { errorInfo, errorResponse, appError } = require('./errors.cjs');
const { fetchModelList } = require('./models.cjs');
const { createCaps } = require('./caps.cjs');
const { createModules, modulesRoute } = require('./modules.cjs');

/** 一句话生成模块/材料：直接调当前 Worker 的 Provider（OpenAI 兼容 chat/completions） */
async function generateFromProvider(store, worker, kind, prompt, catalog = '', providerId = null) {
  const p = (providerId && store.providerById(providerId))
    || store.activeProvider(worker)
    || store.activeProvider('dsh') || store.activeProvider('claude') || store.activeProvider('codex');
  if (!p || !p.baseUrl || !p.apiKey) throw new Error('no_provider');
  const sys = kind === 'material'
    ? '你是 letoy 的材料生成器。只输出 JSON：{"name":"...","install":"sh 安装脚本","check":"sh 检查脚本","uninstall":"sh 卸载脚本","env":{"KEY":"VALUE"}}。install/check 必须非空；env 可为空对象。不要输出解释。'
    : '你是 letoy 的模块生成器。只输出 JSON：{"name":"...","tagline":"一句话","prompt":"给 AI 的详细提示词","requires":["材料id"],"permissions":[],"verify":"sh 检查命令","safety":["..."]}。permissions 只能取 screen.read,input.tap,network,files.read,files.write,shell；requires 只能从给定材料里选；verify 可为空字符串。不要输出解释。';
  const mats = kind === 'module' ? catalog : '';
  // 去掉 anthropic 兼容前缀，回到 OpenAI 兼容根路径
  const base = String(p.baseUrl).replace(/\/+$/, '')
    .replace(/\/(anthropic|v1)(\/.*)?$/, '');
  const payload = JSON.stringify({
    model: p.model,
    messages: [
      { role: 'system', content: sys + (mats ? `\n可用材料：${mats}` : '') },
      { role: 'user', content: String(prompt || '').slice(0, 2000) },
    ],
    temperature: 0.3,
    response_format: { type: 'json_object' },
  });
  const post = (url) => fetch(url, {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: `Bearer ${p.apiKey}` },
    body: payload,
    signal: AbortSignal.timeout(30_000),
  });
  let r = await post(`${base}/v1/chat/completions`);
  if (r.status === 404) r = await post(`${base}/chat/completions`);
  if (!r.ok) throw new Error(`provider ${r.status}`);
  if (Number(r.headers.get('content-length') || 0) > 4 * 1024 * 1024) throw new Error('provider_too_large');
  const j = await r.json();
  const txt = j.choices?.[0]?.message?.content || '';
  return JSON.parse(String(txt).replace(/^```json\s*/i, '').replace(/```$/, '').trim());
}

const phone = require('./phone.cjs');
const { createQuota, tokensOf } = require('./quota.cjs');

// 8 = /sessions 分页(total) + context-reset 事件；9 = 概念统一 engine→worker（字段/参数/错误码全链改名）；
// 10 = Worker 注册表 + 四层选择落库（GET /workers、POST /workers/<id>/selection）+ 统一运行时身份
//      （每轮每 Worker 都注入、start/done 带 runtime）+ 归一化 letoy/text 事件
// 11 = 模型/强度归属各 Provider（providers.model/effort，每家记得自己的选择）+ 结构化模型目录
//      （models=[{id,name,efforts,defaultEffort}]，随端点拉取）+ POST /providers/<id>/fetch-models
//      （用 baseUrl+key 问端点要清单，强度档位从此跟着模型走）
// 12 = steps/status 落库 + 权限选择 + 会话 cwd + retry + projects
// 13 = 能力管理（/caps：MCP 服务器、Skills）+ 共享记忆（/memory），按轮注入各 Worker
//      （docs/capabilities-memory.md）；事件 caps.changed / memory.changed
// 14 = Provider 余量（GET /quota[?refresh=1&key=]，docs/provider-quota.md）；事件 quota.changed；
//      assistant 行 meta 多记 providerId / tokens（本机统计用）
// 15 = 多图输入；16 = 跨客户端 OTA 停服前检查
const PROTO = 16;
/** 一条消息最多带几张图（协议 15；App 选图器用同一上限） */
const MAX_IMAGES = 9;

// 身份块（<system-reminder>，见 chat()）万一被模型回显：落库/展示前剥掉。
// 只认带 letoy 标记的，别误伤 CLI 自己注的 system-reminder。
const stripRuntime = (s) => String(s || '')
  .replace(/\n?(?:<letoy-runtime>[\s\S]*?<\/letoy-runtime>|<system-reminder>\s*\[letoy[\s\S]*?<\/system-reminder>)/g, '')
  .trimEnd();

function createApiServer(state) {
  state.store.reconcileInflight();
  // 同一 letoy 会话同时只允许一轮在跑：App/CLI 双客户端接管不打架，
  // 后来的 409。重启后由 store 对账中断轮并清理持久化的进程组。
  // inflight：session → 杀子进程的闭包（spawn 前先占位，/stop 打断用）。
  const inflight = new Map();
  const turns = new Map();
  // 被用户主动停掉的轮（catch 分支据此区分「被打断」和「真出错」）
  const stopping = new Set();
  // /events 订阅者（TUI/App 第二客户端）：写入函数集合，断了自动摘除
  const subscribers = new Set();
  const broadcast = (obj) => {
    for (const write of [...subscribers]) {
      try { write(obj); } catch { subscribers.delete(write); }
    }
  };
  // CLI 自报的实际模型（worker|providerId → model id）：走 CLI 登录又没指定模型时，
  // 「现在什么模型」只有 CLI 自己知道（claude 的 system/init 带 model）。内存态即可，
  // 重启后第一轮再观测一次。
  const observed = new Map();
  const auth = createAuth(broadcast);
  const login = createLogin({ auth, notify: broadcast, stateDir: state.stateDir,
    ...state.loginOptions,
    select: (worker) => updateSelection(null, null, worker, state.store, (status, body) => {
      if (status !== 200) throw appError(body.code || body.error, body.params);
    }, broadcast, observed, { providerId: null }),
  });
  // 能力管理（协议 13）：没给 stateDir 的（老测试夹具）不开，路由回 503
  const caps = state.caps !== undefined ? state.caps : state.stateDir ? createCaps({
    stateDir: state.stateDir,
    knownWorkers: () => WORKERS.map((w) => w.id),
    support: (id) => {
      const w = getWorker(id);
      if (!w || !w.mcpReady || w.mcpReady()) return { mcp: true };
      return { mcp: false, installCmd: w.installCmd || '' };
    },
  }) : null;
  // 模块：文本定义 + 启用状态，落在 stateDir；材料状态由各 check 命令现查
  const modules = state.modules !== undefined ? state.modules
    : state.stateDir ? createModules({ stateDir: state.stateDir }) : null;
  // 每个会话上次成功注入的能力说明版本（内存态：重启后每会话多注入一次，可接受）
  const capsSent = new Map();
  // 余量（协议 14）：测试夹具可注 state.quota（null = 关）
  const quota = state.quota !== undefined ? state.quota
    : createQuota({ store: state.store, notify: broadcast, stateDir: state.stateDir });
  const update = { until: 0 };
  const ctx = { update, turns, inflight, stopping, broadcast, observed, auth, caps, capsSent, quota, modules };
  return http.createServer((req, res) => {
    const url = new URL(req.url, 'http://workerd');
    const send = (code, obj) => {
      if (res.writableEnded) return;
      const body = JSON.stringify(errorResponse(obj));
      res.writeHead(code, {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(body),
      });
      res.end(body);
    };
    // Atomically reserve a short quiet window before Android stops this daemon.
    // A failed updater must not leave future clients blocked indefinitely.
    if (req.method === 'POST' && url.pathname === '/runtime/prepare-update') {
      req.resume();
      if (inflight.size) return send(409, { error: 'session_busy' });
      update.until = performance.now() + 30_000;
      return send(200, { ready: true });
    }
    if (req.method === 'GET' && url.pathname === '/health') {
      // 健康检查返回活体指标（App 主页轮询、CLI 都用）
      const s = state.store.stats ? state.store.stats() : { sessions: 0, dbBytes: 0 };
      const pty = state.ptyStats ? state.ptyStats() : { sessions: 0 };
      return send(200, {
        ok: true,
        workerd: state.version,
        uptimeMs: state.startedAt ? Date.now() - state.startedAt : null,
        sessions: s.sessions,
        dbBytes: s.dbBytes,
        ptySessions: pty.sessions,
      });
    }
    if (req.method === 'GET' && url.pathname === '/hello') {
      return send(200, { proto: PROTO, workerd: state.version, node: state.node, features: ['login', 'steps', 'status', 'permission', 'cwd', 'retry', ...(caps ? ['caps', 'memory'] : []), 'phone', ...(quota ? ['quota'] : []), 'images'], workers: WORKERS.map((w) => w.id) });
    }
    if (req.method === 'GET' && url.pathname === '/events') {
      // 事件流（PROTO 7+）：ndjson 长连接，同 /chat 一样不用 chunked（EOF 定界）。
      // 事件形状：hello（含在跑轮快照）→ chat.start/chat.event/chat.done/chat.error/
      // chat.stopped/chat.context-reset（session 维度）→ providers.changed。TUI 靠它实时跟随 App 发起的轮。
      res.useChunkedEncodingByDefault = false;
      res.writeHead(200, { 'Content-Type': 'application/x-ndjson' });
      let closed = false;
      let hb = null;
      const drop = () => { closed = true; if (hb) { clearInterval(hb); hb = null; } subscribers.delete(write); };
      const write = (obj) => {
        if (closed) return;
        try { res.write(JSON.stringify(obj) + '\n'); }
        catch { drop(); }
      };
      res.on('close', drop);
      res.on('error', drop);
      write({
        type: 'hello', proto: PROTO, workerd: state.version,
        inflight: [...inflight.keys()].map((session) => ({ session, steps: turns.get(session)?.toJSON() || [], text: turns.get(session)?.text() || '' })),
        logins: login.active(),
      });
      if (!closed) {
        subscribers.add(write);
        hb = setInterval(() => write({ type: 'ping' }), 60_000);
        if (hb.unref) hb.unref();
      }
      return;
    }
    if (url.pathname.startsWith('/login/')) {
      const action = url.pathname.slice(7);
      const reply = ({ status, body }) => send(status, body);
      const failed = (e) => send(500, { error: 'login_failed', params: { reason: String(e.message || e) } });
      if (action === 'status' && req.method === 'GET') {
        return login.status({ id: url.searchParams.get('id'), worker: url.searchParams.get('worker') },
          Math.max(0, Number(url.searchParams.get('wait')) || 0)).then(reply).catch(failed);
      }
      if (['start', 'input', 'cancel', 'logout'].includes(action) && req.method === 'POST') {
        return readJson(req, res, send).then(async (body) => {
          if (!body || typeof body !== 'object' || Array.isArray(body)) return send(400, { error: 'bad_json' });
          reply(await login[action](body));
        }).catch(failed);
      }
      return send(405, { error: 'method_not_allowed' });
    }
    if (req.method === 'POST' && url.pathname === '/stop') {
      // 打断在跑的一轮（自己的或别的客户端发起的都行）：杀子进程，
      // catch 分支按 stopping 标记走「已停」路径（落已有的 partial，不落错误文案）。
      return readJson(req, res, send).then((body) => {
        if (!body) return;
        const id = typeof body.session === 'string' ? body.session : '';
        const kill = inflight.get(id);
        if (!kill) return send(200, { ok: true, stopped: false });
        stopping.add(id);
        try { kill(); } catch {}
        return send(200, { ok: true, stopped: true });
      });
    }
    if (url.pathname === '/projects') return projects(req, res, state.store, send);
    if (url.pathname === '/quota') {
      if (!quota) return send(503, { error: 'quota_unavailable' });
      if (req.method !== 'GET') return send(405, { error: 'method_not_allowed' });
      return quota.list({ refresh: url.searchParams.get('refresh') === '1', key: url.searchParams.get('key') || null })
        .then((items) => send(200, { items }))
        .catch((e) => send(500, { error: 'internal_error', ...errorInfo('internal_error', { reason: String(e.message || e) }) }));
    }
    if (url.pathname === '/caps' || url.pathname.startsWith('/caps/')
      || url.pathname === '/memory' || url.pathname.startsWith('/memory/')) {
      if (!caps) return send(503, { error: 'caps_unavailable' });
      return capsRoute(req, res, url, caps, send, broadcast);
    }
    if (url.pathname === '/modules/generate') {
      if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
      return readJson(req, res, send).then(async (body) => {
        if (!body) return;
        try {
          const kind = body.kind === 'material' ? 'material' : 'module';
          const catalog = kind === 'module'
            ? modules.list().materials.map((m) => `${m.id}(${m.name})`).join('、') : '';
          const worker = body.worker || 'dsh';
          const out = await generateFromProvider(state.store, worker, kind, body.prompt, catalog, body.providerId);
          // AI 生成的 verify 不直接执行：避免模型输出 `curl|sh` 在启用时以 root 跑
          if (kind === 'module' && out && typeof out === 'object') out.verify = '';
          // 材料安装脚本 = root shell，AI 生成一律先 draft 给用户审阅，不直接落库
          if (kind === 'material' || body.draft === true) return send(200, { draft: out });
          const r = modules.create(out); // kind=material 上一行已经强制走 draft
          return send(r.error ? 400 : 200, { ...r, usedProvider: body.providerId || null, usedWorker: worker });
        } catch (e) {
          return send(400, { error: 'generate_failed', params: { reason: String(e.message || e).slice(0, 200) } });
        }
      });
    }
    if (url.pathname === '/modules' || url.pathname.startsWith('/modules/')) {
      if (!modules) return send(503, { error: 'modules_unavailable' });
      return modulesRoute(req, res, url, modules, send);
    }
    if (url.pathname === '/sessions/import') {
      if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
      return importSessions(req, res, state.store, send, broadcast);
    }
    if (url.pathname === '/sessions') {
      if (req.method === 'GET') return listSessions(url, state.store, send);
      if (req.method === 'POST') return createSession(req, res, state.store, send);
      return send(405, { error: 'method_not_allowed' });
    }
    const m = url.pathname.match(/^\/sessions\/([0-9a-f-]{36})$/);
    if (m) {
      const id = m[1];
      if (req.method === 'GET') return sessionDetail(id, state.store, send);
      if (req.method === 'PATCH') return renameSession(req, res, id, state.store, send, broadcast);
      if (req.method === 'DELETE') return deleteSession(id, state.store, send, inflight, modules);
      return send(405, { error: 'method_not_allowed' });
    }
    if (url.pathname === '/workers') {
      if (req.method === 'GET') return listWorkers(state.store, send, observed, auth, url.searchParams.get('probe') === '1');
      return send(405, { error: 'method_not_allowed' });
    }
    const wsel = url.pathname.match(/^\/workers\/([a-z0-9-]{1,32})\/selection$/);
    if (wsel) {
      if (req.method === 'POST') return updateSelection(req, res, wsel[1], state.store, send, broadcast, observed);
      return send(405, { error: 'method_not_allowed' });
    }
    const wfetch = url.pathname.match(/^\/workers\/([a-z0-9-]{1,32})\/fetch-models$/);
    if (wfetch) {
      if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
      return fetchLoginModels(wfetch[1], state.store, send, broadcast, observed);
    }
    if (url.pathname === '/providers') {
      if (req.method === 'GET') return listProviders(state.store, send);
      if (req.method === 'POST') return createProvider(req, res, state.store, send, broadcast, observed);
      return send(405, { error: 'method_not_allowed' });
    }
    const p = url.pathname.match(/^\/providers\/([0-9a-f-]{36})(\/(de)?activate|\/fetch-models)?$/);
    if (p) {
      const id = p[1];
      if (p[2] === '/fetch-models') {
        if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
        return fetchProviderModels(state.store, id, send, broadcast);
      }
      if (p[2]) {
        if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
        return mutateProvider(
          state.store, send,
          p[3] ? ((s) => s.deactivateProvider(id)) : ((s) => s.activateProvider(id)),
          broadcast, observed,
        );
      }
      if (req.method === 'POST' || req.method === 'PUT') return updateProvider(req, res, id, state.store, send, broadcast);
      if (req.method === 'DELETE') return mutateProvider(state.store, send, (s) => s.deleteProvider(id), broadcast, observed);
      return send(405, { error: 'method_not_allowed' });
    }
    if (req.method === 'POST' && url.pathname === '/chat') {
      return chat(req, res, state.store, send, ctx);
    }
    return send(404, { error: 'not_found' });
  });
}

/** 合法 worker 名 → 原样返回；未注册的 → null（各路由回 400 bad_worker） */
function workerOf(v) {
  const w = getWorker(v);
  return w ? w.id : null;
}

const observedKey = (worker, providerId) => `${worker}|${providerId || ''}`;

/** 一个 Worker 的四层视图：Worker 描述 + 当前 Provider（未配第三方时为内置 loginProvider）+ 持久的
 *  模型/强度选择（协议 11 起读激活 Provider 自己的）+ 解析后的「下一轮实际会用」
 *  （App 胶囊/TUI 状态栏直接显示它）。 */
function workerView(w, store, observed) {
  const provider = store.activeProvider(w.id);
  let sel = store.selection(w.id);
  // 旧 agy 选择可能还是带 effort 后缀的别名（gemini-4-neon-high）。新 UI 只列
  // 基础模型，读取时迁移一次，避免设置页把它显示成“自定义模型”。
  if (w.id === 'agy' && /-(low|medium|high|xhigh)$/.test(sel.model)) {
    sel = store.setSelection(w.id, { model: sel.model.replace(/-(low|medium|high|xhigh)$/, '') });
  }
  const rt = resolveRuntime(w, provider, sel, {}, observed.get(observedKey(w.id, provider && provider.id)));
  const pub = provider ? store.listProviders().find((p) => p.id === provider.id) : null;
  // CLI 自身登录本身也是一种 Provider：始终给出内置登录 Provider 自己的模型/强度选择
  // （存在 worker_prefs，与各 API Provider 各记各的），但当前激活的是 API Provider 时
  // provider 仍指向它；没有激活的 API Provider 时 provider 就是内置登录 Provider。
  const loginSel = store.loginSelection(w.id);
  const loginRt = resolveRuntime(w, null, loginSel, {}, observed.get(observedKey(w.id, null)));
  const loginCatalog = loginModelsInfo(w);
  const loginProvider = {
    id: null,
    kind: 'login',
    name: 'CLI 登录',
    model: loginSel.model,
    observedModel: loginRt.observedModel || '',
    effort: loginRt.effort || '',
    models: loginCatalog.models,
    modelsFetchedAt: loginCatalog.fetchedAt,
    fetchable: loginFetchable(w),
  };
  return {
    ...publicWorker(w),
    selection: { providerId: provider ? provider.id : null, model: sel.model, effort: sel.effort, permissionMode: store.permissionMode(w.id) },
    provider: pub
      ? { id: pub.id, name: pub.name, model: pub.model, effort: pub.effort,
          models: pub.models, modelsFetchedAt: pub.modelsFetchedAt }
      : loginProvider,
    loginProvider,
    effective: metaOf(rt),
  };
}

async function listWorkers(store, send, observed, auth, force) {
  try {
    const workers = await Promise.all(WORKERS.map(async (w) => ({
      ...workerView(w, store, observed),
      auth: force ? await auth.force(w.id, store.activeProvider(w.id), { refresh: true }) : auth.get(w.id, store.activeProvider(w.id)),
    })));
    return send(200, { workers });
  } catch (e) {
    return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
  }
}

/** POST /workers/<id>/selection {providerId?, model?, effort?}——四层一次提交：
 *  providerId 字符串=激活该家、null=改走 CLI 自身登录、省略=不动；model/effort
 *  字符串=设定、''/null=回默认档、省略=不动。协议 11 起模型/强度落激活 Provider
 *  自己的列（换家=换到那家上次的选择，天然原子，不需要清理）。一个请求原子落库，
 *  客户端不再需要「先激活再覆盖」两步赛跑。 */
function updateSelection(req, res, id, store, send, notify, observed, selectionBody) {
  const w = getWorker(id);
  return (selectionBody ? Promise.resolve(selectionBody) : readJson(req, res, send)).then((body) => {
    if (!body) return;
    if (!w) return send(400, { error: 'bad_worker' });
    const has = (k) => Object.prototype.hasOwnProperty.call(body, k);
    if (has('permissionMode') && !w.permissionModes.includes(body.permissionMode)) return send(400, { error: 'bad_permission_mode' });
    // 强度档按「换家之后的生效模型」校验：模型目录里该模型自带的档优先，
    // 目录没有（CLI 登录/自定义）用 Worker 注册表兜底（effortOptions 统一口径）
    if (has('providerId')) {
      const pid = body.providerId;
      if (pid != null && pid !== '') {
        if (w.supportsProvider === false) return send(400, { error: 'provider_unsupported' });
        const p = store.listProviders().find((x) => x.id === pid);
        if (!p) return send(404, { error: 'not_found' });
        if (p.worker !== w.id) return send(400, { error: 'worker_mismatch' });
      }
    }
    const nextModel = has('model') ? String(body.model || '').trim().slice(0, 100) : undefined;
    if (has('model') && body.model != null && typeof body.model !== 'string') return send(400, { error: 'bad_model' });
    const afterProvider = has('providerId')
      ? (body.providerId == null || body.providerId === ''
        ? null : store.listProviders().find((x) => x.id === body.providerId) || null)
      : store.listProviders().find((x) => x.worker === w.id && x.active) || null;
    const afterModel = nextModel !== undefined
      ? nextModel
      : (afterProvider ? (afterProvider.model || '') : store.loginSelection(w.id).model);
    if (has('effort') && body.effort
      && !effortOptions(w, afterProvider, afterModel).includes(body.effort)) {
      return send(400, { error: 'bad_effort' });
    }
    let providerChanged = false;
    try {
      if (has('providerId')) {
        const before = store.activeProviderId(w.id);
        if (body.providerId == null || body.providerId === '') {
          store.deactivateWorker(w.id);
        } else {
          store.activateProvider(body.providerId);
        }
        providerChanged = before !== store.activeProviderId(w.id);
      }
      const patch = {};
      if (nextModel !== undefined) patch.model = nextModel;
      if (has('effort')) patch.effort = body.effort || '';
      if (has('model') || has('effort')) store.setSelection(w.id, patch);
      if (has('permissionMode')) store.setPermissionMode(w.id, body.permissionMode);
      if (providerChanged) notify({ type: 'providers.changed' });
      const view = workerView(w, store, observed);
      notify({ type: 'selection.changed', worker: w.id, selection: view.selection, effective: view.effective });
      return send(200, { worker: view });
    } catch (e) {
      return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
    }
  });
}

/** /stop 杀Worker：SIGTERM 整个进程组（adapter 是 detached 起的，组长=Worker本身；
 *  只杀组长会留下握着 stdout 管道的孙进程，close/'chat.stopped' 迟到几十秒），
 *  2 秒后 SIGKILL 兜底。组杀失败（组长已死等）退回单杀。 */
function killGroup(child) {
  const grp = (sig) => { try { process.kill(-child.pid, sig); return true; } catch { return false; } };
  if (!grp('SIGTERM')) { try { child.kill('SIGTERM'); } catch {} }
  setTimeout(() => { if (!grp('SIGKILL')) { try { child.kill('SIGKILL'); } catch {} } }, 2000).unref();
}

/** 会话列表分页：?limit=&offset=，响应带 total——客户端循环翻页
 *  拉全量，超过 100 个会话不再丢失界面入口。参数非法时走默认（100/0）。 */
function listSessions(url, store, send) {
  const worker = url.searchParams.has('worker') ? workerOf(url.searchParams.get('worker')) : null;
  if (url.searchParams.has('worker') && !worker) return send(400, { error: 'bad_worker' });
  const cwd = url.searchParams.has('cwd') ? sessionCwd(url.searchParams.get('cwd')) : null;
  if (url.searchParams.has('cwd') && !cwd) return send(400, { error: 'bad_cwd', params: { cwd: url.searchParams.get('cwd') } });
  const limit = Math.min(500, Math.max(1, Number(url.searchParams.get('limit')) || 100));
  const offset = Math.max(0, Number(url.searchParams.get('offset')) || 0);
  try {
    return send(200, { sessions: store.list(worker, limit, offset, cwd), total: store.count(worker, cwd) });
  } catch (e) {
    return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
  }
}

/** 导入会话（.letoychat）：只收内容，worker_session 不接收；返回新会话 */
function importSessions(req, res, store, send, notify) {
  return readJson(req, res, send, 32 * 1024 * 1024).then((body) => {
    if (!body) return; // readJson 已回 413/坏 JSON
    if (!Array.isArray(body.sessions)) return send(400, { error: 'bad_import' });
    if (body.sessions.length > 200) {
      return send(400, { error: 'too_many_sessions', params: { reason: '单次最多导入 200 个会话' } });
    }
    const out = []; const mapping = []; const skipped = [];
    const list = body.sessions;
    for (let index = 0; index < list.length; index++) {
      const s = list[index];
      if (!s || typeof s !== 'object' || Array.isArray(s)) {
        skipped.push({ index, reason: 'bad_session' }); continue;
      }
      const worker = WORKERS.some((w) => w.id === s.worker) ? s.worker : null;
      if (!worker) { skipped.push({ index, reason: 'unknown_worker' }); continue; }
      try {
        const created = store.importSession({ ...s, worker });
        out.push(created); mapping.push({ index, id: created.id });
      } catch (e) {
        console.warn(`import session: ${e.message}`);
        skipped.push({ index, reason: 'import_failed' });
      }
    }
    if (out.length) notify({ type: 'sessions.changed' });
    return send(200, { sessions: out, mapping, skipped });
  }).catch((e) => send(500, { error: 'import_failed', ...errorInfo('internal_error', { reason: String(e.message || e) }) }));
}

function createSession(req, res, store, send) {
  readJson(req, res, send).then((body) => {
    if (!body) return;
    const worker = workerOf(body.worker);
    if (!worker) return send(400, { error: 'bad_worker' });
    const cwd = sessionCwd(body.cwd);
    if (!cwd) return send(400, { error: 'bad_cwd', params: { cwd: body.cwd } });
    try {
      send(200, { session: store.create(worker, cwd) });
    } catch (e) {
      send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
    }
  });
}

function sessionCwd(value = process.env.HOME || '/root') {
  if (typeof value !== 'string' || !path.isAbsolute(value)) return null;
  try { return fs.statSync(value).isDirectory() ? fs.realpathSync(value) : null; }
  catch { return null; }
}

const PROJECTS_REGISTRY = path.join(process.env.HOME || '/root', '.letoy', 'projects.json');
/** 自定义路径的项目要记住显示名（目录名不一定等于项目名）：{path,name} 的数组 */
function readProjectRegistry() {
  try {
    const arr = JSON.parse(fs.readFileSync(PROJECTS_REGISTRY, 'utf8'));
    return Array.isArray(arr) ? arr.filter((x) => x && typeof x.path === 'string') : [];
  } catch { return []; }
}
function saveProjectRegistry(list) {
  try {
    fs.mkdirSync(path.dirname(PROJECTS_REGISTRY), { recursive: true });
    fs.writeFileSync(PROJECTS_REGISTRY, JSON.stringify(list.slice(-200), null, 1));
  } catch { /* 记不住名字不影响目录本身 */ }
}

function projects(req, res, store, send) {
  if (!['GET', 'POST'].includes(req.method)) return send(405, { error: 'method_not_allowed' });
  const root = path.resolve(process.env.LETOY_PROJECTS || '/root/projects');
  const registry = readProjectRegistry();
  const nameOf = (p) => registry.find((r) => r.path === p)?.name || path.basename(p);
  const list = () => {
    fs.mkdirSync(root, { recursive: true });
    const items = new Map();
    for (const p of store.projects()) items.set(p.path, p);
    for (const ent of fs.readdirSync(root, { withFileTypes: true })) {
      const dir = path.join(root, ent.name);
      if (ent.isDirectory() && !items.has(dir)) items.set(dir, { path: dir, sessions: 0, updatedMs: fs.statSync(dir).mtimeMs });
    }
    // 自定义路径的项目（可能不在 /root/projects 下，也没有会话）
    for (const r of registry) {
      if (items.has(r.path)) continue;
      try {
        if (!fs.statSync(r.path).isDirectory()) continue;
        items.set(r.path, { path: r.path, sessions: 0, updatedMs: fs.statSync(r.path).mtimeMs });
      } catch { /* 目录没了就不列 */ }
    }
    return [...items.values()]
      .map((p) => ({ ...p, name: nameOf(p.path), git: fs.existsSync(path.join(p.path, '.git')) }))
      .sort((a, b) => b.updatedMs - a.updatedMs || a.path.localeCompare(b.path));
  };
  if (req.method === 'GET') {
    try { return send(200, { root, projects: list() }); }
    catch (e) { return send(500, { error: 'project_failed', params: { reason: e.message } }); }
  }
  return readJson(req, res, send).then((body) => {
    if (!body) return;
    const rawName = typeof body.name === 'string' ? body.name.trim() : '';
    const rawPath = typeof body.path === 'string' ? body.path.trim() : '';
    if (rawName.length > 64) return send(400, { error: 'bad_project_name' });
    let target;
    if (rawPath) {
      // 自定义路径：proot 内的绝对路径，允许指向已有目录（挂上去用）
      if (!path.isAbsolute(rawPath)) return send(400, { error: 'bad_project_path' });
      target = path.resolve(rawPath);
      if (target === path.sep) return send(400, { error: 'bad_project_path' });
      try {
        if (fs.existsSync(target) && !fs.statSync(target).isDirectory()) return send(409, { error: 'project_exists' });
        fs.mkdirSync(target, { recursive: true });
      } catch (e) {
        return send(500, { error: 'project_failed', params: { name: rawName, reason: String(e.message || e) } });
      }
    } else {
      if (!/^[A-Za-z0-9._-]{1,64}$/.test(rawName) || rawName === '.' || rawName === '..') {
        return send(400, { error: 'bad_project_name' });
      }
      try {
        fs.mkdirSync(root, { recursive: true });
        target = path.join(root, rawName);
        fs.mkdirSync(target);
      } catch (e) {
        return send(e.code === 'EEXIST' ? 409 : 500, {
          error: e.code === 'EEXIST' ? 'project_exists' : 'project_failed',
          params: { name: rawName, reason: String(e.message || e) } });
      }
    }
    const display = rawName || path.basename(target);
    saveProjectRegistry([...registry.filter((r) => r.path !== target), { path: target, name: display }]);
    return send(200, { project: list().find((p) => p.path === target) });
  });
}

function renameSession(req, res, id, store, send, notify) {
  return readJson(req, res, send).then((body) => {
    if (!body) return;
    if (typeof body.title !== 'string' || !body.title.trim()) return send(400, { error: 'bad_title' });
    if (!store.get(id)) return send(404, { error: 'not_found' });
    const title = Array.from(body.title.trim()).slice(0, 80).join('');
    const session = store.rename(id, title);
    notify({ type: 'sessions.changed', session: id });
    return send(200, { session });
  });
}

function sessionDetail(id, store, send) {
  try {
    const session = store.get(id);
    if (!session) return send(404, { error: 'not_found' });
    return send(200, { session, messages: store.messages(id) });
  } catch (e) {
    return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
  }
}

/** 删会话：inflight 里的（TUI/别的客户端正在跑）拦掉——那轮答完会往已删的
 *  id 写库，结果凭空丢。App 只知道自己流式的目标，谁是全知的只有服务端。 */
function deleteSession(id, store, send, inflight, modules) {
  try {
    if (inflight.has(id)) return send(409, { error: 'session_busy' });
    if (!store.get(id)) return send(404, { error: 'not_found' });
    store.delete(id);
    try { modules?.forgetSession(id); } catch {}
    return send(200, { ok: true });
  } catch (e) {
    return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
  }
}

/** 创建/更新共用校验：更新可省略 apiKey 保留；空 key 必须显式 noKey:true。 */
function providerFields(body, { requireKey, currentKey = '', currentWorker = '' }) {
  const name = String(body.name || '').trim();
  const worker = workerOf(body.worker);
  if (!name) return { err: 'no_name' };
  if (requireKey && !worker) return { err: 'bad_worker' };
  if (!requireKey && worker) return { err: 'worker_immutable' }; // Worker不可改，改=删了重建
  const baseUrl = String(body.baseUrl || '').trim();
  if (!/^https?:\/\//.test(baseUrl)) return { err: 'bad_base_url' };
  const apiKey = body.apiKey === undefined && !requireKey ? currentKey : String(body.apiKey || '').trim();
  if (!apiKey && body.noKey !== true) return { err: 'api_key_required' };
  // 模型目录（协议 11 结构化）：数组（entries 或老客户端的字符串数组）或逗号/换行
  // 分隔字符串都收；清洗/去重/强度推断统一在 store 的 normalizeEntries 做。
  // 不带 models 字段=保留原目录（编辑表单不再手填目录，改个名不该把拉好的清单刷掉）
  const models = body.models === undefined ? undefined : body.models;
  // 强度只存不校验：合法档按「选中模型」动态算（目录没拉到时无从校验），运行时
  // resolveRuntime 会把模型不支持的档吸附掉
  const effort = body.effort === undefined ? undefined : String(body.effort || '').trim().slice(0, 10);
  // 线协议按 Worker 注册表收：更新路径通过 currentWorker 识别所属 Worker，避免编辑 Codex Provider 被回退成 chat
  const wireWorker = worker || workerOf(currentWorker);
  const wires = wireWorker ? getWorker(wireWorker).wireApis : null;
  const wireApi = !wires || wires.includes(body.wireApi)
    ? (body.wireApi === 'responses' ? 'responses' : 'chat')
    : wires[0];
  return {
    fields: {
      name, worker, baseUrl, apiKey,
      model: body.model === undefined ? undefined : String(body.model || '').trim(),
      models,
      effort,
      wireApi,
    },
  };
}

function providerById(store, id) {
  return store.listProviders().find((x) => x.id === id) || null;
}

function listProviders(store, send) {
  try {
    return send(200, { providers: store.listProviders() });
  } catch (e) {
    return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
  }
}

function createProvider(req, res, store, send, notify, observed) {
  readJson(req, res, send).then((body) => {
    if (!body) return;
    const v = providerFields(body, { requireKey: true });
    if (v.err) return send(400, { error: v.err });
    const w = getWorker(v.fields.worker);
    if (w && w.supportsProvider === false) return send(400, { error: 'provider_unsupported' });
    try {
      const id = store.createProvider({ ...v.fields, activate: body.activate === true });
      notify({ type: 'providers.changed' });
      const view = workerView(getWorker(v.fields.worker), store, observed);
      if (body.activate === true) notify({ type: 'selection.changed', worker: v.fields.worker, selection: view.selection, effective: view.effective });
      return send(200, { provider: providerById(store, id), selection: view.selection, effective: view.effective });
    } catch (e) {
      return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
    }
  });
}

function updateProvider(req, res, id, store, send, notify) {
  readJson(req, res, send).then((body) => {
    if (!body) return;
    const current = store.providerAuth(id);
    if (!current) return send(404, { error: 'not_found' });
    const v = providerFields(body, { requireKey: false, currentKey: current.apiKey, currentWorker: current.worker });
    if (v.err) return send(400, { error: v.err });
    // 缺省保留；显式空串只有 noKey:true 才允许清空。
    if (body.apiKey === undefined) delete v.fields.apiKey;
    try {
      if (!store.updateProvider(id, v.fields)) return send(404, { error: 'not_found' });
      notify({ type: 'providers.changed' });
      if (current.worker && store.activeProviderId(current.worker) === id) {
        notify({ type: 'selection.changed', worker: current.worker });
      }
      return send(200, { provider: providerById(store, id) });
    } catch (e) {
      return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
    }
  });
}

/** activate/deactivate/delete 的统一出口：fn 返回 null = 404；成功后 notify 广播 */
function mutateProvider(store, send, fn, notify = () => {}, observed = new Map()) {
  try {
    const before = new Map(WORKERS.map((w) => [w.id, store.activeProviderId(w.id)]));
    if (!fn(store)) return send(404, { error: 'not_found' });
    notify({ type: 'providers.changed' });
    for (const w of WORKERS) {
      if (before.get(w.id) === store.activeProviderId(w.id)) continue;
      const view = workerView(w, store, observed);
      notify({ type: 'selection.changed', worker: w.id, selection: view.selection, effective: view.effective });
    }
    return send(200, { providers: store.listProviders() });
  } catch (e) {
    return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
  }
}

/** POST /providers/<id>/fetch-models（协议 11）：用该 Provider 的 baseUrl+key 问端点
 *  要模型清单（Anthropic/OpenAI 风格 /v1/models，候选 URL+双认证见 models.cjs），
 *  整表替换目录并记时间。原选中模型被清单刷掉时回默认档——selection 面上会体现，
 *  一并广播 selection.changed 让各客户端跟上。失败 502 带原因（key 无效/端点不认）。 */
function fetchProviderModels(store, id, send, notify) {
  const auth = store.providerAuth(id);
  if (!auth) return send(404, { error: 'not_found' });
  if (!auth.apiKey) return send(400, { error: 'no_api_key' });
  const w = getWorker(auth.worker);
  fetchModelList({ baseUrl: auth.baseUrl, apiKey: auth.apiKey, endpoint: w ? w.endpoint : 'openai' })
    .then((entries) => {
      store.setProviderModels(id, entries);
      notify({ type: 'providers.changed' });
      for (const wk of WORKERS) {
        if (wk.id !== auth.worker) continue;
        const view = workerView(wk, store, new Map());
        notify({ type: 'selection.changed', worker: wk.id, selection: view.selection, effective: view.effective });
      }
      return send(200, { provider: providerById(store, id) });
    })
    .catch((e) => send(502, { error: 'fetch_failed', ...errorInfo(e.code || 'network', e.params || { reason: String(e.message || e).slice(0, 200) }), status: e.status }));
}

/** POST /workers/<id>/fetch-models：内置 CLI 登录 Provider 主动拉取模型目录。
 *  与 API Provider 的 /providers/<id>/fetch-models 对称；目前 Codex 通过
 *  `codex debug models` 刷新本机 models_cache.json，其他登录方式无清单可拉（400）。 */
function fetchLoginModels(id, store, send, notify, observed) {
  const w = getWorker(id);
  if (!w) return send(400, { error: 'bad_worker' });
  if (!loginFetchable(w)) return send(400, { error: 'login_models_unsupported' });
  return refreshLoginModels(w)
    .then((info) => {
      notify({ type: 'providers.changed' });
      const view = workerView(w, store, observed);
      notify({ type: 'selection.changed', worker: w.id, selection: view.selection, effective: view.effective });
      return send(200, { worker: view, models: info.models });
    })
    .catch((e) => send(502, { error: 'fetch_failed',
      ...errorInfo(e.code || 'network', e.params || { reason: String(e.message || e).slice(0, 200) }), status: e.status }));
}

/** 读 JSON body；失败时已应答并返回 null（调用方直接 return） */
function readJson(req, res, send, max = 256 * 1024) {
  return new Promise((resolve) => {
    const chunks = [];
    let size = 0;
    let tooLarge = false;
    req.on('data', (d) => {
      if (tooLarge) return;
      size += d.length;
      if (size > max) { // 防写爆
        tooLarge = true;
        send(413, { error: 'msg_too_large' });
        resolve(null);
      } else chunks.push(d);
    });
    req.on('error', () => resolve(null));
    req.on('end', () => {
      if (tooLarge) return;
      let body;
      try {
        body = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      } catch {
        send(400, { error: 'bad_json' });
        return resolve(null);
      }
      if (!body || typeof body !== 'object' || Array.isArray(body)) {
        send(400, { error: 'bad_json' });
        return resolve(null);
      }
      resolve(body);
    });
  });
}

/** POST /chat {"msg","session"?,"worker"?,"images"?(协议 15)|"image"?,"model"?,"effort"?} → ndjson 流（Worker事件原样 + 首尾 letoy 元事件） */
function chat(req, res, store, send, { update, turns, inflight, stopping, broadcast, observed, auth, caps, capsSent = new Map(), quota = null, modules = null }) {
  readJson(req, res, send).then((body) => {
    if (!body) return;
    if (performance.now() < update.until) return send(409, { error: 'runtime_updating' });
    let msg = typeof body.msg === 'string' ? body.msg : '';
    // 操作手机（docs/phone-ctrl.md）：App 的开关带 phone:true；统一落成「操作手机：」前缀，
    // 历史、重试、TUI 都按前缀认，和在 CLI 里直接打前缀是同一条路
    if (body.phone === true && msg.trim() && !phone.PHONE_PREFIX.test(msg)) msg = '操作手机：' + msg;
    // 图片（guest 侧路径，App 相册拷进 /media）配上即可免文案；纯空轮拒绝。
    // 协议 15：images 数组一条带多张（App 输入框多图）；老客户端的单个 image 照收，
    // 两个都带时以 images 为准（App 为兼容老 workerd 会同时带 image=第一张）
    const rawImages = Array.isArray(body.images) && body.images.length ? body.images
      : typeof body.image === 'string' && body.image.trim() ? [body.image] : [];
    if (rawImages.some((p) => typeof p !== 'string')) return send(400, { error: 'bad_image_path' });
    let images = [...new Set(rawImages.map((p) => p.trim()).filter(Boolean))];
    if (images.length > MAX_IMAGES) return send(400, { error: 'too_many_images', params: { max: MAX_IMAGES } });
    if (body.retry !== true && !msg.trim() && !images.length) return send(400, { error: 'no_msg' });
    for (const image of images) {
      // 只认白名单目录下的平铺文件名：不给任意路径读，也拦掉目录穿越
      if (!/^\/(media|tmp|root)\/[A-Za-z0-9._+-]+$/.test(image)) return send(400, { error: 'bad_image_path' });
      if (!fs.existsSync(image)) return send(400, { error: 'image_not_found', params: { path: image } });
    }
    // 本轮临时覆盖（CLI -m 之类；省略 = 用该 Worker 持久的四层选择）
    if (body.worker != null && body.worker !== '' && !workerOf(body.worker)) return send(400, { error: 'bad_worker' });
    const worker = workerOf(body.worker) || 'claude';
    const w = getWorker(worker);
    const turnModel = typeof body.model === 'string' ? body.model.trim().slice(0, 100) : '';
    // 临时覆盖与持久选择使用同一份 Provider 模型目录校验。
    const selectedProvider = store.activeProvider(worker);
    const selectedModel = turnModel || store.selection(worker).model;
    if (worker === 'codex' && selectedProvider && !selectedModel
      && /^https?:\/\/(?:open\.bigmodel\.cn|api\.z\.ai)(?=[:/]|$)/i.test(selectedProvider.baseUrl)) {
      return send(400, { error: 'model_required' });
    }
    if (body.effort != null && body.effort !== ''
      && !effortOptions(w, selectedProvider, selectedModel).includes(body.effort)) {
      return send(400, { error: 'bad_effort' });
    }
    const readiness = auth.get(worker, selectedProvider);
    if (readiness.state === 'cli_missing') return send(503, { error: 'worker_missing', worker, auth: readiness });
    if (readiness.mode === 'login' && ['not_logged_in', 'expired'].includes(readiness.state)) {
      return send(409, { error: 'not_logged_in', worker, auth: readiness });
    }
    const turnEffort = body.effort || '';

    if (body.retry === true && !body.session) return send(409, { error: 'not_retryable' });
    const titleOf = () => (msg.replace(/\s+/g, ' ').trim() || '[image]').slice(0, 40);
    let row;
    try {
      if (body.session) {
        const existing = store.get(String(body.session));
        if (existing && existing.worker !== worker) {
          return send(409, { error: 'worker_mismatch' });
        }
        if (!existing) return send(404, { error: 'unknown_session' });
        row = existing;
      } else {
        const cwd = sessionCwd(body.cwd);
        if (!cwd) return send(400, { error: 'bad_cwd', params: { cwd: body.cwd } });
        row = store.create(worker, cwd);
      }
      if (inflight.has(row.id)) return send(409, { error: 'session_busy' });
      try {
        if (!fs.statSync(row.cwd).isDirectory()) throw appError('cwd_missing', { cwd: row.cwd });
      } catch { return send(409, { error: 'cwd_missing', params: { cwd: row.cwd } }); }
      if (body.session && body.cwd !== undefined && sessionCwd(body.cwd) !== sessionCwd(row.cwd)) {
        return send(409, { error: 'cwd_mismatch', params: { cwd: body.cwd } });
      }
      if (body.retry === true) {
        const msgs = store.messages(row.id);
        const tail = msgs.at(-1);
        let i = msgs.length - 1;
        while (i >= 0 && msgs[i].role === 'assistant' && ['error', 'stopped'].includes(msgs[i].status)) i--;
        const userMsg = i >= 0 ? msgs[i] : null;
        if (!body.session || !tail || tail.role !== 'assistant' || !['error', 'stopped'].includes(tail.status)
          || !userMsg || userMsg.role !== 'user') return send(409, { error: 'not_retryable' });
        msg = userMsg.text; images = userMsg.images || [];
        const gone = images.find((p) => !fs.existsSync(p));
        if (gone) return send(400, { error: 'image_not_found', params: { path: gone } });
      }
      if (body.retry !== true) store.append(row.id, 'user', msg, images.length ? images : null);
      inflight.set(row.id, () => {}); // 占位：子进程起来之前的 /stop 也算停了
    } catch (e) {
      return send(500, { error: e.code || 'internal_error', ...errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) }) });
    }

    // 流式响应与筹备全放进 try：inflight.set 之后任意同步异常都必须释放锁并结束响应，
    // 否则该会话会永久 409 session_busy。
    let closed = false;
    let headersSent = false;
    let hb = null;
    const stopHb = () => { if (hb) { clearInterval(hb); hb = null; } };
    const emit = (obj) => {
      if (closed) return;
      try { res.write(JSON.stringify(obj) + '\n'); } catch { closed = true; stopHb(); }
    };
    const end = () => {
      stopHb();
      if (!closed) { try { res.end(); } catch {} closed = true; }
      // 轮末顺手刷新这家的余量（1 分钟防抖，变了推 quota.changed）；不挡响应
      if (quota) void quota.afterTurn(worker);
    };
    res.on('close', () => { closed = true; stopHb(); }); // App 侧断开也别再写（落库继续）
    res.on('error', () => { closed = true; stopHb(); });
    try {
      // 激活的 Provider 先取出来（start 事件要报给客户端——「问模型是谁」会被 CLI
      // 系统提示词的人设冒充，真相只能靠服务端带出）；没配则 CLI 走自身登录
      let provider = null;
      try {
        provider = store.activeProvider(worker);
      } catch {}
      // 流式响应：不用 chunked（客户端是手写 HTTP，读到 EOF 定界），无 Content-Length；
      // 注意 useChunkedEncodingByDefault 必须在 writeHead 之前设（_storeHeader 时机）
      res.useChunkedEncodingByDefault = false;
      res.writeHead(200, { 'Content-Type': 'application/x-ndjson' });
      headersSent = true;
      hb = setInterval(() => emit({ type: 'letoy', event: 'ping' }), 60_000);
      if (hb.unref) hb.unref();
      // 四层解析（Worker → Provider → Model → Effort）：本轮实际配置的唯一来源。
      // 身份块、start/done 的 runtime、落库 meta 全从这一个 rt 派生，各处说法一致。
      const oKey = observedKey(worker, provider && provider.id);
      const rt = resolveRuntime(w, provider, store.selection(worker),
        { model: turnModel, effort: turnEffort }, observed.get(oKey));
      // 旧字段 provider 保留（老客户端读它显示「家 · 模型」）；新客户端读 runtime
      let permissionMode = store.permissionMode(worker);
      // 新会话草稿：首条消息带来的模块集合先落库，再算注入/环境/权限
      try {
        if (modules && Array.isArray(body.modules)) modules.setSessionModules(row.id, body.modules);
      } catch (e) { console.warn(`modules draft: ${e.message}`); }
      // 模块权限：本会话启用模块的并集；没有模块 = 不限制
      let modPerms = null; let modEnv = {}; let modPath = ''; let modNote = '';
      try {
        if (modules) {
          modPerms = modules.permissionsFor(row.id);
          const menv = modules.envFor(row.id) || {};
          modEnv = menv.env || {};
          modPath = menv.pathPrefix || '';
          modNote = modules.note(row.id);
        }
      } catch (e) { console.warn(`modules: ${e.message}`); }
      const phoneAllowed = !modPerms || modPerms.includes('input.tap');
      // shell / files.write 都没授予时，CLI 以只读模式跑（真正能落地的写权限）
      const moduleWritable = !modPerms || modPerms.includes('shell') || modPerms.includes('files.write');
      if (!moduleWritable) permissionMode = 'readonly';
      const permNote = (!moduleWritable
        ? '\n（本会话启用的模块未授予 shell / files.write，CLI 已限制为只读模式）'
        : '') + (phoneAllowed ? '' : '\n（本会话启用的模块未授予 input.tap，手机控制不可用）');
      const turn = createTurn({ worker, strip: stripRuntime });
      turns.set(row.id, turn);
      const providerInfo = provider ? { name: provider.name, model: rt.model } : null;
      emit({ type: 'letoy', event: 'start', proto: PROTO, worker, session: row.id,
        cwd: row.cwd, permissionMode, provider: providerInfo, runtime: metaOf(rt) });
      broadcast({ type: 'chat.start', worker, session: row.id, cwd: row.cwd, permissionMode, provider: providerInfo, runtime: metaOf(rt) });
      const emitSteps = (steps) => {
        for (const step of steps) {
          emit({ type: 'letoy', event: 'step', worker, session: row.id, step });
          broadcast({ type: 'chat.step', worker, session: row.id, step });
        }
      };

      const startedAt = Date.now();
      let durationMs, costUsd;
      // 本轮 token（本机统计，协议 14）：claude result / codex turn.completed / dsh 每步 step_end 累加
      const tokens = { in: 0, out: 0 };
      let sawTokens = false;
      const onEvent = (e) => {
        if (e.type === 'letoy.status') {
          emit({ type: 'letoy', event: 'status', worker, session: row.id, phase: e.phase, elapsedMs: e.elapsedMs });
          broadcast({ type: 'chat.status', worker, session: row.id, phase: e.phase, elapsedMs: e.elapsedMs });
          return;
        }
        // CLI 自报的实际模型（只在 CLI 登录 + 默认模型时用于展示，见 identity.cjs）
        const seen = w.modelOf(e);
        if (seen) {
          observed.set(oKey, seen);
          if (!provider && !rt.model) rt.observedModel = seen;
        }
        const tk = tokensOf(e);
        if (tk) { tokens.in += tk.in; tokens.out += tk.out; sawTokens = true; }
        emit(e);
        broadcast({ type: 'chat.event', worker, session: row.id, evt: e });
        emitSteps(turn.apply(w.stepsOf(e) || []));
        // 归一化文本事件：客户端只认这一种，不再按 Worker 解析各家事件形状
        // （新增 Worker 时 App/TUI 不用改）。原始事件照发，老客户端不受影响。
        const t = w.textOf(e);
        if (worker === 'claude' && e.type === 'result') {
          if (e.duration_ms != null) durationMs = e.duration_ms;
          if (e.total_cost_usd != null) costUsd = e.total_cost_usd;
        }
        const text = turn.text(e, t);
        if (text != null) {
          emit({ type: 'letoy', event: 'text', worker, session: row.id, text });
          broadcast({ type: 'chat.text', worker, session: row.id, text });
        }
      };
      // 激活的 Provider 注入 env/参数（各 Worker 的 inject 自己翻译）
      const extra = provider ? w.inject({ ...provider, model: rt.model }) : {};
      // 身份块骑在本轮用户消息末尾（每轮、每个 Worker、不论 Provider 还是 CLI 登录）
      const prompt = msg + identityNote(rt);
      const prior = store.workerSession(row.id) || null;
      // 能力（协议 13）：MCP 交给 adapter 翻译；能力说明（共享记忆 + Skills 索引）在 CLI 新会话
      // 或内容变了时才骑上去（不每轮带：几千字每轮重复会吃掉长会话的上下文）
      let capsTurn = { mcp: [], note: { text: '', rev: '' } };
      try { if (caps) capsTurn = caps.forTurn(worker); } catch (e) { console.warn(`caps: ${e.message}`); }
      const capsNote = (resumeId) => (capsTurn.note.text && (!resumeId || capsSent.get(row.id) !== capsTurn.note.rev)
        ? capsTurn.note.text : '');
      // 固定标识放在模块 env 之后，避免自定义材料覆盖 LETOY_* / 权限
      const capsEnv = { ...modEnv, LETOY_WORKER: worker, LETOY_SESSION: row.id,
        ...(modPerms ? { LETOY_MODULE_PERMISSIONS: modPerms.join(',') } : {}) };
      // 操作手机轮：向 App 登记任务，内置 phone MCP 只在这一轮给（同名的用户条目让位）
      let phoneTask = null;
      let stoppedFlag = false;
      const turnMcp = () => (phoneTask && phoneTask.mcp && phoneAllowed
        ? [...capsTurn.mcp.filter((m) => m.name !== phone.MCP_NAME), phoneTask.mcp] : capsTurn.mcp);
      const turnEnv = () => (phoneTask && phoneTask.mcp
        ? { ...capsEnv, MCP_TOOL_TIMEOUT: String(phone.TOOL_TIMEOUT_SEC * 1000) } : capsEnv);
      const runOnce = (resumeId) => w.run({
        prompt: prompt + (phoneTask ? phoneTask.note : '') + capsNote(resumeId) + modNote
          + permNote,
        session: resumeId, mcp: turnMcp(), capsEnv: turnEnv(), pathPrefix: modPath,
        acp: worker === 'agy',
        env: extra.env, args: extra.args, modelCatalog: extra.modelCatalog,
        images: images.length ? images : undefined, model: rt.model || undefined, effort: rt.effort || undefined,
        cwd: row.cwd, permissionMode,
        onEvent,
        onSpawn: (child) => {
          inflight.set(row.id, () => killGroup(child));
          store.trackProcess(row.id, child.pid);
          if (stopping.has(row.id)) killGroup(child);
        },
      });
      // 落库用（assistant 行的 meta 列）：历史重铺时 App 照样能在气泡下显示
      // 「本轮用的谁」——轮末取，CLI 本轮自报的模型也算进去
      const metaJson = (extra = {}) => JSON.stringify({ ...metaOf(rt), permissionMode, ...extra,
        ...(turn.denials() ? { denials: turn.denials() } : {}),
        durationMs: durationMs != null ? durationMs : Date.now() - startedAt,
        ...(costUsd != null ? { costUsd } : {}),
        ...(provider ? { providerId: provider.id } : {}),
        ...(sawTokens ? { tokens } : {}),
      });
      // 模块没授予 input.tap 时连手机任务都不登记：否则仍会 beginTurn 并往 prompt
      // 塞手机任务说明，权限提示自相矛盾
      const phoneTurn = phoneAllowed && phone.isPhoneTurn(body, msg);
      (phoneTurn
        ? phone.beginTurn({ worker, session: row.id, mcpSupported: !w.mcpReady || w.mcpReady() })
          .then((ph) => { phoneTask = ph; })
        : Promise.resolve())
        .then(() => runOnce(prior))
        .catch((e) => {
          const message = String(e.message || e);
          const reset = e.kind ? ['rejected', 'resume_gone'].includes(e.kind)
            : /no (?:conversation|thread|session) found|(?:conversation|thread|session)\b[^\n]{0,100}\b(?:not found|does not exist)/i.test(message)
              || (/^API Error:\s*400\b/i.test(message)
                && /thinking.*signature|signature.*thinking|invalid[ _-]messages?/i.test(message));
          if (!prior || !reset || stopping.has(row.id)) throw e;
          store.resetCwd(row.id, row.cwd);
          turn.reset(); // 清掉上一轮拒收报错残留的文本与步骤，避免拼进新回复落库
          emit({ type: 'letoy', event: 'context-reset', worker, session: row.id, reason: String(e.message || e).slice(0, 200) });
          broadcast({ type: 'chat.context-reset', worker, session: row.id });
          return runOnce(null);
        })
        .then((r) => {
          if (stopping.has(row.id)) throw new Error('stopped');
          turn.fullerText(r.text);
          emitSteps(turn.finalize('done'));
          if (r.durationMs != null) durationMs = r.durationMs;
          if (r.costUsd != null) costUsd = r.costUsd;
          store.append(row.id, 'assistant', turn.text(), null, metaJson(), { steps: turn.toJSON(), status: 'ok' });
          store.finish(row.id, r.session || null, titleOf());
          if (capsTurn.note.rev) capsSent.set(row.id, capsTurn.note.rev);
          emit({ type: 'letoy', event: 'done', status: 'ok', worker, session: row.id, costUsd: r.costUsd, durationMs: r.durationMs,
            runtime: metaOf(rt), denials: turn.denials() });
          broadcast({ type: 'chat.done', status: 'ok', worker, session: row.id, costUsd: r.costUsd, durationMs: r.durationMs, denials: turn.denials() });
          end();
        })
        .catch((e) => {
          const stopped = stopping.delete(row.id);
          stoppedFlag = stopped;
          const code = e.kind === 'auth' ? (provider ? 'auth_failed' : 'not_logged_in') : e.code;
          const params = code === 'not_logged_in' ? { reason: '：' + String(e.message || e) } : e.params || { worker, reason: String(e.message || e) };
          const info = errorInfo(code || 'worker_failed', params);
          const partial = turn.text();
          const errorAt = partial ? partial.length + 2 : 0;
          emitSteps(turn.finalize(stopped ? 'stopped' : 'error'));
          try {
            store.append(row.id, 'assistant', stopped ? partial : (partial ? partial + '\n\n' : '') + info.message, null,
              metaJson(stopped ? {} : { errorCode: info.code, errorAt }), { steps: turn.toJSON(), status: stopped ? 'stopped' : 'error' });
            store.finish(row.id, null, titleOf());
          } catch {}
          if (stopped) {
            emit({ type: 'letoy', event: 'stopped', status: 'stopped', worker, session: row.id });
            broadcast({ type: 'chat.stopped', status: 'stopped', worker, session: row.id });
          } else {
            if (e.kind === 'auth') auth.invalidate(worker, provider);
            emit({ type: 'letoy', event: 'error', status: 'error', worker, session: row.id, error: info.message, ...info, errorAt });
            broadcast({ type: 'chat.error', status: 'error', worker, session: row.id, error: info.message, ...info, errorAt });
          }
          end();
        })
        .finally(() => {
          if (phoneTask) phoneTask.finish(stoppedFlag ? 'USER_STOPPED' : 'FINISHED');
          turns.delete(row.id);
          inflight.delete(row.id); // 客户端早退也一样放行下一轮
          store.clearProcesses(row.id);
        });
    } catch (e) {
      turns.delete(row.id);
      inflight.delete(row.id);
      stopping.delete(row.id);
      try { store.clearProcesses(row.id); } catch {}
      const info = errorInfo(e.code || 'internal_error', e.params || { reason: String(e.message || e) });
      if (!headersSent) {
        send(500, { error: info.code, ...info });
      } else {
        emit({ type: 'letoy', event: 'error', status: 'error', worker, session: row.id, error: info.message, ...info, errorAt: 0 });
        broadcast({ type: 'chat.error', status: 'error', worker, session: row.id, error: info.message, ...info, errorAt: 0 });
        end();
      }
    }
  }).catch((e) => {
    try { send(500, { error: 'internal_error', ...errorInfo('internal_error', { reason: String(e && e.message || e) }) }); } catch {}
  });
}

/** /caps 与 /memory（协议 13，docs/capabilities-memory.md §6）。变更后广播让 App/TUI 刷新。 */
function capsRoute(req, res, url, caps, send, notify) {
  const fail = (e) => {
    const code = e.code || 'internal_error';
    const status = code === 'internal_error' ? 500 : 400;
    return send(status, { error: code, ...errorInfo(code, e.params || { reason: String(e.message || e) }) });
  };
  const run = (fn, event) => {
    try {
      const out = fn();
      if (out == null) return send(404, { error: 'not_found' });
      if (event) notify({ type: event });
      return send(200, out);
    } catch (e) { return fail(e); }
  };
  const withBody = (fn, event) => readJson(req, res, send).then((body) => { if (body) run(() => fn(body), event); });
  const p = url.pathname;
  const dec = (x) => { try { return decodeURIComponent(x); } catch { return '\u0000'; } };
  if (p === '/caps') {
    if (req.method !== 'GET') return send(405, { error: 'method_not_allowed' });
    return run(() => caps.view());
  }
  let m = p.match(/^\/caps\/mcp\/([^/]+)$/);
  if (m) {
    const name = dec(m[1]);
    if (req.method === 'POST' || req.method === 'PUT') return withBody((b) => ({ server: caps.upsertMcp(name, b) }), 'caps.changed');
    if (req.method === 'PATCH') return withBody((b) => { const s = caps.patchMcp(name, b); return s && { server: s }; }, 'caps.changed');
    if (req.method === 'DELETE') return run(() => (caps.deleteMcp(name) ? { ok: true } : null), 'caps.changed');
    return send(405, { error: 'method_not_allowed' });
  }
  m = p.match(/^\/caps\/skills\/([^/]+)$/);
  if (m) {
    const name = dec(m[1]);
    if (req.method === 'GET') return run(() => { const s = caps.getSkill(name); return s && { skill: s }; });
    if (req.method === 'POST' || req.method === 'PUT') return withBody((b) => ({ skill: caps.putSkill(name, b) }), 'caps.changed');
    if (req.method === 'PATCH') return withBody((b) => { const s = caps.patchSkill(name, b); return s && { skill: s }; }, 'caps.changed');
    if (req.method === 'DELETE') return run(() => (caps.deleteSkill(name) ? { ok: true } : null), 'caps.changed');
    return send(405, { error: 'method_not_allowed' });
  }
  if (p === '/memory') {
    if (req.method === 'GET') return run(() => caps.memory());
    if (req.method === 'POST') return withBody((b) => caps.addMemory(b.text, b.source), 'memory.changed');
    return send(405, { error: 'method_not_allowed' });
  }
  if (p === '/memory/settings') {
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    return withBody((b) => ({ enabled: caps.setMemoryEnabled(b.enabled === true) }), 'memory.changed');
  }
  m = p.match(/^\/memory\/(\d{1,9})$/);
  if (m) {
    const id = Number(m[1]);
    if (req.method === 'PATCH' || req.method === 'POST') return withBody((b) => { const it = caps.updateMemory(id, b.text); return it && { item: it }; }, 'memory.changed');
    if (req.method === 'DELETE') return run(() => (caps.removeMemory(id) ? { ok: true } : null), 'memory.changed');
    return send(405, { error: 'method_not_allowed' });
  }
  return send(404, { error: 'not_found' });
}

module.exports = { createApiServer, PROTO };
