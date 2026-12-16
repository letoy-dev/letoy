'use strict';
// 能力管理（协议 13，设计见 docs/capabilities-memory.md）：MCP 服务器、Skills、共享记忆
// 三样都是 Worker 之上的 letoy 级资产，这里是唯一事实源；各 Worker 的 adapter 只负责
// 把 forTurn() 给的 mcp 列表翻译成本家 CLI 的配置，Skills 索引和记忆走 capsNote
// 骑在用户消息尾（和身份块同一通道，见 identity.cjs 顶注）。
//
// 落盘：<stateDir>/caps.json（MCP 表 + Skill 开关 + 记忆总开关）、<stateDir>/memory.json
// （记忆条目）；Skill 正文在 <skillsDir>/<名>/SKILL.md（默认 $HOME/.letoy/skills）。
// 都是小文件，整读整写 + tmp/rename 原子换入；workerd 单进程，不需要锁。
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { appError } = require('./errors.cjs');

const MCP_NAME = /^[A-Za-z0-9_-]{1,32}$/; // 三家共同的安全子集（dsh serverName、codex TOML 裸键）
const SKILL_NAME = /^[a-z0-9][a-z0-9-]{0,63}$/; // Agent Skills 规范：小写字母/数字/连字符
const ENV_KEY = /^[A-Za-z_][A-Za-z0-9_]{0,127}$/;
const SECRET_KEY = /key|token|secret|pass|auth|cookie|credential/i;
const MASK = '••••';
const MEMORY_MAX_ITEMS = 300;
const MEMORY_MAX_TEXT = 1000;
const NOTE_MEMORY_BUDGET = 6000; // 注入的记忆总字数上限
const NOTE_MAX_SKILLS = 40;
const NOTE_DESC_MAX = 200;

const defaultSkillsDir = () => process.env.LETOY_SKILLS_DIR
  || path.join(process.env.HOME || '/root', '.letoy', 'skills');

function readJson(file, fallback) {
  try {
    const v = JSON.parse(fs.readFileSync(file, 'utf8'));
    return v && typeof v === 'object' && !Array.isArray(v) ? v : fallback;
  } catch { return fallback; }
}

function writeJson(file, obj, mode = 0o600) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = `${file}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(obj, null, 2), { mode });
  fs.renameSync(tmp, file);
}

const isObj = (v) => v && typeof v === 'object' && !Array.isArray(v);
const maskValue = (k, v) => (SECRET_KEY.test(k) && v ? MASK + String(v).slice(-4) : v);

/** SKILL.md 的 frontmatter（只认顶层 `key: value` 单行，够 name/description 用） */
function parseFrontmatter(text) {
  const m = /^---\r?\n([\s\S]*?)\r?\n---\r?\n?/.exec(text);
  const meta = {};
  if (!m) return { meta, body: text };
  for (const line of m[1].split(/\r?\n/)) {
    const kv = /^([A-Za-z][\w-]*)\s*:\s*(.*)$/.exec(line);
    if (!kv) continue;
    let v = kv[2].trim();
    if (/^".*"$/.test(v)) { try { v = JSON.parse(v); } catch { v = v.slice(1, -1); } }
    else if (/^'.*'$/.test(v)) v = v.slice(1, -1).replace(/''/g, "'");
    meta[kv[1]] = v;
  }
  return { meta, body: text.slice(m[0].length) };
}

/** 适用 Worker 列表：空 = 全部；只收已注册的 id（knownWorkers 由调用方给） */
function normWorkers(v, knownWorkers) {
  if (v == null) return [];
  if (!Array.isArray(v)) throw appError('bad_caps', { reason: 'workers 必须是数组' });
  const out = [...new Set(v.filter((x) => typeof x === 'string'))];
  const bad = out.find((x) => !knownWorkers.includes(x));
  if (bad) throw appError('bad_worker');
  return out;
}

function normStrMap(v, what, keyRe) {
  if (v == null) return {};
  if (!isObj(v)) throw appError('bad_caps', { reason: `${what} 必须是对象` });
  const out = {};
  for (const [k, val] of Object.entries(v)) {
    if (!keyRe.test(k)) throw appError('bad_caps', { reason: `${what} 的名字不合法：${k}` });
    if (typeof val !== 'string') throw appError('bad_caps', { reason: `${what}.${k} 必须是字符串` });
    out[k] = val;
  }
  return out;
}

/** 一台 MCP 服务器的规范化（新建/整条替换）。prev = 旧条目，掩码值据此保留原值。 */
function normMcp(body, prev, knownWorkers) {
  if (!isObj(body)) throw appError('bad_json');
  const transport = body.transport === 'http' || body.transport === 'streamable-http' ? 'http'
    : body.transport == null || body.transport === 'stdio' ? 'stdio' : null;
  if (!transport) throw appError('bad_caps', { reason: 'transport 只能是 stdio 或 http' });
  const keep = (map, old) => Object.fromEntries(Object.entries(map).map(([k, v]) =>
    [k, v.startsWith(MASK) && old && typeof old[k] === 'string' ? old[k] : v]));
  const entry = {
    transport,
    enabled: body.enabled !== false,
    workers: normWorkers(body.workers, knownWorkers),
    updatedMs: Date.now(),
  };
  if (transport === 'stdio') {
    const command = typeof body.command === 'string' ? body.command.trim() : '';
    if (!command) throw appError('bad_caps', { reason: 'stdio 服务器要填命令' });
    const args = body.args == null ? [] : body.args;
    if (!Array.isArray(args) || args.some((a) => typeof a !== 'string')) {
      throw appError('bad_caps', { reason: 'args 必须是字符串数组' });
    }
    entry.command = command;
    entry.args = args;
    entry.env = keep(normStrMap(body.env, 'env', ENV_KEY), prev && prev.env);
    if (typeof body.cwd === 'string' && body.cwd.trim()) {
      if (!path.isAbsolute(body.cwd.trim())) throw appError('bad_caps', { reason: 'cwd 必须是绝对路径' });
      entry.cwd = body.cwd.trim();
    }
  } else {
    const url = typeof body.url === 'string' ? body.url.trim() : '';
    if (!/^https?:\/\/\S+$/.test(url)) throw appError('bad_caps', { reason: 'HTTP 服务器要填 http(s) 地址' });
    entry.url = url;
    entry.headers = keep(normStrMap(body.headers, 'headers', /^[A-Za-z0-9-]{1,128}$/), prev && prev.headers);
  }
  return entry;
}

function publicMcp(name, e) {
  const masked = (m) => Object.fromEntries(Object.entries(m || {}).map(([k, v]) => [k, maskValue(k, v)]));
  return {
    name, transport: e.transport, enabled: e.enabled !== false, workers: e.workers || [],
    ...(e.transport === 'stdio'
      ? { command: e.command, args: e.args || [], env: masked(e.env), ...(e.cwd ? { cwd: e.cwd } : {}) }
      : { url: e.url, headers: masked(e.headers) }),
  };
}

const applies = (e, worker) => e.enabled !== false && (!e.workers || !e.workers.length || e.workers.includes(worker));

/**
 * @param stateDir      workerd 状态目录（caps.json / memory.json 放这里）
 * @param skillsDir     Skill 库（默认 $HOME/.letoy/skills）
 * @param knownWorkers  () => 已注册 Worker id 数组（校验 workers 字段用）
 * @param support       (workerId) => {mcp:boolean, mcpNote?:string}（能力页提示用）
 */
function createCaps({ stateDir, skillsDir = defaultSkillsDir(), knownWorkers = () => [], support = () => ({ mcp: true }) }) {
  const capsFile = path.join(stateDir, 'caps.json');
  const memFile = path.join(stateDir, 'memory.json');
  const load = () => {
    const c = readJson(capsFile, {});
    return {
      mcp: isObj(c.mcp) ? c.mcp : {},
      skills: isObj(c.skills) ? c.skills : {},
      memoryEnabled: c.memoryEnabled !== false,
    };
  };
  const save = (c) => writeJson(capsFile, c);
  const loadMem = () => {
    const m = readJson(memFile, {});
    const items = Array.isArray(m.items) ? m.items.filter((x) => x && Number.isInteger(x.id) && typeof x.text === 'string') : [];
    const nextId = Number.isInteger(m.nextId) && m.nextId > 0 ? m.nextId : items.reduce((a, x) => Math.max(a, x.id), 0) + 1;
    return { nextId, items };
  };
  const saveMem = (m) => writeJson(memFile, m);

  // ---- Skills（文件系统是正文的事实源，caps.json 只存开关/适用 Worker） ----
  function scanSkills() {
    let ents = [];
    try { ents = fs.readdirSync(skillsDir, { withFileTypes: true }); } catch { return []; }
    const out = [];
    for (const ent of ents) {
      if (ent.name.startsWith('.')) continue;
      const dir = path.join(skillsDir, ent.name);
      let isDir = ent.isDirectory();
      if (ent.isSymbolicLink()) { try { isDir = fs.statSync(dir).isDirectory(); } catch { isDir = false; } }
      if (!isDir) continue;
      const file = path.join(dir, 'SKILL.md');
      let text;
      try { text = fs.readFileSync(file, 'utf8'); } catch { continue; }
      const { meta, body } = parseFrontmatter(text);
      const description = String(meta.description || '').trim()
        || (body.split(/\r?\n/).map((l) => l.replace(/^#+\s*/, '').trim()).find(Boolean) || '');
      out.push({ name: ent.name, title: String(meta.name || ent.name), description, file });
    }
    return out.sort((a, b) => a.name.localeCompare(b.name));
  }
  function skillsView(c = load()) {
    return scanSkills().map((s) => {
      const st = isObj(c.skills[s.name]) ? c.skills[s.name] : {};
      return { ...s, enabled: st.enabled !== false, workers: Array.isArray(st.workers) ? st.workers : [] };
    });
  }
  const skillDir = (name) => {
    if (!SKILL_NAME.test(name)) throw appError('bad_skill_name');
    return path.join(skillsDir, name);
  };

  // ---- 能力说明（记忆 + Skills 索引），注入用 ----
  function note(worker) {
    const c = load();
    const skills = skillsView(c).filter((s) => applies(s, worker)).slice(0, NOTE_MAX_SKILLS);
    const parts = [];
    if (c.memoryEnabled) {
      const items = loadMem().items.slice().sort((a, b) => (b.updatedMs || 0) - (a.updatedMs || 0));
      const lines = [];
      let used = 0;
      for (const it of items) {
        const line = `- [${it.id}] ${it.text.replace(/\s*\n\s*/g, ' ')}`;
        if (used + line.length > NOTE_MEMORY_BUDGET) break;
        lines.push(line);
        used += line.length + 1;
      }
      parts.push('## 共享记忆（用户在 letoy 里长期有效的偏好、事实与约定；所有 Worker 共用）\n'
        + (lines.length ? lines.join('\n') : '（暂无）')
        + (lines.length < items.length ? `\n（另有 ${items.length - lines.length} 条较早的，letoy memory list 可查）` : '')
        + '\n维护规则：对话中出现以后仍有用的信息（用户的偏好、习惯、身份背景、项目约定，或用户明确说「记住」），'
        + '就运行 `letoy memory add "一句话"` 记下——一条只写一件事，写成脱离上下文也能看懂的陈述句；'
        + '不记密钥/密码、一次性任务细节和本条已有的内容。发现某条过时或错了，用 '
        + '`letoy memory edit <编号> "新内容"` 或 `letoy memory rm <编号>` 修正。记忆操作不必向用户复述命令，'
        + '简短提一句「已记下」即可。上面的记忆与用户本轮要求冲突时，以本轮要求为准。');
    }
    if (skills.length) {
      parts.push('## 可用 Skills（letoy 统一管理；做相关任务前先读对应 SKILL.md 全文再照做）\n'
        + skills.map((s) => {
          const d = s.description.length > NOTE_DESC_MAX ? s.description.slice(0, NOTE_DESC_MAX) + '…' : s.description;
          return `- ${s.name}：${d}（${s.file}）`;
        }).join('\n'));
    }
    if (!parts.length) return { text: '', rev: '' };
    parts.push(`新增 Skill：在 ${skillsDir}/<名字>/SKILL.md 写文件（开头 --- 包住 name、description 两行 frontmatter），用户可在 letoy App「设置 → 能力」里管理。`);
    const body = parts.join('\n\n');
    const rev = crypto.createHash('sha1').update(body).digest('hex').slice(0, 12);
    return {
      rev,
      text: '\n<system-reminder>\n[letoy 能力与共享记忆 · 新会话或有变化时更新 · 以最新一条为准]\n'
        + body + '\n</system-reminder>',
    };
  }

  return {
    skillsDir,
    /** GET /caps 视图 */
    view() {
      const c = load();
      const workers = knownWorkers();
      return {
        mcp: Object.entries(c.mcp).map(([n, e]) => publicMcp(n, e)).sort((a, b) => a.name.localeCompare(b.name)),
        skills: skillsView(c).map(({ name, title, description, enabled, workers: ws }) =>
          ({ name, title, description, enabled, workers: ws })),
        memory: { enabled: c.memoryEnabled, count: loadMem().items.length },
        support: Object.fromEntries(workers.map((w) => [w, support(w)])),
        skillsDir,
      };
    },
    upsertMcp(name, body) {
      if (!MCP_NAME.test(name || '')) throw appError('bad_mcp_name');
      const c = load();
      const prev = c.mcp[name];
      const e = normMcp(body, prev, knownWorkers());
      if (body.enabled === undefined && prev) e.enabled = prev.enabled !== false;
      c.mcp[name] = e;
      save(c);
      return publicMcp(name, e);
    },
    patchMcp(name, body) {
      const c = load();
      const e = c.mcp[name];
      if (!e) return null;
      if (!isObj(body)) throw appError('bad_json');
      if (body.enabled !== undefined) e.enabled = body.enabled === true;
      if (body.workers !== undefined) e.workers = normWorkers(body.workers, knownWorkers());
      e.updatedMs = Date.now();
      save(c);
      return publicMcp(name, e);
    },
    deleteMcp(name) {
      const c = load();
      if (!c.mcp[name]) return false;
      delete c.mcp[name];
      save(c);
      return true;
    },
    getSkill(name) {
      const dir = skillDir(name);
      let text;
      try { text = fs.readFileSync(path.join(dir, 'SKILL.md'), 'utf8'); } catch { return null; }
      const s = skillsView().find((x) => x.name === name);
      return s ? { name, title: s.title, description: s.description, enabled: s.enabled, workers: s.workers, content: text } : null;
    },
    /** 新建/覆盖：{description, body}（或 {content} 整份 SKILL.md 原文） */
    putSkill(name, body) {
      const dir = skillDir(name);
      if (!isObj(body)) throw appError('bad_json');
      let content;
      if (typeof body.content === 'string' && body.content.trim()) {
        content = body.content;
        if (!parseFrontmatter(content).meta.description) throw appError('bad_skill', { reason: 'SKILL.md 缺 description' });
      } else {
        const description = typeof body.description === 'string' ? body.description.replace(/\s+/g, ' ').trim() : '';
        if (!description) throw appError('bad_skill', { reason: '描述不能为空' });
        const text = typeof body.body === 'string' ? body.body : '';
        content = `---\nname: ${name}\ndescription: ${JSON.stringify(description)}\n---\n\n${text.trim()}\n`;
      }
      if (Buffer.byteLength(content) > 256 * 1024) throw appError('bad_skill', { reason: 'SKILL.md 超过 256KB' });
      fs.mkdirSync(dir, { recursive: true });
      const file = path.join(dir, 'SKILL.md');
      fs.writeFileSync(`${file}.tmp`, content);
      fs.renameSync(`${file}.tmp`, file);
      if (body.enabled !== undefined || body.workers !== undefined) this.patchSkill(name, body);
      return this.getSkill(name);
    },
    patchSkill(name, body) {
      skillDir(name);
      if (!isObj(body)) throw appError('bad_json');
      if (!scanSkills().some((s) => s.name === name)) return null;
      const c = load();
      const st = isObj(c.skills[name]) ? c.skills[name] : {};
      if (body.enabled !== undefined) st.enabled = body.enabled === true;
      if (body.workers !== undefined) st.workers = normWorkers(body.workers, knownWorkers());
      c.skills[name] = st;
      save(c);
      return this.getSkill(name);
    },
    deleteSkill(name) {
      const dir = skillDir(name);
      let st;
      try { st = fs.lstatSync(dir); } catch { return false; }
      // 软链进来的 Skill 只摘链接，不动链接指向的原目录
      if (st.isSymbolicLink()) fs.unlinkSync(dir);
      else fs.rmSync(dir, { recursive: true, force: true });
      const c = load();
      if (c.skills[name]) { delete c.skills[name]; save(c); }
      return true;
    },
    // ---- 记忆 ----
    memory() {
      const c = load();
      return { enabled: c.memoryEnabled, items: loadMem().items };
    },
    setMemoryEnabled(on) {
      const c = load();
      c.memoryEnabled = on === true;
      save(c);
      return c.memoryEnabled;
    },
    addMemory(text, source = '') {
      const t = typeof text === 'string' ? text.trim() : '';
      if (!t) throw appError('bad_memory', { reason: '内容不能为空' });
      if (t.length > MEMORY_MAX_TEXT) throw appError('bad_memory', { reason: `一条最多 ${MEMORY_MAX_TEXT} 字` });
      const m = loadMem();
      const norm = (s) => s.replace(/\s+/g, ' ').trim();
      const dup = m.items.find((x) => norm(x.text) === norm(t));
      if (dup) return { item: dup, duplicate: true };
      if (m.items.length >= MEMORY_MAX_ITEMS) throw appError('memory_full', { max: MEMORY_MAX_ITEMS });
      const now = Date.now();
      const item = { id: m.nextId, text: t, source: String(source || '').slice(0, 32), createdMs: now, updatedMs: now };
      m.items.push(item);
      m.nextId += 1;
      saveMem(m);
      return { item, duplicate: false };
    },
    updateMemory(id, text) {
      const t = typeof text === 'string' ? text.trim() : '';
      if (!t) throw appError('bad_memory', { reason: '内容不能为空' });
      if (t.length > MEMORY_MAX_TEXT) throw appError('bad_memory', { reason: `一条最多 ${MEMORY_MAX_TEXT} 字` });
      const m = loadMem();
      const it = m.items.find((x) => x.id === id);
      if (!it) return null;
      it.text = t;
      it.updatedMs = Date.now();
      saveMem(m);
      return it;
    },
    removeMemory(id) {
      const m = loadMem();
      const n = m.items.length;
      m.items = m.items.filter((x) => x.id !== id);
      if (m.items.length === n) return false;
      saveMem(m);
      return true;
    },
    // ---- 一轮要用的 ----
    /** {mcp:[{name,transport,command,args,env,cwd,url,headers}], note:{text,rev}} */
    forTurn(worker) {
      const c = load();
      const mcp = Object.entries(c.mcp).filter(([, e]) => applies(e, worker)).map(([name, e]) => ({
        name, transport: e.transport,
        ...(e.transport === 'stdio'
          ? { command: e.command, args: e.args || [], env: e.env || {}, ...(e.cwd ? { cwd: e.cwd } : {}) }
          : { url: e.url, headers: e.headers || {} }),
      }));
      return { mcp, note: note(worker) };
    },
  };
}

module.exports = { createCaps, parseFrontmatter, MCP_NAME, SKILL_NAME, MASK };
