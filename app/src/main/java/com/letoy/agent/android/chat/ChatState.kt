package com.letoy.agent.android.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.worker.ProviderRow
import com.letoy.agent.android.LetoyApp
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.RuntimeMeta
import com.letoy.agent.android.core.notify.ChatNotify
import com.letoy.agent.android.worker.WorkerAuth
import com.letoy.agent.android.worker.WorkerInfo
import com.letoy.agent.android.worker.parseProviders
import com.letoy.agent.android.worker.parseWorkers
import com.letoy.agent.android.core.prefs.WorkerPrefs
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.UdsException
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** 会话与历史仍以 workerd SQLite 为准，App 只保留展示字段。
 *  进程级单例（[get]）：Activity 重建（换语言 recreate 等）不丢在跑的轮与视图状态。
 *
 *  悬浮对话（docs/edge-float.md）另有一份 [floating]：自己的当前会话、消息、草稿、Worker 选择，
 *  和主聊天页互不抢视图。两份各自订阅 /events，
 *  对方发起的轮在自己这边按「别处发起的轮」跟看，同一会话两边都能实时看到。
 *  进程级的东西两份共用：未读点（[unreadShared]）、OTA 前查的 [RuntimeState.chatBusy]。 */
internal class ChatState private constructor(internal val context: Context,
    /** 悬浮对话那一份：Worker 选择记在自己的偏好里，不改主聊天页的当前 Worker */
    val floating: Boolean = false) {

    companion object {
        internal var shared: ChatState? = null
        internal var floatingShared: ChatState? = null
        fun get(ctx: Context): ChatState =
            shared ?: ChatState(ctx.applicationContext).also { shared = it }
        /** 悬浮对话框的那一份（第一次打开悬浮框时才建，平时不多占一条 /events 连接） */
        fun floating(ctx: Context): ChatState =
            floatingShared ?: ChatState(ctx.applicationContext, floating = true).also { floatingShared = it }

        internal fun all() = listOfNotNull(shared, floatingShared)

        /** 未读会话集（两份共用、持久化在 chat_state 偏好）：null = 还没从偏好读回 */
        internal val unreadShared = mutableStateOf<Set<String>?>(null)

        internal const val FLOAT_PREFS = "float_chat"
        internal const val KEY_FLOAT_WORKER = "worker"
    }

    internal val main = Handler(Looper.getMainLooper())
    var busy by mutableStateOf(false)
        internal set
    var alive by mutableStateOf(false)
        internal set
    var worker by mutableStateOf(if (floating) context.getSharedPreferences(FLOAT_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_FLOAT_WORKER, null) ?: WorkerPrefs.get(context) else WorkerPrefs.get(context))
        internal set
    /** 悬浮框正显示着（FloatChatActivity onResume/onPause 维护）；主聊天页这份不用它 */
    var visible = false
    /** 第一次自动选会话时优先选它（悬浮框记着上次看的会话），不在列表里就照旧选最新的 */
    var initialPick: String? = null

    /** 当前 Worker 落偏好：主聊天页写全局 [WorkerPrefs]；悬浮框只写自己的，不把主页面一起切走 */
    internal fun saveWorker(who: String) {
        if (floating) context.getSharedPreferences(FLOAT_PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_FLOAT_WORKER, who).apply()
        else WorkerPrefs.set(context, who)
    }
    var sessions by mutableStateOf(listOf<SessionRow>())
        internal set
    var currentSessionId by mutableStateOf<String?>(null)
        internal set
    /** 新会话的模块草稿：null = 跟随全局；首条消息随 /chat 落库后清空 */
    var draftModules by mutableStateOf<Set<String>?>(null)
    /** 目标会话历史加载中：加载完成前正文还是旧会话的，禁止发送，
     *  否则消息会以 B 的上下文身份发进 A 显示的世界。 */
    var loadingHistory by mutableStateOf(false)
        internal set
    /** 切会话的「已换标题、正文还没到」窗口。标题跟着 currentSessionId
     *  立刻变，但 messages 要等 HTTP 回来才替换——中间这段界面上是「B 的标题 + A 的正文」。
     *  遮罩盖住旧正文，避免用户把 A 的内容当成 B 的读甚至复制走。成功/失败都会清。 */
    var historyMasked by mutableStateOf(false)
        internal set
    /** 正文真正铺到屏幕上的会话（历史请求成功才更新）。快速连切时
     *  [currentSessionId] 可能已经指向一个还没加载完的会话，失败回退必须回到
     *  这个「有正文」的 id，否则会退回 B 的标题 + A 的正文。 */
    internal var displayedSessionId: String? = null
    var input by mutableStateOf("")
    /** 操作手机模式（见 docs/phone-ctrl.md）：开着时发出的每条都带 phone:true，workerd 落成
     *  「操作手机：」前缀并只在这一轮给手机工具。「+」菜单打开、输入框上方的标签点 × 关掉 */
    var phoneMode by mutableStateOf(false)
    /** 待发图片（App 侧宿主路径，按选图顺序；发送时换算 guest 路径 /media/<name> 给 workerd）。
     *  原来只有一个槽，再选一张就把前一张顶掉；协议 15 起一条最多 [MAX_IMAGES] 张 */
    var pendingImages by mutableStateOf<List<String>>(emptyList())
        internal set
    /** 按会话隔离的正在压缩图片数（key = sessionId ?: ""），避免切会话时新会话出现幽灵转圈锁发送钮。 */
    internal var attachingBySession by mutableStateOf<Map<String, Int>>(emptyMap())
    val attachingCount: Int get() = attachingBySession[currentSessionId ?: ""] ?: 0
    val attaching: Boolean get() = attachingCount > 0
    /** 还能再挂几张（已挂 + 压缩中都算） */
    val attachRoom: Int get() = (MAX_IMAGES - pendingImages.size - attachingCount).coerceAtLeast(0)

    internal fun bumpAttaching(owner: String?, delta: Int) {
        val key = owner ?: ""
        val next = ((attachingBySession[key] ?: 0) + delta).coerceAtLeast(0)
        attachingBySession = if (next == 0) attachingBySession - key else attachingBySession + (key to next)
    }
    var followBottom by mutableStateOf(true)
    /** 列表视口代次：仅在真正切会话/新会话/切 Worker 时自增，新会话首条拿到 sid 转正时不重置 LazyListState。 */
    var viewEpoch by mutableStateOf(0)
        internal set
    /** 冷启动分享进来的预填路径：若此时还在等自动加载首个会话，先暂存避免被 selectSession 清空。 */
    internal var pendingPrefill: String? = null
    var providers by mutableStateOf(listOf<ProviderRow>())
        internal set
    /** workerd 注册的 Worker 及各自四层选择（GET /workers）。模型/强度不再是 App 内存里的
     *  「按轮覆盖」：选择落在 workerd，App/TUI/CLI 同一份，App 重启也不丢。 */
    var workers by mutableStateOf(listOf<WorkerInfo>())
        internal set
    /** 四层选择提交中（浮层「使用」到服务端落库之间）：发送钮暂不可点，免得这一条按旧配置发出 */
    var applyingSelection by mutableStateOf(false)
        internal set
    /** 当前 Worker 的描述与选择（拉不到时用内置兜底，界面不空） */
    val currentWorker: WorkerInfo
        get() = workers.find { it.id == worker }
            ?: workers.firstOrNull() // 选择失效（worker 被卸了）时先显示第一个可用的，等 revalidate 落偏好
            ?: WorkerInfo.fallback.find { it.id == worker }
            ?: WorkerInfo(worker, worker, "", emptyList(), worker, null, null, "", "",
                RuntimeMeta(worker, "login", "", "", ""))
    /** 登录闸门（docs/chat-auth.md §1）：非 null = 当前 Worker 没就绪，要引导+拦发送。
     *  auth=null（还没拉到 / 老版 workerd）一律当就绪，服务端兜底；workers 本身是
     *  mutableStateOf，reloadConfig 每 3 次健康轮询（约 6s）自动刷新——不用新加轮询。 */
    val gate: WorkerAuth?
        get() = currentWorker.auth?.takeIf { !it.ready }
    /** 每次拦截 +1：UI 拿它触发提示条抖动/空态卡主钮脉冲 + 触感（docs/chat-auth.md §3.2） */
    var authNudge by mutableStateOf(0)
    /** 模型浮层开关（从 InputBar 局部态提升：空态引导卡/提示条也要能开浮层）。
     *  page：null=默认页，"providers"=直接进 Provider 列表；startAdding=直接弹添加表单。 */
    var modelSheetOpen by mutableStateOf(false)
    var modelSheetPage by mutableStateOf<String?>(null)
    var modelSheetStartAdding by mutableStateOf(false)
    fun openModelSheet(page: String? = null, startAdding: Boolean = false) {
        modelSheetPage = page; modelSheetStartAdding = startAdding; modelSheetOpen = true
        reloadConfig() // 浮层里选 Provider/模型，打开时拉最新
    }
    /** 会话工作目录（协议 12）：新会话发第一条时随 /chat body 带上——服务端
     *  建会话时定死，之后不可换。newSession() 保留：连着在同一项目里开新会话是最常见
     *  场景。null = 主目录。老 workerd（features 无 cwd）整套项目入口隐藏。 */
    var draftCwd by mutableStateOf<String?>(null)
    /** workerd 能力（协议 12 /hello features，RuntimeService 握手时解析）：按 feature
     *  判断入口显隐，不比协议号——某一项回滚时不用把协议号倒回去。 */
    val cwdFeature get() = RuntimeState.features.contains("cwd")
    /** 当前视图的项目目录：新会话 = 草稿；已有会话 = 会话自己的 cwd（列表还没拉到时
     *  暂为 null，不显示项目段）。null = 主目录。TopBar 副标题 / 抽屉筛选共用。 */
    val currentCwd: String?
        get() = if (currentSessionId != null) sessions.find { it.id == currentSessionId }?.cwd
            else draftCwd
    /** 顶栏副标题里的项目名：主目录（/root）不显示——那是「没选项目」，原来按目录名
     *  显示成「root」，避免直接向用户暴露系统账户名。 */
    val currentProjectName: String?
        get() = currentCwd?.takeUnless { isHomeDir(it) }?.let { cwd ->
            projects.find { it.path == cwd }?.name?.takeIf { it.isNotBlank() } ?: File(cwd).name
        }
    /** 项目浮层开关（协议 12 §4.4：TopBar 副标题点开，仅新会话）。 */
    var projectSheetOpen by mutableStateOf(false)
    /** GET /projects 的项目列表（打开浮层/新建成功时刷新）。 */
    var projects by mutableStateOf(listOf<ProjectRow>())
        internal set
    fun openProjectSheet() {
        projectSheetOpen = true
        reloadProjects()
    }

    /** 拉项目列表（协议 12 GET /projects）。 */
    fun reloadProjects() {
        Thread {
            try {
                val arr = JSONObject(UdsClient.get(WorkerDaemon.socketFile(context), "/projects"))
                    .optJSONArray("projects") ?: JSONArray()
                val rows = buildList {
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { p ->
                        val path = p.optString("path").takeIf { it.isNotBlank() } ?: return@let
                        add(ProjectRow(path, p.optString("name").ifBlank { File(path).name },
                            p.optInt("sessions"), p.optLong("updatedMs"), p.optBoolean("git")))
                    }
                }
                main.post { projects = rows }
            } catch (e: Exception) {
                main.post { Toast.makeText(context, getString(R.string.chat_err_fmt, friendlyErr(e)),
                    Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    /** 新建项目（协议 12 POST /projects {name}）：服务端校验名字（[A-Za-z0-9._-]{1,64}），
     *  失败原因（err）带回浮层显示；成功带新项目 path 供直接选中。 */
    fun createProject(name: String, path: String, onDone: (err: String?, path: String?) -> Unit) {
        providerOps.execute {
            var created: String? = null
            val err = try {
                val body = JSONObject()
                if (name.isNotBlank()) body.put("name", name)
                if (path.isNotBlank()) body.put("path", path)
                created = JSONObject(UdsClient.post(WorkerDaemon.socketFile(context), "/projects", body.toString()))
                    .optJSONObject("project")?.optString("path")?.takeIf { it.isNotBlank() }
                null
            } catch (e: Exception) { friendlyErr(e) }
            main.post { if (err == null) reloadProjects(); onDone(err, created) }
        }
    }
    val messages = mutableStateListOf<ChatMessage>()
    internal var initialLoad = true
    internal var historyRequest = 0
    /** 当前会话上次铺历史时的 updatedMs：静默同步的比对基准（见 [syncFromTerminal]）。
     *  syncedFor 绑定所属会话：stamp 只跟同一会话比——原来 A(新) B(旧)
     *  切换后基准仍是 A 的，B 的历史失败/更新永远比不过，不再自愈。 */
    internal var syncedStamp = -1L
    internal var syncedFor: String? = null
    internal var nextMsgId = 1L
    /** 正在流式写入的回复对象（按目标会话）：切走再切回时重新挂回
     *  消息列表——流式回调闭包持有的是旧对象，selectSession 重建列表后没有它，
     *  正文的实时更新会全部丢失。 */
    internal val liveReplies = HashMap<String, ChatMessage>()
    /** 别的客户端（电脑 adb 进的 letoy CLI、内嵌终端 TUI）发起、正在跑的轮：会话 id →
     *  App 这边的跟看气泡。/events 推什么画什么（步骤含思考、正文、状态），同样挂进
     *  liveReplies，切走切回、静默重铺都不丢；终态后从库里对账收尾。只在主线程读写。
     *  原来 App 只靠 2 秒轮询比 updatedMs，整轮跑完才重铺一次，过程（思考）根本看不到。 */
    internal val follows = HashMap<String, ChatMessage>()
    /** 按会话保存的草稿：正文 + 待发图，切走保存、切回恢复。
     *  key 为会话 id；新会话（id 还没建）用空串。 */
    internal val drafts = HashMap<String, Pair<String, List<String>>>()
    /** 配置刷新代次：迟到旧 GET 不得覆盖新状态。 */
    internal val configGen = java.util.concurrent.atomic.AtomicInteger()
    /** 健康轮询计数：每 3 次（约 6 秒）顺手拉一次四层配置，终端 TUI 改了选择胶囊能跟上 */
    internal var pollCount = 0
    /** 一轮在跑的登记（多轮并行）：sid 到 start 事件才有（新会话先空），
     *  pendingWorker 非空 = 本轮从该 Worker 的新会话视图发出、还没拿到服务端会话 id。
     *  字段跨线程读写（send/流式回调/收尾），volatile 保可见。 */
    internal class Run(@Volatile var sid: String?, @Volatile var pendingWorker: String?)

    /** 在跑的轮：runId → Run。只在主线程增删，视图派生态（busy/busySessions）随增删重算。
     *  原来是单个 busy + streamTarget（全局一轮）：codex 回着回复想换 claude 继续干活
     *  被整个禁掉。服务端本来就按会话 409 互斥（inflight），App 端照抄成按会话登记。 */
    internal val runs = HashMap<Long, Run>()
    internal var nextRunId = 1L
    /** runs 的可观察投影（会话 id 集）：删除按钮置灰、stop 目标判断读它。 */
    var busySessions by mutableStateOf(setOf<String>())
        internal set
    /** 未读会话：不在场答完的会话集合，抽屉行尾画小圆点，
     *  进入该会话即清除；持久化到 prefs，重启 App 点不丢。主聊天页和悬浮框共用一份。 */
    val unreadSessions: Set<String>
        get() = unreadShared.value ?: emptySet()

    internal val prefs = context.getSharedPreferences("chat_state", Context.MODE_PRIVATE)
    /** 拍照临时文件路径落偏好（主聊天页/悬浮框各一份），进程被杀回来还能接着读 */
    internal val captureKey = if (floating) "pending_capture_float" else "pending_capture"
    /** 相机这次要写的临时文件。 */
    internal var pendingCapture: File? = prefs.getString(captureKey, null)?.let { File(it) }?.takeIf { it.isFile }

    /** 本份视图此刻在看 [sid]：主聊天页停在它上面就算（同原口径）；悬浮框还得开着 */
    internal fun viewing(sid: String) = sid == currentSessionId && (!floating || visible)

    /** 悬浮框回到前台：停着的会话算看过了，撤未读点和「回复完成」通知（关着时答完记下的） */
    fun seenCurrent() {
        currentSessionId?.let(::clearUnread)
        markSeen()
    }

    internal fun markUnread(sid: String) {
        // 另一份视图正看着它（主聊天页停在这个会话，或悬浮框开着且停在这里）就不算没看
        if (all().any { it !== this && it.currentSessionId == sid && (!it.floating || it.visible) }) return
        val next = unreadSessions + sid
        unreadShared.value = next
        prefs.edit().putStringSet("unread", next).apply()
    }

    internal fun clearUnread(sid: String) {
        if (sid in unreadSessions) {
            val next = unreadSessions - sid
            unreadShared.value = next
            prefs.edit().putStringSet("unread", next).apply()
        }
    }

    init { // 未读点跨重启：第一份构造时读回上次没看的会话
        if (unreadShared.value == null) unreadShared.value = prefs.getStringSet("unread", emptySet())?.toSet() ?: emptySet()
        watchEvents()
    }

    /** busy = 「当前视图」在流式（多轮并行后的视图语义）：正看的会话有轮在跑，
     *  或本 Worker 的新会话轮还没拿到 id。别的 Worker 跑着不影响这里发送。
     *  只在主线程改 runs/currentSessionId/worker 的地方调用重算。 */
    internal fun recomputeBusy() {
        busy = runs.values.any { it.sid != null && it.sid == currentSessionId } ||
            (currentSessionId == null && runs.values.any { it.pendingWorker == worker }) ||
            currentSessionId in follows // 别处发起的轮在跑：同样亮 Stop、拦发送（服务端本来也 409）
        busySessions = runs.values.mapNotNull { it.sid }.toSet() + follows.keys
        // 两份（主聊天页 + 悬浮框）任一有轮在跑都算忙：只看自己会把另一份在跑的轮盖成「空闲」
        RuntimeState.chatBusy = runs.isNotEmpty() || follows.isNotEmpty() ||
            all().any { it.runs.isNotEmpty() || it.follows.isNotEmpty() }
    }
    /** 四层选择提交串行队列：连点两次「使用」时两个 POST 并发赛跑，落库顺序不定。
     *  单线程队列保提交顺序，后点的赢。fetchModels 单独起线程不阻塞此队列。 */
    internal val providerOps = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
    /** 首次成功拉取 /workers + /providers 的标记：不与 initialLoad 混用（悬浮窗 startDraft 会把 initialLoad 置 false）。 */
    internal var configLoaded = false
    /** 冷启动点通知打开会话时若 workerd 尚未就绪，暂存目标并在 alive 恢复后自动打开。 */
    internal var pendingOpen: Pair<String?, String>? = null
    /** 跨端跟看（/events chat.text）80ms 正文节流器，按 sessionId 隔离。 */
    internal val followThrottles = HashMap<String, TextThrottle>()
    internal fun getString(id: Int, vararg args: Any?) = context.getString(id, *args)
    internal fun logFile() = File(context.filesDir, "chat-log.txt")

    fun pollHealth(isActive: () -> Boolean, onComplete: () -> Unit) {
        Thread {
            val body = runCatching { UdsClient.get(WorkerDaemon.socketFile(context), "/health") }.getOrNull()
            main.post {
                if (!isActive()) return@post
                alive = body != null
                if (alive) {
                    val pending = pendingOpen
                    if (pending != null) {
                        pendingOpen = null
                        openSession(pending.first, pending.second)
                    }
                    if (!configLoaded) {
                        configLoaded = true
                        reloadConfig(quiet = true)
                    }
                }
                if (initialLoad && alive && !busy) {
                    reloadSessions(loadSelected = true)
                    reloadConfig()
                } else if (alive && !busy) {
                    syncFromTerminal()
                    if (++pollCount % 3 == 0) reloadConfig(quiet = true)
                }
                onComplete()
            }
        }.apply { isDaemon = true }.start()
    }

    internal fun addBubble(text: String, me: Boolean, timestamp: Long = System.currentTimeMillis(),
        images: List<String> = emptyList(), notice: Boolean = false): ChatMessage {
        return ChatMessage(nextMsgId++, me, timestamp, text, images, notice).also { messages.add(it) }
    }

    /** 该会话正被流式写入（删除按钮置灰用）。busySessions 可观察，答完后界面自己亮回来。 */
    fun isStreamTarget(id: String?) = id != null && id in busySessions

    internal fun updateReply(reply: ChatMessage, text: String) { reply.text = text }

    /** 状态条按干活的 Worker 显示——事件带 worker 字段，dsh/Claude 不再跟着叫 Codex */
    internal fun workerStatus(worker: String, phase: String, elapsedMs: Long): String {
        val label = getString(when (phase) {
            "retrying" -> R.string.worker_status_retrying
            "working" -> R.string.worker_status_working
            "starting" -> R.string.worker_status_starting
            else -> R.string.worker_status_waiting
        }, WorkerInfo.labelOf(worker, workers))
        return getString(R.string.worker_status_elapsed, label, elapsedMs / 1000)
    }

    internal fun log(role: String, text: String) {
        runCatching {
            val f = logFile()
            // 粗轮转：超 1MB 从头写（调试日志，丢旧无妨），不无限长下去
            if (f.length() > 1_000_000) f.writeText("${System.currentTimeMillis()}\t$role\t${text.replace("\n", " ⏎ ")}\n")
            else f.appendText("${System.currentTimeMillis()}\t$role\t${text.replace("\n", " ⏎ ")}\n")
        }
    }

    /** 拉四层配置：/workers（各 Worker 的选择与 effective）+ /providers（浮层列各家要的明细）。
     *  代次：迟到的旧响应整包丢弃。quiet = 轮询顺手拉的，失败不弹 Toast。 */
    fun reloadConfig(quiet: Boolean = false) {
        val gen = configGen.incrementAndGet()
        Thread {
            try {
                val sock = WorkerDaemon.socketFile(context)
                val ws = parseWorkers(UdsClient.get(sock, "/workers"))
                val ps = parseProviders(UdsClient.get(sock, "/providers"))
                main.post {
                    if (gen != configGen.get()) return@post
                    applyWorkers(ws)
                    providers = ps
                }
            } catch (e: Exception) {
                if (!quiet) main.post {
                    Toast.makeText(context, getString(R.string.providers_err_fmt, e.message), Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** 一个 POST 原子保存 Provider、模型和强度，避免刷新期间读到不完整的选择。
     *  提交中由 applyingSelection 阻止发送，成功后重新读取服务端配置。
     *  每轮开始时解析配置，因此更改不会影响正在生成的回复。 */
    fun applySelection(workerId: String, body: JSONObject) {
        if (body.length() == 0) return
        applyingSelection = true
        configGen.incrementAndGet() // 在途的旧 GET 作废：别在提交后把胶囊刷回旧值
        providerOps.execute {
            try {
                val raw = UdsClient.post(WorkerDaemon.socketFile(context), "/workers/$workerId/selection", body.toString())
                val updated = JSONObject(raw).optJSONObject("worker")?.let { com.letoy.agent.android.worker.parseWorker(it) }
                main.post {
                    // 先把服务端回的新选择就地换上，胶囊立刻是新值（随后整包刷新）
                    if (updated != null) {
                        workers = workers.map { if (it.id == updated.id) updated else it }
                            .filter { it.auth?.state != "cli_missing" }
                            .ifEmpty { listOf(updated) }
                    }
                }
            } catch (e: Exception) {
                main.post { Toast.makeText(context, getString(R.string.chat_err_fmt, friendlyErr(e)), Toast.LENGTH_SHORT).show() }
            } finally {
                main.post { applyingSelection = false; reloadConfig(quiet = true) }
            }
        }
    }

    /** 浮层「＋添加 Provider」：activate:true 创建即激活（已在服务端原子落库），
     *  成功后整包刷新 workers/providers，onDone 带新 id 供调用方接着拉模型清单。 */
    fun createProvider(body: String, onDone: (Boolean, String?) -> Unit) {
        providerOps.execute {
            var savedId: String? = null
            val ok = try {
                val raw = UdsClient.post(WorkerDaemon.socketFile(context), "/providers",
                    JSONObject(body).put("activate", true).toString())
                savedId = JSONObject(raw).optJSONObject("provider")?.optString("id")?.takeIf { it.isNotBlank() }
                true
            } catch (e: Exception) {
                main.post { Toast.makeText(context, getString(R.string.providers_err_fmt, friendlyErr(e)), Toast.LENGTH_SHORT).show() }
                false
            }
            main.post { onDone(ok, savedId); if (ok) reloadConfig(quiet = true) }
        }
    }

    /** 浮层新建 Provider 后自动问端点要模型清单（独立后台线程，不阻塞 providerOps 上的切模型/建项目）。 */
    fun fetchModels(providerId: String) {
        Thread {
            try {
                UdsClient.post(WorkerDaemon.socketFile(context), "/providers/$providerId/fetch-models",
                    "{}", timeoutMs = 65_000)
                main.post { reloadConfig(quiet = true) }
            } catch (e: Exception) {
                main.post { Toast.makeText(context, getString(R.string.models_fetch_fail, friendlyErr(e)), Toast.LENGTH_SHORT).show() }
            }
        }.apply { isDaemon = true }.start()
    }

    /** 打断在跑的一轮（当前视图 busy 时发送钮变 Stop）：服务端杀进程组、落已有的 partial。 */
    fun stop() {
        val target = currentSessionId ?: run {
            // 新会话这轮还在建立（start 事件没回来，App 还不知道服务端 id），
            // 几秒后 start 一到就能真停——先打个招呼，别让用户觉得 Stop 坏了
            Toast.makeText(context, getString(R.string.chat_stop_pending), Toast.LENGTH_SHORT).show()
            return
        }
        if (target !in busySessions) return // 防御：视图不在流式（Stop 只在 busy 时出现）
        Thread {
            try {
                UdsClient.post(WorkerDaemon.socketFile(context), "/stop", """{"session":"$target"}""")
            } catch (e: Exception) {
                main.post { Toast.makeText(context, getString(R.string.chat_err_fmt, friendlyErr(e)), Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    /** 切 Worker（流式中也直接切）：新会话列表/选择各自独立，原 Worker 在跑的轮
     *  不受影响——代际自守保证它的回调不写这里的视图，切回去时 liveReplies 重新挂上。
     *  各 Worker 的模型/强度选择各自落在 workerd，切过去自然是那边的。 */
    /** /workers 回来的统一入口：列表里过滤没装的，但当前选中的 Worker 若只是
     *  cli_missing，先把它留在列表里让登录闸门自己说明原因——一次探测失败就自动
     *  switchWorker 会落偏好，等 CLI 恢复用户已经被永久切走了。
     *  只有整个注册表都找不到这个 id（真的换/卸了）才纠正选择。 */
    internal fun applyWorkers(list: List<WorkerInfo>) {
        val installed = list.filter { it.auth?.state != "cli_missing" }
        val selected = list.find { it.id == worker }
        workers = if (selected?.auth?.state == "cli_missing") {
            listOf(selected) + installed.filter { it.id != selected.id }
        } else installed
        val ids = workers.map { it.id }
        if (ids.isNotEmpty() && worker !in ids) {
            // Worker 已从注册表消失（不是临时 cli_missing）：切到第一个可用的
            switchWorker(ids.first())
        }
    }

    fun switchWorker(who: String) {
        if (who == worker) return
        if (workers.isNotEmpty() && workers.none { it.id == who }) return
        saveWorker(who)
        worker = who
        sessions = emptyList()
        newSession()
        initialLoad = true
        reloadSessions(loadSelected = true)
        reloadConfig()
    }

    /** Worker 详情页把当前 Worker 写进了偏好——回前台时对齐（流式中也直接切，
     *  不再欠到轮末：切走不打断在跑的轮）。Provider 也可能在那边改过（激活/增删），
     *  顺手拉一遍：不拉的话胶囊一直显示旧家，直到用户点它才刷新。 */
    fun syncFromPrefs() {
        val saved = WorkerPrefs.get(context)
        if (!floating && saved != worker) switchWorker(saved) // 悬浮框有自己的 Worker 选择，不跟全局偏好走
        if (RuntimeService.isRunning()) reloadConfig(quiet = true)
    }

    /** 登录类错误码 → 人话（docs/chat-auth.md §3.3 对照表，带 Worker 名）。 */
    internal fun authErrText(code: String): String = when (code) {
        "not_logged_in" -> getString(R.string.chat_err_not_logged_in_fmt, currentWorker.label)
        "worker_missing" -> if (currentWorker.installCmd.isNotBlank())
            getString(R.string.chat_err_worker_install_fmt, currentWorker.label)
            else getString(R.string.chat_err_worker_missing_fmt, currentWorker.label)
        "auth_failed" -> getString(R.string.chat_err_auth_failed)
        else -> code
    }

    /** 同步刷一次 /workers（只要 auth）。onSettled 在主线程给「who 这个 Worker
     *  刷完是否仍就绪」——服务端 409/503 兜底时，刷回来未就绪就不 Toast（引导已在屏上）。
     *  判定只看本次拉到的 ws（auth 缺失当就绪，宁可放行）：代次被健康轮询抢走时不能
     *  退回旧 workers——那份正是「以为就绪」的陈旧状态，会误 Toast 叠引导；who 用发送时
     *  的 Worker，不跟当前选择走（用户中途切家不该改变这轮的判定）。 */
    internal fun refreshAuthNow(who: String, onSettled: (stillReady: Boolean) -> Unit) {
        val gen = configGen.incrementAndGet()
        Thread {
            val ws = runCatching {
                parseWorkers(UdsClient.get(WorkerDaemon.socketFile(context), "/workers"))
            }.getOrNull()
            main.post {
                if (gen == configGen.get() && ws != null)
                    applyWorkers(ws)
                onSettled(ws == null || ws.find { it.id == who }?.auth?.ready != false)
            }
        }.apply { isDaemon = true }.start()
    }

    /** 服务端错误码 → 人话（session_busy：TUI/别的客户端正在同一会话跑一轮，
     *  服务端 409 拦下的就是这场景，原文「HTTP 409 {"error":…}」没人看得懂）。
     *  按 UdsException.ecode 翻，不做子串匹配——session_busy 和 not_logged_in 都是
     *  409，仅凭状态码无法区分。 */
    internal fun friendlyErr(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        val ecode = (e as? UdsException)?.ecode
        return when {
            ecode == "session_busy" || (ecode == null && m.contains("session_busy")) ->
                getString(R.string.chat_session_busy)
            ecode == "not_logged_in" || ecode == "worker_missing" || ecode == "auth_failed" -> authErrText(ecode!!)
            // 协议 12 §4.1：cwd_missing 发生在落库前（走撤回路径），
            // Toast 带当前视图的项目路径；cwd_mismatch 是会话 cwd 与请求不一致（防御路径）
            ecode == "cwd_missing" -> getString(R.string.chat_err_cwd_missing_fmt, currentCwd ?: "~")
            ecode == "cwd_mismatch" -> getString(R.string.chat_project_locked)
            else -> m
        }
    }

}
