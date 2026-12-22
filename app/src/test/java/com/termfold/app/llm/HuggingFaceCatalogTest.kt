package com.termfold.app.llm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HuggingFaceCatalogTest {

    private fun summary(
        id: String,
        siblings: List<String> = emptyList(),
        tags: List<String> = listOf("text-generation", "license:apache-2.0"),
        pipeline: String = "text-generation",
    ) = HfRepoSummary(id = id, tags = tags, pipelineTag = pipeline, siblings = siblings)

    private fun detail(
        id: String,
        files: List<Pair<String, Long>>,
        tags: List<String> = listOf("text-generation", "license:apache-2.0"),
        pipeline: String = "text-generation",
        license: String = "",
    ) = HfRepoDetail(
        id = id,
        tags = tags,
        pipelineTag = pipeline,
        license = license,
        files = files.map { (path, size) -> HfRepoFile(path, size) },
    )

    @Test
    fun `parses list response with sibling filenames and tags`() {
        val json = """
            [
              {
                "id": "taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN",
                "pipeline_tag": "text-generation",
                "tags": ["mnn", "text-generation", "license:apache-2.0"],
                "siblings": [
                  {"rfilename": "llm_config.json"},
                  {"rfilename": "llm.mnn"},
                  {"rfilename": "llm.mnn.weight"}
                ]
              },
              {"id": "litert-community/Qwen2.5-Coder-1.5B-Instruct", "tags": ["litert"],
               "siblings": [{"rfilename": "Qwen2.5-Coder-1.5B-Instruct_int4.litertlm"}]},
              {"bad": "no id"}
            ]
        """.trimIndent()
        val repos = HuggingFaceCatalog.parseList(json)
        assertEquals(2, repos.size)
        val mnn = repos[0]
        assertEquals("taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN", mnn.id)
        assertEquals("text-generation", mnn.pipelineTag)
        assertTrue(mnn.tags.contains("license:apache-2.0"))
        assertEquals(listOf("llm_config.json", "llm.mnn", "llm.mnn.weight"), mnn.siblings)
        assertEquals("Qwen2.5-Coder-1.5B-Instruct_int4.litertlm", repos[1].siblings.single())
    }

    @Test
    fun `parses detail response with blob sizes and license`() {
        val json = """
            {
              "id": "litert-community/Qwen2.5-Coder-1.5B-Instruct",
              "pipeline_tag": "text-generation",
              "tags": ["litert-lm", "license:apache-2.0"],
              "siblings": [
                {"rfilename": ".gitattributes", "size": 1844},
                {"rfilename": "Qwen2.5-Coder-1.5B-Instruct_int4.litertlm",
                 "size": 1024, "lfs": {"size": 1024}},
                {"rfilename": "README.md"}
              ]
            }
        """.trimIndent()
        val parsed = HuggingFaceCatalog.parseDetail(json)
        assertEquals("litert-community/Qwen2.5-Coder-1.5B-Instruct", parsed.id)
        assertEquals("Apache-2.0".lowercase(), parsed.license.lowercase())
        assertEquals(3, parsed.files.size)
        assertEquals(1024L, parsed.files.first { it.path.endsWith(".litertlm") }.sizeBytes)
        assertEquals(1844L, parsed.files.first { it.path == ".gitattributes" }.sizeBytes)
        assertEquals(0L, parsed.files.first { it.path == "README.md" }.sizeBytes)
    }

    @Test
    fun `filters MNN repos to llm_config folders and excludes media repos`() {
        val cfg = listOf("llm_config.json", "llm.mnn")
        assertTrue(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/Qwen3-4B-MNN", cfg)))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/Other-MNN", listOf("llm.mnn", "llm.mnn.weight"))))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/Qwen2-Audio-7B-MNN", cfg)))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/stable-diffusion-v1-5-mnn-general", listOf("config.json"))))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/Whisper-large-MNN", cfg)))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/SmolVLM2-256M-Video-Instruct-MNN", cfg)))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/TTS-Engine-MNN", cfg)))
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("taobao-mnn/Qwen2.5-Omni-7B-MNN", cfg)))
        // "HuggingFaceTB" in base_model tags must not trip the old "face" media substring filter.
        assertTrue(
            HuggingFaceCatalog.isCandidate(
                HuggingFaceCatalog.AUTHOR_MNN,
                summary(
                    "taobao-mnn/SmolLM2-1.7B-Instruct-MNN",
                    cfg,
                    tags = listOf("text-generation", "base_model:HuggingFaceTB/SmolLM2-1.7B-Instruct"),
                ),
            ),
        )
        assertFalse(HuggingFaceCatalog.isCandidate(HuggingFaceCatalog.AUTHOR_MNN, summary("someone/else-MNN", cfg)))
        // A repo tagged as speech recognition is rejected even with a chat-like name.
        assertFalse(
            HuggingFaceCatalog.isCandidate(
                HuggingFaceCatalog.AUTHOR_MNN,
                summary("taobao-mnn/Qwen3-ASR-MNN", cfg, tags = listOf("automatic-speech-recognition"), pipeline = "automatic-speech-recognition"),
            ),
        )
    }

    @Test
    fun `filters LiteRT repos strictly by litertlm sibling files`() {
        val author = HuggingFaceCatalog.AUTHOR_LITERT
        assertTrue(HuggingFaceCatalog.isCandidate(author, summary("litert-community/Llama-3.2-1B-Instruct", listOf("model_q8.litertlm"))))
        assertFalse(HuggingFaceCatalog.isCandidate(author, summary("litert-community/Only-Task", listOf("model.task"))))
        assertFalse(HuggingFaceCatalog.isCandidate(author, summary("litert-community/Only-Tflite", listOf("model.tflite"))))
        assertFalse(
            HuggingFaceCatalog.isCandidate(
                author,
                summary("litert-community/Whisper-LiteRT", listOf("whisper.litertlm"), tags = listOf("whisper", "automatic-speech-recognition")),
            ),
        )
        assertFalse(
            HuggingFaceCatalog.isCandidate(
                author,
                summary("litert-community/MediaPipe-TTS", listOf("voice.litertlm"), pipeline = "text-to-speech"),
            ),
        )
        // Missing siblings cannot be inspected at list level; detail check still enforces .litertlm.
        assertTrue(HuggingFaceCatalog.isCandidate(author, summary("litert-community/Candidate", emptyList())))
    }

    @Test
    fun `litert entry keeps only litertlm files and builds real size variants`() {
        val entry = HuggingFaceCatalog.entryFor(
            HuggingFaceCatalog.AUTHOR_LITERT,
            detail(
                "litert-community/Gemma-4-E2B-it",
                listOf(
                    "README.md" to 1200L,
                    ".gitattributes" to 100L,
                    "gemma-4-E2B-it-int4.litertlm" to 3_100_000_000L,
                    "gemma-4-E2B-it-int4-Web.litertlm" to 2_900_000_000L,
                    "legacy.task" to 2_000_000_000L,
                    "legacy.tflite" to 1_000L,
                ),
                tags = listOf("text-generation", "vision", "license:gemma"),
            ),
        )
        assertNotNull(entry)
        entry!!
        assertEquals(EngineKind.LITERT_LM, entry.engine)
        assertEquals(2, entry.variants.size)
        assertTrue(entry.variants.all { variant -> variant.files.all { it.relativePath.endsWith(".litertlm") } })
        assertTrue(entry.variants.any { it.files.single().sizeBytes == 3_100_000_000L })
        assertTrue(entry.variants.any { it.files.single().sizeBytes == 2_900_000_000L })
        assertTrue(entry.variants.any { it.label.contains("Web", ignoreCase = true) })
        assertTrue(entry.variants.any { it.label.contains("int4", ignoreCase = true) })
        assertTrue(entry.supportsVision)
        assertEquals("Gemma 4 E2B it", entry.name)
        assertTrue(entry.id.startsWith("hf-litert-"))
        assertTrue(entry.id.length < 64)
        assertTrue(entry.sourceUrl.startsWith("https://huggingface.co/litert-community/"))
        assertTrue(entry.variants.all { variant -> variant.files.single().url.startsWith("https://huggingface.co/litert-community/") })
    }

    @Test
    fun `litert entry rejects repos with only task or tflite files`() {
        val entry = HuggingFaceCatalog.entryFor(
            HuggingFaceCatalog.AUTHOR_LITERT,
            detail(
                "litert-community/Task-Only",
                listOf("model.task" to 100L, "model.tflite" to 200L, "README.md" to 50L),
            ),
        )
        assertNull(entry)
    }

    @Test
    fun `mnn entry includes full folder and excludes task tflite readme and metadata`() {
        val entry = HuggingFaceCatalog.entryFor(
            HuggingFaceCatalog.AUTHOR_MNN,
            detail(
                "taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN",
                listOf(
                    ".gitattributes" to 1744L,
                    "README.md" to 2621L,
                    "LICENSE" to 11343L,
                    "config.json" to 463L,
                    "configuration.json" to 46L,
                    "export_args.json" to 1127L,
                    "refresh_metadata.json" to 21987L,
                    "llm_config.json" to 3158L,
                    "llm.mnn" to 1_243_656L,
                    "llm.mnn.json" to 2_987_082L,
                    "llm.mnn.weight" to 869_191_922L,
                    "tokenizer.mtok" to 4_109_683L,
                    "legacy.task" to 99L,
                    "legacy.tflite" to 99L,
                ),
            ),
        )
        assertNotNull(entry)
        entry!!
        assertEquals(EngineKind.MNN, entry.engine)
        val variant = entry.variants.single()
        val names = variant.files.map { it.relativePath }
        assertTrue(names.containsAll(listOf("llm_config.json", "config.json", "tokenizer.mtok", "llm.mnn", "llm.mnn.json", "llm.mnn.weight")))
        assertFalse(names.any { it.endsWith(".task") || it.endsWith(".tflite") || it == "README.md" || it == "LICENSE" || it == ".gitattributes" })
        assertFalse(names.contains("export_args.json"))
        assertFalse(names.contains("refresh_metadata.json"))
        assertEquals(869_191_922L, variant.files.first { it.relativePath == "llm.mnn.weight" }.sizeBytes)
        assertTrue(entry.id.startsWith("hf-mnn-"))
        assertEquals(EngineKind.MNN, entry.engine)
        assertTrue(entry.sourceUrl.startsWith("https://huggingface.co/taobao-mnn/"))
    }

    @Test
    fun `mnn entry flattens one uploaded folder and rejects missing config or graph`() {
        val nested = HuggingFaceCatalog.entryFor(
            HuggingFaceCatalog.AUTHOR_MNN,
            detail(
                "taobao-mnn/Nested-MNN",
                listOf(
                    "MNN/llm_config.json" to 100L,
                    "MNN/llm.mnn" to 200L,
                    "MNN/llm.mnn.weight" to 300L,
                    "assets/demo.mp4" to 999L,
                ),
            ),
        )
        assertNotNull(nested)
        val rels = nested!!.variants.single().files.map { it.relativePath }
        assertEquals(listOf("llm.mnn", "llm.mnn.weight", "llm_config.json"), rels.sorted())
        assertTrue(nested.variants.single().files.any { it.relativePath == "llm_config.json" && it.url.contains("/MNN/llm_config.json") })

        assertNull(
            HuggingFaceCatalog.entryFor(
                HuggingFaceCatalog.AUTHOR_MNN,
                detail("taobao-mnn/No-Config-MNN", listOf("llm.mnn" to 200L, "llm.mnn.weight" to 300L)),
            ),
        )
        assertNull(
            HuggingFaceCatalog.entryFor(
                HuggingFaceCatalog.AUTHOR_MNN,
                detail("taobao-mnn/No-Graph-MNN", listOf("llm_config.json" to 100L, "llm.mnn.weight" to 300L)),
            ),
        )
    }

    @Test
    fun `resolve url percent encodes path segments`() {
        val url = HuggingFaceCatalog.resolveUrl("taobao-mnn/Repo", "sub dir/llm model.mnn")
        assertEquals("https://huggingface.co/taobao-mnn/Repo/resolve/main/sub%20dir/llm%20model.mnn", url)
    }

    @Test
    fun `cache roundtrip preserves entries variants files sizes and timestamp`() {
        val entry = HuggingFaceCatalog.entryFor(
            HuggingFaceCatalog.AUTHOR_LITERT,
            detail(
                "litert-community/Qwen2.5-Coder-1.5B-Instruct",
                listOf("Qwen2.5-Coder-1.5B-Instruct_int4.litertlm" to 1024L),
                license = "Apache-2.0",
            ),
        )!!
        val file = File.createTempFile("hf-cache-", ".json")
        try {
            HuggingFaceCatalog.saveCache(file, HfCatalogCache(listOf(entry), 1_700_000_000_000L))
            val loaded = HuggingFaceCatalog.loadCache(file)
            assertEquals(1_700_000_000_000L, loaded.updatedAt)
            val restored = loaded.entries.single()
            assertEquals(entry.id, restored.id)
            assertEquals(entry.name, restored.name)
            assertEquals(entry.engine, restored.engine)
            assertEquals(entry.license, restored.license)
            assertEquals(entry.sourceUrl, restored.sourceUrl)
            assertEquals(entry.variants.single().files, restored.variants.single().files)
            assertFalse(restored.supportsVision)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `cache tolerates missing corrupt and stale files`() {
        val missing = HuggingFaceCatalog.loadCache(File("/tmp/definitely-missing-hf-cache.json"))
        assertTrue(missing.entries.isEmpty())
        assertEquals(0L, missing.updatedAt)
        val corrupt = File.createTempFile("hf-corrupt-", ".json")
        try {
            corrupt.writeText("{not json")
            assertTrue(HuggingFaceCatalog.loadCache(corrupt).entries.isEmpty())
        } finally {
            corrupt.delete()
        }
    }

    @Test
    fun `sync lists both authors fetches candidate details and skips media and task only repos`() = runBlocking {
        val requested = java.util.Collections.synchronizedList(ArrayList<String>())
        val progress = java.util.Collections.synchronizedList(ArrayList<Float>())
        val mnnList = """
            [
              {"id":"taobao-mnn/Qwen3-4B-MNN","tags":["text-generation"],"pipeline_tag":"text-generation",
               "siblings":[{"rfilename":"llm_config.json"},{"rfilename":"llm.mnn"},{"rfilename":"llm.mnn.weight"}]},
              {"id":"taobao-mnn/Qwen2-Audio-7B-Instruct-MNN","tags":["audio"],"pipeline_tag":"audio-text-to-text",
               "siblings":[{"rfilename":"llm_config.json"}]},
              {"id":"taobao-mnn/Tiny-No-Config-MNN","tags":["text-generation"],
               "siblings":[{"rfilename":"llm.mnn"}]}
            ]
        """.trimIndent()
        val litertList = """
            [
              {"id":"litert-community/Qwen2.5-Coder-1.5B-Instruct","tags":["litert-lm"],"pipeline_tag":"text-generation",
               "siblings":[{"rfilename":"model_int4.litertlm"}]},
              {"id":"litert-community/Legacy-Task-Only","tags":["text-generation"],
               "siblings":[{"rfilename":"legacy.task"}]},
              {"id":"litert-community/Tflite-Only","tags":["text-generation"],
               "siblings":[{"rfilename":"model.tflite"}]}
            ]
        """.trimIndent()
        val mnnDetail = """
            {"id":"taobao-mnn/Qwen3-4B-MNN","tags":["text-generation","license:apache-2.0"],"pipeline_tag":"text-generation",
             "siblings":[{"rfilename":"llm_config.json","size":3000},{"rfilename":"llm.mnn","size":1200000},
               {"rfilename":"llm.mnn.weight","size":2400000000},{"rfilename":"tokenizer.txt","size":2500000},
               {"rfilename":"legacy.task","size":5},{"rfilename":"README.md","size":900}]}
        """.trimIndent()
        val litertDetail = """
            {"id":"litert-community/Qwen2.5-Coder-1.5B-Instruct","tags":["litert-lm","license:apache-2.0"],
             "pipeline_tag":"text-generation",
             "siblings":[{"rfilename":"model_int4.litertlm","size":950000000}]}
        """.trimIndent()
        val entries = HuggingFaceCatalog.sync(fetch = { url ->
            requested += url
            when {
                url.startsWith("https://huggingface.co/api/models?author=taobao-mnn&limit=100") -> mnnList
                url.startsWith("https://huggingface.co/api/models?author=litert-community&limit=100") -> litertList
                url == "https://huggingface.co/api/models/taobao-mnn/Qwen3-4B-MNN?blobs=true" -> mnnDetail
                url == "https://huggingface.co/api/models/litert-community/Qwen2.5-Coder-1.5B-Instruct?blobs=true" -> litertDetail
                else -> throw AssertionError("Unexpected fetch: $url")
            }
        }, onProgress = { progress += it })

        assertEquals(2, entries.size)
        assertTrue(entries.any { it.engine == EngineKind.MNN && it.name.contains("Qwen3 4B") })
        assertTrue(entries.any { it.engine == EngineKind.LITERT_LM && it.name.contains("Qwen2.5 Coder 1.5B") })
        // Details are only fetched for candidates passing the list-level prefilter.
        assertEquals(2, requested.count { it.contains("?blobs=true") })
        assertTrue(requested.none { it.contains("Qwen2-Audio") || it.contains("Tiny-No-Config") || it.contains("Legacy-Task-Only") || it.contains("Tflite-Only") })
        assertTrue(requested.any { it.contains("author=taobao-mnn&limit=100") })
        assertTrue(requested.any { it.contains("author=litert-community&limit=100") })
        assertEquals(1f, progress.last(), 0.001f)
        // No media generation or .task/.tflite survives into the resulting cards.
        entries.flatMap { it.variants }.flatMap { it.files }.forEach { file ->
            assertFalse(file.relativePath.endsWith(".task"))
            assertFalse(file.relativePath.endsWith(".tflite"))
            assertTrue(file.sizeBytes > 0L)
        }
    }

    @Test
    fun `sync throws when both list requests fail and skips one failed author otherwise`() = runBlocking {
        var threw = false
        try {
            HuggingFaceCatalog.sync(fetch = { throw java.io.IOException("offline") })
        } catch (e: java.io.IOException) {
            threw = true
            assertEquals("offline", e.message)
        }
        assertTrue(threw)

        val entries = HuggingFaceCatalog.sync(fetch = { url ->
            when {
                url.contains("author=taobao-mnn") -> throw java.io.IOException("mnn down")
                url.contains("author=litert-community") -> """[{"id":"litert-community/Qwen2.5-Coder-1.5B-Instruct","tags":[],"pipeline_tag":"text-generation","siblings":[{"rfilename":"a.litertlm"}]}]"""
                url.contains("?blobs=true") -> """{"id":"litert-community/Qwen2.5-Coder-1.5B-Instruct","siblings":[{"rfilename":"a.litertlm","size":123}]}"""
                else -> throw AssertionError(url)
            }
        })
        assertEquals(1, entries.size)
        assertEquals(123L, entries.single().variants.single().files.single().sizeBytes)
    }

    @Test
    fun `curated catalog has no duplicate ids or source collisions with generated live ids`() {
        val ids = LocalModelsCatalog.models.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val live = HuggingFaceCatalog.entryFor(
            HuggingFaceCatalog.AUTHOR_MNN,
            detail("taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN", listOf("llm_config.json" to 10L, "llm.mnn" to 20L)),
        )!!
        assertFalse(ids.contains(live.id))
        // Generated ids must remain safe storage directory names after sanitization.
        assertTrue(live.id.matches(Regex("[a-z0-9-]+")))
        val mnnNames = LocalModelsCatalog.models.filter { it.engine == EngineKind.MNN }.map { it.name }
        assertTrue(mnnNames.any { it.contains("Qwen3 30B A3B") })
        assertTrue(mnnNames.any { it.contains("DeepSeek-R1-Distill-Qwen 7B") })
        assertTrue(mnnNames.any { it.contains("Gemma 4") })
        assertTrue(mnnNames.any { it.contains("Llama 3.2 3B") })
        val litert = LocalModelsCatalog.models.filter { it.engine == EngineKind.LITERT_LM }
        assertTrue(litert.any { it.name.contains("Gemma 4 E4B") })
        assertTrue(litert.any { it.name.contains("SmolLM2 1.7B") })
        assertTrue(litert.all { card -> card.variants.all { v -> v.files.all { it.relativePath.endsWith(".litertlm") } } })
    }
}
