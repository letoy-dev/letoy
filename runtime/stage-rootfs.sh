#!/usr/bin/env bash
# 净化 ubuntu-base rootfs 并打成 Android 端可解压的 tar.gz（发布到 Releases 的也是这个形态）：
# - 删设备节点/fifo：App 无 mknod 权限，toybox tar 解到这些条目会硬失败；
#   /dev 由 proot 启动时 bind 宿主覆盖，节点本身无用
# - 写基础 resolv.conf：proot 内 DNS（宿主 Android 无 /etc/resolv.conf 可 bind）
# 用法: stage-rootfs.sh <已解压的 rootfs 目录> <输出 tar.gz>
set -euo pipefail
ROOT="${1:?用法: stage-rootfs.sh <rootfs目录> <输出tar.gz>}"
OUT="${2:?用法: stage-rootfs.sh <rootfs目录> <输出tar.gz>}"

echo "删除设备节点/fifo …"
find "$ROOT" ! -type d ! -type f ! -type l -print -delete | wc -l

echo "写入 resolv.conf …"
printf 'nameserver 223.5.5.5\nnameserver 1.1.1.1\n' > "$ROOT/etc/resolv.conf"

echo "打包（ustar + 硬链展开：Android toybox tar 对 hardlink 的 link(2) 会 Permission denied）…"
tar --hard-dereference --format=ustar -czf "$OUT" -C "$ROOT" .
echo "完成：${OUT}（$(du -sh "$OUT" | cut -f1)）"
