package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiteRtFallbackTest {

    @Test
    fun `Auto prefers GPU then retries GPU text-only then CPU fallback`() {
        val attempts = LiteRtFallback.attempts(
            requested = BackendPreference.AUTO,
            effective = BackendPreference.GPU,
            supportsImages = true,
        )
        assertEquals(3, attempts.size)

        assertEquals(BackendPreference.GPU, attempts[0].backend)
        assertTrue(attempts[0].includeVision)
        assertEquals(LiteRtFallback.GPU_LABEL, attempts[0].label)
        assertEquals(LiteRtFallback.GPU_NOTE, attempts[0].note)

        assertEquals(
            "vision retry keeps the full GPU backend without a CPU sub-backend",
            BackendPreference.GPU,
            attempts[1].backend,
        )
        assertFalse(attempts[1].includeVision)
        assertEquals(LiteRtFallback.GPU_LABEL, attempts[1].label)
        assertEquals(LiteRtFallback.TEXT_ONLY_NOTE, attempts[1].note)

        assertEquals(BackendPreference.CPU, attempts[2].backend)
        assertFalse(attempts[2].includeVision)
        assertEquals(LiteRtFallback.CPU_LABEL, attempts[2].label)
        assertEquals(LiteRtFallback.AUTO_FALLBACK_NOTE, attempts[2].note)

        val textOnly = LiteRtFallback.attempts(
            requested = BackendPreference.AUTO,
            effective = BackendPreference.GPU,
            supportsImages = false,
        )
        assertEquals(listOf(BackendPreference.GPU, BackendPreference.CPU), textOnly.map { it.backend })
        assertTrue(textOnly.none { it.includeVision })
        assertEquals(LiteRtFallback.GPU_NOTE, textOnly[0].note)
        assertEquals(LiteRtFallback.AUTO_FALLBACK_NOTE, textOnly[1].note)
    }

    @Test
    fun `explicit CPU always stays a single text-only attempt with no vision or audio`() {
        listOf(true, false).forEach { supportsImages ->
            val attempts = LiteRtFallback.attempts(
                requested = BackendPreference.CPU,
                effective = BackendPreference.CPU,
                supportsImages = supportsImages,
            )
            assertEquals(1, attempts.size)
            assertEquals(BackendPreference.CPU, attempts[0].backend)
            assertFalse(attempts[0].includeVision)
            assertEquals(LiteRtFallback.CPU_LABEL, attempts[0].label)
            assertNull(attempts[0].note)
        }
        assertEquals("GPU text-only retry (vision unavailable)", LiteRtFallback.TEXT_ONLY_NOTE)
    }

    @Test
    fun `GPU Hybrid and NPU keep exact labels without silent CPU attempts`() {
        val gpuVision = LiteRtFallback.attempts(
            BackendPreference.GPU,
            BackendPreference.GPU,
            supportsImages = true,
        )
        assertEquals(2, gpuVision.size)
        assertEquals(BackendPreference.GPU, gpuVision[0].backend)
        assertTrue(gpuVision[0].includeVision)
        assertEquals(LiteRtFallback.GPU_LABEL, gpuVision[0].label)
        assertEquals(LiteRtFallback.GPU_NOTE, gpuVision[0].note)
        assertEquals(BackendPreference.GPU, gpuVision[1].backend)
        assertFalse(gpuVision[1].includeVision)
        assertEquals(LiteRtFallback.TEXT_ONLY_NOTE, gpuVision[1].note)

        val gpuTextOnly = LiteRtFallback.attempts(
            BackendPreference.GPU,
            BackendPreference.GPU,
            supportsImages = false,
        )
        assertEquals(1, gpuTextOnly.size)
        assertEquals(BackendPreference.GPU, gpuTextOnly[0].backend)
        assertFalse(gpuTextOnly[0].includeVision)
        assertEquals(LiteRtFallback.GPU_NOTE, gpuTextOnly[0].note)

        val hybridVision = LiteRtFallback.attempts(
            BackendPreference.HYBRID,
            BackendPreference.GPU,
            supportsImages = true,
        )
        assertEquals(2, hybridVision.size)
        assertTrue(hybridVision.all { it.backend == BackendPreference.GPU })
        assertTrue(hybridVision[0].includeVision)
        assertFalse(hybridVision[1].includeVision)

        val hybridTextOnly = LiteRtFallback.attempts(
            BackendPreference.HYBRID,
            BackendPreference.GPU,
            supportsImages = false,
        )
        assertEquals(1, hybridTextOnly.size)
        assertEquals(BackendPreference.GPU, hybridTextOnly[0].backend)

        listOf(true, false).forEach { supportsImages ->
            val npu = LiteRtFallback.attempts(
                BackendPreference.NPU,
                BackendPreference.NPU,
                supportsImages = supportsImages,
            )
            assertEquals(1, npu.size)
            assertEquals(BackendPreference.NPU, npu[0].backend)
            assertFalse(npu[0].includeVision)
            assertEquals(LiteRtFallback.NPU_LABEL, npu[0].label)
            assertEquals(LiteRtFallback.NPU_NOTE, npu[0].note)
        }
    }

    @Test
    fun `tokenBudgets retries GPU above 4096 once and never retries CPU`() {
        val gpu = LiteRtFallback.attempts(
            BackendPreference.GPU,
            BackendPreference.GPU,
            supportsImages = false,
        ).single()
        assertEquals(
            listOf(8192, LiteRtFallback.RETRY_MAX_NUM_TOKENS),
            LiteRtFallback.tokenBudgets(gpu, 8192),
        )
        assertEquals(
            listOf(32_768, LiteRtFallback.RETRY_MAX_NUM_TOKENS),
            LiteRtFallback.tokenBudgets(gpu, 99_999),
        )
        assertEquals(listOf(4096), LiteRtFallback.tokenBudgets(gpu, 4096))
        assertEquals(listOf(2048), LiteRtFallback.tokenBudgets(gpu, 2048))

        val cpuTextOnly = LiteRtAttempt(
            backend = BackendPreference.CPU,
            includeVision = false,
            label = LiteRtFallback.CPU_LABEL,
            note = null,
        )
        assertEquals(listOf(8192), LiteRtFallback.tokenBudgets(cpuTextOnly, 8192))
        val cpuVision = LiteRtAttempt(
            backend = BackendPreference.CPU,
            includeVision = true,
            label = LiteRtFallback.CPU_LABEL,
            note = null,
        )
        assertEquals(listOf(8192), LiteRtFallback.tokenBudgets(cpuVision, 8192))

        val npu = LiteRtAttempt(
            backend = BackendPreference.NPU,
            includeVision = false,
            label = LiteRtFallback.NPU_LABEL,
            note = LiteRtFallback.NPU_NOTE,
        )
        assertEquals(listOf(8192), LiteRtFallback.tokenBudgets(npu, 8192))
    }

    @Test
    fun `runAttempts falls back across GPU vision GPU text-only and CPU preserving failures`() {
        val attempts = LiteRtFallback.attempts(
            requested = BackendPreference.AUTO,
            effective = BackendPreference.GPU,
            supportsImages = true,
        )
        val seen = ArrayList<LiteRtAttempt>()
        val (result, chosen) = LiteRtFallback.runAttempts(attempts) { attempt ->
            seen += attempt
            if (attempt.backend != BackendPreference.CPU) {
                throw IllegalStateException(
                    if (attempt.includeVision) "gpu vision init failed" else "gpu text-only init failed",
                )
            }
            "fresh-cpu-engine"
        }
        assertEquals("fresh-cpu-engine", result)
        assertEquals(attempts[2], chosen)
        assertEquals(attempts, seen)
        assertEquals(LiteRtFallback.CPU_LABEL, chosen.label)
        assertEquals(LiteRtFallback.AUTO_FALLBACK_NOTE, chosen.note)

        // If all attempts fail, every failure is preserved in order.
        val failure = runCatching {
            LiteRtFallback.runAttempts(attempts) { attempt ->
                throw IllegalStateException("failed ${attempt.backend}/${attempt.includeVision}")
            }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure is LiteRtAttemptsException)
        val attemptsFailure = failure as LiteRtAttemptsException
        assertEquals(3, attemptsFailure.failures.size)
        assertEquals(attempts, attemptsFailure.failures.map { it.attempt })
        assertEquals(
            listOf(BackendPreference.GPU, BackendPreference.GPU, BackendPreference.CPU),
            attemptsFailure.failures.map { it.attempt.backend },
        )
        assertTrue(attemptsFailure.message!!.contains("failed GPU/true"))
        assertTrue(
            attemptsFailure.message!!.contains("LiteRT-LM · GPU"),
        )
        assertTrue(attemptsFailure.message!!.contains("LiteRT-LM · CPU"))

        // Cancellation is never converted into a fallback attempt.
        val cancelled = runCatching {
            LiteRtFallback.runAttempts(attempts) {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(cancelled is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun `backend reason reports exact LiteRT-LM labels and fallback notes`() {
        assertEquals("LiteRT-LM · CPU", LiteRtFallback.CPU_LABEL)
        assertEquals("LiteRT-LM · GPU", LiteRtFallback.GPU_LABEL)
        assertEquals("GPU text-only retry (vision unavailable)", LiteRtFallback.TEXT_ONLY_NOTE)
        assertEquals("Auto GPU unavailable — CPU fallback", LiteRtFallback.AUTO_FALLBACK_NOTE)
        assertEquals(
            "LiteRT-LM · CPU",
            BackendReason.from(EngineKind.LITERT_LM, "LiteRT-LM · CPU", null, BackendPreference.CPU),
        )
        assertEquals(
            "LiteRT-LM · GPU",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · GPU",
                "LiteRT-LM GPU accelerator active",
                BackendPreference.AUTO,
            ),
        )
        assertEquals(
            "Auto GPU unavailable — CPU fallback",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · CPU",
                "Auto GPU unavailable — CPU fallback",
                BackendPreference.AUTO,
            ),
        )
        assertEquals(
            "LiteRT-LM · GPU",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · GPU",
                "GPU text-only retry (vision unavailable)",
                BackendPreference.GPU,
            ),
        )
        assertEquals(
            "LiteRT-LM · NPU",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · NPU",
                "LiteRT-LM NPU / accelerator active",
                BackendPreference.NPU,
            ),
        )

        val cpuLine = EngineStatus(
            phase = "loaded",
            modelId = "gemma",
            modelName = "Gemma",
            backend = "LiteRT-LM · CPU",
        ).activeModelBackendLine(hasDetails = false)
        assertTrue(cpuLine.startsWith("LiteRT-LM · CPU"))
        val gpuLine = EngineStatus(
            phase = "loaded",
            modelId = "gemma",
            modelName = "Gemma",
            backend = "LiteRT-LM · GPU",
        ).activeModelBackendLine(hasDetails = false)
        assertTrue(gpuLine.startsWith("LiteRT-LM · GPU"))
    }

    @Test
    fun `initialization failure preserves primary GPU and CPU fallback errors plus logcat`() {
        val failure = LiteRtAttemptsException(
            listOf(
                LiteRtAttemptFailure(
                    LiteRtAttempt(
                        BackendPreference.GPU,
                        true,
                        LiteRtFallback.GPU_LABEL,
                        LiteRtFallback.GPU_NOTE,
                    ),
                    IllegalStateException("GPU OpenCL kernel build failed"),
                ),
                LiteRtAttemptFailure(
                    LiteRtAttempt(
                        BackendPreference.CPU,
                        false,
                        LiteRtFallback.CPU_LABEL,
                        LiteRtFallback.AUTO_FALLBACK_NOTE,
                    ),
                    IllegalStateException("CPU delegate failed"),
                ),
            ),
        )
        val init = LiteRtInitializationException(
            "LiteRT-LM failed to initialize the model.",
            buildString {
                append("Backend attempt [LiteRT-LM · GPU · vision GPU] GPU OpenCL kernel build failed")
                append('\n')
                append("Backend attempt [LiteRT-LM · CPU] CPU delegate failed")
                append('\n')
                append(LiteRtLogcat.HEADER)
                append('\n')
                append("E/LiteRT: Adreno GPU context creation failed")
            },
        )
        val report = LocalLlmErrors.fromThrowable(init, "Could not load Gemma 4 E4B.")
        assertEquals("Could not load Gemma 4 E4B.", report.summary)
        assertTrue("primary GPU error must be kept", report.details.contains("GPU OpenCL kernel build failed"))
        assertTrue("CPU fallback error must be kept", report.details.contains("CPU delegate failed"))
        assertTrue(report.details.contains("LiteRT-LM · GPU"))
        assertTrue(report.details.contains("LiteRT-LM · CPU"))
        assertTrue(report.details.contains("Adreno GPU context creation failed"))
        assertTrue(report.details.contains(LiteRtLogcat.HEADER))

        // Token-budget failure keeps both the >4096 error and the 4096 retry error.
        val budget = LiteRtTokenBudgetException(
            listOf(
                8192 to "GPU init OOM at 8k",
                4096 to "GPU init OOM at 4k",
            ),
            IllegalStateException("GPU init OOM at 4k"),
        )
        assertTrue(budget.message!!.contains("maxNumTokens=8192: GPU init OOM at 8k"))
        assertTrue(budget.message!!.contains("maxNumTokens=4096: GPU init OOM at 4k"))
        val budgetReport = LocalLlmErrors.fromThrowable(budget, "Could not load Gemma 4 E4B.")
        assertTrue(budgetReport.details.contains("GPU init OOM at 8k"))
        assertTrue(budgetReport.details.contains("GPU init OOM at 4k"))

        // End-to-end attempt exception message joins every failed backend attempt.
        assertEquals(2, failure.failures.size)
        assertTrue(failure.message!!.contains("LiteRT-LM · GPU"))
        assertTrue(failure.message!!.contains("GPU OpenCL kernel build failed"))
        assertTrue(failure.message!!.contains("LiteRT-LM · CPU"))
        assertTrue(failure.message!!.contains("CPU delegate failed"))
    }

    @Test
    fun `LiteRT logcat filter keeps matching lines caps at 40 and falls back when none match`() {
        val raw = buildString {
            append("D/ActivityManager: unrelated line\n")
            append("E/LiteRT: gemma init failed\n")
            append("I/OpenCL: Adreno context created\n")
            append("W/tflite: delegate fallback\n")
            append("E/Adreno-GSL: GPU fault\n")
            append("D/other: noise\n")
        }
        val filtered = LiteRtLogcat.filter(raw)
        assertTrue(filtered.contains("gemma init failed"))
        assertTrue(filtered.contains("Adreno context created"))
        assertTrue(filtered.contains("delegate fallback"))
        assertTrue(filtered.contains("GPU fault"))
        assertFalse(filtered.contains("unrelated line"))
        assertFalse(filtered.contains("noise"))

        val many = (1..60).joinToString("\n") { "E/LiteRT: line $it" }
        val capped = LiteRtLogcat.filter(many).lines()
        assertEquals(40, capped.size)
        assertEquals("E/LiteRT: line 21", capped.first())
        assertEquals("E/LiteRT: line 60", capped.last())

        // With no keyword matches, the tail of the captured log is still returned.
        val noMatch = (1..50).joinToString("\n") { "D/Other: plain $it" }
        val fallback = LiteRtLogcat.filter(noMatch).lines()
        assertEquals(40, fallback.size)
        assertEquals("D/Other: plain 11", fallback.first())
        assertEquals("D/Other: plain 50", fallback.last())
        assertEquals("", LiteRtLogcat.filter("   "))
    }

    @Test
    fun `LiteRT backend never closes failed engine handles and keeps GPU-only vision audio null`() {
        val source = listOf(
            File("src/main/java/com/termfold/app/llm/LiteRtLmBackend.kt"),
            File("app/src/main/java/com/termfold/app/llm/LiteRtLmBackend.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("LiteRtFallback.attempts("))
        assertTrue(source.contains("LiteRtFallback.runAttempts(attempts)"))
        assertTrue(source.contains("LiteRtFallback.tokenBudgets("))
        assertTrue(source.contains("LiteRtLogcat.capture()"))
        assertTrue(source.contains("backendLabel = winner.label"))
        assertTrue(source.contains("backendNote = winner.note"))

        // Failed initialize() must never call engine.close().
        assertFalse(source.contains("runCatching { engine.close() }"))
        assertFalse("failed engine handle must not be closed", source.contains("engine.close()"))
        assertTrue(source.contains("engine.initialize()"))
        assertTrue(source.contains("failures += budget to t"))

        // Vision sub-backend only ever uses Backend.GPU for a GPU attempt; audio is always null.
        assertTrue(
            source.contains(
                "val visionBackend: Backend? = if (\n" +
                    "            attempt.includeVision && attempt.backend == BackendPreference.GPU\n" +
                    "        ) {\n" +
                    "            Backend.GPU()\n" +
                    "        } else {\n" +
                    "            null\n" +
                    "        }",
            ),
        )
        assertTrue(source.contains("// Audio is deliberately disabled: the app is text/vision only."))
        assertTrue(source.contains("BackendPreference.GPU -> Backend.GPU()"))
        assertTrue(source.contains("BackendPreference.NPU ->"))
        assertTrue(source.contains("else -> Backend.CPU(spec.threads)"))
        assertTrue(source.contains("ExperimentalFlags.enableSpeculativeDecoding = enableSpeculative"))
        assertTrue(source.contains("SpeculativeDecodingConfig(SpeculativeDecodingMode.ON)"))
        assertTrue(source.contains("Backend.CPU(spec.threads)"))

        // Verify the 9-arg EngineConfig shape: backend, vision, audio=null, budget, ...
        val configStart = source.indexOf("val engineConfig = EngineConfig(")
        assertTrue(configStart >= 0)
        val engineStart = source.indexOf("val engine = Engine(engineConfig)", configStart)
        assertTrue(engineStart > configStart)
        val configCall = source.substring(configStart, engineStart)
        assertTrue(configCall.contains("spec.modelPath"))
        assertTrue(configCall.contains("backend,"))
        assertTrue(configCall.contains("visionBackend,"))
        assertTrue(configCall.contains("null,"))
        assertTrue(configCall.contains("budget,"))
        assertTrue(configCall.contains("appCacheDir"))
        assertTrue(configCall.contains("speculativeConfig"))

        // App-private cache dir creation is always forced before engine construction.
        assertTrue(source.contains("appCacheDir"))
        assertTrue(source.contains(".absolutePath"))

        val service = listOf(
            File("src/main/java/com/termfold/app/llm/LocalLlmService.kt"),
            File("app/src/main/java/com/termfold/app/llm/LocalLlmService.kt"),
        ).first { it.isFile }.readText()
        assertTrue(service.contains("LiteRtFallback.GPU_LABEL"))
        assertTrue(service.contains("LiteRtFallback.CPU_LABEL"))
        assertTrue(service.contains("LiteRtFallback.NPU_LABEL"))
        assertTrue(service.contains("stats?.backendLabel?.takeIf"))
        assertTrue(service.contains("stats?.backendNote?.takeIf"))
    }
}
