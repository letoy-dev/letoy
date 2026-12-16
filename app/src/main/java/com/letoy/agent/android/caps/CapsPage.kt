package com.letoy.agent.android.caps

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.WorkerInfo
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.ui.platform.LocalContext
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.fadingEdges
import com.letoy.agent.android.ui.rememberInstalledWorkerIds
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
import com.letoy.agent.android.ui.SwitchRow

/*
 * 能力管理三页（docs/capabilities-memory.md §7），同一套设置页零件（SettingsParts 顶注的四种行）：
 *  · MCP 服务器：列表（整行点=编辑，右侧开关=启停）+ 添加；编辑弹窗里删除。
 *  · Skills：列表（整行点=查看全文/适用 Worker/删除，右侧开关）+ 新建。
 *  · 共享记忆：总开关 + 条目（整行点=编辑/删除）+ 新增。
 * 适用 Worker：默认「全部」，个别 Worker 不兼容时才单选几个——统一管理下的例外开关。
 */

internal typealias CapsMutate = (String, String, JSONObject?, Boolean, ((Boolean, String?) -> Unit)?) -> Unit

@Composable
internal fun CapsPage(mode: String, data: CapsData?, workers: List<WorkerInfo>, loading: Boolean, error: String?,
    onRetry: () -> Unit, onMutate: CapsMutate, onSkillContent: (String, (String?) -> Unit) -> Unit,
    onOpenTerminal: (String) -> Unit, onBack: () -> Unit) {
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    val title = stringResource(when (mode) {
        "skills" -> R.string.caps_skills_title
        "memory" -> R.string.caps_memory_title
        else -> R.string.caps_mcp_title
    })
    Surface(color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 24.dp).navigationBarsPadding()) {
                when {
                    data == null && error != null -> {
                        NoteText(stringResource(R.string.providers_load_failed_fmt, error))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            LetoyTextButton(onClick = onRetry) { Text(stringResource(R.string.providers_retry)) }
                        }
                    }
                    data == null -> NoteText(stringResource(R.string.providers_loading))
                    mode == "skills" -> SkillsSection(data, workers, onMutate, onSkillContent)
                    mode == "memory" -> MemorySection(data, onMutate)
                    else -> McpSection(data, workers, onMutate, onOpenTerminal)
                }
            }
            SettingsHeader(title, onBack)
        }
    }
}

/** 适用 Worker 摘要：「全部 Worker」或「Claude Code、Codex」 */
@Composable
private fun scopeLabel(ws: List<String>, workers: List<WorkerInfo>): String =
    if (ws.isEmpty()) stringResource(R.string.caps_scope_all)
    else ws.joinToString("、") { id -> WorkerInfo.labelOf(id, workers) }

/** 适用 Worker 选择：「全部」+ 各 Worker；全选等于「全部」（空列表），一个都不选也回「全部」 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScopeChips(selected: List<String>, workers: List<WorkerInfo>, onChange: (List<String>) -> Unit) {
    Text(stringResource(R.string.caps_scope_title), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LetoyChip(selected = selected.isEmpty(), onClick = { onChange(emptyList()) },
            label = { Text(stringResource(R.string.caps_scope_all)) })
        workers.forEach { w ->
            val on = w.id in selected
            LetoyChip(selected = on, onClick = {
                val next = if (on) selected - w.id else selected + w.id
                onChange(if (next.size >= workers.size) emptyList() else next)
            }, label = { Text(w.label) })
        }
    }
}

private fun workersJson(ws: List<String>) = JSONArray().apply { ws.forEach { put(it) } }

// ———————————————————————————— MCP ————————————————————————————

@Composable
private fun McpSection(data: CapsData, workers: List<WorkerInfo>, onMutate: CapsMutate, onOpenTerminal: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var editingRow by remember { mutableStateOf<McpServer?>(null) }
    SettingsSection(stringResource(R.string.caps_mcp_section), first = true)
    SettingsCard(padded = false) {
        data.mcp.forEach { s ->
            SettingsRow(s.name,
                listOf(if (s.transport == "http") s.url else (listOf(s.command) + s.args).joinToString(" "),
                    scopeLabel(s.workers, workers)).joinToString(" · "),
                onClick = { editingRow = s; editing = true }) {
                LetoySwitch(checked = s.enabled, onCheckedChange = { on ->
                    onMutate("PATCH", "/caps/mcp/" + CapsRepo.enc(s.name), JSONObject().put("enabled", on), false, null)
                })
            }
            SettingsDivider()
        }
        SettingsRow(stringResource(R.string.caps_mcp_add), leading = LetoyIcons.Plus,
            onClick = { editingRow = null; editing = true })
    }
    if (data.mcp.isEmpty()) NoteText(stringResource(R.string.caps_mcp_empty))
    NoteText(stringResource(R.string.caps_mcp_note))
    // 某 Worker 当前装的版本挂不了 MCP（dsh 0.27 前的安装瘦身挪走了插件）：给补装入口。
    // 只对「本机真的装了」的 Worker 提示——/caps 的 support 是按注册表给的，卸载了也还在
    val installed = rememberInstalledWorkerIds()
    data.support.filter { !it.value.ok && it.key in installed }.forEach { (id, sp) ->
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.caps_mcp_unsupported_fmt, WorkerInfo.labelOf(id, workers)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f).padding(start = 20.dp))
            if (sp.installCmd.isNotBlank()) LetoyTextButton(onClick = { onOpenTerminal(sp.installCmd) }) {
                Text(stringResource(R.string.caps_reinstall))
            }
        }
    }
    if (editing) McpEditor(editingRow, workers, onDismiss = { editing = false }, onMutate = onMutate)
}

/** 「K=V」一行一个 ↔ Map；sep = '=' 或 ':' */
private fun mapToLines(m: Map<String, String>, sep: String) = m.entries.joinToString("\n") { "${it.key}$sep${it.value}" }

private fun linesToMap(text: String, sep: Char): Map<String, String>? {
    val out = LinkedHashMap<String, String>()
    for (raw in text.lines()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val i = line.indexOf(sep)
        if (i < 1) return null
        out[line.substring(0, i).trim()] = line.substring(i + 1).trim()
    }
    return out
}

@Composable
private fun McpEditor(row: McpServer?, workers: List<WorkerInfo>, onDismiss: () -> Unit, onMutate: CapsMutate) {
    var name by remember { mutableStateOf(row?.name.orEmpty()) }
    var transport by remember { mutableStateOf(row?.transport ?: "stdio") }
    var command by remember { mutableStateOf(row?.command.orEmpty()) }
    var args by remember { mutableStateOf(row?.args.orEmpty().joinToString("\n")) }
    var env by remember { mutableStateOf(mapToLines(row?.env.orEmpty(), "=")) }
    var url by remember { mutableStateOf(row?.url.orEmpty()) }
    var headers by remember { mutableStateOf(mapToLines(row?.headers.orEmpty(), ": ")) }
    var scope by remember { mutableStateOf(row?.workers.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val nameBad = !Regex("^[A-Za-z0-9_-]{1,32}$").matches(name.trim())
    val mainBad = if (transport == "http") !Regex("^https?://\\S+$").matches(url.trim()) else command.isBlank()
    val envMap = linesToMap(env, '=')
    val headerMap = linesToMap(headers, ':')
    LetoyDialog(onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(row?.name ?: stringResource(R.string.caps_mcp_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LetoyField(name, { name = it }, label = stringResource(R.string.caps_mcp_name),
                    singleLine = true, enabled = row == null, // 名字是键：改名 = 删了重建
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    isError = submitted && nameBad,
                    supportingText = { Text(stringResource(R.string.caps_mcp_name_hint)) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LetoyChip(selected = transport == "stdio", onClick = { transport = "stdio" },
                        label = { Text(stringResource(R.string.caps_mcp_stdio)) })
                    LetoyChip(selected = transport == "http", onClick = { transport = "http" },
                        label = { Text(stringResource(R.string.caps_mcp_http)) })
                }
                if (transport == "stdio") {
                    LetoyField(command, { command = it }, label = stringResource(R.string.caps_mcp_command),
                        singleLine = true, isError = submitted && mainBad,
                        placeholder = "npx")
                    LetoyField(args, { args = it }, label = stringResource(R.string.caps_mcp_args),
                        minLines = 2, placeholder = "-y\n@modelcontextprotocol/server-filesystem\n/root",
                        supportingText = { Text(stringResource(R.string.caps_per_line)) })
                    LetoyField(env, { env = it }, label = stringResource(R.string.caps_mcp_env),
                        minLines = 1, isError = submitted && envMap == null,
                        supportingText = { Text(stringResource(R.string.caps_mcp_env_note)) },
                        placeholder = "GITHUB_TOKEN=…")
                } else {
                    LetoyField(url, { url = it }, label = stringResource(R.string.caps_mcp_url),
                        singleLine = true, isError = submitted && mainBad,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        placeholder = "https://example.com/mcp")
                    LetoyField(headers, { headers = it }, label = stringResource(R.string.caps_mcp_headers),
                        minLines = 1, isError = submitted && headerMap == null,
                        supportingText = { Text(stringResource(R.string.caps_mcp_headers_note)) },
                        placeholder = "Authorization: Bearer …")
                }
                ScopeChips(scope, workers) { scope = it }
                Text(stringResource(R.string.caps_mcp_secret_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (row != null) LetoyTextButton(onClick = { confirmDelete = true }, enabled = !saving) {
                    Text(stringResource(R.string.providers_del), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { LetoyTextButton(enabled = !saving, onClick = {
            submitted = true
            val kvBad = if (transport == "stdio") envMap == null else headerMap == null
            if (nameBad || mainBad || kvBad) return@LetoyTextButton
            val body = JSONObject().put("transport", transport).put("workers", workersJson(scope))
            if (transport == "stdio") {
                body.put("command", command.trim())
                body.put("args", JSONArray().apply { args.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) } })
                body.put("env", JSONObject().apply { envMap!!.forEach { (k, v) -> put(k, v) } })
            } else {
                body.put("url", url.trim())
                body.put("headers", JSONObject().apply { headerMap!!.forEach { (k, v) -> put(k, v) } })
            }
            saving = true
            onMutate("POST", "/caps/mcp/" + CapsRepo.enc(name.trim()), body, true) { ok, _ ->
                saving = false
                if (ok) onDismiss() // 失败 Toast 带原因，表单留着不丢
            }
        }) { Text(stringResource(if (saving) R.string.providers_saving else android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
    if (confirmDelete && row != null) LetoyDialog(onDismissRequest = { confirmDelete = false },
        text = { Text(stringResource(R.string.caps_del_confirm_fmt, row.name)) },
        confirmButton = { LetoyTextButton(onClick = {
            confirmDelete = false
            onMutate("DELETE", "/caps/mcp/" + CapsRepo.enc(row.name), null, false) { ok, _ -> if (ok) onDismiss() }
        }) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(onClick = { confirmDelete = false }) { Text(stringResource(android.R.string.cancel)) } })
}

// ———————————————————————————— Skills ————————————————————————————

@Composable
private fun SkillsSection(data: CapsData, workers: List<WorkerInfo>, onMutate: CapsMutate,
    onSkillContent: (String, (String?) -> Unit) -> Unit) {
    var viewing by remember { mutableStateOf<SkillInfo?>(null) }
    var creating by remember { mutableStateOf(false) }
    SettingsSection(stringResource(R.string.caps_skills_section), first = true)
    SettingsCard(padded = false) {
        data.skills.forEach { s ->
            SettingsRow(s.name, listOf(s.description, scopeLabel(s.workers, workers))
                .filter { it.isNotBlank() }.joinToString(" · "), onClick = { viewing = s }) {
                LetoySwitch(checked = s.enabled, onCheckedChange = { on ->
                    onMutate("PATCH", "/caps/skills/" + CapsRepo.enc(s.name), JSONObject().put("enabled", on), false, null)
                })
            }
            SettingsDivider()
        }
        SettingsRow(stringResource(R.string.caps_skills_add), leading = LetoyIcons.Plus, onClick = { creating = true })
    }
    if (data.skills.isEmpty()) NoteText(stringResource(R.string.caps_skills_empty))
    NoteText(stringResource(R.string.caps_skills_note_fmt, data.skillsDir))
    viewing?.let { s ->
        // 列表刷新后用最新的那份（开关/适用 Worker 改完弹窗里跟着变）
        val cur = data.skills.find { it.name == s.name } ?: s
        SkillDialog(cur, workers, onMutate, onSkillContent) { viewing = null }
    }
    if (creating) SkillEditor(onMutate) { creating = false }
}

@Composable
private fun SkillDialog(s: SkillInfo, workers: List<WorkerInfo>, onMutate: CapsMutate,
    onSkillContent: (String, (String?) -> Unit) -> Unit, onDismiss: () -> Unit) {
    var content by remember(s.name) { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(s.name) { onSkillContent(s.name) { content = it ?: "" } }
    LetoyDialog(onDismissRequest = onDismiss,
        title = { Text(s.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (s.description.isNotBlank()) Text(s.description, style = MaterialTheme.typography.bodyMedium)
                ScopeChips(s.workers, workers) { ws ->
                    onMutate("PATCH", "/caps/skills/" + CapsRepo.enc(s.name), JSONObject().put("workers", workersJson(ws)), false, null)
                }
                Text(stringResource(R.string.caps_skill_content), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal)
                SelectionContainer {
                    Box(Modifier.fillMaxWidth().heightIn(max = 320.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f), RoundedCornerShape(12.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp)) {
                        Text(content ?: stringResource(R.string.providers_loading), style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace)
                    }
                }
                LetoyTextButton(onClick = { confirmDelete = true }) {
                    Text(stringResource(R.string.providers_del), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { LetoyTextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close)) } })
    if (confirmDelete) LetoyDialog(onDismissRequest = { confirmDelete = false },
        text = { Text(stringResource(R.string.caps_skill_del_confirm_fmt, s.name)) },
        confirmButton = { LetoyTextButton(onClick = {
            confirmDelete = false
            onMutate("DELETE", "/caps/skills/" + CapsRepo.enc(s.name), null, false) { ok, _ -> if (ok) onDismiss() }
        }) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(onClick = { confirmDelete = false }) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun SkillEditor(onMutate: CapsMutate, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    val nameBad = !Regex("^[a-z0-9][a-z0-9-]{0,63}$").matches(name.trim())
    LetoyDialog(onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.caps_skills_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LetoyField(name, { name = it }, label = stringResource(R.string.caps_skill_name),
                    singleLine = true, isError = submitted && nameBad,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    supportingText = { Text(stringResource(R.string.caps_skill_name_hint)) })
                LetoyField(desc, { desc = it }, label = stringResource(R.string.caps_skill_desc),
                    isError = submitted && desc.isBlank(), minLines = 2,
                    supportingText = { Text(stringResource(R.string.caps_skill_desc_hint)) })
                LetoyField(body, { body = it }, label = stringResource(R.string.caps_skill_body),
                    minLines = 5, supportingText = { Text(stringResource(R.string.caps_skill_body_note)) })
            }
        },
        confirmButton = { LetoyTextButton(enabled = !saving, onClick = {
            submitted = true
            if (nameBad || desc.isBlank()) return@LetoyTextButton
            saving = true
            onMutate("POST", "/caps/skills/" + CapsRepo.enc(name.trim()),
                JSONObject().put("description", desc.trim()).put("body", body), true) { ok, _ ->
                saving = false
                if (ok) onDismiss()
            }
        }) { Text(stringResource(if (saving) R.string.providers_saving else android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
}

// ———————————————————————————— 共享记忆 ————————————————————————————

@Composable
private fun MemorySection(data: CapsData, onMutate: CapsMutate) {
    var editing by remember { mutableStateOf(false) }
    var editingItem by remember { mutableStateOf<MemoryItem?>(null) }
    SettingsSection(stringResource(R.string.caps_memory_title), first = true)
    SettingsCard(padded = false) {
        SwitchRow(stringResource(R.string.caps_memory_switch), stringResource(R.string.caps_memory_switch_sub),
            data.memoryEnabled, { on ->
                onMutate("POST", "/memory/settings", JSONObject().put("enabled", on), false, null)
            })
    }
    NoteText(stringResource(R.string.caps_memory_note))
    SettingsSection(stringResource(R.string.caps_memory_items_fmt, data.memory.size))
    SettingsCard(padded = false) {
        data.memory.forEach { m ->
            MemoryRow(m) { editingItem = m; editing = true }
            SettingsDivider()
        }
        SettingsRow(stringResource(R.string.caps_memory_add), leading = LetoyIcons.Plus,
            onClick = { editingItem = null; editing = true })
    }
    if (data.memory.isEmpty()) NoteText(stringResource(R.string.caps_memory_empty))
    if (editing) MemoryEditor(editingItem, onMutate) { editing = false }
}

/** 记忆一条：正文最多 4 行（设置行的单行省略放不下一句话），下面一行来源 · 日期 */
@Composable
private fun MemoryRow(m: MemoryItem, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 12.dp)) {
        Text(m.text, style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
        val date = if (m.updatedMs > 0) java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT)
            .format(java.util.Date(m.updatedMs)) else ""
        val src = when (m.source) {
            "", "App" -> stringResource(R.string.caps_memory_src_app)
            "cli" -> stringResource(R.string.caps_memory_src_cli)
            else -> m.source
        }
        Text(listOf("#${m.id}", src, date).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun MemoryEditor(item: MemoryItem?, onMutate: CapsMutate, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(item?.text.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    LetoyDialog(onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(if (item == null) R.string.caps_memory_add else R.string.caps_memory_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LetoyField(text, { text = it.take(1000) }, minLines = 3,
                    label = stringResource(R.string.caps_memory_text),
                    supportingText = {
                        Text(stringResource(R.string.caps_memory_text_hint) + " (${text.length}/1000)")
                    })
                if (item != null) LetoyTextButton(onClick = { confirmDelete = true }, enabled = !saving) {
                    Text(stringResource(R.string.providers_del), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { LetoyTextButton(enabled = !saving && text.isNotBlank(), onClick = {
            saving = true
            val body = JSONObject().put("text", text.trim())
            val done: (Boolean, String?) -> Unit = { ok, _ -> saving = false; if (ok) onDismiss() }
            if (item == null) onMutate("POST", "/memory", body.put("source", "App"), false, done)
            else onMutate("PATCH", "/memory/${item.id}", body, false, done)
        }) { Text(stringResource(if (saving) R.string.providers_saving else android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
    if (confirmDelete && item != null) LetoyDialog(onDismissRequest = { confirmDelete = false },
        text = { Text(stringResource(R.string.caps_memory_del_confirm)) },
        confirmButton = { LetoyTextButton(onClick = {
            confirmDelete = false
            onMutate("DELETE", "/memory/${item.id}", null, false) { ok, _ -> if (ok) onDismiss() }
        }) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(onClick = { confirmDelete = false }) { Text(stringResource(android.R.string.cancel)) } })
}
