'use strict';
// /health 活体指标：指标随 store/pty 变化，App 主页与
// CLI 靠它判断「真活着」而不只是 socket 在。
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:http');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');

/** 打 UDS 上的 GET，把 JSON body 解出来（复用 sessions.test.cjs 的姿势） */
function get(sock, pathname) {
  return new Promise((resolve, reject) => {
    const req = net.get({ socketPath: sock, path: pathname }, (res) => {
      let raw = '';
      res.on('data', (d) => { raw += d; });
      res.on('end', () => resolve({ code: res.statusCode, body: JSON.parse(raw) }));
    });
    req.on('error', reject);
  });
}

test('/health 指标：会话数随建会话长，uptime/pty 有形状', async (t) => {
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  const state = {
    version: 'test', node: 'test', workers: () => [], store,
    startedAt: Date.now() - 5000,
    ptyStats: () => ({ sessions: 1 }),
  };
  const server = createApiServer(state);
  const sock = path.join(os.tmpdir(), `letoy-hl-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });

  const before = await get(sock, '/health');
  assert.equal(before.code, 200);
  assert.equal(before.body.ok, true);
  assert.equal(before.body.workerd, 'test');
  assert.equal(before.body.ptySessions, 1);
  assert.ok(before.body.uptimeMs >= 5000);
  assert.equal(before.body.sessions, 0);
  assert.ok(before.body.dbBytes > 0); // 建库即有字节

  store.create('claude');
  const after = await get(sock, '/health');
  assert.equal(after.body.sessions, 1);
});

test('/health 老 state 形状（无 startedAt/ptyStats）不炸', async (t) => {
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  const server = createApiServer({ version: 't', node: 't', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-hl2-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });

  const r = await get(sock, '/health');
  assert.equal(r.code, 200);
  assert.equal(r.body.ok, true);
  assert.equal(r.body.uptimeMs, null);
  assert.equal(r.body.ptySessions, 0);
});
