'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { toolchainEnv } = require('../lib/selfhost.cjs');
const { readPlan, checkPlan, verify, writeManifest, writeEnvironment, sdkArchive, parseStep, rotateApks, seedSource } = require('../selfhost/tc.cjs');
const repo = path.resolve(__dirname, '../..');
const scripts = path.join(repo, 'workerd/selfhost');
function temp(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-selfhost-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}
function put(dir, name, data = '') {
  const file = path.join(dir, name);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, data);
  return file;
}
function command(bin, args, options = {}) {
  const result = spawnSync(bin, args, { encoding: 'utf8', ...options });
  assert.equal(result.status, 0, `${bin}: ${result.error || result.stderr}\n${result.stdout}`);
  return result;
}

test('toolchainEnv 每次读 env.json，缺失、非法 JSON 和错误类型均容错', (t) => {
  const root = temp(t);
  const previous = process.env.LETOY_SELFHOST;
  process.env.LETOY_SELFHOST = root;
  t.after(() => { if (previous === undefined) delete process.env.LETOY_SELFHOST; else process.env.LETOY_SELFHOST = previous; });
  assert.equal(toolchainEnv(), null);
  const env = { JAVA_HOME: '/jdk', PATH: '/jdk/bin:/bin' };
  const file = put(root, 'tc/current/env.json', JSON.stringify(env));
  assert.deepEqual(toolchainEnv(), env);
  for (const invalid of ['{', 'null', '[]', '{"JAVA_HOME":42}']) {
    fs.writeFileSync(file, invalid);
    assert.equal(toolchainEnv(), null);
  }
  fs.writeFileSync(file, '{"JAVA_HOME":"/new-jdk"}');
  assert.equal(toolchainEnv().JAVA_HOME, '/new-jdk');
});

test('tc plan 从本仓库读取 compileSdk 37.2、minor 平台目录、wrapper 版本和 sha256', () => {
  const plan = readPlan(repo);
  assert.equal(plan.sdk.compileSdk, '37.2');
  assert.equal(plan.sdk.platform, 'android-37.2');
  assert.equal(plan.sdk.buildTools, '36.0.0');
  const wrapper = fs.readFileSync(path.join(repo, 'gradle/wrapper/gradle-wrapper.properties'), 'utf8');
  assert.equal(plan.gradle.version, wrapper.match(/gradle-([\d.]+)-bin.zip/)[1]);
  assert.equal(plan.gradle.sha256, wrapper.match(/^distributionSha256Sum=(.+)$/m)[1]);
  assert.equal(plan.aapt2.source, 'import');
  // 清单已回填 Temurin 真实 URL/sha256（b7d9472）：本仓库 plan 完整，可安装
  checkPlan(plan);
  const result = spawnSync(process.execPath, [path.join(scripts, 'tc.cjs'), 'plan', '--src', repo], { encoding: 'utf8' });
  assert.equal(result.status, 0);
  const out = JSON.parse(result.stdout.trim());
  assert.equal(out.sdk.platform, 'android-37.2');
  assert.match(out.jdk.url, /temurin21-binaries/);
});

test('tc plan 支持整数 compileSdk 与显式 buildToolsVersion，缺 sha256 拒绝安装', (t) => {
  const dir = temp(t);
  put(dir, 'app/build.gradle.kts', 'compileSdk = 36\nbuildToolsVersion = "36.0.0"\n');
  put(dir, 'gradle/wrapper/gradle-wrapper.properties', 'distributionUrl=https\\://services.gradle.org/distributions/gradle-9.8.2-bin.zip\n');
  const plan = readPlan(dir);
  assert.equal(plan.sdk.platform, 'android-36');
  assert.equal(plan.sdk.buildTools, '36.0.0');
  plan.jdk.url = 'https://example.test/jdk.tar.gz';
  plan.jdk.sha256 = 'a'.repeat(64);
  assert.throws(() => checkPlan(plan), { code: 'manifest_incomplete' });
});

test('::step 解析 running/ok/error，忽略其他输出和畸形数据', () => {
  for (const status of ['running', 'ok', 'error']) {
    const step = { id: 'gradle', status, title: '构建调试包' };
    assert.deepEqual(parseStep('::step ' + JSON.stringify(step)), step);
  }
  for (const line of ['> Task :app:assembleDebug', '::step {', '::step null', '::step []', '::step {"id":"x","status":"done","title":"x"}', '::step {"id":1,"status":"ok","title":"x"}'])
    assert.equal(parseStep(line), null);
});

test('apks 超过 5 个删除最旧目录，保留普通文件与最近五份', (t) => {
  const dir = temp(t);
  put(dir, 'README', 'keep');
  for (let i = 0; i < 7; i++) {
    const build = path.join(dir, `build-${i}`);
    put(build, 'meta.json', '{}');
    fs.utimesSync(build, 1000 + i, 1000 + i);
  }
  rotateApks(dir);
  assert.deepEqual(fs.readdirSync(dir).sort(), ['README', 'build-2', 'build-3', 'build-4', 'build-5', 'build-6']);
  rotateApks(dir);
  assert.equal(fs.readdirSync(dir).length, 6);
  rotateApks(path.join(dir, 'missing'));
});

test('SDK XML 选择 linux archive、解码 URL 并要求 sha1，完全离线', () => {
  const checksum = 'a'.repeat(40);
  const archive = (host, url) => `<archive><host-os>${host}</host-os><complete><checksum type="sha1">${checksum}</checksum><url>${url}</url></complete></archive>`;
  const xml = `<repository><remotePackage path="build-tools;37.0.0"><archives>${archive('windows', 'win.zip')}${archive('linux', 'linux.zip?a=1&amp;b=2')}</archives></remotePackage></repository>`;
  assert.deepEqual(sdkArchive(xml, 'build-tools;37.0.0'), { url: 'linux.zip?a=1&b=2', sha1: checksum });
  assert.throws(() => sdkArchive(xml, 'platforms;android-37.2'), { code: 'manifest_incomplete' });
});

async function fakeToolchain(root) {
  const tc = path.join(root, 'tc/fake');
  const plan = readPlan(repo);
  put(tc, 'jdk/bin/java', 'fake java');
  put(tc, 'gradle/bin/gradle', '#!/bin/sh\nexit 0\n');
  put(tc, 'aapt2/aapt2', '#!/bin/sh\nexit 0\n');
  put(tc, `sdk/platforms/${plan.sdk.platform}/android.jar`, 'fake jar');
  put(tc, `sdk/build-tools/${plan.sdk.buildTools}/source.properties`, 'fake build-tools');
  put(tc, 'PLAN.json', JSON.stringify(plan));
  fs.symlinkSync('fake', path.join(root, 'tc/current'));
  writeEnvironment(tc, root);
  await writeManifest(tc);
  return tc;
}

test('tc verify 快检检查缺失/size/mtime，deep 检出同尺寸同 mtime 篡改与坏软链', async (t) => {
  const root = temp(t);
  const tc = await fakeToolchain(root);
  const file = path.join(tc, 'jdk/bin/java');
  fs.utimesSync(file, 1000, 1000);
  fs.symlinkSync('bin/java', path.join(tc, 'jdk/java-link'));
  await writeManifest(tc);
  assert.equal((await verify(tc)).ok, true);
  assert.equal((await verify(tc, true)).deep, true);
  fs.writeFileSync(file, 'evil java');
  fs.utimesSync(file, 1000, 1000);
  assert.equal((await verify(tc)).ok, true);
  await assert.rejects(verify(tc, true), { code: 'toolchain_corrupt' });
  fs.unlinkSync(file);
  await assert.rejects(verify(tc), (e) => e.code === 'toolchain_corrupt' && e.files.includes('jdk/bin/java'));
  await assert.rejects(verify(path.join(root, 'absent')), { code: 'toolchain_corrupt' });
});

test('env.sh 可以由 sh 加载，路径含空格和单引号也与 JSON 一致且保留调用方 PATH', (t) => {
  const dir = temp(t);
  const root = path.join(dir, "a b'c");
  writeEnvironment(dir, root);
  const env = JSON.parse(fs.readFileSync(path.join(dir, 'env.json')));
  assert.equal(env.ANDROID_SERIAL, undefined);
  const result = command('sh', ['-c', '. "$1"; printf "%s\n%s" "$JAVA_HOME" "$PATH"', 'sh', path.join(dir, 'env.sh')], { env: { PATH: '/bin' } });
  assert.equal(result.stdout, `${env.JAVA_HOME}\n${root}/tc/current/jdk/bin:${root}/tc/current/gradle/bin:${root}/tc/current/aapt2:/bin`);
});

test('build.sh 用假工具走完五步，versionCode 取 max，归档真实 APK 元数据并轮转', async (t) => {
  const dir = temp(t);
  const root = path.join(dir, 'selfhost');
  const src = path.join(dir, 'src');
  const tc = await fakeToolchain(root);
  const version = fs.readFileSync(path.join(repo, 'workerd/server.cjs'), 'utf8').match(/VERSION = '([^']+)'/)[1];
  put(src, 'app/build.gradle.kts', 'versionCode = providers.gradleProperty("letoyVersionCode").orNull?.toIntOrNull() ?: 86\nversionName = "0.35.86" + (providers.gradleProperty("letoyVersionNameSuffix").orNull ?: "")');
  put(src, 'workerd/server.cjs', `const VERSION = '${version}';\n`);
  put(src, 'gradle/wrapper/gradle-wrapper.properties', fs.readFileSync(path.join(repo, 'gradle/wrapper/gradle-wrapper.properties')));
  const contents = path.join(dir, 'apk-contents');
  for (const name of ['AndroidManifest.xml', 'classes.dex', 'lib/arm64-v8a/libproot.so']) put(contents, name, 'fake');
  put(contents, 'assets/workerd/VERSION', version + '\n');
  const fixture = path.join(dir, 'fixture.apk');
  command('zip', ['-qr', fixture, '.'], { cwd: contents });
  const log = path.join(dir, 'gradle-args');
  put(tc, 'gradle/bin/gradle', `#!/bin/sh
printf '%s\\n' "$@" >> '${log}'
[ "${'$'}{1:-}" != --stop ] || exit 0
if [ "${'$'}{SELFHOST_TEST_FAIL:-}" = 1 ]; then exit 7; fi
for arg do case "$arg" in -PletoyVersionCode=*) code=${'$'}{arg#*=} ;; esac; done
mkdir -p app/build/outputs/apk/debug
cp '${fixture}' app/build/outputs/apk/debug/app-debug.apk
printf "package: name='com.letoy.agent.android' versionCode='%s' versionName='0.35.%s-self.abcdef0'\\n" "$code" "$code" > app/build/outputs/apk/debug/app-debug.apk.badging
`);
  const aapt = put(tc, 'aapt2/aapt2', '#!/bin/sh\ncat "$3.badging"\n');
  fs.chmodSync(aapt, 0o755);
  const git = put(tc, 'jdk/bin/git', '#!/bin/sh\ncase "$1" in --version) echo "git fake" ;; rev-parse) echo abcdef0123456789 ;; status) echo " M source" ;; esac\n');
  fs.chmodSync(git, 0o755);
  const preload = put(dir, 'resources.cjs', `const fs=require('node:fs');
const read=fs.readFileSync;
fs.readFileSync=function(file,...args){return file==='/proc/meminfo'?'MemAvailable: '+(process.env.SELFHOST_TEST_MEMORY||4194304)+' kB\\n':read.call(this,file,...args)};
const stat=fs.statfsSync;
fs.statfsSync=function(file,...args){return file===${JSON.stringify(root)}?{bavail:4194304,bsize:4096}:stat.call(this,file,...args)};
`);
  const node = put(tc, 'jdk/bin/node', `#!/bin/sh\nexec '${process.execPath}' --require '${preload}' "$@"\n`);
  fs.chmodSync(node, 0o755);
  await writeManifest(tc);
  put(dir, 'state/app-info.json', '{"versionCode":99}');
  for (let i = 0; i < 5; i++) { const old = path.join(root, `apks/old-${i}`); put(old, 'meta.json', '{}'); fs.utimesSync(old, 1000+i, 1000+i); }
  const env = { ...process.env, PATH: `${path.dirname(process.execPath)}:${process.env.PATH}`, LETOY_SELFHOST: root, LETOY_STATE_DIR: path.join(dir, 'state') };
  // env.sh 的 PATH 会保留当前 Node 24，完全不执行真 Gradle/JDK。
  const result = command('sh', [path.join(scripts, 'build.sh'), '--src', src, '--mirror', 'cn'], { env });
  const steps = result.stdout.split('\n').map(parseStep).filter(Boolean);
  assert.deepEqual(steps.map((s) => `${s.id}:${s.status}`), ['preflight:running','preflight:ok','src:running','src:ok','gradle:running','gradle:ok','verify:running','verify:ok','archive:running','archive:ok']);
  assert.match(fs.readFileSync(log, 'utf8'), /-PletoyVersionCode=99/);
  assert.ok(fs.existsSync(path.join(root, 'gradle-home/mirror-on')));
  const dirs = fs.readdirSync(path.join(root, 'apks'));
  assert.equal(dirs.length, 5);
  assert.ok(!dirs.includes('old-0'));
  const meta = JSON.parse(fs.readFileSync(path.join(root, 'apks', dirs.find((name) => !name.startsWith('old-')), 'meta.json')));
  assert.equal(meta.versionCode, 99);
  assert.equal(meta.versionName, '0.35.99-self.abcdef0');
  assert.equal(meta.workerdVersion, version);
  assert.equal(meta.dirty, true);
  const failed = spawnSync('sh', [path.join(scripts, 'build.sh'), '--src', src], { env: { ...env, SELFHOST_TEST_FAIL:'1' }, encoding:'utf8' });
  assert.equal(failed.status, 7);
  assert.ok(failed.stdout.split('\n').map(parseStep).some((s) => s?.id === 'gradle' && s.status === 'error'));
  assert.match(fs.readFileSync(log, 'utf8'), /--stop/);
  const lowMemory = spawnSync('sh', [path.join(scripts, 'build.sh'), '--src', src], { env: { ...env, SELFHOST_TEST_MEMORY:'1024' }, encoding:'utf8' });
  assert.equal(lowMemory.status, 1);
  assert.match(lowMemory.stderr, /"code":"low_memory"/);
  assert.ok(lowMemory.stdout.split('\n').map(parseStep).some((s) => s?.id === 'preflight' && s.status === 'error'));
});

test('tc install/repair 用离线小归档验证镜像回退、原子切换、仅修坏组件和保留上一版', async (t) => {
  const dir = temp(t);
  const source = path.join(dir, 'src');
  const root = path.join(dir, 'selfhost');
  const tcScript = put(dir, 'scripts/tc.cjs', fs.readFileSync(path.join(scripts, 'tc.cjs')));
  for (const name of ['gradle.properties', 'letoy-mirrors.init.gradle.kts']) put(dir, `scripts/${name}`, fs.readFileSync(path.join(scripts, name)));
  const sha = (file, algorithm = 'sha256') => require('node:crypto').createHash(algorithm).update(fs.readFileSync(file)).digest('hex');
  const archives = path.join(dir, 'archives');
  const jdk = path.join(dir, 'jdk-content');
  put(jdk, 'temurin/bin/java', 'fake jdk');
  put(jdk, 'temurin/jmods/java.base.jmod', 'trim');
  put(jdk, 'temurin/lib/src.zip', 'trim');
  fs.mkdirSync(archives);
  const jdkTar = path.join(archives, 'jdk.tar.gz');
  command('tar', ['-czf', jdkTar, '-C', jdk, 'temurin']);
  const gradleVersion = readPlan(repo).gradle.version;
  const gradleContent = path.join(dir, 'gradle-content');
  put(gradleContent, `gradle-${gradleVersion}/bin/gradle`, '#!/bin/sh\nexit 0\n');
  const gradleZip = path.join(archives, `gradle-${gradleVersion}-bin.zip`);
  command('zip', ['-qr', gradleZip, '.'], { cwd: gradleContent });
  const sdkItems = [
    ['platforms;android-37.2', 'platform.zip', 'android-37.2/android.jar'],
    ['build-tools;37.0.0', 'build-tools.zip', 'android-37/source.properties'],
    ['cmdline-tools;latest', 'commandline.zip', 'cmdline-tools/bin/sdkmanager'],
  ];
  let xml = '<repository>';
  for (const [component, zip, file] of sdkItems) {
    const content = path.join(dir, `${zip}-content`);
    put(content, file, 'fake sdk');
    const archive = path.join(archives, zip);
    command('zip', ['-qr', archive, '.'], { cwd: content });
    xml += `<remotePackage path="${component}"><archives><archive><host-os>linux</host-os><complete><checksum type="sha1">${sha(archive,'sha1')}</checksum><url>${zip}</url></complete></archive></archives></remotePackage>`;
  }
  put(archives, 'repository2-3.xml', xml + '</repository>');
  const manifest = JSON.parse(fs.readFileSync(path.join(scripts, 'toolchain.json')));
  manifest.jdk.url = 'https://jdk.invalid/jdk.tar.gz';
  manifest.jdk.sha256 = sha(jdkTar);
  put(dir, 'scripts/toolchain.json', JSON.stringify(manifest));
  put(source, 'app/build.gradle.kts', 'compileSdk {\n version = release(37) { minorApiLevel = 2 }\n}\n');
  put(source, 'gradle/wrapper/gradle-wrapper.properties', `distributionUrl=https\\://services.gradle.org/distributions/gradle-${gradleVersion}-bin.zip\ndistributionSha256Sum=${sha(gradleZip)}\n`);
  put(root, `tc/${manifest.version}/aapt2/aapt2`, 'imported arm64 aapt2');
  const requests = path.join(dir, 'requests.log');
  const preload = put(dir, 'fetch.cjs', `const fs=require('node:fs');const path=require('node:path');
global.fetch=async function(url){url=String(url);fs.appendFileSync(${JSON.stringify(requests)},url+'\\n');
if(url.startsWith('https://mirror.invalid/')&&url.endsWith('build-tools.zip'))return new Response('',{status:404});
const file=path.join(${JSON.stringify(archives)},new URL(url).pathname.split('/').pop());
return new Response(fs.readFileSync(file));};
const stat=fs.statfsSync;fs.statfsSync=function(file,...args){return file===${JSON.stringify(root)}?{bavail:4194304,bsize:4096}:stat.call(this,file,...args)};
`);
  const git = put(dir, 'bin/git', '#!/bin/sh\n[ -z "${HTTP_PROXY:-}${HTTPS_PROXY:-}${http_proxy:-}${https_proxy:-}${ALL_PROXY:-}" ] || exit 1\necho "git fake"\n');
  fs.chmodSync(git, 0o755);
  const env = { ...process.env, PATH: `${path.dirname(git)}:${process.env.PATH}`, LETOY_SELFHOST: root, SDK_TEST_BASE_URL:'https://mirror.invalid/', HTTP_PROXY:'broken-proxy', HTTPS_PROXY:'broken-proxy', ALL_PROXY:'broken-proxy' };
  const invoke = (sub) => command(process.execPath, ['--require', preload, tcScript, sub, '--src', source], { env });
  const installed = invoke('install');
  assert.match(installed.stdout, /未钉死镜像/);
  const previous = fs.readlinkSync(path.join(root, 'tc/current'));
  const current = path.join(root, 'tc', previous);
  assert.equal((await verify(current, true)).ok, true);
  assert.equal(fs.existsSync(path.join(current, 'jdk/jmods')), false);
  assert.equal(fs.existsSync(path.join(current, 'sdk/cmdline-tools')), false);
  assert.equal(fs.readFileSync(path.join(current, 'sdk/build-tools/37.0.0/aapt2'), 'utf8'), 'imported arm64 aapt2');
  assert.ok(fs.existsSync(path.join(root, 'gradle-home/init.d/letoy-mirrors.init.gradle.kts')));
  fs.writeFileSync(requests, '');
  fs.writeFileSync(path.join(current, 'jdk/bin/java'), 'broken jdk');
  invoke('repair');
  const repaired = fs.readlinkSync(path.join(root, 'tc/current'));
  assert.notEqual(repaired, previous);
  assert.equal(fs.readFileSync(requests, 'utf8').trim(), manifest.jdk.url);
  assert.equal((await verify(path.join(root, 'tc/current'), true)).ok, true);
  fs.writeFileSync(requests, '');
  invoke('repair');
  assert.equal(fs.readFileSync(requests, 'utf8'), '');
  assert.equal(fs.existsSync(current), false);
  assert.equal(fs.existsSync(path.join(root, 'tc', repaired)), true);
  fs.writeFileSync(requests, '');
  fs.writeFileSync(path.join(root, 'tc/current/sdk/platforms/android-37.2/android.jar'), 'broken platform');
  invoke('repair');
  const sdkRequests = fs.readFileSync(requests, 'utf8');
  assert.match(sdkRequests, /platform.zip/);
  assert.doesNotMatch(sdkRequests, /jdk.tar.gz|build-tools.zip|commandline.zip/);
  assert.equal((await verify(path.join(root, 'tc/current'), true)).ok, true);
  const beforeFailure = fs.readlinkSync(path.join(root, 'tc/current'));
  manifest.jdk.sha256 = '0'.repeat(64);
  put(dir, 'scripts/toolchain.json', JSON.stringify(manifest));
  const failed = spawnSync(process.execPath, ['--require', preload, tcScript, 'install', '--src', source], { env, encoding:'utf8' });
  assert.equal(failed.status, 1);
  assert.equal(JSON.parse(failed.stderr).code, 'toolchain_corrupt');
  assert.equal(fs.readlinkSync(path.join(root, 'tc/current')), beforeFailure);
  assert.equal(fs.existsSync(path.join(root, 'tc/.install-lock')), false);
});

test('selfhost-seed 用假 adb 验证 debug 导入、可选缓存和 release 明确拒绝', (t) => {
  const dir = temp(t);
  const home = path.join(dir, 'home');
  put(home, '.android/debug.keystore', 'private test key');
  put(home, 'tools/android-sdk/build-tools/37.0.0/aapt2', 'private test aapt2');
  put(home, 'tools/gradle-home/caches/modules-2/example/module', 'private cache');
  const log = path.join(dir, 'adb.log');
  const adb = put(dir, 'bin/adb', `#!/bin/sh
printf '%s\\n' "$*" >> '${log}'
[ "${'$'}{SELFHOST_TEST_RELEASE:-}" != 1 ] || exit 1
exit 0
`);
  fs.chmodSync(adb, 0o755);
  const env = { ...process.env, HOME:home, PATH:`${path.dirname(adb)}:${process.env.PATH}` };
  const script = path.join(repo, 'tools/selfhost-seed.sh');
  command('sh', [script, '--serial', 'test-device', '--gradle-cache'], { env });
  const calls = fs.readFileSync(log, 'utf8');
  assert.match(calls, /-s test-device push .*debug.keystore/);
  assert.match(calls, /run-as com.letoy.agent.android sh -c/);
  assert.match(calls, /files\/selfhost\/android-home\/debug.keystore/);
  assert.match(calls, /files\/selfhost\/tc\/p0-1\/aapt2\/aapt2/);
  assert.match(calls, /modules-2.tar.gz -C files\/selfhost\/gradle-home\/caches/);
  assert.match(calls, /rm -rf .*letoy-selfhost-seed-/);
  const rejected = spawnSync('sh', [script], { env:{ ...env, SELFHOST_TEST_RELEASE:'1' }, encoding:'utf8' });
  assert.equal(rejected.status, 1);
  assert.match(rejected.stderr, /release 包不可导入/);
});

test('seedSource 解种子、git init、幂等且不覆盖已有检出', (t) => {
  const dir = temp(t);
  // 假种子：一个文件树 + git archive 风格 tar.gz + SOURCE_COMMIT
  const tree = path.join(dir, 'tree');
  put(tree, 'README.md', '# hello');
  put(tree, 'app/build.gradle.kts', 'versionCode = 91\n');
  command('tar', ['cf', path.join(dir, 'letoy-src.tar'), '-C', tree, '.']);
  put(dir, 'SOURCE_COMMIT', '0123456789abcdef0123456789abcdef01234567\n');
  const src = path.join(dir, 'projects/letoy');
  // 已有不同内容的检出 → 应换名 .pre-seed 保留，不删
  put(src, 'MY-NOTES.txt', '用户自己的东西');
  const first = seedSource(src, dir);
  assert.equal(first.seeded, true);
  assert.equal(fs.readFileSync(path.join(src, 'README.md'), 'utf8'), '# hello');
  assert.match(fs.readFileSync(path.join(src, '.git/HEAD'), 'utf8'), /refs\/heads/);
  command('git', ['-C', src, 'log', '-1', '--format=%s']);
  const subject = spawnSync('git', ['-C', src, 'log', '-1', '--format=%s'], { encoding: 'utf8' });
  assert.equal(subject.stdout.trim(), 'seed: 0123456789abcdef0123456789abcdef01234567');
  assert.equal(fs.readFileSync(path.join(`${src}.pre-seed`, 'MY-NOTES.txt'), 'utf8'), '用户自己的东西');
  // 幂等：同 commit 再跑 → 不动目录
  const again = seedSource(src, dir);
  assert.equal(again.seeded, false);
  assert.equal(fs.existsSync(`${src}.pre-seed`), true);
  // commit 变了（App 升级）→ 重新解包，旧树再次换名保留
  put(dir, 'SOURCE_COMMIT', 'ffffffffffffffffffffffffffffffffffffffff\n');
  const third = seedSource(src, dir);
  assert.equal(third.seeded, true);
});
