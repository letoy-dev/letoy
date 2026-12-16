package com.letoy.agent.android.caps

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.ui.theme.floatingColor
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.material3.Surface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.Spring
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.fadingEdges
import com.letoy.agent.android.ui.LetoyActionButton
import com.letoy.agent.android.ui.LetoyChip
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoySwitch
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.NoteText
import com.letoy.agent.android.ui.SettingsDivider
import com.letoy.agent.android.ui.SettingsRow
import com.letoy.agent.android.ui.SettingsSection

/** 材料 id → 展示名（workerd 已给 name，这里只做兜底） */
private fun matName(id: String, materials: List<MaterialInfo>) =
    materials.firstOrNull { it.id == id }?.name ?: id

private fun moduleIcon(icon: String) = when (icon) {
    "phone" -> LetoyIcons.Phone
    "server" -> LetoyIcons.Laptop
    "git" -> LetoyIcons.Terminal
    else -> LetoyIcons.Package
}

/** 启用闸门：缺材料时直接在这里装，装完自动重试启用 */
@Composable
internal fun EnableGateDialog(
    module: ModuleInfo, missing: List<MissingMaterial>, sessionId: String?,
    onDismiss: () -> Unit, onDone: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf(0) }
    var err by remember { mutableStateOf<String?>(null) }
    fun retryEnable() {
        ModulesRepo.enableChecked(ctx, module.id, true, sessionId) { r ->
            busy = false
            if (r.ok) onDone()
            else err = when (r.error) {
                "missing_materials" -> ctx.getString(R.string.module_gate_still_missing)
                "verify_failed" -> ctx.getString(R.string.module_gate_verify_failed_fmt, r.output.take(300))
                else -> r.error ?: ctx.getString(R.string.module_gate_enable_failed)
            }
        }
    }
    fun installAt(i: Int) {
        if (i >= missing.size) { retryEnable(); return }
        current = i
        val m = missing[i]
        if (!m.installable) { err = ctx.getString(R.string.module_gate_manual_fmt, m.name); busy = false; return }
        ModulesRepo.installMaterial(ctx, m.id,
            onUpdate = { _, _ -> },
            done = { e -> if (e != null) { busy = false; err = e } else installAt(i + 1) })
    }
    LetoyDialog(onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.module_gate_title)) },
        text = {
            Column {
                Text(stringResource(R.string.module_gate_body, module.name))
                val manualTag = stringResource(R.string.module_gate_manual_tag)
                missing.forEachIndexed { i, m ->
                    Text("· ${m.name}${if (m.sizeMb > 0) "  " + fmtSize(m.sizeMb) else ""}" +
                        if (!m.installable) manualTag else "",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                        color = if (i == current && busy) MaterialTheme.colorScheme.tertiary
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (busy) Text(stringResource(R.string.module_gate_installing, missing.getOrNull(current)?.name ?: ""),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                err?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            LetoyTextButton(onClick = { busy = true; err = null; installAt(0) }, enabled = !busy) {
                Text(stringResource(R.string.module_gate_install))
            }
        },
        dismissButton = {
            LetoyTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(android.R.string.cancel)) }
        })
}

private fun fmtSize(mb: Int): String =
    if (mb >= 1024) String.format(java.util.Locale.US, "%.1f GB", mb / 1024f) else "$mb MB"

private fun missingCount(m: ModuleInfo, materials: List<MaterialInfo>) =
    m.requires.count { id -> materials.firstOrNull { it.id == id }?.ok == false }

@Composable
private fun ModuleRow(m: ModuleInfo, materials: List<MaterialInfo>,
                      onOpen: () -> Unit, onToggle: (Boolean) -> Unit) {
    val miss = missingCount(m, materials)
    Row(Modifier.fillMaxWidth().clickable(onClick = onOpen)
        .padding(start = 20.dp, end = 14.dp, top = 13.dp, bottom = 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(moduleIcon(m.icon), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(m.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (m.tagline.isNotBlank()) Text(m.tagline, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (miss == 0) stringResource(R.string.module_materials_ok)
                else stringResource(R.string.module_materials_missing, miss),
                style = MaterialTheme.typography.labelSmall,
                color = if (miss == 0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.width(8.dp))
        LetoySwitch(checked = m.enabled, onCheckedChange = onToggle)
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline,
        modifier = modifier.padding(start = 6.dp, top = 10.dp, bottom = 2.dp))
}

/** 单个模块卡：列表/分组都用它，配合 animateItem 做「已启用↔可启用」的滑动 */
@Composable
private fun ModuleCard(m: ModuleInfo, materials: List<MaterialInfo>,
                       onOpen: () -> Unit, onToggle: (Boolean) -> Unit,
                       modifier: Modifier = Modifier) {
    val miss = missingCount(m, materials)
    Surface(shape = RoundedCornerShape(20.dp), color = floatingColor(),
        modifier = modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(moduleIcon(m.icon), null, Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(m.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (m.tagline.isNotBlank()) Text(m.tagline, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (miss == 0) stringResource(R.string.module_materials_ok)
                    else stringResource(R.string.module_materials_missing, miss),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (miss == 0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.width(8.dp))
            LetoySwitch(checked = m.enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
internal fun ModuleLibraryPage(
    modules: List<ModuleInfo>, materials: List<MaterialInfo>, loading: Boolean,
    loadError: String? = null, onRetry: () -> Unit = {},
    onBack: () -> Unit, onOpen: (ModuleInfo) -> Unit, onToggle: (ModuleInfo, Boolean) -> Unit,
    onCreate: () -> Unit,
) {
    val enabled = modules.filter { it.enabled }
    val available = modules.filter { !it.enabled && it.builtin }
    // 已启用的自定义模块已经出现在「已启用」里；这里只列未启用的，避免同一个 key 出现两次（会崩）
    val mine = modules.filter { !it.builtin && !it.enabled }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var aiOpen by remember { mutableStateOf(false) }
    var aiPrompt by remember { mutableStateOf("") }
    var aiBusy by remember { mutableStateOf(false) }
    var aiErr by remember { mutableStateOf<String?>(null) }
    var aiWorker by remember { mutableStateOf(com.letoy.agent.android.core.prefs.WorkerPrefs.get(ctx)) }
    var aiProvider by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(aiOpen) {
        if (!aiOpen) return@LaunchedEffect
        ModulesRepo.loadGenOptions(ctx) {
            if (aiProvider == null) {
                aiProvider = ModulesRepo.genProviders.firstOrNull { it.worker == aiWorker && it.active }?.id
                    ?: ModulesRepo.genProviders.firstOrNull { it.worker == aiWorker }?.id
            }
        }
    }
    val myProviders = ModulesRepo.genProviders.filter { it.worker == aiWorker }
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(Modifier.fillMaxSize()) {
        if (loading) {
            Box(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        } else if (loadError != null) {
            Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.providers_err_fmt, loadError),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(10.dp))
                    LetoyTextButton(onClick = onRetry) { Text(stringResource(R.string.providers_retry)) }
                }
            }
        } else {
        // 整页一个 LazyColumn：模块卡在「已启用 / 可启用 / 我的模块」之间换组时，
        // LazyItem 的 key 不变，animateItem 会把它从旧位置滑到新位置。
        LazyColumn(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = topInset + 4.dp, bottom = bottomInset + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "note") {
                Text(stringResource(R.string.module_lib_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
            }
            if (enabled.isNotEmpty()) {
                item(key = "h-enabled") {
                    SectionLabel(stringResource(R.string.module_section_enabled), Modifier.animateItem(
                        fadeInSpec = tween(200),
                        placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        fadeOutSpec = tween(160)))
                }
                items(enabled, key = { it.id }) { m ->
                    ModuleCard(m, materials, { onOpen(m) }, { onToggle(m, it) },
                        Modifier.animateItem(fadeInSpec = tween(220),
                            placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                            fadeOutSpec = tween(150)))
                }
            }
            if (available.isNotEmpty()) {
                item(key = "h-available") {
                    SectionLabel(stringResource(R.string.module_section_available), Modifier.animateItem(
                        fadeInSpec = tween(200),
                        placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        fadeOutSpec = tween(160)))
                }
                items(available, key = { it.id }) { m ->
                    ModuleCard(m, materials, { onOpen(m) }, { onToggle(m, it) },
                        Modifier.animateItem(fadeInSpec = tween(220),
                            placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                            fadeOutSpec = tween(150)))
                }
            }
            if (mine.isNotEmpty()) {
                item(key = "h-mine") {
                    SectionLabel(stringResource(R.string.module_section_mine), Modifier.animateItem(
                        fadeInSpec = tween(200),
                        placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        fadeOutSpec = tween(160)))
                }
                items(mine, key = { it.id }) { m ->
                    ModuleCard(m, materials, { onOpen(m) }, { onToggle(m, it) },
                        Modifier.animateItem(fadeInSpec = tween(220),
                            placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                            fadeOutSpec = tween(150)))
                }
            }
            item(key = "note2") {
                // 底部说明也要带 animateItem：否则标题消失、卡片上移时，它没有位移动画，会「跳」一下
                Text(stringResource(R.string.module_material_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(200),
                        placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        fadeOutSpec = tween(160))
                        .padding(horizontal = 4.dp, vertical = 10.dp))
            }
        }
        }
        SettingsHeader(stringResource(R.string.module_title), onBack) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LetoyTextButton(onClick = { aiOpen = true }) { Text(stringResource(R.string.module_ai)) }
                LetoyActionButton(stringResource(R.string.module_new), onClick = onCreate)
            }
        }
    }
    if (aiOpen) LetoyDialog(onDismissRequest = { if (!aiBusy) aiOpen = false },
        title = { Text(stringResource(R.string.module_ai_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.module_ai_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                LetoyField(aiPrompt, { aiPrompt = it; aiErr = null },
                    label = stringResource(R.string.module_ai_field), minLines = 3)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.module_ai_worker), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline)
                Row(Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModulesRepo.genWorkers.forEach { w ->
                        LetoyChip(selected = w == aiWorker, onClick = {
                            aiWorker = w
                            aiProvider = ModulesRepo.genProviders.firstOrNull { it.worker == w && it.active }?.id
                                ?: ModulesRepo.genProviders.firstOrNull { it.worker == w }?.id
                        }, label = { Text(w) })
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.module_ai_provider), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline)
                if (myProviders.isEmpty()) {
                    Text(stringResource(R.string.module_ai_no_provider), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                } else {
                    Row(Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        myProviders.forEach { p ->
                            val lbl = if (p.model.isNotBlank()) "${p.name} · ${p.model}" else p.name
                            LetoyChip(selected = p.id == aiProvider, onClick = { aiProvider = p.id },
                                label = { Text(lbl) })
                        }
                    }
                }
                if (aiBusy) Text(stringResource(R.string.module_ai_working),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                aiErr?.let { Text(stringResource(R.string.module_ai_failed, it.take(200)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            LetoyTextButton(enabled = !aiBusy && aiPrompt.isNotBlank() && myProviders.isNotEmpty(), onClick = {
                aiBusy = true; aiErr = null
                ModulesRepo.generate(ctx, "module", aiPrompt.trim(), aiWorker, aiProvider) { id, _, err ->
                    aiBusy = false
                    if (id != null) {
                        aiOpen = false; aiPrompt = ""
                        ModulesRepo.modules.find { it.id == id }?.let(onOpen)
                    } else aiErr = err
                }
            }) { Text(stringResource(R.string.module_ai_generate)) }
        },
        dismissButton = { LetoyTextButton(onClick = { aiOpen = false }, enabled = !aiBusy) {
            Text(stringResource(android.R.string.cancel)) } })
}

@Composable
internal fun ModuleDetailPage(
    module: ModuleInfo, materialsIn: List<MaterialInfo>,
    onBack: () -> Unit, onToggle: (Boolean) -> Unit, onEdit: () -> Unit,
) {
    // 直接读仓库状态，避免上层快照导致「安装中」被漏掉
    val materials = ModulesRepo.materials.ifEmpty { materialsIn }
    val miss = missingCount(module, materials)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var installing by remember { mutableStateOf<String?>(null) }
    var confirmInstall by remember { mutableStateOf<MaterialInfo?>(null) }
    var uninstallTarget by remember { mutableStateOf<MaterialInfo?>(null) }
    var uninstallErr by remember { mutableStateOf<String?>(null) }
    var logDialog by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var verifyResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var installLog by remember { mutableStateOf("") }
    var installErr by remember { mutableStateOf<String?>(null) }
    // 每次进详情都重拉一次：否则从列表再进来用的是缓存，running 的任务看不到
    LaunchedEffect(module.id) { ModulesRepo.reload(ctx) }
    // 直接轮询 workerd 的任务快照：不依赖上层刷新的时机，退出页面再进来也能看到「安装中」
    var liveJobs by remember { mutableStateOf<Map<String, com.letoy.agent.android.caps.InstallJob>>(emptyMap()) }
    LaunchedEffect(module.id) {
        var prevRunning = emptySet<String>()
        while (true) {
            val jobs = ModulesRepo.installJobs(ctx)
            if (jobs != null) {
                liveJobs = jobs
                val running = jobs.filterValues { it.state == "running" }.keys
                if (running != prevRunning) ModulesRepo.reload(ctx)
                prevRunning = running
            }
            kotlinx.coroutines.delay(1200)
        }
    }
    fun startInstall(id: String) {
        installErr = null; installLog = ""
        installing = id
        ModulesRepo.installMaterial(ctx, id,
            onUpdate = { _, log -> installLog = log.takeLast(120) },
            done = { err -> installing = null; installErr = err })
    }
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = topInset + 4.dp, bottom = 24.dp).navigationBarsPadding()) {
            NoteText(module.tagline.ifBlank { stringResource(R.string.module_detail_no_tagline) })
            SettingsSection(stringResource(R.string.module_detail_enable), first = true)
            SettingsCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.module_detail_default_on),
                            style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.module_detail_default_on_sub),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    LetoySwitch(checked = module.enabled, onCheckedChange = onToggle)
                }
            }
            if (module.enabled && module.sessionScoped) {
                NoteText(stringResource(R.string.module_session_scoped_hint))
            }
            SettingsSection(stringResource(R.string.module_detail_materials))
            SettingsCard(padded = false) {
                if (module.requires.isEmpty()) {
                    Text(stringResource(R.string.module_no_materials),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp))
                } else {
                    module.requires.forEachIndexed { i, id ->
                        if (i > 0) SettingsDivider()
                        val mat = materials.firstOrNull { it.id == id }
                        val sub = buildString {
                            append(when {
                                mat == null -> stringResource(R.string.module_mat_unknown)
                                mat.ok -> stringResource(R.string.module_mat_ready)
                                else -> stringResource(R.string.module_mat_missing)
                            })
                            if (mat != null && !mat.ok) {
                                append(" · ")
                                append(fmtSize(mat.sizeMb))
                            }
                            if (mat != null && mat.usedBy.isNotEmpty()) {
                                append(" · ")
                                append(stringResource(R.string.module_material_refs, mat.usedBy.size))
                            }
                        }
                        val shownName = matName(id, materials) +
                            (mat?.version?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "")
                        SettingsRow(shownName, sub, trailing = {
                            val live = liveJobs[id]
                            when {
                                live?.state == "running" || (mat != null && mat.installing) || installing == id ->
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                mat != null && !mat.ok && mat.installable -> LetoyActionButton(
                                    stringResource(R.string.module_material_install),
                                    onClick = {
                                        if (mat.sizeMb >= 500) confirmInstall = mat else startInstall(id)
                                    })
                                mat != null && mat.ok && mat.uninstallable -> LetoyTextButton(
                                    onClick = { uninstallTarget = mat }) {
                                    Text(stringResource(R.string.module_material_uninstall),
                                        color = MaterialTheme.colorScheme.error)
                                }
                            }
                        })
                    }
                }
            }
            if (miss > 0) NoteText(stringResource(R.string.module_missing_hint))
            uninstallErr?.let { NoteText(stringResource(R.string.module_material_uninstall_failed, it)) }
            val myLive = liveJobs.filterKeys { it in module.requires }
            val anyLive = myLive.values.firstOrNull { it.state == "running" }
            if (installing != null || anyLive != null) {
                NoteText(stringResource(R.string.module_install_running, anyLive?.log?.takeLast(120) ?: installLog))
            }
            val liveFailed = myLive.values.firstOrNull { it.state == "failed" }
            when {
                installErr != null -> NoteText(stringResource(R.string.module_install_failed, installErr!!))
                liveFailed != null -> {
                    NoteText(stringResource(R.string.module_install_failed, liveFailed.log.takeLast(300)))
                    LetoyTextButton(onClick = { logDialog = liveFailed.log }) {
                        Text(stringResource(R.string.module_install_view_log))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                LetoyActionButton(stringResource(R.string.module_verify), enabled = !verifying,
                    busy = verifying, onClick = {
                        verifying = true; verifyResult = null
                        ModulesRepo.verifyModule(ctx, module.id) { ok, out ->
                            verifying = false; verifyResult = ok to out
                        }
                    })
                verifyResult?.let { (ok, out) ->
                    Text(if (ok) stringResource(R.string.module_verify_ok)
                         else stringResource(R.string.module_verify_failed, out.takeLast(300)),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error)
                }
            }
            SettingsSection(stringResource(R.string.module_detail_permissions))
            SettingsCard {
                Text(module.permissions.joinToString(" · ").ifBlank { "—" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (module.safety.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.module_detail_safety), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(module.safety.joinToString("\n"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            NoteText(stringResource(R.string.module_permission_note))
            SettingsSection(stringResource(R.string.module_detail_prompt))
            SettingsCard {
                Text(module.prompt, style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            NoteText(stringResource(R.string.module_inject_note))
        }
        SettingsHeader(module.name, onBack) {
            if (module.editable) LetoyActionButton(stringResource(R.string.module_edit), onClick = onEdit)
        }
    }
    logDialog?.let { log ->
        LetoyDialog(onDismissRequest = { logDialog = null },
            title = { Text(stringResource(R.string.module_install_log_title)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(log, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = { LetoyTextButton(onClick = { logDialog = null }) {
                Text(stringResource(android.R.string.ok)) } })
    }
    uninstallTarget?.let { mat ->
        LetoyDialog(onDismissRequest = { uninstallTarget = null },
            title = { Text(stringResource(R.string.module_material_uninstall)) },
            text = { Text(stringResource(R.string.module_material_uninstall_confirm, mat.name)) },
            confirmButton = {
                LetoyTextButton(onClick = {
                    uninstallTarget = null; uninstallErr = null
                    ModulesRepo.uninstallMaterial(ctx, mat.id) { err -> uninstallErr = err }
                }) { Text(stringResource(R.string.module_material_uninstall), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                LetoyTextButton(onClick = { uninstallTarget = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            })
    }
    confirmInstall?.let { mat ->
        LetoyDialog(onDismissRequest = { confirmInstall = null },
            title = { Text(stringResource(R.string.module_material_install)) },
            text = { Text(stringResource(R.string.module_install_confirm, fmtSize(mat.sizeMb))) },
            confirmButton = {
                LetoyTextButton(onClick = {
                    confirmInstall = null
                    startInstall(mat.id)
                }) { Text(stringResource(R.string.module_material_install)) }
            },
            dismissButton = {
                LetoyTextButton(onClick = { confirmInstall = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            })
    }
}

@Composable
internal fun ModuleEditorPage(
    existing: ModuleInfo?, materials: List<MaterialInfo>,
    onBack: () -> Unit,
    onSave: (String, String, String, List<String>, List<String>, String, (String?) -> Unit) -> Unit,
    onDelete: ((String?) -> Unit) -> Unit,
) {
    var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var tagline by remember(existing?.id) { mutableStateOf(existing?.tagline.orEmpty()) }
    var prompt by remember(existing?.id) { mutableStateOf(existing?.prompt.orEmpty()) }
    var verify by remember(existing?.id) { mutableStateOf(existing?.verify.orEmpty()) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var matDialog by remember { mutableStateOf(false) }
    var matName by remember { mutableStateOf("") }
    var matInstall by remember { mutableStateOf("") }
    var matCheck by remember { mutableStateOf("") }
    var matUninstall by remember { mutableStateOf("") }
    var matEnv by remember { mutableStateOf("") }
    var matDir by remember { mutableStateOf("") }
    var matDesc by remember { mutableStateOf("") }
    var matAiBusy by remember { mutableStateOf(false) }
    var matAiErr by remember { mutableStateOf<String?>(null) }
    var matErr by remember { mutableStateOf<String?>(null) }
    var requires by remember(existing?.id) { mutableStateOf(existing?.requires.orEmpty().toSet()) }
    var perms by remember(existing?.id) { mutableStateOf(existing?.permissions.orEmpty().toSet()) }
    var saving by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val dirty = name != existing?.name.orEmpty() ||
        tagline != existing?.tagline.orEmpty() ||
        prompt != existing?.prompt.orEmpty() ||
        verify != existing?.verify.orEmpty() ||
        requires != existing?.requires.orEmpty().toSet() ||
        perms != existing?.permissions.orEmpty().toSet()
    val requestBack = {
        if (!saving) {
            if (dirty) confirmDiscard = true else onBack()
        }
    }
    androidx.activity.compose.BackHandler(enabled = saving || dirty) { requestBack() }
    val canSave = name.isNotBlank() && prompt.isNotBlank() && !saving
    val permLabels = listOf("screen.read" to R.string.module_perm_screen, "input.tap" to R.string.module_perm_tap,
        "network" to R.string.module_perm_net, "files.read" to R.string.module_perm_read,
        "files.write" to R.string.module_perm_write, "shell" to R.string.module_perm_shell)

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = topInset + 4.dp, bottom = 24.dp).navigationBarsPadding().imePadding()) {
            SettingsCard {
                LetoyField(name, { name = it; err = null },
                    label = stringResource(R.string.module_field_name), singleLine = true)
                Spacer(Modifier.height(12.dp))
                LetoyField(tagline, { tagline = it; err = null },
                    label = stringResource(R.string.module_field_tagline), singleLine = true)
                Spacer(Modifier.height(12.dp))
                LetoyField(prompt, { prompt = it; err = null },
                    label = stringResource(R.string.module_field_prompt), minLines = 4)
                Spacer(Modifier.height(12.dp))
                LetoyField(verify, { verify = it; err = null },
                    label = stringResource(R.string.module_field_verify),
                    singleLine = true)
                err?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.module_save_failed, it),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
            SettingsSection(stringResource(R.string.module_field_requires))
            SettingsCard {
                if (materials.isEmpty()) Text("—", color = MaterialTheme.colorScheme.onSurfaceVariant)
                val missingSuffix = stringResource(R.string.module_chip_missing_suffix)
                FlowRowCompatible(materials) { m ->
                    LetoyChip(selected = m.id in requires, onClick = {
                        requires = if (m.id in requires) requires - m.id else requires + m.id
                    }, label = { Text(m.name + if (m.ok) "" else missingSuffix) })
                }
                Spacer(Modifier.height(10.dp))
                LetoyTextButton(onClick = { matDialog = true }) {
                    Text(stringResource(R.string.module_material_custom))
                }
            }
            SettingsSection(stringResource(R.string.module_field_permissions))
            SettingsCard {
                FlowRowCompatible(permLabels) { (id, label) ->
                    LetoyChip(selected = id in perms, onClick = {
                        perms = if (id in perms) perms - id else perms + id
                    }, label = { Text(stringResource(label)) })
                }
            }
            if (existing != null) {
                Spacer(Modifier.height(20.dp))
                LetoyTextButton(onClick = { confirmDelete = true }) {
                    Text(stringResource(R.string.module_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        SettingsHeader(stringResource(if (existing == null) R.string.module_editor_new else R.string.module_editor_edit),
            requestBack) {
            LetoyActionButton(stringResource(R.string.module_save), enabled = canSave, busy = saving, onClick = {
                saving = true; err = null
                onSave(name.trim(), tagline.trim(), prompt.trim(), requires.toList(), perms.toList(), verify.trim()) {
                    saving = false; err = it
                }
            })
        }
    }
    if (confirmDiscard) LetoyDialog(
        onDismissRequest = { confirmDiscard = false },
        title = { Text(stringResource(if (existing == null) R.string.module_editor_new else R.string.module_editor_edit)) },
        text = { Text(stringResource(R.string.ui_discard_changes)) },
        confirmButton = {
            LetoyTextButton(onClick = { confirmDiscard = false; onBack() }) {
                Text(stringResource(android.R.string.ok), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            LetoyTextButton(onClick = { confirmDiscard = false }) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
    if (matDialog) LetoyDialog(
        onDismissRequest = { matDialog = false },
        title = { Text(stringResource(R.string.module_material_custom)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LetoyField(matName, { matName = it; matErr = null },
                    label = stringResource(R.string.module_material_name), singleLine = true)
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        LetoyField(matDesc, { matDesc = it; matAiErr = null },
                            label = stringResource(R.string.module_material_desc), singleLine = true)
                    }
                    LetoyTextButton(enabled = !matAiBusy && (matDesc.isNotBlank() || matName.isNotBlank()),
                        onClick = {
                            matAiBusy = true; matAiErr = null
                            ModulesRepo.generateDraft(ctx, "material",
                                matDesc.ifBlank { matName }.trim(),
                                com.letoy.agent.android.core.prefs.WorkerPrefs.get(ctx), null) { o, err ->
                                matAiBusy = false
                                if (o == null) { matAiErr = err; return@generateDraft }
                                matInstall = o.optString("install")
                                matCheck = o.optString("check")
                                matUninstall = o.optString("uninstall")
                                o.optJSONObject("env")?.let { e ->
                                    matEnv = e.keys().asSequence().joinToString("\n") { "$it=${e.optString(it)}" }
                                }
                            }
                        }) { Text(if (matAiBusy) stringResource(R.string.module_ai_working) else stringResource(R.string.module_material_ai)) }
                }
                if (matAiErr != null) Text(stringResource(R.string.module_ai_failed, matAiErr!!.take(160)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                LetoyField(matInstall, { matInstall = it; matErr = null },
                    label = stringResource(R.string.module_material_install_script), minLines = 2)
                Spacer(Modifier.height(10.dp))
                LetoyField(matCheck, { matCheck = it; matErr = null },
                    label = stringResource(R.string.module_material_check_script), singleLine = true)
                Spacer(Modifier.height(10.dp))
                LetoyField(matUninstall, { matUninstall = it; matErr = null },
                    label = stringResource(R.string.module_material_uninstall_script), minLines = 2)
                Spacer(Modifier.height(10.dp))
                LetoyField(matEnv, { matEnv = it; matErr = null },
                    label = stringResource(R.string.module_material_env), minLines = 2)
                Spacer(Modifier.height(10.dp))
                LetoyField(matDir, { matDir = it; matErr = null },
                    label = stringResource(R.string.module_material_dir), singleLine = true)
                matErr?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            LetoyTextButton(onClick = {
                matErr = null
                val envMap = matEnv.lines().mapNotNull { line ->
                    val i = line.indexOf('=')
                    if (i <= 0 || line.startsWith("#")) null
                    else line.substring(0, i).trim() to line.substring(i + 1).trim()
                }.toMap()
                ModulesRepo.createMaterial(ctx, matName.trim(), matInstall.trim(),
                    matCheck.trim(), matUninstall.trim(), envMap, matDir.trim()) { err ->
                    if (err == null) { matDialog = false; matName = ""; matInstall = ""; matCheck = ""; matUninstall = ""; matEnv = ""; matDir = "" }
                    else matErr = err
                }
            }) { Text(stringResource(R.string.module_save)) }
        },
        dismissButton = { LetoyTextButton(onClick = { matDialog = false }) {
            Text(stringResource(android.R.string.cancel)) } })
    if (confirmDelete && existing != null) LetoyDialog(
        onDismissRequest = { confirmDelete = false },
        text = { Text(stringResource(R.string.module_delete_confirm, existing.name)) },
        confirmButton = {
            LetoyTextButton(onClick = {
                confirmDelete = false; saving = true; err = null
                onDelete { saving = false; err = it }
            }) { Text(stringResource(R.string.module_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { LetoyTextButton(onClick = { confirmDelete = false }) {
            Text(stringResource(android.R.string.cancel)) } })
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun <T> FlowRowCompatible(items: List<T>, content: @Composable (T) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.forEach { content(it) }
    }
}
