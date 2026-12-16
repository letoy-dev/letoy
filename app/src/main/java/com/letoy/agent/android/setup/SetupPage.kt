package com.letoy.agent.android.setup

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import com.letoy.agent.android.R
import com.letoy.agent.android.setup.SetupActivity.Companion.STEP_BATTERY
import com.letoy.agent.android.setup.SetupActivity.Companion.STEP_CONNECT
import com.letoy.agent.android.setup.SetupActivity.Companion.STEP_DONE
import com.letoy.agent.android.setup.SetupActivity.Companion.STEP_ERROR
import com.letoy.agent.android.setup.SetupActivity.Companion.STEP_INSTALL
import com.letoy.agent.android.setup.SetupActivity.Companion.STEP_WELCOME
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.install.RuntimeBootstrap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.rememberInstalledWorkerIds
import com.letoy.agent.android.ui.LetoyOutlinedButton
import com.letoy.agent.android.ui.LetoyPrimaryButton
import com.letoy.agent.android.ui.LetoyTextButton

/** 安装自检的四段真实阶段（对应 RuntimeBootstrap：下载 → 解压 → 起服务 → hello）。 */
private enum class Stage { PENDING, ACTIVE, DONE }

private val LogoYellow = Color(0xFFFCCD39)
private val LogoInk = Color(0xFF16283C)
private val OkGreen = Color(0xFF2F7D50)

@Composable
fun SetupPage(step: Int, detail: String, stat: String, progress: Float?, workerd: String,
    extracting: Boolean = false,
    onPrimary: () -> Unit, onSecondary: () -> Unit, onBack: () -> Unit,
    onLoginClaude: () -> Unit = {}, onLoginCodex: () -> Unit = {}, onLoginAgy: () -> Unit = {},
    onApiKey: () -> Unit = {}, onSkip: () -> Unit = {}) {
    Surface(color = MaterialTheme.colorScheme.background) {
        // 欢迎页是独立版面（首屏没有返回键，也要跑开机动画），不套 SettingsHeader
        if (step == STEP_WELCOME) {
            WelcomeStep(onPrimary = onPrimary)
            return@Surface
        }
        val title = stringResource(when (step) {
            STEP_BATTERY -> R.string.setup_title_battery
            STEP_INSTALL -> R.string.setup_title_install
            STEP_ERROR -> R.string.setup_title_error
            STEP_CONNECT -> R.string.setup_title_connect
            else -> R.string.setup_title_done
        })
        val body = when (step) {
            STEP_BATTERY -> stringResource(R.string.setup_body_battery)
            STEP_ERROR -> detail
            STEP_CONNECT -> stringResource(R.string.setup_body_connect)
            else -> stringResource(R.string.setup_body_done_fmt, workerd)
        }
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            SettingsHeader(title, onBack)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                if (step == STEP_CONNECT) {
                    Text(body, style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    Spacer(Modifier.height(16.dp))
                    val installedIds = rememberInstalledWorkerIds()
                    if ("claude" in installedIds)
                        ConnectCard(R.string.setup_connect_login_claude, R.string.setup_connect_login_sub, onLoginClaude)
                    if ("codex" in installedIds) {
                        Spacer(Modifier.height(10.dp))
                        ConnectCard(R.string.setup_connect_login_codex, R.string.setup_connect_login_sub, onLoginCodex)
                    }
                    if ("agy" in installedIds) {
                        Spacer(Modifier.height(10.dp))
                        ConnectCard(R.string.setup_connect_login_agy, R.string.setup_connect_login_sub, onLoginAgy)
                    }
                    // agy 只支持 Google 登录，不能配第三方 Provider；只有存在非 agy Worker 时
                    // 才显示 API Key 入口，避免“只装 agy”点进去回退到 Claude。
                    if (installedIds.any { it != "agy" }) {
                        Spacer(Modifier.height(10.dp))
                        ConnectCard(R.string.setup_connect_apikey, R.string.setup_connect_apikey_sub, onApiKey)
                    }
                    Spacer(Modifier.height(14.dp))
                    // 就绪状态放最后：它是结果，不是这页的主语
                    Text(stringResource(R.string.setup_connect_ready_fmt, workerd),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (step == STEP_INSTALL) {
                    // 四段真实阶段清单：勾只在对应阶段真的过了才亮
                    InstallBody(stat, progress, extracting = extracting, ready = workerd != "?", workerd = workerd)
                } else if (step == STEP_ERROR) {
                    InstallErrorCard(detail)
                } else {
                    SettingsCard {
                        Text(title, style = MaterialTheme.typography.headlineMedium)
                        Text(body, style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 16.dp))
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (step) {
                    // 安装页自己的进度说明在正文里，这里不再放按钮
                    STEP_INSTALL -> {}
                    STEP_CONNECT -> LetoyTextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.setup_connect_skip))
                    }
                    else -> PrimaryCta(
                        text = stringResource(when (step) {
                            STEP_BATTERY -> R.string.setup_btn_battery
                            STEP_ERROR -> R.string.setup_btn_retry
                            else -> R.string.setup_btn_done
                        }),
                        onClick = onPrimary)
                }
                if (step == STEP_BATTERY) LetoyOutlinedButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.setup_btn_battery_skip))
                }
                if (step == STEP_ERROR) Text(stringResource(R.string.setup_retry_note),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * 首屏入场编排：
 * 1) 屏幕中央大号 letoy 图标逐笔描边；
 * 2) 描边完成后慢慢缩小并上移至顶部位置；
 * 3) 向下方依次划出标题与能力提示语；
 * 4) 最后浮现底部「开始安装」按钮与说明。
 */
@Composable
private fun WelcomeStep(onPrimary: () -> Unit) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    var ready by remember { mutableStateOf(false) }
    var ctaReady by remember { mutableStateOf(false) }
    var devOpen by remember { mutableStateOf(false) }
    var sizeBytes by remember { mutableStateOf(0L) }
    var taps by remember { mutableStateOf(0) }
    var lastTap by remember { mutableStateOf(0L) }

    val draw = remember { Animatable(0f) }
    val move = remember { Animatable(0f) }
    val titleEnter = remember { Animatable(0f) }
    val cardEnter = remember { Animatable(0f) }
    val capEnters = remember { List(4) { Animatable(0f) } }
    val ctaEnter = remember { Animatable(0f) }

    // 后台静默查运行时状态与包体大小，不阻塞开场动画
    LaunchedEffect(Unit) {
        launch {
            ready = withContext(Dispatchers.IO) { ProotRuntime.isReady(ctx) }
        }
        launch {
            val s = withContext(Dispatchers.IO) { RuntimeBootstrap.remoteSize(ctx) }
            if (s > 0) sizeBytes = s
        }
    }

    LaunchedEffect(Unit) {
        val scale = runCatching {
            android.provider.Settings.Global.getFloat(
                ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        if (scale == 0f) {
            draw.snapTo(1f)
            move.snapTo(1f)
            titleEnter.snapTo(1f)
            cardEnter.snapTo(1f)
            capEnters.forEach { it.snapTo(1f) }
            ctaReady = true
            ctaEnter.snapTo(1f)
            return@LaunchedEffect
        }
        // 1) 屏幕中央大号图标逐笔描边
        draw.animateTo(1f, tween(920, easing = FastOutSlowInEasing))
        delay(180)
        // 2) 慢慢缩小并上移到顶部位置
        move.animateTo(1f, tween(650, easing = FastOutSlowInEasing))
        delay(80)
        // 3) 向下方依次划出标题与能力提示语
        titleEnter.animateTo(1f, tween(340, easing = FastOutSlowInEasing))
        launch { cardEnter.animateTo(1f, tween(320, easing = FastOutSlowInEasing)) }
        capEnters.forEachIndexed { idx, anim ->
            launch {
                delay(idx * 110L)
                anim.animateTo(1f, tween(340, easing = FastOutSlowInEasing))
            }
        }
        delay(3 * 110L + 340L + 100L)
        // 4) 最后浮现底部开始安装按钮
        ctaReady = true
        ctaEnter.animateTo(1f, tween(400, easing = FastOutSlowInEasing))
    }

    val endTop = 40.dp
    val endSize = 72.dp
    val startSize = 136.dp
    val slideDownPx = with(density) { 18.dp.toPx() }
    val rowSlidePx = with(density) { 14.dp.toPx() }
    val ctaSlideUpPx = with(density) { 16.dp.toPx() }

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        val startTop = ((maxHeight - startSize) / 2f).coerceAtLeast(endTop)
        val curSize = lerp(startSize, endSize, move.value)
        val curTop = lerp(startTop, endTop, move.value)

        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier.weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
            ) {
                Spacer(Modifier.height(endTop))
                // Logo 落位槽：位移完成后无缝接管，支持随内容滚动与 7 连击进开发者选项
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .size(endSize)
                        .clickable(
                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                            indication = null
                        ) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastTap > 1200) taps = 0
                            lastTap = now
                            taps += 1
                            if (taps >= 7) { taps = 0; devOpen = true }
                        }
                ) {
                    if (move.value >= 1f) {
                        LetoyLogo(size = endSize, progress = draw.value)
                    }
                }
                Spacer(Modifier.height(18.dp))
                Column(
                    Modifier.fillMaxWidth()
                        .graphicsLayer {
                            alpha = titleEnter.value
                            translationY = -slideDownPx * (1f - titleEnter.value)
                        }
                        .then(if (titleEnter.value < 0.95f) Modifier.clearAndSetSemantics {} else Modifier),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(stringResource(R.string.setup_welcome_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.setup_welcome_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(top = 6.dp))
                }
                Spacer(Modifier.height(20.dp))
                Box(
                    Modifier.fillMaxWidth()
                        .graphicsLayer {
                            alpha = cardEnter.value
                            translationY = -slideDownPx * (1f - cardEnter.value)
                        }
                        .then(if (cardEnter.value < 0.95f) Modifier.clearAndSetSemantics {} else Modifier)
                ) {
                    SettingsCard {
                        val caps = listOf(
                            R.string.setup_welcome_cap1 to R.string.setup_welcome_cap1_sub,
                            R.string.setup_welcome_cap2 to R.string.setup_welcome_cap2_sub,
                            R.string.setup_welcome_cap3 to R.string.setup_welcome_cap3_sub,
                            R.string.setup_welcome_cap4 to R.string.setup_welcome_cap4_sub,
                        )
                        caps.forEachIndexed { idx, (titleRes, subRes) ->
                            val v = capEnters[idx].value
                            if (idx > 0) {
                                CapabilityDivider(Modifier.graphicsLayer { alpha = v })
                            }
                            CapabilityRow(
                                titleRes = titleRes,
                                subRes = subRes,
                                modifier = Modifier.graphicsLayer {
                                    alpha = v
                                    translationY = -rowSlidePx * (1f - v)
                                }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
            }
            // CTA 钉在底部：最后浮现，不跟着内容滚，拇指够得到；代价说明紧贴按钮
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 18.dp)
                    .graphicsLayer {
                        alpha = ctaEnter.value
                        translationY = ctaSlideUpPx * (1f - ctaEnter.value)
                    }
                    .then(if (ctaEnter.value < 0.95f) Modifier.clearAndSetSemantics {} else Modifier)
            ) {
                PrimaryCta(
                    text = stringResource(if (ready) R.string.setup_welcome_cta_ready else R.string.setup_welcome_cta),
                    onClick = onPrimary,
                    enabled = ctaReady)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HollowDot()
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            ready -> stringResource(R.string.setup_welcome_cost_ready)
                            sizeBytes > 0 -> stringResource(R.string.setup_welcome_cost) +
                                " · " + "%.0f MB".format(sizeBytes / 1e6)
                            else -> stringResource(R.string.setup_welcome_cost)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!ready) Text(stringResource(R.string.setup_welcome_foot),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = 18.dp, top = 4.dp))
            }
        }

        // 居中放大描边 → 缩小上移期间由覆盖层按实时矢量尺寸绘制，保证全程锐利无模糊
        if (move.value < 1f) {
            Box(
                Modifier.fillMaxWidth().padding(top = curTop),
                contentAlignment = Alignment.TopCenter
            ) {
                LetoyLogo(size = curSize, progress = draw.value)
            }
        }
    }
    // 7 连击：开独立的开发者选项页（不再用弹窗）
    LaunchedEffect(devOpen) {
        if (devOpen) {
            devOpen = false
            ctx.startActivity(android.content.Intent(ctx, com.letoy.agent.android.settings.DevOptionsActivity::class.java))
        }
    }
}

@Composable
private fun CapabilityRow(titleRes: Int, subRes: Int, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 7.dp).size(6.dp)
            .background(MaterialTheme.colorScheme.primary, CircleShape))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(stringResource(titleRes), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
            Text(stringResource(subRes), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
private fun CapabilityDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier.padding(vertical = 10.dp),
        thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
}

/** 品牌黄主按钮：浅黄（secondaryContainer）当主 CTA 会和白底糊在一起，像禁用。 */
@Composable
private fun PrimaryCta(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    LetoyPrimaryButton(text, onClick, enabled)
}

/** 空心圈 = 还没有 / 未安装；和「勾」明确区分。 */
@Composable
private fun HollowDot(color: Color = MaterialTheme.colorScheme.outline) {
    Canvas(Modifier.size(11.dp)) {
        drawCircle(color = color, radius = size.minDimension / 2 - 1.dp.toPx(),
            style = Stroke(width = 1.5.dp.toPx()))
    }
}

/**
 * letoy 笑脸标：1024 画布上的七笔，按顺序描边。纯品牌动作，不承载任何状态语义。
 * 坐标与 res/drawable/ic_launcher_foreground.xml 一致（group scale 0.85 / translateY 20）。
 */
@Composable
private fun LetoyLogo(size: Dp, progress: Float, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val s = this.size.minDimension
        drawRoundRect(color = LogoYellow, cornerRadius = CornerRadius(s * 0.22f))
        val k = s / 1024f
        fun sx(x: Float) = (512f + (x - 512f) * 0.85f) * k
        fun sy(y: Float) = (512f + (y - 512f) * 0.85f + 20f) * k
        val w = 56f * 0.85f * k
        fun win(start: Float, end: Float) = ((progress - start) / (end - start)).coerceIn(0f, 1f)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, f: Float) {
            if (f <= 0f) return
            val a = Offset(sx(x1), sy(y1))
            val b = Offset(sx(x2), sy(y2))
            drawLine(LogoInk, a, a + (b - a) * f, strokeWidth = w, cap = StrokeCap.Round)
        }
        fun arc(cx: Float, cy: Float, r: Float, start: Float, sweep: Float, f: Float) {
            if (f <= 0f) return
            val c = Offset(sx(cx), sy(cy))
            val rr = r * 0.85f * k
            drawArc(LogoInk, start, sweep * f, useCenter = false,
                topLeft = Offset(c.x - rr, c.y - rr), size = Size(rr * 2, rr * 2),
                style = Stroke(width = w, cap = StrokeCap.Round))
        }
        line(256f, 256f, 256f, 480f, win(0.00f, 0.16f))     // L 竖（0.49.188 随横上移到 480）
        line(256f, 480f, 364f, 480f, win(0.16f, 0.30f))     // L 横（0.49.185 由 444 收短到 364）
        line(340f, 256f, 768f, 256f, win(0.28f, 0.46f))     // T 横
        line(512f, 256f, 512f, 578f, win(0.44f, 0.60f))     // T 竖
        arc(384f, 384f, 52f, 180f, 180f, win(0.58f, 0.72f)) // 左眼
        arc(640f, 384f, 52f, -90f, 360f, win(0.70f, 0.84f)) // 右眼
        line(768f, 340f, 768f, 432f, win(0.82f, 0.90f))     // y 竖
        arc(512f, 432f, 256f, 0f, 135f, win(0.88f, 1.00f))  // 笑嘴最后画
    }
}

/** 安装页：四段真实阶段 + 真实进度。勾只在阶段真的走完后才亮。 */
@Composable
private fun InstallBody(stat: String, progress: Float?, extracting: Boolean, ready: Boolean, workerd: String) {
    val downloadDone = extracting || ready
    val headline = when {
        ready -> stringResource(R.string.setup_install_ready)
        extracting -> stringResource(R.string.setup_install_extracting)
        progress != null -> stringResource(R.string.setup_install_downloading)
        else -> stringResource(R.string.setup_install_prepare)
    }
    val sub = when {
        ready -> stringResource(R.string.setup_install_ready_sub, workerd)
        extracting -> stringResource(R.string.setup_install_extracting_sub)
        else -> stat
    }
    Column(Modifier.fillMaxWidth()) {
        Text(headline, style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Text(sub, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(14.dp))
        if (!ready) {
            if (progress != null) {
                LinearProgressIndicator(progress = { progress },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant)
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant)
            }
        }
        Spacer(Modifier.height(22.dp))
        StageRow(Stage.DONE.takeIf { downloadDone } ?: Stage.ACTIVE,
            R.string.setup_stage_download, R.string.setup_stage_download_sub)
        StageDivider()
        StageRow(
            when {
                ready -> Stage.DONE
                extracting -> Stage.ACTIVE
                else -> Stage.PENDING
            }, R.string.setup_stage_extract, R.string.setup_stage_extract_sub)
        StageDivider()
        StageRow(if (ready) Stage.DONE else Stage.PENDING,
            R.string.setup_stage_workerd, R.string.setup_stage_workerd_sub)
        StageDivider()
        StageRow(if (ready) Stage.DONE else Stage.PENDING,
            R.string.setup_stage_hello, R.string.setup_stage_hello_sub)

        Spacer(Modifier.height(26.dp))
        Text(stringResource(R.string.setup_install_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!ready) Text(stringResource(R.string.setup_install_next_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun StageRow(state: Stage, titleRes: Int, subRes: Int) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Box(Modifier.width(26.dp).padding(top = 1.dp), contentAlignment = Alignment.TopStart) {
            when (state) {
                Stage.DONE -> Text("✓", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = OkGreen)
                Stage.ACTIVE -> CircularProgressIndicator(
                    modifier = Modifier.padding(top = 3.dp).size(15.dp),
                    strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
                Stage.PENDING -> HollowDot(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(titleRes), style = MaterialTheme.typography.titleMedium,
                fontWeight = if (state == Stage.PENDING) FontWeight.Normal else FontWeight.SemiBold,
                color = if (state == Stage.PENDING) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface)
            Text(stringResource(subRes), style = MaterialTheme.typography.bodySmall,
                color = if (state == Stage.PENDING) MaterialTheme.colorScheme.outline
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
private fun StageDivider() {
    HorizontalDivider(Modifier.padding(start = 26.dp, top = 12.dp, bottom = 12.dp),
        thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
}

/** CONNECT 步的可点卡片（整卡可点，标题 + 副说明） */
@Composable
private fun ConnectCard(titleRes: Int, subRes: Int, onClick: () -> Unit) {
    SettingsCard {
        Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp)) {
            Text(stringResource(titleRes), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(subRes), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/**
 * 安装失败页——一句人话原因 + 下一步建议 + 可展开技术详情 + 复制诊断。
 * 分类读 [RuntimeBootstrap.lastErrKind]（install 各失败点写的），不改 SetupPage 的
 * 调用方（SetupActivity）签名；诊断文本自带版本与原文，走系统剪贴板。
 */
@Composable
private fun InstallErrorCard(detail: String) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val kind = remember(detail) { RuntimeBootstrap.lastErrKind }
    val (reasonRes, adviceRes) = when (kind) {
        RuntimeBootstrap.ErrKind.NO_SPACE ->
            R.string.setup_err_reason_no_space to R.string.setup_err_advice_no_space
        RuntimeBootstrap.ErrKind.NETWORK ->
            R.string.setup_err_reason_network to R.string.setup_err_advice_network
        RuntimeBootstrap.ErrKind.CHECKSUM ->
            R.string.setup_err_reason_checksum to R.string.setup_err_advice_checksum
        RuntimeBootstrap.ErrKind.EXTRACT ->
            R.string.setup_err_reason_extract to R.string.setup_err_advice_extract
        RuntimeBootstrap.ErrKind.BUNDLE ->
            R.string.setup_err_reason_bundle to R.string.setup_err_advice_bundle
        else -> R.string.setup_err_reason_unknown to R.string.setup_err_advice_unknown
    }
    var detailOpen by remember { mutableStateOf(false) }
    val clipboard = remember {
        ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
    }
    SettingsCard {
        Text(stringResource(reasonRes), style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error)
        Text(stringResource(adviceRes), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
        LetoyTextButton(onClick = { detailOpen = !detailOpen }) {
            Text(stringResource(if (detailOpen) R.string.setup_err_hide_detail_btn
                else R.string.setup_err_detail_btn))
        }
        if (detailOpen && detail.isNotBlank()) {
            Text(detail, style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LetoyOutlinedButton(onClick = {
            val diag = buildString {
                appendLine("letoy install error")
                appendLine("kind: $kind")
                appendLine("detail: $detail")
                runCatching {
                    val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                    appendLine("app: ${info.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)})")
                }
                java.io.File(ctx.filesDir, "runtime.tar.gz.part").takeIf { it.exists() }?.let {
                    appendLine("partial download: ${it.length() shr 20}MB")
                }
            }
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("letoy install error", diag))
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.setup_err_diag_copied),
                android.widget.Toast.LENGTH_SHORT).show()
        }, modifier = Modifier.padding(top = 8.dp)) {
            Text(stringResource(R.string.setup_err_copy_diag))
        }
    }
}
