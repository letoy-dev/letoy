'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { fetchModelList, fetchedModel } = require('../lib/models.cjs');

const response = (json, status = 200) => ({ status, text: async () => JSON.stringify(json) });

test('认证错误优先于后续 404，401/403 都提示 Key 无效或无权限', async (t) => {
  for (const status of [401, 403]) {
    let calls = 0;
    t.mock.method(global, 'fetch', async () => response({}, calls++ === 0 ? status : 404));
    await assert.rejects(fetchModelList({ baseUrl: 'https://example.test', apiKey: 'wrong' }),
      { message: 'Key 无效或无权限' });
    assert.equal(calls, 4);
    t.mock.restoreAll();
  }
});

test('全部 404 提示可手填模型；其它错误不被 404 覆盖', async (t) => {
  t.mock.method(global, 'fetch', async () => response({}, 404));
  await assert.rejects(fetchModelList({ baseUrl: 'https://example.test', apiKey: 'test' }),
    { message: '端点不提供模型清单，可手填模型名，不影响聊天' });
  let calls = 0;
  t.mock.method(global, 'fetch', async () => response({}, calls++ === 0 ? 500 : 404));
  await assert.rejects(fetchModelList({ baseUrl: 'https://example.test', apiKey: 'test' }), { message: '模型端点返回 HTTP 500' });
});

test('认证风格回退成功时仍返回模型清单', async (t) => {
  t.mock.method(global, 'fetch', async (url, opts) => opts.headers['x-api-key']
    ? response({ data: [{ id: 'gpt-test' }] }) : response({}, 401));
  const entries = await fetchModelList({ baseUrl: 'https://example.test', apiKey: 'test', endpoint: 'openai' });
  assert.equal(entries[0].id, 'gpt-test');
});

test('Codex 模型元数据：保留上报档位和默认档，过滤未知值并去重', () => {
  assert.deepEqual(fetchedModel({ id: 'gpt-test', display_name: 'Test',
    supported_reasoning_efforts: [{ reasoning_effort: 'medium' }, { reasoning_effort: 'xhigh' },
      { reasoning_effort: 'xhigh' }, { reasoning_effort: 'invalid' }], default_reasoning_effort: 'xhigh' }),
  { id: 'gpt-test', name: 'Test', efforts: ['medium', 'xhigh'], defaultEffort: 'xhigh' });
  assert.deepEqual(fetchedModel({ id: 'gpt-test', reasoning_efforts: ['none', 'minimal', 'high'] }).efforts, ['none', 'minimal', 'high']);
  for (const id of ['gpt-test', 'codex-test', 'openai/gpt-test'])
    assert.deepEqual(fetchedModel({ id }).efforts, ['low', 'medium', 'high', 'xhigh']);
});

test('智谱官方 supported_reasoning_levels/default_reasoning_level 元数据', () => {
  const model = fetchedModel({ id: 'glm-test', supported_reasoning_levels: [
    { effort: 'low' }, { effort: 'high' }, { effort: 'max' }], default_reasoning_level: 'max' });
  assert.deepEqual(model.efforts, ['low', 'high', 'max']);
  assert.equal(model.defaultEffort, 'max');
});

test('兼容目录包装、字符串和 slug，去重并过滤无效条目', async (t) => {
  const items = ['gpt-test', { slug: 'codex-test', supported_reasoning_efforts: ['high', 'xhigh'] },
    { id: 'gpt-test' }, null, { id: 'bad id!' }];
  for (const payload of [items, { data: items }, { models: items }, { result: { data: items } }, { data: { models: items } }]) {
    t.mock.method(global, 'fetch', async () => response(payload));
    const entries = await fetchModelList({ baseUrl: 'https://example.test/v1', apiKey: 'test', endpoint: 'openai' });
    assert.deepEqual(entries.map((m) => m.id), ['gpt-test', 'codex-test']);
    assert.deepEqual(entries[1].efforts, ['high', 'xhigh']);
    t.mock.restoreAll();
  }
});

test('完整 API 路径规范化，保留代理前缀且不带查询参数', async (t) => {
  for (const suffix of ['responses', 'chat/completions', 'models']) {
    t.mock.method(global, 'fetch', async (url, opts) => {
      assert.equal(url, 'https://example.test/proxy/v1/models');
      assert.equal(opts.headers.Authorization, 'Bearer test');
      assert.equal(opts.headers.Accept, 'application/json');
      return response({ data: [{ id: 'gpt-test' }] });
    });
    await fetchModelList({ baseUrl: `https://example.test/proxy/v1/${suffix}/?a=b`, apiKey: 'test', endpoint: 'openai' });
    t.mock.restoreAll();
  }
});

test('OpenAI 兄弟路径和 x-api-key 认证回退', async (t) => {
  const calls = [];
  t.mock.method(global, 'fetch', async (url, opts) => {
    calls.push(url);
    if (url === 'https://example.test/v1/models' && opts.headers['x-api-key'] === 'test')
      return response({ models: ['gpt-test'] });
    return response({}, 404);
  });
  const entries = await fetchModelList({ baseUrl: 'https://example.test/api/openai', apiKey: 'test', endpoint: 'openai' });
  assert.equal(entries[0].id, 'gpt-test');
  assert.ok(calls.includes('https://example.test/api/openai/v1/models'));
});

test('非 JSON 错误说明与整次探测时间预算', async (t) => {
  t.mock.method(global, 'fetch', async () => ({ status: 200, text: async () => '<html>login</html>' }));
  await assert.rejects(fetchModelList({ baseUrl: 'https://example.test/v1', apiKey: 'test' }), /不是 JSON/);
  let clock = 0, calls = 0;
  t.mock.method(Date, 'now', () => { clock += 30001; return clock; });
  t.mock.method(global, 'fetch', async () => { calls++; return response({}, 404); });
  await assert.rejects(fetchModelList({ baseUrl: 'https://example.test', apiKey: 'test' }), /60 秒/);
  assert.equal(calls, 1);
});
