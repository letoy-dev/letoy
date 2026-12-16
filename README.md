<h1 align="center">
  <img src="docs/assets/letoy-social.png" width="760" alt="letoy · 把手机变成一台真正的工作站">
</h1>

<p align="center"><a href="README.en.md">English</a> · <strong>中文</strong></p>

**letoy** 是一款开源 Android 应用。它在应用的私有沙箱中运行完整的 Linux 用户态环境（`proot` + Ubuntu 24.04 + Node.js），让 **Claude Code**、**Codex CLI**、**DeepSeek dsh** 和 **Antigravity CLI (`agy`)** 等 AI 工具以常驻 Worker 的形式在手机上运行。无需 Termux、电脑或云中转。

## 核心特性

- **手机原生 Linux 环境**：App 内置独立打包的 `proot` 引擎（不依赖 Termux 应用或路径），首次启动下载 Ubuntu 24.04 rootfs + Node.js + OpenSSH + Git/ADB 运行时底座。
- **多 Worker 与按需安装（Worker Packs）**：支持 **Claude Code**（`claude`）、**Codex CLI**（`codex`）、**DeepSeek dsh**（`dsh`）与 **Antigravity CLI**（`agy`）。APK 和默认运行时**不再捆绑分发第三方 AI CLI**，由用户按需安装。Claude、Codex 与 dsh 通过 npm 安装官方包，允许使用配置的镜像，完整性由 npm 校验。agy 归档由 App 校验 SHA-512。
- **原生聊天界面**：流式输出、思考与工具调用步骤时间线、多图与文件输入、项目工作区、多会话管理、四层配置（`Worker → Provider → Model → 推理强度`）；切后台或锁屏不中断，回复完成自动通知。
- **灵活接入 AI**：支持 App 内直接完成账号授权登录（Claude / ChatGPT / Google 等），也支持配置任意 Anthropic 兼容或 OpenAI 兼容的自定义 Provider（带 API Key 与自动拉取模型目录）。
- **内嵌终端与 `letoy` CLI / TUI**：自研单 Canvas 终端模拟器（支持自由选区复制与扩展键栏），可直接使用 `apt`、`git`、`npm` 等工具；内建 `letoy` 命令行 / TUI，与 App 共享同一份 SQLite 会话与配置并实时同步。
- **电脑免痕 ADB 接入与可选本机 SSH**：USB 或无线 ADB 连接电脑后，一条 `adb shell` 命令即可进入手机里的 Ubuntu 或 `letoy` CLI，接入脚本由手机 App 现场提供，**电脑上不写入任何文件**（见 [tools/attach/README.md](tools/attach/README.md)）；另可选开启仅监听 `127.0.0.1:8023`、仅公钥认证的 SSH 服务。
- **操作手机（可选）**：用户手动开启无障碍服务后，支持通过本地 MCP 工具让 Agent 观察屏幕并执行点击、滑动与输入，内置悬浮状态条、密码框自动脱敏与人工接管、高风险操作二次确认（见 [docs/phone-ctrl.md](docs/phone-ctrl.md)）。
- **边缘面板与悬浮对话（可选）**：屏幕侧边快速呼出悬浮对话框，并支持系统分享菜单「问 letoy」与「保存到 letoy」（见 [docs/edge-float.md](docs/edge-float.md)）。
- **能力扩展、配额与自举**：统一管理 MCP Server、Skills、共享记忆与自定义模块（[docs/capabilities-memory.md](docs/capabilities-memory.md)、[docs/modules.md](docs/modules.md)）；Provider 用量与配额监控（[docs/provider-quota.md](docs/provider-quota.md)）；本机配置与会话备份恢复；可选无线 ADB 自愈；以及实验性的手机端源码自举编译（需 Debug 包及兼容的 ARM64 aapt2 等工具）（[docs/selfhost-design.md](docs/selfhost-design.md)）。
- **常驻服务、在线更新与双语支持**：`specialUse` 前台服务保障后台长任务运行；运行时在线整包更新且保留用户数据；一键生成脱敏诊断信息；内置离线开源许可查看器；中英文界面即时切换。

## 系统要求

| 项目 | 要求 |
|---|---|
| Android 版本 | Android 8.0（API 26）及以上 |
| CPU 架构 | **arm64-v8a**（不支持 32 位 ARM 或 x86） |
| 存储空间 | 首次安装建议预留 **3 GB** 以上可用空间（含运行时解压与更新时新旧版本切换余量）；长期使用建议 **10 GB** 以上 |
| 内存 | 建议 **8 GB RAM** 及以上；较小内存机型也可运行，但执行长任务时更易受系统后台回收影响 |
| 网络 | 首次启动下载运行时底座、按需安装 Worker 以及访问 AI 服务均需联网（默认使用 GitHub、官方包源及清单配置的镜像） |

## 安装与首次启动

1. **下载安装 APK**：前往 [Releases](https://github.com/letoy-dev/letoy/releases) 下载最新 `letoy-<版本>.apk` 并安装（需在系统设置中允许安装未知来源应用）。
2. **完成首启向导**：
   - **欢迎**：查看运行时大小与存储要求。
   - **电池优化**：建议允许「不受电池优化限制」，避免部分 ROM（如三星、小米、OPPO、vivo 等）限制后台网络或中断长任务。
   - **下载并安装运行时**：从 [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime/releases) 下载运行时底座，自动校验 SHA-256 并解压（支持断点续传；也可自建源覆盖）。
   - **按需安装 Worker**：勾选需要的 AI CLI（如 Claude Code、Codex、DeepSeek dsh、Antigravity CLI），设备按清单从包源或镜像下载安装；也可跳过，仅使用 Linux 终端。
   - **连接 AI**：在 App 内完成账号登录，或填写自定义 Provider 的 Base URL 与 API Key。
3. **通知权限**：建议开启通知权限，用于常驻服务状态展示与后台回复完成提醒。

## 隐私、权限与安全说明

letoy 坚持本地优先与最小信任面原则：

- **零遥测**：不收集任何使用行为数据，不集成任何统计、广告或第三方崩溃上报 SDK。
- **凭据仅留本机**：API Key、账号凭据与会话记录均保存在 App 私有目录中；已禁用 Android 系统云备份（`allowBackup=false`），不会上传至云端备份。
- **网络访问**：安装和更新会访问运行时源、Worker 官方源及清单中的 npm 镜像，可能并发测速。授权、聊天和配额查询会连接相应服务商。展示远程图片时会请求图片所在域名。用户运行的工具、MCP 和 CLI 也可能独立联网。
- **Agent 权限**：新 Worker 默认使用 `full`，可在运行环境内执行命令、修改文件和安装软件。各 Worker 共用部分数据目录。请核实项目与服务商的可信度，按需切换只读模式并备份重要文件。
- **本地 IPC 隔离**：App 与 `workerd` 通过私有目录 Unix Domain Socket 通信；操作手机的抽象 Socket（`@<package>.phone`）强制校验对端进程同 UID；SSH 默认关闭，开启后也仅监听 `127.0.0.1:8023` 且仅允许公钥登录。

### 敏感权限说明

以下权限均按需触发或默认关闭，用户可随时在系统设置中撤回：

| 权限 / 组件 | 用途说明 | 默认状态与保护措施 |
|---|---|---|
| `BIND_ACCESSIBILITY_SERVICE`（无障碍服务） | 用于「操作手机」与「边缘面板」悬浮入口 | 默认关闭，需用户主动前往系统无障碍设置开启；密码输入框自动脱敏并交还人工操作，敏感动作需弹窗确认 |
| `WRITE_SECURE_SETTINGS` | 仅用于可选的「本机无线 ADB 自愈」开关 | 签名级权限，安装时不会自动授予；仅在用户主动通过电脑 `adb pm grant` 授权后生效 |
| `FOREGROUND_SERVICE_SPECIAL_USE` | 托管常驻 `proot` / `workerd` 前台服务，防止长对话在锁屏或切后台时被中断 | 运行时伴随常驻系统通知，随时可在设置中停止 |
| `RECEIVE_BOOT_COMPLETED` | 可选的「开机自动启动运行时」 | 可在设置中开关，未开启时不自启 |
| `<queries>`（Launcher / HTTP(S) Intent） | 供「操作手机」工具按名称查找并打开第三方应用或链接 | 仅在用户主动启用操作手机并调用相关工具时使用，不上传已安装应用列表 |
| `RemoteProvider`（导出 ContentProvider） | 为电脑 `adb shell` 免痕接入提供连接脚本与 PTY 通道 | 受 `android.permission.DUMP` 保护，第三方普通 App 无法调用，仅限具备 `adb shell` 权限的调试通道 |

如发现安全漏洞，请**不要**在公开 Issue 中披露，请参照 [SECURITY.md](SECURITY.md) 通过 GitHub Private Vulnerability Reporting 私密提交。

## 从源码构建

构建环境要求：**JDK 21+**、**Android SDK**（`compileSdk 37.2`，`buildToolsVersion 36.0.0`）、**Node.js 24**（运行 `workerd` 单元测试）。

```bash
git clone https://github.com/letoy-dev/letoy.git && cd letoy

# 指定 Android SDK 路径（二选一；local.properties 已被 .gitignore 忽略，切勿提交）
export ANDROID_HOME="$HOME/Android/Sdk"
# 或：echo "sdk.dir=$HOME/Android/Sdk" > local.properties

# 构建 Debug APK 并执行 Android 本地单测
./gradlew :app:assembleDebug :app:testDebugUnitTest
# 产物：app/build/outputs/apk/debug/app-debug.apk

# 运行 workerd 单元测试（无需手机，零 npm 依赖）
cd workerd && node --test tests/*.test.cjs
```

APK 包含客户端、`workerd`、原生组件、许可证和自举源码快照；Linux 运行时底座由独立仓库 [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime) 分发。

- 整体架构：[docs/architecture.md](docs/architecture.md)
- 构建与验证运行时包：[docs/release-runtime.md](docs/release-runtime.md)
- 参与开发指南：[CONTRIBUTING.md](CONTRIBUTING.md)

## 项目结构

| 目录 | 说明 |
|---|---|
| `app/` | Android 客户端（Kotlin / Jetpack Compose）：按功能拆分的界面模块、前台服务、无障碍与边缘面板、运行时安装/更新与 Worker 管理 |
| `workerd/` | 运行在 Linux 容器内的常驻服务（Node.js，零 npm 依赖）：SQLite 会话与配置、Provider/模型目录、多 Worker 适配器、PTY 终端网关、`letoy` CLI/TUI |
| `runtime/` | 运行时底座构建脚本（Ubuntu rootfs、Node.js、离线 deb 闭包与 `workers.example.json` 清单样例） |
| `tools/` | 电脑 ADB 免痕接入测试脚本、自举种子工具、图标生成工具等 |
| `docs/` | 架构文档、功能设计文档与第三方开源许可清单 |

## 许可证与第三方声明

本项目源码采用 **Apache License 2.0** 开源，详见根目录 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)（`Copyright 2026 letoy-dev`）。

letoy 在 APK 与运行时包中打包分发了部分第三方开源组件，各组件均遵循其原有许可证，其中包含 `proot`（GPL-2.0-or-later）、`talloc`（LGPL-3.0-or-later）、`libandroid-shmem`（BSD-3-Clause）、JetBrains Mono（SIL OFL 1.1）、Lucide Icons（ISC），以及运行时包内的 Ubuntu 24.04 软件包与 Node.js（MIT）。完整组件清单、源码对应版本及 GPL/LGPL 源码获取方式请见 [docs/licenses/THIRD-PARTY-NOTICES.md](docs/licenses/THIRD-PARTY-NOTICES.md)，亦可在 App 内 **设置 → 关于 → 开源许可** 中离线查阅。

**商标与无隶属声明**：letoy 是独立维护的开源项目，与 Anthropic、OpenAI、DeepSeek、Google、Canonical、Termux 均无隶属、赞助或官方背书关系。使用各第三方 AI CLI 及对应服务时，请自行遵守其各自的服务条款与使用规范。
