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
        // Auto prefers OpenCL when present and the JNI bridge falls back to CPU otherwise.
        val spec = LlamaConfigBuilder.build(load(EngineKind.LLAMA_CPP))
        assertEquals(4096, spec.contextSize)
        assertEquals(4, spec.threads)
        assertEquals(6, spec.threadsBatch)
        assertEquals(512, spec.batch)
        assertEquals(256, spec.ubatch)
        assertEquals(LlamaConfigBuilder.DEFAULT_GPU_LAYERS, spec.gpuLayers)
        assertEquals(99, spec.gpuLayers)
        assertTrue(spec.openClRequested)
        assertEquals(0, spec.nCpuMoeLayers)
        assertTrue(spec.useMmap)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, spec.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, spec.kvTypeV)
        assertEquals(LlamaConfigBuilder.FLASH_ATTN_ENABLED, spec.flashAttention)
        assertNull(spec.moeTensorPattern)
        assertEquals(
            mapOf(LlamaConfigBuilder.OPENCL_ADRENO_XMEM_ENV to "1"),
            spec.environment,
        )
        assertEquals(0, spec.resolvedGpuLayers(openClAvailable = false))
        assertEquals(99, spec.resolvedGpuLayers(openClAvailable = true))

        val cpu = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.CPU),
        )
        assertEquals(0, cpu.gpuLayers)
        assertFalse(cpu.openClRequested)
        assertTrue(cpu.environment.isEmpty())
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, cpu.kvTypeK)
    }

    @Test
    fun `llama config clamps context threads and supports KV types and MoE offload`() {
        val low = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, contextSize = 128, backend = BackendPreference.CPU).copy(
                threads = 0,
                useMmap = false,
                flashAttention = false,
                kvCacheType = "f16",
                nCpuMoe = 32,
            ),
        )
        assertEquals(2048, low.contextSize)
        assertEquals(1, low.threads)
        assertEquals(6, low.threadsBatch)
        assertEquals(512, low.batch)
        assertEquals(256, low.ubatch)
        assertEquals(0, low.gpuLayers)
        assertFalse(low.openClRequested)
        assertTrue(low.environment.isEmpty())
        assertFalse(low.useMmap)
        assertEquals(LlamaConfigBuilder.FLASH_ATTN_DISABLED, low.flashAttention)
        assertEquals(
            "CPU-only loads always use q8_0 KV even when f16 is requested",
            LlamaConfigBuilder.GGML_TYPE_Q8_0,
            low.kvTypeK,
        )
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, low.kvTypeV)
        assertEquals(32, low.nCpuMoeLayers)
        assertEquals(LlamaConfigBuilder.MOE_EXPERT_PATTERN, low.moeTensorPattern)

        val high = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, contextSize = 99_999, backend = BackendPreference.CPU).copy(
                threads = 64,
                kvCacheType = "q4_0",
                nCpuMoe = 1000,
            ),
        )
        assertEquals(32768, high.contextSize)
        assertEquals(16, high.threads)
        assertEquals(16, high.threadsBatch)
        assertEquals(512, high.batch)
        assertEquals(256, high.ubatch)
        assertEquals(0, high.gpuLayers)
        assertEquals(
            "CPU-only loads force q8_0 KV even when q4_0 is requested",
            LlamaConfigBuilder.GGML_TYPE_Q8_0,
            high.kvTypeK,
        )
        assertEquals(128, high.nCpuMoeLayers)

        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, LlamaConfigBuilder.kvType("unknown"))
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q4_0, LlamaConfigBuilder.kvType("Q4"))
        assertTrue(LlamaConfigBuilder.kvBytesPerToken("f16") > LlamaConfigBuilder.kvBytesPerToken("q8_0"))
        assertTrue(LlamaConfigBuilder.kvBytesPerToken("q8_0") > LlamaConfigBuilder.kvBytesPerToken("q4_0"))
    }

    @Test
    fun `KV cache type is dictated by path f16 for GPU OpenCL and q8_0 for CPU only`() {
        val gpuRequestedQ8 = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.GPU).copy(kvCacheType = "q8_0"),
        )
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, gpuRequestedQ8.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, gpuRequestedQ8.kvTypeV)
        assertTrue(gpuRequestedQ8.openClRequested)
        assertEquals(99, gpuRequestedQ8.gpuLayers)

        val hybridRequestedQ4 = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.HYBRID).copy(kvCacheType = "q4_0"),
        )
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, hybridRequestedQ4.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, hybridRequestedQ4.kvTypeV)
        assertTrue(hybridRequestedQ4.openClRequested)

        val autoRequestedQ4 = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.AUTO).copy(kvCacheType = "q4_0"),
        )
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, autoRequestedQ4.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, autoRequestedQ4.kvTypeV)

        val cpuRequestedF16 = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.CPU).copy(kvCacheType = "f16"),
        )
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, cpuRequestedF16.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, cpuRequestedF16.kvTypeV)
        assertFalse(cpuRequestedF16.openClRequested)
        assertEquals(0, cpuRequestedF16.gpuLayers)
        assertTrue(cpuRequestedF16.environment.isEmpty())
    }

    @Test
    fun `llama GPU request enables OpenCL full offload f16 KV and Adreno xmem env`() {
        val spec = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.GPU),
        )
        assertEquals(99, spec.gpuLayers)
        assertTrue(spec.openClRequested)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, spec.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, spec.kvTypeV)
        assertEquals(LlamaConfigBuilder.DEFAULT_GPU_THREADS, spec.threads)
        assertEquals(LlamaConfigBuilder.DEFAULT_THREADS_BATCH, spec.threadsBatch)
        assertEquals(512, spec.batch)
        assertEquals(256, spec.ubatch)
        assertEquals(LlamaConfigBuilder.FLASH_ATTN_ENABLED, spec.flashAttention)
        assertTrue(spec.useMmap)
        assertEquals(
            mapOf(LlamaConfigBuilder.OPENCL_ADRENO_XMEM_ENV to "1"),
            spec.environment,
        )
        // Explicit CPU fallback yields no GPU layers.
        assertEquals(0, spec.resolvedGpuLayers(openClAvailable = false))
        assertEquals(99, spec.resolvedGpuLayers(openClAvailable = true))
        assertNull(spec.moeTensorPattern)

        // GPU/OpenCL always uses the fixed 4/6 thread pair, even if a stale config asks for 8.
        val explicit = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.GPU).copy(threads = 8),
        )
        assertEquals(LlamaConfigBuilder.DEFAULT_GPU_THREADS, explicit.threads)
        assertEquals(4, explicit.threads)
        assertEquals(LlamaConfigBuilder.DEFAULT_THREADS_BATCH, explicit.threadsBatch)
        assertEquals(6, explicit.threadsBatch)
    }

    @Test
    fun `default LoadConfig uses four threads and thinking mode defaults off`() {
        val config = LoadConfig(
            modelPath = "/models/Model-Q4_K_M.gguf",
            modelId = "model",
            engine = EngineKind.LLAMA_CPP,
        )
        assertEquals(4, config.threads)
        assertEquals(4096, config.contextSize)
        assertEquals(BackendPreference.AUTO, config.backend)
        assertTrue(config.useMmap)
        assertTrue(config.flashAttention)
        assertFalse(config.thinkingMode)
        assertEquals(256, config.cacheReuse)
        assertEquals(1024, config.cacheRamMib)

        val restored = LoadConfig.fromJson(config.toJson())
        assertEquals(4, restored.threads)
        assertTrue(restored.useMmap)
        assertTrue(restored.flashAttention)
        assertFalse(restored.thinkingMode)

        // Older persisted configs without the thread/thinking keys pick up the new defaults.
        val legacy = LoadConfig.fromJson(
            JSONObject()
                .put("modelPath", "/models/model.gguf")
                .put("modelId", "model")
                .put("engine", "LLAMA_CPP"),
        )
        assertEquals(4, legacy.threads)
        assertFalse(legacy.thinkingMode)

        val on = LoadConfig.fromJson(config.copy(thinkingMode = true).toJson())
        assertTrue(on.thinkingMode)

        val entry = LocalModelEntry(
            id = "qwen3",
            name = "Qwen3",
            engine = EngineKind.LLAMA_CPP,
            path = "/models/qwen3.gguf",
            sizeBytes = 1L,
        )
        assertFalse(entry.toLoadConfig().thinkingMode)
        assertTrue(entry.toLoadConfig(thinkingMode = true).thinkingMode)
    }

    @Test
    fun `llama hybrid request offloads MoE experts and keeps f16 cache`() {
        val spec = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.HYBRID)
                .copy(nCpuMoe = 24, kvCacheType = "f16"),
        )
        assertEquals(99, spec.gpuLayers)
        assertEquals(24, spec.nCpuMoeLayers)
        assertEquals(LlamaConfigBuilder.DEFAULT_GPU_THREADS, spec.threads)
        assertEquals(LlamaConfigBuilder.DEFAULT_THREADS_BATCH, spec.threadsBatch)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, spec.kvTypeK)
        assertEquals(LlamaConfigBuilder.MOE_EXPERT_PATTERN, spec.moeTensorPattern)
        assertEquals("1", spec.environment[LlamaConfigBuilder.OPENCL_ADRENO_XMEM_ENV])
    }

    @Test
    fun `llama MoE disk streaming forces mmap carries cache fields and reports MoE pattern`() {
        val streamed = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, backend = BackendPreference.CPU)
                .copy(
                    contextSize = 0,
                    isMoe = true,
                    moeStreaming = true,
                    useMmap = false,
                    nCpuMoe = 0,
                    moeCacheMib = 640,
                    cacheReuse = 128,
                    cacheRamMib = 512,
                ),
        )
        assertEquals(4096, streamed.contextSize)
        assertTrue(streamed.useMmap)
        assertTrue(streamed.moeStreaming)
        assertEquals(LlamaConfigBuilder.MOE_EXPERT_PATTERN, streamed.moeTensorPattern)
        assertEquals(640L * 1024 * 1024, streamed.moeCacheBytes)
        assertEquals(0.35f, streamed.moeCacheCpuShare, 0.0001f)
        assertEquals(128, streamed.cacheReuse)
        assertEquals(512, streamed.cacheRamMib)
        assertEquals(0, streamed.gpuLayers)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, streamed.kvTypeK)

        val expanded = LlamaConfigBuilder.build(
            load(EngineKind.LLAMA_CPP, contextSize = 16384, backend = BackendPreference.CPU)
                .copy(moeStreaming = true, moeCacheMib = 0),
        )
        assertEquals(16384, expanded.contextSize)
        assertEquals(0L, expanded.moeCacheBytes)
        assertEquals(0f, expanded.moeCacheCpuShare, 0.0001f)
    }

    @Test
    fun `litert config clamps context resolves Auto and Hybrid to GPU and keeps explicit CPU and NPU`() {
        val auto = LiteRtConfigBuilder.build(load(EngineKind.LITERT_LM))
        assertEquals(BackendPreference.GPU, auto.backend)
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

        val hybrid = LiteRtConfigBuilder.build(
            load(EngineKind.LITERT_LM, backend = BackendPreference.HYBRID),
        )
        assertEquals(BackendPreference.GPU, hybrid.backend)

        val cpu = LiteRtConfigBuilder.build(
            load(EngineKind.LITERT_LM, backend = BackendPreference.CPU),
        )
        assertEquals(BackendPreference.CPU, cpu.backend)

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
    fun `llama backend forwards native runtime config defaults to JNI`() {
        val config = LoadConfig(
            modelPath = "/models/Qwen3.5-4B-Q4_K_M.gguf",
            modelId = "qwen3.5-4b",
            modelName = "Qwen3.5 4B",
            engine = EngineKind.LLAMA_CPP,
            backend = BackendPreference.GPU,
        )
        val call = LlamaCppBackend.nativeCall(config, "/data/app/com.akn.shellforge/lib/arm64")
        assertEquals("/models/Qwen3.5-4B-Q4_K_M.gguf", call.modelPath)
        assertEquals(4096, call.nCtx)
        assertEquals(4, call.nThreads)
        assertEquals(6, call.nThreadsBatch)
        assertEquals(512, call.nBatch)
        assertEquals(256, call.nUbatch)
        assertEquals(99, call.nGpuLayers)
        assertTrue(call.useMmap)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, call.kvTypeK)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_F16, call.kvTypeV)
        assertEquals(LlamaConfigBuilder.FLASH_ATTN_ENABLED, call.flashAttn)
        assertTrue(call.openClRequested)
        assertEquals(256, call.cacheReuse)
        assertEquals(1024, call.cacheRamMib)
        assertEquals("/data/app/com.akn.shellforge/lib/arm64", call.nativeLibraryDir)

        val cpu = LlamaCppBackend.nativeCall(
            config.copy(backend = BackendPreference.CPU, kvCacheType = "q8_0"),
            "/lib",
        )
        assertEquals(0, cpu.nGpuLayers)
        assertFalse(cpu.openClRequested)
        assertEquals(LlamaConfigBuilder.GGML_TYPE_Q8_0, cpu.kvTypeK)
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
