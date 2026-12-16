#!/usr/bin/env bash
# 离线 deb 打包器：对着「目标 rootfs 的 dpkg status」解析闭包，只下载不安装。
# 场景：手机 rootfs（noble arm64）无法联网（后台网络限制）时，dev 侧下好包推回去。
# 用法: offline-debs.sh <目标status文件> <包名...>  → runtime/build/offline-debs/*.deb
set -euo pipefail
cd "$(dirname "$0")"
STATUS="${1:?用法: offline-debs.sh <目标status文件> <包名...>}"; shift
[[ $# -ge 1 ]] || { echo "没给包名" >&2; exit 1; }
MIRROR="${LETOY_UBUNTU_PORTS_MIRROR:-http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports}"
SUITE="${LETOY_UBUNTU_SUITE:-noble}"
WORK=build/apt-offline
OUT=build/offline-debs
rm -rf "$WORK" "$OUT"; mkdir -p "$WORK"/{etc/apt/sources.list.d,etc/apt/trusted.gpg.d,var/lib/{dpkg,apt/lists/partial},var/cache/apt/archives/partial} "$OUT"
cp "$STATUS" "$WORK/var/lib/dpkg/status"
# noble-updates 必须带上：闭包里 git→perl 链会撞 SRU 版本（release pocket 没有
# 配套的 perl-base），只有 release 源时 apt 解不出一致的一套
{ echo "deb [arch=arm64] $MIRROR $SUITE main universe"
  echo "deb [arch=arm64] $MIRROR $SUITE-updates main universe"; } > "$WORK/etc/apt/sources.list"

OPTS=(-o Dir::Etc::sourcelist="$PWD/$WORK/etc/apt/sources.list"
      -o Dir::Etc::sourceparts=-
      -o Dir::State::status="$PWD/$WORK/var/lib/dpkg/status"
      -o Dir::State::lists="$PWD/$WORK/var/lib/apt/lists"
      -o Dir::Cache="$PWD/$WORK/var/cache/apt"
      -o APT::Architecture=arm64
      -o Acquire::Languages=none)

echo "apt update（$SUITE arm64 @ ${MIRROR}）…"
apt-get "${OPTS[@]}" update -qq
echo "解析闭包并下载：$*"
apt-get "${OPTS[@]}" install -y --download-only --no-install-recommends -qq "$@"
mv "$WORK"/var/cache/apt/archives/*.deb "$OUT/"
echo "完成：${OUT}（$(ls "$OUT" | wc -l) 个 deb，$(du -sh "$OUT" | cut -f1)）"
