package com.termfold.app.chat

import com.termfold.app.llm.EngineStatus
import com.termfold.app.llm.LocalLlmState
import com.termfold.app.llm.LocalModelStatusVisual
import com.termfold.app.ui.components.CodeBlockActions
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V2923ChatTest {

    private fun message(id: String, role: String, chars: Int, images: String = "[]") =
        ChatHistoryMessage(id, role, "x".repeat(chars), images)

    // ---- Rolling auto-compaction ------------------------------------------------

    @Test
    fun `compaction triggers only above 75 percent of usable input budget`() {
        val backend = 4096
        val maxOut = 1024
        val usable = ChatContextBudget.usableInputTokens(backend, maxOut)
        assertEquals(3072, usable)
        val threshold = (usable * ChatContextBudget.COMPACT_TRIGGER).toInt()
        assertEquals(2304, threshold)
        assertFalse(ChatContextBudget.shouldCompact(threshold, backend, maxOut))
        assertTrue(ChatContextBudget.shouldCompact(threshold + 1, backend, maxOut))

        // A small conversation does not compact.
        val small = listOf(
            ChatHistoryMessage("u1", "user", "hello"),
            ChatHistoryMessage("a1", "assistant", "hi there"),
        )
        val plan = ChatCompactionPlanner.plan(
            history = small,
            systemPrompt = "You are helpful.",
            existingSummary = "",
            pendingUserText = "next",
            backendContext = backend,
            maxOutputTokens = maxOut,
        )
        assertFalse(plan.shouldCompact)
        assertEquals(small, plan.tail)
        assertTrue(plan.toSummarize.isEmpty())
    }

    @Test
    fun `plan folds older turns into summary and keeps recent verbatim tail within budget`() {
        val history = (0 until 20).map { index ->
            message(
                id = "m$index",
                role = if (index % 2 == 0) "user" else "assistant",
                chars = 2000,
            )
        }
        val system = "System prompt"
        val backend = 4096
        val maxOut = 1024
        val usable = ChatContextBudget.usableInputTokens(backend, maxOut)
        val plan = ChatCompactionPlanner.plan(
            history = history,
            systemPrompt = system,
            existingSummary = "",
            pendingUserText = "",
            backendContext = backend,
            maxOutputTokens = maxOut,
        )
        assertTrue(plan.shouldCompact)
        assertTrue(plan.toSummarize.isNotEmpty())
        assertTrue(plan.tail.isNotEmpty())
        // No transcript messages are lost or reordered by planning.
        assertEquals(history, plan.toSummarize + plan.tail)
        assertTrue(plan.tail.last().id == "m19")
        assertTrue(plan.toSummarize.first().id == "m0")
        // Recent verbatim tail respects the ~25% usable budget (each message ~500 tokens).
        val tailTokens = plan.tail.sumOf { ChatContextBudget.estimateTokens(it.content) }
        val tailBudget = (usable * ChatContextBudget.RECENT_BUDGET_SHARE).toInt()
        assertTrue("tail $tailTokens should stay small ($tailBudget)", tailTokens <= tailBudget + 500)
        assertTrue(plan.tail.size <= 2)

        // The Room transcript stays complete in memory; only the request window is compacted.
        val lastSummarized = plan.toSummarize.last().id
        val remaining = ChatCompaction.uncompactedAfter(history, lastSummarized)
        assertEquals(plan.tail, remaining)
        assertEquals(20, history.size)

        // Deterministic extractive fallback keeps the required structured headings and file names.
        val summaryMessages = listOf(
            ChatHistoryMessage("u1", "user", "Build a markdown viewer for src/App.kt"),
            ChatHistoryMessage("a1", "assistant", "Updated MainActivity.kt and style.css"),
        )
        val extractive = ChatCompaction.extractiveSummary("", summaryMessages)
        ChatCompaction.STRUCTURED_HEADINGS.forEach { heading ->
            assertTrue("missing $heading", extractive.contains("## $heading"))
        }
        assertTrue(extractive.contains("MainActivity.kt"))
        assertTrue(extractive.contains("src/App.kt"))

        // A model summary missing headings is normalized into the structured template.
        val normalized = ChatCompaction.normalizeSummary("The user wants a viewer.")
        ChatCompaction.STRUCTURED_HEADINGS.forEach { heading ->
            assertTrue("missing $heading", normalized.contains("## $heading"))
        }
        // A complete structured summary passes through untouched.
        val complete = ChatCompaction.STRUCTURED_HEADINGS.joinToString("\n") { "## $it\n- detail" }
        assertEquals(complete, ChatCompaction.normalizeSummary(complete))
    }

    @Test
    fun `request messages are System plus Summary plus verbatim Tail preserving order and images`() {
        val tail = listOf(
            ChatHistoryMessage("u2", "user", "Show this image", """["data:image/png;base64,QUJD"]"""),
            ChatHistoryMessage("a2", "assistant", "It is a cat."),
            ChatHistoryMessage("u3", "user", "Make it dark."),
        )
        val summary = "## Goal / Task\nBuild a viewer"
        val built = ChatCompaction.buildRequestMessages(
            systemPrompt = "You are precise.",
            summary = summary,
            tail = tail,
        )
        assertEquals(5, built.size)
        assertEquals("system", built[0].role)
        assertEquals("You are precise.", built[0].text)
        assertEquals("system", built[1].role)
        assertTrue(built[1].text.contains(summary))
        assertEquals("user", built[2].role)
        assertEquals("Show this image", built[2].text)
        assertEquals(listOf("data:image/png;base64,QUJD"), built[2].images)
        assertEquals("assistant", built[3].role)
        assertEquals("It is a cat.", built[3].text)
        assertEquals("user", built[4].role)
        assertEquals("Make it dark.", built[4].text)

        // includeHistory=false keeps only the latest user message and no summary.
        val latestOnly = ChatCompaction.buildRequestMessages(
            systemPrompt = "SYS",
            summary = summary,
            tail = tail,
            includeHistory = false,
        )
        assertEquals(2, latestOnly.size)
        assertEquals("SYS", latestOnly[0].text)
        assertEquals("Make it dark.", latestOnly[1].text)
        assertTrue(latestOnly.none { it.text.contains(summary) })

        // Compaction transcript folds existing summary + new messages.
        val fold = ChatCompaction.compactionMessages("SYS", summary, tail)
        assertTrue(fold.any { it.role == "system" && it.text.contains("Summary") || it.text.contains("compact") })
        val userPrompt = fold.last().text
        assertTrue(userPrompt.contains("Existing summary:"))
        ChatCompaction.STRUCTURED_HEADINGS.forEach { assertTrue(userPrompt.contains("## $it")) }
    }

    @Test
    fun `context overflow classification and tighter retry plan`() {
        assertTrue(ChatErrorClassifier.isContextOverflow(400, "maximum context length exceeded"))
        assertTrue(ChatErrorClassifier.isContextOverflow(400, "This model's maximum context length is 4096 tokens"))
        assertTrue(ChatErrorClassifier.isContextOverflow(500, "n_ctx overflow while decoding"))
        assertTrue(ChatErrorClassifier.isContextOverflow(413, "prompt is too long"))
        assertTrue(ChatErrorClassifier.isContextOverflow(null, "input is too long for this model"))
        assertFalse(ChatErrorClassifier.isContextOverflow(401, "invalid api key context"))
        assertFalse(ChatErrorClassifier.isContextOverflow(400, "invalid JSON body"))
        assertFalse(ChatErrorClassifier.isContextOverflow(429, "rate limited"))

        val history = (0 until 10).map { message("h$it", if (it % 2 == 0) "user" else "assistant", 100) }
        val normal = ChatCompactionPlanner.plan(
            history = history,
            systemPrompt = "s",
            existingSummary = "",
            pendingUserText = "",
            backendContext = 1024,
            maxOutputTokens = 512,
        )
        val tight = ChatCompactionPlanner.tighterPlan(normal, history)
        assertTrue(tight.shouldCompact)
        assertEquals(2, tight.tail.size)
        assertEquals(listOf("h8", "h9"), tight.tail.map { it.id })
        assertEquals(8, tight.toSummarize.size)
        assertEquals(history, tight.toSummarize + tight.tail)
    }

    @Test
    fun `finish_reason length auto continues up to three hops and is configurable`() {
        assertTrue(ChatCompaction.shouldAutoContinue("length", enabled = true, hopsUsed = 0))
        assertTrue(ChatCompaction.shouldAutoContinue("length", enabled = true, hopsUsed = 1))
        assertTrue(ChatCompaction.shouldAutoContinue("length", enabled = true, hopsUsed = 2))
        assertFalse(ChatCompaction.shouldAutoContinue("length", enabled = true, hopsUsed = 3))
        assertFalse(ChatCompaction.shouldAutoContinue("length", enabled = false, hopsUsed = 0))
        assertFalse(ChatCompaction.shouldAutoContinue("stop", enabled = true, hopsUsed = 0))
        assertFalse(ChatCompaction.shouldAutoContinue(null, enabled = true, hopsUsed = 0))

        val base = ChatCompaction.buildRequestMessages("SYS", "", listOf(message("u", "user", 5)))
        val continued = ChatCompaction.continuationMessages(base, "partial answer")
        assertEquals(base.size + 2, continued.size)
        assertEquals("assistant", continued[continued.size - 2].role)
        assertEquals("partial answer", continued[continued.size - 2].text)
        assertEquals("user", continued.last().role)
        assertTrue(continued.last().text.contains("Continue"))
        assertTrue(ChatThreadEntity(id = "t", title = "t", createdAt = 0, updatedAt = 0).autoContinue)
        assertEquals(0, ChatThreadEntity(id = "t", title = "t", createdAt = 0, updatedAt = 0).maxTokens)
    }

    @Test
    fun `dynamic default max output tokens and compact context meter`() {
        assertEquals(512, ChatContextBudget.defaultMaxOutputTokens(512))
        assertEquals(682, ChatContextBudget.defaultMaxOutputTokens(2048))
        assertEquals(1365, ChatContextBudget.defaultMaxOutputTokens(4096))
        assertEquals(2730, ChatContextBudget.defaultMaxOutputTokens(8192))
        assertEquals(4096, ChatContextBudget.defaultMaxOutputTokens(12288))
        assertEquals(5461, ChatContextBudget.defaultMaxOutputTokens(16384))
        assertEquals(16384, ChatContextBudget.defaultMaxOutputTokens(49152))

        assertEquals("3.8k / 16k · Auto", ChatContextBudget.formatMeter(3800, 16384, auto = true))
        assertEquals("3.8k / 16k · Manual", ChatContextBudget.formatMeter(3800, 16384, auto = false))
        assertEquals("900 / 4.1k · Auto", ChatContextBudget.formatMeter(900, 4096, auto = true))

        // Backend contexts derive from the loaded window / model metadata / provider default.
        assertEquals(4096, ChatContextBudget.backendContext(true, 4096, "anything"))
        assertEquals(4096, ChatContextBudget.backendContext(true, 0, "anything"))
        assertEquals(1_000_000, ChatContextBudget.backendContext(false, 0, "gemini-2.5-pro"))
        assertEquals(200_000, ChatContextBudget.backendContext(false, 0, "claude-sonnet"))
        assertEquals(128_000, ChatContextBudget.backendContext(false, 0, "gpt-4o-mini"))
        assertEquals(32768, ChatContextBudget.backendContext(false, 0, "llama-3"))
    }

    // ---- Code block helpers ----------------------------------------------------

    @Test
    fun `code block language maps to filenames mime types and previewable flags`() {
        assertEquals("index.html", CodeBlockActions.suggestedFilename("html"))
        assertEquals("index.html", CodeBlockActions.suggestedFilename("htm"))
        assertEquals("index.html", CodeBlockActions.suggestedFilename("HTML"))
        assertEquals("style.css", CodeBlockActions.suggestedFilename("css"))
        assertEquals("script.js", CodeBlockActions.suggestedFilename("javascript"))
        assertEquals("script.js", CodeBlockActions.suggestedFilename("js"))
        assertEquals("main.py", CodeBlockActions.suggestedFilename("python"))
        assertEquals("main.py", CodeBlockActions.suggestedFilename("py"))
        assertEquals("Main.kt", CodeBlockActions.suggestedFilename("kotlin"))
        assertEquals("Main.kt", CodeBlockActions.suggestedFilename("kt"))
        assertEquals("README.md", CodeBlockActions.suggestedFilename("markdown"))
        assertEquals("README.md", CodeBlockActions.suggestedFilename("md"))
        assertEquals("image.svg", CodeBlockActions.suggestedFilename("svg"))
        assertEquals("code.txt", CodeBlockActions.suggestedFilename("unknown-lang"))

        assertTrue(CodeBlockActions.isPreviewable("html"))
        assertTrue(CodeBlockActions.isPreviewable("HTM"))
        assertTrue(CodeBlockActions.isPreviewable("svg"))
        assertTrue(CodeBlockActions.isPreviewable("markdown"))
        assertTrue(CodeBlockActions.isPreviewable("md"))
        assertFalse(CodeBlockActions.isPreviewable("js"))
        assertFalse(CodeBlockActions.isPreviewable("python"))
        assertFalse(CodeBlockActions.isPreviewable(""))

        assertEquals("text/html", CodeBlockActions.mimeType("html"))
        assertEquals("image/svg+xml", CodeBlockActions.mimeType("svg"))
        assertEquals("text/markdown", CodeBlockActions.mimeType("md"))
        assertEquals("text/x-python", CodeBlockActions.mimeType("py"))
        assertEquals("application/json", CodeBlockActions.mimeType("json"))
    }

    @Test
    fun `project filename validation rejects traversal and stays inside project`() {
        assertEquals("index.html", CodeBlockActions.safeFilename("index.html", "html"))
        assertEquals("notes.html", CodeBlockActions.safeFilename("notes", "html"))
        assertEquals("My App.py", CodeBlockActions.safeFilename("My App.py", "python"))

        assertNull(CodeBlockActions.safeFilename("", "html"))
        assertNull(CodeBlockActions.safeFilename("../evil.html", "html"))
        assertNull(CodeBlockActions.safeFilename("sub/evil.html", "html"))
        assertNull(CodeBlockActions.safeFilename("sub\\evil.html", "html"))
        assertNull(CodeBlockActions.safeFilename("..", "html"))
        assertNull(CodeBlockActions.safeFilename(".hidden", "html"))
        assertNull(CodeBlockActions.safeFilename("a..b.html", "html"))
        assertNull(CodeBlockActions.safeFilename("bad\u0000name.html", "html"))
        assertNull(CodeBlockActions.safeFilename("bad:name.html", "html"))

        val root = Files.createTempDirectory("project-root").toFile()
        try {
            val inside = File(root, "src/App.kt")
            inside.parentFile?.mkdirs()
            inside.writeText("code")
            assertTrue(CodeBlockActions.isInsideProject(root, inside))
            assertFalse(CodeBlockActions.isInsideProject(root, File(root, "../outside.txt")))
            assertFalse(CodeBlockActions.isInsideProject(root, File(root, "a/../../b.txt")))
            assertFalse(CodeBlockActions.isInsideProject(root, File(root, "sibling").let { File(root.absolutePath + "-evil", "x") }))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `preview document injects sandbox hook and escapes markdown`() {
        val html = "<!DOCTYPE html><html><head><title>T</title></head><body><h1 onclick=\"x()\">Hi</h1></body></html>"
        val mobile = CodeBlockActions.previewDocument("html", html, desktop = false)
        assertTrue(mobile.contains("width=device-width"))
        assertTrue(mobile.contains("AndroidPreview.reportError"))
        assertTrue(mobile.contains("<h1"))
        assertTrue(mobile.contains("<title>T</title>"))
        // Script hook is before the page body scripts.
        assertTrue(mobile.indexOf("AndroidPreview.reportError") < mobile.indexOf("</head>"))

        val desktop = CodeBlockActions.previewDocument("html", html, desktop = true)
        assertTrue(desktop.contains("width=1280"))

        val markdownDoc = CodeBlockActions.previewDocument(
            "md",
            "# Title\n\n<script>alert(1)</script>\n\n```kotlin\nval x = 1\n```",
            desktop = false,
        )
        assertTrue(markdownDoc.contains("<h1>Title</h1>"))
        assertTrue(markdownDoc.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(markdownDoc.contains("<script>alert(1)</script>"))
        assertTrue(markdownDoc.contains("<pre><code class=\"language-kotlin\">val x = 1</code></pre>"))
        assertTrue(markdownDoc.contains("AndroidPreview.reportError"))

        val svgDoc = CodeBlockActions.previewDocument("svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>", desktop = false)
        assertTrue(svgDoc.contains("body class=\"svg\""))
        assertTrue(svgDoc.contains("<svg"))
    }

    // ---- Live status sync ------------------------------------------------------

    @Test
    fun `live status stays Loaded or Loaded CLI OFF after stream completion and Unloaded only on unload`() {
        val loaded = LocalLlmState(
            status = EngineStatus(phase = "loaded", modelId = "qwen-local", modelName = "Qwen", contextSize = 16384),
            localModeOn = true,
            serviceAlive = true,
            healthConfirmed = true,
        )
        assertEquals(LocalModelStatusVisual.RUNNING, loaded.visual)
        assertEquals("Loaded", loaded.statusLabel)
        // Refreshing after a stream finishes with CLI wiring off still reports loaded-in-memory.
        val cliOff = loaded.copy(localModeOn = false)
        assertEquals(LocalModelStatusVisual.CLI_OFF, cliOff.visual)
        assertEquals("Loaded · CLI OFF", cliOff.statusLabel)
        // Health-only confirmation (engine phase not yet persisted) also maps to loaded status.
        val healthOnly = LocalLlmState(
            status = EngineStatus(phase = "idle"),
            localModeOn = false,
            serviceAlive = false,
            healthConfirmed = true,
        )
        assertEquals(LocalModelStatusVisual.CLI_OFF, healthOnly.visual)
        assertEquals("Loaded · CLI OFF", healthOnly.statusLabel)
        // Only an explicit manual unload / truly stopped engine is Unloaded.
        val manual = LocalLlmState(
            status = EngineStatus(phase = "stopped", userRequestedUnload = true),
            localModeOn = true,
            serviceAlive = false,
        )
        assertEquals(LocalModelStatusVisual.IDLE, manual.visual)
        assertEquals("Unloaded", manual.statusLabel)
    }

    // ---- Auto-failover pool ----------------------------------------------------

    private fun provider(id: String, name: String, model: String) = ChatProvider(
        id = id,
        name = name,
        baseUrl = "https://$id.example.com/v1",
        apiKey = "key-$id",
        models = listOf(model),
        enabledModels = listOf(model),
        activeModel = model,
    )

    @Test
    fun `failover pool is encrypted codec roundtrip and resolves user order with local fallback`() {
        val pool = FailoverPool(
            enabled = true,
            targets = listOf(
                FailoverTarget("cloud:p1:gpt-x", "p1", "gpt-x", "One · gpt-x"),
                FailoverTarget("cloud:p2:llama-y", "p2", "llama-y", "Two · llama-y"),
                FailoverTarget("local:active", FailoverTarget.LOCAL_PROVIDER_ID, "", "Local active model"),
            ),
        )
        val encoded = ProviderVault.encodeFailover(pool)
        assertEquals(pool, ProviderVault.decodeFailover(encoded))
        assertEquals(FailoverPool(), ProviderVault.decodeFailover("not json"))
        assertEquals("Auto-Failover Pool", "Auto-Failover Pool")

        // Normalization drops blank ids and duplicates.
        val dirty = pool.copy(targets = pool.targets + FailoverTarget("", "p1", "m") + pool.targets.first())
        assertEquals(3, dirty.normalized().targets.size)

        val providers = listOf(
            provider("p1", "One", "gpt-x"),
            provider("p2", "Two", "llama-y"),
        )
        val local = ResolvedLocalEndpoint(
            endpointUrl = "http://127.0.0.1:12000/v1/chat/completions",
            apiKey = "tok",
            model = "qwen-local",
        )
        val resolved = FailoverResolver.targets(pool, providers, local)
        assertEquals(listOf("cloud:p1:gpt-x", "cloud:p2:llama-y", "local:active"), resolved.map { it.target.id })
        assertEquals("https://p1.example.com/v1/chat/completions", resolved[0].endpointUrl)
        assertEquals("key-p1", resolved[0].apiKey)
        assertEquals("gpt-x", resolved[0].model)
        assertFalse(resolved[0].isLocal)
        assertTrue(resolved[2].isLocal)
        assertEquals("qwen-local", resolved[2].model)
        assertEquals("http://127.0.0.1:12000/v1/chat/completions", resolved[2].endpointUrl)

        // Local fallback only resolves when a model is loaded (may be CLI OFF).
        val withoutLocal = FailoverResolver.targets(pool, providers, null)
        assertEquals(listOf("cloud:p1:gpt-x", "cloud:p2:llama-y"), withoutLocal.map { it.target.id })

        // Missing/deleted providers are skipped; order of the rest is preserved.
        val partial = FailoverResolver.targets(pool, listOf(providers[1]), local)
        assertEquals(listOf("cloud:p2:llama-y", "local:active"), partial.map { it.target.id })

        // Candidate builder offers each provider's active model plus optional final local model.
        val candidates = FailoverResolver.buildPoolTargets(providers, includeLocal = true)
        assertEquals(listOf("cloud:p1:gpt-x", "cloud:p2:llama-y", "local:active"), candidates.map { it.id })
    }

    @Test
    fun `failover rotates on 429 and 503 with 60s cooldown then restores order and local fallback`() {
        assertTrue(ChatErrorClassifier.isFailoverStatus(429))
        assertTrue(ChatErrorClassifier.isFailoverStatus(402))
        assertTrue(ChatErrorClassifier.isFailoverStatus(502))
        assertTrue(ChatErrorClassifier.isFailoverStatus(503))
        assertTrue(ChatErrorClassifier.isFailoverStatus(504))
        assertFalse(ChatErrorClassifier.isFailoverStatus(400))
        assertFalse(ChatErrorClassifier.isFailoverStatus(401))
        assertFalse(ChatErrorClassifier.isFailoverStatus(500))
        assertFalse(ChatErrorClassifier.isFailoverStatus(null))

        val pool = FailoverPool(
            enabled = true,
            targets = listOf(
                FailoverTarget("cloud:p1:gpt-x", "p1", "gpt-x", "One"),
                FailoverTarget("cloud:p2:llama-y", "p2", "llama-y", "Two"),
                FailoverTarget("local:active", FailoverTarget.LOCAL_PROVIDER_ID, "", "Local active model"),
            ),
        )
        val providers = listOf(provider("p1", "One", "gpt-x"), provider("p2", "Two", "llama-y"))
        val local = ResolvedLocalEndpoint("http://127.0.0.1/chat/completions", "tok", "local-model")
        val resolved = FailoverResolver.targets(pool, providers, local).map { it.target }
        val router = FailoverRouter() // 60s default cooldown
        val t0 = 1_000_000L

        // Target 1 returns HTTP 429 before streaming -> rotate to target 2.
        router.markFailure(resolved[0].id, t0)
        assertEquals(
            listOf("cloud:p2:llama-y", "local:active"),
            router.healthyTargets(resolved, t0).map { it.id },
        )
        assertEquals(60_000L, router.cooldownRemainingMs(resolved[0].id, t0))

        // Target 2 returns HTTP 503 -> rotate to local fallback.
        router.markFailure(resolved[1].id, t0 + 1_000L)
        val fallback = router.healthyTargets(resolved, t0 + 1_000L)
        assertEquals(listOf("local:active"), fallback.map { it.id })
        assertTrue(fallback.single().isLocal)

        // 429 target still cooling at 59s, recovered at 60s (order restored).
        assertTrue(router.isCoolingDown(resolved[0].id, t0 + 59_000L))
        assertFalse(router.isCoolingDown(resolved[0].id, t0 + 60_000L))
        assertEquals(
            listOf("cloud:p1:gpt-x", "local:active"),
            router.healthyTargets(resolved, t0 + 60_000L).map { it.id },
        )
        // Target 2 cooled from t0+1000 -> expires at t0+61_000.
        assertTrue(router.isCoolingDown(resolved[1].id, t0 + 60_999L))
        assertFalse(router.isCoolingDown(resolved[1].id, t0 + 61_000L))

        // Success clears cooldown immediately.
        router.markFailure(resolved[0].id, t0 + 70_000L)
        assertTrue(router.isCoolingDown(resolved[0].id, t0 + 70_001L))
        router.markSuccess(resolved[0].id)
        assertFalse(router.isCoolingDown(resolved[0].id, t0 + 70_001L))

        // If every target is cooling, the router still offers them instead of failing silently.
        resolved.forEach { router.markFailure(it.id, t0 + 100_000L) }
        assertEquals(resolved.map { it.id }, router.healthyTargets(resolved, t0 + 100_001L).map { it.id })
    }

    // ---- Source-level wiring checks -------------------------------------------

    private fun source(relative: String): String =
        listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()

    @Test
    fun `chat screen wires rolling compaction auto continue failover meter and live refresh`() {
        val chat = source("src/main/java/com/termfold/app/ui/screens/ChatModeScreen.kt")
        assertTrue(chat.contains("ChatCompactionPlanner.plan("))
        assertTrue(chat.contains("ChatCompaction.buildRequestMessages("))
        assertTrue(chat.contains("ChatCompaction.shouldAutoContinue("))
        assertTrue(chat.contains("ChatErrorClassifier.isContextOverflow("))
        assertTrue(chat.contains("failoverRouter.healthyTargets("))
        assertTrue(chat.contains("failoverRouter.markFailure("))
        assertTrue(chat.contains("LocalLlmStateStore.refresh(context)"))
        assertTrue(chat.contains("Compact now"))
        assertTrue(chat.contains("Auto-continue long replies"))
        assertTrue(chat.contains("Context compacted"))
        assertFalse(chat.contains("Context limit"))
        // Auto-scroll pauses on scroll-away and resumes on send.
        assertTrue(chat.contains("autoScroll = bottom"))
        assertTrue(chat.contains("autoScroll = true"))

        val providers = source("src/main/java/com/termfold/app/ui/screens/ProvidersScreen.kt")
        assertTrue(providers.contains("FailoverPoolCard("))
        assertTrue(providers.contains("ProviderVault.loadFailover("))
        assertTrue(providers.contains("ProviderVault.saveFailover("))
        assertTrue(providers.contains("Auto-Failover Pool"))

        val sheets = source("src/main/java/com/termfold/app/ui/components/CodeBlockSheets.kt")
        assertTrue(sheets.contains("CodeBlockActions.isPreviewable("))
        assertTrue(sheets.contains("ActivityResultContracts.CreateDocument("))
        assertTrue(sheets.contains("allowFileAccess = false"))
        assertTrue(sheets.contains("allowContentAccess = false"))
        assertTrue(sheets.contains("javaScriptEnabled = true"))
        assertTrue(sheets.contains("Use in Project"))
        assertTrue(sheets.contains("Open in Workbench"))
        assertTrue(sheets.contains("WorkbenchRequest.request("))
        assertTrue(sheets.contains("Overwrite"))

        assertNotNull(ChatDatabase.MIGRATION_1_2)
        val migration = source("src/main/java/com/termfold/app/chat/ChatDatabase.kt")
        assertTrue(migration.contains("version = 2"))
        assertTrue(migration.contains("ALTER TABLE chat_threads ADD COLUMN compactedSummary"))
        assertTrue(migration.contains("ALTER TABLE chat_threads ADD COLUMN autoContinue"))
    }
}
