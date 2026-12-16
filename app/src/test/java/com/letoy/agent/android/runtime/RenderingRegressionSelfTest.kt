package com.letoy.agent.android.runtime

import com.letoy.agent.android.ui.splitFencedCode
import com.letoy.agent.android.ui.splitTableCells
import com.letoy.agent.android.terminal.engine.AnsiTerm
import com.letoy.agent.android.terminal.engine.AnsiTermSelfTest
import com.letoy.agent.android.terminal.engine.TermText

/**
 * 渲染回归测试（零依赖）：
 * 1. Markdown 围栏嵌套/语言元数据/表格反引号与转义管道符；
 * 2. AnsiTerm 字符集转义、私有 CSI、EL1、备用屏隔离、增补平面码位、可读蓝色；
 * 3. 同时驱动既有 AnsiTermSelfTest 全量回归。
 */
object RenderingRegressionSelfTest {
    private const val ESC = "\u001b"
    private var passed = 0

    private fun eq(name: String, expect: Any?, actual: Any?) {
        if (expect != actual) throw IllegalStateException("$name: expect=<$expect> actual=<$actual>")
        passed++
    }

    private fun markdownFencesAndTables() {
        // 4 反引号包裹 3 反引号不提前闭合
        val nested = "前文\n````md\n```bash\necho hi\n```\n````\n后文"
        val parts = splitFencedCode(nested)
        eq("fence-parts", 3, parts.size)
        eq("fence-lang", "md", parts[1].first)
        eq("fence-body", "```bash\necho hi\n```", parts[1].second)
        eq("fence-after", "后文", parts[2].second)

        // 语言后的 info metadata 不漏进代码首行
        val meta = "```kotlin title=\"Foo.kt\"\nval x = 1\n```"
        val mp = splitFencedCode(meta)
        eq("meta-parts", 1, mp.size)
        eq("meta-lang", "kotlin", mp[0].first)
        eq("meta-body", "val x = 1", mp[0].second)

        // 行内三反引号不当作围栏开闭
        val inline = "这里解释 ``` 符号\n第二行"
        val ip = splitFencedCode(inline)
        eq("inline-parts", 1, ip.size)
        eq("inline-null-lang", null, ip[0].first)

        // 表格单元格反引号内管道符与转义管道符不被拆列
        val cells = splitTableCells("| 命令 | `a | b` | x\\|y |")
        eq("table-cols", listOf("命令", "`a | b`", "x|y"), cells)
    }

    private fun ansiFixes() {
        // 1) 三字节字符集指定 ESC ( B 不漏印 B
        val t1 = AnsiTerm().apply { resize(20, 5) }
        t1.feed("${ESC}(Bhello${ESC})0")
        eq("charset-no-leak", "hello", t1.screenText(0))

        // 2) DCS 序列吞净不漏正文
        val t2 = AnsiTerm().apply { resize(20, 5) }
        t2.feed("A${ESC}P1\$r0m${ESC}\\B")
        eq("dcs-no-leak", "AB", t2.screenText(0))

        // 3) 私有 CSI：ESC[>1u 不恢复光标跳回 (0,0)，ESC[>4;2m 不重置 SGR
        val t3 = AnsiTerm().apply { resize(20, 5) }
        t3.feed("${ESC}[31m${ESC}[3;5H${ESC}[>1u${ESC}[>4;2mX")
        eq("private-csi-cursor", 2 to 5, t3.cursorPos())
        eq("private-csi-text", "    X", t3.screenText(2))
        val xSpan = t3.snapshot()[2].spans.first { it.text.contains('X') }
        eq("private-csi-sgr-kept", 0xFFCD0000.toInt(), xSpan.fg)

        // 4) EL 1 不把光标列归零
        val t4 = AnsiTerm().apply { resize(20, 5) }
        t4.feed("abcdef${ESC}[4G${ESC}[1KZ")
        eq("el1-cursor-stay", 0 to 4, t4.cursorPos())
        eq("el1-text", "   Zef", t4.screenText(0))

        // 5) 备用屏 snapshot 不包含主屏回滚区，且进出重置滚动区域
        val t5 = AnsiTerm().apply { resize(20, 4) }
        t5.feed("s1\r\ns2\r\ns3\r\ns4\r\ns5") // s1 进回滚区
        eq("main-snap-size", 5, t5.snapshot().size)
        t5.feed("${ESC}[?1049h")
        eq("alt-snap-no-scrollback", 4, t5.snapshot().size)
        t5.feed("${ESC}[2;3r")
        eq("alt-margins-set", 1 to 2, t5.margins())
        t5.feed("${ESC}[?1049l")
        eq("main-margins-reset", 0 to 3, t5.margins())
        eq("main-snap-restored", 5, t5.snapshot().size)

        // 6) 增补平面码位 U+1D800（低 16 位落代理区）不误丢
        val t6 = AnsiTerm().apply { resize(20, 4) }
        val highCp = String(Character.toChars(0x1D800))
        t6.feed("A${highCp}B")
        eq("supp-cp-kept", "A${highCp}B", t6.screenText(0))

        // 7) 标准蓝色提亮可读（不再是 0xFF0000EE）
        val t7 = AnsiTerm().apply { resize(20, 4) }
        t7.feed("${ESC}[34mdir")
        eq("blue-readable", 0xFF4E88FF.toInt(), t7.snapshot()[0].spans.first().fg)

        // 8) ED 2 只清屏幕保留 scrollback，ED 3 才清回滚；HT 仅移光标不覆写
        val t8 = AnsiTerm().apply { resize(20, 4) }
        t8.feed("h1\r\nh2\r\nh3\r\nh4\r\nh5") // h1 进入 scrollback（总 5 行）
        eq("ed2-before", 5, t8.snapshot().size)
        t8.feed("${ESC}[2J")
        eq("ed2-keeps-scrollback", 5, t8.snapshot().size)
        t8.feed("${ESC}[3J")
        eq("ed3-clears-scrollback", 4, t8.snapshot().size)

        val t9 = AnsiTerm().apply { resize(10, 2) }
        t9.feed("abcdef\r\tZ")
        eq("tab-no-overwrite", "abcdef  Z", t9.screenText(0))

        // 9) TermText ZWJ / 肤色修饰符=0 宽，高频 emoji=2 宽
        eq("zwj-zero", 0, TermText.charWidth(0x200D))
        eq("skin-zero", 0, TermText.charWidth(0x1F3FD))
        eq("check-wide", 2, TermText.charWidth(0x2705))
        eq("bolt-wide", 2, TermText.charWidth(0x26A1))

        // 10) 斜杠路由提问放行（/health 报 500、/new 帮我写脚本）
        eq("slash-route-health", null, com.letoy.agent.android.chat.slashCommandOf("/health 接口返回 500"))
        eq("slash-route-api", null, com.letoy.agent.android.chat.slashCommandOf("/api 报 404 怎么修"))
        eq("slash-new-sentence", null, com.letoy.agent.android.chat.slashCommandOf("/new 帮我写个脚本"))
        eq("slash-new-bare", "/new", com.letoy.agent.android.chat.slashCommandOf("/new"))
    }

    fun runAll(): String {
        markdownFencesAndTables()
        ansiFixes()
        val existing = AnsiTermSelfTest.runAll()
        return "RenderingRegressionSelfTest: $passed checks passed | $existing"
    }

    @JvmStatic
    fun main(args: Array<String>) = println(runAll())
}
