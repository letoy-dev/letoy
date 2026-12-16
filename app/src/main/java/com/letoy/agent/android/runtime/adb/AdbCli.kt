package com.letoy.agent.android.runtime.adb

import android.content.Context
import com.letoy.agent.android.runtime.ProotRuntime

/**
 * 在 rootfs 里跑一次性 adb 命令。所有客户端统一走 keeper 的
 * ADB_SERVER_SOCKET=localfilesystem:/sockets/adb.sock——不用 TCP 5037：
 * 安卓上 127.0.0.1 所有 App 共享，TCP server 等于给本机任意 App 发 shell 权限。
 */
object AdbCli {
    private const val SERVER_SOCK = "localfilesystem:/sockets/adb.sock"
    const val LOOP = "127.0.0.1:5555"

    /** adb 二进制是否已在 rootfs（老 bundle 没有 → 功能提示走运行时更新）。
     *  宿主侧文件检查：起 proot 查冷启动能超 10s（见 AdbServerDaemon.adbInRootfs） */
    fun inRootfs(ctx: Context): Boolean = AdbServerDaemon.adbInRootfs(ctx)

    sealed class Result {
        data class Ok(val out: String) : Result()
        data class Fail(val code: Int, val out: String) : Result()
    }

    /** 跑一条 adb 命令（[args] 如 listOf("connect", LOOP)），合并输出；POSIX 转义单引号防命令注入/语法错 */
    fun run(ctx: Context, timeoutSec: Long, vararg args: String): Result {
        val cmd = "adb " + args.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val out = ProotRuntime.runOnce(
            ctx,
            "ADB_SERVER_SOCKET=$SERVER_SOCK ADB_LIBUSB=0 $cmd 2>&1; exit \$?",
            timeoutSec = timeoutSec,
        )
        // runOnce 不回传退出码：以输出特征判成败不可靠，统一给 Ok 由调用方解析文本；
        // adb 命令的结论都在输出里（connected/offline/unauthorized/…）
        return Result.Ok(out)
    }

    fun out(r: Result): String = when (r) { is Result.Ok -> r.out; is Result.Fail -> r.out }
}
