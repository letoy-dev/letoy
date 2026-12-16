package com.letoy.agent.android.chat

import androidx.compose.material3.TextButton

import androidx.compose.material3.ButtonDefaults

import androidx.compose.material3.Button

import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import com.letoy.agent.android.caps.ModuleActivity
import com.letoy.agent.android.caps.ModuleInfo
import com.letoy.agent.android.caps.ModulesRepo
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.letoy.agent.android.setup.LoginActivity
import com.letoy.agent.android.R
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.settings.SettingsActivity
import com.letoy.agent.android.terminal.TerminalActivity
import com.letoy.agent.android.worker.WorkerAuth
import com.letoy.agent.android.worker.WorkerDetailActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.math.PI
import kotlin.math.sin
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.draw.rotate
import com.letoy.agent.android.quota.QuotaBannerView
import com.letoy.agent.android.quota.TopBarQuota
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyPrimaryButton
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.rememberSyncedImeBottom
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.rememberHasWorker
import com.letoy.agent.android.ui.FloatingIconButton
import com.letoy.agent.android.ui.BreathingDot
import com.letoy.agent.android.ui.fadingEdges

/** 没有任何 worker 时的空态——装 worker 或直接用终端 */
@Composable
internal fun NoWorkerCard(modifier: Modifier) {
    val context = LocalContext.current
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(max = 360.dp)) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp)) {
                Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null,
                    modifier = Modifier.fillMaxSize())
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.chat_noworker_title), style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
            Text(stringResource(R.string.chat_noworker_sub), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(20.dp))
            LetoyPrimaryButton(stringResource(R.string.chat_noworker_install), onClick = {
                context.startActivity(Intent(context, com.letoy.agent.android.setup.SetupActivity::class.java)
                    .putExtra(com.letoy.agent.android.setup.SetupActivity.EXTRA_STEP,
                        com.letoy.agent.android.setup.SetupActivity.STEP_WORKERS))
            })
            LetoyTextButton(onClick = {
                context.startActivity(Intent(context, com.letoy.agent.android.terminal.TerminalActivity::class.java))
            }) { Text(stringResource(R.string.terminal_open)) }
        }
    }
}

// ═══ 登录态引导（docs/chat-auth.md）═══

/** 引导目标的统一跳转口（空态卡/提示条/错误气泡行动钮共用）。 */
internal fun openConnect(context: Context, state: ChatState, target: String) {
    when (target) {
        // 原生登录页只有 claude/codex；其余 Worker（dsh 填 Key）的「登录」落到终端跑 loginCmd
        "login" -> if (state.currentWorker.managedLogin) AppNav.open(context, Intent(context, LoginActivity::class.java)
            .putExtra("worker", state.worker).putExtra("from", "chat"))
            else openConnect(context, state, "terminal")
        "terminal" -> AppNav.open(context, Intent(context, TerminalActivity::class.java)
            .putExtra("cmd", state.currentWorker.loginCmd.ifBlank { state.worker }))
        // 可选包 Worker 未安装：终端里跑它的安装命令
        "install" -> AppNav.open(context, Intent(context, TerminalActivity::class.java)
            .putExtra("cmd", state.currentWorker.installCmd))
        "settings" -> AppNav.open(context, Intent(context, SettingsActivity::class.java)
            .putExtra("checkUpdate", true))
        "worker", "provider" -> AppNav.open(context, Intent(context, WorkerDetailActivity::class.java)
            .putExtra("worker", state.worker))
        "sheet-providers" -> state.openModelSheet(page = "providers")
        "sheet-add" -> state.openModelSheet(startAdding = true)
    }
}

/** 一个未就绪状态的展示数据（各状态共用骨架） */
private data class GateUi(
    val title: String, val body: String,
    val primary: String, val primaryTarget: String,
    val secondary: String?, val secondaryTarget: String?,
    val errorTone: Boolean, // 角标/圆点用 error 色还是 outline 色
)

@Composable
private fun gateUi(gate: WorkerAuth, state: ChatState): GateUi {
    val label = state.currentWorker.label
    val supportsProvider = state.currentWorker.supportsProvider
    // not_logged_in / expired 的次行动：支持 Provider 的 Worker 引导选/加 Provider；不支持的改给切换 Worker
    val hasProvider = state.providers.any { it.worker == state.worker }
    val pickSecondary: Pair<String?, String?> = if (supportsProvider) {
        if (hasProvider) stringResource(R.string.gate_btn_use_provider) to "sheet-providers"
        else stringResource(R.string.gate_btn_use_apikey) to "sheet-add"
    } else {
        stringResource(R.string.gate_btn_switch_worker).takeIf { state.workers.size > 1 } to "drawer"
    }
    return when (gate.state) {
        // 可选包（不随 runtime 分发）缺失：引导一键安装，而不是去查运行时更新
        "cli_missing" -> if (state.currentWorker.installCmd.isNotBlank()) GateUi(
            stringResource(R.string.gate_title_missing_fmt, label),
            stringResource(R.string.gate_body_install_fmt, label),
            stringResource(R.string.gate_btn_install_fmt, label), "install",
            stringResource(R.string.gate_btn_switch_worker).takeIf { state.workers.size > 1 }, "drawer",
            errorTone = true)
        else GateUi(
            stringResource(R.string.gate_title_missing_fmt, label),
            stringResource(R.string.gate_body_missing_fmt, label),
            stringResource(R.string.gate_btn_check_update), "settings",
            stringResource(R.string.gate_btn_switch_worker).takeIf { state.workers.size > 1 }, "drawer",
            errorTone = true)
        "expired" -> GateUi(
            stringResource(R.string.gate_title_expired_fmt, label),
            if (gate.email != null) stringResource(R.string.gate_body_expired_fmt, gate.email)
            else stringResource(R.string.gate_body_expired),
            stringResource(R.string.gate_btn_relogin), "login",
            pickSecondary.first, pickSecondary.second, errorTone = true)
        "no_api_key" -> GateUi(
            stringResource(R.string.gate_title_nokey_fmt,
                state.currentWorker.effective.name.ifBlank { label }),
            stringResource(R.string.gate_body_nokey),
            stringResource(R.string.gate_btn_add_key), "worker",
            stringResource(R.string.gate_btn_login_instead), "login", errorTone = false)
        else -> GateUi( // not_logged_in 及其余未就绪态
            stringResource(R.string.gate_title_login_fmt, label),
            stringResource(if (supportsProvider) R.string.gate_body_login else R.string.gate_body_login_cli_only),
            stringResource(R.string.gate_btn_login_fmt, label),
            if (state.currentWorker.managedLogin) "login" else "terminal",
            pickSecondary.first, pickSecondary.second, errorTone = false)
    }
}

/** 空态：就绪=品牌问候（现状）；未就绪=引导卡。Crossfade 过渡——
 *  冷启动 auth=null 先问候，/workers 回来切卡不硬闪（ChatState 进程单例，
 *  热启动时上次 auth 还在，不闪）。targetState 用 gate 本身、内容读 lambda 收到的那份：
 *  淡出中的旧卡重组时实时 state.gate 可能已变 null，读它会炸。 */
@Composable
internal fun EmptyState(state: ChatState, modifier: Modifier, onOpenDrawer: () -> Unit) {
    val context = LocalContext.current
    // 一个 worker 都没有（也没有内置）时，先引导装 worker，而不是显示“登录/凭据”卡。
    // 必须用 revision 感知的那份：卸载后不重建页面也要立刻切到空态
    if (!rememberHasWorker()) {
        NoWorkerCard(modifier)
        return
    }
    Crossfade(targetState = state.gate, modifier = modifier, label = "emptyState") { gate ->
      Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (gate == null) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp)) {
                Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null,
                    modifier = Modifier.fillMaxSize())
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.chat_empty), style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
        } else {
            val ui = gateUi(gate, state)
            val view = LocalView.current
            val pulse = remember { Animatable(0f) }
            // 拦截反馈：空态时主钮脉冲 + 触感（提示条不在场）。
            // seen 记首次组合时的计数：authNudge 是进程级计数，只重放「进入之后」的新拍
            val seen = remember { state.authNudge }
            LaunchedEffect(state.authNudge) {
                if (state.authNudge > seen) {
                    view.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30)
                        HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
                    pulse.snapTo(0f); pulse.animateTo(1f, tween(600, easing = LinearEasing))
                }
            }
            Column(Modifier.widthIn(max = 360.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                // Logo 居中、角标压右下（原来 Logo 贴 64dp 框左上，整体视觉偏左 4dp）
                Box(Modifier.size(64.dp)) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(56.dp).align(Alignment.Center)) {
                        Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null,
                            modifier = Modifier.fillMaxSize())
                    }
                    // 状态角标：surface 底 + outline 描边圆 + 状态色圆点（无合适图标，退化方案）
                    val tone = if (ui.errorTone) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                    Box(Modifier.align(Alignment.BottomEnd).size(20.dp)
                        .clip(CircleShape).background(MaterialTheme.colorScheme.surface)
                        .border(2.dp, MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(10.dp).background(tone, CircleShape))
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(ui.title, style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(ui.body, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 3)
                Spacer(Modifier.height(24.dp))
                LetoyPrimaryButton(
                    text = ui.primary,
                    onClick = { openConnect(context, state, ui.primaryTarget) },
                    modifier = Modifier.graphicsLayer { // 拦截脉冲：1→1.04→1 一拍
                        val s = 1f + 0.04f * sin(pulse.value * PI).coerceAtLeast(0.0).toFloat() * (1f - pulse.value)
                        scaleX = s; scaleY = s
                    })
                ui.secondary?.let { sec ->
                    val target = ui.secondaryTarget
                    if (target != null) {
                        Spacer(Modifier.height(8.dp))
                        LetoyTextButton(onClick = {
                            if (target == "drawer") onOpenDrawer() else openConnect(context, state, target)
                        }, modifier = Modifier.fillMaxWidth()) { Text(sec) }
                    }
                }
            }
        }
      }
    }
}

/** 提示条：有消息且未就绪时常驻输入卡上方——老会话里登录过期，
 *  空态卡不在场，靠它给入口。文案=状态标题，右钮=主行动。 */
@Composable
internal fun GateBar(state: ChatState, modifier: Modifier) {
    val context = LocalContext.current
    state.gate ?: return // 只在有引导时出场
    val gate = state.gate
    val ui = if (gate != null) gateUi(gate, state) else return
    val view = LocalView.current
    val shake = remember { Animatable(0f) }
    // seen 同 EmptyState：只重放本组件在场期间的新拍，重新进场不补震
    val seen = remember { state.authNudge }
    LaunchedEffect(state.authNudge) {
        if (state.authNudge > seen) {
            view.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30)
                HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
            shake.snapTo(0f); shake.animateTo(1f, tween(300, easing = LinearEasing))
        }
    }
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth().graphicsLayer { // 拦截抖动：±6dp 三拍衰减
            translationX = (sin(shake.value * 3 * 2 * PI) * 6.dp.toPx() * (1f - shake.value)).toFloat()
        }) {
        Row(Modifier.height(48.dp).padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val tone = if (ui.errorTone) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
            Box(Modifier.size(8.dp).background(tone, CircleShape))
            Spacer(Modifier.width(10.dp))
            Text(ui.title, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            LetoyTextButton(onClick = { openConnect(context, state, ui.primaryTarget) }) { Text(ui.primary) }
        }
    }
}

/**
 * 输入卡右上角的模块托盘：
 *  - 默认收起，只露一个圆形「<」；点开向左展开已启用模块，最左是「+」新建
 *  - 展开后图标变「>」，位置固定在输入卡右边缘（[sideMargin] 和输入卡共用同一动画）
 *  - 宽度变化由 expandHorizontally 从右往左展开，收起反向
 */
@Composable
internal fun ModuleTray(sideMargin: androidx.compose.ui.unit.Dp, state: ChatState) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val rev = ModulesRepo.revision
    val sid = state.currentSessionId
    var open by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    LaunchedEffect(sid) {
        repeat(4) {
            if (ModulesRepo.reloadSuspend(ctx, sid) == null) return@LaunchedEffect
            kotlinx.coroutines.delay(1200)
        }
    }
    // 新会话还没有 id：用本地草稿；null 表示跟随全局
    val draft = state.draftModules
    val enabled = if (sid == null && draft != null)
        ModulesRepo.modules.filter { it.globalEnabled && it.id in draft }
    else ModulesRepo.modules.filter { it.enabled }
    val enabledIds = enabled.map { it.id }.toSet()
    // 托盘顺序 = 本会话加入顺序：新增永远追加到最右，和模块本身的排序无关
    var order by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(enabledIds) {
        order = order.filter { it in enabledIds } + enabledIds.filter { it !in order }
    }
    // 已有会话按服务端记录的顺序（sessionIndex）；新会话草稿按本地加入顺序
    val ordered = if (sid != null)
        enabled.sortedBy { if (it.sessionIndex >= 0) it.sessionIndex else Int.MAX_VALUE }
    else enabled.sortedBy { order.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    val pool = ModulesRepo.modules.filter { it.globalEnabled && it.id !in enabledIds }

    fun add(m: ModuleInfo) {
        if (sid == null) state.draftModules = (draft ?: enabledIds) + m.id
        else ModulesRepo.setEnabled(ctx, m.id, true, sid) { err ->
            if (err != null) android.widget.Toast.makeText(ctx, err, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    fun remove(m: ModuleInfo) {
        if (sid == null) state.draftModules = (draft ?: enabledIds) - m.id
        else ModulesRepo.setEnabled(ctx, m.id, false, sid) { err ->
            if (err != null) android.widget.Toast.makeText(ctx, err, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // 收起时箭头朝左（展开到左边），展开后朝右（收起）
    val rotation by animateFloatAsState(if (open) 0f else 180f, tween(200), label = "trayChevron")
    val listState = rememberLazyListState()
    val bg = MaterialTheme.colorScheme.background
    // 只有新增胶囊才滚到可见处；删除时不滚，避免整排跳动
    var prevCount by remember { mutableStateOf(0) }
    // 展开时先对到最右端（最新模块 + 加号），之后只有新增才滚动
    LaunchedEffect(open) { if (open) listState.scrollToItem((ordered.size - 1).coerceAtLeast(0)) }
    LaunchedEffect(ordered.size) {
        // 先瞬时对到末尾，再让胶囊自己做入场动画；用 animateScroll 会和入场方向打架
        if (open && ordered.size > prevCount) {
            kotlinx.coroutines.android.awaitFrame()
            listState.scrollToItem((ordered.size - 1).coerceAtLeast(0))
        }
        prevCount = ordered.size
    }

    Box(Modifier.fillMaxWidth().height(36.dp).padding(start = sideMargin, end = sideMargin)) {
        AnimatedVisibility(
            visible = open,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 36.dp).height(30.dp),
            enter = expandHorizontally(tween(220), expandFrom = Alignment.End) + fadeIn(tween(180)),
            exit = shrinkHorizontally(tween(180), shrinkTowards = Alignment.End) + fadeOut(tween(140)),
        ) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                // 胶囊区：右侧留给固定的 +，渐变只盖胶囊，不会在 + 位置留阴影
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    LazyRow(state = listState, modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically) {
                        items(ordered, key = { it.id }) { m ->
                            TrayChip(m.name, Modifier.animateItem(
                                fadeInSpec = tween(180),
                                placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                fadeOutSpec = tween(140),
                            )) { remove(m) }
                        }
                    }
                    // 表格式渐隐：还有内容没露出来的一侧盖一层同色渐变
                    if (listState.canScrollBackward) Box(Modifier.align(Alignment.CenterStart)
                        .width(22.dp).fillMaxHeight()
                        .background(androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(bg, bg.copy(alpha = 0f)))))
                    if (listState.canScrollForward) Box(Modifier.align(Alignment.CenterEnd)
                        .width(22.dp).fillMaxHeight()
                        .background(androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(bg.copy(alpha = 0f), bg))))
                }
                Spacer(Modifier.width(6.dp))
                TrayCircle(LetoyIcons.Plus, stringResource(R.string.module_new), 0f) {
                    showPicker = true
                }
            }
        }
        TrayCircle(LetoyIcons.ChevronRight, null, rotation, Modifier.align(Alignment.CenterEnd)) {
            open = !open
        }
    }

    if (showPicker) {
        SessionModulePicker(pool, onDismiss = { showPicker = false }, onAdd = { add(it) })
    }
}

/** 本会话模块：从全局已启用里挑，只影响当前会话 */
@Composable
private fun SessionModulePicker(pool: List<ModuleInfo>, onDismiss: () -> Unit,
                                onAdd: (ModuleInfo) -> Unit) {
    val ctx = LocalContext.current
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp)) {
            Column(Modifier.padding(vertical = 14.dp)) {
                Text(stringResource(R.string.module_session_title), style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 20.dp))
                Text(stringResource(R.string.module_session_hint),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                if (pool.isEmpty()) {
                    Text(stringResource(R.string.module_session_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp))
                } else {
                    val scope = rememberCoroutineScope()
                    var removing by remember { mutableStateOf<Set<String>>(emptySet()) }
                    LazyColumn(Modifier.heightIn(max = 380.dp).padding(top = 4.dp)) {
                        items(pool, key = { it.id }) { m ->
                            AnimatedVisibility(visible = m.id !in removing,
                                exit = shrinkVertically(tween(170)) + fadeOut(tween(120))) {
                            Row(Modifier.fillMaxWidth()
                                .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(140),
                                    placementSpec = spring(stiffness = Spring.StiffnessMediumLow))
                                .clickable {
                                    if (m.id in removing) return@clickable
                                    removing = removing + m.id
                                    // 立刻提交添加，防止用户在 170ms 退场动画内点外侧关闭弹窗取消协程导致添加丢失
                                    onAdd(m)
                                    scope.launch {
                                        kotlinx.coroutines.delay(170)
                                        onDismiss() // 关掉浮窗，胶囊入场才看得到
                                    }
                                }
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(m.name, style = MaterialTheme.typography.bodyLarge)
                                    if (m.tagline.isNotBlank()) Text(m.tagline,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.outline, maxLines = 1)
                                }
                                Icon(LetoyIcons.Plus, null, Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary)
                            }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    LetoyTextButton(onClick = {
                        onDismiss()
                        ctx.startActivity(Intent(ctx, ModuleActivity::class.java))
                    }) { Text(stringResource(R.string.module_session_settings)) }
                    LetoyTextButton(onClick = onDismiss) { Text(stringResource(R.string.module_session_done)) }
                }
            }
        }
    }
}

/** 已启用的胶囊：尾部小 x 取消当前会话引用 */
@Composable
private fun TrayChip(name: String, modifier: Modifier = Modifier, onRemove: () -> Unit) {
    var entered by remember { mutableStateOf(false) }
    val p by animateFloatAsState(if (entered) 1f else 0f,
        spring(dampingRatio = .72f, stiffness = Spring.StiffnessMediumLow), label = "chipIn")
    LaunchedEffect(Unit) { entered = true }
    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier.graphicsLayer {
            alpha = p
            scaleX = .82f + .18f * p
            scaleY = .82f + .18f * p
            // 统一从右侧滑入（+48dp → 0）：新胶囊无论排在哪个位置，都从右往左落位
            translationX = 48.dp.toPx() * (1f - p)
        }) {
        Row(Modifier.padding(start = 10.dp, end = 2.dp, top = 3.dp, bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer, maxLines = 1)
            Spacer(Modifier.width(4.dp))
            Box(Modifier.size(24.dp).clip(CircleShape).clickable(onClick = onRemove),
                contentAlignment = Alignment.Center) {
                Icon(LetoyIcons.Close, stringResource(R.string.module_session_remove),
                    Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = .7f))
            }
        }
    }
}

@Composable
private fun TrayCircle(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String?,
                       rotate: Float, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.size(30.dp).clip(CircleShape)
        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f))
        .clickable(onClick = onClick),
        contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(16.dp).rotate(rotate),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
