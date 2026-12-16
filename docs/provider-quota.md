# Provider 余量显示（协议 14 / App 0.45.111 / workerd 0.29.0-quota）

设计口径如下：

1. 各家计费方式不同，余量可能按余额、套餐额度、token 包或次数显示。
2. 窗口标签不用「周」「月」，统一 **5h / 7d / 30d**（和「5h」同一套写法）。

## 一、三种显示 + 查不到

workerd 把各家归成 App 只认的四种形状，App 不按厂商分支：

| kind | 含义 | 小标签 | 来源 |
|---|---|---|---|
| `windows` | 额度窗口：每个窗口「已用 % + 重置时间」 | `5h 剩 62%`（取最紧的窗口） | Claude / ChatGPT 订阅、GLM Coding Plan、Kimi Code、MiniMax Token Plan |
| `balance` | 金额余额 | `¥23.5` / `$7.25` | DeepSeek、Moonshot 按量、302.ai、OpenRouter、硅基流动、GLM 按量、new-api 中转 |
| `packs` | 不重置的资源包（token / 次数） | `剩 1.2M` / `剩 120 次` | new-api 站点按 TOKENS 显示时 |
| `none` | 查不到 + 原因 + 本机统计 | `—` | Anthropic / OpenAI 官方 Key、百炼 / 火山 / 混元推理 Key、MiniMax 按量 Key、不认识的端点 |

窗口 id 统一：`5h`、`7d`、`30d`、`1d`，按模型或用途细分的带后缀（`7d-opus` → 标签 `7d·Opus`，GLM MCP 月次数 `30d-mcp` → `30d·MCP`）。按窗口时长归类（`windowId()`），不写死。

颜色三态（App 判定）：灰 = 高于预警线；橙 = 低于预警线；红 = 用完（窗口剩 0 / 余额 ≤ 0 / 账户不可用）。预警线默认：窗口和资源包剩 20%（资源包 10%）、余额 ¥10 / $1.5，每家可改或关。

## 二、workerd（`lib/quota.cjs` + `lib/quota-adapters.cjs`）

- `GET /quota[?refresh=1][&key=…]` → `{ items: [{ key, worker, providerId, name, source, active, quota }] }`。
  - 额度来源 = 每个 Worker 的 CLI 登录一行（`login:<worker>`，有凭据或该 Worker 正在用登录时）+ 每个 Provider 一行（`provider:<id>`）。`active` = 该 Worker 现在用的就是它。
  - 不带 refresh：直接回缓存，超过 10 分钟的在后台补查，查完推事件；带 refresh：等查完再回（刷新按钮）。
- 事件 `quota.changed {partial:true, items}`：只推变了的条目，App 按 key 合并。
- 每轮结束（`/chat` 的 end）刷新这个 Worker 当前那家；**只有客户端问过 `/quota` 之后才会去问厂商**（老 App / 纯 CLI / 测试不发外网请求）。
- 防抖：同一来源 1 分钟内不重复问；Claude 的 `/api/oauth/usage` 限流很严，单独放宽到 10 分钟。失败退避 3 分钟，并保留上次成功值、标 `stale` + 原因。
- 缓存按「适配器 + 凭据指纹」：同一把 Key 配在两个 Worker 下只问一次。
- 绝不刷新 OAuth token（refresh token 一次性，抢着刷会把 CLI 本体挤掉线）。Claude 凭据过期或被 429 时退回 `~/.claude.json` 的 `cachedUsageUtilization`（CLI 自己写的缓存）。
- 本机统计：`/chat` 每轮把 token 用量记进 assistant 行 meta（`tokens:{in,out}`，claude `result` / codex `turn.completed` / dsh 每步 `step_end` 累加）和 `providerId`；`store.tokenStats()` 给「查不到」的来源合计今天 / 近 7 天。

### 适配器一览（按 baseUrl 主机名分发）

| 主机 | 查法 |
|---|---|
| Claude CLI 登录 | `GET api.anthropic.com/api/oauth/usage`（Bearer + `anthropic-beta: oauth-2025-04-20`）→ five_hour / seven_day / seven_day_opus / seven_day_sonnet |
| Codex CLI 登录 | `GET chatgpt.com/backend-api/wham/usage`（Bearer + `ChatGPT-Account-Id`）→ primary / secondary 窗口按 `limit_window_seconds` 归类 |
| dsh CLI 登录 | `$DSH_HOME/.env` 的 DeepSeek Key → DeepSeek 余额 |
| `deepseek.com` | `/user/balance`，人民币/美元钱包取有钱的一条 |
| `moonshot.cn` / `moonshot.ai` | `/v1/users/me/balance`（国内元 / 国际美元）；路径含 `/coding` 走 Kimi Code |
| `api.kimi.com` / `api.kimi.ai` | `/coding/v1/usages`，新旧两种返回都认（次数 / 比例） |
| `bigmodel.cn` / `z.ai` | `/api/monitor/usage/quota/limit`（Authorization 不带 Bearer）；没有 Coding Plan 改查 `/api/biz/account/query-customer-account-report` |
| `minimaxi.com` / `minimax.cn` / `minimax.io` | `/v1/token_plan/remains`，失败退旧 `coding_plan/remains`；优先 `*_remaining_percent`（两个接口的 usage_count 语义相反）；`sk-api-` 按量 Key 直接查不到 |
| `302.ai` | `/dashboard/balance`（PTC≈USD）；401/403 提示去控制台给 Key 勾「账户余额」 |
| `openrouter.ai` | `/api/v1/credits`（Management key）→ 被拒退 `/api/v1/key` 的 Key 消费上限 → 都没有就查不到 |
| `siliconflow.cn` / `.com` | `/v1/user/info`；三项全 0 按查不到（社区反映接口可能已恒回 0） |
| `anthropic.com` / `openai.com` / `aliyuncs.com` / `volces.com` / `tencent*.com` | 已知查不到，不发请求，给原因 + 控制台链接 |
| 其他 | 中转站兜底：new-api `/api/usage/token/`（按 `/api/status` 的单位换算）→ OpenAI 兼容 `/v1/dashboard/billing/subscription` + `usage` → 都不行就查不到 |

## 三、App

- `Quota.kt`：数据模型、`QuotaHub`（进程级单例：items、刷新、横幅、跌破提醒判定）、`QuotaPrefs`（预警线、开关、「本周期提醒过」）、`QuotaText`（文案）、`QuotaNotify`（独立「余量提醒」通知渠道）。
- `ui/QuotaUi.kt`：小标签、详情卡、剩余条、横幅、顶栏 `TopBarQuota`。
- `ui/QuotaPage.kt` + `QuotaActivity`：设置 → Provider 余量（订阅额度 / API 余额两组，点行展开详情与预警线档位，提醒开关三个）。
- 接线：聊天页顶栏副标题末尾小标签（点开浮窗）；顶栏下一次性横幅；抽屉 Worker 浮窗每行末尾余量（浮窗加宽到 292dp）；设置页 Worker 卡下面一行入口；`ChatState` 收 `quota.changed` 转给 `QuotaHub`（只主聊天页那份，悬浮框不重复判提醒），`hello` 与回前台时拉一遍。
- 提醒规则：只看各 Worker 正在用的那家。从线上跌到线下提醒一次（LOW），归零再提醒一次（OUT）；周期 = 最紧窗口 + 重置点（10 分钟粒度），余额 / 资源包回到线上即清零重新计。App 可见时出横幅，不可见时发系统通知（点开进余量页并展开那一家）。

## 四、没做 / 待实测

- 只用推理 Key 查不到的（Anthropic / OpenAI Admin Key、云厂商 AK/SK）不做：要用户另填高权限凭据。
- 设计稿里的「自动刷新频率」设置项没做：改成每轮结束自动刷新 + 回前台 / 打开浮窗时刷新，后台不常驻轮询。
- 通知上的「本周期不再提醒」按钮没做（本来就每周期只提醒一次）。
- 各家接口都没用真 Key 调过（调研文档 §16 列了待实测点）：Claude oauth/usage 的限流与 setup-token 是否有 `user:profile`、Kimi Code 是否必须带 UA、MiniMax 计数语义、GLM 积分制字段、硅基余额是否恒 0、OpenRouter `/credits` 普通 Key 是否必拒。真机验收时逐家点一次「刷新」看结果。
