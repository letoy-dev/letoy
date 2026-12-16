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

// ───────────── 步骤时间线（协议 12 §1.7）─────────────

/** 思考过程块（0.38）：「∴ 思考过程 ›」一行 + 内容。默认折叠时露最后两行预览，
 *  正在思考（流式中、最新一步是思考、正文还没出）时默认展开看实时内容；点标题行切换，
 *  点过以用户为准（[ChatMessage.thinkingOpen]）。多段思考（工具调用前后各想一次）
 *  按出现顺序拼接；被模型加密的段落（redacted_thinking）给一句说明。
 *  内容来自 workerd step.detail.output（thinking 步骤保留到 32KB，0.24 起）。 */
@Composable
internal fun ThinkingBlock(message: ChatMessage, steps: List<Step>) {
    val scheme = MaterialTheme.colorScheme
    val hidden = stringResource(R.string.chat_thinking_hidden)
    val body = remember(steps, hidden) {
        steps.joinToString("\n\n") { s ->
            s.detail?.output?.takeIf { it.isNotBlank() }
                ?: s.title.removePrefix("思考：").takeIf { it.isNotBlank() && !s.title.startsWith("思考（") }
                ?: hidden
        }.trim()
    }
    val live = message.typing && message.text.isBlank() && message.steps.lastOrNull()?.kind == "thinking"
    val open = message.thinkingOpen ?: live
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(Modifier.clip(CircleShape).clickable { message.thinkingOpen = !open }
            .padding(end = 6.dp, top = 3.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            if (live) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp,
                color = scheme.onSurfaceVariant)
            else Text("∴", color = scheme.onSurfaceVariant, fontSize = 13.sp)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (live) R.string.chat_thinking_live else R.string.chat_thinking_done),
                style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            Icon(if (open) LetoyIcons.ChevronDown else LetoyIcons.ChevronRight, null,
                Modifier.padding(start = 2.dp).size(14.dp), tint = scheme.onSurfaceVariant)
        }
        // 左侧细竖线 + 灰色正文（与回复正文明显区分）；drawBehind 画线，免 IntrinsicSize 量 SelectionContainer
        val rule = scheme.outline.copy(alpha = .45f)
        val textStyle = MaterialTheme.typography.bodySmall.copy(
            color = scheme.onSurfaceVariant)
        Box(Modifier.padding(start = 6.dp, top = 4.dp).fillMaxWidth()
            .drawBehind { drawRect(rule, size = Size(1.5.dp.toPx(), size.height)) }
            .padding(start = 12.dp)) {
            val preview = remember(body) {
                body.lines().filter { it.isNotBlank() }.takeLast(2).joinToString("\n")
            }
            if (open) SelectionContainer { Text(body, style = textStyle) }
            else Text(preview,
                style = textStyle.copy(color = scheme.outline), maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable { message.thinkingOpen = true })
        }
    }
}

/** 步骤时间线：答完默认折叠成一行「▸ 执行了 N 步」，流式中折叠行换成「当前一步」
 *  + 转圈；展开后按 seq 交错 text 标记（灰字）/ 工具（✓✕）/ 思考（∴），
 *  点一行展开 detail（等宽输入输出 / exit / 文件 ±）。 */
@Composable
internal fun StepList(message: ChatMessage, steps: List<Step>) {
    val scheme = MaterialTheme.colorScheme
    val failed = steps.count { it.status == "error" }
    Column(Modifier.fillMaxWidth()) {
        val current = if (message.typing) steps.lastOrNull { it.status == "running" } else null
        Row(Modifier.clip(CircleShape).clickable { message.stepsOpen = !message.stepsOpen }
            .padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            if (current != null) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp,
                    color = scheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(stepLine(current), style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val head = stringResource(R.string.chat_steps_fmt, steps.size)
                val tail = if (failed > 0) " " + stringResource(R.string.chat_steps_failed_fmt, failed) else ""
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(color = scheme.onSurfaceVariant)) {
                        append(if (message.stepsOpen) "▾ " else "▸ "); append(head)
                    }
                    if (tail.isNotEmpty()) withStyle(SpanStyle(color = scheme.error)) { append(tail) }
                }, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (message.stepsOpen) {
            Column(Modifier.padding(top = 2.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                steps.forEach { StepRow(it) }
            }
        }
    }
}

/** 时间线里的一行：状态符 + 本地化摘要；有 detail 的行点开等宽详情。 */
@Composable
private fun StepRow(step: Step) {
    val scheme = MaterialTheme.colorScheme
    var open by remember(step.id) { mutableStateOf(false) }
    val d = step.detail
    val hasDetail = d != null && (d.input.isNotBlank() || d.output.isNotBlank() || d.files.isNotEmpty())
    Column {
        Row(Modifier.fillMaxWidth().clip(CircleShape)
            .clickable(enabled = hasDetail) { open = !open }
            .padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            val error = step.status == "error"
            val glyphColor = when {
                step.kind == "text" -> scheme.onSurfaceVariant
                error || step.denied -> scheme.error
                else -> scheme.onSurfaceVariant
            }
            Text(when {
                step.kind == "text" -> "💬"
                step.kind == "thinking" -> "∴"
                error -> "✕"
                step.status == "running" -> "◌"
                else -> "✓"
            }, color = glyphColor, fontSize = 12.sp, modifier = Modifier.width(18.dp))
            val body = stepLine(step)
            val deniedTag = if (step.denied) " " + stringResource(R.string.chat_denied_tag) else ""
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = if (step.kind == "text") scheme.onSurfaceVariant
                        else if (error) scheme.error else scheme.onSurfaceVariant,
                    fontStyle = if (step.kind == "text") androidx.compose.ui.text.font.FontStyle.Italic
                        else androidx.compose.ui.text.font.FontStyle.Normal)) { append(body) }
                if (deniedTag.isNotEmpty()) withStyle(SpanStyle(color = scheme.error)) { append(deniedTag) }
            }, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (d?.exit != null) Text("exit ${d.exit}", fontSize = 11.sp,
                color = if (d.exit != 0) scheme.error else scheme.outline,
                modifier = Modifier.padding(start = 8.dp))
        }
        if (open && d != null) StepDetailBody(d)
    }
}

/** 步骤详情：文件改动（+新建/±修改/−删除）+ 等宽输入输出；exit 非零标红。 */
@Composable
private fun StepDetailBody(d: StepDetail) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = scheme.onSurface.copy(alpha = .05f), shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            d.files.forEach { f ->
                Text((when (f.kind) {
                    "add" -> "+ "
                    "delete" -> "− "
                    else -> "± "
                }) + f.path, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    lineHeight = 17.sp, color = scheme.onSurface)
            }
            if (d.input.isNotBlank()) Text(d.input, fontFamily = FontFamily.Monospace,
                fontSize = 12.sp, lineHeight = 17.sp, color = scheme.onSurfaceVariant)
            if (d.output.isNotBlank()) {
                // workerd 收口写的 output 是固定中文短语，App 换成本地化文案
                val out = when (d.output) {
                    "未完成" -> stringResource(R.string.chat_step_unfinished)
                    "已中断" -> stringResource(R.string.chat_step_interrupted)
                    else -> d.output
                }
                Text(out, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    lineHeight = 17.sp, color = scheme.onSurfaceVariant)
            }
        }
    }
}

/** 步骤的一行摘要：text/thinking 直接用服务端 title；工具行优先 name+arg 按本地
 *  语言拼，不认识的 name 退回服务端 title。 */
@Composable
private fun stepLine(step: Step): String {
    if (step.kind != "tool") return step.title
    if (step.arg.isBlank()) return step.title.ifBlank { step.name }
    val res = when (step.name) {
        "Bash" -> R.string.step_verb_bash
        "Read" -> R.string.step_verb_read
        "Write" -> R.string.step_verb_write
        "Edit", "MultiEdit", "NotebookEdit" -> R.string.step_verb_edit
        "Delete" -> R.string.step_verb_delete
        "Grep" -> R.string.step_verb_grep
        "Glob" -> R.string.step_verb_glob
        "WebFetch" -> R.string.step_verb_webfetch
        "WebSearch" -> R.string.step_verb_websearch
        "Task", "Agent" -> R.string.step_verb_task
        "TodoWrite" -> R.string.step_verb_todowrite
        else -> null
    } ?: return when {
        // mcp__server__tool → 「server · tool 参数」；其余兜底「name 参数」
        step.name.startsWith("mcp__") -> {
            val p = step.name.split("__")
            if (p.size == 3) "${p[1]} · ${p[2]} ${step.arg}".trim() else "${step.name} ${step.arg}"
        }
        else -> "${step.name} ${step.arg}"
    }
    return stringResource(res, step.arg)
}

