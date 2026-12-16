#!/usr/bin/env node
'use strict';
// 手机工具的 stdio MCP 小桥（见 docs/phone-ctrl.md）：三家 CLI 都能挂 stdio MCP，
// 但都不认「HTTP over Unix socket」，这座桥把 stdin/stdout 的逐行 JSON-RPC 原样接到 App 的
// 抽象 socket 上。本轮任务号由 workerd 经环境变量 LETOY_PHONE_TASK 给，桥在握手里交给 App，
// 模型调用时不用（也看不到）任务号。
// 由 workerd 按轮注入（lib/phone.cjs mcpEntry），不是给人直接跑的命令。
const net = require('node:net');
const readline = require('node:readline');
const { sockPath } = require('../lib/phone.cjs');

const sock = sockPath();
const taskId = process.env.LETOY_PHONE_TASK || '';

let state = 'connecting'; // connecting → ready | failed
let failure = '';
const pending = []; // 握手完成前到的 stdin 行
let conn = null;

/** 连不上 App 时也按 MCP 回错误，不能让 CLI 干等 */
function replyError(line) {
  let m;
  try { m = JSON.parse(line); } catch { return; }
  if (m && m.id !== undefined && m.id !== null) {
    process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: m.id,
      error: { code: -32000, message: '手机控制服务不可用：' + failure } }) + '\n');
  }
}

function fail(reason) {
  if (state === 'failed') return;
  state = 'failed';
  failure = reason;
  if (conn) conn.destroy();
  for (const l of pending.splice(0)) replyError(l);
}

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  if (state === 'ready') conn.write(line + '\n');
  else if (state === 'failed') replyError(line);
  else pending.push(line);
});
rl.on('close', () => { if (conn && state === 'ready') conn.end(); else process.exit(0); });

if (!sock || !taskId) fail('本轮没有手机任务');
else {
  conn = net.connect(sock);
  conn.setEncoding('utf8');
  let buf = '';
  conn.on('connect', () => conn.write(JSON.stringify({ role: 'mcp', taskId }) + '\n'));
  conn.on('data', (d) => {
    buf += d.toString('utf8');
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i);
      buf = buf.slice(i + 1);
      if (state === 'connecting') {
        let hello = null;
        try { hello = JSON.parse(line); } catch {}
        if (!hello || !hello.ok) return fail((hello && hello.error) || '握手失败');
        state = 'ready';
        for (const l of pending.splice(0)) conn.write(l + '\n');
        continue;
      }
      if (state === 'ready' && line) process.stdout.write(line + '\n');
    }
  });
  conn.on('error', (e) => { if (state === 'connecting') fail(e.code || e.message); else process.exit(1); });
  conn.on('close', () => { if (state === 'ready') process.exit(0); else fail('连接被关闭'); });
}
