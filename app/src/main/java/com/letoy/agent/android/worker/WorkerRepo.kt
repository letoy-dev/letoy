package com.letoy.agent.android.worker

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.letoy.agent.android.R

/*
 * Worker → Provider → Model → Effort 四层（workerd 协议 10）在 App 侧的数据口径。
 *
 * - Worker 列表与各自能力（支持哪些强度、登录命令、线协议）来自 workerd 的
 *   GET /workers——App 不再硬编码 claude/codex，workerd 注册新 Worker 后这里自动出现。
 * - 四层选择落在 workerd（POST /workers/<id>/selection 一次提交），App、终端 TUI、
 *   letoy CLI 看到同一份；App 不再保留「按轮覆盖」内存态。
 * - 「下一轮实际会用什么」由服务端解析好放在 effective 里，胶囊/列表/气泡小字都显示它。
 */

/** 模型目录里的一项（协议 11 结构化）：id 要下发的模型名，efforts 是它支持的强度档
 *  （端点清单/家族推断来的），defaultEffort 是不选时的默认档（空 = 无默认）。 */
data class ModelEntry(
    val id: String,
    val name: String,
    val efforts: List<String>,
    val defaultEffort: String?,
)

/** workerd /providers 里一行（App 只留展示/编辑要的字段；key 只有尾段提示） */
data class ProviderRow(
    val id: String,
    val name: String,
    val worker: String,
    val baseUrl: String,
    val model: String,
    val wireApi: String,
    val active: Boolean,
    val keyHint: String,
    val models: List<ModelEntry> = emptyList(),
    val effort: String = "",
    val modelsFetchedAt: Long = 0,
)

/** 一轮（或下一轮）实际用的配置：workerd effective / start·done 事件 runtime / 落库 meta 同一形状。
 *  auth = provider | login（CLI 自身登录）；name = Provider 名（login 时空）；model 空 = 默认档。 */
data class RuntimeMeta(val worker: String, val auth: String, val name: String, val model: String, val effort: String) {
    val viaLogin get() = auth == "login"

    companion object {
        /** 兼容 0.13–0.15 落库的旧 meta（只有 {name, model}，只在走 Provider 时写） */
        fun parse(j: JSONObject?): RuntimeMeta? {
            if (j == null) return null
            val name = j.optString("name").trim()
            val auth = j.optString("auth").ifBlank { if (name.isNotEmpty()) "provider" else "" }
            if (auth.isEmpty()) return null
            return RuntimeMeta(j.optString("worker"), auth, name, j.optString("model").trim(), j.optString("effort").trim())
        }
    }
}

/** /workers 的 auth 快照（docs/chat-auth.md）：mode=login 是 CLI 自身登录态、provider 是所选家
 *  的 key 配置。state ∈ ready|not_logged_in|expired|cli_missing|no_api_key|unknown；ready 直接用
 *  服务端口径（unknown 也算就绪，宁可放行），App 不自己从 state 推，两边不分叉。
 *  login/loginEmail 来自 auth.login——CLI 自身登录态，provider 模式下给 Worker 页登录卡用
 *  （auth.state 那时反映的是 Provider）。 */
data class WorkerAuth(val mode: String, val ready: Boolean, val state: String,
    val email: String?, val plan: String?, val loginState: String?, val loginEmail: String?,
    val loginPlan: String? = null) {
    /** CLI 自身已登录（Worker 详情页登录卡按钮文案用；cli_missing 除外） */
    val loginReady get() = state != "cli_missing" && loginState == "ready"
    companion object {
        fun parse(j: JSONObject?): WorkerAuth? {
            if (j == null) return null
            val mode = j.optString("mode").takeIf { it.isNotBlank() } ?: return null
            val account = j.optJSONObject("account")
            val login = j.optJSONObject("login")
            return WorkerAuth(mode, j.optBoolean("ready"), j.optString("state").ifBlank { "unknown" },
                account?.optString("email")?.takeIf { it.isNotBlank() },
                account?.optString("plan")?.takeIf { it.isNotBlank() },
                login?.optString("state")?.takeIf { it.isNotBlank() },
                login?.optJSONObject("account")?.optString("email")?.takeIf { it.isNotBlank() },
                login?.optJSONObject("account")?.optString("plan")?.takeIf { it.isNotBlank() })
        }
    }
}

/** 内置 CLI 登录 Provider 自己的模型/强度选择（与 API Provider 各记各的） */
data class LoginProvider(
    val model: String,
    val effort: String,
    val models: List<ModelEntry> = emptyList(),
    val modelsFetchedAt: Long = 0,
    /** 服务端是否支持主动拉取该登录 Provider 的模型目录（如 Codex 刷新 CLI 缓存） */
    val fetchable: Boolean = false,
    /** 默认档（model 为空）下 CLI 上次自报的实际模型，仅用于展示，不代表显式锁定模型 */
    val observedModel: String = "",
)

/** 一个 Worker：注册表描述 + 当前四层选择 + 解析后的 effective。 */
data class WorkerInfo(
    val id: String,
    val label: String,
    val vendor: String,
    val efforts: List<String>,
    val loginCmd: String,
    val wireApis: List<String>?,
    /** 选择：激活的 Provider（null = CLI 自身登录）、模型（空=默认档）、强度（空=默认） */
    val providerId: String?,
    val model: String,
    val effort: String,
    val effective: RuntimeMeta,
    /** 登录态快照：null = 还没拉到 / 老版 workerd，一律当就绪（放行不引导） */
    val auth: WorkerAuth? = null,
    /** 权限模式（协议 12）：full|acceptEdits|readonly，空串/老 workerd 归一 full；
     *  permissionModes 空 = 该 Worker 不支持配置（老 workerd），权限节整体隐藏。 */
    val permissionMode: String = "full",
    val permissionModes: List<String> = emptyList(),
    /** 可选包的安装命令（不随 runtime 分发的 CLI，例如 DeepSeek dsh）；空 = 随 runtime 自带 */
    val installCmd: String = "",
    /** 是否支持配置第三方 Provider（Antigravity CLI 仅走自身 Google 登录，为 false） */
    val supportsProvider: Boolean = true,
    /** Worker 自带的内置模型目录（无 Provider 或内置登录 Provider 时供客户端点选，如 agy / Codex 缓存） */
    val models: List<ModelEntry> = emptyList(),
    /** 内置 CLI 登录 Provider（始终存在；自己记自己的模型/强度） */
    val loginProvider: LoginProvider? = null,
) {
    /** 有 App 内原生登录页（OAuth/设备码）的 Worker；其余（dsh 填 Key）走终端跑 loginCmd */
    val managedLogin get() = id == "claude" || id == "codex"

    companion object {
        /** /workers 拉不到时（workerd 还在起）的兜底：至少把两个内置 Worker 列出来 */
        val fallback = listOf(
            WorkerInfo("claude", "Claude Code", "Anthropic Claude Code CLI", listOf("low", "medium", "high"),
                "claude", null, null, "", "", RuntimeMeta("claude", "login", "", "", "")),
            WorkerInfo("codex", "Codex", "OpenAI Codex CLI", listOf("low", "medium", "high", "xhigh"),
                "codex login", listOf("responses"), null, "", "", RuntimeMeta("codex", "login", "", "", "")),
        )

        fun labelOf(id: String, workers: List<WorkerInfo>) =
            (workers.find { it.id == id } ?: fallback.find { it.id == id })?.label
                ?: id.replaceFirstChar { it.uppercase() }
    }
}

private fun JSONArray?.strings(): List<String> = buildList {
    if (this@strings == null) return@buildList
    for (i in 0 until length()) optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
}

/** provider 的模型目录（协议 11 结构化）：每项 {id,name,efforts[],defaultEffort?}。 */
internal fun parseModels(p: JSONObject): List<ModelEntry> {
    val arr = p.optJSONArray("models") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val id = m.optString("id").takeIf { it.isNotBlank() } ?: continue
            add(ModelEntry(id, m.optString("name").ifBlank { id },
                m.optJSONArray("efforts").strings(), m.optString("defaultEffort").ifBlank { null }))
        }
    }
}

/** 当前模型的可用强度档（协议 11，与 workerd identity.effortOptions 同口径）：
 *  选中模型在 Provider 目录里且带 efforts → 用它的；否则（CLI 登录/自定义/还没拉目录）
 *  用 Worker 注册表的兜底档。空 = 该 Worker 不支持选强度。 */
internal fun effortOptionsFor(worker: WorkerInfo?, provider: ProviderRow?, model: String): List<String> {
    val catalog = provider?.models ?: worker?.models.orEmpty()
    val entry = catalog.find { it.id == model }
    return entry?.efforts?.takeIf { it.isNotEmpty() } ?: worker?.efforts.orEmpty()
}

internal fun parseProviders(raw: String): List<ProviderRow> {
    val arr = JSONObject(raw).optJSONArray("providers") ?: JSONArray()
    return buildList {
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val id = p.optString("id")
            if (id.isNotBlank()) add(ProviderRow(
                id, p.optString("name"), p.optString("worker"),
                p.optString("baseUrl"), p.optString("model"),
                p.optString("wireApi"), p.optBoolean("active"),
                p.optString("keyHint"), parseModels(p),
                p.optString("effort"), p.optLong("modelsFetchedAt"),
            ))
        }
    }
}

internal fun parseWorker(w: JSONObject): WorkerInfo? {
    val id = w.optString("id").takeIf { it.isNotBlank() } ?: return null
    val sel = w.optJSONObject("selection") ?: JSONObject()
    return WorkerInfo(
        id = id,
        label = w.optString("label").ifBlank { id },
        vendor = w.optString("vendor"),
        efforts = w.optJSONArray("efforts").strings(),
        loginCmd = w.optString("loginCmd"),
        wireApis = w.optJSONArray("wireApis")?.strings(),
        providerId = sel.optString("providerId").takeIf { !sel.isNull("providerId") && it.isNotBlank() },
        model = sel.optString("model"),
        effort = sel.optString("effort"),
        effective = RuntimeMeta.parse(w.optJSONObject("effective")) ?: RuntimeMeta(id, "login", "", "", ""),
        auth = WorkerAuth.parse(w.optJSONObject("auth")),
        permissionMode = sel.optString("permissionMode").ifBlank { "full" },
        permissionModes = w.optJSONArray("permissionModes").strings(),
        installCmd = w.optString("installCmd"),
        supportsProvider = w.optBoolean("supportsProvider", true),
        models = parseModels(w),
        loginProvider = w.optJSONObject("loginProvider")?.let {
            LoginProvider(it.optString("model"), it.optString("effort"), parseModels(it),
                it.optLong("modelsFetchedAt"), it.optBoolean("fetchable", false),
                it.optString("observedModel"))
        },
    )
}

internal fun parseWorkers(raw: String): List<WorkerInfo> {
    val arr = JSONObject(raw).optJSONArray("workers") ?: JSONArray()
    return buildList { for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(::parseWorker)?.let { add(it) } }
}

/** 四层选择的请求体：没给的层不带（服务端保持不动）；providerId 用 [LOGIN] 表示改走 CLI 登录。
 *  permissionMode（协议 12）同样省略=保持。 */
internal fun selectionBody(providerId: String? = null, model: String? = null, effort: String? = null,
    permissionMode: String? = null): JSONObject {
    val body = JSONObject()
    when (providerId) {
        null -> {}
        SelectionLogin -> body.put("providerId", JSONObject.NULL)
        else -> body.put("providerId", providerId)
    }
    model?.let { body.put("model", it) }
    effort?.let { body.put("effort", it) }
    permissionMode?.let { body.put("permissionMode", it) }
    return body
}
/** selectionBody 的 providerId 取这个值 = 不用 Provider、走 CLI 自身登录 */
internal const val SelectionLogin = "\u0000login"

/** 设置页（Worker 列表 / 详情）的数据仓：/workers + /providers 一起拉，增删改与四层选择。
 *  所有请求走单线程串行队列：快速连点不并发赛跑，后点的赢；
 *  加载带代次，迟到的旧 GET 不覆盖新结果。加载三态 loading/error/数据。 */
internal class WorkerRepo(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    var providers by mutableStateOf(listOf<ProviderRow>())
        private set
    var workers by mutableStateOf(listOf<WorkerInfo>())
        private set
    var loading by mutableStateOf(false)
        private set
    /** null=成功（含空列表）；非 null=最近一次失败原因（有旧数据时仍显示旧数据） */
    var error by mutableStateOf<String?>(null)
        private set
    private val ops = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
    private val gen = AtomicInteger()

    /** 有数据就用数据，没有（首次加载/离线）用兜底，页面永远有 Worker 可点 */
    /** 没装的 worker（cli_missing）不列：设置页只展示本机真能用的。
     *  加载中不再拿 fallback 顶（会把没装的 Claude/Codex 也列出来） */
    val workersOrFallback get() = workers.filter { it.auth?.state != "cli_missing" }

    fun load() {
        if (ops.isShutdown) return
        val g = gen.incrementAndGet()
        loading = true
        error = null // 页面已销毁：迟到的回调触发的 load 不再排队（否则 RejectedExecution 崩溃）
        ops.execute {
            val result = runCatching {
                val sock = WorkerDaemon.socketFile(activity)
                parseWorkers(UdsClient.get(sock, "/workers")) to parseProviders(UdsClient.get(sock, "/providers"))
            }
            main.post {
                if (g != gen.get()) return@post // 已有更新的加载在途，这份过期
                loading = false
                result.onSuccess { (w, p) -> workers = w; providers = p }
                    .onFailure { error = it.message ?: it.javaClass.simpleName }
            }
        }
    }

    /** 增删改；onDone 第二参带 POST 响应里的 provider id（保存成功后自动拉目录用），
     *  DELETE/失败为 null。 */
    fun mutate(method: String, path: String, jsonBody: String?,
        onDone: ((Boolean, String?) -> Unit)? = null) =
        submit(method, path, jsonBody, toastOnOk = true, onDone)

    /** 四层选择：一个请求原子落库（换家+模型+强度不再分两步赛跑） */
    fun select(worker: String, body: JSONObject, onDone: ((Boolean) -> Unit)? = null) =
        submit("POST", "/workers/$worker/selection", body.toString(), toastOnOk = false,
            { ok, _ -> onDone?.invoke(ok) })

    /** 拉取模型清单（协议 11）：Provider 的 baseUrl+key 问端点要 /v1/models，整表替换目录。
     *  失败 Toast 带原因（key 无效/端点不认），onDone(false)；成功刷新列表。 */
    fun fetchModels(providerId: String, onDone: ((Boolean) -> Unit)? = null) =
        submit("POST", "/providers/$providerId/fetch-models", null, toastOnOk = false,
            { ok, _ -> onDone?.invoke(ok) },
            failTextRes = R.string.models_fetch_fail, timeoutMs = 65_000)

    /** 拉取内置 CLI 登录 Provider 的模型清单（与 API Provider 同一套交互，端点按 Worker 走）。 */
    fun fetchLoginModels(worker: String, onDone: ((Boolean) -> Unit)? = null) =
        submit("POST", "/workers/$worker/fetch-models", null, toastOnOk = false,
            { ok, _ -> onDone?.invoke(ok) },
            failTextRes = R.string.models_fetch_fail, timeoutMs = 65_000)

    private fun submit(method: String, path: String, jsonBody: String?, toastOnOk: Boolean,
        onDone: ((Boolean, String?) -> Unit)?, failTextRes: Int = R.string.providers_err_fmt,
        timeoutMs: Int = 5000) {
        if (ops.isShutdown) return // 页面已销毁：迟到的回调触发的 load 不再排队（否则 RejectedExecution 崩溃）
        ops.execute {
            var savedId: String? = null
            val ok = try {
                val sock = WorkerDaemon.socketFile(activity)
                val raw = when (method) {
                    "DELETE" -> UdsClient.delete(sock, path)
                    else -> UdsClient.post(sock, path, jsonBody ?: "{}", timeoutMs = timeoutMs)
                }
                val res = JSONObject(raw) // 非 200 已在 UdsClient 抛出；这里只确认是 JSON
                savedId = res.optJSONObject("provider")?.optString("id")?.takeIf { it.isNotBlank() }
                true
            } catch (e: Exception) {
                main.post { toast(activity.getString(failTextRes,
                    e.message ?: e.javaClass.simpleName)) }
                false
            }
            main.post {
                if (ok) {
                    if (toastOnOk) toast(activity.getString(R.string.providers_saved))
                    load()
                }
                onDone?.invoke(ok, savedId)
            }
        }
    }

    /** 页面销毁时收掉串行线程（已排队的请求照常跑完），否则每进一次设置页多一个常驻空闲线程 */
    fun close() = ops.shutdown()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
}
