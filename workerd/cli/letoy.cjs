#!/opt/node/bin/node
'use strict';
// letoy-cli（workerd 第三客户端）。跑在 rootfs 里（ssh 登录后或 proot shell），
// 走同一 UDS API：会话/Provider/四层选择都在 workerd SQLite，App 和 CLI 看到同一个世界。
// 「接管」= 会话级：谁都能续任何会话（历史在库），同会话并发轮被 workerd 409 挡住。
//
// 用法见 USAGE。协议 10 起有哪些 Worker 由 GET /workers 说了算，这里不再硬编码。
const http = require('node:http');
const { ERRORS, connText } = require('./lib/api.cjs');

const SOCK = process.env.LETOY_SOCK || '/sockets/workerd.sock';

const USAGE = [
  '用法：letoy                       TUI 交互（Worker/会话/Provider/模型/强度，和 App 实时同步）',
  '      letoy -m "msg" [选项]       单轮，只往 stdout 打最终回复（脚本友好）',
  '          -m -                    从 stdin 读消息',
  '          -n                      开新会话（默认）',
  '          --continue              续该 Worker 最新的会话',
  '          -s <id>                 续指定会话（可用 letoy sessions 列出的 8 位前缀；Worker 自动跟会话走）',
  '          -w <worker>             指定 Worker（letoy workers 看有哪些；默认第一个）',
  '          --model <名>            仅本轮临时换模型（不改 App/TUI 共用的选择）',
  '          --effort <档>           仅本轮临时换思考强度',
  '          --cwd <dir>            会话工作目录（绝对路径，默认当前目录）',
  '      letoy sessions [-w <worker>]  列会话',
  '      letoy show <id>             打印会话完整历史（JSON）',
  '      letoy rm <id>               删除会话',
  '      letoy stop [-s <id>]        停止指定会话（默认该 Worker 最新的会话）',
  '      letoy workers               列各 Worker 当前的 Provider / 模型 / 强度（和 App 共用）',
  '      letoy providers             列 Provider（● 为该 Worker 正在用的）',
  '',
  '  共享记忆（所有 Worker 共用，App「设置 → 能力」可管理）：',
  '      letoy memory [list]         列出记忆（[编号] 内容）',
  '      letoy memory add "内容"     记一条（- 从 stdin 读；同样内容不重复记）',
  '      letoy memory edit <编号> "新内容"',
  '      letoy memory rm <编号>...   删除',
  '  MCP 服务器（对所有 Worker 生效，下一轮起用）：',
  '      letoy mcp [list]',
  '      letoy mcp add <名> [-w <worker>]... -- <命令> [参数...]   本地 stdio 服务器（-e K=V 设环境变量）',
  '      letoy mcp add <名> [-w <worker>]... --url <地址> [-H "K: V"]...   远程 HTTP 服务器',
  '      letoy mcp on|off|rm <名>',
  '  Skills（库在 ~/.letoy/skills/<名>/SKILL.md）：',
  '      letoy skills [list]         列出',
  '      letoy skills on|off|rm <名>',
].join('\n');

/** 连接级错误统一翻译（UDS 不在 = workerd 没跑），别把 `connect ENOENT …` 甩给用户 */
function connErr(e) {
  return new Error(connText(e));
}

function req(method, path, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const r = http.request(
      {
        socketPath: SOCK, method, path,
        headers: payload
          ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) }
          : {},
      },
      (res) => {
        let raw = '';
        res.setEncoding('utf8');
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve({ code: res.statusCode, raw }));
        res.on('error', (e) => reject(connErr(e)));
      },
    );
    r.on('error', (e) => reject(connErr(e)));
    r.setTimeout(300000, () => r.destroy(new Error('超时（5 分钟无响应）')));
    r.end(payload);
  });
}

/** 非 200 响应 → 一句人话（带上 workerd 的错误码对照） */
function httpError(code, raw) {
  let err = '', msg = '';
  try {
    const j = JSON.parse(raw);
    err = j.error || '';
    msg = j.message || '';
  } catch {}
  if (msg) return new Error(err && !msg.includes(err) ? `${msg}（${err}）` : msg);
  return new Error(err ? (ERRORS[err] ? `${ERRORS[err]}（${err}）` : err) : `HTTP ${code}: ${String(raw).trim() || '（无详情）'}`);
}

/** POST /chat 的 ndjson 流；onLine 逐行回调，结束返回全部行 */
function chatStream(body, onLine) {
  return new Promise((resolve, reject) => {
    const payload = JSON.stringify(body);
    const r = http.request(
      { socketPath: SOCK, method: 'POST', path: '/chat', headers: { 'Content-Length': Buffer.byteLength(payload) } },
      (res) => {
        res.setEncoding('utf8'); // 中文被 chunk 截在半截时不能逐块 toString 出乱码
        if (res.statusCode !== 200) {
          let raw = '';
          res.on('data', (d) => { raw += d; });
          res.on('end', () => reject(httpError(res.statusCode, raw)));
          return;
        }
        let buf = '';
        const lines = [];
        res.on('data', (d) => {
          buf += d;
          let i;
          while ((i = buf.indexOf('\n')) >= 0) {
            const line = buf.slice(0, i).trim();
            buf = buf.slice(i + 1);
            if (!line) continue;
            lines.push(line);
            // 回调抛错（如未登录）要转成 rejection：事件 handler 里冒出去
            // 会变 uncaughtException，main().catch 接不到、用户看到裸堆栈
            try { onLine && onLine(line); }
            catch (e) { r.destroy(); reject(e); return; }
          }
        });
        res.on('end', () => resolve(lines));
        // 半路断流：原来没挂 error 监听，socket 重置直接裸堆栈崩掉
        res.on('error', (e) => reject(connErr(e)));
      },
    );
    r.on('error', (e) => reject(connErr(e)));
    r.end(payload);
  });
}

async function getJson(path) {
  const r = await req('GET', path);
  if (r.code !== 200) throw httpError(r.code, r.raw);
  try { return JSON.parse(r.raw); } catch { throw new Error(`坏响应 HTTP ${r.code}`); }
}

async function listWorkers() {
  return (await getJson('/workers')).workers || [];
}

/** 校验 Worker 名；未知的报出可选项（原来写死 claude/codex，服务端加了 Worker 这里也不认） */
async function checkWorker(id, workers) {
  const ws = workers || await listWorkers();
  if (!ws.some((w) => w.id === id)) {
    throw new Error(`未知 Worker：${id}（可选：${ws.map((w) => w.id).join('、') || '无'}）`);
  }
  return ws;
}

async function listSessions(worker, limit = 100) {
  return getJson(`/sessions?worker=${encodeURIComponent(worker)}&limit=${limit}`);
}

/** 全量拉某 Worker 的会话（分页） */
async function allSessions(worker) {
  const all = [];
  for (let offset = 0; ;) {
    const r = await getJson(`/sessions?worker=${encodeURIComponent(worker)}&limit=500&offset=${offset}`);
    const page = r.sessions || [];
    all.push(...page);
    offset += page.length;
    if (!page.length || offset >= (r.total != null ? r.total : all.length)) break;
  }
  return all;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * -s 的值 → {id, worker}。`letoy sessions` 只打 8 位前缀，原来 -s 必须给完整 uuid，
 * 列出来的 id 照抄回去一律 404；会话属于 codex 而没写 -w 时又 409 worker_mismatch。
 * 现在：完整 id 直接查会话拿 Worker；前缀在（指定的或全部）Worker 的会话里唯一匹配。
 */
async function resolveSession(ref, worker) {
  if (UUID.test(ref)) {
    const r = await req('GET', `/sessions/${ref.toLowerCase()}`);
    if (r.code === 404) throw new Error(`找不到会话 ${ref}（可能已在另一边删除）`);
    if (r.code !== 200) throw httpError(r.code, r.raw);
    const s = JSON.parse(r.raw).session;
    return { id: s.id, worker: s.worker };
  }
  if (!/^[0-9a-f-]{4,}$/i.test(ref)) throw new Error(`会话 id 不对：${ref}（至少 4 位，letoy sessions 里那列）`);
  const ws = worker ? [worker] : (await listWorkers()).map((w) => w.id);
  const hits = [];
  for (const w of ws) {
    for (const s of await allSessions(w)) if (s.id.startsWith(ref.toLowerCase())) hits.push({ id: s.id, worker: w, title: s.title });
  }
  if (!hits.length) throw new Error(`找不到会话 ${ref}`);
  if (hits.length > 1) {
    throw new Error(`前缀 ${ref} 匹配到 ${hits.length} 个会话，多给几位：\n` +
      hits.slice(0, 5).map((h) => `  ${h.id}  [${h.worker}]  ${h.title || '（未命名）'}`).join('\n'));
  }
  return hits[0];
}

/** 本地时间 MM-DD HH:mm（原来用 toISOString 打的是 UTC，国内看差 8 小时） */
function localStamp(ms) {
  const d = new Date(ms);
  const p = (n) => String(n).padStart(2, '0');
  return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

function printSessions(r) {
  const ss = r.sessions || [];
  if (!ss.length) return console.log('（还没有会话）');
  for (const s of ss) {
    console.log(`${s.id.slice(0, 8)}  ${localStamp(s.updatedMs)}  [${s.messages}条]  ${s.title || '（未命名）'}`);
  }
  if (r.total != null && r.total > ss.length) console.log(`… 共 ${r.total} 个，只列了最近 ${ss.length} 个`);
}

/** 运行时 / effective →「家 · 模型 · 强度」 */
function runtimeText(rt) {
  if (!rt) return '';
  return [
    rt.auth === 'login' ? 'CLI 登录' : rt.name || 'Provider',
    rt.model || '默认模型',
    rt.effort ? '强度 ' + rt.effort : null,
  ].filter(Boolean).join(' · ');
}

function printWorkers(ws) {
  if (!ws.length) return console.log('（workerd 没登记任何 Worker）');
  ws.forEach((w, i) => {
    if (i) console.log('');
    const sel = w.selection || {};
    const p = w.provider;
    const loginText = `CLI 自身登录（${w.loginCmd || w.id}）`;
    console.log(`${w.id}  ${w.label || ''}`);
    console.log(`  Provider  ${p && p.kind !== 'login' ? p.name : loginText}`);
    console.log(`  模型      ${sel.model || '默认（端点/CLI 决定）'}`);
    // 可选档按「选中模型」优先（目录带 efforts），无 Provider 时回落内置 worker.models，再回落 Worker 兜底档
    const catalog = (p && Array.isArray(p.models) ? p.models : w.models) || [];
    const entry = catalog.find((m) => m && m.id === sel.model) || null;
    const efforts = entry && entry.efforts && entry.efforts.length ? entry.efforts : (w.efforts || []);
    if (efforts.length) console.log(`  强度      ${sel.effort || '默认'}（可选 ${efforts.join(' / ')}）`);
    console.log(`  实际      ${runtimeText(w.effective)}`);
  });
}

async function printProviders() {
  const [ps, ws] = await Promise.all([getJson('/providers').then((r) => r.providers || []), listWorkers()]);
  // 按 Worker 分组，并把「没激活任何一家 = 走 CLI 自身登录」显式列出来
  const ids = [...new Set([...ws.map((w) => w.id), ...ps.map((p) => p.worker)])];
  ids.forEach((id, i) => {
    if (i) console.log('');
    const w = ws.find((x) => x.id === id);
    const mine = ps.filter((p) => p.worker === id);
    console.log(`${id}${w && w.label ? '  ' + w.label : ''}`);
    console.log(`  ${mine.some((p) => p.active) ? '○' : '●'} CLI 自身登录${w && w.loginCmd ? `（${w.loginCmd}）` : ''}`);
    for (const p of mine) {
      const ids = (p.models || []).map((m) => m && m.id).filter(Boolean);
      const models = ids.filter((m) => m !== p.model);
      const fetched = p.modelsFetchedAt ? localStamp(p.modelsFetchedAt) : '';
      console.log(`  ${p.active ? '●' : '○'} ${p.name}  ${p.baseUrl}  ${p.model || '（默认模型）'}${models.length ? ` +${models.length} 个模型` : ''}  key ${p.keyHint || '—'}${fetched ? `  目录 ${fetched} 拉取` : ''}`);
    }
  });
}

/** 一轮对话：只认归一化的 letoy/text 取回复（协议 10，不再按 Worker 解析各家事件）。
 *  返回 {text, costUsd, durationMs, session, runtime} */
async function round(body) {
  let text = '';
  let meta = null;
  let stopped = false;
  let session;
  let stopPromise;
  const onSigint = () => {
    if (stopPromise) return;
    stopPromise = (async () => {
      try {
        const r = await req('POST', '/stop', { session });
        if (r.code !== 200) throw httpError(r.code, r.raw);
      } catch (e) { console.error(`⚠ 停止失败：${e.message}`); }
      finally { process.exit(130); }
    })();
  };
  try {
    await chatStream(body, (line) => {
      let e;
      try { e = JSON.parse(line); } catch { return; }
      if (e.type !== 'letoy') { process.stderr.write(line + '\n'); return; }
      if (e.event === 'start' && e.session) {
        session = e.session;
        process.removeListener('SIGINT', onSigint);
        process.on('SIGINT', onSigint);
        process.stderr.write(`会话 ${session}\n`);
      } else if (e.event === 'text') text = typeof e.text === 'string' ? e.text : text;
      else if (e.event === 'step' && e.step && e.step.status !== 'running') process.stderr.write(`[step] ${e.step.status === 'ok' ? '✓' : '✕'} ${e.step.title}\n`);
      else if (e.event === 'done') meta = e;
      else if (e.event === 'stopped') stopped = true;
      else if (e.event === 'status') process.stderr.write(`[${e.phase}] ${Math.round((e.elapsedMs || 0) / 1000)}s\n`);
      else if (e.event === 'context-reset') process.stderr.write('⚠ 续聊被新后端拒收，已丢上下文重新开始\n');
      else if (e.event === 'error') throw new Error(e.error);
    });
  } finally {
    if (stopPromise) await stopPromise;
    process.removeListener('SIGINT', onSigint);
  }
  // 别的客户端 /stop 了这一轮：原来报「流断了：没收到 done」，看不出是被打断
  if (stopped) throw new Error('这一轮被打断了（另一边按了停止）');
  if (!meta) throw new Error('流断了：没收到 done 事件（workerd 可能重启了）');
  return { text, session: meta.session, costUsd: meta.costUsd, durationMs: meta.durationMs, runtime: meta.runtime };
}

/**
 * 参数解析：未知参数、缺值都报错。原来逐个 if 匹配，认不出的静默跳过
 * （`letoy -m hi -e codex` 照样发给 claude），缺值的 `-m` 报成「未知参数：-m」。
 */
function parseArgs(argv, spec) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const def = spec[a];
    if (!def) throw new Error(`未知参数：${a}（letoy help 看用法）`);
    if (def.flag) { out[def.key] = true; continue; }
    if (i + 1 >= argv.length) throw new Error(`${a} 后面缺${def.what}`);
    out[def.key] = argv[++i];
  }
  return out;
}

/** 能力/记忆接口：非 200 优先用 workerd 给的人话 message */
async function capsReq(method, path, body) {
  const r = await req(method, path, body);
  let data = null;
  try { data = JSON.parse(r.raw); } catch {}
  if (r.code !== 200) throw new Error((data && data.message) || `HTTP ${r.code}: ${String(r.raw).trim()}`);
  return data || {};
}

const fmtDate = (ms) => (ms ? new Date(ms).toISOString().slice(0, 10) : '');

async function memoryCmd(args) {
  const sub = args[0] || 'list';
  if (sub === 'list' || sub === 'ls') {
    const m = await capsReq('GET', '/memory');
    if (!m.enabled) console.log('（共享记忆已在 App 里关闭：仍可增删，但不会注入给 Worker）');
    if (!m.items.length) return console.log('（还没有记忆）');
    for (const it of m.items) console.log(`[${it.id}] ${it.text}  （${[it.source, fmtDate(it.updatedMs)].filter(Boolean).join(' · ')}）`);
    return;
  }
  if (sub === 'add') {
    let text = args.slice(1).join(' ');
    if (text === '-') {
      process.stdin.setEncoding('utf8');
      text = '';
      for await (const chunk of process.stdin) text += chunk;
    }
    if (!text.trim()) throw new Error('用法：letoy memory add "内容"');
    const r = await capsReq('POST', '/memory', { text, source: process.env.LETOY_WORKER || 'cli' });
    return console.log(r.duplicate ? `已有同样的记忆 [${r.item.id}]` : `已记下 [${r.item.id}]`);
  }
  if (sub === 'edit') {
    const id = Number(args[1]);
    const text = args.slice(2).join(' ');
    if (!Number.isInteger(id) || !text.trim()) throw new Error('用法：letoy memory edit <编号> "新内容"');
    await capsReq('PATCH', `/memory/${id}`, { text });
    return console.log(`已更新 [${id}]`);
  }
  if (sub === 'rm' || sub === 'del') {
    const ids = args.slice(1).map(Number);
    if (!ids.length || ids.some((x) => !Number.isInteger(x))) throw new Error('用法：letoy memory rm <编号>...');
    for (const id of ids) await capsReq('DELETE', `/memory/${id}`);
    return console.log(`已删除 ${ids.map((x) => `[${x}]`).join(' ')}`);
  }
  throw new Error(`未知子命令：memory ${sub}（letoy help 看用法）`);
}

async function mcpCmd(args) {
  const sub = args[0] || 'list';
  if (sub === 'list' || sub === 'ls') {
    const c = await capsReq('GET', '/caps');
    if (!c.mcp.length) return console.log('（还没有 MCP 服务器）');
    for (const m of c.mcp) {
      const what = m.transport === 'http' ? m.url : [m.command, ...m.args].join(' ');
      const ws = m.workers.length ? m.workers.join('/') : '全部 Worker';
      console.log(`${m.enabled ? '●' : '○'} ${m.name}  ${m.transport}  ${what}  （${ws}）`);
    }
    for (const [w, sp] of Object.entries(c.support || {})) {
      if (sp && sp.mcp === false) console.log(`  注意：${w} 当前装的版本缺 MCP 插件，重跑 ${sp.installCmd || '安装'} 补齐`);
    }
    return;
  }
  const name = args[1];
  if (!name) throw new Error(`用法：letoy mcp ${sub} <名>`);
  if (sub === 'on' || sub === 'off') {
    await capsReq('PATCH', `/caps/mcp/${encodeURIComponent(name)}`, { enabled: sub === 'on' });
    return console.log(`${name} 已${sub === 'on' ? '启用' : '停用'}（下一轮起生效）`);
  }
  if (sub === 'rm') {
    await capsReq('DELETE', `/caps/mcp/${encodeURIComponent(name)}`);
    return console.log(`已删除 ${name}`);
  }
  if (sub === 'add') {
    const rest = args.slice(2);
    const dash = rest.indexOf('--');
    const opts = dash >= 0 ? rest.slice(0, dash) : rest;
    const cmd = dash >= 0 ? rest.slice(dash + 1) : [];
    const body = { workers: [], env: {}, headers: {} };
    for (let i = 0; i < opts.length; i++) {
      const o = opts[i];
      const v = opts[i + 1];
      if (v === undefined) throw new Error(`${o} 缺参数`);
      if (o === '-w') body.workers.push(v);
      else if (o === '--url') body.url = v;
      else if (o === '-e') { const k = v.indexOf('='); if (k < 1) throw new Error('-e 要写成 K=V'); body.env[v.slice(0, k)] = v.slice(k + 1); }
      else if (o === '-H') { const k = v.indexOf(':'); if (k < 1) throw new Error('-H 要写成 "K: V"'); body.headers[v.slice(0, k).trim()] = v.slice(k + 1).trim(); }
      else throw new Error(`不认识的选项：${o}`);
      i += 1;
    }
    if (body.url) body.transport = 'http';
    else if (cmd.length) { body.transport = 'stdio'; body.command = cmd[0]; body.args = cmd.slice(1); }
    else throw new Error('要么 -- <命令> [参数...]，要么 --url <地址>');
    await capsReq('POST', `/caps/mcp/${encodeURIComponent(name)}`, body);
    return console.log(`已添加 MCP 服务器 ${name}（下一轮起生效）`);
  }
  throw new Error(`未知子命令：mcp ${sub}（letoy help 看用法）`);
}

async function skillsCmd(args) {
  const sub = args[0] || 'list';
  if (sub === 'list' || sub === 'ls') {
    const c = await capsReq('GET', '/caps');
    if (!c.skills.length) return console.log(`（还没有 Skill；在 ${c.skillsDir}/<名>/SKILL.md 新建）`);
    for (const s of c.skills) {
      const ws = s.workers.length ? s.workers.join('/') : '全部 Worker';
      console.log(`${s.enabled ? '●' : '○'} ${s.name}  ${s.description}  （${ws}）`);
    }
    return;
  }
  const name = args[1];
  if (!name) throw new Error(`用法：letoy skills ${sub} <名>`);
  if (sub === 'on' || sub === 'off') {
    await capsReq('PATCH', `/caps/skills/${encodeURIComponent(name)}`, { enabled: sub === 'on' });
    return console.log(`${name} 已${sub === 'on' ? '启用' : '停用'}`);
  }
  if (sub === 'rm') {
    await capsReq('DELETE', `/caps/skills/${encodeURIComponent(name)}`);
    return console.log(`已删除 ${name}`);
  }
  throw new Error(`未知子命令：skills ${sub}（letoy help 看用法）`);
}

async function main() {
  const argv = process.argv.slice(2);
  const cmd = argv[0];
  if (cmd === 'help' || cmd === '--help' || cmd === '-h') return console.log(USAGE);
  if (cmd === 'show' || cmd === 'rm') {
    if (argv.length !== 2) throw new Error(`用法：letoy ${cmd} <id>`);
    const s = await resolveSession(argv[1]);
    if (cmd === 'show') console.log(JSON.stringify(await getJson(`/sessions/${s.id}`), null, 2));
    else {
      const r = await req('DELETE', `/sessions/${s.id}`);
      if (r.code !== 200) throw httpError(r.code, r.raw);
      console.log('已删除会话 ' + s.id);
    }
    return;
  }
  if (cmd === 'sessions') {
    const o = parseArgs(argv.slice(1), { '-w': { key: 'worker', what: ' Worker 名' } });
    const ws = await listWorkers();
    const worker = o.worker || (ws[0] && ws[0].id);
    if (!worker) throw new Error('workerd 没登记任何 Worker');
    await checkWorker(worker, ws);
    printSessions(await listSessions(worker));
    return;
  }
  if (cmd === 'workers') {
    parseArgs(argv.slice(1), {});
    printWorkers(await listWorkers());
    return;
  }
  if (cmd === 'stop') {
    const o = parseArgs(argv.slice(1), {
      '-s': { key: 'session', what: '会话 id' },
      '-w': { key: 'worker', what: 'Worker 名' },
    });
    let session;
    if (o.session) session = (await resolveSession(o.session)).id;
    else {
      // 未指定 -s 时按 -w 或全局最新会话查找，不再写死只查首个 Worker
      const qs = o.worker ? `/sessions?worker=${encodeURIComponent(o.worker)}&limit=1` : '/sessions?limit=1';
      const r = await getJson(qs);
      session = r.sessions && r.sessions[0] && r.sessions[0].id;
    }
    if (!session) return console.log('（还没有会话）');
    const r = await req('POST', '/stop', { session });
    if (r.code !== 200) throw httpError(r.code, r.raw);
    console.log(JSON.parse(r.raw).stopped ? '已请求停止' : '（这个会话没有正在回复）');
    return;
  }
  if (cmd === 'memory') return memoryCmd(argv.slice(1));
  if (cmd === 'mcp') return mcpCmd(argv.slice(1));
  if (cmd === 'skills') return skillsCmd(argv.slice(1));
  if (cmd === 'providers') {
    parseArgs(argv.slice(1), {});
    await printProviders();
    return;
  }
  if (!argv.length) return require('./tui.cjs').main();
  const o = parseArgs(argv, {
    '-m': { key: 'msg', what: '消息' },
    '-s': { key: 'session', what: '会话 id' },
    '-n': { key: 'fresh', flag: true },
    '--continue': { key: 'continue', flag: true },
    '-w': { key: 'worker', what: ' Worker 名' },
    '--model': { key: 'model', what: '模型名' },
    '--effort': { key: 'effort', what: '强度档' },
    '--cwd': { key: 'cwd', what: '工作目录' },
  });
  if (o.msg == null) throw new Error('缺 -m "消息"（不带参数直接 letoy 进交互界面；letoy help 看用法）');
  if (o.msg === '-') {
    process.stdin.setEncoding('utf8');
    o.msg = '';
    for await (const chunk of process.stdin) o.msg += chunk;
  }
  if (!o.msg.trim()) throw new Error('消息是空的');
  if (o.session && o.fresh) throw new Error('-s 和 -n 不能一起用');
  if (o.continue && (o.session || o.fresh)) throw new Error('--continue 和 -s / -n 不能一起用');
  let worker = o.worker;
  let session;
  if (o.session) {
    const s = await resolveSession(o.session, worker);
    if (worker && s.worker !== worker) throw new Error(`会话 ${s.id.slice(0, 8)} 属于 ${s.worker}，不是 ${worker}`);
    worker = s.worker;
    session = s.id;
  } else {
    const ws = await listWorkers();
    worker = worker || (ws[0] && ws[0].id);
    if (!worker) throw new Error('workerd 没登记任何 Worker');
    await checkWorker(worker, ws);
    if (o.continue) {
      const r = await listSessions(worker, 1);
      session = r.sessions && r.sessions[0] && r.sessions[0].id;
    }
  }
  const body = { worker, msg: o.msg };
  if (session) body.session = session;
  // 仅本轮临时覆盖：不写 /workers/<id>/selection，App/TUI 的选择不受影响
  if (o.model) body.model = o.model;
  if (o.effort) body.effort = o.effort;
  if (!session) body.cwd = o.cwd || process.cwd();
  else if (o.cwd !== undefined) body.cwd = o.cwd;
  const r = await round(body);
  process.stdout.write(r.text.replace(/\n$/, '') + '\n');
}

main().catch((e) => { console.error(`⚠ ${e.message}`); process.exit(1); });
