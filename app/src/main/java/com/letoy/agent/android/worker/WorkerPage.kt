package com.letoy.agent.android.worker

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.letoy.agent.android.R
import org.json.JSONObject
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.letoy.agent.android.runtime.install.WorkerPacks
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.fadingEdges
import com.letoy.agent.android.ui.ActionRow
import com.letoy.agent.android.ui.ChoiceRow
import com.letoy.agent.android.ui.LetoyActionButton
import com.letoy.agent.android.ui.LetoyChip
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.NoteText
import com.letoy.agent.android.ui.SettingsDivider
import com.letoy.agent.android.ui.SettingsRow
import com.letoy.agent.android.ui.SettingsSection
import com.letoy.agent.android.ui.effortLabel
import com.letoy.agent.android.ui.runtimeSummary
import com.letoy.agent.android.ui.modelEffortSummary

/** 新增 Provider 的候选预设：点击预填名称/端点，字段仍可自由改（不选=自己写 URL）。
 *  模型不再预填（协议 11）：保存后自动问端点拉清单，选择在下面的模型类目做。 */
internal data class ProviderPreset(val name: String, val baseUrl: String)
internal val ProviderPresets: Map<String, List<ProviderPreset>> = mapOf(
    "claude" to listOf(
        ProviderPreset("302.ai", "https://api.302.ai"),
        ProviderPreset("GLM", "https://open.bigmodel.cn/api/anthropic"),
        ProviderPreset("DeepSeek", "https://api.deepseek.com/anthropic"),
        ProviderPreset("Kimi", "https://api.moonshot.cn/anthropic"),
    ),
    "codex" to listOf(
        ProviderPreset("302.ai", "https://api.302.ai"),
        // GLM 走 Responses 协议的专用端点是 /api/v1（普通 v4 没有 /responses 路由）
        ProviderPreset("GLM", "https://open.bigmodel.cn/api/v1"),
        ProviderPreset("DeepSeek", "https://api.deepseek.com"),
        ProviderPreset("Kimi", "https://api.moonshot.cn/v1"),
    ),
    // dsh 走 Anthropic Messages（deepseek-official 路由 + DEEPSEEK_BASE_URL），
    // 别家的 Anthropic 兼容端点同样能接
    "dsh" to listOf(
        ProviderPreset("DeepSeek", "https://api.deepseek.com/anthropic"),
        ProviderPreset("GLM", "https://open.bigmodel.cn/api/anthropic"),
        ProviderPreset("Kimi", "https://api.moonshot.cn/anthropic"),
    ),
)

/**
 * 单个 Worker 的设置（四层自上而下分类目）：
 *  概览（这是什么 CLI、下一条消息实际用什么；「当前 Worker」在抽屉里切，这里不重复）
 *  → Provider（CLI 自身登录 或 某个 Provider，单选；增删改）
 *  → 模型（当前 Provider 的默认档 / 模型目录 / 自定义）
 *  → 思考强度（该 Worker 支持的档位；不支持强度的 Worker 不出这一类）
 *  → CLI 登录（不配 Provider 时怎么登录）。
 * 选择写 workerd 的 /workers/<id>/selection，和聊天页胶囊、终端 TUI 是同一份。
 */
@Composable
fun WorkerDetailPage(info: WorkerInfo?, providers: List<ProviderRow>,
    loading: Boolean, error: String?, onRetry: () -> Unit,
    onMutate: (String, String, String?, ((Boolean, String?) -> Unit)?) -> Unit,
    onSelect: (JSONObject) -> Unit,
    onOpenTerminal: (String) -> Unit, onBack: () -> Unit, workerId: String, label: String,
    workersLoaded: Boolean = false, fetching: Boolean = false,
    onFetchModels: (String?) -> Unit = {},
    onLogin: () -> Unit = {}) {
    var editing by remember { mutableStateOf(false) }
    var editingRow by remember { mutableStateOf<ProviderRow?>(null) }
    var deleting by remember { mutableStateOf<ProviderRow?>(null) }
    var saving by remember { mutableStateOf(false) }
    var customOpen by remember { mutableStateOf(false) }
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    val active = info?.providerId?.let { id -> providers.find { it.id == id } }
    val ready = info != null // 拿到服务端选择之前不让点选（免得基于空快照提交）
    Surface(color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 24.dp).navigationBarsPadding()) {
                // —— 概览 ——
                SettingsSection(stringResource(R.string.worker_section_overview), first = true)
                SettingsCard(padded = false) {
                    SettingsRow(label, info?.vendor?.ifBlank { null } ?: workerId)
                    SettingsDivider()
                    SettingsRow(stringResource(R.string.worker_effective_title),
                        when {
                            info != null -> runtimeSummary(info.effective)
                            error != null -> stringResource(R.string.providers_load_failed_fmt, error)
                            else -> stringResource(R.string.providers_loading)
                        })
                }
                // 拿到了列表却没有这个 Worker（workerd 已不注册它）：别永远「加载中」
                if (info == null && !loading && error == null && workersLoaded) NoteText(
                    stringResource(R.string.worker_unknown_fmt, workerId))
                if (error != null && info == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    LetoyTextButton(onClick = onRetry) { Text(stringResource(R.string.providers_retry)) }
                }
                // —— Provider：CLI 自身登录也是内置 Provider（所有 Worker 都展示），支持第三方时再列 API 家 ——
                val loginAccount = info?.auth?.let { a ->
                    listOfNotNull(a.email ?: a.loginEmail, a.plan ?: a.loginPlan).joinToString(" · ").ifBlank { null }
                }
                val loginFallback = stringResource(R.string.provider_login_option_sub,
                    info?.loginCmd?.ifBlank { null } ?: workerId)
                val loginMeta = info?.loginProvider?.let {
                    RuntimeMeta(info.id, "login", "", it.model.ifBlank { it.observedModel }, it.effort)
                } ?: info?.effective?.takeIf { it.viaLogin }
                val loginSubtitle = listOfNotNull(loginAccount,
                    loginMeta?.let(::modelEffortSummary)).joinToString(" · ").ifBlank { loginFallback }
                if (info != null) {
                    SettingsSection(stringResource(R.string.worker_section_provider))
                    SettingsCard(padded = false) {
                        ChoiceRow(stringResource(R.string.provider_login_option), loginSubtitle,
                            selected = ready && info.providerId == null, enabled = ready,
                            onClick = { onSelect(selectionBody(providerId = SelectionLogin)) })
                        if (info.supportsProvider) {
                            providers.forEach { p ->
                                SettingsDivider()
                                ChoiceRow(p.name,
                                    listOf(hostOf(p.baseUrl), p.model, p.keyHint).filter { it.isNotBlank() }.joinToString(" · "),
                                    selected = p.id == info.providerId, enabled = ready,
                                    onClick = { onSelect(selectionBody(providerId = p.id)) }) {
                                    IconButton(onClick = { editingRow = p; editing = true }, modifier = Modifier.size(36.dp)) {
                                        Icon(LetoyIcons.Pencil, stringResource(R.string.providers_edit), Modifier.size(18.dp))
                                    }
                                    IconButton(onClick = { deleting = p }, modifier = Modifier.size(36.dp)) {
                                        Icon(LetoyIcons.Trash, stringResource(R.string.providers_del), Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.error)
                                    }
                                    Spacer(Modifier.width(4.dp))
                                }
                            }
                            SettingsDivider()
                            SettingsRow(stringResource(R.string.providers_add), leading = LetoyIcons.Plus,
                                onClick = { editingRow = null; editing = true })
                        }
                    }
                    if (info.supportsProvider) {
                        if (providers.isEmpty() && loading) NoteText(stringResource(R.string.providers_loading))
                        else if (providers.isEmpty() && error == null) NoteText(stringResource(R.string.providers_empty))
                    }
                }
                // —— 模型：目录随当前 Provider（协议 11 结构化，端点拉取），CLI 登录时用 Worker 自带目录或默认档 + 自定义 ——
                SettingsSection(stringResource(R.string.worker_section_model))
                SettingsCard(padded = false) {
                    val model = info?.model.orEmpty()
                    val catalog = active?.models ?: info?.models.orEmpty()
                    ChoiceRow(stringResource(R.string.model_sheet_default),
                        // 走 Provider = 端点自己决定；CLI 登录显示 CLI 自报的实际模型
                        if (active != null) stringResource(R.string.model_default_endpoint)
                        else info?.effective?.takeIf { it.viaLogin && model.isEmpty() }?.model?.ifBlank { null }
                            ?: stringResource(R.string.model_default_cli),
                        selected = ready && model.isEmpty(), enabled = ready,
                        onClick = { onSelect(selectionBody(model = "")) })
                    catalog.forEach { m ->
                        SettingsDivider()
                        ChoiceRow(m.id,
                            listOf(m.name.takeIf { it.isNotBlank() && it != m.id },
                                m.efforts.takeIf { it.isNotEmpty() }?.joinToString("/")
                                    ?.let { efforts -> stringResource(R.string.models_efforts_fmt, efforts) })
                                .filterNotNull().joinToString(" · ").ifBlank { null },
                            selected = model == m.id, enabled = ready,
                            onClick = { onSelect(selectionBody(model = m.id)) })
                    }
                    SettingsDivider()
                    val custom = model.takeIf { m -> m.isNotEmpty() && catalog.none { it.id == m } }
                    ChoiceRow(stringResource(R.string.model_sheet_custom), custom, selected = custom != null,
                        enabled = ready, onClick = { customOpen = true })
                    if (active != null || info?.loginProvider?.fetchable == true) {
                        // 目录跟着当前 Provider：这里拉、整表替换（保存 Provider 后 App 也会自动拉一次）；
                        // 内置 CLI 登录 Provider 同样支持主动拉取（如 Codex 刷新 CLI 模型缓存）
                        SettingsDivider()
                        val fetchedAt = active?.modelsFetchedAt
                            ?: info?.loginProvider?.modelsFetchedAt ?: 0
                        val fetched = fetchedAt.takeIf { it > 0 }
                            ?.let { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(it)) }
                        // 动作行：副标题=上次拉取时间（状态），右侧按钮才是动作（0.38 设置页口径）
                        ActionRow(stringResource(R.string.models_catalog_row), fetched
                            ?: stringResource(R.string.models_fetch_never), stringResource(R.string.action_fetch),
                            { onFetchModels(active?.id) }, busy = fetching)
                    }
                }
                NoteText(stringResource(R.string.model_section_note))
                // —— 思考强度：档位随选中模型（目录里该模型自带的优先，协议 11），
                //     CLI 登录/自定义模型/还没拉目录时用 Worker 注册表兜底 ——
                val efforts = effortOptionsFor(info, active, info?.model.orEmpty())
                if (info == null || efforts.isNotEmpty()) {
                    SettingsSection(stringResource(R.string.worker_section_effort))
                    SettingsCard(padded = false) {
                        ChoiceRow(stringResource(R.string.effort_default), stringResource(R.string.model_effort_default_sub),
                            selected = ready && info?.effort.isNullOrEmpty(), enabled = ready,
                            onClick = { onSelect(selectionBody(effort = "")) })
                        efforts.forEach { e ->
                            SettingsDivider()
                            ChoiceRow(effortLabel(e), null, selected = info?.effort == e, enabled = ready,
                                onClick = { onSelect(selectionBody(effort = e)) })
                        }
                    }
                }
                // —— 权限（协议 12）：Worker 级，默认完全放开（容器即沙箱）；
                //     codex 不支持 acceptEdits（proot 里 workspace-write 起不来），注册表不给就不显示 ——
                val permModes = info?.permissionModes.orEmpty()
                if (permModes.isNotEmpty()) {
                    SettingsSection(stringResource(R.string.worker_section_permission))
                    SettingsCard(padded = false) {
                        permModes.forEachIndexed { i, m ->
                            if (i > 0) SettingsDivider()
                            ChoiceRow(stringResource(permLabel(m)), stringResource(permDesc(m)),
                                selected = info?.permissionMode == m, enabled = ready,
                                onClick = { onSelect(selectionBody(permissionMode = m)) })
                        }
                    }
                }
                // —— CLI 登录 ——（主按钮进原生登录页；终端是兜底；顶上带登录态行）
                SettingsSection(stringResource(R.string.worker_section_login))
                SettingsCard {
                    LoginStateRow(info?.auth)
                    Spacer(Modifier.height(12.dp))
                    // 可选包 Worker（dsh）没装：先装，登录说明换成安装说明
                    val installCmd = info?.installCmd.orEmpty()
                    val needInstall = info?.auth?.state == "cli_missing" && installCmd.isNotBlank()
                    Text(when {
                            needInstall -> stringResource(R.string.worker_install_steps_fmt, info?.label ?: workerId)
                            workerId == "claude" -> stringResource(R.string.worker_cli_login_steps_claude)
                            workerId == "codex" -> stringResource(R.string.worker_cli_login_steps_codex)
                            workerId == "dsh" -> stringResource(R.string.worker_cli_login_steps_dsh)
                            workerId == "agy" -> stringResource(R.string.worker_cli_login_steps_agy)
                            else -> stringResource(R.string.worker_cli_login_steps_generic, info?.loginCmd ?: workerId)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically) {
                        if (info == null) {
                            // 尚未拉到 Worker 元数据时禁用操作，避免 agy/dsh 闪现不支持的原生登录入口
                            LetoyActionButton(stringResource(R.string.providers_loading), onClick = {}, enabled = false)
                        } else if (needInstall) LetoyActionButton(
                            stringResource(R.string.gate_btn_install_fmt, info.label),
                            onClick = { onOpenTerminal(installCmd) })
                        else if (!info.managedLogin) {
                            // 无原生登录页的 Worker：终端里跑 loginCmd 就是主路径
                            LetoyActionButton(
                                stringResource(if (info.auth?.loginReady == true)
                                    R.string.worker_cli_login_again_btn else R.string.worker_cli_login_btn),
                                onClick = { onOpenTerminal(info.loginCmd.ifBlank { null } ?: workerId) })
                        } else {
                            LetoyTextButton(onClick = { onOpenTerminal(info.loginCmd.ifBlank { null } ?: workerId) }) {
                                Text(stringResource(R.string.worker_cli_login_btn))
                            }
                            // 已登录时按钮变「重新登录」（LoginActivity 有 already_logged_in 分支）
                            LetoyActionButton(
                                stringResource(if (info.auth?.loginReady == true)
                                    R.string.worker_cli_login_again_btn else R.string.worker_cli_login_native_btn),
                                onClick = onLogin)
                        }
                    }
                }
                // —— 危险区：卸载（仅 pack 安装；内置 worker 不给删）——
                val ctx = LocalContext.current
                var packInstalled by remember { mutableStateOf(false) }
                var confirmUninstall by remember { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                LaunchedEffect(workerId) {
                    packInstalled = withContext(Dispatchers.IO) {
                        WorkerPacks.installed(ctx)[workerId]?.builtin == false
                    }
                }
                if (packInstalled) {
                    Spacer(Modifier.height(8.dp))
                    SettingsSection(stringResource(R.string.worker_section_danger))
                    SettingsCard(padded = false) {
                        SettingsRow(stringResource(R.string.worker_uninstall),
                            stringResource(R.string.worker_uninstall_sub),
                            onClick = { confirmUninstall = true })
                    }
                }
                if (confirmUninstall) {
                    val chatBusy = com.letoy.agent.android.runtime.RuntimeState.chatBusy
                    LetoyDialog(
                        onDismissRequest = { confirmUninstall = false },
                        title = { Text(stringResource(R.string.worker_uninstall)) },
                        text = {
                            Text(if (chatBusy) stringResource(R.string.worker_uninstall_busy)
                                else stringResource(R.string.worker_uninstall_confirm, label))
                        },
                        confirmButton = {
                            LetoyTextButton(enabled = !chatBusy, onClick = {
                                confirmUninstall = false
                                scope.launch {
                                    withContext(Dispatchers.IO) { WorkerPacks.uninstall(ctx, workerId) }
                                    onBack()
                                }
                            }) { Text(stringResource(R.string.settings_worker_remove),
                                color = MaterialTheme.colorScheme.error) }
                        },
                        dismissButton = {
                            LetoyTextButton(onClick = { confirmUninstall = false }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        })
                }
            }
            SettingsHeader(label, onBack)
        }
    }
    if (editing) ProviderEditor(editingRow, workerId.takeIf { editingRow == null }, saving,
        info?.wireApis, { editing = false }, { body ->
            saving = true
            // 成功才关弹窗——失败 Toast + 表单留在原地，填的 key/URL 不丢
            onMutate("POST", editingRow?.let { "/providers/${it.id}" } ?: "/providers", body) { ok, savedId ->
                saving = false
                if (ok) {
                    editing = false
                    // 保存成功即用 baseUrl+key 向端点拉取模型清单（失败 Toast 带
                    // 原因，目录行还能手动重拉）；拉到后目录与强度档跟着端点走
                    savedId?.let(onFetchModels)
                }
            }
        })
    if (customOpen) {
        val catalog = active?.models ?: info?.models.orEmpty()
        val initialCustom = info?.model.orEmpty().takeIf { m -> m.isNotEmpty() && catalog.none { it.id == m } }.orEmpty()
        CustomModelDialog(initialCustom, onDismiss = { customOpen = false }) { m ->
            customOpen = false
            onSelect(selectionBody(model = m))
        }
    }
    deleting?.let { row ->
        LetoyDialog(onDismissRequest = { deleting = null },
            text = { Text(stringResource(R.string.providers_del_confirm_fmt, row.name)) },
            confirmButton = { LetoyTextButton(onClick = { onMutate("DELETE", "/providers/${row.id}", null, null); deleting = null }) {
                Text(stringResource(android.R.string.ok))
            } },
            dismissButton = { LetoyTextButton(onClick = { deleting = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

/** 只留 host（Provider 行副标题用，整条 URL 太长） */
internal fun hostOf(url: String): String =
    runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

/** 自定义模型 ID 输入框（设置页用；聊天页浮层里是内嵌子页） */
@Composable
private fun CustomModelDialog(initial: String, onDismiss: () -> Unit, onUse: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    LetoyDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.model_sheet_custom_title)) },
        text = {
            LetoyField(text, { text = it }, label = stringResource(R.string.model_custom_hint),
                placeholder = stringResource(R.string.model_custom_ph),
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii))
        },
        confirmButton = { LetoyTextButton(enabled = text.isNotBlank(), onClick = { onUse(text.trim()) }) {
            Text(stringResource(R.string.model_custom_use))
        } },
        dismissButton = { LetoyTextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
}

/** 编辑时不发送 worker，空 key 不写入请求体，沿用服务端旧值。
 *  新增时 worker 由 defaultWorker 锁定（入口只在 Worker 详情的 Provider 类目里）。
 *  wireApis：该 Worker 注册描述里的线协议选项（null = 不需要选，表单不出这一项）。
 *  name/baseUrl 必填；saving 中确认钮禁用防重复提交。
 *  模型/目录不在表单里（协议 11）：保存成功后自动问端点拉清单，选择在下面的类目做。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderEditor(row: ProviderRow?, defaultWorker: String?, saving: Boolean,
    wireApis: List<String>?, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(row?.name.orEmpty()) }
    val worker = row?.worker ?: defaultWorker ?: "claude"
    var baseUrl by remember { mutableStateOf(row?.baseUrl.orEmpty()) }
    var apiKey by remember { mutableStateOf("") }
    // 新建时 Key 必填，勾「此端点无需 Key」才放行（提交 noKey:true）；
    // 编辑时留空 = 沿用服务端旧值（原语义不变，不显示该勾选）
    var noKey by remember { mutableStateOf(false) }
    // 缺省跟 Worker 注册表的首个线协议（codex 只剩 responses，再缺省 "chat" 会存进库就被 CLI 拒载）
    var wire by remember { mutableStateOf(row?.wireApi ?: wireApis?.firstOrNull() ?: "chat") }
    var submitted by remember { mutableStateOf(false) } // 提交过一次后空的必填项标红
    val nameBlank = name.isBlank()
    val urlBad = baseUrl.isBlank() || (!baseUrl.trim().startsWith("http://") && !baseUrl.trim().startsWith("https://"))
    val keyInvalid = row == null && apiKey.isBlank() && !noKey
    // 点外面不关、保存中返回键也不关：原来一碰就关，填好的 URL/key 全丢（被绕过）
    LetoyDialog(onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(row?.name ?: stringResource(R.string.providers_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row == null) {
                    Text(stringResource(R.string.providers_presets), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProviderPresets[worker].orEmpty().forEach { preset ->
                            LetoyChip(selected = baseUrl == preset.baseUrl && name == preset.name,
                                onClick = {
                                    name = preset.name; baseUrl = preset.baseUrl
                                },
                                label = { Text(preset.name) })
                        }
                    }
                }
                LetoyField(name, { name = it },
                    label = stringResource(R.string.providers_name_hint),
                    placeholder = stringResource(R.string.providers_name_ph), singleLine = true,
                    isError = submitted && nameBlank,
                    supportingText = if (submitted && nameBlank) {
                        { Text(stringResource(R.string.providers_required)) }
                    } else null)
                LetoyField(baseUrl, { baseUrl = it }, label = stringResource(R.string.providers_base_hint),
                    placeholder = stringResource(R.string.providers_base_ph),
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    isError = submitted && urlBad,
                    supportingText = if (submitted && urlBad) {
                        { Text(stringResource(R.string.providers_required)) }
                    } else null)
                LetoyField(apiKey, { apiKey = it }, label = when {
                    row == null -> stringResource(R.string.providers_key_hint_new)
                    row.keyHint.isBlank() -> stringResource(R.string.providers_key_hint_new)
                    else -> stringResource(R.string.providers_key_hint_keep, row.keyHint)
                }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    isError = submitted && keyInvalid,
                    supportingText = if (submitted && keyInvalid) {
                        { Text(stringResource(R.string.providers_key_required)) }
                    } else null)
                if (row == null) {
                    LetoyChip(selected = noKey, onClick = { noKey = !noKey },
                        label = { Text(stringResource(R.string.providers_no_key)) })
                }
                Text(stringResource(R.string.providers_fetch_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!wireApis.isNullOrEmpty()) {
                    Text(stringResource(R.string.providers_wire, wire), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        wireApis.forEach { value ->
                            LetoyChip(selected = wire == value, onClick = { wire = value }, label = { Text(value) })
                        }
                    }
                }
            }
        },
        confirmButton = { LetoyTextButton(
            // 必填空着也让点：点了才标红说明缺什么（原来按钮直接灰掉，标红逻辑永远走不到）
            enabled = !saving,
            onClick = {
                submitted = true
                if (nameBlank || urlBad) return@LetoyTextButton // 必填项空或协议非法不发
                if (keyInvalid) return@LetoyTextButton // 新建必须给 Key 或声明无 Key
                // model/models 不发：服务端省略=保留（新建时本来就是空），保存后自动拉清单
                val body = JSONObject().put("name", name.trim()).put("baseUrl", baseUrl.trim())
                    .put("wireApi", wire)
                apiKey.trim().takeIf { it.isNotEmpty() }?.let { body.put("apiKey", it) }
                if (row == null) {
                    body.put("worker", worker)
                    if (noKey) body.put("noKey", true) // 服务端据此跳过 api_key_required 校验
                }
                onSave(body.toString())
            }) { Text(stringResource(if (saving) R.string.providers_saving else android.R.string.ok)) } },
        dismissButton = { LetoyTextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
}

/** CLI 登录卡顶上的登录态行。数据看 auth.login（CLI 自身登录态）——
 *  provider 模式下 auth.state 反映的是所选家，这张卡讲的是 CLI 登录；
 *  cli_missing 两种模式都盖过，取 auth.state。provider 模式行尾缀「（当前使用 Provider）」。 */
@Composable
internal fun LoginStateRow(auth: WorkerAuth?) {
    if (auth == null) return // 老版 workerd / 还没拉到，不显示这行
    val scheme = MaterialTheme.colorScheme
    val (text, tone) = when {
        auth.state == "cli_missing" -> stringResource(R.string.worker_login_state_missing) to scheme.error
        else -> when (auth.loginState) {
            "ready" -> {
                val detail = listOfNotNull(auth.loginEmail, auth.loginPlan).joinToString(" · ")
                (if (detail.isBlank()) stringResource(R.string.worker_login_state_ready)
                else stringResource(R.string.worker_login_state_ready_fmt, detail)) to scheme.tertiary
            }
            "expired" -> {
                val base = stringResource(R.string.worker_login_state_expired)
                (if (auth.loginEmail != null) "$base · ${auth.loginEmail}" else base) to scheme.error
            }
            "not_logged_in" -> stringResource(R.string.worker_login_state_none) to scheme.outline
            else -> stringResource(R.string.worker_login_state_unknown) to scheme.outline
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(tone, CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        if (auth.mode == "provider") {
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.worker_login_provider_suffix),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 权限三档（协议 12 §3.5）的标题/描述字符串 id。 */
internal fun permLabel(m: String) = when (m) {
    "full" -> R.string.perm_full
    "acceptEdits" -> R.string.perm_accept_edits
    else -> R.string.perm_readonly
}

internal fun permDesc(m: String) = when (m) {
    "full" -> R.string.perm_full_desc
    "acceptEdits" -> R.string.perm_accept_edits_desc
    else -> R.string.perm_readonly_desc
}
