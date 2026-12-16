# 聊天页登录状态、空态引导与发送拦截

> 历史设计稿，基于 App 0.32.82 和 workerd 0.19.1。文中的行号对应当时的版本。

---

## 0. 设计取舍

| # | 原方案 | 结论 | 要点 |
|---|---|---|---|
| 1 | 不订阅 /events，按时机拉 /workers | **采纳**，但④不用新加 | 见 §1 |
| 2 | 未就绪空态换引导卡 | **采纳 + 补漏** | 有消息时空态不显示 → 另加「输入框上方提示条」，否则老会话里过期就看不到引导 |
| 3 | 本地拦截 + 409 兜底 + 错误气泡带行动钮 | **改** | 409/503 会撤回气泡，**没有气泡可挂按钮**；按钮只挂在「跑起来后才发现鉴权失败」的 error 事件（带 `code`）上 |
| 4 | Worker 页登录卡显示登录态 | **纳入**（零新接口，WorkerRepo.load 已拉 /workers） | 见 §6 |

### 1. 数据流——采纳，修正与坑

**1a. ④ 已经存在。** `ChatState.pollHealth` 每 3 次（`pollCount % 3`，每轮约 2s + RTT ≈ 6–7s）就调一次
`reloadConfig(quiet = true)`，后者 GET `/workers` + `/providers`。所以只要 `parseWorker` 把 `auth`
解析出来，15s 兜底已经变成约 6s 兜底，**不用新加计数器**。①（resumed → syncFromPrefs → reloadConfig）
同理已在。从 LoginActivity/终端/设置返回 = ChatPage 重新 resumed，②也已被①覆盖。只需补③：
send 被 409/503 拒后立刻 `reloadConfig(quiet = true)`。

**1b. 轮询开销不只是 statSync。** `auth.get → probe()` 不带 `?probe=1` 时确实没有 CLI 子进程，但每次每个
Worker 都会：
- claude：`readFileSync + JSON.parse` `~/.claude/.credentials.json`、`state/claude-oauth-token`、
  **`~/.claude.json`**（取 `oauthAccount.emailAddress`）。`~/.claude.json` 里有 CLI 的项目历史等，
  重度用户上百 KB 到 MB 级；
- codex：读 `~/.codex/auth.json` + base64 解 id_token；
- 两边：bin 的 `accessSync + statSync`，`signature()` 再 stat 1–2 个文件。

App 前台时每 6–7s 一次，量级可接受（UDS 本地、单线程 node 也就几毫秒）。workerd 可进一步优化探测开销。
`probe` 结果按「credentials/auth.json/.claude.json/bin 的 mtime+size 签名」
缓存，签名不变直接返回，`~/.claude.json` 一旦变大就不用每次解析。

**1c. 别的坑：**
- **旧 workerd 兼容**：<0.19 的 /workers 不带 `auth`。解析成 `auth = null`，**null 一律当就绪**（不拦、
  不出引导），由服务端兜底。fallback 列表（workerd 没起来时）同样 `auth = null`。
- **冷启动闪烁**：进程刚起、/workers 还没回来时 auth=null → 先显示问候，几百毫秒后变引导卡。用
  `Crossfade`（≈200ms）过渡，不要硬切。ChatState 是进程单例，热启动时上次的 auth 还在，不会闪。
- **陈旧窗口**：用户在 TUI 里刚登录，最多约 6s 内 App 仍显示未登录。本地拦截时要**顺手**
  `reloadConfig(quiet = true)`，刷回来是就绪就自动收起提示（不自动重发，用户再点一次）。
- **`unknown` 服务端算 ready**（`ready: state==='ready'||'unknown'`，/chat 也不拦）。App 判断用服务端的
  `ready` 字段，不要自己从 state 推，两边口径就不会分叉。`unknown` 不出引导卡（理由见 §2.5）。
- **`no_api_key` 服务端 /chat 不拦**（只拦 `cli_missing` 和 login 模式的 `not_logged_in/expired`）。
  创建 Provider 时 key 必填，所以实际几乎碰不到，App 本地拦一下就够了，不用改 workerd。
- **`expired` 有两种来源**：凭据文件里 `expiresAt` 已过且没有 refreshToken；或者跑起来发现鉴权失败后
  `auth.invalidate()`，只记在内存里。后一种 workerd 重启就清掉，清掉后会再显示就绪，下一轮再失败
  再标一次，能自愈，可以接受。
- **`!alive`（workerd 不在）时**保留上次的 auth，不清空。顶栏副标题已经显示「离线」，引导卡不要因为
  离线就消失又出现。
- **不订阅 /events 的代价**：auth.changed 本来就是惰性广播，App 轮询 /workers 时服务端顺带 diff 并
  广播，TUI 等其他订阅方还能借光，没有坏处。确认不订阅。

### 实现要点（数据）
- `WorkerRepo.kt`：新增
  ```kotlin
  data class WorkerAuth(val mode: String /*login|provider*/, val ready: Boolean, val state: String,
                        val email: String?, val plan: String?,
                        val loginState: String?, val loginEmail: String?) // 来自 auth.login，provider 模式下给 Worker 页用
  ```
  `WorkerInfo` 加 `val auth: WorkerAuth? = null`。`parseWorker` 解析 `w.optJSONObject("auth")`，没有就是 null。
- `ChatState`：派生 `val gate: WorkerAuth? get() = currentWorker.auth?.takeIf { !it.ready }`
  （非 null = 需要引导）。不新增可观察状态，`workers` 已经是 `mutableStateOf`。
- `ChatState`：新增 `var authNudge by mutableStateOf(0)`（每次拦截 +1，UI 拿它触发提示条动效，见 §3）。
- `ChatState`：`modelSheetOpen` 从 `InputBar` 的局部 `remember` **提到 ChatState**（再加 `sheetStartAdding:
  Boolean`），因为空态卡和提示条都要能打开浮层，并且要能直接进到「添加 Provider」表单。

---

## 2. 空态引导卡（消息列表为空时）

### 2.0 判定
```
auth == null || auth.ready      → 品牌问候（现状，不变）
否则按 auth.state：
  cli_missing                   → §2.3（不论 mode）
  not_logged_in / expired       → §2.1 / §2.2（只会在 mode=login 出现）
  no_api_key                    → §2.4（mode=provider）
```
已选 Provider 且 key 有效的 Worker，CLI 没登录也是 `ready`（服务端已经按 mode 处理），**不需要 App 再判断**。

### 2.1 布局（所有未就绪状态共用一个骨架）
居中位置、留白规则跟现在的空态一致（`padding(top = topInset, bottom = inputHeight)`，左右 32dp），宽度上限 360dp：

```
          ┌──────┐
          │ logo │   56dp 品牌黄圆（同现空态），右下角叠 20dp 状态角标（见各状态）
          └──────┘
             16dp
     标题（headlineSmall，onSurface，居中）
             8dp
  说明（bodyMedium，onSurfaceVariant，居中，最多 3 行）
             24dp
 ┌───────────────────────────────────┐
 │  主行动（FilledTonalButton，满宽）    │  48dp 高
 └───────────────────────────────────┘
             8dp
        次行动（TextButton，满宽）
```
- 视觉复用：按钮样式跟 SetupPage 底部一致（FilledTonal + TextButton）。**不**用 ConnectCard 叠三张卡，
  因为空态在聊天页中间，三张卡太重，CONNECT 步的多选在向导里已经做过了。
- 角标：surface 底 + 2dp surface 描边的圆，里面放 14dp 图标，颜色见下。没有合适图标的话退化成纯色圆点。
- 不显示账号邮箱（未就绪时通常拿不到）；`expired` 有邮箱时写进说明里（见 2.3）。

### 2.2 not_logged_in
- 角标：钥匙/锁形，`outline` 色
- 标题：zh「连接 %1$s」/ en「Connect %1$s」（%1$s = Worker label，如 Claude Code）
- 说明：zh「登录账号或填一个 API Key，就能开始对话。」/ en「Sign in or add an API key to start chatting.」
- 主行动：zh「登录 %1$s」/ en「Sign in to %1$s」。claude、codex 打开 `LoginActivity(worker, from="chat")`；其他
  Worker（注册表扩展的）打开 `TerminalActivity(cmd = loginCmd)`
- 次行动：
  - 该 Worker **已有** Provider（`providers.any { it.worker == worker }`）：zh「改用已有 Provider」/ en「Use a saved provider」，打开 ModelSheet（列表页）
  - 没有：zh「使用 API Key」/ en「Use an API key」，打开 ModelSheet 并直接进入添加表单（`sheetStartAdding = true`）

### 2.3 expired
- 角标：时钟/感叹号，`error` 色
- 标题：zh「%1$s 登录已过期」/ en「%1$s sign-in expired」
- 说明：有 email 时 zh「%1$s 的登录需要重新确认。」/ en「The session for %1$s needs to be renewed.」；
  没有 email 时 zh「重新登录后即可继续对话。」/ en「Sign in again to keep chatting.」
- 主行动：zh「重新登录」/ en「Sign in again」（入口同 2.2，LoginActivity 会自己处理 already_logged_in/复用作业）
- 次行动：同 2.2

### 2.4 cli_missing
- 角标：扳手/下载，`error` 色
- 标题：zh「%1$s 未安装」/ en「%1$s isn't installed」
- 说明：zh「运行时里找不到 %1$s 命令行。检查运行时更新，或换一个 Worker。」/
  en「The %1$s CLI is missing from the runtime. Check for a runtime update, or switch workers.」
- 主行动：zh「检查运行时更新」/ en「Check runtime update」，打开 `SettingsActivity`。建议加 extra
  `checkUpdate=true`，进页自动触发 `checkUpdate()`；不加也行，用户手动点一下
- 次行动：zh「切换 Worker」/ en「Switch worker」，打开抽屉（Worker 胶囊在抽屉里）。只剩一个 Worker 时不显示

### 2.5 no_api_key
- 角标：钥匙，`outline` 色
- 标题：zh「%1$s 缺少 API Key」/ en「%1$s needs an API key」（%1$s = Provider 名，取 `effective.name`）
- 说明：zh「当前 Provider 没有可用的 Key，补上后即可对话。」/ en「The selected provider has no key. Add one to continue.」
- 主行动：zh「去填写 Key」/ en「Add key」，打开 `WorkerDetailActivity(worker)`（ModelSheet 没有编辑表单，Provider 编辑在详情页）
- 次行动：zh「改用账号登录」/ en「Sign in instead」，打开 LoginActivity（`useAfterLogin=true` 会把选择切回 CLI 登录）

### 2.6 unknown——不出卡
服务端判为 ready、/chat 也不拦，所以 App 显示**正常问候**。理由：unknown 来自凭据文件解析异常（坏 JSON、
权限），probe 的注释写明是「宁可放行」；如果真没登录，第一轮会以 error 事件 `code=not_logged_in`
回来（§4 的气泡按钮接住），之后 invalidate 会把状态变成 expired，引导卡和提示条就自然出现了。
如需调试可见：TopBar 副标题不变，Worker 页登录行显示「状态未知」（§6）。

### 2.7 加载中/离线
- `loadingHistory`：沿用现规则，不显示任何空态
- auth=null：问候
- `!alive`：卡片按上次已知的 auth 显示，不切换

### 实现要点
`ChatPage.kt` 163–174 的空态块抽成 `EmptyState(state, onOpen)`，内部 `Crossfade(targetState = gate?.state)`。
`ChatPane` 需要拿到 `onOpen` 和 `drawer`（为了「切换 Worker」），从 `ChatPage` 传下去。

---

## 3. 发送拦截

### 3.1 提示条（新组件，挂在 InputBar 上方）
只要满足 `gate != null` **并且消息列表非空**（列表为空时空态卡已经在说同一件事，不再重复）就常驻显示：

```
╭──────────────────────────────────────────────╮
│ ●  Claude Code 登录已过期          [ 重新登录 ] │   48dp，左右 12dp
╰──────────────────────────────────────────────╯
             8dp
╭─ 输入卡（现状） ──────────────────────────────╮
```
- 容器：`surfaceContainerHigh`，16dp 圆角，左右与输入卡对齐，**不带投影**（避免悬浮元素在动画期间产生投影）
- 左侧 8dp 圆点：expired/cli_missing 用 `error`，其他用 `outline`
- 文案（bodyMedium，单行省略）：直接用 §2 各状态的**标题**
- 右侧 TextButton = 该状态的**主行动**（次行动不进提示条，想要的话去空态或浮层）
- 进出场：`AnimatedVisibility(expandVertically + fadeIn)`；高度变化会改 `inputHeight`，
  reverseLayout 底锚自动跟随，不需要额外补偿

### 3.2 拦截行为（`send()` 首行判断）
```
if (gate != null) {
    authNudge++                 // UI：提示条/空态卡抖一下 + 主按钮高亮 600ms
    reloadConfig(quiet = true)  // 顺手刷新，处理陈旧窗口
    return                      // 不加气泡、不清输入、不清待发图、不发网络请求
}
```
- **呈现**：
  - 有消息 → 提示条水平抖动（±6dp，3 次，300ms），同时 `performHapticFeedback(REJECT)`（API<30 退化为 `LONG_PRESS`）
  - 空态 → 空态卡的主按钮做一次 scale 1→1.04→1 的脉冲 + 同样的触感
  - **不弹 Toast、不弹对话框**：引导已经在屏幕上了，再弹一层是噪音；对话框还会打断用户打字
- **发送钮视觉**：未就绪时**不**置灰。置灰会让人以为「没输入」；保持可点，点了才有上面的反馈
  （这也是用户最容易注意到引导的时刻）
- 键盘保持弹起，输入不动

### 3.3 服务端 409/503 兜底（本地以为就绪、服务端不认）
走 `send()` 的 catch，`touchedStore=false`，触发撤回流程：用户气泡和回复占位撤掉、原文回填输入框。改动只有一处：
```
val ue = e as? UdsException
if (ue?.ecode == "not_logged_in" || ue?.ecode == "worker_missing") {
    // 不 Toast；本地状态是陈旧的 → 立即刷新，刷回来 gate 非空，提示条/空态卡自然出现
    reloadConfig(quiet = true); authNudge++
} else Toast(...)            // 其他错误保持现状
```
- 刷新回来如果仍然 ready（极端情况：服务端判定在两次请求之间又变了），就退回 Toast 显示
  `friendlyErr` 文案，保证一定给出交代
- `friendlyErr` 改成按 `ecode` 翻译，**不再用 `m.contains("session_busy")` 子串匹配**（session_busy
  和 not_logged_in 都是 409，靠子串容易误判）：

| ecode | zh | en |
|---|---|---|
| session_busy | （现有 chat_session_busy） | （现有） |
| not_logged_in | %1$s 还没登录 | %1$s isn't signed in |
| worker_missing | %1$s 未安装，检查运行时更新 | %1$s isn't installed — check for a runtime update |
| auth_failed | API Key 无效或已失效 | The API key was rejected |
| 其他 | 原样 message | 原样 message |

---

## 4. 错误气泡行动钮（跑起来之后的鉴权失败）

场景：已经落库、CLI 跑起来以后才发现鉴权失败，workerd 发 `{event:"error", code:"not_logged_in"|"auth_failed"}`
并且 `auth.invalidate()`。这时用户气泡和错误回复都**留在**列表里，只有这种情况有气泡可以挂按钮。

- `ChatMessage` 加 `var action by mutableStateOf<String?>(null)`，取值 `"login"` 或 `"provider"`
- `send()` 的 `"error"` 分支读 `j.optString("code")`：
  - `not_logged_in` → action = `login`
  - `auth_failed` → action = `provider`
  - 同时 `main.post { reloadConfig(quiet = true) }`，提示条随即出现
- 视觉：错误正文下方 8dp，一颗 `OutlinedButton`（小号：32dp 高、labelLarge、左右 12dp），左对齐，放在操作行（复制·meta·时间）之前
  - login：zh「去登录」/ en「Sign in」→ 同 §2.2 主行动
  - provider：zh「检查 API Key」/ en「Check API key」→ `WorkerDetailActivity(worker)`
- **只在本次进程的实时气泡上显示**。重新加载历史后，错误文本是普通 assistant 正文，没有 code，按钮会消失。
  此时提示条仍然可见。若要保留重试按钮，需要把 code 写进 meta。
- 用户点过以后不隐藏按钮（登录后回来再点也无害）；提示条会因为 ready 自动消失

---

## 5. 顶栏副标题（顺手，1 行改动）
`chat_subtitle_fmt` 的第二段现在是「在线/离线」。在线且 `gate != null` 时改成状态短词，圆点颜色同提示条：

| state | zh | en |
|---|---|---|
| not_logged_in | 未登录 | signed out |
| expired | 登录过期 | expired |
| cli_missing | 未安装 | not installed |
| no_api_key | 缺 Key | no key |

不想要可以砍，不影响其他部分。

---

## 6. Worker 详情页登录卡显示登录态（纳入）

`WorkerPage.kt` 的「CLI 登录」卡（约 186–202 行）在说明文字**上方**加一行状态（bodyMedium），后面跟 12dp 间距：

```
●  已登录 · user@example.com · Pro          ← 绿点（tertiary），plan 有才显示
●  未登录                                   ← outline 点
●  登录已过期 · user@example.com            ← error 点
●  CLI 未安装                               ← error 点
●  状态未知                                 ← outline 点
```
- 数据源用 **`auth.login`**（CLI 自身的登录态），不是 `auth.state`。provider 模式下 `auth.state` 反映的是 Provider，
  而这张卡讲的是 CLI 登录。cli_missing 取 `auth.state`（它会覆盖两种模式）
- provider 模式下行尾追加 zh「（当前使用 Provider）」/ en「(provider in use)」，onSurfaceVariant
- 已登录时主按钮文案改成 zh「重新登录」/ en「Sign in again」（LoginActivity 有 already_logged_in 分支）
- 刷新：WorkerDetailActivity.onResume 已经调 `repo.load()`（第 55 行），从 LoginActivity 返回会自动刷新，不用改

| key | zh | en |
|---|---|---|
| worker_login_state_ready_fmt | 已登录 · %1$s | Signed in · %1$s |
| worker_login_state_ready | 已登录 | Signed in |
| worker_login_state_none | 未登录 | Not signed in |
| worker_login_state_expired | 登录已过期 | Sign-in expired |
| worker_login_state_missing | CLI 未安装 | CLI not installed |
| worker_login_state_unknown | 状态未知 | Status unknown |
| worker_login_provider_suffix | （当前使用 Provider） | (provider in use) |
| worker_cli_login_again_btn | 重新登录 | Sign in again |

（`_ready_fmt` 的 %1$s 由代码拼成「email · plan」，没有 plan 就只放 email。）

---

## 7. 字符串清单（§2–§5，values/ + values-zh/）

| key | zh | en |
|---|---|---|
| gate_title_login_fmt | 连接 %1$s | Connect %1$s |
| gate_body_login | 登录账号或填一个 API Key，就能开始对话。 | Sign in or add an API key to start chatting. |
| gate_btn_login_fmt | 登录 %1$s | Sign in to %1$s |
| gate_btn_use_provider | 改用已有 Provider | Use a saved provider |
| gate_btn_use_apikey | 使用 API Key | Use an API key |
| gate_title_expired_fmt | %1$s 登录已过期 | %1$s sign-in expired |
| gate_body_expired_fmt | %1$s 的登录需要重新确认。 | The session for %1$s needs to be renewed. |
| gate_body_expired | 重新登录后即可继续对话。 | Sign in again to keep chatting. |
| gate_btn_relogin | 重新登录 | Sign in again |
| gate_title_missing_fmt | %1$s 未安装 | %1$s isn\'t installed |
| gate_body_missing_fmt | 运行时里找不到 %1$s 命令行。检查运行时更新，或换一个 Worker。 | The %1$s CLI is missing from the runtime. Check for a runtime update, or switch workers. |
| gate_btn_check_update | 检查运行时更新 | Check runtime update |
| gate_btn_switch_worker | 切换 Worker | Switch worker |
| gate_title_nokey_fmt | %1$s 缺少 API Key | %1$s needs an API key |
| gate_body_nokey | 当前 Provider 没有可用的 Key，补上后即可对话。 | The selected provider has no key. Add one to continue. |
| gate_btn_add_key | 去填写 Key | Add key |
| gate_btn_login_instead | 改用账号登录 | Sign in instead |
| gate_word_signed_out | 未登录 | signed out |
| gate_word_expired | 登录过期 | expired |
| gate_word_missing | 未安装 | not installed |
| gate_word_nokey | 缺 Key | no key |
| chat_err_not_logged_in_fmt | %1$s 还没登录 | %1$s isn\'t signed in |
| chat_err_worker_missing_fmt | %1$s 未安装，检查运行时更新 | %1$s isn\'t installed — check for a runtime update |
| chat_err_auth_failed | API Key 无效或已失效 | The API key was rejected |
| chat_action_login | 去登录 | Sign in |
| chat_action_check_key | 检查 API Key | Check API key |

注意 en 里的撇号要转义（`\'`），参照现有 `login_local_callback_hint`。

---

## 8. 真机验证

- 新装 → 向导跳过 CONNECT → 聊天页显示 §2.2 卡 → 打字点发送 → 主按钮脉冲、无网络请求（看 workerd 日志没有 /chat）→ 去登录 → 返回 → 卡片消失变问候
- 已登录老会话 → 终端里 `claude /logout`（或删 credentials）→ 约 6s 内提示条出现 → 点发送会抖动，输入保留
- 本地状态陈旧：在提示条出现前的窗口里发送 → 收到 409 → 消息弹回输入框、无 Toast、提示条出现
- provider 模式 + CLI 未登录 → 正常问候，可以发送
- 手动把 claude bin 改名 → cli_missing 卡 → 「检查运行时更新」进设置页
- 用 0.18 的 workerd（没有 auth 字段）→ 行为与现状一致，不拦截
