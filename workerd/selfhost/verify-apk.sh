#!/bin/sh
set -eu
apk=${1:?用法：sh verify-apk.sh APK VERSION_CODE [PACKAGE] [WORKERD_VERSION]}
version_code=${2:?缺少 VERSION_CODE}
package=${3:-com.letoy.agent.android}
expected_workerd=${4:-}
root=${LETOY_SELFHOST:-/opt/letoy-selfhost}
error() { printf '%s\n' '{"error":true,"code":"apk_invalid","message":"APK 包名/版本/文件或 workerd VERSION 校验失败"}' >&2; exit 1; }
[ -f "$apk" ] || error
aapt2=${AAPT2:-$root/tc/current/aapt2/aapt2}
if [ ! -f "$aapt2" ] && [ -n "${ANDROID_HOME:-}" ]; then
  aapt2=$(find "$ANDROID_HOME/build-tools" -name aapt2 -type f | sort -V | tail -1)
fi
[ -n "$aapt2" ] && [ -f "$aapt2" ] || error
badging=$("$aapt2" dump badging "$apk") || error
entries=$(unzip -l "$apk" | awk '{print $4}') || error
for required in '^AndroidManifest\.xml$' '^classes[0-9]*\.dex$' '^assets/workerd/VERSION$' '^lib/arm64-v8a/libproot\.so$'; do
  printf '%s\n' "$entries" | grep -Eq "$required" || error
done
workerd_version=$(unzip -p "$apk" assets/workerd/VERSION) || error
[ -z "$expected_workerd" ] || [ "$workerd_version" = "$expected_workerd" ] || error
printf '%s\n' "$badging" | node -e '
let text="";process.stdin.setEncoding("utf8");process.stdin.on("data",d=>text+=d);process.stdin.on("end",()=>{
const m=text.match(/^package: name=\x27([^\x27]+)\x27 versionCode=\x27(\d+)\x27 versionName=\x27([^\x27]*)\x27/m);
if(!m || m[1]!==process.argv[2] || Number(m[2])!==Number(process.argv[1])) {
console.error(JSON.stringify({error:true,code:"apk_invalid",message:"aapt2 包名/versionCode 不匹配"}));process.exit(1);
}
console.log(JSON.stringify({package:m[1],versionCode:Number(m[2]),versionName:m[3],workerdVersion:process.argv[3]}));
});' "$version_code" "$package" "$workerd_version"
