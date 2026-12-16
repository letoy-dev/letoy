package com.letoy.agent.android.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.install.RuntimeBootstrap
import com.letoy.agent.android.runtime.install.WorkerPacks
import com.letoy.agent.android.ui.*
import com.letoy.agent.android.ui.theme.LetoyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R

/**
 * 开发者选项（欢迎页 logo 7 连击进入）。
 * 独立页面而不是弹窗：输入框、测试、状态信息在一页里排开，和设置页同一套组件。
 */
class DevOptionsActivity : LetoyActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    DevOptionsPage(onBack = ::finish)
                }
            }
        }
    }
}

@Composable
private fun DevOptionsPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember { RuntimeBootstrap.urlOverrideFile(ctx) }
    var text by remember { mutableStateOf(runCatching { file.readText().trim() }.getOrDefault("")) }
    var status by remember { mutableStateOf("") }
    var statusError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var runtimeVersion by remember { mutableStateOf("?") }
    var workerCount by remember { mutableStateOf(0) }

    // 状态过几秒回到原来的提示，跟输入框共用一行，不撑高卡片
    LaunchedEffect(status) {
        if (status.isNotBlank()) {
            kotlinx.coroutines.delay(4000)
            status = ""
            statusError = false
        }
    }

    LaunchedEffect(Unit) {
        val (ver, count) = withContext(Dispatchers.IO) {
            val v = runCatching {
                java.io.File(ProotRuntime.rootfsDir(ctx), "etc/letoy-release").readText().trim()
            }.getOrDefault("—")
            v to WorkerPacks.installed(ctx).size
        }
        runtimeVersion = ver
        workerCount = count
    }

    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        SettingsHeader(stringResource(R.string.dev_title), onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            SettingsSection(stringResource(R.string.dev_section_source), first = true)
            SettingsCard {
                LetoyField(
                    value = text,
                    onValueChange = { text = it; status = ""; statusError = false },
                    label = stringResource(R.string.dev_source_label),
                    placeholder = "https://…/letoy-runtime.tar.gz",
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri),
                    trailing = {
                        LetoyClearButton(visible = text.isNotEmpty(), onClick = {
                            text = ""
                            status = ""
                            statusError = false
                            scope.launch(Dispatchers.IO) { runCatching { file.delete() } }
                        })
                    },
                )
                // 提示与操作结果共用同一行：结果只替换文字，不新增行，页面不会往下跳
                Text(
                    if (status.isNotBlank()) status else stringResource(R.string.dev_source_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusError) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LetoyActionButton(
                        stringResource(R.string.dev_test),
                        onClick = {
                            val trimmed = text.trim()
                            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                                statusError = true
                                status = ctx.getString(R.string.dev_fail_fmt, "http(s):// required")
                                return@LetoyActionButton
                            }
                            busy = true
                            status = ctx.getString(R.string.dev_testing)
                            statusError = false
                            scope.launch {
                                val code = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val c = URL("$trimmed.sha256").openConnection() as HttpURLConnection
                                        try {
                                            c.connectTimeout = 4000
                                            c.readTimeout = 6000
                                            c.responseCode
                                        } finally {
                                            c.disconnect()
                                        }
                                    }
                                }
                                statusError = code.fold(
                                    { c -> c !in 200..299 },
                                    { true })
                                status = code.fold(
                                    { c -> if (c in 200..299) ctx.getString(R.string.dev_ok_fmt, c)
                                           else ctx.getString(R.string.dev_fail_fmt, "HTTP $c") },
                                    { e -> ctx.getString(R.string.dev_fail_fmt, e.message ?: e.javaClass.simpleName) })
                                busy = false
                            }
                        },
                        enabled = !busy && text.isNotBlank(),
                        busy = busy)
                    LetoyActionButton(stringResource(R.string.dev_save), onClick = {
                        val trimmed = text.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                            statusError = true
                            status = ctx.getString(R.string.dev_fail_fmt, "http(s):// required")
                            return@LetoyActionButton
                        }
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching {
                                    if (trimmed.isEmpty()) file.delete()
                                    else file.writeText("$trimmed\n")
                                }
                            }
                            res.onSuccess {
                                statusError = false
                                status = ctx.getString(R.string.dev_saved)
                            }.onFailure { e ->
                                statusError = true
                                status = ctx.getString(R.string.dev_fail_fmt, e.message ?: e.javaClass.simpleName)
                            }
                        }
                    }, enabled = !busy)
                }
            }

            SettingsSection(stringResource(R.string.dev_section_status))
            SettingsCard(padded = false) {
                InfoRow(stringResource(R.string.about_runtime), runtimeVersion)
                SettingsDivider(start = 20)
                InfoRow(stringResource(R.string.dev_workers_installed), workerCount.toString())
                SettingsDivider(start = 20)
                InfoRow(stringResource(R.string.dev_manifest_url), WorkerPacks.manifestUrl(ctx))
            }

            Text(stringResource(R.string.dev_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp))
        }
    }
}
