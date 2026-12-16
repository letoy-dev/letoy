'use strict';
// 可选真实 CLI 回归：LETOY_TEST_CODEX_BIN=/path/to/codex node --test tests/codex-native.test.cjs
// 只连接本地假 Responses 服务，使用临时 HOME 和假 key，不读取用户认证、不调用真实模型。
const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { runCodex } = require('../lib/codex.cjs');
const { codexArgs, codexModelCatalog } = require('../lib/provider.cjs');

test('真实 Codex：GLM 目录→Bearer/Responses 请求→流式回复',
  { skip: !process.env.LETOY_TEST_CODEX_BIN, timeout: 120000 }, async (t) => {
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-native-home-'));
    const codexHome = path.join(home, '.codex'); fs.mkdirSync(codexHome);
    t.after(() => fs.rmSync(home, { recursive: true, force: true }));
    const requests = [];
    const server = http.createServer(async (req, res) => {
      if (req.method !== 'POST' || req.url !== '/v1/responses') {
        res.writeHead(404); res.end('{}'); return;
      }
      let raw = ''; for await (const chunk of req) raw += chunk;
      const body = JSON.parse(raw);
      requests.push({ body, authorization: req.headers.authorization });
      res.writeHead(200, { 'Content-Type': 'text/event-stream', Connection: 'close' });
      let sequence = 0;
      const emit = (type, data) => res.write(`event: ${type}\ndata: ${JSON.stringify({ type,
        sequence_number: sequence++, ...data })}\n\n`);
      const item = { id: 'msg_test', type: 'message', role: 'assistant', status: 'completed',
        content: [{ type: 'output_text', text: 'GLM reply', annotations: [] }] };
      emit('response.created', { response: { id: 'resp_test', object: 'response',
        status: 'in_progress', model: body.model, output: [] } });
      emit('response.output_item.added', { output_index: 0, item: { ...item, status: 'in_progress', content: [] } });
      emit('response.output_text.delta', { item_id: item.id, output_index: 0, content_index: 0, delta: 'GLM reply' });
      emit('response.output_item.done', { output_index: 0, item });
      emit('response.completed', { response: { id: 'resp_test', object: 'response',
        status: 'completed', model: body.model, output: [item],
        usage: { input_tokens: 1, output_tokens: 3, total_tokens: 4 } } });
      res.end();
    });
    await new Promise((r) => server.listen(0, '127.0.0.1', r));
    t.after(() => { server.close(); server.closeAllConnections(); });
    const p = { name: 'GLM test', baseUrl: `http://127.0.0.1:${server.address().port}/v1`, model: 'glm-test' };
    const events = [];
    const result = await runCodex({ prompt: 'Reply with one line', model: p.model, effort: 'high',
      bin: process.env.LETOY_TEST_CODEX_BIN,
      env: { HOME: home, CODEX_HOME: codexHome, LETOY_CODEX_KEY: 'local-fake-key' },
      args: [...codexArgs(p), '--cd', home], modelCatalog: codexModelCatalog(p),
      idleTimeoutMs: 20000, onEvent: (e) => events.push(e) });
    assert.equal(result.text, 'GLM reply');
    assert.equal(requests.length, 1);
    assert.equal(requests[0].authorization, 'Bearer local-fake-key');
    assert.equal(requests[0].body.model, p.model);
    assert.equal(requests[0].body.reasoning.effort, 'high');
    assert.equal(requests[0].body.text?.verbosity, undefined);
    assert.equal(requests[0].body.tools.some((tool) => tool.type === 'web_search'), false);
    assert.ok(events.some((e) => e.type === 'turn.completed'));
    // 真实 CLI 的新轮/续聊均支持 '-' 读 stdin；前导选项和大消息原样进入请求。
    for (const prompt of ['- 修复登录\n- 加测试', '--help', '-v', 'x'.repeat(200 * 1024)]) {
      const reply = await runCodex({ prompt, session: result.session, model: p.model, effort: 'high',
        bin: process.env.LETOY_TEST_CODEX_BIN,
        env: { HOME: home, CODEX_HOME: codexHome, LETOY_CODEX_KEY: 'local-fake-key' },
        args: codexArgs(p), modelCatalog: codexModelCatalog(p), idleTimeoutMs: 20000 });
      assert.equal(reply.text, 'GLM reply');
      assert.ok(requests.at(-1).body.input.some((item) => item.role === 'user'
        && item.content?.some((block) => block.text === prompt)));
    }
  });
