package com.letoy.agent.android.runtime.adb

import android.content.Context
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.install.RuntimeUpdate
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import java.io.File

/**
 * adb server 的 keeper：proot 里常驻 `adb nodaemon server`，
 * 监听 App 私有目录的 UDS（/sockets/adb.sock），文件权限即访问控制。
 * 由 App（RuntimeService）托管而非 workerd：workerd 热升级/重启不能打断 adb install。
 * 顺带做健康检查（60s 一次 get-state），结果回调给 AdbSetup——这是唯一的轮询。
 */
object AdbServerDaemon {
    @Volatile private var proc: Process? = null
    private val log = ArrayDeque<String>()
    private var healthThread: Thread? = null

    @Volatile private var stopping = false
    private val watchdogState = WorkerDaemon.WatchdogState()

    @Volatile var onHealth: ((String?) -> Unit)? = null // null=不通；"device"=健康；其他=异常描述

    // 不起 proot 查（冷启动 proot 首跑能超 10s，热时正常——ensure 全链被它误判卡死）：
    // 宿主侧直接查文件。/usr/bin/adb 是符号链接（→ ../lib/android-sdk/platform-tools/adb），
    // canExecute 跟随链接断链也算没有，语义与容器内 test -x 一致
    fun adbInRootfs(ctx: Context): Boolean =
        File(ProotRuntime.rootfsDir(ctx), "usr/bin/adb").canExecute()

    fun start(ctx: Context): Boolean = startInternal(ctx, resetDeaths = true)

    @Synchronized
    private fun startInternal(ctx: Context, resetDeaths: Boolean): Boolean {
        if (proc?.isAlive == true) return true
        if (!adbInRootfs(ctx)) {
            appendLog("rootfs 无 /usr/bin/adb（老 bundle），不启动 keeper")
            return false
        }
        // 清场：force-stop 后 proot 孤儿逃过查杀，旧 server 还挂在旧 socket inode 上
        // （进程不退出、只失效）。kill-server 走 UDS 让旧 server 自杀；没有 server 在
        // 跑时命令无害。顺带把冷 proot 首跑的慢付掉，后面 connectLoop 就快了
        runCatching {
            ProotRuntime.runOnce(
                ctx,
                "ADB_SERVER_SOCKET=localfilesystem:/sockets/adb.sock adb kill-server 2>/dev/null",
                timeoutSec = 15,
            )
        }
        val pb = ProcessBuilder(
            ProotRuntime.baseArgs(ctx) + ProotRuntime.guestBinds(ctx) + listOf(
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TERM=xterm-256color", "LANG=C.UTF-8",
                "ADB_SERVER_SOCKET=localfilesystem:/sockets/adb.sock",
                "ADB_LIBUSB=0",
                "/usr/bin/adb", "nodaemon", "server",
            )
        )
        ProotRuntime.applyEnv(ctx, pb)
        pb.redirectErrorStream(true)
        val startedAt = System.currentTimeMillis()
        val p = pb.start()
        proc = p
        stopping = false
        if (resetDeaths) watchdogState.reset()
        healthThread?.interrupt()
        Thread {
            runCatching { p.inputStream.bufferedReader().forEachLine { appendLog(it) } }
        }.apply { isDaemon = true }.start()
        Thread { watchdog(ctx, p, startedAt) }.apply { isDaemon = true }.start()
        healthThread = Thread {
            while (!stopping && proc === p && p.isAlive) {
                try { Thread.sleep(60_000) }
                catch (_: InterruptedException) { break }
                if (stopping || proc !== p || !p.isAlive) break
                onHealth?.invoke(probe(ctx))
            }
        }.apply { isDaemon = true }.also { it.start() }
        return true
    }

    @Synchronized
    fun stop() {
        stopping = true
        healthThread?.interrupt()
        healthThread = null
        proc?.destroyForcibly()
        proc = null
    }

    fun isAlive(): Boolean = proc?.isAlive == true

    /** 当前 5555 transport 状态：device=健康；null=连不上；其他=unauthorized/offline 等 */
    fun probe(ctx: Context): String? {
        val out = AdbCli.out(AdbCli.run(ctx, 30, "-s", AdbCli.LOOP, "get-state"))
        val s = out.trim().lineSequence().lastOrNull { it.isNotBlank() } ?: return null
        return if (s == "device") "device" else if (s.contains("error") || s.contains("not found")) null else s
    }

    private fun watchdog(ctx: Context, p: Process, startedAt: Long) {
        val code = runCatching { p.waitFor() }.getOrNull() ?: return
        if (stopping || proc !== p || RuntimeUpdate.inProgress) return
        val lived = System.currentTimeMillis() - startedAt
        appendLog("adb server 意外退出 (exit=$code)，存活 ${lived / 1000}s")
        val backoffMs = watchdogState.onUnexpectedExit(lived)
        if (backoffMs == null) {
            appendLog("watchdog：adb server 连续快死 ×3，停止自动重启")
            return
        }
        try { Thread.sleep(backoffMs) }
        catch (e: InterruptedException) { return }
        if (stopping || proc !== p || RuntimeUpdate.inProgress) return
        val appCtx = ctx.applicationContext
        runCatching { startInternal(appCtx, resetDeaths = false) }
    }

    fun logTail(n: Int = 12): String = synchronized(log) { log.takeLast(n).joinToString("\n") }

    private fun appendLog(line: String) {
        synchronized(log) {
            log.addLast(line)
            while (log.size > 200) log.removeFirst()
        }
    }
}
