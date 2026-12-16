package com.letoy.agent.android.terminal.engine

/**
 * TermText 选区提取自测（Termux TerminalBuffer.getSelectedText 口径）。
 * 零依赖：`main` 全量跑，断言失败抛异常。
 */
object TermTextSelfTest {
    private var passed = 0

    private fun eq(name: String, expect: Any?, actual: Any?) {
        if (expect != actual) throw IllegalStateException("$name: expect=<$expect> actual=<$actual>")
        passed++
    }

    /** 单 span 行：列宽按 TermText.charWidth 累加，和渲染同源。 */
    private fun row(id: Long, text: String, wrapped: Boolean = false): TermRow {
        var col = 0
        for (cp in text.codePoints()) col += TermText.charWidth(cp)
        return TermRow(id, listOf(TermSpan(text, null, null, 0, col)), wrappedFromPrev = wrapped)
    }

    /** 多 span 行（模拟 ANSI 彩色提示符/高亮输出），验证 charOffset 不归零。 */
    private fun multiSpanRow(id: Long, vararg parts: String, wrapped: Boolean = false): TermRow {
        val spans = ArrayList<TermSpan>(parts.size)
        var col = 0
        for ((idx, text) in parts.withIndex()) {
            val start = col
            for (cp in text.codePoints()) col += TermText.charWidth(cp)
            spans.add(TermSpan(text, fg = 0xFF00FF00.toInt() + idx, bg = null, col = start, endCol = col))
        }
        return TermRow(id, spans, wrappedFromPrev = wrapped)
    }

    private fun basic() {
        val rows = listOf(row(1, "abc   "), row(2, "def"))
        eq("basic", "abc\ndef", TermText.selectedText(rows, 1, 0, 2, 3))
        eq("mid", "bc", TermText.selectedText(rows, 1, 1, 1, 3))
        eq("trim", "abc", TermText.selectedText(rows, 1, 0, 1, 6))
        eq("empty", "", TermText.selectedText(rows, 1, 2, 1, 2))
    }

    private fun multiSpan() {
        // root@host:~ $ echo 中文ok
        val r = multiSpanRow(1, "root@host", ":", "~", "$ ", "echo ", "中文", "ok")
        // 列：root@host(0..9) :(9..10) ~(10..11) "$ "(11..13) "echo "(13..18) "中文"(18..22) "ok"(22..24)
        eq("multi-span-mid", "echo 中文", TermText.selectedText(listOf(r), 1, 13, 1, 22))
        eq("multi-span-tail", "文ok", TermText.selectedText(listOf(r), 1, 20, 1, 24))
        eq("multi-span-word-cmd", 13 to 17, TermText.wordAt(r, 15))
        eq("multi-span-word-cjk", 18 to 24, TermText.wordAt(r, 20))
        // 反向选区（终点在前、起点在后）自动归一
        eq("multi-span-reverse", "echo 中文", TermText.selectedText(listOf(r), 1, 22, 1, 13))
    }

    private fun wrapped() {
        val rows = listOf(
            row(10, "https://example.com/very", false),
            row(11, "/long?q=1&x=2", true),
            row(12, "$ done", false))
        eq("wrapped-url", "https://example.com/very/long?q=1&x=2",
            TermText.selectedText(rows, 10, 0, 11, 13))
        eq("hard", "https://example.com/very/long?q=1&x=2\n$ done",
            TermText.selectedText(rows, 10, 0, 12, 6))
        val padded = listOf(row(20, "abc  ", false), row(21, "def", true))
        eq("wrapped-keep-tail", "abc  def", TermText.selectedText(padded, 20, 0, 21, 3))
    }

    private fun wrappedWord() {
        val rows = listOf(
            multiSpanRow(1, "open ", "https://example.com/aaa"),
            multiSpanRow(2, "/bbb/ccc", wrapped = true),
            multiSpanRow(3, "/ddd rest", wrapped = true),
            row(4, "nextline", wrapped = false),
        )
        // 长按第 2 行折行链接中间，自动跨第 1~3 行选中完整 URL
        val w = TermText.wordAtWrapped(rows, 1, 3)!!
        eq("wrap-word-start-id", 1L, w.startId)
        eq("wrap-word-start-col", 5, w.startCol)
        eq("wrap-word-end-id", 3L, w.endId)
        eq("wrap-word-end-col", 4, w.endCol)
        eq("wrap-word-text", "https://example.com/aaa/bbb/ccc/ddd",
            TermText.selectedText(rows, w.startId, w.startCol, w.endId, w.endCol))
        // 按在空白上返回空选区
        val sp = TermText.wordAtWrapped(rows, 0, 4)!!
        eq("wrap-word-space", 4 to 4, sp.startCol to sp.endCol)
    }

    private fun wideChars() {
        val rows = listOf(row(1, "中文abc"))
        eq("cjk", "文a", TermText.selectedText(rows, 1, 2, 1, 5))
        eq("cjk-mid-start", "文a", TermText.selectedText(rows, 1, 3, 1, 5))
        eq("cjk-mid-end", "中", TermText.selectedText(rows, 1, 0, 1, 1))
        eq("cjk-word", 0 to 7, TermText.wordAt(rows[0], 1))
        eq("snap-start", 0, TermText.snapCol(rows[0], 1, forEnd = false))
        eq("snap-end", 2, TermText.snapCol(rows[0], 1, forEnd = true))
    }

    private fun words() {
        val r = row(1, "echo hello world")
        eq("word-mid", 5 to 10, TermText.wordAt(r, 7))
        eq("word-start", 5 to 10, TermText.wordAt(r, 5))
        eq("word-end", 5 to 10, TermText.wordAt(r, 9))
        eq("word-space", 4 to 4, TermText.wordAt(r, 4))
        val cjk = row(2, "中文 abc")
        eq("word-cjk", 0 to 4, TermText.wordAt(cjk, 0))
        eq("word-cjk2", 0 to 4, TermText.wordAt(cjk, 3))
    }

    private fun urls() {
        eq("url-single", "https://a.b/c?x=1", TermText.extractSingleUrl("  https://a.b/c?x=1. "))
        eq("url-mixed", null, TermText.extractSingleUrl("curl https://a.b/c"))
        eq("url-plain", null, TermText.extractSingleUrl("hello world"))
    }

    private fun all() {
        val rows = listOf(row(0, "…"), row(1, "a"), row(2, "b"), row(3, ""))
        eq("all", "a\nb", TermText.allText(rows))
        eq("missing", "", TermText.selectedText(rows, 99, 0, 100, 0))
    }

    fun runAll(): String {
        basic(); multiSpan(); wrapped(); wrappedWord(); wideChars(); words(); urls(); all()
        return "TermTextSelfTest: $passed checks passed"
    }

    @JvmStatic
    fun main(args: Array<String>) = println(runAll())
}
