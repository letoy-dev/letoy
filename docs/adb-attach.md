# 设计：电脑 adb 免痕接入（adb-attach）

> 用法见 [tools/attach/README.md](../tools/attach/README.md)。

## 1. 为什么改

旧链路（`tools/attach/attach.sh|ps1`）第一次接入会在电脑上：可能生成 `~/.ssh/id_ed25519`、
往 `~/.ssh/config` 写一个 letoy 块、建 `~/.letoy/`（devices.json、known_hosts、启动器）；脚本还要从网上下载。
典型使用场景是「临时借别人的电脑处理一下 letoy 的事，用完就走」——这些东西会一直留在别人电脑上，不可接受。

核心需求：

1. 前提只有一个：**电脑（要进 letoy 的那台）已经 adb 连上手机**（不是 proot 里的 adb 自连）。
2. 一条 adb 命令进 proot 的 Ubuntu（里面可以自己再进 letoy CLI）；另一条 adb 命令直接进 letoy CLI。
3. 不联网下载脚本：由 adb 从手机本机的 letoy 里拉连接脚本来跑，**用完即弃，不影响电脑侧环境**。

## 2. 方案

```
电脑                       手机（adb shell 身份，uid=shell）                 手机（App 进程）            proot
adb shell -t "content read --uri content://…remote/attach | sh [-s cli]"
  ── adb ──►  content read …/attach ──────────────────────────────────►  RemoteProvider.openFile
              | sh  ◄──── letoy-attach.sh（APK assets，管道吐出）─────┘
              sh: content call pty-open "<mode> <cols> <rows>" ─────────►  AdbPtyBridge.open ──► pty.sock create
                                                                                                {run, ephemeral}
              键盘: cat | content write …/pty/<id>/in  ──管道──────────►  'i' 帧 ──────────────►  script → bash|letoy
              屏幕: content read …/pty/<id>/out | cat  ◄──管道──────────  'o' 帧 ◄──────────────
              每 0.5s 查 stty size，变了 → content call pty-resize ─────►  'r' 帧
              结束: content call pty-close ─────────────────────────────►  end
```

要点：

- **脚本在手机上跑，不在电脑上跑**。电脑只发一条 `adb shell` 命令，所以三平台一样、不需要电脑有 sh/ssh，
  电脑上不落任何文件。脚本经 `content read` 从 App 现取，经管道直接喂给手机的 `sh`，手机磁盘上也不落。
- **不开端口**。数据面是 content provider 的 `openFile` 管道（`content read` / `content write` 把
  ParcelFileDescriptor 的读端/写端接到自己的 stdout/stdin），全程走 adb 通道。没有 sshd、没有
  `adb forward`、没有 127.0.0.1 监听——也就不需要 token 或公钥（安卓的 127.0.0.1 是全机共享的）。
- **鉴权 = DUMP**。`RemoteProvider` 原本就 `android:permission="android.permission.DUMP"`，
  `call` 和 `openFile` 都受它保护，只有 adb shell 调得动。信任根还是「允许 USB 调试」，没扩大信任面。
  每次开会话发一条通知。
- **用完即弃**。会话 `create` 时带 `ephemeral: true`：workerd 侧最后一个连接断开即结束会话（杀进程组）；
  App 侧任一管道断开（content 进程退出 → EOF/EPIPE）就发 `end` 并关连接。覆盖了 shell 退出、电脑 Ctrl-C、
  拔线、App 被杀四种情况，手机上不会留下 24h 保活的孤儿 shell（内嵌终端的会话不受影响，仍是保活语义）。
- **cli 模式**：PTY 网关 `create` 加 `run` 白名单（`shell`=bash，`cli`=`/usr/local/bin/letoy` TUI）。
  不收任意命令。

### 2.1 几处细节（复发先查）

| 点 | 做法 | 原因 |
|---|---|---|
| 命令里的引号 | 外层双引号，里面不出现 `$`、单引号、反引号 | bash/zsh/fish/PowerShell/cmd 原样可用；PowerShell 5.1 传原生参数时会吃掉内嵌双引号 |
| 管道喂脚本后的 stdin | 逻辑全包在函数里，最后一行 `letoy_attach "$@" <&2` | `content read … \| sh` 时 sh 的 stdin 是管道；必须先整段读完再换成终端。adbd 把 pty 从机以读写方式挂在 0/1/2，fd 2 就是终端（再不行退 `/dev/tty`） |
| 两端夹 `cat` | `cat \| content write`、`content read \| cat` | `content` 内部用 `FileUtils.copy`，管道↔管道走 splice 在所有内核都行；对 tty 直接 splice 在部分内核会 EINVAL |
| 后台任务的 stdin | `exec 3<&0` 后 `cat <&3` | 非交互 sh 里后台任务的 stdin 默认 /dev/null |
| 窗口缩放 | 主循环 0.5s 轮询 `stty size` | 等待中的 `trap WINCH` 在 mksh 上不可靠；adb shell v2 会把电脑窗口大小同步到手机 pty |
| 参数 | `--arg "<mode> <cols> <rows>"` 空格分隔 | 老系统 `content call` 没有 `--extra` |
| 运行时没起来 | `pty-open` 回 `runtime=down` → `am start` 拉 App（只拉一次）→ 每 2s 重试，最多 2 分钟 | 非导出的 RuntimeService shell 起不了；launcher Activity 是导出的 |
| 输出编码 | 'o' 帧原样字节直通，不做 UTF-8 解码 | 多字节字符跨帧不坏 |
| 未接上就作废 | `pty-open` 后 60s 内没接上 out 管道，桥自关 | 脚本被打断在半路时不留会话 |

### 2.2 被否掉的路

- **`run-as`**：只对 debuggable 包有效，release 包不行。
- **127.0.0.1 TCP + toybox `nc` 中继**：要开端口（全机 App 都能连）就得配一次性 token；还依赖各家 ROM 的 `nc` 行为。
- **把脚本当 `lib*.so` 放 nativeLibraryDir 让 shell 直接执行**：路径随安装随机，命令里得先 `pm path` 解析，
  一行写不下也绕不开引号问题；而且往 jniLibs 塞非 ELF 文件是歪招。
- **保留 ssh、只把写配置改成临时文件**：电脑上仍要 ssh 客户端和密钥，Windows 上临时文件/权限问题多；
  进终端这件事 adb 通道本身就够了。

## 3. 改动清单

- App：`RemoteProvider` 加 `openFile`（`/attach`、`/pty/<id>/out`、`/pty/<id>/in`）与 `pty-open|pty-resize|pty-close`
  三个 op、开会话通知、`hostCommand()`；新 `AdbPtyBridge`；设置 → 连接 加两行「复制命令」，SSH 状态文案改为进阶。
  `assets/attach/letoy-attach.sh`（手机侧脚本）。版本 0.40.101。
- workerd：PTY 网关 `create` 支持 `run`（shell|cli 白名单）与 `ephemeral`；`view` 带出这两个字段。0.26.0-adbattach。
- 下线：`tools/attach/attach.sh`、`attach.ps1` 及其测试；Release 不再附带这两个脚本；CI 改跑新冒烟。
- 保留：sshd、`attach` op（加公钥）与设置里的公钥管理——给需要 scp/rsync/VS Code Remote-SSH 的人手动用，
  电脑侧完全由用户自己管。

## 4. 真机验收

1. 构建装机 0.40.101，App 起来后电脑上：
   `adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach | sh"` →
   看到提示条进 bash；`ls /`、`top`、`vim`（全屏/方向键）、中文输出、`letoy` 进 TUI 再退出。
2. 拉宽/缩小电脑终端窗口，`stty size` 跟着变；`vim` 重绘正确。
3. `exit` 后电脑回到本地提示符、终端回显正常（`stty` 已恢复）；手机 App 终端会话浮层里没有残留会话。
4. 第二条：`… | sh -s cli` 直进 TUI，退出 TUI 即断开。
5. 断开路径：会话中电脑 Ctrl-C 掉 adb 进程 / 直接拔线 → 手机上 `ps` 里对应 bash 消失（ephemeral）。
6. 冷启动：强停 App 后跑命令 → 自动拉起 App、等运行时就绪后进入。
7. Windows PowerShell 5.1 与 cmd 各跑一次同一条命令。
8. 电脑侧检查：`~/.ssh`、`~/.letoy` 均无新增。
9. 回归：App 内嵌终端会话保活/浮层不受影响；`content call … --method status` 照旧。

风险点（真机才能定）：`content write` 的系统版本下限（AOSP 里较新才有，文档写安卓 11+）；个别 ROM 的
toybox `stty raw`/`stty size` 行为；adb shell v2 的窗口尺寸同步在 Windows adb 上是否生效（不生效只影响缩放）。
