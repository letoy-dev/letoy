# 参与 letoy 开发

欢迎提交 Issue 和 Pull Request！参与社区讨论与代码贡献请遵守 [行为准则](CODE_OF_CONDUCT.md)。

本文说明如何搭建本地环境、在不依赖真机的情况下运行测试，以及提交规范与版本号规则。整体架构与 Android 分包说明请先阅读 [docs/architecture.md](docs/architecture.md)，一页概览：

```
Android App（Kotlin / Compose） ──UDS──▶ proot Ubuntu 里的 workerd（Node） ──spawn──▶ claude / codex / dsh / agy CLI
```

App 负责原生界面、前台服务、无障碍/边缘面板集成与运行时/Worker 管理；会话、Provider、能力扩展与 Worker 适配集中在 `workerd/`。大多数改动可以独立在一侧完成。

## 1. 开发环境

| 你要改的部分 | 所需环境 |
|---|---|
| `workerd/`（服务端、`letoy` CLI/TUI） | **Node.js 24**（使用内置 `node:sqlite`），Linux 或 macOS；不需要 Android 环境或真机 |
| `app/`（Android App） | **JDK 21+**、**Android SDK**（`compileSdk 37.2`，`buildToolsVersion 36.0.0`）、一台 **arm64-v8a** Android 8.0+ 设备或 arm64 模拟器 |
| `runtime/`（运行时底座） | aarch64 Linux + 系统 `proot`，详见 [docs/release-runtime.md](docs/release-runtime.md) |
| `tools/attach/`（电脑 ADB 接入，手机侧脚本在 `app/src/main/assets/attach/`） | POSIX `sh`（测试使用 `dash` / `bash --posix` + util-linux `script`） |

> 运行时固定使用 Node.js 24.24.0。为验证旧版运行时的兼容性，[CI](.github/workflows/ci.yml) 也会在较早版本的 Node.js 上运行 workerd 测试。

### 构建 App

```bash
# 指定 Android SDK 路径（二选一；local.properties 已被 .gitignore 忽略，切勿提交）
export ANDROID_HOME="$HOME/Android/Sdk"
# 或：echo "sdk.dir=$HOME/Android/Sdk" > local.properties

./gradlew :app:assembleDebug :app:testDebugUnitTest
# APK 产物：app/build/outputs/apk/debug/app-debug.apk

./gradlew :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

构建时 `syncWorkerd` 会自动把 `workerd/`（不含 `tests/` 和 `README.md`）同步进 APK assets，`syncLicenses` 会同步开源许可文本。App 启动时按 `workerd/server.cjs` 中的 `VERSION` 增量释放进容器，因此**修改 `workerd/` 不需要重新制作运行时包**，重新构建并安装 APK 即可。

调试运行时安装或更新时，可临时覆盖下载源：在 App 私有目录写入 `files/runtime-url.txt`，首行填写自定义 tar.gz 地址（明文 `http://` 仅放行 `127.0.0.1` / `localhost`，可配合 `adb reverse` 使用电脑本地 HTTP 服务）。

## 2. `workerd` 本地测试（无需手机）

```bash
cd workerd
node --test tests/*.test.cjs                 # 全部单测
node --test tests/chat.test.cjs              # 单个测试文件
```

单测不调用真实的第三方 CLI，而是通过环境变量注入模拟脚本：

| 变量 | 作用 |
|---|---|
| `LETOY_CLAUDE_BIN` | 指向模拟 `claude` 的可执行脚本（按 stream-json 向 stdout 输出事件） |
| `LETOY_CODEX_BIN` | 指向模拟 `codex` 的可执行脚本 |
| `LETOY_DSH_BIN` | 指向模拟 `dsh` 的可执行脚本 |
| `LETOY_AGY_BIN` | 指向模拟 `agy` 的可执行脚本 |
| `LETOY_STATE_DIR` | SQLite 状态目录（测试中通常指向临时目录） |
| `LETOY_SOCK` / `LETOY_PTY_SOCK` | HTTP API 与 PTY 终端网关的 Unix Domain Socket 路径 |
| `LETOY_TCP` | 可选，额外开启本机调试端口，例如 `127.0.0.1:8790`（默认关闭） |

新增 Worker 行为或协议字段时，请参考 `workerd/tests/chat.test.cjs` 的假 CLI 写法补充单元测试。PTY 相关用例（`tests/pty.test.cjs`、`tests/tui.test.cjs` 等）依赖 Linux `/dev/ptmx` 与 util-linux `script`，在 macOS 或缺少条件的环境下会自动跳过，CI 的 Ubuntu 环境会完整执行。

本地手动启动 `workerd` 调试：

```bash
LETOY_CLAUDE_BIN=/path/to/fake-claude node server.cjs
curl --unix-socket ~/.local/state/letoy/workerd.sock http://localhost/hello
node cli/letoy.cjs            # 连接到同一个 socket 的 TUI
```

电脑 ADB 接入脚本冒烟测试（Linux / util-linux 环境）：

```bash
sh tools/attach/tests/run.sh
TEST_SH="bash --posix" sh tools/attach/tests/run.sh
```

## 3. 提交规范与许可约定

- **一个提交聚焦一个主题**：功能改动、架构重构与纯格式化请分开提交。
- **清晰简洁的提交说明**：标题用一句话概括改动内容（中文或英文均可），正文说明背景、原因与验证方式；修复 Bug 请注明复现路径。
- **PR 流程**：从自己 Fork 的功能分支向 `master` 发起 Pull Request，确保 CI（`workerd` 单测、Android 构建与 Lint）通过。
- **贡献许可（Apache-2.0 §5）**：本项目采用 [Apache License 2.0](LICENSE)。向本仓库提交 Pull Request 或补丁，即表示你同意按照 Apache-2.0 许可证第 5 条的规定，以相同协议授权你的贡献内容。

## 4. 版本号规则

App 与 `workerd` 各自维护独立版本号：

### App：`versionName = 大.小.构建次数`

- `versionCode` 每次发布递增 `+1`，累计且不归零；`versionName` 第三段与 `versionCode` 保持一致（例如 `1.50.189` 对应 `versionCode = 189`）。
- 新增功能递增次版本号，仅修复 Bug 则只递增构建次数。
- 外部贡献者的 PR **无需**修改 `app/build.gradle.kts` 中的版本号，由维护者发版时统一更新。

### `workerd`：修改生产文件必须递增 `VERSION`

- 位于 `workerd/server.cjs` 顶部的 `const VERSION = '...'`。**凡修改 `workerd/` 下会随 APK 发布的任何文件**（`tests/` 与 `README.md` 除外），都必须更新该版本号。
- 原因：App 启动时比对 `VERSION` 决定是否重新释放并重启 `workerd`；不更新会导致已安装设备继续运行旧版脚本。
- 格式为 `大.小.补丁-标签`（例如 `0.41.18-oss`）。如修改 App ↔ `workerd` 的 HTTP/NDJSON 协议，请同步递增 `workerd/lib/api.cjs` 的 `PROTO` 并更新 `workerd/README.md`。

## 5. 反馈问题

请使用 [Bug Report 模板](.github/ISSUE_TEMPLATE/bug_report.yml) 提交 Issue，并附上脱敏后的**诊断信息**：

> App → 设置 → 关于 → **诊断信息** → 复制 / 分享

诊断信息包含 App / `workerd` / 运行时版本、状态摘要、Android 版本与日志尾部，API Key 等凭据已自动脱敏；粘贴前仍建议快速浏览一遍，确认没有你不愿公开的本地路径或文本。同时请注明机型、Android 版本、可用存储/内存，以及是否已允许「不受电池优化限制」。

## 6. 安全漏洞披露

如发现涉及凭据泄露、越权访问（例如 UDS、SSH、`RemoteProvider` 或无障碍服务）的安全漏洞，请**不要**提交公开 Issue。请按照 [SECURITY.md](SECURITY.md) 通过 GitHub Private Vulnerability Reporting 私密报告。
