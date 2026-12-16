# 能力管理（MCP / Skills）与共享记忆 · 设计稿

> 落地版本：App 0.42.106 / workerd 0.27.0-caps / 协议 13

## 0. 要解决的问题

1. letoy 里能不能用 MCP、Skills 全看各家 CLI 自己的配置文件（`~/.claude.json`、
   `~/.codex/config.toml`、dsh 的 cordis profile），用户没有统一入口，换个 Worker
   就得重配一遍，App 里也看不到、关不掉。
2. letoy 只是一层 harness：每个 Worker、每个会话都从零开始，用户说过的偏好、
   约定换个会话/换个 Worker 就忘了，不像「个人助手」。

## 1. 结论：放在 Worker 之上，由 workerd 统一管理

**MCP、Skills、记忆三样都是 letoy 级（Worker 之上）的资产，workerd 是唯一事实源；
每个 Worker 的 adapter 负责把它翻译成本家 CLI 认的形式。** 不让各 Worker 各管各的。

判断依据是「能不能通用」——逐家查实了接入口：

| 能力 | Claude Code | Codex | DeepSeek dsh | 通用性 |
|---|---|---|---|---|
| MCP（stdio / HTTP） | `--mcp-config <json>`（按轮临时文件，不动 `~/.claude.json`） | `-c mcp_servers.<名>.*` 覆盖（不动 `config.toml`） | 本轮 patch 插入 `@deepseek-ai/dsh-mcp-client` 行（headless 默认不挂，装包时保留该插件） | 三家都说 MCP 标准协议，工具名统一 `mcp__<服务器>__<工具>` |
| Skills（`SKILL.md`） | 原生读 `~/.claude/skills` | 原生读 skills 目录（随版本在 `~/.codex/skills`、`~/.agents/skills` 间变过） | 原生读 `~/.dsh/skills`、`~/.agents/skills` | 格式是同一个开放标准，但**各家目录/版本不一** |
| 记忆 | `CLAUDE.md` | `AGENTS.md` | `AGENTS.md` | 各家文件名、加载时机不同，且都是「项目/用户指令」而非可增删的条目 |

所以：

- **MCP 需要 CLI 真正起进程、挂工具**，只能走各家原生配置——由 adapter 按轮注入
  （per-turn），不写用户自己的 CLI 配置文件，删掉/关掉立刻生效，也不会和用户手配的打架。
- **Skills 和记忆本质是「给模型的上下文」**，走 letoy 已有的统一通道：和运行时身份块
  一样骑在用户消息上（`<system-reminder>`，见 `identity.cjs` 顶注）。Skills 只注入
  「名字 + 一句描述 + SKILL.md 路径」索引，模型用到时自己读全文——这正是 Agent
  Skills 的渐进加载做法，三家都有读文件工具，因此**不依赖 CLI 版本**，一个机制管三家。
  不往 `~/.claude/skills` 之类目录写软链：那样每家目录不同、版本会变（codex 就变过），
  还会和原生 Skills 重复列出。
- 每个 MCP 服务器 / Skill 都有「适用 Worker」：默认全部，个别 Worker 不兼容时可只给
  某几个（例如某 MCP 只在 Claude 上测过）。这是统一管理下的例外开关，而不是各管各的。

```
            App「设置 → 能力」  ·  letoy CLI（mcp / skills / memory）  ·  agent 自己
                                   │  HTTP over UDS（协议 13）
                         ┌─────────▼──────────┐
                         │ workerd  lib/caps.cjs│  事实源：state/caps.json、state/memory.json、
                         │  MCP 表 · Skill 开关 │          /root/.letoy/skills/<名>/SKILL.md
                         │  记忆条目 · 版本号   │
                         └──┬─────────┬───────┘
          forTurn(worker) ──┤         ├── capsNote：记忆 + Skills 索引（新会话 / 变更后的下一轮）
             mcp[] 给 adapter│         │      骑在用户消息尾（和身份块同一通道）
       ┌──────────┬─────────┴──┐      │
  claude.cjs   codex.cjs    dsh.cjs   │
  --mcp-config  -c mcp_servers  patch 插 dsh-mcp-client
```

## 2. MCP

### 2.1 数据

`state/caps.json` 的 `mcp` 段，键是服务器名（`[A-Za-z0-9_-]{1,32}`，三家共同的安全子集）：

```json
{ "transport": "stdio", "command": "npx", "args": ["-y", "@modelcontextprotocol/server-github"],
  "env": { "GITHUB_TOKEN": "…" }, "enabled": true, "workers": [] }
{ "transport": "http", "url": "https://mcp.example.com/mcp", "headers": { "Authorization": "Bearer …" },
  "enabled": true, "workers": ["claude"] }
```

- `workers` 空 = 所有 Worker。
- 读接口对名字像密钥的 env/header（key/token/secret/pass/auth/cookie）只回 `••••` + 末 4 位；
  编辑时原样回传掩码值 = 保留旧值（同 Provider 的 key 口径）。

### 2.2 各家翻译（adapter 的 `mcp` 入参）

- **claude**：写临时 `{"mcpServers":{…}}`（0600）→ `--mcp-config <文件>`，轮末删。
  HTTP 服务器 `type: "http"`。不加 `--strict-mcp-config`：用户自己在 CLI 里配的照常可用。
- **codex**：每台服务器一串 `-c mcp_servers.<名>.command=… / args=[…] / env={…}` 或
  `url=… / http_headers={…}`，值一律 TOML 字面量（`tomlStr`）。
- **dsh**：本轮 patch 末尾追加
  `- insert: [{id: letoy-mcp-<名>, name: '@deepseek-ai/dsh-mcp-client', config: {…}}]`。
  dsh 安装瘦身原先会把 `dsh-mcp-client` 当 headless 用不到的包挪走，现在 `prune.cjs` 保留它，
  安装戳记加 `· mcp`，老安装再点一次「安装」即补齐；adapter 发现包不在就跳过并在能力页提示。

## 3. Skills

- 统一库：`/root/.letoy/skills/<名>/SKILL.md`（`LETOY_SKILLS_DIR` 可改），frontmatter 必有
  `name`、`description`（Agent Skills 开放格式，与 Claude/Codex/dsh 原生格式一致，拷来即用）。
- 来源三条：App 里新建；让 agent 写（能力说明里告诉了它库在哪）；用户自己拷进去（含 git clone）。
- 开关与适用 Worker 存 `caps.json` 的 `skills` 段；库里新出现的 Skill 默认启用、全部 Worker。
- 注入：启用的 Skill 列成索引进能力说明，每条 `- 名：描述（全文 /root/.letoy/skills/名/SKILL.md）`，
  描述截 200 字、最多 40 条。

## 4. 共享记忆

- 事实源 `state/memory.json`：`{nextId, items:[{id, text, source, createdMs, updatedMs}]}`。
  条目一件事一句话（≤1000 字），上限 300 条（满了报 `memory_full`，让 agent/用户先清理）。
  完全相同的内容去重。`source` 记谁写的（App / claude / codex / dsh / cli）。
- **读**：能力说明里带「共享记忆」段，按最近更新排，总长 6000 字以内。
- **写**：
  - agent 通过 `letoy memory add "…"`（rootfs 里已有 `letoy` 命令，走同一 UDS；workerd 起
    Worker 时注入 `LETOY_WORKER`/`LETOY_SESSION`，记下来源）。能力说明里写清楚何时该记
    （长期有用的偏好/事实/约定、用户明确让记），不记什么（密钥、一次性内容），过时了
    `letoy memory rm <id>` / `letoy memory edit <id> "…"`。
  - 用户在 App「设置 → 能力 → 共享记忆」里看、加、改、删，或整体关掉。
- 「越用越聪明」靠的就是这条回路：agent 在任何 Worker 上学到的东西写回同一处，下个会话、
  别的 Worker 开局就带着它。不做「每轮后台再调一次模型自动总结」——多花钱、多耗时，
  且记什么该由在场的 agent 和用户决定。

## 5. 注入时机（省上下文）

能力说明 = 记忆 + Skills 索引 + 维护说明，算出内容哈希 `rev`：

- CLI 层新会话（没有 resume id，含跨后端回落重开）→ 注入；
- 续聊时只有 `rev` 跟这个会话上次成功注入的不同（记忆/Skill 有变化）才再注入一次；
- workerd 重启后内存里的记录清空，每个会话会多注入一次，可接受。
- 记忆关掉且没有启用的 Skill → 不注入。

身份块每轮都带；能力说明不每轮带——它可能有几千字，每轮重复会把长会话的上下文吃掉。
回显到正文里的会被 `stripRuntime` 剥掉（同样以 `<system-reminder>\n[letoy` 开头）。

## 6. 接口（协议 13）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/caps` | `{mcp[], skills[], memory:{enabled,count}, support{worker:{mcp,mcpNote}}, skillsDir}` |
| POST | `/caps/mcp/<名>` | 新建/整条替换 MCP 服务器 |
| PATCH | `/caps/mcp/<名>` | 只改 `enabled` / `workers` |
| DELETE | `/caps/mcp/<名>` | 删除 |
| GET | `/caps/skills/<名>` | 含 SKILL.md 全文 |
| POST | `/caps/skills/<名>` | 新建/覆盖 `{description, body}`（写 SKILL.md） |
| PATCH | `/caps/skills/<名>` | 只改 `enabled` / `workers` |
| DELETE | `/caps/skills/<名>` | 删除该 Skill 目录 |
| GET | `/memory` | `{enabled, items[]}` |
| POST | `/memory` | `{text, source?}` 新增（去重） |
| PATCH | `/memory/<id>` | `{text}` 改 |
| DELETE | `/memory/<id>` | 删 |
| POST | `/memory/settings` | `{enabled}` 总开关 |

变更广播 `/events`：`caps.changed`、`memory.changed`。`/hello.features` 加 `caps`、`memory`。

CLI：`letoy memory [list|add|edit|rm]`、`letoy mcp`、`letoy skills`。

## 7. App

- 设置首页新增「能力」大类（Worker 大类下面）：MCP 服务器 / Skills / 共享记忆三行，
  副标题是启用数 / 条数。
- `CapsActivity`（一个页面三种模式）：
  - MCP：列表（开关 + 摘要）、新建/编辑（名称、stdio/HTTP、命令、参数一行一个、环境变量
    `K=V` 一行一个、URL、请求头 `K: V`、适用 Worker）、删除；顶部按 Worker 提示是否可用
    （dsh 未补装插件时给安装提示）。
  - Skills：列表（开关）、查看全文、新建（名称/描述/正文）、适用 Worker、删除；底部说明库路径。
  - 共享记忆：总开关、条目列表（来源 · 时间）、新增/编辑/删除。

## 8. 连带：设置里的「test-poc」「attach-verify」

这两行不是功能，是早期联调 SSH 接入（`content call --method attach`，label 即注释）时
往 `authorized_keys` 加的两把公钥，挂在「电脑接入（SSH）」开关下面。电脑接入已改成
adb 免痕（两行复制命令），SSH 退为进阶手段，普通用户用不到：

- 设置首页「连接」里去掉 SSH 开关和公钥列表；
- 收进「开发者选项」：在「关于 → App 版本」连点 7 下打开（Android 惯例），开了才在
  「连接」下显示 SSH 开关与公钥列表（可在那里移除这两把旧钥匙、关掉 SSH）；
- 不自动删钥匙、不自动关 SSH：那是用户机器上的数据和正在用的服务，由人决定。

## 9. 不做 / 以后

- 不从 MCP 市场一键安装、不做 OAuth 型 MCP 的登录（需要回调页，后续单列）。
- 不做每轮自动总结记忆；不做向量检索（条目上限 300、注入 6000 字内，够个人助手用）。
- Skills 不做从 URL/zip 安装（让 agent `git clone` 进库即可）。
