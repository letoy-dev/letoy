'use strict';
const fs = require('node:fs');
const path = require('node:path');

function toolchainEnv() {
  const root = process.env.LETOY_SELFHOST || '/opt/letoy-selfhost';
  try {
    const env = JSON.parse(fs.readFileSync(path.join(root, 'tc/current/env.json'), 'utf8'));
    if (!env || Array.isArray(env) || typeof env !== 'object' ||
        Object.values(env).some((v) => typeof v !== 'string')) return null;
    return env;
  } catch { return null; }
}

module.exports = { toolchainEnv };
