package com.termfold.app.llm

import org.junit.Assert.assertEquals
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
