package com.termfold.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeAgentsCatalogTest {

    @Test
    fun `parses the bundled catalog shape`() {
        val raw = """
            {
              "version": 2,
              "agents": [
                {
                  "id": "opencode",
                  "name": "OpenCode",
                  "command": "opencode",
                  "kind": "shell",
                  "installCommand": "npm install -g opencode-ai",
                  "tags": ["Free Tier", "Open Source"],
                  "summary": "Terminal agent.",
                  "free": "Free hosted models.",
                  "login": "Sign in with GitHub.",
                  "docsUrl": "https://opencode.ai/docs/"
                },
                {
                  "name": "Pi",
                  "command": "pi",
                  "description": "Small agent.",
                  "freeModels": "Local or BYOK.",
                  "url": "https://github.com/earendil-works/pi"
                }
              ]
            }
        """.trimIndent()

        val agents = FreeAgentsCatalog.parse(raw)

        assertEquals(2, agents.size)
        val openCode = agents[0]
        assertEquals("opencode", openCode.id)
        assertEquals("OpenCode", openCode.name)
        assertEquals("opencode", openCode.command)
        assertEquals(listOf("Free Tier", "Open Source"), openCode.tags)
        assertEquals("Free hosted models.", openCode.freeModels)
        assertEquals("Sign in with GitHub.", openCode.login)
        assertEquals("https://opencode.ai/docs/", openCode.docsUrl)

        val pi = agents[1]
        assertEquals("pi", pi.id) // derived from the name when the id is missing
        assertEquals("Small agent.", pi.summary)
        assertEquals("Local or BYOK.", pi.freeModels)
        assertEquals("https://github.com/earendil-works/pi", pi.docsUrl)
    }

    @Test
    fun `accepts a top level array and skips incomplete entries`() {
        val raw = """
            [
              { "name": "Aider", "command": "aider" },
              { "name": "No command" },
              { "command": "nameless" },
              { "name": "Aider again", "command": "aider", "id": "aider" }
            ]
        """.trimIndent()

        val agents = FreeAgentsCatalog.parse(raw)

        assertEquals(1, agents.size)
        assertEquals("Aider", agents.single().name)
        assertTrue(agents.single().tags.isEmpty())
    }

    @Test
    fun `reads the bundled asset with all required agents`() {
        val file = java.io.File("src/main/assets/free-agents-catalog.json")
        assertTrue("bundled catalog asset is missing", file.isFile)
        val agents = FreeAgentsCatalog.parse(file.readText())

        assertEquals(
            listOf("opencode", "free-pi", "antigravity", "copilot-cli", "pi", "aider", "goose"),
            agents.map { it.id },
        )
        assertTrue(agents.all { it.name.isNotBlank() && it.command.isNotBlank() })
        assertTrue(agents.all { it.tags.isNotEmpty() })
        assertTrue(agents.all { it.freeModels.isNotBlank() && it.login.isNotBlank() })
    }

    @Test
    fun `blank input is an empty catalog`() {
        assertTrue(FreeAgentsCatalog.parse("  ").isEmpty())
    }

    @Test
    fun `openrouter keeps text-only free models and drops generators`() {
        val raw = """
            {
              "data": [
                {
                  "id": "deepseek/deepseek-r1:free",
                  "name": "DeepSeek: DeepSeek R1 (free)",
                  "context_length": 65536,
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "output_modalities": ["text"] }
                },
                {
                  "id": "google/gemini-image:free",
                  "name": "Google: Gemini Image",
                  "context_length": 32768,
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "output_modalities": ["image"] }
                },
                {
                  "id": "meta-llama/llama-4:free",
                  "name": "Meta: Llama 4",
                  "context_length": 131072,
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "output_modalities": ["text", "image"] }
                },
                {
                  "id": "google/lyria-3-clip-preview",
                  "name": "Google: Lyria 3 Clip",
                  "context_length": 0,
                  "pricing": { "prompt": "0", "completion": "0" }
                },
                {
                  "id": "google/gemini-tts-preview",
                  "name": "Google: Gemini TTS",
                  "context_length": 0,
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "modality": "text->audio" }
                },
                {
                  "id": "meta-llama/llama-vision:free",
                  "name": "Meta: Llama Vision",
                  "context_length": 65536,
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "modality": "text+image->text" }
                },
                {
                  "id": "paid/model",
                  "name": "Paid",
                  "context_length": 1000,
                  "pricing": { "prompt": "0.5", "completion": "1" },
                  "architecture": { "output_modalities": ["text"] }
                }
              ]
            }
        """.trimIndent()

        val models = FreeAgentsCatalog.parseOpenRouterModels(raw)

        assertEquals(
            listOf("deepseek/deepseek-r1:free", "meta-llama/llama-vision:free"),
            models.map { it.id },
        )
        assertEquals(listOf("text"), models[0].outputModalities)
        assertEquals("DeepSeek R1", models[0].shortName)
        assertEquals("Llama Vision", models[1].shortName)
        assertTrue(models.all { it.textCapable })
    }

    @Test
    fun `short name only strips the provider prefix, not any colon`() {
        val model = FreeModel(
            id = "meta-llama/llama-3.1-405b:free",
            name = "Llama 3.1 405B: Instruct",
            provider = "meta-llama",
        )

        assertEquals("Llama 3.1 405B: Instruct", model.shortName)
    }

    @Test
    fun `dedupe trims ids and ignores case while keeping the richest row`() {
        val models = dedupeModels(
            listOf(
                FreeModel(id = " deepseek/r1:free ", name = "", contextLength = 0, source = "tracker"),
                FreeModel(id = "DEEPSEEK/R1:FREE", name = "R1", contextLength = 65536, source = "OpenRouter", outputModalities = listOf("text")),
                FreeModel(id = "other/model", name = "Other"),
            ),
        )

        assertEquals(2, models.size)
        val r1 = models.first { it.id.equals("DEEPSEEK/R1:FREE", ignoreCase = true) }
        assertEquals("deepseek/r1:free", r1.id)
        assertEquals("R1", r1.name)
        assertEquals(65536, r1.contextLength)
        assertEquals(listOf("text"), r1.outputModalities)
    }

    @Test
    fun `snapshot parsing dedupes and drops known non-text models`() {
        val raw = """
            {
              "agents": [],
              "models": [
                { "id": " a/b:free ", "name": "A", "context": 100, "provider": "a", "outputModalities": ["text"] },
                { "id": "A/B:FREE", "name": "A better", "context": 200, "provider": "a", "outputModalities": ["text"] },
                { "id": "img/model", "name": "Img", "outputModalities": ["image"] },
                { "id": "google/lyria-3-pro-preview", "name": "Lyria", "outputModalities": [] }
              ]
            }
        """.trimIndent()

        val snapshot = FreeAgentsCatalog.parseSnapshot(raw)

        assertEquals(1, snapshot.models.size)
        assertEquals("a/b:free", snapshot.models.single().id)
        assertEquals(200, snapshot.models.single().contextLength)
    }
}
