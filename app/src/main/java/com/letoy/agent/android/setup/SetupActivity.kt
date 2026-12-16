package com.letoy.agent.android.setup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings

import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.core.prefs.OnboardPrefs
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.install.RuntimeBootstrap.InstallProgress
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.core.util.SpeedMeter
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.core.prefs.WorkerPrefs
import com.letoy.agent.android.terminal.TerminalActivity
import com.letoy.agent.android.core.notify.NotifPermission
import com.letoy.agent.android.runtime.install.WorkerPacks
import com.letoy.agent.android.ui.theme.LetoyTheme
import org.json.JSONObject
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.MainActivity
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.WorkerDetailActivity

/** 安装仍在前台服务运行；离开页面不中断下载，失败重试沿用断点。 */
class SetupActivity : LetoyActivity() {
    private var step by mutableStateOf(STEP_WELCOME)
    private val handler = Handler(Looper.getMainLooper())
    private val speedMeter = SpeedMeter()
    private var detail by mutableStateOf("")
    private var stat by mutableStateOf("")
    private var progress by mutableStateOf<Float?>(null)
    private var workerd by mutableStateOf("?")
    /** 安装阶段是不是「解压」——安装页四段清单要区分「下载中」和「解压中」 */
    private var extracting by mutableStateOf(false)
    /** 从设置/空态卡直接进来的 Worker 勾选页：返回应该回上一页，而不是回欢迎页 */
    private var launchedForWorkers = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 设置页/聊天空态「安装 Worker」直接落到勾选步
        if (intent?.getIntExtra(EXTRA_STEP, -1) == STEP_WORKERS) {
            launchedForWorkers = true
            step = STEP_WORKERS
            if (!RuntimeService.isRunning()) RuntimeService.start(this)
        }
        // MainActivity 快进：运行时已就绪但还没连过 AI → 直接落 CONNECT 步
        if (intent?.getIntExtra(EXTRA_STEP, -1) == STEP_CONNECT && ProotRuntime.isReady(this)) {
            // 装完 runtime 还没选过 worker（比如在勾选页杀掉 App）：先回勾选页
            step = if (needsWorkerChoice()) STEP_WORKERS else STEP_CONNECT
            // MainActivity 的快进 redirect 在 start() 之前 return 了，这里得自己拉起服务，
            // 否则新进程里 workerd 永远起不来、hello 不来、探针也只能一直失败
            if (!RuntimeService.isRunning()) RuntimeService.start(this)
            // 快进路径没走 renderInstalling，版本号从缓存的 hello 里补
            RuntimeState.hello?.let {
                workerd = runCatching { JSONObject(it).optString("workerd") }.getOrNull() ?: "?"
            }
            probeProviders()
        }
        // 系统返回键也走同一套：错误页回到上一步，而不是直接退出 App
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
        setContent {
            LetoyTheme {
                if (step == STEP_WORKERS) {
                    WorkerSetupScreen(
                        onDone = { ids ->
                            markWorkerChoice()
                            if (launchedForWorkers) {
                                finish() // 回到调起它的设置页/聊天页，由那边自己刷新
                            } else if (ids.isEmpty()) {
                                // 一个都没装成 / 用户取消勾选：等同跳过，别把用户卡在连接页
                                connectSkip()
                            } else {
                                step = STEP_CONNECT
                                probeProviders()
                            }
                        },
                        onSkip = {
                            markWorkerChoice()
                            if (launchedForWorkers) finish() else connectSkip()
                        })
                } else {
                    SetupPage(step, detail, stat, progress, workerd, extracting,
                        ::primary, ::secondary, ::back,
                        onLoginClaude = { connectLogin("claude") }, onLoginCodex = { connectLogin("codex") },
                        onLoginAgy = ::connectAgy,
                        onApiKey = ::connectApiKey, onSkip = ::connectSkip)
                }
            }
        }
    }

    override fun onResume() { super.onResume(); handler.removeCallbacks(poll); poll.run() }
    override fun onPause() { super.onPause(); handler.removeCallbacks(poll) }

    private val poll = object : Runnable {
        override fun run() {
            // 中途重进（安装中退出过/转屏重建已由 configChanges 消掉，这里兜底）：
            // 按服务现状快进步骤，欢迎/电池引导不用重走。install != null 也算安装中
            // ——status 有被短暂写成 running 的窗口（onStartCommand 与安装线程竞态）
            if (step == STEP_WELCOME || step == STEP_BATTERY) when {
                RuntimeState.status == "installing" || RuntimeState.install != null -> step = STEP_INSTALL
                RuntimeState.status == "error" -> { detail = RuntimeState.detail; step = STEP_ERROR }
            }
            // 系统对话框里已同意后台运行 → 回来自动继续安装，
            // 不再要求重新授权、也不逼用户点「暂不设置」
            if (step == STEP_BATTERY && batteryGranted()) { startInstall(); return }
            // 错误页也盯着：后台握手迟到成功（冷启慢）时自己前进到完成，不用再点重试
            if (step == STEP_INSTALL || (step == STEP_ERROR && RuntimeState.hello != null)) renderInstalling()
            // CONNECT 步 workerd 熔断 → 回错误页（复用重试）
            if (step == STEP_CONNECT && RuntimeState.status == "error") {
                detail = RuntimeState.detail; step = STEP_ERROR
            }
            // 快进进 CONNECT 时握手多半还没完成，hello 到了补版本号
            if (step == STEP_CONNECT && workerd == "?") {
                RuntimeState.hello?.let {
                    workerd = runCatching { JSONObject(it).optString("workerd") }.getOrNull() ?: "?"
                }
            }
            // 探针失败（workerd 还没起）要重试，否则已有 Provider 的用户卡在 CONNECT
            if (step == STEP_CONNECT && !probeDone) probeProviders()
            handler.postDelayed(this, 400)
        }
    }

    /** 新 runtime 不带 CLI：没有任何 worker（含内置）时才让用户选 */
    private fun needsWorkerChoice(): Boolean =
        !java.io.File(filesDir, "workers-chosen").exists() &&
            WorkerPacks.installed(this).keys.none { it == "claude" || it == "codex" || it == "dsh" || it == "agy" }

    /** 选过（含「只装 Linux」）就不再重复弹；以后从设置/空态卡补装 */
    private fun markWorkerChoice() = runCatching { java.io.File(filesDir, "workers-chosen").createNewFile() }

    /** 错误页的返回回到上一步（欢迎页），别一按就退出 App；顺带清掉 error 状态，
     *  否则轮询会立刻把页面弹回错误页 */
    private fun back() {
        when (step) {
            STEP_ERROR -> {
                if (RuntimeState.status == "error") {
                    RuntimeState.status = "idle"
                    RuntimeState.detail = ""
                }
                detail = ""
                progress = null
                stat = ""
                step = STEP_WELCOME
            }
            STEP_WORKERS -> finish()
            STEP_BATTERY -> step = STEP_WELCOME
            else -> finish()
        }
    }

    private fun batteryGranted(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(packageName) == true

    private fun primary() {
        when (step) {
            STEP_WELCOME -> if (ProotRuntime.isReady(this)) startInstall() else step = STEP_BATTERY
            STEP_BATTERY -> requestBattery()
            STEP_ERROR -> startInstall()
            STEP_DONE, STEP_CONNECT -> { startActivity(AppNav.main(this)); finish() }
        }
    }

    /** CONNECT 卡片动作：登录卡直接进原生登录页 */
    private fun connectLogin(worker: String) {
        OnboardPrefs.set(this, "login")
        WorkerPrefs.set(this, worker)
        startActivity(AppNav.main(this))
        startActivity(Intent(this, LoginActivity::class.java)
            .putExtra("worker", worker).putExtra("from", "onboard"))
        finish()
    }

    private fun connectApiKey() {
        OnboardPrefs.set(this, "provider")
        // 只装了 codex / dsh 时落到真装了的那个；agy 只支持 CLI 自身登录，不能作为 API Key Worker。
        val who = WorkerPacks.installed(this).keys.firstOrNull { it == "claude" }
            ?: WorkerPacks.installed(this).keys.firstOrNull { it != "agy" }
            ?: return
        WorkerPrefs.set(this, who)
        startActivity(AppNav.main(this))
        startActivity(Intent(this, WorkerDetailActivity::class.java).putExtra("worker", who))
        finish()
    }

    /** agy 的凭证在 CLI 自己的 Google OAuth 缓存里；登录必须在终端完成。 */
    private fun connectAgy() {
        OnboardPrefs.set(this, "login")
        WorkerPrefs.set(this, "agy")
        startActivity(AppNav.main(this))
        startActivity(Intent(this, TerminalActivity::class.java)
            .putExtra("cmd", "AGY_CLI_DISABLE_AUTO_UPDATE=true agy"))
        finish()
    }

    private fun connectSkip() {
        OnboardPrefs.set(this, "skipped")
        startActivity(AppNav.main(this))
        finish()
    }

    private fun secondary() {
        if (step == STEP_BATTERY) startInstall()
    }

    private fun startInstall() {
        // 重试：先把 error 摘掉，并强制停掉可能假死但仍存活的旧 workerd，
        // 避免 WorkerDaemon.start 看到 proc.isAlive 直接放行继续握手超时死循环。
        if (RuntimeState.status == "error") {
            com.letoy.agent.android.runtime.daemon.WorkerDaemon.stop()
            RuntimeState.hello = null
            RuntimeState.status = "installing"
            RuntimeState.detail = ""
        } else if (!ProotRuntime.isReady(this)) {
            RuntimeState.hello = null
        }
        RuntimeService.start(this) // bootstrap 复用 .part 文件，重试断点接着下
        speedMeter.reset()
        progress = null
        stat = getString(R.string.setup_phase_prepare)
        step = STEP_INSTALL
        // startForegroundService 异步交给 onStartCommand，下一次轮询再读新状态。
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 400)
    }

    /** OEM 不让弹请求时退到系统电池优化列表。 */
    private fun requestBattery() {
        val pkg = Uri.parse("package:$packageName")
        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }

    private fun renderInstalling() {
        if (RuntimeState.status == "error") {
            detail = RuntimeState.detail
            step = STEP_ERROR
            return
        }
        RuntimeState.hello?.let {
            workerd = runCatching { JSONObject(it).optString("workerd") }.getOrNull() ?: "?"
            // 新 rootfs 里没有 worker 软链：装完立刻按 pack 重建，别等下次启动
            Thread { runCatching { WorkerPacks.relink(this) } }.start()
            // hello 之后不直接 DONE——没连过 AI（pref 空）的
            // 新用户进 CONNECT 步；后台探一次 /providers，已有 Provider 就 auto 跳过
            // core runtime 装完先让用户选 worker；老 runtime 自带 claude/codex 的直接跳过
            if (step != STEP_WORKERS && needsWorkerChoice()) { step = STEP_WORKERS; return }
            if (step == STEP_WORKERS) return
            if (OnboardPrefs.get(this) != null) { step = STEP_DONE; return }
            step = STEP_CONNECT
            NotifPermission.ensure(this)
            probeProviders()
            return
        }
        val p = RuntimeState.install
        when {
            p != null && p.phase == InstallProgress.Phase.DOWNLOAD -> {
                extracting = false
                progress = if (p.total > 0) p.pct.coerceIn(0, 100) / 100f else null
                // 跳过连接前的 (0, 0) 占位回调，避免断点续传首帧把已有 .part 体积算成瞬时网速
                val bps = if (p.done > 0L || p.total > 0L) {
                    speedMeter.sample(SystemClock.elapsedRealtime(), p.done)
                } else 0L
                stat = p.line() + (if (bps > 0L) " · ${SpeedMeter.format(bps)}" else "")
            }
            p != null && p.phase == InstallProgress.Phase.EXTRACT -> {
                speedMeter.reset()
                extracting = true
                progress = null
                stat = getString(R.string.setup_phase_extract)
            }
            ProotRuntime.isReady(this) -> {
                // 解压完成进入 workerd 冷启动与首次握手期间保持阶段单调推进，不再倒退回下载阶段
                speedMeter.reset()
                extracting = true
                progress = null
                stat = RuntimeState.detail.ifBlank { getString(R.string.setup_phase_prepare) }
            }
            else -> {
                speedMeter.reset()
                extracting = false
                progress = null
                stat = getString(R.string.setup_phase_prepare)
            }
        }
    }

    /** 已有 Provider或有效登录态就 auto 跳过 CONNECT。
     *  拿到任何应答（含空列表）即算探完；连不上（workerd 没起）留给 poll 重试 */
    private var probeDone = false
    private var probing = false
    private fun probeProviders() {
        if (probing) return
        probing = true
        Thread {
            val res = runCatching {
                JSONObject(UdsClient.get(WorkerDaemon.socketFile(this), "/providers"))
                    .optJSONArray("providers")?.length() ?: 0
            }
            probing = false
            res.onSuccess { n ->
                probeDone = true
                if (n > 0) {
                    OnboardPrefs.set(this, "auto")
                    handler.post { if (step == STEP_CONNECT) step = STEP_DONE }
                }
            }
        }.start()
    }

    companion object {
        const val STEP_WELCOME = 0
        const val STEP_BATTERY = 1
        const val STEP_INSTALL = 2
        const val STEP_ERROR = 3
        const val STEP_DONE = 4
        const val STEP_CONNECT = 5
        const val STEP_WORKERS = 6
        /** MainActivity 快进用：运行时已就绪但还没连过 AI，直接落 CONNECT 步 */
        const val EXTRA_STEP = "step"
    }
}
