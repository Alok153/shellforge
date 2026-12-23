package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HardwareSupportTest {

    @Test
    fun `OpenCL detection recognizes Adreno vendor library and ICD manifests`() {
        assertTrue(OpenClRuntime.hasDeviceOpenCl({ it == "/vendor/lib64/libOpenCL_adreno.so" }))
        assertTrue(
            OpenClRuntime.hasDeviceOpenCl(
                exists = { false },
                listDir = { dir -> if (dir == "/vendor/etc/OpenCL/vendors") listOf("qcom.icd") else emptyList() },
            ),
        )
        assertFalse(OpenClRuntime.hasDeviceOpenCl({ false }, { emptyList() }))
        assertTrue(OpenClRuntime.isAdreno("Adreno (TM) 750", "SM8650"))
        assertTrue(OpenClRuntime.isAdreno("unknown", "kalama"))
        assertFalse(OpenClRuntime.isAdreno("Mali-G715", "MT6989"))
    }

    @Test
    fun `OpenCL device probe reports CPU fallback and Adreno OpenCL notes`() {
        val missing = OpenClRuntime.detectDevice(
            exists = { false },
            listDir = { emptyList() },
            hardware = "qcom",
            soc = "SM8650",
            gpu = "adreno",
        )
        assertFalse(missing.openClAvailable)
        assertFalse(missing.adreno)
        assertTrue(missing.note.contains("CPU fallback"))

        val adreno = OpenClRuntime.detectDevice(
            exists = { it == "/vendor/lib64/libOpenCL_adreno.so" },
            listDir = { emptyList() },
            hardware = "qcom",
            soc = "SM8650",
            gpu = "adreno",
        )
        assertTrue(adreno.openClAvailable)
        assertTrue(adreno.adreno)
        assertEquals("Adreno OpenCL runtime detected", adreno.note)
    }

    @Test
    fun `NPU detection requires a runtime library and explains unsupported engines`() {
        assertFalse(
            NpuRuntime.detect(
                exists = { false },
                hardware = "qcom SM8650",
                soc = "SM8650",
                extraNativeLibs = listOf("libllama.so", "libMNN.so"),
            ),
        )
        assertTrue(NpuRuntime.detect(exists = { it == "/vendor/lib64/liblitert_npu.so" }))
        assertTrue(NpuRuntime.detect(exists = { false }, extraNativeLibs = listOf("liblitert_dispatch.so")))
        assertTrue(NpuRuntime.explanation(true, EngineKind.LITERT_LM).contains("detected"))
        assertTrue(NpuRuntime.explanation(false, EngineKind.LITERT_LM).contains("No supported"))
        assertTrue(NpuRuntime.explanation(false, EngineKind.LLAMA_CPP).contains("LiteRT-LM"))
        assertTrue(NpuRuntime.explanation(false, EngineKind.MNN).contains("LiteRT-LM"))
    }

    @Test
    fun `MoE detector covers names tags architecture and large GGUF over 60 percent RAM`() {
        assertTrue(MoeDetector.looksLikeMoe("Qwen3 30B-A3B"))
        assertTrue(MoeDetector.looksLikeMoe("Qwen3 30B A3B"))
        assertTrue(MoeDetector.looksLikeMoe("Qwen3 Coder 30B-A3B Abliterated"))
        assertTrue(MoeDetector.looksLikeMoe("Qwen3.5 35B-A3B"))
        assertTrue(MoeDetector.looksLikeMoe("Mixtral 8x7B"))
        assertTrue(MoeDetector.looksLikeMoe("DeepSeek-V2-Lite MoE"))
        assertTrue(MoeDetector.looksLikeMoe("DeepSeek-V3 MoE"))
        assertTrue(MoeDetector.looksLikeMoe("some-model", tags = listOf("MoE")))
        assertTrue(MoeDetector.looksLikeMoe("some-model", architecture = "qwen3moe"))
        assertFalse(MoeDetector.looksLikeMoe("Qwen2.5 Coder 7B"))
        assertFalse(MoeDetector.looksLikeMoe("Llama 3.3 70B"))
        assertFalse(MoeDetector.looksLikeMoe("DeepSeek-R1-Distill-Qwen 1.5B"))
        assertFalse(MoeDetector.looksLikeMoe("Gemma 3 1B"))
        assertFalse(MoeDetector.looksLikeMoe("Gemma 4 E2B"))
        assertFalse(MoeDetector.looksLikeMoe("Devstral Small 24B"))

        val total = 12L * 1024 * 1024 * 1024
        assertTrue(MoeDetector.isLargeGguf((total * 0.61).toLong(), total))
        assertFalse(MoeDetector.isLargeGguf((total * 0.60).toLong(), total))
        assertFalse(MoeDetector.isLargeGguf(20L * 1024 * 1024 * 1024, total, EngineKind.MNN))
        assertTrue(MoeDetector.isMoeModel("Qwen3 30B-A3B", modelBytes = 18L * 1024 * 1024 * 1024, totalRamBytes = total))
        assertTrue(MoeDetector.isMoeModel("Qwen3.5 35B-A3B", modelBytes = 20L * 1024 * 1024 * 1024, totalRamBytes = total))
        // Dense large models must never be mistaken for MoE just because of file/RAM size.
        assertFalse(MoeDetector.isMoeModel("Plain 70B", modelBytes = 8L * 1024 * 1024 * 1024, totalRamBytes = total))
        assertFalse(MoeDetector.isMoeModel("Devstral Small 24B GGUF + mmproj", modelBytes = 14L * 1024 * 1024 * 1024, totalRamBytes = total))
        assertFalse(MoeDetector.isMoeModel("DeepSeek-R1-Distill-Qwen 1.5B GGUF", modelBytes = 1L * 1024 * 1024 * 1024, totalRamBytes = total))
        assertFalse(MoeDetector.isMoeModel("Gemma 3 1B GGUF", modelBytes = 1L * 1024 * 1024 * 1024, totalRamBytes = total))
        assertFalse(MoeDetector.isMoeModel("Gemma 4 E2B GGUF + mmproj", modelBytes = 3L * 1024 * 1024 * 1024, totalRamBytes = total))
        assertTrue(MoeDetector.isMoeModel("Any", metadataMoe = true))
        assertTrue(MoeDetector.isMoeModel("Any", expertCount = 8))
        assertFalse(MoeDetector.isMoeModel("Any", expertCount = 1))
        assertTrue(MoeDetector.isMoeModel("Qwen3 30B-A3B", engine = EngineKind.MNN))
    }

    @Test
    fun `MoE streaming eligibility requires 12 GB RAM and headroom and estimates 35 percent resident`() {
        val total = 12L * 1024 * 1024 * 1024
        val model = 18L * 1024 * 1024 * 1024
        assertTrue(MoeDetector.streamingEligible(true, total, model + MoeDetector.STREAMING_STORAGE_HEADROOM_BYTES, model))
        assertFalse(MoeDetector.streamingEligible(true, total, model + MoeDetector.STREAMING_STORAGE_HEADROOM_BYTES - 1, model))
        assertFalse(MoeDetector.streamingEligible(true, 8L * 1024 * 1024 * 1024, model * 2, model))
        assertFalse(MoeDetector.streamingEligible(false, total, model * 2, model))
        assertEquals((model * 0.35).toLong(), MoeDetector.residentEstimateBytes(model))
        assertEquals(0L, MoeDetector.residentEstimateBytes(-5L))
    }

    @Test
    fun `GGUF metadata scan detects MoE keys`() {
        val file = File.createTempFile("moe-scan-", ".gguf")
        try {
            file.writeBytes(ByteArray(4096) { 0 } + "general.architecture=qwen3moe".toByteArray())
            assertTrue(MoeDetector.ggufFileLooksLikeMoe(file))
            val plain = File.createTempFile("plain-scan-", ".gguf")
            try {
                plain.writeBytes("general.architecture=llama".toByteArray())
                assertFalse(MoeDetector.ggufFileLooksLikeMoe(plain))
            } finally {
                plain.delete()
            }
            val denseMeta = File.createTempFile("dense-expert-scan-", ".gguf")
            try {
                denseMeta.writeBytes(
                    "expert_count".toByteArray() + byteArrayOf(4, 0, 0, 0, 1, 0, 0, 0),
                )
                assertFalse(MoeDetector.ggufFileLooksLikeMoe(denseMeta))
                denseMeta.writeBytes("expert_count=1".toByteArray())
                assertFalse(MoeDetector.ggufFileLooksLikeMoe(denseMeta))
            } finally {
                denseMeta.delete()
            }
            val sparseMeta = File.createTempFile("sparse-expert-scan-", ".gguf")
            try {
                sparseMeta.writeBytes(
                    "expert_count".toByteArray() + byteArrayOf(4, 0, 0, 0, 8, 0, 0, 0),
                )
                assertTrue(MoeDetector.ggufFileLooksLikeMoe(sparseMeta))
                sparseMeta.writeBytes("expert_count = 8".toByteArray())
                assertTrue(MoeDetector.ggufFileLooksLikeMoe(sparseMeta))
            } finally {
                sparseMeta.delete()
            }
        } finally {
            file.delete()
        }
    }
}
