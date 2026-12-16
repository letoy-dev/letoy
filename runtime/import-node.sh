#!/usr/bin/env bash
# 把 node 推进手机 letoy App 的 rootfs/opt/node（手动导入，debug 构建 run-as 可写；
# 正式流程由 App 内首启下载替代）。用法: import-node.sh [tar.gz] [adb-serial]
set -euo pipefail
cd "$(dirname "$0")"
TAR="${1:-build/node-staged.tar.gz}"
SER="${2:-127.0.0.1:5555}"
PKG=com.letoy.agent.android

echo "推送到手机 …"
adb -s "$SER" push "$TAR" /data/local/tmp/letoy-node.tar.gz
echo "run-as 解压到 files/rootfs/opt/node …"
adb -s "$SER" shell "run-as $PKG sh -c 'mkdir -p files/rootfs/opt/node files/rootfs/usr/local/bin && tar -xzf /data/local/tmp/letoy-node.tar.gz -C files/rootfs/opt/node && ln -sf ../../opt/node/bin/node files/rootfs/usr/local/bin/node && ls files/rootfs/opt/node/bin'"
adb -s "$SER" shell "rm -f /data/local/tmp/letoy-node.tar.gz"
echo "完成（rootfs 里 /opt/node/bin/node）"
