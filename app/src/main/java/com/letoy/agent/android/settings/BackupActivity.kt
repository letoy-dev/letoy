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

/** 会话导出/导入：.letoychat = ZIP(manifest.json + sessions/<id>.jsonl + assets/) */
class BackupActivity : LetoyActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                Surface(color = MaterialTheme.colorScheme.background) { BackupScreen(::finish) }
            }
        }
    }
}

internal data class BSession(val id: String, val title: String, val worker: String,
                            val updatedMs: Long, val count: Int, val cwd: String?)

internal data class MapCfg(val cwd: String, val worker: String?)

internal data class ImportPreview(val zip: File, val manifest: JSONObject, val sessions: JSONArray)

// 导入限额：压缩包、单文件、总解压量都设上限，防 zip bomb / OOM。
internal const val MAX_IMPORT_ZIP = 256L * 1024 * 1024
internal const val MAX_MANIFEST = 8L * 1024 * 1024
internal const val MAX_SESSION_JSONL = 32L * 1024 * 1024
internal const val MAX_IMPORT_IMAGE = 20L * 1024 * 1024
internal const val MAX_IMPORT_TOTAL = 256L * 1024 * 1024
internal const val MAX_IMPORT_IMAGES = 9
internal val MODULE_ID_RE = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
internal val SAFE_ASSET_NAME = Regex("^[A-Za-z0-9._+-]{1,200}$")
internal val SAFE_SESSION_ID = Regex("^[A-Za-z0-9._-]{1,64}$")

/** 解压/复制总预算；超了直接让整次导入失败，不落半截数据。 */
internal class ImportBudget(private val ctx: android.content.Context, private var left: Long) {
    fun spend(n: Long) {
        left -= n
        if (left < 0) throw IOException(ctx.getString(R.string.backup_err_total_limit_fmt, MAX_IMPORT_TOTAL / 1024 / 1024))
    }
}

internal fun InputStream.copyLimited(ctx: android.content.Context, out: OutputStream, max: Long, budget: ImportBudget): Long {
    val buf = ByteArray(1 shl 16)
    var total = 0L
    while (true) {
        val n = read(buf)
        if (n < 0) break
        total += n
        if (total > max) throw IOException(ctx.getString(R.string.backup_err_file_limit_fmt, max / 1024 / 1024))
        budget.spend(n.toLong())
        out.write(buf, 0, n)
    }
    return total
}

internal fun ZipFile.textLimited(ctx: android.content.Context, entry: ZipEntry, max: Long, budget: ImportBudget): String {
    if (entry.size > max) throw IOException(ctx.getString(R.string.backup_err_entry_limit_fmt, entry.name, max / 1024 / 1024))
    val out = ByteArrayOutputStream()
    getInputStream(entry).use { it.copyLimited(ctx, out, max, budget) }
    return out.toString(Charsets.UTF_8.name())
}

/** manifest 里声明要恢复的模块（只收合法 id，去重；给导入前确认弹窗展示）。 */
internal fun modulesToRestore(p: ImportPreview): List<String> {
    val out = LinkedHashSet<String>()
    for (i in 0 until p.sessions.length()) {
        val meta = p.sessions.optJSONObject(i) ?: continue
        val arr = meta.optJSONArray("modules") ?: continue
        for (k in 0 until arr.length()) {
            val id = arr.optString(k)
            if (MODULE_ID_RE.matches(id)) out += id
        }
    }
    return out.toList()
}

