package com.letoy.agent.android.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.letoy.agent.android.R
import com.letoy.agent.android.terminal.engine.TermRow
import kotlin.math.roundToInt
import com.letoy.agent.android.ui.FloatingIconButton
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.rememberSyncedImeBottom

// Termux 口径：纯黑底 + 等宽字 + 浅字，不随主题换肤
private val TermBg = Color(0xFF000000)
private val TermFg = Color(0xFFF0F0F0)
private val TermDim = Color(0xFF6E7A8C)
private val TermLink = Color(0xFF79B8FF) // URL 提示色（黑底可读的亮蓝）
private val KeyBg = Color(0xFF0D0D0D)
private val KeyStroke = Color(0xFF2A2A2A)
private val CtrlKey = Color(0xFFF5C518)
private val BarBg = Color(0xFF1C1C1C)
private val BarStroke = Color(0xFF3A3A3A)
private val Mono = FontFamily(Font(R.font.jetbrains_mono))

/** 终端内容区上下内边距（dp）：TerminalActivity 换算 PTY 行数与 TermCanvasView 共用。 */
internal const val TERM_PAD_V = 6

/** 终端一行的像素高：fontSp×1.31 向上取整。TermCanvasView 每行按它定高、PTY 行数按它除，两边同源。 */
internal fun termRowPx(fontSp: Float, scaledDensity: Float): Float = kotlin.math.ceil(fontSp * 1.31f * scaledDensity)

/** Termux 式终端：单 Canvas 单元格视图（[TermCanvasView]），点屏即输入（直写 PTY、
 *  回显由 tty 做），底部双页功能键，黑底等宽。
 *  - [conn] 连接状态：connecting=建连中、on=已连接、off=已断开（横幅+重连）；
 *  - [onResize] 终端内容区实测像素上报（键盘/分屏/转屏都会触发）；
 *  - [appCursor]/[bracketed] 仿真器上报的 DECCKM/括号粘贴模式；
 *  - [fontSp]/[onZoom] 双指缩放字号，Activity 持真值并触发重排；
 *  - [sessions]/[currentId]/[showSess]/[onSessAction] 会话管理浮层。 */
@Composable
fun TerminalPage(rows: List<TermRow>, conn: String, onType: (String) -> Unit,
    onRetry: () -> Unit, onBack: () -> Unit, onResize: (Int, Int) -> Unit,
    fontSp: Float = 13f, onZoom: (Float) -> Unit = {},
    appCursor: Boolean = false, bracketed: Boolean = false,
    sessions: List<TerminalActivity.PtySessInfo>? = null, currentId: String? = null,
    showSess: Boolean = false, onSessAction: (String) -> Unit = {}) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    var ctrlArmed by remember { mutableStateOf(false) }
    var altArmed by remember { mutableStateOf(false) }
    var selUi by remember { mutableStateOf(TermCanvasView.SelectionUiState()) }
    var canScrollForward by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(true) }
    var barW by remember { mutableIntStateOf(0) }
    var barH by remember { mutableIntStateOf(0) }

    val latestOnResize by rememberUpdatedState(onResize)
    val latestOnZoom by rememberUpdatedState(onZoom)

    // CTRL/ALT 粘滞（Termux 口径）：点亮后下一个键组合发出，可叠加；用完即灭。
    fun combine(t: String): String {
        val hasCtrl = ctrlArmed
        val hasAlt = altArmed
        ctrlArmed = false
        altArmed = false
        if (!hasCtrl && !hasAlt) return t
        val ch = t.singleOrNull()
        if (ch != null) {
            val lo = ch.lowercaseChar()
            if (lo in 'a'..'z') {
                val c = if (hasCtrl) (lo - 'a' + 1).toChar() else ch
                return (if (hasAlt) "\u001b" else "") + c
            }
            if (hasCtrl) {
                val ctrlChar = when (ch) {
                    '@', ' ' -> '\u0000'
                    '[' -> '\u001b'
                    '\\' -> '\u001c'
                    ']' -> '\u001d'
                    '^' -> '\u001e'
                    '_' -> '\u001f'
                    '?' -> '\u007f'
                    else -> null
                }
                if (ctrlChar != null) return (if (hasAlt) "\u001b" else "") + ctrlChar
            }
            if (hasAlt) return "\u001b$ch" // 覆盖 ALT+Backspace(\u007f)、ALT+.、ALT+符号等
        }
        val m = 1 + (if (hasCtrl) 4 else 0) + (if (hasAlt) 2 else 0)
        // 同时兼容普通 CSI（ESC [ A..H）与 DECCKM 应用光标（ESC O A..H）
        Regex("^\\u001b[\\[O]([A-DHF])$").find(t)?.let { return "\u001b[1;$m${it.groupValues[1]}" }
        return t
    }
    fun keySeq(csiSuffix: String, oChar: String): String =
        if (appCursor) "\u001bO$oChar" else "\u001b[$csiSuffix"
    val type: (String) -> Unit = { t -> onType(combine(t)) }

    val imm = remember { ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager }
    val editor = remember {
        TermEditText(ctx).apply { onText = { type(it) }; onDel = { type("\u007F") } }
    }
    val clipboard = remember { ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }

    fun toast(res: Int) = Toast.makeText(ctx, res, Toast.LENGTH_SHORT).show()

    fun copyToClipboard(text: String) {
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    fun focusTo() {
        editor.post { editor.requestFocus(); imm.showSoftInput(editor, 0) }
    }

    fun hideKeyboard() {
        imm.hideSoftInputFromWindow(editor.windowToken, 0)
    }

    val termView = remember {
        TermCanvasView(ctx).apply {
            onViewportSize = { w, h -> latestOnResize(w, h) }
            onTapNormal = { focusTo() }
            this.onZoom = { factor -> latestOnZoom(factor) }
            onSelectionChanged = { selUi = it }
            onScrollStateChanged = { canFwd, isFollow ->
                canScrollForward = canFwd
                following = isFollow
            }
        }
    }

    // 功能键属于“继续输入”：先退出选区再发
    fun send(text: String) {
        if (selUi.active) termView.clearSelection()
        type(text)
    }

    fun copySelection() {
        val text = termView.selectedText()
        if (text.isEmpty()) { toast(R.string.term_sel_nothing); return }
        copyToClipboard(text)
        toast(R.string.term_copied)
        termView.clearSelection()
    }

    fun openSelectionUrl() {
        val url = selUi.singleUrl ?: return
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast(R.string.term_no_link) }
        termView.clearSelection()
    }

    /** 粘贴：剪贴板文本进 PTY；防空 ClipData 闪退，括号粘贴清洗转义序列防逃逸。 */
    fun pasteToPty() {
        val clip = clipboard.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0)?.coerceToText(ctx)?.toString() else null
        if (text.isNullOrEmpty()) { toast(R.string.term_paste_empty); return }
        if (selUi.active) termView.clearSelection()
        if (bracketed) {
            val safe = text.replace("\u001b[200~", "").replace("\u001b[201~", "")
                .replace("\r\n", "\r").replace('\n', '\r')
            onType("\u001b[200~$safe\u001b[201~")
        } else {
            onType(text.replace("\r\n", "\r").replace('\n', '\r'))
        }
    }

    LaunchedEffect(appCursor) { editor.appCursorKeys = appCursor }

    // 断开/重连中收起键盘；连上且没在选字时再抢焦点弹键盘
    LaunchedEffect(conn) {
        if (conn == "on" && !selUi.active) focusTo()
        else if (conn != "on") hideKeyboard()
    }

    // 系统返回键：先退选区，再退页面
    BackHandler(enabled = selUi.active) { termView.clearSelection() }

    Surface(color = TermBg, modifier = Modifier.fillMaxSize()) {
        val imeBottom by rememberSyncedImeBottom()
        Box(Modifier.fillMaxSize().padding(bottom = imeBottom)) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().statusBarsPadding().height(46.dp), verticalAlignment = Alignment.CenterVertically) {
                    FloatingIconButton(LetoyIcons.Back, stringResource(R.string.back), onBack,
                        Modifier.padding(start = 6.dp), container = Color(0xFF161616), tint = TermFg)
                    Text(stringResource(R.string.terminal_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontFamily = Mono),
                        color = TermDim, modifier = Modifier.weight(1f).padding(start = 10.dp))
                    when (conn) {
                        "connecting" -> Text(stringResource(R.string.terminal_connecting),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                            color = TermDim)
                        "off" -> Row(verticalAlignment = Alignment.CenterVertically) {
                            if (rows.isNotEmpty()) {
                                LetoyTextButton(onClick = {
                                    if (selUi.active) termView.clearSelection() else termView.enterSelectionMode()
                                }, contentPadding = PaddingValues(horizontal = 8.dp),
                                    modifier = Modifier.height(32.dp)) {
                                    Text(stringResource(if (selUi.active) R.string.term_sel_cancel
                                        else R.string.term_select),
                                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono))
                                }
                            }
                            LetoyTextButton(onClick = onRetry,
                                contentPadding = PaddingValues(horizontal = 10.dp),
                                modifier = Modifier.height(32.dp)) {
                                Text(stringResource(R.string.terminal_reconnect),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono))
                            }
                        }
                        "on" -> Row(verticalAlignment = Alignment.CenterVertically) {
                            LetoyTextButton(onClick = {
                                if (selUi.active) termView.clearSelection() else termView.enterSelectionMode()
                            }, contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier.height(32.dp)) {
                                Text(stringResource(if (selUi.active) R.string.term_sel_cancel
                                    else R.string.term_select),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono))
                            }
                            LetoyTextButton(onClick = { onSessAction("open") },
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier.height(32.dp)) {
                                Text(stringResource(R.string.term_sess),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono))
                            }
                        }
                    }
                }

                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                    AndroidView(
                        factory = { termView },
                        update = { v ->
                            v.setConnected(conn == "on")
                            v.setFontSp(fontSp)
                            v.setRows(rows)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // Termux 风格悬浮选区操作条：优先在选区上方，空间不够避开水滴手柄放下方，
                    // 拖拽手柄时自动隐藏、松手即现；空白处长按也可弹出「粘贴 / 全选」。
                    if (selUi.active && !selUi.dragging && selUi.viewportW > 0 && selUi.viewportH > 0) {
                        val gap = with(density) { 10.dp.toPx() }
                        val marginH = with(density) { 8.dp.toPx() }
                        val estH = if (barH > 0) barH.toFloat() else with(density) { 42.dp.toPx() }
                        val estW = if (barW > 0) barW.toFloat() else with(density) { 210.dp.toPx() }
                        val ty = when {
                            selUi.topY - estH - gap >= gap -> selUi.topY - estH - gap
                            selUi.handleBottomY + gap + estH <= selUi.viewportH - gap -> selUi.handleBottomY + gap
                            else -> gap
                        }.coerceIn(gap, (selUi.viewportH - estH - gap).coerceAtLeast(gap))
                        val tx = (selUi.centerX - estW * 0.5f)
                            .coerceIn(marginH, (selUi.viewportW - estW - marginH).coerceAtLeast(marginH))

                        SelectionBar(
                            hasText = selUi.hasText,
                            url = selUi.singleUrl,
                            onCopy = { copySelection() },
                            onPaste = { pasteToPty() },
                            onAll = { termView.selectAll() },
                            onOpen = { openSelectionUrl() },
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset { IntOffset(tx.roundToInt(), ty.roundToInt()) }
                                .onSizeChanged { barW = it.width; barH = it.height },
                        )
                    }

                    if (!following && !selUi.active && canScrollForward) {
                        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)) {
                            FloatingIconButton(LetoyIcons.ChevronDown, stringResource(R.string.chat_to_bottom), {
                                termView.scrollToBottom()
                            }, container = Color(0xFF161616), tint = TermFg)
                        }
                    }
                }

                // Termux 式功能键（双页可滑）：第 1 页照搬默认 extra-keys，
                // 第 2 页符号 + 粘贴；底留 6dp 不贴键盘
                val pager = rememberPagerState(initialPage = 0) { 2 }
                Column(Modifier.fillMaxWidth().padding(start = 5.dp, end = 5.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth()) { page ->
                        if (page == 0) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(Modifier.fillMaxWidth().height(38.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                KeyCap("ESC", Modifier.weight(1f).fillMaxHeight(), false) { send("\u001b") }
                                KeyCap("/", Modifier.weight(.6f).fillMaxHeight(), false) { send("/") }
                                KeyCap("-", Modifier.weight(.6f).fillMaxHeight(), false) { send("-") }
                                KeyCap("HOME", Modifier.weight(1f).fillMaxHeight(), false) { send(keySeq("H", "H")) }
                                KeyCap("↑", Modifier.weight(1f).fillMaxHeight(), false) { send(keySeq("A", "A")) }
                                KeyCap("END", Modifier.weight(1f).fillMaxHeight(), false) { send(keySeq("F", "F")) }
                                KeyCap("PGUP", Modifier.weight(1f).fillMaxHeight(), false) { send("\u001b[5~") }
                            }
                            Row(Modifier.fillMaxWidth().height(38.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                KeyCap("TAB", Modifier.weight(1f).fillMaxHeight(), false) { send("\t") }
                                KeyCap("CTRL", Modifier.weight(1f).fillMaxHeight(), ctrlArmed) { ctrlArmed = !ctrlArmed }
                                KeyCap("ALT", Modifier.weight(.8f).fillMaxHeight(), altArmed) { altArmed = !altArmed }
                                KeyCap("←", Modifier.weight(1f).fillMaxHeight(), false) { send(keySeq("D", "D")) }
                                KeyCap("↓", Modifier.weight(1f).fillMaxHeight(), false) { send(keySeq("B", "B")) }
                                KeyCap("→", Modifier.weight(1f).fillMaxHeight(), false) { send(keySeq("C", "C")) }
                                KeyCap("PGDN", Modifier.weight(1f).fillMaxHeight(), false) { send("\u001b[6~") }
                            }
                        } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(Modifier.fillMaxWidth().height(38.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                KeyCap("|", Modifier.weight(1f).fillMaxHeight(), false) { send("|") }
                                KeyCap("\\", Modifier.weight(1f).fillMaxHeight(), false) { send("\\") }
                                KeyCap("~", Modifier.weight(1f).fillMaxHeight(), false) { send("~") }
                                KeyCap("`", Modifier.weight(1f).fillMaxHeight(), false) { send("`") }
                                KeyCap("{", Modifier.weight(.7f).fillMaxHeight(), false) { send("{") }
                                KeyCap("}", Modifier.weight(.7f).fillMaxHeight(), false) { send("}") }
                                KeyCap("[", Modifier.weight(.7f).fillMaxHeight(), false) { send("[") }
                                KeyCap("]", Modifier.weight(.7f).fillMaxHeight(), false) { send("]") }
                            }
                            Row(Modifier.fillMaxWidth().height(38.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                KeyCap("PASTE", Modifier.weight(1.4f).fillMaxHeight(), false) { pasteToPty() }
                                KeyCap("<", Modifier.weight(.7f).fillMaxHeight(), false) { send("<") }
                                KeyCap(">", Modifier.weight(.7f).fillMaxHeight(), false) { send(">") }
                                KeyCap("$", Modifier.weight(.7f).fillMaxHeight(), false) { send("$") }
                                KeyCap(";", Modifier.weight(.7f).fillMaxHeight(), false) { send(";") }
                                KeyCap("'", Modifier.weight(.7f).fillMaxHeight(), false) { send("'") }
                                KeyCap("\"", Modifier.weight(.7f).fillMaxHeight(), false) { send("\"") }
                                KeyCap("&", Modifier.weight(.7f).fillMaxHeight(), false) { send("&") }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        repeat(2) { i ->
                            Box(Modifier.padding(2.dp).size(5.dp)
                                .background(if (pager.currentPage == i) TermFg else Color(0xFF3A3A3A), CircleShape))
                        }
                    }
                }
            }
            // 隐形输入通道：IME 载体文本恒空，commit 即进 PTY、退格即 DEL（TermEditText）
            AndroidView(factory = { editor }, modifier = Modifier.size(1.dp).align(Alignment.BottomEnd))
            if (showSess) SessionSheet(sessions, currentId, onSessAction)
        }
    }
}

/** 浮动选区操作条：有选区文字显示「复制/粘贴/全选（+打开链接）」，空白长按显示「粘贴/全选」。 */
@Composable
private fun SelectionBar(hasText: Boolean, url: String?, onCopy: () -> Unit, onPaste: () -> Unit,
    onAll: () -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Surface(color = BarBg, shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, BarStroke), shadowElevation = 8.dp, modifier = modifier) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (hasText) {
                BarAction(stringResource(R.string.term_sel_copy), TermFg, onCopy)
                BarDivider()
            }
            BarAction(stringResource(R.string.term_sel_paste), TermFg, onPaste)
            BarDivider()
            BarAction(stringResource(R.string.term_sel_all), TermFg, onAll)
            if (url != null) {
                BarDivider()
                BarAction(stringResource(R.string.term_sel_link), TermLink, onOpen)
            }
        }
    }
}

@Composable
private fun BarAction(label: String, color: Color, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)
        .padding(horizontal = 11.dp, vertical = 9.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontFamily = Mono), color = color)
    }
}

@Composable
private fun BarDivider() {
    Box(Modifier.width(1.dp).height(18.dp).background(BarStroke))
}

/** 会话列表浮层：Term 黑风格。每行 id 短码 + 状态 + 切换/结束；底部新建与关闭。 */
@Composable
private fun SessionSheet(sessions: List<TerminalActivity.PtySessInfo>?, currentId: String?,
    onSessAction: (String) -> Unit) {
    var confirmEnd by remember { mutableStateOf<String?>(null) }
    androidx.compose.ui.window.Dialog(onDismissRequest = { onSessAction("close") }) {
        Surface(shape = MaterialTheme.shapes.medium, color = Color(0xFF111111)) {
            Column(Modifier.padding(16.dp).widthIn(max = 420.dp)) {
                Text(stringResource(R.string.term_sess), style = MaterialTheme.typography.titleSmall,
                    color = TermFg, fontFamily = Mono)
                Spacer(Modifier.height(10.dp))
                val list = sessions.orEmpty()
                if (list.isEmpty()) {
                    Text(stringResource(R.string.term_sess_none),
                        style = MaterialTheme.typography.bodySmall, color = TermDim, fontFamily = Mono)
                }
                list.forEach { s ->
                    val cur = s.id == currentId
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text((if (cur) "▸ " else "  ") + s.id.take(8),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            color = if (cur) TermFg else TermDim,
                            modifier = Modifier.weight(1f))
                        Text(stringResource(if (s.attached) R.string.term_sess_attached else R.string.term_sess_idle),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono), color = TermDim)
                        Spacer(Modifier.width(8.dp))
                        if (!cur) LetoyTextButton(onClick = { onSessAction("switch:${s.id}") },
                            contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text(stringResource(R.string.term_sess_switch),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono)) }
                        LetoyTextButton(onClick = { confirmEnd = s.id },
                            contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text(stringResource(R.string.term_sess_end), color = Color(0xFFE5534B),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono)) }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    LetoyTextButton(onClick = { onSessAction("new") }) {
                        Text(stringResource(R.string.term_sess_new), color = TermLink,
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono)) }
                    LetoyTextButton(onClick = { onSessAction("close") }) {
                        Text(stringResource(R.string.term_sess_close),
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono)) }
                }
            }
        }
    }
    confirmEnd?.let { id ->
        LetoyDialog(
            onDismissRequest = { confirmEnd = null },
            title = { Text(stringResource(R.string.term_sess_end)) },
            text = { Text(stringResource(R.string.term_sess_end_confirm, id.take(8))) },
            confirmButton = {
                LetoyTextButton(onClick = { confirmEnd = null; onSessAction("end:$id") }) {
                    Text(stringResource(R.string.term_sess_end), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                LetoyTextButton(onClick = { confirmEnd = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun KeyCap(label: String, modifier: Modifier, armed: Boolean, onClick: () -> Unit) {
    val view = LocalView.current
    Surface(onClick = {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) // 轻震反馈，跟随系统触感设置
        onClick()
    }, color = KeyBg,
        border = BorderStroke(1.dp, if (armed) CtrlKey else KeyStroke),
        shape = RoundedCornerShape(8.dp), modifier = modifier) {
        Box(Modifier.fillMaxSize()) {
            Text(label, style = MaterialTheme.typography.labelMedium.copy(fontFamily = Mono),
                color = if (armed) CtrlKey else TermFg,
                modifier = Modifier.align(Alignment.Center))
        }
    }
}
