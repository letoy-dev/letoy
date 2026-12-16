#!/usr/bin/env bash
# 把 claude-code 离线装进手机 rootfs（手机后台网络受限，
# 包在 dev 侧 npm pack 好推过去；正式流程走 App 内首启下载）。
# 前提：App 启动过（files/runtime-env.sh 已导出）；rootfs 已有 /opt/node。
# 用法: install-claude.sh <主包tgz> <平台包tgz> [adb-serial]
set -euo pipefail
cd "$(dirname "$0")"
MAIN="${1:?用法: install-claude.sh <主包tgz> <平台包tgz> [adb-serial]}"
PLAT="${2:?缺平台包tgz}"
SER="${3:-127.0.0.1:5555}"
PKG=com.letoy.agent.android

echo "推送两个 tgz（主包 + linux-arm64 平台二进制）…"
adb -s "$SER" push "$MAIN" /data/local/tmp/letoy-claude-main.tgz
adb -s "$SER" push "$PLAT" /data/local/tmp/letoy-claude-plat.tgz

echo "rootfs 内 npm 离线安装 …"
adb -s "$SER" shell "run-as $PKG sh -c 'set -e
  mkdir -p files/claude-pkg
  cp /data/local/tmp/letoy-claude-main.tgz files/claude-pkg/main.tgz
  cp /data/local/tmp/letoy-claude-plat.tgz files/claude-pkg/plat.tgz
  . ./files/runtime-env.sh
  export PROOT_LOADER PROOT_TMP_DIR LD_LIBRARY_PATH
  \"\$PROOT\" --link2symlink -0 -r \"\$ROOTFS\" -b /dev -b /proc -b /sys \
    -b \"\$PWD/files/claude-pkg\":/tmp/claude-pkg \
    -w /root /usr/bin/env -i HOME=/root PATH=/opt/node/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    TMPDIR=/tmp /opt/node/bin/npm install -g --no-audit --no-fund \
    /tmp/claude-pkg/main.tgz /tmp/claude-pkg/plat.tgz
  /opt/node/bin/node --version && ls /opt/node/bin/ | grep -i claude'"

adb -s "$SER" shell "rm -f /data/local/tmp/letoy-claude-main.tgz /data/local/tmp/letoy-claude-plat.tgz"
echo "完成：ssh 进去跑 claude --version 验证"
