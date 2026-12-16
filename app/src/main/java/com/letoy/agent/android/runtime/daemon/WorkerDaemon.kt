package com.letoy.agent.android.runtime.daemon

import android.content.Context
import java.io.File
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.runtime.install.RuntimeUpdate

/**
 * workerd 常驻进程：proot 里用 rootfs 的 node 起 UDS 服务。
 * 代码与 socket 全走 bind mount：files/workerd→/workerd、files/sockets→/sockets，
 * 升级 workerd 只换 App 侧文件，不动 rootfs。
 */
object WorkerDaemon {
    private var proc: Process? = null
    private val log = ArrayDeque<String>()
    private var startedVersion: String? = null

    // watchdog：意外死亡自动拉起，快死熔断防死循环
    @Volatile private var stopping = false
    private val watchdogState = WatchdogState()

    internal class WatchdogState(
        private val fastWindowMs: Long = 30_000L,
        private val maxFastDeaths: Int = 3,
    ) {
        var fastDeaths: Int = 0
            private set

        fun reset() { fastDeaths = 0 }

        /** 记录一次意外退出，返回应等待的退避毫秒数；null 表示达到熔断上限停止自动重启。 */
        fun onUnexpectedExit(livedMs: Long): Long? {
            fastDeaths = if (livedMs < fastWindowMs) fastDeaths + 1 else 0
            if (fastDeaths >= maxFastDeaths) return null
            return (1L shl fastDeaths.coerceAtMost(3)) * 1000L
        }
    }

    fun socketFile(ctx: Context): File = File(File(ctx.filesDir, "sockets"), "workerd.sock")
    fun nodeInRootfs(ctx: Context): File = File(ProotRuntime.rootfsDir(ctx), "opt/node/bin/node")

    /** 当前部署的 workerd 版本（WorkerdDeploy 写的 VERSION 标记），未部署 = null */
    private fun deployedVersion(ctx: Context): String? =
        File(File(ctx.filesDir, "workerd"), "VERSION").takeIf { it.exists() }?.readText()?.trim()

    @Synchronized
    fun start(ctx: Context): Boolean = start(ctx, resetDeaths = true)

    @Synchronized
    private fun start(ctx: Context, resetDeaths: Boolean): Boolean {
        // 升级后 assets 里的 workerd 版本变了：重启进程才吃新代码
        val ver = deployedVersion(ctx)
        if (proc?.isAlive == true && startedVersion == ver) return true
        if (proc?.isAlive == true) stop()
        socketFile(ctx).parentFile?.mkdirs()
        val stateDir = File(ctx.filesDir, "state").apply { mkdirs() } // 会话 SQLite（单一事实源）
        val mediaDir = File(ctx.filesDir, "media").apply { mkdirs() } // 聊天图片（/chat 的 image 参数读这里）
        val pb = ProcessBuilder(
            ProotRuntime.baseArgs(ctx) + ProotRuntime.guestBinds(ctx) + listOf(
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TMPDIR=/tmp",
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "LETOY_SOCK=/sockets/workerd.sock",
                "LETOY_STATE_DIR=/state",
                // 操作手机（docs/phone-ctrl.md）：App 在这个抽象 socket 上提供手机工具，按对端 uid 放行；
                // 开关关着也照常传，workerd 登记时由 App 回「没开」，模型能如实告诉用户
                "LETOY_PHONE_SOCK=@" + com.letoy.agent.android.phone.PhoneControl.socketName(ctx),
                // agent 门控（引导性，非硬边界）：两个开关都开才把 adb server 的
                // UDS 给 workerd 环境；agent 侧自己 fork server 仍可能绕过（/sockets 可写），
                // 环境变量在此确定，更改开关后需要重启运行时。
                *if (com.letoy.agent.android.runtime.adb.AdbPrefs.enabled(ctx) &&
                    com.letoy.agent.android.runtime.adb.AdbPrefs.agentEnabled(ctx))
                    // 不注入 ANDROID_SERIAL：自动探测注册名 emulator-5554 ≠ 127.0.0.1:5555，
                    // 注入会让 agent 裸 adb 命令报 not found（单 transport 无歧义）
                    arrayOf("ADB_SERVER_SOCKET=localfilesystem:/sockets/adb.sock", "ADB_LIBUSB=0")
                else arrayOf(),
                "/opt/node/bin/node", "/workerd/server.cjs",
            )
        )
        ProotRuntime.applyEnv(ctx, pb)
        pb.redirectErrorStream(true)
        val startedAt = System.currentTimeMillis()
        val p = pb.start()
        proc = p
        stopping = false
        if (resetDeaths) watchdogState.reset()
        startedVersion = ver
        Thread {
            // 只留最近日志做诊断，不做日志系统。runCatching 必须有：
            // stop() 的 destroyForcibly 会在本线程还读着管道时把它关掉，read 抛
            // InterruptedIOException——不吞就是未捕获异常，整个进程被带走
            // （OTA 期间必经 stop，runtime-update 曾半路崩死、重启后装作成功）
            runCatching { p.inputStream.bufferedReader()?.forEachLine { appendLog(it) } }
        }.apply { isDaemon = true }.start()
        Thread { watchdog(ctx, p, startedAt) }.apply { isDaemon = true }.start()
        return true
    }

    @Synchronized
    fun stop() {
        stopping = true
        proc?.destroyForcibly()
        proc = null
    }

    /** 意外死亡 → 记日志 → 退避后拉起；30 秒内死 ×3 连发就熔断（用户手动重启服务重试） */
    private fun watchdog(ctx: Context, p: Process, startedAt: Long) {
        val code = runCatching { p.waitFor() }.getOrNull() ?: return
        if (stopping || proc !== p || RuntimeUpdate.inProgress) return // 主动停/已被新进程替换/OTA 中，不是事故
        val lived = System.currentTimeMillis() - startedAt
        appendLog("workerd 意外退出 (exit=$code)，存活 ${lived / 1000}s")
        val backoffMs = synchronized(this) { watchdogState.onUnexpectedExit(lived) }
        if (backoffMs == null) {
            appendLog("watchdog：连续快死 ×3，停止自动重启（重启运行时可重试）")
            // 熔断不再静默——置 error 让 MainActivity 回向导给重试入口，
            // 聊天页顶栏也能读到状态，而不是一直「在跑」的假象
            RuntimeState.hello = null
            RuntimeState.status = "error"
            RuntimeState.detail = "workerd 连续快速退出 ×3，已停止自动重启；重启运行时可重试\n" + logTail(10)
            return
        }
        try { Thread.sleep(backoffMs) } // 1s/2s/4s/8s
        catch (e: InterruptedException) { return }
        if (stopping || proc !== p || RuntimeUpdate.inProgress) return
        val appCtx = ctx.applicationContext
        runCatching { start(appCtx, resetDeaths = false) }
    }

    fun isAlive(): Boolean = proc?.isAlive == true

    fun logTail(n: Int = 12): String = synchronized(log) { log.takeLast(n).joinToString("\n") }

    private fun appendLog(line: String) {
        synchronized(log) {
            log.addLast(line)
            while (log.size > 200) log.removeFirst()
        }
    }
}
