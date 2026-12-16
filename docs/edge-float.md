# 边缘面板 + 悬浮对话 · 设计与验收

> 落地版本：App 0.44.109；workerd 不动（仍是 0.28.0-phone，协议 13）

## 0. 做了什么、没做什么

**做了**：
- **边缘面板**：屏幕左/右边缘一条把手。往里滑，面板跟手滑出；轻点直接展开；长按可拖到别的高度或另一侧，松手吸附，位置记住。
- 面板入口：letoy 主界面、终端；底部两颗胶囊——「操作手机」（只在设置里开了手机控制时出现）、「letoy ●」（绿点 = workerd 在线）。
- **悬浮对话框**：「letoy ●」打开，透明 Activity 上一张圆角卡片，从面板那一侧滑出，在任何 App 上面直接聊。
  - 顶栏：在线点 · Worker · 会话名 ▾（翻到会话页：切 Worker、新对话、最近会话，在跑转圈、未读圆点）｜新对话｜在 letoy 中打开｜关闭
  - 消息列表和输入框复用主聊天页的 `MessageView` / `InputBar`（模型胶囊、相册、拍照、斜杠命令都在）
  - 关掉不打断正在生成的回复；往面板一侧拖、点遮罩、返回键都能关
- **看屏幕提问**：悬浮框「+」菜单多一项。收键盘 → 整个对话框淡出 → 经无障碍截一张下面 App 的画面（把手先藏起来）→ 淡回来，截图挂成待发图。
- **分享到悬浮框**：系统分享菜单多一个「问 letoy」，文字/链接/图片带进悬浮框开新对话。任意文件仍走原来的「保存到 letoy」（进 `/root/inbox`）。
- 面板「操作手机」：同一个悬浮框，开新对话并进入操作手机模式，卡片矮一些；发出后 letoy 照手机控制原逻辑退到后台。
- 设置新增「边缘面板」一节（在「手机控制」前面）。

**没做**：
| 内容 | 原因 / 去向 |
|---|---|
| 面板里的 Termux、autosh 入口 | letoy 去掉了 Termux；autosh 后台脚本留待后续规划，有了再加入口 |
| Prez 模式（扩展模式切换与事项卡） | 暂不包含 Prez 扩展 |
| 通知「回复完成」点开进悬浮框 | 仍进主界面（现有逻辑不动） |
| 面板入口可配置 | 固定入口已满足主要场景，第一版不做 |
| 手表触摸桥 WatchTouchBridge | 属于其他项目范畴，不迁入 letoy |

## 1. 结构

```
PhoneA11yService（无障碍服务，手机控制 + 边缘面板共用，用户只授权一次）
  ├─ PhoneControl / PhoneDriver / PhoneOverlay   （phone-ctrl）
  └─ EdgePanelController                         （开关开 && 没锁屏才挂；亮灭屏/解锁广播触发重算）
        ├─ 把手窗口  TYPE_ACCESSIBILITY_OVERLAY，20dp × 110dp，排除系统返回手势
        └─ 面板窗口  全屏透明，常驻但平时 alpha=0 + 不可触摸（Android 12+ 触摸穿透要求）
              └─ ComposeView（OverlayLifecycleOwner 提供 Lifecycle/SavedState）

FloatChatActivity（透明、singleTask、独立 taskAffinity、不进最近任务）
  └─ FloatChatScreen（ui/FloatChat.kt）
        └─ ChatState.floating(ctx)   ← 第二份 ChatState
```

### 1.1 为什么悬浮框是 Activity，不是悬浮窗

设计原因：无障碍悬浮窗层级在输入法之上，会盖住键盘；Activity 有标准的键盘避让、返回手势、相册/拍照回调。
面板（无障碍层）永远在 Activity 上面，所以卡片看起来是从面板后面「接力」出来的。

### 1.2 第二份 ChatState

`ChatState` 原来是进程单例，持有「当前会话 + 消息列表 + 草稿 + 在跑的轮」。悬浮框要有自己的当前会话，
不能把主聊天页正看的会话切走，所以加了 `ChatState.floating(ctx)`：

- **各自一份**：当前会话、消息、草稿、待发图、操作手机模式、在跑的轮、跟看气泡。
- **Worker 选择**：悬浮框记在自己的偏好（`float_chat` / `worker`），切 Worker 不改主聊天页；首次默认跟主聊天页一样。
  `syncFromPrefs()` 对悬浮框这份只拉配置，不跟全局 Worker 偏好。
- **上次的会话**：悬浮框记住最后看的会话（`float_chat` / `session`），进程里第一次自动选会话时优先选它（`initialPick`）。
- **两边互相看得见**：两份各自订阅 `/events`。一边发起的轮，在另一边就是「别处发起的轮」，走 0.41 的跟看逻辑——
  同一个会话两边同时开着，都能实时看到思考和正文；另一边也会亮 Stop、拦发送（服务端本来就按会话 409）。
- **共用的**：
  - 未读点集合（两份共用一份、照旧持久化在 `chat_state`）。记未读前先看另一份是否正看着这个会话
    （主聊天页停在它上面，或悬浮框开着且停在它上面），看着就不记。
  - `RuntimeState.chatBusy`（设置页 OTA 前查）：任一份有轮在跑都算忙。原来只看自己会把另一份在跑的轮盖成空闲。
- 悬浮框这份第一次打开悬浮框时才建，平时不多占一条 `/events` 连接。

### 1.3 手机任务进行中

`PhoneControl.status.taskId != null`（有任务 begin 拿到控制权）期间，把手 **INVISIBLE + FLAG_NOT_TOUCHABLE**，面板收起。
无障碍注入的点按会落到最上层窗口，把手留着就会吃掉贴边的点按；只设 INVISIBLE 不够，窗口照样接触摸。
任务结束（status 回 IDLE）把手自动回来。读界面树时 `PhoneDriver` 本来就跳过 `TYPE_ACCESSIBILITY_OVERLAY` 窗口。

### 1.4 截图

`PhoneA11yService.capture()` 统一先藏把手、等 60ms 再截、截完放回——手机控制自己的截图也受益（不会把把手截进去）。
看屏幕提问的截图存 `cache/screen/SCR_*.jpg`（一小时前的顺手清掉），再走 `ChatState.attachImage(file://…)`，
和相册选图同一条压缩路径。

## 2. 文件

| 文件 | 作用 |
|---|---|
| `edge/EdgePanel.kt` | 开关（prefs `edge_panel`）、对外 action/extra 常量、`captureScreen` |
| `edge/EdgePanelController.kt` | 两个悬浮窗、手势、动画、把手位置、手机任务时让开、在线点（UDS `/health`） |
| `edge/EdgePanelContent.kt` | 面板 Compose 内容（遮罩 + 面板 + 两颗胶囊） |
| `edge/PanelItems.kt` | 固定入口：letoy、终端；「letoy ●」「操作手机」 |
| `edge/OverlayLifecycleOwner.kt` | 让 ComposeView 跑在服务加的窗口里 |
| `phone/PhoneA11yService.kt` | 挂/摘面板（开关、锁屏、亮灭屏）、截图藏把手、手机任务时 suppress |
| `floatchat/FloatChatActivity.kt` | 悬浮框宿主：入口意图（面板/操作手机/分享）、截图落盘、在 letoy 中打开 |
| `floatchat/FloatChat.kt` | 卡片界面：进出场动画、拖动关闭、聊天页、会话页、健康轮询 |
| `chat/ChatState.kt` / `chat/ChatMedia.kt` | `floating(ctx)`、`startDraft()`、`initialPick`、`visible`、共用未读、`chatBusy` 汇总 |
| `chat/InputBar.kt` | 可选 `onCaptureScreen`：「+」菜单多「看屏幕提问」 |
| `settings/PhoneSettings.kt` / `settings/SettingsScreen.kt` | 设置「边缘面板」一节 |
| `AndroidManifest.xml` | `FloatChatActivity` + 分享 alias `.AskLetoy`（text/*、image/*） |
| `res/values*/themes.xml` | `LetoyFloatTheme`（透明窗口，深浅色两份） |
| `res/values*/strings.xml` | 新文案；无障碍服务改名「letoy 边缘面板与手机控制」，说明补上面板 |

## 3. 构建与真机验收

构建与真机验收清单：

**构建前**
1. `./gradlew :app:assembleDebug`。如果报 `setViewTreeLifecycleOwner` / `setViewTreeSavedStateRegistryOwner` 找不到，
   在 `app/build.gradle.kts` 补两行：
   `implementation("androidx.lifecycle:lifecycle-runtime:2.10.0")`、`implementation("androidx.savedstate:savedstate:1.4.0")`。
   正常情况它们经 activity-compose 的 api 依赖传进来，不用加。
2. 装机后先确认 0.43.108 的手机控制仍正常（这次改了它的无障碍服务类）。

**边缘面板**
1. 设置 → 边缘面板 → 打开「显示边缘面板」。无障碍服务还没开会跳系统无障碍页，服务名已改成「letoy 边缘面板与手机控制」；
   开好回来，屏幕右侧（约 78% 高）出现一条灰色把手。
2. 从把手往里滑：面板跟手，松手过半展开、不过半缩回；快速甩出/甩回都对。轻点把手直接展开。
3. 长按把手（有震动）拖到左边，松手吸附到左缘；杀掉 App 重开后仍在左边。面板改从左侧出。
4. 面板里点「letoy」进主界面，点「终端」进终端；点遮罩、返回键、往外拖都能收起。
5. 锁屏后把手消失，解锁后回来。关掉开关把手立即消失。
6. 全面屏手势下，从把手处横滑不触发系统返回。

**悬浮对话**
7. 面板点「letoy ●」：卡片从面板那一侧滑出；绿点 = 运行时在线。发一句话能正常流式回复。
8. 回复中关掉卡片，过一会再打开，回复还在继续/已完成，没被打断。
9. 主界面和悬浮框各停在不同会话，互不影响；两边打开同一个会话，在一边发，另一边能实时看到（跟看）。
10. 悬浮框会话页切到 Codex，再回主界面，主界面仍是原来的 Worker。
11. 悬浮框点「在 letoy 中打开」：主界面直接停在悬浮框那个会话。
12. 杀进程后再从面板打开悬浮框，回到上次悬浮框里的会话。
13. 键盘弹起时卡片压缩在键盘上方，不被盖住；模型胶囊、相册、拍照都能用。

**看屏幕提问**
14. 在任意 App（如浏览器）里打开悬浮框，「+ → 看屏幕提问」：对话框淡出又回来，待发图是底下 App 的画面，
    没有把手、没有卡片和键盘。发出去模型能描述画面。

**分享到悬浮框**
15. 浏览器分享链接 → 「问 letoy」：卡片从底部出来，新对话，输入框里是链接，可以补一句再发。
16. 相册分享一张图 → 「问 letoy」：新对话，图挂在待发；分享多张提示「只放入第一张」。
17. 分享 PDF 只出现「保存到 letoy」，不出现「问 letoy」。

**操作手机联动**
18. 设置里开了手机控制，面板出现「操作手机」；点开是矮卡片 + 「操作手机」标签，发「打开设置看电量」，
    letoy（含悬浮框）退到后台、状态条出现，**把手消失**；任务结束后把手回来。
19. 手机任务期间模型点屏幕右缘的控件（如设置页右侧开关）能点中，没被把手吃掉。
20. 设置里关掉手机控制，面板的「操作手机」消失。

**回归**
21. 主聊天页的未读点、通知、OTA 前「有轮在跑」拦截照旧（OTA 拦截现在也认悬浮框在跑的轮）。

## 4. 已知小遗留

- `PhoneA11yService.capture()` 的失败原因（「截得太快了」等）沿用原先写死的中文，没跟 App 语言走。
- 悬浮框里未就绪（没登录/没 Key）只给一行提示 + 「在 letoy 中打开」，不铺主聊天页那套引导卡。
