#!/usr/bin/env bash
# 下载 @openai/codex 主包 + linux-arm64 平台包到 build/codex-pkg。
# 平台包是版本后缀包（0.164.0-linux-arm64），packument 里能查到、直接装会 404，
# 但 tarball URL 可稳定直下；校验用 registry 的 dist.shasum（SHA-1）。
# 国内网络默认 npmmirror，可 LETOY_NPM_REGISTRY 覆盖。
# 用法: fetch-codex.sh [版本，默认 0.164.0]
set -euo pipefail
cd "$(dirname "$0")"
VER="${1:-0.164.0}"
REG="${LETOY_NPM_REGISTRY:-https://registry.npmmirror.com}"
DIR=build/codex-pkg
mkdir -p "$DIR"

fetch_one() { # $1=完整版本号
  local file="openai-codex-$1.tgz" shasum
  shasum=$(npm view "@openai/codex@$1" dist.shasum --registry="$REG")
  [[ -n "$shasum" ]] || { echo "registry 没给 $1 的 shasum" >&2; exit 1; }
  if [[ ! -f "$DIR/$file" ]]; then
    echo "下载 $file …"
    curl -fL --retry 3 -o "$DIR/$file" "$REG/@openai/codex/-/codex-$1.tgz"
  fi
  (cd "$DIR" && echo "$shasum  $file" | sha1sum -c -)
}

fetch_one "$VER"
fetch_one "$VER-linux-arm64"
echo "完成：${DIR}（$(du -sh "$DIR" | cut -f1)）"
