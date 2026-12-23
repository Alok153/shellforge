package com.termfold.app.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

class LocalLlmErrorsTest {

    @Test
    fun `native LlamaBridge init failure becomes friendly summary and sanitized details`() {
        val raw = NoClassDefFoundError(
            "Could not initialize class com.termfold.app.llm.nativebridge.LlamaBridge",
        )
        val report = LocalLlmErrors.fromThrowable(raw, "Could not load Qwen3.5-4B.")

        assertEquals("Could not load Qwen3.5-4B.", report.summary)
        assertEquals(LocalLlmErrors.NATIVE_LOAD_REASON, report.reason)
        assertEquals("Could not load Qwen3.5-4B. ${LocalLlmErrors.NATIVE_LOAD_REASON}", report.message)
        assertSanitized(report)
        assertTrue(report.details.contains("Native class initialization failed"))
    }

    @Test
    fun `dlopen and unsatisfied link failures map to native load reason`() {
        val report = LocalLlmErrors.fromThrowable(
            UnsatisfiedLinkError("dlopen failed: library \"libllama.so\" not found"),
            "Could not load Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.NATIVE_LOAD_REASON, report.reason)
        assertSanitized(report)
        assertTrue(report.logText().contains("Native library load failed"))
        assertFalse(report.logText().contains("UnsatisfiedLinkError"))
    }

    @Test
    fun `initializer OOM is reported as out of memory rather than native link failure`() {
        val chain = ExceptionInInitializerError(
            OutOfMemoryError("Failed to allocate 1400MB for llama context"),
        )
        val report = LocalLlmErrors.fromThrowable(chain, "Could not load Qwen3.5-4B.")

        assertEquals(LocalLlmErrors.OUT_OF_MEMORY_REASON, report.reason)
        assertSanitized(report)
        assertTrue(report.logText().contains("Out of memory"))
    }

    @Test
    fun `permission missing file MNN config and storage errors have actionable reasons`() {
        val permission = LocalLlmErrors.fromThrowable(
            SecurityException("Permission denied: /storage/emulated/0/AKN ForgeFactory"),
            "Could not load Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.PERMISSION_REASON, permission.reason)
        assertSanitized(permission)

        val missing = LocalLlmErrors.fromThrowable(
            FileNotFoundException("/storage/emulated/0/AKN ForgeFactory/gguf/qwen/Qwen3.5-4B-Q4_K_M.gguf (No such file or directory)"),
            "Could not load Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.FILE_NOT_FOUND_REASON, missing.reason)
        assertSanitized(missing)

        val mnn = LocalLlmErrors.fromThrowable(
            IllegalStateException("MNN model folder is missing llm_config.json: /storage/emulated/0/AKN ForgeFactory/mnn/qwen"),
            "Could not load Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.MNN_CONFIG_REASON, mnn.reason)
        assertSanitized(mnn)

        val storage = LocalLlmErrors.fromThrowable(
            IOException("No space left on device"),
            "Could not download Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.STORAGE_FULL_REASON, storage.reason)
        assertSanitized(storage)
    }

    @Test
    fun `OpenCL failure invalid model network and cancellation map cleanly`() {
        val opencl = LocalLlmErrors.fromThrowable(
            IllegalStateException("Failed to init OpenCL device: Adreno clBuildProgram error"),
            "Could not load Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.GPU_REASON, opencl.reason)
        assertSanitized(opencl)

        val invalid = LocalLlmErrors.fromThrowable(
            IllegalArgumentException("Invalid JSON in request body"),
            "Could not load Qwen3.5-4B.",
        )
        assertEquals(LocalLlmErrors.INVALID_REASON, invalid.reason)
        assertSanitized(invalid)

        val network = LocalLlmErrors.fromThrowable(
            UnknownHostException("huggingface.co"),
            "Could not sync the live Hugging Face catalog.",
        )
        assertEquals(LocalLlmErrors.NETWORK_REASON, network.reason)
        assertSanitized(network)

        val cancelled = LocalLlmErrors.fromThrowable(
            CancellationException("generation was cancelled"),
            "Local generation failed.",
        )
        assertEquals(LocalLlmErrors.CANCELLED_REASON, cancelled.reason)
        assertSanitized(cancelled)
    }

    @Test
    fun `legacy stored raw status is repaired and never exposes class names`() {
        val raw = "NoClassDefFoundError: Could not initialize class com.termfold.app.llm.nativebridge.LlamaBridge"
        val stack = "java.lang.NoClassDefFoundError: Could not initialize class com.termfold.app.llm.nativebridge.LlamaBridge\n" +
            "\tat com.termfold.app.llm.nativebridge.LlamaBridge.<clinit>(LlamaBridge.kt:14)\n" +
            "\tat com.termfold.app.llm.LlamaCppBackend.load(LlamaCppBackend.kt:74)"
        val status = EngineStatus(
            phase = "error",
            error = raw,
            errorDetails = stack,
            serverError = "java.lang.RuntimeException: java.lang.ClassNotFoundException: com.termfold.app.llm.LocalLlmService",
            serverErrorDetails = "java.lang.RuntimeException: bind failed\n\tat com.termfold.app.llm.LocalLlmService.onStartCommand(LocalLlmService.kt:1)",
        )
        val fixed = status.sanitized()

        assertNotNull(fixed.error)
        assertTrue(fixed.error!!.startsWith("Could not load the local model."))
        assertFalse(fixed.error!!.contains("com.termfold"))
        assertFalse(fixed.error!!.contains("LlamaBridge"))
        assertFalse(fixed.error!!.contains("NoClassDefFoundError"))
        assertTrue(fixed.error!!.contains(LocalLlmErrors.NATIVE_LOAD_REASON))
        assertFalse(fixed.errorDetails.orEmpty().contains("com.termfold"))
        assertFalse(fixed.errorDetails.orEmpty().contains("LlamaBridge"))
        assertFalse(fixed.errorDetails.orEmpty().contains("\tat "))
        assertTrue(fixed.serverError!!.startsWith("Could not start the localhost server."))
        assertFalse(fixed.serverError!!.contains("com.termfold"))
        assertFalse(fixed.serverErrorDetails.orEmpty().contains("com.termfold"))

        val report = fixed.errorReport()
        assertNotNull(report)
        assertEquals(LocalLlmErrors.NATIVE_LOAD_REASON, report!!.reason)
        assertSanitized(report)
    }

    @Test
    fun `friendly stored errors survive status sanitization and JSON roundtrip`() {
        val message = "Could not load Qwen3.5-4B. ${LocalLlmErrors.NATIVE_LOAD_REASON}"
        val status = EngineStatus(
            phase = "error",
            error = message,
            errorDetails = "Native library failed before model init.",
            serverError = "Could not bind 127.0.0.1:11435. ${LocalLlmErrors.PORT_REASON}",
            serverErrorDetails = "Bind failed on 127.0.0.1:11435.",
        )
        val json = status.toJson()
        assertEquals(message, json.getString("error"))
        assertEquals("Native library failed before model init.", json.getString("errorDetails"))
        assertEquals(status.serverError, json.getString("serverError"))
        assertEquals(status.serverErrorDetails, json.getString("serverErrorDetails"))

        val restored = EngineStatus.fromJson(JSONObject(json.toString()))
        assertEquals(status.error, restored.error)
        assertEquals(status.errorDetails, restored.errorDetails)
        assertEquals(status.serverError, restored.serverError)
        assertEquals(status.serverErrorDetails, restored.serverErrorDetails)

        val fixed = restored.sanitized()
        assertEquals(message, fixed.error)
        assertEquals(status.serverError, fixed.serverError)
        assertEquals(message, fixed.errorReport()?.message)
        assertEquals(status.serverError, fixed.serverErrorReport()?.message)
    }

    @Test
    fun `sanitizeText and sanitizeDetails strip packages throwable prefixes and stack frames`() {
        val raw = "NoClassDefFoundError: com.termfold.app.llm.nativebridge.LlamaBridge"
        val text = LocalLlmErrors.sanitizeText(raw)
        assertEquals("[internal class]", text)
        assertFalse(text.contains("com.termfold"))

        val details = LocalLlmErrors.sanitizeDetails(
            "java.lang.IllegalStateException: failed to load com.termfold.app.llm.nativebridge.LlamaBridge\n" +
                "\tat com.termfold.app.llm.nativebridge.LlamaBridge.<clinit>(LlamaBridge.kt:14)\n" +
                "\tat java.lang.System.loadLibrary(System.java:1)\n" +
                "Caused by: java.lang.UnsatisfiedLinkError: dlopen failed: library libllama.so not found",
        )
        assertFalse(details.contains("com.termfold"))
        assertFalse(details.contains("java.lang"))
        assertFalse(details.contains("LlamaBridge"))
        assertFalse(details.contains("Caused by:"))
        assertFalse(details.contains("\tat "))
        assertTrue(details.contains("failed to load"))
        assertTrue(details.contains("dlopen failed"))

        val report = LocalLlmErrors.friendly("Could not load Qwen3.5-4B.", raw + "\n" + details)
        assertSanitized(report)
    }

    @Test
    fun `stopped by Android status message stays user friendly`() {
        val status = EngineStatus(
            phase = "stopped",
            error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
        ).sanitized()
        assertEquals(LocalModelStore.STOPPED_BY_ANDROID_MESSAGE, status.error)
        assertEquals(LocalModelStore.STOPPED_BY_ANDROID_MESSAGE, status.errorReport()?.summary)
    }

    private fun assertSanitized(report: LocalLlmError) {
        val combined = listOf(report.summary, report.reason, report.message, report.logText()).joinToString("\n")
        assertFalse("Leaked internal package: $combined", combined.contains("com.termfold.app"))
        assertFalse("Leaked internal class: $combined", combined.contains("LlamaBridge"))
        assertFalse("Leaked Java class: $combined", combined.contains("NoClassDefFoundError"))
        assertFalse("Leaked stack frame: $combined", combined.contains("\tat "))
    }
}
