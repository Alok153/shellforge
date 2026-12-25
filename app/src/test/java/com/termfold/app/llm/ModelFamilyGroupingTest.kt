package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFamilyGroupingTest {

    private fun card(
        id: String,
        name: String,
        family: String = "Qwen3",
        engine: EngineKind = EngineKind.LLAMA_CPP,
        size: Long = 1_000_000_000L,
        quant: String = "Q4_K_M",
        variants: List<LocalModelVariant> = listOf(
            LocalModelVariant(
                id = quant.lowercase(),
                label = quant,
                files = listOf(CatalogFile("$id.gguf", "https://huggingface.co/test/$id", size)),
            ),
        ),
        tags: List<String> = emptyList(),
        sourceUrl: String = "https://huggingface.co/test/$id",
        supportsVision: Boolean = false,
        isMoe: Boolean = false,
        expertCount: Int = 0,
    ) = LocalModelCatalogEntry(
        id = id,
        name = name,
        family = family,
        engine = engine,
        summary = "coding model",
        variants = variants,
        supportsVision = supportsVision,
        defaultContext = 4096,
        license = "Apache-2.0",
        sourceUrl = sourceUrl,
        tags = tags,
        isMoe = isMoe,
        expertCount = expertCount,
    )

    @Test
    fun `grouping collects all engines by family and dedupes ids and urls`() {
        val entries = listOf(
            card("qwen3-4b", "Qwen3 4B Instruct", quant = "Q4_K_M"),
            card("qwen3-8b", "Qwen3 8B Instruct", quant = "Q4_K_M"),
            card("qwen3-4b-dup", "Duplicate", sourceUrl = "https://huggingface.co/test/qwen3-4b"),
            card("qwen3-30b-a3b", "Qwen3 30B-A3B", quant = "Q4_K_M"),
            card("gemma-4", "Gemma 4 E4B", family = "Gemma 4"),
            card("qwen3-mnn", "Qwen3 4B MNN", engine = EngineKind.MNN, quant = "int4"),
            card("gemma-4-lit", "Gemma 4 E4B", family = "Gemma 4", engine = EngineKind.LITERT_LM, quant = "int4"),
        )
        val groups = ModelFamilyGrouping.group(entries)
        assertEquals(4, groups.size)
        val qwen3 = groups.first { it.engine == EngineKind.LLAMA_CPP && it.family == "Qwen3" }
        assertEquals(3, qwen3.cards.size)
        val gemma = groups.first { it.engine == EngineKind.LLAMA_CPP && it.family == "Gemma 4" }
        assertEquals(1, gemma.cards.size)
        val byEngine = groups.groupBy { it.engine }
        assertEquals(setOf(EngineKind.LLAMA_CPP, EngineKind.LITERT_LM, EngineKind.MNN), byEngine.keys)
        assertEquals(listOf("Qwen3"), byEngine[EngineKind.MNN]!!.map { it.family })
        assertEquals(listOf("Gemma 4"), byEngine[EngineKind.LITERT_LM]!!.map { it.family })

        // Filtering to allowed engines keeps only those families.
        val onlyMnn = ModelFamilyGrouping.group(entries, allowedEngines = setOf(EngineKind.MNN))
        assertEquals(1, onlyMnn.size)
        assertEquals(EngineKind.MNN, onlyMnn.single().engine)
    }

    @Test
    fun `sanitization strips task files drops media models and keeps mmproj`() {
        val taskVariant = card(
            "legacy",
            "Legacy",
            variants = listOf(
                LocalModelVariant(
                    "legacy",
                    "Legacy",
                    files = listOf(
                        CatalogFile("model.task", "https://e/x", 10L),
                        CatalogFile("model.gguf", "https://e/y", 20L),
                    ),
                    mmprojFile = CatalogFile("mmproj.task", "https://e/mm", 5L),
                ),
            ),
        )
        val clean = ModelFamilyGrouping.sanitize(
            listOf(
                taskVariant,
                card("flux-1", "FLUX image model", family = "Flux"),
                card("whisper-1", "Whisper speech"),
                card("qwen", "Qwen3 4B"),
            ),
        )
        assertEquals(2, clean.size)
        val legacy = clean.first { it.id == "legacy" }
        val files = legacy.variants.single().files.map { it.relativePath }
        assertEquals(listOf("model.gguf"), files)
        assertEquals(null, legacy.variants.single().mmprojFile)

        val noFiles = card(
            "only-task",
            "Only task",
            variants = listOf(LocalModelVariant("v", "v", listOf(CatalogFile("a.task", "https://e/a", 1L)))),
        )
        assertTrue(ModelFamilyGrouping.sanitize(listOf(noFiles)).isEmpty())
    }

    @Test
    fun `size and flavor labels parse parameter sizes and model variants`() {
        assertEquals("30B-A3B", ModelFamilyGrouping.sizeLabel(card("qwen3-30b-a3b", "Qwen3 30B-A3B")))
        assertEquals("30B-A3B", ModelFamilyGrouping.sizeLabel(card("x", "Qwen3 30B A3B Coder")))
        assertEquals("E4B", ModelFamilyGrouping.sizeLabel(card("gemma-e4b", "Gemma 4 E4B it")))
        assertEquals("7B", ModelFamilyGrouping.sizeLabel(card("x", "Mistral 7B Instruct")))
        assertEquals("Standard", ModelFamilyGrouping.sizeLabel(card("x", "Special Coder")))
        assertEquals(30.0, ModelFamilyGrouping.sizeSortKey("30B-A3B"), 0.001)
        assertEquals(4.0, ModelFamilyGrouping.sizeSortKey("E4B"), 0.001)

        assertEquals("Abliterated", ModelFamilyGrouping.flavorLabel(card("a", "Qwen3 30B-A3B Abliterated")))
        assertEquals("Uncensored", ModelFamilyGrouping.flavorLabel(card("a", "Qwen3 30B-A3B Uncensored")))
        assertEquals("Devstral", ModelFamilyGrouping.flavorLabel(card("a", "Devstral Small 2505")))
        assertEquals("Base", ModelFamilyGrouping.flavorLabel(card("a", "Qwen3 4B Base")))
        assertEquals("Instruct", ModelFamilyGrouping.flavorLabel(card("a", "Qwen3 4B Instruct")))
        assertTrue(ModelFamilyGrouping.flavorSortKey(card("a", "Qwen3 4B Instruct")) <
            ModelFamilyGrouping.flavorSortKey(card("b", "Qwen3 4B Abliterated")))
    }

    @Test
    fun `group exposes sorted size options and flavor dropdown with fallback`() {
        val entries = listOf(
            card("q1", "Qwen3 30B-A3B", quant = "Q4_K_M"),
            card("q2", "Qwen3 4B Instruct", quant = "Q4_K_M"),
            card("q3", "Qwen3 8B Instruct", quant = "Q4_K_M"),
            card("q4", "Qwen3 4B Abliterated", quant = "Q3_K_M"),
            card("q5", "Qwen3 4B Abliterated", quant = "Q4_K_M", sourceUrl = "https://huggingface.co/test/q5"),
        )
        val group = ModelFamilyGrouping.group(entries).single()
        assertEquals(listOf("4B", "8B", "30B-A3B"), group.sizeOptions.map { it.label })
        assertTrue(group.flavorLabels.containsAll(listOf("Instruct", "Abliterated")))
        assertEquals(3, group.sizeOptions.first().cards.size)
        val selected = ModelFamilyGrouping.cardsFor(group, "4B", "Abliterated")
        assertEquals(2, selected.size)
        assertEquals("q4", selected[0].id)
        // Unknown flavor falls back to the selected size instead of hiding everything.
        val fallback = ModelFamilyGrouping.cardsFor(group, "8B", "Nonexistent")
        assertEquals(listOf("q3"), fallback.map { it.id })
    }

    @Test
    fun `dense models are never MoE while genuine sparse MoE is detected`() {
        val totalRam = 12L * 1024 * 1024 * 1024
        val largeBytes = 14L * 1024 * 1024 * 1024
        val storage = 128L * 1024 * 1024 * 1024
        val dense = listOf(
            card("deepseek-r1-1.5b", "DeepSeek-R1-Distill-Qwen 1.5B GGUF", family = "DeepSeek R1"),
            card("gemma-3-1b", "Gemma 3 1B GGUF", family = "Gemma 3"),
            card("gemma-4-e2b", "Gemma 4 E2B GGUF + mmproj", family = "Gemma 4"),
            card("devstral-24b", "Devstral Small 24B GGUF + mmproj", family = "Devstral", size = largeBytes),
        )
        dense.forEach { entry ->
            assertFalse("${entry.name} must not be MoE", ModelFamilyGrouping.isMoe(entry, largeBytes, totalRam))
            assertFalse(
                "${entry.name} must not be streaming eligible",
                ModelFamilyGrouping.isMoeStreamingEligible(entry, largeBytes, totalRam, storage),
            )
        }

        val sparse = listOf(
            card("qwen3-30b-a3b", "Qwen3 30B-A3B GGUF (MoE)", family = "Qwen3"),
            card("qwen35-35b-a3b", "Qwen3.5 35B-A3B GGUF", family = "Qwen3.5"),
            card("mixtral-8x7b", "Mixtral 8x7B Instruct", family = "Mixtral"),
            card("deepseek-v2", "DeepSeek-V2-Lite MoE", family = "DeepSeek V2"),
            card("deepseek-v3", "DeepSeek-V3 MoE", family = "DeepSeek V3"),
        )
        sparse.forEach { entry ->
            assertTrue("${entry.name} must be MoE", ModelFamilyGrouping.isMoe(entry, largeBytes, totalRam))
        }
        assertTrue(ModelFamilyGrouping.isMoe(card("meta", "Plain 1B", isMoe = true), largeBytes, totalRam))
        assertTrue(ModelFamilyGrouping.isMoe(card("experts", "Plain 1B", expertCount = 8), largeBytes, totalRam))
        assertFalse(ModelFamilyGrouping.isMoe(card("one-expert", "Plain 1B", expertCount = 1), largeBytes, totalRam))

        // Real curated catalog rows: dense distills / Gemma / Devstral stay clean; sparse MoE rows light up.
        val catalog = LocalModelsCatalog.models
        val denseCatalogNames = listOf(
            "DeepSeek-R1-Distill-Qwen 1.5B GGUF",
            "Gemma 3 1B GGUF",
            "Gemma 4 E2B GGUF + mmproj",
            "Devstral Small 24B GGUF + mmproj",
        )
        denseCatalogNames.forEach { name ->
            val entry = catalog.first { it.name == name }
            assertFalse(name, ModelFamilyGrouping.isMoe(entry, entry.variants.first().sizeBytes, totalRam))
        }
        val sparseCatalogNames = listOf(
            "Qwen3 30B A3B GGUF (MoE)",
            "Qwen3 Coder 30B A3B GGUF (MoE)",
            "Qwen3 30B A3B Abliterated GGUF (MoE)",
            "Qwen3 Coder 30B A3B Abliterated GGUF (MoE)",
        )
        sparseCatalogNames.forEach { name ->
            val entry = catalog.first { it.name == name }
            assertTrue(name, ModelFamilyGrouping.isMoe(entry, entry.variants.first().sizeBytes, totalRam))
        }
    }

    @Test
    fun `fitsDevice filters by RAM and storage and keeps sparse MoE eligible at 12 GB`() {
        val moeEntry = card(
            "qwen3-30b-a3b",
            "Qwen3 30B-A3B Instruct",
            size = 18L * 1024 * 1024 * 1024,
            quant = "Q4_K_M",
            variants = listOf(
                LocalModelVariant(
                    "q4",
                    "Q4_K_M",
                    listOf(CatalogFile("q.gguf", "https://e/q", 18L * 1024 * 1024 * 1024)),
                ),
                LocalModelVariant(
                    "q8",
                    "Q8_0",
                    listOf(CatalogFile("q8.gguf", "https://e/q8", 32L * 1024 * 1024 * 1024)),
                ),
            ),
        )
        val q4 = moeEntry.variants[0]
        val smallRam = 8L * 1024 * 1024 * 1024
        val bigRam = 12L * 1024 * 1024 * 1024
        val storage = 128L * 1024 * 1024 * 1024

        assertTrue(ModelFamilyGrouping.isMoe(moeEntry, q4.sizeBytes, bigRam))
        assertFalse(ModelFamilyGrouping.isMoe(moeEntry, q4.sizeBytes, 0L).not())
        assertTrue(
            ModelFamilyGrouping.isMoeStreamingEligible(moeEntry, q4.sizeBytes, bigRam, storage),
        )
        assertFalse(
            ModelFamilyGrouping.isMoeStreamingEligible(moeEntry, q4.sizeBytes, smallRam, storage),
        )

        // Without streaming an 18 GB model cannot fit 8 GB; with eligible streaming on 12 GB it can.
        assertFalse(ModelFamilyGrouping.fitsDevice(moeEntry, q4, smallRam, storage))
        assertTrue(ModelFamilyGrouping.fitsDevice(moeEntry, q4, bigRam, storage))
        // The Q8 variant (32 GB) needs 32 GB free storage + headroom, so it is filtered out.
        assertFalse(
            ModelFamilyGrouping.fitsDevice(
                moeEntry,
                moeEntry.variants[1],
                bigRam,
                availableStorageBytes = 20L * 1024 * 1024 * 1024,
            ),
        )
        val tightStorage = 24L * 1024 * 1024 * 1024
        assertFalse(ModelFamilyGrouping.fitsDevice(moeEntry, moeEntry.variants[1], bigRam, tightStorage))
        assertEquals(
            listOf("q4"),
            ModelFamilyGrouping.fittingVariants(moeEntry, bigRam, tightStorage, includeMmproj = false).map { it.id },
        )
        // Unknown device stats keep cards visible rather than hiding the catalog.
        assertTrue(ModelFamilyGrouping.fitsDevice(moeEntry, q4, 0L, 0L))
    }

    @Test
    fun `title dedupe removes repeated Qwen vendor family prefix and preserves variant suffix`() {
        assertEquals(
            "Qwen3.5 4B · Q4_K_M",
            ModelFamilyGrouping.dedupeTitle("Qwen Qwen3.5 4B · Q4_K_M"),
        )
        assertEquals(
            "Qwen3.5 4B · Q4_K_M",
            ModelFamilyGrouping.dedupeTitle("Qwen3.5 Qwen3.5 4B · Q4_K_M", family = "Qwen3.5"),
        )
        assertEquals(
            "Qwen3.5 4B · Q4_K_M",
            ModelFamilyGrouping.dedupeTitle("Qwen-Qwen3.5 4B · Q4_K_M", vendor = "Qwen"),
        )
        assertEquals("Qwen3.5 4B", ModelFamilyGrouping.dedupeTitle("Qwen3.5 4B"))
        assertEquals("Google Gemma", ModelFamilyGrouping.dedupeTitle("Google Gemma"))
        assertEquals(
            "Qwen3.5 4B · Q4_K_M",
            ModelFamilyGrouping.composeModelTitle(
                baseName = "Qwen Qwen3.5 4B",
                family = "Qwen3.5",
                variantLabel = "Q4_K_M",
                vendor = "Qwen",
            ),
        )
        assertEquals(
            "Qwen3.5 4B · Q4_K_M",
            ModelFamilyGrouping.composeModelTitle(
                baseName = "Qwen3.5 4B · Q4_K_M",
                family = "Qwen3.5",
                variantLabel = "Q4_K_M",
            ),
        )
        // Stored registry entries also dedupe titles on read.
        val entry = LocalModelEntry(
            id = "e1",
            name = "Qwen Qwen3.5 4B · Q4_K_M",
            engine = EngineKind.LLAMA_CPP,
            path = "/x.gguf",
            sizeBytes = 1L,
            family = "Qwen3.5",
        )
        assertEquals("Qwen3.5 4B · Q4_K_M", LocalModelEntry.fromJson(entry.toJson()).name)
    }

    @Test
    fun `estimated RAM accounts for mmproj and streaming resident share`() {
        val entry = card("qwen3-30b-a3b", "Qwen3 30B-A3B", size = 18L * 1024 * 1024 * 1024)
        val variant = LocalModelVariant(
            "q4",
            "Q4_K_M",
            listOf(CatalogFile("q.gguf", "https://e/q", 18L * 1024 * 1024 * 1024)),
            mmprojFile = CatalogFile("mmproj.gguf", "https://e/m", 1L * 1024 * 1024 * 1024),
            note = "",
        )
        val fixed = ModelFamilyGrouping.estimatedRamBytes(
            entry,
            variant,
            includeMmproj = false,
            contextSize = 4096,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            moeStreaming = false,
        )
        val withProjector = ModelFamilyGrouping.estimatedRamBytes(
            entry,
            variant,
            includeMmproj = true,
            contextSize = 4096,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            moeStreaming = false,
        )
        assertTrue(withProjector > fixed)
        val streamed = ModelFamilyGrouping.estimatedRamBytes(
            entry,
            variant,
            includeMmproj = false,
            contextSize = 4096,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            moeStreaming = true,
        )
        assertTrue(streamed < fixed)
        assertEquals(4096, ModelFamilyGrouping.estimatedContext(4096))
        assertEquals(3584, ModelFamilyGrouping.estimatedContext(3500))
        assertNotNull(entry.family)
    }
}
