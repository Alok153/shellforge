package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PreflightGuardTest {

    @Test
    fun `75 percent boundary allows exact fit and blocks one byte over`() {
        val base = PreflightRequest(
            modelBytes = 74_000_000L,
            contextSize = 1000,
            availableRamBytes = 100_000_000L,
            availableStorageBytes = 1_000_000_000L,
            kvBytesPerToken = 1000L,
            runtimeOverheadBytes = 0L,
        )
        val exact = PreflightGuard.check(base)
        assertEquals(1_000_000L, exact.estimatedKvBytes)
        assertEquals(75_000_000L, exact.estimatedRamBytes)
        assertEquals(75_000_000L, exact.ramLimitBytes)
        assertTrue(exact.availableRamOk)
        assertTrue(exact.canLoad)
        assertEquals(0L, exact.ramOverLimitBytes)
        // 75% is above the 60% warning threshold, so it warns but still allows the load.
        assertTrue(exact.ramWarning)
        assertNotNull(exact.warning)

        val over = PreflightGuard.check(base.copy(modelBytes = 74_000_001L))
        assertFalse(over.availableRamOk)
        assertFalse(over.canLoad)
        assertEquals(1L, over.ramOverLimitBytes)
        assertNotNull(over.warning)
        assertNotNull(over.blockReason)
        assertTrue(over.blockReason!!.contains("75%"))
    }

    @Test
    fun `60 percent warning keeps the load allowed`() {
        val request = PreflightRequest(
            modelBytes = 64_000_000L,
            contextSize = 1000,
            availableRamBytes = 100_000_000L,
            availableStorageBytes = 500_000_000L,
            kvBytesPerToken = 1000L,
            runtimeOverheadBytes = 0L,
        )
        val warned = PreflightGuard.check(request)
        assertTrue(warned.availableRamOk)
        assertTrue(warned.canLoad)
        assertTrue(warned.ramWarning)
        assertNotNull(warned.warning)
        assertNull(warned.blockReason)

        // Exactly 60% is not a warning.
        val quiet = PreflightGuard.check(request.copy(modelBytes = 59_000_000L))
        assertTrue(quiet.availableRamOk)
        assertFalse(quiet.ramWarning)
        assertNull(quiet.warning)
    }

    @Test
    fun `kv cache grows linearly with context and counts toward the RAM budget`() {
        val small = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 1_000_000_000L,
                contextSize = 2048,
                availableRamBytes = 8_000_000_000L,
                availableStorageBytes = 8_000_000_000L,
            ),
        )
        val large = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 1_000_000_000L,
                contextSize = 8192,
                availableRamBytes = 8_000_000_000L,
                availableStorageBytes = 8_000_000_000L,
            ),
        )
        assertEquals(PreflightGuard.DEFAULT_KV_BYTES_PER_TOKEN * 2048, small.estimatedKvBytes)
        assertEquals(small.estimatedKvBytes * 4, large.estimatedKvBytes)
        assertEquals(
            large.estimatedRamBytes,
            large.estimatedKvBytes + 1_000_000_000L + PreflightGuard.DEFAULT_RUNTIME_OVERHEAD_BYTES,
        )
        assertTrue(large.estimatedRamBytes > small.estimatedRamBytes)
    }

    @Test
    fun `free storage check includes headroom and separates download from load`() {
        val model = 500_000_000L
        val headroom = 100_000_000L
        val short = PreflightGuard.check(
            PreflightRequest(
                modelBytes = model,
                contextSize = 4096,
                availableRamBytes = 16_000_000_000L,
                availableStorageBytes = model + headroom - 1,
                storageHeadroomBytes = headroom,
            ),
        )
        assertEquals(model + headroom, short.requiredStorageBytes)
        assertEquals(1L, short.storageShortfallBytes)
        assertFalse(short.freeSpaceOk)
        assertFalse(short.canDownload)
        assertFalse(short.canLoad)
        assertTrue(short.availableRamOk)
        assertTrue(short.blockReason!!.contains("storage"))

        val enough = PreflightGuard.check(
            PreflightRequest(
                modelBytes = model,
                contextSize = 4096,
                availableRamBytes = 16_000_000_000L,
                availableStorageBytes = model + headroom,
                storageHeadroomBytes = headroom,
            ),
        )
        assertTrue(enough.freeSpaceOk)
        assertTrue(enough.canDownload)
        assertTrue(enough.canLoad)
        assertEquals(0L, enough.storageShortfallBytes)
    }

    @Test
    fun `low RAM blocks with a clear reason while download remains possible`() {
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 2_000_000_000L,
                contextSize = 4096,
                availableRamBytes = 2_000_000_000L,
                availableStorageBytes = 100_000_000_000L,
            ),
        )
        assertFalse(result.availableRamOk)
        assertFalse(result.canLoad)
        assertTrue(result.canDownload)
        assertTrue(result.ramOverLimitBytes > 0L)
        assertTrue(result.blockReason!!.contains("RAM"))
    }

    @Test
    fun `negative values clamp to zero`() {
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = -5_000L,
                contextSize = 0,
                availableRamBytes = -100L,
                availableStorageBytes = -1L,
                kvBytesPerToken = -10L,
                runtimeOverheadBytes = -20L,
                storageHeadroomBytes = -30L,
            ),
        )
        assertEquals(0L, result.estimatedRamBytes)
        assertEquals(0L, result.estimatedKvBytes)
        assertEquals(0L, result.ramLimitBytes)
        assertTrue(result.freeSpaceOk)
    }

    @Test
    fun `per engine kv estimates are positive and llama is largest`() {
        val llama = PreflightGuard.defaultKvBytesPerToken(EngineKind.LLAMA_CPP)
        val litert = PreflightGuard.defaultKvBytesPerToken(EngineKind.LITERT_LM)
        val mnn = PreflightGuard.defaultKvBytesPerToken(EngineKind.MNN)
        assertTrue(llama > 0 && litert > 0 && mnn > 0)
        assertTrue(llama > litert)
        assertTrue(litert == mnn)
    }

    @Test
    fun `download is gated only by free storage even when available RAM is tight`() {
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 2_000_000_000L,
                contextSize = 4096,
                availableRamBytes = 10_000_000L,
                availableStorageBytes = 100_000_000_000L,
            ),
        )
        assertFalse(result.availableRamOk)
        assertFalse(result.canLoad)
        assertTrue(result.canDownload)
        assertNotNull(result.downloadAdvisory)

        val noStorage = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 2_000_000_000L,
                contextSize = 4096,
                availableRamBytes = 10_000_000_000L,
                availableStorageBytes = 100_000L,
            ),
        )
        assertFalse(noStorage.freeSpaceOk)
        assertFalse(noStorage.canDownload)
        assertNull(noStorage.downloadAdvisory)
    }

    @Test
    fun `large phone low free RAM offers explicit load anyway instead of blocking`() {
        val total = 12L * 1024 * 1024 * 1024
        val available = 3_000_000_000L
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 4_000_000_000L,
                contextSize = 4096,
                availableRamBytes = available,
                availableStorageBytes = 100_000_000_000L,
                runtimeOverheadBytes = 0L,
                kvBytesPerToken = 0L,
                totalRamBytes = total,
            ),
        )
        // 4 GB is over 75% of 3 GB free but under 65% of the 12 GB total.
        assertFalse(result.availableRamOk)
        assertTrue(result.totalRamOk)
        assertTrue(result.needsLowRamConfirmation)
        assertTrue(result.canLoad)
        assertEquals(PreflightGuard.LOW_RAM_NOW_WARNING, result.warning)
        assertNull(result.blockReason)
        assertEquals(total, result.totalRamBytes)
        assertEquals((total * 0.65).toLong(), result.totalRamLimitBytes)
        assertTrue(result.canDownload)
        assertNotNull(result.downloadAdvisory)
    }

    @Test
    fun `small phones keep the hard RAM block`() {
        val total = 8L * 1024 * 1024 * 1024
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 4_000_000_000L,
                contextSize = 4096,
                availableRamBytes = 3_000_000_000L,
                availableStorageBytes = 100_000_000_000L,
                runtimeOverheadBytes = 0L,
                kvBytesPerToken = 0L,
                totalRamBytes = total,
            ),
        )
        assertFalse(result.availableRamOk)
        assertTrue(result.totalRamOk)
        assertFalse(result.needsLowRamConfirmation)
        assertFalse(result.canLoad)
        assertNotNull(result.blockReason)
    }

    @Test
    fun `a model over 65 percent of total RAM is blocked`() {
        val total = 12L * 1024 * 1024 * 1024
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 9_000_000_000L,
                contextSize = 4096,
                availableRamBytes = 2_000_000_000L,
                availableStorageBytes = 100_000_000_000L,
                runtimeOverheadBytes = 0L,
                kvBytesPerToken = 0L,
                totalRamBytes = total,
            ),
        )
        assertFalse(result.availableRamOk)
        assertFalse(result.totalRamOk)
        assertFalse(result.needsLowRamConfirmation)
        assertFalse(result.canLoad)
        assertTrue(result.blockReason!!.contains("65%"))
        assertNotNull(result.downloadAdvisory)
        assertTrue(result.canDownload)
    }

    @Test
    fun `formatBytes uses readable units`() {
        assertEquals("512 B", PreflightGuard.formatBytes(512))
        assertEquals("1.0 KB", PreflightGuard.formatBytes(1024))
        assertEquals("2 MB", PreflightGuard.formatBytes(2L * 1024 * 1024))
        assertEquals("1.50 GB", PreflightGuard.formatBytes(3L * 512 * 1024 * 1024))
    }

    @Test
    fun `RSS KiB converts to accurate MB and GB labels`() {
        val rssKiB = 4_893_760L // observed /health bug value (4.67 GB shown as 4,893,760 MB)
        val rssMb = PreflightGuard.rssKiBToMb(rssKiB)
        assertEquals(4779.0625, rssMb, 0.0001)
        assertEquals("4779 MB", PreflightGuard.formatRssMb(rssMb))
        assertEquals("4.67 GB", PreflightGuard.formatRssGb(rssMb))
        assertEquals("4779 MB · 4.67 GB", PreflightGuard.formatRssLabel(rssMb))
        assertEquals("4.67 GB", PreflightGuard.formatRssShort(rssMb))
        assertEquals("512 MB", PreflightGuard.formatRssShort(512.4))
        assertNull(PreflightGuard.formatRssGb(512.4))
        assertEquals("0 MB", PreflightGuard.formatRssMb(-10.0))
        assertEquals("0 MB", PreflightGuard.formatRssLabel(0.0))
        assertEquals(0.0, PreflightGuard.rssKiBToMb(-5L), 0.0)
        assertEquals("1024 MB · 1.00 GB", PreflightGuard.formatRssLabel(1024.0))
    }

    @Test
    fun `resident page counts convert through bytes instead of raw pages or KiB`() {
        // 4,893,760 KiB = 1,223,440 pages of 4 KiB = 4779.0625 MiB.
        assertEquals(4779.0625, PreflightGuard.residentPagesToMb(1_223_440L, 4096L), 0.0001)
        assertEquals(1.0, PreflightGuard.residentPagesToMb(256L, 4096L), 0.0001)
        assertEquals(0.0, PreflightGuard.residentPagesToMb(0L, 4096L), 0.0)
        assertEquals(0.0, PreflightGuard.residentPagesToMb(-1L, 4096L), 0.0)
        assertEquals(0.0, PreflightGuard.residentPagesToMb(100L, 0L), 0.0)
    }

    @Test
    fun `large MoE is blocked without streaming and allowed with disk streaming on 12 GB`() {
        val total = 12L * 1024 * 1024 * 1024
        val model = 18L * 1024 * 1024 * 1024
        val base = PreflightRequest(
            modelBytes = model,
            contextSize = 4096,
            availableRamBytes = total,
            availableStorageBytes = 64L * 1024 * 1024 * 1024,
            totalRamBytes = total,
        )
        val blocked = PreflightGuard.check(base)
        assertEquals(model, blocked.residentModelBytes)
        assertFalse(blocked.totalRamOk)
        assertFalse(blocked.canLoad)
        assertTrue(blocked.blockReason!!.contains("RAM"))

        val streamed = PreflightGuard.check(base.copy(moeStreaming = true))
        assertTrue(streamed.moeStreaming)
        assertEquals((model * 0.35).toLong(), streamed.residentModelBytes)
        assertTrue(streamed.residentModelBytes < model / 2)
        assertTrue(streamed.totalRamOk)
        assertTrue(streamed.availableRamOk)
        assertTrue(streamed.canLoad)
        assertNull(streamed.blockReason)
    }

    @Test
    fun `MoE streaming still needs at least 12 GB total RAM and full storage space`() {
        val smallTotal = 8L * 1024 * 1024 * 1024
        val small = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 4L * 1024 * 1024 * 1024,
                contextSize = 4096,
                availableRamBytes = smallTotal,
                availableStorageBytes = 64L * 1024 * 1024 * 1024,
                totalRamBytes = smallTotal,
                moeStreaming = true,
            ),
        )
        assertFalse(small.totalRamOk)
        assertFalse(small.canLoad)
        assertTrue(small.warning!!.contains("12 GB"))
        assertTrue(small.blockReason!!.contains("12 GB"))

        val bigTotal = 12L * 1024 * 1024 * 1024
        val noStorage = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 20L * 1024 * 1024 * 1024,
                contextSize = 4096,
                availableRamBytes = bigTotal,
                availableStorageBytes = 20L * 1024 * 1024 * 1024 + 1024L,
                totalRamBytes = bigTotal,
                moeStreaming = true,
            ),
        )
        assertFalse(noStorage.freeSpaceOk)
        assertFalse(noStorage.canDownload)
        assertFalse(noStorage.canLoad)
    }

    @Test
    fun `64 bit storage probe preserves 214 GB and resolves non-existent ForgeFactory children`() {
        val root = java.nio.file.Files.createTempDirectory("storage-probe").toFile()
        try {
            val missing = File(root, "AKN ForgeFactory/gguf")
            assertFalse("test child path must not exist yet", missing.exists())
            val bytes = 214L * 1024 * 1024 * 1024
            assertTrue("214 GB exceeds Int.MAX_VALUE", bytes > Int.MAX_VALUE.toLong())
            var probed: File? = null
            val result = PreflightGuard.probeStorage(
                path = missing,
                fallbackPaths = emptyList(),
                statAvailableBytes = { dir ->
                    probed = dir
                    bytes
                },
            )
            assertEquals("non-existent child resolves to nearest existing parent", root.absolutePath, result.resolvedPath)
            assertEquals(root.absolutePath, probed?.absolutePath)
            assertEquals(bytes, result.availableBytes)
            assertTrue("byte count is not truncated to 32 bits", result.availableBytes > Int.MAX_VALUE.toLong())
            assertEquals("214.00 GB", PreflightGuard.formatBytes(result.availableBytes))

            val check = PreflightGuard.check(
                PreflightRequest(
                    modelBytes = 4L * 1024 * 1024 * 1024,
                    contextSize = 4096,
                    availableRamBytes = 16L * 1024 * 1024 * 1024,
                    availableStorageBytes = result.availableBytes,
                ),
            )
            assertTrue(check.canDownload)
            assertTrue(check.canLoad)
            assertTrue(PreflightGuard.isForgeFactoryPath(missing))
            assertFalse(PreflightGuard.isForgeFactoryPath(File(root, "private/models")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `storage probe falls back to usableSpace and configured fallback directories`() {
        val root = java.nio.file.Files.createTempDirectory("storage-fallback").toFile()
        try {
            val target = File(root, "AKN ForgeFactory/gguf")
            val bytes = 214L * 1024 * 1024 * 1024
            val viaUsable = PreflightGuard.probeStorage(
                path = target,
                fallbackPaths = emptyList(),
                statAvailableBytes = { throw IllegalStateException("StatFs failed") },
                usableSpaceBytes = { dir -> if (dir == root) bytes else 0L },
            )
            assertEquals(root.absolutePath, viaUsable.resolvedPath)
            assertEquals(bytes, viaUsable.availableBytes)

            val fallbackDir = File(root, "files").apply { mkdirs() }
            val externalDir = File(root, "external").apply { mkdirs() }
            val noTarget = PreflightGuard.probeStorage(
                path = File(root, "AKN ForgeFactory/gguf"),
                fallbackPaths = listOf(externalDir, fallbackDir),
                isDirectory = { it.absolutePath == fallbackDir.absolutePath || it.absolutePath == externalDir.absolutePath },
                statAvailableBytes = { dir ->
                    if (dir == fallbackDir) bytes else throw IllegalStateException("StatFs failed")
                },
                usableSpaceBytes = { dir -> if (dir == externalDir) 0L else bytes },
            )
            assertEquals(fallbackDir.absolutePath, noTarget.resolvedPath)
            assertEquals(bytes, noTarget.availableBytes)

            val viaFilesFallback = PreflightGuard.probeStorage(
                path = File("/definitely/missing/AKN ForgeFactory/gguf"),
                fallbackPaths = listOf(fallbackDir),
                isDirectory = { it.absolutePath == fallbackDir.absolutePath },
                statAvailableBytes = { dir -> if (dir == fallbackDir) bytes else 0L },
                usableSpaceBytes = { 0L },
            )
            assertEquals(fallbackDir.absolutePath, viaFilesFallback.resolvedPath)
            assertEquals(bytes, viaFilesFallback.availableBytes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `missing ForgeFactory permission prompts access instead of low storage`() {
        val result = PreflightGuard.check(
            PreflightRequest(
                modelBytes = 4_000_000_000L,
                contextSize = 4096,
                availableRamBytes = 16_000_000_000L,
                availableStorageBytes = 0L,
                storageAccessRequired = true,
            ),
        )
        assertFalse(result.freeSpaceOk)
        assertFalse(result.canDownload)
        assertFalse(result.canLoad)
        assertTrue(result.storageAccessRequired)
        assertEquals("Grant All Files Access for AKN ForgeFactory", result.blockReason)
        assertEquals(PreflightGuard.FORGE_FACTORY_ACCESS_PROMPT, result.blockReason)
        assertFalse(result.blockReason!!.contains("Not enough free storage"))
        assertEquals(0L, result.storageShortfallBytes)
    }
}
