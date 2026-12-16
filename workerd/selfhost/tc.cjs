'use strict';
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawnSync } = require('node:child_process');
const { Readable, Transform } = require('node:stream');
const { pipeline } = require('node:stream/promises');

const ROOT = process.env.LETOY_SELFHOST || '/opt/letoy-selfhost';
const BASE_PATH = '/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin';
function fail(code, message, extra = {}) {
  throw Object.assign(new Error(message), { code, ...extra });
}
function cleanEnv() {
  const env = { ...process.env };
  for (const key of ['HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy', 'ALL_PROXY', 'all_proxy']) delete env[key];
  return env;
}
function run(bin, args, options = {}) {
  const result = spawnSync(bin, args, { encoding: 'utf8', ...options, env: cleanEnv() });
  if (result.error || result.status !== 0)
    fail('toolchain_corrupt', `${bin}: ${result.error?.message || result.stderr || result.stdout}`);
  return result.stdout;
}
function readPlan(src, manifest = JSON.parse(fs.readFileSync(path.join(__dirname, 'toolchain.json')))) {
  const wrapper = fs.readFileSync(path.join(src, manifest.gradle.source), 'utf8');
  const app = fs.readFileSync(path.join(src, manifest.sdk.source), 'utf8')
    .replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
  const url = wrapper.match(/^distributionUrl=(.+)$/m)?.[1].trim().replace(/\\:/g, ':');
  const sha256 = wrapper.match(/^distributionSha256Sum=(.+)$/m)?.[1].trim();
  const gradleVersion = url?.match(/gradle-([\d.]+)-(?:bin|all)\.zip/)?.[1];
  const sdkBlock = app.match(/compileSdk\s*\{([\s\S]*?)\n\s*\}/)?.[1] || '';
  const major = sdkBlock.match(/release\s*\(\s*(\d+)\s*\)/)?.[1] || app.match(/compileSdk\s*=\s*(\d+)/)?.[1];
  const minor = sdkBlock.match(/minorApiLevel\s*=\s*(\d+)/)?.[1];
  const compileSdk = major && `${major}${minor && Number(minor) ? `.${minor}` : ''}`;
  const buildTools = app.match(/buildToolsVersion\s*=\s*"([^"]+)"/)?.[1] || manifest.sdk.buildToolsDefault;
  return {
    version: manifest.version,
    jdk: manifest.jdk,
    gradle: { version: gradleVersion, url, sha256 },
    sdk: { ...manifest.sdk, compileSdk, platform: `android-${compileSdk}`, buildTools },
    aapt2: manifest.aapt2,
  };
}
function checkPlan(plan) {
  const missing = [];
  if (!/^https:\/\//.test(plan.jdk?.url || '') || !/^[a-f\d]{64}$/i.test(plan.jdk?.sha256 || '')) missing.push('jdk.url/sha256');
  if (!plan.gradle.version || !/^https:\/\//.test(plan.gradle.url || '') || !/^[a-f\d]{64}$/i.test(plan.gradle.sha256 || '')) missing.push('gradle.url/sha256');
  if (!plan.sdk.compileSdk || !plan.sdk.buildTools || !/^[\w.-]+$/.test(plan.version || '')) missing.push('sdk/version');
  if (plan.aapt2?.source !== 'import') missing.push('aapt2.source');
  if (missing.length) fail('manifest_incomplete', `清单待补全：${missing.join(', ')}`, { plan });
}
function hashFile(file, algorithm = 'sha256') {
  return new Promise((resolve, reject) => {
    const hash = crypto.createHash(algorithm);
    const input = fs.createReadStream(file);
    input.on('error', reject);
    input.on('data', (data) => hash.update(data));
    input.on('end', () => resolve(hash.digest('hex')));
  });
}
async function download(url, file, checksum, algorithm = 'sha256') {
  try {
    const response = await fetch(url, { signal: AbortSignal.timeout(600000) });
    if (!response.ok) fail('network', `${url}: HTTP ${response.status}`);
    const hash = crypto.createHash(algorithm);
    await pipeline(Readable.fromWeb(response.body), new Transform({
      transform(chunk, encoding, callback) { hash.update(chunk); callback(null, chunk); },
    }), fs.createWriteStream(file));
    if (hash.digest('hex').toLowerCase() !== checksum.toLowerCase()) fail('toolchain_corrupt', `${url}: ${algorithm} 不匹配`);
  } catch (e) {
    fs.rmSync(file, { force: true });
    if (['network', 'toolchain_corrupt'].includes(e.code)) throw e;
    fail(e.code === 'ENOSPC' ? 'low_disk' : 'network', `下载失败：${e.message}`);
  }
}
function xmlText(text) {
  return text.replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').trim();
}
function sdkArchive(xml, component) {
  for (const match of xml.matchAll(/<remotePackage\b[^>]*path="([^"]+)"[^>]*>([\s\S]*?)<\/remotePackage>/g)) {
    if (xmlText(match[1]) !== component) continue;
    for (const archive of match[2].matchAll(/<archive>([\s\S]*?)<\/archive>/g)) {
      const body = archive[1];
      const host = body.match(/<host-os>([^<]+)<\/host-os>/)?.[1];
      if (host && host !== 'linux') continue;
      const complete = body.match(/<complete>([\s\S]*?)<\/complete>/)?.[1];
      const url = complete?.match(/<url>([^<]+)<\/url>/)?.[1];
      const checksum = complete?.match(/<checksum\b([^>]*)>([a-f\d]+)<\/checksum>/i);
      if (url && checksum && (!/type=/.test(checksum[1]) || /type="sha1"/.test(checksum[1])) && checksum[2].length === 40)
        return { url: xmlText(url), sha1: checksum[2] };
    }
  }
  fail('manifest_incomplete', `SDK repository 未找到 ${component} 的 linux archive`);
}
async function installSdk(plan, component, target, temp, mirror) {
  const preferred = process.env.SDK_TEST_BASE_URL || (mirror === 'cn' ? plan.sdk.mirror : plan.sdk.repository);
  const sources = [...new Set([preferred, plan.sdk.repository])];
  let error;
  for (const base of sources) {
    try {
      const origin = base.endsWith('/') ? base : `${base}/`;
      if (base === plan.sdk.repository) console.log(`SDK ${component}：未钉死镜像，使用 Google repository sha1`);
      const response = await fetch(new URL('repository2-3.xml', origin), { signal: AbortSignal.timeout(60000) });
      if (!response.ok) fail('network', `SDK repository: HTTP ${response.status}`);
      const item = sdkArchive(await response.text(), component);
      const zip = path.join(temp, 'sdk.zip');
      await download(new URL(item.url, origin), zip, item.sha1, 'sha1');
      const unpack = path.join(temp, 'sdk-unpack');
      fs.rmSync(unpack, { recursive: true, force: true });
      fs.mkdirSync(unpack);
      run('unzip', ['-q', zip, '-d', unpack]);
      const entries = fs.readdirSync(unpack).filter((name) => name !== '__MACOSX');
      if (entries.length !== 1 || !fs.statSync(path.join(unpack, entries[0])).isDirectory())
        fail('toolchain_corrupt', `SDK ${component} archive 布局异常`);
      fs.mkdirSync(path.dirname(target), { recursive: true });
      fs.renameSync(path.join(unpack, entries[0]), target);
      return;
    } catch (e) {
      error = ['network', 'manifest_incomplete', 'toolchain_corrupt', 'low_disk'].includes(e.code) ? e :
        Object.assign(new Error(e.message), { code: e.code === 'ENOSPC' ? 'low_disk' : 'network' });
      console.log(JSON.stringify({ error: true, code: error.code, message: `SDK ${component} 下载源失败：${base}，${error.message}` }));
    }
  }
  throw error;
}
async function walk(dir, prefix = '') {
  const files = [];
  for (const name of fs.readdirSync(path.join(dir, prefix)).sort()) {
    const relative = path.posix.join(prefix, name);
    const stat = fs.lstatSync(path.join(dir, relative));
    if (stat.isDirectory()) files.push(...await walk(dir, relative));
    else files.push(relative);
  }
  return files;
}
async function writeManifest(dir) {
  const index = {};
  const sums = [];
  for (const file of await walk(dir)) {
    if (file.startsWith('MANIFEST.')) continue;
    const full = path.join(dir, file);
    const stat = fs.lstatSync(full);
    const link = stat.isSymbolicLink() ? fs.readlinkSync(full) : null;
    index[file] = { size: stat.size, mtimeMs: stat.mtimeMs, mode: stat.mode, link };
    const hash = link === null ? await hashFile(full) : crypto.createHash('sha256').update(link).digest('hex');
    sums.push(`${hash}  ${file}`);
  }
  fs.writeFileSync(path.join(dir, 'MANIFEST.json'), JSON.stringify(index, null, 2) + '\n');
  sums.push(`${await hashFile(path.join(dir, 'MANIFEST.json'))}  MANIFEST.json`);
  fs.writeFileSync(path.join(dir, 'MANIFEST.sha256'), sums.join('\n') + '\n');
}
async function verify(dir = path.join(ROOT, 'tc/current'), deep = false) {
  const bad = new Set();
  try {
    const index = JSON.parse(fs.readFileSync(path.join(dir, 'MANIFEST.json'), 'utf8'));
    const sums = new Map(fs.readFileSync(path.join(dir, 'MANIFEST.sha256'), 'utf8').trim().split('\n').map((line) => [line.slice(66), line.slice(0, 64)]));
    if (await hashFile(path.join(dir, 'MANIFEST.json')) !== sums.get('MANIFEST.json')) throw new Error('MANIFEST.json 校验失败');
    for (const required of ['jdk/bin/java', 'gradle/bin/gradle', 'aapt2/aapt2', 'env.json', 'env.sh', 'PLAN.json']) {
      if (!index[required]) bad.add(required);
    }
    const plan = JSON.parse(fs.readFileSync(path.join(dir, 'PLAN.json'), 'utf8'));
    for (const required of [`sdk/platforms/${plan.sdk.platform}/android.jar`, `sdk/build-tools/${plan.sdk.buildTools}/source.properties`]) {
      if (!index[required]) bad.add(required);
    }
    if (deep) {
      for (const file of await walk(dir)) {
        if (!['MANIFEST.json', 'MANIFEST.sha256'].includes(file) && !index[file]) bad.add(file);
      }
    }
    for (const [file, expected] of Object.entries(index)) {
      if (path.isAbsolute(file) || file.split('/').includes('..')) throw new Error('manifest 路径无效');
      try {
        const full = path.join(dir, file);
        const stat = fs.lstatSync(full);
        const link = stat.isSymbolicLink() ? fs.readlinkSync(full) : null;
        if (stat.size !== expected.size || stat.mtimeMs !== expected.mtimeMs || stat.mode !== expected.mode || link !== expected.link) bad.add(file);
        if (deep) {
          const hash = link === null ? await hashFile(full) : crypto.createHash('sha256').update(link).digest('hex');
          if (hash !== sums.get(file)) bad.add(file);
        }
      } catch { bad.add(file); }
    }
    if (bad.size) fail('toolchain_corrupt', `工具链损坏：${[...bad].join(', ')}`, { files: [...bad] });
    return { ok: true, deep, files: Object.keys(index).length };
  } catch (e) {
    if (e.code === 'toolchain_corrupt') throw e;
    fail('toolchain_corrupt', `无法校验工具链：${e.message}`, { files: ['MANIFEST.json'] });
  }
}
function environment(root) {
  return {
    LETOY_SELFHOST: root,
    JAVA_HOME: `${root}/tc/current/jdk`,
    ANDROID_HOME: `${root}/tc/current/sdk`,
    ANDROID_SDK_ROOT: `${root}/tc/current/sdk`,
    GRADLE_USER_HOME: `${root}/gradle-home`,
    ANDROID_USER_HOME: `${root}/android-home`,
    PATH: `${root}/tc/current/jdk/bin:${root}/tc/current/gradle/bin:${root}/tc/current/aapt2:${BASE_PATH}`,
  };
}
function writeEnvironment(dir, root) {
  const env = environment(root);
  fs.writeFileSync(path.join(dir, 'env.json'), JSON.stringify(env, null, 2) + '\n');
  const quote = (text) => `'${text.replace(/'/g, `'\\''`)}'`;
  const lines = Object.entries(env).map(([key, value]) => key === 'PATH'
    ? `export PATH=${quote(value.slice(0, value.indexOf(BASE_PATH)))}"$PATH"`
    : `export ${key}=${quote(value)}`);
  fs.writeFileSync(path.join(dir, 'env.sh'), lines.join('\n') + '\n');
}
async function install(plan, { mirror, repair = false } = {}) {
  checkPlan(plan);
  if (spawnSync('git', ['--version'], { env: cleanEnv() }).status !== 0) fail('need_runtime_update', 'rootfs 缺少 git，请更新 runtime');
  for (const bin of ['tar', 'unzip']) {
    if (spawnSync('sh', ['-c', `command -v ${bin}`], { env: cleanEnv() }).status !== 0) fail('need_runtime_update', `rootfs 缺少 ${bin}，请更新 runtime`);
  }
  fs.mkdirSync(path.join(ROOT, 'tc'), { recursive: true });
  const disk = fs.statfsSync(ROOT);
  if (disk.bavail * disk.bsize < 2.5 * 1024 ** 3) fail('low_disk', '安装工具链需要至少 2.5 GiB 空闲空间');
  const tc = path.join(ROOT, 'tc');
  const lock = path.join(tc, '.install-lock');
  try { fs.mkdirSync(lock); } catch { fail('toolchain_corrupt', '已有安装/修复进行中，确认进程结束后删除 tc/.install-lock'); }
  const id = `${plan.version}-${Date.now()}`;
  const stage = path.join(tc, `.staging-${id}`);
  const temp = path.join(stage, '.downloads');
  const current = path.join(tc, 'current');
  let previous;
  try {
    try { previous = fs.realpathSync(current); } catch {}
    const imported = [path.join(tc, plan.version, 'aapt2/aapt2'), previous && path.join(previous, 'aapt2/aapt2')]
      .find((file) => file && fs.existsSync(file));
    if (!imported) fail('manifest_incomplete', `请先用 selfhost-seed.sh 私下导入 tc/${plan.version}/aapt2/aapt2`);
    let damaged = new Set(['jdk', 'gradle', 'sdk', 'aapt2']);
    let sdkDamaged = new Set(['platform', 'build-tools', 'cmdline-tools']);
    if (repair && previous) {
      try { await verify(previous, true); damaged.clear(); sdkDamaged.clear(); }
      catch (e) {
        const files = e.files || ['MANIFEST.json'];
        damaged = new Set(files.map((file) => file.split('/')[0]));
        if (damaged.has('MANIFEST.json')) damaged = new Set(['jdk', 'gradle', 'sdk', 'aapt2']);
        else {
          sdkDamaged.clear();
          for (const file of files.filter((name) => name.startsWith('sdk/'))) {
            if (file.startsWith('sdk/platforms/')) sdkDamaged.add('platform');
            else if (file === `sdk/build-tools/${plan.sdk.buildTools}/aapt2`) continue;
            else if (file.startsWith('sdk/build-tools/')) sdkDamaged.add('build-tools');
            else sdkDamaged = new Set(['platform', 'build-tools', 'cmdline-tools']);
          }
        }
      }
      let oldPlan;
      try { oldPlan = JSON.parse(fs.readFileSync(path.join(previous, 'PLAN.json'), 'utf8')); } catch {}
      if (oldPlan && !damaged.has('PLAN.json') && JSON.stringify(oldPlan) !== JSON.stringify(plan)) fail('manifest_incomplete', '源码/清单与已装版本不同，请使用 install');
    }
    fs.mkdirSync(temp, { recursive: true });
    if (repair && previous) {
      for (const component of ['jdk', 'gradle', 'sdk', 'aapt2']) {
        if (!damaged.has(component)) fs.cpSync(path.join(previous, component), path.join(stage, component), { recursive: true, preserveTimestamps: true, verbatimSymlinks: true });
      }
    }
    if (damaged.has('jdk')) {
      const archive = path.join(temp, 'jdk.tar.gz');
      await download(plan.jdk.url, archive, plan.jdk.sha256);
      fs.mkdirSync(path.join(stage, 'jdk'));
      run('tar', ['-xzf', archive, '--strip-components=1', '-C', path.join(stage, 'jdk')]);
      fs.rmSync(path.join(stage, 'jdk/lib/src.zip'), { force: true });
      fs.rmSync(path.join(stage, 'jdk/jmods'), { recursive: true, force: true });
    }
    if (damaged.has('gradle')) {
      const archive = path.join(temp, 'gradle.zip');
      const url = mirror === 'cn' ? `https://mirrors.cloud.tencent.com/gradle/gradle-${plan.gradle.version}-bin.zip` : plan.gradle.url;
      try { await download(url, archive, plan.gradle.sha256); }
      catch (e) { if (url === plan.gradle.url) throw e; await download(plan.gradle.url, archive, plan.gradle.sha256); }
      run('unzip', ['-q', archive, '-d', temp]);
      fs.renameSync(path.join(temp, `gradle-${plan.gradle.version}`), path.join(stage, 'gradle'));
    }
    if (damaged.has('sdk')) {
      if (repair && previous && sdkDamaged.size < 3)
        fs.cpSync(path.join(previous, 'sdk'), path.join(stage, 'sdk'), { recursive: true, preserveTimestamps: true, verbatimSymlinks: true });
      for (const [component, target, key] of [
        [`platforms;${plan.sdk.platform}`, `sdk/platforms/${plan.sdk.platform}`, 'platform'],
        [`build-tools;${plan.sdk.buildTools}`, `sdk/build-tools/${plan.sdk.buildTools}`, 'build-tools'],
        [`cmdline-tools;${plan.sdk.cmdlineTools}`, 'sdk/cmdline-tools/latest', 'cmdline-tools'],
      ]) {
        if (!sdkDamaged.has(key)) continue;
        fs.rmSync(path.join(stage, target), { recursive: true, force: true });
        await installSdk(plan, component, path.join(stage, target), temp, mirror);
      }
      // 默认最小配置：组件直接解包后无需保留 sdkmanager。
      fs.rmSync(path.join(stage, 'sdk/cmdline-tools'), { recursive: true, force: true });
      // 许可标记：AGP 装组件前查 licenses 目录的文本 hash（sdkmanager --licenses
      // 写的就是这几个公开固定值），全新 install 也要写，否则 AGP/gradle 侧
      // 拒绝用 SDK（「 licences have not been accepted」，首次自举实测）
      const licenses = path.join(stage, 'sdk/licenses');
      if (previous && fs.existsSync(path.join(previous, 'sdk/licenses')))
        fs.cpSync(path.join(previous, 'sdk/licenses'), licenses, { recursive: true });
      else {
        fs.mkdirSync(licenses, { recursive: true });
        fs.writeFileSync(path.join(licenses, 'android-sdk-license'),
          ['24333f8a63b6825ea9c5514f83c2829b004d1fee', 'd56f5187479451eabf01fb78af6dfcb131a6481e',
            '8933bad161af4178b1185d1a37fbf41ea5269c55'].join('\n') + '\n');
        fs.writeFileSync(path.join(licenses, 'android-sdk-preview-license'),
          '84831b9409646a918e30573bab4c9c91346d8abd\n');
      }
    }
    if (damaged.has('aapt2')) {
      if (repair && imported.startsWith(`${previous}/`) && damaged.has('aapt2'))
        fail('toolchain_corrupt', '导入的 aapt2 损坏，请重新运行 selfhost-seed.sh');
      fs.mkdirSync(path.join(stage, 'aapt2'));
      fs.copyFileSync(imported, path.join(stage, 'aapt2/aapt2'));
    }
    fs.chmodSync(path.join(stage, 'aapt2/aapt2'), 0o755);
    fs.copyFileSync(path.join(stage, 'aapt2/aapt2'), path.join(stage, `sdk/build-tools/${plan.sdk.buildTools}/aapt2`));
    fs.chmodSync(path.join(stage, `sdk/build-tools/${plan.sdk.buildTools}/aapt2`), 0o755);
    writeEnvironment(stage, ROOT);
    fs.writeFileSync(path.join(stage, 'PLAN.json'), JSON.stringify(plan, null, 2) + '\n');
    fs.rmSync(temp, { recursive: true, force: true });
    await writeManifest(stage);
    await verify(stage, true);
    const gradleHome = path.join(ROOT, 'gradle-home');
    fs.mkdirSync(path.join(gradleHome, 'init.d'), { recursive: true });
    fs.mkdirSync(path.join(ROOT, 'android-home'), { recursive: true });
    fs.copyFileSync(path.join(__dirname, 'gradle.properties'), path.join(gradleHome, 'gradle.properties'));
    fs.copyFileSync(path.join(__dirname, 'letoy-mirrors.init.gradle.kts'), path.join(gradleHome, 'init.d/letoy-mirrors.init.gradle.kts'));
    fs.renameSync(stage, path.join(tc, id));
    const next = path.join(tc, '.current-next');
    fs.rmSync(next, { force: true });
    fs.symlinkSync(id, next);
    fs.renameSync(next, current);
    for (const entry of fs.readdirSync(tc, { withFileTypes: true })) {
      if (entry.isDirectory() && /-\d{13}$/.test(entry.name) && fs.existsSync(path.join(tc, entry.name, 'PLAN.json')) &&
          entry.name !== id && path.join(tc, entry.name) !== previous)
        fs.rmSync(path.join(tc, entry.name), { recursive: true, force: true });
    }
    return { ok: true, version: id, previous: previous && path.basename(previous) };
  } finally {
    fs.rmSync(stage, { recursive: true, force: true });
    fs.rmSync(lock, { recursive: true, force: true });
  }
}
function parseStep(line) {
  if (!line.startsWith('::step ')) return null;
  try {
    const step = JSON.parse(line.slice(7));
    return step && typeof step.id === 'string' && typeof step.title === 'string' &&
      ['running', 'ok', 'error'].includes(step.status) ? step : null;
  } catch { return null; }
}
function rotateApks(dir, keep = 5) {
  if (!fs.existsSync(dir)) return;
  const builds = fs.readdirSync(dir, { withFileTypes: true }).filter((entry) => entry.isDirectory())
    .map((entry) => ({ name: entry.name, mtime: fs.statSync(path.join(dir, entry.name)).mtimeMs }))
    .sort((a, b) => b.mtime - a.mtime || b.name.localeCompare(a.name));
  for (const build of builds.slice(keep)) fs.rmSync(path.join(dir, build.name), { recursive: true, force: true });
}

// 种子源码（selfhost-design §3.4）：APK 里带的 git archive HEAD 快照解到
// /root/projects/letoy 并 git init 提交一次，有网后再 git fetch 对齐 hub。
// 幂等：已有 .git 且 HEAD 等于快照 commit 就跳过；目录已存在但内容不同则
// 换名 .pre-seed 保留（不删用户数据）
function seedSource(src, seedDir) {
  const tarball = path.join(seedDir, 'letoy-src.tar');
  if (!fs.existsSync(tarball)) fail('manifest_incomplete', `种子源码缺失（${tarball}），请升级 App 或从 git 远端克隆`);
  const commit = fs.existsSync(path.join(seedDir, 'SOURCE_COMMIT'))
    ? fs.readFileSync(path.join(seedDir, 'SOURCE_COMMIT'), 'utf8').trim() : '';
  // 幂等判据用 .git 里的标记而非 HEAD：seed 提交是本地 git init 现生成的，
  // 它的 hash 与快照 commit 无关，比 HEAD 永远不等。用户 fetch 对齐远端后
  // 标记仍在——build.sh 侧已有 .git 存在就不触发的闸，这里标记变了才重解
  const mark = path.join(src, '.git', 'letoy-seed');
  if (fs.existsSync(mark) && fs.readFileSync(mark, 'utf8').trim() === commit) {
    return { seeded: false, commit };
  }
  // 原地构建，绝不挪树：proot link2symlink 下 git 的 loose object 是指向本树
  // 绝对路径的符号链接，先建临时目录再 rename 会把链接全弄断（git log 报 bad
  // object）。旧树换名保留（仅 commit 变了才走到，断链风险接受，.l2s 真身文件
  // 仍随树在）；中断留半成品，重跑从头覆盖
  fs.mkdirSync(path.dirname(src), { recursive: true });
  if (fs.existsSync(src)) {
    const backup = `${src}.pre-seed`;
    fs.rmSync(backup, { recursive: true, force: true });
    fs.renameSync(src, backup);
  }
  fs.mkdirSync(src, { recursive: true });
  run('tar', ['xf', tarball, '-C', src]);
  run('git', ['-C', src, 'init', '-q']);
  run('git', ['-C', src, 'add', '-A']);
  run('git', ['-C', src, '-c', 'user.name=letoy', '-c', 'user.email=letoy@device',
    'commit', '-q', '-m', `seed: ${commit || '(commit 未知)'}`]);
  fs.writeFileSync(mark, `${commit}\n`);
  return { seeded: true, commit };
}
async function main() {
  const [command, ...args] = process.argv.slice(2);
  let src = '/root/projects/letoy';
  let mirror = '';
  let deep = false;
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--src' && args[i + 1]) src = path.resolve(args[++i]);
    else if (args[i] === '--mirror' && args[i + 1] === 'cn') { mirror = args[++i]; }
    else if (args[i] === '--deep') deep = true;
    else fail('manifest_incomplete', `未知参数：${args[i]}`);
  }
  if (command === 'verify') return verify(undefined, deep);
  if (command === 'source') return seedSource(src, process.env.LETOY_SEED_DIR || '/workerd/selfhost-src');
  if (!['plan', 'install', 'repair', 'source'].includes(command)) fail('manifest_incomplete', '用法：node tc.cjs plan|install|verify|repair|source [--src DIR] [--mirror cn] [--deep]');
  let plan;
  try { plan = readPlan(src); }
  catch (e) { fail('manifest_incomplete', `读取源码/清单失败：${e.message}`); }
  checkPlan(plan);
  if (command === 'plan') return plan;
  return install(plan, { mirror, repair: command === 'repair' });
}
if (require.main === module) main().then((result) => console.log(JSON.stringify(result))).catch((e) => {
  const codes = ['need_runtime_update', 'manifest_incomplete', 'low_disk', 'toolchain_corrupt', 'network'];
  console.error(JSON.stringify({ error: true, code: codes.includes(e.code) ? e.code : e.code === 'ENOSPC' ? 'low_disk' : 'toolchain_corrupt', message: e.message, ...(e.plan ? { plan: e.plan } : {}) }));
  process.exitCode = 1;
});
module.exports = { readPlan, checkPlan, verify, writeManifest, writeEnvironment, sdkArchive, parseStep, rotateApks, seedSource };
