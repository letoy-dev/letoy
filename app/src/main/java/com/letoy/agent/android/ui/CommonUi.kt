package com.letoy.agent.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import com.letoy.agent.android.R
import com.letoy.agent.android.ui.theme.floatingColor

internal val TopBarHeight = 64.dp

/** 下拉浮窗与触发控件「看得见的边」之间的统一间距（真机验收：抽屉 Worker 胶囊太近、
 *  输入框加号太远，两处要一致）。DropdownMenu 的 offset.y 在弹向下/弹向上两种方向
 *  都是「离锚更远」，锚的可见边与布局边不重合时（无底色的加号）要把差值扣掉。 */
internal val MenuGap = 8.dp

/** 加号这类无底色图标按钮：40dp 布局框里只有 20dp 图标、可见笔画（24 格里 5–19 加半笔宽）
 *  离框顶约 13dp——浮窗贴着布局框弹，看起来就远了这么多。 */
internal val PlusGlyphInset = 13.dp

/** 抽屉 Worker 浮窗的**宽度上限**：内容（四层摘要）随刷新变长变短时不再撑窄撑宽、左右跳。
 *  实际宽度由 SessionDrawer 按抽屉可用宽度算（[SessionDrawer] 里 `maxWidth - 40.dp`）——
 *  写死 292dp 时抽屉只有 307dp 宽，差 2dp 就顶到屏幕左沿了（0.46.114）。 */
internal val WorkerMenuWidth = 292.dp

/** 下拉浮窗的隐形锚：自身占 0×0，内部按 [width] 宽、右端对齐到所在点摆放。
 *  DropdownMenu 挂在它里面就恒定「浮窗右边 = 这个点」——不随触发胶囊的文字长短、
 *  不随屏宽在「左对齐/右对齐」两种摆法间翻（原来 Worker 名一换，浮窗跟着左右跳）。 */
internal fun Modifier.endAnchor(width: Dp): Modifier = layout { m, _ ->
    val w = width.roundToPx()
    val p = m.measure(Constraints.fixed(w, 0))
    layout(0, 0) { p.place(-w, 0) }
}

/** 设置类内页共用：返回钮 + 居中标题（可选尾部动作）。 */
@Composable
internal fun SettingsHeader(title: String, onBack: () -> Unit, action: (@Composable () -> Unit)? = null) {
    if (action == null) {
        Box(Modifier.fillMaxWidth().statusBarsPadding().height(TopBarHeight).padding(horizontal = 16.dp)) {
            FloatingIconButton(LetoyIcons.Back, stringResource(R.string.ui_back), onBack, Modifier.align(Alignment.CenterStart))
            // 0.46.122：页面标题统一到 headlineMedium(22)
            Text(title, style = MaterialTheme.typography.headlineMedium,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 56.dp))
        }
    } else {
        // 右侧带文字/双按钮动作时用 Row 分配空间，彻底避免标题与右侧按钮文字重叠
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().height(TopBarHeight).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FloatingIconButton(LetoyIcons.Back, stringResource(R.string.ui_back), onBack)
            Text(title, style = MaterialTheme.typography.headlineMedium,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
            action()
        }
    }
}

@Volatile
private var cachedInstalledWorkerIds: Set<String>? = null

/** 本机已安装/内置的 worker id 集合（在 IO 线程探测，避免组合期同步扫磁盘）。 */
@Composable
internal fun rememberInstalledWorkerIds(): Set<String> {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var ids by remember { mutableStateOf(cachedInstalledWorkerIds ?: emptySet()) }
    val rev = com.letoy.agent.android.runtime.install.WorkerPacks.revision
    LaunchedEffect(rev) {
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.letoy.agent.android.runtime.install.WorkerPacks.installed(ctx).keys
        }
        cachedInstalledWorkerIds = loaded
        ids = loaded
    }
    return ids
}

/** 本机有没有可用 worker（内置或已装 pack）。默认 true，避免首帧闪掉入口 */
@Composable
internal fun rememberHasWorker(): Boolean {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var has by remember { mutableStateOf(cachedInstalledWorkerIds?.isNotEmpty() ?: true) }
    val rev = com.letoy.agent.android.runtime.install.WorkerPacks.revision
    LaunchedEffect(rev) {
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.letoy.agent.android.runtime.install.WorkerPacks.installed(ctx).keys
        }
        cachedInstalledWorkerIds = loaded
        has = loaded.isNotEmpty()
    }
    return has
}

/** 设置类内页共用：浮层色圆角卡。padded=false 时内边距让给各行自带
 *  （行内 clickable 在 padding 之前，点按波纹才能铺满整行到卡片圆角）。 */
@Composable
internal fun SettingsCard(padded: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(24.dp), color = floatingColor(), modifier = Modifier.fillMaxWidth()) {
        Column(if (padded) Modifier.padding(horizontal = 20.dp, vertical = 16.dp) else Modifier, content = content)
    }
}

@Composable
internal fun FloatingIconButton(icon: ImageVector, description: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true,
    container: Color? = null, tint: Color? = null, shadow: Boolean = true) {
    Surface(onClick = onClick, enabled = enabled, shape = CircleShape,
        color = container ?: floatingColor(),
        shadowElevation = if (shadow) 4.dp else 0.dp,
        modifier = modifier.size(40.dp).semantics { contentDescription = description }) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = tint ?: MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
        }
    }
}

@Composable
internal fun BreathingDot(active: Boolean) {
    val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val t = rememberInfiniteTransition(label = "breath")
    val p by t.animateFloat(0f, 1f,
        infiniteRepeatable(tween(1600, easing = LinearOutSlowInEasing)), label = "halo")
    Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
        if (active) Box(Modifier.size(8.dp).graphicsLayer {
            scaleX = 1f + p * 1.25f; scaleY = scaleX; alpha = .5f * (1f - p)
        }.background(color, CircleShape))
        Box(Modifier.size(8.dp).background(color, CircleShape))
    }
}

/** 内容在上下浮动控件后渐隐，遮罩颜色只取主题。 */
@Composable
internal fun Modifier.fadingEdges(top: Dp, bottom: Dp): Modifier {
    val mask = MaterialTheme.colorScheme.onSurface.copy(alpha = 1f)
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val h = size.height
        if (h <= 0f) return@drawWithContent
        val topEnd = top.toPx().coerceIn(0f, h)
        val bottomStart = (h - bottom.toPx() - 24.dp.toPx()).coerceAtLeast(topEnd)
        val bottomEnd = (h - bottom.toPx() / 2).coerceIn(bottomStart, h)
        drawRect(Brush.verticalGradient(0f to mask.copy(alpha = 0f),
            topEnd * .45f / h to mask.copy(alpha = 0f), topEnd / h to mask,
            bottomStart / h to mask, bottomEnd / h to mask.copy(alpha = 0f),
            1f to mask.copy(alpha = 0f)), blendMode = BlendMode.DstIn)
    }
}
