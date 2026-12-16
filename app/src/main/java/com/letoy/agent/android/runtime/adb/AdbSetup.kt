package com.letoy.agent.android.runtime.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.letoy.agent.android.R
import com.letoy.agent.android.runtime.RuntimeState

/**
 * 本机 ADB 自连的编排状态机。唯一入口 [ensure]，
 * 串行执行（重复触发合并）。恢复链每步先探测再动作，重复跑无副作用：
 * PROBING connect 5555 → 不通则：查 grant → 开无线调试（要 WiFi）→ NSD 找端口 →
 * connect 端口 → tcpip 5555 → 关回无线调试 → connect 5555 → CONNECTED + SelfHeal。
 * 状态暴露在 [RuntimeState.adb]（设置页/通知/dump 共用一枚举）。
 */
object AdbSetup {
    enum class State { OFF, UNSUPPORTED, NEED_GRANT, PROBING, RECOVERING, WAIT_WIFI, NEED_AUTH, NEED_PAIR, CONNECTED, FAILED }

    @Volatile var state: State = State.OFF
        private set
    @Volatile var detail: String = ""
        private set

    private val lock = Any()
    private var retries = 0
    @Volatile private var waitingWifi = false
    @Volatile private var wifiThread: Thread? = null
    @Volatile private var backoffThread: Thread? = null

    /** 需要人工介入或已有后台等待的状态：周期 health 探活不得击穿这些状态重复折腾无线调试。 */
    private fun isPausedForHealth(s: State): Boolean = when (s) {
        State.OFF, State.UNSUPPORTED, State.WAIT_WIFI, State.RECOVERING,
        State.NEED_GRANT, State.NEED_AUTH, State.NEED_PAIR, State.FAILED -> true
        State.PROBING, State.CONNECTED -> false
    }

    fun ensure(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        val manual = reason == "manual" || reason == "toggle"
        if (reason == "health" && isPausedForHealth(state)) return
        Thread {
            synchronized(lock) {
                if (manual) {
                    retries = 0
                    cancelAuxThreads()
                }
                if (reason == "health" && isPausedForHealth(state)) return@synchronized
                ensureLocked(app, reason)
            }
        }.apply { isDaemon = true }.start()
    }

    /** 关闭本机 ADB 时彻底停掉等待 WiFi/退避线程与 keeper，不留后台泄漏。 */
    fun stop() {
        waitingWifi = false
        cancelAuxThreads()
        AdbServerDaemon.onHealth = null
        AdbServerDaemon.stop()
        settle(State.OFF, "")
    }

    private fun cancelAuxThreads() {
        waitingWifi = false
        wifiThread?.interrupt()
        wifiThread = null
        backoffThread?.interrupt()
        backoffThread = null
    }

    private fun ensureLocked(ctx: Context, reason: String): State {
        if (!AdbPrefs.enabled(ctx)) {
            cancelAuxThreads()
            return settle(State.OFF, "")
        }
        if (!AdbServerDaemon.adbInRootfs(ctx)) return settle(State.UNSUPPORTED, "rootfs 无 adb，请更新运行时")
        settle(State.PROBING, "probe ($reason)")
        if (!AdbServerDaemon.start(ctx)) return settle(State.UNSUPPORTED, "keeper 起不来")
        AdbServerDaemon.onHealth = { s ->
            // keeper 周期健康检查：仅在已连上（CONNECTED）后掉线才自动走恢复链，
            // 不击穿 WAIT_WIFI / FAILED / NEED_GRANT / NEED_AUTH / NEED_PAIR 等停等态。
            if (AdbPrefs.enabled(ctx) && s != "device" && !isPausedForHealth(state)) {
                ensure(ctx, "health")
            }
        }

        // ① 便宜的先来：直接试 5555
        connectLoop(ctx, 1)?.let { return it }

        // ② 5555 不在监听（重启后 tcpip 模式丢失）→ 走无线调试恢复链
        if (!WirelessDebug.hasGrant(ctx)) {
            AdbNotify.need(ctx, ctx.getString(R.string.adb_need_grant_title), ctx.getString(R.string.adb_need_grant_text))
            return settle(State.NEED_GRANT, "没有 WRITE_SECURE_SETTINGS")
        }
        if (!wifiConnected(ctx)) {
            waitWifiThenRetry(ctx)
            return settle(State.WAIT_WIFI, "开无线调试需要 WiFi")
        }
        settle(State.RECOVERING, "opening wireless debug")
        val wasOn = WirelessDebug.enabled(ctx)
        try {
            if (!wasOn && !WirelessDebug.setEnabled(ctx, true)) {
                return fail(ctx, "打开无线调试失败（开发者选项被关？）")
            }
            settle(State.RECOVERING, "nsd")
            val port = WirelessDebug.findPort(ctx, 45_000)
                ?: return fail(ctx, "45 秒内没找到无线调试端口（如弹「允许在此网络使用」，勾选始终允许后点修复）")
            settle(State.RECOVERING, "connect wd:$port")
            val wd = "127.0.0.1:$port"
            val wdOut = AdbCli.out(AdbCli.run(ctx, 30, "connect", wd)).trim()
            when {
                wdOut.contains("unauthorized") -> {
                    AdbNotify.need(ctx, ctx.getString(R.string.adb_need_grant_title), "无线调试未配对（长时间未用被撤销），请重新配对")
                    return settle(State.NEED_PAIR, "无线调试未配对（长时间未用被撤销）")
                }
                !wdOut.contains("connected to") && !wdOut.contains("already connected") -> {} // 探测失败则看下面 get-state
            }
            val st = AdbCli.out(AdbCli.run(ctx, 30, "-s", wd, "get-state")).trim()
            if (st.contains("unauthorized")) {
                AdbNotify.need(ctx, ctx.getString(R.string.adb_need_grant_title), "无线调试要求重新配对")
                return settle(State.NEED_PAIR, "无线调试要求重新配对")
            }
            if (!wdOut.contains("connected to") && !wdOut.contains("already connected") && st != "device") {
                return fail(ctx, "连无线调试端口失败：${wdOut.lineSequence().firstOrNull() ?: st}")
            }
            settle(State.RECOVERING, "tcpip 5555")
            AdbCli.run(ctx, 30, "-s", wd, "tcpip", "5555")
            Thread.sleep(2_000) // adbd 切监听要一点时间
        } finally {
            // 实测关无线调试不影响 tcpip 5555；关不掉只是多耗电，不算失败
            if (!wasOn) WirelessDebug.setEnabled(ctx, false)
        }
        connectLoop(ctx, 5)?.let { return it }
        return fail(ctx, "切到 5555 后连不上（看设置页日志）")
    }

    /** connect LOOP 并按结果归档；返回 null=5555 连不上（要走恢复链） */
    private fun connectLoop(ctx: Context, attempts: Int): State? {
        repeat(attempts) {
            val out = AdbCli.out(AdbCli.run(ctx, 30, "connect", AdbCli.LOOP)).trim()
            when {
                out.contains("already connected to") || out.contains("connected to") -> {}
                out.contains("cannot connect") -> return null // 5555 没监听
            }
            when (val st = AdbServerDaemon.probe(ctx)) {
                "device" -> {
                    AdbSelfHeal.run(ctx)
                    AdbNotify.clear(ctx)
                    retries = 0
                    return settle(State.CONNECTED, AdbCli.LOOP)
                }
                null -> return null
                else -> if (st.contains("unauthorized")) {
                    AdbNotify.need(ctx, ctx.getString(R.string.adb_need_auth_title), ctx.getString(R.string.adb_need_auth_text))
                    return settle(State.NEED_AUTH, "5555 未授权（手机上点允许，勾始终允许）")
                } else Unit // offline 等中间态，重试
            }
            Thread.sleep(1_000)
        }
        return null
    }

    private fun fail(ctx: Context, why: String): State {
        retries++
        AdbNotify.need(ctx, ctx.getString(R.string.adb_failed_title), why)
        if (retries >= 3) return settle(State.FAILED, "$why（重试 $retries 次后停等手动修复）")
        val app = ctx.applicationContext
        val attempt = retries
        settle(State.RECOVERING, "$why，退避重试")
        backoffThread?.interrupt()
        backoffThread = Thread {
            try { Thread.sleep(longArrayOf(60_000, 300_000, 900_000)[(attempt - 1).coerceAtMost(2)]) }
            catch (_: InterruptedException) { return@Thread }
            if (AdbPrefs.enabled(app)) ensure(app, "backoff-$attempt")
        }.apply { isDaemon = true }.also { it.start() }
        return State.RECOVERING
    }

    /** 开 WiFi 后自动续跑（单飞：已有等待线程时不重复启动；关闭 ADB 时可中断退出）。 */
    private fun waitWifiThenRetry(ctx: Context) {
        if (waitingWifi && wifiThread?.isAlive == true) return
        waitingWifi = true
        val app = ctx.applicationContext
        wifiThread = Thread {
            try {
                while (waitingWifi && AdbPrefs.enabled(app) && !wifiConnected(app)) {
                    Thread.sleep(30_000)
                }
                if (waitingWifi && AdbPrefs.enabled(app)) {
                    waitingWifi = false
                    ensure(app, "wifi")
                }
            } catch (_: InterruptedException) {
                // stop() / 手动修复主动取消
            } finally {
                waitingWifi = false
            }
        }.apply { isDaemon = true }.also { it.start() }
    }

    /** VPN 在时默认网络是 VPN，所以挨个网络找 WiFi */
    private fun wifiConnected(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun settle(s: State, d: String): State {
        state = s
        detail = d
        RuntimeState.adb = "$s${if (d.isBlank()) "" else " · $d"}"
        return s
    }
}
