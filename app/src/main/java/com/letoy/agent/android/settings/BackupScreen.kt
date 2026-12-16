package com.letoy.agent.android.settings

import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.core.util.InboxTransfer
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.core.prefs.WorkerPrefs
import com.letoy.agent.android.ui.*
import com.letoy.agent.android.ui.theme.LetoyTheme
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import com.letoy.agent.android.BuildConfig
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R

@Composable
internal fun BackupScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var sessions by remember { mutableStateOf<List<BSession>>(emptyList()) }
    var loadingList by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<ImportPreview?>(null) }
    var pendingSaf by remember { mutableStateOf<File?>(null) }
    var workers by remember { mutableStateOf<List<String>>(emptyList()) }
    // 逐会话映射：key = manifest 里的会话序号
    var maps by remember { mutableStateOf<Map<Int, MapCfg>>(emptyMap()) }
    var showMap by remember { mutableStateOf(false) }

    fun loadSessions() {
        loadingList = true
        loadError = null
        Thread {
            val res = runCatching {
                val o = JSONObject(UdsClient.get(WorkerDaemon.socketFile(ctx), "/sessions?limit=500", 8000))
                val a = o.optJSONArray("sessions") ?: JSONArray()
                (0 until a.length()).mapNotNull { i ->
                    val j = a.optJSONObject(i) ?: return@mapNotNull null
                    BSession(j.optString("id"), j.optString("title"), j.optString("worker"),
                        j.optLong("updatedMs"), j.optInt("messages"), j.optString("cwd").takeIf { it.isNotBlank() })
                }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                loadingList = false
                res.onSuccess { list ->
                    sessions = list
                    selected = selected.filter { id -> list.any { it.id == id } }.toSet()
                }.onFailure { e ->
                    loadError = e.message ?: e.javaClass.simpleName
                }
            }
        }.start()
    }

    LaunchedEffect(Unit) {
        loadSessions()
        Thread {
            val ws = runCatching {
                val o = JSONObject(UdsClient.get(WorkerDaemon.socketFile(ctx), "/workers", 5000))
                val a = o.optJSONArray("workers") ?: JSONArray()
                (0 until a.length()).mapNotNull { i ->
                    val w = a.optJSONObject(i) ?: return@mapNotNull null
                    if (w.optJSONObject("auth")?.optString("state") == "cli_missing") null else w.optString("id")
                }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
            android.os.Handler(android.os.Looper.getMainLooper()).post { workers = ws }
        }.start()
    }

    val saveDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val src = pendingSaf; pendingSaf = null
        if (src == null) { busy = false; return@rememberLauncherForActivityResult }
        if (uri == null) { src.delete(); busy = false; return@rememberLauncherForActivityResult }
        Thread {
            val r = runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                } ?: error(ctx.getString(R.string.backup_err_open_dest))
            }
            src.delete() // SAF 选完路径，临时包已拷走
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                busy = false
                r.onSuccess { statusIsError = false; status = ctx.getString(R.string.backup_exported_fmt, src.name) }
                    .onFailure { statusIsError = true; status = ctx.getString(R.string.backup_export_failed_fmt, it.message ?: it.javaClass.simpleName) }
            }
        }.start()
    }
    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; statusIsError = false; status = ctx.getString(R.string.backup_reading)
        Thread {
            var tmp: File? = null
            val r = runCatching {
                val f = File(ctx.cacheDir, "import-${System.currentTimeMillis()}.letoychat")
                tmp = f
                // 压缩包体积单独算，别把解压预算吃光（否则 256MB 包读完 manifest 就超限）
                val zipBudget = ImportBudget(ctx, MAX_IMPORT_ZIP)
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    f.outputStream().use { out -> input.copyLimited(ctx, out, MAX_IMPORT_ZIP, zipBudget) }
                } ?: error(ctx.getString(R.string.backup_err_open_file))
                if (f.length() == 0L) error(ctx.getString(R.string.backup_err_empty_file))
                val budget = ImportBudget(ctx, MAX_IMPORT_TOTAL)
                ZipFile(f).use { zip ->
                    val mf = zip.getEntry("manifest.json") ?: error(ctx.getString(R.string.backup_err_no_manifest))
                    val manifest = JSONObject(zip.textLimited(ctx, mf, MAX_MANIFEST, budget))
                    val arr = manifest.optJSONArray("sessions") ?: error(ctx.getString(R.string.backup_err_no_sessions))
                    ImportPreview(f, manifest, arr)
                }
            }
            if (r.isFailure) tmp?.delete()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                busy = false
                r.onSuccess { preview = it; status = ""; statusIsError = false }
                    .onFailure { statusIsError = true; status = ctx.getString(R.string.backup_read_failed_fmt, it.message ?: it.javaClass.simpleName) }
            }
        }.start()
    }

    fun doExport() {
        if (selected.isEmpty()) { statusIsError = false; status = ctx.getString(R.string.backup_select_first); return }
        busy = true; statusIsError = false; status = ctx.getString(R.string.backup_packing)
        Thread {
            var outFile: File? = null
            val r = runCatching {
                val sock = WorkerDaemon.socketFile(ctx)
                val prov = JSONObject(UdsClient.get(sock, "/providers", 5000))
                val active = HashMap<String, JSONObject>()
                val pa = prov.optJSONArray("providers") ?: JSONArray()
                for (i in 0 until pa.length()) {
                    val p = pa.optJSONObject(i) ?: continue
                    if (p.optBoolean("active")) active[p.optString("worker")] = p
                }
                val out = File(ctx.cacheDir, "letoy-chat-${System.currentTimeMillis()}.letoychat")
                outFile = out
                ZipOutputStream(BufferedOutputStream(out.outputStream())).use { zos ->
                    val manifest = JSONObject().apply {
                        put("schema", 1); put("app", BuildConfig.VERSION_NAME)
                        put("exportedAt", System.currentTimeMillis()); put("sessions", JSONArray())
                    }
                    val sarr = manifest.getJSONArray("sessions")
                    val ids = selected.toList()
                    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                    for ((idx, id) in ids.withIndex()) {
                        mainHandler.post { status = ctx.getString(R.string.backup_packing_progress_fmt, idx + 1, ids.size) }
                        val d = JSONObject(UdsClient.get(sock, "/sessions/$id", 30000))
                        val s = d.optJSONObject("session") ?: continue
                        val msgs = d.optJSONArray("messages") ?: JSONArray()
                        val sid = s.optString("id")
                        val worker = s.optString("worker")
                        val mods = runCatching {
                            val mo = JSONObject(UdsClient.get(sock, "/modules?session=$sid", 8000))
                            val ma = mo.optJSONArray("modules") ?: JSONArray()
                            (0 until ma.length()).mapNotNull { i ->
                                val m = ma.optJSONObject(i) ?: return@mapNotNull null
                                m.optString("id").takeIf { m.optBoolean("enabled") }
                            }
                        }.getOrDefault(emptyList())
                        val p = active[worker]
                        val meta = JSONObject().apply {
                            put("id", sid); put("title", s.optString("title")); put("worker", worker)
                            put("cwd", s.optString("cwd")); put("createdMs", s.optLong("createdMs"))
                            put("updatedMs", s.optLong("updatedMs")); put("modules", JSONArray(mods))
                            put("messages", "sessions/$sid.jsonl"); put("messageCount", msgs.length())
                            p?.let {
                                put("provider", JSONObject().apply {
                                    put("name", it.optString("name")); put("model", it.optString("model"))
                                    put("effort", it.optString("effort"))
                                })
                            }
                        }
                        val assets = JSONArray()
                        val assetFiles = ArrayList<Pair<String, File>>()
                        val assetNames = HashSet<String>()
                        val lines = StringBuilder()
                        for (i in 0 until msgs.length()) {
                            val m = msgs.optJSONObject(i) ?: continue
                            val imgs = m.optJSONArray("images")
                            if (imgs != null) for (k in 0 until imgs.length()) {
                                val name = imgs.optString(k).substringAfterLast('/')
                                val f = File(File(ctx.filesDir, "media"), name)
                                if (f.isFile && assetNames.add(name)) {
                                    assets.put(name); assetFiles += name to f
                                }
                            }
                            lines.append(m.toString()).append('\n')
                        }
                        // 先把 jsonl 写完整，再写图片：putNextEntry 会切走当前条目
                        zos.putNextEntry(ZipEntry("sessions/$sid.jsonl"))
                        zos.write(lines.toString().toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                        for ((name, f) in assetFiles) {
                            zos.putNextEntry(ZipEntry("assets/$sid/$name"))
                            f.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                        meta.put("assets", assets); sarr.put(meta)
                    }
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write(manifest.toString(1).toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                out
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                r.onSuccess { f ->
                    // MediaStore 复制可能几十 MB，不能在主线程做；复制结束后再释放 busy 防止并发导出
                    Thread {
                        val ex = runCatching { InboxTransfer.exportFile(ctx, f) }
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            ex.onSuccess { res ->
                                when (res) {
                                    is InboxTransfer.ExportResult.Saved -> { busy = false; f.delete(); statusIsError = false; status = ctx.getString(R.string.backup_exported_fmt, res.displayName) }
                                    // SAF 保持 busy=true 直到 CreateDocument 拷贝结束，避免并发操作
                                    is InboxTransfer.ExportResult.NeedSaf -> { pendingSaf = res.src; saveDoc.launch(f.name) }
                                }
                            }.onFailure { busy = false; f.delete(); statusIsError = true; status = ctx.getString(R.string.backup_export_failed_fmt, it.message ?: it.javaClass.simpleName) }
                        }
                    }.start()
                }.onFailure {
                    outFile?.delete()
                    busy = false
                    statusIsError = true
                    status = ctx.getString(R.string.backup_export_failed_fmt, it.message ?: it.javaClass.simpleName)
                }
            }
        }.start()
    }

    fun doImport(p: ImportPreview) {
        busy = true; statusIsError = false; status = ctx.getString(R.string.backup_importing)
        Thread {
            val createdMedia = ArrayList<File>()
            val r = runCatching {
                val sock = WorkerDaemon.socketFile(ctx)
                val mediaDir = File(ctx.filesDir, "media").apply { mkdirs() }
                val payload = JSONArray()
                val modulesByIndex = ArrayList<List<String>>()
                val budget = ImportBudget(ctx, MAX_IMPORT_TOTAL)
                var serverAccepted = false
                try {
                    ZipFile(p.zip).use { zip ->
                        for (i in 0 until p.sessions.length()) {
                            val meta = p.sessions.optJSONObject(i) ?: continue
                            val sid = meta.optString("id")
                            val sidPath = sid.takeIf { SAFE_SESSION_ID.matches(it) }
                            val cfg = maps[i]
                            val w = cfg?.worker?.takeIf { it.isNotBlank() }
                                ?: meta.optString("worker").takeIf { it.isNotBlank() }
                                ?: WorkerPrefs.get(ctx)
                            // 路径要绝对；存在性由 workerd 再校验，不存在回退主目录
                            val cwdRaw = cfg?.cwd?.trim()?.ifBlank { meta.optString("cwd") } ?: meta.optString("cwd")
                            val cwd = cwdRaw.takeIf { it.startsWith("/") && !it.contains('\u0000') }
                            val declared = meta.optString("messages")
                            val entry = declared
                                .takeIf { it.startsWith("sessions/") && it.endsWith(".jsonl") && !it.contains("..") }
                                ?.let { zip.getEntry(it) }
                                ?: sidPath?.let { zip.getEntry("sessions/$it.jsonl") }
                            val lines = entry?.let { zip.textLimited(ctx, it, MAX_SESSION_JSONL, budget) }
                                ?.lineSequence()?.filter { it.isNotBlank() } ?: emptySequence()
                            val msgs = JSONArray()
                            for (line in lines) {
                                val m = runCatching { JSONObject(line) }.getOrNull() ?: continue
                                val imgs = m.optJSONArray("images")
                                val kept = JSONArray()
                                if (imgs != null) for (k in 0 until imgs.length()) {
                                    if (kept.length() >= MAX_IMPORT_IMAGES) break
                                    val name = imgs.optString(k).substringAfterLast('/')
                                    if (name == "." || name == ".." || !SAFE_ASSET_NAME.matches(name)) continue
                                    val ae = sidPath?.let { zip.getEntry("assets/$it/$name") } ?: continue
                                    if (ae.size > MAX_IMPORT_IMAGE) continue
                                    val newName = UUID.randomUUID().toString().take(8) + "-" + name
                                    val dest = File(mediaDir, newName)
                                    zip.getInputStream(ae).use { input ->
                                        dest.outputStream().use { input.copyLimited(ctx, it, MAX_IMPORT_IMAGE, budget) }
                                    }
                                    createdMedia += dest
                                    kept.put("/media/$newName")
                                }
                                // 对不上资产的图片直接丢，连 media 旧字段一起清掉；别把导出机的
                                // 任意 guest 路径原样带进来
                                m.remove("images"); m.remove("media")
                                if (kept.length() > 0) m.put("images", kept)
                                msgs.put(m)
                            }
                            payload.put(JSONObject().apply {
                                put("worker", w)
                                put("title", meta.optString("title"))
                                put("cwd", if (cwd == null) JSONObject.NULL else cwd)
                                put("createdMs", meta.optLong("createdMs")); put("updatedMs", meta.optLong("updatedMs"))
                                put("messages", msgs)
                            })
                            // 只收合法 id；非法 id 不再拼进 URL 打 workerd
                            modulesByIndex += meta.optJSONArray("modules")?.let { a ->
                                (0 until a.length()).map { a.optString(it) }.filter { MODULE_ID_RE.matches(it) }
                            } ?: emptyList()
                        }
                    }
                    val res = JSONObject(UdsClient.post(sock, "/sessions/import",
                        JSONObject().put("sessions", payload).toString(), 60000))
                    serverAccepted = true // 会话已落库，媒体文件不能再删
                    val created = res.optJSONArray("sessions") ?: JSONArray()
                    // 后端可能跳过未知 Worker 的会话；用 mapping 把「原序号 → 新会话 id」对上
                    val mapping = res.optJSONArray("mapping")
                    if (mapping != null) {
                        for (i in 0 until mapping.length()) {
                            val m = mapping.optJSONObject(i) ?: continue
                            val idx = m.optInt("index", -1)
                            val nid = m.optString("id")
                            if (nid.isBlank()) continue
                            for (mid in modulesByIndex.getOrElse(idx) { emptyList() }) {
                                runCatching {
                                    UdsClient.post(sock, "/modules/${UdsClient.safeSegment(mid)}/enable",
                                        JSONObject().put("enabled", true).put("session", nid).toString(), 8000)
                                }
                            }
                        }
                    } else if (created.length() == payload.length()) {
                        // 老 workerd 没有 mapping：只有数量对得上才能按顺序兜底；
                        // 有会话被跳过时宁可整体不恢复模块，也不能把模块挂到别的会话
                        for (i in 0 until created.length()) {
                            val nid = created.optJSONObject(i)?.optString("id") ?: continue
                            for (mid in modulesByIndex.getOrElse(i) { emptyList() }) {
                                runCatching {
                                    UdsClient.post(sock, "/modules/${UdsClient.safeSegment(mid)}/enable",
                                        JSONObject().put("enabled", true).put("session", nid).toString(), 8000)
                                }
                            }
                        }
                    }
                    p.zip.delete()
                    created.length() to (res.optJSONArray("skipped")?.length() ?: 0)
                } catch (e: Exception) {
                    if (!serverAccepted) createdMedia.forEach { it.delete() } // 半截图片不留在 media 里
                    throw e
                }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                busy = false
                r.onSuccess { (n, skipped) ->
                    preview = null; showMap = false
                    statusIsError = false
                    status = if (skipped > 0) ctx.getString(R.string.backup_imported_skipped_fmt, n, skipped)
                        else ctx.getString(R.string.backup_imported_fmt, n)
                    maps = emptyMap(); loadSessions()
                }.onFailure {
                    statusIsError = true
                    status = ctx.getString(R.string.backup_import_failed_fmt, it.message ?: it.javaClass.simpleName)
                }
            }
        }.start()
    }

    androidx.activity.compose.BackHandler(enabled = busy) { /* 打包/导入期间禁止误退出 */ }
    val allSelected = sessions.isNotEmpty() && selected.size == sessions.size
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 24.dp).navigationBarsPadding()) {
            Text(stringResource(R.string.backup_intro),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LetoyActionButton(stringResource(R.string.backup_export_selected), enabled = !busy && selected.isNotEmpty(), busy = busy, onClick = { doExport() })
                LetoyTextButton(enabled = !busy,
                    onClick = { openDoc.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }) {
                    Text(stringResource(R.string.backup_import))
                }
                LetoyTextButton(enabled = !busy && sessions.isNotEmpty(), onClick = {
                    selected = if (allSelected) emptySet() else sessions.map { it.id }.toSet()
                }) { Text(stringResource(if (allSelected) R.string.backup_unselect_all else R.string.backup_select_all)) }
            }
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall,
                color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(12.dp))
            SettingsCard(padded = false) {
                if (loadingList) {
                    Text(stringResource(R.string.backup_loading), modifier = Modifier.padding(20.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (loadError != null && sessions.isEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.backup_load_failed_fmt, loadError!!), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        LetoyTextButton(onClick = { loadSessions() }) { Text(stringResource(R.string.backup_retry)) }
                    }
                } else if (sessions.isEmpty()) {
                    Text(stringResource(R.string.backup_empty), modifier = Modifier.padding(20.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else sessions.forEachIndexed { idx, s ->
                    val checked = s.id in selected
                    val toggle = { on: Boolean -> selected = if (on) selected + s.id else selected - s.id }
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { toggle(!checked) }
                        .padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, enabled = !busy, onCheckedChange = toggle)
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(s.title.ifBlank { stringResource(R.string.backup_untitled) }, style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1)
                            Text(stringResource(R.string.backup_row_meta_fmt, s.worker, s.count,
                                    if (s.cwd.isNullOrBlank()) stringResource(R.string.backup_home_dir) else s.cwd),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline, maxLines = 1)
                        }
                    }
                    if (idx != sessions.lastIndex) SettingsDivider(start = 56)
                }
            }
        }
        SettingsHeader(stringResource(R.string.backup_title), { if (!busy) onBack() })
    }

    preview?.takeIf { !showMap }?.let { p ->
        // 预览被关掉/页面退出时清临时包，避免 cacheDir 里堆 .letoychat
        val n = p.sessions.length()
        val mods = modulesToRestore(p)
        LetoyDialog(onDismissRequest = { if (!busy) preview = null },
            title = { Text(stringResource(R.string.backup_preview_title_fmt, n)) },
            text = {
                Column {
                    Text(stringResource(R.string.backup_preview_desc), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    for (i in 0 until minOf(n, 5)) {
                        val m = p.sessions.optJSONObject(i) ?: continue
                        Text("· ${m.optString("title").ifBlank { stringResource(R.string.backup_untitled_short) }} (${m.optString("worker")})",
                            style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                    if (n > 5) Text(stringResource(R.string.backup_preview_more_fmt, n - 5), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    if (mods.isEmpty()) {
                        Text(stringResource(R.string.backup_preview_no_modules), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline)
                    } else {
                        Text(stringResource(R.string.backup_preview_modules_fmt, mods.joinToString(", ")), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.backup_preview_modules_note),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.backup_preview_fallback_note), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline)
                }
            },
            confirmButton = { LetoyTextButton(enabled = !busy, onClick = {
                val init = HashMap<Int, MapCfg>()
                for (i in 0 until p.sessions.length()) {
                    val meta = p.sessions.optJSONObject(i) ?: continue
                    init[i] = MapCfg(meta.optString("cwd"), null)
                }
                maps = init; showMap = true
            }) { Text(stringResource(R.string.backup_next)) } },
            dismissButton = { LetoyTextButton(enabled = !busy, onClick = { preview = null }) { Text(stringResource(android.R.string.cancel)) } })
    }

    preview?.let { p ->
        DisposableEffect(p) { onDispose { p.zip.delete() } }
    }

    if (showMap && preview != null) {
        val p = preview!!
        LetoyDialog(onDismissRequest = { if (!busy) showMap = false },
            title = { Text(stringResource(R.string.backup_map_title)) },
            text = {
                Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.backup_map_desc),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    for (i in 0 until p.sessions.length()) {
                        val meta = p.sessions.optJSONObject(i) ?: continue
                        val cfg = maps[i] ?: MapCfg(meta.optString("cwd"), null)
                        val origWorker = meta.optString("worker")
                        Spacer(Modifier.height(10.dp))
                        Text(meta.optString("title").ifBlank { stringResource(R.string.backup_untitled) },
                            style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        Text(stringResource(R.string.backup_map_orig_fmt,
                                meta.optString("cwd").ifBlank { stringResource(R.string.backup_home_dir) }, origWorker),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline,
                            maxLines = 1)
                        LetoyField(cfg.cwd, { v -> maps = maps + (i to cfg.copy(cwd = v)) },
                            label = stringResource(R.string.backup_map_cwd_label), singleLine = true)
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            LetoyChip(selected = cfg.worker == null, onClick = {
                                maps = maps + (i to cfg.copy(worker = null))
                            }, label = { Text(stringResource(R.string.backup_map_orig_worker_fmt, origWorker)) })
                            workers.forEach { w ->
                                LetoyChip(selected = cfg.worker == w, onClick = {
                                    maps = maps + (i to cfg.copy(worker = w))
                                }, label = { Text(w) })
                            }
                        }
                        SettingsDivider(start = 0)
                    }
                    if (busy) Text(stringResource(R.string.backup_importing), style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp))
                    else if (statusIsError && status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
                }
            },
            confirmButton = { LetoyTextButton(enabled = !busy, onClick = { doImport(p) }) { Text(stringResource(R.string.backup_start_import)) } },
            dismissButton = { LetoyTextButton(enabled = !busy, onClick = { showMap = false }) { Text(stringResource(android.R.string.cancel)) } })
    }
}
