# letoy 电脑接入脚本（adb，免痕版）—— 由手机上的 letoy App 现场吐出，在手机的
# adb shell 里运行，用完即弃：电脑上不写任何文件、不碰 ~/.ssh、不装启动器，手机也不开端口。
#
# 电脑上（已 adb 连上手机；bash/zsh/fish/PowerShell/cmd 写法一样）：
#   进 proot 里的 Ubuntu： adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach | sh"
#   直接进 letoy CLI：     adb shell -t "content read --uri content://com.letoy.agent.android.remote/attach | sh -s cli"
#
# 链路：本脚本以 adb shell 身份调 App 的 content provider（DUMP 权限保护，只有 adb
# shell 调得动）开一个 PTY 会话，然后两根管道接起来——
#   键盘 → cat → `content write …/pty/<id>/in`  → App → workerd PTY 网关 → bash/letoy
#   屏幕 ← cat ← `content read  …/pty/<id>/out` ← App ←
# 会话是 ephemeral 的：退出 shell、Ctrl-C 断开 adb、拔线，手机上的会话都会随之结束。
# cat 夹在中间是有意的：content 命令内部用 splice 搬数据，管道↔管道在所有内核上都可靠，
# 直接对 tty splice 在部分内核会 EINVAL。
#
# 整个逻辑包在函数里、最后一行才调用：sh 从管道读脚本，必须先整段读完再把
# stdin 换成终端，否则 sh 会接着从终端「读脚本」。

letoy_attach() {
	U=content://com.letoy.agent.android.remote
	PKG=com.letoy.agent.android
	mode=${1:-shell}
	case $mode in
		shell|cli) ;;
		-h|--help|help)
			echo "用法：… | sh            进 proot 里的 Ubuntu（里面输入 letoy 进 letoy CLI）"
			echo "      … | sh -s cli     直接进 letoy CLI"
			return 0 ;;
		*) echo "letoy：不认识的模式「${mode}」（可选 shell / cli）" >&2; return 2 ;;
	esac
	if ! [ -t 0 ] || ! [ -t 1 ]; then
		echo "letoy：需要一个终端。请用 adb shell -t \"…\"（注意 -t）。" >&2
		return 2
	fi

	# content call 的回包形如 "Result: Bundle[{result=id=…}]"，只取 result 的值
	# op <method> [arg] → 打印 result 的值；调用本身出错（provider 不在/版本太旧）
	# 时打印 "!" + 原始报错首行，调用方据此区分
	op() {
		if [ -n "${2:-}" ]; then
			raw=$(content call --uri "$U" --method "$1" --arg "$2" 2>&1 | tr -d '\r')
		else
			raw=$(content call --uri "$U" --method "$1" 2>&1 | tr -d '\r')
		fi
		val=$(printf '%s\n' "$raw" | sed -n 's/^Result: Bundle\[{result=\(.*\)}\]$/\1/p' | tail -n 1)
		if [ -n "$val" ]; then printf '%s\n' "$val"
		else printf '!%s\n' "$(printf '%s\n' "$raw" | grep -v '^[[:space:]]*$' | head -n 1)"; fi
	}
	# 终端尺寸 → "cols rows"（stty size 给的是 "rows cols"）
	size() { stty size 2>/dev/null | { read -r r c && [ -n "$c" ] && echo "$c $r"; } || echo "100 40"; }

	# 1. 开会话；运行时没起来就把 App 叫起来再等（冷启动首进 rootfs 可能要几十秒）
	sid=""
	tries=0
	while :; do
		res=$(op pty-open "$mode $(size)")
		case $res in
			id=*) sid=${res#id=}; break ;;
			runtime=down*)
				if [ "$tries" -eq 0 ]; then
					echo "letoy：手机上的运行时还没起来，正在打开 letoy…" >&2
					am start -n "$PKG/.MainActivity" >/dev/null 2>&1
				fi
				tries=$((tries + 1))
				if [ "$tries" -gt 60 ]; then
					echo "letoy：等了 2 分钟运行时还没就绪。请在手机上打开 letoy 看一眼首页状态再试。" >&2
					return 1
				fi
				sleep 2 ;;
			'!'*)
				echo "letoy：调不通手机上的 letoy（没装，或版本太旧不支持 adb 接入）：${res#!}" >&2
				return 1 ;;
			*)
				echo "letoy：开会话失败：$res" >&2
				return 1 ;;
		esac
	done

	# 2. 终端切 raw（按键原样交给手机里的 PTY，Ctrl-C 也一样），退出时恢复
	saved=$(stty -g 2>/dev/null)
	restore() {
		if [ -n "$saved" ]; then stty "$saved" 2>/dev/null || stty sane 2>/dev/null
		else stty sane 2>/dev/null; fi
	}
	if [ "$mode" = shell ]; then
		printf '\033[2m── 已进入 letoy 的 Ubuntu（proot）· 输入 letoy 进 letoy CLI · exit 退出 · 电脑上不留任何文件 ──\033[0m\r\n'
	fi
	stty raw -echo 2>/dev/null

	# 3. 两根管道。输出端在后台读到会话结束为止；输入端从终端读（后台任务默认 stdin
	#    是 /dev/null，所以显式从 fd 3 读终端）
	exec 3<&0
	content read --uri "$U/pty/$sid/out" | cat &
	outpid=$!
	cat <&3 | content write --uri "$U/pty/$sid/in" &
	inpid=$!

	# 4. 主循环：等输出端结束（shell 退出 / 会话被关），顺手把窗口缩放同步过去
	last=$(size)
	while kill -0 "$outpid" 2>/dev/null; do
		sleep 0.5 2>/dev/null || sleep 1
		now=$(size)
		if [ "$now" != "$last" ]; then
			last=$now
			op pty-resize "$sid $now" >/dev/null &
		fi
	done

	# 5. 收尾：关会话（幂等）、收掉输入端、恢复终端
	op pty-close "$sid" >/dev/null
	kill "$inpid" 2>/dev/null
	pkill -P $$ 2>/dev/null
	exec 3<&-
	restore
	printf '\r\n\033[2m── 已断开 letoy（手机上的会话已结束）──\033[0m\n'
	return 0
}

# 被 `content read … | sh` 喂进来时 stdin 是管道；adbd 给的 pty 从机以读写方式
# 挂在 0/1/2 上，换成 fd 2（或 /dev/tty）当输入
if [ -t 0 ]; then
	letoy_attach "$@"
elif [ -t 2 ]; then
	letoy_attach "$@" <&2
elif (: </dev/tty) 2>/dev/null; then
	letoy_attach "$@" </dev/tty
else
	letoy_attach "$@" # 没有终端：函数里会提示加 -t
fi
exit $?
