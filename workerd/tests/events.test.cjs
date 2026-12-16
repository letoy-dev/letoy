'use strict';
// /events 事件流 + /stop 打断单测（PROTO 7）：假 CLI 不打真Worker。
// 覆盖：hello 快照（在跑轮）/ chat.start·event·done 顺序与去重（letoy 元事件不进 chat.event）/
// /stop 杀子进程 → chat.stopped（不是 error）→ inflight 放行下一轮 → partial 落库不落错误文案 /
// providers.changed 广播。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

function fakeBin(lines) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-'));
  const bin = path.join(dir, 'worker-fake');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

async function startApi(t) {
  loggedInHome(t);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-'));
  const store = openStore(dir);
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-ev-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  return { sock, store, dir };
}

const until = async (fn) => {
  const end = Date.now() + 10000;
  while (!fn()) { if (Date.now() > end) throw new Error('等待事件超时'); await new Promise((r) => setTimeout(r, 10)); }
};

const post = (sock, p, body) => new Promise((resolve, reject) => {
  const req = http.request({ socketPath: sock, path: p, method: 'POST' }, (res) => {
    let raw = '';
    res.on('data', (d) => { raw += d; });
    res.on('end', () => resolve({ code: res.statusCode, raw }));
  });
  req.on('error', reject);
  req.end(JSON.stringify(body));
});

/** 订阅 /events，收集到的行放进 out；返回断开函数 */
function subscribe(sock, out) {
  const req = http.get({ socketPath: sock, path: '/events' }, (res) => {
    let buf = '';
    res.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i).trim();
        buf = buf.slice(i + 1);
        if (line) out.push(JSON.parse(line));
      }
    });
  });
  return () => req.destroy();
}

test('/events：hello → chat.start → chat.event（Worker事件原样）→ chat.done', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `echo '{"type":"system","subtype":"init","session_id":"se-1"}'`,
    `echo '{"type":"assistant","message":{"content":[{"type":"text","text":"回"}]}}'`,
    `echo '{"type":"result","subtype":"success","session_id":"se-1","result":"回","total_cost_usd":0.02,"duration_ms":9}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock } = await startApi(t);
  const out = [];
  const off = subscribe(sock, out);
  t.after(off);
  await post(sock, '/chat', { msg: 'hi' });
  await new Promise((r) => setTimeout(r, 150));
  off();
  assert.equal(out[0].type, 'hello');
  assert.deepEqual(out[0].inflight, []); // 订阅时没有在跑的轮
  const kinds = out.map((o) => o.type);
  // 协议 10：文本事件后紧跟归一化的 chat.text（客户端只认它，不再按 Worker 解析）
  assert.deepEqual(kinds.slice(0, 8),
    ['hello', 'chat.start', 'chat.event', 'chat.event', 'chat.step', 'chat.text', 'chat.event', 'chat.text']);
  assert.equal(out[5].text, '回');
  assert.equal(out[8].type, 'chat.done');
  assert.equal(out[1].session, out[8].session);
  assert.equal(out[8].costUsd, 0.02);
  assert.equal(out[1].runtime.auth, 'login'); // start 带本轮解析出的四层配置
  // chat.event 里是Worker事件原样，不带 letoy 元事件包装
  assert.equal(out[2].evt.type, 'system');
  assert.equal(out[3].evt.type, 'assistant');
  assert.ok(!out.some((o) => o.type === 'chat.event' && o.evt.type === 'letoy'));
});

test('/stop：打断在跑的一轮 → chat.stopped + partial 落库 + inflight 放行', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `echo '{"type":"assistant","message":{"id":"m1","content":[{"type":"text","text":"说了一半"}]}}'`,
    `echo '{"type":"assistant","message":{"id":"m2","content":[{"type":"tool_use","id":"tool-1","name":"Read","input":{}}]}}'`,
    `sleep 30`,
  ]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const out = [];
  const off = subscribe(sock, out);
  t.after(off);
  // 发起后在后台等事件流走到 chat.event 再停（不等 /chat 的流，那会占住测试线程）
  const chatP = post(sock, '/chat', { msg: '慢慢说' }).catch(() => ({ code: 0, raw: '' }));
  await until(() => out.some((o) => o.type === 'chat.step' && o.step.id === 'tool-1'));
  const sid = out.find((o) => o.type === 'chat.start').session;
  const stop = await post(sock, '/stop', { session: sid });
  assert.equal(stop.code, 200);
  assert.equal(JSON.parse(stop.raw).stopped, true);
  await chatP; // 子进程被杀，/chat 流以 error/stopped 收尾
  await new Promise((r) => setTimeout(r, 150));
  off();
  assert.ok(out.some((o) => o.type === 'chat.stopped' && o.session === sid));
  assert.ok(!out.some((o) => o.type === 'chat.error'));
  // partial 进历史、错误文案不进
  const msgs = store.messages(sid);
  assert.deepEqual(msgs.map((m) => m.role), ['user', 'assistant']);
  assert.equal(msgs[1].text, '说了一半');
  assert.ok(JSON.parse(msgs[1].meta).durationMs >= 0);
  assert.ok(!Object.hasOwn(JSON.parse(msgs[1].meta), 'costUsd'));
  const history = await new Promise((resolve, reject) => {
    const req = http.get({ socketPath: sock, path: `/sessions/${sid}` }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve(JSON.parse(raw)));
    });
    req.on('error', reject);
  });
  assert.deepEqual(history.messages, msgs);
  assert.ok(out.some((o) => o.type === 'chat.event' && o.evt.message?.content[0].type === 'tool_use'));
  assert.ok(out.filter((o) => o.type === 'chat.text').every((o) => o.text === '说了一半'));
  // inflight 已放行：同一会话下一轮不被 409
  process.env.LETOY_CLAUDE_BIN = fakeBin([
    `echo '{"type":"result","subtype":"success","session_id":"se-2","result":"好了"}'`,
  ]);
  const again = await post(sock, '/chat', { msg: '再来', session: sid });
  assert.equal(again.code, 200);
  assert.ok(again.raw.includes('"done"'));
  // 停一个不在跑的会话：stopped=false 不报错
  const noop = await post(sock, '/stop', { session: '00000000-0000-0000-0000-000000000000' });
  assert.equal(JSON.parse(noop.raw).stopped, false);
});

test('/events：providers.changed 广播 + hello 带在跑轮快照', async (t) => {
  process.env.LETOY_CLAUDE_BIN = fakeBin([`sleep 5`]);
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });
  const { sock, store } = await startApi(t);
  const id = store.create('claude').id;
  const late = [];
  const first = [];
  const off1 = subscribe(sock, first);
  t.after(off1);
  // 在跑的一轮（不等它）
  const chatP = post(sock, '/chat', { msg: 'hi', session: id }).catch(() => ({}));
  await until(() => first.some((o) => o.type === 'chat.start'));
  const off2 = subscribe(sock, late);
  t.after(off2);
  await until(() => late.length > 0);
  assert.equal(late[0].type, 'hello');
  assert.deepEqual(late[0].inflight, [{ session: id, steps: [], text: '' }]); // 后连上的订阅者能看到在跑轮
  const act = await post(sock, '/providers', { name: 'p1', worker: 'claude', baseUrl: 'https://x.example', apiKey: 'k' });
  assert.equal(act.code, 200);
  await new Promise((r) => setTimeout(r, 150));
  await post(sock, '/stop', { session: id });
  await chatP;
  off1(); off2();
  assert.ok(first.some((o) => o.type === 'providers.changed'));
  assert.ok(late.some((o) => o.type === 'providers.changed'));
});

for (const action of ['delete', 'deactivate']) {
  for (const fallback of [false, true]) {
    test(`Provider ${action}：${fallback ? '接替同 Worker' : '回 CLI 登录'}并广播选择`, async (t) => {
      const { sock, store } = await startApi(t);
      const id = store.createProvider({ name: '当前', worker: 'claude', model: 'old-model' });
      const other = fallback ? store.createProvider({ name: '备用', worker: 'claude', model: 'new-model', effort: 'high' }) : null;
      const codex = store.createProvider({ name: '其它 Worker', worker: 'codex' });
      const out = [];
      const off = subscribe(sock, out);
  t.after(off);
      t.after(off);
      await new Promise((r) => setTimeout(r, 50));
      const result = await new Promise((resolve, reject) => {
        const req = http.request({ socketPath: sock, method: action === 'delete' ? 'DELETE' : 'POST',
          path: `/providers/${id}${action === 'deactivate' ? '/deactivate' : ''}` }, (res) => {
          res.resume(); res.on('end', () => resolve(res.statusCode));
        });
        req.on('error', reject); req.end();
      });
      assert.equal(result, 200);
      await new Promise((r) => setTimeout(r, 50));
      assert.equal(store.activeProviderId('claude'), other);
      assert.equal(store.activeProviderId('codex'), codex);
      const changed = out.filter((o) => o.type === 'selection.changed');
      assert.equal(changed.length, 1);
      assert.equal(changed[0].worker, 'claude');
      assert.equal(changed[0].selection.providerId, other);
      assert.equal(changed[0].effective.auth, fallback ? 'provider' : 'login');
      if (fallback) {
        assert.equal(changed[0].selection.model, 'new-model');
        assert.equal(changed[0].selection.effort, 'high');
      }
      assert.ok(out.some((o) => o.type === 'providers.changed'));
    });
  }
}

for (const worker of ['claude', 'codex']) {
  test(`${worker}：API 启动子进程即持久化 pgid，结束后清除`, async (t) => {
    const key = `LETOY_${worker.toUpperCase()}_BIN`;
    process.env[key] = fakeBin('sleep 30');
    t.after(() => { delete process.env[key]; });
    const { sock, store, dir } = await startApi(t);
    const session = store.create(worker).id;
    const running = post(sock, '/chat', { session, worker, msg: '等待' });
    const file = path.join(dir, 'inflight.json');
    let records;
    const deadline = Date.now() + 3000;
    do {
      records = JSON.parse(fs.readFileSync(file, 'utf8'));
      if (records.length) break;
      await new Promise((r) => setTimeout(r, 10));
    } while (Date.now() < deadline);
    assert.equal(records.length, 1);
    assert.equal(records[0].session, session);
    assert.ok(records[0].pgid > 1);
    process.kill(-records[0].pgid, 0);
    await post(sock, '/stop', { session });
    await running;
    await new Promise((r) => setImmediate(r));
    assert.deepEqual(JSON.parse(fs.readFileSync(file, 'utf8')), []);
  });
}
