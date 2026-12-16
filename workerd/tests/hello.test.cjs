'use strict';
// 冒烟：起真 server.cjs 子进程，经 UDS 打 health/hello/404。
// 集成测试策略：不 mock 网络层，只隔离状态目录。
const { test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { spawn } = require('node:child_process');

const ROOT = path.join(__dirname, '..');

function get(sockPath, pathname) {
  return new Promise((resolve, reject) => {
    const req = http.get({ socketPath: sockPath, path: pathname }, (res) => {
      let data = '';
      res.on('data', (c) => { data += c; });
      res.on('end', () => resolve({ code: res.statusCode, body: JSON.parse(data) }));
    });
    req.on('error', reject);
    req.setTimeout(2000, () => req.destroy(new Error('timeout')));
  });
}

test('UDS health/hello 冒烟', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-workerd-'));
  const sock = path.join(dir, 'w.sock');
  const child = spawn(process.execPath, [path.join(ROOT, 'server.cjs')], {
    env: { ...process.env, LETOY_SOCK: sock, LETOY_STATE_DIR: path.join(dir, 'state') },
    stdio: 'ignore',
  });
  try {
    const deadline = Date.now() + 5000;
    for (;;) { // 等 socket 放行连接（listen 有毫秒级窗口）
      try { await get(sock, '/health'); break; }
      catch (e) {
        if (Date.now() > deadline) throw e;
        await new Promise((r) => setTimeout(r, 100));
      }
    }
    const health = await get(sock, '/health');
    assert.equal(health.code, 200);
    assert.equal(health.body.ok, true);

    const hello = await get(sock, '/hello');
    assert.equal(hello.code, 200);
    assert.equal(typeof hello.body.proto, 'number');
    assert.ok(Array.isArray(hello.body.workers));
    assert.deepEqual(hello.body.features, ['login', 'steps', 'status', 'permission', 'cwd', 'retry', 'caps', 'memory', 'phone', 'quota', 'images']);
    assert.equal(hello.body.workerd, health.body.workerd); // 不写死版本，避免每次 bump 都挂

    const missing = await get(sock, '/nope');
    assert.equal(missing.code, 404);
  } finally {
    child.kill();
  }
});
