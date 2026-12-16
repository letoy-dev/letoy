#!/usr/bin/env bash
# Pin the same ARM64 binary on every mirror. See nodejs.org/dist/v24.24.0/SHASUMS256.txt.
set -euo pipefail
cd "$(dirname "$0")"
DIST="${LETOY_NODE_DIST:-https://nodejs.org/dist}"
VER=v24.24.0
SHA=b6f6681e3560e4d61ffbcd6686e25640624276f4b6b28015647bbeee0fb9a5a8
DIR=build/node
mkdir -p "$DIR"
TARBALL=node-$VER-linux-arm64.tar.gz
check_node() { printf '%s  %s\n' "$SHA" "$1" | sha256sum -c -; }
if [[ ! -f "$DIR/$TARBALL" ]] || ! check_node "$DIR/$TARBALL"; then
  curl -fL --retry 3 -o "$DIR/$TARBALL.part" "$DIST/$VER/$TARBALL"
  check_node "$DIR/$TARBALL.part"
  mv "$DIR/$TARBALL.part" "$DIR/$TARBALL"
fi
rm -rf "$DIR/unpack" && mkdir -p "$DIR/unpack"
tar -xzf "$DIR/$TARBALL" -C "$DIR/unpack"
echo "Ready: $DIR/unpack/node-$VER-linux-arm64"
