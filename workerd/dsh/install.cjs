#!/usr/bin/env node
'use strict';
// DeepSeek dsh 独立安装器。dsh 要求 Node.js ≥24.9，全量依赖约 1.3GB。
// 将独立的 Node.js 和精简后的 dsh 放在 /root（files/roothome）下，
// 升级 rootfs 后仍可使用。workerd 通过 <安装目录>/bin/dsh 启动。
//
// 步骤：node 24（固定版本 + sha256）→ npm 装 @deepseek-ai/dsh（zod 强制单版本去重
// 67 份副本）→ 按 headless 组合求依赖闭包瘦身（prune.cjs，挪走而非删除）→ 冒烟启动
// （不带 key 跑一轮，见到 MISSING_CREDENTIAL 即说明全套插件起得来；失败把挪走的
// 包放回去再测）→ 原子换入 → 写 bin/dsh。幂等：已装同版本直接退出（--force 重装）。
//
// 在 rootfs 中运行：
//   sh /workerd/dsh/install.sh [--force]
// 环境变量：LETOY_DSH_VERSION（默认见 DSH_VERSION）、LETOY_NPM_REGISTRY（默认
//   npmmirror）、LETOY_NODE_DIST（默认 npmmirror 的 node 二进制镜像）、LETOY_DSH_HOME。
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawnSync } = require('node:child_process');

const DSH_VERSION = process.env.LETOY_DSH_VERSION || '0.2.2-rc.5';
const NODE_VERSION = 'v24.11.1';
// 官方 SHASUMS256.txt（nodejs.org 与 npmmirror 一致，见 docs/worker-layers.md）
const NODE_SHA256 = {
  arm64: '0dc93ec5c798b0d347f068db6d205d03dea9a71765e6a53922b682b91265d71f',
  x64: '58a5ff5cc8f2200e458bea22e329d5c1994aa1b111d499ca46ec2411d58239ca',
};
const REGISTRY = process.env.LETOY_NPM_REGISTRY || 'https://registry.npmmirror.com';
const NODE_DIST = process.env.LETOY_NODE_DIST || 'https://cdn.npmmirror.com/binaries/node';
const HOME = process.env.HOME || '/root';
const ROOT = process.env.LETOY_DSH_HOME || path.join(HOME, '.local/share/letoy-dsh');
// 「· mcp」：0.27 起瘦身保留 dsh-mcp-client；戳记变了，老安装再点一次「安装」就会补齐
const STAMP = `dsh ${DSH_VERSION} · node ${NODE_VERSION} · mcp`;
const force = process.argv.includes('--force');

const say = (s) => console.log(`[dsh] ${s}`);
function die(s) { console.error(`[dsh] 安装失败：${s}`); process.exit(1); }
function run(bin, args, opts = {}) {
  const r = spawnSync(bin, args, { stdio: opts.capture ? 'pipe' : 'inherit', encoding: 'utf8', ...opts });
  if (r.error) die(`${bin}: ${r.error.message}`);
  if (r.status !== 0 && !opts.allowFail) die(`${path.basename(bin)} ${args.slice(0, 2).join(' ')} 退出码 ${r.status}${r.stderr ? `\n${r.stderr.slice(-800)}` : ''}`);
  return r;
}
const rm = (p) => fs.rmSync(p, { recursive: true, force: true });

async function download(url, file) {
  const res = await fetch(url, { redirect: 'follow' });
  if (!res.ok || !res.body) die(`下载 ${url} 返回 HTTP ${res.status}`);
  const total = Number(res.headers.get('content-length')) || 0;
  const out = fs.createWriteStream(file);
  const hash = crypto.createHash('sha256');
  let got = 0, shown = -1;
  for await (const chunk of res.body) {
    hash.update(chunk);
    got += chunk.length;
    if (!out.write(chunk)) await new Promise((r) => out.once('drain', r));
    const pct = total ? Math.floor((got / total) * 10) : -1;
    if (pct !== shown && pct >= 0) { shown = pct; process.stdout.write(`\r[dsh]   ${pct * 10}%  ${(got / 1048576).toFixed(1)} MB`); }
  }
  await new Promise((r, j) => out.end((e) => (e ? j(e) : r())));
  if (total) process.stdout.write('\n');
  return hash.digest('hex');
}

function arch() {
  const a = process.arch;
  if (!NODE_SHA256[a]) die(`不支持的 CPU 架构 ${a}（只支持 arm64/x64）`);
  return a;
}

async function ensureNode(tmp) {
  const node = path.join(ROOT, 'node/bin/node');
  if (fs.existsSync(node) && run(node, ['--version'], { capture: true, allowFail: true }).stdout?.trim() === NODE_VERSION) {
    say(`node ${NODE_VERSION} 已就绪`);
    return node;
  }
  const a = arch();
  const name = `node-${NODE_VERSION}-linux-${a}`;
  const file = path.join(tmp, `${name}.tar.gz`);
  say(`下载 ${name}（约 50MB）…`);
  const sha = await download(`${NODE_DIST}/${NODE_VERSION}/${name}.tar.gz`, file);
  if (sha !== NODE_SHA256[a]) die(`node 压缩包校验不符（${sha}）`);
  const unpack = path.join(tmp, 'node-unpack');
  rm(unpack); fs.mkdirSync(unpack, { recursive: true });
  run('tar', ['-xzf', file, '-C', unpack]);
  const src = path.join(unpack, name);
  for (const junk of ['include', 'share', 'CHANGELOG.md', 'README.md']) rm(path.join(src, junk)); // 头文件/文档用不上
  rm(path.join(ROOT, 'node'));
  fs.renameSync(src, path.join(ROOT, 'node'));
  rm(file); rm(unpack);
  say(`node ${NODE_VERSION} 装好`);
  return node;
}

/** 不带 key 起一轮：见到 MISSING_CREDENTIAL = 插件全部起得来（不联网：端点指向关闭的本地口） */
function smoke(node, app, tmp) {
  const home = path.join(tmp, 'smoke-home');
  rm(home); fs.mkdirSync(home, { recursive: true });
  const r = spawnSync(node, [path.join(app, 'node_modules/@deepseek-ai/dsh/lib/bin.js'),
    '--profile', 'headless', '--json', '--permission-mode', 'danger-full-access', '--approval-policy', 'never', '-'], {
    input: 'ping', encoding: 'utf8', cwd: home, timeout: 180000,
    env: { PATH: `${path.dirname(node)}:/usr/bin:/bin`, HOME: home, DSH_HOME: path.join(home, '.dsh'),
      DSH_TELEMETRY_DISABLED: '1', DEEPSEEK_API_KEY: '', DEEPSEEK_BASE_URL: 'http://127.0.0.1:9/anthropic' },
  });
  rm(home);
  const out = `${r.stdout || ''}\n${r.stderr || ''}`;
  return { ok: /MISSING_CREDENTIAL/.test(out) && !/skipping profile bundle/.test(out), out };
}

async function main() {
  fs.mkdirSync(ROOT, { recursive: true });
  const stampFile = path.join(ROOT, 'VERSION');
  const bin = path.join(ROOT, 'bin/dsh');
  if (!force && fs.existsSync(bin) && fs.existsSync(stampFile) && fs.readFileSync(stampFile, 'utf8').trim() === STAMP) {
    say(`已安装（${STAMP}），无需重装；要重装加 --force`);
    return;
  }
  const tmp = path.join(ROOT, 'tmp');
  rm(tmp); fs.mkdirSync(tmp, { recursive: true });
  const node = await ensureNode(tmp);
  const npm = path.join(ROOT, 'node/lib/node_modules/npm/bin/npm-cli.js');

  const app = path.join(tmp, 'app');
  fs.mkdirSync(app, { recursive: true });
  // zod：七十来个 dsh 插件钉死 4.6.6、个别依赖要 4.6.7，npm 去不了重会复制 67 份
  // （549MB）；强制单版本后全部共用一份
  fs.writeFileSync(path.join(app, 'package.json'), JSON.stringify({
    name: 'letoy-dsh', private: true,
    dependencies: { '@deepseek-ai/dsh': DSH_VERSION },
    overrides: { zod: '4.6.6' },
  }, null, 2));
  say(`npm 安装 @deepseek-ai/dsh@${DSH_VERSION}（约 600 个包，手机上要几分钟）…`);
  run(node, [npm, 'install', '--ignore-scripts', '--no-audit', '--no-fund', '--omit=dev',
    '--registry', REGISTRY, '--cache', path.join(tmp, 'npm-cache'), '--loglevel', 'error'], {
    cwd: app, env: { ...process.env, PATH: `${path.dirname(node)}:${process.env.PATH || '/usr/bin:/bin'}` },
  });
  rm(path.join(tmp, 'npm-cache'));

  say('瘦身：只保留 headless 模式用到的插件…');
  const dshHome = path.join(tmp, 'dump-home');
  const dump = run(node, [path.join(app, 'node_modules/@deepseek-ai/dsh/lib/bin.js'), '--profile', 'headless', '--dump-config'], {
    capture: true, allowFail: true, cwd: tmp,
    env: { PATH: `${path.dirname(node)}:/usr/bin:/bin`, HOME: dshHome, DSH_HOME: path.join(dshHome, '.dsh'), DSH_TELEMETRY_DISABLED: '1' },
  });
  rm(dshHome);
  const quarantine = path.join(tmp, 'pruned');
  let pruned = false;
  if (dump.status === 0 && dump.stdout) {
    const dumpFile = path.join(tmp, 'headless.yml');
    fs.writeFileSync(dumpFile, dump.stdout);
    const r = run(node, [path.join(__dirname, 'prune.cjs'), path.join(app, 'node_modules'), dumpFile, quarantine],
      { capture: true, allowFail: true });
    if (r.status === 0) { pruned = true; say(`  ${r.stdout.trim().split('\n').pop()}`); }
    else say(`  跳过瘦身：${(r.stderr || '').trim().slice(-200)}`);
  } else say('  取不到组合清单，跳过瘦身');

  say('冒烟启动…');
  let check = smoke(node, app, tmp);
  if (!check.ok && pruned) {
    say('  瘦身后起不来，放回全部依赖再试');
    (function restore(src, dst) {
      for (const e of fs.readdirSync(src)) {
        const s = path.join(src, e), d = path.join(dst, e);
        if (e.startsWith('@') && fs.existsSync(d)) restore(s, d);
        else fs.renameSync(s, d);
      }
    })(quarantine, path.join(app, 'node_modules'));
    check = smoke(node, app, tmp);
  }
  if (!check.ok) die(`dsh 启动自检没通过：\n${check.out.trim().split('\n').slice(-8).join('\n')}`);
  rm(quarantine);

  // 原子换入：旧版先挪开，新版到位后再删
  const live = path.join(ROOT, 'app');
  const old = path.join(ROOT, 'app.old');
  rm(old);
  if (fs.existsSync(live)) fs.renameSync(live, old);
  fs.renameSync(app, live);
  rm(old);
  fs.mkdirSync(path.dirname(bin), { recursive: true });
  fs.writeFileSync(`${bin}.tmp`, '#!/bin/sh\n# letoy 生成（workerd/dsh/install.cjs）：node 24 + 瘦身 dsh\n' +
    `exec "${path.join(ROOT, 'node/bin/node')}" "${path.join(live, 'node_modules/@deepseek-ai/dsh/lib/bin.js')}" "$@"\n`, { mode: 0o755 });
  fs.renameSync(`${bin}.tmp`, bin);
  fs.writeFileSync(stampFile, STAMP + '\n');
  rm(tmp);
  // 终端里也能直接敲 dsh（rootfs 换了会丢，重跑本脚本即可补回；失败不影响 App 使用）
  try { fs.rmSync('/usr/local/bin/dsh', { force: true }); fs.symlinkSync(bin, '/usr/local/bin/dsh'); } catch {}
  const du = run('du', ['-sh', ROOT], { capture: true, allowFail: true }).stdout.split(/\s/)[0];
  say(`完成：${STAMP}，占用 ${du || '?'}`);
  say('下一步：在 App 里给 dsh 配一个 DeepSeek Provider（API Key），或运行 sh /workerd/dsh/login.sh 填 Key');
}

main().catch((e) => die(e && e.stack || String(e)));
