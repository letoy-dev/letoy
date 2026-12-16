package com.letoy.agent.android.phone

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import androidx.core.graphics.scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/**
 * 操作手机的控制核心（docs/phone-ctrl.md；专注主屏前台控制，不含后台屏、文字识别、
 * 托管、collect/system/note-app/adb）。
 *
 * 一轮手机任务的来回：workerd 在「操作手机」轮开始时经 [PhoneSocket] 登记（register → taskId）、每 5 秒续租、
 * 轮末撤销；模型经 rootfs 里的 stdio 小桥连进来，所有工具调用都落到 [action]。安全层策略：
 * 全机一把控制锁（begin）、快照编号校验、动作去重（requestId）、高危动作精确确认、密码验证码交给用户接管、
 * 暂停/停止/锁屏即撤销、停止后冷却 60 秒。
 *
 * 状态全归主线程；socket 线程把请求切到主线程来做。
 */
@android.annotation.SuppressLint("StaticFieldLeak") // Application context；driver/overlay 在服务断开时清掉
object PhoneControl {
    data class Status(val enabled: Boolean = false, val connected: Boolean = false, val listening: Boolean = false,
                      val taskId: String? = null, val worker: String? = null, val phase: String = "IDLE", val startedAt: Long = 0,
                      val sessionId: String? = null, val error: String? = null, val cooldownUntil: Long = 0, val autoMode: Boolean = false)

    /** App 层给的几样能力（LetoyApp 里实现）。 */
    interface Bridge {
        /** 截主屏（无障碍截图） */
        suspend fun captureScreen(): Bitmap
        /** 让 letoy 自己的界面退到后台（收键盘），把屏幕让给要操作的 App */
        suspend fun retreat()
        /** 用户在状态条上点了停止：让 workerd 停掉这一轮 */
        suspend fun stopRun(session: String)
    }

    private val mutable = MutableStateFlow(Status())
    val status = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: Context
    private lateinit var bridge: Bridge
    private var host: PhoneA11yService? = null
    private var driver: PhoneDriver? = null
    private var overlay: PhoneOverlay? = null
    private var socket: PhoneSocket? = null
    private var owner: Task? = null
    private var cooldown = 0L
    private var started = false
    private val tasks = linkedMapOf<String, Task>()
    private val stoppedTasks = linkedSetOf<String>()
    private val finishedTasks = linkedSetOf<String>()
    private val actions = Mutex()
    private val captures = Mutex()
    private var lastCaptureAt: Long? = null

    /** 逐步确认模式下要停下来问的（点了就把东西发出去、装上、删掉的）。 */
    private val sensitive = Regex("发送|付款|支付|转账|删除|卸载|安装|恢复出厂|确认购买|提交订单|send|pay|delete|uninstall|install|purchase", RegexOption.IGNORE_CASE)
    /** 自动执行模式下仍要停下来问的：花钱、卸载、删数据、重置、注销、密码与授权这类做了就收不回来的。 */
    private val highRisk = Regex("付款|支付|转账|红包|购买|下单|提交订单|确认订单|结算|充值|提现|免密|密码|卸载|删除|清空|清除数据|清除缓存|移除|恢复出厂|格式化|重置|注销|解绑|退出登录|授权|允许|" +
        "pay|purchase|checkout|password|uninstall|delete|erase|wipe|factory reset|remove|authorize|grant", RegexOption.IGNORE_CASE)
    /** 二次确认弹窗里的通用肯定按钮：屏幕上下文命中高危词或系统权限弹窗时不可跳过确认。 */
    private val genericConfirm = Regex("^(确定|确认|同意|继续|允许|仅在使用中允许|始终允许|好|好的|是|OK|Allow|Confirm|Continue|Yes)$", RegexOption.IGNORE_CASE)

    private class Task(val id: String, val worker: String, val sessionId: String) {
        var heartbeat = System.currentTimeMillis()
        var activeAt = 0L
        var pausedAt = 0L
        @Volatile var revoked = false
        @Volatile var activeJob: kotlinx.coroutines.Job? = null
        var phase = "REGISTERED"
        var lastAction = ""
        var lastScreen = ""
        var repeats = 0
        var decision: CompletableDeferred<Boolean>? = null
        val cache = linkedMapOf<String, Pair<String, JSONObject>>()
        val confirmations = HashMap<String, String>()
        /** 只留最近几张能用来坐标点击；总张数另有上限 */
        val shots = LinkedHashMap<String, Shot>()
        var shotCount = 0
        /** 上一张截图的像素哈希：没有界面树时靠它判断划动后画面动没动 */
        var lastImageHash: String? = null
        var rulesSent = false
        var waitingResume = false
    }
    private data class Shot(val snapshot: String, val width: Int, val height: Int, val originalWidth: Int, val originalHeight: Int,
                            val rotation: Int, val imageHash: String?)

    private const val PREFS = "phone_control"
    /** 一次任务的操作时长上限（不含暂停） */
    private const val MAX_ACTIVE_MS = 30 * 60_000L
    private const val MAX_SHOTS = 300
    private const val KEEP_SHOTS = 8
    private const val OPEN_WAIT_ROUNDS = 8
    private const val JUMP_ALLOWED = "三星「letoy 想要打开」跳转确认：已勾「总是允许」并点「打开」"

    fun initialize(context: Context, delegate: Bridge) {
        if (started) return
        started = true; app = context.applicationContext; bridge = delegate
        socket = PhoneSocket(socketName(app)).takeIf { it.start() }
        mutable.value = Status(enabled = enabled(), listening = socket != null, autoMode = autoMode())
        scope.launch {
            PhoneA11yService.host.collect { service ->
                tasks.values.toList().forEach { revoke(it, "TASK_EXPIRED", it === owner) }
                overlay?.hide()
                host = service
                overlay = service?.let { PhoneOverlay(it) }
                driver = service?.let { s -> PhoneDriver(s) { block -> overlay?.passThrough(block) ?: block() } }
                publish()
            }
        }
        scope.launch {
            while (isActive) {
                delay(1000)
                val now = System.currentTimeMillis()
                tasks.values.toList().forEach { t ->
                    val paused = if (t.phase == "PAUSED") now - t.pausedAt else 0
                    if (now - t.heartbeat > 30_000 || (t.activeAt > 0 && now - t.activeAt - paused > MAX_ACTIVE_MS)) revoke(t, "EXPIRED", t === owner)
                }
                owner?.let { t -> if (locked()) revoke(t, "LOCKED", true) }
            }
        }
    }

    /** 抽象 socket 名（workerd 经 LETOY_PHONE_SOCK=@<名> 连）：带包名，debug/release 两个包互不串。 */
    fun socketName(ctx: Context) = ctx.packageName + ".phone"

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled() = started && prefs().getBoolean("enabled", false)
    /** 自动执行：普通动作不再逐个确认，只有高危操作才停下来问。默认逐步确认。 */
    private fun autoMode() = prefs().getBoolean("auto", false)
    fun setAutoMode(on: Boolean) {
        prefs().edit { putBoolean("auto", on) }
        owner?.let { if (it.phase in setOf("ACTIVE", "PAUSED")) activeOverlay(it) }
        publish()
    }
    fun setEnabled(on: Boolean) {
        prefs().edit { putBoolean("enabled", on) }
        if (!on) tasks.values.toList().forEach { revoke(it, "TASK_EXPIRED", it === owner) }
        publish()
    }
    /** 用户在状态条或设置页点停止 */
    fun stop() {
        cooldown = System.currentTimeMillis() + 60_000
        owner?.let { revoke(it, "USER_STOPPED", true) }
        publish()
    }
    fun resumeControl() { cooldown = 0; publish() }

    /** 暂停：之后的动作和读屏都不执行；正在进行的那一个会做完。 */
    fun pause() {
        val t = owner ?: return
        if (t.phase != "ACTIVE") return
        t.phase = "PAUSED"; t.pausedAt = System.currentTimeMillis()
        publish(null); activeOverlay(t)
        overlay?.detail(str(com.letoy.agent.android.R.string.phone_overlay_paused_detail))
    }
    fun resume() {
        val t = owner ?: return
        if (t.phase != "PAUSED") return
        t.activeAt += System.currentTimeMillis() - t.pausedAt // 暂停的时间不算进时限
        t.phase = "ACTIVE"; t.pausedAt = 0
        publish(null); activeOverlay(t)
        overlay?.detail(str(com.letoy.agent.android.R.string.phone_overlay_resumed_detail))
    }
    private fun togglePause() { if (owner?.phase == "PAUSED") resume() else pause() }

    /** 状态条文字跟 App 内选的语言走 */
    private fun str(id: Int): String = com.letoy.agent.android.core.prefs.AppLocale.wrap(app).getString(id)
    private fun locked() = app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun workerLabel(worker: String) = when (worker) { "claude" -> "Claude"; "codex" -> "Codex"; "dsh" -> "DeepSeek"; "agy" -> "Antigravity"; else -> worker }

    private fun publish(error: String? = mutable.value.error) {
        val t = owner
        mutable.value = mutable.value.copy(enabled = enabled(), connected = host != null, listening = socket != null,
            taskId = t?.id, worker = t?.worker, phase = t?.phase ?: "IDLE", startedAt = t?.activeAt ?: 0,
            sessionId = t?.sessionId, error = error, cooldownUntil = cooldown, autoMode = autoMode())
    }

    private fun check(t: Task, active: Boolean = true) {
        if (t.revoked || tasks[t.id] !== t) fail("TASK_EXPIRED", "任务已失效")
        if (!enabled() || host == null) fail("A11Y_UNAVAILABLE", "手机控制不可用（开关已关或无障碍服务未连接）")
        if (locked()) fail("LOCKED", "手机已锁屏")
        if (active && owner !== t) fail("PHONE_BUSY", "请先 begin 申请手机控制")
        if (active && t.phase == "PAUSED") fail("PAUSED", "用户已暂停操作；用 wait_resume 等待继续")
        if (active && t.phase != "ACTIVE") fail("HANDOFF_REQUIRED", "正在等待用户，禁止读屏和操作")
    }

    private fun revoke(t: Task, phase: String, interrupt: Boolean) {
        if (t.revoked) return
        Log.i(TAG, "任务结束 ${t.worker} $phase")
        t.revoked = true; t.phase = phase; t.decision?.complete(false)
        t.activeJob?.cancel(CancellationException(phase))
        t.activeJob = null
        if (phase == "USER_STOPPED") { stoppedTasks += t.id; while (stoppedTasks.size > 128) stoppedTasks.remove(stoppedTasks.first()) }
        if (phase == "FINISHED") { finishedTasks += t.id; while (finishedTasks.size > 64) finishedTasks.remove(finishedTasks.first()) }
        tasks.remove(t.id); t.confirmations.clear(); t.shots.clear(); t.cache.clear()
        if (owner === t) { owner = null; overlay?.hide() }
        publish()
        if (interrupt && t.activeAt > 0) scope.launch { runCatching { bridge.stopRun(t.sessionId) } }
    }

    private fun activeOverlay(t: Task): Boolean {
        val paused = t.phase == "PAUSED"
        val doing = str(when {
            paused -> com.letoy.agent.android.R.string.phone_overlay_state_paused
            autoMode() -> com.letoy.agent.android.R.string.phone_overlay_state_auto
            else -> com.letoy.agent.android.R.string.phone_overlay_state_active
        })
        return overlay?.show("${workerLabel(t.worker)} · $doing", ::stop, pause = ::togglePause, paused = paused) == true
    }

    /** 暂停中到达的请求：最多等 [limit]，返回时用户是否已经继续。任务被撤销时 check 抛出。 */
    private suspend fun awaitResume(t: Task, limit: Long): Boolean {
        withTimeoutOrNull(limit) { while (t.phase == "PAUSED" && !t.revoked) delay(200) }
        check(t, false)
        return t.phase != "PAUSED"
    }

    private suspend fun ask(t: Task, description: String, handoff: Boolean): Boolean {
        check(t)
        val deferred = CompletableDeferred<Boolean>()
        t.phase = if (handoff) "HANDOFF" else "WAIT_CONFIRM"; t.decision = deferred
        publish()
        val title = workerLabel(t.worker) + " · " + str(if (handoff) com.letoy.agent.android.R.string.phone_overlay_need_handoff
            else com.letoy.agent.android.R.string.phone_overlay_need_confirm)
        if (overlay?.show(title, ::stop, description, { yes -> deferred.complete(yes) }, handoff) != true) {
            t.decision = null
            t.phase = "ACTIVE"
            publish("OVERLAY_FAILED")
            fail("A11Y_UNAVAILABLE", "无法显示确认悬浮窗，已拒绝继续操作")
        }
        val ok = try { withTimeoutOrNull(300_000) { deferred.await() } ?: false } finally { t.decision = null }
        if (!ok) { revoke(t, "USER_STOPPED", true); fail("USER_STOPPED", "用户拒绝或接管超时") }
        if (t.revoked) fail("TASK_EXPIRED", "任务已撤销")
        t.phase = "ACTIVE"; publish(null); activeOverlay(t)
        return true
    }

    // ---- 管理通道（workerd 用，见 PhoneSocket） ----

    internal suspend fun admin(body: JSONObject): JSONObject = try {
        when (body.optString("op")) {
            "health" -> ok().put("enabled", enabled()).put("connected", host != null).put("protocolVersion", 1)
            "register" -> {
                if (!enabled()) fail("PHONE_DISABLED", "手机控制开关没开（letoy 设置 → 手机控制）")
                if (host == null) fail("A11Y_UNAVAILABLE", "letoy 的无障碍服务没有启用或没连上（设置 → 手机控制 → 按提示开启）")
                if (tasks.size >= 32) fail("PHONE_BUSY", "任务上下文过多")
                val worker = body.optString("worker")
                val session = body.optString("session")
                if (!Regex("[a-z0-9-]{1,32}").matches(worker) || session.isBlank()) fail("BAD_REQUEST", "任务参数无效")
                val t = Task(token().take(24), worker, session)
                tasks[t.id] = t
                publish()
                ok().put("taskId", t.id)
            }
            "heartbeat" -> {
                val id = body.optString("taskId")
                if (id in finishedTasks) ok().put("phase", "FINISHED")
                else {
                    val t = tasks[id] ?: fail("TASK_EXPIRED", "任务已失效")
                    t.heartbeat = System.currentTimeMillis()
                    ok().put("phase", t.phase)
                }
            }
            "revoke" -> {
                val stopped = body.optString("phase") == "USER_STOPPED"
                tasks[body.optString("taskId")]?.let { t ->
                    if (stopped && owner === t) cooldown = System.currentTimeMillis() + 60_000
                    revoke(t, if (stopped) "USER_STOPPED" else "FINISHED", false)
                }
                ok()
            }
            else -> fail("BAD_REQUEST", "未知操作")
        }
    } catch (e: PhoneFailure) {
        JSONObject().put("ok", false).put("code", e.code).put("error", e.message)
    }
    private fun ok() = JSONObject().put("ok", true)
    private fun token(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** MCP 连接握手：任务号得是本轮登记过、还没结束的。 */
    internal fun mcpHello(taskId: String): JSONObject = when {
        tasks.containsKey(taskId) -> ok()
        taskId in stoppedTasks -> JSONObject().put("ok", false).put("error", "用户已叫停本轮手机操作")
        else -> JSONObject().put("ok", false).put("error", "本轮手机任务已失效")
    }

    internal suspend fun mcp(taskId: String, message: JSONObject): JSONObject? =
        PhoneMcp.handle(message) { body -> action(taskId, body) }

    // ---- 执行核心 ----

    internal suspend fun action(taskId: String, body: JSONObject): JSONObject {
        val startedAt = System.currentTimeMillis()
        val id = body.optString("requestId")
        val command = body.optString("command")
        try {
            if (taskId in finishedTasks && command in setOf("end", "status"))
                return success(JSONObject().put("phase", "FINISHED"), id, taskId, startedAt)
            val t = tasks[taskId] ?: if (taskId in stoppedTasks) fail("USER_STOPPED", "用户已叫停，请结束操作并告诉用户")
                else fail("TASK_EXPIRED", "任务已失效")
            if (id.isBlank() || id.length > 100) fail("BAD_REQUEST", "缺少 requestId")
            if (command == "status") return success(execute(t, body), id, t.id, startedAt)
            check(t, false)
            // 可能等很久的等待继续请求不占动作锁
            if (command == "wait-resume") return success(execute(t, body), id, t.id, startedAt)
            val readOnly = command in setOf("observe", "see", "shot", "wait", "read-rules")
            val key = body.toString()
            if (!readOnly) t.cache[id]?.let { cached ->
                if (cached.first != key) fail("BAD_REQUEST", "requestId 已用于其他请求")
                return cached.second
            }
            if (!readOnly && t.cache.size >= 256 && !t.cache.containsKey(id)) fail("ACTION_LIMIT", "本轮操作达到上限，请结束任务")
            if (!actions.tryLock()) fail("PHONE_BUSY", "另一个操作正在执行")
            try {
                // 在子 Job 中执行动作，用户点击「■ 停止」时可立即打断在途延时/输入/手势
                val result = coroutineScope {
                    val job = async { execute(t, body) }
                    t.activeJob = job
                    try { job.await() } finally { if (t.activeJob === job) t.activeJob = null }
                }
                val response = success(result, id, t.id, startedAt)
                if (!readOnly && !t.revoked) cacheResult(t, id, key, response)
                return response
            } catch (e: Exception) {
                if (e is CancellationException) {
                    if (t.revoked) return error(PhoneFailure("USER_STOPPED", "用户已叫停，请结束操作并告诉用户"), id, t.id, startedAt)
                    throw e
                }
                val response = error(e, id, t.id, startedAt)
                if (!readOnly && !t.revoked) cacheResult(t, id, key, response)
                return response
            } finally { actions.unlock() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return error(e, id, taskId, startedAt)
        }
    }

    private fun cacheResult(t: Task, id: String, key: String, response: JSONObject) {
        t.cache[id] = key to response
        // 留着请求身份做重放；超过 8 MiB 就把旧结果里的图片丢掉
        var bytes = t.cache.values.sumOf { it.second.toString().length.toLong() }
        if (bytes > 8L * 1024 * 1024) for ((_, entry) in t.cache) {
            val data = entry.second.optJSONObject("data") ?: continue
            val image = data.optString("imageBase64")
            if (image.isNotEmpty() && entry.second !== response) {
                data.remove("imageBase64"); data.put("imageExpired", true)
                bytes -= image.length
                if (bytes <= 8L * 1024 * 1024) break
            }
        }
    }

    private fun success(data: JSONObject, requestId: String, taskId: String, start: Long) = JSONObject()
        .put("ok", true).put("data", data).put("requestId", requestId).put("taskId", taskId)
        .put("elapsedMs", System.currentTimeMillis() - start).put("protocolVersion", 1)

    private suspend fun error(e: Exception, requestId: String, taskId: String, startedAt: Long): JSONObject {
        val code = if (e is PhoneFailure) e.code else "ACTION_FAILED"
        val message = if (e is PhoneFailure) e.message else "操作失败，请重新观察"
        if (code == "ACTION_FAILED") Log.w(TAG, "动作失败：${e.javaClass.simpleName} ${e.message}")
        if (taskId.isNotEmpty() && code !in setOf("PHONE_BUSY", "PAUSED")) publish("$code: $message")
        val response = JSONObject().put("ok", false).put("code", code).put("error", message)
            .put("requestId", requestId).put("taskId", taskId).put("protocolVersion", 1).put("elapsedMs", System.currentTimeMillis() - startedAt)
        if (e is PhoneFailure && e.data != null) response.put("data", e.data)
        // 快照过期：顺手给一份新的，省模型一次往返
        if (code == "STALE_SNAPSHOT" && owner?.id == taskId && owner?.phase == "ACTIVE" && !locked())
            runCatching { driver?.snapshot() }.getOrNull()?.let { response.put("data", it) }
        return response
    }

    private fun mode() = if (autoMode()) "auto" else "confirm"

    private suspend fun execute(t: Task, b: JSONObject): JSONObject {
        val command = b.getString("command")
        if (command == "status") return JSONObject().put("phase", t.phase).put("owner", owner?.worker ?: "")
            .put("cooldownUntil", cooldown).put("mode", mode()).put("locked", locked())
        if (command == "read-rules") {
            check(t, false)
            return JSONObject().put("text", readRules() ?: fail("NOT_FOUND", "没有操作规则"))
        }
        if (command == "end") { revoke(t, "FINISHED", false); return JSONObject().put("phase", "FINISHED") }
        if (command == "wait-resume") {
            if (owner !== t) fail("PHONE_BUSY", "请先 begin 申请手机控制")
            if (t.waitingResume) fail("PHONE_BUSY", "已有等待继续请求，请勿并行等待")
            t.waitingResume = true
            try { if (!awaitResume(t, 100_000)) fail("PAUSED", "仍在暂停中，动作不要执行；可再次 wait_resume 等待") }
            finally { t.waitingResume = false }
            check(t)
            return driver!!.snapshot().put("resumed", true)
        }
        // 暂停期间收到的动作一律不执行、也不挂起：等待只交给 wait_resume。用户可能动过屏幕，继续后要按新画面重新决定
        if (t.phase == "PAUSED" && owner === t)
            fail("PAUSED", "用户已暂停操作，此动作未执行；用 wait_resume 等待继续，继续后按新快照重新决定")
        if (command == "begin") {
            check(t, false)
            if (System.currentTimeMillis() < cooldown) fail("USER_STOPPED", "用户刚叫停过手机操作，冷却中；告诉用户，不要重试")
            if (owner != null && owner !== t) fail("PHONE_BUSY", "手机正由 ${owner?.worker?.let(::workerLabel)} 的另一个任务使用")
            if (owner == null) {
                owner = t; t.activeAt = System.currentTimeMillis(); t.phase = "ACTIVE"; publish(null)
                if (!activeOverlay(t)) {
                    revoke(t, "FAILED", false)
                    fail("A11Y_UNAVAILABLE", "无法显示状态条与紧急停止按钮，已拒绝启动手机控制")
                }
                overlay?.detail(str(com.letoy.agent.android.R.string.phone_overlay_begin_detail))
                try {
                    bridge.retreat()
                    for (i in 0 until 12) {
                        if (driver?.activePackage() != app.packageName) break
                        delay(50)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    revoke(t, "FAILED", false)
                    fail("ACTION_FAILED", "letoy 未能退到后台，请重新发起任务")
                }
            }
            check(t)
            val d = driver!!
            val result = if (b.optBoolean("image")) screenshot(t, d, false, b.optInt("width", 480)).also { it.remove("imageHash") } else d.snapshot()
            result.put("mode", mode())
            if (!t.rulesSent) { result.put("rules", readRules() ?: fail("NOT_FOUND", "没有操作规则")); t.rulesSent = true }
            return result
        }
        check(t)
        val d = driver ?: fail("A11Y_UNAVAILABLE", "无障碍服务离线")
        actionLabel(b)?.let { overlay?.detail(it) }
        if (command == "confirm") {
            val planned = b.optJSONObject("action") ?: fail("BAD_REQUEST", "confirm 必须给出精确的 action JSON")
            if (planned.optString("command") !in listOf("tap", "long", "type", "scroll", "open")) fail("BAD_REQUEST", "不支持该确认动作")
            if (planned.optString("command") == "type" && planned.optString("text").length > 320)
                fail("HANDOFF_REQUIRED", "确认输入过长，请人工核对完整内容后操作")
            val summary = when (planned.optString("command")) {
                "type" -> "输入：${planned.optString("text")}${if (planned.optBoolean("enter")) "，并回车" else ""}"
                "open" -> "打开：${planned.optString("target")}"
                "scroll" -> when (planned.optString("direction")) {
                    "up" -> "向上翻（手指往下划）"
                    "down" -> "向下翻（手指往上划）"
                    "left" -> "横向划动，看左边（手指往右划）"
                    "right" -> "横向划动，看右边（手指往左划）"
                    else -> fail("BAD_REQUEST", "方向应为 up/down/left/right")
                }
                else -> if (planned.has("x")) "点按屏幕 (${planned.optInt("x")}, ${planned.optInt("y")})" +
                    pointLabels(t, d, planned).let { if (it.isNotEmpty()) "，落点：${it.take(120)}" else "（无界面树，无法识别落点内容，请看屏幕核对）" }
                    else "${if (planned.optString("command") == "long") "长按" else "点按"}：${d.targetLabel(planned.optString("target"), planned.optString("snapshotId")).take(140)}"
            }
            if (b.optString("description").length > 800) fail("HANDOFF_REQUIRED", "确认说明过长，请人工核对")
            val question = b.optString("description").let { if (it.isBlank()) summary else "$it\n$summary" }
            // 自动执行模式：不是高危就直接批，状态条上照样写出来做了什么
            val auto = autoMode() && b.optString("risk") != "high" && !highRisk.containsMatchIn(question) &&
                !(planned.has("x") && highRisk.containsMatchIn(pointLabels(t, d, planned)))
            if (auto) overlay?.detail("自动执行：${b.optString("description").ifBlank { summary }}") else ask(t, question, false)
            val confirmation = UUID.randomUUID().toString()
            t.confirmations[confirmation] = canonical(planned)
            return JSONObject().put("confirmationId", confirmation).put("auto", auto)
        }
        if (command == "handoff") {
            ask(t, b.optString("description", "请接管，完成后点完成"), true)
            return d.snapshot()
        }
        if (command == "observe") return if (b.optBoolean("image")) screenshot(t, d, b.optBoolean("marks"), b.optInt("width", 480)).also { it.remove("imageHash") }
            else d.snapshot(full = b.optBoolean("full"), offset = b.optInt("offset", 0).coerceAtLeast(0))
        if (command == "see") return d.snapshot(full = b.optBoolean("full"), offset = b.optInt("offset", 0).coerceAtLeast(0))
        if (command == "shot") return screenshot(t, d, b.optBoolean("marks"), b.optInt("width", 480)).also { it.remove("imageHash") }
        if (command == "wait") {
            val limit = b.optInt("timeout", 10).coerceIn(1, 30) * 1000L
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < limit) {
                check(t)
                val snap = d.snapshot()
                val found = if (b.has("app")) snap.optString("package") == b.getString("app")
                    else snap.getJSONArray("nodes").let { nodes -> (0 until nodes.length()).any { nodes.getJSONObject(it).optString("text").contains(b.optString("text")) } }
                if (found != b.optBoolean("gone")) return snap
                delay(250)
            }
            fail("TIMEOUT", "等待超时")
        }
        val snapId = b.optString("snapshotId")
        val target = b.optString("target")
        // type 不给目标（或 focus）= 写进当前有焦点的输入框，不依赖快照里的节点
        val focusType = command == "type" && target in setOf("", "focus")
        if (command in listOf("tap", "long", "type", "scroll") && !b.has("x") && !focusType) d.assertFresh(snapId)
        // 没有可滚动控件就用手指划：竖向只是翻页；横向可能触发列表项的滑动删除/归档，要确认
        val swipe = command == "scroll" && (b.optBoolean("swipe") || !d.canScroll(target.ifBlank { null }))
        val tapping = command in listOf("tap", "long")
        val auto = autoMode()
        val isOpenComponent = command == "open" && target.contains('/') && !target.startsWith("http://") && !target.startsWith("https://")
        val dangerous = if (auto) {
            // 自动执行：拦高危目标、系统权限/安装弹窗、高危上下文下的通用「确定/允许」按钮，以及直接调起内部组件
            val label = when {
                tapping && b.has("x") -> pointLabels(t, d, b)
                tapping -> d.targetLabel(target, snapId)
                else -> ""
            }
            val labelParts = label.split(" · ").map { it.trim() }
            val isGenericBtn = labelParts.any { genericConfirm.matches(it) }
            isOpenComponent || (tapping && (
                highRisk.containsMatchIn(label) ||
                    d.isSystemPermissionDialog() ||
                    (isGenericBtn && d.hasScreenContext(highRisk))
                ))
        } else isOpenComponent ||
            b.optBoolean("enter") || (swipe && b.optString("direction") in setOf("left", "right")) ||
            (tapping && (b.has("x") || sensitive.containsMatchIn(d.targetLabel(target, snapId)) || d.isSystemPermissionDialog()))
        val confirmationId = b.optString("confirmationId")
        val confirmed = confirmationId.isNotBlank() && t.confirmations[confirmationId] == canonical(b)
        if (confirmed) t.confirmations.remove(confirmationId)
        if (dangerous && !confirmed)
            fail("CONFIRM_REQUIRED", if (auto) "自动执行模式下这是高危操作，必须由用户确认：先调用 confirm（risk=high，action=精确动作），再携带 confirmationId 执行"
                else "此操作需要确认：先调用 confirm（action=精确动作），再携带 confirmationId 执行；坐标点击同样需要确认")
        check(t)
        val beforeScreen = if (command == "scroll") d.screenSignature() else ""
        var extra = JSONObject()
        when (command) {
            "tap", "long" -> if (b.has("x")) {
                if (b.has("shotId")) {
                    val shot = t.shots[b.getString("shotId")] ?: fail("STALE_SNAPSHOT", "截图已失效")
                    d.assertFresh(shot.snapshot)
                    if (d.rotation() != shot.rotation) fail("STALE_SNAPSHOT", "屏幕已旋转")
                    if (shot.imageHash != null) verifyImage(t, shot.imageHash)
                    d.assertFresh(shot.snapshot); check(t)
                    d.gesture((b.getDouble("x") * shot.originalWidth / shot.width).toFloat(), (b.getDouble("y") * shot.originalHeight / shot.height).toFloat(), command == "long")
                } else {
                    if (!d.hasTree()) fail("HANDOFF_REQUIRED", "当前没有界面树；请使用已观察截图的 shotId，或请用户接管")
                    d.assertFresh(snapId); d.gesture(b.getDouble("x").toFloat(), b.getDouble("y").toFloat(), command == "long")
                }
            } else d.tap(target, snapId, command == "long")
            "type" -> if (focusType) {
                if (b.optString("text").length > 4000) fail("BAD_REQUEST", "一次最多输入 4000 字")
                extra = d.typeFocused(b.optString("text"), b.optBoolean("enter")) { check(t) }
            } else d.type(target, snapId, b.optString("text"), b.optBoolean("enter"))
            "scroll" -> if (swipe) { d.assertFresh(snapId); d.swipe(b.getString("direction")) { check(t) } }
                else d.scroll(b.getString("direction"), target.ifBlank { null }, snapId)
            "back", "home", "recents", "notifications" -> d.navigate(command)
            "open" -> extra.put("expectedPackage", d.open(target))
            else -> fail("BAD_REQUEST", "未知命令")
        }
        var settle = d.settled { check(t) }
        check(t)
        // open 要等目标 App 真到前台（冷启动常要一两秒）；三星会弹「letoy 想要打开」跳转确认，直接允许
        val waitFor = extra.optString("expectedPackage")
        var rounds = if (waitFor.isEmpty()) 0 else OPEN_WAIT_ROUNDS
        var handled = 0
        while (true) {
            val jumped = handled < 4 && d.allowAppJump(selfLabel())
            if (jumped) { extra.put("allowed", JUMP_ALLOWED); handled++ }
            else if (settle.scan?.packageName == waitFor || rounds-- <= 0) break
            delay(if (jumped) 300 else 200); check(t)
            settle = d.settled { check(t) }; check(t)
        }
        val scan = settle.scan ?: d.scan()
        val afterScreen = scan.fingerprint
        var result: JSONObject
        if (b.optBoolean("shot")) {
            // 动作后直接截图，少一次往返；没有界面树时用像素比较判断滚动有没有动
            val before = t.lastImageHash
            delay(150)
            result = try { screenshot(t, d, false, b.optInt("width", 480)) } catch (e: Exception) {
                if (e is CancellationException || t.revoked) throw e
                check(t)
                if (waitFor.isNotEmpty() && scan.packageName != waitFor) fail("OUTCOME_UNKNOWN", "目标 App 未进入前台，请重新观察")
                return JSONObject().put("actionStatus", "completed").put("observationStatus", "failed")
                    .put("warning", "动作已经完成，截图失败；请重新观察，禁止重复动作").put("settled", settle.settled)
                    .put("package", scan.packageName ?: JSONObject.NULL)
            }
            if (command == "scroll") {
                val moved = if (result.optString("imageHash").isNotEmpty() && before != null) result.optString("imageHash") != before
                    else if (scan.treeAvailable) beforeScreen != afterScreen else null
                moved?.let { result.put("moved", it) }
            }
            result.remove("imageHash")
        } else {
            result = d.snapshot(scan)
            if (command == "scroll" && (!swipe || scan.treeAvailable)) result.put("moved", beforeScreen != afterScreen)
        }
        result.put("settled", settle.settled)
        if (swipe) result.put("gesture", true)
        if (waitFor.isNotEmpty() && result.optString("package") != waitFor)
            throw PhoneFailure("OUTCOME_UNKNOWN", "目标 App 未进入前台，请重新观察", result.put("result", extra))
        val repeatAction = JSONObject(b.toString()).also { it.remove("snapshotId"); it.remove("shotId"); it.remove("requestId") }
        val actionSignature = canonical(repeatAction)
        t.repeats = if (actionSignature == t.lastAction && afterScreen == t.lastScreen) t.repeats + 1 else 0
        t.lastAction = actionSignature; t.lastScreen = afterScreen
        // 无界面树时划动前后的签名本来就一样，不能据此判断重复
        if (t.repeats >= 1 && !(swipe && !scan.treeAvailable)) result.put("warning", "相同动作重复且画面未改变，请换一种方式")
        return result.put("result", extra)
    }

    private fun selfLabel() = app.applicationInfo.loadLabel(app.packageManager).toString()

    private fun readRules(): String? = runCatching {
        app.assets.open("phone/OPERATING.md").bufferedReader().use { it.readText() }
    }.getOrNull()

    /** 坐标点击落点上的节点文字（无树时为空）。shotId 坐标先换算回原始屏幕坐标。 */
    private fun pointLabels(t: Task, d: PhoneDriver, b: JSONObject): String {
        if (!b.has("x")) return ""
        var x = b.optDouble("x").toFloat(); var y = b.optDouble("y").toFloat()
        if (b.has("shotId")) {
            val shot = t.shots[b.optString("shotId")] ?: return ""
            x = x * shot.originalWidth / shot.width; y = y * shot.originalHeight / shot.height
        }
        return d.labelsAt(x, y)
    }

    /** 状态条第二行「正在做什么」 */
    private fun actionLabel(b: JSONObject): String? = when (b.optString("command")) {
        "see", "observe" -> "读取界面"
        "shot" -> "截图查看屏幕"
        "tap" -> "点击${b.optString("target").takeIf { it.isNotBlank() && !it.contains(':') }?.let { "「${it.take(20)}」" } ?: ""}"
        "long" -> "长按"
        "type" -> "输入文字"
        "scroll" -> when (b.optString("direction")) { "down" -> "往下翻"; "up" -> "往上翻"; "left" -> "往左翻"; else -> "往右翻" }
        "back" -> "返回"
        "home" -> "回到桌面"
        "recents" -> "打开最近任务"
        "notifications" -> "下拉通知栏"
        "open" -> "打开「${b.optString("target").take(30)}」"
        "wait" -> "等待界面出现"
        else -> null
    }?.let { "正在$it" }

    /** 动作的规范串：确认号只认完全相同的动作（键排序、数字归一，去掉任务号/请求号/确认号本身）。 */
    internal fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().filter { it !in setOf("taskId", "requestId", "confirmationId") && value.opt(it) != false }
            .sorted().joinToString(prefix = "{", postfix = "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
        is Number -> java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        is String -> JSONObject.quote(value)
        null, JSONObject.NULL -> "null"
        else -> value.toString()
    }

    private fun hashImage(bitmap: Bitmap): String {
        // 逐像素精确比较：画面在动（视频、动画）就不认，绝不猜目标位置
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("${bitmap.width}:${bitmap.height}:".toByteArray())
        val block = java.nio.ByteBuffer.allocate(32 * 1024)
        val ints = block.asIntBuffer()
        for (offset in pixels.indices step ints.capacity()) {
            val count = minOf(ints.capacity(), pixels.size - offset)
            ints.clear(); ints.put(pixels, offset, count)
            digest.update(block.array(), 0, count * 4)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 无障碍截图：系统限制两次至少隔 1/3 秒 */
    private suspend fun captureScreen(): Bitmap = captures.withLock {
        lastCaptureAt?.let { delay((334 - (android.os.SystemClock.elapsedRealtime() - it)).coerceAtLeast(0)) }
        try { withTimeout(5000) { bridge.captureScreen() } }
        finally { lastCaptureAt = android.os.SystemClock.elapsedRealtime() }
    }

    private fun hideBar(t: Task, hidden: Boolean) { if (hidden || owner === t) overlay?.hidden(hidden) }

    private suspend fun verifyImage(t: Task, expected: String) {
        val bitmap = run {
            hideBar(t, true)
            try {
                delay(100); check(t)
                captureScreen()
            } finally { hideBar(t, false) } // 截完立刻恢复状态条与紧急停止钮，压缩/哈希期间不隐藏
        }
        try {
            val actual = withContext(Dispatchers.Default) { hashImage(bitmap) }
            check(t)
            if (actual != expected) fail("STALE_SNAPSHOT", "无树页面画面已经变化，请重新截图")
        } finally { bitmap.recycle() }
    }

    /** 截图期间界面变了（转场、秒级时钟）就隔一会儿重拍，最多 3 次。 */
    private suspend fun screenshot(t: Task, d: PhoneDriver, marks: Boolean, width: Int = 480): JSONObject {
        repeat(2) {
            try { return screenshotOnce(t, d, marks, width) }
            catch (e: PhoneFailure) { if (e.code != "STALE_SNAPSHOT") throw e }
            delay(350); check(t)
        }
        return screenshotOnce(t, d, marks, width)
    }

    private suspend fun screenshotOnce(t: Task, d: PhoneDriver, marks: Boolean, width: Int): JSONObject {
        if (t.shotCount >= MAX_SHOTS) fail("ACTION_LIMIT", "本轮最多 $MAX_SHOTS 张截图")
        val limit = width.coerceIn(320, 720)
        if (Build.VERSION.SDK_INT < 30) fail("A11Y_UNAVAILABLE", "截图需要 Android 11+")
        val scan = d.scan()
        // 仅在系统 takeScreenshot 瞬间隐藏状态条，拿回位图立刻恢复可见，消除 5~10s 紧急停止黑洞
        val bmp = run {
            hideBar(t, true)
            try {
                delay(100)
                captureScreen()
            } finally { hideBar(t, false) }
        }
        try {
            check(t)
            if (!d.unchangedSince(scan)) fail("STALE_SNAPSHOT", "界面已变化，请重新观察")
            // 截图要全部节点画编号；有界面树时窗口列表没用，去掉省上下文
            val snap = d.snapshot(scan, full = true).also { if (it.optBoolean("treeAvailable")) it.remove("windows") }
            val w = bmp.width; val h = bmp.height
            val passwordBounds = scan.entries.filter { it.password }.map { it.bounds }
            val needDraw = marks || passwordBounds.isNotEmpty()
            val resized = bmp.scale(minOf(limit, w), (h.toDouble() * minOf(limit, w) / w).toInt(), true)
            val scaled = if (needDraw && !resized.isMutable) resized.copy(Bitmap.Config.ARGB_8888, true).also { if (resized !== bmp) resized.recycle() } else resized
            try {
                if (needDraw) {
                    val canvas = android.graphics.Canvas(scaled)
                    // 隐私保护：发往云端 LLM 前对所有密码框区域涂黑打码
                    if (passwordBounds.isNotEmpty()) {
                        val maskPaint = android.graphics.Paint().apply { color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.FILL }
                        val sx = scaled.width.toFloat() / w
                        val sy = scaled.height.toFloat() / h
                        for (pb in passwordBounds) {
                            canvas.drawRect(pb.left * sx, pb.top * sy, pb.right * sx, pb.bottom * sy, maskPaint)
                        }
                    }
                    if (marks) {
                        val paint = android.graphics.Paint().apply { color = android.graphics.Color.RED; textSize = 18f; isAntiAlias = true }
                        val nodes = snap.getJSONArray("nodes")
                        for (i in 0 until nodes.length()) {
                            val n = nodes.getJSONObject(i); val bounds = n.getJSONArray("bounds")
                            canvas.drawText(n.getString("id").substringAfter(':'), bounds.getInt(0).toFloat() * scaled.width / w, (bounds.getInt(1).toFloat() * scaled.height / h + 18), paint)
                        }
                    }
                }
                val bytes = withContext(Dispatchers.Default) { ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray() }
                check(t)
                val shotId = UUID.randomUUID().toString()
                val rotation = d.rotation()
                val imageHash = if (!snap.optBoolean("treeAvailable")) withContext(Dispatchers.Default) { hashImage(bmp) } else null
                check(t); d.assertFresh(snap.getString("snapshotId"))
                t.shots[shotId] = Shot(snap.getString("snapshotId"), scaled.width, scaled.height, w, h, rotation, imageHash)
                while (t.shots.size > KEEP_SHOTS) t.shots.remove(t.shots.keys.first())
                t.shotCount++; t.lastImageHash = imageHash
                return snap.put("imageHash", imageHash ?: "").put("shotId", shotId).put("width", scaled.width).put("height", scaled.height)
                    .put("originalWidth", w).put("originalHeight", h).put("rotation", rotation).put("imageBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            } finally { if (scaled !== bmp) scaled.recycle() }
        } finally { bmp.recycle() }
    }

    private const val TAG = "LetoyPhone"
}
