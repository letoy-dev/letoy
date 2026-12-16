package com.letoy.agent.android.runtime.daemon

import android.content.Context
import java.io.File
import java.security.MessageDigest
import android.util.Base64
import com.letoy.agent.android.core.prefs.ConnPrefs
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.install.RuntimeUpdate

/**
 * proot 内 sshd：电脑经 adb forward 8023 落地 Ubuntu。
 * 仅密钥、仅回环 8023，配置由 bundle 写进 rootfs（00-letoy.conf）。
 * bind 走 ProotRuntime.guestBinds（ssh 里 letoy CLI 可用）+ watchdog 自动拉起，
 * 生命周期挂 RuntimeService（开关持久化在 ConnPrefs，服务起来按开关自启）。
 */
object SshDaemon {
    const val PORT = 8023

    @Volatile private var proc: Process? = null
    private val log = ArrayDeque<String>()

    // watchdog：照 WorkerDaemon 语义——意外死亡退避拉起，30s 内 ×3 快死熔断
    @Volatile private var stopping = false
    private val watchdogState = WorkerDaemon.WatchdogState()

    fun sshdInRootfs(ctx: Context): File = File(ProotRuntime.rootfsDir(ctx), "usr/sbin/sshd")
    fun hostKeyPub(ctx: Context): File = File(ProotRuntime.rootfsDir(ctx), "etc/ssh/ssh_host_ed25519_key.pub")

    fun start(ctx: Context): Boolean = startInternal(ctx, resetDeaths = true)

    @Synchronized
    private fun startInternal(ctx: Context, resetDeaths: Boolean): Boolean {
        if (proc?.isAlive == true) return true
        if (!sshdInRootfs(ctx).exists()) {
            appendLog("sshd 未安装：rootfs 缺 /usr/sbin/sshd")
            return false
        }
        // bundle 出于隐私/熵源不带宿主密钥：首启现场生成（写入 rootfs，只此一次）
        if (!File(ProotRuntime.rootfsDir(ctx), "etc/ssh/ssh_host_ed25519_key").exists()) {
            appendLog("生成 sshd 宿主密钥（首次）…")
            appendLog(ProotRuntime.runOnce(ctx, "ssh-keygen -A 2>&1 | tail -2", timeoutSec = 120))
        }
        val pb = ProcessBuilder(
            ProotRuntime.baseArgs(ctx) + ProotRuntime.guestBinds(ctx) + listOf(
                // sshd 严检 /run/sshd 属主=root 且非组/全局可写；proot -0 对 statx
                // 的 uid 映射不完整（真身 u0_aXXX），bind 宿主 /dev（真 root、755）顶上
                "-b", "/dev:/run/sshd",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/usr/sbin:/usr/bin:/sbin:/bin:/opt/node/bin",
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                // ssh 会话注入 adb 环境：`ssh host cmd` 形式不读 /etc/profile，
                // profile.d 够不着；SetEnv 登录/非登录/交互全部生效。
                // 指向 App 私有 UDS，adb server 没起时 socket 不存在、命令自然报错，无害
                "/usr/sbin/sshd", "-D", "-e",
                // SetEnv 同 keyword 多个 -o 会互相覆盖（实测只活第一个），一行空格分隔多赋值。
                // 不注入 ANDROID_SERIAL：server 对 5555 自动探测注册名是 emulator-5554，
                // 与 127.0.0.1:5555 不一致，注入反而让不带 -s 的命令报 not found；
                // 单 transport 无歧义，内部命令都带 -s
                "-o", "SetEnv=ADB_SERVER_SOCKET=localfilesystem:/sockets/adb.sock ADB_LIBUSB=0",
            )
        )
        ProotRuntime.applyEnv(ctx, pb)
        pb.redirectErrorStream(true)
        val startedAt = System.currentTimeMillis()
        val p = pb.start()
        proc = p
        stopping = false
        if (resetDeaths) watchdogState.reset()
        Thread {
            // destroyForcibly 关管道会让 readLine 抛 InterruptedIOException（同 WorkerDaemon 坑），不接住就崩整个进程
            runCatching { p.inputStream.bufferedReader().forEachLine { appendLog(it) } }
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

    fun isAlive(): Boolean = proc?.isAlive == true

    /** 意外死亡 → 记日志 → 退避后拉起；30 秒内死 ×3 连发就熔断（重启运行时可重试） */
    private fun watchdog(ctx: Context, p: Process, startedAt: Long) {
        val code = runCatching { p.waitFor() }.getOrNull() ?: return
        if (stopping || proc !== p || RuntimeUpdate.inProgress) return // 主动停/替换/OTA 中，不是事故
        val lived = System.currentTimeMillis() - startedAt
        appendLog("sshd 意外退出 (exit=$code)，存活 ${lived / 1000}s")
        val backoffMs = watchdogState.onUnexpectedExit(lived)
        if (backoffMs == null) {
            appendLog("watchdog：sshd 连续快死 ×3，停止自动重启")
            return
        }
        try { Thread.sleep(backoffMs) }
        catch (e: InterruptedException) { return }
        if (stopping || proc !== p || RuntimeUpdate.inProgress) return
        val appCtx = ctx.applicationContext
        runCatching { startInternal(appCtx, resetDeaths = false) }
    }

    /** hostkey 指纹（SHA256:…，去尾 =）：RemoteReceiver 的 status/attach 带给电脑侧固定 known_hosts */
    fun hostKeyFingerprint(ctx: Context): String? = runCatching {
        val pub = hostKeyPub(ctx).readText().trim().split(Regex("\\s+"))
        if (pub.size < 2) return null
        val key = Base64.decode(pub[1], Base64.DEFAULT)
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING).trimEnd('=')
    }.getOrNull()

    fun logTail(n: Int = 12): String = synchronized(log) { log.takeLast(n).joinToString("\n") }

    private fun appendLog(line: String) {
        synchronized(log) {
            log.addLast(line)
            while (log.size > 200) log.removeFirst()
        }
    }
}
