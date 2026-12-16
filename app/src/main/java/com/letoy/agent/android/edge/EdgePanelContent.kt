package com.letoy.agent.android.edge

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letoy.agent.android.phone.PhoneControl

internal val PanelWidth = 104.dp
internal val PanelEdgeMargin = 8.dp
internal val ItemIconSize = 48.dp
private val PanelShape = RoundedCornerShape(28.dp)
private val PanelBottomPadding = 12.dp
private val PanelButtonHeight = 32.dp
/** 底部按钮中心离面板底边的距离，控制器靠它把按钮对齐把手。 */
internal val PanelButtonCenterFromBottom = PanelBottomPadding + PanelButtonHeight / 2

/**
 * 全屏悬浮窗里的内容：遮罩 + 贴左/右边的面板（跟随把手所在一侧）。
 * 位移/透明度只在 graphicsLayer 里读 [EdgePanelController.offset]，动画每帧只走绘制阶段，不重组不重排。
 */
@Composable
internal fun EdgePanelOverlay(controller: EdgePanelController, items: List<PanelItem>, action: PanelAction, phoneAction: PanelAction) {
    val dark = isSystemInDarkTheme()
    val panelColor = if (dark) Color(0xF2262628) else Color(0xF5F6F6F8)
    val textColor = if (dark) Color(0xFFEDEDED) else Color(0xFF202124)
    val velocity = remember { VelocityTracker() }
    var panelHeight by remember { mutableIntStateOf(0) }
    val maxHeight = with(LocalDensity.current) { controller.maxPanelHeight().toDp() }

    Box(
        Modifier
            .fillMaxSize()
            // 在面板或遮罩上横向拖动：跟手，松手按速度/位置弹回打开或关闭
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { velocity.resetTracking() },
                    onDragEnd = { controller.settle(controller.toClosing(velocity.calculateVelocity().x)) },
                    onDragCancel = { controller.settle(0f) },
                ) { change, dx ->
                    change.consume()
                    velocity.addPosition(change.uptimeMillis, change.position)
                    controller.dragBy(controller.toClosing(dx))
                }
            }
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = controller.progress() }
                .background(Color.Black.copy(alpha = 0.25f))
                .pointerInput(Unit) { detectTapGestures { controller.close() } }
        )
        val onLeft = controller.side == EdgeSide.LEFT
        // 高度跟内容走（上限 62% 屏高），底部按钮中心对齐把手：位置只在布局阶段读，拖把手不重组
        Column(
            Modifier
                .align(if (onLeft) Alignment.TopStart else Alignment.TopEnd)
                .offset { IntOffset(0, controller.panelTop(panelHeight)) }
                .onSizeChanged { panelHeight = it.height }
                .graphicsLayer { translationX = controller.panelTranslationX() }
                .padding(start = if (onLeft) PanelEdgeMargin else 0.dp, end = if (onLeft) 0.dp else PanelEdgeMargin)
                .width(PanelWidth)
                .heightIn(max = maxHeight)
                .shadow(16.dp, PanelShape)
                .background(panelColor, PanelShape)
                .padding(top = 14.dp, bottom = PanelBottomPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                items.forEach { item ->
                    PanelItemView(item, textColor) { controller.launch(item) }
                }
            }
            Box(
                Modifier.padding(horizontal = 18.dp, vertical = 10.dp).fillMaxWidth().height(0.5.dp)
                    .background(textColor.copy(alpha = 0.14f))
            )
            // 「操作手机」只在设置里打开了手机控制时出现（没开的话点进去也只能被告知去设置）
            val phoneStatus by PhoneControl.status.collectAsState()
            if (phoneStatus.enabled) {
                PhoneActionButton(phoneAction, dark) { controller.launch(phoneAction) }
                Spacer(Modifier.height(8.dp))
            }
            PanelActionButton(action, controller.serviceOnline, dark) { controller.launch(action) }
        }
    }
}

/** 「letoy ●」胶囊：浅主题色底，按下微缩；绿点 = 后端在线，灰 = 离线。 */
@Composable
private fun PanelActionButton(action: PanelAction, online: Boolean, dark: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val container = if (dark) Color(0xFF3A3A55) else Color(0xFFE3E6FA)
    val content = if (dark) Color(0xFFE2E4FF) else Color(0xFF26306B)
    Row(
        Modifier
            .graphicsLayer {
                scaleX = if (pressed) 0.94f else 1f
                scaleY = scaleX
            }
            .width(PanelWidth - 24.dp)
            .height(PanelButtonHeight)
            .clip(CircleShape)
            .background(container)
            .clickable(interactionSource = interaction, indication = ripple(), onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(action.label, color = content, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(5.dp))
        Box(
            Modifier.size(7.dp).background(if (online) Color(0xFF34C759) else Color(0xFF9E9E9E), CircleShape)
        )
    }
}

/** 「操作手机」胶囊：浅绿底，和操作时屏幕四周的绿光呼应；样式同下面的 letoy 按钮。 */
@Composable
private fun PhoneActionButton(action: PanelAction, dark: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val container = if (dark) Color(0xFF24463A) else Color(0xFFDDF3E8)
    val content = if (dark) Color(0xFFBFF0D9) else Color(0xFF14573E)
    Row(
        Modifier
            .graphicsLayer {
                scaleX = if (pressed) 0.94f else 1f
                scaleY = scaleX
            }
            .width(PanelWidth - 24.dp)
            .height(PanelButtonHeight)
            .clip(CircleShape)
            .background(container)
            .clickable(interactionSource = interaction, indication = ripple(), onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(action.label, color = content, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun PanelItemView(item: PanelItem, textColor: Color, onClick: () -> Unit) {
    Column(
        Modifier
            .width(PanelWidth - 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (val icon = item.icon) {
            is PanelIcon.Image -> Image(icon.bitmap, contentDescription = null, Modifier.size(ItemIconSize))
            is PanelIcon.Letter -> Box(
                Modifier.size(ItemIconSize).background(Color(icon.color), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(icon.letter, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            item.label,
            color = textColor,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
