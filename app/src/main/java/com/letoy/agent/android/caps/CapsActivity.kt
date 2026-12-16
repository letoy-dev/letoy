package com.letoy.agent.android.caps

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.ui.theme.LetoyTheme
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R
import com.letoy.agent.android.terminal.TerminalActivity
import com.letoy.agent.android.worker.WorkerInfo
import com.letoy.agent.android.worker.WorkerRepo
import com.letoy.agent.android.worker.parseWorkers

/*
 * 能力管理（workerd 协议 13，docs/capabilities-memory.md）在 App 侧的数据口径。
 * MCP 服务器、Skills、共享记忆都是 Worker 之上的 letoy 级资产：workerd 的 /caps、/memory
 * 是唯一事实源，App/letoy CLI/agent 自己（letoy memory add）看到同一份；
 * 下发到各 Worker 的翻译全在 workerd 的 adapter 里，App 不关心各家 CLI 怎么配。
 */

/** 一台 MCP 服务器。transport = stdio | http；workers 空 = 所有 Worker。
 *  env/headers 里像密钥的值服务端只回「••••末四位」，编辑时原样回传 = 保留旧值。 */
data class McpServer(
    val name: String,
    val transport: String,
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val workers: List<String> = emptyList(),
)

/** 一个 Skill（库在 rootfs 的 /root/.letoy/skills/<name>/SKILL.md） */
data class SkillInfo(val name: String, val description: String, val enabled: Boolean, val workers: List<String>)

/** 一条共享记忆；source = 谁记的（App / claude / codex / dsh / cli） */
data class MemoryItem(val id: Int, val text: String, val source: String, val updatedMs: Long)

/** 某 Worker 能不能挂 MCP（dsh 老安装缺插件时 false，installCmd 用来补装） */
data class McpSupport(val ok: Boolean, val installCmd: String)

data class CapsData(
    val mcp: List<McpServer> = emptyList(),
    val skills: List<SkillInfo> = emptyList(),
    val support: Map<String, McpSupport> = emptyMap(),
    val skillsDir: String = "/root/.letoy/skills",
    val memoryEnabled: Boolean = true,
    val memory: List<MemoryItem> = emptyList(),
)

private fun JSONArray?.strings(): List<String> = buildList {
    if (this@strings == null) return@buildList
    for (i in 0 until length()) optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
}

private fun JSONObject?.stringMap(): Map<String, String> {
    val o = this ?: return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (k in o.keys()) out[k] = o.optString(k)
    return out
}

internal fun parseCaps(capsRaw: String, memRaw: String): CapsData {
    val c = JSONObject(capsRaw)
    val m = JSONObject(memRaw)
    val mcp = buildList {
        val arr = c.optJSONArray("mcp") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").takeIf { it.isNotBlank() } ?: continue
            add(McpServer(name, o.optString("transport").ifBlank { "stdio" }, o.optString("command"),
                o.optJSONArray("args").strings(), o.optJSONObject("env").stringMap(), o.optString("url"),
                o.optJSONObject("headers").stringMap(), o.optBoolean("enabled", true),
                o.optJSONArray("workers").strings()))
        }
    }
    val skills = buildList {
        val arr = c.optJSONArray("skills") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").takeIf { it.isNotBlank() } ?: continue
            add(SkillInfo(name, o.optString("description"), o.optBoolean("enabled", true),
                o.optJSONArray("workers").strings()))
        }
    }
    val support = LinkedHashMap<String, McpSupport>()
    val sup = c.optJSONObject("support") ?: JSONObject()
    for (k in sup.keys()) {
        val o = sup.optJSONObject(k) ?: continue
        support[k] = McpSupport(o.optBoolean("mcp", true), o.optString("installCmd"))
    }
    val items = buildList {
        val arr = m.optJSONArray("items") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(MemoryItem(o.optInt("id"), o.optString("text"), o.optString("source"), o.optLong("updatedMs")))
        }
    }.sortedByDescending { it.updatedMs }
    return CapsData(mcp, skills, support, c.optString("skillsDir").ifBlank { "/root/.letoy/skills" },
        m.optBoolean("enabled", true), items)
}

/** 设置首页「能力」大类的摘要（启用数/条数）；拉不到 = null（老 workerd 或还没起来） */
data class CapsSummary(val mcpOn: Int, val skillsOn: Int, val memoryEnabled: Boolean, val memoryCount: Int)

internal fun loadCapsSummary(ctx: Context): CapsSummary? = runCatching {
    val c = JSONObject(UdsClient.get(WorkerDaemon.socketFile(ctx), "/caps"))
    fun countOn(key: String): Int {
        val arr = c.optJSONArray(key) ?: return 0
        return (0 until arr.length()).count { arr.optJSONObject(it)?.optBoolean("enabled", true) == true }
    }
    val mem = c.optJSONObject("memory") ?: JSONObject()
    CapsSummary(countOn("mcp"), countOn("skills"), mem.optBoolean("enabled", true), mem.optInt("count"))
}.getOrNull()

/** 能力页数据仓：/caps + /memory + /workers（适用 Worker 的显示名）一起拉；
 *  增删改走单线程串行队列（同 WorkerRepo：快速连点不并发赛跑，迟到的旧 GET 不覆盖新结果）。 */
internal class CapsRepo(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    var data by mutableStateOf<CapsData?>(null)
        private set
    var workers by mutableStateOf(listOf<WorkerInfo>())
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private val ops = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
    private val gen = AtomicInteger()

    fun load() {
        if (ops.isShutdown) return
        val g = gen.incrementAndGet()
        loading = true
        error = null
        ops.execute {
            val result = runCatching {
                val sock = WorkerDaemon.socketFile(activity)
                val caps = parseCaps(UdsClient.get(sock, "/caps"), UdsClient.get(sock, "/memory"))
                val ws = runCatching { parseWorkers(UdsClient.get(sock, "/workers")) }.getOrDefault(emptyList())
                caps to ws
            }
            main.post {
                if (g != gen.get()) return@post
                loading = false
                result.onSuccess { (c, w) -> data = c; if (w.isNotEmpty()) workers = w }
                    .onFailure { error = it.message ?: it.javaClass.simpleName }
            }
        }
    }

    /** 增删改：method = POST|PATCH|DELETE；onDone(ok, 响应原文) 在主线程回调，成功后自动刷新 */
    fun mutate(method: String, path: String, body: JSONObject?, toastOk: Boolean = false,
        onDone: ((Boolean, String?) -> Unit)? = null) {
        if (ops.isShutdown) return
        ops.execute {
            var raw: String? = null
            val ok = try {
                val sock = WorkerDaemon.socketFile(activity)
                raw = when (method) {
                    "DELETE" -> UdsClient.delete(sock, path)
                    "PATCH" -> UdsClient.patch(sock, path, (body ?: JSONObject()).toString())
                    else -> UdsClient.post(sock, path, (body ?: JSONObject()).toString())
                }
                true
            } catch (e: Exception) {
                main.post { toast(activity.getString(R.string.caps_err_fmt, e.message ?: e.javaClass.simpleName)) }
                false
            }
            main.post {
                if (ok) {
                    if (toastOk) toast(activity.getString(R.string.providers_saved))
                    load()
                }
                onDone?.invoke(ok, raw)
            }
        }
    }

    /** 读 SKILL.md 全文（查看/编辑用）；失败回 null */
    fun skillContent(name: String, onDone: (String?) -> Unit) {
        if (ops.isShutdown) return
        ops.execute {
            val text = runCatching {
                JSONObject(UdsClient.get(WorkerDaemon.socketFile(activity), "/caps/skills/" + enc(name)))
                    .optJSONObject("skill")?.optString("content")
            }.getOrNull()
            main.post { onDone(text) }
        }
    }

    fun close() = ops.shutdown()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    companion object {
        fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}

/** 能力管理页（入口：设置 → 能力 → MCP 服务器 / Skills / 共享记忆），extra mode = mcp|skills|memory */
class CapsActivity : LetoyActivity() {
    private val repo by lazy { CapsRepo(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra("mode")?.takeIf { it in setOf("mcp", "skills", "memory") } ?: "mcp"
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                CapsPage(mode, repo.data, repo.workers.ifEmpty { WorkerInfo.fallback }, repo.loading, repo.error,
                    onRetry = { repo.load() }, onMutate = repo::mutate, onSkillContent = repo::skillContent,
                    onOpenTerminal = ::openTerminal, onBack = ::finish)
            }
        }
        if (!RuntimeService.isRunning()) Toast.makeText(this, getString(R.string.providers_need_runtime), Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        repo.load()
    }

    override fun onDestroy() {
        repo.close()
        super.onDestroy()
    }

    private fun openTerminal(cmd: String) {
        startActivity(Intent(this, TerminalActivity::class.java).putExtra("cmd", cmd))
    }

    companion object {
        fun open(ctx: Context, mode: String) {
            ctx.startActivity(Intent(ctx, CapsActivity::class.java).putExtra("mode", mode))
        }
    }
}
