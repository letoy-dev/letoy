# 从电脑连接（adb，免痕）

电脑已经用 adb 连上手机（`adb devices` 能看到），就能用**一条命令**进手机上的 letoy：

| 想进哪 | 在电脑终端里运行 |
|---|---|
| 手机里的 Ubuntu（proot）——里面输入 `letoy` 就是 letoy CLI | `adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach \| sh"` |
| 直接进 letoy CLI | `adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach \| sh -s cli"` |

（表格里的 `\|` 是 Markdown 转义，实际就是一个竖线。下面是可直接复制的原文。）

```sh
adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach | sh"
adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach | sh -s cli"
```

- macOS / Linux（bash、zsh、fish）、Windows（PowerShell、cmd）**写法完全一样**，不用改引号。
- 多台手机：`adb -s <serial> shell -t "…"`，或先设环境变量 `ANDROID_SERIAL`。
- 退出：Ubuntu 里 `exit`（或 Ctrl-D），CLI 里按它自己的退出键；直接拔线也行。手机上的这次会话随之结束。
- 两条命令也可以在 App 里复制：**设置 → 连接 → 电脑进 Ubuntu（adb）/ 电脑进 letoy CLI（adb）**。

## 电脑上会留下什么

**什么都不留。** 不下载脚本、不写 `~/.ssh/config`、不生成或上传 ssh 密钥、不装启动器、不建 `~/.letoy`。
用别人的电脑临时处理一下，拔线走人就行。

电脑那头只用到 adb 本身。adb 自己的状态（例如第一次连接时 adb 生成的 `~/.android/adbkey`、
手机上「允许 USB 调试」的授权记录）是 adb 的，不是 letoy 写的；在别人电脑上用完如果介意，
可以在手机「开发者选项 → 撤销 USB 调试授权」。

## 原理

1. `content read --uri content://…remote/attach` 在**手机上**以 adb shell 身份向 letoy App 要连接脚本，
   App 从 APK 里（`app/src/main/assets/attach/letoy-attach.sh`）原样吐出来，直接管道给手机的 `sh` 运行——
   脚本不落到电脑上，也不落到手机磁盘上。
2. 脚本调 App 的 `pty-open`，App 在 proot 里开一个终端会话（与 App 内嵌终端同一个 PTY 网关；
   `cli` 模式直接起 `letoy`）。
3. 键盘和屏幕各走一根管道：`content write …/pty/<id>/in` 把按键送进去，`content read …/pty/<id>/out`
   把输出送回来；窗口大小变化由脚本每 0.5 秒查一次，变了就 `pty-resize`。
4. 会话是「用完即弃」的：shell 退出、电脑 Ctrl-C 断开 adb、拔线、App 被杀——任何一根管道断开，
   手机上的会话就结束，不留后台 shell。

**手机上不开任何端口**（不起 sshd、不 `adb forward`），数据全程走 adb 自己的通道。

## 安全

- 入口是 App 导出的 content provider `content://com.letoy.agent.android.remote`，受
  `android.permission.DUMP` 保护：只有 adb shell 身份拿得到，手机上的其他 App 申请不到。
  能跑 adb shell 的人本来就能装卸 App、操作屏幕，所以**信任根就是你在手机上点过的「允许 USB 调试」**，
  没有扩大信任面。
- 每次有电脑开会话，手机都会发一条通知「有电脑经 adb 进入了 letoy」。

## 要求

- 手机：letoy 0.40.101 及以上，至少打开过一次（装好运行时）；开发者选项里打开「USB 调试」（或无线调试）。
  安卓 11 及以上（用到系统 `content write`）。
- 电脑：只要 `adb`（macOS `brew install android-platform-tools`；Debian/Ubuntu `sudo apt install adb`；
  Windows `winget install Google.PlatformTools`；或官方 [platform-tools](https://developer.android.com/tools/releases/platform-tools)）。
  不需要 ssh。

## 常见问题

- **「需要一个终端。请用 adb shell -t」**：命令里少了 `-t`，或者是在非交互环境（脚本、CI）里跑的。
- **「手机上的运行时还没起来，正在打开 letoy…」**：脚本会自动打开 App 并等最多 2 分钟；第一次装好后首次启动会慢一些。
- **「调不通手机上的 letoy」/ `content read` 报 `No content provider`、`Unsupported`**：手机上没装 letoy，或者版本太旧
  （0.40.101 之前没有这个入口），升级 App。
- **`unauthorized`**：手机上没点「允许 USB 调试」，拔插一下线再点。
- **中文 / 颜色乱码**：电脑终端要用 UTF-8（Windows 建议用 Windows Terminal）。

## 进阶：自己用 ssh（可选）

App 里仍保留 sshd（设置 → 连接 → 电脑接入（SSH），默认关，只认公钥）。这条路需要你**自己**准备公钥、
自己 `adb forward` 和配置 ssh，letoy 不会替你改电脑上的任何东西：

```sh
adb shell "content call --uri content://com.letoy.agent.android.remote --method attach --arg <名字> --extra 'pubkey:s:<你的公钥一整行>'"
adb forward tcp:18023 tcp:8023
ssh -p 18023 root@127.0.0.1
```

用完在 App 设置里删掉这把公钥、关掉 SSH 开关，`adb forward --remove tcp:18023`。
需要 scp / rsync / VS Code Remote-SSH 时才用得上；只是进终端或 letoy CLI，用上面的 adb 命令就够了。

## 开发

- 手机侧脚本：`app/src/main/assets/attach/letoy-attach.sh`（安卓 `/system/bin/sh` 是 mksh，按 POSIX sh 写）。
- App 侧：`runtime/attach/RemoteProvider.kt`（`openFile` 的 `/attach`、`/pty/<id>/in|out` + `pty-open|resize|close` 三个 op）、`runtime/attach/AdbPtyBridge.kt`。
- workerd 侧：PTY 网关 `create` 的 `run: "cli"` 与 `ephemeral: true`（`workerd/lib/pty.cjs`）。
- 冒烟：`sh tools/attach/tests/run.sh`（假 `content`/`am` + `script(1)` 造 pty，默认 dash；`TEST_SH="bash --posix"` 换 shell）。
- 设计与取舍：[docs/adb-attach.md](../../docs/adb-attach.md)。
