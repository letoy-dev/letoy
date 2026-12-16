#!/usr/bin/env bash
# 从 Termux 仓库取 proot 二进制（Termux 维护的 Android 兼容 fork）。
# GPL 合规：proot 是 GPLv2+，打进 APK 分发时须随包提供对应源码。
# 用法: fetch-proot.sh <输出目录>
set -euo pipefail
OUT="${1:?用法: fetch-proot.sh <输出目录>}"
REPO="${LETOY_PROOT_REPO:-https://packages.termux.dev/apt/termux-main}"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

# Keep these versions in sync with docs/licenses/THIRD-PARTY-NOTICES.md.
# Termux may retire an old package. Fail instead of silently changing the binary.
# 查找固定版本 proot deb（pool 路径形如 pool/main/p/proot/proot_X.Y.Z_aarch64.deb）
DEB=proot_5.1.107.102_aarch64.deb
echo "下载 $REPO/pool/main/p/proot/$DEB …"
curl -fL --retry 3 -o "$TMP/proot.deb" "$REPO/pool/main/p/proot/$DEB"

# proot 动态依赖（Termux bionic 编译，不在 proot deb 里，单独取）：
# libtalloc + libandroid-shmem（shmem 模拟）
mkdir -p "$OUT"

fetch_deb_lib() { # $1=pool子目录 $2=包名前缀 $3=deb名
  local deb="${2}_${3}_aarch64.deb"
  echo "下载 $REPO/pool/main/$1/$deb …"
  curl -fL --retry 3 -o "$TMP/lib.deb" "$REPO/pool/main/$1/$deb"
  dpkg-deb -x "$TMP/lib.deb" "$TMP/lib"
  cp "$TMP/lib"/data/data/com.termux/files/usr/lib/*.so.* "$OUT/" 2>/dev/null || true
  cp "$TMP/lib"/data/data/com.termux/files/usr/lib/*.so "$OUT/" 2>/dev/null || true
  rm -rf "$TMP/lib" "$TMP/lib.deb"
}
fetch_deb_lib "libt/libtalloc" "libtalloc" "2.5.0"
fetch_deb_lib "liba/libandroid-shmem" "libandroid-shmem" "0.7"

dpkg-deb -x "$TMP/proot.deb" "$TMP/x"
cp "$TMP/x/data/data/com.termux/files/usr/bin/proot" "$OUT/proot"
# proot 需要 loader 与 proot 指令翻译脚本，一并带出
cp "$TMP/x/data/data/com.termux/files/usr/libexec/proot/loader" "$OUT/loader"
while read -r digest file; do
  name=${file##*/}
  case "$name" in libproot.so) name=proot ;; libproot_loader.so) name=loader ;; esac
  printf '%s  %s\n' "$digest" "$OUT/$name" | sha256sum -c -
done < "$(dirname "$0")/native.sha256"
echo "proot 已就位 $OUT/proot（GPL：随包附源码 https://proot-me.github.io）"
echo "产物：$(ls "$OUT")"
