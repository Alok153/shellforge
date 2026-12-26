package com.termfold.app.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

class CustomProviderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun source(relative: String): String = listOf(
        File(relative),
        File("app/$relative"),
    ).first { it.isFile }.readText()

    private val provider = CustomProvider(
        id = "custom-sean",
        name = "Seana AI",
        baseUrl = "https://api.seanaiai.org/v1/",
        apiKey = "sk-seana-test",
        modelId = "sean-chat",
        models = listOf("sean-chat", "sean-coder"),
    )

    @Test
    fun `custom provider JSON roundtrips normalizes base URL and derives stable ids and env keys`() {
        val file = File(temp.root, CustomProviders.FILE_NAME)
        CustomProviders.save(file, listOf(provider))

        val loaded = CustomProviders.load(file)
        assertEquals(1, loaded.size)
        val normalized = loaded.single()
        assertEquals("custom-sean", normalized.id)
        assertEquals("Seana AI", normalized.name)
        assertEquals("https://api.seanaiai.org/v1", normalized.baseUrl)
        assertEquals("sk-seana-test", normalized.apiKey)
        assertEquals("sean-chat", normalized.modelId)
        assertEquals(listOf("sean-chat", "sean-coder"), normalized.models)

        assertEquals("https://api.seanaiai.org/v1/models", CustomProviders.modelsUrl(provider.baseUrl))
        assertEquals(
            "https://api.seanaiai.org/v1/models",
            CustomProviders.modelsUrl("https://api.seanaiai.org/v1/models"),
        )
        assertEquals("SHELLFORGE_CUSTOM_SEAN_API_KEY", CustomProviders.envKey("custom-sean"))
        assertEquals("SHELLFORGE_CUSTOM_MY_PROVIDER_API_KEY", CustomProviders.envKey("my-provider"))
        assertEquals("seana-ai", CustomProviders.slug("Seana AI"))
        assertEquals("custom-seana-ai", CustomProviders.newId("Seana AI"))
        assertEquals(
            "custom-seana-ai-2",
            CustomProviders.newId("Seana AI", listOf("custom-seana-ai")),
        )
        assertTrue(CustomProviders.decode("{not json").isEmpty())
        assertTrue(CustomProviders.load(File(temp.root, "missing.json")).isEmpty())
    }

    @Test
    fun `models response parser accepts OpenAI data models and raw arrays`() {
        assertEquals(
            listOf("sean-chat", "sean-coder"),
            CustomProviders.parseModelsResponse(
                """{"object":"list","data":[{"id":"sean-chat"},{"id":"sean-coder"},{"id":"sean-chat"}]}""",
            ),
        )
        assertEquals(
            listOf("m1", "m2"),
            CustomProviders.parseModelsResponse(
                """{"models":[{"id":"m1","name":"M1"},{"name":"m2"}]}""",
            ),
        )
        assertEquals(
            listOf("alpha", "beta"),
            CustomProviders.parseModelsResponse("""["alpha","beta"]"""),
        )
        assertTrue(CustomProviders.parseModelsResponse("").isEmpty())
        assertTrue(CustomProviders.parseModelsResponse("not-json").isEmpty())
    }

    @Test
    fun `fetch models performs GET base URL models with bearer token`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val port = server.localPort
        val requestLine = AtomicReference("")
        val authHeader = AtomicReference("")
        val thread = Thread({
            server.accept().use { socket ->
                socket.soTimeout = 3_000
                val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                requestLine.set(reader.readLine().orEmpty())
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Authorization:", ignoreCase = true)) {
                        authHeader.set(line.substringAfter(':').trim())
                    }
                }
                val body = """{"object":"list","data":[{"id":"sean-chat"},{"id":"sean-coder"}]}"""
                val bytes = body.toByteArray(Charsets.UTF_8)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                out.write(bytes)
                out.flush()
            }
        }, "custom-models-test-server")
        thread.start()
        try {
            val result = CustomProviders.fetchModels("http://127.0.0.1:$port/v1/", "sk-test-token")
            assertEquals(listOf("sean-chat", "sean-coder"), result.getOrThrow())
            assertEquals("GET /v1/models HTTP/1.1", requestLine.get())
            assertEquals("Bearer sk-test-token", authHeader.get())
        } finally {
            runCatching { server.close() }
            thread.join(3_000)
        }
    }

    @Test
    fun `custom provider wiring writes opencode and pi configs and env when local is off`() {
        val rootfs = temp.newFolder("rootfs")
        File(rootfs, "root").mkdirs()
        File(rootfs, "etc/profile.d").mkdirs()
        File(rootfs, "root/.bashrc").writeText("export PATH=\$PATH:/opt/bin\n")
        EnvVault.save(
            rootfs,
            mapOf(
                "OPENCODE_CONFIG" to "/user/opencode.json",
                "PI_CODING_AGENT_DIR" to "/user/pi",
                "OTHER_KEY" to "keep-me",
            ),
        )

        val openCodeJson = JSONObject(CustomProviderWiring.openCodeConfigJson(listOf(provider)))
        val providerJson = openCodeJson.getJSONObject("provider").getJSONObject("custom-sean")
        assertEquals("@ai-sdk/openai-compatible", providerJson.getString("npm"))
        assertEquals("Seana AI", providerJson.getString("name"))
        assertEquals(
            "https://api.seanaiai.org/v1",
            providerJson.getJSONObject("options").getString("baseURL"),
        )
        assertEquals(
            "{env:SHELLFORGE_CUSTOM_SEAN_API_KEY}",
            providerJson.getJSONObject("options").getString("apiKey"),
        )
        assertTrue(providerJson.getJSONObject("models").has("sean-chat"))
        assertTrue(providerJson.getJSONObject("models").has("sean-coder"))
        assertEquals("custom-sean/sean-chat", openCodeJson.getString("model"))
        assertEquals(
            "https://opencode.ai/config.json",
            openCodeJson.getString("\$schema"),
        )

        val piJson = JSONObject(CustomProviderWiring.piConfigJson(listOf(provider)))
        val piProvider = piJson.getJSONObject("providers").getJSONObject("custom-sean")
        assertEquals("Seana AI", piProvider.getString("name"))
        assertEquals("https://api.seanaiai.org/v1", piProvider.getString("baseUrl"))
        assertEquals("openai-completions", piProvider.getString("api"))
        assertEquals("\$SHELLFORGE_CUSTOM_SEAN_API_KEY", piProvider.getString("apiKey"))
        assertEquals(2, piProvider.getJSONArray("models").length())

        CustomProviderWiring.apply(rootfs, listOf(provider))
        val openCodeFile = File(rootfs, CustomProviderWiring.OPENCODE_CONFIG.trimStart('/'))
        val piFile = File(rootfs, "${CustomProviderWiring.PI_DIR.trimStart('/')}/models.json")
        assertTrue(openCodeFile.isFile)
        assertTrue(piFile.isFile)
        val env = EnvVault.load(rootfs)
        assertEquals(CustomProviderWiring.OPENCODE_CONFIG, env["OPENCODE_CONFIG"])
        assertEquals(CustomProviderWiring.PI_DIR, env["PI_CODING_AGENT_DIR"])
        assertEquals("sk-seana-test", env["SHELLFORGE_CUSTOM_SEAN_API_KEY"])
        assertEquals("keep-me", env["OTHER_KEY"])
        assertTrue(File(rootfs, "root/.bashrc").readText().contains("ShellForge env vault:start"))

        // Idempotent re-apply keeps identical files.
        val beforeOpenCode = openCodeFile.readText()
        val beforePi = piFile.readText()
        CustomProviderWiring.apply(rootfs, listOf(provider))
        assertEquals(beforeOpenCode, openCodeFile.readText())
        assertEquals(beforePi, piFile.readText())

        // Removing the last provider deletes managed configs and restores prior env values.
        CustomProviderWiring.apply(rootfs, emptyList())
        assertFalse(openCodeFile.exists())
        assertFalse(piFile.exists())
        val restored = EnvVault.load(rootfs)
        assertEquals("/user/opencode.json", restored["OPENCODE_CONFIG"])
        assertEquals("/user/pi", restored["PI_CODING_AGENT_DIR"])
        assertEquals("keep-me", restored["OTHER_KEY"])
        assertFalse(restored.containsKey("SHELLFORGE_CUSTOM_SEAN_API_KEY"))
    }

    @Test
    fun `repair agent env uses custom provider credentials only when local env is absent`() {
        val env = CustomProviderWiring.repairEnv(listOf(provider))
        assertEquals(CustomProviderWiring.OPENCODE_CONFIG, env[CustomProviderWiring.ENV_OPENCODE_CONFIG])
        assertEquals(CustomProviderWiring.PI_DIR, env[CustomProviderWiring.ENV_PI_DIR])
        assertEquals("sk-seana-test", env["SHELLFORGE_CUSTOM_SEAN_API_KEY"])
        assertEquals("custom-sean", env[CustomProviderWiring.ENV_PROVIDER])
        assertEquals("https://api.seanaiai.org/v1", env[CustomProviderWiring.ENV_PROVIDER_URL])
        assertEquals("sean-chat", env[CustomProviderWiring.ENV_PROVIDER_MODEL])
        assertTrue(CustomProviderWiring.repairEnv(emptyList()).isEmpty())

        val repair = source("src/main/java/com/termfold/app/linux/RepairAgent.kt")
        assertTrue(repair.contains("LocalWiring.repairEnv(c)"))
        assertTrue(repair.contains("CustomProviderWiring.repairEnv(c)"))
        val monitor = source("src/main/java/com/termfold/app/llm/LocalLlmMonitor.kt")
        assertTrue(monitor.contains("if (!wiringEnabled)"))
        assertTrue(monitor.contains("CustomProviderWiring.apply(ShellPaths.rootfsDir(app), providers)"))
        assertTrue(monitor.contains("CustomProviderWiring.signature(providers)"))
    }

    @Test
    fun `API keys UI exposes add save fields and fetch models`() {
        val ui = source("src/main/java/com/termfold/app/ui/screens/EnvVaultSection.kt")
        assertTrue(ui.contains("R.string.custom_providers_add"))
        assertTrue(ui.contains("R.string.custom_providers_name"))
        assertTrue(ui.contains("R.string.custom_providers_base_url"))
        assertTrue(ui.contains("R.string.custom_providers_api_key"))
        assertTrue(ui.contains("R.string.custom_providers_model_id"))
        assertTrue(ui.contains("R.string.custom_providers_fetch_models"))
        assertTrue(ui.contains("CustomProviders.fetchModels("))
        assertTrue(ui.contains("CustomProviders.save("))
        assertTrue(ui.contains("CustomProviderWiring.syncIfLocalOff("))
        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("Fetch Models"))
        assertTrue(strings.contains("Custom OpenAI-compatible providers"))
        assertTrue(strings.contains("Base URL"))
    }
}
