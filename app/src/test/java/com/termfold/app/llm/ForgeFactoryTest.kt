package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ForgeFactoryTest {

    private fun variant(label: String = "Q4_K_M") = LocalModelVariant(
        id = "v",
        label = label,
        files = listOf(CatalogFile("model-$label.gguf", "https://example.com/model.gguf", 1024L)),
    )

    @Test
    fun `layout uses shared external AKN ForgeFactory folders`() {
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-test-${System.nanoTime()}")
        try {
            val root = ForgeFactory.rootDir(temp)
            assertEquals("AKN ForgeFactory", root.name)
            ForgeFactory.ensureLayout(root)
            assertTrue(root.isDirectory)
            assertTrue(File(root, "gguf").isDirectory)
            assertTrue(File(root, "litertlm").isDirectory)
            assertTrue(File(root, "mnn").isDirectory)
            assertEquals("gguf", ForgeFactory.engineFolder(EngineKind.LLAMA_CPP))
            assertEquals("litertlm", ForgeFactory.engineFolder(EngineKind.LITERT_LM))
            assertEquals("mnn", ForgeFactory.engineFolder(EngineKind.MNN))
            assertEquals(File(root, "registry.json"), ForgeFactory.registryFile(root))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `relative path and resolver stay inside the shared root`() {
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-path-${System.nanoTime()}")
        try {
            val root = File(temp, "AKN ForgeFactory")
            val file = File(root, "gguf/Qwen/model.gguf")
            file.parentFile?.mkdirs()
            file.writeText("x")
            assertEquals("gguf/Qwen/model.gguf", ForgeFactory.relativePath(root, file))
            assertNull(ForgeFactory.relativePath(root, File(temp, "outside.gguf")))
            assertEquals(file.canonicalFile, ForgeFactory.resolveRelative(root, "gguf/Qwen/model.gguf")?.canonicalFile)
            assertNull(ForgeFactory.resolveRelative(root, "../outside.gguf"))
            assertNull(ForgeFactory.resolveRelative(root, "/etc/passwd"))
            assertTrue(ForgeFactory.isSafeRelativePath("mnn/qwen/llm_config.json"))
            assertEquals(false, ForgeFactory.isSafeRelativePath("mnn/../qwen"))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `scanForgeFactoryModels matches Qwen3_5 by ID and normalized filename with sibling mmproj`() {
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-scan-${System.nanoTime()}")
        try {
            val root = ForgeFactory.rootDir(temp)
            ForgeFactory.ensureLayout(root)
            val qwenDir = File(root, "gguf/qwen3.5-4b-gguf").apply { mkdirs() }
            val model = File(qwenDir, "Qwen3.5-4B-Q4_K_M.gguf").apply { writeText("qwen weights") }
            val mmproj = File(qwenDir, "mmproj-BF16.gguf").apply { writeText("projector") }
            val onlyProjectorDir = File(root, "gguf/projector-only").apply { mkdirs() }
            val orphan = File(onlyProjectorDir, "mmproj-F16.gguf").apply { writeText("orphan projector") }
            val unknownDir = File(root, "gguf/unknown").apply { mkdirs() }
            val unknown = File(unknownDir, "mystery-model.gguf").apply { writeText("unknown") }
            val litertDir = File(root, "litertlm/demo").apply { mkdirs() }
            val litert = File(litertDir, "demo-model.litertlm").apply { writeText("litert") }
            val mnnDir = File(root, "mnn/demo-mnn").apply { mkdirs() }
            File(mnnDir, "llm_config.json").apply { writeText("{}") }
            File(mnnDir, "llm.mnn.weight").apply { writeText("weights") }

            val scanned = scanForgeFactoryModels(root, emptyList(), LocalModelsCatalog.models)
            val qwen = scanned.firstOrNull { File(it.path).canonicalPath == model.canonicalPath }
            assertNotNull(qwen)
            assertEquals("qwen3.5-4b-gguf", qwen!!.curatedId)
            assertEquals("q4_k_m", qwen.variantId)
            assertEquals("Qwen3.5", qwen.family)
            assertEquals("Q4_K_M", qwen.quant)
            assertEquals("external", qwen.source)
            assertEquals("gguf/qwen3.5-4b-gguf/Qwen3.5-4B-Q4_K_M.gguf", qwen.relativePath)
            assertEquals(mmproj.canonicalPath, File(qwen.mmprojPath!!).canonicalPath)
            assertTrue(qwen.supportsVision)
            assertTrue(qwen.exists())
            assertEquals(8192, qwen.defaultContext)
            assertTrue(qwen.name.contains("Qwen3.5"))
            assertTrue(qwen.name.contains("Q4_K_M"))

            // Projectors are auto-linked to the model and never listed standalone.
            assertFalse(scanned.any { File(it.path).name.contains("mmproj", ignoreCase = true) })
            assertFalse(scanned.any { File(it.path).canonicalPath == mmproj.canonicalPath })
            assertFalse(scanned.any { File(it.path).canonicalPath == orphan.canonicalPath })

            // Unknown GGUF, LiteRT-LM and MNN folders are still ready entries.
            val unknownEntry = scanned.firstOrNull { File(it.path).canonicalPath == unknown.canonicalPath }
            assertNotNull(unknownEntry)
            assertEquals("external", unknownEntry!!.source)
            assertNull(unknownEntry.curatedId)
            assertTrue(unknownEntry.exists())
            assertTrue(scanned.any { File(it.path).canonicalPath == litert.canonicalPath && it.engine == EngineKind.LITERT_LM })
            assertTrue(scanned.any { File(it.path).canonicalPath == mnnDir.canonicalPath && it.engine == EngineKind.MNN })

            // Pure merge + ready filter keeps every scanned model visible without duplicate rows.
            val merged = LocalModelStore.mergeScannedEntries(emptyList(), scanned)
            assertEquals(scanned.map { it.path }.toSet(), merged.map { it.path }.toSet())
            val ready = LocalModelStore.readyEntries(merged)
            assertEquals(scanned.size, ready.size)
            assertTrue(ready.any { it.curatedId == "qwen3.5-4b-gguf" && it.variantId == "q4_k_m" })
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `matcher normalizes registry metadata and matches cards by family size and quant`() {
        val catalog = LocalModelsCatalog.models
        val qwen = catalog.first { it.id == "qwen3.5-4b-gguf" }
        val fileMatch = ForgeModelMatcher.match(
            engine = EngineKind.LLAMA_CPP,
            fileName = "Qwen3.5-4B-Q4_K_M.gguf",
            relativePath = "gguf/qwen3.5-4b/Qwen3.5-4B-Q4_K_M.gguf",
            catalog = catalog,
        )
        assertNotNull(fileMatch)
        assertEquals(qwen.id, fileMatch!!.card.id)
        assertEquals("q4_k_m", fileMatch.variant.id)
        assertTrue(fileMatch.score >= 800)

        val exactVariant = ForgeModelMatcher.match(
            engine = EngineKind.LLAMA_CPP,
            fileName = "weights.bin",
            relativePath = "gguf/custom/weights.bin",
            record = ForgeFactoryRecord(
                id = "qwen3.5-4b-gguf-iq4_xs",
                engine = EngineKind.LLAMA_CPP.name,
                relativePath = "gguf/custom/weights.bin",
            ),
            catalog = catalog,
        )
        assertNotNull(exactVariant)
        assertEquals("iq4_xs", exactVariant!!.variant.id)
        assertTrue(exactVariant.score >= 1100)

        val metadataMatch = ForgeModelMatcher.match(
            engine = EngineKind.LLAMA_CPP,
            fileName = "custom-weights.gguf",
            relativePath = "gguf/custom/custom-weights.gguf",
            record = ForgeFactoryRecord(
                id = "ff-custom",
                engine = EngineKind.LLAMA_CPP.name,
                family = "Qwen3.5",
                size = "4B",
                variant = "Q4_K_M",
                quant = "Q4_K_M",
                relativePath = "gguf/custom/custom-weights.gguf",
            ),
            catalog = catalog,
        )
        assertNotNull(metadataMatch)
        assertEquals(qwen.id, metadataMatch!!.card.id)
        assertEquals("q4_k_m", metadataMatch.variant.id)

        // Engine mismatch never matches a llama.cpp file to an MNN card.
        assertNull(
            ForgeModelMatcher.match(
                engine = EngineKind.MNN,
                fileName = "Qwen3.5-4B-Q4_K_M.gguf",
                relativePath = "mnn/qwen/Qwen3.5-4B-Q4_K_M.gguf",
                catalog = listOf(qwen),
            ),
        )
    }

    @Test
    fun `scan uses registry metadata and merge enriches curated rows with collision safe ids`() {
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-merge-${System.nanoTime()}")
        try {
            val root = ForgeFactory.rootDir(temp)
            ForgeFactory.ensureLayout(root)
            val dir = File(root, "gguf/side-loaded").apply { mkdirs() }
            val blob = File(dir, "custom-weights.gguf").apply { writeText("blob") }
            val mmproj = File(dir, "mmproj-Q8_0.gguf").apply { writeText("mmproj") }
            val record = ForgeFactoryRecord(
                id = "ff-side-loaded",
                engine = EngineKind.LLAMA_CPP.name,
                family = "Qwen3.5",
                size = "4B",
                variant = "Q4_K_M",
                quant = "Q4_K_M",
                relativePath = "gguf/side-loaded/custom-weights.gguf",
                sizeBytes = blob.length(),
                mmprojPath = "gguf/side-loaded/mmproj-Q8_0.gguf",
                addedAt = 1234L,
            )
            val scanned = scanForgeFactoryModels(root, listOf(record), LocalModelsCatalog.models)
            assertEquals(1, scanned.size)
            val entry = scanned.single()
            assertEquals("ff-side-loaded", entry.id)
            assertEquals("qwen3.5-4b-gguf", entry.curatedId)
            assertEquals("q4_k_m", entry.variantId)
            assertEquals("Qwen3.5", entry.family)
            assertEquals("Q4_K_M", entry.quant)
            assertEquals(mmproj.canonicalPath, File(entry.mmprojPath!!).canonicalPath)
            assertTrue(entry.supportsVision)
            assertEquals(1234L, entry.addedAt)

            // Existing curated row for the same relative path is enriched, not duplicated.
            val existingCurated = LocalModelEntry(
                id = "qwen3.5-4b-gguf-q4_k_m",
                name = "Qwen3.5 4B GGUF + mmproj · Q4_K_M",
                engine = EngineKind.LLAMA_CPP,
                path = blob.absolutePath,
                sizeBytes = blob.length(),
                source = "curated",
                curatedId = "qwen3.5-4b-gguf",
                variantId = "q4_k_m",
                variantLabel = "Q4_K_M",
                relativePath = "gguf/side-loaded/custom-weights.gguf",
            )
            val merged = LocalModelStore.mergeScannedEntries(listOf(existingCurated), scanned)
            assertEquals(1, merged.size)
            val enriched = merged.single()
            assertEquals(existingCurated.id, enriched.id)
            assertEquals("curated", enriched.source)
            assertEquals("Qwen3.5", enriched.family)
            assertEquals("Q4_K_M", enriched.quant)
            assertEquals(mmproj.canonicalPath, File(enriched.mmprojPath!!).canonicalPath)
            assertTrue(enriched.supportsVision)
            assertTrue(LocalModelStore.readyEntries(merged).any { it.id == enriched.id })

            // An id collision from a different path stays as a second unique ready row.
            val other = File(temp, "other/ff-side-loaded.gguf").apply {
                parentFile?.mkdirs()
                writeText("other")
            }
            val colliding = existingCurated.copy(
                id = "ff-side-loaded",
                path = other.absolutePath,
                relativePath = "other/ff-side-loaded.gguf",
                curatedId = null,
                variantId = null,
            )
            val mergedCollision = LocalModelStore.mergeScannedEntries(listOf(colliding), scanned)
            assertEquals(2, mergedCollision.size)
            val renamed = mergedCollision.first { it.path == blob.absolutePath }
            assertEquals("ff-side-loaded-2", renamed.id)
            val readyCollision = LocalModelStore.readyEntries(mergedCollision)
            assertTrue(readyCollision.any { it.id == renamed.id })
            assertTrue(readyCollision.any { it.id == "ff-side-loaded" })

            // Ready rows require an existing file or URI-backed import.
            val missing = existingCurated.copy(id = "missing", path = File(temp, "missing.gguf").absolutePath)
            assertTrue(LocalModelStore.readyEntries(listOf(missing)).isEmpty())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `registry serializes required fields and upserts by id or path`() {
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-reg-${System.nanoTime()}")
        try {
            val file = File(temp, "registry.json")
            val record = ForgeFactoryRecord(
                id = "qwen3-4b",
                engine = EngineKind.LLAMA_CPP.name,
                family = "Qwen3",
                size = "4B",
                variant = "Q4_K_M",
                quant = "Q4_K_M",
                relativePath = "gguf/qwen3-4b/qwen.gguf",
                sizeBytes = 2_500_000_000L,
                mmprojPath = "gguf/qwen3-4b/mmproj.gguf",
                addedAt = 123L,
            )
            ForgeFactory.writeRegistry(file, listOf(record))
            val parsed = ForgeFactory.readRegistry(file)
            assertEquals(1, parsed.size)
            assertEquals(record, parsed.single())
            val obj = org.json.JSONArray(file.readText()).getJSONObject(0)
            assertTrue(obj.has("id"))
            assertTrue(obj.has("engine"))
            assertTrue(obj.has("family"))
            assertTrue(obj.has("size"))
            assertTrue(obj.has("variant"))
            assertTrue(obj.has("quant"))
            assertTrue(obj.has("relativePath"))
            assertTrue(obj.has("sizeBytes"))
            assertTrue(obj.has("mmprojPath"))
            assertTrue(obj.has("addedAt"))

            val replaced = record.copy(id = "qwen3-4b-new", sizeBytes = 999L)
            val merged = ForgeFactory.upsertRegistry(file, replaced)
            assertEquals(1, merged.size)
            assertEquals("qwen3-4b-new", merged.single().id)
            assertEquals(999L, merged.single().sizeBytes)
            val removed = ForgeFactory.removeRegistry(file, "gguf/qwen3-4b/qwen.gguf", null)
            assertTrue(removed.isEmpty())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `recordFor derives relative path and quant from entry and variant`() {
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-rec-${System.nanoTime()}")
        try {
            val root = File(temp, "AKN ForgeFactory")
            val model = File(root, "gguf/card/v/model-UD-Q4_K_XL.gguf")
            model.parentFile?.mkdirs()
            model.writeText("x")
            val entry = LocalModelEntry(
                id = "m1",
                name = "Qwen3 4B",
                engine = EngineKind.LLAMA_CPP,
                path = model.absolutePath,
                sizeBytes = 3_000_000_000L,
                variantLabel = "Q4_K_M",
                family = "Qwen3",
                quant = ForgeFactory.quantForVariant(variant("UD-Q4_K_XL")),
                relativePath = "gguf/card/v/model-UD-Q4_K_XL.gguf",
                addedAt = 42L,
            )
            val record = ForgeFactory.recordFor(entry, root)
            assertNotNull(record)
            assertEquals("Qwen3", record!!.family)
            assertEquals("Q4_K_M", record.variant)
            assertEquals("UD-Q4_K_XL", record.quant)
            assertEquals("gguf/card/v/model-UD-Q4_K_XL.gguf", record.relativePath)
            assertTrue(ForgeFactory.formatSize(3_000_000_000L).endsWith("GB"))
            assertTrue(ForgeFactory.formatSize(1024L).endsWith("KB"))
            assertTrue(ForgeFactory.formatSize(10L).endsWith("B"))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `Qwen3_5 GGUF and optional mmproj open via direct POSIX path`() {
        assertEquals(
            "/storage/emulated/0/AKN ForgeFactory/gguf/qwen3.5-4b/Qwen3.5-4B-Q4_K_M.gguf",
            SafPathResolver.directPathFromUriString(
                "content://com.android.externalstorage.documents/document/" +
                    "primary%3AAKN%20ForgeFactory%2Fgguf%2Fqwen3.5-4b%2FQwen3.5-4B-Q4_K_M.gguf",
                "/storage/emulated/0",
            ),
        )
        assertEquals(
            "/storage/emulated/0/AKN ForgeFactory/gguf/qwen3.5-4b/mmproj-BF16.gguf",
            SafPathResolver.directPathFromUriString(
                "content://com.android.externalstorage.documents/document/" +
                    "primary%3AAKN%20ForgeFactory%2Fgguf%2Fqwen3.5-4b%2Fmmproj-BF16.gguf",
                "/storage/emulated/0",
            ),
        )
        val temp = File(System.getProperty("java.io.tmpdir"), "forgefactory-qwen35-${System.nanoTime()}")
        try {
            val root = ForgeFactory.rootDir(temp)
            ForgeFactory.ensureLayout(root)
            val dir = File(root, "gguf/qwen3.5-4b").apply { mkdirs() }
            val model = File(dir, "Qwen3.5-4B-Q4_K_M.gguf").apply { writeText("gguf-test") }
            val mmproj = File(dir, "mmproj-BF16.gguf").apply { writeText("mmproj-test") }
            val modelPath = requireNotNull(
                SafPathResolver.directPathFromUriString(
                    "content://com.android.externalstorage.documents/document/" +
                        "primary%3AAKN%20ForgeFactory%2Fgguf%2Fqwen3.5-4b%2FQwen3.5-4B-Q4_K_M.gguf",
                    temp.absolutePath,
                ),
            )
            val mmprojPath = requireNotNull(
                SafPathResolver.directPathFromUriString(
                    "content://com.android.externalstorage.documents/document/" +
                        "primary%3AAKN%20ForgeFactory%2Fgguf%2Fqwen3.5-4b%2Fmmproj-BF16.gguf",
                    temp.absolutePath,
                ),
            )
            assertEquals(model.canonicalPath, File(modelPath).canonicalPath)
            assertEquals(mmproj.canonicalPath, File(mmprojPath).canonicalPath)
            assertTrue(File(modelPath).isFile && File(modelPath).canRead())
            assertTrue(File(mmprojPath).isFile && File(mmprojPath).canRead())
            assertEquals("gguf-test", File(modelPath).readText())
            assertEquals("mmproj-test", File(mmprojPath).readText())

            val entry = LocalModelEntry(
                id = "qwen35-4b",
                name = "Qwen3.5-4B",
                engine = EngineKind.LLAMA_CPP,
                path = modelPath,
                sizeBytes = model.length(),
                source = "external",
                mmprojPath = mmprojPath,
                supportsVision = true,
                family = "Qwen3.5",
                quant = "Q4_K_M",
                relativePath = "gguf/qwen3.5-4b/Qwen3.5-4B-Q4_K_M.gguf",
            )
            assertTrue(entry.exists())
            val withVision = entry.toLoadConfig(backend = BackendPreference.CPU, includeVision = true)
            assertEquals(modelPath, withVision.modelPath)
            assertEquals(mmprojPath, withVision.mmprojPath)
            assertEquals(BackendPreference.CPU, withVision.backend)
            val textOnly = entry.toLoadConfig(backend = BackendPreference.AUTO, includeVision = false)
            assertEquals(modelPath, textOnly.modelPath)
            assertNull(textOnly.mmprojPath)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `SAF resolver extracts direct POSIX paths and rejects unsupported URIs`() {
        val decoded = SafPathResolver.directPathFromUriString(
            "content://com.android.externalstorage.documents/document/primary%3AAKN%20ForgeFactory%2Fgguf%2Fmodel.gguf",
            "/storage/emulated/0",
        )
        assertEquals("/storage/emulated/0/AKN ForgeFactory/gguf/model.gguf", decoded)
        assertEquals(
            "/storage/emulated/0/Download/a.gguf",
            SafPathResolver.directPathFromUriString(
                "content://com.android.externalstorage.documents/document/primary:Download/a.gguf",
                "/storage/emulated/0",
            ),
        )
        assertEquals(
            "/storage/1A2B/Models/a.gguf",
            SafPathResolver.directPathFromUriString(
                "content://com.android.externalstorage.documents/document/1A2B%3AModels%2Fa.gguf",
                "/storage/emulated/0",
            ),
        )
        assertNull(SafPathResolver.directPathFromUriString("content://com.google.android.apps.docs/document/abc", "/storage/emulated/0"))
        assertNull(SafPathResolver.directPathFromUriString("content://x/document/primary%3A..%2Fsecret", "/storage/emulated/0"))
        assertEquals("/tmp/a.gguf", SafPathResolver.directPathFromUriString("file:///tmp/a.gguf", "/storage/emulated/0"))
    }
}
