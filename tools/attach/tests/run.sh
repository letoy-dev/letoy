#!/bin/sh
# adb 免痕接入脚本冒烟（无需手机）：假 content/am + util-linux script(1) 造 pty，
# 用 dash（最接近安卓 mksh 的 POSIX sh）按真实用法「content read … | sh -s <mode>」喂脚本。
set -u
if ! command -v setsid >/dev/null 2>&1 || ! script -qec true /dev/null >/dev/null 2>&1; then
	echo "SKIP: tools/attach/tests/run.sh requires util-linux script (-c) and setsid"
	exit 0
fi
HERE=$(cd "$(dirname "$0")" && pwd)
SCRIPT=$HERE/../../../app/src/main/assets/attach/letoy-attach.sh
SH=${TEST_SH:-dash}
pass=0; fail=0
ok() { pass=$((pass + 1)); echo "  ok  $1"; }
ng() { fail=$((fail + 1)); echo "  NG  $1"; }

# run <mode-args> [stdin-text] → 设置 OUT / LOG / DIR
run() {
	DIR=$(mktemp -d)
	export FAKE_DIR=$DIR FAKE_LOG=$DIR/log
	: >"$FAKE_LOG"
	export PATH="$HERE/fakes:$PATH"
	# script 给一个真 pty；stdin 管道里的文字会作为「键盘输入」送进 pty
	OUT=$(printf '%s' "${2:-}" | script -qec "cat '$SCRIPT' | $SH -s $1" /dev/null 2>&1 | tr -d '\r')
	LOG=$(cat "$FAKE_LOG")
}
has() { case $1 in *"$2"*) return 0 ;; *) return 1 ;; esac; }

echo "== shell 模式"
FAKE_MODE=ok FAKE_OUT_SECS=1 run "" "typed-keys"
has "$OUT" "已进入 letoy 的 Ubuntu" && ok "打印进入提示" || ng "缺进入提示: $OUT"
has "$OUT" "hello-from-phone" && has "$OUT" "bye" && ok "输出管道到屏幕" || ng "输出没到: $OUT"
has "$LOG" "--method pty-open --arg shell " && ok "pty-open 带 shell 与尺寸" || ng "pty-open 参数: $LOG"
has "$LOG" "content read --uri content://com.letoy.agent.android.remote/pty/abc123/out" && ok "读 out 管道" || ng "未读 out: $LOG"
has "$LOG" "content write --uri content://com.letoy.agent.android.remote/pty/abc123/in" && ok "写 in 管道" || ng "未写 in: $LOG"
has "$(cat "$DIR/typed" 2>/dev/null)" "typed-keys" && ok "键盘输入送到 in 管道" || ng "输入没送到: $(cat "$DIR/typed" 2>/dev/null)"
has "$LOG" "--method pty-close --arg abc123" && ok "结束时关会话" || ng "没关会话: $LOG"
has "$OUT" "已断开 letoy" && ok "打印断开提示" || ng "缺断开提示"
has "$LOG" "am start" && ng "运行时在线却拉起了 App" || ok "运行时在线不拉起 App"

echo "== cli 模式"
FAKE_MODE=ok run cli
has "$LOG" "--method pty-open --arg cli " && ok "pty-open 带 cli" || ng "cli 参数: $LOG"
has "$OUT" "已进入 letoy 的 Ubuntu" && ng "cli 模式不该打 Ubuntu 提示" || ok "cli 模式无 Ubuntu 提示"

echo "== 运行时没起来"
FAKE_MODE=down run ""
[ "$(printf '%s\n' "$LOG" | grep -c '^am start -n com.letoy.agent.android/.MainActivity')" = 1 ] && ok "只拉起一次 App" || ng "am start 次数不对: $LOG"
has "$OUT" "hello-from-phone" && ok "就绪后照常接入" || ng "就绪后没接入: $OUT"

echo "== App 没装 / 太旧"
FAKE_MODE=noprovider run ""
has "$OUT" "调不通手机上的 letoy" && has "$OUT" "Error while accessing provider" && ok "报清楚原因" || ng "报错不清: $OUT"
has "$LOG" "content read --uri" && ng "开会话失败还去接管道" || ok "失败不接管道"

echo "== App 回错误"
FAKE_MODE=err run ""
has "$OUT" "开会话失败：err=pty-gateway-down" && ok "透出 App 错误" || ng "错误没透出: $OUT"

echo "== 不认识的模式"
FAKE_MODE=ok run "bogus"
has "$OUT" "不认识的模式" && ok "拒绝未知模式" || ng "未知模式: $OUT"

echo "== 没有终端（忘了 -t）"
DIR=$(mktemp -d); export FAKE_DIR=$DIR FAKE_LOG=$DIR/log FAKE_MODE=ok
OUT=$(cat "$SCRIPT" | PATH="$HERE/fakes:$PATH" setsid $SH -s 2>&1 | cat)
has "$OUT" "需要一个终端" && ok "提示加 -t" || ng "无终端提示: $OUT"

echo "== 结果：$pass 通过，$fail 失败（sh=${SH}）"
[ "$fail" -eq 0 ]
