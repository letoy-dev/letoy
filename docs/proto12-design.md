# 协议 12 设计稿：步骤可见 · 消息状态 · 权限模式 · 会话工作目录

> 历史设计稿，基于 App 0.35.86、workerd 0.20.0-authux 和协议 11。文中的行号对应当时的版本。

---

## 0. 结论速览

| # | 议题 | 结论 | 要点 |
|---|---|---|---|
| 1 | 步骤事件 `letoy/step` | **新增**。按 id upsert 的**整条快照**，不发增量 | 归一化放进 Worker 注册表（`stepsOf`），新增 Worker 不用改 App/TUI；§1 |
| 1b | 步骤落库 | **assistant 行加 `steps` JSON 列**，不新建表 | 步骤总是跟着消息一起读、轮末一次写完，用不着单独查；§1.6 |
| 1c | 多段文本交错显示 | `letoy/text` **口径不变**（仍是累积全文）；时间线里给每段正文插一个 `kind:text` 的**标记步骤**（只有一行摘要，不带正文） | 正文只存一份，展开时间线也能看出「说明 → 工具 → 说明」的先后；§1.5 |
| 2 | 消息状态 | assistant 行加 **`status` 列**（ok/error/stopped），错误码写进 meta 的 `errorCode` | App 按 status 渲染，不再看 ⚠ 前缀；有了持久化的 code，登录操作按钮历史重载后也还在；§2 |
| 2b | 重试 | `/chat {session, retry:true}`：服务端不再追加用户行，拿最后一条用户消息重跑 | 不另造会话分叉；失败那条留在历史里作为事实；§2.4 |
| 3 | 权限模式 | Worker 级 `permissionMode`，存 `worker_prefs.permission_mode`，**复用 `POST /workers/<id>/selection`** 提交 | 默认 `full`（容器即沙箱）；codex 不支持 `acceptEdits`（见 §3.3）；§3 |
| 3b | Codex 沙箱配置 | `sandbox_mode` 从 `provider.cjs` 的 `codexArgs` **挪进 `runCodex` 的公共参数**，和是否配 Provider 无关 | §3.3 |
| 4 | 会话 cwd | `sessions.cwd` 列，**建会话时定死**；带 session 的请求如果给了不同的 cwd → 409；目录被删 → 409 `cwd_missing`，**不静默回落到 HOME** | §4 |
| 5 | TUI | Transcript 改成**只认 step 事件**，删掉按 claude/codex 分别解析工具和思考的代码；历史里有 steps 就照样画 | TUI 跟 workerd 一起发版，不需要兼容旧口径；§5 |
| 6 | 迁移 | PROTO 11→12；四个列都用幂等 `ALTER ADD COLUMN`；`user_version` 1→2 只跑一次：把老的「运行时重启中断」行回填成 `status=error`；workerd 0.20→**0.21.0**；App 升小版本 | 降级到旧 workerd 时多出来的列不影响读取；§6 |

协议 12 的总原则：**原始 Worker 事件照发**（老 App 不受影响），新字段都是**可选的**（新 App 连旧 workerd 时退回现在的行为）。

---

## 1. `letoy/step` 归一化步骤事件

### 1.1 事件形状

```jsonc
// /chat 流
{"type":"letoy","event":"step","worker":"claude","session":"<id>","step":STEP}
// /events 广播
{"type":"chat.step","worker":"claude","session":"<id>","step":STEP}

STEP = {
  "id":     "toolu_01…",        // 稳定 id：claude 用 tool_use.id / message.id#块序；codex 用 item.id
  "seq":    3,                   // 本轮内首次出现的序号（从 0 开始），客户端按它排序
  "kind":   "tool",              // tool | thinking | text
  "name":   "Bash",              // 规范名（见 1.3，codex 也映射到同一套名字）；thinking/text 为 ""
  "arg":    "npm test",          // 一行目标（命令/路径/查询），≤200 字；没有就 ""
  "title":  "运行 npm test",      // 服务端拼好的中文一行摘要，≤80 字（TUI 和老客户端直接用）
  "status": "running",           // running | ok | error
  "detail": {                    // 可选；各字段都已截断
    "input":  "npm test",        // ≤1 KB
    "output": "…",               // ≤2 KB：保留开头 1.5K + 结尾 0.5K，中间写「…省略 N 字…」
    "exit":   1,                 // 只有命令类才有
    "files":  [{"path":"src/a.kt","kind":"update"}],  // 只有文件改动类才有（add|update|delete）
    "truncated": true
  },
  "denied": true                 // 只在被权限模式拒绝的工具步骤上出现（§3.4）
}
```

- **只发整条快照，不发增量**：同一个 id 再来一次就是整条替换。客户端实现就是一个 `Map<id, step>`，丢一条中间事件也能自愈。
- `title` 是**服务端拼好的中文**（workerd 不知道客户端语言）。App 优先用 `name + arg` 按本地语言重新拼（1.3 动词表），碰到不认识的 name 再退回 `title`。TUI 直接用 `title`。
- 发送频率：claude 每个内容块最多 2 次（running/ok）；codex 的 `item.updated` 对同一个 id 做**250ms 节流**（只有 todo_list、命令输出会频繁更新）。

### 1.2 claude 映射（`stream-json`，不带 `--include-partial-messages`）

claude CLI 每个内容块单独发一条 `assistant` 事件（同一条消息的 message.id 相同），工具结果放在随后的 `user` 事件里。

| 原始事件 | step |
|---|---|
| `assistant` · `content[].type=thinking` | `kind:thinking, id: <msgId>#t<块序>, status:ok, title:"思考：<首行 60 字>", detail.output = thinking 全文截断` |
| `assistant` · `redacted_thinking` | 同上，`title:"思考（已加密）"`，没有 detail |
| `assistant` · `tool_use{id,name,input}` | `kind:tool, id:tool_use.id, name, arg/title 见 1.3, status:running, detail.input` |
| `user` · `content[].type=tool_result{tool_use_id,is_error,content}` | 找到同 id 的 step → `status: is_error?error:ok`，`detail.output = contentText(content)` 截断 |
| `assistant` · `text`（非空） | 正文段的标记步骤，见 1.5 |
| `result.permission_denials[]` | 按 `tool_use_id` 找到 step → 加 `denied:true`（status 已经因为 tool_result 的 is_error 是 error 了），计入 done 的 `denials`（§3.4） |

`tool_use` 一直等不到结果（停止/出错/CLI 崩溃）：轮末统一收口，见 1.4。

### 1.3 codex 映射（`exec --json` 的 `item.*`）

| item.type | name | arg | 完成判定 | detail |
|---|---|---|---|---|
| `command_execution` | `Bash` | `command` 首行 | `exit_code===0` 或 `status==='completed'` → ok；`failed` 或 exit≠0 → error | input=command，output=`aggregated_output`，exit |
| `file_change` | 只改一个文件：`Write`(add) / `Edit`(update) / `Delete`(delete)；多个文件：`Edit` | 第一个文件的 path，后面跟「等 N 个文件」 | `status` completed/failed | `files=[{path,kind}]` |
| `mcp_tool_call` | `mcp__<server>__<tool>` | arguments 的第一个字符串值 | `status` / `error` 字段 | input=arguments JSON，output=result 里的 text 或 error.message |
| `web_search` | `WebSearch` | `query` | completed → ok | — |
| `todo_list` | `TodoWrite` | `N 项（已完成 M）` | completed → ok；started/updated → running | output=逐行 `[x] text` |
| `reasoning` | （thinking） | — | started=running，completed=ok | output=`text` |
| `agent_message` | （text 标记，见 1.5） | — | — | — |
| `error`（item 级） | 不进时间线，维持现状（TUI 打红行） | | | |

**规范名动词表**（App 本地化 / 服务端 title 共用，放 `steps.cjs` 和 App 各一份）：

| name | zh title | en |
|---|---|---|
| Bash | 运行 {arg} | Run {arg} |
| Read | 读取 {arg} | Read {arg} |
| Write | 新建 {arg} | Create {arg} |
| Edit / MultiEdit / NotebookEdit | 编辑 {arg} | Edit {arg} |
| Delete | 删除 {arg} | Delete {arg} |
| Grep | 搜索 {arg} | Search {arg} |
| Glob | 查找文件 {arg} | Find {arg} |
| WebFetch | 打开网页 {arg} | Fetch {arg} |
| WebSearch | 联网搜索 {arg} | Web search {arg} |
| Task / Agent | 子任务 {arg} | Subtask {arg} |
| TodoWrite | 更新待办 {arg} | Update todos {arg} |
| mcp__s__t | {s} · {t} {arg} | 同左 |
| 其他 | {name} {arg} | 同左 |

`arg` 的取法沿用 `transcript.cjs:18-35` 的 `toolArg()`（路径做 `~` 缩写），**把它挪进 `workerd/lib/steps.cjs` 当唯一来源**，TUI 改成 require 它。

### 1.4 轮内状态机与收口

`api.cjs` 每轮建一个 `turn = createTurn()`（新文件 `steps.cjs` 导出），负责：
- `seq` 分配、`Map<id,step>` 的 upsert、截断（1.1 的各项上限）；
- **正文分段累积**（把现在 `api.cjs:559-604` 的 `segments`/`partial` 收进来，见 1.5）；
- `finalize(outcome)`：把还在 `running` 的 step 收口——
  - `done`：`status:error, detail.output:"未完成"`（CLI 正常退出但工具没回结果，少见）；
  - `stopped`：`status:error, detail.output:"已中断"`；
  - `error`：`status:error, detail.output:"未完成"`。

  收口后的 step **要再广播一次**（客户端不需要自己推断）。
- `toJSON()`：落库用的数组。上限：**最多 300 步**，超出只留前 50 和后 250，中间插一条 `{kind:"text", title:"…省略 N 步…"}`；序列化后超过 **96 KB** 时，从最早的步骤开始去掉 `detail.output`，直到不超。

### 1.5 步骤与多段文本的交错显示

协议 11 的实现：claude 按 `message.id`、codex 按 `item.id` 把正文累积进 `segments`，`partial = segments 用 \n\n 拼起来`，每次变化发一条全量的 `letoy/text`。

协议 12 的做法：
1. **`letoy/text` 口径不变**：仍然是本轮到目前为止的累积全文。老 App、TUI 正文区不用改，落库 `text` 列也不变。
2. 某一段正文**第一次出现**时，在时间线里插一个标记步骤：`{kind:"text", id:"<段 id>", seq, title:"<这段的首行，60 字>", status:"ok"}`。之后这段再变长就更新 title（还是同一个 id）。标记步骤**不带正文**，正文只存一份（`text` 列）。
3. 这样时间线自然就是交错的：`[text#0「我先看看目录结构」, tool(ls), tool(Read a.kt), thinking, text#1「改好了」]`。
4. App 展示（§1.7）：时间线（可折叠）放在正文上面；展开后，text 标记显示成一行灰字引用，用户能看出「说明 → 工具 → 说明」的先后顺序；完整正文仍在下面。**不做**把正文按段拆开再插到工具中间的渲染（要靠 `\n\n` 切分，正文里本来就有 `\n\n` 时会切错；收益也不大）。
5. 空段（只有 tool_use 的 assistant 消息）既不插标记，也不覆盖已有正文——沿用原有的 `if (!t) return`。

### 1.6 落库与历史

- `messages` 加 `steps TEXT`（JSON 数组，没有步骤就是 NULL）。只在 assistant 行写，**轮末写一次**（和现在 `store.append` 的时机一样：then / catch 两个分支）。
- `GET /sessions/<id>`：每条 assistant 消息多一个 `steps` 字段（数组；NULL 就不输出这个字段），历史能还原过程。
- **workerd 中途崩溃**：本轮的步骤会丢（`reconcileInflight` 只补一行「已中断」）。可以接受：步骤是辅助信息，正文丢得更多。之后如果要做，再加「每 N 步把 steps 写进 inflight.json」，这次不做。
- **`/events` 的 hello 快照**：`inflight: [{session, steps:[…], text:"…"}]`（多带这一轮已有的步骤和正文）。TUI 中途开始跟看、App 的 `followOffline` 中途接上时，能把前面的步骤补齐。

### 1.7 App 展示

```
 ▸ 执行了 8 步 · 1 个失败                 ← 答完：默认折叠（labelMedium，outline 色；有失败时后半句用 error 色）
 ◌ 运行 npm test                          ← 流式中：折叠行换成「当前一步」+ 转圈
 ─ 展开后 ─────────────────────────────
 ┆ 💬 我先看看目录结构                     ← text 标记，灰字斜体
 ✓ 读取 ~/proj/build.gradle               ← 点一行展开 detail（等宽字体，输入/输出，exit 码）
 ✕ 运行 npm test            exit 1
 ∴ 思考：需要先装依赖…
 ✓ 编辑 src/a.kt                          ← files 有多个时列出路径（只有 +/− 标记，不做 diff，diff 留待后续实现）
 ┆ 💬 改好了
 ─────────────────────────────────────
 正文（Markdown，现状）
```

- 没有步骤（纯问答）的轮不显示这一行。
- 字符串：`chat_steps_fmt`「执行了 %1$d 步」/「%1$d steps」、`chat_steps_failed_fmt`「· %1$d 个失败」/「· %1$d failed」、`chat_step_unfinished`「未完成」/「Unfinished」、`chat_step_interrupted`「已中断」/「Interrupted」、以及 1.3 动词表里的 13 条 `step_verb_*`。

### 实现要点（步骤）

**workerd**
- **新增 `workerd/lib/steps.cjs`**：`toolArg/toolTitle`（从 transcript.cjs 挪过来）、`claudeSteps(e)`、`codexSteps(e)`（输入一个原始事件，输出 `[{op:'upsert'|'result', …}]`）、`createTurn()`（seq / upsert / 截断 / 正文分段 / finalize / toJSON / 节流）。纯函数，方便单测。
- `workerd/lib/workers.cjs:20-22` 注释表加一行 `stepsOf(e)`；`:43-50` claude 描述加 `stepsOf: claudeSteps`；`:62-66` codex 描述加 `stepsOf: codexSteps`。`textOf` 保留（turn 内部还用它取文本）。
- `workerd/lib/api.cjs:559-566`：`partial/segments/fullerText` 换成 `const turn = createTurn({ worker, strip: stripRuntime })`，`partial` 改成读 `turn.text()`。
- `api.cjs:567-605` `onEvent`：在 `emit(e)`/`broadcast` 之后，`for (const s of turn.apply(w.stepsOf(e) || [])) { emit({type:'letoy',event:'step',…,step:s}); broadcast({type:'chat.step',…,step:s}); }`；`:588-604` 的分段累积逻辑挪进 `turn.text(e, t)`，行为**完全不变**（多段文本的单测必须原样通过）。
- `api.cjs:86-90` `/events` hello：inflight 快照多带 `steps`、`text`。为此在 `ctx` 里加 `turns: Map<session, turn>`（`:30-31` 的 `inflight` 旁边），开始一轮时 set，在 `finally` `:674-677` 里 delete。
- `api.cjs:644-654` then：`turn.finalize('done')` → 把收口后的 step 广播出去 → `store.append(..., { steps: turn.toJSON(), status:'ok' })`。
- `api.cjs:655-673` catch：`turn.finalize(stopped ? 'stopped' : 'error')`，后面同上。
- `workerd/lib/store.cjs:177-182` `qMessages` 多选 `steps, status`；`insMessage` 多两个参数；`:318-323` `messages()` 把 `steps` 解析成 JSON（解析失败当没有），`append(id, role, text, media, meta, extra = {})`——`extra.steps/status` 是可选的，旧的调用方不用改。

**App**
- `ui/ChatState.kt:33-46` `ChatMessage` 加 `val steps = mutableStateListOf<Step>()`（`Step` 是 data class：id/seq/kind/name/arg/title/status/detail/denied）和 `var stepsOpen by mutableStateOf(false)`。
- `ChatState.kt:297` `when` 加 `"step" -> main.post { reply.upsertStep(Step.parse(j.optJSONObject("step"))) }`。
- `ChatState.kt:455-459` `followOffline` 加 `"chat.step"` 分支（只处理 sid 相同的）。
- `ChatState.kt:626-636` 铺历史：`m.optJSONArray("steps")` 解析后放进 `b.steps`。
- `ui/MessageViews.kt:122-151` `AssistantMessage`：在正文 `when` 前面插 `if (message.steps.isNotEmpty()) StepList(message)`；新增 `StepList` / `StepRow` composable（放在同一个文件，`:216` `TypingPulse` 后面）。
- `res/values{,-zh}/strings.xml`：1.7 列出的字符串。

---

## 2. 消息状态

### 2.1 库与 API
- `messages` 加 `status TEXT`：assistant 行取 `ok | error | stopped`，user 行为 NULL。
- **错误码**（`not_logged_in` / `auth_failed` / `cwd_missing` / `runtime_restart` / 无）写进 meta：`meta.errorCode`。不单独开列：只在渲染时用到，不需要拿它做 SQL 条件。
- `GET /sessions/<id>` 每条 assistant 消息都带 `status`：读库时 `COALESCE(status,'ok')`。老行在 §6 的迁移里已经回填过「运行时重启」的情况，其余老错误行**区分不出来**（当时存的是原始错误文本，没有标记），只能当 ok 显示——可以接受，不做猜测式回填。
- 三个终态事件和落库口径**一一对应**：

| 流式事件 | 落库 status | text 列 | meta 增量 |
|---|---|---|---|
| `done` | `ok` | 累积全文 | `durationMs, costUsd, denials?` |
| `error` | `error` | 已出的正文 + `\n\n` + 错误文本；一个字都没出时只放错误文本 | `errorCode?` |
| `stopped` | `stopped` | 已出的正文（**可能是空串**） | — |

  变化：**停止时就算一个字没出也落一行** `status=stopped, text=''`（现在 `api.cjs:660` 是 `partial || !stopped` 时才写）。理由：有了状态之后，空的 stopped 行能明确表示「这一轮被停了」，重试按钮也有地方挂；而现在历史里只剩一条孤零零的用户消息，看着像没发出去。
  错误时把「已出正文 + 错误」**拼在一起**（现在是 `partial || err`，有正文时错误就丢了）：App 按 status=error 渲染时，前面的正文正常显示，最后一段用错误样式（见 2.3）。为了让 App 能拆开，meta 再带 `errorAt: <正文长度>`（错误文本开始的字符偏移）。
- 事件本身加一个冗余字段 `status`（done 事件带 `"status":"ok"` 等），方便客户端统一走一条代码路径；不读它也行。

### 2.2 `reconcileInflight`（运行时重启）
`store.cjs:274-275` 补的那一行改成 `status:'error'`，meta 写 `{errorCode:'runtime_restart'}`（原来的 `status:'interrupted'` 留着，兼容老 App）。App 看到这一行会显示错误样式和重试按钮——这正是用户想要的。

### 2.3 App 渲染
- `ChatMessage` 加 `var outcome by mutableStateOf<String?>(null)`（取 ok/error/stopped，null = 还在流式或老 workerd）。**不叫 status**：现有的 `status` 字段是 codex 的阶段文字，改名牵扯太大。另加 `var errorCode: String?`。
- 判断「是不是错误」：`outcome == "error"`，**只有** outcome 为 null（老 workerd、没有 status 字段）时才退回 `text.startsWith("⚠")`，这条兜底**保留一个大版本**后删掉。
- 实时错误：`updateReply(reply, e)` **不再拼 ⚠ 前缀**（`chat_err_fmt` 只在 Toast 里用）。气泡里放「已出的正文 + 错误文本」，用 `errorAt` 把两部分分开渲染：前面 Markdown，后面红字。
- `stopped`：正文后面加一行 `labelSmall outline` 小字「已停止」（`chat_stopped_tag`）；一个字没出的时候只有这一行（替代现在的 `chat_stopped_empty` 正文）。
- 登录操作按钮：现在只在实时气泡上有（`MessageViews.kt:133-142`），改成**历史里也有**：`errorCode` 是 not_logged_in → login，auth_failed → provider。

### 2.4 重试
- 显示条件：**最后一条** assistant 消息，outcome ∈ {error, stopped}，当前会话没有在跑的轮，并且通过登录状态检查。按钮放在操作行，复制按钮右边：图标 + 「重试」（`chat_retry`）。
- 协议：`POST /chat {session, worker, retry:true}`（不带 msg/image）。服务端：
  1. 会话最后两行必须是「user，然后 assistant 且 status ∈ {error, stopped}」，否则返回 `409 not_retryable`；
  2. **不追加**用户行，直接用那条 user 行的 text/media 当本轮输入（身份块照样加）；
  3. 失败的那一行**保留**，新回复接在后面。历史如实记录「失败过一次，然后重试成功」，不改写过去的行，也就不需要处理删行和 resume 的纠缠。
- App：点重试 → 调 `send(retry = true)`：不新建用户气泡、不碰输入框，只追加一个新的回复气泡；旧的失败气泡因为不再是「最后一条」，重试按钮自动消失。
- resume：出错的轮 `finish(row.id, null, …)` 不会回写 worker_session，所以重试从上一轮成功的 session 继续。claude 可能已经把那条失败的 user 消息记进了自己的 jsonl，重试时模型可能看到两条一样的用户消息——影响不大，列入 §9。

### 实现要点（状态）
- `workerd/lib/api.cjs:481-484` msg 校验：`retry === true` 时允许 msg 为空，改走 2.4 的 1–2 步（放在 `:515-529` 之间：`row` 确定之后、`store.append(user)` 之前；`retry` 时跳过 `:529`）。
- `api.cjs:622-625` `metaJson(extra)`：接受 `errorCode/errorAt/denials`。
- `api.cjs:648`：`store.append(row.id,'assistant',partial,null,metaJson(),{steps,status:'ok'})`。
- `api.cjs:660`：去掉 `partial || !stopped` 这个条件，改成总是写；text 按 2.1 的表；status 按是否 stopped 分；`code` 的计算（`:667`）挪到 append 之前，好写进 meta。
- `api.cjs:650,664,669`：三个终态事件加 `status`。
- `workerd/lib/store.cjs:274-275`：见 2.2。
- `app/.../ui/ChatState.kt:33-46`：加 `outcome`、`errorCode`、`errorAt`。
- `ChatState.kt:328-363`：done / error / stopped 分支设置 `outcome`；`:348-354` 错误文本不再套 `chat_err_fmt`，改成 `lastText` + 错误（`errorAt = lastText.length`）。
- `ChatState.kt:372-379` 断流（没收到终态）：`outcome = "error"`，文本 = 已有正文 + `chat_stream_broken`（字符串里去掉 ⚠）。
- `ChatState.kt:244` `send()` 加参数 `retry: Boolean = false`：retry 时跳过 `:254-265`（输入/图片/用户气泡），body 改成 `{session, worker, retry:true}`；的回滚分支（`:402-411`）在 retry 时**只撤回复气泡**，不碰输入框。
- `ChatState.kt:631-635` 铺历史：读 `status`、`meta.errorCode`、`meta.errorAt`。
- `ui/MessageViews.kt:123`：`val error = message.outcome == "error" || (message.outcome == null && message.text.startsWith("⚠"))`；`:127-131` 按 errorAt 分两段渲染；`:135` 行动钮的条件不变（action 现在历史里也会带出来）；`:149` `MessageActions` 加重试按钮（需要知道「是不是最后一条」——由 `ChatPage.kt:215` 传进去 `isLast`）。
- `ui/ChatPage.kt:215-216`：`MessageView(..., onRetry = if (m is last && outcome in error/stopped && !busy) state::retry else null)`。
- `res/values{,-zh}/strings.xml:31/30` `chat_err_fmt` **不改**（Toast 还在用）；`:36/35` `chat_stream_broken` 去掉 `⚠ `；新增 `chat_retry` 重试/Retry、`chat_stopped_tag` 已停止/Stopped。

---

## 3. Worker 级权限模式

### 3.1 取值与默认
| 值 | 含义 | 默认 |
|---|---|---|
| `full` | 完全放开：改文件、跑命令都不问。手机上的 proot 容器本身就是沙箱 | ✔ |
| `acceptEdits` | 自动允许改文件；**命令会被拒**（headless 下没人能批） | |
| `readonly` | 只读：不改文件、不跑命令 | |

存储：`worker_prefs` 加 `permission_mode TEXT NOT NULL DEFAULT ''`（空串 = `full`）。权限模式**是 Worker 级的**，不跟着 Provider 走（不管用哪家 key，在本机能做什么都是一样的），所以不放进 providers 表。

注意 `store.selection()`（`store.cjs:428-433`）有 Provider 时读的是 providers 表——**权限不走 selection()**，单独加 `store.permissionMode(worker)`，一直读 worker_prefs；`setPermissionMode` 用 upsert（`upPrefs` 现在会把 model/effort 一起覆盖，所以要新写一条 `INSERT … ON CONFLICT DO UPDATE SET permission_mode=…`，不动 model/effort）。

### 3.2 API
- Worker 注册表加 `permissionModes`：claude `['full','acceptEdits','readonly']`，codex `['full','readonly']`（理由见 3.3）。`publicWorker` 把它透出。
- `GET /workers` 每一项：`selection.permissionMode`（总有值，空串归一成 `"full"`）+ `permissionModes`。
- **提交复用 `POST /workers/<id>/selection {permissionMode}`**，不新开路由。理由：App 的 `applySelection`/串行队列、TUI 的 `selection.changed` 跟随都是现成的，一个请求原子落库的口径也一样。不在 `permissionModes` 里的值 → `400 bad_permission_mode`。
- `selection.changed` 广播的 `selection` 带上 `permissionMode`。
- `/chat` 的 `start` 事件带 `permissionMode`；落库 meta 也带上，历史里能看到「这一轮是只读跑的」。
- **不做**每轮临时覆盖（`/chat body.permissionMode`）：目前没有这个需求，以后 CLI 要 `-P` 再加。

### 3.3 spawn 参数映射

**claude**（`runClaude` 新参数 `permissionMode`）：

| 模式 | 参数 | env |
|---|---|---|
| full | `--permission-mode bypassPermissions` | `IS_SANDBOX=1`（root 下 CLI 拒绝 bypass，要靠它声明是沙箱环境） |
| acceptEdits | `--permission-mode acceptEdits` | — |
| readonly | `--permission-mode default --disallowedTools Bash,Edit,MultiEdit,Write,NotebookEdit` | — |

- readonly 不用 `plan` 模式：plan 会让模型在最后调用 ExitPlanMode 交「计划」，在聊天里体验很怪。`default` 模式加上显式禁用写类工具，模型一开始就知道这些工具用不了，比在 headless 下撞一次拒绝再说要干净。
- 这三行写进 `claude.cjs` 的 `PERMISSION_ARGS` 常量表，单测直接对表断言。

**codex**（`runCodex` 新参数 `permissionMode`，**和有没有 Provider 无关**）：

| 模式 | `-c` 覆盖 |
|---|---|
| full | `sandbox_mode="danger-full-access"`、`approval_policy="never"` |
| readonly | `sandbox_mode="read-only"`、`approval_policy="never"` |
| acceptEdits | **不支持**：codex 对应的 `workspace-write` 要靠 Linux 沙箱（bubblewrap/landlock）实现，proot 里起不来，等于所有命令都挂。注册表里不列这一项，API 返回 400，App 不显示这个选项 |

- **统一传入沙箱参数**：`sandbox_mode` 从 `provider.cjs:84-86` 删掉，放到 `codex.cjs` 的公共参数里（在 `cfg` 之后、`overrides` 之前），CLI 自己登录时也会带上。删掉而不是两边都留：两边都写同一个 `-c` 键时，谁生效取决于 codex 的解析顺序，不要依赖它。
- codex readonly 在 proot 里大概率表现为「所有命令都执行失败」（read-only 也要靠同一套沙箱）。语义上也算「只读 = 不执行」，但模型可能反复重试——列进 §9，实测效果差的话就把 codex 的 readonly 也去掉，只留 full。

### 3.4 被拒提示
- claude `result.permission_denials`（`[{tool_name, tool_use_id, tool_input}]`）：对应的 step 加 `denied:true`；`done` 事件带 `denials: N`，meta 也记 `denials`。
- App：`denials > 0` 时，操作行上方加一行小字「本轮有 %1$d 个操作被权限模式拒绝 · 去设置」（`chat_denied_fmt`），点击打开 `WorkerDetailActivity(worker)`。
- codex 没有对应的字段，不做。

### 3.5 App 设置入口
`WorkerPage.kt:190`「CLI 登录」那一节**前面**新加一节「权限」（`worker_section_permission`），一张 `SettingsCard` 里放单选的几行（只显示 `permissionModes` 里有的）：

| key | zh | en |
|---|---|---|
| worker_section_permission | 权限 | Permissions |
| perm_full | 完全放开 | Full access |
| perm_full_desc | 改文件、跑命令都不询问（推荐：运行时本身就是隔离的容器） | Edits files and runs commands without asking (recommended: the runtime is already an isolated container) |
| perm_accept_edits | 只放开改文件 | Edits only |
| perm_accept_edits_desc | 可以改文件，命令会被拒绝 | Can edit files; commands are blocked |
| perm_readonly | 只读 | Read-only |
| perm_readonly_desc | 只读文件，不改不执行 | Reads files only, never edits or runs anything |
| chat_denied_fmt | 本轮有 %1$d 个操作被权限模式拒绝 · 去设置 | %1$d actions were blocked by the permission mode · Settings |

数据：`WorkerRepo.kt:168-184` `parseWorker` 读 `selection.permissionMode`、`permissionModes`；`WorkerInfo` 加这两个字段；`WorkerRepo.kt:192` `selectionBody` 加 `permissionMode` 参数。

### 实现要点（权限）
- `workerd/lib/workers.cjs:11-22` 注释加 `permissionModes`；`:31-50`/`:51-69` 两个描述各加一行；`:80-85` `publicWorker` 透出这个字段。
- `workerd/lib/store.cjs:108-115` 后面：幂等 `ALTER TABLE worker_prefs ADD COLUMN permission_mode TEXT NOT NULL DEFAULT ''`；`:220-224` 旁边加 `qPerm`/`upPerm`；`:425-449` 后面加 `permissionMode(worker)` / `setPermissionMode(worker, mode)`。
- `workerd/lib/api.cjs:185-199` `workerView`：`selection.permissionMode = store.permissionMode(w.id) || 'full'`。
- `api.cjs:218-268` `updateSelection`：在 `:241-244` 的 effort 校验后面加 permissionMode 校验；`:256-259` 的落库里加 `if (has('permissionMode')) store.setPermissionMode(...)`。
- `api.cjs:555-557` start 事件 / chat.start 广播带 `permissionMode`；`:611-619` `runOnce` 给 `w.run` 传 `permissionMode`。
- `workerd/lib/claude.cjs:29` 签名加 `permissionMode`；`:50-53` 后面追加 `PERMISSION_ARGS[mode]`；`:63-70` env 里 full 模式加 `IS_SANDBOX:'1'`（放在 `...env` **前面**，Provider 的 env 不应该能覆盖它）。
- `workerd/lib/codex.cjs:175-176` 签名加 `permissionMode`；`:190-194` 加 sandbox/approval 两个 `-c`（放在 `cfg` 之后，避免被 Provider 参数顶掉）。
- `workerd/lib/provider.cjs:84-86`：删掉 `sandbox_mode` 那一行和它的注释（注释挪到 codex.cjs）。
- App：`WorkerRepo.kt:168-184`、`:192-201`；`ui/WorkerPage.kt:190` 前面插一节；`ui/ChatState.kt:328-335` done 读 `denials` 写进 reply；`ui/MessageViews.kt:149` 前面加被拒提示行。
- 单测：`workerd/tests/codex-runtime.test.cjs` 加「没有 Provider 时参数里也有 `sandbox_mode`」；`workers.test.cjs` 加 permissionMode 提交、400、广播；`chat.test.cjs` 用假 claude 断言三种模式下的 argv/env。

---

## 4. 会话工作目录

### 4.1 规则
1. `sessions` 加 `cwd TEXT`（NULL = 老会话，按 `HOME` 处理）。
2. **建会话时定死**，之后不能改。原因：claude 的 resume 文件按项目目录存（`~/.claude/projects/<cwd 转义>/<sid>.jsonl`），换了 cwd 就 `No conversation found`；codex 的 thread 虽然不按 cwd 存，但换目录后模型脑子里的文件结构就错了。
3. 校验（建会话时）：必须是绝对路径；`fs.realpathSync` 归一化；必须存在且是目录。否则 `400 bad_cwd`。**不自动 mkdir**（新建项目走 4.3）。不限制在某个根目录下面（容器就是沙箱，`/tmp`、`/root/x` 都行）。
4. 校验（每一轮）：spawn 之前 `statSync(cwd)`；目录没了 → **不 spawn**，返回 `409 cwd_missing`（这时还没写库，由 App 撤回消息，Toast 提示「项目目录不存在：%1$s」）。**不静默回落到 HOME**：那样 resume 会断，agent 还会在错误的位置动文件。
5. 带 `session` 又带了 `cwd`：两者必须一致（都 realpath 之后比较），否则 `409 cwd_mismatch`；不带 cwd 就用会话自己的。

### 4.2 API
- `POST /sessions {worker, cwd?}` → `{session:{…, cwd}}`。不传 cwd = `HOME`。
- `POST /chat {…, cwd?}`：没有 session（服务端隐式建会话，App 现在就是这么用的）时，用这个 cwd 建；有 session 时按 4.1-5 校验。
- `GET /sessions?worker=&cwd=`：多一个可选的过滤条件（精确匹配，realpath 之后）；每一行带 `cwd`（NULL 输出成 HOME）。
- `GET /sessions/<id>` 的 `session` 带 `cwd`。
- `start` 事件、`chat.start` 广播带 `cwd`。
- adapter：`runClaude`/`runCodex` 新参数 `cwd`，替换现在写死的 `process.env.HOME || '/root'`（`claude.cjs:71`、`codex.cjs:210`）。codex 已经带了 `--skip-git-repo-check`，非 git 目录也能跑。

### 4.3 项目列表（App 选项目用，最小形态）
- `GET /projects` → `{root:"/root/projects", projects:[{path, name, sessions, updatedMs, git}]}`：取 `root` 下的一级子目录，**并上**会话表里出现过的其他 cwd（用户在 TUI 里从别的目录开过会话的那些），按 updatedMs 倒序。`git` = 目录下有没有 `.git`。
- `POST /projects {name}` → 在 root 下 mkdir（name 只允许 `[A-Za-z0-9._-]{1,64}`），返回那一项。
- 项目列表只显示本地目录。先在终端执行 `git clone`，再返回列表选择项目。
- root 默认 `/root/projects`，可以用 `LETOY_PROJECTS` 覆盖（测试用）。首次调用时自动创建。

### 4.4 App（摘要）
- 新会话视图：顶栏副标题第一段从 Worker 名改成 `Worker · 项目名`（HOME 时不显示项目名）。点副标题弹「项目」底部浮层：列表 + 「新建项目」+ 「不选（主目录）」。**只能在新会话（还没发第一条）时切换**；已有会话点副标题只显示完整路径（Toast/小浮层），不能改。
- `ChatState` 加 `var draftCwd by mutableStateOf<String?>(null)`：新会话发第一条时放进 `/chat` 的 body；`newSession()` **保留**上一次的选择（连着在同一个项目里开新会话是最常见的场景）。
- 抽屉：顶部加一个项目筛选 chip（「全部 / 当前项目」），走 `?cwd=`。
- 老 workerd（<12）：响应里没有 `cwd` 就整套隐藏（`/hello` 的 `features` 里没有 `cwd` 时不显示入口）。

### 4.5 TUI / CLI
- `letoy chat`（一次性发送）和 TUI 新建会话时，**默认 cwd = `process.cwd()`**（和 claude CLI 的习惯一样：在哪个目录启动就在哪干活）；`--cwd <dir>` 可以显式指定。
- TUI 状态栏显示项目名（cwd 的 basename，HOME 时显示 `~`）；会话列表加一列 cwd（`tilde()` 缩写）。
- 前提：letoy CLI 和 workerd 在**同一个 proot 根文件系统**里（ssh 接入后的 letoy 也是在 proot 里），两边看到的路径一样——列入 §9。

### 4.6 PTY 扩展设想
`pty.cjs:91-93` 写死 `cwd: ENV.HOME`。以后可以加一个「在项目目录打开终端」：首帧加一个可选的 `'c'`（cwd）帧类型。协议 12 保持 PTY 协议不变。

### 实现要点（cwd）
- `workerd/lib/store.cjs:36-43` 建表语句加 `cwd TEXT`；`:157-161` 后面加幂等 ALTER；`:163-165` `qSession`、`:169-173` `qList` 多选 `cwd`（qList 再加一个带 `AND cwd = ?` 的版本）；`:174-176` `insSession` 加 cwd；`:312-317` `create(worker, cwd = null)`；新增 `projects(root)`（`SELECT cwd, COUNT(*), MAX(updated_ms) … GROUP BY cwd`）。
- `workerd/lib/api.cjs:122-126` 路由加 `/projects`（GET/POST）；`:281-291` `listSessions` 加 `cwd` 过滤；`:293-304` `createSession` 校验 cwd（抽一个 `resolveCwd(v)`：返回 `{cwd}` 或 `{err}`）；`:516-526` `/chat` 选 row 的地方：新会话 `store.create(worker, cwd)`，已有会话比对 → 409；`:607-619` 之前加 `statSync(row.cwd || HOME)`，失败就 409 `cwd_missing`。**这一步必须放在 `inflight.set` 和 `store.append(user)`（`:527-529`）之前**，这样失败时不会留下孤立的用户行，也不会占着 inflight。
- `api.cjs:555-557` start / chat.start 带 `cwd`；`:611-619` `runOnce` 传 `cwd`。
- `workerd/lib/claude.cjs:71`、`workerd/lib/codex.cjs:210`：`cwd: cwd || process.env.HOME || '/root'`。
- `api.cjs:75` `/hello` 的 `features` 加 `'steps','status','permission','cwd','retry'`。
- `workerd/cli/letoy.cjs` 发送请求的 body 加 `cwd: opts.cwd || process.cwd()`（新会话时）；`workerd/cli/tui.cjs:804-805` `send()` 同上（只在 `!this.sessionId` 时带）。
- App：`ChatState.kt:287` body 在 `session` 为空时加 `cwd`；`:550-564` `newSession` 不清 `draftCwd`；`ChatPage.kt:153` 副标题；`SessionDrawer.kt` 加筛选；新的项目浮层（放在 ModelSheet 旁边，新文件 `ui/ProjectSheet.kt`）。
- 字符串：`chat_project_home` 主目录/Home、`chat_project_new` 新建项目/New project、`chat_project_pick` 选择项目/Choose project、`chat_err_cwd_missing_fmt` 项目目录不存在：%1$s/Project folder is missing: %1$s、`chat_project_locked` 已有会话不能换项目/A started chat can\'t switch projects。

---

## 5. TUI 同步口径（transcript 怎么显示 step）

TUI 代码在 `workerd/cli/`，**和 workerd 一起发版**，所以直接切到新口径，不留兼容分支。

### 5.1 流式
- `Transcript` 新增 `step(s)`：按 id 维护 `this.steps: Map`。
  - `tool` + running：放进实时区（`live()`），用现在的 `toolLine(…, 'pending')` 闪烁圆点。
  - `tool` + ok/error：提交成 `toolLine(state)` + `resultLines(isError, detail.output)`（复用 `:93-113`）。`detail.exit` 不为 0 时结果首行写 `exit N`（复用现在 codexResult 的样式）；有 `denied` 时结果行写「权限模式拒绝」（黄色）。
  - `thinking` + ok：`thinkingBlock(detail.output)`（`:83-92`，`/thinking` 展开的逻辑不变）；running 时只设置 `phase='thinking'`。
  - `text` 标记：**不画**（正文由 `text()` 画，标记只是给 App 时间线用的）。
  - `verb()`（`:365-371`）：有 running 的 tool step 时显示「执行 {title}」。
- `line(o)`（`:135-173`）里 claude 的 `assistant`（thinking/tool_use）、`user`（tool_result）分支，以及 codex 的 `item.*` → `codexItem` 整段，**全部删掉**（`:141-143`、`:149-165`、`:194-248`）。只留 `system/init`（onInit 钩子）、`result`（onResult 钩子 + interrupted 判定）、`user_steer`、`error`。`stream_event` 那一块（`:249-316`）现在 claude 本来就收不到（没开 partial），**保留**，以后开 partial 时还能用，和 step 不冲突。
- 顺带修掉一个现存 bug：`codexToolLine` 判断的是 `mcp_tool_use`（`:226`），codex 实际的 item 类型是 `mcp_tool_call`（`codex.cjs:281` 用的就是这个），所以 MCP 调用在 TUI 里一直不显示——改走 step 之后这个问题自然没了。
- `finish()`（`:335-346`）：`flushPending` 换成「还 running 的 step 按未完成画一行」。正常情况下服务端收口之后会再发一遍 step，这里只是防止断流时少画。
- `tui.cjs:826` 加 `if (o.event === 'step') { this.tr.step(o.step); return; }`；`:750-755` `followFeed` 加 `chat.step`；`:718` 的类型白名单加 `chat.step`。
- 中途开始跟看（`beginFollow`）：用 hello 快照的 `steps`/`text` 先补画一遍（§1.6）。

### 5.2 历史
- `Transcript.message(m)`（`:124-127`）：assistant 消息有 `steps` 时，先按 seq 逐条调 `step()` 画出来（text 标记跳过），再 `textBlock(m.text)`。
- `status=error`：用 `errorAt` 拆开，前半段 `textBlock`，后半段 `this.error()`；`stopped`：正文后面加 `note('（被打断）')`（和流式时的口径一样，`tui.cjs:738`）。
- 历史很长时步骤会刷屏：历史里的 tool step **只画标题行，不画结果行**（流式时才画结果）；超过 12 步的轮折成「⏺ … 还有 N 步（/steps 展开）」。新增 `/steps` 斜杠命令，切换 `this.stepsFull`（参照 `/thinking`）。
- `Follower` 的 `sig()`（`:404-407`）不变：步骤不参与对齐。

### 5.3 一次性 CLI（`letoy chat`）
`letoy.cjs:257-267`：`step` 事件在 stderr 打一行 `[step] ✓ 运行 npm test`（只打 ok/error 的终态，不打 running），和现在 `[status]` 的风格一致；stdout 仍然只输出正文。

### 实现要点（TUI）
- `workerd/cli/lib/transcript.cjs:14-35` 删掉 `toolTitle/toolArg`，改成 `require('../../lib/steps.cjs')`（`module.exports` 仍导出 `toolTitle/tilde`——tui.cjs:18 引 `tilde`）；`:46-59` `reset()` 加 `this.steps`；`:120-132` 历史按 5.2 改；`:135-173` 删掉的分支见 5.1；`:193-248` 删除；新增 `step()`；`:330-346`、`:350-371` 调整。
- `workerd/cli/tui.cjs:718`、`:750-755`、`:819-836`；`:496` 斜杠命令表加 `/steps`。
- `workerd/cli/letoy.cjs:257-267`。
- 单测：`workerd/tests/tui-unit.test.cjs` 加 step 渲染（ok / error / denied / exit≠0 / 收口 / 历史折叠）；`tui.test.cjs` 端到端跑一个带工具调用的假 claude。

---

## 6. 迁移与版本

### 6.1 协议号
- `workerd/lib/api.cjs:12-18`：注释加一行
  `// 12 = 归一化步骤事件 letoy/step（chat.step）+ assistant 行 steps/status 落库 + Worker 级 permissionMode + 会话 cwd + /chat retry + GET/POST /projects`，
  `const PROTO = 12`。
- `/hello`（`:75`）的 `features` 按 §4 的实现要点添加 5 项，**客户端按 feature 判断，不按 proto 数字比大小**（以后某一项回滚时不用把协议号倒回去）。
- App：`RuntimeService.kt:145` 已经把 hello 的 proto 读出来了；在旁边把 `features` 也存进 `RuntimeState`，ChatState 和 WorkerPage 按 feature 决定显示哪些入口。

### 6.2 库迁移（`store.cjs`，全部幂等）

| 位置 | 迁移 | 方式 |
|---|---|---|
| `:44-52` 建表 + `:157-161` 后面 | `messages.steps TEXT`、`messages.status TEXT` | 沿用现有的 `PRAGMA table_info` 判断 + `ALTER ADD COLUMN`，NULL 默认值、**不回填** |
| `:36-43` 建表 + 同上 | `sessions.cwd TEXT` | 同上；NULL = HOME（读的时候处理） |
| `:108-115` 后面 | `worker_prefs.permission_mode TEXT NOT NULL DEFAULT ''` | 同上（加列时给了 NOT NULL DEFAULT，老行自动是 ''） |
| `:131-143` 后面 | `user_version` 1→2：`UPDATE messages SET status='error' WHERE role='assistant' AND status IS NULL AND meta LIKE '%"status":"interrupted"%'` | 只跑一次。这是唯一能确定的回填（这类行是 workerd 自己写的标记）；其余老行保持 NULL，读的时候当 ok |

- **不重建表**，不碰 CHECK 约束，迁移只是加列，失败面很小。
- **降级安全**：旧 workerd（0.20）读新库时，SELECT 都是写明列名的，多出来的列不影响；它写入的新行 steps/status 是 NULL，新 workerd 读到当 ok。所以 OTA 回滚不用做任何处理。
- 不迁移的：老的错误行（没有标记）、老会话的 cwd（NULL 本身就是语义：「主目录」）。

---

## 7. 兼容矩阵

| | 旧 workerd（11） | 新 workerd（12） |
|---|---|---|
| **旧 App** | 现状 | 不认识 step 事件，丢弃；status/steps/cwd 字段忽略；错误回复在 App 本地仍拼 ⚠（实时气泡是 App 自己拼的，旧逻辑能用）；历史里的错误行显示成普通正文（和现在一样）；权限默认 full，**服务端权限控制仍然生效**（服务端修的） |
| **新 App** | 没有 step；status 为 null → 退回 ⚠ 前缀判断；features 里没有 cwd/permission → 项目入口、权限入口隐藏；没有重试按钮（features 里没有 retry） | 全功能 |
| **TUI** | 跟 workerd 一起发版，不存在交叉组合 | — |

---

## 8. 真机验证

- 默认 full，新装后发「在当前目录建 a.txt 写入 hi，然后 cat 它」→ 文件真的建出来；流式过程中能看到「新建 ~/a.txt ✓」「运行 cat a.txt ✓」两步；答完折叠成「执行了 2 步」。
- 切到只读 → 同一条指令 → 步骤显示 ✕，带「被权限模式拒绝」；回复下方有「本轮有 N 个操作被拒绝 · 去设置」。
- codex 不配 Provider、用 `codex login` 登录 → 让它 `ls /` → 成功。
- 一轮「说明 → 工具 → 说明」：流式中、答完后、杀掉 App 重进、TUI 里打开同一个会话，四处的正文都完整，步骤顺序一致。
- 断网发一条 → 红字 + 重试；恢复网络后点重试 → 成功，并且历史里没有重复的用户消息；退出重进，失败那一条仍然是红字（没有重试按钮，因为它已经不是最后一条）。
- 正在跑工具时点停止 → 正在跑的那一步变成「已中断」；回复带「已停止」；历史一致；能重试。
- 新建项目 A、B，各开一个会话，各自让它建文件 → 文件分别落在 `/root/projects/A`、`/root/projects/B`；A 里的 CLAUDE.md 生效；重启 App 后在 A 会话续聊，cwd 还是 A。
- 在终端里 `rm -rf /root/projects/B` → 在 B 会话发消息 → 消息弹回输入框，Toast「项目目录不存在」，历史里没有多出孤立的用户行。
- ssh 进去后 `cd /root/projects/A && letoy` → TUI 新会话的状态栏显示 A；App 抽屉切到「当前项目」能看到它。

---

## 9. 待验证的兼容性问题

静态读代码确定不了、需要在手机上实测的点：

1. **claude `bypassPermissions` 在 root 下是否需要 `IS_SANDBOX=1`、它是否足够**（当前 rootfs 里的 claude CLI 版本，`claude.cjs` 注释写的是 2.1.325）。如果 CLI 改了判定方式（比如改成检查别的环境变量或者 `/.dockerenv`），以实测为准；不行的话退一步：full 用 `acceptEdits --allowedTools Bash` 来近似。
2. **readonly 的实际效果**：`default --disallowedTools …` 下 Read/Grep/Glob 能正常用、Bash 被禁用后模型不会一直撞墙；以及新版 CLI 会不会自动放行「只读 Bash」（ls/cat）导致只读模式反而能执行命令。
3. **codex 在 proot 里 `sandbox_mode="read-only"` 的表现**：是所有命令都报 bubblewrap 错误，还是能执行只读命令；模型会不会反复重试。效果差的话，codex 的 `permissionModes` 只留 `full`。
4. **codex 的 item 字段名**（`command_execution.exit_code/status/aggregated_output`、`file_change.changes[].kind`、`mcp_tool_call.server/tool/arguments/result/error`、`todo_list.items`），以当前 rootfs 里的 codex 版本 `exec --json` 实际输出为准。实现前先抓一份样本放进 `workerd/tests/fixtures/`。
5. **claude `result.permission_denials` 的字段形状**（`tool_use_id` 有没有），以及被拒的工具是不是一定会有 `is_error` 的 tool_result。
6. **claude 一个内容块一条 assistant 事件**这个假设（thinking、text、tool_use 分开发、message.id 相同）。如果有些版本会把多个块合在一条事件里发，`claudeSteps` 要按块的序号去重（设计已经按 `<msgId>#<块序>` 生成 id，两种都能处理，但要用实测样本做单测）。
7. **重试时 claude 的 jsonl 里会不会有重复的 user 消息**，以及模型对这种情况的反应（§2.4）。
8. **claude 的 resume 文件是不是按 cwd 存**（`~/.claude/projects/<转义后的 cwd>/`），这决定 §4.1 的「cwd 定死」到底是硬约束还是建议。
9. **ssh 接入后运行的 `letoy`（CLI/TUI）和 workerd 是不是同一个 proot 根文件系统**，`process.cwd()` 传给 workerd 的路径能不能直接用（§4.5）。
10. **App 步骤列表的性能**：一轮 300 步、每步 2KB detail 时，LazyColumn 里展开/收起会不会卡；历史重铺（`selectSession`）解析大 steps JSON 有没有明显延迟。必要时历史只拿 steps 的摘要（另加 `?steps=brief`），展开时再按需拉 detail。
11. **项目目录里的 `CLAUDE.md` / `AGENTS.md` 在 headless `-p` 下是否生效**。
