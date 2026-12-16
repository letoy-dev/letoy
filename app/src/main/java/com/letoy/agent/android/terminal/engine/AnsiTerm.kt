package com.letoy.agent.android.terminal.engine

/** 一段同风格文本（fg/bg 为 ARGB，null=终端默认黑底浅字）。
 *  [col]/[endCol] 是这段在行内占据的起止列（宽字符占 2 列但只 1 个
 *  字符，字符串长度≠列宽，定位/渲染都得按列算）。
 *  [inverse] 反显（渲染时前景背景互换）、[underline] 下划线。 */
data class TermSpan(val text: String, val fg: Int?, val bg: Int?, val col: Int = 0, val endCol: Int = 0,
    val inverse: Boolean = false, val underline: Boolean = false)

/** 一行渲染数据。id 行创建时分配（快照间稳定，LazyColumn 不整表重建）；
 *  cursorCol>=0 时该列画块光标（列号，按显示宽度计）；
 *  [wrappedFromPrev] 表示这一行是上一行自动折行（软换行）的续行——Termux 口径，
 *  复制时软换行不插 '\n'，硬换行才分行。 */
data class TermRow(val id: Long, val spans: List<TermSpan>, val cursorCol: Int = -1,
    val wrappedFromPrev: Boolean = false)

/**
 * 终端仿真（单元格模型，重写）：屏幕与滚动历史分离——
 * [screen] 固定 [rows] 行（resize 由宿主上报），滚出屏幕的行进 [scrollback]；
 * 光标寻址（ESC[H 等）相对可见屏幕，不会再捅进历史；每行是「列→单元格」
 * 模型，宽字符（中文/emoji）占 2 列带占位格，窄字符 1 列，组合字符 0 列
 * 并入前格；写入前光标经过的空白会补齐（ESC[10G 再写 Z，第 10 列就是 Z）。
 *
 * 解析集：SGR 颜色（含反显 7/27、下划线 4/24）+ '\r'/'\b'/'\t' + EL/ED/ICH/DCH/
 * CUU/CUD/CUF/CUB + CUP/HVP/CHA + 自动换行（deferred wrap，进度条/TUI 布局依赖）
 * + DEC ?25 光标开关、?1 应用光标键、?2004 括号粘贴、?47/?1047/?1049 备用屏
 * （vim/nano/less 全屏程序）+ DECSTBM 滚动区域 + IL/DL/SU/SD +
 * IND/NEL/RI + ESC 7/8 与 ESC[s/u 光标存取 + OSC 整段吞掉。
 * ED 2/3 连回滚区一起清（clear/TUI /new 的旧口径；备用屏上不动回滚区）。
 */
class AnsiTerm(private val maxLines: Int = 2000) {

    /** 一个显示单元格：text 可能是多字符（基础+组合符，组合时追加）、w=显示列宽。 */
    private class Cell(var text: String, val w: Int, val fg: Int?, val bg: Int?,
        val inv: Boolean = false, val ul: Boolean = false)

    private class MutableRow(val rid: Long) {
        /** 列 → 单元格；null = 空白格或宽字符的占位格；size 之外全是空白 */
        val cells = ArrayList<Cell?>()
        var frozen: TermRow? = null
        /** 本行由上一行自动折行而来（软换行续行）；整行被清空时复位。 */
        var wrappedFromPrev = false

        fun padTo(col: Int) {
            while (cells.size <= col) cells.add(null)
        }

        /** 行内容宽度（列）：最后一个非占位单元格的右边界。 */
        fun lastContentCol(): Int {
            for (i in cells.indices.reversed()) {
                val c = cells[i]
                if (c != null && c.w > 0) return i + c.w
            }
            return 0
        }

        /** 按列摊平成渲染 spans：空白格产空格文本（列位才对），宽字符占位格
         *  不产文本（主体格已占 2 列），行尾空白不进文本。run 按前景/背景/
         *  反显/下划线四维分组。 */
        fun freeze(): TermRow {
            frozen?.let { return it }
            val spans = ArrayList<TermSpan>(8)
            val sb = StringBuilder()
            var curFg: Int? = null
            var curBg: Int? = null
            var curInv = false
            var curUl = false
            var runStart = -1
            var col = 0
            val used = lastContentCol()
            while (col < used) {
                val c = cells.getOrNull(col)
                val text: String
                val fg: Int?
                val bg: Int?
                val inv: Boolean
                val ul: Boolean
                val adv: Int
                if (c != null) {
                    text = c.text; fg = c.fg; bg = c.bg; inv = c.inv; ul = c.ul; adv = c.w.coerceAtLeast(1)
                } else {
                    val prev = if (col > 0) cells.getOrNull(col - 1) else null
                    if (prev != null && prev.w == 2) { col++; continue } // 宽字符占位格
                    text = " "; fg = null; bg = null; inv = false; ul = false; adv = 1
                }
                if (runStart < 0 || fg != curFg || bg != curBg || inv != curInv || ul != curUl) {
                    if (runStart >= 0) spans.add(TermSpan(sb.toString(), curFg, curBg, runStart, col, curInv, curUl))
                    sb.setLength(0)
                    curFg = fg; curBg = bg; curInv = inv; curUl = ul; runStart = col
                }
                sb.append(text)
                col += adv
            }
            if (runStart >= 0) spans.add(TermSpan(sb.toString(), curFg, curBg, runStart, col, curInv, curUl))
            return TermRow(rid, spans, wrappedFromPrev = wrappedFromPrev).also { frozen = it }
        }
    }

    private val scrollback = ArrayDeque<MutableRow>()
    private val screen = ArrayList<MutableRow>()
    private var cols = 80
    private var rowsCount = 24
    private var curRow = 0
    private var curCol = 0
    private var pendingWrap = false // 已写到最右列，下一个可印字符先换行（xterm 口径）
    private var esc = 0
    private var params = StringBuilder()
    private var fg: Int? = null
    private var bg: Int? = null
    private var fgIdx = -1 // 0..7 时 SGR 1/22 要在亮/标准版间切换
    private var bold = false
    private var inverse = false // SGR 7/27 反显
    private var underline = false // SGR 4/24 下划线
    private var truncated = false
    private var showCursor = true
    private var nextRowId = 1L
    private var snapshotCache: List<TermRow>? = null

    // ---- 滚动区域 / 备用屏 / 终端模式 ----
    private var scrollTop = 0 // DECSTBM 区域顶（0 起算，含）
    private var scrollBot = 0 // 区域底（0 起算，含），resize 时重置回全屏
    private var altActive = false // 是否显示备用屏
    private var altRows: ArrayList<MutableRow>? = null // 备用屏内容（换出时挂着）
    private var altCurR = 0
    private var altCurC = 0
    private var mainRows: ArrayList<MutableRow>? = null // 主屏内容（进备用屏时换出）
    private var mainCurR = 0
    private var mainCurC = 0
    private var appCursorKeys = false // DECCKM ?1：方向键改发 ESC O A
    private var bracketedPasteOn = false // ?2004 括号粘贴
    private var decSavedR = 0; private var decSavedC = 0 // ESC 7/8 存的光标
    private var decSavedFg: Int? = null; private var decSavedBg: Int? = null
    private var decSavedInv = false; private var decSavedUl = false; private var decSavedBold = false
    private var decSavedFgIdx = -1
    private var csiSavedR = 0; private var csiSavedC = 0 // ESC[s/u 存的光标

    init { repeat(rowsCount) { screen.add(MutableRow(nextRowId++)) }; scrollBot = rowsCount - 1 }

    /** attach 到另一个 PTY 会话前整体清零（回放缓冲要从空白屏画起）。
     *  屏幕内容、回滚区、光标、SGR、滚动区域、模式开关全部回初始态。 */
    fun reset() {
        scrollback.clear()
        screen.clear()
        repeat(rowsCount) { screen.add(MutableRow(nextRowId++)) }
        curRow = 0; curCol = 0; pendingWrap = false
        esc = 0; params.setLength(0)
        fg = null; bg = null; fgIdx = -1; bold = false; inverse = false; underline = false
        truncated = false; showCursor = true
        scrollTop = 0; scrollBot = rowsCount - 1
        altActive = false; altRows = null; mainRows = null
        altCurR = 0; altCurC = 0; mainCurR = 0; mainCurC = 0
        appCursorKeys = false; bracketedPasteOn = false
        snapshotCache = null
    }

    /** 宿主上报实际内容区尺寸：调整屏幕行数与列宽，光标收敛进新界。
     *  滚动区域随 resize 失效（回全屏）；换出侧 buffer 行数同步，切屏不串行。 */
    fun resize(newCols: Int, newRows: Int) {
        cols = newCols.coerceIn(20, 500)
        val nr = newRows.coerceIn(4, 300)
        if (nr > rowsCount) {
            // 放大（xterm/Termux 语义）：主屏先把缩屏时挤进回滚区的行取回屏幕顶部、
            // 光标随之下移，取完才在底部补空行。渲染是「回滚区+屏幕」一整列，取回 =
            // 总行数不变、画面纹丝不动；原来只在底部补空行，总行数变多，跟底滚动把
            // 顶上的命令行顶出视野（收起键盘后最上方命令行往上滑走，0.38 修）。
            // 备用屏（vim/TUI）不取：那边的内容由程序收到 SIGWINCH 后自己重画。
            var extra = nr - rowsCount
            if (!altActive) {
                while (extra > 0 && scrollback.isNotEmpty()) {
                    screen.add(0, scrollback.removeLast())
                    curRow++
                    extra--
                }
            }
            repeat(extra) { screen.add(MutableRow(nextRowId++)) }
        } else if (nr < rowsCount) {
            // 缩行（xterm 语义）：光标保持在新屏幕内——光标上方的顶部纯空白行直接丢
            // （光标行号跟着减，原来不减，之后的输出落到错位的行上）；光标上方多出
            // 的内容行滚进回滚区（主屏才进；备用屏的行丢弃，不污染主屏历史）；
            // 底部多余行去掉，不够补空白。滚进回滚区不是「截断」——原来顺手置了
            // truncated，快照顶上凭空多一行「…」，正好把首行命令行挤出一屏。
            while (screen.size > nr && curRow > 0 && screen.first().lastContentCol() == 0) {
                screen.removeAt(0)
                curRow--
            }
            val over = curRow - (nr - 1)
            if (over > 0) {
                repeat(over) {
                    if (screen.isEmpty()) return@repeat
                    val top = screen.removeAt(0)
                    if (!altActive) scrollback.add(top)
                }
                curRow -= over
            }
            while (screen.size > nr) screen.removeAt(screen.size - 1)
            while (screen.size < nr) screen.add(MutableRow(nextRowId++))
        }
        rowsCount = nr
        scrollTop = 0
        scrollBot = rowsCount - 1
        curRow = curRow.coerceIn(0, rowsCount - 1)
        curCol = curCol.coerceIn(0, cols - 1)
        // 换出侧 buffer 行数对齐新屏高（尾裁/补空，转屏进 vim 的边缘场景）
        for (buf in listOfNotNull(altRows, mainRows)) {
            while (buf.size > nr) buf.removeAt(buf.size - 1)
            while (buf.size < nr) buf.add(MutableRow(nextRowId++))
        }
        altCurR = altCurR.coerceIn(0, rowsCount - 1)
        mainCurR = mainCurR.coerceIn(0, rowsCount - 1)
        while (scrollback.size > maxLines) { scrollback.removeFirst(); truncated = true }
        pendingWrap = false
        snapshotCache = null
    }

    fun feed(text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (esc == 0 && !c.isLowSurrogate()) {
                val cp: Int
                if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                    cp = Character.toCodePoint(c, text[i + 1]); i++
                } else cp = c.code
                handleCodePoint(cp)
            } else handleEsc(c)
            i++
        }
        snapshotCache = null
    }

    /** 代理对并成 code point 交给显示路径；控制符/转义直接按完整码位判定（不截断高 16 位）。 */
    private fun handleCodePoint(cp: Int) {
        when {
            cp >= 0x20 && cp != 0x7F && cp !in 0xD800..0xDFFF -> print(cp)
            cp == '\n'.code -> linefeed()
            cp == '\r'.code -> { curCol = 0; pendingWrap = false }
            cp == '\b'.code -> {
                pendingWrap = false
                // VT100/xterm 语义：BS 严格只左移 1 列；readline/zsh 删宽字符会自行发两个 \b
                curCol = (curCol - 1).coerceAtLeast(0)
            }
            cp == '\t'.code -> {
                // VT100 语义：HT 仅跳至下一个 8 列制表位（不越界换行，不覆写已有文字）
                pendingWrap = false
                curCol = ((curCol / 8) + 1) * 8
                if (curCol >= cols) curCol = cols - 1
            }
            cp == 0x1B -> esc = 1
            else -> {} // BEL 等其余 C0 控制符不显示
        }
    }

    private fun handleEsc(c: Char) {
        when (esc) {
            1 -> when (c) { // ESC 后一字节定类型
                '[' -> { esc = 2; params.setLength(0) }
                ']', 'P', '_', '^', 'X' -> esc = 3 // OSC / DCS / APC / PM / SOS 吞到 BEL 或 ST
                '(', ')', '*', '+' -> esc = 5 // 三字节字符集指定（如 ESC ( B）：吞掉紧随的 1 字节
                // 两字符转义：光标存取 + 滚动（IND/NEL/RI），处理完即回文本态
                '7' -> { decSavedR = curRow; decSavedC = curCol; decSavedFg = fg; decSavedBg = bg
                    decSavedInv = inverse; decSavedUl = underline; decSavedBold = bold; decSavedFgIdx = fgIdx
                    esc = 0 }
                '8' -> { curRow = decSavedR.coerceIn(0, rowsCount - 1); curCol = decSavedC.coerceIn(0, cols - 1)
                    fg = decSavedFg; bg = decSavedBg; inverse = decSavedInv; underline = decSavedUl
                    bold = decSavedBold; fgIdx = decSavedFgIdx; pendingWrap = false; esc = 0 }
                'D' -> { linefeed(); esc = 0 } // IND：光标下移，区域底则区域内上滚
                'E' -> { curCol = 0; linefeed(); esc = 0 } // NEL = CR + IND
                'M' -> { reverseIndex(); esc = 0 } // RI：光标上移，区域顶则区域内下滚
                else -> esc = 0 // 其余两字符转义（如 ESC c 重置、ESC =/> 键盘模式），丢弃
            }
            2 -> if (c in '@'..'~') { // CSI 参数吃到 final byte
                val rawParams = params.toString()
                val hasPrivatePrefix = rawParams.isNotEmpty() && rawParams[0] in charArrayOf('?', '>', '<', '=', '!')
                if (c == 'h' || c == 'l') setMode(c == 'h') // DEC/ANSI 模式开关
                else if (hasPrivatePrefix) {
                    // 未识别的私有 CSI（如 kitty keyboard ESC[>1u、modifyOtherKeys ESC[>4;2m、DA2 ESC[>0c）静默忽略，
                    // 不误当成 SGR 重置或 RCP 恢复光标
                }
                else if (c == 'm') applySgr(rawParams)
                else if (c == 'K') when (csiParam(0)) { // EL 清行（VT100 口径：不移动光标）
                    0 -> cur.erase(curCol, cols)
                    1 -> cur.erase(0, curCol + 1)
                    else -> cur.clearAll()
                }
                else if (c == 'J') when (csiParam(0)) { // ED 按光标分区清屏
                    0 -> {
                        cur.erase(curCol, cols)
                        for (r in curRow + 1 until screen.size) screen[r].clearAll()
                    }
                    1 -> {
                        for (r in 0 until curRow) screen[r].clearAll()
                        cur.erase(0, curCol + 1)
                    }
                    3 -> { // ED 3：显式清空回滚历史
                        if (!altActive) { scrollback.clear(); truncated = false }
                    }
                    else -> { // ED 2：只清当前屏幕，保留 2000 行回滚历史（Ctrl+L 不再抹历史）
                        screen.clear(); repeat(rowsCount) { screen.add(MutableRow(nextRowId++)) }
                        curRow = 0
                    }
                }
                else if (c == 'A') curRow = (curRow - csiN()).coerceAtLeast(0) // CUU 上移
                else if (c == 'B') curRow = (curRow + csiN()).coerceAtMost(rowsCount - 1) // CUD 下移
                else if (c == 'H' || c == 'f') { // CUP/HVP 相对屏幕绝对定位（1 起算，越界收敛）
                    val ps = params.toString().split(';')
                    curRow = ((ps.getOrNull(0)?.toIntOrNull() ?: 1) - 1).coerceIn(0, rowsCount - 1)
                    curCol = ((ps.getOrNull(1)?.toIntOrNull() ?: 1) - 1).coerceIn(0, cols - 1)
                }
                else if (c == 'G') curCol = (csiParam(1) - 1).coerceIn(0, cols - 1) // CHA 行内绝对列
                else if (c == 'd') curRow = (csiParam(1) - 1).coerceIn(0, rowsCount - 1) // VPA 行绝对定位
                else if (c == '@') cur.insertBlanks(curCol, csiN(), cols) // ICH 插空位
                else if (c == 'P') cur.deleteCells(curCol, curCol + csiN()) // DCH 删字符左移
                else if (c == 'X') cur.erase(curCol, curCol + csiN()) // ECH 原地擦 N 格
                else if (c == 'C') curCol = (curCol + csiN()).coerceAtMost(cols - 1) // CUF 右移
                else if (c == 'D') curCol = (curCol - csiN()).coerceAtLeast(0) // CUB 左移
                else if (c == 'r') { // DECSTBM 滚动区域，1 起算；设好光标回 (0,0)
                    val ps = params.toString().split(';')
                    scrollTop = ((ps.getOrNull(0)?.toIntOrNull() ?: 1) - 1).coerceIn(0, rowsCount - 1)
                    scrollBot = ((ps.getOrNull(1)?.toIntOrNull() ?: rowsCount) - 1).coerceIn(scrollTop, rowsCount - 1)
                    curRow = 0; curCol = 0
                }
                else if (c == 'L') insertLines(csiN()) // IL：光标行到区域底插入空行
                else if (c == 'M') deleteLines(csiN()) // DL：光标行起删除，区域底补空
                else if (c == 'S') scrollUp(csiN()) // SU：区域内上滚
                else if (c == 'T') scrollDown(csiN()) // SD：区域内下滚
                else if (c == 's') { csiSavedR = curRow; csiSavedC = curCol } // SCP 存光标
                else if (c == 'u') { // RCP 取光标
                    curRow = csiSavedR.coerceIn(0, rowsCount - 1); curCol = csiSavedC.coerceIn(0, cols - 1)
                }
                // 光标被移动/清除类操作重定位后，挂起的右缘换行作废（SGR/h/l/私有序列不动光标除外）
                if (!hasPrivatePrefix && c != 'm' && c != 'h' && c != 'l') pendingWrap = false
                esc = 0
            } else params.append(c)
            3 -> when (c) { // OSC/DCS/APC 以 BEL 或 ST 结束
                '\u0007' -> esc = 0
                '\u001b' -> esc = 4
            }
            4 -> esc = 0 // ESC \ 收尾（OSC/DCS 的 ST），下一字节回文本
            5 -> esc = 0 // ESC ( B 等三字节字符集指定：吞掉末字节回到文本态
        }
    }

    private fun print(cp: Int) {
        if (pendingWrap) autoWrapLine() // deferred wrap：最右列写满后再印先换行
        val w = charWidth(cp)
        if (w == 0) { // 组合字符并进前格
            val r = cur
            if (curCol > 0) {
                val prev = r.cellAt(curCol - 1)
                if (prev != null) { prev.text += String(Character.toChars(cp)); r.frozen = null; return }
                // 前面是宽字符占位格：并进更前的主体格
                val base = r.cellAt(curCol - 2)
                if (base != null && base.w == 2) { base.text += String(Character.toChars(cp)); r.frozen = null; return }
            }
            return
        }
        if (w == 2 && curCol == cols - 1) autoWrapLine() // 最右列放不下宽字符：先换行
        cur.putAt(curCol, Cell(String(Character.toChars(cp)), w, fg, bg, inverse, underline))
        pendingWrap = curCol + w >= cols
        curCol = (curCol + w).coerceAtMost(cols - 1)
    }

    /** 自动折行：新行标记为软换行续行（Termux lineWrap），复制时据此不插换行符。 */
    private fun autoWrapLine() {
        linefeed()
        curCol = 0
        cur.wrappedFromPrev = true
    }

    /** LF/IND：区域底则区域内上滚；区域外正常下移，屏底不动。
     *  硬换行进入的新行解除软换行标记（autoWrapLine 随后会显式置回 true）。 */
    private fun linefeed() {
        if (curRow == scrollBot) scrollUp(1)
        else if (curRow < rowsCount - 1) curRow++
        cur.wrappedFromPrev = false
        cur.frozen = null
        pendingWrap = false
    }

    /** RI 反向换行：区域顶则区域内下滚，否则上移。 */
    private fun reverseIndex() {
        if (curRow == scrollTop) scrollDown(1)
        else if (curRow > 0) curRow--
        pendingWrap = false
    }

    /** 滚动区域整体上滚 [n] 行：顶行出区域（主屏且区域顶=屏首才进回滚区），区域底补空行。 */
    private fun scrollUp(n: Int) {
        val top = scrollTop; val bot = scrollBot
        repeat(n.coerceAtLeast(1)) {
            if (bot >= screen.size) return@repeat
            val gone = screen.removeAt(top)
            if (!altActive && top == 0) { // 备用屏滚动不污染主屏历史（vim 翻页）
                scrollback.add(gone)
                if (scrollback.size > maxLines) { scrollback.removeFirst(); truncated = true }
            }
            screen.add(bot, MutableRow(nextRowId++))
        }
    }

    /** 滚动区域整体下滚 [n] 行：底行丢弃，区域顶补空行（不进回滚区）。 */
    private fun scrollDown(n: Int) {
        val top = scrollTop; val bot = scrollBot
        repeat(n.coerceAtLeast(1)) {
            if (bot >= screen.size) return@repeat
            screen.removeAt(bot)
            screen.add(top, MutableRow(nextRowId++))
        }
    }

    /** IL：光标行（须在区域内）到区域底插入 [n] 个空行，区域底 n 行被挤出。 */
    private fun insertLines(n: Int) {
        if (curRow < scrollTop || curRow > scrollBot) return
        repeat(minOf(n, scrollBot - curRow + 1)) {
            screen.removeAt(scrollBot)
            screen.add(curRow, MutableRow(nextRowId++))
        }
    }

    /** DL：光标行起删除 [n] 行，区域底补空行。 */
    private fun deleteLines(n: Int) {
        if (curRow < scrollTop || curRow > scrollBot) return
        repeat(minOf(n, scrollBot - curRow + 1)) {
            screen.removeAt(curRow)
            screen.add(scrollBot, MutableRow(nextRowId++))
        }
    }

    /** DEC/ANSI 模式开关：逐个处理 ?25 光标、?1 应用光标键、
     *  ?2004 括号粘贴、?47/?1047/?1049 备用屏；未识别的（鼠标/焦点等）静默忽略。 */
    private fun setMode(on: Boolean) {
        val p = params.toString()
        if (!p.startsWith("?")) return // ANSI 模式（如 4 插入模式）暂不处理
        for (item in p.substring(1).split(';')) {
            when (item) {
                "25" -> showCursor = on
                "1" -> appCursorKeys = on
                "2004" -> bracketedPasteOn = on
                "47" -> setAltScreen(on, clearAlt = false)
                "1047" -> setAltScreen(on, clearAlt = true)
                "1049" -> setAltScreen(on, clearAlt = on)
            }
        }
    }

    /** 备用屏切换（xterm 47/1047/1049 口径）：主/备各自持行集合与光标；
     *  [clearAlt] 进（1049）/出（1047/1049）时丢弃备用屏旧内容。 */
    private fun setAltScreen(on: Boolean, clearAlt: Boolean) {
        if (on && !altActive) {
            mainRows = ArrayList(screen); mainCurR = curRow; mainCurC = curCol
            screen.clear()
            if (clearAlt || altRows == null) { // 全新备用屏：空白 + 光标回原点
                repeat(rowsCount) { screen.add(MutableRow(nextRowId++)) }
                altCurR = 0; altCurC = 0
                curRow = 0; curCol = 0
            } else { // 47 语义：备用屏保留旧内容与光标
                screen.addAll(altRows!!)
                while (screen.size < rowsCount) screen.add(MutableRow(nextRowId++))
                curRow = altCurR.coerceIn(0, rowsCount - 1); curCol = altCurC.coerceIn(0, cols - 1)
            }
            scrollTop = 0; scrollBot = rowsCount - 1; pendingWrap = false
            altActive = true
        } else if (!on && altActive) {
            altRows = if (clearAlt) null else ArrayList(screen)
            if (!clearAlt) { altCurR = curRow; altCurC = curCol }
            screen.clear()
            screen.addAll(mainRows ?: emptyList())
            while (screen.size < rowsCount) screen.add(MutableRow(nextRowId++))
            while (screen.size > rowsCount) screen.removeAt(screen.size - 1)
            curRow = mainCurR.coerceIn(0, rowsCount - 1); curCol = mainCurC.coerceIn(0, cols - 1)
            scrollTop = 0; scrollBot = rowsCount - 1; pendingWrap = false
            altActive = false
        }
    }

    /** 当前渲染快照：主屏 = 回滚区 + 屏幕；备用屏（vim/less/htop）只显示屏幕不拼主屏回滚区。 */
    fun snapshot(): List<TermRow> {
        snapshotCache?.let { return it }
        val out = ArrayList<TermRow>((if (altActive) 0 else scrollback.size) + screen.size + 1)
        if (!altActive) {
            if (truncated) out.add(TRUNCATED)
            for (r in scrollback) out.add(r.freeze())
        }
        for ((i, r) in screen.withIndex()) {
            val frozen = r.freeze()
            out.add(if (i == curRow && showCursor) frozen.copy(cursorCol = curCol) else frozen)
        }
        return out.also { snapshotCache = it }
    }

    private val cur: MutableRow get() = screen[curRow]

    // ---- 观察口：宿主要跟的模式状态 + 单测断言 ----
    /** 是否在备用屏（vim/nano/less 全屏程序）。 */
    val isAltActive: Boolean get() = altActive
    /** DECCKM ?1：键盘方向键应发 ESC O A 式序列。 */
    val appCursor: Boolean get() = appCursorKeys
    /** ?2004：粘贴应包 ESC[200~/…/ESC[201~。 */
    val bracketedPaste: Boolean get() = bracketedPasteOn
    /** 光标 (row, col)，测试与宿主排查用。 */
    fun cursorPos(): Pair<Int, Int> = curRow to curCol
    /** 滚动区域 (top, bot)（0 起算含端点）。 */
    fun margins(): Pair<Int, Int> = scrollTop to scrollBot
    /** 屏幕第 [row] 行的纯文本（不含滚动历史），测试断言用。 */
    fun screenText(row: Int): String =
        screen.getOrNull(row)?.freeze()?.spans?.joinToString("") { it.text } ?: ""

    private fun csiN() = params.toString().toIntOrNull()?.coerceAtLeast(1) ?: 1
    private fun csiParam(def: Int) = params.toString().toIntOrNull() ?: def

    // ---- MutableRow 单元格操作（作为 AnsiTerm 内部类写在这，直接用 padTo 等私有法） ----

    private fun MutableRow.cellAt(col: Int): Cell? = cells.getOrNull(col)

    private fun MutableRow.putAt(col: Int, cell: Cell) {
        frozen = null
        padTo(col)
        cells[col] = cell
        if (cell.w == 2 && col + 1 < cells.size) cells[col + 1] = null // 占位格
    }

    private fun MutableRow.clearAll() {
        frozen = null
        cells.clear()
        wrappedFromPrev = false // 清空后的行不再算上一行的软换行续行
    }

    /** 清 [from, to) 列区间为空白（不缩表：尾空白渲染与不存在同观感）。 */
    private fun MutableRow.erase(from: Int, to: Int) {
        frozen = null
        val hi = minOf(to, cells.size)
        for (i in from.coerceAtLeast(0) until hi) cells[i] = null
        if (from <= 0 && to >= cols) wrappedFromPrev = false // 整行擦除同样解除软换行
    }

    /** [at] 列处插入 [n] 个空位（ICH）：后面右移，行尾挤出。 */
    private fun MutableRow.insertBlanks(at: Int, n: Int, width: Int) {
        frozen = null
        padTo(width - 1)
        repeat(n) {
            cells.add(at, null)
            cells.removeAt(cells.size - 1)
        }
    }

    /** 删除 [from, to) 列区间的单元格：后面左移、行尾补空白。 */
    private fun MutableRow.deleteCells(from: Int, to: Int) {
        frozen = null
        padTo(cols - 1)
        val hi = to.coerceAtMost(cells.size)
        repeat((hi - from).coerceAtLeast(0)) {
            cells.removeAt(from.coerceAtMost(cells.size - 1))
            cells.add(null)
        }
    }

    /** 简化 wcwidth：与 TermText 共用一份，避免渲染与复制对宽字符的列宽判断分叉。 */
    private fun charWidth(cp: Int): Int = TermText.charWidth(cp)

    private fun applySgr(raw: String) {
        val parts = raw.replace(':', ';').split(';')
        var i = 0
        while (i < parts.size) {
            val n = parts[i].toIntOrNull() ?: 0 // "ESC[m" 空参数按 0
            when {
                n == 0 -> { fg = null; bg = null; fgIdx = -1; bold = false; inverse = false; underline = false }
                n == 1 -> { bold = true; if (fgIdx in 0..7) fg = BRIGHT[fgIdx] }
                n == 2 || n == 22 -> { bold = false; if (fgIdx in 0..7) fg = BASIC[fgIdx] }
                n == 4 -> underline = true
                n == 7 -> inverse = true
                n == 24 -> underline = false
                n == 27 -> inverse = false
                n == 39 -> { fg = null; fgIdx = -1 }
                n == 49 -> bg = null
                n in 30..37 -> { fgIdx = n - 30; fg = if (bold) BRIGHT[fgIdx] else BASIC[fgIdx] }
                n in 90..97 -> { fg = BRIGHT[n - 90]; fgIdx = -1 }
                n in 40..47 -> bg = BASIC[n - 40]
                n in 100..107 -> bg = BRIGHT[n - 100]
                (n == 38 || n == 48) && i + 1 < parts.size -> when (parts[i + 1].toIntOrNull()) {
                    5 -> { val c = parts.getOrNull(i + 2)?.toIntOrNull(); if (c != null) {
                        if (n == 38) { fg = color256(c); fgIdx = -1 } else bg = color256(c)
                    }; i += 2 }
                    2 -> { val r = parts.getOrNull(i + 2)?.toIntOrNull(); val g = parts.getOrNull(i + 3)?.toIntOrNull();
                        val b = parts.getOrNull(i + 4)?.toIntOrNull();
                        if (r != null && g != null && b != null) {
                            val argb = 0xFF000000.toInt() or (r.coerceIn(0, 255) shl 16) or
                                (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
                            if (n == 38) { fg = argb; fgIdx = -1 } else bg = argb
                        }; i += 4 }
                    else -> {}
                }
                else -> {} // 3/4/7 等修饰忽略
            }
            i++
        }
    }

    private fun color256(n: Int): Int = when (n) {
        in 0..7 -> BASIC[n]
        in 8..15 -> BRIGHT[n - 8]
        in 16..231 -> {
            val c = n - 16
            0xFF000000.toInt() or (CUBE[(c / 36) % 6] shl 16) or (CUBE[(c / 6) % 6] shl 8) or CUBE[c % 6]
        }
        in 232..255 -> { val v = 8 + (n - 232) * 10; 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v }
        else -> 0xFFF0F0F0.toInt()
    }

    companion object {
        private val TRUNCATED = TermRow(0, listOf(TermSpan("…", 0xFF6E7A8C.toInt(), null)))
        // xterm 经典 16 色，黑底终端观感与 Termux 默认接近
        private val BASIC = intArrayOf(
            0xFF000000.toInt(), 0xFFCD0000.toInt(), 0xFF00CD00.toInt(), 0xFFCDCD00.toInt(),
            0xFF4E88FF.toInt(), 0xFFCD00CD.toInt(), 0xFF00CDCD.toInt(), 0xFFE5E5E5.toInt())
        private val BRIGHT = intArrayOf(
            0xFF7F7F7F.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFFFFFF00.toInt(),
            0xFF5C5CFF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFFFF.toInt())
        private val CUBE = intArrayOf(0, 95, 135, 175, 215, 255)
    }
}
