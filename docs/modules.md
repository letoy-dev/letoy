# 模块（Modules）

用户视角的「一句话能干什么」。模块只是**文本配方**，不含工具二进制；工具是**材料**，
全局共享、按引用计数。主要规则如下。

1. 模块只声明 `requires`（材料 id），安装时解析，已有的跳过；
2. 材料（apt / tarball / SDK / npm）全局一份，不随模块复制；
3. 环境在**会话级**注入（`JAVA_HOME` / `ANDROID_HOME` / `PATH`），不写 `/etc/profile`，
   不做 per-module rootfs。

## 存储

```
<stateDir>/modules/<id>/module.json   用户自建模块（内置模块写死在 workerd 代码里）
<stateDir>/modules-state.json         启用状态 { enabled: { id: bool } }
```

App 侧 `stateDir` 是 `files/state`（bind mount 成 `/state`），和 workerd.db、caps 同层；
它不是 rootfs，runtime OTA 不会清掉。

材料目录：`~/.local/share/letoy/materials/<id>/<version>/`，索引
`materials/index.json`（含引用计数）。

## API（workerd，UDS）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/modules` | `{ modules, materials }`；materials 带 `ok`（check 命令现查，缓存 30s） |
| POST | `/modules` | 新建自定义模块 |
| PATCH | `/modules/<id>` | 改自定义模块（内置 → 400 `builtin_readonly`） |
| DELETE | `/modules/<id>` | 删自定义模块 |
| POST | `/modules/<id>/enable` | `{ enabled: bool }` 默认启用开关 |

模块字段：`id/name/tagline/icon/source/editable/enabled/requires/permissions/safety/prompt/estMinutes`。

校验：名称 ≤32、一句话 ≤60、提示词 ≤4000；`requires` 必须是已知材料 id；
权限取 `screen.read / input.tap / network / files.read / files.write / shell`。

## 内置模块与材料

- 模块：手机控制、服务器代管、仓库修 bug、文件整理
- 材料：adb、ssh、git、node、python3、ffmpeg、jdk17、android-sdk

## 模块管理

- 在设置中创建、编辑、启用或删除模块，查看依赖是否就绪。安装依赖时可轮询进度，`usedBy` 记录引用关系。
- 每轮会话在用户消息末尾的 `system-reminder` 中附加已启用模块的提示词。
- 通过 `GET /modules?session=<id>` 查询会话配置。向 `POST /modules/<id>/enable` 传入 `session`，即可覆盖全局默认值。会话配置保存在 `<stateDir>/session-modules.json`。
- `POST /modules/<id>/verify` 运行模块声明的自检命令，返回执行结果和输出尾部。

## 权限如何生效

- 本会话启用模块的 `permissions` 取并集；没有任何模块时不限制。
- `input.tap`：缺失时不挂手机控制 MCP，并在提示词里说明。
- `shell` / `files.write`：两者都没有时，CLI 以 `readonly` 模式运行（写操作会被拦；
  proot 里 dsh 的沙箱后端不可用，命令会直接失败，这是 fail-closed 的代价）。
- `files.read` / `network`：目前仍是**声明式**，proot 内没有可执行的沙箱，不能当作真实限制。

## 启用闸门

`POST /modules/<id>/enable` 在 `enabled=true` 时先过两道闸，不通过就不落启用状态：

1. `requires` 里的材料必须全部就绪，否则返回
   `{ok:false, gate:"missing_materials", materials:[{id,name,sizeMb,installable}]}`
2. 模块声明了 `verify` 时自动跑一次，失败返回 `{ok:false, gate:"verify_failed", output}`

App 收到 `missing_materials` 会弹「需要先准备材料」，列出缺失项和体积；
「安装并启用」逐个安装材料，全部就绪后自动重试启用。

## 材料环境变量（0.40.0 起）

- 自定义材料的 `env` 可设置 `JAVA_HOME`、`ANDROID_HOME`、`GRADLE_USER_HOME` 等普通变量；
  `PATH` 特殊处理：只作为**前缀**拼到 Worker 的 PATH 前面，不会整体覆盖工具链/系统 PATH。
- 拒绝凭据、代理和动态加载器相关变量，避免材料把 OAuth token 发到别的地址或注入 shell：
  `CLAUDE_*` / `ANTHROPIC_*` / `OPENAI_*` / `DEEPSEEK_*` / `CODEX_*` / `DSH_*` / `LETOY_*`、
  `LD_*` / `DYLD_*` / `BASH_*` / `NODE_*`、`SSH_*` / `GIT_*`、`HTTPS_PROXY` 等。
  创建/修改材料时直接返回 `bad_material_env`，不会静默忽略。
- 模块 env 在 OAuth token 和自举工具链 env **之前**合并，后两者优先；AI 生成的材料只返回
  draft，由用户在表单里确认后再创建（安装脚本等于 root shell）。

## 权限边界（别当成安全沙箱）

- `files.write` 不给 `shell` 时仍是 full 模式：能写文件基本等于能执行命令，不要把它当只读。
- `network` / `files.read` / `screen.read` 目前只是**声明**，proot 里没有可执行的沙箱，不能当作
  真实限制；只有 `input.tap` 和 `shell`/`files.write` 会实际影响手机工具与 CLI 权限模式。
- `readonly` 只限制 CLI 的写操作；用户自己配置的 MCP 服务器仍会启动。开源分发时不要把模块权限
  描述成强隔离。
