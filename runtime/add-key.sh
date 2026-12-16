#!/usr/bin/env bash
# 往手机 rootfs 的 authorized_keys 追加公钥（bundle 自带的是
# 空文件，每台设备用谁的钥由装机时注入）。
# 前提：App 启动过（files/rootfs 就位）。
# 用法: add-key.sh [adb-serial] [公钥文件]
set -euo pipefail
cd "$(dirname "$0")"
SER="${1:-127.0.0.1:5555}"
PUBKEY="${2:-$HOME/.ssh/id_ed25519.pub}"
PKG=com.letoy.agent.android

adb -s "$SER" push "$PUBKEY" /data/local/tmp/letoy-pubkey
adb -s "$SER" shell "run-as $PKG sh -c 'set -e
  mkdir -p files/rootfs/root/.ssh && chmod 700 files/rootfs/root/.ssh
  cat /data/local/tmp/letoy-pubkey >> files/rootfs/root/.ssh/authorized_keys
  chmod 600 files/rootfs/root/.ssh/authorized_keys
  wc -l files/rootfs/root/.ssh/authorized_keys'"
adb -s "$SER" shell "rm -f /data/local/tmp/letoy-pubkey"
echo "完成：ssh -p 8023 root@127.0.0.1（先 adb forward tcp:8023 tcp:8023 或局域网直连）"
