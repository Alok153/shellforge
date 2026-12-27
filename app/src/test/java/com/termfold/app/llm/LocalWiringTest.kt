package com.termfold.app.llm

import com.termfold.app.core.DefaultSessions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalWiringTest {

    private fun locate(relative: String): File =
        listOf(File(relative), File("app/$relative")).first { it.isFile }

    private fun entry(
        id: String,
        name: String = id,
        defaultContext: Int = 4096,
        supportsVision: Boolean = false,
    ) = LocalModelEntry(
        id = id,
        name = name,
        engine = EngineKind.LLAMA_CPP,
        path = "/models/$id.gguf",
        sizeBytes = 1_000_000L,
        defaultContext = defaultContext,
        supportsVision = supportsVision,
    )

    @Test
    fun `OpenCode local preset uses config default without a model flag`() {
        val presets = LocalWiring.presets("qwen-local")
        assertEquals(listOf("OpenCode · Local", "Pi · Local"), presets.map { it.name })

        val openCode = presets[0]
        assertEquals(
            "${LocalWiring.ENV_OPENCODE_CONFIG}=${LocalWiring.OPENCODE_CONFIG} opencode",
            openCode.command,
        )
        assertFalse("OpenCode launcher must not pass an invalid --model flag", openCode.command.contains("--model"))
        assertFalse(openCode.command.contains(" -m "))
        assertTrue(openCode.installCommand.contains("opencode-ai"))

        val pi = presets[1]
        assertEquals(
            "${LocalWiring.ENV_PI_DIR}=${LocalWiring.PI_DIR} pi --model ${LocalWiring.PROVIDER_ID}/qwen-local",
            pi.command,
        )
        assertTrue(pi.command.contains("--model shellforge-local/qwen-local"))

        // Blank model id still produces a valid shared provider/model pair.
        assertEquals(
            "${LocalWiring.ENV_PI_DIR}=${LocalWiring.PI_DIR} pi --model shellforge-local/local-model",
            LocalWiring.presets("").last().command,
        )
    }

    @Test
    fun `Free-Pi is not advertised as locally wired while standalone preset remains`() {
        assertTrue(
            "Free-Pi CLI cannot select a local provider via --model, so it must not be wired",
            LocalWiring.presets("qwen-local").none { it.name.contains("Free-Pi", true) || it.command.contains("free-pi", true) },
        )
        val wiringSource = locate("src/main/java/com/termfold/app/llm/LocalWiring.kt").readText()
        assertFalse(wiringSource.contains("free-pi-cli", ignoreCase = true))
        assertFalse(wiringSource.contains("FREE_PI_DIR"))
        assertFalse(
            "local wiring must not write into the Free-Pi config directory",
            wiringSource.contains(".free-pi"),
        )

        val strings = locate("src/main/res/values/strings.xml").readText()
        listOf(
            "local_models_use_hint",
            "local_models_wiring_on",
            "local_models_wired_line",
        ).forEach { name ->
            val line = strings.lines().first { it.contains("name=\"$name\"") }
            assertFalse("$name must not claim Free-Pi local wiring", line.contains("Free-Pi", ignoreCase = true))
        }

        // Free-Pi remains available as a normal standalone agent/session.
        val freePi = DefaultSessions.builtIns().first { it.name == "Free-Pi" }
        assertEquals("free-pi-cli", freePi.command)
        assertEquals(DefaultSessions.PRESET_FREE_PI, freePi.presetKey)
    }

    @Test
    fun `switching model refreshes Pi launcher and OpenCode config model id`() {
        val oldDefaults = listOf(
            com.termfold.app.core.DefaultSession(
                id = "pi-local",
                name = "Pi · Local",
                command = "${LocalWiring.ENV_PI_DIR}=${LocalWiring.PI_DIR} pi --model shellforge-local/qwen3.5-4b-gguf-q4_k_m",
                kind = com.termfold.app.core.SessionKind.SHELL,
            ),
            com.termfold.app.core.DefaultSession(
                id = "legacy-free",
                name = "Free-Pi · Local",
                command = "free-pi-cli --model shellforge-local/qwen3.5-4b-gguf-q4_k_m",
                kind = com.termfold.app.core.SessionKind.SHELL,
            ),
        )
        val refreshed = LocalWiring.syncLauncherCommands(oldDefaults, "gemma-4-e4b-litertlm")
        assertEquals(1, refreshed.size)
        assertEquals("Pi · Local", refreshed[0].name)
        assertTrue(refreshed[0].command.contains("--model shellforge-local/gemma-4-e4b-litertlm"))
        assertFalse(refreshed[0].command.contains("qwen3.5"))

        val server = ServerConfig(port = 11435, token = "secret")
        val wired = LocalWiring.wiredModels(
            listOf(
                entry("qwen3.5-4b-gguf-q4_k_m", defaultContext = 4096),
                entry("gemma-4-e4b-litertlm", defaultContext = 4096, supportsVision = true),
            ),
            EngineStatus(
                phase = "loaded",
                modelId = "gemma-4-e4b-litertlm",
                modelName = "Gemma 4 E4B · LiteRT-LM",
                contextSize = 16384,
            ),
        )
        val openCode = JSONObject(
            LocalWiring.openCodeConfigJson(wired, server, "gemma-4-e4b-litertlm"),
        )
        assertEquals("shellforge-local/gemma-4-e4b-litertlm", openCode.getString("model"))
        val provider = openCode.getJSONObject("provider").getJSONObject(LocalWiring.PROVIDER_ID)
        assertEquals(
            16384,
            provider.getJSONObject("models").getJSONObject("gemma-4-e4b-litertlm")
                .getJSONObject("limit").getInt("context"),
        )
        val settings = provider.getJSONObject("settings")
        assertTrue(settings.getInt("headerTimeout") >= 180_000)
        assertTrue(settings.getInt("chunkTimeout") >= 180_000)
        assertTrue(provider.getJSONObject("options").getInt("timeout") >= 180_000)
    }

    @Test
    fun `wired models prefer loaded context size from status over entry default`() {
        val models = listOf(
            entry("qwen35", name = "Qwen3.5 4B", defaultContext = 4096),
            entry("gemma", name = "Gemma 4 E4B", defaultContext = 8192, supportsVision = true),
        )
        val loaded = EngineStatus(
            phase = "loaded",
            modelId = "qwen35",
            modelName = "Qwen3.5 4B",
            contextSize = 16384,
        )
        val wired = LocalWiring.wiredModels(models, loaded)
        assertEquals(2, wired.size)
        val qwen = wired.first { it.id == "qwen35" }
        assertEquals(16384, qwen.contextSize)
        assertEquals("Qwen3.5 4B", qwen.name)
        val gemma = wired.first { it.id == "gemma" }
        assertEquals("unloaded models keep entry default context", 8192, gemma.contextSize)
        assertTrue(gemma.supportsVision)

        // Loaded model not yet listed in the registry is advertised with its live context.
        val extra = LocalWiring.wiredModels(
            models,
            EngineStatus(
                phase = "loaded",
                modelId = "external-loaded",
                modelName = "External Loaded",
                contextSize = 32768,
            ),
        ).first { it.id == "external-loaded" }
        assertEquals("External Loaded", extra.name)
        assertEquals(32768, extra.contextSize)

        val extraNoContext = LocalWiring.wiredModels(
            listOf(entry("other")),
            EngineStatus(phase = "loaded", modelId = "external-loaded", contextSize = 0),
        ).first { it.id == "external-loaded" }
        assertEquals(4096, extraNoContext.contextSize)
    }

    @Test
    fun `selected model id prefers loaded model then first installed entry`() {
        val models = listOf(entry("first"), entry("second"))
        assertEquals(
            "second",
            LocalWiring.selectedModelId(
                EngineStatus(phase = "loaded", modelId = "second"),
                models,
            ),
        )
        assertEquals(
            "first",
            LocalWiring.selectedModelId(EngineStatus(phase = "stopped", modelId = null), models),
        )
        assertEquals("", LocalWiring.selectedModelId(EngineStatus(), emptyList()))
    }

    @Test
    fun `OpenCode config writes synced context into model limit`() {
        val server = ServerConfig(port = 11435, token = "secret")
        val wired = listOf(
            WiredLocalModel("qwen35", "Qwen3.5 4B", 16384, supportsVision = false),
            WiredLocalModel("gemma", "Gemma 4 E4B", 32768, supportsVision = true),
        )
        val json = JSONObject(
            LocalWiring.openCodeConfigJson(wired, server, selectedModelId = "qwen35"),
        )
        assertEquals("https://opencode.ai/config.json", json.getString("\$schema"))
        assertEquals("shellforge-local/qwen35", json.getString("model"))
        val provider = json.getJSONObject("provider").getJSONObject(LocalWiring.PROVIDER_ID)
        assertEquals("@ai-sdk/openai-compatible", provider.getString("npm"))
        assertEquals("AKN Foundry Local Models", provider.getString("name"))
        val options = provider.getJSONObject("options")
        assertEquals("http://127.0.0.1:11435/v1", options.getString("baseURL"))
        assertEquals("{env:${LocalWiring.ENV_TOKEN}}", options.getString("apiKey"))
        val models = provider.getJSONObject("models")
        assertEquals(16384, models.getJSONObject("qwen35").getJSONObject("limit").getInt("context"))
        assertEquals(8192, models.getJSONObject("qwen35").getJSONObject("limit").getInt("output"))
        assertEquals(32768, models.getJSONObject("gemma").getJSONObject("limit").getInt("context"))
        assertEquals(8192, models.getJSONObject("gemma").getJSONObject("limit").getInt("output"))
        // 16k+ is safe for OpenCode auto-compaction; no forced override key is emitted.
        assertFalse(json.has("compaction"))
        assertEquals("Gemma 4 E4B", models.getJSONObject("gemma").getString("name"))

        // Missing selected model omits the top-level model key rather than writing a broken ref.
        val noSelection = JSONObject(
            LocalWiring.openCodeConfigJson(wired, server, selectedModelId = "not-installed"),
        )
        assertFalse(noSelection.has("model"))
    }

    @Test
    fun `Pi models json writes contextWindow and preserves existing providers`() {
        val server = ServerConfig(port = 12000, token = "tok")
        val wired = listOf(
            WiredLocalModel("qwen35", "Qwen3.5 4B", 16384, supportsVision = false),
            WiredLocalModel("gemma", "Gemma 4 E4B", 32768, supportsVision = true),
        )
        val existing = JSONObject()
            .put("\$schema", "https://pi.dev/schemas/models.schema.json")
            .put(
                "providers",
                JSONObject().put(
                    "other-provider",
                    JSONObject().put("name", "Other").put("api", "openai-completions"),
                ),
            )
        val root = JSONObject(LocalWiring.piModelsJson(wired, server, existing))
        assertEquals("https://pi.dev/schemas/models.schema.json", root.getString("\$schema"))
        val providers = root.getJSONObject("providers")
        assertTrue("existing providers must survive", providers.has("other-provider"))
        val local = providers.getJSONObject(LocalWiring.PROVIDER_ID)
        assertEquals("http://127.0.0.1:12000/v1", local.getString("baseUrl"))
        assertEquals("openai-completions", local.getString("api"))
        assertEquals("\$${LocalWiring.ENV_TOKEN}", local.getString("apiKey"))
        val models = local.getJSONArray("models")
        assertEquals(2, models.length())
        val qwen = models.getJSONObject(0)
        assertEquals("qwen35", qwen.getString("id"))
        assertEquals(16384, qwen.getInt("contextWindow"))
        assertEquals(4096, qwen.getInt("maxTokens"))
        assertEquals(listOf("text"), qwen.getJSONArray("input").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        })
        val gemma = models.getJSONObject(1)
        assertEquals(32768, gemma.getInt("contextWindow"))
        assertEquals(listOf("text", "image"), gemma.getJSONArray("input").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        })

        // Fresh config still gets the Pi schema and provider list.
        val fresh = JSONObject(LocalWiring.piModelsJson(wired, server))
        assertTrue(fresh.has("\$schema"))
        assertTrue(fresh.getJSONObject("providers").has(LocalWiring.PROVIDER_ID))

        // The existing object passed in is not mutated.
        assertEquals(1, existing.getJSONObject("providers").length())
    }

    @Test
    fun `syncIfEnabled writes OpenCode and Pi configs only when a model is loaded`() {
        val source = locate("src/main/java/com/termfold/app/llm/LocalWiring.kt").readText()
        val syncStart = source.indexOf("fun syncIfEnabled(")
        assertTrue(syncStart >= 0)
        val syncBody = source.substring(syncStart, source.indexOf("fun repairEnv(", syncStart))
        assertTrue(syncBody.contains("if (!LocalModelStore.isWiringEnabled(context)) return"))
        assertTrue(syncBody.contains("val status = LocalModelStore.readStatus(context)"))
        assertTrue(syncBody.contains("if (!status.isLoaded) return"))
        assertTrue(syncBody.contains("writeGuestFiles(rootfs, models, status, server)"))

        val writeStart = source.indexOf("private fun writeGuestFiles(")
        val writeBody = source.substring(writeStart, source.indexOf("private fun writeEnv(", writeStart))
        assertTrue(writeBody.contains("val wired = wiredModels(models, status)"))
        assertTrue(writeBody.contains("openCodeConfigJson(wired, server, selected)"))
        assertTrue(writeBody.contains("piModelsJson(wired, server)"))

        val wiredStart = source.indexOf("fun wiredModels(")
        val wiredBody = source.substring(wiredStart, source.indexOf("fun enable(", wiredStart))
        assertTrue(wiredBody.contains("status.modelId == entry.id && status.contextSize > 0"))
        assertTrue(wiredBody.contains("status.contextSize"))

        val presetStart = source.indexOf("fun presets(")
        val presetBody = source.substring(presetStart, source.indexOf("fun selectedModelId(", presetStart))
        assertTrue(presetBody.contains("command = \"\$ENV_OPENCODE_CONFIG=\$OPENCODE_CONFIG opencode\""))
        assertFalse("OpenCode preset must not use --model", presetBody.contains("opencode --model"))
        assertTrue(presetBody.contains("pi --model \$PROVIDER_ID/\$id"))
        assertFalse(presetBody.contains("free-pi", ignoreCase = true))
        assertEquals(2, Regex("LocalPreset\\(").findAll(presetBody).count())
        assertFalse(writeBody.contains(".free-pi"))
        assertFalse(source.contains("removeFreePiProvider"))
    }
}
