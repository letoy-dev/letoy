#!/usr/bin/env node
'use strict';
// dsh 安装瘦身（install.sh 调用）：@deepseek-ai/dsh 把 web/桌面/语音/文档预览等全部
// profile 的插件都列为硬依赖，npm 装完 ~700MB；letoy 只跑 headless 一个 profile。
// 做法：取 headless 的组合清单（dsh --dump-config 列出的插件行）+ 启动器自己 import
// 的包，按 node 解析规则求依赖闭包；闭包外的顶层包挪进隔离目录（不直接删，
// 冒烟失败时 install.sh 挪回来）。另删 sourcemap。实测 0.2.2-rc.5：691MB → 231MB。
//
// 用法: prune.cjs <node_modules> <dump.yml> <隔离目录>
//   stdout 最后一行打印 JSON 摘要 {kept, moved, mapsRemoved}
const fs = require('node:fs');
const path = require('node:path');

const [nmArg, dumpFile, quarantine] = process.argv.slice(2);
if (!nmArg || !dumpFile || !quarantine) {
  console.error('用法: prune.cjs <node_modules> <dump.yml> <隔离目录>');
  process.exit(2);
}
const nm = path.resolve(nmArg);

const pkgName = (spec) => {
  if (/^(?:node:|\.|\/|file:)/.test(spec)) return null;
  const p = spec.split('/');
  return spec.startsWith('@') ? p.slice(0, 2).join('/') : p[0];
};

// 1. 组合清单里的插件行（name: '<包>' 或 '<包>/<子路径>'），以及分组注释里的
//    profile bundle（「# == @deepseek-ai/dsh-base, patched by @deepseek-ai/dsh-headless」）——
//    启动器每次启动都要按包名解析 bundle，缺了整层被跳过
const dump = fs.readFileSync(dumpFile, 'utf8');
const roots = new Set();
for (const m of dump.matchAll(/^\s*-?\s*name:\s*['"]?([^'"\s]+)['"]?\s*$/gm)) {
  const n = pkgName(m[1]);
  if (n) roots.add(n);
}
for (const m of dump.matchAll(/^#\s*==\s*(.+)$/gm)) {
  for (const b of m[1].matchAll(/@[\w.-]+\/[\w.-]+/g)) roots.add(b[0]);
}
['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-headless'].forEach((b) => roots.add(b));
// letoy 按轮 patch 插入的插件（不在 headless 组合清单里，但运行时要解析得到）：
// MCP 客户端（workerd 能力管理，协议 13，docs/capabilities-memory.md §2.2）
['@deepseek-ai/dsh-mcp-client'].forEach((b) => roots.add(b));
if (roots.size < 20) { // 清单解析异常时宁可不瘦身
  console.error(`组合清单只解析出 ${roots.size} 个插件，放弃瘦身`);
  process.exit(3);
}
// 2. 启动器（@deepseek-ai/dsh/lib/*.js）自己 import 的包；启动器本身保留但不展开它的
//    package.json 依赖（那份就是「全部 profile」的清单）
const launcher = path.join(nm, '@deepseek-ai/dsh');
for (const f of fs.readdirSync(path.join(launcher, 'lib')).filter((x) => x.endsWith('.js'))) {
  const src = fs.readFileSync(path.join(launcher, 'lib', f), 'utf8');
  for (const m of src.matchAll(/(?:from\s+|import\(\s*|require\(\s*)["']([^"']+)["']/g)) {
    const n = pkgName(m[1]);
    if (n && n !== '@deepseek-ai/dsh') roots.add(n);
  }
}

// 3. 依赖闭包：按 node 解析（先就近 node_modules 再逐级向上），记下用到的顶层包名
const usedTop = new Set(['@deepseek-ai/dsh']);
const seenDirs = new Set();
const installRoot = path.dirname(nm);
function resolveFrom(dir, name) {
  for (let d = dir; ; d = path.dirname(d)) {
    if (path.basename(d) !== 'node_modules') {
      const cand = path.join(d, 'node_modules', name);
      if (fs.existsSync(path.join(cand, 'package.json'))) return cand;
    }
    if (d === installRoot || path.dirname(d) === d) return null;
  }
}
function topNameOf(dir) {
  const rel = path.relative(nm, dir);
  if (rel.startsWith('..')) return null;
  const parts = rel.split(path.sep);
  if (parts.includes('node_modules')) return null; // 嵌套包随宿主目录保留
  return parts[0].startsWith('@') ? parts.slice(0, 2).join('/') : parts[0];
}
const queue = [];
const visit = (dir) => {
  if (!dir || seenDirs.has(dir)) return;
  seenDirs.add(dir);
  const top = topNameOf(dir);
  if (top) usedTop.add(top);
  queue.push(dir);
};
for (const r of roots) visit(fs.existsSync(path.join(nm, r, 'package.json')) ? path.join(nm, r) : null);
while (queue.length) {
  const dir = queue.pop();
  let pj;
  try { pj = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')); } catch { continue; }
  for (const k of ['dependencies', 'optionalDependencies', 'peerDependencies']) {
    for (const dep of Object.keys(pj[k] || {})) visit(resolveFrom(dir, dep));
  }
}

// 4. 闭包外的顶层包挪进隔离目录
const all = [];
for (const e of fs.readdirSync(nm)) {
  if (e.startsWith('.')) continue;
  if (e.startsWith('@')) for (const s of fs.readdirSync(path.join(nm, e))) all.push(`${e}/${s}`);
  else all.push(e);
}
let moved = 0;
for (const n of all) {
  if (usedTop.has(n)) continue;
  const dst = path.join(quarantine, n);
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.renameSync(path.join(nm, n), dst);
  moved += 1;
}

// 5. sourcemap 运行时用不到（插件出错栈不受影响，只是不回映到 ts 源）
let maps = 0;
(function walk(d) {
  for (const e of fs.readdirSync(d, { withFileTypes: true })) {
    const p = path.join(d, e.name);
    if (e.isDirectory()) walk(p);
    else if (e.isFile() && e.name.endsWith('.map')) { fs.rmSync(p); maps += 1; }
  }
})(nm);

console.log(JSON.stringify({ roots: roots.size, kept: all.length - moved, moved, mapsRemoved: maps }));
