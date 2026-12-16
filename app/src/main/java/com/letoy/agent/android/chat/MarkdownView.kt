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

// ───────────── 轻量 Markdown ─────────────
// Claude/Codex 输出天然带标记：渲染围栏码块（流式中未闭合也按码块显示）、标题、
// 有序/无序列表、引用、分隔线、表格（等宽横滑）、行内 **粗体** / `等宽` / [链接](http…)。
// 不认识的保持原样。

/** GFM 表格的分隔行单元格：--- / :--- / ---: / :---: */
private val mdTableSep = Regex("^:?-{1,}:?$")

/** 把一段候选表格文本解析成 [MdBlock.Grid]；不是合法表格返回 null（调用方退回等宽原文）。 */
private fun parseGrid(raw: String, st: MdStyle): MdBlock.Grid? {
    val lines = raw.split('\n').filter { it.isNotBlank() }
    if (lines.size < 3) return null
    val head = splitTableCells(lines[0])
    val sep = splitTableCells(lines[1])
    // 第二行必须是分隔行，且列数与表头一致——否则这只是一段带竖线的正文
    if (head.isEmpty() || sep.size != head.size || !sep.all { mdTableSep.matches(it) }) return null
    val aligns = sep.map {
        when {
            it.startsWith(":") && it.endsWith(":") -> 1
            it.endsWith(":") -> 2
            else -> 0
        }
    }
    val rows = lines.drop(2).filter { it.contains('|') }.map { r ->
        val cs = splitTableCells(r)
        List(head.size) { i -> inlineMd(cs.getOrElse(i) { "" }, st) }
    }
    if (rows.isEmpty()) return null
    return MdBlock.Grid(head.map { inlineMd(it, st) }, aligns, rows)
}

/** 表格渲染（0.46.117）：按内容实测列宽再排网格。
 *  原来是整段丢进等宽 Text —— 模型输出的表格基本不补空格，等宽也对不齐（中文还占两格），
 *  横向滚动条里就是一坨。这里按列取最宽单元格、超宽按比例压缩并允许换行，仍放不下才横向滚动。 */
@Composable
private fun TableGrid(b: MdBlock.Grid) {
    val scheme = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val base = MaterialTheme.typography.bodySmall
    val headStyle = base.copy(fontWeight = FontWeight.SemiBold)
    val hPad = 8.dp
    val vPad = 8.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val avail = maxWidth
        // 0.46.132：列一多就不要再硬挤。宽度不足时（可用宽 / 列数 < 72dp）改为横向滚动，
        // 每列按内容给足（72~280dp），单元格不再折成 4~6 行——之前 5 列的表每行有半屏高。
        val plan = remember(b, avail) {
            val cols = b.header.size
            val padPx = with(density) { (hPad * 2).toPx() }
            val availPx = with(density) { avail.toPx() }
            val slack = with(density) { 1.dp.toPx() }
            val minColPx = with(density) { 72.dp.toPx() }
            val maxColPx = with(density) { 280.dp.toPx() }
            // 流式大表仅抽样前 24 行测宽，避免每 80ms 对上百行全量 TextMeasurer 阻塞主线程
            val sampleRows = if (b.rows.size > 24) b.rows.take(24) else b.rows
            val intrinsic = (0 until cols).map { c ->
                val headW = measurer.measure(b.header[c], headStyle).size.width
                val bodyW = sampleRows.maxOfOrNull { measurer.measure(it[c], base).size.width } ?: 0
                maxOf(headW, bodyW).toFloat() + slack + padPx
            }
            // 规则：2~4 列铺满气泡宽度按内容注水；5 列及以上改为横向滚动（每列 72~280dp）
            val scroll = cols >= 5 || (cols > 0 && availPx / cols < minColPx)
            val fitted: List<Float> = if (scroll) {
                intrinsic.map { it.coerceIn(minColPx, maxColPx) }
            } else {
                // 注水：窄列先拿满自己的内容宽，宽列平分剩下的；有余再按比例铺满
                val fixed = BooleanArray(cols)
                var remaining = availPx
                var open = cols
                val nat = FloatArray(cols)
                while (open > 0) {
                    val cap = remaining / open
                    var changed = false
                    for (i in 0 until cols) {
                        if (!fixed[i] && intrinsic[i] <= cap) {
                            nat[i] = intrinsic[i]; fixed[i] = true
                            remaining -= intrinsic[i]; open--
                            changed = true
                        }
                    }
                    if (!changed) { for (i in 0 until cols) if (!fixed[i]) nat[i] = cap; break }
                }
                val sum = nat.sum().coerceAtLeast(1f)
                when {
                    sum > availPx -> nat.map { it * availPx / sum }
                    sum < availPx -> nat.map { it + (availPx - sum) * it / sum }
                    else -> nat.toList()
                }
            }
            fitted.map { with(density) { it.toDp() } } to scroll
        }
        val widths = plan.first
        val scroll = plan.second
        val totalWidth = remember(widths) { widths.fold(0.dp) { acc, w -> acc + w } }
        val tableScroll = rememberScrollState()
        // 0.46.135：左右两侧渐隐——提示「两边还有内容」，滑到对应尽头自动消失
        val moreRight by remember { derivedStateOf { tableScroll.canScrollForward } }
        val moreLeft by remember { derivedStateOf { tableScroll.canScrollBackward } }
        // clip 与背景放在 horizontalScroll 外层，保证横滑时视口左右四角始终保持圆角
        Box(Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(scheme.onSurface.copy(alpha = .03f))) {
            Column(Modifier.then(if (scroll) Modifier.horizontalScroll(tableScroll) else Modifier)) {
                TableRow(b.header, widths, b.aligns, headStyle, hPad, vPad, headerRow = true)
                b.rows.forEach { r ->
                    HorizontalDivider(
                        modifier = if (scroll) Modifier.width(totalWidth) else Modifier.fillMaxWidth(),
                        thickness = 0.5.dp,
                        color = scheme.outline.copy(alpha = .25f),
                    )
                    TableRow(r, widths, b.aligns, base, hPad, vPad, headerRow = false)
                }
            }
        }
        if (scroll && (moreRight || moreLeft)) {
            // matchParentSize 而不是 fillMaxHeight：LazyColumn 里竖直约束是无限的，
            // fillMaxHeight 解析成 0 高、遮罩画不出来。drawBehind 里拿真实 size 算渐变起止。
            Box(Modifier.matchParentSize().drawBehind {
                val strip = 28.dp.toPx()
                val bg = scheme.background
                if (moreLeft) {
                    drawRect(Brush.horizontalGradient(listOf(bg, Color.Transparent),
                        startX = 0f, endX = strip))
                }
                if (moreRight) {
                    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, bg),
                        startX = size.width - strip, endX = size.width))
                }
            })
        }
    }
}

@Composable
private fun TableRow(cells: List<AnnotatedString>, widths: List<Dp>, aligns: List<Int>,
    style: TextStyle, hPad: Dp, vPad: Dp, headerRow: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.background(if (headerRow) scheme.onSurface.copy(alpha = .05f) else Color.Transparent)) {
        cells.forEachIndexed { i, cell ->
            val a = aligns.getOrElse(i) { 0 }
            Box(Modifier.width(widths.getOrElse(i) { 60.dp }).padding(horizontal = hPad, vertical = vPad),
                contentAlignment = when (a) { 1 -> Alignment.Center; 2 -> Alignment.CenterEnd; else -> Alignment.CenterStart }) {
                // 必须显式给色：聊天页根节点是个裸 Box（没有 Surface），LocalContentColor
                // 会退化成黑色——浅色下看不出，深色下就是黑底黑字（0.46.124 修）。
                Text(cell, style = style, color = MaterialTheme.colorScheme.onSurface,
                    textAlign = when (a) { 1 -> TextAlign.Center; 2 -> TextAlign.End; else -> TextAlign.Start })
            }
        }
    }
}

internal sealed interface MdBlock {
    class Para(val text: AnnotatedString) : MdBlock
    class Heading(val level: Int, val text: AnnotatedString) : MdBlock
    class Item(val marker: String, val depth: Int, val text: AnnotatedString) : MdBlock
    class Quote(val text: AnnotatedString) : MdBlock
    class Table(val text: String) : MdBlock
    /** 解析成功的 GFM 表格（0.46.117）：表头 + 各列对齐 + 单元格（行内 Markdown）；data class 保证结构相等，避免流式重解析时每帧失效重测列宽 */
    data class Grid(val header: List<AnnotatedString>, val aligns: List<Int>,
        val rows: List<List<AnnotatedString>>) : MdBlock
    object Rule : MdBlock
    class Code(val lang: String, val code: String) : MdBlock
    /** 独占一行的 Markdown 图片 ![说明](地址)（0.38 收图）：地址可以是 https 或 guest 绝对路径 */
    class Img(val src: String, val alt: String) : MdBlock
}

private class MdStyle(val code: SpanStyle, val link: SpanStyle)

private val mdHeading = Regex("^(#{1,6})\\s+(.*)$")
private val mdBullet = Regex("^(\\s*)[-*+]\\s+(.*)$")
private val mdOrdered = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
private val mdQuote = Regex("^\\s*>\\s?(.*)$")
private val mdRule = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
internal val mdImageLine = Regex("^\\s*!\\[([^\\]]*)\\]\\(\\s*<?([^)\\s>]+)>?(?:\\s+\"[^\"]*\")?\\s*\\)\\s*$")
private val mdTable = Regex("^\\s*\\|.*\\|\\s*$")

@Composable
internal fun MarkdownBody(text: String) {
    val scheme = MaterialTheme.colorScheme
    val style = remember(scheme.onSurface) {
        MdStyle(
            code = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                background = scheme.onSurface.copy(alpha = .08f)),
            // 品牌黄在浅底上读不清：链接用正文色 + 下划线
            link = SpanStyle(color = scheme.onSurface, textDecoration = TextDecoration.Underline,
                fontWeight = FontWeight.Medium),
        )
    }
    val blocks = remember(text, style) { parseMd(text, style) }
    // 0.38：正文 16→15sp、行高 24→22sp（手机屏一屏可多显示两三行）
    val body = MaterialTheme.typography.bodyLarge.copy(fontSize = ChatFontSize, lineHeight = ChatLineHeight,
        color = scheme.onSurface)
    // 整条回复一个 SelectionContainer：可以跨段落连续选字
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (b in blocks) when (b) {
                is MdBlock.Para -> Text(b.text, style = body)
                is MdBlock.Heading -> Text(b.text, style = when (b.level) {
                    // 0.46.122：归并到字号表（20 / 18 / 15），不再各写一个数
                    1 -> MaterialTheme.typography.titleLarge
                    2 -> MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp, lineHeight = 24.sp)
                    else -> MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp)
                }.copy(fontWeight = FontWeight.SemiBold, color = scheme.onSurface),
                    modifier = Modifier.padding(top = 4.dp))
                is MdBlock.Item -> Row(Modifier.padding(start = (b.depth * 18).dp)) {
                    DisableSelection {
                        Text(b.marker, style = body.copy(color = scheme.onSurfaceVariant),
                            modifier = Modifier.widthIn(min = 20.dp))
                    }
                    Spacer(Modifier.width(2.dp))
                    Text(b.text, style = body)
                }
                is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(Modifier.width(3.dp).fillMaxHeight()
                        .background(scheme.outline.copy(alpha = .5f), RoundedCornerShape(2.dp)))
                    Spacer(Modifier.width(12.dp))
                    Text(b.text, style = body.copy(color = scheme.onSurfaceVariant))
                }
                is MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp), thickness = 0.5.dp,
                    color = scheme.outline.copy(alpha = .4f))
                is MdBlock.Grid -> TableGrid(b)
                is MdBlock.Table -> Text(b.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    lineHeight = 18.sp, color = scheme.onSurface, softWrap = false,
                    modifier = Modifier.horizontalScroll(rememberScrollState()))
                is MdBlock.Code -> CodeBlock(b.lang, b.code)
                // 图片块不参与选字（DisableSelection），点开全屏
                is MdBlock.Img -> DisableSelection { RefImage(b.src, b.alt) }
            }
        }
    }
}

/** 码块：顶栏语言名 + 复制；正文等宽不折行、横向滑动（长行不再被折得面目全非）。 */
@Composable
private fun CodeBlock(lang: String, code: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = scheme.onSurface.copy(alpha = .05f), shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Column {
            DisableSelection {
                Row(Modifier.fillMaxWidth().background(scheme.onSurface.copy(alpha = .04f))
                    .padding(start = 14.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(lang.ifBlank { "code" }, style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    CopyButton(code)
                }
            }
            Text(code, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp,
                color = scheme.onSurface, softWrap = false,
                modifier = Modifier.horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp))
        }
    }
}

private fun parseMd(src: String, st: MdStyle): List<MdBlock> {
    val out = mutableListOf<MdBlock>()
    for ((lang, content) in splitFencedCode(src)) {
        if (lang == null) parseLines(content, st, out)
        else out += MdBlock.Code(lang, content)
    }
    return out
}

private fun parseLines(text: String, st: MdStyle, out: MutableList<MdBlock>) {
    val para = StringBuilder()
    val quote = StringBuilder()
    val table = StringBuilder()
    fun flushPara() {
        if (para.isNotEmpty()) { out += MdBlock.Para(inlineMd(para.toString(), st)); para.clear() }
    }
    fun flushQuote() {
        if (quote.isNotEmpty()) { out += MdBlock.Quote(inlineMd(quote.toString(), st)); quote.clear() }
    }
    fun flushTable() {
        if (table.isNotEmpty()) {
            // 0.46.117：能解析成网格就渲染真表格；解析不了（多行残缺/非 GFM）退回等宽原文
            out += parseGrid(table.toString(), st) ?: MdBlock.Table(table.toString())
            table.clear()
        }
    }
    for (raw in text.split('\n')) {
        val line = raw.trimEnd()
        if (mdTable.matches(line)) {
            flushPara(); flushQuote()
            if (table.isNotEmpty()) table.append('\n')
            table.append(line.trim())
            continue
        }
        flushTable()
        val q = mdQuote.find(line)
        if (q != null) {
            flushPara()
            if (quote.isNotEmpty()) quote.append('\n')
            quote.append(q.groupValues[1])
            continue
        }
        flushQuote()
        if (line.isBlank()) { flushPara(); continue }
        if (mdRule.matches(line)) { flushPara(); out += MdBlock.Rule; continue }
        val img = mdImageLine.find(line)
        if (img != null) { flushPara(); out += MdBlock.Img(img.groupValues[2], img.groupValues[1]); continue }
        val h = mdHeading.find(line)
        if (h != null) {
            flushPara()
            out += MdBlock.Heading(h.groupValues[1].length, inlineMd(h.groupValues[2], st))
            continue
        }
        val b = mdBullet.find(line)
        if (b != null) {
            flushPara()
            out += MdBlock.Item("•", indentDepth(b.groupValues[1]), inlineMd(b.groupValues[2], st))
            continue
        }
        val o = mdOrdered.find(line)
        if (o != null) {
            flushPara()
            out += MdBlock.Item(o.groupValues[2] + ".", indentDepth(o.groupValues[1]), inlineMd(o.groupValues[3], st))
            continue
        }
        if (para.isNotEmpty()) para.append('\n')
        para.append(line)
    }
    flushTable(); flushQuote(); flushPara()
}

private fun indentDepth(indent: String) = (indent.replace("\t", "    ").length / 2).coerceAtMost(3)

/** 行内 **粗体**（支持嵌套代码/链接）/ *斜体* / ~~删除线~~ / `等宽` / [文字](http…)：标记没配对就原样保留。 */
private fun inlineMd(s: String, st: MdStyle): AnnotatedString = buildAnnotatedString {
    appendInline(s, st, depth = 0)
}

private fun AnnotatedString.Builder.appendInline(s: String, st: MdStyle, depth: Int) {
    var i = 0
    val plain = StringBuilder()
    fun flush() { if (plain.isNotEmpty()) { append(plain.toString()); plain.clear() } }
    while (i < s.length) {
        when {
            s.startsWith("**", i) && depth < 3 -> {
                val close = s.indexOf("**", i + 2)
                if (close > i + 2) {
                    flush()
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        appendInline(s.substring(i + 2, close), st, depth + 1)
                    }
                    i = close + 2
                } else { plain.append(s[i++]) }
            }
            s.startsWith("~~", i) && depth < 3 -> {
                val close = s.indexOf("~~", i + 2)
                if (close > i + 2) {
                    flush()
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        appendInline(s.substring(i + 2, close), st, depth + 1)
                    }
                    i = close + 2
                } else { plain.append(s[i++]) }
            }
            s[i] == '*' && !s.startsWith("**", i) && depth < 3 -> {
                val close = s.indexOf('*', i + 1)
                val inner = if (close > i + 1) s.substring(i + 1, close) else ""
                if (close > i + 1 && !inner.startsWith(' ') && !inner.endsWith(' ') && !inner.contains('\n')) {
                    flush()
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendInline(inner, st, depth + 1)
                    }
                    i = close + 1
                } else { plain.append(s[i++]) }
            }
            s[i] == '`' -> {
                val close = s.indexOf('`', i + 1)
                if (close > i + 1) {
                    flush()
                    withStyle(st.code) { append(s.substring(i + 1, close)) }
                    i = close + 1
                } else { plain.append(s[i++]) }
            }
            s[i] == '[' -> {
                // 取最近的 ]，紧跟 ( 才算链接：「[x] 详见 [文档](…)」不会把前一个 [ 吞进链接文字；
                // URL 内允许平衡括号（如 Wikipedia 链接 Kotlin_(programming_language)）
                val rb = s.indexOf(']', i + 1)
                val mid = if (rb > i + 1 && s.startsWith("](", rb)) rb else -1
                val lineEnd = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                var end = -1
                if (mid > i + 1) {
                    var depthP = 0
                    var k = mid + 2
                    while (k < lineEnd) {
                        when (s[k]) {
                            '(' -> depthP++
                            ')' -> if (depthP == 0) { end = k; break } else depthP--
                        }
                        k++
                    }
                }
                val url = if (end in (mid + 3)..lineEnd) s.substring(mid + 2, end).trim() else ""
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    flush()
                    withLink(LinkAnnotation.Url(url, TextLinkStyles(style = st.link))) {
                        append(s.substring(i + 1, mid))
                    }
                    i = end + 1
                } else { plain.append(s[i++]) }
            }
            else -> plain.append(s[i++])
        }
    }
    flush()
}
