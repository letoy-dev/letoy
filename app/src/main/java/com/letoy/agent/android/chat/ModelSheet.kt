package com.letoy.agent.android.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.RuntimeMeta
import com.letoy.agent.android.worker.SelectionLogin
import com.letoy.agent.android.worker.effortOptionsFor
import com.letoy.agent.android.worker.selectionBody
import com.letoy.agent.android.ui.theme.floatingColor
import com.letoy.agent.android.worker.ProviderEditor
import com.letoy.agent.android.worker.hostOf
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyPrimaryButton
import com.letoy.agent.android.ui.NoteText
import com.letoy.agent.android.ui.effortLabel
import com.letoy.agent.android.ui.modelEffortSummary

/**
 * 选择浮层（横滑分页结构）：输入栏胶囊只管当前
 * Worker 的三层——Provider → 模型（默认档/目录/自定义）→ 强度；子页选 Provider
 * （含「CLI 自身登录」）/ 强度，一页填自定义模型。
 *
 * Worker 不在这切：Worker 是换整套会话列表的大切换，归抽屉胶囊管（流式中也能切）。
 *
 * Provider/模型/强度先在浮层里暂存，点「使用」一次 POST 落到 workerd（原子，不再「点 Provider
 * 立即激活 + 模型作 App 内存覆盖」两步走——两步之间的窗口会引发竞态）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelSheet(state: ChatState, onDismiss: () -> Unit) {
    val info = state.currentWorker
    val providers = state.providers.filter { it.worker == info.id }
    // 打开时按调用方意图起页（引导卡「改用已有 Provider」进列表页；「使用 API Key」
    // 直接弹添加表单）。每次打开都是新组合，remember 即按次初始化。
    var page by remember { mutableStateOf(state.modelSheetPage ?: "models") }
    // 暂存值随 Worker 重置（换 Worker 后显示那边落库的选择）；
    // 服务端数据晚到（打开瞬间还在拉）时 synced 前跟着服务端走
    var providerId by remember(info.id) { mutableStateOf(info.providerId) }
    var model by remember(info.id) { mutableStateOf(info.model) } // "" = 默认档
    var effort by remember(info.id) { mutableStateOf(info.effort) } // "" = 默认
    // 每层各记「用户动过没有」：只提交动过的层，没动的层一直跟随服务端最新值——
    // 否则浮层开着时（或打开瞬间还是兜底数据）只改了强度，也会把旧的 Provider 快照
    // 一并提交回去，把别处刚选的家（甚至 CLI 登录）覆盖掉
    var providerDirty by remember(info.id) { mutableStateOf(false) }
    var modelDirty by remember(info.id) { mutableStateOf(false) }
    var effortDirty by remember(info.id) { mutableStateOf(false) }
    LaunchedEffect(info) {
        if (!providerDirty) {
            providerId = info.providerId
            if (!modelDirty) model = info.model
            if (!effortDirty) effort = info.effort
        }
    }
    var custom by remember { mutableStateOf("") }
    // 浮层内直接新建 Provider（弹 ProviderEditor 叠在 sheet 上，sheet 不关）
    var adding by remember { mutableStateOf(state.modelSheetStartAdding) }
    var addingSaving by remember { mutableStateOf(false) }
    val provider = providers.find { it.id == providerId }
    val catalog = provider?.models ?: info.models
    // 不在目录里的当前值（自定义过或目录改了）算自定义档，进自定义页带出来预填
    val customModel = model.takeIf { m -> m.isNotEmpty() && catalog.none { it.id == m } }
    val loginLabel = stringResource(R.string.auth_login)
    val loginAccount = info.auth?.let { a ->
        listOfNotNull(a.email ?: a.loginEmail, a.plan ?: a.loginPlan).joinToString(" · ").ifBlank { null }
    }
    val loginMeta = info.loginProvider?.let {
        RuntimeMeta(info.id, "login", "", it.model.ifBlank { it.observedModel }, it.effort)
    } ?: info.effective.takeIf { it.viaLogin }
    val loginSubtitle = listOfNotNull(loginAccount, loginMeta?.let(::modelEffortSummary))
        .joinToString(" · ").ifBlank {
            stringResource(R.string.provider_login_option_sub, info.loginCmd.ifBlank { info.id })
        }

    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, dragHandle = null,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        BackHandler(enabled = page != "models") { page = "models" }
        AnimatedContent(targetState = page, transitionSpec = {
            val forward = targetState != "models"
            val slide = tween<IntOffset>(320, easing = FastOutSlowInEasing)
            (slideInHorizontally(slide) { if (forward) it else -it / 3 } + fadeIn(tween(220, delayMillis = 60)))
                .togetherWith(slideOutHorizontally(slide) { if (forward) -it / 3 else it } + fadeOut(tween(160)))
                .using(SizeTransform(clip = true) { _, _ -> tween(320, easing = FastOutSlowInEasing) })
        }, label = "modelPage") { current ->
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
                .padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (current) {
                    "providers" -> {
                        SheetHeader(stringResource(R.string.model_sheet_provider), back = true) { page = "models" }
                        SheetGroup {
                            SheetOption(stringResource(R.string.provider_login_option),
                                loginSubtitle,
                                providerId == null) {
                                // 每家记得自己的模型/强度：切回内置 CLI 登录时同样还原它保存的选择
                                if (providerId != null) {
                                    model = info.loginProvider?.model.orEmpty()
                                    effort = info.loginProvider?.effort.orEmpty()
                                    modelDirty = false; effortDirty = false
                                }
                                providerId = null; providerDirty = true; page = "models"
                            }
                            if (info.supportsProvider) {
                                providers.forEach { p ->
                                    SheetRowDivider()
                                    val subtitle = listOf(hostOf(p.baseUrl), p.model).filter { it.isNotBlank() }
                                        .joinToString(" · ").ifBlank { null }
                                    SheetOption(p.name, subtitle, p.id == providerId) {
                                        // 每家记得自己的模型/强度（协议 11）：浮层暂存跟随目标家，
                                        // 提交只带 providerId（dirty 标记不动——服务端换家即用那家的选择）
                                        if (p.id != providerId) {
                                            model = p.model
                                            effort = p.effort
                                            modelDirty = false
                                            effortDirty = false
                                        }
                                        providerId = p.id; providerDirty = true; page = "models"
                                    }
                                }
                                // 「＋ 添加 Provider」永远最后一行，替代原空态文案——
                                // 配置不再要绕设置页
                                SheetRowDivider()
                                SheetOption(stringResource(R.string.model_sheet_add_provider),
                                    stringResource(R.string.model_sheet_add_provider_sub), false) {
                                    adding = true
                                }
                            }
                        }
                    }
                    "effort" -> {
                        SheetHeader(stringResource(R.string.model_effort_label), back = true) { page = "models" }
                        SheetGroup {
                            SheetOption(stringResource(R.string.effort_default),
                                stringResource(R.string.model_effort_default_sub), effort.isEmpty()) {
                                effort = ""; effortDirty = true; page = "models"
                            }
                            // 档位随选中模型（协议 11）：目录里该模型自带的优先，否则 Worker 兜底档
                            effortOptionsFor(info, provider, model).forEach { value ->
                                SheetRowDivider()
                                SheetOption(effortLabel(value), null, effort == value) {
                                    effort = value; effortDirty = true; page = "models"
                                }
                            }
                        }
                    }
                    "custom" -> {
                        SheetHeader(stringResource(R.string.model_sheet_custom_title), back = true) { page = "models" }
                        SheetGroup {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                                LetoyField(custom, { custom = it },
                                    label = stringResource(R.string.model_custom_hint),
                                    placeholder = stringResource(R.string.model_custom_ph),
                                    singleLine = true,
                                    // 键盘「完成」= 点「使用」（原来回车键什么都不做）
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii,
                                        imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = {
                                        if (custom.isNotBlank()) { model = custom.trim(); modelDirty = true; page = "models" }
                                    }))
                                Spacer(Modifier.height(10.dp))
                                LetoyPrimaryButton(
                                    stringResource(R.string.model_custom_use),
                                    onClick = { model = custom.trim(); modelDirty = true; page = "models" },
                                    enabled = custom.isNotBlank())
                            }
                        }
                    }
                    else -> {
                        SheetHeader(stringResource(R.string.model_override_title), back = false, onIcon = onDismiss)
                        SheetGroup {
                            // Worker 不在这层（归抽屉胶囊切）：这里只挑当前 Worker 的接入家；
                            // CLI 自身登录也是内置 Provider（agy 仅这一项）
                            SheetNextRow(stringResource(R.string.model_sheet_provider),
                                provider?.name ?: loginLabel) { page = "providers" }
                        }
                        SheetGroup {
                            // 默认档副标题：走 Provider = 端点自己决定；CLI 登录显示 CLI 自报的实际模型
                            val defaultSub = if (provider != null) stringResource(R.string.model_default_endpoint)
                                else info.loginProvider?.observedModel?.ifBlank { null }
                                    ?: info.effective.takeIf { it.viaLogin && info.model.isEmpty() }
                                        ?.model?.ifBlank { null }
                                ?: stringResource(R.string.model_default_cli)
                            SheetOption(stringResource(R.string.model_sheet_default), defaultSub, model.isEmpty()) {
                                model = ""; modelDirty = true
                            }
                            catalog.forEach { m ->
                                SheetRowDivider()
                                SheetOption(m.id, m.name.takeIf { it.isNotBlank() && it != m.id }, model == m.id) {
                                    model = m.id; modelDirty = true
                                }
                            }
                            SheetRowDivider()
                            SheetOption(stringResource(R.string.model_sheet_custom),
                                customModel, customModel != null) {
                                custom = customModel ?: ""
                                page = "custom"
                            }
                        }
                        if (effortOptionsFor(info, provider, model).isNotEmpty()) SheetGroup {
                            SheetNextRow(stringResource(R.string.model_effort_label), effortLabel(effort)) { page = "effort" }
                        }
                        LetoyPrimaryButton(stringResource(R.string.model_sheet_use), onClick = {
                            // 只带用户动过的层（换家时模型也算动过：显式带 model=""，服务端本也会清）
                            val body = selectionBody(
                                providerId = if (providerDirty) (providerId ?: SelectionLogin) else null,
                                model = if (modelDirty) model else null,
                                effort = if (effortDirty) effort else null)
                            state.applySelection(info.id, body)
                            onDismiss()
                        })
                        SheetNote(stringResource(R.string.model_sheet_note))
                    }
                }
            }
        }
    }
    // ProviderEditor 叠在 ModalBottomSheet 上（AlertDialog 正常显示；sheet 不关）
    if (adding) ProviderEditor(null, info.id, addingSaving, info.wireApis, { adding = false }) { body ->
        addingSaving = true
        state.createProvider(body) { ok, id ->
            addingSaving = false
            if (ok) {
                adding = false
                // 服务端已 activate（事务落库）：浮层暂存直接跟上，并清空旧家暂存的模型/强度
                providerId = id
                providerDirty = false
                model = ""
                effort = ""
                modelDirty = false
                effortDirty = false
                page = "models"
                id?.let { state.fetchModels(it) } // 保存后自动拉清单
            }
        }
    }
}

/** 浮层页头：居中标题 + 左侧返回/关闭。 */
@Composable
internal fun SheetHeader(title: String, back: Boolean, onIcon: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(60.dp)) {
        IconButton(onClick = onIcon, modifier = Modifier.align(Alignment.CenterStart)) {
            // 关闭钮读「关闭」不读「返回」（无障碍朗读与图标一致）
            Icon(if (back) LetoyIcons.Back else LetoyIcons.Close,
                contentDescription = stringResource(if (back) R.string.ui_back else R.string.ui_close))
        }
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 56.dp))
    }
}

/** 浮层里的圆角分组卡（行自带内边距，卡不另加）。 */
@Composable
internal fun SheetGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(28.dp), color = floatingColor(), modifier = Modifier.fillMaxWidth()) {
        Column(content = content)
    }
}

@Composable
internal fun SheetRowDivider() {
    HorizontalDivider(
        Modifier.padding(start = 16.dp), thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
}

/** 可选项行：标题(+副标题) + 选中勾。 */
@Composable
internal fun SheetOption(title: String, subtitle: String?, selected: Boolean, enabled: Boolean = true,
    onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = 16.dp, vertical = if (subtitle != null) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
        if (selected) {
            Spacer(Modifier.width(12.dp))
            Icon(LetoyIcons.Check, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        }
    }
}

/** 进入下一页的行：标题 + 当前值 + 右箭头。 */
@Composable
internal fun SheetNextRow(title: String, value: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        // 当前值右对齐贴着箭头（0.39 优化）：原来标题 weight(1f) + 值 weight(1f, fill=false)，
        // Row 把剩余宽对半分给两者，值只占自己内容宽、后半截空着——值和「›」悬在行中间。
        // 现在标题包裹内容（类目名都很短），值独占剩余宽、文字右对齐，长了省略号收尾
        Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
        Text(value, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(1f).padding(start = 12.dp))
        Spacer(Modifier.width(4.dp))
        Icon(LetoyIcons.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp))
    }
}

@Composable
internal fun SheetNote(text: String, modifier: Modifier = Modifier) =
    NoteText(text, modifier) // 浮层里不套默认内边距，由调用方给
