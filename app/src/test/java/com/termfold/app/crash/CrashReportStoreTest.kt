package com.termfold.app.crash

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CrashReportStoreTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("crash-store").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `package names cannot escape the crash folder`() {
        assertEquals("unknown", CrashReportStore.safeDirName("."))
        assertEquals("unknown", CrashReportStore.safeDirName(".."))
        assertEquals("unknown", CrashReportStore.safeDirName("   "))
        assertEquals("com.example.app", CrashReportStore.safeDirName("com.example.app"))
        assertEquals("com_example_app", CrashReportStore.safeDirName("com/example/app"))
    }

    @Test
    fun `saves latest history and counts reports`() {
        val older = report(timestamp = 1_000)
        val newer = report(timestamp = 2_000, stackTrace = "java.lang.IllegalStateException: boom")

        CrashReportStore.save(root, older)
        CrashReportStore.save(root, newer)

        val loaded = CrashReportStore.loadAll(root)
        assertEquals(2, loaded.size)
        assertEquals(newer.timestamp, loaded[0].timestamp)
        assertEquals(older.timestamp, loaded[1].timestamp)
        assertEquals(2, CrashReportStore.count(root))
        assertTrue(File(root, "com.example.app/history.jsonl").isFile)

        assertEquals(1, CrashReportStore.clear(root))
        assertEquals(0, CrashReportStore.count(root))
        assertTrue(CrashReportStore.loadAll(root).isEmpty())
    }

    @Test
    fun `history keeps only the last twenty reports`() {
        repeat(25) { index ->
            CrashReportStore.save(root, report(timestamp = 1_000L + index))
        }

        val history = File(root, "com.example.app/history.jsonl").readLines()
        assertEquals(20, history.size)
        assertEquals(20, CrashReportStore.count(root))
        assertEquals(1_005L, CrashReportStore.loadAll(root, limit = 50).last().timestamp)
    }

    private fun report(timestamp: Long, stackTrace: String = "java.lang.RuntimeException: first") =
        DeviceCrash(
            packageName = "com.example.app",
            appVersion = "1.2 (3)",
            timestamp = timestamp,
            threadName = "main",
            stackTrace = stackTrace,
            logcat = "E/AndroidRuntime: crash",
            receivedAt = timestamp + 10,
        )
}
