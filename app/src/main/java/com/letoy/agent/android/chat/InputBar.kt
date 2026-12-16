package com.letoy.agent.android.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.ui.theme.floatingColor
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.MenuGap
import com.letoy.agent.android.ui.PlusGlyphInset
import com.letoy.agent.android.ui.FloatingIconButton

/** 输入卡的左右留白：收起时窄、展开时宽。模块托盘要和它右对齐，所以提出来共用。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberInputSideMargin(state: ChatState): androidx.compose.ui.unit.Dp {
    val expanded = WindowInsets.isImeVisible || state.input.isNotEmpty() ||
        state.pendingImages.isNotEmpty() || state.attaching || state.phoneMode
    return animateDpAsState(if (expanded) 12.dp else 36.dp,
        spring(dampingRatio = .9f, stiffness = Spring.StiffnessMediumLow), label = "inputMargin").value
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
/** [onCaptureScreen]：悬浮对话框传入时「+」菜单多一项「看屏幕提问」（截下面 App 的画面挂成待发图，docs/edge-float.md）。 */
internal fun InputBar(state: ChatState, modifier: Modifier = Modifier, onCaptureScreen: (() -> Unit)? = null) {
    val context = LocalContext.current
    var addMenuOpen by remember { mutableStateOf(false) }
    // 模型浮层开关提升在 ChatState：空态引导卡/提示条也要能开浮层
    // PhotoPicker（系统选图器）：无需存储权限，回来即压图追加到待发。可多选（一条最多 MAX_IMAGES 张，
    // 超出剩余名额的 attachImages 截掉并提示）；只剩 1 个名额时走单选——多选契约要求 maxItems ≥ 2
    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { uris ->
        state.attachImages(uris)
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(state::attachImage)
    }
    val limitToast = { android.widget.Toast.makeText(context, context.getString(R.string.attach_limit_fmt, MAX_IMAGES),
        android.widget.Toast.LENGTH_SHORT).show() }
    // 拍照：相机经 FileProvider 写 files/media/capture.jpg，成功即压图挂待发
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) state.attachCapture() else state.cancelCapture()
    }
    val sideMargin = rememberInputSideMargin(state)
    val transparent = MaterialTheme.colorScheme.surface.copy(alpha = 0f)
    Surface(shape = RoundedCornerShape(28.dp), color = floatingColor(), shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth().padding(start = sideMargin, end = sideMargin, bottom = 10.dp)) {
        Column {
            // 待发图（ChatGPT 口径：附件缩略图排在输入框最上方，右上角小叉移除）。
            // 原来按 64dp 宽限边等比缩，竖长图把输入框撑到两百多 dp 高；
            // 压缩中先给占位 + 转圈，原来压图那几秒输入框毫无动静。
            // 多图：按选图顺序横排，放不下横向滑；每张各自的小叉只移除那一张，
            // 压缩中的张数排在已就绪的后面画转圈占位
            val pending = state.pendingImages
            if (pending.isNotEmpty() || state.attaching) {
                val removeDescription = stringResource(R.string.attach_remove)
                // 小叉露出缩略图右上角 6dp：每格自带 top/end 6dp 内边距，叉贴格子右上角，
                // 不靠 offset 伸出去——横向滚动容器会把伸出去的那截裁掉
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(start = 14.dp, top = 6.dp, end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    pending.forEach { path ->
                        key(path) {
                            Box(Modifier.padding(top = 6.dp, end = 6.dp)) {
                                ChatImage(path, square = 64.dp, viewable = true)
                                Surface(onClick = { state.removePendingImage(path) }, shape = CircleShape,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-6).dp).size(22.dp)
                                        .semantics { contentDescription = removeDescription }) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(LetoyIcons.Close, contentDescription = null, modifier = Modifier.size(12.dp),
                                            tint = MaterialTheme.colorScheme.surface)
                                    }
                                }
                            }
                        }
                    }
                    repeat(state.attachingCount) {
                        Box(Modifier.padding(top = 6.dp, end = 6.dp).size(64.dp).clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f)),
                            contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            // 斜杠命令提示条——输入以 / 开头时展开。点条目只把命令填进
            // 输入框，执行统一走 send() 顶部的拦截（/new 开新会话、/model 开模型浮层），
            // 两条路径同一份逻辑；其余命令不在聊天框里模拟，导去终端。
            if (isSlashHintInput(state.input)) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 10.dp, end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("/new" to R.string.chat_slash_new, "/model" to R.string.chat_slash_model)
                        .forEach { (cmd, label) ->
                            Surface(onClick = { state.input = cmd }, shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f)) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(cmd, style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium)
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(label), style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    Text(stringResource(R.string.chat_slash_terminal), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End, modifier = Modifier.weight(1f))
                }
            }
            // 操作手机模式标签（docs/phone-ctrl.md）：开着时本条带 phone:true；点 × 退出
            if (state.phoneMode) {
                Surface(onClick = { state.phoneMode = false }, shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f),
                    modifier = Modifier.padding(start = 14.dp, top = 10.dp)) {
                    Row(Modifier.padding(start = 10.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(LetoyIcons.Phone, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.phone_mode_chip), style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(6.dp))
                        Icon(LetoyIcons.Close, contentDescription = null, modifier = Modifier.size(12.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            // 按钮变灰得给个理由，否则用户只会觉得坏了
            val waitHint = when {
                !state.alive -> R.string.chat_need_runtime
                state.attaching -> R.string.chat_wait_images
                state.loadingHistory -> R.string.chat_wait_history
                state.applyingSelection -> R.string.chat_wait_selection
                else -> null
            }
            waitHint?.let { hint ->
                Text(stringResource(hint), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = 18.dp, top = 10.dp))
            }
            TextField(value = state.input, onValueChange = { state.input = it },
                placeholder = { Text(stringResource(if (state.phoneMode) R.string.phone_mode_hint else R.string.chat_hint_fmt,
                    state.currentWorker.label)) }, maxLines = 6,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = ChatFontSize), // 与气泡同一档字号
                colors = TextFieldDefaults.colors(focusedContainerColor = transparent,
                    unfocusedContainerColor = transparent, focusedIndicatorColor = transparent,
                    unfocusedIndicatorColor = transparent),
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 2.dp))
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                // 左侧「+」与胶囊合成一组吃 weight(1f)：带 weight 的子项最后量，发送钮先按 38dp 拿走
                // 自己那份，剩下的才给这一组——原来胶囊不带 weight 先量，模型名/强度长时把
                // 发送钮挤成椭圆。组内胶囊再 weight(1f, fill = false)：短时包裹内容贴着「+」，
                // 长时被限在剩余宽里由 CapsuleSegments 截断加省略号
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        // 无障碍名原来借用了「新增 Provider」，读屏念错；改「添加图片」
                        FloatingIconButton(LetoyIcons.Plus, stringResource(R.string.attach_add),
                            { addMenuOpen = true }, enabled = !state.busy, container = transparent, shadow = false)
                        // 浮窗向上弹：离可见的「+」笔画 MenuGap（与抽屉 Worker 浮窗同距），
                        // 布局框顶到笔画那截空白扣掉
                        DropdownMenu(expanded = addMenuOpen, onDismissRequest = { addMenuOpen = false },
                            offset = DpOffset(0.dp, MenuGap - PlusGlyphInset),
                            shape = RoundedCornerShape(16.dp)) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.providers_photo)) },
                                enabled = !state.busy,
                                onClick = {
                                    addMenuOpen = false
                                    val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    when (state.attachRoom) {
                                        0 -> limitToast()
                                        1 -> runCatching { pickImage.launch(request) }.onFailure {
                                            android.widget.Toast.makeText(context, it.message ?: it.javaClass.simpleName, android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                        else -> runCatching { pickImages.launch(request) }.onFailure {
                                            android.widget.Toast.makeText(context, it.message ?: it.javaClass.simpleName, android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                })
                            DropdownMenuItem(text = { Text(stringResource(R.string.menu_take_photo)) },
                                enabled = !state.busy,
                                onClick = {
                                    addMenuOpen = false
                                    if (state.attachRoom == 0) limitToast()
                                    else {
                                        // 每次换名，连拍不互相覆盖；无相机设备兜底不闪退
                                        runCatching {
                                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                                context, context.packageName + ".fileprovider", state.newCaptureFile())
                                            takePhoto.launch(uri)
                                        }.onFailure {
                                            state.cancelCapture()
                                            android.widget.Toast.makeText(context, it.message ?: it.javaClass.simpleName, android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                })
                            if (onCaptureScreen != null) DropdownMenuItem(text = { Text(stringResource(R.string.float_capture_menu)) },
                                enabled = !state.busy,
                                onClick = {
                                    addMenuOpen = false
                                    onCaptureScreen()
                                })
                            // 操作手机（phone-ctrl）：没开手机控制/无障碍没连上就先引导去设置
                            DropdownMenuItem(text = { Text(stringResource(R.string.phone_mode_menu)) },
                                enabled = !state.busy,
                                trailingIcon = if (state.phoneMode) ({ Icon(LetoyIcons.Check, contentDescription = null,
                                    modifier = Modifier.size(18.dp)) }) else null,
                                onClick = {
                                    addMenuOpen = false
                                    val ready = com.letoy.agent.android.phone.PhoneControl.status.value.enabled &&
                                        com.letoy.agent.android.phone.PhoneA11yService.host.value != null
                                    if (state.phoneMode || ready) state.phoneMode = !state.phoneMode
                                    else {
                                        android.widget.Toast.makeText(context, R.string.phone_mode_need_setup,
                                            android.widget.Toast.LENGTH_LONG).show()
                                        // 悬浮框里点的：设置页进 letoy 主任务（压在聊天页上），不留在悬浮框那个
                                        // 不进最近任务的任务里；主聊天页里点的照常压栈
                                        com.letoy.agent.android.AppNav.open(context, android.content.Intent(context,
                                            com.letoy.agent.android.settings.SettingsActivity::class.java))
                                    }
                                })
                        }
                    }
                    Spacer(Modifier.width(4.dp))
                    Box(Modifier.weight(1f, fill = false)) {
                        // 模型胶囊：36dp 固定高 + labelLarge，
                        // 高度由 height 撑而不是 padding，和两侧按钮的 40dp 视觉协调；
                        // 显示 workerd 解析好的「下一条实际会用」（effective）：模型（没指定时显示
                        // 接入方——Provider 名或「CLI 登录」），强度非默认时再缀一节。原来显示的是
                        // App 内存里的按轮覆盖，和服务端实际用的、和终端 TUI 选的各说各话。
                        // 曾经的雷：胶囊和末尾 Spacer 各带 weight(1f) 平分剩余宽，胶囊缩到内容宽后
                        // 它那份没被吃掉，发送钮漂离右缘 ~100dp（0.25.56）。现在外层只有「+胶囊」这一组
                        // 带 weight 且 fill，发送钮紧跟在组后面 = 永远贴右缘；组内只有胶囊一个 weight。

                        Surface(onClick = { state.openModelSheet() },
                            // 流式中也允许开：换家/改覆盖只影响下一轮，不影响在跑的轮
                            shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f),
                            modifier = Modifier.height(36.dp)) {
                            Box(Modifier.padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                                // 「Provider · 模型 · 强度」三段同字号同色、中点分隔，0.39 起胶囊一律英文
                                //（模型名、Provider 名本来就是英文，仅强度/CLI 登录随语言变化
                                // 中文，看着不统一）：Provider 段 = Provider 名或「CLI」；模型没指定
                                // 「Default」；强度用英文档名，默认档不写。
                                // 每段各自限宽截断（省略号收尾），强度段不参与截断——之前整排超宽时
                                // 强度段被父容器直接裁边，「Medium」变「Mediu」。空间不够时按剩余宽
                                // 再收：先收模型段、再收 Provider 段（见 CapsuleSegments）
                                val eff = state.currentWorker.effective
                                CapsuleSegments(if (eff.viaLogin || eff.name.isBlank()) "CLI" else eff.name,
                                    eff.model.ifBlank { "Default" }, eff.effort.takeIf { it.isNotBlank() }?.let(::effortLabelEn))
                            }
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                // 流式中钮变 Stop 且真能点：POST /stop 杀 Worker进程组、落已有的 partial。
                // （0.25.54 之前图标变成 Stop 却 enabled=false，看着能停实际点不动）
                val description = stringResource(if (state.busy) R.string.chat_busy else R.string.chat_send)
                // attaching（图压缩落盘中）/ loadingHistory（目标会话历史加载中）不可发：
                // 前者消息先走图变孤儿，后者消息会以旧会话的上下文身份发进新会话。
                // 没内容也不可发——原来空框时钮亮着，点了什么都不发生。
                // Stop 不受这些限制：回复中切会话（历史加载中）原来连停都停不了。
                // alive 也进闸门——运行时没握手成功时点发送必然连不上
                // socket（ChatState.send 只 start 不等待），表现是「刚发就报错」。
                val canSend = state.alive && !state.attaching && !state.loadingHistory && !state.applyingSelection &&
                    (state.input.isNotBlank() || state.pendingImages.isNotEmpty())
                val enabled = state.busy || canSend
                // ChatGPT 口径：黑/白实心圆钮 + 上箭头，回复中变方块停止；不可点时淡灰
                val scheme = MaterialTheme.colorScheme
                Surface(onClick = { if (state.busy) state.stop() else state.send() }, enabled = enabled,
                    shape = CircleShape, color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = .12f),
                    modifier = Modifier.size(38.dp).semantics { contentDescription = description }) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(if (state.busy) LetoyIcons.StopSquare else LetoyIcons.ArrowUp, contentDescription = null,
                            modifier = Modifier.size(if (state.busy) 18.dp else 20.dp),
                            tint = if (enabled) scheme.surface else scheme.onSurface.copy(alpha = .38f))
                    }
                }
            }
        }
    }
    if (state.modelSheetOpen) ModelSheet(state, onDismiss = { state.modelSheetOpen = false })
}

/** 胶囊里「Provider · 模型 · 强度」三段的排法。宽度够时 Provider ≤ 64dp、模型 ≤ 88dp 各自截断
 *  （与原来一致）；父级给的宽不够时按剩余宽再收：强度段与分隔点不截（「Medium」不变「Mediu」），
 *  剩下的先收模型段、模型收到和 Provider 同宽后两段一起收，都以省略号收尾。
 *  用自定义 Layout 而不是 Row + weight：Row 里带 weight 的子项会把整排撑满，胶囊短时也会变长。 */
@Composable
private fun CapsuleSegments(provider: String, model: String, effort: String?) {
    val seg = MaterialTheme.typography.labelLarge
    val dot = MaterialTheme.colorScheme.outline
    Layout(content = {
        Text(provider, style = seg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(" · ", style = seg, color = dot, maxLines = 1, softWrap = false)
        Text(model, style = seg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (effort != null) {
            Text(" · ", style = seg, color = dot, maxLines = 1, softWrap = false)
            Text(effort, style = seg, maxLines = 1, softWrap = false)
        }
    }) { measurables, constraints ->
        val loose = Constraints()
        val maxW = constraints.maxWidth // 有界：胶囊在 weight 槽里；无界时下面的算式也不溢出
        val dot1 = measurables[1].measure(loose)
        val tail = measurables.drop(3).map { it.measure(loose) }
        val rest = (maxW - dot1.width - tail.sumOf { it.width }).coerceAtLeast(0)
        val provMax = 64.dp.roundToPx()
        val modelMax = 88.dp.roundToPx()
        // 宽够（rest ≥ 64+88）：两段各按上限；不够先压模型，模型压到和 Provider 一样宽后对半分
        val provCap = minOf(provMax, maxOf(rest - modelMax, rest / 2))
        val prov = measurables[0].measure(Constraints(maxWidth = provCap.coerceAtLeast(0)))
        val mdl = measurables[2].measure(Constraints(maxWidth = minOf(modelMax, rest - prov.width).coerceAtLeast(0)))
        val row = listOf(prov, dot1, mdl) + tail
        val h = row.maxOf { it.height }
        val w = row.sumOf { it.width }.coerceIn(constraints.minWidth, maxW)
        layout(w, h) {
            var x = 0
            row.forEach { it.placeRelative(x, (h - it.height) / 2); x += it.width }
        }
    }
}

/** 胶囊专用的英文强度名（不随 App 语言变，胶囊内统一英文）。
 *  新 Worker 自带的档位名原样首字母大写。 */
internal fun effortLabelEn(effort: String): String = when (effort) {
    "none" -> "None"
    "minimal" -> "Minimal"
    "low" -> "Low"
    "medium" -> "Medium"
    "high" -> "High"
    "xhigh" -> "XHigh"
    "max" -> "Max"
    else -> effort.replaceFirstChar { it.uppercase() }
}
