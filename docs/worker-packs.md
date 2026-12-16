# Worker 包拆分

## 1. 结构

新发布的 Ubuntu 24.04 底座使用 Node 24.24.0。Worker 单独安装。清单以 [schema 2 模板](../runtime/workers.example.json) 为准。
App 先校验远端清单，通过后才更新本地缓存。远端不可用或格式有误时，依次尝试上次有效缓存、运行时包内的 `/etc/letoy/workers.json` 和可选 APK 资源。

## 2. 安装位置

- 解压到 `files/roothome/.local/share/letoy-workers/<id>/<version>/`
- 在 `files/rootfs/opt/node/bin/<bin>` 建软链，指向容器内路径
  `/root/.local/share/letoy-workers/<id>/<version>/bin/<bin>`
- runtime OTA 换 rootfs 后，App 启动时幂等重建软链（`relink`）。
- 老 runtime 内置的 claude/codex 检测为 **builtin**：可正常用，不显示卸载。

## 3. 流程

欢迎 → 电池 → 下载安装 runtime core → **worker 勾选页**（默认勾 Claude，显示体积与合计）
→ 逐个下载安装（进度/失败可重试）→ 连接 AI（只显示已装 worker）→ 主页。

- 一个都不勾：跳过连接页，直接进主页；聊天页显示「还没有安装 AI Worker」空态，
  给「安装 Worker」和「打开终端」两个入口；终端照常可用。
- 部分失败：不阻塞，进主页，Worker 卡片标「安装失败 · 重试」。

## 4. 开发者选项（彩蛋）

欢迎页 logo 7 连击（3 秒内）→ 弹窗：
- 显示当前下载源（默认 / 自定义）
- 输入框 + 「测试」（拉 `.sha256`）
- 保存 / 清除（写/删 `files/runtime-url.txt`）
- 清单地址由下载源目录推导：`<runtime url 目录>/workers.json`

## 5. 校验

- Claude、Codex、dsh 使用固定的 npm 包名和版本。配置备用源时并发探测两个源，安装由 npm 处理完整性校验。
- agy 从 Google 下载 Linux ARM64 归档，由 App 校验摘要和大小。
- 发布前运行 `python3 runtime/validate-workers.py runtime/workers.example.json --online`，核对上游 npm 元数据以及 agy 包的长度、SHA 和入口。

## 6. 兼容

- 清单条目可带 `requiresRuntime`，老 runtime 不满足时显示「需要更新运行时」。
- 如果旧版运行时已内置 CLI，则直接使用 `builtin`，跳过 Worker 安装。
