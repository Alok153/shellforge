package com.termfold.app.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class V2923MnnTest {

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun `mnn runtime dir symlinks siblings except config json and removes stale links`() {
        val dir = tempDir("mnn-layout")
        try {
            val modelDir = File(dir, "model").apply { mkdirs() }
            File(modelDir, "config.json").writeText("""{"llm_model":"llm.mnn"}""")
            File(modelDir, "llm_config.json").writeText("{}")
            File(modelDir, "llm.mnn").writeText("model-data")
            File(modelDir, "llm.mnn.weight").writeText("weights")
            File(modelDir, "tokenizer.mtok").writeText("tokenizer")

            val runtimeDir = File(dir, "cache/mnn_runtime/model-x")
            val calls = ArrayList<Pair<String, String>>()
            val linker: (String, String) -> Unit = { target, link ->
                calls += target to link
                Files.createSymbolicLink(Paths.get(link), Paths.get(target))
            }
            val linked = MnnRuntimeLayout.prepareSymlinks(modelDir, runtimeDir, linker)
            assertEquals(
                listOf("llm.mnn", "llm.mnn.weight", "llm_config.json", "tokenizer.mtok"),
                linked.sorted(),
            )
            assertFalse("config.json must be written fresh, never symlinked", File(runtimeDir, "config.json").exists())
            assertFalse(calls.any { File(it.first).name == "config.json" })
            assertTrue(calls.any { it.first == File(modelDir, "llm.mnn").absolutePath })
            assertTrue(calls.any { it.first == File(modelDir, "tokenizer.mtok").absolutePath })
            assertTrue(Files.isSymbolicLink(File(runtimeDir, "llm.mnn").toPath()))
            assertEquals(
                File(modelDir, "llm.mnn").absolutePath,
                Files.readSymbolicLink(File(runtimeDir, "llm.mnn").toPath()).toString(),
            )
            // Zero-copy: the link resolves to the same inode/size as the original model file.
            assertEquals(File(modelDir, "llm.mnn").length(), File(runtimeDir, "llm.mnn").length())

            // Running again keeps existing matching links without relinking.
            val countBefore = calls.size
            val again = MnnRuntimeLayout.prepareSymlinks(modelDir, runtimeDir, linker)
            assertEquals(linked.sorted(), again.sorted())
            assertEquals(countBefore, calls.size)

            // A newly added sibling file is linked; stale entries are cleaned up.
            File(modelDir, "extra.txt").writeText("extra")
            File(runtimeDir, "stale.bin").writeText("stale")
            val refreshed = MnnRuntimeLayout.prepareSymlinks(modelDir, runtimeDir, linker)
            assertTrue(refreshed.contains("extra.txt"))
            assertFalse(File(runtimeDir, "stale.bin").exists())
            assertEquals(1, calls.count { it.first.endsWith("extra.txt") })

            // An existing config.json in runtimeDir is left untouched for the freshly generated one.
            File(runtimeDir, "config.json").writeText("""{"fresh":true}""")
            MnnRuntimeLayout.prepareSymlinks(modelDir, runtimeDir, linker)
            assertEquals("""{"fresh":true}""", File(runtimeDir, "config.json").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mnn runtime config preserves model fields and overrides only runtime fields`() {
        val dir = tempDir("mnn-config")
        try {
            val modelDir = File(dir, "model").apply { mkdirs() }
            val original = JSONObject()
                .put("llm_model", "llm.mnn")
                .put("llm_weight", "llm.mnn.weight")
                .put("llm_config", "llm_config.json")
                .put("tokenizer_file", "tokenizer.mtok")
                .put("max_all_tokens", 8192)
                .put("max_new_tokens", 2048)
                .put("thread_num", 8)
                .put("temperature", 0.3)
                .put("top_p", 0.9)
            File(modelDir, "config.json").writeText(original.toString())
            File(modelDir, "llm_config.json").writeText("""{"temperature":0.1}""")
            File(modelDir, "llm.mnn").writeText("mnn")
            File(modelDir, "llm.mnn.weight").writeText("weights")
            File(modelDir, "tokenizer.mtok").writeText("tok")
            val validation = MnnBundleValidator.validate(modelDir)
            assertTrue(validation.summary, validation.valid)
            assertEquals("tokenizer.mtok", validation.tokenizerFile?.name)

            val runtimeDir = File(dir, "cache/mnn_runtime/model-x")
            val tmpDir = File(dir, "cache/mnn_tmp/model-x")
            val config = LoadConfig(
                modelPath = modelDir.absolutePath,
                modelId = "model-x",
                engine = EngineKind.MNN,
                contextSize = 4096,
                threads = 4,
                backend = BackendPreference.GPU,
                precision = "low",
                useMmap = false,
            )
            val base = JSONObject(File(modelDir, "llm_config.json").readText())
            original.keys().forEach { key -> base.put(key, original.opt(key)) }
            val built = MnnConfigBuilder.buildRuntime(
                config = config,
                baseConfigJson = base.toString(),
                validation = validation,
                runtimeDir = runtimeDir,
                tmpDir = tmpDir,
            )
            assertEquals("llm.mnn", built.getString("llm_model"))
            assertEquals("llm.mnn.weight", built.getString("llm_weight"))
            assertEquals("llm_config.json", built.getString("llm_config"))
            assertEquals("tokenizer.mtok", built.getString("tokenizer_file"))
            assertEquals(8192, built.getInt("max_all_tokens"))
            assertEquals(2048, built.getInt("max_new_tokens"))
            assertEquals(8, built.getInt("thread_num"))
            assertEquals(0.9, built.getDouble("top_p"), 0.0001)
            assertEquals(tmpDir.absolutePath, built.getString("tmp_path"))
            assertEquals(tmpDir.absolutePath, built.getString("tmp_path"))
            assertEquals("opencl", built.getString("backend_type"))
            assertEquals("low", built.getString("precision"))
            assertFalse(built.getBoolean("use_mmap"))

            // Exact config.json path (a file, never the directory) is what MNN createLLM reads.
            val runtimeConfig = MnnConfigBuilder.runtimeConfigFile(runtimeDir)
            assertEquals(File(runtimeDir, "config.json"), runtimeConfig)
            assertTrue(runtimeConfig.name == "config.json")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mnn backend passes exact config file path uses symlink runtime layout and logcat filter`() {
        fun source(relative: String): String =
            listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()
        val backend = source("src/main/java/com/termfold/app/llm/MnnLlmBackend.kt")
        assertTrue(backend.contains("MnnRuntimeLayout.prepareSymlinks(modelDir = dir, runtimeDir = runtimeDir)"))
        assertTrue(backend.contains("MnnConfigBuilder.runtimeConfigFile(runtimeDir)"))
        assertTrue(backend.contains("MnnBridge.nativeLoad(runtimeConfigFile.absolutePath, runtimeText)"))
        assertFalse(backend.contains("MnnBridge.nativeLoad(runtimeDir.absolutePath"))
        assertTrue(backend.contains("mnn_runtime"))
        assertTrue(backend.contains("mnn_tmp"))
        assertTrue(backend.contains("Os.symlink"))

        val bundle = source("src/main/java/com/termfold/app/llm/MnnBundle.kt")
        assertTrue(bundle.contains("-t\", maxLines.toString()"))
        assertTrue(bundle.contains("--pid=\$pid"))
        assertTrue(bundle.contains("MNN|mnn|llm|OpenCL|E/"))
        assertTrue(bundle.contains("takeLast(maxLines)"))
    }
}
