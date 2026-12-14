package com.termfold.app.core

import android.content.Context
import android.net.Uri
import com.termfold.app.shell.ShellPaths
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One-file backup and restore for the Debian environment.
 *
 * A backup is a `.tar.gz` with the projects, the user's dotfiles and the `/opt` toolchains. Build
 * output and package caches are skipped: they are large and can be recreated. Restore extracts the
 * same paths back into the rootfs, overwriting files with the same names.
 */
object BackupManager {

    /** Path segments that are never worth backing up. */
    private val EXCLUDED = setOf("build", ".gradle", "node_modules", ".cxx")

    /** Cache/config entries directly under `/root` that are not user data. */
    private val EXCLUDED_ROOT = setOf(".gradle", ".npm", ".cache", ".bash_history")

    /** Directories a backup may write to on restore. */
    private val ALLOWED_ROOTS = setOf("root", "opt")

    fun backupDir(context: Context): File = File(context.cacheDir, "backups").apply { mkdirs() }

    fun suggestedName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "shellforge-backup-$stamp.tar.gz"
    }

    /** Writes a backup into the app cache and returns it. Call from `Dispatchers.IO`. */
    fun create(context: Context, onProgress: (Int) -> Unit = {}): File {
        val rootfs = ShellPaths.rootfsDir(context)
        val dir = backupDir(context)
        // Keep only the newest archive: older ones are large and only the last is offered.
        dir.listFiles()?.forEach { it.deleteRecursively() }
        val target = File(dir, suggestedName())
        var count = 0
        GzipCompressorOutputStream(target.outputStream().buffered()).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                fun add(file: File, name: String) {
                    // Prune the whole subtree, not just the files inside it: build output and
                    // package caches can be most of a project's file count.
                    if (EXCLUDED.any { it in name.split('/') }) return
                    val path = file.toPath()
                    if (Files.isSymbolicLink(path)) return
                    if (file.isDirectory) {
                        val entry = TarArchiveEntry("$name/")
                        entry.mode = 0b111101101 // 0755
                        entry.modTime = Date(file.lastModified())
                        tar.putArchiveEntry(entry)
                        tar.closeArchiveEntry()
                        file.listFiles()
                            ?.sortedBy { it.name }
                            ?.forEach { child -> add(child, "$name/${child.name}") }
                    } else if (file.isFile) {
                        val entry = TarArchiveEntry(file, name)
                        entry.mode = if (file.canExecute()) 0b111101101 else 0b110100100 // 0755 / 0644
                        tar.putArchiveEntry(entry)
                        file.inputStream().use { it.copyTo(tar, 1 shl 16) }
                        tar.closeArchiveEntry()
                        count++
                        if (count % 50 == 0) onProgress(count)
                    }
                }

                backupRoots(rootfs).forEach { root ->
                    val relative = root.relativeTo(rootfs).path.replace('\\', '/')
                    if (EXCLUDED.any { it in relative.split('/') }) return@forEach
                    add(root, relative)
                }
            }
        }
        onProgress(count)
        return target
    }

    /**
     * Extracts a backup created by [create]. Returns the number of files restored. Call from
     * `Dispatchers.IO`.
     */
    fun restore(context: Context, uri: Uri, onProgress: (Int) -> Unit = {}): Int {
        val rootfs = ShellPaths.rootfsDir(context)
        val canonicalRoot = rootfs.canonicalFile
        var count = 0
        context.contentResolver.openInputStream(uri)?.use { raw ->
            GzipCompressorInputStream(raw.buffered()).use { gzip ->
                TarArchiveInputStream(gzip).use { tar ->
                    var entry: TarArchiveEntry? = tar.nextEntry
                    while (entry != null) {
                        val current = entry
                        val name = current.name.replace('\\', '/').trimStart('/')
                        if (name.isNotEmpty() && !current.isSymbolicLink) {
                            val parts = name.split('/').filter { it.isNotEmpty() }
                            if (parts.isEmpty() || parts.first() !in ALLOWED_ROOTS || parts.any { it == ".." }) {
                                entry = tar.nextEntry
                                continue
                            }
                            val target = File(rootfs, name)
                            val canonical = target.canonicalFile
                            if (canonical.path == canonicalRoot.path ||
                                canonical.path.startsWith(canonicalRoot.path + File.separator)
                            ) {
                                if (current.isDirectory) {
                                    target.mkdirs()
                                } else if (current.isFile) {
                                    target.parentFile?.mkdirs()
                                    FileOutputStream(target).use { out ->
                                        // Copy only this entry: TarArchiveInputStream would read
                                        // straight on into the next entries with copyTo.
                                        var remaining = current.size
                                        val buffer = ByteArray(1 shl 16)
                                        while (remaining > 0) {
                                            val read = tar.read(
                                                buffer,
                                                0,
                                                minOf(buffer.size.toLong(), remaining).toInt(),
                                            )
                                            if (read < 0) break
                                            out.write(buffer, 0, read)
                                            remaining -= read
                                        }
                                    }
                                    if (current.mode and 0b001001001 != 0) {
                                        target.setExecutable(true, false)
                                    }
                                    count++
                                    if (count % 50 == 0) onProgress(count)
                                }
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        } ?: error("The backup could not be opened")
        onProgress(count)
        return count
    }

    private fun backupRoots(rootfs: File): List<File> {
        val roots = ArrayList<File>()
        File(rootfs, "root/projects").takeIf { it.isDirectory }?.let(roots::add)
        File(rootfs, "opt").takeIf { it.isDirectory }?.let(roots::add)
        File(rootfs, "root").listFiles()
            ?.filter { it.name.startsWith(".") && it.name !in EXCLUDED_ROOT }
            ?.sortedBy { it.name }
            ?.forEach(roots::add)
        return roots
    }
}
