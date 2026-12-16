'use strict';
// MCP 服务器 → 各家 CLI 的按轮配置（协议 13，docs/capabilities-memory.md §2.2）。
// 输入是 caps.forTurn(worker).mcp 的规范形状：
//   {name, transport:'stdio', command, args[], env{}, cwd?} | {name, transport:'http', url, headers{}}
// 可选 timeoutSec：单次工具调用的超时（内置手机工具要等用户确认，见 lib/phone.cjs）；
// codex → tool_timeout_sec，dsh → toolCallTimeoutMs，claude 走进程环境 MCP_TOOL_TIMEOUT（见 api.cjs）。
// 三个翻译都不碰用户自己的 CLI 配置文件（~/.claude.json、~/.codex/config.toml、dsh profile），
// 只在本轮命令行/临时文件里生效——关掉或删掉的服务器下一轮就不在了。

/** TOML 基本字符串：JSON 字符串转义（\" \\ \n \uXXXX）正好是 TOML basic string 的子集 */
const tomlStr = (s) => JSON.stringify(String(s));

/** claude：--mcp-config 的 JSON（{"mcpServers":{…}}）。cwd 无对应字段，用 sh -c 包一层 cd。 */
function claudeMcpConfig(servers) {
  const mcpServers = {};
  for (const s of servers || []) {
    if (s.transport === 'http') {
      mcpServers[s.name] = { type: 'http', url: s.url, ...(Object.keys(s.headers || {}).length ? { headers: s.headers } : {}) };
    } else {
      const base = s.cwd
        ? { command: 'sh', args: ['-c', 'cd "$0" && exec "$@"', s.cwd, s.command, ...(s.args || [])] }
        : { command: s.command, args: s.args || [] };
      mcpServers[s.name] = { type: 'stdio', ...base, ...(Object.keys(s.env || {}).length ? { env: s.env } : {}) };
    }
  }
  return { mcpServers };
}

/** codex：一串 `-c mcp_servers.<名>.<字段>=<TOML 值>` 覆盖 */
function codexMcpArgs(servers) {
  const out = [];
  const table = (m) => `{${Object.entries(m).map(([k, v]) => `${tomlStr(k)}=${tomlStr(v)}`).join(',')}}`;
  for (const s of servers || []) {
    const k = `mcp_servers.${s.name}`;
    if (s.transport === 'http') {
      out.push('-c', `${k}.url=${tomlStr(s.url)}`);
      if (Object.keys(s.headers || {}).length) out.push('-c', `${k}.http_headers=${table(s.headers)}`);
    } else {
      out.push('-c', `${k}.command=${tomlStr(s.command)}`);
      out.push('-c', `${k}.args=[${(s.args || []).map(tomlStr).join(',')}]`);
      if (Object.keys(s.env || {}).length) out.push('-c', `${k}.env=${table(s.env)}`);
      if (s.cwd) out.push('-c', `${k}.cwd=${tomlStr(s.cwd)}`);
    }
    if (s.timeoutSec) out.push('-c', `${k}.tool_timeout_sec=${Number(s.timeoutSec)}`);
  }
  return out;
}

/** dsh：本轮 patch 追加的 YAML 行——每台服务器插一行 @deepseek-ai/dsh-mcp-client。
 *  config 用 JSON 写（JSON 是合法的 YAML flow 映射），免得自己转义 YAML。 */
function dshMcpPatch(servers) {
  if (!servers || !servers.length) return [];
  const lines = ['- insert:'];
  for (const s of servers) {
    const config = s.transport === 'http'
      ? { serverName: s.name, transport: 'streamable-http', url: s.url,
          ...(Object.keys(s.headers || {}).length ? { headers: s.headers } : {}) }
      : { serverName: s.name, transport: 'stdio', command: s.command, args: s.args || [],
          ...(Object.keys(s.env || {}).length ? { env: s.env } : {}), ...(s.cwd ? { cwd: s.cwd } : {}) };
    if (s.timeoutSec) config.toolCallTimeoutMs = Number(s.timeoutSec) * 1000;
    config.startupTimeoutMs = 30000; // 起不来也别拖住本轮（插件失败不挡 harness 启动）
    lines.push(`    - id: ${JSON.stringify(`letoy-mcp-${s.name}`)}`,
      "      name: '@deepseek-ai/dsh-mcp-client'",
      `      config: ${JSON.stringify(config)}`);
  }
  return lines;
}

/** agy：本轮临时 plugin 里的 mcp_config.json（{"mcpServers":{…}}）。cwd 同 claude 用 sh -c 包一层 cd。 */
function agyMcpConfig(servers) {
  const mcpServers = {};
  for (const s of servers || []) {
    if (s.transport === 'http') {
      mcpServers[s.name] = {
        url: s.url,
        ...(Object.keys(s.headers || {}).length ? { headers: s.headers } : {}),
      };
    } else {
      const base = s.cwd
        ? { command: 'sh', args: ['-c', 'cd "$0" && exec "$@"', s.cwd, s.command, ...(s.args || [])] }
        : { command: s.command, args: s.args || [] };
      mcpServers[s.name] = { ...base, ...(Object.keys(s.env || {}).length ? { env: s.env } : {}) };
    }
  }
  return { mcpServers };
}

module.exports = { claudeMcpConfig, codexMcpArgs, dshMcpPatch, agyMcpConfig };
