package com.letoy.agent.android.setup

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.core.util.SpeedMeter
import com.letoy.agent.android.runtime.install.WorkerPacks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyPrimaryButton
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.SettingsDivider

private enum class WPhase { PENDING, DOWNLOADING, INSTALLING, VERIFYING, DONE, FAILED }

/** 安装协程挂在主线程独立作用域（不绑 Compose 生命周期，离开页面安装继续；
 *  真正阻塞 IO 经 withContext(Dispatchers.IO) 执行，所有 Compose state 与回调只在主线程写）。 */
private val workerInstallScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** 进程级共享安装态：中途离开重进 SetupActivity 能无缝看到当前进度与取消钮，不会撞锁死胡同。 */
private object WorkerInstallStore {
    var running by mutableStateOf(false)
    var rows by mutableStateOf<List<WRow>>(emptyList())
    var cancelRequested by mutableStateOf(false)
    var installLog by mutableStateOf<List<String>>(emptyList())
    var installedHint by mutableStateOf<Set<String>>(emptySet())
    var completionSeq by mutableIntStateOf(0)
    var lastSuccessIds by mutableStateOf<Set<String>?>(null)

    fun setRow(id: String, f: (WRow) -> WRow) {
        rows = rows.map { if (it.pack.id == id) f(it) else it }
    }
}

private data class WRow(
    val pack: WorkerPacks.Pack,
    val phase: WPhase = WPhase.PENDING,
    val done: Long = 0,
    val total: Long = 0,
    val speed: Long = 0,
    val error: String? = null,
)

private fun etaText(done: Long, total: Long, speed: Long): String? {
    if (speed <= 0 || total <= done) return null
    val s = (total - done) / speed
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        else -> "${s / 3600}h ${(s % 3600) / 60}m"
    }
}

/**
 * 首启/设置里的 Worker 勾选 + 下载页。runtime core 装完之后出现：
 * 默认勾 Claude，显示体积与合计；一个都不勾也能继续（只装 Linux）。
 *
 * 下载阶段跟 runtime 安装页一个语言：每个 worker 一行状态（等待/下载/解压/完成/失败），
 * 行内进度条 + 速度，顶部给总进度。
 */
@Composable
fun WorkerSetupScreen(
    onDone: (installed: Set<String>) -> Unit,
    onSkip: () -> Unit,
) {
    val ctx = LocalContext.current
    val appCtx = remember(ctx) { ctx.applicationContext }
    val main = remember { Handler(Looper.getMainLooper()) }
    var packs by remember { mutableStateOf<List<WorkerPacks.Pack>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf(setOf("claude")) }
    val running = WorkerInstallStore.running
    val rows = WorkerInstallStore.rows
    var installed by remember { mutableStateOf<Set<String>>(WorkerInstallStore.installedHint) }
    var loadGen by remember { mutableStateOf(0) }
    val cancelRequested = WorkerInstallStore.cancelRequested
    val installLog = WorkerInstallStore.installLog
    var termsPack by remember { mutableStateOf<WorkerPacks.Pack?>(null) }
    var confirmedTermIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val latestOnDone by rememberUpdatedState(onDone)
    // 记录进入页面时已存在的完成序号，只消费本页存活期间新完成的安装事件（避免对已销毁旧 Activity 回调）
    var handledSeq by remember { mutableIntStateOf(WorkerInstallStore.completionSeq) }

    // 进入页面时若未在安装中，清理上次残留的失败/取消记录与安装日志，防止跨页残留红字和旧按钮态
    LaunchedEffect(Unit) {
        if (!WorkerInstallStore.running) {
            WorkerInstallStore.rows = emptyList()
            WorkerInstallStore.installLog = emptyList()
            WorkerInstallStore.cancelRequested = false
        }
    }

    // 多选部分失败/取消时，实时同步 WorkerInstallStore.installedHint 避免已装好的项被重复下载
    LaunchedEffect(WorkerInstallStore.installedHint) {
        val hint = WorkerInstallStore.installedHint
        if (hint.isNotEmpty()) {
            installed = installed + hint
            selected = selected - hint
        }
    }

    LaunchedEffect(WorkerInstallStore.completionSeq) {
        val seq = WorkerInstallStore.completionSeq
        if (seq > handledSeq) {
            handledSeq = seq
            WorkerInstallStore.lastSuccessIds?.let { ids ->
                installed = ids
                latestOnDone(ids)
            }
        }
    }

    // 清单拉取要能重试；同时读已安装包——设置里“安装 Worker”不能把已装的 Claude 再下一遍
    LaunchedEffect(loadGen) {
        loading = true
        val (list, have) = withContext(Dispatchers.IO) {
            WorkerPacks.loadManifest(appCtx) to WorkerPacks.installed(appCtx).keys
        }
        packs = list
        installed = have
        WorkerInstallStore.installedHint = have
        selected = selected - have
        if (list.isNotEmpty() && list.none { it.id == "claude" }) selected = selected - "claude"
        loading = false
    }

    val totalSel = packs.filter { it.id in selected }.sumOf { it.bytes }
    val failed = rows.any { it.phase == WPhase.FAILED }
    val overallDone = rows.sumOf { it.done }
    val overallTotal = rows.sumOf { if (it.total > 0) it.total else it.pack.bytes }
    val finishedCount = rows.count { it.phase == WPhase.DONE }

    fun startInstall() {
        if (WorkerInstallStore.running) return
        val todo = packs.filter { it.id in selected && it.id !in installed }
        if (todo.isEmpty()) {
            onDone(installed)
            return
        }
        // 附带独立条款的第三方 CLI（如 agy / claude 等专有软件）：安装前逐项向用户展示许可与条款。
        todo.firstOrNull { it.terms.isNotBlank() && it.id !in confirmedTermIds }?.let {
            termsPack = it
            return
        }
        WorkerInstallStore.running = true
        WorkerInstallStore.cancelRequested = false
        WorkerInstallStore.installLog = emptyList()
        WorkerInstallStore.rows = todo.map { WRow(it) }
        val initialInstalled = installed
        workerInstallScope.launch {
            var ok = initialInstalled
            for (p in todo) {
                if (WorkerInstallStore.cancelRequested) break
                WorkerInstallStore.setRow(p.id) { it.copy(phase = WPhase.DOWNLOADING, error = null) }
                val meter = SpeedMeter()
                var lastUi = 0L
                val err = withContext(Dispatchers.IO) {
                    WorkerPacks.install(appCtx, p, { d, t ->
                        val now = SystemClock.elapsedRealtime()
                        val speed = if (d > 0L || t > 0L) meter.sample(now, d) else 0L
                        // 64KB 一个回调，不能每次都 setState；250ms 刷一次 UI，速度用 4 秒窗口。
                        if (now - lastUi >= 250 || (t > 0 && d >= t)) {
                            lastUi = now
                            main.post {
                                WorkerInstallStore.setRow(p.id) {
                                    // 防止迟到的进度回调覆盖已落定的 DONE/FAILED 终态
                                    if (it.phase == WPhase.DONE || it.phase == WPhase.FAILED) it
                                    else it.copy(
                                        phase = when {
                                            p.npm != null -> WPhase.INSTALLING
                                            t < 0 -> WPhase.INSTALLING
                                            t > 0 && d >= t -> WPhase.VERIFYING
                                            else -> WPhase.DOWNLOADING
                                        },
                                        done = d, total = if (t > 0) t else it.total,
                                        speed = speed)
                                }
                            }
                        }
                    }, cancelled = { WorkerInstallStore.cancelRequested }, onLog = { line ->
                        main.post { WorkerInstallStore.installLog = (WorkerInstallStore.installLog + line).takeLast(8) }
                    })
                }
                if (err == null) ok = ok + p.id
                WorkerInstallStore.setRow(p.id) { it.copy(phase = if (err == null) WPhase.DONE else WPhase.FAILED, error = err) }
                if (err == WorkerPacks.CANCELLED) {
                    WorkerInstallStore.rows = WorkerInstallStore.rows.map {
                        if (it.phase == WPhase.PENDING) it.copy(phase = WPhase.FAILED, error = WorkerPacks.CANCELLED)
                        else it
                    }
                    break
                }
            }
            if (WorkerInstallStore.cancelRequested) {
                WorkerInstallStore.rows = WorkerInstallStore.rows.map {
                    if (it.phase == WPhase.PENDING) it.copy(phase = WPhase.FAILED, error = WorkerPacks.CANCELLED)
                    else it
                }
            }
            WorkerInstallStore.installedHint = ok
            WorkerInstallStore.running = false
            if (!WorkerInstallStore.cancelRequested && WorkerInstallStore.rows.none { it.phase == WPhase.FAILED }) {
                WorkerInstallStore.lastSuccessIds = ok
                WorkerInstallStore.completionSeq++
            }
        }
    }

    // 下载/取消收尾期间持续拦截返回键，防止双击返回直接绕过退出
    BackHandler(enabled = running) {
        if (!cancelRequested) WorkerInstallStore.cancelRequested = true
    }

    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Spacer(Modifier.height(28.dp))
            Text(stringResource(if (running) R.string.worker_install_title else R.string.worker_setup_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(if (running) R.string.worker_install_sub else R.string.worker_setup_sub),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(20.dp))

            when {
                loading -> LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp))
                packs.isEmpty() -> SettingsCard {
                    Column(Modifier.padding(20.dp)) {
                        Text(stringResource(R.string.worker_setup_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        LetoyTextButton(onClick = { loadGen++ }) {
                            Text(stringResource(R.string.worker_setup_retry))
                        }
                    }
                }
                running -> {
                    // 总进度
                    if (overallTotal > 0) {
                        if (overallDone == 0L) {
                            // 还在连 npm/解析依赖：用不确定进度条动起来，别让用户以为卡死
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant)
                        } else {
                            LinearProgressIndicator(
                                progress = {
                                    val p = (overallDone.toFloat() / overallTotal).coerceIn(0f, 1f)
                                    // 全部完成前别显示 100%（下载完还要解压）
                                    if (finishedCount < rows.size) p.coerceAtMost(0.99f) else 1f
                                },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant)
                        }
                        val rawPct = if (overallTotal > 0)
                            (overallDone * 100 / overallTotal).toInt().coerceIn(0, 100) else 0
                        val overallPct = if (finishedCount < rows.size) rawPct.coerceAtMost(99) else 100
                        Text(stringResource(R.string.worker_progress_overall_fmt, overallPct, finishedCount, rows.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(top = 6.dp))
                        Spacer(Modifier.height(14.dp))
                    }
                    SettingsCard(padded = false) {
                        rows.forEachIndexed { i, row ->
                            if (i > 0) SettingsDivider()
                            WorkerProgressRow(row)
                        }
                    }
                }
                else -> SettingsCard(padded = false) {
                    packs.forEachIndexed { i, p ->
                        if (i > 0) SettingsDivider()
                        WorkerRow(
                            pack = p,
                            checked = p.id in selected,
                            disabled = p.id in installed,
                            installed = p.id in installed,
                            error = rows.firstOrNull { it.pack.id == p.id }?.error,
                            onClick = {
                                selected = if (p.id in selected) selected - p.id else selected + p.id
                            })
                    }
                }
            }
            if ((running || failed) && installLog.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                SettingsCard {
                    Text(stringResource(R.string.worker_install_log_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(installLog.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 8)
                }
            }
            if (!running) Spacer(Modifier.height(20.dp))
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 18.dp)) {
            LetoyPrimaryButton(
                text = when {
                    running -> stringResource(R.string.worker_setup_installing)
                    failed -> stringResource(R.string.worker_setup_retry)
                    selected.isEmpty() -> stringResource(R.string.worker_setup_continue)
                    else -> stringResource(R.string.worker_setup_install_fmt, fmtBytes(totalSel))
                },
                onClick = { startInstall() },
                enabled = !running && !loading && packs.isNotEmpty())
            Spacer(Modifier.height(10.dp))
            if (running) {
                LetoyTextButton(onClick = { WorkerInstallStore.cancelRequested = true }, enabled = !cancelRequested,
                    modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (cancelRequested) R.string.worker_setup_cancelling
                        else R.string.worker_setup_cancel))
                }
            } else {
                LetoyTextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.worker_setup_skip))
                }
            }
        }
    }
    }
    termsPack?.let { p ->
        LetoyDialog(
            onDismissRequest = { termsPack = null },
            title = { Text(stringResource(R.string.worker_terms_title_fmt, p.label)) },
            text = {
                Column {
                    Text(stringResource(R.string.worker_terms_body_fmt,
                        p.license.ifBlank { "proprietary" }, p.terms))
                    if (p.terms.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        LetoyTextButton(onClick = {
                            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.terms))) }
                        }) { Text(p.terms) }
                    }
                }
            },
            confirmButton = {
                LetoyTextButton(onClick = {
                    confirmedTermIds = confirmedTermIds + p.id
                    termsPack = null
                    startInstall()
                }) { Text(stringResource(R.string.worker_terms_agree)) }
            },
            dismissButton = {
                LetoyTextButton(onClick = { termsPack = null }) {
                    Text(stringResource(R.string.worker_terms_cancel))
                }
            })
    }
}

/** 运行中的一行：图标 + 名字 + 状态/速度 + 行内进度条 */
@Composable
private fun WorkerProgressRow(row: WRow) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.width(26.dp), contentAlignment = Alignment.TopStart) {
            when (row.phase) {
                WPhase.DONE -> Text("✓", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = Color(0xFF2F7D50))
                WPhase.FAILED -> Text("!", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                WPhase.PENDING -> Text("○", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.outlineVariant)
                else -> CircularProgressIndicator(
                    modifier = Modifier.padding(top = 3.dp).size(15.dp),
                    strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(row.pack.label, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (row.phase == WPhase.PENDING) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface)
            Text(
                when (row.phase) {
                    WPhase.PENDING -> stringResource(R.string.worker_status_pending)
                    WPhase.DOWNLOADING -> {
                        val pct = if (row.total > 0) (row.done * 100 / row.total).toInt() else 0
                        val speed = if (row.speed > 0) " · ${SpeedMeter.format(row.speed)}" else ""
                        val eta = etaText(row.done, row.total, row.speed)?.let {
                            " · " + stringResource(R.string.worker_progress_eta_fmt, it)
                        } ?: ""
                        "$pct%  " + stringResource(R.string.worker_progress_downloaded_fmt,
                            fmtBytes(row.done), fmtBytes(row.total)) + speed + eta
                    }
                    WPhase.INSTALLING -> if (row.done <= 0)
                        stringResource(R.string.worker_status_installing_connecting)
                    else stringResource(R.string.worker_status_installing_fmt,
                        fmtBytes(row.done), fmtBytes(row.total))
                    WPhase.VERIFYING -> stringResource(R.string.worker_status_verifying)
                    WPhase.DONE -> stringResource(R.string.worker_setup_row_installed)
                    WPhase.FAILED -> when (row.error) {
                        WorkerPacks.CANCELLED -> stringResource(R.string.worker_setup_cancelled)
                        else -> row.error ?: stringResource(R.string.worker_setup_retry)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = when (row.phase) {
                    WPhase.FAILED -> MaterialTheme.colorScheme.error
                    WPhase.PENDING -> MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(top = 2.dp))
            if (row.phase == WPhase.DOWNLOADING && row.total > 0) {
                LinearProgressIndicator(
                    progress = { (row.done.toFloat() / row.total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(4.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant)
            }
        }
    }
}

@Composable
private fun WorkerRow(
    pack: WorkerPacks.Pack,
    checked: Boolean,
    disabled: Boolean,
    installed: Boolean,
    error: String?,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !disabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val mark = when {
            installed -> "✓"
            checked -> "●"
            else -> "○"
        }
        val okGreen = if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF66BB6A) else Color(0xFF2F7D50)
        Text(mark, style = MaterialTheme.typography.titleMedium,
            color = when {
                installed -> okGreen
                checked -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.outline
            })
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(pack.label, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface)
            val displayErr = if (error == WorkerPacks.CANCELLED) stringResource(R.string.worker_setup_cancelled) else error
            Text(
                when {
                    installed -> stringResource(R.string.worker_setup_row_installed)
                    displayErr != null -> displayErr
                    pack.version.isNotBlank() -> "${pack.version} · ${fmtBytes(pack.bytes)}"
                    else -> fmtBytes(pack.bytes)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (displayErr != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}

private fun fmtBytes(b: Long): String = when {
    b <= 0 -> "—"
    b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
    else -> "%d MB".format(b / 1_000_000)
}
