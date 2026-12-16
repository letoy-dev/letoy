package com.letoy.agent.android.chat

import android.content.ClipData
import android.graphics.Bitmap
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.letoy.agent.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyOutlinedButton
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.runtimeSummary
import com.letoy.agent.android.ui.splitFencedCode
import com.letoy.agent.android.ui.splitTableCells

/** 两条消息间隔超过这么久，中间插一行居中时间（ChatGPT 不给每条打时间戳）。 */
internal const val TIME_GAP_MS = 30 * 60 * 1000L

/** 对话正文字号（0.38 调整：16→15sp），用户气泡与回复正文同一档。 */
internal val ChatFontSize = 15.sp
internal val ChatLineHeight = 22.sp

/**
 * 消息行（0.27 ChatGPT 口径）：用户 = 右侧灰底圆角气泡；助手 = 无气泡、整宽正文
 * （轻 Markdown），答完下方一排小操作（复制 · 本轮 Provider·模型 · 时间）。
 * [showTime]：上一条隔了 [TIME_GAP_MS] 以上（或是第一条），顶上插一行居中时间。
 */
@Composable
internal fun MessageView(message: ChatMessage, showTime: Boolean = false,
    onAction: ((String) -> Unit)? = null, onRetry: (() -> Unit)? = null,
    canRetry: Boolean = false, onEditResend: ((String) -> Unit)? = null) {
    Column(Modifier.fillMaxWidth()) {
        if (showTime) TimeDivider(message.timestamp)
        when {
            message.notice -> NoticeLine(message.text)
            message.me -> UserMessage(message, onEditResend)
            else -> AssistantMessage(message, onAction, onRetry, canRetry)
        }
    }
}

/** 居中系统提示（上下文重置等），不是对话气泡。 */
@Composable
private fun NoticeLine(text: String) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .05f)) {
            Text(text, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UserMessage(message: ChatMessage, onEditResend: ((String) -> Unit)? = null) {
    // 长按弹「复制 / 编辑后重发」——编辑重发把原文填回输入框由用户改完
    // 手动发（不做分叉）。去掉 SelectionContainer：长按统一给菜单，复制走菜单项。
    var menu by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // 单图照旧按原比例显示；多图（协议 15）排成右对齐的方形缩略图格子，点哪张看哪张大图
        when (message.images.size) {
            0 -> {}
            1 -> ChatImage(message.images[0], maxEdge = 240.dp, viewable = true)
            else -> FlowRow(Modifier.padding(start = 40.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                message.images.forEach { ChatImage(it, square = 96.dp, viewable = true) }
            }
        }
        if (message.text.isNotBlank()) {
            BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                val maxW = maxWidth // 显式取一次：嵌套 Box scope 下 implicit receiver 取不到
                Box {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.padding(start = 40.dp).widthIn(max = maxW * .84f)
                            .clip(RoundedCornerShape(20.dp))
                            .combinedClickable(onClick = {}, onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                menu = true
                            })) {
                        Text(message.text, color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = ChatFontSize,
                                lineHeight = ChatLineHeight),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false },
                        shape = RoundedCornerShape(16.dp)) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_copy)) },
                            leadingIcon = { Icon(LetoyIcons.Copy, null, Modifier.size(16.dp)) },
                            onClick = {
                                menu = false
                                scope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", message.text)))
                                }
                            })
                        if (onEditResend != null) DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_edit_resend)) },
                            leadingIcon = { Icon(LetoyIcons.Pencil, null, Modifier.size(16.dp)) },
                            onClick = { menu = false; onEditResend(message.text) })
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMessage(message: ChatMessage, onAction: ((String) -> Unit)? = null,
    onRetry: (() -> Unit)? = null, canRetry: Boolean = false) {
    // 协议 12 渲染口径：outcome 定终态样式；错误的正文按 errorAt 分段——
    // 前段（已出正文）Markdown、后段（错误文本）红字，都不再靠 ⚠ 前缀。
    Column(Modifier.fillMaxWidth().padding(end = 4.dp)) {
        // 思考过程（0.38）：thinking 步骤从时间线里拎出来单独成块、放最上面——
        // 原来混在「执行了 N 步」折叠里、只露 60 字标题，等于看不到。
        // 步骤时间线（协议 12 §1.7）只剩工具/正文标记；没有步骤的轮（纯问答）不渲染
        val thinking = message.steps.filter { it.kind == "thinking" }
        val actions = message.steps.filter { it.kind != "thinking" }
        if (thinking.isNotEmpty()) ThinkingBlock(message, thinking)
        if (actions.isNotEmpty()) StepList(message, actions)
        when {
            message.outcome == "error" -> {
                // errorAt = 错误段起点；历史老行没有 errorAt（workerd 尚未落库错误文案/
                // 偏移）时整段当正文渲染，终态由重试钮与 meta 行传达，不误伤正文
                val at = (message.errorAt ?: message.text.length).coerceIn(0, message.text.length)
                if (at > 0) MarkdownBody(message.text.substring(0, at))
                if (at > 0 && !message.typing) ReferencedImages(message.text.substring(0, at))
                if (at < message.text.length) SelectionContainer {
                    // 0.46.123：runtime_restart 是中性事件（每次装机/重启都会有），
                    // 用错误红会让人以为出事了；改成次要色，重试钮照旧。
                    val errColor = if (message.errorCode == "runtime_restart")
                        MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                    Text(message.text.substring(at), color = errColor,
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.fillMaxWidth())
                }
            }
            message.text.isNotBlank() -> {
                MarkdownBody(message.text)
                // 收图（0.38）：正文里提到的图片文件路径（非 Markdown 图片语法的）在下方成排显示；
                // 流式未结束前不提前发请求，避免截断 URL 或无效路径闪烁
                if (!message.typing) ReferencedImages(message.text)
            }
            message.outcome == "stopped" -> Text(stringResource(R.string.chat_stopped_label),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        }
        // 跑起来才发现鉴权失败的错误气泡挂行动钮（去登录/检查 API Key）。
        // 实时轮由 error 事件的 code 挂 action；历史重载后 meta.errorCode 同样判定
        if (message.outcome == "error") {
            val act = message.action ?: when (message.errorCode) {
                "not_logged_in" -> "login"
                "auth_failed" -> "provider"
                else -> null
            }
            act?.let { action ->
                LetoyOutlinedButton(onClick = { onAction?.invoke(action) },
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier.padding(top = 8.dp).height(32.dp)) {
                    Text(stringResource(if (action == "login") R.string.chat_action_login
                        else R.string.chat_action_check_key), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (message.typing) {
            if (message.status.isNotBlank()) Text(message.status,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall)
            TypingPulse()
        } else if (message.text.isNotBlank() || message.outcome != null) {
            // 被权限模式拒绝的操作（done.denials>0）——操作行上方一行小字，点开去
            // Worker 详情页换权限档（走 openConnect 的 "worker" 目标）
            message.denials?.takeIf { it > 0 }?.let { n ->
                Text(stringResource(R.string.chat_denied_fmt, n),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 2.dp).clip(CircleShape)
                        .clickable { onAction?.invoke("worker") }
                        .padding(horizontal = 6.dp, vertical = 4.dp))
            }
            MessageActions(message, onRetry, canRetry)
        }
    }
}

/** 答完的回复下方一排：复制 +（失败/停止时）重试 + 选择文本 + 本轮实际
 *  Provider·模型 + 耗时·费用+ 已停止标签 + 时间。 */
@Composable
private fun MessageActions(message: ChatMessage, onRetry: (() -> Unit)?, canRetry: Boolean) {
    val time = remember(message.timestamp) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(message.timestamp))
    }
    Row(Modifier.padding(top = 2.dp).offset(x = (-8).dp), verticalAlignment = Alignment.CenterVertically) {
        if (message.text.isNotBlank()) CopyButton(message.text)
        // 重试（最后一条失败/停止的回复且会话空闲才出现）。
        // retry:true 服务端重跑该轮；老运行时 404 由 ChatState fallback 重发原文
        if (canRetry && onRetry != null) RetryButton(onRetry)
        if (message.text.isNotBlank()) SelectTextButton(message.text)
        val usage = listOfNotNull(
            message.durationMs?.let { fmtDuration(it) },
            message.costUsd?.takeIf { it > 0 }?.let { "$" + String.format(java.util.Locale.US, "%.2f", it) })
        // 正文为空且 stopped 时正文区已显示「已停止」，此处不再重复拼一次
        val stoppedTag = if (message.outcome == "stopped" && message.text.isNotBlank())
            stringResource(R.string.chat_stopped_label) else null
        Text(listOfNotNull(message.meta?.let { runtimeSummary(it) },
            usage.joinToString(" ").ifBlank { null },
            stoppedTag,
            time).joinToString(" · "), fontSize = 11.sp, lineHeight = 14.sp,
            color = MaterialTheme.colorScheme.outline, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 2.dp))
    }
}

/** 重试小钮：失败/停止的轮一键重跑。 */
@Composable
private fun RetryButton(onRetry: () -> Unit) {
    val description = stringResource(R.string.chat_retry)
    Box(Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onRetry)
        .semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Icon(LetoyIcons.Refresh, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
    }
}

/** 选择文本入口：直接弹出可自由拖选的纯文本弹窗，不再只弹 Toast。 */
@Composable
private fun SelectTextButton(text: String) {
    var open by remember { mutableStateOf(false) }
    Text(stringResource(R.string.chat_select), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clip(CircleShape).clickable { open = true }
            .padding(horizontal = 6.dp, vertical = 4.dp))
    if (open) {
        LetoyDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.chat_select_title)) },
            text = {
                Box(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(text, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            },
            confirmButton = {
                LetoyTextButton(onClick = { open = false }) { Text(stringResource(R.string.ui_close)) }
            },
        )
    }
}

/** 耗时人话：12.3s / 2m05s / 1h03m。 */
private fun fmtDuration(ms: Long): String = when {
    ms < 60_000 -> String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
    ms < 3_600_000 -> String.format(java.util.Locale.US, "%dm%02ds", ms / 60_000, (ms % 60_000) / 1000)
    else -> String.format(java.util.Locale.US, "%dh%02dm", ms / 3_600_000, (ms % 3_600_000) / 60_000)
}

/** 复制小钮：点了图标变勾 1.5 秒作回执。 */
@Composable
internal fun CopyButton(text: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) { delay(1500); copied = false }
    }
    val description = stringResource(if (copied) R.string.chat_copied else R.string.chat_copy)
    Box(Modifier.size(36.dp).clip(CircleShape).clickable {
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", text))) }
        copied = true
    }.semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Icon(if (copied) LetoyIcons.Check else LetoyIcons.Copy, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun TimeDivider(timestamp: Long) {
    val yesterday = stringResource(R.string.sessions_yesterday)
    val label = remember(timestamp, yesterday) { dividerTime(timestamp, yesterday) }
    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline,
        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp))
}

/** 今天 = 14:02；昨天 = 昨天 14:02；更早 = 本地化「11月18日 14:02」（跨年带年份）。 */
private fun dividerTime(ts: Long, yesterdayWord: String): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))
    val days = ChronoUnit.DAYS.between(day, today)
    return when {
        days <= 0L -> hm
        days == 1L -> "$yesterdayWord $hm"
        else -> {
            val skeleton = if (day.year == today.year) "MMMd" else "yMMMd"
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), skeleton)
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ts)) + " " + hm
        }
    }
}

/** 等回复：一颗呼吸的实心圆点（ChatGPT 口径），出字后跟在正文下方。 */
@Composable
private fun TypingPulse() {
    val t = rememberInfiniteTransition(label = "typing")
    val s by t.animateFloat(.6f, 1f,
        infiniteRepeatable(tween(650, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")
    Box(Modifier.padding(top = 8.dp, bottom = 6.dp).size(12.dp)
        .graphicsLayer { scaleX = s; scaleY = s; alpha = .55f + .45f * s }
        .background(MaterialTheme.colorScheme.onSurface, CircleShape))
}

