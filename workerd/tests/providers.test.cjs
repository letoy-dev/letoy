'use strict';
// providers API + /chat 注入：一个 Provider=一条认证，key 只落库不外透；
// 激活的 Provider 翻译成 claude env / codex -c 参数，没配则走 CLI 自身登录。
const test = require('node:test');
const { loggedInHome } = require('./auth-fixture.cjs');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { DatabaseSync } = require('node:sqlite');
const { createApiServer } = require('../lib/api.cjs');
const { openStore } = require('../lib/store.cjs');
const { claudeEnv, claudeBaseUrl, codexEnv, codexArgs } = require('../lib/provider.cjs');

function fakeBin(lines) {
  const bin = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-fake-')), 'cli');
  fs.writeFileSync(bin, `#!/bin/sh\n${[].concat(lines).join('\n')}\n`);
  fs.chmodSync(bin, 0o755);
  return bin;
}

async function startApi(t) {
  loggedInHome(t);
  const store = openStore(fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-store-')));
  const server = createApiServer({ version: 'test', node: 'test', workers: () => [], store });
  const sock = path.join(os.tmpdir(), `letoy-prov-${process.pid}-${Math.random().toString(36).slice(2)}.sock`);
  await new Promise((r) => server.listen(sock, r));
  t.after(() => { server.close(); store.close(); });
  return { sock, store };
}

function json(sock, method, pathname, body) {
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? '' : JSON.stringify(body);
    const req = http.request(
      {
        socketPath: sock, method, path: pathname,
        headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {},
      },
      (res) => {
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve({ code: res.statusCode, body: raw ? JSON.parse(raw) : null }));
      },
    );
    req.on('error', reject);
    req.end(payload);
  });
}

async function chatText(sock, body) {
  const payload = JSON.stringify(body);
  return await new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath: sock, method: 'POST', path: '/chat', headers: { 'Content-Length': Buffer.byteLength(payload) } },
      (res) => {
        let raw = '';
        res.on('data', (d) => { raw += d; });
        res.on('end', () => resolve(raw.trim().split('\n').map((l) => JSON.parse(l)).at(-1)));
      },
    );
    req.on('error', reject);
    req.end(payload);
  });
}

const KEY = 'sk-test-abcd1234';

test('providers CRUD：创建即激活同Worker唯一，key 只给尾 4 位', async (t) => {
  const { sock } = await startApi(t);
  const bad = await json(sock, 'POST', '/providers', { name: '', worker: 'claude', baseUrl: 'https://x', apiKey: KEY });
  assert.equal(bad.code, 400);
  assert.equal((await json(sock, 'POST', '/providers', { name: 'a', worker: 'nope', baseUrl: 'https://x', apiKey: KEY })).code, 400);
  assert.equal((await json(sock, 'POST', '/providers', { name: 'a', worker: 'claude', baseUrl: 'ftp://x', apiKey: KEY })).code, 400);
  assert.equal((await json(sock, 'POST', '/providers', { name: 'a', worker: 'claude', baseUrl: 'https://x' })).code, 400);

  const made = await json(sock, 'POST', '/providers',
    { name: '302AI', worker: 'claude', baseUrl: 'https://api.302.ai', apiKey: KEY, model: 'opus' });
  assert.equal(made.code, 200);
  const id = made.body.provider.id;
  assert.equal(made.body.provider.active, true); // Worker首条自动激活
  assert.equal(made.body.provider.keyHint, `••••${KEY.slice(-4)}`);
  assert.ok(!JSON.stringify(made.body).includes(KEY)); // 明文 key 不出库

  const made2 = await json(sock, 'POST', '/providers',
    { name: '备用', worker: 'claude', baseUrl: 'https://b.example', apiKey: 'sk-other-xyz9' });
  const list = await json(sock, 'GET', '/providers');
  assert.deepEqual(list.body.providers.map((p) => [p.name, p.active]), [['302AI', true], ['备用', false]]);
  assert.deepEqual(list.body.providers[0].models, []); // 没给 models = 空目录

  // 切激活：同Worker互斥；deactivate 停用；未知路由不匹配 providers/<uuid>
  const sw = await json(sock, 'POST', `/providers/${made2.body.provider.id}/activate`);
  assert.deepEqual(sw.body.providers.map((p) => p.active), [false, true]);
  assert.equal((await json(sock, 'POST', `/providers/${id}/deactivate`)).code, 200);
  assert.deepEqual((await json(sock, 'GET', '/providers')).body.providers.map((x) => x.active), [false, true]);
  assert.equal((await json(sock, 'POST', `/providers/${id}/recompile`)).code, 404);

  // 更新：省 apiKey=保持；Worker不可改；404 分支
  const upd = await json(sock, 'POST', `/providers/${id}`,
    { name: '302AI 改名', baseUrl: 'https://api.302.ai/v1', model: '' });
  assert.equal(upd.code, 200);
  assert.equal(upd.body.provider.name, '302AI 改名');

  // 模型目录（协议 11 起结构化）：字符串/数组都收，清洗去重，每项带按家族推断的
  // efforts/defaultEffort（gpt 前缀四档，杂名三档），空串清空
  const withModels = await json(sock, 'POST', '/providers',
    { name: '目录', worker: 'codex', baseUrl: 'https://c.example', apiKey: KEY,
      models: 'gpt-x, gpt-y\ngpt-x ,  ' });
  assert.deepEqual(withModels.body.provider.models, [
    { id: 'gpt-x', name: 'gpt-x', efforts: ['low', 'medium', 'high', 'xhigh'], defaultEffort: 'high' },
    { id: 'gpt-y', name: 'gpt-y', efforts: ['low', 'medium', 'high', 'xhigh'], defaultEffort: 'high' },
  ]);
  // codex 只剩 responses：不发/发老默认 "chat" 都吸附成 responses，不能存个 CLI 拒载的值
  assert.equal(withModels.body.provider.wireApi, 'responses');
  const oldWire = await json(sock, 'POST', '/providers',
    { name: '老默认', worker: 'codex', baseUrl: 'https://d.example', apiKey: KEY, wireApi: 'chat' });
  assert.equal(oldWire.body.provider.wireApi, 'responses');
  const asArray = await json(sock, 'POST', `/providers/${withModels.body.provider.id}`,
    { name: '目录', baseUrl: 'https://c.example', models: ['m1', 'm1', 'm2'] });
  assert.deepEqual(asArray.body.provider.models.map((m) => m.id), ['m1', 'm2']);
  assert.deepEqual(asArray.body.provider.models[0].efforts, ['low', 'medium', 'high']);
  assert.equal((await json(sock, 'POST', `/providers/${withModels.body.provider.id}`,
    { name: '目录', baseUrl: 'https://c.example', models: '' })).body.provider.models.length, 0);
  assert.equal((await json(sock, 'POST', `/providers/${id}`, { name: 'x', baseUrl: 'https://x', worker: 'codex' })).code, 400);
  assert.equal((await json(sock, 'POST', '/providers/' + '0'.repeat(36), { name: 'x', baseUrl: 'https://x' })).code, 404);

  assert.equal((await json(sock, 'DELETE', `/providers/${made2.body.provider.id}`)).code, 200);
  assert.equal((await json(sock, 'DELETE', `/providers/${made2.body.provider.id}`)).code, 404);
});

test('编辑 Provider：省略 model/effort 保留选择，显式空串清空', async (t) => {
  const { sock, store } = await startApi(t);
  const made = await json(sock, 'POST', '/providers',
    { name: 'GLM', worker: 'codex', baseUrl: 'https://open.bigmodel.cn/api/coding/paas/v4',
      apiKey: KEY, model: 'glm-5', effort: 'high' });
  const id = made.body.provider.id;
  for (const fields of [
    { name: 'GLM 改名', baseUrl: 'https://api.z.ai/api/coding/paas/v4' },
    { name: 'GLM 换 Key', baseUrl: 'https://api.z.ai/api/coding/paas/v4', apiKey: 'sk-new-key' },
  ]) {
    const updated = await json(sock, 'POST', `/providers/${id}`, fields);
    assert.equal(updated.code, 200);
    assert.equal(updated.body.provider.model, 'glm-5');
    assert.equal(updated.body.provider.effort, 'high');
    assert.equal(store.selection('codex').model, 'glm-5');
    assert.equal(store.selection('codex').effort, 'high');
  }
  assert.equal(store.activeProvider('codex').apiKey, 'sk-new-key');
  process.env.LETOY_CODEX_BIN = fakeBin([
    `case "$*" in *'-m glm-5'*'model_reasoning_effort="high"'*) ;; *) exit 9;; esac`,
    `echo '{"type":"thread.started","thread_id":"provider-kept"}'`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}'`,
  ]);
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });
  assert.equal((await chatText(sock, { worker: 'codex', msg: 'hi' })).event, 'done');
  const cleared = await json(sock, 'POST', `/providers/${id}`,
    { name: 'GLM', baseUrl: 'https://api.z.ai/api/coding/paas/v4', model: '', effort: '' });
  assert.equal(cleared.body.provider.model, '');
  assert.equal(cleared.body.provider.effort, '');
});

test('/chat 注入 claude Provider：env 进 CLI，删光后回落到无注入', async (t) => {
  const { sock, store } = await startApi(t);
  const bin = fakeBin([
    `echo "{\\"type\\":\\"result\\",\\"subtype\\":\\"success\\",\\"session_id\\":\\"w1\\",\\"result\\":\\"base=$ANTHROPIC_BASE_URL key=$ANTHROPIC_AUTH_TOKEN model=$ANTHROPIC_MODEL\\"}"`,
  ]);
  process.env.LETOY_CLAUDE_BIN = bin;
  t.after(() => { delete process.env.LETOY_CLAUDE_BIN; });

  await json(sock, 'POST', '/providers',
    { name: '302AI', worker: 'claude', baseUrl: 'https://api.302.ai', apiKey: KEY, model: 'opus-5-5' });
  const done = await chatText(sock, { msg: 'hi', worker: 'claude' });
  assert.equal(done.event, 'done');
  assert.ok(done.session); // provider 不影响会话语义
  const [row] = store.list('claude');
  const text = store.messages(row.id).at(-1).text;
  assert.ok(text.includes('base=https://api.302.ai'), text);
  assert.ok(text.includes(`key=${KEY}`), text);
  assert.ok(text.includes('model=opus-5-5'), text);

  // 删掉激活的 Provider → 不再注入（env 为空），回落 CLI 自身登录
  const list = await json(sock, 'GET', '/providers');
  await json(sock, 'DELETE', `/providers/${list.body.providers[0].id}`);
  await chatText(sock, { msg: 'again', worker: 'claude', session: row.id });
  const rows = store.list('claude');
  const text2 = store.messages(rows[0].id).at(-1).text;
  assert.ok(text2.includes('base= key= model='), text2); // 三个 env 都空
});

test('/chat 注入 codex Provider：-c 参数 + 密钥环境变量', async (t) => {
  const { sock, store } = await startApi(t);
  const bin = fakeBin([
    // 参数里的 TOML 引号会砸坏 JSON，剥掉再塞进 text
    `r=$(echo "$*" | tr '\\n' ' ' | tr -d '"')`,
    `echo "{\\"type\\":\\"thread.started\\",\\"thread_id\\":\\"t1\\"}"`,
    `echo "{\\"type\\":\\"item.completed\\",\\"item\\":{\\"type\\":\\"agent_message\\",\\"text\\":\\"args=$r env=$LETOY_CODEX_KEY\\"}}"`,
  ]);
  process.env.LETOY_CODEX_BIN = bin;
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });

  await json(sock, 'POST', '/providers',
    { name: '302AI', worker: 'codex', baseUrl: 'https://api.302.ai/v1', apiKey: KEY, wireApi: 'responses' });
  const done = await chatText(sock, { msg: 'hi', worker: 'codex' });
  assert.equal(done.event, 'done');
  const [row] = store.list('codex');
  const text = store.messages(row.id).at(-1).text;
  assert.ok(text.includes('model_provider=letoy'), text);
  assert.ok(text.includes('model_providers.letoy.base_url=https://api.302.ai/v1'), text);
  assert.ok(text.includes('wire_api=responses'), text);
  assert.ok(text.includes(`env=${KEY}`), text);
  // resume 轮参数位也要对（exec resume <id> -c … --json msg）
  await chatText(sock, { msg: '二轮', worker: 'codex', session: row.id });
  const text2 = store.messages(row.id).at(-1).text;
  assert.ok(text2.includes('resume t1'), text2);
  assert.ok(text2.includes('model_provider=letoy'), text2);
});

test('provider.cjs 单元：转义与默认值', () => {
  const p = { name: 'a"b\\c', worker: 'claude', baseUrl: 'https://x/', apiKey: 'k', model: '', wireApi: 'chat' };
  assert.deepEqual(claudeEnv(p), { ANTHROPIC_BASE_URL: 'https://x', ANTHROPIC_AUTH_TOKEN: 'k' });
  assert.deepEqual(codexEnv(p), { LETOY_CODEX_KEY: 'k' });
  const args = codexArgs({ ...p, baseUrl: 'https://y"z' });
  assert.ok(args.includes('model_providers.letoy.base_url="https://y\\"z"'));
  assert.ok(args.join(' ').includes('wire_api="responses"')); // 新版 codex 只认 responses，chat 一律压掉
  assert.ok(!args.some((a) => a.startsWith('model='))); // 没 model 不加
});

test('store 迁移：老库里 codex 的 wire_api=chat 启动时吸附成 responses', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-mig-'));
  const seed = openStore(dir);
  seed.createProvider({ name: 'c', worker: 'claude', baseUrl: 'https://c.example', apiKey: 'k', model: '', models: '', wireApi: 'chat' });
  seed.createProvider({ name: 'x', worker: 'codex', baseUrl: 'https://x.example', apiKey: 'k', model: '', models: '', wireApi: 'chat' });
  seed.close();
  const reopened = openStore(dir);
  for (const p of reopened.listProviders()) {
    assert.equal(p.wireApi, p.worker === 'codex' ? 'responses' : 'chat');
  }
  reopened.close();
});

test('fetch-models（协议 11）：问端点要清单整表替换目录，选中模型被刷掉回默认档', async (t) => {
  // 假端点：/v1/models 带 effort.supported_levels（GLM 风格），Bearer 才认
  const upstream = http.createServer((req, res) => {
    if (!req.url.endsWith('/models') || req.headers.authorization !== `Bearer ${KEY}`) {
      res.writeHead(404); return res.end('{}');
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ data: [
      { id: 'glm-5.1', display_name: 'GLM-5.1', effort: { supported_levels: ['low', 'medium', 'high'], default_level: 'medium' } },
      { id: 'claude-opus-5-5' },
      { id: 'bad id!' }, // 非法 id 滤掉
    ] }));
  });
  await new Promise((r) => upstream.listen(0, '127.0.0.1', r));
  t.after(() => upstream.close());
  const base = `http://127.0.0.1:${upstream.address().port}/v1`;

  const { sock, store } = await startApi(t);
  const id = store.createProvider({ name: '假端点', worker: 'claude', baseUrl: base, apiKey: KEY, model: '', models: '', wireApi: 'chat' });
  store.activateProvider(id);
  store.setSelection('claude', { model: 'glm-4.6', effort: 'high' }); // 选中一个会被新目录刷掉的
  const r = await json(sock, 'POST', `/providers/${id}/fetch-models`);
  assert.equal(r.code, 200);
  assert.deepEqual(r.body.provider.models.map((m) => [m.id, m.efforts, m.defaultEffort]), [
    ['glm-5.1', ['low', 'medium', 'high'], 'medium'], // 端点给的档位与默认档
    ['claude-opus-5-5', ['low', 'medium', 'high', 'xhigh', 'max'], 'high'], // 没给就按家族推断
  ]);
  assert.ok(r.body.provider.modelsFetchedAt > 0);
  assert.ok(!('apiKey' in r.body.provider)); // 明文 key 不出库
  // 原选中的 glm-4.6 不在新目录 → 回默认档；强度是 Worker 层能力，保留
  assert.deepEqual(store.selection('claude'), { model: '', effort: 'high' });
  // 拉完再选新目录里的模型 + 该模型不支持的档 → 拒绝
  assert.equal((await json(sock, 'POST', '/workers/claude/selection',
    { model: 'glm-5.1', effort: 'xhigh' })).body.error, 'bad_effort');
  assert.equal((await json(sock, 'POST', '/workers/claude/selection',
    { model: 'glm-5.1', effort: 'medium' })).code, 200);
  // 再拉一次：选中模型这次在目录里，选择不被刷掉
  assert.equal((await json(sock, 'POST', `/providers/${id}/fetch-models`)).code, 200);
  assert.equal(store.selection('claude').model, 'glm-5.1');
  // 端点挂了 → 502 带原因
  upstream.close();
  await new Promise((r2) => setTimeout(r2, 50));
  const bad = await json(sock, 'POST', `/providers/${id}/fetch-models`);
  assert.equal(bad.code, 502);
  assert.ok(bad.body.error);
  // 未知 provider → 404
  assert.equal((await json(sock, 'POST', '/providers/' + '0'.repeat(36) + '/fetch-models')).code, 404);
});

test('store 迁移：协议 10 的 worker_prefs 选择搬进激活 Provider，models 逗号串转目录', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-mig11-'));
  const seed = openStore(dir);
  const id = seed.createProvider({ name: 'P', worker: 'claude', baseUrl: 'https://p.example', apiKey: 'k',
    model: '', models: 'gpt-a,gpt-b', wireApi: 'chat' });
  seed.activateProvider(id);
  seed.close();
  // 手工造协议 10 的老库形状：选择在 worker_prefs、models 还是逗号串、user_version=0
  const db = new DatabaseSync(path.join(dir, 'letoy.db'));
  db.exec(`
    INSERT INTO worker_prefs(worker, model, effort, updated_ms) VALUES ('claude', 'gpt-a', 'low', 1);
    UPDATE providers SET model = '', effort = '', models = 'gpt-a,gpt-b';
    PRAGMA user_version = 0;
  `);
  db.close();
  const reopened = openStore(dir);
  try {
    // 选择搬进了激活 Provider；目录升级成带 efforts 的 entries
    assert.deepEqual(reopened.selection('claude'), { model: 'gpt-a', effort: 'low' });
    const p = reopened.listProviders().find((x) => x.id === id);
    assert.deepEqual(p.models.map((m) => [m.id, m.efforts]), [
      ['gpt-a', ['low', 'medium', 'high', 'xhigh']],
      ['gpt-b', ['low', 'medium', 'high', 'xhigh']],
    ]);
    // user_version 已标：再开不重复搬（把 provider 行清掉也不该再拷回来）
    reopened.close();
    const db2 = new DatabaseSync(path.join(dir, 'letoy.db'));
    db2.exec("UPDATE providers SET model = '', effort = ''");
    db2.close();
    const third = openStore(dir);
    assert.deepEqual(third.selection('claude'), { model: '', effort: '' });
    third.close();
  } finally {
    try { reopened.close(); } catch {}
  }
});

test('Codex 拉目录→选择上报强度→聊天参数，失败保留已有目录', async (t) => {
  let failing = false;
  const upstream = http.createServer((req, res) => {
    if (failing || req.url !== '/proxy/v1/models') {
      res.writeHead(404); return res.end('{}');
    }
    res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify({ models: [{ slug: 'codex-test',
      supported_reasoning_efforts: [{ reasoning_effort: 'medium' }, { reasoning_effort: 'xhigh' }],
      default_reasoning_effort: 'xhigh' }] }));
  });
  await new Promise((r) => upstream.listen(0, '127.0.0.1', r));
  t.after(() => { upstream.close(); upstream.closeAllConnections(); });
  const bin = fakeBin([
    `case "$*" in *'model_reasoning_effort="xhigh"'*) ;; *) exit 9;; esac`,
    `echo '{"type":"item.completed","item":{"type":"agent_message","text":"ok"}}'`,
  ]);
  process.env.LETOY_CODEX_BIN = bin;
  t.after(() => { delete process.env.LETOY_CODEX_BIN; });
  const { sock, store } = await startApi(t);
  const id = store.createProvider({ name: 'Codex', worker: 'codex',
    baseUrl: `http://127.0.0.1:${upstream.address().port}/proxy/v1`, apiKey: KEY, wireApi: 'responses' });
  store.activateProvider(id);
  const fetched = await json(sock, 'POST', `/providers/${id}/fetch-models`);
  assert.equal(fetched.code, 200);
  assert.deepEqual(fetched.body.provider.models[0].efforts, ['medium', 'xhigh']);
  assert.equal((await json(sock, 'POST', '/workers/codex/selection',
    { model: 'codex-test', effort: 'xhigh' })).code, 200);
  assert.equal((await json(sock, 'POST', '/workers/codex/selection', { effort: 'low' })).code, 400);
  assert.equal((await json(sock, 'POST', '/chat', { worker: 'codex', msg: 'test', effort: 'low' })).code, 400);
  const done = await chatText(sock, { worker: 'codex', msg: 'test', effort: 'xhigh' });
  assert.equal(done.event, 'done');
  assert.equal(done.runtime.effort, 'xhigh');
  assert.equal(done.runtime.model, 'codex-test');
  failing = true;
  assert.equal((await json(sock, 'POST', `/providers/${id}/fetch-models`)).code, 502);
  assert.deepEqual(store.activeProvider('codex').models, fetched.body.provider.models);
});


test('claudeBaseUrl：去掉 /v1、/v1/messages，保留代理前缀', () => {
  for (const suffix of ['', '/', '/v1', '/v1/', '/v1/messages', '/v1/messages/']) {
    assert.equal(claudeBaseUrl(`https://x${suffix}`), 'https://x');
    assert.equal(claudeEnv({ baseUrl: `https://x/proxy${suffix}`, apiKey: KEY }).ANTHROPIC_BASE_URL, 'https://x/proxy');
  }
  assert.equal(claudeBaseUrl('https://x/api/anthropic'), 'https://x/api/anthropic');
  assert.equal(claudeBaseUrl('bad url'), 'bad url');
});

test('创建 activate 原子切换；省略 activate 和编辑保持原选择', async (t) => {
  const { sock, store } = await startApi(t);
  const fields = { name: 'A', worker: 'claude', baseUrl: 'https://example.test', apiKey: 'test' };
  const a = (await json(sock, 'POST', '/providers', fields)).body.provider.id;
  const b = (await json(sock, 'POST', '/providers', { ...fields, name: 'B' })).body.provider.id;
  assert.equal(store.activeProviderId('claude'), a);
  const events = [];
  let changed;
  const selectionChanged = new Promise((resolve) => { changed = resolve; });
  await new Promise((resolve, reject) => {
    const req = http.get({ socketPath: sock, path: '/events' }, (res) => {
      let buf = '';
      res.on('data', (d) => {
        buf += d;
        let i;
        while ((i = buf.indexOf('\n')) >= 0) {
          const event = JSON.parse(buf.slice(0, i));
          buf = buf.slice(i + 1);
          events.push(event);
          if (event.type === 'hello') resolve();
          if (event.type === 'selection.changed') changed();
        }
      });
    });
    req.on('error', reject);
    t.after(() => req.destroy());
  });
  const activated = await json(sock, 'POST', '/providers', { ...fields, name: 'C', activate: true });
  const c = activated.body.provider.id;
  await selectionChanged;
  assert.deepEqual(events.slice(1).map((e) => e.type), ['providers.changed', 'selection.changed']);
  assert.equal(events.at(-1).selection.providerId, c);
  assert.deepEqual(events.at(-1).effective, activated.body.effective);
  assert.equal(activated.body.selection.providerId, c);
  assert.equal(activated.body.effective.name, 'C');
  const workers = await json(sock, 'GET', '/workers');
  assert.equal(workers.body.workers[0].selection.providerId, c);
  const edited = await json(sock, 'POST', `/providers/${b}`, {
    name: 'B', baseUrl: fields.baseUrl, activate: true,
  });
  assert.equal(edited.code, 200);
  assert.equal(store.activeProviderId('claude'), c);
  assert.equal(store.listProviders().filter((p) => p.active).length, 1);
});

test('创建 activate：激活失败时整笔事务回滚', (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-activate-'));
  const store = openStore(dir);
  const db = new DatabaseSync(path.join(dir, 'letoy.db'));
  t.after(() => { db.close(); store.close(); fs.rmSync(dir, { recursive: true, force: true }); });
  const fields = { name: 'A', worker: 'claude', baseUrl: 'https://example.test', apiKey: 'test' };
  const a = store.createProvider(fields);
  db.exec(`CREATE TRIGGER fail_activation BEFORE UPDATE OF active ON providers
    WHEN NEW.name = 'Fail' AND NEW.active = 1 BEGIN SELECT RAISE(ABORT, 'activation failed'); END`);
  assert.throws(() => store.createProvider({ ...fields, name: 'Fail', activate: true }), /activation failed/);
  assert.deepEqual(store.listProviders().map((p) => p.id), [a]);
  assert.equal(store.activeProviderId('claude'), a);
  const b = store.createProvider({ ...fields, name: 'B', activate: true });
  assert.equal(store.activeProviderId('claude'), b);
});

test('fetch-models 502 带结构化 code/status/message，保留已拉取目录', async (t) => {
  const { sock, store } = await startApi(t);
  const id = store.createProvider({ name: 'A', worker: 'claude', baseUrl: 'https://example.test/v1', apiKey: 'test' });
  store.setProviderModels(id, [{ id: 'claude-test' }]);
  for (const [status, code] of [[401, 'models_auth_failed'], [403, 'models_auth_failed'], [404, 'models_not_found_v1'], [200, 'models_bad_json']]) {
    t.mock.method(global, 'fetch', async () => ({ status, text: async () => 'not json' }));
    const r = await json(sock, 'POST', `/providers/${id}/fetch-models`);
    assert.equal(r.code, 502);
    assert.equal(r.body.error, 'fetch_failed');
    assert.equal(r.body.code, code);
    if (status !== 200) assert.equal(r.body.status, status);
    if (status === 404) { assert.match(r.body.message, /可手填模型/); assert.match(r.body.message, /\/v1/); }
    assert.equal(store.activeProvider('claude').models[0].id, 'claude-test');
    t.mock.restoreAll();
  }
  for (const [name, code] of [['TimeoutError', 'models_timeout'], ['TypeError', 'network']]) {
    t.mock.method(global, 'fetch', async () => { throw Object.assign(new Error('fetch failed'), { name }); });
    const r = await json(sock, 'POST', `/providers/${id}/fetch-models`);
    assert.equal(r.body.error, 'fetch_failed');
    assert.equal(r.body.code, code);
    assert.ok(r.body.message);
    t.mock.restoreAll();
  }
});
