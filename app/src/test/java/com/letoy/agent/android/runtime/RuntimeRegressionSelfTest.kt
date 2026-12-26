package com.letoy.agent.android.runtime

import com.letoy.agent.android.chat.isSlashHintInput
import com.letoy.agent.android.chat.slashCommandOf
import java.io.File
import java.nio.file.Files
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.runtime.install.isValidWorkerVersionDir
import com.letoy.agent.android.runtime.install.newestValidWorkerVersionDir
import com.letoy.agent.android.terminal.engine.AnsiTerm
import com.letoy.agent.android.terminal.engine.PtyClient

/**
 * 运行时回归测试（零依赖，同 AnsiTermSelfTest / TermTextSelfTest 口径）：
 * 1. 斜杠命令识别放行 Unix/Android 绝对路径；
 * 2. WorkerDaemon 看门狗连续快死 3 次熔断，非人工重启不误清零。
 */
object RuntimeRegressionSelfTest {
    private var passed = 0

    private fun eq(name: String, expect: Any?, actual: Any?) {
        if (expect != actual) throw IllegalStateException("$name: expect=<$expect> actual=<$actual>")
        passed++
    }

    private fun slashCommands() {
        // 合法斜杠命令正常识别
        eq("cmd-new", "/new", slashCommandOf("/new"))
        eq("cmd-model", "/model", slashCommandOf("  /model  "))
        eq("cmd-help", "/help", slashCommandOf("/help"))
        eq("cmd-arg", "/rename", slashCommandOf("/rename 新标题"))
        eq("hint-bare", true, isSlashHintInput("/"))
        eq("hint-new", true, isSlashHintInput("/new"))

        // Unix / Android 路径与注释一律放行，不拦截发送
        eq("path-root", null, slashCommandOf("/root/projects/letoy"))
        eq("path-sdcard", null, slashCommandOf("/sdcard/apath/app.apk 帮我看看"))
        eq("path-etc", null, slashCommandOf("/etc/nginx/nginx.conf\n分析一下"))
        eq("path-file", null, slashCommandOf("/a.txt"))
        eq("path-root-bare", null, slashCommandOf("/root 里有什么文件"))
        eq("path-tmp-bare", null, slashCommandOf("/tmp 满了吗"))
        eq("path-comment", null, slashCommandOf("// 这是注释"))
        eq("path-bare-slash", null, slashCommandOf("/"))
        eq("hint-path-off", false, isSlashHintInput("/root/projects/letoy"))
        eq("hint-sdcard-off", false, isSlashHintInput("/sdcard/apath/a.apk"))
    }

    private fun watchdogBreaker() {
        val w = WorkerDaemon.WatchdogState()
        // 连续快死：1→2s，2→4s，3→熔断(null)
        eq("fast-1", 2000L, w.onUnexpectedExit(500L))
        eq("fast-1-cnt", 1, w.fastDeaths)
        eq("fast-2", 4000L, w.onUnexpectedExit(1000L))
        eq("fast-2-cnt", 2, w.fastDeaths)
        eq("fast-3-trip", null, w.onUnexpectedExit(100L))
        eq("fast-3-cnt", 3, w.fastDeaths)

        // 人工重启 reset 后恢复正常计数
        w.reset()
        eq("after-reset", 0, w.fastDeaths)
        eq("post-reset-1", 2000L, w.onUnexpectedExit(200L))
        // 稳定存活 >= 30s 后退出清零快死计数，退避 1s
        eq("long-lived", 1000L, w.onUnexpectedExit(35_000L))
        eq("long-lived-cnt", 0, w.fastDeaths)
    }

    private fun wideCharBackspace() {
        val term = AnsiTerm().apply { resize(20, 4) }
        // 模拟 shell 提示符 + 两个中文字符，然后 readline 删最后一个汉字发 \b\b\x1b[K
        term.feed("$ 你好\b\b\u001b[K")
        eq("wide-bs-text", "$ 你", term.screenText(0))
        eq("wide-bs-col", 4, term.cursorPos().second)
    }

    private fun utf8CrossFrame() {
        val dec = PtyClient.Utf8StreamDecoder()
        val src = "你好世界🚀终端测试"
        val raw = src.toByteArray(Charsets.UTF_8)
        val out = StringBuilder()
        // 故意按 1 字节 / 2 字节交错切帧，强迫所有多字节 UTF-8 跨帧
        var i = 0
        while (i < raw.size) {
            val step = if (i % 3 == 0) 1 else 2
            val end = (i + step).coerceAtMost(raw.size)
            out.append(dec.decode(raw.copyOfRange(i, end)))
            i = end
        }
        eq("utf8-cross-frame", src, out.toString())
    }

    private fun workerPackValidation() {
        val tmp = Files.createTempDirectory("letoy-wp-test").toFile()
        try {
            val hidden = File(tmp, ".tmp-claude-1.0-npm").apply { mkdirs() }
            File(hidden, "bin").apply { mkdirs() }
            File(hidden, "bin/claude").writeText("x")
            eq("wp-ignore-hidden", false, isValidWorkerVersionDir(hidden))

            val emptyVer = File(tmp, "2.0.0").apply { mkdirs() }
            eq("wp-ignore-empty", false, isValidWorkerVersionDir(emptyVer))

            val emptyBin = File(tmp, "2.0.1").apply { mkdirs() }
            File(emptyBin, "bin").apply { mkdirs() }
            File(emptyBin, "bin/claude").createNewFile()
            eq("wp-ignore-zero-bin", false, isValidWorkerVersionDir(emptyBin))

            val validVer = File(tmp, "1.9.0").apply { mkdirs() }
            File(validVer, "bin").apply { mkdirs() }
            File(validVer, "bin/claude").writeText("ELF")
            eq("wp-valid", true, isValidWorkerVersionDir(validVer))

            val picked = newestValidWorkerVersionDir(tmp.listFiles())
            eq("wp-pick-valid", "1.9.0", picked?.name)

            // Codex 只有主二进制、缺 codex-code-mode-host：判为不完整安装（会触发重新安装）
            val codexVer = File(tmp, "codex/0.177.4").apply { mkdirs() }
            File(codexVer, "bin").apply { mkdirs() }
            File(codexVer, "bin/codex").writeText("ELF")
            eq("wp-codex-missing-host", false, isValidWorkerVersionDir(codexVer))
            eq("wp-codex-missing-host-explicit", false, isValidWorkerVersionDir(codexVer, "codex"))
            File(codexVer, "bin/codex-code-mode-host").writeText("ELF")
            eq("wp-codex-complete", true, isValidWorkerVersionDir(codexVer))
            eq("wp-codex-complete-explicit", true, isValidWorkerVersionDir(codexVer, "codex"))
            eq("wp-codex-pick", "0.177.4", newestValidWorkerVersionDir(File(tmp, "codex").listFiles(), "codex")?.name)
        } finally {
            tmp.deleteRecursively()
        }
    }

    fun runAll(): String {
        slashCommands()
        watchdogBreaker()
        wideCharBackspace()
        utf8CrossFrame()
        workerPackValidation()
        return "RuntimeRegressionSelfTest: $passed checks passed"
    }

    @JvmStatic
    fun main(args: Array<String>) = println(runAll())
}
