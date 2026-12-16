'use strict';
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

function loggedInHome(t) {
  const home = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'letoy-auth-'));
  fs.mkdirSync(path.join(home, '.claude'));
  fs.writeFileSync(path.join(home, '.claude/.credentials.json'), JSON.stringify({ claudeAiOauth: { accessToken: 'test' } }));
  fs.mkdirSync(path.join(home, '.codex'));
  fs.writeFileSync(path.join(home, '.codex/auth.json'), JSON.stringify({ tokens: { access_token: 'test' } }));
  const old = process.env.HOME;
  process.env.HOME = home;
  t.after(() => { if (old === undefined) delete process.env.HOME; else process.env.HOME = old; fs.rmSync(home, { recursive: true, force: true }); });
  return home;
}
module.exports = { loggedInHome };
