'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { runClaude } = require('../lib/claude.cjs');
const { runCodex } = require('../lib/codex.cjs');

for (const [worker, run] of [['claude', runClaude], ['codex', runCodex]]) {
  for (const session of [undefined, 'old-session']) {
    for (const prompt of ['- 修复登录\n- 加测试', '--help', '-v', 'x'.repeat(200 * 1024)]) {
      test(`${worker} ${session ? '续聊' : '新轮'}：${prompt.length > 100 ? '200KB' : prompt} 通过 stdin 传入`, async (t) => {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-input-test-'));
        t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
        const cap = path.join(dir, 'stdin.txt');
        const bin = path.join(dir, worker);
        const event = worker === 'claude'
          ? { type: 'result', subtype: 'success', result: 'ok' }
          : { type: 'item.completed', item: { type: 'agent_message', text: 'ok' } };
        fs.writeFileSync(bin, `#!/bin/sh\ncat > '${cap}'\necho '${JSON.stringify(event)}'\n`);
        fs.chmodSync(bin, 0o700);
        const result = await run({ bin, prompt, session, onEvent: () => {}, onSpawn: (child) => {
          const args = child.spawnargs.slice(1);
          assert.equal(args.includes(prompt), false);
          assert.ok(args.every((a) => a.length < 1024));
          if (worker === 'claude') {
            assert.deepEqual(args.slice(0, 6),
              ['-p', '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose']);
            assert.deepEqual(args.slice(6), [...(session ? ['--resume', session] : []),
              '--permission-mode', 'bypassPermissions']);
          } else {
            assert.equal(args.at(-1), '-');
            assert.deepEqual(args.slice(0, session ? 3 : 1), session ? ['exec', 'resume', session] : ['exec']);
          }
        } });
        assert.equal(result.text, 'ok');
        const input = fs.readFileSync(cap, 'utf8');
        if (worker === 'claude') {
          assert.deepEqual(JSON.parse(input), { type: 'user',
            message: { role: 'user', content: [{ type: 'text', text: prompt }] } });
          assert.ok(input.endsWith('\n'));
        } else assert.equal(input, prompt);
      });
    }
  }
}
