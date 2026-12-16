# 操作手机（phone-ctrl）设计与接口

> 落地版本：App 0.43.107 / workerd 0.28.0-phone（协议仍是 13，`/hello.features` 加 `phone`）

## 0. 功能范围

- 无障碍服务（读界面树、注入手势、无障碍截图、无树页面经无障碍输入通道打字）
- 安全层：
  - 全机一把控制锁
  - 快照编号校验
  - 动作去重
  - 高危动作精确确认
  - 密码和验证码交给用户接管
  - 暂停/停止，锁屏即撤销，停止后冷却 60 秒
  - 每轮最长 30 分钟，最多 300 张截图
- 顶部状态条和四周光边
- 「操作手机」按轮门控
- 三家 Worker（Claude Code / Codex / dsh）都能用
- 设置页「手机控制」
- 聊天「+」菜单「操作手机」

系统的支付安全提示由用户自行处理，letoy 不会自动点击「忽略」。

## 1. 一轮的来回

```
App 聊天（「+ → 操作手机」或消息以「操作手机：」开头，CLI/TUI 同样认）
  │ POST /chat {msg, phone:true}
  ▼
workerd  lib/phone.cjs
  ├─ msg 落成「操作手机：…」前缀（历史/重试/TUI 都按前缀认）
  ├─ register ──────────────► App PhoneSocket（抽象 socket @<包名>.phone，按对端 uid 放行）
  │                              └─ PhoneControl：建任务，回 taskId
  ├─ 每 5 秒 heartbeat；轮末 revoke（被停 = USER_STOPPED，App 冷却 60 秒）
  └─ 本轮 mcp 列表里加内置 phone（同名用户条目让位）+ 用户消息尾加一段说明
        │ claude --mcp-config / codex -c mcp_servers.phone.* / dsh patch 插 dsh-mcp-client
        ▼
     CLI 起 stdio MCP：node /workerd/cli/phone-mcp.cjs（env 带 LETOY_PHONE_SOCK、LETOY_PHONE_TASK）
        │ 握手 {"role":"mcp","taskId":…}，之后逐行 JSON-RPC
        ▼
     App PhoneMcp → PhoneControl.action → PhoneDriver（无障碍）/ PhoneOverlay（状态条）
```

用户在状态条点「停止」时，App 撤销任务，再 `POST /stop {session}` 让 workerd 停掉这一轮。

## 2. 为什么这样接

- **不开 TCP 端口**：相比 `127.0.0.1` TCP + token 方案，安卓的回环地址是全机共享的，别的 App 也能来连。
  letoy 改用抽象命名空间 Unix socket，`accept` 后核对 `peerCredentials.uid == 本 App uid`，所以不需要 token。
  proot 里的进程都是这个 uid，`adb shell` 和别的 App 一律断开。
- **stdio 小桥**：三家 CLI 都能挂 stdio MCP，但都不认「HTTP over Unix socket」。小桥（约 70 行）把逐行 JSON-RPC
  原样转发，连不上时也按 JSON-RPC 回错，不让 CLI 干等。
- **任务号不进提示词**：每轮由 workerd 经环境变量交给小桥，小桥在握手里交给 App。工具参数里没有 taskId，
  模型拿不到，也用不了上一轮的任务号。因此无需在提示词里额外约束历史任务号。
- **普通轮不给手机工具**：不是「操作手机」轮就不注入 phone MCP。即便有人手动连 socket，
  App 那边也没有对应任务，所有动作都会被拒（`TASK_EXPIRED`）。
- **这不是安全边界**：agent 与 App 同 uid、有完整 shell，管理通道它也能连。
  这套机制管的是：任务不串、生命周期可控、用户随时能停、高危动作要确认。
  它不防一个存心绕过的模型；真正的防线是用户看得见的状态条和确认卡片。

## 3. 线协议

每个连接先写一行 JSON（hello），之后都按行收发 UTF-8 JSON。

| hello | 回复 | 之后 |
|---|---|---|
| `{"role":"admin","op":"health"}` | `{ok, enabled, connected, protocolVersion:1}` | 关连接 |
| `{"role":"admin","op":"register","worker","session"}` | `{ok:true, taskId}`；或 `{ok:false, code, error}`，code 有 `PHONE_DISABLED` / `A11Y_UNAVAILABLE` / `PHONE_BUSY` / `BAD_REQUEST` | 关连接 |
| `{"role":"admin","op":"heartbeat","taskId"}` | `{ok:true, phase}`；任务失效回 `TASK_EXPIRED` | 关连接 |
| `{"role":"admin","op":"revoke","taskId","phase":"FINISHED\|USER_STOPPED"}` | `{ok:true}` | 关连接 |
| `{"role":"mcp","taskId"}` | `{ok:true}`；任务不存在或已停回 `{ok:false, error}` | 逐行 JSON-RPC（MCP 2024-11-05 … 2025-11-25），通知不回包 |

workerd 侧 register 失败时，本轮照常聊天，用户消息尾的说明改成「手机控制现在不可用（原因），请到设置里打开」，
并明令不许用 adb 或脚本代替。dsh 没装 MCP 插件时按同样方式处理。

**工具超时**：确认/接管最多等 5 分钟，所以内置条目带 `timeoutSec: 330`：
- codex 写成 `tool_timeout_sec`
- dsh 写成 `toolCallTimeoutMs`
- claude 经进程环境 `MCP_TOOL_TIMEOUT=330000`

## 4. 工具

begin、observe、shot、tap、long_press、type、scroll、scroll_to、open、navigate、wait、confirm、handoff、status、
wait_resume、end、batch、read_rules。

关键差异：参数里没有 taskId；begin 不再有 screen 参数（没有后台屏）。

规则全文在 `app/src/main/assets/phone/OPERATING.md`，第一次 begin 时随结果返回。

## 5. App 侧文件

| 文件 | 作用 |
|---|---|
| `phone/PhoneA11yService.kt` | 无障碍宿主；`host` 流给 PhoneControl；无障碍截图 |
| `phone/PhoneDriver.kt` | 读树、快照、手势、输入、滚动、打开 App、等界面稳定 |
| `phone/PhoneControl.kt` | 任务登记、控制锁、确认/接管、暂停/停止、动作执行、截图 |
| `phone/PhoneMcp.kt` | JSON-RPC：工具清单、参数校验、batch / scroll_to 编排 |
| `phone/PhoneOverlay.kt` | 状态条、确认/接管卡片、四周光边（无障碍悬浮层） |
| `phone/PhoneSocket.kt` | 抽象 socket 服务、uid 校验、admin/mcp 两种连接 |
| `settings/PhoneSettings.kt` | 设置「手机控制」一节 |
| `LetoyApp.kt` | 接线：退到后台、截图、停止本轮 |
| `runtime/daemon/WorkerDaemon.kt` | 给 workerd 传 `LETOY_PHONE_SOCK=@<包名>.phone` |
| `chat/ChatState.kt` / `chat/InputBar.kt` | 操作手机模式（`phone:true`）、「+」菜单项、输入框上方标签 |
| `res/xml/phone_accessibility.xml` | 无障碍服务配置（读窗口内容、手势、截图、flagInputMethodEditor） |

## 6. 验证

- **workerd**：`node --test tests/phone.test.cjs`，共 5 例，用假 App socket 加假 claude CLI。覆盖：
  - 认「操作手机」轮
  - MCP 翻译带超时
  - 登记、续租、撤销，以及不可用时退成说明
  - stdio 小桥：握手、转发，连不上时回错
  - `/chat` 只在本轮注入 phone MCP、轮末撤销，普通轮不给
- **App**：真机验收清单：
  1. 设置 → 手机控制：打开开关后跳到系统无障碍页；启用「letoy 边缘面板与手机控制」（0.44.109 起改名，边缘面板共用这个服务）后，状态变「已连接」。
  2. 聊天「+ → 操作手机」，发「打开设置，看看电池电量」。letoy 退到后台，顶部出现「Claude · 正在操作」状态条和光边，模型按 begin → open → observe → end 完成并汇报。
  3. 逐步确认模式下点「发送」类按钮，弹出确认卡片；点「取消」后本轮停止，聊天里显示已停止。
  4. 状态条「暂停 / 继续」、「停止」都能用；停止后 1 分钟内再发操作手机，模型如实回答「刚叫停过」。
  5. 锁屏后任务撤销。
  6. Codex、dsh 各跑一次第 2 条，确认工具名能出现（`mcp__phone__*` 或对应家的写法）。
  7. 手机控制开关关着时发操作手机，模型回答「没开」，不去用 adb。
  8. 构建前确认 `kotlinx-coroutines-android` 在 runtime classpath 里：`./gradlew :app:dependencies --configuration debugRuntimeClasspath | grep coroutines-android`。
     PhoneControl 用到 `Dispatchers.Main`，这个库目前只靠 Compose/lifecycle 间接带进来。当前由 Compose/lifecycle 间接引入。

已知小遗留：状态条第二行「正在点击…」，以及自动执行模式下的「自动执行：…」，目前写死中文，没有跟 App 的语言设置走。
