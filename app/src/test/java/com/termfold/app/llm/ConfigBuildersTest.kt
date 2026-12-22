package com.termfold.app.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBuildersTest {

    private fun load(
        engine: EngineKind,
        contextSize: Int = 4096,
        backend: BackendPreference = BackendPreference.AUTO,
    ) = LoadConfig(
        modelPath = "/data/local/tmp/model.bin",
        modelId = "test-model",
        modelName = "Test Model",
        engine = engine,
        modelBytes = 1_000_000_000L,
        contextSize = contextSize,
        threads = 4,
        backend = backend,
    )

    @Test
    fun `llama config defaults follow the Local Models contract`() {
        val spec = LlamaConfigBuilder.build(load(EngineKind.LLAMA_CPP))
        assertEquals(4096, spec.contextSize)
        assertEquals(4, spec.threads)
        assertEquals(512, spec.batch)
        assertEquals(512, spec.ubatch)
        assertEquals(0, spec.gpuLayers)
        assertEquals(0, spec.nCpuMoeLayers)
        assertTrue(spec.useMmap)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, spec.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, spec.kvTypeV)
        assertEquals(LlamaConfigBuilder.FLASH_ATTN_ENABLED, spec.flashAttention)
        assertNull(spec.moeTensorPattern)
    }

    @Test
    fun `llama config clamps context threads and supports KV types and MoE offload`() {
        val low = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, contextSize = 128).copy(
                threads = 0,
                useMmap = false,
                flashAttention = false,
                kvCacheType = "f16",
                nCpuMoe = 32,
            ),
        )
        assertEquals(2048, low.contextSize)
        assertEquals(1, low.threads)
        assertEquals(512, low.batch)
        assertFalse(low.useMmap)
        assertEquals(LlamaConfigBuilder.FLASH_ATTN_DISABLED, low.flashAttention)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, low.kvTypeK)
        assertEquals(32, low.nCpuMoeLayers)
        assertEquals(LlamaConfigBuilder.MOE_EXPERT_PATTERN, low.moeTensorPattern)

        val high = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, contextSize = 99_999).copy(
                threads = 64,
                kvCacheType = "q4_0",
                nCpuMoe = 1000,
            ),
        )
        assertEquals(16384, high.contextSize)
        assertEquals(16, high.threads)
        assertEquals(512, high.batch)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q4_0, high.kvTypeK)
        assertEquals(128, high.nCpuMoeLayers)

        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, LlamaConfigBuilder.kvType("unknown"))
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q4_0, LlamaConfigBuilder.kvType("Q4"))
        assertTrue(LlamaConfigBuilder.kvBytesPerToken("f16") > LlamaConfigBuilder.kvBytesPerToken("q8_0"))
        assertTrue(LlamaConfigBuilder.kvBytesPerToken("q8_0") > LlamaConfigBuilder.kvBytesPerToken("q4_0"))
    }

    @Test
    fun `llama GPU request stays on CPU because no GPU backend is compiled`() {
        val spec = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.GPU),
        )
        assertEquals(0, spec.gpuLayers)
    }

    @Test
    fun `litert config clamps context resolves Auto to CPU and keeps chosen backends`() {
        val auto = LiteRtConfigBuilder.build(load(EngineKind.LITERT_LM))
        assertEquals(BackendPreference.CPU, auto.backend)
        assertEquals(4096, auto.contextSize)
        assertEquals(4096, auto.maxNumTokens)
        assertEquals(4, auto.threads)
        assertFalse(auto.supportsImages)

        val gpu = LiteRtConfigBuilder.build(
            load(EngineKind.LITERT_LM, backend = BackendPreference.GPU).copy(
                threads = 99,
                contextSize = 100,
                maxNumTokens = 2048,
            ),
        )
        assertEquals(BackendPreference.GPU, gpu.backend)
        assertEquals(16, gpu.threads)
        assertEquals(LiteRtConfigBuilder.MIN_CONTEXT, gpu.contextSize)
        assertEquals(2048, gpu.maxNumTokens)

        val npu = LiteRtConfigBuilder.build(
            load(EngineKind.LITERT_LM, contextSize = 65_536, backend = BackendPreference.NPU)
                .copy(maxNumTokens = 999_999, cacheDir = "/cache/litertlm"),
        )
        assertEquals(BackendPreference.NPU, npu.backend)
        assertEquals(LiteRtConfigBuilder.MAX_CONTEXT, npu.contextSize)
        assertEquals(LiteRtConfigBuilder.MAX_CONTEXT, npu.maxNumTokens)
        assertEquals("/cache/litertlm", npu.cacheDir)
    }

    @Test
    fun `litert vision is gated by mmproj and only on the litert engine`() {
        val textOnly = LiteRtConfigBuilder.build(load(EngineKind.LITERT_LM))
        assertFalse(textOnly.supportsImages)

        val withProjector = LiteRtConfigBuilder.build(
            load(EngineKind.LITERT_LM).copy(mmprojPath = "/models/mmproj.gguf"),
        )
        assertTrue(withProjector.supportsImages)

        val importedBuiltin = LiteRtConfigBuilder.build(
            load(EngineKind.LITERT_LM).copy(mmprojPath = "builtin"),
        )
        assertTrue(importedBuiltin.supportsImages)

        val wrongEngine = LiteRtConfigBuilder.build(
            load(EngineKind.LLAMA_CPP).copy(mmprojPath = "builtin"),
        )
        assertFalse(wrongEngine.supportsImages)
    }

    @Test
    fun `mnn config overlays runtime choices and preserves model json`() {
        val base = """
            {
              "llm_config": {"model_type": "qwen2_5", "tie_embeddings": true},
              "tokenizer": {"type": "bpe"},
              "jinja": {"chat_template": "{{ messages }}"}
            }
        """.trimIndent()
        val config = load(EngineKind.MNN, contextSize = 6144, backend = BackendPreference.GPU)
            .copy(threads = 6, precision = "high", useMmap = false)
        val merged = MnnConfigBuilder.build(config, base)
        assertEquals(6, merged.getInt("thread_num"))
        assertEquals("high", merged.getString("precision"))
        assertEquals("opencl", merged.getString("backend_type"))
        assertFalse(merged.getBoolean("use_mmap"))
        assertEquals(6144, merged.getInt("max_all_tokens"))
        assertEquals(512, merged.getInt("max_new_tokens"))
        assertTrue(merged.getBoolean("reuse_kv"))
        assertTrue(merged.getBoolean("async"))
        assertEquals("mixed", merged.getString("sampler_type"))
        // Unknown model keys survive untouched.
        assertTrue(merged.getJSONObject("llm_config").getBoolean("tie_embeddings"))
        assertEquals("bpe", merged.getJSONObject("tokenizer").getString("type"))
        assertEquals("{{ messages }}", merged.getJSONObject("jinja").getString("chat_template"))

        val parsed = JSONObject(MnnConfigBuilder.buildJson(config, base))
        assertEquals("opencl", parsed.getString("backend_type"))
    }

    @Test
    fun `mnn config defaults CPU precision and clamps context`() {
        val cpu = MnnConfigBuilder.build(
            load(EngineKind.MNN, contextSize = 128).copy(precision = "bogus"),
            null,
        )
        assertEquals("cpu", cpu.getString("backend_type"))
        assertEquals("low", cpu.getString("precision"))
        assertEquals(MnnConfigBuilder.MIN_CONTEXT, cpu.getInt("max_all_tokens"))

        val clamped = MnnConfigBuilder.build(
            load(EngineKind.MNN, contextSize = 100_000).copy(threads = 0),
            "{ not valid json",
        )
        assertEquals(MnnConfigBuilder.MAX_CONTEXT, clamped.getInt("max_all_tokens"))
        assertEquals(1, clamped.getInt("thread_num"))
    }
}
