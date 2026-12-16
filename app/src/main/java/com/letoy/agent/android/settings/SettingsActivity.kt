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

class SettingsActivity : LetoyActivity() {
    private val main = Handler(Looper.getMainLooper())
    private var updating by mutableStateOf(false)
    private var updateLine by mutableStateOf("")
    private var workerdVersion by mutableStateOf("?")
    /** 发现新版本待确认（cur to latest）；对话框确认才安装 */
    private var pendingUpdate by mutableStateOf<Pair<String, String>?>(null)
    private var runtimeVersion by mutableStateOf<String?>(null)
    private var currentWorker by mutableStateOf("claude")
    private var languagePref by mutableStateOf("")
    /** 连接：SSH 开关与已授权公钥列表（authorized_keys 文件是唯一事实源，回来重读） */
    private var sshOn by mutableStateOf(false)
    private var sshKeys by mutableStateOf<List<AuthorizedKeys.Entry>>(emptyList())
    /** 连接：本机 ADB 开关/agent 门控/开机自启/状态行 */
    private var adbOn by mutableStateOf(false)
    private var adbAgent by mutableStateOf(false)
    private var bootOn by mutableStateOf(true)
    /** 「能力」大类摘要（MCP/Skills 启用数、记忆条数）；null = 老 workerd / 还没起来 */
    private var capsSummary by mutableStateOf<CapsSummary?>(null)
    /** 开发者选项（「关于 → App 版本」连点 7 下打开）：SSH 进阶接入收在这里 */
    private var devMode by mutableStateOf(false)
    /** 「Worker」大类直接列出全部 Worker（原独立的 Worker 列表页并进来了） */
    private val repo by lazy { WorkerRepo(this) }

    // 文件互通：SAF 选文件进 /root/inbox；导出 API<29 时走 CREATE_DOCUMENT
    private val importPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty()) return@registerForActivityResult
            Thread {
                var ok = 0
                var err: String? = null
                uris.forEach { u ->
                    try { InboxTransfer.importUri(this, u); ok++ }
                    catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
                }
                main.post {
                    if (ok > 0) Toast.makeText(this, getString(R.string.share_recv_done_fmt, ok),
                        Toast.LENGTH_LONG).show()
                    err?.let { Toast.makeText(this, getString(R.string.inbox_import_fail_fmt, it),
                        Toast.LENGTH_LONG).show() }
                }
            }.apply { isDaemon = true }.start()
        }

    /** API 26–28 没有 MediaStore.Downloads：用户选好位置后把 pendingSafSrc 写过去 */
    private var pendingSafSrc: java.io.File? = null
    private val exportSafPicker =
        registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            val src = pendingSafSrc
            pendingSafSrc = null
            if (src != null && uri != null) {
                Thread {
                    val res = runCatching { InboxTransfer.exportToStream(src, uri, this) }
                    main.post {
                        res.onSuccess { Toast.makeText(this, getString(R.string.inbox_export_done_fmt, src.name), Toast.LENGTH_LONG).show() }
                            .onFailure { Toast.makeText(this, getString(R.string.inbox_export_fail_fmt, it.message ?: "?"), Toast.LENGTH_LONG).show() }
                    }
                }.apply { isDaemon = true }.start()
            }
        }

    /** 导出：≥29 后台拷进 Downloads（防大文件主线程 ANR）；更早版本让用户选保存位置（exportSafPicker 接手） */
    private fun doExport(f: java.io.File) {
        Thread {
            val res = runCatching { InboxTransfer.exportFile(this, f) }
            main.post {
                res.onSuccess { r ->
                    when (r) {
                        is InboxTransfer.ExportResult.Saved ->
                            Toast.makeText(this, getString(R.string.inbox_export_done_fmt, r.displayName), Toast.LENGTH_LONG).show()
                        is InboxTransfer.ExportResult.NeedSaf -> { pendingSafSrc = r.src; exportSafPicker.launch(r.src.name) }
                    }
                }.onFailure { e ->
                    Toast.makeText(this, getString(R.string.inbox_export_fail_fmt, e.message ?: "?"), Toast.LENGTH_LONG).show()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun pickExport() {
        val files = InboxTransfer.exportableFiles(this)
        if (files.isEmpty()) {
            Toast.makeText(this, R.string.inbox_export_empty, Toast.LENGTH_SHORT).show()
            return
        }
        exportChoice = files
    }

    private var exportChoice by mutableStateOf<List<java.io.File>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val info = packageManager.getPackageInfo(packageName, 0)
        languagePref = AppLocale.get(this)
        // cli_missing 引导卡跳来时自动触发检查（chatBusy 时 checkUpdate 自己会拦）
        if (intent?.getBooleanExtra("checkUpdate", false) == true) main.postDelayed({ checkUpdate() }, 400)
        setContent {
            LetoyTheme {
                SettingsPage(SettingsUi(info.versionName.orEmpty(), workerdVersion, runtimeVersion,
                    updating, updateLine, pendingUpdate, repo, currentWorker, languagePref,
                    sshOn, sshKeys, SshDaemon.isAlive(),
                    adbOn, adbAgent, bootOn, exportChoice, capsSummary, devMode),
                    SettingsActions(::checkUpdate, ::confirmUpdate, { pendingUpdate = null }, ::finish,
                        ::openWorker, { startActivity(Intent(this, TerminalActivity::class.java)) },
                        ::setLanguage, { repo.load() }, ::restartRuntime, ::diagnosticsText,
                        ::copyDiagnostics, ::shareDiagnostics, ::toggleSsh, ::removeKey,
                        ::toggleAdb, ::repairAdb, ::toggleAdbAgent, ::toggleBoot,
                        { importPicker.launch(arrayOf("*/*")) }, ::pickExport,
                        ::doExport, { exportChoice = null }, ::copyAttach,
                        { mode -> CapsActivity.open(this, mode) }, ::applyDevMode))
            }
        }
        loadWorkerdVersion()
    }

    /** SSH 开关：写 ConnPrefs + 让 RuntimeService 起/停 sshd（服务不在跑也没关系，开关下次启动生效） */
    private fun toggleSsh(on: Boolean) {
        sshOn = on
        runCatching { RuntimeService.ssh(this, on) }
    }

    private fun removeKey(fingerprint: String) {
        Thread {
            AuthorizedKeys.remove(this, fingerprint)
            main.post { sshKeys = AuthorizedKeys.list(this) }
        }.apply { isDaemon = true }.start()
    }

    /** 本机 ADB 开关。开=立即走恢复链；关=停 keeper（5555 保持不动，系统自己管） */
    private fun toggleAdb(on: Boolean) {
        adbOn = on
        AdbPrefs.setEnabled(this, on)
        if (on) AdbSetup.ensure(this, "toggle") else AdbSetup.stop()
    }

    private fun repairAdb() {
        AdbSetup.ensure(this, "manual")
        Toast.makeText(this, R.string.adb_repair_started, Toast.LENGTH_SHORT).show()
    }

    /** agent 门控：改开关要重启运行时才对 workerd 环境生效（toast 提示） */
    private fun toggleAdbAgent(on: Boolean) {
        adbAgent = on
        AdbPrefs.setAgentEnabled(this, on)
        Toast.makeText(this, R.string.adb_agent_restart_hint, Toast.LENGTH_SHORT).show()
    }

    private fun toggleBoot(on: Boolean) {
        bootOn = on
        AdbPrefs.setBootEnabled(this, on)
    }

    /** 开发者选项开关：落偏好；打开时 Toast 告知（连点彩蛋，没有提示用户不知道发生了什么） */
    private fun applyDevMode(on: Boolean) {
        ConnPrefs.setDevMode(this, on)
        devMode = on
        Toast.makeText(this, if (on) R.string.dev_mode_on else R.string.dev_mode_off, Toast.LENGTH_SHORT).show()
    }

    private fun refreshCapsSummary() {
        Thread {
            val s = loadCapsSummary(this)
            main.post { capsSummary = s }
        }.apply { isDaemon = true }.start()
    }

    private fun openWorker(worker: String) {
        startActivity(Intent(this, WorkerDetailActivity::class.java).putExtra("worker", worker))
    }

    /** 换语言：落偏好后全 App 存活页面立即重建（含本页、后台栈与流式中的聊天页） */
    private fun setLanguage(tag: String) {
        if (tag == AppLocale.get(this)) return
        AppLocale.set(this, tag)
        LetoyActivity.applyLanguageEverywhere()
    }

    override fun onResume() {
        super.onResume()
        currentWorker = WorkerPrefs.get(this)
        sshOn = ConnPrefs.sshEnabled(this)
        sshKeys = AuthorizedKeys.list(this)
        devMode = ConnPrefs.devMode(this)
        refreshCapsSummary() // 能力页里改了，回来摘要跟上
        adbOn = AdbPrefs.enabled(this)
        adbAgent = AdbPrefs.agentEnabled(this)
        bootOn = AdbPrefs.bootEnabled(this)
        repo.load() // Worker 详情里改了 Provider/模型，回来摘要跟上
        runtimeVersion = RuntimeUpdate.currentVersion(this)
        // 更新在别的页面/实例里进行中 → 回来只附着进度，不能再次触发
        // 附着后要盯到结束：结果原来只回给发起更新的那个（已销毁的）页面实例，
        // 中途离开再进来的页面永远停在「更新中」、看不到成败
        if ((RuntimeUpdate.inProgress || RuntimeUpdate.running) && !updating) {
            updating = true
            updateLine = getString(R.string.update_running)
            main.removeCallbacks(watchUpdate)
            main.postDelayed(watchUpdate, 500)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(watchUpdate)
        repo.close()
        super.onDestroy()
    }

    /** 附着态轮询：更新收尾（running 落下）就把结论显示出来。 */
    private val watchUpdate = object : Runnable {
        override fun run() {
            if (RuntimeUpdate.inProgress || RuntimeUpdate.running) { main.postDelayed(this, 500); return }
            updating = false
            val err = RuntimeUpdate.lastError
            updateLine = if (err == null)
                getString(R.string.update_done_fmt, RuntimeUpdate.currentVersion(this@SettingsActivity) ?: "?")
            else getString(R.string.update_fail_fmt, err)
            runtimeVersion = RuntimeUpdate.currentVersion(this@SettingsActivity)
            loadWorkerdVersion()
        }
    }

    /**
     * 重启运行时——熔断/假死的自救入口。stop→onDestroy 会同步停 workerd，
     * 稍等半秒再 start，避免新服务起来时旧进程还没断气（bootstrap 的 bootstrapping
     * 守卫也挡了一层）。在跑的轮会被打断，入口在设置里足够显式。
     */
    private fun restartRuntime() {
        runCatching { RuntimeService.restart(this) }
            .onSuccess {
                Toast.makeText(this, getString(R.string.runtime_booting), Toast.LENGTH_SHORT).show()
            }
            .onFailure {
                Toast.makeText(this, it.message ?: it.javaClass.simpleName, Toast.LENGTH_SHORT).show()
            }
    }

    /**
     * 诊断信息——版本、运行状态、workerd/ssh 日志尾。对外发之前统一过
     * [redact]（Key/token 打码）；workerd 日志内存留 200 行，够看启动与熔断现场。
     */
    private fun diagnosticsText(): String {
        val info = packageManager.getPackageInfo(packageName, 0)
        return redact(buildString {
            appendLine("letoy 诊断 · ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(java.util.Date())}")
            appendLine("App ${info.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)}) · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("workerd ${workerdVersion.ifBlank { "?" }} · 运行时 ${runtimeVersion ?: "?"} · 状态 ${RuntimeState.status}")
            RuntimeState.detail.takeIf { it.isNotBlank() }?.let { appendLine("--- detail ---\n$it") }
            RuntimeState.progress.takeIf { it.isNotBlank() }?.let { appendLine("progress: $it") }
            appendLine("--- workerd log (tail 50) ---\n${WorkerDaemon.logTail(50)}")
            appendLine("--- ssh (alive=${SshDaemon.isAlive()}) ---\n${SshDaemon.logTail(10)}")
        })
    }

    /** Key/token 打码：sk- 前缀、Bearer 头、显式的 api_key/token 赋值 */
    private val secretRe = Regex(
        "(?i)(sk-[a-z0-9_-]{6,}|bearer\\s+\\S+|(?:api[_-]?key|token)[\"'=:\\s]{1,3}\\S{6,})")

    private fun redact(s: String) = s.replace(secretRe) { "***" }

    private fun copyDiagnostics(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("letoy diagnostics", text))
        Toast.makeText(this, R.string.diagnostics_copied, Toast.LENGTH_SHORT).show()
    }

    /** 复制电脑侧 adb 接入命令（shell=进 Ubuntu，cli=直接进 letoy CLI） */
    private fun copyAttach(mode: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("letoy adb attach", RemoteProvider.hostCommand(mode)))
        Toast.makeText(this, R.string.adb_attach_copied, Toast.LENGTH_LONG).show()
    }

    private fun shareDiagnostics(text: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, getString(R.string.settings_diagnostics)))
    }

    private fun loadWorkerdVersion() {
        Thread {
            val version = runCatching {
                JSONObject(UdsClient.get(WorkerDaemon.socketFile(this@SettingsActivity), "/health"))
                    .optString("workerd").takeIf { it.isNotBlank() }
            }.getOrNull()
            main.post { if (version != null) workerdVersion = version }
        }.apply { isDaemon = true }.start()
    }

    /** 检查 .version → 有新版先弹确认，确认后停 workerd 重装 */
    private fun checkUpdate() {
        if (updating || RuntimeUpdate.inProgress || RuntimeUpdate.running) return
        // 流式中有轮在跑：更新会杀 workerd 硬断这轮（partial 不落库），拦下提示等答完
        if (RuntimeState.chatBusy) { updateLine = getString(R.string.update_busy); return }
        updating = true
        updateLine = getString(R.string.update_checking)
        Thread {
            val cur = RuntimeUpdate.currentVersion(this@SettingsActivity) ?: "?"
            val latest = RuntimeUpdate.checkLatest(this@SettingsActivity)
            main.post {
                when {
                    latest == null -> { updating = false; updateLine = getString(R.string.update_no_info) }
                    latest == cur -> { updating = false; updateLine = getString(R.string.update_latest_fmt, cur) }
                    // 不直接装：版本对比+影响说明进确认对话框，用户拍板
                    else -> { updating = false; pendingUpdate = cur to latest }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** 确认对话框的「安装」：这时才真正动运行时。 */
    private fun confirmUpdate() {
        val (cur, latest) = pendingUpdate ?: return
        pendingUpdate = null
        // 确认期间可能已开新一轮流式：复查
        if (RuntimeState.chatBusy) { updateLine = getString(R.string.update_busy); return }
        updating = true
        updateLine = getString(R.string.update_found_fmt, cur, latest)
        Thread {
            RuntimeState.status = "installing"
            RuntimeState.detail = getString(R.string.update_running)
            val err = RuntimeUpdate.update(this@SettingsActivity) { p: InstallProgress? ->
                RuntimeState.install = p
                RuntimeState.progress = p?.line() ?: ""
            }
            RuntimeState.install = null
            RuntimeState.progress = ""
            // 提前返回（流式中/已有更新在跑）时没人接手 status，别让它卡在 installing
            if (RuntimeState.status == "installing") RuntimeState.status = "running"
            val msg = if (err == null) getString(R.string.update_done_fmt, latest)
                else getString(R.string.update_fail_fmt, err)
            main.post {
                updating = false; updateLine = msg; loadWorkerdVersion()
                runtimeVersion = RuntimeUpdate.currentVersion(this@SettingsActivity)
            }
        }.apply { isDaemon = true }.start()
    }

}

internal class SettingsUi(val versionName: String, val workerdVersion: String, val runtimeVersion: String?,
    val updating: Boolean, val updateLine: String, val pendingUpdate: Pair<String, String>?,
    val repo: WorkerRepo, val currentWorker: String, val language: String,
    val sshOn: Boolean, val sshKeys: List<AuthorizedKeys.Entry>, val sshAlive: Boolean,
    val adbOn: Boolean, val adbAgent: Boolean, val bootOn: Boolean,
    val exportFiles: List<java.io.File>? = null,
    val caps: CapsSummary? = null, val devMode: Boolean = false)

internal class SettingsActions(val checkUpdate: () -> Unit, val confirmUpdate: () -> Unit,
    val dismissUpdate: () -> Unit, val back: () -> Unit, val openWorker: (String) -> Unit,
    val openTerminal: () -> Unit, val setLanguage: (String) -> Unit, val retry: () -> Unit,
    val restartRuntime: () -> Unit, val diagnostics: () -> String,
    val copyDiagnostics: (String) -> Unit, val shareDiagnostics: (String) -> Unit,
    val toggleSsh: (Boolean) -> Unit, val removeKey: (String) -> Unit,
    val toggleAdb: (Boolean) -> Unit, val repairAdb: () -> Unit,
    val toggleAdbAgent: (Boolean) -> Unit, val toggleBoot: (Boolean) -> Unit,
    val pickImport: () -> Unit = {}, val pickExport: () -> Unit = {},
    val exportFile: (java.io.File) -> Unit = {}, val dismissExport: () -> Unit = {},
    val copyAttach: (String) -> Unit = {},
    val openCaps: (String) -> Unit = {}, val setDevMode: (Boolean) -> Unit = {})

