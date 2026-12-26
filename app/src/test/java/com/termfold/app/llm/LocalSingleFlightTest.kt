package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalSingleFlightTest {

    private fun source(relative: String): String = listOf(
        File(relative),
        File("app/$relative"),
    ).first { it.isFile }.readText()

    @Test
    fun `three concurrent triggers perform exactly one native load and never restart`() {
        val gate = LocalSingleFlightGate(now = { 1_000L })
        val nativeLoads = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val arrived = CountDownLatch(3)
        // The winning loader waits for the two duplicate triggers to be rejected before it
        // publishes LOADED, proving duplicates cannot cancel/restart an in-flight load.
        val duplicatesRejected = CountDownLatch(2)
        val admissions = Collections.synchronizedList(mutableListOf<LoadAdmission>())
        val pool = Executors.newFixedThreadPool(3)
        try {
            val futures = (1..3).map {
                pool.submit {
                    arrived.countDown()
                    startGate.await(2, TimeUnit.SECONDS)
                    val admission = gate.tryStart("qwen-local")
                    admissions += admission
                    if (admission == LoadAdmission.START) {
                        nativeLoads.incrementAndGet()
                        assertTrue(duplicatesRejected.await(2, TimeUnit.SECONDS))
                        gate.markLoaded("qwen-local")
                    } else {
                        duplicatesRejected.countDown()
                    }
                }
            }
            assertTrue(arrived.await(2, TimeUnit.SECONDS))
            startGate.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals("exactly one native load across 3 concurrent triggers", 1, nativeLoads.get())
        assertEquals(1, admissions.count { it == LoadAdmission.START })
        assertEquals(2, admissions.count { it == LoadAdmission.DUPLICATE_LOADING })
        // A later startup/bind/resume trigger while the same model is LOADED is ignored too.
        assertEquals(LoadAdmission.DUPLICATE_LOADED, gate.tryStart("qwen-local"))
        assertEquals(1, nativeLoads.get())
        assertEquals("qwen-local", gate.loadedModelId)
        assertFalse(gate.isInFlight())

        // Switching to a different model or retrying after failure is admitted (not stuck).
        gate.cancelPending()
        assertEquals(LoadAdmission.START, gate.tryStart("other-model"))
        gate.markFailed("other-model")
        assertEquals(LoadAdmission.START, gate.tryStart("other-model"))
        gate.cancelPending()
    }

    @Test
    fun `load timeout is a generous inactivity window kept alive by RSS or CPU progress`() {
        var clock = 10_000L
        val gate = LocalSingleFlightGate(timeoutMs = 90_000L, now = { clock })
        assertEquals(LoadAdmission.START, gate.tryStart("m"))
        clock = 99_999L
        assertFalse(gate.isTimedOut("m"))
        // Cold OpenCL kernel compilation can hold RSS flat while burning CPU; CPU-time growth
        // is accepted as a heartbeat, as is RSS growth when weights are being repacked.
        gate.noteProgress("m", rssMb = 100.0, cpuMs = 1_000L)
        clock = 130_000L
        gate.noteProgress("m", rssMb = 100.0, cpuMs = 1_100L)
        clock = 219_999L
        assertFalse(gate.isTimedOut("m"))
        // A flat RSS without CPU or RSS growth after the full window times out.
        clock = 220_001L
        assertTrue(gate.isTimedOut("m"))
        assertEquals(220_001L - 130_000L, gate.sinceProgressMs("m"))
        assertEquals(220_001L - 10_000L, gate.elapsedMs("m"))
        gate.markFailed("m")
        assertFalse(gate.isTimedOut("m"))
        assertEquals(LoadAdmission.START, gate.tryStart("m"))
        gate.cancelPending()
    }

    @Test
    fun `flight rules deduplicate live loading loaded and fresh pending triggers only`() {
        val now = 1_000_000L
        val loaded = EngineStatus(phase = "loaded", modelId = "m", updatedAt = now)
        assertTrue(
            "loaded + alive service is never reloaded",
            LoadFlightRules.shouldSkip("m", loaded, null, serviceAlive = true, now = now),
        )
        assertFalse(
            "a dead service after loaded may be started again on explicit load",
            LoadFlightRules.shouldSkip("m", loaded, null, serviceAlive = false, now = now),
        )

        val loading = EngineStatus(phase = "loading", modelId = "m", updatedAt = now)
        assertTrue(
            LoadFlightRules.shouldSkip("m", loading, null, serviceAlive = true, now = now),
        )
        val loadingStale = loading.copy(updatedAt = now - 60_000L)
        assertTrue(
            "fresh loading status is preserved during the short grace window",
            LoadFlightRules.shouldSkip("m", loading, null, serviceAlive = false, now = now),
        )
        assertFalse(
            "stale loading from a dead process is not deduplicated forever",
            LoadFlightRules.shouldSkip("m", loadingStale, null, serviceAlive = false, now = now),
        )

        val pending = LoadFlight("m", "pending", now, now)
        assertTrue(
            LoadFlightRules.shouldSkip("m", EngineStatus(), pending, serviceAlive = false, now = now),
        )
        assertFalse(
            LoadFlightRules.shouldSkip(
                "m",
                EngineStatus(),
                pending.copy(updatedAt = now - LocalLoadTimeouts.PENDING_DEDUP_MS - 1L),
                serviceAlive = false,
                now = now,
            ),
        )
        assertFalse(LoadFlightRules.shouldSkip("other", loaded, null, serviceAlive = true, now = now))
        assertFalse(LoadFlightRules.shouldSkip("", loaded, null, serviceAlive = true, now = now))
    }

    @Test
    fun `service and client enforce single flight ready handshake and inactivity timeout`() {
        val service = source("src/main/java/com/termfold/app/llm/LocalLlmService.kt")
        assertTrue(service.contains("LocalSingleFlightGate()"))
        assertTrue(service.contains("loadGate.tryStart(config.modelId)"))
        assertTrue(service.contains("LoadAdmission.DUPLICATE_LOADING"))
        assertTrue(service.contains("LoadAdmission.DUPLICATE_LOADED"))
        val handleLoadPrelude = service
            .substringAfter("private fun handleLoad(config: LoadConfig) {")
            .substringBefore("val token = ++operationToken")
        assertTrue(
            "duplicate LOADING branch must return before touching operationToken",
            handleLoadPrelude.contains("return"),
        )
        assertFalse(handleLoadPrelude.contains("++operationToken"))
        assertTrue(service.contains("LocalModelStore.writeServiceReady(this)"))
        assertTrue(service.contains("ACTION_START"))
        assertTrue(service.contains("loadGate.noteProgress(loadingId, rss, cpuMs)"))
        assertTrue(service.contains("loadGate.isTimedOut(loadingId)"))
        assertTrue(service.contains("handleLoadTimeout(loadingId)"))
        assertTrue(service.contains("LocalLoadTimeouts.LOAD_TIMEOUT_MS"))
        assertTrue(service.contains("updateLoadFlight(config.modelId, \"loading\""))
        assertTrue(service.contains("loadGate.markLoaded(config.modelId)"))
        assertTrue(service.contains("loadGate.markFailed(config.modelId)"))

        val client = source("src/main/java/com/termfold/app/llm/LocalLlmClient.kt")
        assertTrue(client.contains("loadMutex.withLock"))
        assertTrue(client.contains("LocalModelStore.withLoadFlightLock(app)"))
        assertTrue(client.contains("LoadFlightRules.shouldSkip("))
        assertTrue(client.contains("ensureServiceReady(app)"))
        assertTrue(client.contains("ContextCompat.startForegroundService(app, startIntent)"))
        assertEquals(
            "the client must send exactly one ACTION_LOAD per admitted trigger",
            1,
            Regex("""setAction\(LocalLlmService\.ACTION_LOAD\)""").findAll(client).count(),
        )

        val monitor = source("src/main/java/com/termfold/app/llm/LocalLlmMonitor.kt")
        assertTrue(monitor.contains("if (!autoLoadAttempted)"))
        assertTrue(monitor.contains("LocalLlmClient.loadModel(app, last)"))
        assertEquals(
            "startup auto-load is attempted once per wiring session",
            1,
            Regex("""LocalLlmClient\.loadModel\(""").findAll(monitor).count(),
        )
        val autoLoadAt = monitor.indexOf("LocalLlmClient.loadModel(app, last)")
        val loadedGateAt = monitor.indexOf("if (!status.isLoaded)")
        assertTrue("auto-load runs before wiring is published", autoLoadAt >= 0)
        assertTrue("wiring waits for phase == loaded", loadedGateAt > autoLoadAt)
        assertTrue(monitor.contains("autoLoadAttempted = true"))
    }
}
