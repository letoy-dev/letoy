'use strict';
// TUI 冒烟测试：起一个假 workerd（假 CLI Worker），在真 pty（script -qec）里把
// cli/tui.cjs 跑起来，喂按键走完整动线——Worker列表 → 新会话 → 发消息 → 收到流式回复
// → Ctrl-D 回列表 → Ctrl+C 退出。断言全看 TUI 渲染到 pty 的原始输出（含 ANSI）。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

const NODE = process.execPath;
const TUI = path.join(__dirname, '..', 'cli', 'tui.cjs');
const STRIP = /\x1b\[[0-9;?]*[A-Za-z]/g;

function fakeBin(lines) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-'));
  const bin = path.join(dir, 'worker-fake');
  // echo 换成 printf %s：dash 的 echo 会把 JSON 里的 \n 展开成真换行，把一行 JSON 劈成两半
  const cmds = [].concat(lines).map((l) => l.replace(/^echo /, "printf '%s\\n' "));
  fs.writeFileSync(bin, `#!/bin/sh\n${cmds.join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

/** 在 pty 里跑 TUI，喂一串输入（每步之间等一会），收全量输出 */
function drive(sock, script, { cols = 80, rows = 24, settle = 400, maxMs = 15000 } = {}) {
  return new Promise((resolve, reject) => {
    const env = {
      ...process.env,
      LETOY_SOCK: sock,
      TERM: 'xterm-256color',
      // 固定布局：屏幕重绘全走绝对定位，输出稳定好断言（内联模式依赖滚动区，pty 里看不出对错）
      LETOY_TUI_FIXED: '1',
      LETOY_TUI_MOUSE: '0',
    };
    const child = spawn('script', ['-qec', `stty cols ${cols} rows ${rows}; ${NODE} ${TUI}`, '/dev/null'], { env });
    // 攒 Buffer 最后统一解码：pty 分块会把多字节中文截在半截，逐块 toString 会出乱码
    const chunks = [];
    const timer = setTimeout(() => { child.kill('SIGKILL'); reject(new Error('TUI 超时')); }, maxMs);
    child.stdout.on('data', (d) => { chunks.push(d); });
    child.stderr.on('data', (d) => { chunks.push(d); });
    child.on('exit', (code) => { clearTimeout(timer); resolve({ out: Buffer.concat(chunks).toString('utf8'), code }); });
    child.on('error', reject);
    let i = 0;
    const step = () => {
      if (i >= script.length) return; // 剩下的靠 TUI 自己退出（脚本里要有 Ctrl+C×2）
      const plain = Buffer.concat(chunks).toString('utf8').replace(STRIP, '');
      const ready = i === 0 ? /选择 Worker[\s\S]*↑↓ 选择/.test(plain)
        : i === 1 ? /Claude Code · 会话[\s\S]*Enter 打开/.test(plain)
          : i === 2 ? /输入消息，\/ 查看命令/.test(plain) : true;
      if (!ready) { setTimeout(step, 20); return; }
      const [keys, wait] = script[i++];
      child.stdin.write(keys);
      setTimeout(step, wait || settle);
    };
    setTimeout(step, 20); // 等目标界面出现再送按键，避免启动慢时丢输入
  });
}

const needLinuxPty = process.platform !== 'linux' ? 'util-linux script (-qec) is Linux-only' : false;
test('TUI 冒烟：Worker → 新会话 → 一轮对话 → 退出', { skip: needLinuxPty }, async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `sleep 0.3`,
    `echo '{"type":"assistant","message":{"id":"tool-msg","content":[{"type":"tool_use","id":"tool-1","name":"Bash","input":{"command":"ls"}}]}}'`,
    `echo '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tool-1","content":"done"}]}}'`,
    `echo '{"type":"system","subtype":"init","session_id":"se-1"}'`,
    `echo '{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"text"}}}'`,
    `echo '{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你好，我是回复。\\n第二行"}}}'`,
    `echo '{"type":"stream_event","event":{"type":"content_block_stop","index":0}}'`,
    `echo '{"type":"result","subtype":"success","session_id":"se-1","result":"你好，我是回复。","total_cost_usd":0.01,"duration_ms":500}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  loggedInHome(t);
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-tui-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });

  const { out, code } = await drive(sock, [
    ['\r', 500],          // Worker列表选 Claude
    ['\r', 500],          // 会话列表选「新会话」
    ['你好\r', 2500],     // 发消息，等流式回复 + done
    ['\x04', 500],        // Ctrl-D 回会话列表
    ['\x1b', 500],        // Esc 回Worker列表
    ['\x03\x03', 800],    // Ctrl+C ×2 退出
  ]);
  const plain = out.replace(STRIP, '');
  assert.equal(code, 0, 'TUI 应正常退出\n' + plain.slice(-800));
  assert.match(plain, /选择 Worker/, '应出现 Worker 列表');
  assert.match(plain, /新会话/, '应出现会话列表');
  assert.match(plain, /输入消息，\/ 查看命令/, '应出现输入框');
  assert.match(plain, /你好，我是回复/, '应渲染流式回复');
  assert.match(plain, /运行 ls/, '应渲染 step 工具标题');
  assert.match(plain, /0\.0100/, '应显示费用');
  // 会话已落库
  const ss = store.list('claude');
  assert.equal(ss.length, 1);
  assert.equal(store.messages(ss[0].id).length, 2);
});

test('TUI 冒烟：Esc 打断在跑的一轮', { skip: needLinuxPty }, async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `echo '{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"text"}}}'`,
    `echo '{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"说了一半"}}}'`,
    // 真实 claude CLI 在 stream_event 增量后还会发完整 assistant 快照；服务端 partial 靠它收集
    `echo '{"type":"assistant","message":{"id":"msg_1","content":[{"type":"text","text":"说了一半"}]}}'`,
    `sleep 30`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  loggedInHome(t);
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-tui-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });

  const { out, code } = await drive(sock, [
    ['\r', 500],
    ['\r', 500],
    ['慢慢说\r', 1500],   // 发出去，Worker sleep 30 挂住
    ['\x1b', 1500],       // Esc 打断
    ['\x04', 500],        // Ctrl-D 回列表（单独一步：切界面瞬间的后续键会丢）
    ['\x03\x03', 800],    // Ctrl+C ×2 退出
  ], { maxMs: 20000 });
  const plain = out.replace(STRIP, '');
  assert.equal(code, 0, 'TUI 应正常退出\n' + plain.slice(-800));
  assert.match(plain, /正在停止/, '应提示正在停止');
  const ss = store.list('claude');
  const msgs = store.messages(ss[0].id);
  assert.equal(msgs.length, 2, 'partial 落库');
  assert.equal(msgs[1].text, '说了一半');
});

test('TUI 协议 10：/effort 写进 workerd 的四层选择；App 那边改模型，状态栏立刻跟上', { skip: needLinuxPty }, async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin(['exit 0']);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  loggedInHome(t);
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-tui-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  // 模拟 App：直接打 selection 接口
  const appSelect = (body) => new Promise((resolve, reject) => {
    const data = JSON.stringify(body);
    const r = require('node:http').request({
      socketPath: sock, method: 'POST', path: '/workers/claude/selection',
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) },
    }, (res) => { res.resume(); res.on('end', resolve); });
    r.on('error', reject);
    r.end(data);
  });

  const run = drive(sock, [
    ['\r', 500],             // Worker 列表选 Claude
    ['\r', 600],             // 新会话
    ['/effort high\r', 800], // TUI 写选择
    ['', 1200],              // 这期间「App」改模型
    ['\x03\x03', 800],
  ], { cols: 100 });
  const deadline = Date.now() + 10000;
  while (store.selection('claude').effort !== 'high') {
    if (Date.now() > deadline) throw new Error('等待 TUI 选择超时');
    await new Promise((r) => setTimeout(r, 20));
  }
  await appSelect({ model: 'app-picked-model' });
  const { out, code } = await run;
  const plain = out.replace(STRIP, '');
  assert.equal(code, 0, plain.slice(-800));
  assert.equal(store.selection('claude').effort, 'high', 'TUI 的 /effort 落进服务端');
  assert.equal(store.selection('claude').model, 'app-picked-model');
  assert.match(plain, /强度 → high/);
  assert.match(plain, /模型 app-picked-model/, '状态栏跟上 App 的改动');
  assert.match(plain, /CLI 登录/);
});
