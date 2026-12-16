# letoy 自举设计稿：App 内编译自己、装回自己、迭代自己

> 本文包含历史设计及后续计划。当前自举流程要求 Debug 安装、兼容 Android ARM64 的 aapt2 和开发者签名材料。正式 APK 不支持通过 run-as 导入。当前版本号不拼接提交后缀。

> 依据：前期真机验证结论与 `docs/release-runtime.md`、`proto12-design.md`。

## 0. 背景与结论速览

自举的原始动机是自编译闭环（见 `docs/architecture.md`）。adb 自连已落地，缺的是 **JDK + Gradle + Android SDK + 能在 arm64 跑的 aapt2**。
设计分为三个环节。先在设备上构建 APK，再安装并恢复会话，最后由 Agent 自动完成修改、构建、安装与验证。

| # | 问题 | 推荐 | 一句话理由 |
|---|---|---|---|
| 1 | 工具链形态 | **独立可选包，首次使用时在设备上在线拉取**，装在 App 私有 `files/selfhost/`，bind 进 proot 的 `/opt/letoy-selfhost` | rootfs 整包 OTA 不碰它；JDK/SDK 不进 letoy 分发物（合规）；runtime 包体积不变 |
| 2 | 源码 | 首选 GitHub https（或用户自建镜像）；**APK assets 里放一份本版源码快照（约 0.8MB）**作种子 | 快照保证「手上这个 App 的源码」永远拿得到，也是开源源码随附 |
| 3 | 构建编排 | **脚本是唯一实现，workerd 用作业 API 包一层**（`/selfhost/*` 作业 + `letoy build` CLI） | 冷构建超过 claude Bash 工具 10 分钟上限，agent 要能「起作业→分段等」；终端直接跑脚本也行 |
| 4 | 自更新 | **adb 路径：交给 shell uid 侧的 runner 去装**（`adb shell setsid` 后台脚本：备份旧 APK→`pm install`→`am start` 拉回→健康检查→失败自动回滚），结果用 `content call` 回报 App | App 装新版时进程树（含 proot、adb client、agent 自己）必死，只有 adbd 下的进程活得过去 |
| 5 | 防呆 | 装前校验 APK（包名/签名/版本/Manifest/dex），runner 负责回滚，自动更新设有次数限制；工具链做完整性自检，坏了就修复 | proot 做不到只读挂载，硬保护不现实，靠检测加修复 |
| 6 | 合规 | letoy 只分发「清单 + 脚本 + 自编 aapt2」，JDK/Gradle/SDK/Maven 依赖都由设备从官方源（或用户选的镜像）直取；SDK 许可让用户在界面上自己点同意 | 避免在运行时包中分发完整的 Android SDK |
| 7 | 验证 | 分别验证本地构建、安装后续聊和自动更新 | 见 §7 |

## 1. 现状事实与三处口径修正

基于前期真机实测结论（工具链组成、aarch64 aapt2 替换、内存口径、AGP/Kotlin 版本）。读代码后有三处要以代码为准：

1. **rootfs 里不设 `ANDROID_SERIAL`**。宿主机 proot 常用 `127.0.0.1:5555`，但 letoy rootfs 里 adb 自连注册出来的名字是 `emulator-5554`，设了反而让裸 `adb` 报 not found（`WorkerDaemon.kt:52`、`WorkerdDeploy.kt:61-66` 注释）。只有一个 transport，不会歧义。本稿所有脚本都**不设** ANDROID_SERIAL，需要指定设备时用 `adb devices` 实际查到的名字。
2. **compileSdk 实际是 `release(37){ minorApiLevel = 2 }`**（`app/build.gradle.kts`），targetSdk 36。要装哪个 SDK 平台**从仓库现读**，不写死（§2.3）。
3. **版本号是三点式** `大.小.versionCode`（以 `app/build.gradle.kts` 与 `CONTRIBUTING.md` 规则为准）。

已有可复用件：`ProotRuntime.guestBinds`（统一 bind）、`ensureRootHome`（`/root` 独立于 rootfs、OTA 不丢）、`WorkerdDeploy` 写 profile.d 的模式、`AdbServerDaemon`（UDS keeper）、`BootReceiver`（已收 `MY_PACKAGE_REPLACED`，但受「开机自启」开关门控）、`RemoteProvider`（DUMP 保护的 `content call` 通道，shell 身份可调，已验）、`login.cjs` 的作业模型（start/status/cancel + 终态集合）、协议 12 的 `reconcileInflight`。

## 2. 工具链进 rootfs 的形态

### 2.1 三选一的取舍

| 方案 | 体积/OTA | 合规 | 结论 |
|---|---|---|---|
| A 并进 runtime bundle | 包从约 400MB 涨到 1GB 以上，所有用户都得背；工具链每升一次就得发一次整包 OTA | ✗ 要再分发 JDK 和 SDK（SDK 许可不允许） | 否 |
| **B 独立可选包，在线拉取（推荐）** | runtime 不变；只有打开「自举」的人才付出磁盘 | ✓ letoy 只发清单和脚本 | **是** |
| C 在 rootfs 里 `apt install` | 装进 rootfs，下次 OTA 整包换掉就没了；noble 的 openjdk 版本也不受我们控制 | ✓ | 否（只有 git/unzip 这类小件走 bundle，见 §2.6） |

### 2.2 位置与持久化

```
App filesDir/selfhost/              ── bind ──▶  /opt/letoy-selfhost   （ProotRuntime.guestBinds 新增一条）
  tc/<tcver>/{jdk,gradle,sdk,aapt2}     工具链本体；装完不再改，有 MANIFEST.sha256
  tc/current -> <tcver>                 原子切换；旧版本保留 1 个用来回退
  tc/current/env.sh / env.json          安装器生成的环境（§4.2）
  gradle-home/                          GRADLE_USER_HOME：gradle.properties、init.d、caches
  android-home/                         ANDROID_USER_HOME：debug.keystore（§5.1）
  apks/<buildId>/{app-debug.apk,meta.json}   最近 5 次构建的产物，超出就删
  jobs/<jobId>.log                      作业日志（workerd 也会在 /state 记索引）
/root/projects/letoy                    源码检出（在 roothome 里，OTA 不丢；/projects 能直接选作会话 cwd）
```

- runtime OTA（`RuntimeUpdate` 换的是 `files/rootfs`）不碰 `files/selfhost` 和 `files/roothome`，工具链、缓存、源码、keystore 都保得住。
- 清除 App 数据或卸载会一起清掉，这是预期行为。设置页要写明这一点。
- 不放 `/root/.gradle`：工具链和缓存跟用户家目录分开，磁盘占用好统计，「清理构建缓存」也只删 `gradle-home/caches`，不会误伤用户文件。

### 2.3 组成清单（版本从仓库读，不写死）

安装器 `tc plan` 读检出的源码，算出需要哪些组件：

| 组件 | 版本来源 | 必需 | 说明 |
|---|---|---|---|
| JDK 21 aarch64（Temurin） | 清单固定 | ✓ | 删掉 `lib/src.zip`、`jmods/`（约 -90MB） |
| Gradle | `gradle/wrapper/gradle-wrapper.properties` 的 distributionUrl，用其中的 `distributionSha256Sum` 校验 | ✓ | 脚本直接调 `tc/current/gradle/bin/gradle`，**不走 gradlew**，省掉 wrapper 再下一遍；版本不一致时退回 `./gradlew`，下载地址走镜像 |
| SDK `platforms;android-<compileSdk>` | `app/build.gradle.kts` 的 compileSdk 表达式（含 minorApiLevel） | ✓ | |
| SDK `build-tools;<ver>` | AGP 默认值，或 `buildToolsVersion`（目前用 37.0.0） | ✓ | 里面的 x86_64 二进制不会被执行（d8/apksigner 是 jar），但目录得在，AGP 要检查 |
| aapt2 arm64 静态版 | 清单固定 | ✓ | 同时覆盖 `android.aapt2FromMavenOverride` 和 `sdk/build-tools/<ver>/aapt2`；来源见 §6 |
| `cmdline-tools;latest` | 清单 | 安装期需要 | 只用 sdkmanager 装组件，装完可删（选「最小」档时删） |
| platform-tools / ndk | — | ✗ | adb 用 rootfs 自带的 noble 版；letoy 没有 native 编译 |
| Gradle 依赖预热缓存 | — | ✗ | **不公开分发**；可由本地开发机自行导入（§2.5） |

### 2.4 磁盘预算（估算值，以真机实测为准）

| 档 | 内容 | 下载 | 落盘 |
|---|---|---|---|
| 最小可构建 | JDK(瘦身) + Gradle + platform + build-tools + aapt2，装完删 cmdline-tools；第一次构建拉下来的依赖缓存；一份 app/build | ≈ 0.6GB 工具链 + ≈ 0.5GB Maven | ≈ 0.7GB + 缓存 ≈ 1.2GB + 构建 ≈ 0.3GB **≈ 2.2GB** |
| 全量 | 上面这些 + 保留 cmdline-tools、完整 JDK、5 个历史 APK、Kotlin/Gradle 多版本缓存 | — | **≈ 3–3.5GB** |

开启自举的门槛：剩余空间 ≥ 4GB（最小档 + 余量），总内存 ≥ 6GB（§4.4）。

真机实测参考（2026-11-21，真机 proot，增量 `assembleDebug`）：**6 分 46 秒**（gradle daemon 预热、Kotlin 增量）。全量 `android-sdk/` 目录 2.5G（含 letoy 不需要的 ndk/cmake/platform-tools，最小档远小于此）；letoy 源码树（不含 build）21M；gradle-home 因 proot IO 未完成精确统计，预算按 1–3G 估。

### 2.5 下载源与镜像

| 组件 | 主源 | 国内镜像（用户可选，或测速自动选） |
|---|---|---|
| JDK | api.adoptium.net / GitHub Releases | `mirrors.tuna.tsinghua.edu.cn/Adoptium/` |
| Gradle | services.gradle.org/distributions | `mirrors.cloud.tencent.com/gradle/` |
| SDK 组件 | dl.google.com/android/repository | `mirrors.cloud.tencent.com/AndroidSDK/`（根目录直挂 `repository2-3.xml`，**已探针确认**；个别文件缺失，须保留直连 Google 兜底） |
| Maven 依赖 | google()/mavenCentral()/gradlePluginPortal() | `maven.aliyun.com/repository/{google,central,gradle-plugin}`：通过 `gradle-home/init.d/letoy-mirrors.init.gradle.kts` 在 `beforeSettings` 里插到 pluginManagement 和 dependencyResolutionManagement 的仓库列表最前面。不改仓库代码，兼容 `FAIL_ON_PROJECT_REPOS` |
| aapt2 | letoy 自己的 Release（§6） | 跟 runtime 包共用一套镜像设施 |

**校验原则**：sha256 一律以 App 自带的清单 `toolchain.json` 为准，镜像只负责传大文件，被篡改也会被拦下。
如果仓库要求的版本清单里没有（比如 master 升了 compileSdk），JDK/Gradle 直接报「清单过旧，请更新 App」；SDK 组件允许改走 Google 主源，用 Google `repository2-3.xml` 里的 sha1 校验，日志里标出「未钉死」。

本地预热：`tools/selfhost-seed.sh` 可把开发机的 `~/.gradle/caches/modules-2` 打包，用 adb 推到 `files/selfhost/gradle-home/`（debug 包用 run-as）。仅用于个人开发机预热，不随发布物分发。

### 2.6 runtime bundle 要补的小件（这次唯一要动 bundle 的地方）

ubuntu-base 里**没有 git、unzip、ca-certificates**。这三样体积小、通用（agent 本来也需要 git），放进 bundle：
`make-runtime-bundle.sh` 第 4 步的闭包改成 `openssh-server adb git unzip ca-certificates xz-utils`，预计 +40MB。
老 runtime 上没有 git 时，安装器给出结构化错误 `need_runtime_update`，App 引导用户去做运行时 OTA。
顺带：装上 ca-certificates 以后，codex 那边 `ensureCaBundle` 物化证书的绕路做法可以保留成兜底，但不再是必需。

## 3. 源码获取

回退链按 `letoy selfhost src sync` 的尝试顺序：

1. **已有检出**：`/root/projects/letoy` 存在且是 git 仓库，就 `git fetch` 已配置的 remote。
2. **私有 Git 远端（可选）**：`ssh://<hub>/work/letoy.git`，地址写在 `files/selfhost/hub.conf`；私钥放 `/root/.ssh/letoy-hub`（roothome，OTA 不丢；可通过 inbox 或 adb 导入一次）。
3. **GitHub 公开仓库（开源后）**：https 匿名 clone；国内可选 ghproxy 类代理或 gitee 镜像。
4. **种子快照（离线兜底，推荐做）**：App 构建时由 gradle 任务 `selfhostSource` 把 `git archive HEAD` 打成 `assets/selfhost/letoy-src.tar.gz`，附 `SOURCE_COMMIT`（含 dirty 标记）。实测整树 tar.gz 约 0.8MB，进 APK 几乎不占地方。解出来后 `git init`，提交一次 `seed: <commit>`，有网以后再 `git fetch` 对齐。
   好处有三：没网也能自举；保证「正在跑的这个 App」的源码一定能拿到；开源后同时是 GPL 意义上的源码随附。
   **不在 toolchain 包里放源码**：工具链升级慢、源码天天变，两者绑一起没意义。

分支纪律：App 内 agent 的提交都落在 `self/<主题>` 分支，push 也只推这类分支（hub 上有权限时）。**永远不碰 master**，避免直接改写主分支。
提交身份建议定为 `letoy-self <self@letoy.local>`。

## 4. 构建编排

### 4.1 分层：脚本做事，workerd 管作业

```
agent（聊天 Bash 工具）/ 终端用户 / App 设置页按钮
        │ letoy build start|wait|attach|cancel        （workerd/cli/letoy.cjs 新子命令）
        ▼
workerd /selfhost/*  作业管理（selfhost.cjs）：同时只跑一个作业，日志落盘，解析 ::step 标记，/events 广播
        │ spawn sh /workerd/selfhost/<script>.sh     （进程组，取消时整组 kill + gradle --stop）
        ▼
脚本：tc.cjs（装工具链）· build.sh · verify-apk.sh · selfupdate.sh（runner 由它推上去）· doctor.sh
```

- **为什么必须有作业 API**：claude 的 Bash 工具默认超时 2 分钟、上限 10 分钟；codex 对工具静默最多容忍 15 分钟。冷构建会超过这些上限。
  所以 agent 用 `letoy build start` 拿到 jobId 后立即返回，再反复调 `letoy build wait <id> --max 540`：每次最多阻塞 9 分钟，流式打印步骤和日志尾，作业结束时退出码等于结果。
  作业挂在 workerd 下，聊天这一轮被中断、App 退到后台都不影响它继续跑。
- 脚本可以脱离 workerd 单独跑（终端里 `sh /workerd/selfhost/build.sh`）。作业 API 调用同一份脚本。
- 脚本放在 `workerd/selfhost/`，跟着 workerd assets 走（syncWorkerd 会把 tests 和 README 以外的文件都打进去），**升级脚本不需要 runtime OTA**。按硬规矩 1，改这里要 bump VERSION。
  assets 释放出来会丢可执行位，所以一律用 `sh <file>` 或 `node <file>` 调用。

### 4.2 环境变量统一

安装器生成 `tc/current/env.sh`，同时生成内容相同的 `env.json`：

```sh
export LETOY_SELFHOST=/opt/letoy-selfhost
export JAVA_HOME=$LETOY_SELFHOST/tc/current/jdk
export ANDROID_HOME=$LETOY_SELFHOST/tc/current/sdk ANDROID_SDK_ROOT=$ANDROID_HOME
export GRADLE_USER_HOME=$LETOY_SELFHOST/gradle-home
export ANDROID_USER_HOME=$LETOY_SELFHOST/android-home
export PATH=$JAVA_HOME/bin:$LETOY_SELFHOST/tc/current/gradle/bin:$LETOY_SELFHOST/tc/current/aapt2:$PATH
# 不把 build-tools 放进 PATH（里面是 x86_64 二进制）；不设 ANDROID_SERIAL（§1）
```

三个注入口：
1. 终端和 ssh：`WorkerdDeploy` 新写 `/etc/profile.d/letoy-selfhost.sh`（`[ -f …/env.sh ] && . …/env.sh`），写法照 letoy-adb.sh，每次部署都刷一遍，幂等。
2. agent（workerd spawn 的 claude/codex）和 PTY：`selfhost.cjs` 导出 `toolchainEnv()`，每次 spawn 时读 env.json 合并进去。**装好工具链不用重启 workerd 就能生效**；WorkerDaemon 那边 `env -i` 不需要改。
3. 脚本自己再 `. env.sh` 一遍。不依赖调用方，任何入口跑都对。

adb 相关（`ADB_SERVER_SOCKET`、`ADB_LIBUSB`）沿用本机 ADB 的访问控制：agent 那一侧只有「本机 ADB + agent 可用」两个开关都开时才有。安装和自动更新依赖本机 ADB，开关未开启时 install 作业直接报 `adb_disabled`。

`gradle-home/gradle.properties`（安装器写，与开发机构建口径一致）：

```properties
org.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -XX:+UseSerialGC -Dfile.encoding=UTF-8
org.gradle.workers.max=2
org.gradle.parallel=false
org.gradle.caching=true
org.gradle.daemon.idletimeout=600000
kotlin.compiler.execution.strategy=in-process
android.aapt2FromMavenOverride=/opt/letoy-selfhost/tc/current/aapt2/aapt2
```

### 4.3 构建脚本步骤与日志

`build.sh [--variant debug] [--src /root/projects/letoy] [--version-code N] [--name-suffix S]` 每一步打一行机器可读的标记，其余输出原样打印：

```
::step {"id":"preflight","status":"running","title":"环境自检"}
::step {"id":"preflight","status":"ok","title":"环境自检：JDK 21 / SDK 37.2 / 空闲 5.1GB / 可用内存 3.4GB"}
```

步骤依次是：`preflight`（doctor：环境变量、`tc verify`、磁盘 ≥ 1.5GB、MemAvailable ≥ 2.5GB、git 树状态）→ `src`（记录 commit 和 dirty 标记）→
`gradle`（`gradle --console=plain -PletoyVersionCode=… -PletoyVersionNameSuffix=… :app:assembleDebug`，把 `> Task` 行的个数当进度）→
`verify`（§5.3）→ `archive`（复制到 `apks/<buildId>/`，写 meta.json：commit、versionCode/Name、证书 sha256、耗时、workerd VERSION）。

workerd 把 `::step` 解析成作业的步骤列表，对外广播 `selfhost.job` 事件（形状照 `letoy/step`：id/status/title/detail，见 proto12 §1.1）。App 和 TUI 都能显示。
聊天里 agent 看到的过程就是 `letoy build wait` 的输出，会自然地变成那次 Bash 工具调用的 step detail。**不把构建作业硬塞进某一轮 turn**，因为作业的生命周期比 turn 长。

### 4.4 内存与共存

- 预算：gradle daemon 1.5G 堆 + 0.5G 元空间，Kotlin 编译在进程内跑，峰值 RSS 约 2–2.5GB；workerd 加一个 claude CLI 大约 0.4GB；App 本身约 0.2GB。
- `preflight` 读 `/proc/meminfo` 的 MemAvailable，低于 2.5GB 时拒绝构建，返回结构化错误 `low_memory`，附建议（关掉其他 App，或者 `letoy build doctor --stop-daemons`）。
- 构建期间 RuntimeService 的常驻通知改成「构建中 · 第 n 步」，App 进程一直保持前台服务优先级。即便这样，被 LMK 杀掉的风险仍然存在，要需在真机实测对照（§8 探针 4）。
- daemon 空闲 10 分钟退出（与常规开发机保持一致）。`letoy build cancel` 或者作业失败时执行 `gradle --stop`，保证不留常驻 JVM。

### 4.5 终端里的自救

`letoy build attach <id>`（tail 日志，Ctrl+C 只断开、不杀作业）、`letoy build doctor`（逐项体检 + 修复建议）、
`doctor --stop-daemons`（`gradle --stop` + 杀残留的 `GradleDaemon`/`KotlinCompileDaemon`）、`doctor --unlock`（删除 `gradle-home/caches` 下 7 天以上没动过的 `*.lock`）、
`build.sh --offline` / `--refresh-dependencies` 原样透传。gradle 卡在下载时，日志里会出现 `Download …` 行，doctor 会提示切换镜像。

## 5. 自更新闭环

### 5.1 签名

- `adb install -r` 要求签名一致。若设备上已安装本地开发机用 `~/.android/debug.keystore` 签的包；rootfs 里第一次构建会自动生成一把新的 debug key，**签名对不上，安装必失败**。
- **自替换模式做法**：用 `tools/selfhost-seed.sh` 或 inbox，把本地开发机的 debug.keystore 导入到 `files/selfhost/android-home/debug.keystore`，一次就行。之后开发机与 App 内构建的包即可互相覆盖安装。
  release keystore **永远不进设备**，仍然只放在 CI secrets 或本地安全环境中。
- **开源用户**：手机上装的是官方签名的包，没有私钥，没法原地覆盖。两种做法：
  - **双身模式（推荐给开源用户，也适合测试自动更新）**：构建时加 `-PletoySelfhostSuffix=.dev`，`applicationIdSuffix` 变成 `com.letoy.agent.android.dev`，桌面名「letoy dev」，跟稳定版并存。
    稳定版负责构建，dev 版是被迭代的对象。dev 版崩了不影响稳定版，所以回滚不是问题。代价是 dev 版要单独下载一次 runtime，数据也互相隔离。
  - 卸载官方版，改装自签版：会丢掉全部数据（rootfs 和会话），只在设置页写一段说明，不提供一键操作。
- 装之前先比对签名：`verify-apk.sh` 用 apksigner jar 算新包证书的 sha256，跟 App 写在 `/state/app-info.json` 里的当前签名比；不一致就拒装（`signature_mismatch`），并给出上面两条出路。

### 5.2 版本号防降级

- `adb install -r` 允许**同 versionCode**覆盖，比当前低就拒绝。本地调试包可能高于远端源码版本（比如 0.36.87），这时 hub 上的源码版本反而更低。
- 做法：App 启动时往 `/state/app-info.json` 写 `{versionCode, versionName, certSha256, sourceCommit}`。
  试装构建：`build.sh` 默认传 `-PletoyVersionCode=max(仓库值, 已装值)`，versionName 保留仓库中的值。**试装不改仓库里的版本号**，避免与主线版本号冲突。
- 正式提交时才按版本规则递增版本号：`letoy selfhost bump --feature|--fix`，算出 `versionCode = max(已装值, 所有 refs 里的 versionCode) + 1`（扫 `git for-each-ref` 下各分支的 build.gradle.kts），
  新功能才加小版本号，并在注释里追加一行说明。合并主线时统一重编号。
- App 侧改动：`build.gradle.kts` 让 versionCode、applicationIdSuffix 都可以用 `-P` 覆盖。不传时行为跟现在完全一样。

### 5.3 产物自校验（verify-apk.sh，build 的最后一步，install 之前再跑一次）

用 aapt2 arm64 的 `dump badging` 核对包名和 versionCode；`unzip -l` 确认 `AndroidManifest.xml`、`classes*.dex`、`assets/workerd/VERSION`、`lib/arm64-v8a/libproot.so` 都在。
**这一条正好拦得住已知怪病「release 产物缺 AndroidManifest.xml」**。另外：workerd VERSION 要跟源码一致，证书要跟当前一致，APK 大小要在上一版 ±30% 之内（超出只警告，不拦）。

### 5.4 安装：shell 侧 runner（核心机关）

问题在于，用 `adb install` 覆盖安装正在运行的自己时，系统会杀掉 App 进程，连带 proot、adb server、adb client 和 agent 一起死。
所以安装和后续动作必须交给**不属于 App 进程树的执行者**。adbd 下的 shell uid 正好满足：

```
install 作业（workerd，App 进程树内）
 1. verify-apk；写 /state/selfupdate.json = {id, apk, from:{vc,name}, to:{vc,name,commit}, sessionId, continue, phase:"handoff"}
 2. adb push app.apk  → /data/local/tmp/letoy/next.apk
    adb push selfupdate-runner.sh → /data/local/tmp/letoy/runner.sh
 3. adb shell 'setsid sh /data/local/tmp/letoy/runner.sh <id> <expectVc> <sessionId> >/data/local/tmp/letoy/runner.log 2>&1 < /dev/null &'
 4. 立即返回「已交给系统安装，App 即将重启」（聊天里能看到这一句；这一轮随后会被杀，属于预期）
runner（shell uid，toybox sh，不依赖 App 存活）
 a. cp "$(pm path com.letoy.agent.android | sed 's/package://')" prev.apk      ← 回滚源 = 当前装着的 APK
 b. sleep 2; pm install -r -t --user 0 next.apk  → 失败：am start 拉回 App，report fail，结束
 c. am start -n com.letoy.agent.android/.MainActivity --es letoy.session <sessionId> --ez letoy.selfupdate true
 d. 最多 180s 轮询 content call --uri content://<authority> --method status，直到 workerd=ok 且版本号 == expectVc
 e. 不健康（超时或连续拿不到进程）→ pm install -r -d -t --user 0 prev.apk → am start → report rolled_back
 f. content call --method selfupdate-report --arg '<json>'   （成功、失败、回滚都会回报；App 写入 /state/selfupdate.json）
```

- 回滚靠 `pm install -d` 降级，这个只对 debuggable 包有效，所以 **自更新固定用 debug 变体**。release 自更新不提供回滚，只能往前修。
- 不走 adb 的回退路径（未开启无线调试时）：App 用 `PackageInstaller` 会话安装，每次弹系统确认框，需要 `REQUEST_INSTALL_PACKAGES` 权限；**没有自动回滚**，装完靠 `MY_PACKAGE_REPLACED` 发一条通知，用户点通知回到 App。

### 5.5 恢复与续聊

- **App 拉起**：runner 第 c 步用 `am start` 直接打开 App（shell 身份不受后台启动限制）。兜底：`BootReceiver` 收到 `MY_PACKAGE_REPLACED` 后，**只要 `/state/selfupdate.json` 处在 handoff 阶段，就不看「开机自启」开关**，直接 `RuntimeService.start`，再发一条通知「已更新到 x.y.z，点按回到会话」，PendingIntent 带上 sessionId。
- **会话衔接**：会话存在 workerd 的 SQLite（`/state`），CLI 的续聊句柄在 `/root`，升级都不会动。被杀的那一轮由协议 12 的 `reconcileInflight` 标成 interrupted。
  workerd 启动后发现 selfupdate.json 已经到终态，就往该会话插一条系统消息（`kind:"selfupdate"`：版本 from→to、commit、结果、runner 日志尾），App 渲染成卡片。
- **续聊**：默认由用户点卡片上的「继续」，发出预设消息「自更新已完成（结果…），请继续验收」。打开 `continue:true` 时由 workerd **自动**发这条消息，每次更新最多自动续一次。
  续聊走现有的 resume 句柄，上下文保留（已保证瞬时错误不会丢上下文）。

## 6. 安全、防呆与开源合规

### 6.1 改坏了起不来

| 场景 | 兜底 |
|---|---|
| 新 APK 一启动就崩、workerd 不起、版本不对 | runner 第 d/e 步：180s 内不健康就自动装回 prev.apk。这是**设备上唯一的自救通道**：App 一死 rootfs 也跟着死，rootfs 里的 adb 救不了 |
| 能启动但功能坏了（聊天发不出去等） | 冒烟不过 → `letoy selfhost rollback`：用 `apks/` 里最近一次标记为 good 的 APK，或 runner 留下的 prev.apk，再走一遍 runner 安装 |
| 回滚也失败 | runner.log 留在 `/data/local/tmp/letoy/`；电脑上 `adb install -r -d` 手动装回；设置页「诊断信息」附带最近一次自更新记录 |
| 自动更新循环 | 熔断：1 小时内最多自安装 3 次；连续 2 次回滚就停用自动续聊并发通知；每次更新最多自动续聊 1 次 |

`adb tcpip 5555` 常开（本机 ADB 选项）是 runner 能工作的前提，安全边界遵循本机 ADB 默认口径。

### 6.2 full 权限下误伤工具链

proot 没有只读 bind，`-0` 伪 root 也绕得过文件权限，**硬隔离做不到**。采用「检测 + 修复」：
- `tc/<ver>/MANIFEST.sha256` 记录全部文件的 sha256。`tc verify` 用 mtime/size 快检（每次构建都跑），`--deep` 做全量哈希（安装后、修复时跑）。不通过就报 `toolchain_corrupt`，`tc repair` 只重新拉坏掉的组件。
- 工具链放在 `/opt/letoy-selfhost`，不在 `/root` 下，躲开 agent 最常见的 `rm -rf ~/…` 类操作。`tc/current` 坏了可以切回保留的上一版。
- keystore 单独放在 `android-home/`，安装后在 `/state/app-info.json` 记录它的 sha256，丢了或换了会提示「签名将不一致」。
- skill 文本（§7）明确告诉 agent 不能删 `/opt/letoy-selfhost`、不能改 `gradle-home/gradle.properties`。这只是引导，不是硬边界。

### 6.3 工具链下载与分发范围

| 组件 | 许可 | letoy 分发吗 | 做法 |
|---|---|---|---|
| JDK（Temurin） | GPLv2 + Classpath Exception | 否 | 设备从 Adoptium 或镜像直取。真要分发也行，但得承担源码提供义务，没必要 |
| Gradle | Apache-2.0 | 否 | 直取 |
| Android SDK 组件 | Android SDK License Agreement，**不允许再分发** | **否** | App 在安装前完整展示许可文本，用户点「同意」后才写 `sdk/licenses/android-sdk-license`。由用户的设备自己从 Google 下载。镜像是第三方行为，界面上要注明 |
| Maven 依赖（AGP、androidx、Kotlin） | 以 Apache-2.0 为主 | 否 | Gradle 运行时按需解析；预热缓存仅限本地自用 |
| **aapt2 arm64** | AOSP Apache-2.0 | **是（我们自己编的）** | 见下 |
| 脚本、清单、种子源码 | letoy 协议 | 是 | 跟着 App 和 workerd 走 |

aapt2 的来源要换掉。社区预编译二进制**出处不明，不得进入任何分发物**（不得随公开产物分发）。正式路线（探针 3 已否决 noble deb 路线，见 §8）：
**自建 `letoy-aapt2` 仓库**：从 AOSP build-tools 37.x 源（aapt2 2.19）交叉编译静态 aarch64 aapt2，在 CI 上可复现构建，Release 附源码 tag、构建脚本、LICENSE 和 NOTICE，sha256 写进 `toolchain.json`。aarch64 上从 AOSP 源编 aapt2 的可行性已被 Termux 社区实践证明。
无论哪个阶段，都要往 `docs/licenses/THIRD-PARTY-NOTICES.md` 加一节 aapt2，并明确「toolchain 不随 letoy 分发」。

## 7. 验证场景

### 本地构建（脚本级，手动触发）

做：§2.6 bundle 补件；`guestBinds` 加 selfhost bind + profile.d；`workerd/selfhost/{toolchain.json, tc.cjs, build.sh, verify-apk.sh, doctor.sh, gradle.properties, letoy-mirrors.init.gradle.kts}`；`selfhost.cjs` 的 `toolchainEnv()` 接进 spawn 和 PTY 环境；种子源码 assets；`tools/selfhost-seed.sh`。
验收（真机，全部在 letoy 自己的内嵌终端里做）：
1. 新开一份 selfhost 目录：`node /workerd/selfhost/tc.cjs install --mirror cn` 成功；`tc verify --deep` 通过；`du -sh /opt/letoy-selfhost` 记进 §2.4。
2. 种子快照解出来，或 hub clone 出来，`sh /workerd/selfhost/build.sh` 产出 APK，verify 全绿。冷构建、改一行后的增量构建、no-op 构建三个耗时填进 §2.4 表下。
3. 做一次 runtime OTA，再构建一次：工具链和缓存都不用重新下（证明持久化成立）。
4. 在聊天里让 agent「构建 letoy」：它能用 `nohup … &` 加轮询日志的方式自己跑完。

### 安装后继续会话

做：workerd 作业 API（`/selfhost/toolchain|build|install|jobs/<id>`）+ `letoy build/selfhost` CLI；runner；`RemoteProvider` 新增 `selfupdate-report`；`app-info.json`；`BootReceiver` 的标记逻辑；`SelfUpdate.kt`（通知 + 深链）；会话里的自更新卡片 + 「继续」；`-P` 版本覆盖；keystore 导入；设置页「自举」（工具链状态、安装/修复/清理、SDK 许可确认、最近构建列表、安装按钮）。
验收：
1. 聊天里一句「构建并装到本机」：作业跑完 → App 自动关掉又自己打开（不碰手机）→ 60s 内回到原会话，看到更新卡片（版本 from→to、commit）→ 点「继续」以后 agent 记得之前在做什么。
2. 拿一个故意在 `Application.onCreate` 里抛异常的包（测试用 `-PletoySelfhostCrashTest`）装：180s 内自动回滚到原版本，App 能打开，卡片显示 `rolled_back` 和 runner 日志尾。
3. 换一把 keystore 构建：装之前就被 `signature_mismatch` 拦下，App 不受影响。
4. 已装 0.36.87、源码是 0.35.86 时，试装照样成功（versionCode 被抬到 87），仓库里的版本号没变。

### 自动构建、安装与验证

做：skill（`workerd/selfhost/skill/SKILL.md`，workerd 启动时部署到 `/root/.claude/skills/letoy-selfhost/`；codex 侧写进 `AGENTS.md` 片段），把流程写死：读仓库 `CONTRIBUTING.md` → 开 `self/<主题>` 分支 → 改代码 →
`letoy selfhost check`（自动检查：改了 workerd/ 就必须 bump VERSION、版本号规则、提交主题是中文一句话）→ `bump` → 提交 → `build` → `install --continue` → 自动续聊 → `letoy selfhost smoke` → 报告。
smoke 检查：`/hello` 版本、`/workers`、PTY 能 echo、`adb shell id`、`dumpsys package` 的 versionCode、`logcat -b crash -d` 里没有本包的记录、`screencap` 截一张图存进 media 附在报告里。
另外：熔断（§6.1）、`rollback` 命令、`PackageInstaller` 回退路径、双身模式、`letoy-aapt2` 可复现构建上线。
验收：
1. 用户在聊天里发出指令「把设置页『关于』里的 X 改成 Y，按版本规则自更新」，之后不再介入：分支上出现符合版本规则的提交（`check` 通过）→ 构建 → 装机 → 自动续聊 → 冒烟（截图里能看到 Y）→ 报告里有 commit、版本 from→to、冒烟结果。master 没被动过。
2. 故意改坏（比如 workerd 起不来）：runner 回滚，agent 收到 `rolled_back` 后在报告里如实写失败原因，提交留在分支上并标注失败，不会无限重试（熔断生效）。

## 8. 探针结果（2026-11-21 真机实测）

1. **✅ 通过（§5.4 根基成立）**。测试时通过 `adb shell setsid sh probe.sh &` 启动 runner，在 runner 内完成：`cp` 备份当前 APK → `pm install -r -t` 重装同版本（App 进程树被杀，Success，rc=0）→ `am start` 拉回（rc=0）→ `content call --method status` 立即返回 `rootfs=ok workerd=down ssh=starting … adb=idle`。注意：App 刚拉回时 workerd 尚未就绪，**runner 健康判定必须匹配 `workerd=ok`**（本稿 §5.4 写法正确），全链耗时约 5 秒。
2. **✅ 通过**。`SDK_TEST_BASE_URL` 生效；腾讯镜像布局是**根目录直挂** `https://mirrors.cloud.tencent.com/AndroidSDK/repository2-3.xml`（不是 `/repository/` 子路径，§2.5 已修正）。镜像部分文件缺失（sdkmanager 报 4 次 IO warning 但清单可用）——**直连 Google 兜底必须保留**。另：JVM 类工具对残缺代理环境变量敏感（HTTP_PROXY 无协议头会 MalformedURLException），tc.cjs 起子进程前要清代理变量。
3. **❌ noble aapt 出局，aapt2 走自建**。noble `aapt`/`libaapt` 是 14~beta1（aapt2 2.19-debian），动态链接、依赖闭包 8 个 deb（libaapt/libandroidfw/libbase/libutils/libcutils/libbacktrace/liblog/7zip 的 7z.so）。能 `dump badging` 37.2 的成品包，但 `aapt2 link -I platforms/android-37.2/android.jar` 直接失败：`RES_TABLE_TYPE_TYPE entry offsets overlap actual entry data`——旧版读不了 Android 15+ 的新 arsc 格式。**社区实测版为 `2.19-S9480ZCU5AZJ2`（Termux 社区在设备上从 AOSP 源码编译，strings 露出 `com.termux/…/android-sdk-tools/…/Link.cpp`），证明 aarch64 自编 aapt2 可行**；`letoy-aapt2` 对齐 AOSP build-tools 37.x 源（aapt2 2.19）交叉编译静态 aarch64 版。过渡期仅限本地自行导入（不入分发物）。
4. 待验证：App 前台服务状态下 gradle 峰值 RSS、MemAvailable 的 LMK 阈值，校准 §4.4。
5. 待验证：Gradle 缓存文件锁与硬链接在 letoy proot（`--link2symlink`）下的行为。
