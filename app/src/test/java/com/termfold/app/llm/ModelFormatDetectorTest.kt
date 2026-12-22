package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFormatDetectorTest {

    @Test
    fun `detects single model files by extension`() {
        assertEquals(EngineKind.LLAMA_CPP, ModelFormatDetector.detectFile("qwen2.5-coder-1.5b-q4_k_m.gguf"))
        assertEquals(EngineKind.LLAMA_CPP, ModelFormatDetector.detectFile("/storage/emulated/0/Models/GEMMA.GGUF"))
        assertEquals(EngineKind.LITERT_LM, ModelFormatDetector.detectFile("gemma-4-E2B-it.litertlm"))
        assertNull(ModelFormatDetector.detectFile("gemma-4-E2B-it.task"))
        assertNull(ModelFormatDetector.detectFile("legacy-task.TASK"))
        assertEquals(EngineKind.MNN, ModelFormatDetector.detectFile("qwen.mnn"))
        assertNull(ModelFormatDetector.detectFile("README.md"))
        assertNull(ModelFormatDetector.detectFile("mmproj-f16.bin"))
    }

    @Test
    fun `detects folders for all three engines`() {
        assertEquals(
            EngineKind.MNN,
            ModelFormatDetector.detectFolder(listOf("llm_config.json", "qwen2.5-1.5b.mnn", "tokenizer.mtok")),
        )
        assertEquals(
            EngineKind.MNN,
            ModelFormatDetector.detectFolder(listOf("config/llm_config.json", "weights.mnn")),
        )
        assertEquals(
            EngineKind.LLAMA_CPP,
            ModelFormatDetector.detectFolder(listOf("model-q4_k_m.gguf", "README.txt")),
        )
        assertEquals(
            EngineKind.LITERT_LM,
            ModelFormatDetector.detectFolder(listOf("sub/gemma-4-E2B-it.litertlm")),
        )
        assertNull(ModelFormatDetector.detectFolder(listOf("notes.txt", "photo.jpg")))
        assertNull(ModelFormatDetector.detectFolder(emptyList()))
    }

    @Test
    fun `llm_config json wins for MNN folders even with stray gguf`() {
        assertEquals(
            EngineKind.MNN,
            ModelFormatDetector.detectFolder(listOf("llm_config.json", "extra.gguf")),
        )
    }

    @Test
    fun `describe names each format and engine`() {
        assertTrue(ModelFormatDetector.describe(EngineKind.LLAMA_CPP).contains(".gguf"))
        assertTrue(ModelFormatDetector.describe(EngineKind.LITERT_LM).contains(".litertlm"))
        assertTrue(!ModelFormatDetector.describe(EngineKind.LITERT_LM).contains(".task"))
        assertTrue(ModelFormatDetector.describe(EngineKind.MNN).contains("llm_config.json"))
    }

    @Test
    fun `curated catalog routes every file to the matching engine`() {
        val models = LocalModelsCatalog.models
        assertNotNull(models.firstOrNull { it.engine == EngineKind.LLAMA_CPP })
        assertNotNull(models.firstOrNull { it.engine == EngineKind.LITERT_LM })
        assertNotNull(models.firstOrNull { it.engine == EngineKind.MNN })
        assertNotNull(models.firstOrNull { it.supportsVision })

        models.forEach { card ->
            assertTrue("${card.id} has variants", card.variants.isNotEmpty())
            assertTrue("${card.id} declares its license", card.license.isNotBlank())
            assertTrue("${card.id} source is https", card.sourceUrl.startsWith("https://"))
            card.variants.forEach { variant ->
                assertTrue("${card.id}/${variant.id} files", variant.files.isNotEmpty())
                variant.files.forEach { file ->
                    assertTrue("${card.id} ${file.relativePath} size", file.sizeBytes > 0L)
                    assertTrue("${card.id} ${file.relativePath} url", file.url.startsWith("https://"))
                }
                when (card.engine) {
                    EngineKind.LLAMA_CPP -> assertTrue(
                        "${card.id}/${variant.id} gguf",
                        variant.files.all { it.relativePath.endsWith(".gguf") },
                    )
                    EngineKind.LITERT_LM -> assertTrue(
                        "${card.id}/${variant.id} litert",
                        variant.files.all {
                            it.relativePath.endsWith(".litertlm")
                        },
                    )
                    EngineKind.MNN -> assertTrue(
                        "${card.id}/${variant.id} mnn config",
                        variant.files.any { it.relativePath == "llm_config.json" },
                    )
                }
            }
        }
    }

    @Test
    fun `curated catalog only lists text coding and screenshot vision models`() {
        val forbidden = listOf("flux", "stable-diffusion", "whisper", "music", "audio", "video", "image-gen")
        LocalModelsCatalog.models.forEach { card ->
            val haystack = (card.id + " " + card.name + " " + card.summary).lowercase()
            forbidden.forEach { word ->
                assertTrue(
                    "curated model ${card.id} must not be a media-generation model ($word)",
                    !haystack.contains(word),
                )
            }
        }
    }
}
