package com.letoy.agent.android.floatchat

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.core.util.InboxTransfer
import com.letoy.agent.android.ui.theme.LetoyTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.MainActivity
import com.letoy.agent.android.R

/**
 * 「分享到 letoy」：接收系统分享的 ACTION_SEND / SEND_MULTIPLE，
 * 把文件与/或纯文本（.txt）拷进容器 /root/inbox，告知落地路径并预填到聊天输入框后跳聊天页。
 */
class FileReceiverActivity : LetoyActivity() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val uris: List<android.net.Uri> = when (intent?.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM) as? android.net.Uri)
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        val sharedText = if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
            val multiTexts = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT).orEmpty()
                    .mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else emptyList()
            (listOfNotNull(
                intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()?.takeIf { it.isNotEmpty() },
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            ) + multiTexts).distinct().joinToString("\n\n").takeIf { it.isNotEmpty() }
        } else null

        if (uris.isEmpty() && sharedText == null) { finish(); return }
        setContent {
            LetoyTheme {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                            Text(stringResource(R.string.share_recv_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        val appCtx = applicationContext
        Thread {
            val imported = mutableListOf<String>()
            var err: String? = null
            if (uris.isNotEmpty()) {
                uris.forEach { uri ->
                    try {
                        imported += InboxTransfer.importUri(appCtx, uri)
                    } catch (e: Exception) {
                        err = e.message ?: e.javaClass.simpleName
                    }
                }
            }
            if (sharedText != null) {
                try {
                    val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    var dest = File(InboxTransfer.inboxDir(appCtx), "shared-$ts.txt")
                    var seq = 1
                    while (dest.exists()) dest = File(InboxTransfer.inboxDir(appCtx), "shared-$ts-${seq++}.txt")
                    dest.writeText(sharedText, Charsets.UTF_8)
                    imported += "/root/inbox/${dest.name}"
                } catch (e: Exception) {
                    err = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (imported.isNotEmpty()) {
                    val toastText = if (imported.size == 1) {
                        getString(R.string.share_recv_file_fmt, imported.first())
                    } else {
                        getString(R.string.share_recv_done_fmt, imported.size) + " · " + imported.first()
                    }
                    Toast.makeText(appCtx, toastText, Toast.LENGTH_LONG).show()
                }
                err?.let { Toast.makeText(appCtx, getString(R.string.share_recv_fail_fmt, it), Toast.LENGTH_LONG).show() }
                // 用户若已按返回离开此页，不强行拉回主界面打断原 App 操作
                if (!isFinishing && !isDestroyed) {
                    val open = AppNav.main(this, toChat = true)
                    if (imported.isNotEmpty()) open.putExtra(MainActivity.EXTRA_PREFILL, imported.joinToString("\n"))
                    startActivity(open)
                    finish()
                }
            }
        }.apply { isDaemon = true }.start()
    }
}
