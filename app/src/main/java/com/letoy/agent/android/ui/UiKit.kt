package com.letoy.agent.android.ui

import androidx.compose.foundation.background
import androidx.compose.material3.Text
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.letoy.agent.android.ui.theme.floatingColor
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember

/**
 * 行内动作按钮：设置/详情行右侧统一用它。
 * 32dp 高、10dp 圆角、浅黄底；[busy] 时文字隐藏、叠一个转圈，宽度不跳。
 */
@Composable
internal fun LetoyActionButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled && !busy,
        shape = RoundedCornerShape(50), // 胶囊：32dp 高时两端正好半圆
        contentPadding = PaddingValues(horizontal = 16.dp),
        modifier = Modifier.height(32.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge,
                color = if (busy) Color.Transparent else Color.Unspecified)
            if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        }
    }
}

/**
 * 输入框尾部的小圆形清除键：有值才出现，淡入淡出（带一点缩放），不占位跳动。
 * 自己管显隐动效，调用方只传 visible。
 */
@Composable
internal fun LetoyClearButton(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(180), label = "clearAlpha")
    val scale by animateFloatAsState(if (visible) 1f else .7f, tween(180), label = "clearScale")
    Box(
        modifier.size(28.dp).alpha(alpha)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null, // 不要水波纹：28dp 方框上裁出来是一块方形阴影
                enabled = visible, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(18.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(LetoyIcons.X, null, Modifier.size(11.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 行内「删除」类动作：和 [LetoyActionButton] 同尺寸/同胶囊，只换成红色系。 */
@Composable
internal fun LetoyDangerActionButton(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer),
        contentPadding = PaddingValues(horizontal = 16.dp),
        modifier = Modifier.height(32.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** 主 CTA：整宽、最小 52dp、品牌黄底深字。所有「主行动」都用它。 */
@Composable
internal fun LetoyPrimaryButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary),
        contentPadding = PaddingValues(vertical = 12.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 52.dp)
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * 全 App 的文字按钮（0.46.119）。
 *
 * Material3 的 TextButton 默认内容色是 colorScheme.primary。这里 primary 是品牌黄
 * #F5C518，压在白底上对比度只有 1.63:1（WCAG 正文要求 4.5:1）——「取消」「确定」
 * 「重新安装」这类文字实际是发虚的。黄底黑字的填充按钮没问题，问题只在「黄当文字」。
 *
 * 所以文字按钮统一走 colorScheme.tertiary（深琥珀 #8A6D00，白底 4.9:1）；
 * 需要红色的（删除）由调用方在内容里显式覆盖。
 */
@Composable
internal fun LetoyTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        contentPadding = contentPadding,
        colors = ButtonDefaults.textButtonColors(
            contentColor = MaterialTheme.colorScheme.tertiary,
            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .38f),
        ),
        content = content,
    )
}

/**
 * 全 App 的筛选 chip（0.46.119）。
 *
 * Material 3 的 FilterChip 是 8dp 直角 + 1dp 描边，而这个 App 其余 chip/胶囊都是 pill
 * （RoundedCornerShape(50)）。选中态原来还走 secondaryContainer（主题没定义 → 淡紫）。
 * 这里统一：pill 形状 + 选中态用品牌浅黄。
 */
@Composable
internal fun LetoyChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    )
}

/**
 * 全 App 的对话框（0.46.119）。
 *
 * 原来并存两套：会话删除/重命名用 Dialog + Surface（纯白 + 12dp 阴影 + 28dp 圆角），
 * 其余 17 个用 Material 3 AlertDialog（surfaceContainerHigh 灰 + 无阴影）。同一屏上两种白。
 * 现在统一成前者的样子：纯白浮动卡 + 28dp 圆角 + 阴影，标题/正文的字号与颜色沿用
 * AlertDialog 的默认口径（headlineSmall / bodyMedium，正文次要色）。
 *
 * 正文区可滚动并限制最大高度——MCP/Skill 那种多字段表单塞得下就正常排版，塞不下滚。
 */
@Composable
internal fun LetoyDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        Surface(shape = RoundedCornerShape(28.dp), color = floatingColor(), shadowElevation = 12.dp) {
            Column(
                Modifier
                    .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 12.dp)
                    .heightIn(max = 560.dp)
            ) {
                title?.let {
                    CompositionLocalProvider(
                        LocalContentColor provides AlertDialogDefaults.titleContentColor,
                        LocalTextStyle provides MaterialTheme.typography.headlineSmall,
                    ) { Box(Modifier.padding(bottom = 14.dp)) { it() } }
                }
                text?.let {
                    // 不要在这里再套一层 verticalScroll：CapsPage/WorkerPage 的表单正文自己
                    // 已经滚了，两层嵌套会让内层在「无限高」约束下被测量 → IllegalStateException。
                    // 高度上限由 Column 的 heightIn 给，内层滚动拿到的是有界视口；weight 保证
                    // 按钮行先量、不被正文挤掉。
                    Box(Modifier.weight(1f, fill = false)) {
                        CompositionLocalProvider(
                            LocalContentColor provides AlertDialogDefaults.textContentColor,
                            LocalTextStyle provides MaterialTheme.typography.bodyMedium,
                        ) { it() }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}

/**
 * 全 App 的描边按钮（0.46.121）。
 *
 * Material 3 OutlinedButton 的边框是 1dp 实心 outline（#9AA3AF）——和之前那个「输入框大黑框」
 * 同源，嵌在无边框的 UI 里显得硬。这里只把边框降到 30% 不透明度：语义不变、可点性不变，
 * 视觉上从「铅笔框」变成「淡描边」。
 */
@Composable
internal fun LetoyOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.tertiary),
        contentPadding = contentPadding,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .30f)),
        content = content,
    )
}

/**
 * 小胶囊（0.46.128）：「当前」徽标、余量标签、来源标签共用。
 *
 * 不用 padding 撑高度、而是**固定 20dp + 文字居中**。原因：Text 的固有高度取决于实际字形，
 * 中文的 ascent/descent 比拉丁高，lineHeight 只是下限——同一份 11sp/竖直 3dp 的样式，
 * 「7d 剩 45%」量出来 60px、「$1.99」只有 48px，并排就参差不齐。固定高度后与文字内容无关。
 */
@Composable
internal fun PillBadge(
    text: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    bold: Boolean = false,
    borderColor: Color? = null,
) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier
            .height(20.dp)
            .clip(shape)
            .background(bg)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal)
    }
}
