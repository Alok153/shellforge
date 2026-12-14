package com.termfold.app.core

import com.termfold.app.ui.screens.modelCommand
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NvidiaSupportTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `parses NVIDIA models and filters non-chat ids`() {
        val raw = """
            {"object":"list","data":[
              {"id":"nvidia/nemotron-3.5-lightning-30b-a3b","owned_by":"nvidia"},
              {"id":"deepseek-ai/deepseek-v4-flash","owned_by":"deepseek-ai"},
              {"id":"nvidia/llama-3.2-nv-embedqa-1b-v2","owned_by":"nvidia"},
              {"id":"black-forest-labs/flux.1-dev","owned_by":"bfl"}
            ]}
        """.trimIndent()

        val models = FreeAgentsCatalog.parseNvidiaModels(raw)

        assertEquals(2, models.size)
        assertTrue(models.all { it.isNvidia })
        assertTrue(models.any { it.id == "nvidia/nemotron-3.5-lightning-30b-a3b" })
        assertTrue(models.any { it.id == "deepseek-ai/deepseek-v4-flash" })
    }

    @Test
    fun `curated list covers the promised models and requires the NVIDIA key`() {
        val ids = FreeAgentsCatalog.curatedNvidiaModels().map { it.id }.toSet()
        listOf(
            "nvidia/nemotron-3.5-lightning-30b-a3b",
            "nvidia/nemotron-3-ultra-550b-a55b",
            "deepseek-ai/deepseek-v4-flash",
            "moonshotai/kimi-k3",
            "openai/gpt-oss-120b",
            "meta/llama-3.3-70b-instruct",
        ).forEach { assertTrue("missing $it", it in ids) }

        val model = FreeAgentsCatalog.curatedNvidiaModels().first()
        assertEquals("NVIDIA_API_KEY", model.requiredKey)
        assertEquals("https://build.nvidia.com", model.keyUrl)
        assertTrue(model.textCapable)
    }

    @Test
    fun `same id from OpenRouter and NVIDIA stays separate`() {
        val models = listOf(
            FreeModel(id = "nvidia/llama", name = "Llama", provider = "NVIDIA", source = SOURCE_NVIDIA),
            FreeModel(id = "nvidia/llama", name = "Llama", provider = "NVIDIA", source = SOURCE_OPENROUTER),
        )
        val merged = dedupeModels(models)
        assertEquals(2, merged.size)
        assertEquals(2, merged.map { it.requiredKey }.toSet().size)
    }

    @Test
    fun `NVIDIA launch commands isolate the config`() {
        val model = FreeModel(
            id = "nvidia/nemotron-3.5-lightning-30b-a3b",
            name = "Nemotron",
            provider = "NVIDIA NIM",
            source = SOURCE_NVIDIA,
        )

        val openCode = modelCommand(model, "OpenCode")
        assertTrue(openCode.startsWith("OPENCODE_CONFIG="))
        assertTrue(openCode.contains(NvidiaWiring.OPENCODE_CONFIG))
        assertTrue(openCode.contains("opencode --model nvidia/${model.id}"))
        assertFalse(openCode.contains("openrouter/"))

        val pi = modelCommand(model, "Pi")
        assertTrue(pi.startsWith("PI_CODING_AGENT_DIR="))
        assertTrue(pi.contains(NvidiaWiring.PI_DIR))
        assertTrue(pi.contains("pi --model nvidia/${model.id}"))
    }

    @Test
    fun `OpenRouter commands keep the existing shape`() {
        val model = FreeModel(id = "openai/gpt-oss-120b:free", name = "GPT-OSS")
        assertEquals("opencode --model openrouter/${model.id}", modelCommand(model, "OpenCode"))
        assertEquals("pi --model openrouter/${model.id}", modelCommand(model, "Pi"))
    }

    @Test
    fun `wiring writes valid OpenCode and Pi configs under the guest home`() {
        val rootfs = temp.newFolder("rootfs")
        NvidiaWiring.ensure(rootfs, FreeAgentsCatalog.curatedNvidiaModels())

        val openCodeFile = File(rootfs, NvidiaWiring.OPENCODE_CONFIG.trimStart('/'))
        assertTrue(openCodeFile.isFile)
        val openCode = JSONObject(openCodeFile.readText())
        val provider = openCode.getJSONObject("provider").getJSONObject("nvidia")
        assertEquals(NVIDIA_BASE_URL, provider.getJSONObject("options").getString("baseURL"))
        assertEquals("{env:NVIDIA_API_KEY}", provider.getJSONObject("options").getString("apiKey"))
        assertTrue(provider.getJSONObject("models").has("nvidia/nemotron-3.5-lightning-30b-a3b"))

        val piFile = File(rootfs, NvidiaWiring.PI_DIR.trimStart('/')).resolve("models.json")
        assertTrue(piFile.isFile)
        val pi = JSONObject(piFile.readText())
        val piProvider = pi.getJSONObject("providers").getJSONObject("nvidia")
        assertEquals(NVIDIA_BASE_URL, piProvider.getString("baseUrl"))
        assertEquals("openai-completions", piProvider.getString("api"))
        assertEquals("\$NVIDIA_API_KEY", piProvider.getString("apiKey"))
    }
}
