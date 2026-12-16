package com.letoy.agent.android.terminal.engine

/**
 * AnsiTerm 新序列自测。零依赖（无 JUnit）：断言失败抛异常，
 * `main` 全量跑并打印结果。本地可用 :app:compileDebugUnitTestKotlin 编译，
 * 再以单测 classpath 手动运行 AnsiTermSelfTest；或临时接 runner 调 runAll()。
 */
object AnsiTermSelfTest {
    private const val ESC = "\u001b"
    private var passed = 0

    private fun eq(name: String, expect: Any?, actual: Any?) {
        if (expect != actual) throw IllegalStateException("$name: expect=$expect actual=$actual")
        passed++
    }

    private fun term(rows: Int = 5, cols: Int = 20): AnsiTerm =
        AnsiTerm().apply { resize(cols, rows) }

    private fun decstbm() {
        val t = term()
        t.feed("L0\r\nL1\r\nL2\r\nL3\r\nL4") // 5 行各写标记，光标停在行 4
        t.feed("${ESC}[2;4r") // DECSTBM 区域 1..3（0 起算），光标回 (0,0)
        eq("decstbm-margins", 1 to 3, t.margins())
        eq("decstbm-home", 0 to 0, t.cursorPos())
        t.feed("${ESC}[4;1H\n") // 光标到区域底再 LF → 区域内上滚 1 行
        eq("decstbm-scroll", "L2", t.screenText(1))
        eq("decstbm-blank", "", t.screenText(3))
        eq("decstbm-outside", "L4", t.screenText(4)) // 区域外的行 4 不动
    }

    private fun ilDl() {
        val t = term()
        t.feed("L0\r\nL1\r\nL2\r\nL3\r\nL4")
        t.feed("${ESC}[2;4r${ESC}[2;1H${ESC}[2L") // 光标行 1（区域内）插 2 空行
        eq("il-1", "", t.screenText(1))
        eq("il-2", "", t.screenText(2))
        eq("il-push", "L1", t.screenText(3))
        eq("il-tail", "L4", t.screenText(4))
        t.feed("${ESC}[2M") // 再从行 1 删 2 行：[L0,L1,空,空,L4]
        eq("dl-1", "L1", t.screenText(1))
        eq("dl-2", "", t.screenText(2))
        eq("dl-tail", "L4", t.screenText(4))
    }

    private fun suSd() {
        val t = term()
        t.feed("L0\r\nL1\r\nL2\r\nL3\r\nL4")
        t.feed("${ESC}[2;4r${ESC}[2S") // 区域 1..3 上滚 2
        eq("su", "L3", t.screenText(1))
        eq("su-tail", "L4", t.screenText(4))
        t.feed("${ESC}[1T") // 下滚 1：区域顶插空行
        eq("sd", "", t.screenText(1))
        eq("sd-2", "L3", t.screenText(2))
    }

    private fun riInd() {
        val t = term()
        t.feed("L0\r\nL1\r\nL2\r\nL3\r\nL4")
        t.feed("${ESC}[2;4r${ESC}[2;1H${ESC}M") // 光标在区域顶，RI → 区域内下滚
        eq("ri", "", t.screenText(1))
        eq("ri-2", "L1", t.screenText(2))
        t.feed("${ESC}D") // IND：区域内正常下移
        eq("ind-row", 2, t.cursorPos().first)
        t.feed("X${ESC}E") // NEL = CR + IND
        eq("nel", 3 to 0, t.cursorPos())
    }

    private fun altScreen() {
        val t = term()
        t.feed("main1\r\nmain2") // 光标 (1,5)
        t.feed("${ESC}[?1049h")
        eq("alt-on", true, t.isAltActive)
        eq("alt-cleared", "", t.screenText(0)) // 1049 进侧给全新备用屏
        t.feed("ALT")
        eq("alt-text", "ALT", t.screenText(0))
        t.feed("${ESC}[?1049l")
        eq("alt-off", false, t.isAltActive)
        eq("alt-restore", "main1", t.screenText(0))
        eq("alt-restore2", "main2", t.screenText(1))
        eq("alt-cursor", 1 to 5, t.cursorPos()) // 主屏光标按进入时保存恢复
    }

    private fun alt47Keeps() { // ?47 与 1049 独立验证：出侧保留备用屏，再进恢复
        val t = term()
        t.feed("${ESC}[?47h")
        t.feed("A47")
        t.feed("${ESC}[?47l")
        eq("alt47-main-blank", "", t.screenText(0)) // 主屏还是空白
        t.feed("${ESC}[?47h")
        eq("alt47-keep", "A47", t.screenText(0)) // 备用屏内容保留
        t.feed("${ESC}[?47l")
        eq("alt47-back-blank", "", t.screenText(0))
    }

    private fun altKeepsScrollback() {
        val t = term(rows = 4) // AnsiTerm 最小 4 行
        t.feed("s1\r\ns2\r\ns3\r\ns4\r\ns5") // 4 行屏：s1 进回滚区，屏上 [s2,s3,s4,s5]
        val before = t.snapshot().size
        t.feed("${ESC}[?1049h${ESC}[2J") // 备用屏上整屏清
        t.feed("${ESC}[?1049l")
        eq("alt-ed2-scrollback", before, t.snapshot().size) // 回滚区不受备用屏清屏影响
        eq("alt-ed2-row", "s5", t.screenText(3))
    }

    private fun cursorSave() {
        val t = term()
        t.feed("${ESC}[2;3H${ESC}7${ESC}[5;5H${ESC}8")
        eq("decsc", 1 to 2, t.cursorPos())
        t.feed("${ESC}[1;1H${ESC}[s${ESC}[4;4H${ESC}[u")
        eq("scp", 0 to 0, t.cursorPos())
    }

    private fun sgrFlags() {
        val t = term()
        t.feed("${ESC}[4;7mX${ESC}[0mY")
        val spans = t.snapshot()[0].spans // 本例无回滚区，下标 0 即屏幕首行
        val inv = spans.first { it.text == "X" }
        val plain = spans.first { it.text == "Y" }
        eq("sgr-inv", true, inv.inverse)
        eq("sgr-ul", true, inv.underline)
        eq("sgr-reset-inv", false, plain.inverse)
        eq("sgr-reset-ul", false, plain.underline)
        t.feed("\r\n${ESC}[7m${ESC}[4m${ESC}[27m${ESC}[24mZ") // 单独关反显/下划线
        val z = t.snapshot()[1].spans.first { it.text == "Z" } // 换行隔开避免与 Y 合并同风格段
        eq("sgr-off-inv", false, z.inverse)
        eq("sgr-off-ul", false, z.underline)
    }

    private fun modes() {
        val t = term()
        t.feed("${ESC}[?1h")
        eq("decckm-on", true, t.appCursor)
        t.feed("${ESC}[?1l")
        eq("decckm-off", false, t.appCursor)
        t.feed("${ESC}[?2004h")
        eq("brk-on", true, t.bracketedPaste)
        t.feed("${ESC}[?2004l")
        eq("brk-off", false, t.bracketedPaste)
        t.feed("${ESC}[?1000;1006h") // 未识别模式（鼠标）静默忽略
        eq("mouse-ignored", false, t.appCursor)
    }

    /** 0.38：键盘弹起缩屏 → 收起放大，画面要原样回来（不多「…」行、首行不被挤走）。 */
    private fun resizeRoundTrip() {
        val t = term(rows = 10)
        t.feed("L0\r\nL1\r\nL2\r\nL3\r\nL4\r\nL5\r\n\$ ") // 光标在行 6
        val before = t.snapshot().map { r -> r.spans.joinToString("") { it.text } }
        t.resize(20, 4) // 键盘弹起：光标保持可见，L0..L2 进回滚区
        eq("shrink-cursor", 3 to 2, t.cursorPos())
        eq("shrink-top", "L3", t.screenText(0))
        eq("shrink-no-ellipsis", "L0", t.snapshot()[0].spans.joinToString("") { it.text })
        t.resize(20, 10) // 键盘收起：从回滚区取回，光标回原行
        eq("grow-cursor", 6 to 2, t.cursorPos())
        eq("grow-top", "L0", t.screenText(0))
        eq("grow-same", before, t.snapshot().map { r -> r.spans.joinToString("") { it.text } })
    }

    /** 缩屏丢顶部空白行时光标行号同步减（原来不减，之后输出落错行）。 */
    private fun resizeBlankTop() {
        val t = term(rows = 6)
        t.feed("\r\n\r\nA") // 行 0、1 空白，A 在行 2
        t.resize(20, 4)
        eq("blank-top-cursor", 0 to 1, t.cursorPos())
        eq("blank-top-row", "A", t.screenText(0))
    }

    /** 软换行标记（Termux lineWrap）：自动折行的续行复制时不插换行，硬换行照常分行。 */
    private fun wrapFlag() {
        val t = term(rows = 5, cols = 20)
        t.feed("x".repeat(25))
        val snap = t.snapshot()
        eq("wrap-second", true, snap[1].wrappedFromPrev)
        eq("wrap-first", false, snap[0].wrappedFromPrev)
        t.feed("\r\nY") // 硬换行：下一行不是续行
        val after = t.snapshot()
        eq("wrap-hard", false, after[2].wrappedFromPrev)
        // 整行擦除后解除软换行标记
        t.feed("${ESC}[2K")
        eq("wrap-cleared", false, t.snapshot()[2].wrappedFromPrev)
    }

    fun runAll(): String {
        decstbm(); ilDl(); suSd(); riInd(); altScreen(); alt47Keeps(); altKeepsScrollback()
        cursorSave(); sgrFlags(); modes(); resizeRoundTrip(); resizeBlankTop(); wrapFlag()
        return "AnsiTermSelfTest: $passed assertions passed"
    }
}

fun main(args: Array<String>) {
    println(AnsiTermSelfTest.runAll())
}
