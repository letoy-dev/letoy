package com.letoy.agent.android.terminal.engine

/**
 * 终端纯文本提取与列/字形映射（Termux TerminalBuffer.getSelectedText 口径）：
 *
 * - 选区以「行 id + 显示列」表示——中文/emoji 占 2 列，按显示列切与 Canvas 单元格网格 100% 同源；
 * - 软换行（[TermRow.wrappedFromPrev]）不插 '\n'，硬换行才分行，折成多行的 URL 复制出来仍是完整一行；
 * - 每行只裁非续行处的行尾填充空格，绝不篡改用户选中的其他字符（所见即所得）；
 * - 长按选词沿 [TermRow.wrappedFromPrev] 跨软换行连续扩选；
 * - 列号落在宽字符中间时向字符边界收敛（同 Termux getValidCurX）。
 *
 * 不依赖 Android，可直接跑 JVM 自测（TermTextSelfTest）。
 */
object TermText {

    data class Glyph(val startChar: Int, val endChar: Int, val startCol: Int, val endCol: Int)

    /** 跨软换行选词结果（含行 id 与左右列边界 [startCol, endCol)）。 */
    data class WordRange(val startId: Long, val startCol: Int, val endId: Long, val endCol: Int)

    private val UrlRegex = Regex("https?://\\S+")
    private val UrlTail = charArrayOf('.', ',', ';', ':', ')', ']', '}', '>', '"', '\'', '。', '，', '；', '：', '、')

    /** 行的完整文本（span 已按列铺好空格，行尾无填充空白）。 */
    fun rowText(row: TermRow): String = buildString {
        for (s in row.spans) append(s.text)
    }

    /** 行内容占的显示列宽（最后字形的右边界）。 */
    fun displayWidth(row: TermRow): Int {
        var w = 0
        for (s in row.spans) w = maxOf(w, s.endCol)
        return w
    }

    /** 把显示列 [col] 换成整行 [rowText] 的字符下标。
     *  [endBoundary]=true 取「列 col 之前」的右边界，false 取覆盖该列的字符起点。 */
    fun colToChar(row: TermRow, col: Int, endBoundary: Boolean): Int {
        val len = rowText(row).length
        if (col <= 0) return 0
        for (g in glyphs(row)) {
            if (endBoundary) {
                if (g.startCol >= col) return g.startChar
            } else {
                if (col < g.endCol) return g.startChar
            }
        }
        return len
    }

    /** 字符下标左边界对应的显示列（index==文本长度时返回行宽）——
     *  用于「词尾」这种不含当前字符的右开区间。 */
    fun charBoundaryCol(row: TermRow, charIndex: Int): Int {
        if (charIndex <= 0) return 0
        for (g in glyphs(row)) {
            if (charIndex < g.endChar) return g.startCol
        }
        return displayWidth(row)
    }

    /** 字符下标换成显示列；[end]=true 取该字符右边界。 */
    fun charToCol(row: TermRow, charIndex: Int, end: Boolean = false): Int {
        if (charIndex <= 0) return 0
        for (g in glyphs(row)) {
            if (charIndex < g.endChar) return if (end) g.endCol else g.startCol
        }
        return displayWidth(row)
    }

    /** 列号落在宽字符中间时向字形边界收敛（[forEnd]=true 向右收，false 向左收）。 */
    fun snapCol(row: TermRow, col: Int, forEnd: Boolean): Int {
        val maxCol = displayWidth(row)
        val c = col.coerceIn(0, maxCol)
        for (g in glyphs(row)) {
            if (c > g.startCol && c < g.endCol) {
                return if (forEnd) g.endCol else g.startCol
            }
        }
        return c
    }

    /** 单行内长按选词：向左右扩到空白为止；按在空白上返回空选区 [col, col)。 */
    fun wordAt(row: TermRow, col: Int): Pair<Int, Int> {
        val text = rowText(row)
        val maxCol = displayWidth(row)
        val clamped = col.coerceIn(0, maxCol)
        if (text.isEmpty() || clamped >= maxCol) return clamped to clamped
        var i = colToChar(row, clamped, false).coerceIn(0, text.length - 1)
        if (i > 0 && Character.isLowSurrogate(text[i]) && Character.isHighSurrogate(text[i - 1])) i--
        if (text[i].isWhitespace()) return clamped to clamped
        var a = i
        var b = i + 1
        while (a > 0 && !text[a - 1].isWhitespace()) a--
        while (b < text.length && !text[b].isWhitespace()) b++
        return charToCol(row, a, false) to charBoundaryCol(row, b)
    }

    /**
     * Termux 级跨软换行选词：从 (rowIdx, col) 向左右扩选非空白字符，
     * 触及行首且本行 [TermRow.wrappedFromPrev] 为 true 时继续向逻辑上一行末尾扩；
     * 触及行尾且下一行 [TermRow.wrappedFromPrev] 为 true 时继续向逻辑下一行行首扩。
     * 按在空白上返回空选区（同一点），以便空白处长按呼出「粘贴 / 全选」菜单。
     */
    fun wordAtWrapped(rows: List<TermRow>, rowIdx: Int, col: Int): WordRange? {
        val row = rows.getOrNull(rowIdx) ?: return null
        if (row.id == 0L) return null
        val (a0, b0) = wordAt(row, col)
        if (a0 == b0) return WordRange(row.id, a0, row.id, b0)

        // 向左跨软换行扩选
        var sIdx = rowIdx
        var sCol = a0
        while (sCol == 0 && rows[sIdx].wrappedFromPrev && sIdx > 0) {
            val prev = rows[sIdx - 1]
            if (prev.id == 0L) break
            val prevText = rowText(prev)
            if (prevText.isEmpty() || prevText.last().isWhitespace()) break
            var a = prevText.length - 1
            while (a > 0 && !prevText[a - 1].isWhitespace()) a--
            sIdx--
            sCol = charToCol(prev, a, false)
        }

        // 向右跨软换行扩选
        var eIdx = rowIdx
        var eCol = b0
        while (eCol >= displayWidth(rows[eIdx]) && eIdx + 1 < rows.size && rows[eIdx + 1].wrappedFromPrev) {
            val next = rows[eIdx + 1]
            if (next.id == 0L) break
            val nextText = rowText(next)
            if (nextText.isEmpty() || nextText.first().isWhitespace()) break
            var b = 0
            while (b < nextText.length && !nextText[b].isWhitespace()) b++
            eIdx++
            eCol = charBoundaryCol(next, b)
        }

        return WordRange(rows[sIdx].id, sCol, rows[eIdx].id, eCol)
    }

    /**
     * 取选区文本。[startId]/[endId] 为 [TermRow.id]（快照间稳定，输出滚动不会把选区
     * 挪到别的行）；两个 id 的先后按当前 rows 顺序归一。找不到行返回空串。
     */
    fun selectedText(rows: List<TermRow>, startId: Long, startCol: Int, endId: Long, endCol: Int): String {
        var si = rows.indexOfFirst { it.id == startId }
        var ei = rows.indexOfFirst { it.id == endId }
        if (si < 0 || ei < 0) return ""
        var sc = startCol
        var ec = endCol
        if (si > ei || (si == ei && sc > ec)) {
            val tmpRow = si; si = ei; ei = tmpRow
            val tmpCol = sc; sc = ec; ec = tmpCol
        }
        val sb = StringBuilder()
        for (i in si..ei) {
            val row = rows[i]
            if (row.id == 0L) continue // 截断提示行
            val text = rowText(row)
            val x1 = if (i == si) sc.coerceAtLeast(0) else 0
            val x2 = if (i == ei) ec else Int.MAX_VALUE
            val a = colToChar(row, x1, endBoundary = false).coerceIn(0, text.length)
            val b = colToChar(row, x2, endBoundary = true).coerceIn(a, text.length)
            var part = text.substring(a, b)
            val joinsNext = i < ei && rows[i + 1].wrappedFromPrev
            // Termux：只有「本行折到下一行且选区覆盖到行尾」才保留尾部空格，
            // 其余行尾空格是终端填充，不是用户选的内容。
            if (!(joinsNext && x2 >= displayWidth(row))) part = part.trimEnd(' ')
            sb.append(part)
            if (i < ei && !joinsNext) sb.append('\n')
        }
        return sb.toString()
    }

    /** 仅当选区本身 trim 后就是单个 URL 时返回清洗尾部标点后的 URL，供「打开链接」按钮使用。 */
    fun extractSingleUrl(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || !UrlRegex.matches(t)) return null
        return t.trimEnd(*UrlTail).takeIf { it.isNotEmpty() }
    }

    /** 整个终端缓冲（回滚区 + 屏幕）的文本，用于「全选」。 */
    fun allText(rows: List<TermRow>): String {
        val list = rows.filter { it.id != 0L }
        if (list.isEmpty()) return ""
        return selectedText(list, list.first().id, 0, list.last().id, Int.MAX_VALUE).trim()
    }

    /** 与 AnsiTerm 共用的简化 wcwidth：CJK/全角/常用 emoji=2，组合附加符号/ZWJ/肤色修饰符=0。 */
    fun charWidth(cp: Int): Int = when {
        cp in 0x300..0x36F || cp in 0x483..0x489 || cp in 0x591..0x5BD ||
            cp in 0x200B..0x200F || cp == 0x200D ||
            cp in 0x20D0..0x20FF || cp in 0xFE00..0xFE0F || cp in 0xFE20..0xFE2F ||
            cp in 0x1AB0..0x1AFF || cp in 0x1DC0..0x1DFF || cp in 0xFE10..0xFE19 ||
            cp in 0x1F3FB..0x1F3FF -> 0
        cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF ||
            cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF ||
            cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE6F ||
            cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 ||
            cp in 0x1F300..0x1F64F || cp in 0x1F680..0x1F6FF ||
            cp in 0x1F900..0x1F9FF || cp in 0x1FA70..0x1FAFF ||
            cp in 0x20000..0x3FFFD ||
            cp == 0x231A || cp == 0x231B || cp == 0x23F0 || cp == 0x23F3 ||
            cp == 0x26A1 || cp == 0x2705 || cp == 0x2728 || cp == 0x274C ||
            cp == 0x274E || cp == 0x2757 || cp == 0x2B50 || cp == 0x2B55 -> 2
        else -> 1
    }

    /** 把一行拆成「字形」：基础字符 + 其后的组合符算一个字形，字符下标为整行 [rowText] 偏移。 */
    fun glyphs(row: TermRow): List<Glyph> {
        val out = ArrayList<Glyph>(64)
        var charOffset = 0
        for (span in row.spans) {
            val t = span.text
            var i = 0
            var col = span.col
            while (i < t.length) {
                val startChar = charOffset + i
                val startCol = col
                var cp = t.codePointAt(i)
                i += Character.charCount(cp)
                val w = charWidth(cp)
                if (w > 0) col += w
                // 组合附加符号并入前一个字形（宽 0，不单独成为边界）
                while (i < t.length) {
                    cp = t.codePointAt(i)
                    if (charWidth(cp) != 0) break
                    i += Character.charCount(cp)
                }
                out.add(Glyph(startChar, charOffset + i, startCol, col))
            }
            charOffset += t.length
        }
        return out
    }
}
