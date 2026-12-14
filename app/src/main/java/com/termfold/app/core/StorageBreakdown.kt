package com.termfold.app.core

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** One measured directory or project inside a category. */
data class SizeEntry(
    val name: String,
    val bytes: Long,
    /** Guest path such as `/root/.gradle`, for the details line. */
    val guestPath: String = "",
)

/** A group of directories the storage accordion shows. [id] is stable for the UI. */
data class SizeCategory(
    val id: String,
    val bytes: Long,
    val entries: List<SizeEntry> = emptyList(),
)

/** A complete snapshot of what the Debian environment occupies. */
data class SizeBreakdown(
    val total: Long,
    val categories: List<SizeCategory>,
    /** The five largest projects; the category total still covers every project. */
    val projects: List<SizeEntry>,
    val tempBytes: Long,
    val measuredAt: Long = System.currentTimeMillis(),
) {
    fun category(id: String): SizeCategory? = categories.firstOrNull { it.id == id }
}

/** Which rebuildable cache to clear. */
enum class CacheKind { GRADLE, NPM, TEMP }

/**
 * Measures the bundled Debian rootfs without running a shell.
 *
 * The categories are the ones the user can act on: projects, package caches, toolchains and agent
 * configuration. The base system is whatever remains of the total, so the rows always add up.
 * Everything is a plain filesystem walk and must be called from `Dispatchers.IO`.
 */
object StorageBreakdown {

    const val PROJECTS = "projects"
    const val CACHES = "caches"
    const val SDK = "sdk"
    const val AGENTS = "agents"
    const val BASE = "base"

    private const val CACHE_TTL_MS = 5L * 60 * 1000

    private var cachedPath: String? = null
    private var cachedAt = 0L
    private var cached: SizeBreakdown? = null

    @Synchronized
    fun measure(rootfs: File, force: Boolean = false): SizeBreakdown {
        val path = rootfs.absolutePath
        val now = System.currentTimeMillis()
        val previous = cached
        if (!force && previous != null && cachedPath == path && now - cachedAt < CACHE_TTL_MS) {
            return previous
        }
        val value = measureNow(rootfs)
        cachedPath = path
        cachedAt = System.currentTimeMillis()
        cached = value
        return value
    }

    /**
     * Exactly what [clean] will try to delete for [kind], measured before the confirmation.
     * The dialog uses this rather than a whole category, so the byte count matches the paths
     * that are actually removed (for example Gradle's `caches`, not its daemon logs).
     */
    fun clearableBytes(kind: CacheKind, rootfs: File): Long = when (kind) {
        CacheKind.GRADLE -> dirSize(File(rootfs, "root/.gradle/caches")) +
            dirSize(File(rootfs, GradleCaches.PROJECT_CACHE_GUEST.trimStart('/')))
        CacheKind.NPM -> dirSize(File(rootfs, "root/.npm/_cacache")) +
            dirSize(File(rootfs, "root/.npm/_logs"))
        CacheKind.TEMP -> dirSize(File(rootfs, "tmp"))
    }

    /** Clears one cache and returns the bytes actually freed. */
    fun clean(kind: CacheKind, rootfs: File): Long {
        val freed = when (kind) {
            CacheKind.GRADLE -> clear(File(rootfs, "root/.gradle/caches")) +
                clear(File(rootfs, GradleCaches.PROJECT_CACHE_GUEST.trimStart('/')))
            CacheKind.NPM -> clear(File(rootfs, "root/.npm/_cacache")) +
                clear(File(rootfs, "root/.npm/_logs"))
            CacheKind.TEMP -> clearChildren(File(rootfs, "tmp"))
        }
        synchronized(this) {
            cached = null
            cachedPath = null
            cachedAt = 0L
        }
        return freed
    }

    /** Recursive size of [file]; symlinks are never followed and unreadable entries are skipped. */
    fun dirSize(file: File): Long {
        if (!file.exists()) return 0L
        var total = 0L
        runCatching {
            Files.walkFileTree(
                file.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(path: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        }
        return total
    }

    private fun measureNow(rootfs: File): SizeBreakdown {
        val total = dirSize(rootfs)

        val projectsDir = File(rootfs, "root/projects")
        val projectEntries = (projectsDir.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .map { file ->
                SizeEntry(
                    name = file.name,
                    bytes = dirSize(file),
                    guestPath = "/root/projects/${file.name}",
                )
            }
            .sortedByDescending { it.bytes }
        val projects = SizeCategory(
            id = PROJECTS,
            bytes = projectEntries.sumOf { it.bytes },
            entries = projectEntries.take(5),
        )

        val cacheEntries = entries(
            rootfs,
            listOf("root/.gradle", "root/.npm", "root/.cache"),
        )
        val caches = SizeCategory(CACHES, cacheEntries.sumOf { it.bytes }, cacheEntries)

        val sdkPaths = buildList {
            add("opt/android-sdk")
            add("opt/node")
            add("opt/aapt2-arm64")
            File(rootfs, "opt").listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("gradle") }
                ?.map { "opt/${it.name}" }
                ?.let(::addAll)
        }
        val sdkEntries = entries(rootfs, sdkPaths)
        val sdk = SizeCategory(SDK, sdkEntries.sumOf { it.bytes }, sdkEntries)

        val agentEntries = entries(
            rootfs,
            listOf(
                "root/.config",
                "root/.local",
                "root/.free-pi",
                "root/.pi",
                "root/.claude",
                "root/.codex",
                "root/.gemini",
            ),
        )
        val agents = SizeCategory(AGENTS, agentEntries.sumOf { it.bytes }, agentEntries)

        val counted = projects.bytes + caches.bytes + sdk.bytes + agents.bytes
        val base = SizeCategory(BASE, (total - counted).coerceAtLeast(0L))

        return SizeBreakdown(
            total = total,
            categories = listOf(projects, caches, sdk, agents, base),
            projects = projectEntries.take(5),
            tempBytes = dirSize(File(rootfs, "tmp")),
        )
    }

    private fun entries(rootfs: File, paths: List<String>): List<SizeEntry> =
        paths.mapNotNull { relative ->
            val file = File(rootfs, relative)
            if (!file.exists()) return@mapNotNull null
            SizeEntry(
                name = relative.substringAfterLast('/'),
                bytes = dirSize(file),
                guestPath = "/$relative",
            )
        }.sortedByDescending { it.bytes }

    /** Deletes [file] entirely and returns what it occupied. */
    private fun clear(file: File): Long {
        if (!file.exists()) return 0L
        val before = dirSize(file)
        file.deleteRecursively()
        return before
    }

    /** Empties a directory but keeps the directory itself (guest `/tmp` must exist). */
    private fun clearChildren(file: File): Long {
        if (!file.isDirectory) return 0L
        val before = dirSize(file)
        file.listFiles()?.forEach { it.deleteRecursively() }
        return (before - dirSize(file)).coerceAtLeast(0L)
    }
}
