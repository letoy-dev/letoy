#!/bin/sh
set -u
scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
root=${LETOY_SELFHOST:-/opt/letoy-selfhost}
if [ -f "$root/tc/current/env.sh" ]; then . "$root/tc/current/env.sh"; fi
result=0
report() {
  node -e 'console.log(JSON.stringify({check:process.argv[1],ok:process.argv[2]==="ok",message:process.argv[3]}))' "$1" "$2" "$3"
  [ "$2" = ok ] || result=1
}
for arg in "$@"; do
  case "$arg" in
    --stop-daemons)
      if [ -f "$root/tc/current/gradle/bin/gradle" ]; then sh "$root/tc/current/gradle/bin/gradle" --stop || result=1; fi
      # [G]/[K] 避免匹配 pkill 自己；只收 JVM 中的两类 daemon。
      pkill -f 'java.*(org.gradle.launcher.daemon.bootstrap.[G]radleDaemon|org.jetbrains.kotlin.daemon.[K]otlinCompileDaemon)' || true ;;
    --unlock)
      if [ -d "$root/gradle-home/caches" ]; then find "$root/gradle-home/caches" -type f -name '*.lock' -mmin +10080 -print -delete; fi ;;
    *) echo '{"error":true,"code":"invalid_argument","message":"用法：sh doctor.sh [--stop-daemons] [--unlock]"}' >&2; exit 1 ;;
  esac
done
if [ -n "${JAVA_HOME:-}" ] && [ -n "${ANDROID_HOME:-}" ] && [ -n "${GRADLE_USER_HOME:-}" ] && [ -n "${ANDROID_USER_HOME:-}" ]; then
  report env ok '自举环境已加载'
else report env error '缺少 JAVA_HOME/ANDROID_HOME/GRADLE_USER_HOME/ANDROID_USER_HOME'; fi
if node "$scripts/tc.cjs" verify; then report toolchain ok 'tc verify 通过'; else report toolchain error 'tc verify 失败'; fi
if node -e 'const s=require("node:fs").statfsSync(process.argv[1]);process.exit(s.bavail*s.bsize>=1.5*1024**3?0:1)' "$root"; then
  report disk ok '剩余空间至少 1.5 GiB'
else report disk error '剩余空间不足或目录不可读'; fi
if awk '/^MemAvailable:/{ok=($2>=2621440)} END{exit !ok}' /proc/meminfo; then report memory ok 'MemAvailable 至少 2.5 GiB'
else report memory error 'MemAvailable 不足 2.5 GiB'; fi
if git --version; then report git ok 'git 可用'; else report git error '缺少 git，请更新 runtime'; fi
socket=${ADB_SERVER_SOCKET:-}
case "$socket" in
  localfilesystem:*) if [ -S "${socket#localfilesystem:}" ]; then report adb ok "$socket"; else report adb error 'adb server socket 不存在'; fi ;;
  *) report adb error '未设置 localfilesystem 类型的 ADB_SERVER_SOCKET' ;;
esac
exit "$result"
