# 构建与验证运行时包

> 正式运行时包发布在独立仓库 **[letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime)**，App 默认下载地址指向该仓库的 `releases/latest/download/letoy-runtime.tar.gz`。

## 0. 运行时包组成

APK 包含客户端、workerd、原生组件、自举源码和许可证。Linux 运行时底座——Ubuntu 24.04 base、`/opt/node`（Node 24.24.0）、OpenSSH、`adb`、`git`、`unzip` 与 CA 证书——打包为 `letoy-runtime.tar.gz`，首启下载解压至 App 私有目录 `files/rootfs`。后续通过「设置 → 检查运行时更新」整包替换（用户数据位于 `files/roothome` 与 `files/state`，更新不受影响）。

AI Agent CLI（`claude`、`codex`、`dsh`、`agy`）**默认不打进运行时包**，而是通过 **Worker Packs** 机制由用户在 App 内按需直连官方源下载并校验安装（详见 [docs/worker-packs.md](worker-packs.md) 与 [runtime/workers.example.json](../runtime/workers.example.json)）。

每次发布由同一 Release 目录下的以下文件组成：

| 文件 | 内容 | App 用途 |
|---|---|---|
| `letoy-runtime.tar.gz` | rootfs 整树（ustar 格式、硬链已展开，兼容 Android toybox tar） | 首启与更新下载（支持 HTTP Range 断点续传） |
| `letoy-runtime.tar.gz.sha256` | 首行前 64 位十六进制 SHA-256 摘要 | 下载前先获取，下载完成后校验，不符立即删包报错 |
| `letoy-runtime.tar.gz.version` | 首行 = 最新版本串（`letoy-runtime <VER>`） | 「检查运行时更新」拉取并与本机 `files/runtime-version.txt` 首行比对 |
| `workers.json` | Worker Packs v2 清单（与 `letoy-runtime.tar.gz` 同目录） | App 按需下载/更新 Claude Code、Codex、dsh、agy 时读取 |
| `letoy-runtime.packages.txt` | 内置 `.deb` 包名与精确版本清单 | GPL / LGPL 合规随附清单（供对应源码追溯） |

App 侧默认地址定义在 `RuntimeBootstrap.DEFAULT_URL`：

```kotlin
https://github.com/letoy-dev/letoy-runtime/releases/latest/download/letoy-runtime.tar.gz
```

`.sha256`、`.version` 均在其后拼接后缀，`workers.json` 取同目录路径。调试或自建下载源时，可在 App 私有目录写入 `files/runtime-url.txt`（首行放自定义 tar.gz URL），OTA 与 `workers.json` 会自动跟随覆盖地址。

### ⚠️ 版本串口径

- `make-runtime-bundle.sh <VER>` 会向 rootfs 写入 `/etc/letoy-release`，内容为 **`letoy-runtime <VER>`**。
- 安装完成后，App 将该文件**整行内容**（trim 后）写入 `files/runtime-version.txt` 首行。
- 检查更新时将远端 `.version` 首行与本地首行做**精确字符串相等比较**，不相等即提示有新版本。

因此 `.version` 首行必须是完整的 `letoy-runtime <VER>`，**不能只写 `<VER>`**，否则会无限提示更新。请始终从刚打好的包中直接提取（见第 4 节）。

## 1. 构建环境准备

组装需在 **aarch64 Linux** 上执行（脚本通过系统 `proot` 进入 arm64 rootfs 执行 `dpkg -i`），可使用 ARM64 Linux 服务器或 Apple Silicon 上的 Linux 虚拟机。也可以使用 GitHub Actions 的 [Build runtime 工作流](../.github/workflows/runtime.yml) 构建。

所需工具包括 Python 3.9+、`bash`、`proot`、`curl`、GNU `tar`、`sha256sum`、`dpkg-deb`、`apt-get`（`offline-debs.sh` 在独立临时目录解析依赖，不影响宿主系统）。磁盘空间建议预留 **3 GB 以上**。

## 2. 准备输入

在 `runtime/` 目录下执行，所有中间产物和最终包均生成在 `runtime/build/`（已加入 `.gitignore`）：

```bash
cd runtime

# 2.1 下载并校验 Node.js 24.24.0（linux-arm64）
./fetch-node.sh
# 若需使用镜像源：LETOY_NODE_DIST=https://cdn.npmmirror.com/binaries/node ./fetch-node.sh

# 2.2 准备 Worker 清单（必需：同份清单会打入 /etc/letoy/workers.json 作离线兜底）
cp workers.example.json build/workers.json
# 如需更新，请同时调整版本、安装配方和归档大小。
python3 validate-workers.py build/workers.json --online
```

### 构建前清理缓存

脚本要求新的 `build/bundle-rootfs` 与 `build/offline-debs`。若本地已有这两个目录，请先移出 `build/`，避免将旧文件打入新包。

## 3. 组装运行时包

```bash
./make-runtime-bundle.sh r1     # 不传 VER 时默认读取 app/build.gradle.kts 的 versionName
```

> 建议使用独立于 App 的运行时版本串（例如 `2026.12.14` 或 `r1`），避免 App 发版而运行时未变动时造成混淆。

脚本执行步骤：
1. 拉取干净的 Ubuntu 24.04 arm64 base rootfs；
2. 清理设备节点/FIFO 并写入默认 `resolv.conf`；
3. 部署 Node.js 到 `/opt/node`；
4. 解析 `openssh-server`、`adb`、`git`、`unzip`、`ca-certificates`、`xz-utils`、`perl-base` 离线 `.deb` 闭包；
5. 在嵌套 `proot` 中离线安装上述软件包并写入仅回环（`127.0.0.1:8023`）、仅公钥认证的 `sshd` 配置（不预生成宿主密钥，设备首次启用 SSH 时现场生成）；
6. 跳过第三方 AI CLI 预装（默认走按需 Worker Packs；仅在显式设置 `LETOY_INCLUDE_LEGACY_CLI=1` 时兼容旧版离线组装流程）；
7. 写入 `/etc/letoy-release` 与 `/etc/letoy/workers.json`；
8. 展开硬链接、以 ustar 格式打包 `build/letoy-runtime.tar.gz` 并生成 `build/letoy-runtime.tar.gz.sha256`。

## 4. 本地检查与真机验证

```bash
B=build/letoy-runtime.tar.gz

# 总装脚本已经生成 .version 和安装包清单。用以下命令核验构建产物。
python3 verify-bundle.py build
cat "$B.version"
du -h "$B"
```

### 在设备上验证首次安装与升级

```bash
mkdir -p build/serve
cp build/letoy-runtime.tar.gz* build/workers.json build/serve/
python3 -m http.server 8000 --bind 127.0.0.1 --directory build/serve
# 以下命令在另一个终端执行
adb reverse tcp:8000 tcp:8000
# 仅 debug 包支持 run-as 覆盖源
adb shell "run-as com.letoy.agent.android sh -c 'echo http://127.0.0.1:8000/letoy-runtime.tar.gz > files/runtime-url.txt'"
```

验证两条路径：
- **首启安装**：清数据后重写 `runtime-url.txt` → 走完向导下载与校验 → 进入终端确认 `node -v`、`git --version`、`adb version` 正常，并通过 Worker 安装页测试按需安装一个 Worker。
- **OTA 更新**：在装有旧版运行时的设备上点击「设置 → 检查运行时更新」→ 升级成功且原有会话与配置完整保留。

验证结束后务必删除测试用的 `files/runtime-url.txt`。
