package com.letoy.agent.android.ui

private val mdFenceOpen = Regex("^\\s{0,3}(`{3,})(.*)$")

/** 拆表格行单元格：跳过反引号代码与 `\|` 转义，避免把 `` `a | b` `` 劈成两列。 */
internal fun splitTableCells(line: String): List<String> {
    val trimmed = line.trim().removePrefix("|").removeSuffix("|")
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var inCode = false
    var i = 0
    while (i < trimmed.length) {
        val c = trimmed[i]
        when {
            c == '\\' && i + 1 < trimmed.length && trimmed[i + 1] == '|' -> {
                cur.append('|'); i += 2
            }
            c == '`' -> { inCode = !inCode; cur.append(c); i++ }
            c == '|' && !inCode -> { out.add(cur.toString().trim()); cur.clear(); i++ }
            else -> { cur.append(c); i++ }
        }
    }
    out.add(cur.toString().trim())
    return out
}

/** 按行切分围栏码块（支持 3+/4+ 反引号嵌套，行内三反引号不误截，语言后的 info metadata 不漏进代码首行）。 */
internal fun splitFencedCode(src: String): List<Pair<String?, String>> {
    val parts = ArrayList<Pair<String?, String>>()
    val lines = src.split('\n')
    val normal = StringBuilder()
    var i = 0
    fun flushNormal() {
        if (normal.isNotEmpty()) {
            parts.add(null to normal.toString())
            normal.clear()
        }
    }
    while (i < lines.size) {
        val raw = lines[i].trimEnd('\r')
        val m = mdFenceOpen.find(raw)
        if (m != null && !m.groupValues[2].contains('`')) {
            flushNormal()
            val fenceLen = m.groupValues[1].length
            val info = m.groupValues[2].trim()
            val lang = info.substringBefore(' ').substringBefore('\t')
            val code = StringBuilder()
            i++
            while (i < lines.size) {
                val cur = lines[i].trimEnd('\r')
                val trimmed = cur.trim()
                if (trimmed.length >= fenceLen && trimmed.all { it == '`' }) {
                    i++
                    break
                }
                if (code.isNotEmpty()) code.append('\n')
                code.append(cur)
                i++
            }
            parts.add(lang to code.toString())
            continue
        }
        if (normal.isNotEmpty()) normal.append('\n')
        normal.append(raw)
        i++
    }
    flushNormal()
    return parts
}
