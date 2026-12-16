#!/usr/bin/env bash
# 把 fetch-node.sh 解压的 node 重打包成 Android 端可解压形态（硬链展开：toybox tar
# 在 App 目录 link(2) 被拒），可选直接装进 rootfs 目录（Releases 烘焙用）。
# 用法: stage-node.sh [rootfs目录]  → build/node-staged.tar.gz
set -euo pipefail
cd "$(dirname "$0")"
SRC=build/node/unpack/node-v24.24.0-linux-arm64
[[ -x "$SRC/bin/node" ]] || { echo "先跑 fetch-node.sh" >&2; exit 1; }
OUT=build/node-staged.tar.gz

tar --hard-dereference --format=ustar -C "$SRC" -czf "$OUT" .
echo "打包完成：${OUT}（$(du -sh "$OUT" | cut -f1)）"

if [[ $# -ge 1 && -n "$1" ]]; then
  ROOT="$1"
  mkdir -p "$ROOT/opt/node" "$ROOT/usr/local/bin"
  tar -xzf "$OUT" -C "$ROOT/opt/node"
  ln -sf ../../opt/node/bin/node "$ROOT/usr/local/bin/node"
  echo "已装入 rootfs：$ROOT/opt/node（/usr/local/bin/node 软链）"
fi
