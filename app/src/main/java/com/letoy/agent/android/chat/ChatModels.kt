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

internal data class SessionRow(val id: String, val title: String, val updatedMs: Long,
    /** 会话工作目录（协议 12）：null = 主目录 HOME；老 workerd 不带此字段同为 null。 */
    val cwd: String? = null)

/** 步骤的文件改动项（协议 12 step.detail.files）：kind ∈ add|update|delete。 */
internal data class StepFile(val path: String, val kind: String)

/** 步骤详情（协议 12 step.detail）：各字段服务端已截断（input ≤1K / output ≤2K）。 */
internal data class StepDetail(val input: String, val output: String, val exit: Int?,
    val files: List<StepFile>, val truncated: Boolean)

/** 归一化步骤（协议 12 letoy/step）：只发整条快照不发增量——同 id 再来
 *  一次就是整条替换，丢一条中间事件也能自愈。kind ∈ tool|thinking|text（text 是
 *  正文段的标记行，只带一行摘要不带正文；正文仍在 text 列只有一份）。 */
internal data class Step(val id: String, val seq: Int, val kind: String, val name: String,
    val arg: String, val title: String, val status: String, val detail: StepDetail?,
    val denied: Boolean) {
    companion object {
        /** 宽松解析：没 id 整条丢弃；status 缺省按 running（流式中收到还没收口的）。 */
        fun parse(j: JSONObject?): Step? {
            if (j == null) return null
            val id = j.optString("id").takeIf { it.isNotBlank() } ?: return null
            val d = j.optJSONObject("detail")?.let { o ->
                val fs = o.optJSONArray("files")
                StepDetail(o.optString("input"), o.optString("output"),
                    if (o.has("exit") && !o.isNull("exit")) o.optInt("exit") else null,
                    buildList {
                        if (fs != null) for (i in 0 until fs.length())
                            fs.optJSONObject(i)?.let { f -> add(StepFile(f.optString("path"), f.optString("kind"))) }
                    }, o.optBoolean("truncated"))
            }
            return Step(id, j.optInt("seq"), j.optString("kind"), j.optString("name"),
                j.optString("arg"), j.optString("title"), j.optString("status").ifBlank { "running" },
                d, j.optBoolean("denied"))
        }
    }
}

/** 项目目录行（协议 12 GET /projects）：root 下的一级子目录并上会话表出现过的其他 cwd。 */
internal data class ProjectRow(val path: String, val name: String, val sessions: Int,
    val updatedMs: Long, val git: Boolean)

/** 容器主目录（/root）：会话没选项目时的 cwd，界面上不当项目名显示。 */
internal fun isHomeDir(path: String) = path == "~" || path.trimEnd('/') == "/root"

/** 识别斜杠命令（/new、/model、/help 等），放行 Unix/Android 绝对路径及带自然语言正文的路由提问（如 `/health 报 500`）。 */
private val SLASH_CMD_RE = Regex("^/[a-zA-Z][a-zA-Z0-9_-]*$")
private val SLASH_ARG_CMDS = setOf(
    "/rename", "/model", "/effort", "/provider", "/image", "/steps", "/search", "/mcp", "/help",
)
private val UNIX_ROOT_DIRS = setOf(
    "/root", "/sdcard", "/tmp", "/etc", "/var", "/usr", "/opt", "/home",
    "/data", "/proc", "/sys", "/dev", "/bin", "/sbin", "/lib", "/mnt",
    "/media", "/storage", "/system", "/vendor",
)

internal fun slashCommandOf(input: String): String? {
    val raw = input.trim()
    if (!raw.startsWith("/")) return null
    val head = raw.substringBefore(' ').substringBefore('\n').substringBefore('\t')
    if (!SLASH_CMD_RE.matches(head)) return null
    val lower = head.lowercase()
    if (lower in UNIX_ROOT_DIRS) return null
    val hasRest = raw.length > head.length && raw.substring(head.length).isNotBlank()
    // 有后续正文时，仅对明确带参的已知 CLI 命令拦截；/new 或普通 API 路由（/health 报错、/api 404）放行发送
    if (hasRest && lower !in SLASH_ARG_CMDS) return null
    return head
}

/** 输入框斜杠提示条：单打 `/` 或首词是合法斜杠命令时展开，输入路径时自动收起。 */
internal fun isSlashHintInput(input: String): Boolean {
    val raw = input.trim()
    return raw == "/" || slashCommandOf(raw) != null
}

/** 一条消息最多带几张图（与 workerd /chat 的 MAX_IMAGES 同值，协议 15） */
internal const val MAX_IMAGES = 9

internal class ChatMessage(val id: Long, val me: Boolean,
    val timestamp: Long = System.currentTimeMillis(), text: String,
    /** 本条带的图（宿主路径，按选图顺序；协议 15 起一条可带多张） */
    val images: List<String> = emptyList(),
    /** 居中系统提示行（上下文重置等），不是对话气泡 */
    val notice: Boolean = false) {
    var text by mutableStateOf(text)
    var typing by mutableStateOf(false)
    var status by mutableStateOf("")
    /** 轮终态（协议 12）：ok|error|stopped；null = 流式中或老数据。
     *  与 workerd 落库的 messages.status 同名同值，渲染按它定样式（红字/已停止标记/
     *  重试钮），不再靠 ⚠ 前缀猜；老数据铺历史时按 ⚠ 前缀兜底映射 error。 */
    var outcome by mutableStateOf<String?>(null)
    /** 错误文本在正文里的起始偏移（协议 12）：错误时 text = 已出正文 + 错误文本，
     *  渲染按此分段——前段 Markdown、后段红字；历史来自 meta.errorAt。 */
    var errorAt by mutableStateOf<Int?>(null)
    /** 结构化错误码（协议 12）：实时 error 事件的 code / 历史 meta.errorCode，
     *  行动钮（去登录/查 Key）判定用。 */
    var errorCode by mutableStateOf<String?>(null)
    /** 本轮耗时/费用：done 事件与历史 meta JSON 带出；CLI 登录模式无费用。 */
    var durationMs by mutableStateOf<Long?>(null)
    var costUsd by mutableStateOf<Double?>(null)
    /** 重发原文（重试的 fallback）：服务端不支持 retry:true（404）时，
     *  把该轮用户消息文本重新走普通发送。 */
    var retryText: String? = null
    /** 这轮没到 workerd（没落库）：重试不能带 retry:true，要撤掉失败气泡、重发原文/原图。 */
    var unsent = false
    /** 该轮实际用的四层配置（workerd start/done 事件 runtime、落库 meta 带出的
     *  机械真相），显示在气泡下：接入 · 模型 · 强度 */
    var meta by mutableStateOf<RuntimeMeta?>(null)
    /** 错误气泡行动钮（docs/chat-auth.md §4）：跑起来才发现鉴权失败（error 事件带
     *  code）时挂「去登录 / 检查 API Key」；重新加载历史后无 code，按钮自然消失。 */
    var action by mutableStateOf<String?>(null)
    /** 本轮步骤时间线（协议 12）：流式 letoy/step 按 id upsert，轮末随
     *  assistant 行 steps 列落库、铺历史时带回；老 workerd 没有 step 事件 → 恒空，
     *  时间线整块不出现。 */
    val steps = mutableStateListOf<Step>()
    /** 时间线展开态（答完默认折叠；流式中折叠行显示当前一步） */
    var stepsOpen by mutableStateOf(false)
    /** 思考过程块展开态（0.38）：null = 跟随默认（正在思考时展开、其余折叠只露预览），
     *  用户点过之后以用户为准 */
    var thinkingOpen by mutableStateOf<Boolean?>(null)
    /** 本轮被权限模式拒绝的操作数（协议 12 §3.4）：done 事件 denials / 历史 meta；
     *  >0 时气泡下显示「去设置」提示行。 */
    var denials by mutableStateOf<Int?>(null)

    /** 同 id 整条替换（协议只发快照）；新 id 按 seq 插进有序位置。 */
    fun upsertStep(s: Step) {
        val i = steps.indexOfFirst { it.id == s.id }
        if (i >= 0) steps[i] = s
        else {
            val at = steps.indexOfFirst { it.seq > s.seq }
            if (at < 0) steps.add(s) else steps.add(at, s)
        }
    }
}

/** 流式正文的推送节流。
 *
 *  workerd 每个事件都广播**全量**文本（lib/workers.cjs：textOf 取的就是「到目前为止的
 *  完整回复」），App 若逐条 setText，长回复会按 O(n²) 反复整段重解析 Markdown
 *  （MessageViews.MarkdownBody 是 remember(text){parseMd}）——一段八千字的回答按两百个
 *  事件算，等于把八千字解析两百遍，表现为输出过程中掉帧、输入框跟手变差。
 *
 *  这里把峰值压到每 [intervalMs] 最多一次 setText；终态（done/error/stopped）前必须
 *  [flush]，否则最后一截不上屏。
 *
 *  push/flush 来自流式读线程，tick 跑在主线程：三个方法都加锁，`apply` 自己负责
 *  post 到主线程（本类不假设调用线程）。 */
internal class TextThrottle(
    private val main: Handler,
    private val intervalMs: Long,
    private val apply: (String) -> Unit,
) {
    /** push/flush 来自流式读线程，真正落状态必须回主线程（text 是 Compose state）。 */
    private fun deliver(text: String) = main.post { apply(text) }

    private var pending: String? = null
    private var lastAt = 0L
    private var scheduled = false
    private val tick = Runnable { flush() }

    @Synchronized fun push(text: String) {
        pending = text
        val now = SystemClock.uptimeMillis()
        if (now - lastAt >= intervalMs) {
            main.removeCallbacks(tick)
            scheduled = false
            lastAt = now
            pending = null
            deliver(text)
        } else if (!scheduled) {
            scheduled = true
            main.postDelayed(tick, intervalMs - (now - lastAt))
        }
    }

    /** 终态前把最后一截补上，并撤掉在排队的延迟任务。 */
    @Synchronized fun flush() {
        main.removeCallbacks(tick)
        scheduled = false
        val text = pending ?: return
        pending = null
        lastAt = SystemClock.uptimeMillis()
        deliver(text)
    }
}

