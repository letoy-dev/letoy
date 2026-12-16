package com.letoy.agent.android.terminal

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import org.json.JSONObject

import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.terminal.engine.AnsiTerm
import com.letoy.agent.android.terminal.engine.PtyClient
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.terminal.engine.TermRow
import com.letoy.agent.android.ui.theme.LetoyTheme
import java.util.concurrent.Executors
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R

/** PTY 连接/读写在后台，ANSI 渲染状态只在主线程碰。
 *  会话与页面解耦：离开只 detach，shell 在 workerd 侧保活，
 *  重进 attach 回放；「会话」浮层可切换/新建/显式结束。 */
class TerminalActivity : LetoyActivity() {
    @Volatile private var session: PtyClient.Session? = null
    @Volatile private var destroyed = false
    private val sessionLock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    private val term = AnsiTerm()
    private var rows by mutableStateOf<List<TermRow>>(emptyList())

    // 字号真值在 Activity（渲染与 cols/rows 换算同源），prefs 记忆。
    //  构造期 base context 未 attach（6ee8cc9 在此读 prefs 即 NPE 闪退），先给默认，onCreate 再读记忆值。
    private val termPrefs by lazy { getSharedPreferences("terminal", Context.MODE_PRIVATE) }
    private val monoTypeface by lazy { resources.getFont(R.font.jetbrains_mono) }
    private var fontSp by mutableFloatStateOf(13f)
    private val saveFontPref = Runnable { termPrefs.edit().putFloat("fontSp", fontSp).apply() }

    // 仿真器上报的键盘/粘贴模式（vim 开 ?1/?2004 后键序列要跟着变）
    private var appCursor by mutableStateOf(false)
    private var bracketed by mutableStateOf(false)

    /** 连接状态：connecting/on/off；断开给原位重连，不再装作还能输入 */
    var conn by mutableStateOf("connecting")
        private set

    /** 当前 PTY 会话 id 与浮层里的会话列表（null=尚未拿到）。 */
    private var currentId by mutableStateOf<String?>(null)
    private var ptySessions by mutableStateOf<List<PtySessInfo>?>(null)
    private var showSess by mutableStateOf(false)

    /** attach/create 换会话前要清屏等回放（attached 回放先于其它输出，post 保序）。 */
    @Volatile private var pendingReset = false

    /** 首连 list 到达后自动挑一个会话接上（只做一次）。 */
    @Volatile private var firstAttachPending = true

    /** 登录引导等入口带来的首条命令：连接成功后执行一次（重试不重复发）。 */
    @Volatile private var initialCmd: String? = null

    /** 终端内容区实测像素：布局上报，PTY 尺寸按它算，不再屏幕倒估。 */
    @Volatile private var contentSize: Pair<Int, Int>? = null

    /** 浮层用的一行会话信息。 */
    data class PtySessInfo(val id: String, val createdAt: Long, val lastActiveAt: Long, val attached: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fontSp = termPrefs.getFloat("fontSp", 13f)
        // 终端常黑（Termux 口径），状态栏图标恒浅色
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            LetoyTheme(forceDark = true) {
                TerminalPage(rows, conn, ::type, ::retry, ::finish, ::onTermSize,
                    fontSp, ::onZoom, appCursor, bracketed,
                    ptySessions, currentId, showSess, ::onSessAction)
            }
        }
        initialCmd = intent.getStringExtra("cmd")
        startConnectLoop()
    }

    override fun onResume() {
        super.onResume()
        // 后台断连回来自动重连，不必每次手动点重连
        if (!destroyed && conn == "off") startConnectLoop()
    }

    override fun onPause() {
        main.removeCallbacks(saveFontPref)
        termPrefs.edit().putFloat("fontSp", fontSp).apply()
        super.onPause()
    }

    /** 双指缩放：字号乘比例收敛，防抖落 prefs 后按当前内容区重排
     *  （仿真器 + PTY 从机一起换尺寸，SIGWINCH 生效）。 */
    private fun onZoom(zoom: Float) {
        val next = (fontSp * zoom).coerceIn(8f, 26f)
        if (next == fontSp) return
        fontSp = next
        main.removeCallbacks(saveFontPref)
        main.postDelayed(saveFontPref, 250)
        contentSize?.let { (w, h) -> onTermSize(w, h) }
    }

    /** 建连循环（抽出可重入）：runtime 没起就等（30 秒），起来接着连；
     *  连上发 list，由 [onControl] 挑会话 attach 或新建；
     *  到期/失败置 off，页面横幅给重连。initialCmd 只在首次 attach 成功时发。 */
    private fun startConnectLoop() {
        conn = "connecting"
        firstAttachPending = true // 断线重连后收到 list 必须重新 attach/create，否则永远卡在 connecting
        // 运行时没起就主动拉起（从设置页进来不经聊天页的 start；熔断后点重连原来只会空等 30 秒）
        if (!RuntimeService.isRunning()) RuntimeService.start(this)
        Thread {
            val deadline = System.currentTimeMillis() + 30_000
            var last: Exception? = null
            var announced = false
            while (!destroyed && System.currentTimeMillis() < deadline) {
                if (!RuntimeService.isRunning()) {
                    if (!announced) { announced = true; feed(getString(R.string.terminal_need_runtime) + "\n") }
                    Thread.sleep(750)
                    continue
                }
                try {
                    var created: PtyClient.Session? = null
                    val s = PtyClient.connect(PtyClient.socketFile(this), ::feed, ::onControl, { msg ->
                        main.post {
                            // 仅当关闭的是当前活跃连接时才置 off，避免快速重连时旧连接回调误关新连接
                            if (!destroyed && (created == null || session === created)) {
                                feed(if (msg == null) getString(R.string.terminal_closed)
                                    else getString(R.string.terminal_closed_fmt, msg) + "\n")
                                session?.close()
                                session = null
                                conn = "off" // 断开可见，横幅给重连
                            }
                        }
                    })
                    created = s
                    synchronized(sessionLock) {
                        if (destroyed) s.close() else if (!s.closed) session = s
                    }
                    s.control(JSONObject().put("type", "list"))
                    return@Thread
                } catch (e: Exception) {
                    last = e
                    Thread.sleep(800)
                }
            }
            // 到期没连上：连过但失败才报错；runtime 始终没起来就只留开头那句提示
            last?.let { feed(getString(R.string.chat_err_fmt, it.message ?: it.javaClass.simpleName) + "\n") }
            if (!destroyed) main.post { conn = "off" }
        }.apply { isDaemon = true }.start()
    }

    /** workerd 控制消息（IO 线程）：list 挑会话、attached 收屏、ended/error 给提示。 */
    private fun onControl(j: JSONObject) {
        when (j.optString("type")) {
            "list" -> {
                val list = mutableListOf<PtySessInfo>()
                val arr = j.optJSONArray("sessions")
                for (i in 0 until (arr?.length() ?: 0)) {
                    val o = arr?.optJSONObject(i) ?: continue
                    list.add(PtySessInfo(o.optString("id"), o.optLong("createdAt"),
                        o.optLong("lastActiveAt"), o.optBoolean("attached")))
                }
                list.sortByDescending { it.lastActiveAt }
                main.post {
                    if (destroyed) return@post
                    ptySessions = list
                    if (firstAttachPending) {
                        firstAttachPending = false
                        // 接最近活跃的空闲会话；全被占着（别的连接在用）就新建
                        val pick = list.firstOrNull { !it.attached }
                        pendingReset = true
                        val s = session ?: return@post
                        if (pick != null) {
                            writer.execute { runCatching { s.control(JSONObject().put("type", "attach").put("id", pick.id)) } }
                        } else {
                            val size = ptySize()
                            writer.execute {
                                runCatching {
                                    s.control(JSONObject().put("type", "create")
                                        .put("cols", size.first).put("rows", size.second))
                                }
                            }
                        }
                    }
                }
            }
            "attached" -> {
                val id = j.optJSONObject("session")?.optString("id") ?: return
                main.post {
                    if (destroyed) return@post
                    if (currentId != null && currentId != id) pendingReset = true // 换会话
                    if (pendingReset) {
                        clearPendingFeed()
                        term.reset()
                        pendingReset = false
                    }
                    currentId = id
                    conn = "on"
                    rows = term.snapshot()
                    // 首连或重连 attach 成功后同步一次当前实测尺寸给 PTY 从机
                    val size = ptySize()
                    session?.let { s -> writer.execute { runCatching { s.resize(size.first, size.second) } } }
                    initialCmd?.let { cmd -> initialCmd = null; write(cmd + "\r") }
                }
            }
            "ended" -> {
                val id = j.optString("id")
                main.post {
                    if (destroyed) return@post
                    if (id == currentId) {
                        currentId = null
                        // TUI/vim 异常退出后下次新建 shell 必须 reset 仿真器，避免新 shell 被困在备用屏
                        pendingReset = true
                        feed("\n\r" + getString(R.string.term_sess_ended, j.optString("reason")) + "\n")
                    }
                    session?.let { s -> writer.execute { runCatching { s.control(JSONObject().put("type", "list")) } } }
                }
            }
            "detached" -> {} // 主动 detach 的确认，无需处理
            "error" -> {
                main.post {
                    if (destroyed) return@post
                    feed(getString(R.string.term_ctl_error, j.optString("error")) + "\n")
                }
            }
        }
    }

    /** 会话浮层动作分发：open（拉列表）/ new / switch:id / end:id / close。 */
    private fun onSessAction(action: String) {
        when {
            action == "open" -> {
                showSess = true
                session?.let { s -> writer.execute { runCatching { s.control(JSONObject().put("type", "list")) } } }
            }
            action == "close" -> showSess = false
            action == "new" -> {
                showSess = false
                val s = session ?: return
                pendingReset = true
                val size = ptySize()
                writer.execute {
                    runCatching {
                        s.control(JSONObject().put("type", "detach"))
                        s.control(JSONObject().put("type", "create")
                            .put("cols", size.first).put("rows", size.second))
                    }
                }
            }
            action.startsWith("switch:") -> {
                showSess = false
                val id = action.removePrefix("switch:")
                if (id == currentId) return
                val s = session ?: return
                pendingReset = true
                writer.execute { runCatching { s.control(JSONObject().put("type", "attach").put("id", id)) } }
            }
            action.startsWith("end:") -> {
                val id = action.removePrefix("end:")
                val s = session ?: return
                writer.execute { runCatching { s.control(JSONObject().put("type", "end").put("id", id)) } }
            }
        }
    }

    /** 横幅「重连」：重走建连循环（initialCmd 已消费或保留待下次成功，不重复执行）。 */
    private fun retry() = startConnectLoop()

    /** 换语言不重建终端：重建会断掉 PTY、bash 里跑着的东西全丢；下次打开终端再生效。 */
    override fun canRecreateNow() = false

    /** 终端常黑，状态栏/导航栏图标始终保持浅色。 */
    override fun isAlwaysDarkBars() = true

    override fun onDestroy() {
        synchronized(sessionLock) {
            destroyed = true
            // detach 保活 shell，只关管道；用 shutdown() 让刚入队的 detach/close 发完再停线程
            // （原来立刻 shutdownNow() 把 detach 任务直接撤掉，导致管道与会话被判仍 attached）
            val s = session
            writer.execute {
                runCatching { s?.control(JSONObject().put("type", "detach")) }
                runCatching { s?.close() }
            }
            session = null
        }
        writer.shutdown()
        clearPendingFeed()
        Choreographer.getInstance().removeFrameCallback(feedFrameCallback)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** 直接进 PTY：回显由 tty 的 ECHO 做，App 不本地拼。 */
    private fun type(text: String) = write(text)

    /** 终端内容区尺寸变化：键盘弹出/收起、分屏、转屏都会走到这里。
     *  按实测像素换算 cols/rows，仿真器和 PTY 从机一起换（SIGWINCH），TUI 布局
     *  与可见区保持一致。 */
    private var lastGrid: Pair<Int, Int>? = null

    private fun onTermSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        contentSize = w to h
        val grid = ptySize(w, h)
        if (grid == lastGrid) return
        lastGrid = grid
        val (cols, rws) = grid
        val applyResize = {
            term.resize(cols, rws)
            rows = term.snapshot()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) applyResize() else main.post(applyResize)
        // PTY 从机（SIGWINCH）防抖 120ms（0.38）：键盘弹收动画逐帧改内容区高度，原来
        // 逐帧 SIGWINCH，shell/TUI 跟着重画十几遍、提示行上下乱跳；仿真器仍逐帧跟
        // （画面不撕裂），尺寸停稳后才通知从机一次
        pendingPtySize = grid
        main.removeCallbacks(ptyResize)
        main.postDelayed(ptyResize, 120)
    }

    @Volatile private var pendingPtySize: Pair<Int, Int>? = null
    private val ptyResize = Runnable {
        val size = pendingPtySize ?: return@Runnable
        val s = session ?: return@Runnable
        writer.execute { runCatching { s.resize(size.first, size.second) } }
    }

    /** PTY 列/行数：渲染用的 JetBrains Mono [fontSp] 字号实测字宽、行高取
     *  [termRowPx]（TerminalPage 每行按同一像素高度定高，两边必须一致）；
     *  内容区左右各 10dp、上下各 [TERM_PAD_V] 内边距要扣掉（0.38 前没扣上下 12dp，
     *  算出的行数比可见区多出半行，内容超一屏、跟底滚动把首行命令行顶出视野）。
     *  布局未上报前的首连退回屏幕像素粗估。 */
    private fun ptySize(w: Int? = null, h: Int? = null): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val dp = { v: Int -> (v * dm.density).toInt() }
        val cs = contentSize
        val widthPx = w ?: cs?.first ?: dm.widthPixels
        val heightPx = h ?: cs?.second ?: run {
            // 布局还没上报（首连）：屏幕像素扣掉 chrome 粗估，连上后 resize 会校正
            val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBar = if (sbId > 0) resources.getDimensionPixelSize(sbId) else dp(24)
            dm.heightPixels - statusBar - dp(46 + 38 + 38 + 23)
        }
        val paint = android.graphics.Paint().apply {
            typeface = monoTypeface // 缓存等宽字体，避免缩放每帧重复读资源
            textSize = fontSp * dm.scaledDensity
        }
        val charW = paint.measureText("MMMMMMMMMM") / 10f
        val cols = ((widthPx - dp(20)) / charW).toInt().coerceIn(20, 400)
        val rows = ((heightPx - dp(TERM_PAD_V * 2)) / termRowPx(fontSp, dm.scaledDensity)).toInt().coerceIn(4, 400)
        return cols to rows
    }

    private fun write(text: String) {
        val s = session ?: return
        writer.execute {
            runCatching { s.write(text) }.onFailure {
                feed(getString(R.string.chat_err_fmt, it.message ?: it.javaClass.simpleName) + "\n")
            }
        }
    }

    private val feedLock = Any()
    private val feedBuf = StringBuilder()
    private var feedScheduled = false
    private val feedMaxChars = 512 * 1024
    private val feedTrimKeep = 256 * 1024
    private val feedFrameCallback = Choreographer.FrameCallback {
        flushFeed()
    }
    private val scheduleFeedOnMain = Runnable {
        if (destroyed) return@Runnable
        Choreographer.getInstance().postFrameCallback(feedFrameCallback)
    }

    private fun clearPendingFeed() {
        synchronized(feedLock) {
            feedBuf.setLength(0)
            feedScheduled = false
        }
    }

    private fun flushFeed() {
        if (destroyed) {
            clearPendingFeed()
            return
        }
        val batch: String
        synchronized(feedLock) {
            feedScheduled = false
            if (feedBuf.isEmpty()) return
            batch = feedBuf.toString()
            feedBuf.setLength(0)
        }
        term.feed(batch)
        rows = term.snapshot()
        // vim/less 切 DECCKM 或括号粘贴后，键盘与粘贴键要跟着换口径
        appCursor = term.appCursor
        bracketed = term.bracketedPaste
    }

    private fun feed(text: String) {
        if (text.isEmpty() || destroyed) return
        val needSchedule: Boolean
        synchronized(feedLock) {
            feedBuf.append(text)
            // 背压保护：极端刷屏单帧超过 512KB 时截断旧数据，保证主线程和 Ctrl+C 永不假死
            if (feedBuf.length > feedMaxChars) {
                feedBuf.delete(0, feedBuf.length - feedTrimKeep)
            }
            needSchedule = !feedScheduled
            if (needSchedule) feedScheduled = true
        }
        if (needSchedule) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Choreographer.getInstance().postFrameCallback(feedFrameCallback)
            } else {
                main.post(scheduleFeedOnMain)
            }
        }
    }
}
