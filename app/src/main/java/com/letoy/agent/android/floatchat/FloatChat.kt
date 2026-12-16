package com.letoy.agent.android.floatchat

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.WorkerInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import com.letoy.agent.android.chat.*
import com.letoy.agent.android.ui.FloatingIconButton
import com.letoy.agent.android.chat.InputBar
import com.letoy.agent.android.chat.MessageView
import com.letoy.agent.android.chat.itemModifier
import com.letoy.agent.android.chat.openConnect
import com.letoy.agent.android.chat.rememberChatScrollPinning
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyTextButton

/** 悬浮框从哪边出来：面板左/右侧（跟面板一起），分享进来的从底部 */
internal enum class FloatEnter { LEFT, RIGHT, BOTTOM }

private enum class FloatPage { CHAT, SESSIONS }

private val CardShape = RoundedCornerShape(28.dp)
private val CardTopBarHeight = 60.dp

/**
 * 悬浮对话框（docs/edge-float.md）：透明 Activity 上一张圆角卡片，
 * 从面板那一侧滑出，在任何 App 上面直接聊。状态是 [ChatState.floating] 那一份——自己的当前会话，
 * 关掉不打断正在生成的回复（轮挂在 ChatState 上，不挂在 Activity 上）。
 *
 * [onCaptureScreen] 截下面 App 的画面：调用方负责真正截图（经无障碍服务），这里负责先收键盘、
 * 把整个对话框淡出、截完淡回，再把截图挂成待发图。
 */
@Composable
internal fun FloatChatScreen(
    state: ChatState,
    enter: FloatEnter,
    resetToChatSeq: Int = 0,
    capture: suspend () -> Pair<android.net.Uri?, String?>,
    onOpenInApp: () -> Unit,
    onClosed: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val density = LocalDensity.current
    // 0 = 收在面板那一侧，1 = 完全展开；dragX 记往面板一侧拖了多远（px，朝面板为正）
    val appear = remember { Animatable(0f) }
    val dragX = remember { Animatable(0f) }
    var closing by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf(FloatPage.CHAT) }
    LaunchedEffect(resetToChatSeq) { if (resetToChatSeq > 0) page = FloatPage.CHAT }
    // 截屏时整个对话框（遮罩+卡片）先淡出，截完再淡入
    val veil = remember { Animatable(1f) }
    var capturing by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeBottom by rememberUpdatedState(WindowInsets.ime.getBottom(density))
    // 关闭方向（屏幕 x 方向的符号）：往面板那一侧；从下面出来的往右
    val toPanel = if (enter == FloatEnter.LEFT) -1f else 1f

    LaunchedEffect(Unit) { appear.animateTo(1f, tween(280, easing = FastOutSlowInEasing)) }

    fun close() {
        if (closing) return
        closing = true
        scope.launch {
            appear.animateTo(0f, tween(220, easing = FastOutLinearInEasing))
            onClosed()
        }
    }

    /** 看屏幕提问：收键盘 → 对话框淡出 → 截底下 App 的画面 → 淡回来，截图放进待发图片。 */
    fun captureScreen() {
        if (capturing) return
        capturing = true
        scope.launch {
            if (imeBottom > 0) {
                keyboard?.hide()
                focusManager.clearFocus()
                var waited = 0 // 等键盘收完，免得截进去
                while (imeBottom > 0 && waited < 600) {
                    delay(50)
                    waited += 50
                }
            }
            veil.animateTo(0f, tween(110))
            withFrameNanos { }
            withFrameNanos { }
            val (uri, error) = capture()
            veil.animateTo(1f, tween(180))
            capturing = false
            if (uri == null) Toast.makeText(context, error ?: context.getString(R.string.float_capture_fail), Toast.LENGTH_SHORT).show()
            else state.attachImage(uri)
        }
    }

    BackHandler {
        if (page == FloatPage.SESSIONS) page = FloatPage.CHAT else close()
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screenH = constraints.maxHeight
        val layoutDir = LocalLayoutDirection.current
        val sideInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        val insetLeft = sideInsets.getLeft(density, layoutDir)
        val insetRight = sideInsets.getRight(density, layoutDir)
        val navBottom = WindowInsets.navigationBars.getBottom(density)
        val padH = with(density) { 12.dp.roundToPx() }
        val cardW = (constraints.maxWidth - insetLeft - insetRight - padH * 2).coerceAtLeast(1)
        val gap = with(density) { 12.dp.roundToPx() }
        val statusTop = WindowInsets.statusBars.getTop(density)
        val ime = WindowInsets.ime.getBottom(density)
        // 键盘弹出时紧贴键盘上方，不再白占 screenH / 5，避免横屏/分屏卡片塌缩把 InputBar 裁没；
        // 未弹键盘时保留 1/5 屏高（且不压导航栏）方便看底下页面。
        val bottomGap = if (ime > 0) ime + gap else max(screenH / 5, navBottom + gap)
        val maxH = if (state.phoneMode) 0.42f else 0.72f
        val availH = (screenH - bottomGap - statusTop - gap).coerceAtLeast(0)
        // 至少留出顶栏(60dp) + 完整 InputBar 的高度，避免多行输入/挂图/横屏被裁切
        val minUsableH = with(density) { 220.dp.roundToPx() }
        val desiredH = max((screenH * maxH).toInt(), minUsableH)
        val cardH = min(desiredH, availH).coerceAtLeast(0)
        val cardTop = (screenH - bottomGap - cardH).coerceAtLeast(statusTop + gap)
        val dragFraction = { (dragX.value / cardW).coerceIn(0f, 1f) }

        // 半透明遮罩：点一下关闭（截屏淡出期间屏蔽点击防误关丢图）
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = appear.value * veil.value * (1f - dragFraction()) }
                .background(Color.Black.copy(alpha = 0.32f))
                .pointerInput(Unit) { detectTapGestures { if (!capturing) close() } }
        )

        val velocity = remember { VelocityTracker() }
        val padStartDp = with(density) { (insetLeft + padH).toDp() }
        val padEndDp = with(density) { (insetRight + padH).toDp() }
        Box(
            Modifier
                .offset { IntOffset(0, cardTop) }
                .padding(start = padStartDp, end = padEndDp)
                .fillMaxWidth()
                .height(with(density) { cardH.toDp() })
                // 往面板一侧拖：pointerInput 必须在 graphicsLayer 之前，否则平移后的局部坐标反馈给
                // detectHorizontalDragGestures 会造成左右抽搐震荡与甩手速度失真。
                .pointerInput(enter, cardW) {
                    detectHorizontalDragGestures(
                        onDragStart = { velocity.resetTracking() },
                        onDragEnd = {
                            val v = velocity.calculateVelocity().x * toPanel
                            if (dragX.value > cardW * 0.3f || v > 1200f) {
                                closing = true
                                scope.launch {
                                    dragX.animateTo(cardW.toFloat(), tween(180, easing = FastOutLinearInEasing))
                                    onClosed()
                                }
                            } else {
                                scope.launch { dragX.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 600f)) }
                            }
                        },
                        onDragCancel = { scope.launch { dragX.animateTo(0f) } },
                    ) { change, dx ->
                        change.consume()
                        velocity.addPosition(change.uptimeMillis, change.position)
                        scope.launch { dragX.snapTo((dragX.value + dx * toPanel).coerceAtLeast(0f)) }
                    }
                }
                .graphicsLayer {
                    val p = appear.value
                    // 从面板内侧边缘带轻微缩放+渐显滑出；关闭沿原路滑回（分享进来的从下往上）
                    if (enter == FloatEnter.BOTTOM) {
                        translationY = (1f - p) * size.height * 0.12f
                        translationX = dragX.value
                    } else {
                        translationX = toPanel * ((1f - p) * size.width * 0.35f + dragX.value)
                    }
                    scaleX = 0.9f + 0.1f * p
                    scaleY = scaleX
                    alpha = p * veil.value * (1f - 0.6f * dragFraction())
                    transformOrigin = when (enter) {
                        FloatEnter.LEFT -> TransformOrigin(0f, 0.5f)
                        FloatEnter.RIGHT -> TransformOrigin(1f, 0.5f)
                        FloatEnter.BOTTOM -> TransformOrigin(0.5f, 1f)
                    }
                }
                .shadow(24.dp, CardShape)
                .clip(CardShape)
                .background(MaterialTheme.colorScheme.background)
                .then(if (androidx.compose.foundation.isSystemInDarkTheme())
                    Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, CardShape) else Modifier),
        ) {
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    if (targetState == FloatPage.SESSIONS) {
                        (slideInHorizontally { it } + fadeIn()) togetherWith (slideOutHorizontally { -it / 3 } + fadeOut())
                    } else {
                        (slideInHorizontally { -it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { it } + fadeOut())
                    }
                },
                label = "floatPage",
            ) { p ->
                when (p) {
                    FloatPage.CHAT -> FloatChatCard(state,
                        onTitle = { page = FloatPage.SESSIONS },
                        onCaptureScreen = ::captureScreen,
                        onOpenInApp = onOpenInApp,
                        onClose = ::close)
                    FloatPage.SESSIONS -> FloatSessionsPage(state, onBack = { page = FloatPage.CHAT })
                }
            }
        }
    }
}

/** 卡片里的聊天页：顶栏（● Worker 会话名 ▾ ｜ 新对话 ｜ 在 letoy 中打开 ｜ 关闭）+ 消息列表 + 输入框。 */
@Composable
private fun FloatChatCard(
    state: ChatState,
    onTitle: () -> Unit,
    onCaptureScreen: () -> Unit,
    onOpenInApp: () -> Unit,
    onClose: () -> Unit,
) {
    val transparent = MaterialTheme.colorScheme.surface.copy(alpha = 0f)
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().height(CardTopBarHeight).padding(start = 8.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(onClick = onTitle)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val dot = if (state.alive && state.gate == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                Box(Modifier.size(8.dp).background(dot, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(state.currentWorker.label, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.outline, maxLines = 1)
                Spacer(Modifier.width(6.dp))
                val title = state.currentSessionId?.let { id -> state.sessions.find { it.id == id }?.title }
                    ?.ifBlank { stringResource(R.string.chat_untitled) } ?: stringResource(R.string.chat_new_session)
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurface,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(2.dp))
                Icon(LetoyIcons.ChevronDown, contentDescription = stringResource(R.string.float_switch_session),
                    Modifier.size(18.dp))
            }
            FloatingIconButton(LetoyIcons.NewChat, stringResource(R.string.chat_new_session), state::newSession,
                container = transparent, shadow = false)
            FloatingIconButton(LetoyIcons.Expand, stringResource(R.string.float_open_in_app), onOpenInApp,
                container = transparent, shadow = false)
            FloatingIconButton(LetoyIcons.Close, stringResource(R.string.float_close), onClose,
                container = transparent, shadow = false)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            FloatMessageList(state, Modifier.fillMaxSize())
            if (state.messages.isEmpty() && !state.loadingHistory) {
                Text(stringResource(if (state.phoneMode) R.string.float_empty_phone else R.string.chat_empty),
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp))
            }
            if (state.historyMasked) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background.copy(alpha = .96f))
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null) {},
                    contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.outline)
                }
            }
        }
        // 当前 Worker 没登录/没 Key：悬浮框里不铺整套引导，给一句话 + 去 letoy 里处理
        state.gate?.let {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
                Row(Modifier.height(44.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.float_gate_fmt, state.currentWorker.label),
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    LetoyTextButton(onClick = onOpenInApp) { Text(stringResource(R.string.float_open_in_app)) }
                }
            }
        }
        InputBar(state, onCaptureScreen = onCaptureScreen)
    }
}

/** 消息列表：同主聊天页口径（reverseLayout，最新在底；贴底跟随，手拖离底就停跟）。 */
@Composable
private fun FloatMessageList(state: ChatState, modifier: Modifier) {
    val context = LocalContext.current
    val listState = remember(state.viewEpoch) { LazyListState() }
    val scope = rememberCoroutineScope()
    val pinning = rememberChatScrollPinning(listState, state)
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start && listState.canScrollBackward) {
                state.followBottom = false
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && !listState.canScrollBackward) state.followBottom = true
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.totalItemsCount }.collect { count ->
            if (state.followBottom && count > 0) scope.launch { listState.scrollToItem(0) }
        }
    }
    Box(modifier) {
        LazyColumn(state = listState, reverseLayout = true,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxSize().then(pinning.listModifier)) {
            val all = state.messages
            itemsIndexed(all.asReversed(), key = { _, m -> m.id }) { reversedIndex, m ->
                val prev = all.getOrNull(all.size - 2 - reversedIndex)
                val canRetry = !m.me && !m.notice &&
                    (m.outcome == "error" || m.outcome == "stopped") &&
                    !state.busy && all.lastOrNull { !it.notice } === m
                Box(pinning.itemModifier(reversedIndex, m.id)) {
                    MessageView(m, showTime = !m.notice && (prev == null || m.timestamp - prev.timestamp > TIME_GAP_MS),
                        onAction = { target -> openConnect(context, state, target) },
                        onRetry = { state.retryFailed(m) }, canRetry = canRetry,
                        onEditResend = { state.input = it })
                }
            }
        }
        AnimatedVisibility(!state.followBottom && listState.canScrollBackward,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)) {
            FloatingIconButton(LetoyIcons.ChevronDown, stringResource(R.string.chat_to_bottom), {
                state.followBottom = true
                scope.launch { listState.scrollToItem(0) }
            }, shadow = false)
        }
    }
}

/** 卡片内翻到的会话页：‹ 返回、Worker 切换、新对话、当前 Worker 的会话（在跑转圈、未读圆点，同抽屉）。 */
@Composable
private fun FloatSessionsPage(state: ChatState, onBack: () -> Unit) {
    LaunchedEffect(Unit) {
        state.reloadConfig(quiet = true)
        while (true) {
            state.reloadSessions(loadSelected = false)
            delay(3000)
        }
    }
    val transparent = MaterialTheme.colorScheme.surface.copy(alpha = 0f)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(CardTopBarHeight).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            FloatingIconButton(LetoyIcons.Back, stringResource(R.string.float_back), onBack,
                container = transparent, shadow = false)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.drawer_sessions), style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        }
        // Worker 切换：悬浮框自己记，不改主聊天页的当前 Worker；多 Worker 支持横向滚动
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.workers.ifEmpty { WorkerInfo.fallback }.forEach { w ->
                val on = w.id == state.worker
                Surface(
                    onClick = { state.switchWorker(w.id) },
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (on) .12f else .05f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Text(w.label, style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 12.dp)) {
            item(key = "new") {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .clickable { state.newSession(); onBack() }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(LetoyIcons.NewChat, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.chat_new_session), style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)
                }
            }
            if (state.sessions.isEmpty()) item(key = "empty") {
                Text(stringResource(R.string.drawer_empty), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(16.dp))
            }
            items(state.sessions, key = { it.id }) { row ->
                val selected = row.id == state.currentSessionId
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (selected) .07f else 0f))
                    .clickable {
                        if (!selected) state.selectSession(row.id)
                        onBack()
                    }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(row.title.ifBlank { stringResource(R.string.chat_untitled) },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (row.id in state.busySessions) {
                        Spacer(Modifier.width(10.dp))
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (row.id in state.unreadSessions) {
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                    }
                }
            }
        }
    }
}

/** 悬浮框可见期间的健康轮询（同主聊天页：2 秒一次，顺带静默同步和每 6 秒拉一次四层配置）。 */
@Composable
internal fun FloatHealthPoll(state: ChatState, resumed: Boolean) {
    LaunchedEffect(resumed) {
        while (resumed) {
            suspendCancellableCoroutine { continuation ->
                state.pollHealth({ continuation.isActive }) { if (continuation.isActive) continuation.resume(Unit) }
            }
            delay(2000)
        }
    }
}
