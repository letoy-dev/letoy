# runtime

letoy 的 Linux 运行时底座构建脚本（构建与验证步骤见 [docs/release-runtime.md](../docs/release-runtime.md)）。

- `make-runtime-bundle.sh` — **总装主入口**：将干净的 Ubuntu 24.04 arm64 rootfs、Node.js（`/opt/node`）以及 `openssh-server` / `adb` / `git` / `unzip` 等离线 `.deb` 闭包打包成 `build/letoy-runtime.tar.gz` 与 `.sha256`，发布至 [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime)。AI CLI 默认不打入运行时，改由 App 内 Worker Packs 按需从官方源安装（仅显式指定 `LETOY_INCLUDE_LEGACY_CLI=1` 时兼容旧版离线预装）。
- `workers.example.json` — Worker Packs v2 清单模板（匹配 `WorkerPacks.kt` 解析规则）；已固定版本，复制为 `build/workers.json` 后由打包脚本检查，升级时同步更新版本与归档校验和，随运行时 Release 同目录发布（也会自动写入包内 `/etc/letoy/workers.json` 作离线兜底）。
- `fetch-rootfs.sh` — 下载 Ubuntu 24.04 arm64 base（SHA-256 校验）并解包。
- `fetch-proot.sh` — 从 Termux 官方仓库拉取 Android arm64 兼容的 `proot` / `libtalloc` / `libandroid-shmem` 二进制。
- `fetch-node.sh` / `stage-node.sh` / `import-node.sh` — 下载并校验官方 Node.js `linux-arm64`（`v24.24.0`）部署至 `/opt/node`；支持 `LETOY_NODE_DIST` 自定义镜像源。
- `offline-debs.sh` — 离线 `.deb` 闭包解析下载器，基于目标 rootfs 的 `dpkg/status` 独立解析依赖，不影响宿主系统。
- `fetch-codex.sh` — 下载 `@openai/codex` 主包与 `linux-arm64` 平台包（仅在 `LETOY_INCLUDE_LEGACY_CLI=1` 兼容流程中使用）。
- `install-ssh.sh` / `install-claude.sh` / `import-node.sh` / `import-rootfs.sh` / `add-key.sh` — 早期逐件通过 `adb` 导入与注入公钥的调试脚本。
