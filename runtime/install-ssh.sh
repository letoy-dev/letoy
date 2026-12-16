#!/usr/bin/env bash
# 手机 rootfs 里装 openssh-server 并配置成 letoy 形态：
# 8022 / 仅密钥 / 仅回环 / PasswordAuthentication no（正式版由 App 内首启装）。
# 包来源：runtime/offline-debs.sh 产出的 deb 目录（手机后台网络受限，离线装）。
# 前提：App 至少启动过一次（files/runtime-env.sh 已由 RuntimeService 导出）。
# 用法: install-ssh.sh [adb-serial] [公钥文件] [deb目录]
set -euo pipefail
cd "$(dirname "$0")"
SER="${1:-127.0.0.1:5555}"
PUBKEY="${2:-$HOME/.ssh/id_ed25519.pub}"
DEBS="${3:-build/offline-debs}"
PKG=com.letoy.agent.android
STAGE=$(mktemp -d)

cat > "$STAGE/setup.sh" <<'SETUP'
#!/bin/sh
# 在 rootfs 内执行（proot）：离线装 openssh-server 并写 letoy sshd 配置
set -e
# 容器标准做法：禁止 postinst 尝试启动服务
printf '%s\n' '#!/bin/sh' 'exit 101' > /usr/sbin/policy-rc.d
chmod +x /usr/sbin/policy-rc.d
dpkg -i /tmp/debs/*.deb
mkdir -p /run/sshd /root/.ssh
printf '%s\n' \
  'Port 8022' \
  'ListenAddress 127.0.0.1' \
  'PasswordAuthentication no' \
  'KbdInteractiveAuthentication no' \
  'PermitRootLogin prohibit-password' \
  'UsePAM no' > /etc/ssh/sshd_config.d/00-letoy.conf
ssh-keygen -A >/dev/null
chmod 700 /root/.ssh
touch /root/.ssh/authorized_keys
chmod 600 /root/.ssh/authorized_keys
echo SSH_SETUP_DONE
SETUP

echo "打包推送 deb + setup 脚本 + 公钥 …"
tar -czf "$STAGE/debs.tgz" -C "$DEBS" .
adb -s "$SER" push "$STAGE/debs.tgz" /data/local/tmp/letoy-debs.tgz
adb -s "$SER" push "$STAGE/setup.sh" /data/local/tmp/letoy-ssh-setup.sh
adb -s "$SER" push "$PUBKEY" /data/local/tmp/letoy-pubkey

echo "rootfs 内离线 dpkg …"
adb -s "$SER" shell "run-as $PKG sh -c 'set -e
  mkdir -p files/debs
  cp /data/local/tmp/letoy-ssh-setup.sh files/ssh-setup.sh
  cp /data/local/tmp/letoy-pubkey files/pubkey
  tar -xzf /data/local/tmp/letoy-debs.tgz -C files/debs
  . ./files/runtime-env.sh
  export PROOT_LOADER PROOT_TMP_DIR LD_LIBRARY_PATH
  \"\$PROOT\" --link2symlink -0 -r \"\$ROOTFS\" -b /dev -b /proc -b /sys \
    -b \"\$PWD/files/ssh-setup.sh\":/tmp/setup.sh -b \"\$PWD/files/debs\":/tmp/debs \
    -w /root /usr/bin/env -i HOME=/root PATH=/usr/sbin:/usr/bin:/sbin:/bin \
    DEBIAN_FRONTEND=noninteractive /bin/sh /tmp/setup.sh
  cat files/pubkey >> files/rootfs/root/.ssh/authorized_keys
  rm -rf files/debs files/ssh-setup.sh files/pubkey'"

adb -s "$SER" shell "run-as $PKG sh -c 'wc -l files/rootfs/root/.ssh/authorized_keys; ls files/rootfs/usr/sbin/sshd'"
adb -s "$SER" shell "rm -f /data/local/tmp/letoy-debs.tgz /data/local/tmp/letoy-ssh-setup.sh /data/local/tmp/letoy-pubkey"
rm -rf "$STAGE"
echo "完成：sshd 配置就绪（am start-foreground-service -a com.letoy.agent.android.action.SSH_ON 启动）"
