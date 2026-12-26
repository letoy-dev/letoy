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
import androidx.compose.ui.draw.drawBehind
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

@Composable
fun ChatPage(onOpen: (Class<*>) -> Unit) {
    val context = LocalContext.current
    // 进程级单例：换语言 recreate 等重建后拿回同一个实例，在跑的轮与视图状态不丢
    val state = remember { ChatState.get(context) }
    val lifecycle = (context as ComponentActivity).lifecycle
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            // 从模块库/详情返回时全局 reload 会覆盖会话缓存，这里按当前会话重拉一次
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                com.letoy.agent.android.caps.ModulesRepo.reload(context, state.currentSessionId)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    // 仅在抽屉完全关闭（动画结束）后才通知 SessionDrawer 清搜索词，避免滑出动画期间闪回全部列表
    val drawerShown = drawer.targetValue == DrawerValue.Open || drawer.currentValue == DrawerValue.Open || drawer.isAnimationRunning
    BackHandler(drawerShown) { scope.launch { drawer.close() } }
    // 装/卸 worker 后重新拉 /workers：否则当前选择还停在已经卸掉的那个上
    val workersRev = com.letoy.agent.android.runtime.install.WorkerPacks.revision
    LaunchedEffect(workersRev) {
        state.reloadConfig()
        com.letoy.agent.android.quota.QuotaHub.refresh(context) // 装/卸 worker 后订阅类余量条目跟着变
        com.letoy.agent.android.caps.ModulesRepo.reload(context, state.currentSessionId) // 模块 chips 跟着 workerd 起来后重拉
    }
    LaunchedEffect(resumed) {
        com.letoy.agent.android.quota.QuotaHub.chatResumed = resumed // 余量提醒：聊天页在前台走横幅，否则发通知
        if (resumed) {
            state.syncFromPrefs() // Worker 页可能改了当前 Worker
            state.markSeen() // 回到前台正停在这个会话上 = 看到了：撤掉它的「回复完成」通知
            // 回前台拉一遍余量（workerd 回缓存、过期的在后台补查后推 quota.changed）
            com.letoy.agent.android.quota.QuotaHub.refresh(context)
        }
        while (resumed) {
            suspendCancellableCoroutine { continuation ->
                state.pollHealth({ continuation.isActive }) { if (continuation.isActive) continuation.resume(Unit) }
            }
            delay(2000)
        }
    }
    LaunchedEffect(resumed, drawerShown) {
        if (drawerShown) keyboard?.hide()
        while (resumed && drawerShown) {
            state.reloadSessions(loadSelected = false)
            delay(3000)
        }
    }
    // 抽屉收起：交还焦点——抽屉里的搜索框收起后仍组合在屏外，焦点留在它身上
    // 键盘不收、打的字进了看不见的搜索框
    val focusManager = LocalFocusManager.current
    val drawerWasOpen = remember { booleanArrayOf(false) }
    LaunchedEffect(drawerShown) {
        if (drawerShown) drawerWasOpen[0] = true
        else if (drawerWasOpen[0]) { drawerWasOpen[0] = false; focusManager.clearFocus() }
    }
    // 抽屉真实宽度（px）：遮罩灰度按「当前偏移 / 抽屉宽度」连续算，拖动和动画期间都跟随。
    var drawerWidthPx by remember { mutableStateOf(0f) }
    ModalNavigationDrawer(drawerState = drawer,
        // 自带 scrim 在 material3 1.4 只按 settledValue 变 open，展开完成后会闪一下再消失；
        // 关掉它，改在内容层按抽屉偏移自己画连续渐变遮罩（见 DrawerScrim）。
        scrimColor = Color.Transparent,
        drawerContent = {
            ModalDrawerSheet(modifier = Modifier.fillMaxWidth(.8f).widthIn(max = 360.dp)
                .onSizeChanged { drawerWidthPx = it.width.toFloat() },
                drawerContainerColor = MaterialTheme.colorScheme.background, windowInsets = WindowInsets(0)) {
                SessionDrawer(state, open = drawerShown, onPick = { row ->
                    if (state.currentSessionId != row.id) state.selectSession(row.id)
                    scope.launch { drawer.close() } // 页内导航：换会话收抽屉
                }, onOpen = { cls ->
                    // 跳独立页（设置等）：抽屉保持展开——收起动画叠在页面切换下面观感很怪，
                    // 回来时抽屉还在原处才是「原地跳出去又跳回来」
                    onOpen(cls)
                })
            }
        }) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            // 页面根是裸 Box（无 Surface），LocalContentColor 默认是黑色；包住整棵子树，
            // 让 ChatPane、TopBar、QuotaBannerView 和 ProjectSheet 中所有未显式写 color 的文本在深色下也正确可见。
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                ChatPane(state, onOpen, onOpenDrawer = { scope.launch { drawer.open() } })
                TopBar(state, onAvatar = { scope.launch { drawer.open() } })
                // 余量跌破/用完的一次性横幅（App 在前台时代替系统通知），压在顶栏下面
                com.letoy.agent.android.quota.QuotaHub.banner?.let { a ->
                    QuotaBannerView(a, onSwitch = {
                        com.letoy.agent.android.quota.QuotaHub.banner = null
                        scope.launch { drawer.open() }
                    }, onDismiss = { com.letoy.agent.android.quota.QuotaHub.banner = null },
                        modifier = Modifier.statusBarsPadding().padding(top = TopBarHeight, start = 12.dp, end = 12.dp))
                }
                // 协议 12 §4.4：项目浮层（TopBar 副标题点开，仅新会话）
                if (state.projectSheetOpen) ProjectSheet(state) { state.projectSheetOpen = false }
            }
            // 抽屉遮罩：画在主界面之上、抽屉面板之下，随拖动/开合动画连续变灰
            DrawerScrim(drawer, drawerWidthPx)
        }
    }
}

/** 抽屉打开时的主界面遮罩：Material3 自带 scrim 在 1.4 不跟随抽屉动画，
 *  这里直接读抽屉实时偏移画 0.32 黑的渐变层，拖到哪灰到哪、展开后稳定保持。 */
@Composable
private fun DrawerScrim(drawer: DrawerState, drawerWidthPx: Float) {
    val scrim = MaterialTheme.colorScheme.scrim
    Spacer(Modifier.fillMaxSize().drawBehind {
        if (drawerWidthPx <= 0f) return@drawBehind
        val offset = drawer.currentOffset
        val fraction = if (offset.isNaN()) {
            if (drawer.targetValue == DrawerValue.Open) 1f else 0f
        } else {
            ((offset + drawerWidthPx) / drawerWidthPx).coerceIn(0f, 1f)
        }
        if (fraction > 0f) drawRect(scrim.copy(alpha = 0.32f * fraction))
    })
}

@Composable
private fun TopBar(state: ChatState, onAvatar: () -> Unit) {
    val context = LocalContext.current
    val hasWorker = rememberHasWorker()
    val title = when {
        !hasWorker -> "letoy"
        else -> state.currentSessionId?.let { id -> state.sessions.find { it.id == id }?.title }
            ?.ifBlank { stringResource(R.string.chat_untitled) } ?: stringResource(R.string.chat_new_session)
    }
    val avatarDescription = stringResource(R.string.drawer_sessions)
    // ChatGPT 口径：顶栏平铺无浮层——左两横菜单开抽屉、中标题、右新建，图标无底无影
    val transparent = MaterialTheme.colorScheme.surface.copy(alpha = 0f)
    Box(Modifier.fillMaxWidth().statusBarsPadding().height(TopBarHeight).padding(horizontal = 8.dp)) {
        FloatingIconButton(LetoyIcons.Menu, avatarDescription, onAvatar, Modifier.align(Alignment.CenterStart).size(48.dp),
            container = transparent, shadow = false)
        Column(Modifier.align(Alignment.Center).padding(horizontal = 60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 未就绪时第二段换状态短词；圆点不呼吸、同提示条色调
                // （expired/cli_missing 用 error，其余 outline）
                val gate = state.gate
                if (gate != null) {
                    val tone = if (gate.state == "expired" || gate.state == "cli_missing")
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                    Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(8.dp).background(tone, CircleShape))
                    }
                } else BreathingDot(state.alive)
                val word = gate?.let {
                    stringResource(when (it.state) {
                        "expired" -> R.string.gate_word_expired
                        "cli_missing" -> R.string.gate_word_missing
                        "no_api_key" -> R.string.gate_word_nokey
                        else -> R.string.gate_word_signed_out
                    })
                } ?: stringResource(if (state.alive) R.string.health_alive_word else R.string.health_dead_word)
                // 协议 12 §4.4：新会话副标题带项目名（Worker · 项目 · 状态词）；点副标题
                // 新会话弹项目浮层，已有会话只 Toast 完整路径（cwd 建会话时定死，不能换）
                // 主目录不算项目：不显示「root」
                // 副标题的中间段是项目名（原来是 workerd 字样）；主目录也当成一个项目显示
                val projName = state.currentProjectName ?: stringResource(R.string.chat_project_home)
                // 没装任何 worker 时头部不要挂着默认的「Claude Code」——那是假信息
                val first = if (!hasWorker) "Worker" else "${state.currentWorker.label} · $projName"
                val subtitle = if (word.isBlank()) first else "$first · $word"
                Text(subtitle,
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).clip(RoundedCornerShape(50))
                        .clickable(enabled = hasWorker && state.cwdFeature) {
                            if (state.currentSessionId == null) state.openProjectSheet()
                            else android.widget.Toast.makeText(context,
                                context.getString(R.string.chat_project_current_fmt, projName,
                                    state.currentCwd ?: "~"),
                                android.widget.Toast.LENGTH_LONG).show()
                        }.padding(horizontal = 4.dp))
                // 余量小标签（docs/provider-quota.md）：当前 Worker 现在用的那家，点开详情浮窗
                if (hasWorker) TopBarQuota(state)
            }
        }
        // 右上角只留「新建对话」；没 worker 时建了也没法发消息，直接不显示
        if (hasWorker) FloatingIconButton(LetoyIcons.NewChat, stringResource(R.string.chat_new_session), state::newSession,
            Modifier.align(Alignment.CenterEnd).size(48.dp), container = transparent, shadow = false)
    }
}

/** 聊天列表底部 padding 的「非贴底只降不升」持有值，见 ChatPane。 */
private class BottomHold(var value: Dp)

@Composable
private fun ChatPane(state: ChatState, onOpen: (Class<*>) -> Unit, onOpenDrawer: () -> Unit) {
    val hasWorker = rememberHasWorker()
    val context = LocalContext.current
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    val listState = remember(state.viewEpoch) { LazyListState() }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var inputHeight by remember { mutableStateOf(0.dp) }
    // reverseLayout：index 0（最新消息）在视觉底部，列表锚点在底端。
    // 键盘弹起视口从底部缩，底部锚自动保持——贴底跟随零补偿代码，天然同帧。
    // （之前两轮 dispatchRawDelta 逐帧补偿是死路：补偿执行时视口还没缩，
    //  贴底状态下没有可滚空间，增量被 LazyColumn 丢弃。）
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
            // reverseLayout 下 index 0 在底：滚不动 index 0 方向 = 已在最底
            if (!scrolling && !listState.canScrollBackward) state.followBottom = true
        }
    }
    LaunchedEffect(listState) {
        // 新消息到达 / 历史加载：跟底状态下瞬时回底（index 0）。
        // 视口尺寸变化（键盘）不进这个 flow——那是锚点自动处理的，无需滚动。
        snapshotFlow { listState.layoutInfo.totalItemsCount }.collect { count ->
            if (state.followBottom && count > 0) scope.launch { listState.scrollToItem(0) }
        }
    }
    // 浏览历史时固定正文位置，只将输入框抬到键盘上方。
    // 贴底时把 imeBottom 计入列表底部 padding，让最新消息跟随输入框上移。
    val imeBottom by rememberSyncedImeBottom()
    // 滑到底再往下拖会抖一下（真机反馈）：拖动一开始 followBottom 就翻 false，原来
    // 非贴底时底部 padding 直接归 0——可 imeBottom 是 ime∪导航条，键盘收着也有导航条高，
    // 于是按下即塌一截（内容往下跳）、松手回底又撑回去（往上跳）；键盘开着跳一整个键盘高。
    // 改成「非贴底时只降不升」：翻 false 那一刻沿用当前值（不跳），之后键盘升起不跟（正文
    // 钉原地、键盘盖住底缘），键盘收起跟着降（不留空白）。
    // 持有值用普通对象 + SideEffect 回写：只在提交成功后记，不触发额外重组。
    val imeHeld = remember { BottomHold(imeBottom) }
    Box(Modifier.fillMaxSize()) {
        val listBottomExtra = if (state.followBottom) imeBottom else minOf(imeHeld.value, imeBottom)
        SideEffect { imeHeld.value = listBottomExtra }
        LazyColumn(state = listState, reverseLayout = true,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = topInset + 4.dp,
                bottom = inputHeight + 12.dp + listBottomExtra),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.fillMaxSize().then(pinning.listModifier).fadingEdges(topInset, inputHeight + imeBottom)) {
            // 数据倒着给：reverseLayout 下 index 0 在视觉底部 = 最新消息在底、旧的往上翻。
            // key 用消息 id（0.25.54 之前没倒序没 key，新消息出现在顶部——就是「倒序」bug 本尊）
            val all = state.messages
            itemsIndexed(all.asReversed(), key = { _, m -> m.id }) { reversedIndex, m ->
                // 与上一条（时间更早的那条）隔得久才插时间行，第一条总插
                val prev = all.getOrNull(all.size - 2 - reversedIndex)
                // 重试钮（协议 12）：最后一条 assistant 轮、终态 error/stopped、
                // 当前会话空闲（别的会话在跑不影响）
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
        // 空态（ChatGPT 口径：品牌标 + 一句问候，居中在消息区）；切会话历史加载中不显示，
        // 免得旧会话正文清掉前后闪一下「有什么可以帮你」。
        // 当前 Worker 登录没就绪时换引导卡（docs/chat-auth.md §2）
        // 居中口径：铺满消息区（顶栏下沿到输入卡上沿）再在里面居中。原来 align(Center)
        // 挂在 Crossfade 内层 Column 上——Crossfade 自己没带修饰符、包裹内容贴左上，
        // align 落到它内部 Box 上不起作用，Logo 和问候语整块偏到左上角
        // 空态要画在 LazyColumn 之后（上层）：Compose 同级重叠只把点击交给最上层带手势的
        // 节点，铺满的 LazyColumn（scrollable）压在上面时，引导卡的「安装/登录」按钮
        // 一律收不到点击（真机实测未安装引导卡片会吞点击）。卡片本身只有按钮带手势，
        // 别处的拖动照样落到下面的列表。
        if (state.messages.isEmpty() && !state.loadingHistory)
            EmptyState(state, Modifier.fillMaxSize()
                .padding(top = topInset, bottom = inputHeight + imeBottom).padding(horizontal = 32.dp), onOpenDrawer)
        // 切会话的窗口里标题已经换成新的、正文还是上个会话的。
        // 盖一层遮罩，别让人把 A 的内容当成 B 的读/复制（点击也吞掉，免得点到旧正文的图）。
        // 只盖消息区，输入卡照常在下面，切换期间仍可打字。
        if (state.historyMasked) {
            Box(Modifier.fillMaxSize().padding(top = topInset, bottom = inputHeight + imeBottom)
                .background(MaterialTheme.colorScheme.background.copy(alpha = .96f))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null) {},
                contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.outline)
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(bottom = imeBottom)
            .onSizeChanged { inputHeight = with(density) { it.height.toDp() } }) {
            // 提示条（docs/chat-auth.md §3.1）：有消息且未就绪时常驻输入卡上方（空态时引导卡已在说
            // 同一件事，不重复）。高度变化会改 inputHeight，reverseLayout 底锚自动跟随。
            AnimatedVisibility(visible = state.gate != null && state.messages.isNotEmpty() && !state.loadingHistory,
                enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                GateBar(state, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp))
            }
            // 一个 worker 都没装：不发消息，输入条只会误导（占位写着 Claude Code）
            if (hasWorker) {
                ModuleTray(rememberInputSideMargin(state), state)
                InputBar(state)
            }
        }
        AnimatedVisibility(!state.followBottom && listState.canScrollBackward,
            // 进出场动画层（fade/scale 都一样）会把系统投影裁剪成层边界矩形，
            // 阴影下方一条直线断裂、动画结束撤层才恢复——带动画的悬浮按钮一律不带投影
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = inputHeight + imeBottom + 12.dp)) {
            FloatingIconButton(LetoyIcons.ChevronDown, stringResource(R.string.chat_to_bottom), {
                state.followBottom = true
                scope.launch { listState.scrollToItem(0) }
            }, shadow = false)
        }
    }
}

