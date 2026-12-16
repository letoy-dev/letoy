package com.letoy.agent.android.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyDangerActionButton
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.core.prefs.AppLocale
import com.letoy.agent.android.core.prefs.AuthorizedKeys
import com.letoy.agent.android.core.prefs.ConnPrefs
import com.letoy.agent.android.core.util.InboxTransfer
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.attach.RemoteProvider
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.install.RuntimeBootstrap.InstallProgress
import com.letoy.agent.android.core.prefs.WorkerPrefs
import com.letoy.agent.android.runtime.adb.AdbPrefs
import com.letoy.agent.android.runtime.adb.AdbPairing
import com.letoy.agent.android.runtime.adb.AdbServerDaemon
import com.letoy.agent.android.runtime.adb.AdbSetup
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.runtime.install.RuntimeUpdate
import com.letoy.agent.android.runtime.daemon.SshDaemon
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.ChoiceRow
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsDivider
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.SettingsRow
import com.letoy.agent.android.ui.SettingsSection
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.SwitchRow
import com.letoy.agent.android.ui.ActionRow
import com.letoy.agent.android.ui.InfoRow
import com.letoy.agent.android.ui.StatusBadge
import com.letoy.agent.android.ui.runtimeSummary
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.fadingEdges
import com.letoy.agent.android.ui.theme.LetoyTheme
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R
import com.letoy.agent.android.caps.CapsActivity
import com.letoy.agent.android.caps.CapsSummary
import com.letoy.agent.android.caps.ModuleActivity
import com.letoy.agent.android.caps.ModulesRepo
import com.letoy.agent.android.caps.loadCapsSummary
import com.letoy.agent.android.quota.QuotaActivity
import com.letoy.agent.android.quota.QuotaHub
import com.letoy.agent.android.quota.QuotaLevel
import com.letoy.agent.android.quota.level
import com.letoy.agent.android.setup.SetupActivity
import com.letoy.agent.android.terminal.TerminalActivity
import com.letoy.agent.android.worker.WorkerDetailActivity
import com.letoy.agent.android.worker.WorkerRepo

@Composable
internal fun SettingsDialogs(
    ui: SettingsUi,
    act: SettingsActions,
    pairOpen: Boolean,
    onDismissPair: () -> Unit,
    attachDetail: String?,
    onDismissAttach: () -> Unit,
    diagOpen: Boolean,
    onDismissDiag: () -> Unit,
    confirmRestart: Boolean,
    onDismissRestart: () -> Unit,
    languageOpen: Boolean,
    onDismissLanguage: () -> Unit,
) {
    var pairPort by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var pairBusy by remember { mutableStateOf(false) }
    var pairMsg by remember { mutableStateOf("") }
    var pairIsError by remember { mutableStateOf(false) }
    // adb 两行点非按钮处：浮窗直接展示完整命令（可长按选字），底部同样能复制
    if (pairOpen) {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        LetoyDialog(onDismissRequest = { if (!pairBusy) onDismissPair() },
            title = { Text(stringResource(R.string.adb_pair_title)) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.adb_pair_help), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(10.dp))
                    LetoyField(pairPort, { pairPort = it.filter(Char::isDigit).take(5); pairMsg = ""; pairIsError = false },
                        label = stringResource(R.string.adb_pair_port_label), singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                    Spacer(Modifier.height(8.dp))
                    LetoyField(pairCode, { pairCode = it.filter(Char::isDigit).take(6); pairMsg = ""; pairIsError = false },
                        label = stringResource(R.string.adb_pair_code_label), singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                    if (pairBusy) Text(stringResource(R.string.adb_pair_working),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                    if (pairMsg.isNotBlank()) Text(pairMsg, style = MaterialTheme.typography.bodySmall,
                        color = if (pairIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.padding(top = 8.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.adb_pair_pc_cmd),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    Text("adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS",
                        style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    Row {
                        LetoyTextButton(enabled = !pairBusy, onClick = {
                            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("adb grant",
                                "adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS"))
                            pairIsError = false
                            pairMsg = ctx.getString(R.string.adb_pair_copied)
                        }) { Text(stringResource(R.string.adb_pair_copy)) }
                        LetoyTextButton(enabled = !pairBusy, onClick = {
                            pairBusy = true; pairMsg = ""; pairIsError = false
                            Thread {
                                val ok = AdbPairing.rootGrant(ctx)
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    pairBusy = false
                                    if (ok) { pairIsError = false; pairMsg = ctx.getString(R.string.adb_pair_root_ok); act.toggleAdb(true) }
                                    else { pairIsError = true; pairMsg = ctx.getString(R.string.adb_pair_root_fail) }
                                }
                            }.start()
                        }) { Text(stringResource(R.string.adb_pair_root)) }
                    }
                }
            },
            confirmButton = {
                LetoyTextButton(enabled = !pairBusy && pairCode.isNotBlank(), onClick = {
                    pairBusy = true; pairMsg = ""; pairIsError = false
                    AdbPairing.pair(ctx, pairPort, pairCode, { pairIsError = false; pairMsg = it }) { r ->
                        pairBusy = false
                        pairIsError = !r.ok
                        pairMsg = if (r.ok) ctx.getString(R.string.adb_pair_ok)
                            else ctx.getString(R.string.adb_pair_fail_fmt, r.message)
                        if (r.ok) {
                            Toast.makeText(ctx, ctx.getString(R.string.adb_pair_ok), Toast.LENGTH_SHORT).show()
                            pairPort = ""; pairCode = ""; pairMsg = ""; pairIsError = false
                            onDismissPair()
                            act.toggleAdb(true)
                        }
                    }
                }) { Text(stringResource(R.string.adb_pair_confirm)) }
            },
            dismissButton = { LetoyTextButton(enabled = !pairBusy, onClick = {
                pairPort = ""; pairCode = ""; pairMsg = ""; pairIsError = false
                onDismissPair()
            }) {
                Text(stringResource(android.R.string.cancel)) } })
    }
    attachDetail?.let { mode ->
        LetoyDialog(onDismissRequest = { onDismissAttach() },
            title = { Text(stringResource(if (mode == "cli") R.string.adb_attach_cli_row else R.string.adb_attach_shell_row)) },
            text = {
                Column {
                    Text(stringResource(if (mode == "cli") R.string.adb_attach_detail_cli else R.string.adb_attach_detail_shell),
                        style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    SelectionContainer {
                        Text(RemoteProvider.hostCommand(mode), style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth()
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f), RoundedCornerShape(12.dp))
                                .padding(12.dp))
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.adb_attach_sub), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { LetoyTextButton(onClick = { act.copyAttach(mode); onDismissAttach() }) {
                Text(stringResource(R.string.action_copy))
            } },
            dismissButton = { LetoyTextButton(onClick = { onDismissAttach() }) {
                Text(stringResource(R.string.ui_close))
            } })
    }
    if (diagOpen) LetoyDialog(onDismissRequest = { onDismissDiag() },
        title = { Text(stringResource(R.string.settings_diagnostics)) },
        text = {
            val diag = remember(diagOpen) { act.diagnostics().trim() }
            Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 420.dp)) {
                Text(diag, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { LetoyTextButton(onClick = {
            act.copyDiagnostics(act.diagnostics()); onDismissDiag()
        }) { Text(stringResource(R.string.diagnostics_copy)) } },
        dismissButton = { LetoyTextButton(onClick = {
            act.shareDiagnostics(act.diagnostics()); onDismissDiag()
        }) { Text(stringResource(R.string.diagnostics_share)) } })
    // 导出：/root（顶层 + inbox）文件挑一个存到手机 Downloads
    ui.exportFiles?.let { files ->
        LetoyDialog(onDismissRequest = act.dismissExport,
            title = { Text(stringResource(R.string.inbox_export_pick)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 420.dp)) {
                    if (files.isEmpty()) {
                        Text(stringResource(R.string.inbox_export_empty),
                            style = MaterialTheme.typography.bodyMedium)
                    } else {
                        val exportCtx = androidx.compose.ui.platform.LocalContext.current
                        val home = remember(files) { ProotRuntime.rootHomeDir(exportCtx) }
                        files.forEach { f ->
                            val rel = f.relativeToOrSelf(home).path
                            LetoyTextButton(onClick = { act.dismissExport(); act.exportFile(f) }) {
                                Text(rel, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },
            confirmButton = { LetoyTextButton(onClick = act.dismissExport) {
                Text(stringResource(android.R.string.cancel))
            } })
    }
    if (confirmRestart) {
        val busy = RuntimeState.chatBusy
        LetoyDialog(onDismissRequest = { onDismissRestart() },
            title = { Text(stringResource(R.string.settings_restart_runtime)) },
            text = { Text(stringResource(if (busy) R.string.restart_runtime_confirm_busy else R.string.restart_runtime_confirm)) },
            confirmButton = {
                LetoyTextButton(onClick = { onDismissRestart(); act.restartRuntime() }) {
                    Text(stringResource(R.string.action_restart),
                        color = if (busy) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary)
                }
            },
            dismissButton = {
                LetoyTextButton(onClick = { onDismissRestart() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            })
    }
    if (languageOpen) LetoyDialog(onDismissRequest = { onDismissLanguage() },
        title = { Text(stringResource(R.string.settings_language)) },
        text = {
            Column {
                AppLocale.supported.forEach { tag ->
                    ChoiceRow(languageName(tag), null, tag == ui.language,
                        onClick = { onDismissLanguage(); act.setLanguage(tag) })
                }
            }
        },
        confirmButton = { LetoyTextButton(onClick = { onDismissLanguage() }) {
            Text(stringResource(android.R.string.cancel))
        } })
    // 检查≠安装。版本对比与影响（重启运行时、/root 保留、失败回滚）
    // 先讲清楚，用户确认才动手
    ui.pendingUpdate?.let { (cur, latest) ->
        LetoyDialog(onDismissRequest = act.dismissUpdate,
            title = { Text(stringResource(R.string.update_confirm_title)) },
            text = { Text(stringResource(R.string.update_confirm_fmt, cur, latest)) },
            confirmButton = { LetoyTextButton(onClick = act.confirmUpdate) {
                Text(stringResource(R.string.update_install))
            } },
            dismissButton = { LetoyTextButton(onClick = act.dismissUpdate) {
                Text(stringResource(android.R.string.cancel))
            } })
    }
}
