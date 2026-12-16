'use strict';
// 模块：用户视角的「一句话能干什么」。
//
// 关键约定（见 docs/modules.md）：
//  - 模块是文本：module.json + prompt.md（KB 级），不含任何工具二进制；
//  - 工具是「材料」：apt / tarball / npm 装一份，全局共享，按引用计数；
//  - 模块只声明 requires（材料 id），安装时解析，已有的跳过；
//  - 环境在会话级注入（JAVA_HOME / ANDROID_HOME / PATH），不写 /etc/profile。
//
// 落盘：<stateDir>/modules/<id>/module.json（仅用户自建模块）；内置模块写死在代码里。
// 启用状态：<stateDir>/modules-state.json（{ enabled: {id: bool} }）。
const fs = require('node:fs');
const path = require('node:path');


const MODULE_ID = /^[a-z0-9][a-z0-9-]{0,63}$/;
const MAX_NAME = 32;
const MAX_TAGLINE = 60;
const MAX_PROMPT = 4000;
const PERMISSIONS = ['screen.read', 'input.tap', 'network', 'files.read', 'files.write', 'shell'];
/** 固定路由占用的第一段，用户模块不能撞 */
const RESERVED_MODULE_IDS = new Set(['materials', 'install-state', 'generate']);
// 材料 env 能进 CLI 子进程：凭据、代理、动态加载器和工具链变量一律不许覆盖。
// 用拒绝清单而不是白名单，保留 JAVA_HOME/ANDROID_HOME 这类正常材料变量。
const RESERVED_ENV = new Set(['HOME', 'USER', 'LOGNAME', 'SHELL', 'PWD', 'OLDPWD',
  'TMP', 'TEMP', 'TMPDIR', 'PATH', 'CDPATH', 'GLOBIGNORE', 'IFS', 'ENV', 'BASH_ENV',
  'SHELLOPTS', 'PS4', 'PROMPT_COMMAND', 'IS_SANDBOX', 'LD_PRELOAD', 'LD_LIBRARY_PATH',
  'LD_AUDIT', 'NODE_OPTIONS', 'NODE_EXTRA_CA_CERTS', 'HTTPS_PROXY', 'HTTP_PROXY',
  'ALL_PROXY', 'NO_PROXY', 'SSL_CERT_FILE', 'SSL_CERT_DIR', 'CURL_CA_BUNDLE',
  'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'GRADLE_OPTS',
  'MAVEN_OPTS', 'ANT_OPTS', '__proto__', 'constructor', 'prototype']);
const RESERVED_ENV_PREFIX = /^(?:CLAUDE|ANTHROPIC|OPENAI|DEEPSEEK|CODEX|DSH|LETOY|LD_|DYLD_|BASH_|NODE_|NPM_|SSH_|GIT_|CURL_|SSL_|XDG_|PYTHON_|PERL|RUBY)/;
function envKeyAllowed(key) {
  return /^[A-Za-z_][A-Za-z0-9_]*$/.test(key)
    && !RESERVED_ENV.has(key) && !RESERVED_ENV_PREFIX.test(key);
}
/** 材料的对外展示字段：install/uninstall/env 里可能有 token，不回给客户端 */
function publicMaterial(m) {
  return { id: m.id, name: m.name, kind: m.kind, sizeMb: m.sizeMb || 0,
    ...(m.version ? { version: m.version } : {}),
    ...(m.dir ? { dir: m.dir } : {}), editable: m.source === 'custom' };
}
function parseMaterialEnv(body) {
  const out = {};
  if (body.env == null) return { env: out };
  if (typeof body.env !== 'object' || Array.isArray(body.env)) return { error: 'bad_material_env' };
  for (const [k, v] of Object.entries(body.env)) {
    if (typeof v !== 'string' && typeof v !== 'number') return { error: 'bad_material_env', params: { key: k } };
    // PATH 单独走 envFor 的 pathPrefix，允许但不会是整体覆盖
    if (k === 'PATH') { out.PATH = String(v); continue; }
    if (!envKeyAllowed(k)) return { error: 'bad_material_env', params: { key: k } };
    out[k] = String(v);
  }
  return { env: out };
}

/** 内置模块：只含提示词与材料声明，每轮对话注入已启用模块的提示词 */
const BUILTIN = [
  {
    id: 'phone-control', name: '手机控制', tagline: '点外卖、发消息、改设置', icon: 'phone',
    requires: ['adb'], permissions: ['screen.read', 'input.tap'], safety: ['点击、发送、支付前先确认'],
    estMinutes: 3, verify: 'command -v adb',
    prompt: '本会话启用了「手机控制」模块：需要操作手机时用 adb / 无障碍完成；点击、发送、支付类动作前先说明你要做什么并等我确认。',
  },
  {
    id: 'server-ops', name: '服务器代管', tagline: '看日志、发版、续证书', icon: 'server',
    requires: ['ssh'], permissions: ['network', 'shell'], safety: ['改配置前先给我看 diff'],
    estMinutes: 2, verify: 'command -v ssh',
    prompt: '本会话启用了「服务器代管」模块：通过 ssh 操作远端；先只读排查（日志、磁盘、进程），改配置前先给出 diff，rm/reboot/防火墙类命令必须先确认。',
  },
  {
    id: 'repo-fix', name: '仓库修 bug', tagline: 'clone、跑测试、出 diff', icon: 'git',
    requires: ['git', 'node'], permissions: ['network', 'files.write', 'shell'], safety: ['提交前先给我看改动'],
    estMinutes: 5, verify: 'command -v git && command -v node',
    prompt: '本会话启用了「仓库修 bug」模块：先读代码与测试，复现失败，再做最小修复并跑相关测试，最后给出改动摘要与 diff。不要顺手重构无关代码。',
  },
  {
    id: 'file-tidy', name: '文件整理', tagline: '去重、改名、按日期归档', icon: 'folder',
    requires: [], permissions: ['files.read', 'files.write', 'shell'], safety: ['批量移动/删除前先列清单'],
    estMinutes: 1, verify: 'true',
    prompt: '本会话启用了「文件整理」模块：先给出整理计划（范围和规则），批量移动/删除前列清单并等我确认；不确定的文件不要动。',
  },
];

/** 内置材料目录（状态检查、安装与引用计数） */
const MATERIALS = [
  { id: 'adb', name: '本机 ADB', kind: 'apt', sizeMb: 2, check: 'command -v adb',
    install: { kind: 'apt', pkg: 'adb' } },
  { id: 'ssh', name: 'SSH 客户端', kind: 'system', sizeMb: 2, check: 'command -v ssh' },
  { id: 'git', name: 'Git', kind: 'system', sizeMb: 30, check: 'command -v git' },
  { id: 'node', name: 'Node.js', kind: 'system', sizeMb: 90, check: 'command -v node' },
  { id: 'python3', name: 'Python 3', kind: 'apt', sizeMb: 60, check: 'command -v python3',
    install: { kind: 'apt', pkg: 'python3' } },
  { id: 'ffmpeg', name: 'FFmpeg', kind: 'apt', sizeMb: 80, check: 'command -v ffmpeg',
    install: { kind: 'apt', pkg: 'ffmpeg' } },
  { id: 'jdk17', name: 'JDK 17', kind: 'apt', sizeMb: 180, check: 'command -v java',
    install: { kind: 'apt', pkg: 'openjdk-17-jdk-headless' } },
  { id: 'android-sdk', name: 'Android SDK', kind: 'sdk', version: '34', sizeMb: 1800,
    dir: '/opt/letoy-materials/android-sdk/34',
    provides: { ANDROID_HOME: '{dir}', ANDROID_SDK_ROOT: '{dir}',
      PATH: '{dir}/platform-tools:{dir}/cmdline-tools/latest/bin' },
    // 同一版本只装一份：/opt/letoy-materials/android-sdk/<version>，/opt/android-sdk 指向它
    check: 'test -x /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager && command -v java',
    install: { kind: 'sdk', version: '34' } },
];

function readJson(file, fallback) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
}
function writeJson(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = `${file}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(value, null, 1));
  fs.renameSync(tmp, file);
}
function slug(name) {
  return String(name || '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40);
}

function createModules({ stateDir, check = null }) {
  const dir = path.join(stateDir, 'modules');
  const stateFile = path.join(stateDir, 'modules-state.json');
  const sessionFile = path.join(stateDir, 'session-modules.json'); // { sessionId: [moduleId] }
  const cache = new Map();
  const customFile = path.join(stateDir, 'custom-materials.json'); // 用户自定义材料
  function customMaterials() { return readJson(customFile, []); }
  function materialsAll() { return [...MATERIALS, ...customMaterials()]; }

  function state() { return readJson(stateFile, { enabled: {} }); }
  function sessionMap() { return readJson(sessionFile, {}); }
  /** 会话显式设置过就用自己的，否则回退全局默认（null = 用全局） */
  function sessionEnabled(sessionId) {
    if (!sessionId) return null;
    const v = sessionMap()[sessionId];
    return Array.isArray(v) ? v : null;
  }
  function userModules() {
    let ents = [];
    try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch { return []; }
    return ents.filter((e) => e.isDirectory()).map((e) => {
      const m = readJson(path.join(dir, e.name, 'module.json'), null);
      return m ? { ...m, source: 'user' } : null;
    }).filter(Boolean);
  }
  function all(sessionId) {
    const st = state().enabled || {};
    const sess = sessionEnabled(sessionId);
    const list = [...BUILTIN.map((m) => ({ ...m, source: 'builtin', editable: false })),
      ...userModules().map((m) => ({ ...m, editable: true }))];
    return list.map((m) => ({
      ...m,
      ...(sess ? { sessionIndex: sess.indexOf(m.id) } : {}),
      globalEnabled: st[m.id] === true,
      enabled: st[m.id] === true && (sess ? sess.includes(m.id) : true),
      sessionScoped: !!sess,
    }));
  }
  const jobs = new Map();
  const checking = new Set();

  /** 异步跑 shell：不阻塞事件循环；超时杀进程组 */
  function runCmd(cmd, timeoutMs = 20000) {
    return new Promise((resolve) => {
      let child;
      try {
        child = require('node:child_process').spawn('sh', ['-c', cmd],
          { env: process.env, detached: true });
      } catch (e) { return resolve({ ok: false, out: String(e.message || e) }); }
      let out = ''; let done = false;
      const finish = (ok) => {
        if (done) return; done = true;
        clearTimeout(timer);
        resolve({ ok, out });
      };
      const timer = setTimeout(() => {
        try { process.kill(-child.pid, 'SIGKILL'); } catch { try { child.kill('SIGKILL'); } catch {} }
        finish(false);
      }, timeoutMs);
      const push = (b) => { out = (out + String(b)).slice(-8192); };
      child.stdout.on('data', push);
      child.stderr.on('data', push);
      child.on('error', (e) => { out += String(e.message || e); finish(false); });
      child.on('close', (code) => finish(code === 0));
    });
  }

  /** 单次探测（自定义 check 可同步或异步） */
  async function probe(m) {
    if (!m.check) return true;
    if (check) {
      try { return !!(await check(m.check)); } catch { return false; }
    }
    return (await runCmd(m.check, 3000)).ok;
  }

  /** 只读缓存；过期也不阻塞，交给 kick 后台刷新 */
  function cachedOk(m) {
    const h = cache.get(m.id);
    return h ? h.ok : false;
  }
  function kick(m) {
    if (!m.check) return;
    const h = cache.get(m.id);
    if (h && Date.now() - h.at < 30000) return;
    if (checking.has(m.id)) return;
    checking.add(m.id);
    probe(m).then((ok) => cache.set(m.id, { ok, at: Date.now() }))
      .finally(() => checking.delete(m.id));
  }
  /** 需要最新结果时等待探测（启用闸门/verify 用） */
  async function freshOk(m) {
    if (!m.check) return true;
    const h = cache.get(m.id);
    if (h && Date.now() - h.at < 30000) return h.ok;
    if (checking.has(m.id)) {
      for (let i = 0; i < 40 && checking.has(m.id); i++) {
        await new Promise((r) => setTimeout(r, 100));
      }
      return cachedOk(m);
    }
    checking.add(m.id);
    const ok = await probe(m);
    cache.set(m.id, { ok, at: Date.now() });
    checking.delete(m.id);
    return ok;
  }
  /** 哪些模块用到这个材料（引用计数的展示口径；卸载时也用它拦） */
  function refsOf(id) {
    return [...BUILTIN, ...userModules()].filter((m) => (m.requires || []).includes(id)).map((m) => m.name);
  }
  function okOf(m) {
    const hit = cache.get(m.id);
    if (!hit) kick(m);
    return hit ? hit.ok : false;
  }
  function materialStatus() {
    const now = Date.now();
    const running = (mid) => [...jobs.values()].filter((j) => j.material === mid && j.state === 'running').pop();
    return materialsAll().map((m) => {
      const hit = cache.get(m.id);
      if (!hit || now - hit.at >= 30000) kick(m);
      const ok = hit ? hit.ok : false;
      const j = running(m.id);
      // 只输出展示需要的字段：install/uninstall/env 里可能有 token，不能回给客户端
      return { id: m.id, name: m.name, kind: m.kind, sizeMb: m.sizeMb || 0,
        ...(m.version ? { version: m.version } : {}),
        ok, usedBy: refsOf(m.id), installable: !!m.install, uninstallable: !!m.uninstall,
        installing: !!j, jobId: j ? j.id : null, editable: m.source === 'custom' };
    });
  }
  /** 起一个安装任务（apt）；进度用 log 尾巴轮询 */
  function installMaterial(id) {
    const m = materialsAll().find((x) => x.id === id);
    if (!m) return { error: 'not_found' };
    if (!m.install) return { error: 'no_installer' };
    if (materialStatus().find((x) => x.id === id)?.ok) return { error: 'already_installed' };
    const inflight = [...jobs.values()].find((j) => j.material === id && j.state === 'running');
    if (inflight) return { jobId: inflight.id, already: true };
    const jobId = Math.random().toString(36).slice(2, 10);
    const job = { id: jobId, material: id, state: 'running', log: '', startedAt: Date.now() };
    jobs.set(jobId, job);
    let cmd = null;
    if (m.install.kind === 'apt') {
      cmd = `${aptPrelude()}$APT install -y --no-install-recommends ${m.install.pkg}`;
    } else if (m.install.kind === 'script') {
      cmd = m.install.script;
    } else if (m.install.kind === 'sdk') {
      const v = m.install.version;
      cmd = `${aptPrelude()}$APT install -y --no-install-recommends openjdk-17-jdk-headless unzip curl ca-certificates
DIR=/opt/letoy-materials/android-sdk/${v}
mkdir -p "$DIR"
if [ ! -x "$DIR/cmdline-tools/latest/bin/sdkmanager" ]; then
  TMP=$(mktemp -d)
  echo "下载 Android command-line tools…"
  curl -fL --retry 2 -o "$TMP/tools.zip" https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  unzip -q "$TMP/tools.zip" -d "$TMP"
  rm -rf "$DIR/cmdline-tools"
  mkdir -p "$DIR/cmdline-tools"
  mv "$TMP/cmdline-tools" "$DIR/cmdline-tools/latest"
  rm -rf "$TMP"
fi
export ANDROID_HOME="$DIR"
yes | "$DIR/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$DIR" --licenses >/dev/null 2>&1 || true
"$DIR/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$DIR" "platform-tools" "platforms;android-${v}" "build-tools;${v}.0.0" "cmdline-tools;latest"
ln -sfn "$DIR" /opt/android-sdk
echo "${v}" > /opt/android-sdk/.letoy-version
echo "Android SDK ${v} 就绪"`;
    }
    if (!cmd) { job.state = 'failed'; job.log = 'unsupported installer'; return { jobId }; }
    cmd = aptLocked(cmd); // apt 类安装全局互斥，避免抢 dpkg 锁/改 sources.list
    let child;
    try {
      child = require('node:child_process').spawn('sh', ['-c', cmd], {
        env: { ...process.env, DEBIAN_FRONTEND: 'noninteractive' }, detached: true });
    } catch (e) {
      job.state = 'failed'; job.log = e.message; return { jobId };
    }
    child.on('error', (e) => {
      if (job.timer) clearInterval(job.timer);
      job.state = 'failed';
      job.log = (job.log + String(e.message || e)).slice(-4000);
      cache.delete(id);
    });
    const push = (b) => {
      job.log = (job.log + String(b)).slice(-4000);
      job.lastData = Date.now();
    };
    // 10 分钟还没结束就判失败并杀掉，避免 UI 永远转圈
    job.lastData = Date.now();
    job.timer = setInterval(() => {
      if (job.state !== 'running') { clearInterval(job.timer); return; }
      if (Date.now() - (job.lastData || job.startedAt) < 10 * 60 * 1000) return;
      try { process.kill(-child.pid, 'SIGKILL'); } catch { try { child.kill('SIGKILL'); } catch {} }
      job.state = 'failed';
      job.log = (job.log + '\n安装超时（10 分钟无输出），已终止').slice(-4000);
      cache.delete(id);
      clearInterval(job.timer);
    }, 30 * 1000);
    child.stdout.setEncoding('utf8');
    child.stderr.setEncoding('utf8');
    child.stdout.on('data', push);
    child.stderr.on('data', push);
    child.on('close', (code) => {
      if (job.timer) clearInterval(job.timer);
      // 超时/error 已经把 job 判失败后，close 里的 probe 不能再把 failed 改回 done
      if (job.state !== 'running') return;
      const finish = (ok) => {
        job.state = ok ? 'done' : 'failed';
        if (ok && code !== 0) job.log = (job.log + '\n(部分附属包配置失败，但主程序已可用)').slice(-4000);
        job.exit = code;
        // 直接写入最新探测结果，避免安装成功后瞬间闪回「未安装」及首轮漏注 env
        cache.set(id, { ok: Boolean(ok), at: Date.now() });
      };
      // apt 常因无关 recommends 失败而返回非零；主程序能跑就算成功。probe 是异步的，不阻塞事件循环
      if (code === 0) finish(true);
      else probe(m).then(finish).catch(() => finish(false));
    });
    return { jobId };
  }
  /** 本会话启用的模块集合 */
  function enabledIds(sessionId) {
    const st = state().enabled || {};
    const sess = sessionEnabled(sessionId);
    return new Set([...BUILTIN, ...userModules()]
      .filter((m) => st[m.id] === true && (sess ? sess.includes(m.id) : true)).map((m) => m.id));
  }
  /** 已启用模块要求的材料 → { env, pathPrefix }。PATH 不再塞进 env（会被适配器
   *  的静态 PATH/工具链 PATH 盖掉或反过来盖掉它们），由适配器前置 pathPrefix。 */
  function envFor(sessionId) {
    const on = enabledIds(sessionId);
    const need = new Set();
    for (const m of [...BUILTIN, ...userModules()]) {
      if (!on.has(m.id)) continue;
      for (const r of m.requires || []) need.add(r);
    }
    const env = {};
    const paths = [];
    for (const mid of need) {
      const mat = materialsAll().find((x) => x.id === mid);
      if (!mat) continue;
      if (!okOf(mat)) { kick(mat); continue; }
      const src = { ...(mat.env || {}), ...(mat.provides || {}) };
      const dir = mat.dir || '';
      for (const [k, v] of Object.entries(src)) {
        const val = String(v).replace(/\{dir\}/g, dir);
        if (k === 'PATH') paths.push(val);
        else if (envKeyAllowed(k)) env[k] = val;
      }
    }
    return { env, pathPrefix: paths.filter(Boolean).join(':') };
  }
  /** 本会话启用模块的权限并集；没有任何模块 = null（不限制） */
  function permissionsFor(sessionId) {
    const on = enabledIds(sessionId);
    if (!on.size) return null;
    const set = new Set();
    for (const m of [...BUILTIN, ...userModules()]) {
      if (!on.has(m.id)) continue;
      for (const p of m.permissions || []) set.add(p);
    }
    return [...set];
  }
  /** 每种材料最近一次任务（running / done / failed），给详情页轮询用，不跑材料检查 */
  function installState() {
    const latest = new Map();
    for (const j of jobs.values()) {
      const cur = latest.get(j.material);
      if (!cur || (j.startedAt || 0) >= (cur.startedAt || 0)) latest.set(j.material, j);
    }
    return { jobs: [...latest.values()].map((j) => ({
      material: j.material, jobId: j.id, state: j.state,
      log: String(j.log || '').slice(-400), startedAt: j.startedAt || 0 })) };
  }
  function jobOf(jobId) {
    const j = jobs.get(jobId);
    return j ? { state: j.state, log: j.log, exit: j.exit ?? null } : null;
  }
  function validate(body, isNew) {
    const name = String(body.name || '').trim();
    const tagline = String(body.tagline || '').trim();
    const prompt = String(body.prompt || '').trim();
    if (!name || name.length > MAX_NAME) return { error: 'bad_module_name' };
    if (tagline.length > MAX_TAGLINE) return { error: 'bad_module_tagline' };
    if (!prompt || prompt.length > MAX_PROMPT) return { error: 'bad_module_prompt' };
    const known = new Set(materialsAll().map((m) => m.id));
    const requires = (Array.isArray(body.requires) ? body.requires : []).filter((r) => typeof r === 'string');
    if (requires.some((r) => !known.has(r))) return { error: 'bad_material' };
    const permissions = (Array.isArray(body.permissions) ? body.permissions : []).filter((p) => PERMISSIONS.includes(p));
    const safety = (Array.isArray(body.safety) ? body.safety : []).filter((s) => typeof s === 'string').slice(0, 5);
    const verify = String(body.verify || '').trim().slice(0, 500);
    return { name, tagline, prompt, requires: [...new Set(requires)], permissions: [...new Set(permissions)],
      safety, verify, id: isNew ? null : body.id };
  }
  function create(body) {
    const v = validate(body, true);
    if (v.error) return { error: v.error };
    const base = slug(v.name) || 'module';
    let id = base, n = 2;
    const exists = (x) => BUILTIN.some((m) => m.id === x) || RESERVED_MODULE_IDS.has(x)
      || fs.existsSync(path.join(dir, x));
    while (exists(id)) id = `${base}-${n++}`;
    const m = { id, name: v.name, tagline: v.tagline, icon: 'box', prompt: v.prompt,
      requires: v.requires, permissions: v.permissions, safety: v.safety,
      verify: v.verify || '', estMinutes: 2 };
    fs.mkdirSync(path.join(dir, id), { recursive: true });
    writeJson(path.join(dir, id, 'module.json'), m);
    return { module: { ...m, source: 'user', editable: true, enabled: false } };
  }
  function update(id, body) {
    if (!MODULE_ID.test(id)) return { error: 'bad_module_id' };
    if (BUILTIN.some((m) => m.id === id)) return { error: 'builtin_readonly' };
    const file = path.join(dir, id, 'module.json');
    const old = readJson(file, null);
    if (!old) return { error: 'not_found' };
    const v = validate({ ...body, id }, false);
    if (v.error) return { error: v.error };
    const m = { ...old, name: v.name, tagline: v.tagline, prompt: v.prompt,
      requires: v.requires, permissions: v.permissions, safety: v.safety,
      verify: v.verify || '' };
    writeJson(file, m);
    const st = state();
    return { module: { ...m, source: 'user', editable: true, enabled: st.enabled?.[id] === true } };
  }
  function remove(id) {
    if (!MODULE_ID.test(id)) return { error: 'bad_module_id' };
    if (BUILTIN.some((m) => m.id === id)) return { error: 'builtin_readonly' };
    const d = path.join(dir, id);
    if (!fs.existsSync(d)) return { error: 'not_found' };
    // 清掉所有会话里的引用，避免 session-modules 残留
    try {
      const sm = sessionMap();
      let touched = false;
      for (const k of Object.keys(sm)) {
        if (Array.isArray(sm[k]) && sm[k].includes(id)) {
          sm[k] = sm[k].filter((x) => x !== id);
          touched = true;
        }
      }
      if (touched) writeJson(sessionFile, sm);
    } catch {}
    fs.rmSync(d, { recursive: true, force: true });
    const st = state();
    if (st.enabled) { delete st.enabled[id]; writeJson(stateFile, st); }
    return { ok: true };
  }
  /** 启用前闸门：材料齐不齐、模块自检过不过；不通过就不落启用状态 */
  async function enableChecked(id, enabled, sessionId) {
    const m = [...BUILTIN, ...userModules()].find((x) => x.id === id);
    if (!m) return { error: 'not_found' };
    if (enabled !== true) return setEnabled(id, false, sessionId);
    const miss = [];
    for (const rid of m.requires || []) {
      const mat = materialsAll().find((x) => x.id === rid) || { id: rid, name: rid };
      if (!(await freshOk(mat))) {
        miss.push({ id: mat.id, name: mat.name, sizeMb: mat.sizeMb || 0, installable: !!mat.install });
      }
    }
    if (miss.length) return { ok: false, gate: 'missing_materials', materials: miss };
    if (m.verify) {
      const v = await verifyModule(id);
      if (!v.ok) return { ok: false, gate: 'verify_failed', output: v.output || '' };
    }
    return setEnabled(id, true, sessionId);
  }
  /** App 首条消息带来的会话模块草稿：只收全局已启用且存在的模块 */
  function setSessionModules(sessionId, ids) {
    if (!sessionId || !Array.isArray(ids)) return null;
    const st = state().enabled || {};
    const known = (id) => BUILTIN.some((m) => m.id === id) || fs.existsSync(path.join(dir, id));
    const set = [...new Set(ids)].filter((id) => st[id] === true && known(id));
    const sm = sessionMap();
    sm[sessionId] = set;
    writeJson(sessionFile, sm);
    return set;
  }
  function forgetSession(sessionId) {
    const sm = sessionMap();
    if (sm[sessionId] === undefined) return;
    delete sm[sessionId];
    writeJson(sessionFile, sm);
  }
  function setEnabled(id, enabled, sessionId) {
    const known = BUILTIN.some((m) => m.id === id) || fs.existsSync(path.join(dir, id));
    if (!known) return { error: 'not_found' };
    if (sessionId) {
      if (enabled === true && state().enabled?.[id] !== true) return { error: 'not_globally_enabled' };
      const sm = sessionMap();
      // 首次在该会话里改：先把全局默认拷贝成会话自己的集合
      const cur = Array.isArray(sm[sessionId]) ? sm[sessionId]
        : Object.entries(state().enabled || {}).filter(([, v]) => v === true).map(([k]) => k);
      sm[sessionId] = enabled === true
        ? [...new Set([...cur, id])]
        : cur.filter((x) => x !== id);
      writeJson(sessionFile, sm);
      return { ok: true, enabled: enabled === true, session: sessionId };
    }
    const st = state();
    st.enabled = st.enabled || {};
    st.enabled[id] = enabled === true;
    writeJson(stateFile, st);
    return { ok: true, enabled: st.enabled[id] };
  }
  /** 本轮注入的模块说明：已启用的模块，每轮都带（切换后下一条消息立即生效） */
  function note(sessionId) {
    const st = state().enabled || {};
    const sess = sessionEnabled(sessionId);
    const on = (id) => sess ? sess.includes(id) : true;
    const list = [...BUILTIN, ...userModules()].filter((m) => st[m.id] === true && on(m.id) && m.prompt);
    if (!list.length) return '';
    return '\n<system-reminder>\n[letoy 模块 · 本次会话启用]\n'
      + list.map((m) => `- ${m.name}：${m.prompt}`).join('\n')
      + '\n</system-reminder>';
  }
  function saveCustom(list) { writeJson(customFile, list); }
  function createMaterial(body) {
    const name = String(body.name || '').trim();
    const install = String(body.install || '').trim();
    const checkCmd = String(body.check || '').trim();
    if (!name || name.length > 32 || !install) return { error: 'bad_material' };
    const base = 'm-' + (slug(name) || Math.random().toString(36).slice(2, 6));
    let id = base, n = 2;
    const exists = (x) => materialsAll().some((m) => m.id === x);
    while (exists(id)) id = `${base}-${n++}`;
    const dir = String(body.dir || '').trim();
    if (dir && (!dir.startsWith('/') || dir.includes('..'))) return { error: 'bad_material_dir' };
    const parsed = parseMaterialEnv(body);
    if (parsed.error) return { error: parsed.error, params: parsed.params };
    const m = { id, name, kind: 'custom', source: 'custom', sizeMb: 0,
      check: checkCmd || 'true', install: { kind: 'script', script: install },
      uninstall: String(body.uninstall || '').trim() || '', env: parsed.env,
      ...(dir ? { dir } : {}) };
    saveCustom([...customMaterials(), m]);
    cache.delete(id);
    return { material: publicMaterial(m) };
  }
  function updateMaterial(id, body) {
    const list = customMaterials();
    const i = list.findIndex((m) => m.id === id);
    if (i < 0) return { error: 'not_found' };
    const name = String(body.name ?? list[i].name).trim();
    if (!name) return { error: 'bad_material' };
    const dir = String(body.dir ?? list[i].dir ?? '').trim();
    if (dir && (!dir.startsWith('/') || dir.includes('..'))) return { error: 'bad_material_dir' };
    const parsed = body.env === undefined ? null : parseMaterialEnv(body);
    if (parsed && parsed.error) return { error: parsed.error, params: parsed.params };
    list[i] = { ...list[i], name, dir,
      check: String(body.check ?? list[i].check).trim() || 'true',
      install: { kind: 'script', script: String(body.install ?? list[i].install.script) },
      uninstall: String(body.uninstall ?? list[i].uninstall ?? ''),
      ...(parsed ? { env: parsed.env } : {}) };
    saveCustom(list); cache.delete(id);
    return { material: publicMaterial(list[i]) };
  }
  function removeMaterial(id) {
    const list = customMaterials();
    if (!list.some((m) => m.id === id)) return { error: 'not_found' };
    if (refsOf(id).length) {
      return { error: 'material_in_use', params: { reason: `仍被这些模块使用：${refsOf(id).join('、')}` } };
    }
    saveCustom(list.filter((m) => m.id !== id)); cache.delete(id);
    return { ok: true };
  }
  async function uninstallMaterial(id) {
    const m = materialsAll().find((x) => x.id === id);
    if (!m || !m.uninstall) return { error: 'no_uninstaller', params: { reason: '这个材料没有提供卸载脚本' } };
    if (refsOf(id).length) {
      return { error: 'material_in_use', params: { reason: `仍被这些模块使用：${refsOf(id).join('、')}` } };
    }
    const r = await runCmd(aptLocked(m.uninstall), 120000);
    if (!r.ok) return { error: 'uninstall_failed', params: { reason: r.out.slice(-500) } };
    cache.delete(id);
    return { ok: true };
  }
  /** 跑模块自检命令：ok=false 时 output 给最后几行，直接展示给用户 */
  async function verifyModule(id) {
    const m = [...BUILTIN, ...userModules()].find((x) => x.id === id);
    if (!m) return { error: 'not_found' };
    // 先看材料：模块声明了 requires 就必须全部就绪，否则 verify 不能算通过
    const missing = [];
    for (const rid of m.requires || []) {
      const mat = materialsAll().find((x) => x.id === rid) || { id: rid, name: rid, check: 'false' };
      if (!(await freshOk(mat))) missing.push(mat.name || rid);
    }
    if (missing.length) return { ok: false, output: `缺少材料：${missing.join('、')}` };
    if (!m.verify) return { ok: true, output: '' };
    const r = await runCmd(m.verify, 20000);
    return { ok: r.ok, output: r.out.trim().split('\n').slice(-8).join('\n') };
  }
  setTimeout(() => materialsAll().forEach((m) => kick(m)), 50).unref?.();
  return { list: (sessionId) => ({ modules: all(sessionId), materials: materialStatus() }),
    note, create, update, remove, setEnabled, setSessionModules, enableChecked, installMaterial, jobOf, verifyModule,
    createMaterial, updateMaterial, removeMaterial, uninstallMaterial, installState,
    envFor, permissionsFor, forgetSession };
}

/** apt 类命令加全局文件锁：同一时刻只允许一个 apt 进程改 sources/dpkg。
 *  非 apt 脚本原样返回；rootfs 没有 flock 时退化为不锁（fail-open 只影响并发，不影响命令）。 */
function aptLocked(cmd) {
  if (!/\bapt(?:-get)?\b/.test(cmd)) return cmd;
  return `if command -v flock >/dev/null 2>&1; then
  LETOY_APT_LOCK=/run/letoy-apt.lock
  [ -w /run ] || LETOY_APT_LOCK=/tmp/letoy-apt.lock
  exec 9>"$LETOY_APT_LOCK"
  flock 9
fi
${cmd}`;
}

/** apt 前置：默认换国内 https 镜像（可用 LETOY_APT_MIRROR 覆盖），失败回滚原源 */
function aptPrelude() {
  const mirror = process.env.LETOY_APT_MIRROR || 'https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports';
  return `set -e
export DEBIAN_FRONTEND=noninteractive
SRC=/etc/apt/sources.list.d/ubuntu.sources
if [ -f "$SRC" ] && [ ! -f "$SRC.letoy-bak" ]; then
  cp "$SRC" "$SRC.letoy-bak"
  sed -i 's|http://ports.ubuntu.com/ubuntu-ports|${mirror}|g' "$SRC" || true
  echo "apt 源切换到 ${mirror}"
fi
APT="apt-get -q -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30"
if ! $APT update; then
  echo "镜像源失败，回滚官方源"
  [ -f "$SRC.letoy-bak" ] && mv "$SRC.letoy-bak" "$SRC"
  $APT update
fi
`;
}


/** HTTP 路由：/modules 与 /modules/<id> */
function modulesRoute(req, res, url, modules, send) {
  const p = url.pathname;
  if (p === '/modules') {
    if (req.method === 'GET') return send(200, modules.list(url.searchParams.get('session') || null));
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    return readBody(req, res, send).then((body) => {
      if (!body) return;
      const r = modules.create(body);
      return send(r.error ? 400 : 200, r.error ? { error: r.error } : r);
    });
  }
  if (p === '/modules/install-state') {
    if (req.method !== 'GET') return send(405, { error: 'method_not_allowed' });
    return send(200, modules.installState());
  }
  const mj = p.match(/^\/modules\/materials\/jobs\/([a-z0-9]{4,16})$/);
  if (mj) return send(200, modules.jobOf(mj[1]) || { error: 'not_found' });
  if (p === '/modules/materials') {
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    return readBody(req, res, send).then((body) => {
      if (!body) return;
      const r = modules.createMaterial(body);
      return send(r.error ? 400 : 200, r.error ? { error: r.error } : r);
    });
  }
  const mcu = p.match(/^\/modules\/materials\/([a-z0-9-]{1,64})\/uninstall$/);
  if (mcu) {
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    return Promise.resolve(modules.uninstallMaterial(mcu[1]))
      .then((r) => send(r.error === 'not_found' ? 404 : r.error ? 400 : 200, r))
      .catch((e) => send(500, { error: 'uninstall_failed', params: { reason: String(e.message || e) } }));
  }
  const mce = p.match(/^\/modules\/materials\/([a-z0-9-]{1,64})$/);
  if (mce) {
    if (req.method === 'PATCH') {
      return readBody(req, res, send).then((body) => {
        if (!body) return;
        const r = modules.updateMaterial(mce[1], body);
        return send(r.error === 'not_found' ? 404 : r.error ? 400 : 200, r);
      });
    }
    if (req.method === 'DELETE') {
      const r = modules.removeMaterial(mce[1]);
      return send(r.error === 'not_found' ? 404 : r.error ? 400 : 200, r);
    }
  }
  const mv = p.match(/^\/modules\/([a-z0-9-]{1,64})\/verify$/);
  if (mv) {
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    return Promise.resolve(modules.verifyModule(mv[1]))
      .then((r) => send(r.error ? 404 : 200, r))
      .catch((e) => send(500, { error: 'verify_failed', params: { reason: String(e.message || e) } }));
  }
  const mi = p.match(/^\/modules\/materials\/([a-z0-9-]{1,64})\/install$/);
  if (mi) {
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    const r = modules.installMaterial(mi[1]);
    if (r.error) return send(r.error === 'not_found' ? 404 : 400, { error: r.error });
    return send(200, r);
  }
  const m = p.match(/^\/modules\/([a-z0-9-]{1,64})(\/enable)?$/);
  if (!m) return send(404, { error: 'not_found' });
  const id = m[1];
  if (m[2]) {
    if (req.method !== 'POST') return send(405, { error: 'method_not_allowed' });
    return readBody(req, res, send).then(async (body) => {
      if (!body) return;
      const r = await modules.enableChecked(id, body.enabled === true, body.session || null);
      return send(r.error ? 404 : 200, r.error ? { error: r.error } : r);
    }).catch((e) => send(500, { error: 'enable_failed', params: { reason: String(e.message || e) } }));
  }
  if (req.method === 'PATCH') {
    return readBody(req, res, send).then((body) => {
      if (!body) return;
      const r = modules.update(id, body);
      return send(r.error === 'not_found' ? 404 : r.error ? 400 : 200, r.error ? { error: r.error } : r);
    });
  }
  if (req.method === 'DELETE') {
    const r = modules.remove(id);
    return send(r.error === 'not_found' ? 404 : r.error ? 400 : 200, r.error ? { error: r.error } : r);
  }
  return send(405, { error: 'method_not_allowed' });
}

function readBody(req, res, send) {
  return new Promise((resolve) => {
    const chunks = [];
    let size = 0;
    let done = false;
    const finish = (value) => { if (done) return; done = true; resolve(value); };
    req.on('data', (c) => {
      if (done) return;
      const buf = Buffer.isBuffer(c) ? c : Buffer.from(String(c), 'utf8');
      size += buf.length;
      // Drain the request before replying so writers receive 413 instead of EPIPE.
      if (size > 200000) return;
      chunks.push(buf);
    });
    req.on('end', () => {
      if (done) return;
      if (size > 200000) {
        send(413, { error: 'msg_too_large' });
        return finish(null);
      }
      const raw = Buffer.concat(chunks).toString('utf8');
      if (!raw.trim()) return finish({});
      let body;
      try { body = JSON.parse(raw); }
      catch { send(400, { error: 'bad_json' }); return finish(null); }
      if (!body || typeof body !== 'object' || Array.isArray(body)) {
        send(400, { error: 'bad_json' });
        return finish(null);
      }
      finish(body);
    });
    req.on('error', () => finish(null));
  });
}

module.exports = { createModules, modulesRoute, BUILTIN, MATERIALS };
