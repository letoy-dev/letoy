'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { openStore } = require('../lib/store.cjs');

for (const hasSessionFields of [false, true]) test(`旧库（${hasSessionFields ? '已有 cwd 和 status' : '协议 11'}）升级：幂等加列、重启行回填、NULL 历史与损坏 steps`, (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-p12-migrate-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const file = path.join(dir, 'letoy.db');
  let db = new DatabaseSync(file);
  db.exec(`PRAGMA user_version = 1;
    CREATE TABLE sessions (id TEXT PRIMARY KEY, worker TEXT NOT NULL, worker_session TEXT,
      title TEXT NOT NULL DEFAULT '', ${hasSessionFields ? "cwd TEXT NOT NULL DEFAULT '/root'," : ''}
      created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL);
    CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,
      role TEXT NOT NULL, text TEXT NOT NULL, media TEXT, meta TEXT,
      ${hasSessionFields ? "status TEXT NOT NULL DEFAULT 'ok' CHECK (status IN ('ok','error','stopped'))," : ''}
      created_ms INTEGER NOT NULL);
    INSERT INTO sessions(id,worker,title,created_ms,updated_ms) VALUES ('s','claude','old',1,2);
    INSERT INTO messages(session_id,role,text,meta,created_ms) VALUES
      ('s','assistant','已中断（运行时重启）','{"status":"interrupted"}',1),
      ('s','assistant','历史正文',NULL,2);`);
  db.close();
  let store = openStore(dir);
  assert.equal(store.messages('s')[0].status, 'error'); assert.equal(store.messages('s')[1].status, 'ok');
  assert.equal(store.get('s').cwd, hasSessionFields ? '/root' : process.env.HOME || '/root');
  assert.ok(!('steps' in store.messages('s')[1]));
  const steps = [{ id: 't', seq: 0, kind: 'tool', name: 'Read', arg: '', title: '读取', status: 'ok' }];
  store.append('s', 'user', 'q'); store.append('s', 'assistant', 'a', null, null, { steps, status: 'stopped' });
  store.close();
  db = new DatabaseSync(file);
  assert.equal(db.prepare('PRAGMA user_version').get().user_version, 2);
  assert.ok(db.prepare('PRAGMA table_info(messages)').all().some((c) => c.name === 'steps'));
  db.prepare("UPDATE messages SET steps = 'broken' WHERE text = '历史正文'").run();
  // user_version=2 后不再猜测或回填带旧标记的新行。
  db.prepare("UPDATE messages SET status = 'ok' WHERE text = '已中断（运行时重启）'").run(); db.close();
  store = openStore(dir);
  assert.equal(store.messages('s')[0].status, 'ok'); assert.ok(!('steps' in store.messages('s')[1]));
  assert.deepEqual(store.messages('s').at(-1).steps, steps); assert.equal(store.messages('s').at(-1).status, 'stopped');
  assert.equal(store.messages('s').at(-2).status, null);
  assert.ok(store.create('codex').cwd); store.close();
});


test('codex acceptEdits 旧选择升级为此前实际使用的 full', (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'letoy-perm-migrate-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  let store = openStore(dir); store.setPermissionMode('codex', 'acceptEdits'); store.close();
  const db = new DatabaseSync(path.join(dir, 'letoy.db')); db.exec('PRAGMA user_version = 1'); db.close();
  store = openStore(dir); assert.equal(store.permissionMode('codex'), 'full'); store.close();
});
