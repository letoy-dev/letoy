package com.letoy.agent.android.caps

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** 一份材料（工具）的现状。支持安装与引用计数。 */
data class MaterialInfo(
    val id: String, val name: String, val kind: String, val sizeMb: Int, val ok: Boolean,
    val installable: Boolean = false, val usedBy: List<String> = emptyList(),
    val version: String = "", val installing: Boolean = false, val jobId: String? = null,
    val editable: Boolean = false, val uninstallable: Boolean = false)

/** 模块 = 文本（prompt + requires + 权限），不含工具二进制。 */
data class ModuleInfo(
    val id: String, val name: String, val tagline: String, val icon: String,
    val source: String, val editable: Boolean, val enabled: Boolean,
    val requires: List<String>, val permissions: List<String>, val safety: List<String>,
    val prompt: String, val estMinutes: Int, val verify: String = "",
    val globalEnabled: Boolean = false, val sessionIndex: Int = -1, val sessionScoped: Boolean = false,
) {
    val builtin: Boolean get() = source == "builtin"
}

/**
 * 模块库：workerd 的 /modules 是唯一事实源，这里只做缓存与刷新。
 * 写操作后统一 reload()，用 revision 通知 Compose 重绘（和 WorkerPacks 同一套）。
 */
data class MissingMaterial(val id: String, val name: String, val sizeMb: Int, val installable: Boolean)

/** 启用闸门的结果：材料缺失 / verify 失败都会带原因 */
data class EnableCheck(val ok: Boolean, val error: String? = null,
                      val missing: List<MissingMaterial> = emptyList(), val output: String = "")

data class GenProvider(val id: String, val name: String, val worker: String, val model: String, val active: Boolean)

data class InstallJob(val material: String, val jobId: String, val state: String, val log: String)

object ModulesRepo {
    var modules by mutableStateOf<List<ModuleInfo>>(emptyList()); private set
    var materials by mutableStateOf<List<MaterialInfo>>(emptyList()); private set
    var loaded by mutableStateOf(false); private set
    var loadError by mutableStateOf<String?>(null); private set
    var revision by mutableStateOf(0); private set

    private val io = Executors.newSingleThreadExecutor()
    // 长时间安装/轮询不能占住 io：否则详情页的 install-state 查询会排在后面
    private val jobIo = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private fun sock(ctx: Context) = WorkerDaemon.socketFile(ctx)

    fun reload(ctx: Context, sessionId: String? = null, then: ((String?) -> Unit)? = null) {
        val app = ctx.applicationContext
        io.execute {
            var err: String? = null
            try {
                val path = if (sessionId.isNullOrBlank()) "/modules" else "/modules?session=$sessionId"
                // 材料状态检查是同步 execFileSync，apt 任务在跑时 /modules 可能 >3s；
                // 用默认 3s 超时会静默失败，UI 就一直是旧快照（安装按钮不消失）。
                val o = JSONObject(UdsClient.get(sock(app), path, 15000))
                val ms = o.optJSONArray("modules") ?: JSONArray()
                val mats = o.optJSONArray("materials") ?: JSONArray()
                val parsed = ArrayList<ModuleInfo>(ms.length())
                for (i in 0 until ms.length()) {
                    val j = ms.optJSONObject(i) ?: continue
                    parsed += ModuleInfo(
                        id = j.optString("id"), name = j.optString("name"),
                        tagline = j.optString("tagline"), icon = j.optString("icon"),
                        source = j.optString("source", "builtin"),
                        editable = j.optBoolean("editable"), enabled = j.optBoolean("enabled"),
                        requires = j.optJSONArray("requires").strings(),
                        permissions = j.optJSONArray("permissions").strings(),
                        safety = j.optJSONArray("safety").strings(),
                        prompt = j.optString("prompt"), estMinutes = j.optInt("estMinutes"),
                        verify = j.optString("verify"),
                        globalEnabled = j.optBoolean("globalEnabled", j.optBoolean("enabled")),
                        sessionIndex = j.optInt("sessionIndex", -1),
                        sessionScoped = j.optBoolean("sessionScoped"))
                }
                val parsedMats = ArrayList<MaterialInfo>(mats.length())
                for (i in 0 until mats.length()) {
                    val j = mats.optJSONObject(i) ?: continue
                    parsedMats += MaterialInfo(j.optString("id"), j.optString("name"),
                        j.optString("kind"), j.optInt("sizeMb"), j.optBoolean("ok"),
                        j.optBoolean("installable"), j.optJSONArray("usedBy").strings(),
                        j.optString("version"), j.optBoolean("installing"),
                        j.optString("jobId").takeIf { it.isNotBlank() }, j.optBoolean("editable"),
                        j.optBoolean("uninstallable"))
                }
                main.post {
                    modules = parsed; materials = parsedMats; loaded = true; loadError = null
                    revision++; then?.invoke(null)
                }
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
                runCatching {
                    java.io.File(app.filesDir, "state/module-reload.log").appendText(
                        "${java.util.Date()} reload failed: $err\n")
                }
                main.post { loadError = err; revision++; then?.invoke(err) }
            }
        }
    }

    /** 挂起版 reload：chips 在 workerd 刚起来时重试几次 */
    suspend fun reloadSuspend(ctx: Context, sessionId: String? = null): String? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            reload(ctx, sessionId) { err -> cont.resumeWith(Result.success(err)) }
        }

    fun create(ctx: Context, name: String, tagline: String, prompt: String,
               requires: List<String>, permissions: List<String>, verify: String = "",
               done: (String?) -> Unit) {
        write(ctx, "POST", "/modules", JSONObject().apply {
            put("name", name); put("tagline", tagline); put("prompt", prompt)
            put("requires", JSONArray(requires)); put("permissions", JSONArray(permissions))
            put("verify", verify)
        }, done)
    }

    fun update(ctx: Context, id: String, name: String, tagline: String, prompt: String,
               requires: List<String>, permissions: List<String>, verify: String = "",
               done: (String?) -> Unit) {
        write(ctx, "PATCH", "/modules/$id", JSONObject().apply {
            put("name", name); put("tagline", tagline); put("prompt", prompt)
            put("requires", JSONArray(requires)); put("permissions", JSONArray(permissions))
            put("verify", verify)
        }, done)
    }

    /** 装材料：起任务后轮询，onUpdate(state, log)；done 回调错误（null=成功） */
    fun installMaterial(ctx: Context, id: String,
                        onUpdate: (String, String) -> Unit, done: (String?) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            try {
                val o = JSONObject(UdsClient.post(sock(app), "/modules/materials/$id/install", "{}"))
                if (o.has("error")) { main.post { done(o.optString("error")) }; return@execute }
                val job = o.optString("jobId")
                while (true) {
                    Thread.sleep(900)
                    val s = JSONObject(UdsClient.get(sock(app), "/modules/materials/jobs/$job", 15000))
                    val st = s.optString("state")
                    val log = s.optString("log")
                    main.post { onUpdate(st, log) }
                    if (st != "running") {
                        reload(app)
                        main.post { done(if (st == "done") null else log.takeLast(160).ifBlank { st }) }
                        return@execute
                    }
                }
            } catch (e: Exception) {
                main.post { done(e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun remove(ctx: Context, id: String, done: (String?) -> Unit) =
        write(ctx, "DELETE", "/modules/$id", null, done)

    fun setEnabled(ctx: Context, id: String, enabled: Boolean, sessionId: String? = null,
                   done: ((String?) -> Unit)? = null) {
        // 先本地翻转，失败由 reload 纠正（开关手感不卡）
        modules = modules.map { if (it.id == id) it.copy(enabled = enabled) else it }
        val body = JSONObject().put("enabled", enabled)
        if (!sessionId.isNullOrBlank()) body.put("session", sessionId)
        // 会话级开关必须按会话重拉，否则会用全局状态覆盖，胶囊闪一下又回来；失败也要 reload 回滚乐观状态
        write(ctx, "POST", "/modules/$id/enable", body, { done?.invoke(it) },
            reloadSession = sessionId, reloadOnError = true)
    }

    /** 重新挂上一个已在跑的材料安装任务（退出页面再进来时用） */
    fun watchJob(ctx: Context, jobId: String, onUpdate: (String, String) -> Unit, done: (String?) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            try {
                while (true) {
                    Thread.sleep(900)
                    val s = JSONObject(UdsClient.get(sock(app), "/modules/materials/jobs/$jobId"))
                    val st = s.optString("state")
                    val log = s.optString("log")
                    main.post { onUpdate(st, log) }
                    if (st != "running") {
                        reload(app)
                        main.post { done(if (st == "done") null else log.takeLast(160).ifBlank { st }) }
                        return@execute
                    }
                }
            } catch (e: Exception) {
                main.post { done(e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun createMaterial(ctx: Context, name: String, install: String, check: String, uninstall: String,
                       env: Map<String, String> = emptyMap(), dir: String = "", done: (String?) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            var err: String? = null
            try {
                val envObj = JSONObject().apply { env.forEach { (k, v) -> put(k, v) } }
                val body = JSONObject().put("name", name).put("install", install)
                    .put("check", check).put("uninstall", uninstall).put("env", envObj)
                    .put("dir", dir)
                UdsClient.post(sock(app), "/modules/materials", body.toString())
            } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
            reload(app) { done(err ?: it) }
        }
    }

    /** 轻量查询：当前/最近一次材料安装任务（不触发材料检查），返回 materialId → job */
    suspend fun installJobs(ctx: Context): Map<String, InstallJob>? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val app = ctx.applicationContext
            io.execute {
                val out = try {
                    val o = JSONObject(UdsClient.get(sock(app), "/modules/install-state", 8000))
                    val arr = o.optJSONArray("jobs") ?: JSONArray()
                    val m = HashMap<String, InstallJob>()
                    for (i in 0 until arr.length()) {
                        val j = arr.optJSONObject(i) ?: continue
                        m[j.optString("material")] = InstallJob(j.optString("material"),
                            j.optString("jobId"), j.optString("state"), j.optString("log"))
                    }
                    m
                } catch (e: Exception) { null }
                main.post { cont.resumeWith(Result.success(out)) }
            }
        }

    fun enableChecked(ctx: Context, id: String, enabled: Boolean, sessionId: String? = null,
                      done: (EnableCheck) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            val res = try {
                val body = JSONObject().put("enabled", enabled)
                if (!sessionId.isNullOrBlank()) body.put("session", sessionId)
                // 服务端 enable 会同步跑材料检查 + verify，最多约 25s
                val o = JSONObject(UdsClient.post(sock(app), "/modules/$id/enable", body.toString(), 30000))
                if (o.has("gate")) {
                    val miss = ArrayList<MissingMaterial>()
                    o.optJSONArray("materials")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val j = arr.optJSONObject(i) ?: continue
                            miss += MissingMaterial(j.optString("id"), j.optString("name"),
                                j.optInt("sizeMb"), j.optBoolean("installable"))
                        }
                    }
                    EnableCheck(false, o.optString("gate"), miss, o.optString("output"))
                } else EnableCheck(true)
            } catch (e: Exception) {
                EnableCheck(false, e.message ?: e.javaClass.simpleName)
            }
            reload(app)
            main.post { done(res) }
        }
    }

    /** 一句话生成模块/材料：done(id, name, err) */
    var genProviders by mutableStateOf<List<GenProvider>>(emptyList()); private set
    var genWorkers by mutableStateOf<List<String>>(emptyList()); private set

    fun loadGenOptions(ctx: Context, done: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        io.execute {
            try {
                val ws = JSONObject(UdsClient.get(sock(app), "/workers"))
                val arr = ws.optJSONArray("workers") ?: JSONArray()
                val list = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val j = arr.optJSONObject(i) ?: continue
                    if (j.optJSONObject("auth")?.optString("state") == "cli_missing") continue
                    j.optString("id").takeIf { it.isNotBlank() }?.let { list += it }
                }
                val ps = JSONObject(UdsClient.get(sock(app), "/providers"))
                val parr = ps.optJSONArray("providers") ?: JSONArray()
                val plist = ArrayList<GenProvider>()
                for (i in 0 until parr.length()) {
                    val j = parr.optJSONObject(i) ?: continue
                    plist += GenProvider(j.optString("id"), j.optString("name"),
                        j.optString("worker"), j.optString("model"), j.optBoolean("active"))
                }
                main.post { genWorkers = list; genProviders = plist; done?.invoke() }
            } catch (e: Exception) {
                main.post { done?.invoke() }
            }
        }
    }

    fun generate(ctx: Context, kind: String, prompt: String, worker: String, providerId: String?,
                 done: (String?, String?, String?) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            var id: String? = null; var name: String? = null; var err: String? = null
            try {
                val o = JSONObject(UdsClient.post(sock(app), "/modules/generate",
                    JSONObject().put("kind", kind).put("prompt", prompt).put("worker", worker)
                        .apply { if (!providerId.isNullOrBlank()) put("providerId", providerId) }
                        .toString(), 120000))
                val obj = o.optJSONObject("module") ?: o.optJSONObject("material")
                id = obj?.optString("id"); name = obj?.optString("name")
            } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
            // 等重拉完成再回调，避免调用方 find 不到新模块（生成后打不开详情）
            reload(app) { rerr -> main.post { done(id, name, err ?: rerr) } }
        }
    }

    /** 只生成不落库（给自定义材料表单预填） */
    fun generateDraft(ctx: Context, kind: String, prompt: String, worker: String, providerId: String?,
                      done: (JSONObject?, String?) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            var obj: JSONObject? = null; var err: String? = null
            try {
                val o = JSONObject(UdsClient.post(sock(app), "/modules/generate",
                    JSONObject().put("kind", kind).put("prompt", prompt).put("worker", worker)
                        .put("draft", true)
                        .apply { if (!providerId.isNullOrBlank()) put("providerId", providerId) }
                        .toString(), 120000))
                obj = o.optJSONObject("draft")
            } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
            main.post { done(obj, err) }
        }
    }

    fun uninstallMaterial(ctx: Context, id: String, done: (String?) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            var err: String? = null
            try {
                // 卸载脚本服务端超时 120s，客户端不能再用默认 5s
                UdsClient.post(sock(app), "/modules/materials/$id/uninstall", "{}", 130000)
            } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
            reload(app) { done(err ?: it) }
        }
    }

    /** 跑模块自检：done(ok, 输出尾巴) */
    fun verifyModule(ctx: Context, id: String, done: (Boolean, String) -> Unit) {
        val app = ctx.applicationContext
        jobIo.execute {
            try {
                val o = JSONObject(UdsClient.post(sock(app), "/modules/$id/verify", "{}", 25000))
                main.post { done(o.optBoolean("ok"), o.optString("output")) }
            } catch (e: Exception) {
                main.post { done(false, e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun write(ctx: Context, method: String, path: String, body: JSONObject?, done: (String?) -> Unit,
                      reloadSession: String? = null, reloadOnError: Boolean = false) {
        val app = ctx.applicationContext
        io.execute {
            var err: String? = null
            try {
                val sock = sock(app)
                val payload = body?.toString() ?: ""
                when (method) {
                    "POST" -> UdsClient.post(sock, path, payload)
                    "PATCH" -> UdsClient.patch(sock, path, payload)
                    "DELETE" -> UdsClient.delete(sock, path)
                }
                reload(app, reloadSession) { done(it) }
                return@execute
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
            if (reloadOnError) reload(app, reloadSession)
            main.post { done(err) }
        }
    }
}

private fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) optString(i).takeIf { it.isNotBlank() }?.let { out += it }
    return out
}
