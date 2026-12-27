package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuntimeSettingsTest {

    private fun card(
        id: String = "qwen35-4b",
        name: String = "Qwen3.5 4B",
        family: String = "Qwen3.5",
        engine: EngineKind = EngineKind.LLAMA_CPP,
        supportsVision: Boolean = false,
        defaultBackend: BackendPreference = BackendPreference.CPU,
        defaultContext: Int = 4096,
        tags: List<String> = listOf("MoE"),
        isMoe: Boolean = true,
        expertCount: Int = 8,
    ) = LocalModelCatalogEntry(
        id = id,
        name = name,
        family = family,
        engine = engine,
        summary = "test model",
        variants = listOf(
            LocalModelVariant(
                id = "q4_k_m",
                label = "Q4_K_M",
                files = listOf(
                    CatalogFile(
                        "Qwen3.5-4B-Q4_K_M.gguf",
                        "https://huggingface.co/test/qwen35-4b-Q4_K_M.gguf",
                        4_000_000_000L,
                    ),
                ),
            ),
        ),
        supportsVision = supportsVision,
        defaultBackend = defaultBackend,
        defaultContext = defaultContext,
        license = "Apache-2.0",
        sourceUrl = "https://huggingface.co/test/qwen35-4b",
        tags = tags,
        isMoe = isMoe,
        expertCount = expertCount,
    )

    @Test
    fun `catalog variant and downloaded or matched entries share one canonical key`() {
        val model = card()
        val variant = model.variants.single()
        val key = RuntimeSettingsKeys.forCatalog(model, variant)
        assertEquals("catalog:qwen35-4b:q4_k_m", key)
        assertEquals(RuntimeSettingsKeys.catalog("qwen35-4b", "q4_k_m"), key)

        val downloaded = LocalModelEntry(
            id = "downloaded-1",
            name = "Qwen3.5 4B · Q4_K_M",
            engine = EngineKind.LLAMA_CPP,
            path = "/storage/emulated/0/AKN ForgeFactory/gguf/Qwen3.5-4B-Q4_K_M.gguf",
            sizeBytes = 4_000_000_000L,
            source = "downloaded",
            curatedId = model.id,
            variantId = variant.id,
            variantLabel = variant.label,
            family = model.family,
            quant = "Q4_K_M",
        )
        val downloadedProfile = EntryRuntimeProfiles.profile(
            entry = downloaded,
            catalog = listOf(model),
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            availableStorageBytes = 100L * 1024 * 1024 * 1024,
        )
        assertEquals(key, downloadedProfile.key)
        assertEquals(variant, downloadedProfile.matchedVariant)

        val matched = LocalModelEntry(
            id = "scanned-1",
            name = "Qwen3.5 4B · Q4_K_M",
            engine = EngineKind.LLAMA_CPP,
            path = "/storage/emulated/0/AKN ForgeFactory/Qwen3.5-4B-Q4_K_M.gguf",
            sizeBytes = 4_000_000_000L,
            source = "external",
            family = "Qwen3.5",
            quant = "Q4_K_M",
            variantLabel = "Q4_K_M",
        )
        val matchedProfile = EntryRuntimeProfiles.profile(
            entry = matched,
            catalog = listOf(model),
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            availableStorageBytes = 100L * 1024 * 1024 * 1024,
        )
        assertEquals(key, matchedProfile.key)
        assertEquals(model.id, matchedProfile.matchedCard?.id)
        assertEquals(key, RuntimeSettingsKeys.forEntry(matched, listOf(model)))

        val unmatched = LocalModelEntry(
            id = "custom-local",
            name = "Tiny Custom",
            engine = EngineKind.LLAMA_CPP,
            path = "/storage/emulated/0/Download/tiny.gguf",
            sizeBytes = 10_000_000L,
        )
        val unmatchedProfile = EntryRuntimeProfiles.profile(unmatched, listOf(model))
        assertEquals("entry:custom-local", unmatchedProfile.key)
        assertEquals("catalog:qwen35-4b:q4_k_m", RuntimeSettingsKeys.parseCatalogKey(key)?.let {
            RuntimeSettingsKeys.catalog(it.first, it.second)
        })
        assertNull(RuntimeSettingsKeys.parseCatalogKey("entry:custom-local"))
    }

    @Test
    fun `catalog and ready entry edits resolve immediately through the shared stored settings`() {
        val model = card()
        val variant = model.variants.single()
        val key = RuntimeSettingsKeys.forCatalog(model, variant)
        val temp = Files.createTempDirectory("runtime-settings-sync").toFile()
        try {
            val store = RuntimeSettingsStore(File(temp, "local_llm/runtime_settings.json"))
            var cached = store.load()
            fun update(settingsKey: String, transform: (ModelRuntimeSettings) -> ModelRuntimeSettings) {
                val next = transform(cached[settingsKey] ?: ModelRuntimeSettings())
                if (next.isDefault) cached = cached - settingsKey else cached = cached + (settingsKey to next)
                store.put(settingsKey, next)
            }

            // Catalog card Tune panel changes hardware/context/thinking/MoE settings.
            update(key) {
                it.withHardwareMode(BackendPreference.HYBRID)
                    .withContextSize(8192)
                    .withThinkingMode(true)
                    .withMoeStreaming(false)
                    .withNCpuMoe(16)
                    .withMoeCacheMib(1024)
            }
            val entry = LocalModelEntry(
                id = "ready",
                name = "Qwen3.5 4B · Q4_K_M",
                engine = EngineKind.LLAMA_CPP,
                path = "/storage/Qwen3.5-4B-Q4_K_M.gguf",
                sizeBytes = 4_000_000_000L,
                source = "downloaded",
                curatedId = model.id,
                variantId = variant.id,
                variantLabel = variant.label,
                family = "Qwen3.5",
                quant = "Q4_K_M",
            )
            val profile = EntryRuntimeProfiles.profile(
                entry,
                listOf(model),
                totalRamBytes = 12L * 1024 * 1024 * 1024,
                availableStorageBytes = 100L * 1024 * 1024 * 1024,
            )
            val onReady = EntryRuntimeProfiles.resolve(profile, store.load()[profile.key])
            assertEquals(BackendPreference.HYBRID, onReady.hardwareMode)
            assertEquals(8192, onReady.contextSize)
            assertTrue(onReady.thinkingMode)
            assertFalse(onReady.moeStreaming)
            assertEquals(16, onReady.nCpuMoe)
            assertEquals(1024, onReady.moeCacheMib)

            // Ready entry Tune panel flips values; the catalog card resolves the same persisted map.
            store.put(
                profile.key,
                ModelRuntimeSettings(
                    hardwareMode = BackendPreference.CPU,
                    contextSize = 4096,
                    thinkingMode = false,
                    precision = "high",
                    moeStreaming = true,
                    nCpuMoe = 32,
                    moeCacheMib = 256,
                ),
            )
            val reloaded = store.load()
            val onCatalog = RuntimeSettingsResolver.resolve(
                stored = reloaded[key],
                defaultBackend = BackendPreference.AUTO,
                defaultContext = model.defaultContext,
                defaultIncludeVision = false,
                engine = model.engine,
                supportsThinking = true,
                isMoe = true,
                streamingEligible = true,
                npuSupported = false,
            )
            assertEquals(BackendPreference.CPU, onCatalog.hardwareMode)
            assertEquals(4096, onCatalog.contextSize)
            assertFalse(onCatalog.thinkingMode)
            assertEquals("high", onCatalog.precision)
            assertTrue(onCatalog.moeStreaming)
            assertEquals(32, onCatalog.nCpuMoe)
            assertEquals(256, onCatalog.moeCacheMib)
            val onReadyAgain = EntryRuntimeProfiles.resolve(profile, reloaded[profile.key])
            assertEquals(onCatalog, onReadyAgain)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `resolver clamps context and filters unsupported controls per engine`() {
        val defaults = RuntimeSettingsResolver.resolve(
            stored = null,
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 4096,
            defaultIncludeVision = true,
            engine = EngineKind.LLAMA_CPP,
            supportsThinking = true,
            isMoe = true,
            streamingEligible = true,
            npuSupported = false,
        )
        assertEquals(BackendPreference.AUTO, defaults.hardwareMode)
        assertEquals(4096, defaults.contextSize)
        assertFalse(defaults.thinkingMode)
        assertTrue(defaults.includeVision)
        assertEquals("low", defaults.precision)
        assertTrue(defaults.moeStreaming)
        assertEquals(0, defaults.nCpuMoe)
        assertEquals(ModelRuntimeSettings.DEFAULT_MOE_CACHE_MIB, defaults.moeCacheMib)

        val chosen = RuntimeSettingsResolver.resolve(
            stored = ModelRuntimeSettings(
                hardwareMode = BackendPreference.HYBRID,
                contextSize = 3500,
                thinkingMode = true,
                includeVision = false,
                precision = "high",
                moeStreaming = false,
                nCpuMoe = 16,
                moeCacheMib = 1024,
            ),
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 4096,
            defaultIncludeVision = true,
            engine = EngineKind.LLAMA_CPP,
            supportsThinking = true,
            isMoe = true,
            streamingEligible = true,
            npuSupported = false,
        )
        assertEquals(BackendPreference.HYBRID, chosen.hardwareMode)
        assertEquals(3584, chosen.contextSize)
        assertTrue(chosen.thinkingMode)
        assertFalse(chosen.includeVision)
        assertEquals("high", chosen.precision)
        assertFalse(chosen.moeStreaming)
        assertEquals(16, chosen.nCpuMoe)
        assertEquals(1024, chosen.moeCacheMib)

        // LiteRT/other engines clamp Hybrid to GPU, gate NPU on availability and never expose MoE.
        val lite = RuntimeSettingsResolver.resolve(
            stored = ModelRuntimeSettings(
                hardwareMode = BackendPreference.HYBRID,
                contextSize = 99_999,
                thinkingMode = true,
                precision = "bogus",
                moeStreaming = true,
                nCpuMoe = 32,
                moeCacheMib = 1024,
            ),
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 4096,
            defaultIncludeVision = false,
            engine = EngineKind.LITERT_LM,
            supportsThinking = false,
            isMoe = false,
            streamingEligible = false,
            npuSupported = false,
        )
        assertEquals(BackendPreference.GPU, lite.hardwareMode)
        assertEquals(ModelRuntimeSettings.MAX_CONTEXT, lite.contextSize)
        assertFalse(lite.thinkingMode)
        assertEquals("low", lite.precision)
        assertFalse(lite.moeStreaming)
        assertEquals(0, lite.nCpuMoe)
        assertEquals(0, lite.moeCacheMib)

        val npu = RuntimeSettingsResolver.resolve(
            stored = ModelRuntimeSettings(hardwareMode = BackendPreference.NPU, contextSize = 100),
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 4096,
            defaultIncludeVision = false,
            engine = EngineKind.LITERT_LM,
            supportsThinking = false,
            isMoe = false,
            streamingEligible = false,
            npuSupported = false,
        )
        assertEquals(BackendPreference.AUTO, npu.hardwareMode)
        assertEquals(ModelRuntimeSettings.MIN_CONTEXT, npu.contextSize)

        val npuAllowed = RuntimeSettingsResolver.resolve(
            stored = ModelRuntimeSettings(hardwareMode = BackendPreference.NPU),
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 4096,
            defaultIncludeVision = false,
            engine = EngineKind.LITERT_LM,
            supportsThinking = false,
            isMoe = false,
            streamingEligible = false,
            npuSupported = true,
        )
        assertEquals(BackendPreference.NPU, npuAllowed.hardwareMode)
        assertEquals(3584, RuntimeSettingsResolver.clampContext(3500))
        assertEquals(2048, RuntimeSettingsResolver.clampContext(10))
        assertEquals(32768, RuntimeSettingsResolver.clampContext(65_536))
        assertEquals(4096, RuntimeSettingsResolver.clampContext(65_536, maxContext = 4096))
        assertEquals(16384, RuntimeSettingsResolver.clampContext(65_536, maxContext = 16384))
    }

    @Test
    fun `device-aware context policy targets 16k on high RAM and 4k on 8 GB devices`() {
        val gib = 1024L * 1024L * 1024L
        // 16 GB flagship (iQOO 13 class): 16k default, slider up to 32k.
        assertTrue(ContextPolicy.isHighRam(16L * gib))
        assertEquals(16384, ContextPolicy.defaultContextForRam(16L * gib))
        assertEquals(32768, ContextPolicy.maxContextForRam(16L * gib))

        // Exactly 12 GB threshold also qualifies for high-RAM defaults.
        assertTrue(ContextPolicy.isHighRam(12L * gib))
        assertEquals(16384, ContextPolicy.defaultContextForRam(12L * gib))
        assertEquals(32768, ContextPolicy.maxContextForRam(12L * gib))

        // 8 GB tablet (and 8.5 GB boundary): 4k default and 4k max.
        assertTrue(ContextPolicy.isLowRam(8L * gib))
        assertEquals(4096, ContextPolicy.defaultContextForRam(8L * gib))
        assertEquals(4096, ContextPolicy.maxContextForRam(8L * gib))
        val boundary = (8.5 * gib).toLong()
        assertTrue(ContextPolicy.isLowRam(boundary))
        assertEquals(4096, ContextPolicy.defaultContextForRam(boundary))
        assertEquals(4096, ContextPolicy.maxContextForRam(boundary))

        // Mid-range devices land at 8k default / 16k max.
        val mid = 10L * gib
        assertFalse(ContextPolicy.isHighRam(mid))
        assertFalse(ContextPolicy.isLowRam(mid))
        assertEquals(8192, ContextPolicy.defaultContextForRam(mid))
        assertEquals(16384, ContextPolicy.maxContextForRam(mid))

        // Unknown RAM never claims high-RAM limits.
        assertEquals(4096, ContextPolicy.defaultContextForRam(0L))
        assertEquals(16384, ContextPolicy.maxContextForRam(0L))

        // 1-tap "Reduce context to 4k" action chip targets 4k from any larger context.
        assertEquals(4096, PreflightGuard.reduceTo4kContext(16384))
        assertEquals(4096, PreflightGuard.reduceTo4kContext(32768))
        assertEquals(4096, PreflightGuard.reduceTo4kContext(8192))
        assertNull(PreflightGuard.reduceTo4kContext(4096))
        assertNull(PreflightGuard.reduceTo4kContext(2048))
    }

    @Test
    fun `speculative decoding defaults off and only applies to LiteRT GPU modes`() {
        val defaults = RuntimeSettingsResolver.resolve(
            stored = null,
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 4096,
            defaultIncludeVision = false,
            engine = EngineKind.LITERT_LM,
            supportsThinking = false,
            isMoe = false,
            streamingEligible = false,
            npuSupported = false,
        )
        assertFalse(defaults.speculativeDecoding)

        fun resolveFor(
            engine: EngineKind,
            backend: BackendPreference,
            stored: ModelRuntimeSettings?,
        ) = RuntimeSettingsResolver.resolve(
            stored = stored,
            defaultBackend = backend,
            defaultContext = 4096,
            defaultIncludeVision = false,
            engine = engine,
            supportsThinking = false,
            isMoe = false,
            streamingEligible = false,
            npuSupported = true,
        ).speculativeDecoding

        // On, persisted setting enables MTP for LiteRT GPU/Hybrid/Auto.
        assertTrue(resolveFor(EngineKind.LITERT_LM, BackendPreference.GPU, ModelRuntimeSettings(speculativeDecoding = true)))
        assertTrue(resolveFor(EngineKind.LITERT_LM, BackendPreference.AUTO, ModelRuntimeSettings(speculativeDecoding = true)))
        assertTrue(
            resolveFor(
                EngineKind.LITERT_LM,
                BackendPreference.HYBRID,
                ModelRuntimeSettings(speculativeDecoding = true),
            ),
        )
        // CPU and NPU never enable GPU speculative decoding.
        assertFalse(resolveFor(EngineKind.LITERT_LM, BackendPreference.CPU, ModelRuntimeSettings(speculativeDecoding = true)))
        assertFalse(resolveFor(EngineKind.LITERT_LM, BackendPreference.NPU, ModelRuntimeSettings(speculativeDecoding = true)))
        // Other engines ignore the LiteRT-only toggle.
        assertFalse(resolveFor(EngineKind.LLAMA_CPP, BackendPreference.GPU, ModelRuntimeSettings(speculativeDecoding = true)))

        // Persistence round-trips the toggle and cleared defaults are removed from disk.
        val stored = ModelRuntimeSettings(speculativeDecoding = true)
        assertNotNull(stored.toJson().opt("speculativeDecoding"))
        assertTrue(ModelRuntimeSettings.fromJson(stored.toJson()).speculativeDecoding == true)
        assertTrue(stored.isDefault.not())
        assertFalse(ModelRuntimeSettings.fromJson(org.json.JSONObject("{}")).speculativeDecoding == true)

        // Config builder forwards the toggle into the LiteRT engine spec.
        val spec = LiteRtConfigBuilder.build(
            LoadConfig(
                modelPath = "/models/gemma.litertlm",
                modelId = "gemma",
                engine = EngineKind.LITERT_LM,
                backend = BackendPreference.GPU,
                speculativeDecoding = true,
            ),
        )
        assertTrue(spec.speculativeDecoding)
        assertFalse(
            LiteRtConfigBuilder.build(
                LoadConfig(
                    modelPath = "/models/gemma.litertlm",
                    modelId = "gemma",
                    engine = EngineKind.LITERT_LM,
                    backend = BackendPreference.GPU,
                ),
            ).speculativeDecoding,
        )
    }

    @Test
    fun `runtime settings store persists sorted json removes defaults and survives corrupt files`() {
        val temp = Files.createTempDirectory("runtime-store").toFile()
        try {
            val file = File(temp, "local_llm/runtime_settings.json")
            val store = RuntimeSettingsStore(file)
            assertTrue(store.load().isEmpty())

            val keyA = "catalog:qwen35-4b:q4_k_m"
            val keyB = "catalog:gemma4:e2b"
            store.put(
                keyA,
                ModelRuntimeSettings(
                    hardwareMode = BackendPreference.CPU,
                    contextSize = 2048,
                    thinkingMode = true,
                ),
            )
            store.put(keyB, ModelRuntimeSettings(hardwareMode = BackendPreference.GPU))
            val loaded = store.load()
            assertEquals(setOf(keyA, keyB), loaded.keys)
            assertEquals(2048, loaded[keyA]?.contextSize)
            assertTrue(loaded[keyA]?.thinkingMode == true)
            assertFalse(file.readText().contains(".tmp"))
            val encoded = RuntimeSettingsStore.encode(loaded)
            assertTrue(encoded.contains("gemma4"))
            assertTrue(encoded.contains("qwen35"))
            assertFalse(File(file.parentFile, file.name + ".tmp").exists())

            // Writing default values removes the key from disk.
            store.put(keyB, ModelRuntimeSettings())
            assertFalse(store.load().containsKey(keyB))
            assertTrue(store.load().containsKey(keyA))

            store.replaceAll(
                mapOf(
                    keyB to ModelRuntimeSettings(contextSize = 8192),
                    keyA to ModelRuntimeSettings(),
                ),
            )
            assertEquals(setOf(keyB), store.load().keys)
            assertEquals(8192, store.load()[keyB]?.contextSize)

            // JSON aliases: backend is read as hardwareMode, invalid values are ignored.
            val parsed = ModelRuntimeSettings.fromJson(
                org.json.JSONObject("""{"backend":"gpu","contextSize":4096,"precision":"HIGH"}"""),
            )
            assertEquals(BackendPreference.GPU, parsed.hardwareMode)
            assertEquals("high", parsed.precision)
            assertTrue(parsed.toJson().has("hardwareMode"))
            assertTrue(parsed.toJson().has("backend"))
            assertFalse(parsed.isDefault)

            file.writeText("{not json")
            assertTrue(store.load().isEmpty())
            assertTrue(RuntimeSettingsStore.readText("").isEmpty())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `entry runtime profile exposes thinking vision MoE and NPU capability defaults`() {
        val moeLite = card(
            id = "lite-moe",
            name = "Gemma 4 MoE",
            family = "Gemma 4",
            engine = EngineKind.LITERT_LM,
            supportsVision = true,
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 8192,
        )
        val entry = LocalModelEntry(
            id = "lite-entry",
            name = "Gemma 4 MoE · Q4_K_M",
            engine = EngineKind.LITERT_LM,
            path = "/storage/Gemma-4.litertlm",
            sizeBytes = 4_000_000_000L,
            curatedId = moeLite.id,
            variantId = moeLite.variants.single().id,
            variantLabel = moeLite.variants.single().label,
            supportsVision = true,
            defaultBackend = BackendPreference.AUTO,
            defaultContext = 8192,
        )
        val profile = EntryRuntimeProfiles.profile(
            entry = entry,
            catalog = listOf(moeLite),
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            availableStorageBytes = 100L * 1024 * 1024 * 1024,
            npuAvailable = true,
        )
        assertEquals(EngineKind.LITERT_LM, profile.engine)
        assertTrue(profile.npuSupported)
        assertTrue(profile.visionAvailable)
        assertFalse("vision toggle is opt-in and defaults OFF", profile.defaultIncludeVision)
        assertEquals(BackendPreference.AUTO, profile.defaultBackend)
        // 12 GB device => device-aware 16k default and 32k slider cap override entry/catalog 8k.
        assertEquals(16384, profile.defaultContext)
        assertEquals(32768, profile.maxContext)
        assertFalse(profile.isMoe)
        assertFalse(profile.streamingEligible)

        val resolved = EntryRuntimeProfiles.resolve(
            profile,
            ModelRuntimeSettings(hardwareMode = BackendPreference.NPU, includeVision = false),
        )
        assertEquals(BackendPreference.NPU, resolved.hardwareMode)
        assertFalse(resolved.includeVision)
        assertEquals(16384, resolved.contextSize)
        assertNotNull(profile.matchedCard)
        assertNotNull(profile.matchedVariant)

        // 8 GB tablet entry keeps the 4k default and slider cap unless the user overrides it.
        val lowProfile = EntryRuntimeProfiles.profile(
            entry = entry,
            catalog = listOf(moeLite),
            totalRamBytes = 8L * 1024 * 1024 * 1024,
            availableStorageBytes = 100L * 1024 * 1024 * 1024,
            npuAvailable = true,
        )
        assertEquals(4096, lowProfile.defaultContext)
        assertEquals(4096, lowProfile.maxContext)
        assertEquals(
            4096,
            EntryRuntimeProfiles.resolve(
                lowProfile,
                ModelRuntimeSettings(contextSize = 16384),
            ).contextSize,
        )

        // Without RAM info the catalog/entry default is preserved.
        val unknownRamProfile = EntryRuntimeProfiles.profile(
            entry = entry,
            catalog = listOf(moeLite),
            totalRamBytes = 0L,
            availableStorageBytes = 0L,
        )
        assertEquals(8192, unknownRamProfile.defaultContext)
        assertEquals(ModelRuntimeSettings.MAX_CONTEXT, unknownRamProfile.maxContext)
    }

    @Test
    fun `Local Models screen wires shared settings Tune panel and preflight step-down for both cards`() {
        val source = listOf(
            File("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt"),
            File("app/src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt"),
        ).first { it.isFile }.readText()

        assertTrue(source.contains("RuntimeSettingsStore(app)"))
        assertTrue(source.contains("RuntimeSettingsKeys.forCatalog(card, it)"))
        assertTrue(source.contains("EntryRuntimeProfiles.profile("))
        assertTrue(source.contains("EntryRuntimeProfiles.resolve(profile, runtimeSettings[profile.key])"))
        assertTrue(source.contains("runtimeSettingsStore.replaceAll(next)"))
        assertTrue(source.contains("preflight.needsLowRamConfirmation"))
        assertTrue(source.contains("PreflightGuard.stepDownContext("))
        assertTrue(source.contains("PreflightGuard.reduceTo4kContext("))
        assertTrue(source.contains("R.string.local_models_reduce_context"))
        assertTrue(source.contains("onClick = { updateSettings { it.withContextSize(steppedContext) } }"))
        assertTrue(source.contains("R.string.local_models_load_anyway"))
        assertEquals(
            "both cards click the tune pill",
            2,
            Regex("""tuneExpanded = !tuneExpanded""").findAll(source).count(),
        )
        val importedSection = source.substring(
            source.indexOf("private fun ImportedModelCard("),
            source.indexOf("private fun FamilyModelCard("),
        )
        val familySection = source.substringAfter("private fun FamilyModelCard(")
        assertTrue(importedSection.contains("RuntimeTunePanel("))
        assertTrue(familySection.contains("RuntimeTunePanel("))
        assertTrue(importedSection.contains("updateSettings { it.withHardwareMode(mode) }"))
        assertTrue(importedSection.contains("onClick = onLoad"))
        assertTrue(importedSection.contains("preflight.canLoad"))
        assertTrue(familySection.contains("updateSettings { it.withHardwareMode(mode) }"))
        assertTrue(familySection.contains("resolved,"))
        assertTrue(source.contains("entry.toLoadConfig("))
        assertTrue(source.contains("contextSize = resolved.contextSize"))
        assertTrue(source.contains("backend = resolved.hardwareMode"))
        assertTrue(source.contains("thinkingMode = resolved.thinkingMode"))
        assertTrue(source.contains("moeStreaming = resolved.moeStreaming"))
    }
}
