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

/**
 * 设置首页：类目分组——「Worker」大类在最上，下面直接是 Worker 列表（每行一句四层摘要：
 * 接入 · 模型 · 强度），点进单个 Worker 详情；然后是通用（语言）、运行时（终端、检查更新）、关于。
 *
 * 检查更新行固定两行高（UPDATE 跳动修复）：原来进度/结论是卡片下面临时冒出来的
 * 两段文字，标题行也换字换宽——一点检查，下面整个列表跟着上下跳。现在状态只在行内
 * 副标题里换字（单行省略），右侧转圈位恒占宽，页面其余部分纹丝不动。
 */
@Composable
internal fun SettingsPage(ui: SettingsUi, act: SettingsActions) {
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    var progress by remember { mutableStateOf("") }
    // 阶段标签随真实进度换（下载/解压/启动验证），不再全程「Checking…」
    var phaseLabel by remember { mutableStateOf("") }
    var languageOpen by remember { mutableStateOf(false) }
    var diagOpen by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }
    var attachDetail by remember { mutableStateOf<String?>(null) } // adb 命令详情浮窗：shell|cli
    var pairOpen by remember { mutableStateOf(false) }
    val labelDownload = stringResource(R.string.update_downloading)
    val labelExtract = stringResource(R.string.update_extracting)
    val labelVerify = stringResource(R.string.update_verifying)
    val labelChecking = stringResource(R.string.update_checking)
    LaunchedEffect(ui.updating) {
        while (ui.updating) {
            progress = RuntimeState.progress
            phaseLabel = when (RuntimeState.install?.phase) {
                InstallProgress.Phase.DOWNLOAD -> labelDownload
                InstallProgress.Phase.EXTRACT -> labelExtract
                // 只是在查版本号（还没开始装）时原来也显示「启动验证中…」
                else -> if (RuntimeUpdate.running) labelVerify else labelChecking
            }
            delay(200)
        }
        progress = ""
        phaseLabel = ""
    }
    val repo = ui.repo
    // worker 是可选包，允许在设置里删掉（内置的不给删）
    val delCtx = androidx.compose.ui.platform.LocalContext.current
    var installMap by remember { mutableStateOf<Map<String, com.letoy.agent.android.runtime.install.WorkerPacks.Installed>>(emptyMap()) }
    LaunchedEffect(repo.workers) {
        installMap = withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.letoy.agent.android.runtime.install.WorkerPacks.installed(delCtx)
        }
        // 当前 Worker 被卸掉后偏好还停在它上面：只看本机已安装的 Worker 顺手纠正
        val ids = repo.workers.filter { it.auth?.state != "cli_missing" }.map { it.id }
        if (ids.isNotEmpty() && ui.currentWorker !in ids) {
            com.letoy.agent.android.core.prefs.WorkerPrefs.set(delCtx, ids.first())
        }
    }
    Surface(color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 24.dp).navigationBarsPadding()) {
                // 0.38 设置页整理：四类行各司其职（SettingsParts 顶注）——导航行带箭头、
                // 开关行整行拨开关、动作行右侧一颗按钮（状态在副标题）、信息行只展示。
                // 原来「本机 ADB」整行点=修复、「重启运行时」副标题是版本号、「检查更新」
                // 状态和点击混在一行，分不清哪些能点、点了干什么。
                // —— Worker：大类标题下直接是 Worker 列表（导航行）——
                SettingsSection(stringResource(R.string.settings_section_worker), first = true)
                SettingsCard(padded = false) {
                    val installedWorkers = repo.workers.filter { it.auth?.state != "cli_missing" }
                    val currentId = if (installedWorkers.any { it.id == ui.currentWorker }) ui.currentWorker
                        else installedWorkers.firstOrNull()?.id ?: repo.workers.firstOrNull()?.id
                    val list = repo.workersOrFallback
                    if (list.isEmpty()) {
                        val msg = when {
                            repo.error != null -> stringResource(R.string.providers_load_failed_fmt, repo.error ?: "")
                            repo.loading -> stringResource(R.string.providers_loading)
                            else -> stringResource(R.string.settings_worker_add_sub)
                        }
                        SettingsRow(stringResource(R.string.settings_section_worker), msg,
                            subtitleColor = if (repo.error != null) MaterialTheme.colorScheme.error else null)
                    } else list.forEachIndexed { i, w ->
                        if (i > 0) SettingsDivider()
                        val loaded = repo.workers.isNotEmpty()
                        val summary = when {
                            loaded -> runtimeSummary(w.effective)
                            repo.error != null -> stringResource(R.string.providers_load_failed_short)
                            else -> stringResource(R.string.providers_loading)
                        }
                        SettingsRow(w.label, summary, chevron = true, onClick = { act.openWorker(w.id) }) {
                            if (w.id == currentId) StatusBadge(stringResource(R.string.badge_current))
                        }
                    }
                }
                if (repo.error != null && repo.workers.isEmpty()) Row(Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End) {
                    LetoyTextButton(onClick = act.retry) { Text(stringResource(R.string.providers_retry)) }
                }
                Spacer(Modifier.height(8.dp))
                val addCtx = androidx.compose.ui.platform.LocalContext.current
                SettingsCard(padded = false) {
                    SettingsRow(stringResource(R.string.settings_worker_add),
                        stringResource(R.string.settings_worker_add_sub), chevron = true,
                        onClick = {
                            addCtx.startActivity(Intent(addCtx, SetupActivity::class.java)
                                .putExtra(SetupActivity.EXTRA_STEP, SetupActivity.STEP_WORKERS))
                        })
                }
                // —— Provider 余量（协议 14，docs/provider-quota.md）：纯 CLI 登录与第三方 Provider 均展示 ——
                if (!QuotaHub.unsupported && (installMap.isNotEmpty() || repo.providers.isNotEmpty())) {
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    LaunchedEffect(Unit) { QuotaHub.refresh(ctx) }
                    Spacer(Modifier.height(12.dp))
                    SettingsCard(padded = false) {
                        @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev
                        val activeItems = QuotaHub.items.filter { it.active }
                        val alerts = activeItems.count { it.level(ctx) in setOf(QuotaLevel.LOW, QuotaLevel.OUT) }
                        val hasOk = activeItems.any { it.level(ctx) == QuotaLevel.OK }
                        val allPending = activeItems.isNotEmpty() && activeItems.all { it.quota.kind == "pending" }
                        val hasConfiguredProvider = repo.providers.isNotEmpty() || activeItems.any { it.providerId != null }
                        SettingsRow(stringResource(R.string.quota_title), when {
                            QuotaHub.loadError != null && QuotaHub.items.isEmpty() -> stringResource(R.string.providers_load_failed_short)
                            (QuotaHub.items.isEmpty() && QuotaHub.loadedAt == 0L) || allPending -> stringResource(R.string.quota_fetching)
                            activeItems.isEmpty() -> stringResource(R.string.quota_no_provider)
                            alerts > 0 -> stringResource(R.string.quota_settings_alert_fmt, alerts)
                            hasOk -> stringResource(R.string.quota_settings_ok)
                            !hasConfiguredProvider -> stringResource(R.string.quota_no_provider)
                            else -> stringResource(R.string.quota_kind_none)
                        }, leading = LetoyIcons.Gauge, chevron = true,
                            subtitleColor = if (alerts > 0) MaterialTheme.colorScheme.error else null,
                            onClick = { ctx.startActivity(Intent(ctx, QuotaActivity::class.java)) })
                    }
                }
                // —— 能力（协议 13，docs/capabilities-memory.md）：MCP / Skills / 共享记忆是 Worker 之上
                //    统一管理的，对所有 Worker 生效，所以单列一类、不进各 Worker 详情 ——
                SettingsSection(stringResource(R.string.settings_section_caps))
                SettingsCard(padded = false) {
                    val caps = ui.caps
                    // 模块：用户视角的「一句话能干什么」；管理模块定义与启用状态
                    val modCtx = androidx.compose.ui.platform.LocalContext.current
                    @Suppress("UNUSED_VARIABLE") val modRev = ModulesRepo.revision
                    LaunchedEffect(Unit) { if (!ModulesRepo.loaded) ModulesRepo.reload(modCtx) }
                    SettingsRow(stringResource(R.string.module_title),
                        when {
                            ModulesRepo.loaded -> stringResource(R.string.module_settings_sub,
                                ModulesRepo.modules.size, ModulesRepo.modules.count { it.enabled })
                            ModulesRepo.loadError != null -> stringResource(R.string.providers_load_failed_short)
                            else -> stringResource(R.string.providers_loading)
                        },
                        leading = LetoyIcons.Blocks, chevron = true,
                        onClick = { modCtx.startActivity(Intent(modCtx, ModuleActivity::class.java)) })
                    SettingsDivider(start = 54)
                    SettingsRow(stringResource(R.string.caps_mcp_title),
                        caps?.let { stringResource(R.string.caps_on_count_fmt, it.mcpOn) },
                        leading = LetoyIcons.Plug, chevron = true, onClick = { act.openCaps("mcp") })
                    SettingsDivider(start = 54)
                    SettingsRow(stringResource(R.string.caps_skills_title),
                        caps?.let { stringResource(R.string.caps_on_count_fmt, it.skillsOn) },
                        leading = LetoyIcons.Sparkles, chevron = true, onClick = { act.openCaps("skills") })
                    SettingsDivider(start = 54)
                    SettingsRow(stringResource(R.string.caps_memory_title),
                        caps?.let { if (it.memoryEnabled) stringResource(R.string.caps_memory_count_fmt, it.memoryCount)
                            else stringResource(R.string.caps_memory_off) },
                        leading = LetoyIcons.Database, chevron = true, onClick = { act.openCaps("memory") })
                }
                // —— 手机控制（见 docs/phone-ctrl.md）：状态都在 PhoneControl，自成一节 ——
                // —— 边缘面板（docs/edge-float.md）：和手机控制共用一个无障碍服务，放在它前面 ——
                com.letoy.agent.android.settings.EdgePanelSettingsSection()
                com.letoy.agent.android.settings.PhoneSettingsSection()
                // —— 通用 ——
                SettingsSection(stringResource(R.string.settings_section_general))
                SettingsCard(padded = false) {
                    SettingsRow(stringResource(R.string.settings_language), languageName(ui.language),
                        leading = LetoyIcons.Globe, chevron = true, onClick = { languageOpen = true })
                    SettingsDivider(start = 54)
                    SettingsRow(stringResource(R.string.terminal_title), leading = LetoyIcons.Terminal,
                        chevron = true, onClick = act.openTerminal)
                }
                // —— 文件：进 /root/inbox 给 agent；/root 出来到手机下载 ——
                SettingsSection(stringResource(R.string.settings_section_files))
                SettingsCard(padded = false) {
                    SettingsRow(stringResource(R.string.inbox_import_row),
                        stringResource(R.string.inbox_import_row_sub), leading = LetoyIcons.Upload,
                        chevron = true, onClick = act.pickImport)
                    SettingsDivider(start = 54)
                    SettingsRow(stringResource(R.string.inbox_export_row),
                        stringResource(R.string.inbox_export_row_sub), leading = LetoyIcons.Download,
                        chevron = true, onClick = act.pickExport)
                    SettingsDivider(start = 54)
                    val bctx = androidx.compose.ui.platform.LocalContext.current
                    SettingsRow(stringResource(R.string.settings_backup_row),
                        stringResource(R.string.settings_backup_row_sub), leading = LetoyIcons.Archive,
                        chevron = true, onClick = {
                            bctx.startActivity(Intent(bctx, BackupActivity::class.java))
                        })
                }
                // —— 连接：电脑 adb 免痕接入（两行各复制一条命令，docs/adb-attach.md）+ 本机 ADB。
                //    SSH（自备公钥手动 ssh）是联调期留下的进阶手段，0.42 起收进开发者选项：
                //    原来开关下面挂着联调残留的测试公钥，普通用户看着莫名其妙 ——
                SettingsSection(stringResource(R.string.settings_section_conn))
                SettingsCard(padded = false) {
                    ActionRow(stringResource(R.string.adb_attach_shell_row),
                        stringResource(R.string.adb_attach_sub), stringResource(R.string.action_copy),
                        { act.copyAttach("shell") }, leading = LetoyIcons.Laptop,
                        onRowClick = { attachDetail = "shell" })
                    SettingsDivider(start = 54)
                    ActionRow(stringResource(R.string.adb_attach_cli_row),
                        stringResource(R.string.adb_attach_sub), stringResource(R.string.action_copy),
                        { act.copyAttach("cli") }, leading = LetoyIcons.Terminal,
                        onRowClick = { attachDetail = "cli" })
                    SettingsDivider(start = 54)
                    // 本机 ADB——开关行（副标题跟 AdbSetup 状态，每 2s 刷）；
                    // 修复单列一行动作（原来整行点=修复，和开关混在一起）
                    var adbState by remember { mutableStateOf(RuntimeState.adb) }
                    LaunchedEffect(ui.adbOn) {
                        while (ui.adbOn) {
                            adbState = RuntimeState.adb
                            delay(2000)
                        }
                    }
                    SwitchRow(stringResource(R.string.adb_row_title),
                        if (ui.adbOn) adbState.ifBlank { stringResource(R.string.adb_row_probing) }
                        else stringResource(R.string.adb_status_off),
                        ui.adbOn, act.toggleAdb, leading = LetoyIcons.Phone)
                    SettingsDivider(start = 54)
                    ActionRow(stringResource(R.string.adb_pair_row), stringResource(R.string.adb_pair_sub),
                        stringResource(R.string.adb_pair_action), { pairOpen = true }, leading = LetoyIcons.Link)
                    if (ui.adbOn) {
                        SettingsDivider(start = 54)
                        SwitchRow(stringResource(R.string.adb_agent_row_title),
                            stringResource(R.string.adb_agent_row_sub), ui.adbAgent, act.toggleAdbAgent,
                            leading = LetoyIcons.Shield)
                        SettingsDivider(start = 54)
                        ActionRow(stringResource(R.string.adb_repair_row), stringResource(R.string.adb_repair_sub),
                            stringResource(R.string.action_repair), act.repairAdb, leading = LetoyIcons.Refresh)
                    }
                }
                // —— 运行时 ——
                SettingsSection(stringResource(R.string.settings_section_runtime))
                SettingsCard(padded = false) {
                    // 运行时版本 + 检查更新：副标题=当前版本/检查与安装进度/结论，右侧按钮发起检查
                    val status = when {
                        ui.updating -> listOf(phaseLabel, progress).filter { it.isNotBlank() }.joinToString(" · ")
                            .ifBlank { labelChecking }
                        ui.updateLine.isNotBlank() -> ui.updateLine
                        else -> stringResource(R.string.update_status_idle_fmt, ui.runtimeVersion ?: "?")
                    }
                    ActionRow(stringResource(R.string.runtime_version_row), status,
                        stringResource(R.string.action_check_update), act.checkUpdate,
                        leading = LetoyIcons.Package, busy = ui.updating)
                    SettingsDivider(start = 54)
                    // workerd 熔断/假死时的自救入口——点按先确认，防误触打断在跑任务
                    ActionRow(stringResource(R.string.settings_restart_runtime),
                        stringResource(R.string.restart_runtime_sub),
                        stringResource(R.string.action_restart), { confirmRestart = true }, leading = LetoyIcons.Refresh)
                    SettingsDivider(start = 54)
                    SwitchRow(stringResource(R.string.boot_row_title), stringResource(R.string.boot_row_sub),
                        ui.bootOn, act.toggleBoot, leading = LetoyIcons.Power)
                }
                // —— 开发者选项（关于 → App 版本连点 7 下打开）：SSH 开关 + 已授权公钥（可在此移除）——
                if (ui.devMode) {
                    SettingsSection(stringResource(R.string.settings_section_dev))
                    SettingsCard(padded = false) {
                        val sshStatus = when {
                            ui.sshOn && ui.sshAlive -> stringResource(R.string.ssh_status_on_fmt, SshDaemon.PORT)
                            ui.sshOn -> stringResource(R.string.ssh_status_starting)
                            else -> stringResource(R.string.ssh_status_off)
                        }
                        SwitchRow(stringResource(R.string.ssh_row_title), sshStatus, ui.sshOn, act.toggleSsh,
                            leading = LetoyIcons.Laptop)
                        ui.sshKeys.forEach { k ->
                            SettingsDivider(start = 54)
                            // 已授权公钥：缩进挂在 SSH 下面，右侧 × 是唯一可点处（移除）
                            SettingsRow(k.label.ifBlank { "pc" }, k.fingerprint, inset = true) {
                                IconButton(onClick = { act.removeKey(k.fingerprint) }, Modifier.size(32.dp)) {
                                    Icon(LetoyIcons.X, stringResource(R.string.key_row_remove),
                                        Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        SettingsDivider(start = 54)
                        ActionRow(stringResource(R.string.dev_mode_row), stringResource(R.string.dev_mode_row_sub),
                            stringResource(R.string.ui_close), { act.setDevMode(false) }, leading = LetoyIcons.Shield)
                    }
                }
                // —— 关于：版本只展示（信息行）；诊断信息进弹窗（导航行）——
                SettingsSection(stringResource(R.string.settings_section_about))
                SettingsCard(padded = false) {
                    // 连点 7 下打开开发者选项（Android 惯例，普通用户碰不到）
                    var versionTaps by remember { mutableStateOf(0) }
                    InfoRow(stringResource(R.string.about_app), ui.versionName, leading = LetoyIcons.Info,
                        onClick = if (ui.devMode) null else ({
                            versionTaps += 1
                            if (versionTaps >= 7) { versionTaps = 0; act.setDevMode(true) }
                        }))
                    SettingsDivider(start = 54)
                    InfoRow(stringResource(R.string.about_workerd), ui.workerdVersion, leading = LetoyIcons.Terminal)
                    SettingsDivider(start = 54)
                    InfoRow(stringResource(R.string.about_runtime), ui.runtimeVersion ?: "?", leading = LetoyIcons.Package)
                    SettingsDivider(start = 54)
                    // 出问题时非开发者也能把诊断包发出来（版本/状态/日志尾，已脱敏）
                    SettingsRow(stringResource(R.string.settings_diagnostics),
                        leading = LetoyIcons.Pulse, chevron = true, onClick = { diagOpen = true })
                    SettingsDivider(start = 54)
                    val licCtx = androidx.compose.ui.platform.LocalContext.current
                    SettingsRow(stringResource(R.string.settings_licenses),
                        leading = LetoyIcons.FileText, chevron = true,
                        onClick = { licCtx.startActivity(Intent(licCtx, LicensesActivity::class.java)) })
                }
            }
            SettingsHeader(stringResource(R.string.settings_title), act.back)
        }
    }
    SettingsDialogs(
        ui = ui,
        act = act,
        pairOpen = pairOpen,
        onDismissPair = { pairOpen = false },
        attachDetail = attachDetail,
        onDismissAttach = { attachDetail = null },
        diagOpen = diagOpen,
        onDismissDiag = { diagOpen = false },
        confirmRestart = confirmRestart,
        onDismissRestart = { confirmRestart = false },
        languageOpen = languageOpen,
        onDismissLanguage = { languageOpen = false },
    )
}

@Composable
internal fun languageName(tag: String) = when (tag) {
    "zh" -> stringResource(R.string.language_zh)
    "en" -> stringResource(R.string.language_en)
    else -> stringResource(R.string.language_system)
}
