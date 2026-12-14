package com.termfold.app.androidtest

import android.content.Context
import com.termfold.app.sandbox.SandboxLogStore
import com.termfold.app.shell.Projects
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** One PNG rendered by a Robolectric/Roborazzi (or custom) UI test. */
data class UiSnapshot(
    val file: File,
    val project: String,
    val testName: String,
    val modified: Long,
    val size: Long,
    /** `unit` for Robolectric/Roborazzi output, `sandbox` for a live guest capture. */
    val source: String = "unit",
)

/**
 * Finds UI test screenshots inside the guest's projects. Both the Files tab and the Preview
 * start page go through here, so the gallery sees the same files as `shellforge-android-test
 * screenshots`.
 */
object UiSnapshots {

    /**
     * Newest first. [projectGuest] limits the scan to one project (for example
     * `/root/projects/MyApp`); null scans every project under `~/projects`.
     */
    fun scan(context: Context, projectGuest: String? = null, limit: Int = 80): List<UiSnapshot> {
        val projectsRoot = Projects.dir(context)
        val projects = when {
            projectGuest.isNullOrBlank() -> {
                projectsRoot.listFiles()
                    ?.filter {
                        it.isDirectory && !it.name.startsWith(".") &&
                            !java.nio.file.Files.isSymbolicLink(it.toPath())
                    }
                    ?.sortedBy { it.name.lowercase() }
                    .orEmpty()
            }

            else -> {
                val root = runCatching { projectsRoot.canonicalFile }.getOrDefault(projectsRoot)
                val host = runCatching { Projects.hostPath(context, projectGuest).canonicalFile }.getOrNull()
                if (
                    host != null && host != root && host.isDirectory &&
                    host.absolutePath.startsWith(root.absolutePath.trimEnd('/') + "/")
                ) {
                    listOf(host)
                } else {
                    emptyList()
                }
            }
        }
        val found = projects.flatMap { scanProject(it) } + scanSandbox(context)
        return found
            .distinctBy { it.file.absolutePath }
            .sortedWith(compareByDescending<UiSnapshot> { it.modified }.thenByDescending { it.file.name })
            .take(limit.coerceAtLeast(1))
    }

    /**
     * Live frames saved by `shellforge-sandbox screenshot` and the bridge. They live beside the
     * sandbox event log, not inside a project, so the gallery labels them separately.
     */
    fun scanSandbox(context: Context, limit: Int = 80): List<UiSnapshot> {
        val dir = SandboxLogStore.snapshotsDir(context)
        return runCatching { dir.listFiles() }.getOrNull().orEmpty()
            .filter { it.isFile && it.extension.equals("png", ignoreCase = true) && it.length() > 0 }
            .map { file ->
                UiSnapshot(
                    file = file,
                    project = "Sandbox",
                    testName = file.nameWithoutExtension.ifBlank { file.name },
                    modified = file.lastModified(),
                    size = file.length(),
                    source = "sandbox",
                )
            }
            .sortedWith(compareByDescending<UiSnapshot> { it.modified }.thenByDescending { it.file.name })
            .take(limit.coerceAtLeast(1))
    }

    /** Pure directory scan, used by the gallery and by tests. */
    internal fun scanProject(project: File, limit: Int = 200): List<UiSnapshot> {
        if (!project.isDirectory) return emptyList()
        val names = project.name
        val files = LinkedHashMap<String, File>()
        val builds = buildDirs(project)
        builds.forEach { build ->
            roborazziRoots(build, 0).forEach { root ->
                pngFiles(root, 0).forEach { files[it.absolutePath] = it }
            }
            // Custom screenshot outputs: any PNG under build/outputs whose path or name says
            // "screenshot" (so generated icons and other build art do not flood the gallery).
            val outputs = File(build, "outputs")
            pngFiles(outputs, 0)
                .filter { file ->
                    val relative = file.relativeTo(outputs).path.replace('\\', '/').lowercase()
                    relative.contains("screenshot") || relative.contains("roborazzi")
                }
                .forEach { files[it.absolutePath] = it }
        }

        return files.values
            .filter { it.isFile && it.length() > 0 }
            .map { file ->
                UiSnapshot(
                    file = file,
                    project = names,
                    testName = file.nameWithoutExtension.ifBlank { file.name },
                    modified = file.lastModified(),
                    size = file.length(),
                )
            }
            .sortedWith(compareByDescending<UiSnapshot> { it.modified }.thenByDescending { it.file.name })
            .take(limit.coerceAtLeast(1))
    }

    /** The root build and every module's build directory (e.g. app/build). */
    private fun buildDirs(project: File): List<File> {
        val out = ArrayList<File>()
        File(project, "build").takeIf { it.isDirectory }?.let { out += it }
        runCatching { project.listFiles() }.getOrNull().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .forEach { child ->
                File(child, "build").takeIf { it.isDirectory }?.let { out += it }
            }
        return out
    }

    /** Directories named `roborazzi` anywhere under a project's build, without following links. */
    private fun roborazziRoots(dir: File, depth: Int): List<File> {
        if (depth > 5 || !dir.isDirectory) return emptyList()
        val out = ArrayList<File>()
        if (dir.name.equals("roborazzi", ignoreCase = true)) out += dir
        val children = runCatching { dir.listFiles() }.getOrNull().orEmpty()
        children.forEach { child ->
            if (child.isDirectory && !java.nio.file.Files.isSymbolicLink(child.toPath())) {
                out += roborazziRoots(child, depth + 1)
            }
        }
        return out
    }

    private fun pngFiles(dir: File, depth: Int): List<File> {
        if (depth > 6 || !dir.isDirectory) return emptyList()
        val out = ArrayList<File>()
        val children = runCatching { dir.listFiles() }.getOrNull().orEmpty()
        children.forEach { child ->
            when {
                child.isDirectory && !java.nio.file.Files.isSymbolicLink(child.toPath()) ->
                    out += pngFiles(child, depth + 1)

                child.isFile && child.extension.equals("png", ignoreCase = true) -> out += child
            }
        }
        return out
    }
}

/** A request from Files or Preview to show the UI Snapshots overlay. */
object UiSnapshotsRequest {

    data class Request(val projectGuest: String? = null)

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    fun show(projectGuest: String? = null) {
        _pending.value = Request(projectGuest)
    }

    fun consume() {
        _pending.value = null
    }
}
