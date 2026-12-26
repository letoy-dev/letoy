'use strict';
// 会话存储（单一事实源）：node:sqlite 同步 API，零 npm 依赖。
// 只放 workerd 私有的持久化细节；App/CLI 一律经 HTTP API 读写，不碰这个文件。
// session.id 是 letoy 自己的会话 id（UUID）；worker_session 才是 claude/codex
// 的 resume token，对外不透出（换 worker/换 CLI 不影响 App 侧会话身份）。
const { errorInfo } = require('./errors.cjs');
const fs = require('node:fs');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { DatabaseSync } = require('node:sqlite');
const { normalizeEntries } = require('./models.cjs');

// 目录 JSON ↔ 库列（providers.models 存 JSON 串，entries 形状见 models.cjs）
const entriesToJson = (entries) => JSON.stringify(normalizeEntries(entries || []));
const jsonToEntries = (s) => {
  if (!s) return [];
  try {
    const v = JSON.parse(s);
    return Array.isArray(v) ? v : [];
  } catch {
    return []; // 不该发生：落库前都过了 entriesToJson
  }
};
// messages.media 列 → 路径数组：老数据/单图是路径本身（/ 开头），多图是 JSON 数组（[ 开头）
// 导入/落库统一图片路径白名单：和 /chat 的校验同一条正则
const IMPORT_IMAGE = /^\/(media|tmp|root)\/[A-Za-z0-9._+-]+$/;
const safeImage = (x) => (typeof x === 'string' && IMPORT_IMAGE.test(x) ? x : null);
const mediaList = (s) => {
  if (!s) return [];
  if (s[0] !== '[') return [s];
  try {
    const v = JSON.parse(s);
    return Array.isArray(v) ? v.filter((p) => typeof p === 'string' && p) : [];
  } catch {
    return [];
  }
};

function openStore(dir) {
  fs.mkdirSync(dir, { recursive: true });
  const inflightFile = path.join(dir, 'inflight.json');
  let processes = [];
  const saveInflight = () => {
    fs.writeFileSync(inflightFile + '.tmp', JSON.stringify(processes));
    fs.renameSync(inflightFile + '.tmp', inflightFile);
  };
  const db = new DatabaseSync(path.join(dir, 'letoy.db'));
  db.exec(`
    PRAGMA journal_mode = WAL;
    PRAGMA busy_timeout = 5000;
    PRAGMA foreign_keys = ON;
    CREATE TABLE IF NOT EXISTS sessions (
      id TEXT PRIMARY KEY,
      worker TEXT NOT NULL,
      worker_session TEXT,
      title TEXT NOT NULL DEFAULT '',
      cwd TEXT,
      created_ms INTEGER NOT NULL,
      updated_ms INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS messages (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
      role TEXT NOT NULL CHECK (role IN ('user','assistant')),
      text TEXT NOT NULL,
      media TEXT,
      meta TEXT,
      steps TEXT,
      status TEXT,
      created_ms INTEGER NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_messages_role_created ON messages(role, created_ms);
    CREATE INDEX IF NOT EXISTS idx_messages_session_id ON messages(session_id, id);
    CREATE TABLE IF NOT EXISTS providers (
      id TEXT PRIMARY KEY,
      name TEXT NOT NULL,
      worker TEXT NOT NULL,
      base_url TEXT NOT NULL DEFAULT '',
      api_key TEXT NOT NULL DEFAULT '',
      model TEXT NOT NULL DEFAULT '',
      models TEXT NOT NULL DEFAULT '',
      effort TEXT NOT NULL DEFAULT '',
      models_fetched_at INTEGER NOT NULL DEFAULT 0,
      wire_api TEXT NOT NULL DEFAULT 'chat',
      active INTEGER NOT NULL DEFAULT 0,
      created_ms INTEGER NOT NULL,
      updated_ms INTEGER NOT NULL
    );
  `);
  // 概念统一（0.15.0）：「引擎」是实现时自造的词，全链改回架构文档的 Worker。
  // 老库列名旧叫 engine，幂等改名（SQLite 3.25+ RENAME COLUMN，CHECK 随之改写）。
  for (const t of ['sessions', 'providers']) {
    const cols = db.prepare(`PRAGMA table_info(${t})`).all().map((c) => c.name);
    if (cols.includes('engine') && !cols.includes('worker')) {
      db.exec(`ALTER TABLE ${t} RENAME COLUMN engine TO worker`);
    }
  }
  // Worker 可扩展（协议 10）：老库建表时把 worker 钉死成 CHECK IN ('claude','codex')，
  // 新增 Worker（dsh/gemini…）的会话和 Provider 会被约束拒收。合法性改由 API 层按
  // Worker 注册表校验；老表按 SQLite 官方「12 步改表」重建去掉 CHECK（幂等：只在
  // 建表语句里还有 CHECK 时跑一次）。
  for (const t of ['sessions', 'providers']) {
    const r = db.prepare("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?").get(t);
    if (!r || !/CHECK\s*\(\s*(worker|engine)\s+IN/i.test(r.sql)) continue;
    const cols = db.prepare(`PRAGMA table_info(${t})`).all().map((c) => c.name).join(', ');
    const sql = r.sql
      .replace(/CHECK\s*\(\s*(worker|engine)\s+IN\s*\([^)]*\)\s*\)/i, '')
      .replace(/^CREATE TABLE\s+("?)\w+\1/i, `CREATE TABLE ${t}_new`);
    db.exec('PRAGMA foreign_keys = OFF');
    try {
      db.exec('BEGIN');
      db.exec(sql);
      db.exec(`INSERT INTO ${t}_new (${cols}) SELECT ${cols} FROM ${t}`);
      db.exec(`DROP TABLE ${t}`);
      db.exec(`ALTER TABLE ${t}_new RENAME TO ${t}`);
      db.exec('COMMIT');
    } catch (e) {
      try { db.exec('ROLLBACK'); } catch {}
      throw e;
    } finally {
      db.exec('PRAGMA foreign_keys = ON');
    }
  }
  // codex CLI 新版移除了 wire_api="chat"（只认 responses，否则拒载 config），老库里
  // 落了 chat 的 codex Provider 启动即报错，幂等吸附成 responses（claude 不用该字段）。
  db.exec(`UPDATE providers SET wire_api = 'responses' WHERE worker = 'codex' AND wire_api = 'chat'`);
  // 每个 Worker 的持久选择：协议 10 时模型/强度全落这里；协议 11 起归属各 Provider
  // （providers.model/effort），这里只存「CLI 自身登录」态的选择（没配 Provider 时用）。
  db.exec(`
    CREATE TABLE IF NOT EXISTS worker_prefs (
      worker TEXT PRIMARY KEY,
      model TEXT NOT NULL DEFAULT '',
      effort TEXT NOT NULL DEFAULT '',
      updated_ms INTEGER NOT NULL
    );
  `);
  // 旧库补会话目录、消息终态与 Worker 权限，沿用幂等 ADD COLUMN 迁移。
  for (const [table, column, definition] of [
    ['sessions', 'cwd', 'TEXT'],
    ['messages', 'status', 'TEXT'],
    ['messages', 'steps', 'TEXT'],
    ['worker_prefs', 'permission_mode', "TEXT NOT NULL DEFAULT ''"],
  ]) {
    if (!db.prepare(`PRAGMA table_info(${table})`).all().some((c) => c.name === column)) {
      db.exec(`ALTER TABLE ${table} ADD COLUMN ${column} ${definition}`);
    }
  }
  // 老库补 providers 的 effort / models_fetched_at 列（协议 11），幂等
  {
    const cols = db.prepare('PRAGMA table_info(providers)').all().map((c) => c.name);
    if (!cols.includes('effort')) db.exec("ALTER TABLE providers ADD COLUMN effort TEXT NOT NULL DEFAULT ''");
    if (!cols.includes('models_fetched_at')) db.exec('ALTER TABLE providers ADD COLUMN models_fetched_at INTEGER NOT NULL DEFAULT 0');
  }
  // models 列升级（协议 11）：老值是逗号分隔的模型名（无强度），转成带 efforts 的
  // JSON entries。不以 '[' 开头才算老格式，转完自然幂等。
  for (const r of db.prepare('SELECT id, worker, models FROM providers').all()) {
    const s = String(r.models || '');
    if (s && !s.startsWith('[')) {
      db.prepare('UPDATE providers SET models = ?, updated_ms = ? WHERE id = ?')
        .run(entriesToJson(s.split(',')), Date.now(), r.id);
    }
  }
  // 选择迁移（协议 11，user_version 0→1 只跑一次）：协议 10 的模型/强度选择是
  // Worker 级（worker_prefs），搬进该 Worker 当前激活的 Provider（为空才搬，尊重
  // Provider 已有的选择）；没有激活 Provider 的留在原处（那就是 CLI 登录态的选择）。
  if (Number((db.prepare('PRAGMA user_version').get() || {}).user_version || 0) === 0) {
    const qAct = db.prepare('SELECT id FROM providers WHERE worker = ? AND active = 1 LIMIT 1');
    const upd = db.prepare('UPDATE providers SET model = ?, effort = ?, updated_ms = ? WHERE id = ? AND model = \'\' AND effort = \'\'');
    for (const p of db.prepare('SELECT worker, model, effort FROM worker_prefs').all()) {
      if (!p.model && !p.effort) continue;
      const act = qAct.get(p.worker);
      if (act) upd.run(p.model, p.effort, Date.now(), act.id);
    }
    db.exec('PRAGMA user_version = 1');
  }
  db.exec(`
    CREATE INDEX IF NOT EXISTS messages_session_idx ON messages(session_id, id);
    CREATE INDEX IF NOT EXISTS providers_worker_idx ON providers(worker, active);
    DROP INDEX IF EXISTS providers_engine_idx;
  `);
  // 老库补 media 列（0.10 媒体轮）：新库建表语句已带，ALTER 幂等只跑一次
  if (!db.prepare('PRAGMA table_info(messages)').all().some((c) => c.name === 'media')) {
    db.exec('ALTER TABLE messages ADD COLUMN media TEXT');
  }
  // 老库补 providers.models 列（0.11 模型目录轮），同上幂等
  if (!db.prepare('PRAGMA table_info(providers)').all().some((c) => c.name === 'models')) {
    db.exec("ALTER TABLE providers ADD COLUMN models TEXT NOT NULL DEFAULT ''");
  }
  // 老库补 messages.meta 列（0.13.2 轮）：assistant 行记本轮实际用的 Provider·模型
  // （JSON {name,model}）——「问模型是谁」会被 CLI 人设冒充，历史里也得有机械真相
  if (!db.prepare('PRAGMA table_info(messages)').all().some((c) => c.name === 'meta')) {
    db.exec('ALTER TABLE messages ADD COLUMN meta TEXT');
  }

  if (Number(db.prepare('PRAGMA user_version').get().user_version) < 2) {
    db.exec(`UPDATE messages SET status = 'error' WHERE role = 'assistant'
      AND (status IS NULL OR status = 'ok' OR status = 'stopped') AND meta LIKE '%"status":"interrupted"%';
      UPDATE worker_prefs SET permission_mode = 'full' WHERE worker = 'codex' AND permission_mode = 'acceptEdits';
      PRAGMA user_version = 2`);
  }

  const qSession = db.prepare(
    'SELECT id, worker, title, cwd, created_ms AS createdMs, updated_ms AS updatedMs FROM sessions WHERE id = ?',
  );
  const qCountSessions = db.prepare('SELECT COUNT(*) AS n FROM sessions');
  const qWorkerSession = db.prepare('SELECT worker_session FROM sessions WHERE id = ?');
  const insSession = db.prepare(
    'INSERT INTO sessions(id, worker, title, cwd, created_ms, updated_ms) VALUES (?, ?, ?, ?, ?, ?)',
  );
  const qMessages = db.prepare(
    `SELECT role, text, media, meta, steps, CASE WHEN role = 'assistant' THEN COALESCE(status, 'ok') ELSE NULL END AS status, created_ms AS createdMs FROM messages WHERE session_id = ? ORDER BY id`,
  );
  const statusRequired = db.prepare('PRAGMA table_info(messages)').all().find((c) => c.name === 'status').notnull;
  const insMessage = db.prepare(
    'INSERT INTO messages(session_id, role, text, media, meta, steps, status, created_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
  );
  // 每条消息落库都推会话 updated_ms：App 靠它判断「别的客户端（adb 进的 letoy CLI、
  // 内嵌终端 TUI）写过这个会话」——原来只有轮末 finish 推，用户那条要等整轮答完、
  // 出错/打断的轮连轮末也不推，App 要切一次会话才看得到
  const touchSession = db.prepare('UPDATE sessions SET updated_ms = ? WHERE id = ?');
  const updWorkerSession = db.prepare('UPDATE sessions SET worker_session = ?, updated_ms = ? WHERE id = ?');
  const updTitle = db.prepare('UPDATE sessions SET title = ?, updated_ms = ? WHERE id = ? AND title = \'\'');
  const delSession = db.prepare('DELETE FROM sessions WHERE id = ?');
  const qProviders = db.prepare(
    `SELECT id, name, worker, base_url AS baseUrl, api_key, model, models, effort,
       models_fetched_at AS modelsFetchedAt, wire_api AS wireApi,
       active, created_ms AS createdMs, updated_ms AS updatedMs
     FROM providers ORDER BY worker, created_ms`,
  );
  const qProvider = db.prepare('SELECT id FROM providers WHERE id = ?');
  const qProviderFull = db.prepare(
    `SELECT id, name, worker, base_url AS baseUrl, api_key, model, models, effort,
       models_fetched_at AS modelsFetchedAt, wire_api AS wireApi,
       active, created_ms AS createdMs, updated_ms AS updatedMs
     FROM providers WHERE id = ?`,
  );
  const qActive = db.prepare(
    `SELECT id, name, worker, base_url AS baseUrl, api_key, model, models, effort, wire_api AS wireApi
     FROM providers WHERE worker = ? AND active = 1`,
  );
  const insProvider = db.prepare(
    `INSERT INTO providers(id, name, worker, base_url, api_key, model, models, effort, wire_api, active, created_ms, updated_ms)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
  );
  const updProvider = db.prepare(
    `UPDATE providers SET name = ?, base_url = ?, api_key = ?, model = ?, models = ?, effort = ?,
       wire_api = ?, updated_ms = ? WHERE id = ?`,
  );
  const updProviderModels = db.prepare(
    'UPDATE providers SET models = ?, models_fetched_at = ?, model = ?, updated_ms = ? WHERE id = ?',
  );
  const deactivateWorker = db.prepare('UPDATE providers SET active = 0, updated_ms = ? WHERE worker = ? AND active = 1');
  const activateOne = db.prepare('UPDATE providers SET active = 1, updated_ms = ? WHERE id = ?');
  const deactivateOne = db.prepare('UPDATE providers SET active = 0, updated_ms = ? WHERE id = ?');
  const delProvider = db.prepare('DELETE FROM providers WHERE id = ?');
  const qActiveId = db.prepare('SELECT id FROM providers WHERE worker = ? AND active = 1');
  const activeIdOf = (worker) => (qActiveId.get(worker) || {}).id || null;
  const qPrefs = db.prepare('SELECT model, effort FROM worker_prefs WHERE worker = ?');
  const upPrefs = db.prepare(
    `INSERT INTO worker_prefs(worker, model, effort, updated_ms) VALUES (?, ?, ?, ?)
     ON CONFLICT(worker) DO UPDATE SET model = excluded.model, effort = excluded.effort, updated_ms = excluded.updated_ms`,
  );

  const row = (r) => ({
    ...r,
    cwd: r.cwd || process.env.HOME || '/root',
    messages: Number(r.messages || 0),
    createdMs: Number(r.createdMs),
    updatedMs: Number(r.updatedMs),
  });

  // Provider 对外视图：api_key 永不出库，只给尾 4 位提示（同 worker_session 的口径）
  const providerPublic = (r) => ({
    id: r.id,
    name: r.name,
    worker: r.worker,
    baseUrl: r.baseUrl || '',
    model: r.model || '',
    // 模型目录（协议 11 起结构化）：[{id,name,efforts[],defaultEffort}]，随端点拉取
    models: jsonToEntries(r.models),
    effort: r.effort || '',
    modelsFetchedAt: Number(r.modelsFetchedAt || 0),
    wireApi: r.wireApi || 'chat',
    active: !!r.active,
    keyHint: r.api_key ? `••••${r.api_key.slice(-4)}` : '',
    createdMs: Number(r.createdMs),
    updatedMs: Number(r.updatedMs),
  });
  // 内部视图：给 adapter 拼 env/args 用（带明文 key，不进任何 API 响应）；
  // models/effort 给身份解析与强度档位判定用
  const providerFull = (r) => r && {
    id: r.id, name: r.name, worker: r.worker,
    baseUrl: r.baseUrl || '', apiKey: r.api_key || '',
    model: r.model || '', effort: r.effort || '',
    models: jsonToEntries(r.models), wireApi: r.wireApi || 'chat',
  };

  return {
    /** 服务启动先清残留进程组，再给没有回复的用户消息补中断状态；重复调用不重复补。 */
    reconcileInflight() {
      try {
        const parsed = JSON.parse(fs.readFileSync(inflightFile, 'utf8'));
        processes = Array.isArray(parsed) ? parsed : [];
      } catch (e) {
        if (e.code !== 'ENOENT') console.warn(`reconcileInflight: ignore corrupt inflight.json (${e.message})`);
        processes = [];
      }
      for (const item of processes) {
        const pgid = item && item.pgid;
        if (!Number.isSafeInteger(pgid) || pgid <= 1 || pgid === process.pid) continue;
        try { process.kill(-pgid, 'SIGKILL'); }
        catch (e) { if (e.code !== 'ESRCH' && e.code !== 'EPERM') throw e; }
      }
      processes = [];
      saveInflight();
      const pending = db.prepare(`SELECT session_id AS id FROM messages
        WHERE id IN (SELECT MAX(id) FROM messages GROUP BY session_id) AND role = 'user'`).all();
      for (const { id } of pending) {
        this.append(id, 'assistant', errorInfo('runtime_restart').message, null,
          JSON.stringify({ status: 'interrupted', reason: 'runtime_restart', errorCode: 'runtime_restart', errorAt: 0 }), { status: 'error' });
        this.finish(id, null, '');
      }
    },
    trackProcess(session, pgid) {
      if (!Number.isSafeInteger(pgid) || pgid <= 1) return;
      processes.push({ session, pgid });
      saveInflight();
    },
    clearProcesses(session) {
      processes = processes.filter((p) => p.session !== session);
      saveInflight();
    },
    /** 分页列表（旧 LIMIT 100 让 100 名外的会话无界面入口）：
     *  [limit]/[offset] 由 API 层收口；total 给客户端判断要不要翻页。 */
    list(worker, limit = 100, offset = 0, cwd = null) {
      return db.prepare(`SELECT id, worker, title, cwd, created_ms AS createdMs, updated_ms AS updatedMs,
        (SELECT COUNT(*) FROM messages WHERE session_id = sessions.id) AS messages FROM sessions
        WHERE (? IS NULL OR worker = ?) AND (? IS NULL OR COALESCE(cwd, ?) = ?)
        ORDER BY updated_ms DESC, id LIMIT ? OFFSET ?`)
        .all(worker, worker, cwd, process.env.HOME || '/root', cwd, limit, offset).map(row);
    },
    count(worker, cwd = null) {
      return Number(db.prepare(`SELECT COUNT(*) AS n FROM sessions WHERE (? IS NULL OR worker = ?)
        AND (? IS NULL OR COALESCE(cwd, ?) = ?)`)
        .get(worker, worker, cwd, process.env.HOME || '/root', cwd).n);
    },
    projects() {
      return db.prepare(`SELECT COALESCE(cwd, ?) AS path, COUNT(*) AS sessions, MAX(updated_ms) AS updatedMs
        FROM sessions GROUP BY COALESCE(cwd, ?)`)
        .all(process.env.HOME || '/root', process.env.HOME || '/root');
    },
    /** /health 上报用：会话总数 + db 主文件字节数（WAL 另算，量级够了） */
    /** 余量「查不到」时的本机统计（协议 14）：since 起这个来源的 assistant 行 meta.tokens 合计。
     *  {providerId} = 走某 Provider 的轮；{worker} = 该 Worker CLI 登录的轮。
     *  meta.tokens 是协议 14 起才记的，之前的轮不算（只是参考数）。 */
    tokenStats({ providerId = null, worker = null, since = 0 } = {}) {
      const where = providerId ? "json_extract(m.meta, '$.providerId') = ?"
        : "s.worker = ? AND json_extract(m.meta, '$.auth') = 'login'";
      const r = db.prepare(`SELECT COUNT(*) AS turns,
          COALESCE(SUM(json_extract(m.meta, '$.tokens.in')), 0) + COALESCE(SUM(json_extract(m.meta, '$.tokens.out')), 0) AS tokens
        FROM messages m JOIN sessions s ON s.id = m.session_id
        WHERE m.role = 'assistant' AND m.created_ms >= ? AND m.meta IS NOT NULL AND json_valid(m.meta)
          AND json_extract(m.meta, '$.tokens') IS NOT NULL AND ${where}`)
        .get(since, providerId || worker);
      return { tokens: Number(r.tokens || 0), turns: Number(r.turns || 0) };
    },
    stats() {
      const n = Number(qCountSessions.get().n);
      let dbBytes = 0;
      try { dbBytes = fs.statSync(path.join(dir, 'letoy.db')).size; } catch {}
      return { sessions: n, dbBytes };
    },
    get(id) {
      const r = qSession.get(id);
      return r ? row(r) : null;
    },
    /** resume token 只给 workerd 内部用，不进任何 API 响应 */
    workerSession(id) {
      const r = qWorkerSession.get(id);
      return r ? r.worker_session : null;
    },
    create(worker, cwd = null) {
      const id = randomUUID();
      const now = Date.now();
      insSession.run(id, worker, '', cwd || process.env.HOME || '/root', now, now);
      return this.get(id);
    },
    /** 导入：新 id，不覆盖现有会话；worker_session 丢弃（跨环境不可用） */
    importSession({ worker, title = '', cwd = null, createdMs = Date.now(), updatedMs = Date.now(), messages = [] }) {
      const id = randomUUID();
      const now = Date.now();
      const created = Number.isFinite(createdMs) && createdMs > 0 ? createdMs : now;
      const updated = Number.isFinite(updatedMs) && updatedMs > 0 ? updatedMs : created;
      // 导入路径必须是存在的绝对目录，否则回退主目录（跨环境路径通常不存在）
      const home = process.env.HOME || '/root';
      let dir = (typeof cwd === 'string' && path.isAbsolute(cwd)) ? cwd : home;
      try {
        dir = fs.statSync(dir).isDirectory() ? fs.realpathSync(dir) : home;
      } catch { dir = home; }
      const list = Array.isArray(messages) ? messages : [];
      db.exec('BEGIN');
      try {
        insSession.run(id, worker, String(title || '').slice(0, 80), dir, created, updated);
        for (const m of list) {
          if (!m || (m.role !== 'user' && m.role !== 'assistant') || typeof m.text !== 'string') continue;
          const imgs = Array.isArray(m.images) ? m.images.map(safeImage).filter(Boolean) : [];
          const media = imgs.length ? (imgs.length === 1 ? imgs[0] : JSON.stringify(imgs))
            : safeImage(m.media);
          const meta = m.meta ? (typeof m.meta === 'string' ? m.meta : JSON.stringify(m.meta)) : null;
          const steps = m.role === 'assistant' && Array.isArray(m.steps) && m.steps.length ? JSON.stringify(m.steps) : null;
          const status = ['ok', 'error', 'stopped'].includes(m.status) ? m.status : 'ok';
          insMessage.run(id, m.role, m.text, media, meta, steps,
            m.role === 'assistant' ? status : (statusRequired ? 'ok' : null),
            Number.isFinite(m.createdMs) && m.createdMs > 0 ? m.createdMs : now);
        }
        db.exec('COMMIT');
      } catch (e) {
        try { db.exec('ROLLBACK'); } catch {}
        throw e;
      }
      return this.get(id);
    },
    messages(id) {
      return qMessages.all(id).map((m) => {
        const { steps, ...rest } = m;
        let parsed;
        try { parsed = JSON.parse(steps); } catch {}
        // media 列（协议 15）：一张图存路径本身，多张存 JSON 数组。对外 images 给全量，
        // media 仍给第一张——老客户端（只认单图）照常显示首图
        const images = mediaList(m.media);
        return { ...rest, media: images[0] || null, ...(images.length ? { images } : {}),
          ...(m.role === 'assistant' && Array.isArray(parsed) ? { steps: parsed } : {}), createdMs: Number(m.createdMs) };
      });
    },
    /** media：单个 guest 路径、路径数组（多图，协议 15）或 null */
    append(id, role, text, media = null, meta = null, extra = {}) {
      const now = Date.now();
      if (Array.isArray(media)) media = media.length === 0 ? null : media.length === 1 ? media[0] : JSON.stringify(media);
      insMessage.run(id, role, text, media, meta,
        role === 'assistant' && extra.steps && extra.steps.length ? JSON.stringify(extra.steps) : null,
        role === 'assistant' ? extra.status || 'ok' : statusRequired ? 'ok' : null, now);
      touchSession.run(now, id);
    },
    resetCwd(id, cwd) {
      db.prepare('UPDATE sessions SET cwd = ?, worker_session = NULL, updated_ms = ? WHERE id = ?')
        .run(cwd, Date.now(), id);
    },
    rename(id, title) {
      db.prepare('UPDATE sessions SET title = ?, updated_ms = ? WHERE id = ?').run(title, Date.now(), id);
      return this.get(id);
    },
    permissionMode(worker) {
      return db.prepare('SELECT permission_mode FROM worker_prefs WHERE worker = ?').get(worker)?.permission_mode || 'full';
    },
    setPermissionMode(worker, mode) {
      db.prepare(`INSERT INTO worker_prefs(worker, permission_mode, updated_ms) VALUES (?, ?, ?)
        ON CONFLICT(worker) DO UPDATE SET permission_mode = excluded.permission_mode, updated_ms = excluded.updated_ms`)
        .run(worker, mode, Date.now());
    },
    // 一轮结束才写 worker_session：首轮从 adapter 返回值拿，之后 resume 成功照常回写
    finish(id, workerSession, title) {
      const now = Date.now();
      if (workerSession) updWorkerSession.run(workerSession, now, id);
      if (title) updTitle.run(title.slice(0, 40), now, id);
    },
    delete(id) {
      delSession.run(id);
    },
    /** 列全部 Provider（key 脱敏）；Worker激活态随行返回 */
    listProviders() {
      return qProviders.all().map(providerPublic);
    },
    /** adapter 用：该Worker当前激活的 Provider（含明文 key），无则 null（走 CLI 自身登录） */
    activeProvider(worker) {
      return providerFull(qActive.get(worker));
    },
    providerById(id) {
      return providerFull(qProviders.all().find((p) => p.id === id));
    },
    createProvider(p) {
      const id = randomUUID();
      const now = Date.now();
      db.exec('BEGIN');
      try {
        insProvider.run(
          id, p.name, p.worker, p.baseUrl || '', p.apiKey || '', p.model || '',
          entriesToJson(p.models), p.effort || '', p.wireApi || 'chat', 0, now, now,
        );
        // 该Worker还没有激活的 Provider 时，新建的顺手顶上（App 侧可再切换）
        if (p.activate === true) deactivateWorker.run(now, p.worker);
        if (p.activate === true || !qActive.get(p.worker)) activateOne.run(now, id);
        db.exec('COMMIT');
      } catch (e) { db.exec('ROLLBACK'); throw e; }
      return id;
    },
    /** apiKey 传 undefined=保持不变、null=清空、字符串=替换；model/models/effort 传
     *  undefined=保留（编辑 Provider 别的字段不该刷掉拉好的目录）；其余整行覆盖 */
    updateProvider(id, fields) {
      const cur = qProviderFull.get(id);
      if (!cur) return null;
      const apiKey = fields.apiKey === undefined ? cur.api_key : (fields.apiKey || '');
      updProvider.run(
        fields.name, fields.baseUrl || '', apiKey,
        fields.model === undefined ? cur.model : (fields.model || ''),
        fields.models === undefined ? cur.models : entriesToJson(fields.models),
        fields.effort === undefined ? cur.effort : (fields.effort || ''),
        fields.wireApi || 'chat', Date.now(), id,
      );
      return true;
    },
    /** 拉取到的模型目录整表替换（协议 11）：记拉取时间；原选中的模型不在新目录时
     *  回默认档（''=端点默认，不猜第一个——目录顺序各家没有语义）。 */
    setProviderModels(id, entries) {
      const cur = qProviderFull.get(id);
      if (!cur) return null;
      const next = normalizeEntries(entries);
      const model = next.some((m) => m.id === cur.model) ? cur.model : '';
      updProviderModels.run(JSON.stringify(next), Date.now(), model, Date.now(), id);
      return true;
    },
    /** 拉清单要的明文认证（api 层专用，不进任何响应） */
    providerAuth(id) {
      const cur = qProviderFull.get(id);
      return cur ? { worker: cur.worker, baseUrl: cur.baseUrl, apiKey: cur.api_key || '' } : null;
    },
    activateProvider(id) {
      const cur = qProviderFull.get(id);
      if (!cur) return null;
      const now = Date.now();
      deactivateWorker.run(now, cur.worker); // 一个Worker同时只有一条激活（v3：一 Provider=一认证）
      activateOne.run(now, id);
      // 模型/强度跟着 Provider 走（协议 11）：切换即换到那家自己的选择，无需清理
      return true;
    },
    deactivateProvider(id) {
      const cur = qProviderFull.get(id);
      if (!cur) return null;
      deactivateOne.run(Date.now(), id);
      if (cur.active) {
        const next = qProviders.all().find((p) => p.worker === cur.worker && p.id !== id);
        if (next) activateOne.run(Date.now(), next.id);
      }
      return true;
    },
    /** 该 Worker 改走 CLI 自身登录（一条都不激活） */
    deactivateWorker(worker) {
      deactivateWorker.run(Date.now(), worker);
      return true;
    },
    deleteProvider(id) {
      const cur = qProviderFull.get(id);
      if (!cur) return null;
      delProvider.run(id);
      if (cur.active) {
        const next = qProviders.all().find((p) => p.worker === cur.worker);
        if (next) activateOne.run(Date.now(), next.id);
      }
      return true;
    },
    /** 该 Worker 的激活 Provider id（null = CLI 自身登录） */
    activeProviderId(worker) {
      return activeIdOf(worker);
    },
    /** 该 Worker 持久的模型/强度选择（'' = 默认档）。协议 11 起归属各 Provider：
     *  配了 Provider 读激活那条的 model/effort（每家记得自己的选择），没配读
     *  worker_prefs（CLI 自身登录态）。对外形状不变，客户端无感。 */
    selection(worker) {
      const act = qActive.get(worker);
      if (act) return { model: act.model || '', effort: act.effort || '' };
      const r = qPrefs.get(worker);
      return { model: (r && r.model) || '', effort: (r && r.effort) || '' };
    },
    /** CLI 自身登录（内置 Provider）自己的模型/强度：存在 worker_prefs，和激活的 API Provider 各记各的。 */
    loginSelection(worker) {
      const r = qPrefs.get(worker);
      return { model: (r && r.model) || '', effort: (r && r.effort) || '' };
    },
    /** 改模型/强度：undefined = 不动该项，'' / null = 回默认档。落点同 selection()。 */
    setSelection(worker, { model, effort } = {}) {
      const cur = this.selection(worker);
      const next = {
        model: model === undefined ? cur.model : (model || ''),
        effort: effort === undefined ? cur.effort : (effort || ''),
      };
      const act = qActive.get(worker);
      if (act) {
        updProvider.run(act.name, act.baseUrl, act.api_key, next.model, act.models,
          next.effort, act.wireApi, Date.now(), act.id);
      } else {
        upPrefs.run(worker, next.model, next.effort, Date.now());
      }
      return this.selection(worker);
    },
    close() { db.close(); },
  };
}

module.exports = { openStore };
