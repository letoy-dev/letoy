package com.letoy.agent.android.runtime.install

import android.content.Context
import com.letoy.agent.android.R
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.runtime.daemon.SshDaemon
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.UdsException
import com.letoy.agent.android.runtime.daemon.WorkerDaemon

/**
 * 运行时 OTA：版本协议极简——下载源旁边放 `<bundleUrl>.version`
 * 文本文件，首行即最新版本号（与 files/runtime-version.txt 首行比对，不等
 * 就算有新版）。不依赖 GitHub API（国内常不可达）。
 *
 * 更新流程（修复后）：全局单飞（[busy]，跨 Activity 成立，
 * 重进设置页只能附着进度）→ 提交前复查 [RuntimeState.chatBusy] → 旧 /root
 * 数据先搬进独立 roothome → 停 workerd → 安装（旧 rootfs 换名保留成
 * rootfs.old）→ 拉起新版并等 /hello 健康握手 → 成功才删 rootfs.old；新版
 * 起不来则回滚旧版再拉起，回滚结果如实报告（不再无凭据宣称已恢复）。
 */
object RuntimeUpdate {

    /** 整趟 OTA（下载 → 换盘 → 新版健康握手/回滚）的全局单飞锁，直到验证/回滚彻底结束才释放。 */
    private val updateLock = AtomicBoolean(false)
    /** 仅在停服换盘窗口内为 true，阻止 RuntimeService/watchdog 在 rootfs 换名瞬间拉起守护进程。 */
    private val swapping = AtomicBoolean(false)

    /** 换盘停服进行中：RuntimeService/watchdog 见此不拉起守护进程。 */
    val inProgress: Boolean get() = swapping.get()

    fun versionFile(ctx: Context): File = File(ctx.filesDir, "runtime-version.txt")

    /** 当前已装版本（runtime-version.txt 首行）；未装 = null（首启向导管辖，不算 OTA） */
    fun currentVersion(ctx: Context): String? =
        versionFile(ctx).takeIf { it.exists() }
            ?.readLines()?.firstOrNull { it.isNotBlank() }?.trim()

    /** 拉源上的最新版本号（镜像在前按序试，第一个答话的源说了算）；
     *  全部源都没提供 .version 或网络失败 = null */
    fun checkLatest(ctx: Context): String? {
        for (url in RuntimeBootstrap.bundleUrls(ctx)) {
            runCatching {
                val c = URL("$url.version").openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 20000
                if (c.responseCode == 200) {
                    return c.inputStream.bufferedReader().readLines()
                        .firstOrNull { it.isNotBlank() }?.trim()
                }
            }
        }
        return null
    }

    /** 整个更新（含拉起后的健康握手验证）进行中。[inProgress] 在验证阶段前就放行了
     *  （好让 RuntimeService 拉起新版），中途重进设置页要靠这个才知道还没完。 */
    @Volatile var running = false
        private set
    /** 最近一次更新的结论：null=成功；非空=失败原因。[running] 落下前写好。 */
    @Volatile var lastError: String? = null
        private set

    /** [onProgress] 透传安装进度；返回 null=成功（新版已通过健康握手）。 */
    fun update(
        ctx: Context,
        onProgress: (RuntimeBootstrap.InstallProgress?) -> Unit,
    ): String? {
        if (!updateLock.compareAndSet(false, true)) return ctx.getString(R.string.update_err_in_progress)
        running = true
        var result: String? = ctx.getString(R.string.update_err_interrupted)
        try {
            result = doUpdate(ctx, onProgress)
            return result
        } catch (e: Throwable) {
            // content call 触发的后台线程里没兜底的话，未捕获异常直接崩整个
            // App（重启后 lastError 内存态丢失，status 会装作 upd=ok）
            return "${e.javaClass.simpleName}: ${e.message ?: ""}".also { result = it }
        } finally {
            swapping.set(false)
            lastError = result
            running = false
            updateLock.set(false)
        }
    }

    private fun doUpdate(
        ctx: Context,
        onProgress: (RuntimeBootstrap.InstallProgress?) -> Unit,
    ): String? {
        val appCtx = ctx.applicationContext
        var stoppedDaemons = false
        try {
            // 旧 rootfs /root 里的用户数据先搬出：换 rootfs 才不丢
            ProotRuntime.ensureRootHome(appCtx)
            // 提交前复查：确认对话框期间可能已开新一轮流式
            if (RuntimeState.chatBusy) return ctx.getString(R.string.update_err_chat_busy)
            // 旧版本号先记下：install 一开始就把 runtime-version.txt 写成新版，
            // 回滚后不写回的话，再检查永远「已是最新」，这次更新再也装不上
            val oldVersionText = versionFile(appCtx).takeIf { it.exists() }?.readText()
            // 下载与解压期间保持现有服务在线；等 bundle 校验+解压到 rootfs.new 全部完成后，
            // 仅在原子换名 rootfs 前的一瞬间停服换盘
            val err = RuntimeBootstrap.install(appCtx, onProgress) {
                if (RuntimeState.chatBusy) return@install ctx.getString(R.string.update_err_chat_busy_swap)
                swapping.set(true)
                if (WorkerDaemon.isAlive()) {
                    try {
                        val reply = UdsClient.post(WorkerDaemon.socketFile(appCtx), "/runtime/prepare-update", "{}")
                        if (!org.json.JSONObject(reply).optBoolean("ready")) {
                            return@install ctx.getString(R.string.update_err_check_failed)
                        }
                    } catch (e: Exception) {
                        return@install ctx.getString(
                            if (e is UdsException && e.ecode == "session_busy") R.string.update_err_chat_busy_swap
                            else R.string.update_err_check_failed
                        )
                    }
                }
                stoppedDaemons = true
                WorkerDaemon.stop() // 释放 rootfs 的 bind mount，换名才不被占
                SshDaemon.stop()
                com.letoy.agent.android.runtime.adb.AdbServerDaemon.stop()
                null
            }
            if (err != null) {
                swapping.set(false) // 先放行闸门，start 才会真正 bootstrap
                if (stoppedDaemons) RuntimeService.start(appCtx) // 旧 rootfs 未被破坏（或已还原），原样拉起
                return err
            }
            // 新 rootfs 替换完成后必须重建全部按需安装 Worker 的软链，否则已装 Worker 立即失踪
            runCatching { WorkerPacks.relink(appCtx) }
            swapping.set(false)
            // 等新运行时健康握手成功才算更新完成。
            // 必须先清掉更新前可能残留的 error 态与旧 hello，否则循环第 1 轮读到旧 error 会 0ms 误回滚
            RuntimeState.hello = null
            RuntimeState.status = "installing"
            RuntimeState.detail = ""
            RuntimeService.start(appCtx)
            var failDetail: String? = null
            for (i in 1..100) { // bootstrap 自身握手 50×300ms，这里给双倍余量
                val h = RuntimeState.hello
                if (h != null) {
                    File(appCtx.filesDir, "rootfs.old").deleteRecursively() // 验证通过才删旧版
                    return null
                }
                if (RuntimeState.status == "error") { failDetail = RuntimeState.detail; break }
                Thread.sleep(300)
            }
            // 新版起不来：回滚旧版（rootfs.old），回滚结果如实报告
            swapping.set(true)
            WorkerDaemon.stop()
            SshDaemon.stop()
            com.letoy.agent.android.runtime.adb.AdbServerDaemon.stop()
            val rootfs = ProotRuntime.rootfsDir(appCtx)
            val backup = File(appCtx.filesDir, "rootfs.old")
            val rollback = when {
                !backup.exists() -> ctx.getString(R.string.update_err_no_backup)
                rootfs.deleteRecursively() && backup.renameTo(rootfs) -> {
                    oldVersionText?.let { runCatching { versionFile(appCtx).writeText(it) } }
                    runCatching { WorkerPacks.relink(appCtx) }
                    ctx.getString(R.string.update_err_rolled_back)
                }
                else -> ctx.getString(R.string.update_err_rollback_failed)
            }
            swapping.set(false)
            RuntimeState.hello = null
            RuntimeState.status = "idle"
            RuntimeService.start(appCtx)
            val why = failDetail?.lineSequence()?.firstOrNull()?.take(120)
                ?: ctx.getString(R.string.update_err_handshake_timeout)
            return "$why — $rollback"
        } finally {
            swapping.set(false)
        }
    }
}
