package com.letoy.agent.android.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import java.io.File
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.R
import com.letoy.agent.android.core.prefs.ConnPrefs
import com.letoy.agent.android.runtime.daemon.SshDaemon
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.runtime.daemon.WorkerdDeploy
import com.letoy.agent.android.runtime.install.RuntimeBootstrap
import com.letoy.agent.android.runtime.install.RuntimeUpdate

/**
 * 运行时宿主：前台服务，将拥有 proot 进程树。
 * 维护常驻通知与运行状态，启动 proot → Ubuntu → workerd。
 */
class RuntimeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.runtime_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, buildNotification())
        when (intent?.action) {
            // sshd 默认关，开关持久化在 ConnPrefs（设置页/RemoteReceiver 都写它）
            ACTION_SSH_ON -> {
                ConnPrefs.setSshEnabled(this, true)
                Thread {
                    if (SshDaemon.start(this)) RuntimeState.detail += "\nssh on (127.0.0.1:${SshDaemon.PORT})"
                    else RuntimeState.detail += "\n" + SshDaemon.logTail(2)
                    dump()
                }.start()
            }
            ACTION_SSH_OFF -> {
                ConnPrefs.setSshEnabled(this, false)
                SshDaemon.stop()
                RuntimeState.detail += "\nssh off"
                dump()
            }
            ACTION_RESTART -> {
                // 在当前存活的前台服务内部完成重拉，避免 stopService 后 500ms 退后台撞 Android 12+ FGS 限制
                if (!RuntimeUpdate.inProgress) {
                    Thread {
                        WorkerDaemon.stop()
                        RuntimeState.hello = null
                        RuntimeState.status = "running"
                        RuntimeState.detail = getString(R.string.runtime_booting)
                        dump()
                        bootstrap()
                    }.start()
                }
            }
            else -> {
                // OTA 下载/解压/换名期间不拉起 workerd——此刻 rootfs 正被
                // 替换，起来也是半残；更新流程结束时自己会再 start 拉起
                if (RuntimeUpdate.inProgress) {
                    dump()
                    return START_STICKY
                }
                // 安装中/已在跑时不重写 status：安装轮询期间向导可能重复 start 服务，
                // 无条件写 "running" 会把 "installing" 盖掉，重进向导快进就失灵了
                if (RuntimeState.status != "installing" && !WorkerDaemon.isAlive()) {
                    RuntimeState.status = "running"
                    RuntimeState.detail = getString(R.string.runtime_booting)
                }
                dump()
                Thread { bootstrap() }.start()
            }
        }
        return START_STICKY
    }

    /**
     * 启动流程：部署 workerd 代码 → proot 起 rootfs 内 node →
     * App 侧经 UDS（bind mount 的 files/sockets）打 /hello 互报版本。
     * [bootstrapping] 守卫：安装轮询期间向导/主页可能重复 start 服务，
     * 并发跑两个 install 会踩坏断点续传文件。
     */
    private fun bootstrap() {
        if (!bootstrappingFlag.compareAndSet(false, true)) return
        try {
            bootstrapLocked()
        } finally {
            bootstrappingFlag.set(false)
        }
    }

    private fun bootstrapLocked() {
        if (!ProotRuntime.isReady(this)) {
            // rootfs 未就位 → 首启下载 bundle（ubuntu-base+node+openssh+claude 全家桶）
            RuntimeState.progress = ""
            RuntimeState.detail = getString(R.string.runtime_downloading, RuntimeBootstrap.bundleUrl(this))
            RuntimeState.status = "installing"
            dump()
            val err = RuntimeBootstrap.install(this) { p ->
                RuntimeState.install = p
                RuntimeState.progress = p?.line() ?: ""
                dump() // 进度每变一次百分点落一次盘，adb 侧可盯 files/state.txt
            }
            RuntimeState.install = null
            RuntimeState.progress = ""
            if (err != null) {
                RuntimeState.status = "error"
                RuntimeState.detail = getString(R.string.runtime_install_fail, err)
                dump()
                return
            }
            RuntimeState.status = "running"
            RuntimeState.detail = getString(
                R.string.runtime_installed,
                File(filesDir, "runtime-version.txt").readLines().firstOrNull() ?: "?",
            )
            dump()
        }
        WorkerdDeploy.ensure(this)
        if (!WorkerDaemon.nodeInRootfs(this).exists()) {
            // rootfs 就位但 node 缺失是不可自愈的终态——置 error 让
            // 向导进错误页给重试，不再被当成「还在 Connecting」
            RuntimeState.status = "error"
            RuntimeState.detail = getString(R.string.runtime_no_node)
            dump()
            return
        }
        WorkerDaemon.start(this)
        RuntimeState.detail = getString(R.string.runtime_wait_workerd)
        dump()
        var lastErr = ""
        var hello: String? = null
        for (i in 1..50) { // proot+node 冷启几秒，轮询 UDS
            try {
                hello = UdsClient.get(WorkerDaemon.socketFile(this), "/hello")
                break
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                lastErr = e.message ?: e.javaClass.simpleName
                Thread.sleep(300)
            }
        }
        RuntimeState.hello = hello // 向导的完成判据（null=还没通）
        if (hello != null) {
            val j = runCatching { org.json.JSONObject(hello) }.getOrNull()
            if (j == null) {
                RuntimeState.hello = null
                RuntimeState.status = "error"
                RuntimeState.detail = getString(R.string.runtime_workerd_fail, "invalid /hello JSON")
                dump()
                return
            }
            RuntimeState.status = "running"
            // 协议 12：features 存进 RuntimeState，入口显隐按 feature 判断（§6.1）
            RuntimeState.features = runCatching {
                val f = j.optJSONArray("features")
                buildSet { if (f != null) for (i in 0 until f.length()) add(f.optString(i)) }
            }.getOrNull() ?: emptySet()
            RuntimeState.detail = getString(
                R.string.runtime_workerd_ok,
                j.optString("workerd"), j.optString("node"), j.optInt("proto"),
            )
            // workerd 就绪后按开关自启 sshd（电脑接入；Attach 广播/设置页都开得了开关）
            if (ConnPrefs.sshEnabled(this) && !SshDaemon.isAlive()) {
                if (SshDaemon.start(this)) RuntimeState.detail += "\nssh on (127.0.0.1:${SshDaemon.PORT})"
                else RuntimeState.detail += "\n" + SshDaemon.logTail(2)
            }
            // 本机 ADB 自连（开关在 AdbPrefs；含 keeper 起动与恢复链）
            if (com.letoy.agent.android.runtime.adb.AdbPrefs.enabled(this)) {
                com.letoy.agent.android.runtime.adb.AdbSetup.ensure(this, "service-start")
            }
        } else {
            // 握手 50 轮全败也是终态，同上进错误页
            RuntimeState.status = "error"
            RuntimeState.detail = getString(R.string.runtime_workerd_fail, lastErr) + "\n" + WorkerDaemon.logTail()
        }
        dump()
    }

    /**
     * 兜底：specialUse 类型当前无时限，但系统政策将来可能收紧；真被叫到时必须几秒内
     * stopSelf，否则抛 ForegroundServiceDidNotStopInTimeException 直接崩掉、带走在跑的轮。
     * 体面收摊：停 workerd、发「点此恢复」通知（有通知权限才可见，见）、留 error 状态。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(TIMEOUT_ID, buildNotification(R.string.runtime_timeout_title, R.string.runtime_timeout_text))
        stopSelf()
    }

    @Volatile private var timedOut = false

    override fun onDestroy() {
        WorkerDaemon.stop()
        SshDaemon.stop()
        com.letoy.agent.android.runtime.adb.AdbServerDaemon.stop()
        RuntimeState.hello = null
        if (timedOut) {
            // 超时收摊保留 error 态：MainActivity 据此回向导给恢复入口，而不是当成正常 idle
            RuntimeState.status = "error"
            RuntimeState.detail = getString(R.string.runtime_timeout_detail)
        } else {
            RuntimeState.status = "idle"
            RuntimeState.detail = ""
            RuntimeState.progress = ""
            RuntimeState.install = null
        }
        dump()
        super.onDestroy()
    }

    /** 调试导出：files/state.txt + files/runtime-env.sh（adb/CI 起 proot 用） */
    private fun dump() {
        runCatching {
            File(filesDir, "state.txt").writeText(
                "ts=${System.currentTimeMillis()}\nstatus=${RuntimeState.status}\n" +
                    "progress=${RuntimeState.progress}\n--- detail ---\n${RuntimeState.detail}\n" +
                    "--- workerd log ---\n${WorkerDaemon.logTail(50)}\n" +
                    "--- ssh (alive=${SshDaemon.isAlive()}) ---\n${SshDaemon.logTail(50)}\n" +
                    "--- adb (${RuntimeState.adb}) ---\n" +
                    "--- adb server (alive=${com.letoy.agent.android.runtime.adb.AdbServerDaemon.isAlive()}) ---\n" +
                    com.letoy.agent.android.runtime.adb.AdbServerDaemon.logTail(30) + "\n"
            )
            File(filesDir, "runtime-env.sh").writeText(
                "PROOT=${ProotRuntime.prootBinary(this)}\n" +
                    "PROOT_LOADER=${File(applicationInfo.nativeLibraryDir, "libproot_loader.so")}\n" +
                    "PROOT_TMP_DIR=${cacheDir.absolutePath}\n" +
                    "LD_LIBRARY_PATH=${File(filesDir, "lib")}\n" +
                    "ROOTFS=${ProotRuntime.rootfsDir(this)}\n"
            )
        }
    }

    private fun buildNotification(titleRes: Int = R.string.runtime_notif_title, textRes: Int = R.string.runtime_notif_text): Notification {
        // 点常驻通知 = 点桌面图标：原样回到 letoy（AppNav.main 不清栈）。原来不带 flag 的
        // Intent(MainActivity) 会在已有任务顶上再叠一个聊天页，返回回到同一个会话。
        // requestCode 避开 ChatNotify（同一个 intent，无会话时用 0）
        val pi = PendingIntent.getActivity(
            this, REQ_OPEN, AppNav.main(this, toChat = false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(titleRes))
            .setContentText(getString(textRes))
            .setSmallIcon(R.drawable.ic_stat_letoy)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL = "runtime"
        private const val ID = 1
        private const val TIMEOUT_ID = 2
        private const val REQ_OPEN = 0x1e7
        private val bootstrappingFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        const val ACTION_SSH_ON = "com.letoy.agent.android.action.SSH_ON"
        const val ACTION_SSH_OFF = "com.letoy.agent.android.action.SSH_OFF"
        const val ACTION_RESTART = "com.letoy.agent.android.action.RESTART"
        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, RuntimeService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, RuntimeService::class.java))
        fun restart(ctx: Context) = ctx.startForegroundService(
            Intent(ctx, RuntimeService::class.java).setAction(ACTION_RESTART)
        )
        /** workerd 是否活着（聊天页判断用；socket 就绪为准的粗近似） */
        fun isRunning(): Boolean = WorkerDaemon.isAlive()
        fun ssh(ctx: Context, on: Boolean) = ctx.startForegroundService(
            Intent(ctx, RuntimeService::class.java).setAction(if (on) ACTION_SSH_ON else ACTION_SSH_OFF)
        )
    }
}
