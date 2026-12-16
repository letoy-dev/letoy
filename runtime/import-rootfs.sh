#!/usr/bin/env bash
# 把净化后的 rootfs 推进手机并解压到 letoy App 的 files/rootfs（手动导入，
# debug 构建 run-as 可写私有目录）。用法: import-rootfs.sh <tar.gz> [adb-serial]
set -euo pipefail
TAR="${1:?用法: import-rootfs.sh <rootfs.tar.gz> [adb-serial]}"
SER="${2:-127.0.0.1:5555}"
PKG=com.letoy.agent.android

echo "推送到手机 …"
adb -s "$SER" push "$TAR" /data/local/tmp/letoy-rootfs.tar.gz
echo "run-as 解压到 files/rootfs …"
adb -s "$SER" shell "run-as $PKG sh -c 'rm -rf files/rootfs && mkdir -p files/rootfs && cd files/rootfs && tar -xzf /data/local/tmp/letoy-rootfs.tar.gz'"
adb -s "$SER" shell "rm -f /data/local/tmp/letoy-rootfs.tar.gz"
echo "校验 …"
adb -s "$SER" shell "run-as $PKG ls files/rootfs"
