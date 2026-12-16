#!/usr/bin/env bash
# 下载 ubuntu-base rootfs并解包到目标目录。
# 用法: fetch-rootfs.sh <目标目录> [大版本，默认 24.04]
# 镜像可用 LETOY_UBUNTU_MIRROR 覆盖（国内加速）。
set -euo pipefail
DEST="${1:?用法: fetch-rootfs.sh <目标目录> [大版本]}"
VER="${2:-24.04}"
BASE="${LETOY_UBUNTU_MIRROR:-https://cdimage.ubuntu.com/ubuntu-base/releases}/$VER/release"

# 目录里的小版本号会滚动（如 24.04.2），从列表里挑最新的 arm64 tarball
TARBALL=$(curl -fsSL "$BASE/" | grep -oE "ubuntu-base-${VER//./\\.}\.[0-9.]+-base-arm64\.tar\.gz" | sort -V | tail -1)
[ -n "$TARBALL" ] || { echo "在 $BASE/ 没找到 arm64 rootfs" >&2; exit 1; }

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
echo "下载 $BASE/$TARBALL …"
# 文件名保持原样：SHA256SUMS 按原名校验
curl -fL --retry 3 -o "$TMP/$TARBALL" "$BASE/$TARBALL"
curl -fsSL -o "$TMP/SHA256SUMS" "$BASE/SHA256SUMS"
# cdimage 的 SUMS 是「哈希 *文件名」格式（非标准双空格），两种都兼容
(cd "$TMP" && grep -E "[ *]$TARBALL\$" SHA256SUMS | tr -d '*' | sha256sum -c -)

mkdir -p "$DEST"
tar -xzf "$TMP/$TARBALL" -C "$DEST"
echo "rootfs 已解包到 ${DEST}（$(du -sh "$DEST" | cut -f1)）"
