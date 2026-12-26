package com.letoy.agent.android

import com.letoy.agent.android.chat.ReverseBottomAnchorSelfTest
import com.letoy.agent.android.core.util.SpeedMeterSelfTest
import com.letoy.agent.android.runtime.RuntimeRegressionSelfTest
import com.letoy.agent.android.runtime.RenderingRegressionSelfTest
import com.letoy.agent.android.runtime.install.WorkerPacks
import com.letoy.agent.android.worker.effortOptionsFor
import com.letoy.agent.android.worker.parseWorkers
import com.letoy.agent.android.ui.modelEffortSummary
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

    @Test fun codexLoginProviderCatalog() {
        val raw = """
            {"workers":[{"id":"codex","label":"Codex","vendor":"OpenAI Codex CLI",
            "efforts":["low","medium","high","xhigh"],"loginCmd":"codex login",
            "wireApis":["responses"],"endpoint":"openai","supportsProvider":true,
            "models":[{"id":"gpt-6.1-terra","name":"GPT-6.1 Terra",
              "efforts":["low","medium","high","xhigh","max"],"defaultEffort":"low"}],
            "selection":{"providerId":null,"model":"gpt-6.1-terra","effort":"max","permissionMode":"full"},
            "provider":{"id":null,"kind":"login","name":"CLI 登录","model":"gpt-6.1-terra","effort":"max",
              "models":[{"id":"gpt-6.1-terra","name":"GPT-6.1 Terra",
                "efforts":["low","medium","high","xhigh","max"],"defaultEffort":"low"}],
              "modelsFetchedAt":1760000000000,"fetchable":true},
            "loginProvider":{"id":null,"kind":"login","name":"CLI 登录","model":"gpt-6.1-terra","effort":"max",
              "models":[{"id":"gpt-6.1-terra","name":"GPT-6.1 Terra",
                "efforts":["low","medium","high","xhigh","max"],"defaultEffort":"low"}],
              "modelsFetchedAt":1760000000000,"fetchable":true},
            "effective":{"worker":"codex","auth":"login","name":"","model":"gpt-6.1-terra","effort":"max"},
            "auth":{"mode":"login","ready":true,"state":"ready"}}]}
        """.trimIndent()
        val w = parseWorkers(raw).single()
        assertEquals("gpt-6.1-terra", w.models.single().id)
        assertEquals("gpt-6.1-terra", w.effective.model)
        assertEquals("max", w.effective.effort)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), effortOptionsFor(w, null, "gpt-6.1-terra"))
        assertEquals("gpt-6.1-terra · Max", modelEffortSummary(w.effective))
        assertEquals("gpt-6.1-terra", w.loginProvider?.model)
        assertEquals("", w.loginProvider?.observedModel)
        assertEquals("max", w.loginProvider?.effort)
        assertEquals(1760000000000L, w.loginProvider?.modelsFetchedAt)
        assertEquals(true, w.loginProvider?.fetchable)

        val observedRaw = """
            {"workers":[{"id":"claude","label":"Claude","vendor":"Anthropic",
            "efforts":["low","medium","high"],"loginCmd":"claude login",
            "selection":{"providerId":null,"model":"","effort":"","permissionMode":"full"},
            "loginProvider":{"id":null,"kind":"login","name":"CLI 登录","model":"","observedModel":"claude-real-9","effort":""},
            "effective":{"worker":"claude","auth":"login","name":"","model":"claude-real-9"}}]}
        """.trimIndent()
        val cw = parseWorkers(observedRaw).single()
        assertEquals("", cw.loginProvider?.model)
        assertEquals("claude-real-9", cw.loginProvider?.observedModel)
    }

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
