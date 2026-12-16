package com.letoy.agent.android.setup

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.worker.WorkerInfo
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.UdsException
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.ui.theme.LetoyTheme
import org.json.JSONObject
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R
import com.letoy.agent.android.terminal.TerminalActivity
import com.letoy.agent.android.worker.WorkerDetailActivity

/** 原生登录页：workerd 代跑 CLI 登录，这里只管状态机与轮询。
 *  extras：worker（必填）、method（可选，省略=默认）、from（onboard|chat|settings）、
 *  useAfterLogin（settings 来的默认 false——登录不一定切走当前 Provider）。 */
class LoginActivity : LetoyActivity() {
    private val handler = Handler(Looper.getMainLooper())

    /** 页面状态（客户端状态机，终态大写后缀便于分辨） */
    private var page by mutableStateOf(PageState.Starting)
    /** 最近一次 job 快照（login.update/status 拿到的完整 JSON） */
    private var job by mutableStateOf<JSONObject?>(null)
    /** Failed 页错误码（job.error.code 或客户端映射） */
    private var failCode by mutableStateOf("generic")
    /** 成功页账号（succeeded 从 job.account、already_logged_in 从 body.auth 取） */
    private var account by mutableStateOf<String?>(null)
    /** Busy 页那个「另一种方式」的任务（login_busy body 里带的 job） */
    private var busyJob by mutableStateOf<JSONObject?>(null)
    /** 倒计时展示（expiresAt - now，纯展示；终态判定全靠服务端） */
    private var remainMs by mutableStateOf(-1L)
    /** NeedCode 提交中（按钮转圈） */
    private var submitting by mutableStateOf(false)
    /** 返回键确认框（非终态时先问「取消登录？」） */
    private var confirmCancel by mutableStateOf(false)

    private lateinit var worker: String
    private var method: String? = null
    private var from = "onboard"
    private var useAfterLogin = true
    private var forceRelogin = false
    /** 轮询开关：onPause 停、onResume 立即查一次再续 */
    @Volatile private var polling = false
    @Volatile private var jobId: String? = null

    enum class PageState {
        Starting, WaitingUrl, ShowUrl, ShowDeviceCode, NeedCode, Verifying, Success, Busy, Failed
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        worker = intent.getStringExtra("worker")?.takeIf { it.isNotBlank() } ?: "claude"
        method = intent.getStringExtra("method")?.takeIf { it.isNotBlank() }
        from = intent.getStringExtra("from")?.takeIf { it in listOf("onboard", "chat", "settings") } ?: "onboard"
        useAfterLogin = intent.getBooleanExtra("useAfterLogin", from != "settings")
        forceRelogin = intent.getBooleanExtra("force", false)
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                LoginPage(worker, page, job, busyJob, failCode, remainMs, submitting, from, account,
                    confirmCancel,
                    ::openBrowser, ::copyText, ::submitCode, ::cancelBusyAndRestart, ::retry,
                    ::useApiKey, ::useTerminal,
                    ::backPressed, ::dismissCancel, ::finishLogin)
            }
        }
        if (!RuntimeService.isRunning()) RuntimeService.start(this)
        start(force = forceRelogin)
        tick()
    }

    private var startGen = 0
    private val pollRunnable = Runnable { pollOnce() }
    private val tickRunnable = Runnable { tick() }

    private fun shouldPoll(): Boolean = when (page) {
        PageState.WaitingUrl, PageState.ShowUrl, PageState.ShowDeviceCode,
        PageState.NeedCode, PageState.Verifying -> true
        PageState.Starting, PageState.Success, PageState.Failed, PageState.Busy -> false
    }

    private fun schedulePoll() {
        handler.removeCallbacks(pollRunnable)
        if (polling && shouldPoll()) handler.postDelayed(pollRunnable, 1000)
    }

    override fun onResume() {
        super.onResume()
        polling = true
        handler.removeCallbacks(pollRunnable)
        if (shouldPoll()) pollOnce()
    }

    override fun onPause() {
        polling = false
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    override fun onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy() }

    /** POST /login/start：200（含 reused）按 job.state 映射；特殊错误码单独接住。 */
    private fun start(force: Boolean = false) {
        val gen = ++startGen
        handler.removeCallbacks(pollRunnable)
        jobId = null
        job = null
        busyJob = null
        page = PageState.Starting
        Thread {
            val res = runCatching {
                val body = JSONObject().put("worker", worker).put("useAfterLogin", useAfterLogin)
                method?.let { body.put("method", it) }
                if (force) body.put("force", true)
                UdsClient.post(WorkerDaemon.socketFile(this), "/login/start", body.toString(), 8000)
            }
            handler.post {
                if (gen != startGen || isDestroyed) return@post
                res.onSuccess { applyJob(JSONObject(it).optJSONObject("job")) }
                res.onFailure { onStartError(it) }
                schedulePoll()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun onStartError(e: Throwable) {
        val ue = e as? UdsException
        when (ue?.ecode) {
            "already_logged_in" -> {
                account = runCatching { JSONObject(ue.body).optJSONObject("auth")?.optString("account") }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                page = PageState.Success
            }
            "login_busy" -> {
                busyJob = runCatching { JSONObject(ue.body).optJSONObject("job") }.getOrNull()
                page = PageState.Busy
            }
            "worker_missing" -> { failCode = "cli_missing"; page = PageState.Failed }
            "login_unsupported", "bad_worker", "spawn_failed" -> { failCode = ue.ecode!!; page = PageState.Failed }
            else -> { failCode = "generic"; page = PageState.Failed }
        }
    }

    /** job 快照 → 页面状态（cancelled 用户自己点的，直接关页） */
    private fun applyJob(j: JSONObject?) {
        j ?: return
        job = j
        jobId = j.optString("id").takeIf { it.isNotBlank() } ?: jobId
        val state = j.optString("state")
        val errObj = j.optJSONObject("error")
        when (state) {
            "starting" -> page = PageState.WaitingUrl
            "awaiting_browser" -> page = if (j.optString("userCode").isNotBlank()) PageState.ShowDeviceCode else PageState.ShowUrl
            "awaiting_code" -> page = PageState.NeedCode
            "verifying" -> page = PageState.Verifying
            "succeeded" -> {
                account = j.optJSONObject("account")?.optString("email")?.takeIf { it.isNotBlank() }
                page = PageState.Success
            }
            "failed" -> { failCode = errObj?.optString("code") ?: "cli_exited"; page = PageState.Failed }
            "expired" -> { failCode = "timeout"; page = PageState.Failed }
            "cancelled" -> finish()
        }
    }

    private var pollFailCount = 0

    /** 状态跟进轮询：页面可见且处于进行中状态时 1s 一查，单一 Runnable 防切后台倍增，终态/Busy 自动停。 */
    private fun pollOnce() {
        if (!polling || !shouldPoll()) return
        val gen = startGen
        val id = jobId ?: run { schedulePoll(); return }
        Thread {
            val res = runCatching {
                UdsClient.get(WorkerDaemon.socketFile(this), "/login/status?id=$id", 5000)
            }
            handler.post {
                if (gen != startGen || isDestroyed || !shouldPoll()) return@post
                res.onSuccess {
                    pollFailCount = 0
                    applyJob(JSONObject(it).optJSONObject("job"))
                    schedulePoll()
                }.onFailure { err ->
                    pollFailCount++
                    val ue = err as? UdsException
                    // workerd 重启导致 404 login_not_found 或连续失败 5 次：显式切失败页允许重试，不再无限转圈
                    if (ue?.http == "404" || pollFailCount >= 5) {
                        pollFailCount = 0
                        failCode = if (ue?.http == "404") "cli_exited" else "network"
                        page = PageState.Failed
                    } else {
                        schedulePoll()
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** 倒计时刷新（每秒一次，只在非终态页有意义；到点不本地判，等服务端 expired） */
    private fun tick() {
        val exp = job?.optLong("expiresAt", 0) ?: 0
        remainMs = if (exp > 0) exp - System.currentTimeMillis() else -1L
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 1000)
    }

    /** 「在浏览器打开」：找不到浏览器就自动复制 + Toast */
    private fun openBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: android.content.ActivityNotFoundException) {
            copyText(url)
            Toast.makeText(this, getString(R.string.login_no_browser_copied), Toast.LENGTH_SHORT).show()
        }
    }

    /** 复制（URL 含 state/PKCE 参数，标敏感防剪贴板预览外泄；13+ 系统自己弹提示） */
    private fun copyText(text: String) {
        val clip = ClipData.newPlainText("letoy", text)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(clip)
        if (android.os.Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, getString(R.string.chat_copied), Toast.LENGTH_SHORT).show()
        }
    }

    /** NeedCode 提交授权码（POST /login/input；code 不进任何日志） */
    private fun submitCode(code: String) {
        val id = jobId ?: return
        submitting = true
        Thread {
            val res = runCatching {
                UdsClient.post(WorkerDaemon.socketFile(this), "/login/input",
                    JSONObject().put("id", id).put("code", code).toString(), 5000)
            }
            handler.post {
                submitting = false
                res.onSuccess { applyJob(JSONObject(it).optJSONObject("job")) }
                    .onFailure {
                        val msg = if ((it as? UdsException)?.ecode == "bad_code") getString(R.string.login_bad_code)
                            else getString(R.string.login_submit_failed_fmt, it.message ?: it.javaClass.simpleName)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Busy 页「取消它并继续」：先切 Starting 防连点，cancel 另一 method 后保留 forceRelogin 重启 */
    private fun cancelBusyAndRestart() {
        if (page == PageState.Starting) return
        page = PageState.Starting
        Thread {
            runCatching {
                UdsClient.post(WorkerDaemon.socketFile(this), "/login/cancel",
                    JSONObject().put("worker", worker).toString(), 5000)
            }
            handler.post { if (!isDestroyed) start(force = forceRelogin) }
        }.apply { isDaemon = true }.start()
    }

    private fun retry() = start(force = forceRelogin)

    /** Failed 页次级：改用 API Key（去该 Worker 配 Provider） */
    private fun useApiKey() {
        // 从 Worker 详情页进来的（from=settings）：它就在下面，关掉本页即回去；再开一个会叠出
        // 两层同一 Worker 的详情页，返回又回到同一页
        if (from != "settings") startActivity(Intent(this, WorkerDetailActivity::class.java).putExtra("worker", worker))
        finish()
    }

    /** Failed 页次级：终端兜底（原来的登录路径；loginCmd 来自注册表兜底） */
    private fun useTerminal() {
        val cmd = WorkerInfo.fallback.find { it.id == worker }?.loginCmd ?: "claude"
        startActivity(Intent(this, TerminalActivity::class.java).putExtra("cmd", cmd))
        finish()
    }

    /** 返回键：非终态弹确认（UI 层显示 confirmCancel 框）；终态或 Busy 直接 finish（不误撤别人的登录） */
    private fun backPressed() {
        if (page == PageState.Success || page == PageState.Failed || page == PageState.Busy) { finish(); return }
        confirmCancel = true
    }

    private fun dismissCancel(doCancel: Boolean) {
        confirmCancel = false
        if (!doCancel) return
        val id = jobId
        Thread {
            runCatching {
                val body = if (id != null) JSONObject().put("id", id) else JSONObject().put("worker", worker)
                UdsClient.post(WorkerDaemon.socketFile(this), "/login/cancel", body.toString(), 5000)
            }
        }.apply { isDaemon = true }.start()
        finish()
    }

    /** 成功页主按钮：回结果给调用方（向导/设置页据此刷新） */
    private fun finishLogin() {
        setResult(RESULT_OK)
        finish()
    }
}
