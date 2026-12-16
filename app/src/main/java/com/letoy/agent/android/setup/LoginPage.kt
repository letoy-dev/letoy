package com.letoy.agent.android.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.setup.LoginActivity.PageState
import com.letoy.agent.android.R
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyOutlinedButton
import com.letoy.agent.android.ui.LetoyPrimaryButton
import com.letoy.agent.android.ui.LetoyTextButton

/** 原生登录页：Starting/WaitingUrl/ShowUrl/ShowDeviceCode/NeedCode/
 *  Verifying/Busy/Failed/Success 九态，终态页只出主按钮。 */
@Composable
fun LoginPage(
    worker: String, page: PageState, job: Any?, busyJob: Any?, failCode: String,
    remainMs: Long, submitting: Boolean, from: String, account: String?,
    confirmCancel: Boolean,
    onOpenBrowser: (String) -> Unit, onCopy: (String) -> Unit, onSubmitCode: (String) -> Unit,
    onCancelBusyAndRestart: () -> Unit, onRetry: () -> Unit,
    onUseApiKey: () -> Unit, onUseTerminal: () -> Unit,
    onBack: () -> Unit, onDismissCancel: (Boolean) -> Unit, onFinish: () -> Unit,
) {
    // 系统返回键走同一条路：非终态弹「取消登录？」（弹窗开着时 Compose Dialog 自己消化 back）
    BackHandler { onBack() }
    val title = stringResource(R.string.login_title_fmt,
        com.letoy.agent.android.worker.WorkerInfo.labelOf(worker, com.letoy.agent.android.worker.WorkerInfo.fallback))
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            SettingsHeader(title, onBack)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                when (page) {
                    PageState.Starting, PageState.WaitingUrl -> WaitingBody()
                    PageState.ShowUrl -> ShowUrlBody(job as? org.json.JSONObject, remainMs,
                        onOpenBrowser, onCopy, worker)
                    PageState.ShowDeviceCode -> ShowDeviceCodeBody(job as? org.json.JSONObject,
                        remainMs, onOpenBrowser, onCopy)
                    PageState.NeedCode -> NeedCodeBody(job as? org.json.JSONObject, remainMs,
                        submitting, onOpenBrowser, onCopy, onSubmitCode)
                    PageState.Verifying -> VerifyingBody()
                    PageState.Busy -> BusyBody(busyJob as? org.json.JSONObject, onCancelBusyAndRestart)
                    PageState.Failed -> FailedBody(failCode, job as? org.json.JSONObject,
                        onRetry, onUseApiKey, onUseTerminal)
                    PageState.Success -> SuccessBody(account, from, onFinish)
                }
            }
        }
        if (confirmCancel) LetoyDialog(
            onDismissRequest = { onDismissCancel(false) },
            title = { Text(stringResource(R.string.login_cancel_confirm_title)) },
            text = { Text(stringResource(R.string.login_cancel_confirm_body)) },
            confirmButton = { LetoyTextButton(onClick = { onDismissCancel(true) }) {
                Text(stringResource(R.string.login_cancel_confirm_yes)) } },
            dismissButton = { LetoyTextButton(onClick = { onDismissCancel(false) }) {
                Text(stringResource(R.string.login_cancel_confirm_no)) } },
        )
    }
}

@Composable
private fun WaitingBody() {
    SettingsCard {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.login_waiting_url), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun VerifyingBody() {
    SettingsCard {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.login_verifying), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** ShowUrl（浏览器回调流程）：步骤说明 + URL 块（整块可点复制）+ 两按钮 + 等待/倒计时 + localhost 提示 */
@Composable
private fun ShowUrlBody(job: org.json.JSONObject?, remainMs: Long,
    onOpenBrowser: (String) -> Unit, onCopy: (String) -> Unit, worker: String) {
    val url = job?.optString("url").orEmpty()
    if (url.isBlank()) { WaitingBody(); return }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsCard {
            Text(stringResource(R.string.login_steps_browser_1), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.login_steps_browser_2), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(12.dp))
            // 等宽小字、最多 4 行超出渐隐（fadingEdge 用 alpha 渐变近似），整块可点 = 复制
            Text(url, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = 4, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().clickable { onCopy(url) }
                    .background(MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.shapes.small).padding(10.dp))
        }
        LetoyPrimaryButton(stringResource(R.string.login_open_browser), onClick = { onOpenBrowser(url) })
        LetoyOutlinedButton(onClick = { onCopy(url) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.login_copy_url))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.login_waiting_auth), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp).weight(1f))
            remainLabel(remainMs)
        }
        // 回调指向 localhost 时提示「必须本机浏览器」
        if (job?.optString("callback").orEmpty().contains("localhost"))
            Text(stringResource(R.string.login_local_callback_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        TailSection(job)
    }
}

/** ShowDeviceCode（codex 设备码）：大号等宽 code + 设备页 URL */
@Composable
private fun ShowDeviceCodeBody(job: org.json.JSONObject?, remainMs: Long,
    onOpenBrowser: (String) -> Unit, onCopy: (String) -> Unit) {
    val url = job?.optString("url").orEmpty()
    val code = job?.optString("userCode").orEmpty()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsCard {
            Text(stringResource(R.string.login_steps_device_1), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.login_steps_device_2), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(code, style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.weight(1f))
                LetoyTextButton(onClick = { onCopy(code) }) { Text(stringResource(R.string.login_copy_code)) }
            }
            Text(url, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
        LetoyPrimaryButton(stringResource(R.string.login_open_browser), onClick = { onOpenBrowser(url) })
        LetoyOutlinedButton(onClick = { onCopy(url) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.login_copy_url))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.login_waiting_auth), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp).weight(1f))
            remainLabel(remainMs)
        }
        TailSection(job)
    }
}

/** NeedCode（claude 手动流程）：URL 区 + 授权码输入框（尾部粘贴）+ 被拒提示 */
@Composable
private fun NeedCodeBody(job: org.json.JSONObject?, remainMs: Long, submitting: Boolean,
    onOpenBrowser: (String) -> Unit, onCopy: (String) -> Unit, onSubmitCode: (String) -> Unit) {
    val url = job?.optString("url").orEmpty()
    val clipboard = LocalClipboardManager.current
    var code by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsCard {
            Text(stringResource(R.string.login_steps_code_1), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.login_steps_code_2), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
        LetoyPrimaryButton(stringResource(R.string.login_open_browser), onClick = { onOpenBrowser(url) })
        LetoyOutlinedButton(onClick = { onCopy(url) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.login_copy_url))
        }
        LetoyField(value = code, onValueChange = { code = it },
            label = stringResource(R.string.login_code_hint),
            placeholder = stringResource(R.string.login_code_ph), singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            trailing = {
                LetoyTextButton(onClick = { clipboard.getText()?.text?.let { code = it.trim() } }) {
                    Text(stringResource(R.string.login_paste))
                }
            },
            isError = job?.optString("lastInputError") == "code_rejected",
            supportingText = {
                if (job?.optString("lastInputError") == "code_rejected")
                    Text(stringResource(R.string.login_code_rejected))
            },
            modifier = Modifier.fillMaxWidth())
        Button(onClick = { onSubmitCode(code.trim()) }, enabled = code.isNotBlank() && !submitting,
            modifier = Modifier.fillMaxWidth()) {
            if (submitting) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            else Text(stringResource(R.string.login_submit_code))
        }
        Row(Modifier.fillMaxWidth()) { remainLabel(remainMs) }
    }
}

@Composable
private fun BusyBody(job: org.json.JSONObject?, onCancelBusyAndRestart: () -> Unit) {
    SettingsCard {
        Text(stringResource(R.string.login_busy_title), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.login_busy_body, job?.optString("method") ?: "?"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
            LetoyTextButton(onClick = onCancelBusyAndRestart) {
                Text(stringResource(R.string.login_busy_takeover))
            }
        }
    }
}

@Composable
private fun FailedBody(failCode: String, job: org.json.JSONObject?,
    onRetry: () -> Unit, onUseApiKey: () -> Unit, onUseTerminal: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsCard {
            Text("⚠", style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.login_failed_title), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(top = 4.dp))
            Text(loginFailText(failCode), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        }
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.login_retry))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LetoyOutlinedButton(onClick = onUseApiKey, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.login_use_apikey))
            }
            LetoyOutlinedButton(onClick = onUseTerminal, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.login_use_terminal))
            }
        }
        TailSection(job)
    }
}

@Composable
private fun SuccessBody(account: String?, from: String, onFinish: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsCard {
            Text("✓", style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.login_success_title), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(top = 4.dp))
            account?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            }
        }
        LetoyPrimaryButton(
            text = stringResource(if (from == "settings") R.string.login_done else R.string.login_start_chat),
            onClick = onFinish,
        )
    }
}

/** 「剩 9:41」倒时展示（到点判定靠服务端 expired，这里只展示） */
@Composable
private fun remainLabel(remainMs: Long) {
    if (remainMs <= 0) return
    val m = remainMs / 60000
    val s = (remainMs % 60000) / 1000
    Text(stringResource(R.string.login_remain_fmt, m, s), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 「▸ 技术详情」折叠区：job.tail（已脱敏）逐行等宽展示 */
@Composable
private fun TailSection(job: org.json.JSONObject?) {
    val tail = job?.optJSONArray("tail") ?: return
    if (tail.length() == 0) return
    var expanded by remember { mutableStateOf(false) }
    Text(stringResource(R.string.login_tech_details), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
        modifier = Modifier.clickable { expanded = !expanded })
    if (expanded) SettingsCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            for (i in 0 until tail.length()) {
                Text(tail.optString(i), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** failCode → 人话 */
@Composable
private fun loginFailText(code: String): String = stringResource(when (code) {
    "url_not_found" -> R.string.login_err_url_not_found
    "cli_exited" -> R.string.login_err_cli_exited
    "code_rejected" -> R.string.login_err_code_rejected
    "port_in_use" -> R.string.login_err_port_in_use
    "network" -> R.string.login_err_network
    "device_auth_disabled" -> R.string.login_err_device_auth_disabled
    "verify_failed" -> R.string.login_err_verify_failed
    "timeout" -> R.string.login_err_timeout
    "unsupported" -> R.string.login_err_unsupported
    "cli_missing" -> R.string.login_err_cli_missing
    "login_unsupported" -> R.string.login_err_unsupported
    "bad_worker", "spawn_failed", "interrupted" -> R.string.login_err_generic
    else -> R.string.login_err_generic
})
