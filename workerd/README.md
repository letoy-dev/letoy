# workerd

letoy 唯一常驻 supervisor（Node，零 npm 依赖）。UDS 上提供：

- `GET /health`、`GET /hello`（proto/版本握手）。/health 带活体指标：
  `{ok, workerd, uptimeMs, sessions, dbBytes, ptySessions}`（App 主页轮询、
  CLI 判断「真活着」用；startedAt/ptyStats 缺省时 uptimeMs=null、pty=0）
- `POST /chat`（claude / codex / dsh / agy，ndjson 流；协议 3 起 `session`
  用 letoy 会话 id，adapter 的 resume token 只落库不外透；协议 4 起
  激活的 Provider 自动注入——claude 走 `ANTHROPIC_BASE_URL/_AUTH_TOKEN/_MODEL`
  环境变量，codex 走 `exec -c model_providers.letoy.*` 参数 + 密钥环境变量）
- `GET /sessions?worker=claude|codex`、`POST /sessions {"worker"}`
  （协议 9 起全链 engine→worker 改名：字段/查询参数/错误码——`?engine=`、
  `bad_engine` 等旧名已废）
- `GET /sessions/<id>`（会话 + 历史）、`DELETE /sessions/<id>`
- `POST /sessions`、`POST /chat` 可带 `cwd`（绝对路径且已存在的目录），新会话默认 `/root`，
  续聊省略则保留原目录。错误返回 `400 {"error":"no_such_dir"}`；列表/详情均带 `cwd`。
  切目录保留 letoy 会话 id 和历史，清 CLI resume 句柄并开新 CLI session，同时发
  `letoy/context-reset`、`chat.context-reset`（`reason:"cwd_changed"`、`cwd`）。
- `PATCH /sessions/<id> {"title":"新标题"}`：去首尾空白、非空、截断 80 个 Unicode 字符，
  返回 `{session}` 并广播 `{type:"sessions.changed",session:"<id>"}`。
- assistant 消息带 `status:"ok"|"error"|"stopped"`，旧行默认 `ok`；
  `/chat` 的 done/error/stopped 和 `/events` 的 chat.done/chat.error/chat.stopped 同带 status。
  停止时即使正文为空也落 assistant 行。
- `GET /workers`（协议 10）：Worker 注册表 + 每个 Worker 的四层视图
  `{id,label,vendor,efforts,loginCmd,wireApis,endpoint, selection:{providerId|null,model,effort},
  provider, loginProvider, effective:{worker,auth:provider|login,name,model,effort?}}`；`effective` = 下一轮
  实际会用的配置（App 胶囊 / TUI 状态栏直接显示）。协议 11 起 `provider` 视图为
  `{id,name,model,effort,models:[{id,name,efforts[],defaultEffort}],modelsFetchedAt}`（结构化目录）；
  CLI 自身登录也是内置 Provider（`loginProvider`，`kind:"login"`、`id:null`，另带 `observedModel`、`fetchable`）
- `GET /workers` 每项另带 `permissionMode`（默认 `full`）；
  `PUT /workers/<id> {"permissionMode":"full"|"acceptEdits"|"readonly"}` 只接受该字段，
  落库并广播 `{type:"workers.changed",worker:"<id>"}`。
  Claude 三档分别用 `--permission-mode bypassPermissions/acceptEdits/plan`；full 另带
  `--dangerously-skip-permissions` 和环境变量 `IS_SANDBOX=1`，兼容 root 下的放开方式。
  Codex full/acceptEdits 均用 `-c sandbox_mode="danger-full-access"`，readonly 用
  `-c sandbox_mode="read-only"`；与 Provider 无关，每轮只注入一次。
- `POST /workers/<id>/selection {"providerId"?,"model"?,"effort"?}`（协议 10）：四层一次提交、原子落库，
  App/TUI/CLI 共用。providerId 字符串=激活、`null`=改走 CLI 自身登录、省略=不动；model/effort
  `''`/`null`=回默认档、省略=不动。协议 11 起模型/强度落**激活 Provider 自己的列**——每家记得
  自己的选择，换家即换到那家上次的选择（不再清默认）。强度档按「目录里该模型自带的 efforts」
  校验（`identity.effortOptions`），目录没有用 Worker 注册表兜底。广播 `selection.changed`
- `/chat` 的 `model`/`effort` 只是**本轮临时覆盖**（省略=用持久选择）；流里每条文本事件后跟一条
  归一化 `{type:'letoy',event:'text',text}`（全量文本），start/done 带 `runtime`（同 effective 形状）。
  四层解析与「运行时身份」块见 `lib/identity.cjs`、`docs/worker-layers.md`
- `GET /providers`（API key 脱敏，只回尾 4 位 `keyHint`；models 为结构化目录 + effort + modelsFetchedAt）
- `POST /providers {"name","worker","baseUrl","apiKey","model"?,"effort"?,"models"?,"wireApi"?}`
  （创建；同 Worker 首条自动激活；models 收 entries 数组或逗号串，清洗/强度推断见 `lib/models.cjs`）
- `POST /providers/<id>` 或 `PUT /providers/<id>`（更新；`apiKey`/`models`/`effort`
  省略=保持不变；Worker 不可改）。创建/更新的有效 apiKey 为空且未带 `noKey:true` 时
  返回 `400 {"error":"api_key_required"}`；清空已有 key 需显式 `apiKey:"",noKey:true`。
- `POST /providers/<id>/activate`、`/deactivate`（一个 Worker 同时只有一条激活）
- `POST /providers/<id>/fetch-models`（协议 11）：用该 Provider 的 baseUrl+key 问端点要模型清单
  （Anthropic/OpenAI 风格 `/v1/models`，候选 URL 与双认证见 `lib/models.cjs`；GLM 风格的
  `effort.supported_levels` 收作强度档，缺省按模型 id 家族推断）。整表替换目录并记拉取时间；
  原选中模型被刷掉时回默认档并广播 `selection.changed`。失败 502 带原因
- `POST /workers/<id>/fetch-models`：内置 CLI 登录 Provider 主动拉取模型目录（目前 Codex 通过
  `codex debug models` 刷新本机 models_cache.json）；不支持的登录方式回 `400 login_models_unsupported`。
  成功广播 `providers.changed` / `selection.changed`，失败 502 带原因
- `DELETE /providers/<id>`
- 能力管理与共享记忆（协议 13，设计见 `docs/capabilities-memory.md`）：MCP 服务器 / Skills / 记忆是
  Worker 之上的 letoy 级资产，所有 Worker 通用。`GET /caps`（MCP 表、Skill 列表、记忆开关与条数、
  各 Worker 能否挂 MCP）；`POST|PATCH|DELETE /caps/mcp/<名>`；`GET|POST|PATCH|DELETE /caps/skills/<名>`
  （库在 `$HOME/.letoy/skills/<名>/SKILL.md`）；`GET|POST /memory`、`PATCH|DELETE /memory/<id>`、
  `POST /memory/settings {enabled}`。变更广播 `caps.changed` / `memory.changed`。
  每轮 MCP 由各 adapter 翻译（claude `--mcp-config`、codex `-c mcp_servers.*`、dsh patch 插
  `dsh-mcp-client`）；记忆 + Skills 索引在 CLI 新会话或内容变了时骑在用户消息尾（`lib/caps.cjs`）
- Provider 余量（协议 14，设计见 `docs/provider-quota.md`）：`GET /quota[?refresh=1][&key=login:<worker>|provider:<id>]`
  → 每个 CLI 登录 / Provider 一行，`quota.kind` ∈ windows（5h/7d/30d 窗口）| balance | packs | none（带原因与本机统计）。
  厂商适配在 `lib/quota-adapters.cjs`（按 baseUrl 主机名分发）；每轮结束刷新当前那家，变了广播 `quota.changed`
- 协议 16 新增 `POST /runtime/prepare-update`。有运行中会话时返回 409，空闲时预留 30 秒给 App 停服，期间新聊天返回 `runtime_updating`。
- 多图（协议 15）：`POST /chat` 收 `images: ["/media/a.jpg", …]`（一条最多 9 张、去重、逐张走白名单校验，超了 400 `too_many_images`）；
  老字段 `image`（单张）照收，两个都带以 `images` 为准。库里 `messages.media` 单图存路径、多图存 JSON 数组，
  `GET /sessions/<id>` 的消息给 `images`（全量）+ `media`（首图，给只认单图的老客户端）；重试带回全部图。
  adapter：claude 每张一个 image block、codex 每张一个 `-i`、dsh 把路径按顺序交给 read_image

会话/消息/Provider 存 `node:sqlite`（单一事实源；`LETOY_STATE_DIR`，
App 侧 bind 到 guest `/state`）。Provider 口径：一个 Provider =
一条认证；没配 Provider 的 Worker 走 CLI 自身登录（claude OAuth / codex ChatGPT）。
`/chat` 同一 letoy 会话同时只跑一轮，in-flight 时第二辆 409 `session_busy`。

## letoy-cli（第三客户端）

rootfs 里 `/usr/local/bin/letoy`（App 释放 workerd 时写的 wrapper → 真身
`/workerd/cli/letoy.cjs`，随 workerd 热升级）。ssh 登录或 proot shell 里用：

```sh
letoy                    # 全屏 TUI：Worker → 会话 → 聊天，和 App 实时同步（/help 看命令）
letoy -m "msg" [-n] [-s <id>] [-w <worker>] [--model <名>] [--effort <档>] [--cwd <绝对目录>]   # 单轮，脚本友好
letoy sessions [-w <worker>]   # 列会话（id 列是 8 位前缀，-s 直接可用）
letoy workers                  # 各 Worker 当前的 Provider / 模型 / 强度
letoy providers                # 按 Worker 列 Provider，● = 正在用（含「CLI 自身登录」）
letoy memory [add|edit|rm]     # 共享记忆（agent 也用它自己记；来源取 LETOY_WORKER）
letoy mcp [add|on|off|rm]      # MCP 服务器（对所有 Worker 生效）
letoy skills [on|off|rm]       # Skills
```

协议 10 起有哪些 Worker 由 `GET /workers` 决定，CLI/TUI 不再写死 claude/codex；
未知 `-w` 会报出可选项。TUI 的 `/provider`（列表含「CLI 自身登录」）、`/model`、
`/effort` 写的是 `POST /workers/<id>/selection`——和 App 共用、落库的同一份四层选择，
任一边改了另一边经 `/events` 的 `selection.changed` 立刻跟上；状态栏显示服务端解析的
`effective`（下一轮实际用的「家 · 模型 · 强度」），每轮收尾注记带本轮 `runtime`。
`letoy -m` 的 `--model/--effort` 只是本轮临时覆盖（`/chat` body），不改共用选择。
回复正文只认归一化的 `letoy/text`（/events 里是 `chat.text`），不按 Worker 解析各家事件。
`-s` 给完整 id 或唯一前缀都行，Worker 自动跟会话走。
TUI 顶栏和会话列表显示 cwd 尾段；`/rename` 进入一行标题输入，Enter 保存、Esc 取消。

## 运行时 OTA（App 侧）

版本协议极简：下载源旁放 `<bundleUrl>.version` 文本文件，首行 = 最新版本号
（与 files/runtime-version.txt 首行比对，不等即有新版）。不依赖 GitHub API。
更新流程在 App 侧 RuntimeUpdate：停 workerd（rootfs 被 bind 占着，不腾出来
tar 换名会失败）→ 复用安装器下载/校验/解压/原子换名 → 拉起（失败恢复旧版）。

## PTY 网关（内嵌终端）

workerd 起来时顺手在第二个 UDS（`LETOY_PTY_SOCK`，默认与 workerd.sock 同目录
`pty.sock`）上开终端网关；起不来（无 /dev/ptmx 或 util-linux）只告警不挡主服务。
**不走 HTTP**——终端是全双工字节流，用最小二进制帧：

```
帧 = 1B 类型 + 2B 大端长度 + payload
客户端→服务端：'i'（输入 UTF-8，空帧也触发建会话）、'r'（"cols,rows" 活缩放）
服务端→客户端：'o'（终端原始输出，超长输出拆成多个帧）
双向：'j'（下面的 JSON 控制消息，UTF-8）
```

JSON 协议（id 为服务端生成的 UUID，时间戳为 Unix 毫秒）：

| 方向 | JSON 形态 | 说明 |
| --- | --- | --- |
| 客→服 | `{"type":"create","cols":100,"rows":40,"run":"shell","ephemeral":false}` | 新建并 attach；尺寸可省略，默认 100×40。`run` 白名单：`shell`（bash，默认）\| `cli`（letoy TUI，退出即会话结束）；`ephemeral:true` = 最后一个连接断开即结束会话（电脑 adb 接入用，见 docs/adb-attach.md） |
| 客→服 | `{"type":"attach","id":"<id>"}` | attach 已有会话；先收到 attached，再回放 o 帧，随后续流 |
| 客→服 | `{"type":"detach"}` | 仅断开当前连接的 attach，保留 shell；连接断开也等价 detach |
| 客→服 | `{"type":"end","id":"<id>"}` | 显式结束指定会话，杀进程组并移除缓冲 |
| 客→服 | `{"type":"list"}` | 列全部会话，不创建 shell |
| 服→客 | `{"type":"attached","session":{"id":"<id>","cols":100,"rows":40,"run":"shell","ephemeral":false,"createdAt":0,"lastActiveAt":0,"attached":true}}` | create/attach 确认 |
| 服→客 | `{"type":"list","sessions":[{"id":"<id>","cols":100,"rows":40,"createdAt":0,"lastActiveAt":0,"attached":false}]}` | attached 表示至少一个连接已 attach |
| 服→客 | `{"type":"detached","id":"<id>"}` | detach 确认；原本未 attach 则 id 为 null |
| 服→客 | `{"type":"ended","id":"<id>","reason":"ended"}` | reason 为 ended/exit/evicted/idle/shutdown/spawn_failed；通知当前 attach 的连接及 end 请求方 |
| 服→客 | `{"type":"error","error":"not_found","id":"<id>"}` | attach/end 的 id 不存在 |
| 服→客 | `{"type":"error","error":"bad_json"}` | JSON 无法解析 |
| 服→客 | `{"type":"error","error":"bad_message"}` | 未知控制消息或非对象 |
| 服→客 | `{"type":"error","error":"spawn_failed","message":"<详情>"}` | shell 启动失败，随后 ended |

会话由 `script -qec bash /dev/null` 分配，TERM=xterm-256color；每会话保留最近
200 个换行或 64KiB 输出（先达到的上限为准）。支持多个连接 attach 同一会话；每个连接
只能 attach 一个会话。新建另一会话或 attach 另一 id 时，原会话仅 detach。
`maxSessions=4`，满员优先逐出未连接会话中 lastActiveAt 最早者，全在连才逐出创建最早者。
无连接且无输出/输入满 24h 才回收（detach 重新计时，默认每分钟检查）。会话在 workerd
进程内保活，workerd 重启不保留。旧 i/r/o 客户端仍可用，首个 i 建会话；发送 j 才启用
JSON 响应，旧客户端无需处理 j。resize 尺寸限制 cols=20..400、rows=10..200。

实机踩坑（0.9.2）：前台跑着 readline raw mode 程序时断开，pty 挂断的
SIGHUP 偶发经 proot 泄漏给 workerd 把它杀死——server.cjs 显式忽略 SIGHUP
（workerd 从不在前台 tty 上，挂断对它无合法含义）。cli.test.cjs 有回归。

## 运行

```sh
node server.cjs                 # UDS 默认 ~/.local/state/letoy/workerd.sock
LETOY_TCP=127.0.0.1:8790 node server.cjs   # 可选 localhost TCP 口（默认关）
curl --unix-socket ~/.local/state/letoy/workerd.sock http://localhost/hello
```

## 测试

```sh
node --test tests/*.test.cjs
```
