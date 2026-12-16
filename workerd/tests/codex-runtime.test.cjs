'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { runCodex } = require('../lib/codex.cjs');
const { codexBaseUrl, codexArgs, codexModelCatalog } = require('../lib/provider.cjs');

function fake(t, script) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-codex-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const bin = path.join(dir, 'codex');
  fs.writeFileSync(bin, '#!/bin/sh\n' + script + '\n');
  fs.chmodSync(bin, 0o700);
  return bin;
}

test('GLM 官方旧地址转 Responses，同源且不修改其他供应商路径', () => {
  for (const host of ['open.bigmodel.cn', 'api.z.ai']) {
    for (const route of ['/api/anthropic/', '/api/coding/paas/v4', '/api/paas/v4/chat/completions'])
      assert.equal(codexBaseUrl(`https://${host}${route}`), `https://${host}/api/v1`);
  }
  assert.equal(codexBaseUrl('https://proxy.example/api/anthropic'), 'https://proxy.example/api/anthropic');
  assert.equal(codexBaseUrl('https://proxy.example/path/v1/responses/'), 'https://proxy.example/path/v1');
  const args = codexArgs({ baseUrl: 'https://api.z.ai/api/v1', model: 'glm-test' }).join(' ');
  assert.match(args, /requires_openai_auth=false/);
  assert.match(args, /supports_websockets=false/);
  assert.match(args, /web_search="disabled"/);
  assert.match(args, /stream_idle_timeout_ms=60000/);
  assert.doesNotMatch(args, /sandbox_mode=/); // 权限在 adapter 公共参数注入，与 Provider 无关
});

test('缺 CA 的环境物化 node 根证书并注入 SSL_CERT_FILE；已有文件不覆盖', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-ca-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const ca = path.join(dir, 'ssl', 'ca-certificates.crt');
  process.env.LETOY_CA_FILE = ca;
  t.after(() => { delete process.env.LETOY_CA_FILE; });
  const seen = [];
  const bin = fake(t, `echo "{\\"type\\":\\"item.completed\\",\\"item\\":{\\"type\\":\\"agent_message\\",\\"text\\":\\"$SSL_CERT_FILE\\"}}"`);
  await runCodex({ bin, prompt: 'x', onEvent: (e) => {
    if (e.type === 'item.completed' && e.item?.type === 'agent_message') seen.push(e.item.text);
  } });
  assert.equal(seen[0], ca); // 假 CLI 收到的 SSL_CERT_FILE 即目标路径
  assert.match(fs.readFileSync(ca, 'utf8'), /BEGIN CERTIFICATE/);
  fs.writeFileSync(ca, 'CUSTOM-KEEP');
  await runCodex({ bin: fake(t, `echo '{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}'`), prompt: 'x' });
  assert.equal(fs.readFileSync(ca, 'utf8'), 'CUSTOM-KEEP');
});

test('GLM 目录声明推理及工具能力，临时文件仅本轮使用且收尾删除', async (t) => {
  const p = { model: 'glm-test', models: [{ id: 'glm-test', efforts: ['high', 'max'], defaultEffort: 'max' }] };
  const catalog = codexModelCatalog(p);
  assert.equal(catalog.models[0].support_verbosity, false);
  assert.equal(catalog.models[0].default_reasoning_summary, 'none');
  assert.deepEqual(catalog.models[0].supported_reasoning_levels.map((x) => x.effort), ['high', 'max']);
  assert.equal(codexModelCatalog({ model: 'gpt-test' }), null);
  let file;
  const bin = fake(t, `echo '{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}'`);
  await runCodex({ bin, prompt: 'test', modelCatalog: catalog, onSpawn: (child) => {
    const arg = child.spawnargs.find((a) => a.startsWith('model_catalog_json='));
    file = JSON.parse(arg.slice(arg.indexOf('=') + 1));
    assert.deepEqual(JSON.parse(fs.readFileSync(file)), catalog);
  } });
  assert.equal(fs.existsSync(file), false);
});

test('重连 error 后成功不误报失败，解析没有换行的末条 JSON', async (t) => {
  const bin = fake(t, `echo '{"type":"error","message":"Reconnecting 1/2"}'
echo '{"type":"item.updated","item":{"type":"agent_message","text":"hello"}}'
printf '%s' '{"type":"turn.completed"}'`);
  const events = [];
  assert.equal((await runCodex({ bin, onEvent: (e) => events.push(e) })).text, 'hello');
  assert.ok(events.some((e) => e.type === 'letoy.status' && e.phase === 'retrying'));
  assert.equal(events.at(-2).type, 'turn.completed');
});

test('turn.failed 不等 CLI 退出；错误脱敏并杀掉持管道的后代进程', async (t) => {
  const bin = fake(t, `echo '{"type":"turn.failed","error":{"message":"HTTP 401 Bearer sensitive-key"}}'
sleep 20`);
  let failedAt;
  await assert.rejects(runCodex({ bin, env: { LETOY_CODEX_KEY: 'sensitive-key' }, killGraceMs: 30,
    onEvent: event => { if (event.type === 'turn.failed') failedAt = performance.now(); } }),
    (e) => /401/.test(e.message) && !e.message.includes('sensitive-key'));
  assert.ok(performance.now() - failedAt < 1500);
});

test('只有 stderr 网络/心跳活动、无 item 事件的长轮不触发空闲超时', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  let child;
  const signals = [];
  const kill = process.kill.bind(process);
  t.mock.method(process, 'kill', (pid, sig) => { signals.push(sig); return kill(pid, sig); });
  t.after(() => { try { kill(-child.pid, 'SIGKILL'); } catch {} });
  const events = [];
  const result = runCodex({ bin: fake(t, 'cat > /dev/null; sleep 20'), effort: 'xhigh',
    onEvent: (e) => events.push(e), onSpawn: (c) => { child = c; } });
  // 每 3 分钟只有 stderr 活动，累计超过 xhigh 的 10 分钟空闲阈值。
  for (let i = 0; i < 5; i++) {
    t.mock.timers.tick(180000);
    child.stderr.emit('data', i % 2 ? 'network heartbeat\n' : 'Reconnecting\n');
  }
  assert.deepEqual(signals, []);
  assert.equal(events.some((e) => e.type.startsWith('item.')), false);
  child.stdout.emit('data', '{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}\n');
  child.emit('close', 0);
  assert.equal((await result).text, 'ok');
});

for (const [effort, timeout] of [
  ['low', 120000], ['medium', 240000], ['high', 480000], ['xhigh', 600000], [undefined, 120000],
]) {
  test(`完全静默按强度 ${effort || '默认'} 在 ${timeout / 1000} 秒空闲超时并清理目录`, async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
    let child, catalogFile;
    const signals = [];
    const kill = process.kill.bind(process);
    t.mock.method(process, 'kill', (pid, sig) => { signals.push(sig); return kill(pid, sig); });
    t.after(() => { try { kill(-child.pid, 'SIGKILL'); } catch {} });
    const result = runCodex({ bin: fake(t, 'cat > /dev/null; sleep 20'), effort, killGraceMs: 50,
      modelCatalog: codexModelCatalog({ model: 'glm-test' }), onSpawn: (c) => {
        child = c;
        const arg = c.spawnargs.find((a) => a.startsWith('model_catalog_json='));
        catalogFile = JSON.parse(arg.slice(arg.indexOf('=') + 1));
      } });
    const rejected = assert.rejects(result, new RegExp(`连续 ${timeout / 1000} 秒无活动，空闲超时`));
    t.mock.timers.tick(timeout - 1);
    assert.deepEqual(signals, []);
    t.mock.timers.tick(1);
    assert.deepEqual(signals, ['SIGTERM']);
    t.mock.timers.tick(50);
    assert.deepEqual(signals, ['SIGTERM', 'SIGKILL']);
    await rejected;
    assert.equal(fs.existsSync(catalogFile), false);
  });
}

test('显式 idleTimeoutMs 仍可覆盖强度默认值，超时原因脱敏', async (t) => {
  const bin = fake(t, `echo 'network heartbeat Bearer sensitive-key' >&2
sleep 20`);
  await assert.rejects(runCodex({ bin, effort: 'xhigh', idleTimeoutMs: 150, killGraceMs: 50,
    env: { LETOY_CODEX_KEY: 'sensitive-key' } }),
    (e) => /空闲超时/.test(e.message) && !e.message.includes('sensitive-key'));
});

test('退出成功但没有正文时报告明确错误', async (t) => {
  await assert.rejects(runCodex({ bin: fake(t, 'exit 0') }), /未返回回复正文/);
});
