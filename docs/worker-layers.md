# Worker → Provider → Model → Effort：四层统一治理

> 2026-11-19 定稿（workerd 0.16.0-worker / 协议 10，App 0.28.67）；
> 2026-11-20 修订：模型/强度归属各 Provider、目录随端点拉取（workerd 0.17.0-worker / 协议 11）。

## 四层是什么

| 层 | 含义 | 范围 | 选择存在哪 |
|---|---|---|---|
| Worker | 跑哪个 agent CLI（Claude Code、Codex，以后 dsh、Gemini…） | 全局 | App 偏好 `WorkerPrefs`（当前 Worker）；TUI 各自选 |
| Provider | 这个 Worker 用哪条认证：某个 API 端点，或 **CLI 自身登录** | 每个 Worker 一份 | workerd `providers.active` |
| Model | 用哪个模型：默认档、目录里的某个、自定义 | **每个 Provider 一份**（协议 11） | workerd `providers.model`（CLI 登录态在 `worker_prefs.model`） |
| Effort | 思考强度：默认或该模型支持的档位 | 随选中模型（协议 11） | workerd `providers.effort`（CLI 登录态在 `worker_prefs.effort`） |

上层决定下层的可选范围：Worker 决定有哪些 Provider；Provider 决定模型目录与自己的模型/强度
选择——**每家记得自己的**，换 Provider 即换到那家上次的选择，不需要清理。强度档位跟着
**选中模型**走：目录里该模型自带的 `efforts` 优先（端点 `/v1/models` 拉取，GLM 风格的
`effort.supported_levels` 原样收，缺省按模型 id 家族推断，见 `workerd/lib/models.cjs`），
目录没有（CLI 登录/自定义模型/还没拉目录）用 Worker 注册表的兜底档。

模型目录：配好 Provider 的 baseUrl+key 后 `POST /providers/<id>/fetch-models` 问端点要
（App 保存 Provider 后自动拉一次，Worker 详情页可随时重拉）；整表替换并记拉取时间，
原选中模型被刷掉时回默认档。CLI 自身登录作为内置 Provider 同样支持主动拉取
`POST /workers/<id>/fetch-models`（Codex 走 `codex debug models` 刷新 `~/.codex/models_cache.json`），
Worker 详情页模型类目同样显示拉取按钮。

0.30.72 / workerd 0.17.1：Codex/OpenAI 兼容端点支持 `data`、`models`、裸数组、
`result.data` 和 `data.models` 目录，模型标识支持 `id/slug/model`；支持
`supported_reasoning_efforts`（字符串或 `{reasoning_effort}`）、`reasoning_efforts`、
`efforts` 和 `default_reasoning_effort`。端点上报的 `none/minimal` 也会保留。
缺少有效强度元数据时仍按模型名推断，这些兜底档位不代表端点保证支持。
模型发现会规范化完整 API 路径并尝试 anthropic/openai 兄弟路径，保留代理前缀。
后端探测总预算 60 秒，App 等待 65 秒，失败展示具体原因并保留已有目录。
没有模型清单接口的供应商仍需自定义模型，不生成虚构目录。

## 单一事实源

- 四层选择全部落在 workerd，App 的胶囊/浮层/设置页、终端 TUI、`letoy` CLI 读写同一份
  （`GET /workers`、`POST /workers/<id>/selection`）。原来模型/强度是 App 内存里的「按轮覆盖」，
  和 TUI 各管各的、App 重启就丢、和 Provider 激活分两步提交互相赛跑——这是胶囊显示错乱和
  多个配置请求发生竞态的共同原因。
- 一次提交一个请求、原子落库：浮层里改 Provider/模型/强度先暂存，点「使用」才一并提交。
- `effective` = 服务端按四层解析出的「下一轮实际会用什么」，所有界面只显示它，不自己拼。

## 「现在什么模型」为什么以前总答错，现在怎么答对

根因：CLI 自带系统提示会自称官方模型，会话历史里还留着此前各家后端的自述。旧做法只在
「claude + 配了 Provider」时往消息上骑一块身份声明：

1. 切回 CLI 自身登录后不再注入——历史里最后一块声明还写着上一家（GLM），模型照着它答；
2. codex 从不注入，全凭历史与人设；
3. 声明里只有 Provider 名和家默认模型，按轮改的强度、CLI 实际用的模型都不在。

现在由 `workerd/lib/identity.cjs` 统一处理，**不在任何 Worker adapter 里**：

- `resolveRuntime()` 每轮按四层解析出本轮真实配置（本轮临时覆盖 > 持久选择 > Provider 默认）；
- `identityNote()` 生成同一块 `<system-reminder>` 身份声明（Worker / 接入方式 / 模型 / 强度），
  **每一轮、每个 Worker、不论 Provider 还是 CLI 登录**都骑在本轮用户消息末尾（resume 下
  `--append-system-prompt` 不生效，骑在消息上才每轮可见）；
- `metaOf()` 生成同一份 meta：start/done 事件的 `runtime`、assistant 行落库的 `meta`，
  App 气泡下的小字就是它——界面上的说法和模型被告知的说法出自同一个对象；
- CLI 登录且没指定模型时，用 CLI 自报的实际模型（claude 的 `system/init.model`）补上；
  走 Provider 时 CLI 报的只是请求名（端点会再映射），不当真。

模型回显到正文的身份块由 api 层 `stripRuntime` 剥掉；用户原文落库时本来就不带它。

## 新增一个 Worker

1. 写 adapter：`workerd/lib/<name>.cjs`，导出 `run({prompt, session, env, args, image, model,
   effort, onEvent, onSpawn})`——spawn CLI，把输出逐行 `JSON.parse` 交给 `onEvent`，返回
   `{session, text}`。adapter 不需要知道身份声明、meta、归一化事件。
2. 在 `workerd/lib/workers.cjs` 的 `WORKERS` 里注册一条描述：`id/label/vendor/efforts/loginCmd/
   wireApis/endpoint`，以及 `inject(provider)`（Provider → env/args）、`textOf(evt)`（取全量
   回复文本）、`modelOf(evt)`（取 CLI 自报模型，没有返回 null）。
3. rootfs 里装好 CLI（`runtime/`），按规矩 bump `workerd/server.cjs` 的 `VERSION`。

App、TUI、CLI 不用改：Worker 列表、强度档位、登录命令都从 `GET /workers` 来；回复文本走
归一化的 `letoy/text`（`/events` 里是 `chat.text`）事件。库表不再用 CHECK 钉死 worker 名
（老库启动时自动迁移掉），合法性由注册表校验。

## App 设置的类目

- 设置首页：**Worker**（大类下直接是 Worker 列表，每行一句四层摘要）→ 通用（语言：跟随系统 /
  中文 / English）→ 运行时（终端、检查更新）→ 关于。
- Worker 详情：概览（是什么 CLI、是否当前、下一条消息将使用）→ Provider（CLI 自身登录 +
  各 Provider 单选、增删改）→ 模型 → 思考强度 → CLI 登录。


## Codex GLM 运行时适配（0.30.73 / workerd 0.17.2）

- 智谱/Z.ai 官方的 Codex 端点是同站点 `/api/v1`，不同于 Anthropic 和 Chat Completions。
  注入时将已知官方旧路径纠正为 Responses 路径；不改数据库，不改代理商地址。
- GLM 选中模型由每轮临时 `model_catalog_json` 向 Codex 声明推理/工具能力，结束即删除。
  不覆盖用户的 `~/.codex/models.json`。禁用 GLM 不需要的 verbosity、推理摘要和内置 web search 请求。
  兼容目录里的 `supported_reasoning_levels` 与 `default_reasoning_level`。
- Codex 配置明确使用 API key / HTTP，限制请求和断流重试。error 重连提示不当作最终失败；
  turn.failed 立即结束本轮；成功退出却没有正文也明确报错。
- 无业务进展 120 秒超时终止进程组（重试日志和状态心跳不能延长等待）；
  command_execution / mcp_tool_call 工具任务允许最多 15 分钟静默，避免误杀编译。
  状态每 15 秒送到 App，显示启动、等待、处理或重试与经过时间，状态文字不写入回答正文。
- 官方资料：[智谱 Codex](https://docs.bigmodel.cn/cn/coding-plan/tool/codex)、
  [Z.ai Codex](https://docs.z.ai/devpack/tool/codex)。
- 验证真实 CLI（仅本地模拟 API，假 key、隔离 HOME）：
  `LETOY_TEST_CODEX_BIN=/path/to/codex node --test workerd/tests/codex-native.test.cjs`。
  该验证不代表生产 Provider/账号已验证。

## DeepSeek dsh Worker（0.39.96 / workerd 0.25.0-dsh）

调研结论：**可行，已接入**。dsh 是 DeepSeek 官方开源的 DeepSeek Harness（npm
`@deepseek-ai/dsh`，MIT/BSD，当前 0.2.2-rc.5），类 Claude Code 的编码 agent，插件化内核。
它的 headless profile 正好是 letoy adapter 要的形状：

| letoy 要的 | dsh 给的 |
|---|---|
| 一轮一进程、逐行 JSON | `dsh --profile headless --json -`（stdin 读任务）：`session/status/thinking/text/tool_call/tool_result/final` |
| 续聊 | `--session-id <id>`（首个 `session` 事件即得；未知 id 报 `does not exist` → 归 `resume_gone`） |
| Provider | deepseek-official 路由走 **Anthropic Messages**：`DEEPSEEK_API_KEY` + `DEEPSEEK_BASE_URL`（别家 Anthropic 兼容端点同样可接，非目录模型名也照发） |
| 模型 / 强度 | 无旗标，adapter 每轮写临时 `--patch`：`agent-default-model{provider,model,reasoningEffort}`；强度档 off/low/high/max，letoy 档就近映射（medium→high、xhigh→max、none→off） |
| CLI 自身登录 | headless 不用登录态，key 回落顺序是启动环境 → `<cwd>/.env` → `$DSH_HOME/.env`；`sh /workerd/dsh/login.sh` 把 key 写进 `~/.dsh/.env`，auth 探测读这个文件 |
| 权限 | `--permission-mode danger-full-access`（letoy「完全」）/ `read-only`（「只读」），`--approval-policy never` |
| 图片 | headless 只收文本；路径写进消息，模型用内置 `read_image` 工具读（经 Files API 上传；deepseek-flash 支持图像，纯文本模型会报 IMAGE_UNSUPPORTED_MODEL） |
| 思考过程 | `thinking` 事件 → 思考步骤（与 claude/codex 同一种 step） |

接入点（按「新增一个 Worker」的三步）：`workerd/lib/dsh.cjs`（adapter）、`workers.cjs` 注册
（`efforts: low/high/max`、`permissionModes: full/readonly`、`endpoint: anthropic`、
`installCmd`）、`steps.cjs` 的 `dshSteps` 与分段正文（每步一段；text 事件被 dsh 按 8KB 截断，
`final` 是末步无损全文，到 final 时替换末段）。身份块、meta、四层解析全部复用 identity.cjs，
adapter 只在 `session` 事件上补本轮模型（`modelOf` 取它），给 text/thinking 补 `letoyStep`。
同一 patch 关掉会话标题插件（每轮省一次 LLM 请求）；`DSH_TELEMETRY_DISABLED=1` 不替用户上报遥测。

坑：

- dsh 要求 **Node.js ≥24.9**。运行时自带 Node.js 24.24.0。下文介绍的独立安装器另行下载 v24.11.1，并校验 SHA-256。
- **体积**：npm 全量 1.3GB。其中 549MB 是 67 份重复的 zod（插件钉 4.6.6、个别依赖要 4.6.7，
  npm 去不了重）→ `overrides: {zod: 4.6.6}` 降到 691MB；再按 headless 组合求依赖闭包
  （`workerd/dsh/prune.cjs`，含 `# == <bundle>` 注释里的 profile bundle，缺了启动器整层跳过）
  并删 sourcemap → **231MB**。web/桌面/语音/LibreOffice 预览等都不在 headless 里。
- **沙箱**：proot 里没有 bubblewrap，内核多半不开 Landlock，dsh 的 workspace-write/read-only
  沙箱拒跑 bash（fail closed）。所以「完全」只能映射 danger-full-access（容器即沙箱，与 codex 同口径），
  「只读」下命令一律被拒、读文件照常——这是安全侧的失败。没有 acceptEdits 档。
- **输出上限**：deepseek 路由每次请求默认 `max_tokens=256000`，别家端点会拒（GLM：`[1210] max_tokens 参数非法，限制 [1,131072]`，11-23 真机）。
  非 `api.deepseek.com` 的端点由 adapter 在本轮 patch 里把 `llm-deepseek.maxTokens` 压到 32768，
  `LETOY_DSH_MAX_TOKENS` 可覆盖（workerd 0.25.1-dsh）。
- **冷启动**：每轮起一次 dsh（加载上百个插件），x64 开发机约 5 秒，手机会更慢（待真机实测）。

安装（可选包，不进 runtime bundle）：`sh /workerd/dsh/install.sh [--force]`——node 24 → npm 装
（默认 npmmirror，`LETOY_NPM_REGISTRY` / `LETOY_NODE_DIST` / `LETOY_DSH_VERSION` 可换）→ 瘦身 →
冒烟（不带 key 起一轮，见到 MISSING_CREDENTIAL 即插件全部起得来；失败就放回被挪走的包再测）→
原子换入 `~/.local/share/letoy-dsh/{node,app,bin/dsh}`。装在 /root（files/roothome）下，
换 rootfs/OTA 不丢；`/usr/local/bin/dsh` 软链只是终端便利，丢了重跑即可。App：未安装时聊天空态卡、
Worker 详情页给「安装 DeepSeek dsh」按钮（终端里跑 `installCmd`）；无原生登录页的 Worker
「登录」一律落到终端跑 `loginCmd`。

验证：`node --test workerd/tests/dsh.test.cjs`（假 CLI，事件样本取自真 dsh 输出）；CLI 集成测试仅覆盖
x64 上的模拟 Anthropic 端点（工具调用、读图、续聊换模型、强度、401、会话不存在），
**真 DeepSeek 账号与手机 arm64/proot 未验证**。
