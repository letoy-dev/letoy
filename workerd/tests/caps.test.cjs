'use strict';
// 能力管理 + 共享记忆（协议 13，docs/capabilities-memory.md）：caps.cjs 单元、各家 MCP 翻译、
// /caps /memory 路由，以及 /chat 按轮注入（能力说明只在新会话/有变化时骑上去、MCP 交给 adapter）。
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { loggedInHome } = require('./auth-fixture.cjs');
const { createCaps, parseFrontmatter } = require('../lib/caps.cjs');
const { claudeMcpConfig, codexMcpArgs, dshMcpPatch } = require('../lib/mcp.cjs');
const { turnPatch } = require('../lib/dsh.cjs');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

const tmp = (p) => fs.mkdtempSync(path.join(os.tmpdir(), p));
const mkCaps = () => {
  const stateDir = tmp('letoy-caps-');
  const skillsDir = path.join(stateDir, 'skills');
  return { stateDir, skillsDir, caps: createCaps({ stateDir, skillsDir, knownWorkers: () => ['claude', 'codex', 'dsh'] }) };
};

test('MCP：增改删、按 Worker 过滤、密钥掩码与保留', () => {
  const { caps } = mkCaps();
  const s = caps.upsertMcp('github', { transport: 'stdio', command: 'npx', args: ['-y', 'gh'], env: { GITHUB_TOKEN: 'ghp_abcd1234', MODE: 'x' } });
  assert.equal(s.env.GITHUB_TOKEN, '••••1234'); // 读接口不回明文
  assert.equal(s.env.MODE, 'x');
  // 编辑时原样回传掩码 = 保留旧值
  caps.upsertMcp('github', { transport: 'stdio', command: 'npx', args: ['-y', 'gh2'], env: { GITHUB_TOKEN: '••••1234', MODE: 'y' } });
  const turn = caps.forTurn('claude').mcp;
  assert.deepEqual(turn, [{ name: 'github', transport: 'stdio', command: 'npx', args: ['-y', 'gh2'], env: { GITHUB_TOKEN: 'ghp_abcd1234', MODE: 'y' } }]);
  caps.upsertMcp('web', { transport: 'http', url: 'https://m.example/mcp', headers: { Authorization: 'Bearer t0k3n' }, workers: ['codex'] });
  assert.deepEqual(caps.forTurn('claude').mcp.map((x) => x.name), ['github']);
  assert.deepEqual(caps.forTurn('codex').mcp.map((x) => x.name), ['github', 'web']);
  caps.patchMcp('github', { enabled: false });
  assert.deepEqual(caps.forTurn('codex').mcp.map((x) => x.name), ['web']);
  // 整条替换不带 enabled 时保持原开关
  caps.upsertMcp('github', { transport: 'stdio', command: 'npx' });
  assert.equal(caps.view().mcp.find((m) => m.name === 'github').enabled, false);
  assert.ok(caps.deleteMcp('web'));
  assert.equal(caps.deleteMcp('web'), false);
  assert.throws(() => caps.upsertMcp('bad name', { command: 'x' }), { code: 'bad_mcp_name' });
  assert.throws(() => caps.upsertMcp('a', { transport: 'stdio' }), { code: 'bad_caps' });
  assert.throws(() => caps.upsertMcp('a', { transport: 'http', url: 'ftp://x' }), { code: 'bad_caps' });
  assert.throws(() => caps.upsertMcp('a', { command: 'x', workers: ['nope'] }), { code: 'bad_worker' });
});

test('Skills：扫库、新建、开关、适用 Worker、删除（软链只摘链接）', () => {
  const { caps, skillsDir } = mkCaps();
  fs.mkdirSync(path.join(skillsDir, 'pdf'), { recursive: true });
  fs.writeFileSync(path.join(skillsDir, 'pdf/SKILL.md'), '---\nname: pdf\ndescription: "处理 PDF: 拆分与合并"\n---\n# PDF\n正文');
  fs.mkdirSync(path.join(skillsDir, 'nodesc'));
  fs.writeFileSync(path.join(skillsDir, 'nodesc/SKILL.md'), '# 没有 frontmatter 的标题\n内容');
  fs.mkdirSync(path.join(skillsDir, 'empty')); // 没有 SKILL.md：不算
  let v = caps.view().skills;
  assert.deepEqual(v.map((s) => s.name), ['nodesc', 'pdf']);
  assert.equal(v.find((s) => s.name === 'pdf').description, '处理 PDF: 拆分与合并');
  assert.equal(v.find((s) => s.name === 'nodesc').description, '没有 frontmatter 的标题');
  const made = caps.putSkill('weekly-report', { description: '写周报', body: '1. 先列本周做了什么' });
  assert.match(made.content, /^---\nname: weekly-report\ndescription: "写周报"\n---/);
  assert.equal(parseFrontmatter(made.content).meta.description, '写周报');
  caps.patchSkill('pdf', { workers: ['dsh'] });
  caps.patchSkill('nodesc', { enabled: false });
  const claudeNote = caps.forTurn('claude').note.text;
  assert.match(claudeNote, /weekly-report：写周报/);
  assert.doesNotMatch(claudeNote, /- pdf：/);
  assert.doesNotMatch(claudeNote, /nodesc/);
  assert.match(caps.forTurn('dsh').note.text, /- pdf：处理 PDF/);
  // 软链进来的 Skill：删除只摘链接
  const outside = tmp('letoy-skill-src-');
  fs.writeFileSync(path.join(outside, 'SKILL.md'), '---\ndescription: 外部\n---\n');
  fs.symlinkSync(outside, path.join(skillsDir, 'linked'));
  assert.ok(caps.view().skills.some((s) => s.name === 'linked'));
  assert.ok(caps.deleteSkill('linked'));
  assert.ok(fs.existsSync(path.join(outside, 'SKILL.md')));
  assert.ok(caps.deleteSkill('weekly-report'));
  assert.equal(fs.existsSync(path.join(skillsDir, 'weekly-report')), false);
  assert.throws(() => caps.putSkill('../x', { description: 'a' }), { code: 'bad_skill_name' });
  assert.throws(() => caps.putSkill('ok', { description: '' }), { code: 'bad_skill' });
  assert.equal(caps.patchSkill('missing', { enabled: true }), null);
});

test('共享记忆：增（去重）改删、总开关、注入内容与版本号', () => {
  const { caps } = mkCaps();
  const empty = caps.forTurn('claude').note;
  assert.match(empty.text, /共享记忆[\s\S]*（暂无）[\s\S]*letoy memory add/); // 没记忆也告诉 agent 怎么记
  const a = caps.addMemory('用户叫阿杰，回复用中文', 'claude');
  assert.equal(a.duplicate, false);
  assert.equal(caps.addMemory('  用户叫阿杰，回复用中文 ', 'codex').duplicate, true);
  const b = caps.addMemory('项目代码放 /root/projects', 'App');
  const n1 = caps.forTurn('dsh').note;
  assert.match(n1.text, /\[1\] 用户叫阿杰/);
  assert.match(n1.text, /\[2\] 项目代码放/);
  assert.notEqual(n1.rev, empty.rev);
  assert.match(n1.text, /^\n<system-reminder>\n\[letoy /); // 和身份块同一前缀，回显会被 stripRuntime 剥掉
  caps.updateMemory(b.item.id, '项目代码统一放 /root/projects');
  assert.notEqual(caps.forTurn('dsh').note.rev, n1.rev);
  assert.equal(caps.updateMemory(99, 'x'), null);
  assert.ok(caps.removeMemory(a.item.id));
  assert.equal(caps.removeMemory(a.item.id), false);
  assert.deepEqual(caps.memory().items.map((x) => x.id), [2]);
  // 编号不复用
  assert.equal(caps.addMemory('新的一条').item.id, 3);
  caps.setMemoryEnabled(false);
  assert.equal(caps.forTurn('claude').note.text, ''); // 记忆关了且没有 Skill：不注入
  assert.throws(() => caps.addMemory(''), { code: 'bad_memory' });
  assert.throws(() => caps.addMemory('x'.repeat(1001)), { code: 'bad_memory' });
});

test('共享记忆：满 300 条报 memory_full', () => {
  const { caps, stateDir } = mkCaps();
  const items = Array.from({ length: 300 }, (_, i) => ({ id: i + 1, text: `m${i}`, createdMs: 1, updatedMs: 1 }));
  fs.writeFileSync(path.join(stateDir, 'memory.json'), JSON.stringify({ nextId: 301, items }));
  assert.throws(() => caps.addMemory('再来一条'), { code: 'memory_full' });
  // 注入有总字数上限，超出的给提示
  fs.writeFileSync(path.join(stateDir, 'memory.json'), JSON.stringify({ nextId: 301,
    items: items.map((x) => ({ ...x, text: 'x'.repeat(100) })) }));
  assert.match(caps.forTurn('claude').note.text, /另有 \d+ 条较早的/);
});

test('MCP 翻译：claude --mcp-config / codex -c / dsh patch', () => {
  const servers = [
    { name: 'gh', transport: 'stdio', command: 'npx', args: ['-y', 'a"b'], env: { TOKEN: 'x\ny' } },
    { name: 'web-1', transport: 'http', url: 'https://m/mcp', headers: { 'X-Key': 'k' } },
    { name: 'local', transport: 'stdio', command: 'srv', args: [], env: {}, cwd: '/root/p' },
  ];
  const c = claudeMcpConfig(servers).mcpServers;
  assert.deepEqual(c.gh, { type: 'stdio', command: 'npx', args: ['-y', 'a"b'], env: { TOKEN: 'x\ny' } });
  assert.deepEqual(c['web-1'], { type: 'http', url: 'https://m/mcp', headers: { 'X-Key': 'k' } });
  assert.deepEqual(c.local, { type: 'stdio', command: 'sh', args: ['-c', 'cd "$0" && exec "$@"', '/root/p', 'srv'] });
  assert.deepEqual(codexMcpArgs(servers), [
    '-c', 'mcp_servers.gh.command="npx"',
    '-c', 'mcp_servers.gh.args=["-y","a\\"b"]',
    '-c', 'mcp_servers.gh.env={"TOKEN"="x\\ny"}',
    '-c', 'mcp_servers.web-1.url="https://m/mcp"',
    '-c', 'mcp_servers.web-1.http_headers={"X-Key"="k"}',
    '-c', 'mcp_servers.local.command="srv"',
    '-c', 'mcp_servers.local.args=[]',
    '-c', 'mcp_servers.local.cwd="/root/p"',
  ]);
  assert.deepEqual(codexMcpArgs([]), []);
  const yml = turnPatch({ mcp: servers.slice(0, 2) });
  assert.match(yml, /- insert:\n {4}- id: "letoy-mcp-gh"\n {6}name: '@deepseek-ai\/dsh-mcp-client'\n {6}config: \{"serverName":"gh","transport":"stdio"/);
  assert.match(yml, /"serverName":"web-1","transport":"streamable-http","url":"https:\/\/m\/mcp"/);
  assert.equal(dshMcpPatch([]).length, 0);
  assert.doesNotMatch(turnPatch({}), /insert/);
});

// ---- API 集成 ----

function fakeBin(lines) {
  const dir = tmp('letoy-fake-');
  const bin = path.join(dir, 'fake');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return { bin, dir };
}

async function startApi(t) {
  loggedInHome(t);
  const stateDir = tmp('letoy-state-');
  const store = openStore(stateDir);
  const caps = createCaps({ stateDir, skillsDir: path.join(stateDir, 'skills'), knownWorkers: () => ['claude', 'codex', 'dsh'] });
  const events = [];
  const server = createApiServer({ version: 'test', node: 'test', store, stateDir, caps });
  const sock = path.join(os.tmpdir(), `letoy-caps-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  // /events 订阅：验证变更广播
  await new Promise((resolve) => {
    const r = http.request({ socketPath: sock, path: '/events' }, (res) => {
      let buf = '';
      res.on('data', (d) => {
        buf += d;
        let i;
        while ((i = buf.indexOf('\n')) >= 0) { events.push(JSON.parse(buf.slice(0, i))); buf = buf.slice(i + 1); resolve(); }
      });
    });
    r.end();
    t.after(() => r.destroy());
  });
  t.after(() => { server.close(); store.close(); });
  return { sock, store, caps, events };
}

function call(sock, method, p, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const r = http.request({ socketPath: sock, method, path: p,
      headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {} }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ status: res.statusCode, body: raw ? JSON.parse(raw.trim().split('\n').pop()) : null, raw }));
    });
    r.on('error', reject);
    r.end(payload);
  });
}

test('/caps /memory 路由：增删改查 + 广播 + 错误码', async (t) => {
  const { sock, events } = await startApi(t);
  const hello = await call(sock, 'GET', '/hello');
  assert.equal(hello.body.proto, 16);
  assert.ok(hello.body.features.includes('caps') && hello.body.features.includes('memory'));
  let r = await call(sock, 'POST', '/caps/mcp/fs', { command: 'mcp-fs', args: ['/root'] });
  assert.equal(r.status, 200);
  assert.equal(r.body.server.transport, 'stdio');
  r = await call(sock, 'PATCH', '/caps/mcp/fs', { enabled: false, workers: ['claude'] });
  assert.deepEqual([r.body.server.enabled, r.body.server.workers], [false, ['claude']]);
  r = await call(sock, 'PATCH', '/caps/mcp/none', { enabled: false });
  assert.equal(r.status, 404);
  r = await call(sock, 'POST', '/caps/mcp/%E0%A4%A', { command: 'x' }); // 坏编码不崩
  assert.equal(r.status, 400);
  assert.equal(r.body.error, 'bad_mcp_name');
  r = await call(sock, 'POST', '/caps/skills/notes', { description: '记笔记', body: '写到 ~/notes' });
  assert.equal(r.body.skill.name, 'notes');
  r = await call(sock, 'GET', '/caps/skills/notes');
  assert.match(r.body.skill.content, /写到 ~\/notes/);
  r = await call(sock, 'GET', '/caps');
  assert.deepEqual(r.body.mcp.map((m) => m.name), ['fs']);
  assert.deepEqual(r.body.skills.map((s) => s.name), ['notes']);
  assert.equal(typeof r.body.support.dsh.mcp, 'boolean');
  r = await call(sock, 'POST', '/memory', { text: '喜欢简洁回复', source: 'App' });
  assert.equal(r.body.item.id, 1);
  r = await call(sock, 'PATCH', '/memory/1', { text: '喜欢简洁、先给结论的回复' });
  assert.equal(r.body.item.text, '喜欢简洁、先给结论的回复');
  r = await call(sock, 'POST', '/memory/settings', { enabled: false });
  assert.equal(r.body.enabled, false);
  r = await call(sock, 'GET', '/memory');
  assert.equal(r.body.enabled, false);
  assert.equal(r.body.items.length, 1);
  r = await call(sock, 'POST', '/memory', { text: '' });
  assert.equal(r.status, 400);
  assert.equal(r.body.error, 'bad_memory');
  assert.ok(r.body.message);
  assert.equal((await call(sock, 'DELETE', '/memory/1')).status, 200);
  assert.equal((await call(sock, 'DELETE', '/memory/1')).status, 404);
  assert.equal((await call(sock, 'DELETE', '/caps/skills/notes')).status, 200);
  assert.equal((await call(sock, 'DELETE', '/caps/mcp/fs')).status, 200);
  await new Promise((r2) => setTimeout(r2, 30));
  assert.ok(events.some((e) => e.type === 'caps.changed'));
  assert.ok(events.some((e) => e.type === 'memory.changed'));
});

test('/caps 没有 stateDir 时 503', async (t) => {
  loggedInHome(t);
  const store = openStore(tmp('letoy-store-'));
  const server = createApiServer({ version: 'test', node: 'test', store });
  const sock = path.join(os.tmpdir(), `letoy-caps0-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  const r = await call(sock, 'GET', '/caps');
  assert.equal(r.status, 503);
  assert.equal(r.body.error, 'caps_unavailable');
  assert.ok(!(await call(sock, 'GET', '/hello')).body.features.includes('caps'));
});

test('/chat：能力说明只在新会话和变化后注入；MCP 走 --mcp-config；子进程带 LETOY_WORKER', async (t) => {
  const { bin, dir } = fakeBin([
    'n=$(ls "$0".in.* 2>/dev/null | wc -l | tr -d " ")',
    'cat > "$0.in.$n"',
    'echo "$*" > "$0.args.$n"',
    'echo "$LETOY_WORKER $LETOY_SESSION" > "$0.env.$n"',
    // --mcp-config 的临时文件在轮末就删了：当场拷一份
    'prev=""; for a in "$@"; do [ "$prev" = "--mcp-config" ] && cp "$a" "$0.mcp.$n"; prev="$a"; done',
    `echo '{"type":"system","subtype":"init","session_id":"cc-1"}'`,
    `echo '{"type":"result","subtype":"success","session_id":"cc-1","result":"ok"}'`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; fs.rmSync(dir, { recursive: true, force: true }); });
  const { sock, caps } = await startApi(t);
  caps.addMemory('用户的猫叫豆豆', 'App');
  caps.upsertMcp('echo', { command: 'echo-mcp', args: ['--x'] });
  caps.upsertMcp('only-codex', { command: 'c', workers: ['codex'] });
  const chat = (body) => call(sock, 'POST', '/chat', body);
  const read = (kind, n) => fs.readFileSync(`${bin}.${kind}.${n}`, 'utf8');

  let r = await chat({ msg: '你好', worker: 'claude' });
  assert.equal(r.body.event, 'done', r.raw);
  const session = r.body.session;
  assert.match(read('in', 0), /共享记忆[\s\S]*\[1\] 用户的猫叫豆豆/);
  assert.match(read('in', 0), /letoy 运行时身份/);
  const cfg = JSON.parse(read('mcp', 0));
  assert.deepEqual(Object.keys(cfg.mcpServers), ['echo']); // 只给 codex 的不进 claude
  assert.deepEqual(cfg.mcpServers.echo, { type: 'stdio', command: 'echo-mcp', args: ['--x'] });
  assert.equal(read('env', 0).trim(), `claude ${session}`);

  // 续聊、能力没变：不再带能力说明（身份块照带）
  r = await chat({ msg: '第二句', session, worker: 'claude' });
  assert.equal(r.body.event, 'done', r.raw);
  assert.match(read('args', 1), /--resume cc-1/);
  assert.doesNotMatch(read('in', 1), /共享记忆/);
  assert.match(read('in', 1), /letoy 运行时身份/);

  // 记忆变了：下一轮再带一次最新版
  caps.addMemory('用户住在杭州', 'codex');
  r = await chat({ msg: '第三句', session, worker: 'claude' });
  assert.match(read('in', 2), /用户住在杭州/);
  r = await chat({ msg: '第四句', session, worker: 'claude' });
  assert.doesNotMatch(read('in', 3), /共享记忆/);

  // 全部 MCP 停掉：不再传 --mcp-config
  caps.patchMcp('echo', { enabled: false });
  r = await chat({ msg: '第五句', session, worker: 'claude' });
  assert.doesNotMatch(read('args', 4), /--mcp-config/);
  // 用户消息原文落库不带注入块
  const detail = await call(sock, 'GET', `/sessions/${session}`);
  assert.deepEqual(detail.body.messages.filter((m) => m.role === 'user').map((m) => m.text),
    ['你好', '第二句', '第三句', '第四句', '第五句']);
});

test('letoy CLI：memory add/list/edit/rm、mcp add/list/off/rm、skills list', async (t) => {
  const { execFile } = require('node:child_process');
  const { sock } = await startApi(t);
  const CLI = path.join(__dirname, '../cli/letoy.cjs');
  const run = (args, env = {}) => new Promise((resolve) => {
    execFile(process.execPath, [CLI, ...args], { env: { ...process.env, LETOY_SOCK: sock, ...env } },
      (err, stdout, stderr) => resolve({ code: err ? err.code : 0, out: stdout + stderr }));
  });
  let r = await run(['memory', 'add', '用户偏好', '深色主题'], { LETOY_WORKER: 'dsh' });
  assert.match(r.out, /已记下 \[1\]/);
  r = await run(['memory', 'add', '用户偏好 深色主题']);
  assert.match(r.out, /已有同样的记忆 \[1\]/);
  r = await run(['memory']);
  assert.match(r.out, /\[1\] 用户偏好 深色主题 {2}（dsh · \d{4}-/);
  r = await run(['memory', 'edit', '1', '用户偏好浅色主题']);
  assert.match(r.out, /已更新 \[1\]/);
  r = await run(['memory', 'edit', '9', 'x']);
  assert.equal(r.code, 1);
  r = await run(['memory', 'rm', '1']);
  assert.match(r.out, /已删除 \[1\]/);
  r = await run(['memory', 'add', '']);
  assert.equal(r.code, 1);
  r = await run(['mcp', 'add', 'fs', '-w', 'claude', '-e', 'ROOT=/root', '--', 'mcp-fs', '--ro']);
  assert.match(r.out, /已添加 MCP 服务器 fs/);
  r = await run(['mcp', 'add', 'remote', '--url', 'https://x/mcp', '-H', 'Authorization: Bearer abcdefgh']);
  assert.match(r.out, /已添加/);
  r = await run(['mcp', 'off', 'fs']);
  r = await run(['mcp']);
  assert.match(r.out, /○ fs {2}stdio {2}mcp-fs --ro {2}（claude）/);
  assert.match(r.out, /● remote {2}http {2}https:\/\/x\/mcp {2}（全部 Worker）/);
  r = await run(['mcp', 'rm', 'remote']);
  assert.match(r.out, /已删除 remote/);
  r = await run(['mcp', 'add', 'bad name', '--', 'x']);
  assert.equal(r.code, 1);
  assert.match(r.out, /MCP 服务器名只能用/);
  r = await run(['skills']);
  assert.match(r.out, /还没有 Skill/);
});
