package com.letoy.agent.android

import com.letoy.agent.android.chat.ReverseBottomAnchorSelfTest
import com.letoy.agent.android.core.util.SpeedMeterSelfTest
import com.letoy.agent.android.runtime.RuntimeRegressionSelfTest
import com.letoy.agent.android.runtime.RenderingRegressionSelfTest
import com.letoy.agent.android.runtime.install.WorkerPacks
import com.letoy.agent.android.terminal.engine.AnsiTermSelfTest
import com.letoy.agent.android.terminal.engine.TermTextSelfTest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class RegressionTest {
    @Test fun ansi() { AnsiTermSelfTest.runAll() }
    @Test fun terminalText() { TermTextSelfTest.runAll() }
    @Test fun chatAnchor() { ReverseBottomAnchorSelfTest.runAll() }
    @Test fun speed() { SpeedMeterSelfTest.main(emptyArray()) }
    @Test fun runtime() { RuntimeRegressionSelfTest.runAll() }
    @Test fun rendering() { RenderingRegressionSelfTest.runAll() }

    @Test fun invalidManifestNeverOverwritesCache() {
        val valid = File("../runtime/workers.example.json").readText()
        val cache = File.createTempFile("workers", ".json")
        try {
            fun load(remote: String) = WorkerPacks.selectManifest(remote, cache, { valid }, { error("no assets") })
            assertEquals(4, load(valid).size)
            assertEquals(valid, cache.readText())
            for (bad in listOf("{", """{"workers":[]}""", valid.replace("@openai/codex", "unknown"))) {
                assertEquals(4, load(bad).size)
                assertEquals(valid, cache.readText())
            }
            cache.writeText("broken")
            assertEquals(4, load("broken").size)
        } finally { cache.delete() }
    }
}
