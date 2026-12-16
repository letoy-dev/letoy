#!/usr/bin/env bash
# 组装 App 首启下载的 runtime bundle（App 侧对应 RuntimeBootstrap.kt）：
# ubuntu-base + /opt/node + openssh-server(8023/仅密钥)；AI CLI 默认由 worker 安装器从 npm 现装
# 一次装进 staging rootfs，打成 Android toybox tar 可解压的 tar.gz + sha256 边车。
# 前置产物：build/workers.json。默认不把 Claude/Codex 打进 runtime；
#   只有显式 LETOY_INCLUDE_LEGACY_CLI=1 才走旧的离线 CLI 组装（仅供老流程复现）。
# 用法: make-runtime-bundle.sh [bundle版本串，默认取 app versionName]
set -euo pipefail
cd "$(dirname "$0")"
ROOTFS=build/bundle-rootfs
VER="${1:-$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' ../app/build.gradle.kts)}"
OUT=build/letoy-runtime.tar.gz
[[ "$VER" =~ ^[a-zA-Z0-9][a-zA-Z0-9._+-]*$ ]] || { echo "Invalid runtime version" >&2; exit 1; }
python3 validate-workers.py build/workers.json
if [[ -e "$ROOTFS" || -e build/offline-debs ]]; then
  echo "Use a clean build directory. Move bundle-rootfs and offline-debs aside before rebuilding." >&2
  exit 1
fi
./fetch-node.sh

# proot 参数对齐 App 侧 ProotRuntime.baseArgs；dev 侧用系统 proot 嵌套跑
# 仅 Termux 版 proot 支持 --link2symlink，标准 Ubuntu proot 跳过该参数；
# 在具备 sudo 的 ARM64 Linux（如 GitHub Actions ubuntu-24.04-arm）可设 LETOY_USE_CHROOT=1
# 直接走内核 chroot，避开 Ubuntu 24.04 arm64 下老版 proot 5.1.0 的 SIGSEGV。
run_in_rootfs() {
  if [[ "${LETOY_USE_CHROOT:-0}" == "1" ]]; then
    mkdir -p "$ROOTFS/dev" "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/tmp/debs"
    cp -a "$PWD/build/offline-debs/." "$ROOTFS/tmp/debs/"
    cp "$PWD/build/bundle-setup.sh" "$ROOTFS/tmp/setup.sh"
    local m
    cleanup_chroot_mounts() {
      for m in "$ROOTFS/sys" "$ROOTFS/proc" "$ROOTFS/dev"; do
        if mountpoint -q "$m" 2>/dev/null; then
          sudo umount -lf "$m" || true
        fi
      done
    }
    trap cleanup_chroot_mounts EXIT
    sudo mount --bind /dev "$ROOTFS/dev"
    sudo mount --bind /proc "$ROOTFS/proc"
    sudo mount --bind /sys "$ROOTFS/sys"
    sudo chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH=/usr/sbin:/usr/bin:/sbin:/bin \
      DEBIAN_FRONTEND=noninteractive /bin/sh -c 'cd /root && exec /bin/sh /tmp/setup.sh'
    cleanup_chroot_mounts
    trap - EXIT
    sudo chown -R "$(id -u):$(id -g)" "$ROOTFS"
    sudo find "$ROOTFS" -type d ! -perm -u+rwx -exec chmod u+rwx {} +
    sudo find "$ROOTFS" -type f ! -perm -u+r -exec chmod u+r {} +
  else
    local proot_link=()
    if proot --help 2>&1 | grep -q -- '--link2symlink'; then
      proot_link=(--link2symlink)
    fi
    proot ${proot_link[@]+"${proot_link[@]}"} -0 -r "$ROOTFS" -b /dev -b /proc -b /sys \
      -b "$PWD/build/offline-debs":/tmp/debs -b "$PWD/build/bundle-setup.sh":/tmp/setup.sh \
      -w /root /usr/bin/env -i HOME=/root PATH=/usr/sbin:/usr/bin:/sbin:/bin \
      DEBIAN_FRONTEND=noninteractive /bin/sh /tmp/setup.sh
  fi
}

echo "== 1/8 干净 rootfs =="
if [[ ! -d $ROOTFS ]]; then
  LETOY_UBUNTU_MIRROR="${LETOY_UBUNTU_MIRROR:-https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases}" \
    ./fetch-rootfs.sh "$ROOTFS" 24.04
fi

echo "== 2/8 净化：设备节点/fifo + resolv.conf =="
find "$ROOTFS" ! -type d ! -type f ! -type l -delete
printf 'nameserver 223.5.5.5\nnameserver 1.1.1.1\n' > "$ROOTFS/etc/resolv.conf"

echo "== 3/8 node → /opt/node =="
./stage-node.sh "$ROOTFS"

echo "== 4/8 openssh + adb + 自举基础工具离线闭包 =="
if [[ -z $(ls build/offline-debs/*.deb 2>/dev/null) ]]; then
  ./offline-debs.sh "$ROOTFS/var/lib/dpkg/status" openssh-server adb git unzip ca-certificates xz-utils perl-base
fi

echo "== 5/8 rootfs 内装 openssh + letoy 配置 =="
cat > build/bundle-setup.sh <<'SETUP'
#!/bin/sh
# 在 staging rootfs 内执行（嵌套 proot）：离线装 openssh、写 letoy 形态配置。
# 不生成宿主密钥（每台设备首启 SSH_ON 时 ssh-keygen -A 现生成）。
set -e
printf '%s\n' '#!/bin/sh' 'exit 101' > /usr/sbin/policy-rc.d && chmod +x /usr/sbin/policy-rc.d
dpkg -i /tmp/debs/*.deb > /tmp/letoy-dpkg.log 2>&1 || {
  tail -80 /tmp/letoy-dpkg.log >&2
  exit 1
}
audit=$(dpkg --audit)
if [ -n "$audit" ]; then printf '%s\n' "$audit" >&2; exit 1; fi
for pkg in openssh-server adb git unzip ca-certificates xz-utils perl-base; do
  [ "$(dpkg-query -W -f='${Status}' "$pkg")" = "install ok installed" ] || exit 1
done
node_ver=$(/opt/node/bin/node --version)
echo "Runtime: $node_ver" >&2
[ "$node_ver" = v24.24.0 ] || exit 1
/opt/node/bin/node -e "require('node:sqlite')"
rm -f /etc/ssh/ssh_host_*
mkdir -p /run/sshd /root/.ssh /etc/ssh/sshd_config.d
printf '%s\n' 'Port 8023' 'ListenAddress 127.0.0.1' 'PasswordAuthentication no' \
  'KbdInteractiveAuthentication no' 'PermitRootLogin prohibit-password' 'UsePAM no' \
  > /etc/ssh/sshd_config.d/00-letoy.conf
chmod 700 /root/.ssh
: > /root/.ssh/authorized_keys
chmod 600 /root/.ssh/authorized_keys
# 交互 shell（ssh 登录）里 node/claude 直接可用
printf '%s\n' 'export PATH=/opt/node/bin:$PATH' > /etc/profile.d/letoy.sh
echo BUNDLE_SSH_DONE
SETUP
run_in_rootfs

# AI CLI 改为 Worker 安装器从 npm 官方源现装；runtime 不再分发 Claude/Codex。
if [[ "${LETOY_INCLUDE_LEGACY_CLI:-0}" == "1" ]]; then
echo "== 6/8 claude-code（宿主侧手工组装，不走 npm） =="
# npm 在嵌套 proot 里解 345MB 要十几分钟还可能被掐；且 postinstall 的 link()
# 在 App 目录被 SELinux 拒必出坏链。npm 的产物布局其实就两步拷贝：
#   @anthropic-ai/claude-code/ ← 主包；bin/claude.exe ← 平台真二进制盖掉 500B
#   wrapper；/opt/node/bin/claude ← npm 风格相对软链。平台包目录本身不进
#   bundle（真拷已自足，省 345MB）。
NM="$ROOTFS/opt/node/lib/node_modules"
MAIN=$(ls build/claude-pkg/anthropic-ai-claude-code-[0-9]*.tgz | head -1)
PLAT=$(ls build/claude-pkg/anthropic-ai-claude-code-linux-arm64-*.tgz | head -1)
if [[ ! -d $NM/@anthropic-ai/claude-code ]]; then
  mkdir -p "$NM/@anthropic-ai"
  tar -xzf "$MAIN"
  cp -a package "$NM/@anthropic-ai/claude-code"
  rm -rf package
fi
tar -xzOf "$PLAT" package/claude > "$NM/@anthropic-ai/claude-code/bin/claude.exe"
chmod 755 "$NM/@anthropic-ai/claude-code/bin/claude.exe"
ln -sfn ../lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe \
  "$ROOTFS/opt/node/bin/claude"
echo "claude 组装完成（$(du -h "$NM/@anthropic-ai/claude-code/bin/claude.exe" | cut -f1)）"

echo "== 7/8 codex（宿主侧组装，去掉用不上的 voice 资源） =="
# 与 claude 同套路：主包 + 平台包目录，npm 布局手工落盘。平台包版本后缀
# （0.164.0-linux-arm64）不进普通 dist-tags，fetch-codex.sh 直下 tarball。
CODEX_VER="${LETOY_CODEX_VERSION:-0.164.0}"
if [[ ! -f build/codex-pkg/openai-codex-$CODEX_VER.tgz ||
      ! -f build/codex-pkg/openai-codex-$CODEX_VER-linux-arm64.tgz ]]; then
  ./fetch-codex.sh "$CODEX_VER"
fi
CODEX_MAIN=build/codex-pkg/openai-codex-$CODEX_VER.tgz
CODEX_PLAT=build/codex-pkg/openai-codex-$CODEX_VER-linux-arm64.tgz
CODEX_NM="$NM/@openai/codex"
if [[ ! -d $CODEX_NM ]]; then
  mkdir -p "$(dirname "$CODEX_NM")"
  tar -xzf "$CODEX_MAIN"
  cp -a package "$CODEX_NM" # 目标不存在=改名；先 mkdir $CODEX_NM 会多套一层 package/
  rm -rf package
  mkdir -p "$CODEX_NM/node_modules/@openai"
  tar -xzf "$CODEX_PLAT"
  cp -a package "$CODEX_NM/node_modules/@openai/codex-linux-arm64"
  rm -rf package
fi
# 语音宿主 + 整棵 GStreamer 运行库，手机聊天用不上（真要语音再拆成可选包）
rm -rf "$CODEX_NM/node_modules/@openai/codex-linux-arm64/vendor/aarch64-unknown-linux-musl/codex-resources/voice"
ln -sfn ../lib/node_modules/@openai/codex/bin/codex.js "$ROOTFS/opt/node/bin/codex"
echo "codex 组装完成（包体 $(du -sh "$CODEX_NM" | cut -f1)）"

else
  echo "跳过 claude-code/codex 组装（Worker 由 npm 现装）"
fi

echo "== 8/8 打包 + 校验和 =="
printf 'letoy-runtime %s\n' "$VER" > "$ROOTFS/etc/letoy-release"
mkdir -p "$ROOTFS/etc/letoy"
cp build/workers.json "$ROOTFS/etc/letoy/workers.json"
if compgen -G "$ROOTFS/etc/ssh/ssh_host_*" >/dev/null; then
  echo "Refusing runtime containing SSH host keys" >&2
  exit 1
fi
# proot bind 挂载点（/tmp/claude-pkg、/tmp/debs…）作为空目录留在 rootfs 里，清掉
rm -rf "$ROOTFS/tmp"/* 2>/dev/null || true
# dpkg 原子替换会留 *.dpkg-tmp / *.dpkg-new 残件，其中被 proot link2symlink
# 转成指向 /.l2s/ 的符号链接在宿主侧是死链（tar 会 EPERM 失败）。都是安装
# 中间产物，直接清掉；真身文件不受影响。注意别用 find -xtype l 检测断链——
# proot 环境下对相对符号链接会误报，裁判是 tar 本身：真断链它必失败
find "$ROOTFS" \( -name '*.dpkg-tmp' -o -name '*.dpkg-new' \) \( -type f -o -type l \) -delete 2>/dev/null || true
tar --owner=0 --group=0 --hard-dereference --format=ustar -czf "$OUT" -C "$ROOTFS" .
sha256sum "$OUT" | cut -d' ' -f1 > "$OUT.sha256"
tar -xzOf "$OUT" ./etc/letoy-release > "$OUT.version"
python3 verify-bundle.py build --write-packages
echo "完成：${OUT}（$(du -sh "$OUT" | cut -f1)，sha256 $(cat "$OUT.sha256")）"
