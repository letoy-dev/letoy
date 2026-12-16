'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { claudeSteps, codexSteps, createTurn, toolArg, toolTitle } = require('../lib/steps.cjs');
const assistant = (id, content) => ({ type: 'assistant', message: { id, content } });
const item = (type, it) => ({ type: `item.${type}`, item: { id: 'i1', ...it } });

test('claude：混合内容块按原顺序，结果、权限拒绝更新同一快照', () => {
  const turn = createTurn({ worker: 'claude' });
  const e = assistant('m1', [
    { type: 'text', text: '先看看' }, { type: 'thinking', thinking: '分析\n细节' },
    { type: 'tool_use', id: 't1', name: 'Bash', input: { command: 'ls\npwd' } },
    { type: 'redacted_thinking' },
  ]);
  const steps = turn.apply(claudeSteps(e));
  assert.deepEqual(steps.map((s) => [s.seq, s.kind, s.status]), [[0, 'text', 'ok'], [1, 'thinking', 'ok'], [2, 'tool', 'running'], [3, 'thinking', 'ok']]);
  assert.equal(steps[2].arg, 'ls'); assert.equal(steps[2].title, '运行 ls');
  assert.equal(steps[1].id, 'm1#t1'); assert.equal(steps[3].detail, undefined);
  const result = turn.apply(claudeSteps({ type: 'user', message: { content: [
    { type: 'tool_result', tool_use_id: 't1', is_error: true, content: [{ type: 'text', text: 'blocked' }] },
  ] } }))[0];
  assert.equal(result.status, 'error'); assert.equal(result.detail.output, 'blocked');
  const denied = turn.apply(claudeSteps({ type: 'result', permission_denials: [{ tool_use_id: 't1' }] }))[0];
  assert.equal(denied.denied, true); assert.equal(denied.seq, 2); assert.equal(denied.detail.input, '{"command":"ls\\npwd"}');
  assert.equal(turn.denials(), 1); assert.equal(turn.toJSON().length, 4);
  assert.equal(steps[2].status, 'running', '旧快照不受后续更新影响');
});

test('codex：命令、文件、MCP、搜索、待办、思考映射及失败判断', () => {
  const normalize = (it) => createTurn().apply(codexSteps(item('completed', it)))[0];
  const cmd = normalize({ type: 'command_execution', command: 'npm test', aggregated_output: 'failed', exit_code: 1, status: 'completed' });
  assert.equal(cmd.name, 'Bash'); assert.equal(cmd.status, 'error'); assert.equal(cmd.detail.exit, 1);
  for (const [kind, name] of [['add', 'Write'], ['update', 'Edit'], ['delete', 'Delete']]) {
    const s = normalize({ type: 'file_change', changes: [{ path: 'a.js', kind }] });
    assert.equal(s.name, name); assert.deepEqual(s.detail.files, [{ path: 'a.js', kind }]);
  }
  const multi = normalize({ type: 'file_change', changes: [{ path: 'a', kind: 'add' }, { path: 'b', kind: 'update' }] });
  assert.equal(multi.name, 'Edit'); assert.equal(multi.arg, 'a 等 2 个文件');
  const mcp = normalize({ type: 'mcp_tool_call', server: 'docs', tool: 'search', arguments: { query: 'hello' }, result: { content: [{ type: 'text', text: 'found' }] } });
  assert.equal(mcp.name, 'mcp__docs__search'); assert.equal(mcp.title, 'docs · search hello'); assert.equal(mcp.detail.output, 'found');
  assert.equal(normalize({ type: 'mcp_tool_call', server: 's', tool: 't', error: { message: 'denied' } }).status, 'error');
  assert.equal(normalize({ type: 'web_search', query: 'node' }).title, '联网搜索 node');
  const todo = normalize({ type: 'todo_list', items: [{ text: 'done', completed: true }, { text: 'next', completed: false }] });
  assert.equal(todo.arg, '2 项（已完成 1）'); assert.equal(todo.detail.output, '[x] done\n[ ] next');
  assert.equal(normalize({ type: 'reasoning', text: 'think' }).kind, 'thinking');
  assert.deepEqual(codexSteps(item('completed', { type: 'error', message: 'oops' })), []);
});

test('codex item.updated：250ms 节流，终态不节流，快照保留最新内容', () => {
  let time = 0;
  const turn = createTurn({ now: () => time });
  const apply = (event, output) => turn.apply(codexSteps(item(event, { type: 'command_execution', command: 'build', aggregated_output: output })));
  assert.equal(apply('started', 'a').length, 1);
  time = 100; assert.equal(apply('updated', 'b').length, 0);
  assert.equal(turn.toJSON()[0].detail.output, 'b');
  time = 250; assert.equal(apply('updated', 'c').length, 1);
  time = 251; assert.equal(apply('completed', 'done').length, 1);
});

test('正文分段与标记：claude 拼块、codex 覆盖，text 不包含工具，标记不带正文', () => {
  const turn = createTurn({ worker: 'claude' });
  const feed = (id, text) => {
    const e = assistant(id, [{ type: 'text', text }]);
    turn.apply(claudeSteps(e)); return turn.text(e, text);
  };
  assert.equal(feed('m1', '先'), '先'); assert.equal(feed('m1', '看看'), '先看看');
  assert.equal(turn.text(assistant('m2', []), ''), null);
  assert.equal(feed('m3', '好了'), '先看看\n\n好了');
  const all = turn.toJSON(); assert.equal(all.length, 2); assert.equal(all[0].title, '先看看');
  assert.ok(all.every((s) => !s.detail));
  const codex = createTurn({ worker: 'codex' });
  const e = item('started', { type: 'agent_message', text: 'a' });
  codex.text(e, 'a'); codex.text(e, 'abc');
  assert.equal(codex.text(), 'abc');
  assert.equal(codex.text(item('completed', { id: 'i2' }), 'end'), 'abc\n\nend');
  codex.fullerText('x'); assert.equal(codex.text(), 'abc\n\nend');
});

for (const outcome of ['done', 'error', 'stopped']) test(`finalize ${outcome}：收口并返回广播快照`, () => {
  const turn = createTurn(); turn.apply(codexSteps(item('started', { type: 'command_execution', command: 'sleep' })));
  const s = turn.finalize(outcome)[0];
  assert.equal(s.status, 'error'); assert.equal(s.detail.output, outcome === 'stopped' ? '已中断' : '未完成');
  assert.equal(turn.finalize(outcome).length, 0);
});

test('字段上限：arg/title/input/output 截断、保留输出首尾，JSON 不超过 96KB', () => {
  const turn = createTurn();
  const input = '中'.repeat(2000), output = '首'.repeat(3000) + '尾'.repeat(3000);
  turn.apply(claudeSteps(assistant('m', [{ type: 'tool_use', id: 't', name: 'Bash', input: { command: input } }])));
  turn.apply(claudeSteps({ type: 'user', message: { content: [{ type: 'tool_result', tool_use_id: 't', content: output }] } }));
  const s = turn.toJSON()[0]; assert.ok(Array.from(s.arg).length <= 200); assert.ok(Array.from(s.title).length <= 80);
  assert.ok(Buffer.byteLength(s.detail.input) <= 1024); assert.ok(Buffer.byteLength(s.detail.output) <= 2048);
  assert.ok(s.detail.output.startsWith('首')); assert.ok(s.detail.output.endsWith('尾')); assert.match(s.detail.output, /省略 \d+ 字/); assert.equal(s.detail.truncated, true);
  for (let i = 0; i < 310; i++) turn.apply(codexSteps(item('completed', { id: `cmd${i}`, type: 'command_execution', command: 'ls', aggregated_output: 'x'.repeat(2048) })));
  const all = turn.toJSON(); assert.ok(all.length <= 300); assert.equal(all[0].id, 't'); assert.equal(all.at(-1).id, 'cmd309');
  assert.ok(all.some((s) => /省略 \d+ 步/.test(s.title))); assert.ok(Buffer.byteLength(JSON.stringify(all)) <= 96 * 1024);
});

test('工具摘要唯一来源：路径、第一字符串、规范动词和 MCP', () => {
  assert.equal(toolArg('Read', { file_path: require('node:os').homedir() + '/a' }), '~/a');
  assert.equal(toolArg('other', { count: 2, query: 'hi\nthere' }), 'hi');
  assert.equal(toolTitle('Read', '~/a'), '读取 ~/a'); assert.equal(toolTitle('mcp__s__t', 'q'), 's · t q');
});


test('96KB 上限：大量中文摘要和输入也能限制快照大小', () => {
  const turn = createTurn();
  for (let i = 0; i < 300; i++) turn.apply(codexSteps(item('completed', { id: `long${i}`, type: 'command_execution', command: '中'.repeat(1000), aggregated_output: '文'.repeat(1000) })));
  assert.ok(Buffer.byteLength(JSON.stringify(turn.toJSON())) <= 96 * 1024);
});

test('真实 Codex 0.164.0 事件样本：命令 running→ok 与正文标记', () => {
  const fixture = require('./fixtures/codex-steps.json');
  const turn = createTurn({ worker: 'codex' });
  const events = fixture.events.flatMap((e) => turn.apply(codexSteps(e)));
  assert.deepEqual(events.map((s) => [s.id, s.kind, s.status]),
    [['item_0', 'tool', 'running'], ['item_0', 'tool', 'ok'], ['item_1', 'text', 'ok']]);
  assert.equal(events[1].detail.exit, 0); assert.equal(events[1].detail.output, 'letoy_step_fixture');
});


test('permission_denials 缺 tool_use_id 时仍按条数计数，重复 result 不重复计数', () => {
  const turn = createTurn();
  const e = { type: 'result', permission_denials: [{ tool_name: 'Bash' }, { tool_name: 'Write' }] };
  turn.apply(claudeSteps(e)); turn.apply(claudeSteps(e)); assert.equal(turn.denials(), 2);
});

test('思考全文（0.24）：上限放宽到 32KB 不截断常规长度，超长保留首尾；落库超限先删工具输出', () => {
  const turn = createTurn();
  const think = '想'.repeat(5000); // 15KB：工具口径会被截，思考口径应完整保留
  const [t] = turn.apply(claudeSteps(assistant('m', [{ type: 'thinking', thinking: think }])));
  assert.equal(t.detail.output, think); assert.equal(t.detail.truncated, undefined);
  const [long] = turn.apply(claudeSteps(assistant('m2', [{ type: 'thinking', thinking: '首'.repeat(8000) + '尾'.repeat(8000) }])));
  assert.ok(Buffer.byteLength(long.detail.output) <= 32768 + 64); assert.ok(long.detail.output.startsWith('首'));
  assert.ok(long.detail.output.endsWith('尾')); assert.equal(long.detail.truncated, true);
  for (let i = 0; i < 60; i++) turn.apply(codexSteps(item('completed', { id: `cmd${i}`, type: 'command_execution', command: 'ls', aggregated_output: 'x'.repeat(2048) })));
  const all = turn.toJSON(); assert.ok(Buffer.byteLength(JSON.stringify(all)) <= 96 * 1024);
  assert.equal(all.find((s) => s.id === 'm#t0').detail.output, think);
});

test('agy 思考流式：250ms 节流生效、超 32KB 不递归嵌套省略标记、finalize 保留思考全文', () => {
  const { agySteps } = require('../lib/steps.cjs');
  let now = 1000;
  const turn = createTurn({ worker: 'agy', now: () => now });
  const emitted = [];
  // 快速连续推 120 次 400B 增量（总计 ~48KB，跨度仅 1.2s）：节流生效且省略标记只出现一次
  for (let i = 0; i < 120; i++) {
    now += 10;
    const chunk = i === 0 ? 'HEAD_' + 'a'.repeat(395) : (i === 119 ? 'b'.repeat(395) + '_TAIL' : 'm'.repeat(400));
    emitted.push(...turn.apply(agySteps({
      event: 'step_update',
      step_update: { step_index: 1, state: 'ACTIVE', step_type: 'agent_response', thinking_delta: chunk },
    })));
  }
  // 1200ms 内 250ms 节流，最多发 6 次（首包 + 4~5 次）
  assert.ok(emitted.length <= 7, `expected throttled <=7, got ${emitted.length}`);
  assert.equal(emitted[0].status, 'running');
  // finalize 收口：思考步转为 ok 且保留头尾，不覆写成「未完成」
  const fin = turn.finalize('done');
  const tStep = fin.find((s) => s.kind === 'thinking');
  assert.ok(tStep);
  assert.equal(tStep.status, 'ok');
  assert.ok(tStep.detail.output.startsWith('HEAD_'));
  assert.ok(tStep.detail.output.endsWith('_TAIL'));
  assert.equal(tStep.detail.truncated, true);
  assert.equal((tStep.detail.output.match(/省略 \d+ 字/g) || []).length, 1);
  assert.ok(Buffer.byteLength(tStep.detail.output) <= 32768 + 64);
});

test('agy 多步工具调用后 result.response 不重复覆写末段正文', () => {
  const turn = createTurn({ worker: 'agy' });
  const p1 = turn.text({
    event: 'step_update',
    step_update: { step_index: 0, state: 'ACTIVE', step_type: 'agent_response', text_delta: '第一段' },
  }, '第一段');
  assert.equal(p1, '第一段');
  const p2 = turn.text({
    event: 'step_update',
    step_update: { step_index: 101, state: 'ACTIVE', step_type: 'agent_response', text_delta: '第二段' },
  }, '第二段');
  assert.equal(p2, '第一段\n\n第二段');
  // 轮末 result 带整轮全文，不应把末段覆写成整轮全文导致「第一段\n\n第一段\n\n第二段」
  const p3 = turn.text({
    event: 'result',
    result: { status: 'SUCCESS', response: '第一段\n\n第二段' },
  }, '第一段\n\n第二段');
  assert.equal(p3, '第一段\n\n第二段');
  // 无 delta 仅 result（如 headless 单段）仍应正常采纳
  const t2 = createTurn({ worker: 'agy' });
  assert.equal(t2.text({ event: 'result', result: { status: 'SUCCESS', response: '仅结论' } }, '仅结论'), '仅结论');
});
