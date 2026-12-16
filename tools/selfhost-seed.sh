#!/bin/sh
# 往已安装的 debug 包导入自举材料：sh tools/selfhost-seed.sh [--serial SERIAL] [--gradle-cache]
set -eu
pkg=com.letoy.agent.android
serial=
cache=false
sdk_root=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk_root" ]; then
  if [ -d "$HOME/Android/Sdk" ]; then sdk_root=$HOME/Android/Sdk
  elif [ -d "$HOME/tools/android-sdk" ]; then sdk_root=$HOME/tools/android-sdk
  else sdk_root=$HOME/Android/Sdk
  fi
fi
gradle_home=${GRADLE_USER_HOME:-}
if [ -z "$gradle_home" ]; then
  if [ -d "$HOME/.gradle/caches/modules-2" ]; then gradle_home=$HOME/.gradle
  elif [ -d "$HOME/tools/gradle-home/caches/modules-2" ]; then gradle_home=$HOME/tools/gradle-home
  else gradle_home=$HOME/.gradle
  fi
fi
keystore=$HOME/.android/debug.keystore
aapt2=$(ls "$sdk_root"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1 || true)
[ -n "$aapt2" ] || aapt2=$sdk_root/build-tools/36.0.0/aapt2
cache_dir=$gradle_home/caches/modules-2
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
tc_version=$(sed -n 's/.*"version": "\([^"]*\)".*/\1/p' "$script_dir/../workerd/selfhost/toolchain.json" | head -1)
while [ "$#" -gt 0 ]; do
  case "$1" in
    --gradle-cache) cache=true; shift ;;
    --serial|--tc-version|--keystore|--aapt2)
      [ "$#" -ge 2 ] || { echo 'selfhost-seed: 参数缺值' >&2; exit 1; }
      case "$1" in --serial) serial=$2 ;; --tc-version) tc_version=$2 ;; --keystore) keystore=$2 ;; --aapt2) aapt2=$2 ;; esac
      shift 2 ;;
    *) echo '用法：sh tools/selfhost-seed.sh [--serial SERIAL] [--gradle-cache] [--tc-version VER] [--keystore FILE] [--aapt2 FILE]' >&2; exit 1 ;;
  esac
done
case "$tc_version" in ''|*[!a-zA-Z0-9._-]*|.|..) echo 'selfhost-seed: 非法工具链版本' >&2; exit 1 ;; esac
adb_cmd() { if [ -n "$serial" ]; then adb -s "$serial" "$@"; else adb "$@"; fi; }
sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }
app_sh() { adb_cmd shell "run-as $pkg sh -c $(sq "$1")"; }
command -v adb >/dev/null || { echo 'selfhost-seed: 缺少 adb' >&2; exit 1; }
if ! adb_cmd shell "run-as $pkg id" >/dev/null 2>&1; then
  echo "selfhost-seed: 无法 run-as ${pkg}。仅支持已安装的 debug 包；release 包不可导入，请先安装 debug 包，并确认 adb 设备已授权。" >&2
  exit 1
fi
[ -f "$keystore" ] || { echo "selfhost-seed: 缺少 $keystore" >&2; exit 1; }
[ -f "$aapt2" ] || { echo "selfhost-seed: 缺少 $aapt2" >&2; exit 1; }
if [ "$cache" = true ]; then [ -d "$cache_dir" ] || { echo "selfhost-seed: 缺少 $cache_dir" >&2; exit 1; }; fi
local_tmp=$(mktemp -d)
remote_tmp=/data/local/tmp/letoy-selfhost-seed-$$
cleanup() { rm -rf "$local_tmp"; adb_cmd shell "rm -rf $(sq "$remote_tmp")" >/dev/null 2>&1 || true; }
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
adb_cmd shell "mkdir -p $(sq "$remote_tmp") && chmod 755 $(sq "$remote_tmp")"
adb_cmd push "$keystore" "$remote_tmp/debug.keystore"
adb_cmd push "$aapt2" "$remote_tmp/aapt2"
adb_cmd shell "chmod 644 $(sq "$remote_tmp/debug.keystore") $(sq "$remote_tmp/aapt2")"
app_sh "mkdir -p files/selfhost/android-home files/selfhost/tc/$tc_version/aapt2 files/selfhost/gradle-home/caches && cp $remote_tmp/debug.keystore files/selfhost/android-home/debug.keystore && chmod 600 files/selfhost/android-home/debug.keystore && cp $remote_tmp/aapt2 files/selfhost/tc/$tc_version/aapt2/aapt2 && chmod 755 files/selfhost/tc/$tc_version/aapt2/aapt2"
if [ "$cache" = true ]; then
  tar -czf "$local_tmp/modules-2.tar.gz" -C "$(dirname "$cache_dir")" modules-2
  adb_cmd push "$local_tmp/modules-2.tar.gz" "$remote_tmp/modules-2.tar.gz"
  adb_cmd shell "chmod 644 $(sq "$remote_tmp/modules-2.tar.gz")"
  app_sh "tar -xzf $remote_tmp/modules-2.tar.gz -C files/selfhost/gradle-home/caches"
fi
printf 'selfhost-seed: 已导入 android-home/debug.keystore、tc/%s/aapt2/aapt2%s\n' "$tc_version" "$(if [ "$cache" = true ]; then printf '、gradle-home/caches/modules-2'; fi)"
