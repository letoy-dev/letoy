#!/usr/bin/env bash
[ -n "${BASH_VERSION:-}" ] || exec bash "$0" "$@"
set -euo pipefail
SELFHOST_SCRIPTS=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
export LETOY_SELFHOST=${LETOY_SELFHOST:-/opt/letoy-selfhost}
src=/root/projects/letoy
version_code=
name_suffix=
mirror=
while [ "$#" -gt 0 ]; do
  case "$1" in
    --src|--version-code|--name-suffix|--variant|--mirror)
      [ "$#" -ge 2 ] || { echo '{"error":true,"code":"invalid_argument","message":"参数缺值"}' >&2; exit 1; }
      case "$1" in
        --src) src=$2 ;;
        --version-code) version_code=$2 ;;
        --name-suffix) name_suffix=$2 ;;
        --variant) [ "$2" = debug ] || { echo '{"error":true,"code":"invalid_argument","message":"自举构建仅支持 debug 变体"}' >&2; exit 1; } ;;
        --mirror) [ "$2" = cn ] || { echo '{"error":true,"code":"invalid_argument","message":"只支持 --mirror cn"}' >&2; exit 1; }; mirror=cn ;;
      esac
      shift 2 ;;
    *) echo '{"error":true,"code":"invalid_argument","message":"未知参数"}' >&2; exit 1 ;;
  esac
done
step_id=preflight
step_title=环境自检
gradle=
started=$(date +%s)
step() {
  node -e 'console.log("::step " + JSON.stringify({id:process.argv[1],status:process.argv[2],title:process.argv[3]}))' "$step_id" "$1" "$step_title"
}
cleanup() {
  rc=$?
  trap - EXIT INT TERM
  if [ "$rc" -ne 0 ]; then
    step error
    if [ -n "$gradle" ]; then sh "$gradle" --stop || true
    elif [ -f "$LETOY_SELFHOST/tc/current/gradle/bin/gradle" ]; then sh "$LETOY_SELFHOST/tc/current/gradle/bin/gradle" --stop || true
    fi
  fi
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
step running
if [ ! -f "$LETOY_SELFHOST/tc/current/env.sh" ]; then
  echo '{"error":true,"code":"toolchain_corrupt","message":"缺少工具链 env.sh，请先安装工具链"}' >&2
  exit 1
fi
. "$LETOY_SELFHOST/tc/current/env.sh"
node - "$LETOY_SELFHOST" <<'NODE'
const fs = require('node:fs');
function fail(code, message) { console.error(JSON.stringify({error:true,code,message})); process.exit(1); }
const stat = fs.statfsSync(process.argv[2]);
if (stat.bavail * stat.bsize < 1.5 * 1024 ** 3) fail('low_disk', '构建需要至少 1.5 GiB 空闲空间');
const available = Number(fs.readFileSync('/proc/meminfo','utf8').match(/^MemAvailable:\s+(\d+)/m)?.[1] || 0);
if (available * 1024 < 2.2 * 1024 ** 3) fail('low_memory', '构建需要 MemAvailable 至少 2.2 GiB');
NODE
node "$SELFHOST_SCRIPTS/tc.cjs" verify
command -v git >/dev/null || { echo '{"error":true,"code":"need_runtime_update","message":"缺少 git，请更新 runtime"}' >&2; exit 1; }
step ok
step_id=src
step_title=记录源码版本
# 源码不在（新设备/清过 roothome）时先解 APK 自带的种子快照（selfhost-design
# §3.4），再走记录版本；已克隆/已解过则幂等跳过
if [ ! -d "$src/.git" ] && [ -f /workerd/selfhost-src/letoy-src.tar ]; then
  step running
  node "$SELFHOST_SCRIPTS/tc.cjs" source --src "$src"
  step ok
fi
step running
cd "$src"
commit=$(git rev-parse HEAD)
dirty=false
[ -z "$(git status --porcelain)" ] || dirty=true
if [ -z "$version_code" ]; then
  version_code=$(node - "$src/app/build.gradle.kts" "${LETOY_STATE_DIR:-/state}/app-info.json" <<'NODE'
const fs = require('node:fs');
const app = fs.readFileSync(process.argv[2], 'utf8').replace(/^\s*\/\/.*$/gm, '');
// versionCode 三种形态：整数、providers 覆盖的 elvis 默认值（selfhost §5.2）、getOrElse。
// 三段式版本号下 versionName 尾数恒等于 versionCode，兜底用它
const match = app.match(/versionCode\s*=\s*(\d+)/) || app.match(/versionCode[^\n]*\?:\s*(\d+)/) ||
  app.match(/versionCode[^\n]*getOrElse\(\s*(\d+)\s*\)/) || app.match(/versionName\s*=\s*"\d+\.\d+\.(\d+)"/);
if (!match) { console.error('{"error":true,"code":"manifest_incomplete","message":"无法解析仓库 versionCode"}'); process.exit(1); }
let installed = 0;
try { installed = JSON.parse(fs.readFileSync(process.argv[3], 'utf8')).versionCode || 0; } catch (e) { if(e.code !== 'ENOENT') throw e; }
if (!Number.isSafeInteger(Number(installed)) || Number(installed) < 0) throw new Error('app-info versionCode 无效');
console.log(Math.max(Number(match[1]), Number(installed)));
NODE
)
fi
case "$version_code" in ''|*[!0-9]*) echo '{"error":true,"code":"invalid_argument","message":"versionCode 必须为正整数"}' >&2; exit 1 ;; esac
[ "$version_code" -gt 0 ]
[ -n "$name_suffix" ] || name_suffix="-self.$(git rev-parse --short HEAD)"
expected_workerd=$(node -e 'const fs=require("node:fs");const m=fs.readFileSync("workerd/server.cjs","utf8").match(/VERSION = '\''([^'\'']+)'\''/);if(!m)process.exit(1);console.log(m[1])')
step ok
step_id=gradle
step_title=构建调试包
step running
mkdir -p "$GRADLE_USER_HOME"
if [ "$mirror" = cn ]; then : > "$GRADLE_USER_HOME/mirror-on"; else rm -f "$GRADLE_USER_HOME/mirror-on"; fi
wrapper_version=$(sed -En 's/.*gradle-([0-9.]*)-(bin|all)\.zip.*/\1/p' gradle/wrapper/gradle-wrapper.properties)
installed_version=$(node -e 'console.log(JSON.parse(require("node:fs").readFileSync(process.argv[1])).gradle.version)' "$LETOY_SELFHOST/tc/current/PLAN.json")
gradle="$LETOY_SELFHOST/tc/current/gradle/bin/gradle"
if [ "$installed_version" != "$wrapper_version" ]; then
  gradle=./gradlew
  echo "工具链 Gradle $installed_version 与 wrapper $wrapper_version 不同，回退 ./gradlew"
fi
set -- --console=plain "-PletoyVersionCode=$version_code" "-PletoyVersionNameSuffix=$name_suffix" :app:assembleDebug
# assets 释放后无可执行位；Gradle launcher/wrapper 均以 sh 调用。
sh "$gradle" "$@"
step ok
step_id=verify
step_title='校验 APK'
step running
apk="$PWD/app/build/outputs/apk/debug/app-debug.apk"
apk_info=$(sh "$SELFHOST_SCRIPTS/verify-apk.sh" "$apk" "$version_code" com.letoy.agent.android "$expected_workerd")
printf '%s\n' "$apk_info"
step ok
step_id=archive
step_title=归档产物
step running
node - "$SELFHOST_SCRIPTS/tc.cjs" "$LETOY_SELFHOST" "$apk" "$apk_info" "$commit" "$dirty" "$started" <<'NODE'
const fs = require('node:fs');
const path = require('node:path');
const [tc, root, apk, info, commit, dirty, started] = process.argv.slice(2);
const id = `${new Date().toISOString().replace(/[:.]/g, '-')}-${process.pid}`;
const dir = path.join(root, 'apks', id);
fs.mkdirSync(dir, {recursive:true});
fs.copyFileSync(apk, path.join(dir, 'app-debug.apk'));
fs.writeFileSync(path.join(dir, 'meta.json'), JSON.stringify({buildId:id,commit,dirty:dirty==='true',...JSON.parse(info),durationSeconds:Math.floor(Date.now()/1000)-Number(started)},null,2)+'\n');
require(tc).rotateApks(path.dirname(dir));
console.log(JSON.stringify({apk:path.join(dir,'app-debug.apk'),buildId:id}));
NODE
step ok
