package com.termfold.app.llm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** One local model known to the registry: downloaded from the catalog or imported through SAF. */
data class LocalModelEntry(
    val id: String,
    val name: String,
    val engine: EngineKind,
    val path: String,
    val sizeBytes: Long,
    val source: String = "imported",
    val curatedId: String? = null,
    val variantId: String? = null,
    val variantLabel: String = "",
    val mmprojPath: String? = null,
    val supportsVision: Boolean = false,
    val defaultBackend: BackendPreference = BackendPreference.CPU,
    val defaultContext: Int = 4096,
    val addedAt: Long = 0L,
) {
    val isImported: Boolean get() = source == "imported"

    fun exists(): Boolean {
        val file = File(path)
        return if (engine == EngineKind.MNN) {
            file.isDirectory && File(file, ModelFormatDetector.MNN_CONFIG).isFile
        } else {
            file.isFile
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("engine", engine.name)
        .put("path", path)
        .put("sizeBytes", sizeBytes)
        .put("source", source)
        .put("curatedId", curatedId ?: JSONObject.NULL)
        .put("variantId", variantId ?: JSONObject.NULL)
        .put("variantLabel", variantLabel)
        .put("mmprojPath", mmprojPath ?: JSONObject.NULL)
        .put("supportsVision", supportsVision)
        .put("defaultBackend", defaultBackend.name)
        .put("defaultContext", defaultContext)
        .put("addedAt", addedAt)

    fun toLoadConfig(
        contextSize: Int = defaultContext,
        backend: BackendPreference = defaultBackend,
        precision: String = "low",
        includeVision: Boolean = supportsVision,
        kvCacheType: String = "q8_0",
        useMmap: Boolean = true,
        flashAttention: Boolean = true,
        nCpuMoe: Int = 0,
        cacheDir: String? = null,
    ): LoadConfig = LoadConfig(
        modelPath = path,
        modelId = id,
        modelName = name,
        engine = engine,
        modelBytes = sizeBytes,
        contextSize = contextSize,
        threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8),
        backend = backend,
        kvCacheType = kvCacheType,
        useMmap = useMmap,
        flashAttention = flashAttention,
        nCpuMoe = nCpuMoe,
        precision = precision,
        cacheDir = cacheDir,
        mmprojPath = when {
            !includeVision -> null
            engine == EngineKind.LITERT_LM -> mmprojPath?.takeIf { it.isNotBlank() } ?: "builtin"
            else -> mmprojPath
        },
        maxNumTokens = null,
    )

    companion object {
        fun fromJson(json: JSONObject): LocalModelEntry = LocalModelEntry(
            id = json.getString("id"),
            name = json.optString("name").ifBlank { json.getString("id") },
            engine = EngineKind.fromKey(json.optString("engine")) ?: EngineKind.LLAMA_CPP,
            path = json.getString("path"),
            sizeBytes = json.optLong("sizeBytes", 0L),
            source = json.optString("source").ifBlank { "imported" },
            curatedId = json.optStringOrNull("curatedId"),
            variantId = json.optStringOrNull("variantId"),
            variantLabel = json.optString("variantLabel"),
            mmprojPath = json.optStringOrNull("mmprojPath"),
            supportsVision = json.optBoolean("supportsVision", false),
            defaultBackend = BackendPreference.fromKey(json.optString("defaultBackend")),
            defaultContext = json.optInt("defaultContext", 4096),
            addedAt = json.optLong("addedAt", 0L),
        )
    }
}

/**
 * App-private storage for local models, the registry, the server configuration, the `:local_llm`
 * service status and the LMKD recovery marker.
 *
 * SAF imports and downloads run in the main process and write files here; the isolated
 * `:local_llm` service reads the same app-private paths and writes status/active-marker files
 * that the UI and monitor inspect without ever sharing native memory across processes.
 */
class LocalModelStore(private val context: Context) {

    fun list(): List<LocalModelEntry> = synchronized(lock) {
        readRegistry().sortedByDescending { it.addedAt }
    }

    fun find(id: String): LocalModelEntry? = synchronized(lock) {
        readRegistry().firstOrNull { it.id == id }
    }

    fun findCurated(curatedId: String, variantId: String): LocalModelEntry? = synchronized(lock) {
        readRegistry().firstOrNull {
            it.curatedId == curatedId && it.variantId == variantId && it.exists()
        }
    }

    fun modelIds(): List<String> = list().filter { it.exists() }.map { it.id }

    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val entries = readRegistry()
            val target = entries.firstOrNull { it.id == id } ?: return@synchronized false
            val file = File(target.path)
            if (target.source == "curated") {
                if (file.isDirectory) file.deleteRecursively()
                else file.parentFile?.takeIf { it.parentFile?.absolutePath == modelsDir(context).absolutePath }
                    ?.deleteRecursively()
            } else {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
            val remaining = entries.filter { it.id != id }
            saveRegistry(remaining)
            true
        }
    }

    /**
     * Imports one SAF document as `.gguf` or `.litertlm`. MNN model directories must be
     * imported with [importFolder] so `llm_config.json` and all weights stay together.
     */
    suspend fun importFile(uri: Uri, onProgress: (Float) -> Unit = {}): LocalModelEntry =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            var displayName = "imported-model"
            var reportedSize = -1L
            runCatching {
                resolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                            displayName = cursor.getString(nameIndex) ?: displayName
                        }
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            reportedSize = cursor.getLong(sizeIndex)
                        }
                    }
                }
            }
            displayName = displayName.substringAfterLast('/').substringAfterLast('\\')
            val engine = ModelFormatDetector.detectFile(displayName)
                ?: throw IllegalArgumentException(
                    "Unsupported model file “$displayName”. Import .gguf or .litertlm, " +
                        "or a folder containing llm_config.json for MNN.",
                )
            if (engine == EngineKind.MNN) {
                throw IllegalArgumentException(
                    "MNN model is a directory with llm_config.json and weights. Use Import folder.",
                )
            }
            val importDir = File(modelsDir(context), "imported").apply { mkdirs() }
            val baseId = sanitize(displayName.substringBeforeLast('.'))
            val id = uniqueId(baseId)
            val dest = File(importDir, uniqueFileName(importDir, displayName))
            val tmp = File(dest.parentFile, dest.name + ".part")
            try {
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                            val expected = if (reportedSize > 0) reportedSize else 0L
                            if (expected > 0) {
                                onProgress((total.toFloat() / expected).coerceIn(0f, 1f))
                            }
                        }
                    }
                } ?: throw IOException("Could not open $displayName")
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                tmp.delete()
                dest.delete()
                throw t
            }
            if (dest.length() <= 0L) {
                dest.delete()
                throw IOException("$displayName is empty")
            }
            val entry = LocalModelEntry(
                id = id,
                name = displayName.substringBeforeLast('.').ifBlank { displayName },
                engine = engine,
                path = dest.absolutePath,
                sizeBytes = dest.length(),
                source = "imported",
                mmprojPath = if (engine == EngineKind.LITERT_LM) "builtin" else null,
                supportsVision = engine == EngineKind.LITERT_LM,
                defaultBackend = if (engine == EngineKind.LITERT_LM) BackendPreference.AUTO else BackendPreference.CPU,
                defaultContext = 4096,
                addedAt = System.currentTimeMillis(),
            )
            upsert(entry)
            onProgress(1f)
            entry
        }

    /**
     * Copies an entire SAF folder. Auto-detects MNN only when the folder has `llm_config.json`
     * (at its root); other folders are rejected with a clear message instead of silently broken.
     */
    suspend fun importFolder(uri: Uri, onProgress: (Float) -> Unit = {}): LocalModelEntry =
        withContext(Dispatchers.IO) {
            val tree = DocumentFile.fromTreeUri(context, uri)
                ?: throw IllegalArgumentException("Could not open the chosen folder")
            val collected = ArrayList<Pair<DocumentFile, String>>()
            collectTree(tree, "", collected)
            if (collected.isEmpty()) throw IllegalArgumentException("The chosen folder is empty")
            val names = collected.map { it.second }
            val detected = ModelFormatDetector.detectFolder(names)
            val hasRootConfig = names.any { it.equals(ModelFormatDetector.MNN_CONFIG, ignoreCase = true) }
            if (detected != EngineKind.MNN || !hasRootConfig) {
                throw IllegalArgumentException(
                    "Folder “${tree.name ?: "model"}” is not an MNN model folder: it needs " +
                        "llm_config.json at the top level. Import .gguf or .litertlm files with Import file.",
                )
            }
            val importDir = File(modelsDir(context), "imported").apply { mkdirs() }
            val baseId = sanitize(tree.name ?: "mnn-model")
            val id = uniqueId(baseId)
            val dirName = uniqueFolderName(importDir, tree.name ?: id)
            val targetDir = File(importDir, dirName)
            val totalKnown = collected.sumOf { it.first.length().coerceAtLeast(0L) }
            var copied = 0L
            try {
                targetDir.mkdirs()
                for ((doc, relPath) in collected) {
                    currentCoroutineContext().ensureActive()
                    val outFile = File(targetDir, relPath.replace('/', File.separatorChar))
                    if (!outFile.canonicalPath.startsWith(targetDir.canonicalPath + File.separator)) {
                        throw IOException("Unsafe path in MNN folder: $relPath")
                    }
                    outFile.parentFile?.mkdirs()
                    context.contentResolver.openInputStream(doc.uri)?.use { input ->
                        FileOutputStream(outFile).use { out ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copied += n
                                if (totalKnown > 0) {
                                    onProgress((copied.toFloat() / totalKnown).coerceIn(0f, 1f))
                                }
                            }
                        }
                    } ?: throw IOException("Could not read ${doc.name ?: relPath}")
                }
            } catch (t: Throwable) {
                targetDir.deleteRecursively()
                throw t
            }
            val total = targetDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val entry = LocalModelEntry(
                id = id,
                name = tree.name?.ifBlank { "MNN model" } ?: "MNN model",
                engine = EngineKind.MNN,
                path = targetDir.absolutePath,
                sizeBytes = total,
                source = "imported",
                supportsVision = false,
                defaultBackend = BackendPreference.CPU,
                defaultContext = 4096,
                addedAt = System.currentTimeMillis(),
            )
            upsert(entry)
            onProgress(1f)
            entry
        }

    /**
     * Downloads a curated model variant (and optionally its `+mmproj` projector) into app storage
     * and records it in the registry. Existing complete files are reused, so an interrupted
     * download can be resumed with the same button.
     */
    suspend fun downloadCurated(
        card: LocalModelCatalogEntry,
        variant: LocalModelVariant,
        includeMmproj: Boolean,
        onProgress: (Float) -> Unit = {},
    ): LocalModelEntry = withContext(Dispatchers.IO) {
        val total = variant.sizeBytes + if (includeMmproj) variant.mmprojSizeBytes else 0L
        val targetDir = File(modelsDir(context), sanitize("${card.id}-${variant.id}"))
        val preflight = PreflightGuard.preflight(
            context = context,
            modelBytes = total,
            contextSize = card.defaultContext,
            engine = card.engine,
            storagePath = modelsDir(context),
        )
        if (!preflight.canDownload) {
            throw IllegalStateException(preflight.blockReason ?: "Not enough free storage for this model")
        }
        targetDir.mkdirs()
        val specs = ArrayList<CatalogFile>(variant.files.size + 1)
        specs += variant.files
        if (includeMmproj && variant.mmprojFile != null) specs += variant.mmprojFile
        if (specs.any { it.relativePath.endsWith(".task", ignoreCase = true) }) {
            throw IllegalArgumentException(
                "Legacy .task models are not supported. Use a .litertlm package instead.",
            )
        }

        var completed = 0L
        if (total > 0) onProgress(0f)

        for (spec in specs) {
            currentCoroutineContext().ensureActive()
            val target = File(targetDir, spec.relativePath)
            check(target.canonicalPath.startsWith(targetDir.canonicalPath + File.separator)) {
                "Unsafe model file path: ${spec.relativePath}"
            }
            if (target.isFile && spec.sizeBytes > 0 && target.length() == spec.sizeBytes) {
                completed += target.length()
                if (total > 0) onProgress((completed.toFloat() / total).coerceIn(0f, 1f))
                continue
            }
            val tmp = File(target.parentFile, target.name + ".part")
            target.parentFile?.mkdirs()
            // Reuse a partial `.part` from an interrupted download via HTTP Range so large MNN
            // weights and LiteRT packages resume instead of restarting from zero.
            var existingPart = if (tmp.isFile && tmp.length() > 0L) tmp.length() else 0L
            if (spec.sizeBytes > 0 && existingPart > spec.sizeBytes) {
                tmp.delete()
                existingPart = 0L
            }
            if (spec.sizeBytes > 0 && existingPart == spec.sizeBytes) {
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                completed += target.length()
                if (total > 0) onProgress((completed.toFloat() / total).coerceIn(0f, 1f))
                continue
            }
            var conn: HttpURLConnection? = null
            try {
                val url = URL(spec.url)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 45_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ShellForge/2.8 local-models")
                    setRequestProperty("Accept", "*/*")
                    if (existingPart > 0L) setRequestProperty("Range", "bytes=$existingPart-")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("HTTP $code while downloading ${spec.relativePath}")
                }
                val append = code == 206 && existingPart > 0L
                val startBytes = if (append) existingPart else 0L
                conn.inputStream.use { input ->
                    FileOutputStream(tmp, append).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var fileBytes = startBytes
                        if (total > 0 && startBytes > 0L) {
                            onProgress(((completed + startBytes).toFloat() / total).coerceIn(0f, 1f))
                        }
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            fileBytes += n
                            val progressBytes = completed + fileBytes
                            if (total > 0) onProgress((progressBytes.toFloat() / total).coerceIn(0f, 1f))
                        }
                        if (code == 206) fileBytes = startBytes + (tmp.length() - startBytes)
                        if (spec.sizeBytes > 0 && tmp.length() != spec.sizeBytes) {
                            throw IOException(
                                "Downloaded ${spec.relativePath} is ${tmp.length()} bytes; expected ${spec.sizeBytes}",
                            )
                        }
                    }
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                completed += target.length()
            } catch (t: Throwable) {
                // Keep the partial file on interruption/network errors so the next tap resumes;
                // only discard it when the server explicitly served an unusable body.
                if (tmp.isFile && tmp.length() > (if (spec.sizeBytes > 0) spec.sizeBytes else Long.MAX_VALUE)) {
                    tmp.delete()
                }
                throw t
            } finally {
                conn?.disconnect()
            }
        }

        val mmprojPath = when {
            card.engine == EngineKind.LITERT_LM -> if (includeMmproj) "builtin" else null
            includeMmproj && variant.mmprojFile != null ->
                File(targetDir, variant.mmprojFile.relativePath).absolutePath
            else -> null
        }
        val modelPath = if (card.engine == EngineKind.MNN) {
            targetDir.absolutePath
        } else {
            File(targetDir, variant.files.first().relativePath).absolutePath
        }
        val entry = LocalModelEntry(
            id = "${card.id}-${variant.id}",
            name = "${card.name} · ${variant.label}",
            engine = card.engine,
            path = modelPath,
            sizeBytes = total,
            source = "curated",
            curatedId = card.id,
            variantId = variant.id,
            variantLabel = variant.label,
            mmprojPath = mmprojPath,
            supportsVision = card.engine == EngineKind.LITERT_LM && includeMmproj,
            defaultBackend = card.defaultBackend,
            defaultContext = card.defaultContext,
            addedAt = System.currentTimeMillis(),
        )
        upsert(entry)
        onProgress(1f)
        entry
    }

    private fun upsert(entry: LocalModelEntry) {
        synchronized(lock) {
            val entries = readRegistry().filter { it.id != entry.id } + entry
            saveRegistry(entries)
        }
    }

    private fun readRegistry(): MutableList<LocalModelEntry> {
        val file = File(localDir(context), "registry.json")
        if (!file.isFile) return ArrayList()
        val out = ArrayList<LocalModelEntry>()
        runCatching {
            val array = JSONArray(file.readText())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                runCatching { LocalModelEntry.fromJson(obj) }.getOrNull()?.let { out += it }
            }
        }
        return out
    }

    private fun saveRegistry(entries: List<LocalModelEntry>) {
        val array = JSONArray()
        entries.forEach { array.put(it.toJson()) }
        writeTextAtomic(File(localDir(context), "registry.json"), array.toString(2))
    }

    private fun uniqueId(base: String): String {
        val existing = readRegistry().map { it.id }.toSet()
        val clean = base.ifBlank { "local-model" }
        if (clean !in existing) return clean
        var n = 2
        while ("$clean-$n" in existing) n++
        return "$clean-$n"
    }

    private fun collectTree(dir: DocumentFile, prefix: String, out: MutableList<Pair<DocumentFile, String>>) {
        dir.listFiles().forEach { child ->
            val name = child.name ?: return@forEach
            val rel = prefix + name
            if (child.isDirectory) {
                collectTree(child, "$rel/", out)
            } else {
                out += child to rel
            }
        }
    }

    companion object {
        const val STOPPED_BY_ANDROID_MESSAGE =
            "Android stopped the Local Models engine to free memory. Tap Reload to start it again."

        private val lock = Any()

        fun localDir(context: Context): File =
            File(context.filesDir, "local_llm").apply { mkdirs() }

        fun modelsDir(context: Context): File =
            File(localDir(context), "models").apply { mkdirs() }

        fun statusFile(context: Context): File = File(localDir(context), "status.json")
        fun serverConfigFile(context: Context): File = File(localDir(context), "server.json")
        fun lastLoadFile(context: Context): File = File(localDir(context), "last_load.json")
        fun activeMarkerFile(context: Context): File = File(localDir(context), "active.json")
        fun wiringFile(context: Context): File = File(localDir(context), "wiring.json")

        fun sanitize(raw: String): String {
            val cleaned = raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-', '.', '_')
            return cleaned.ifBlank { "model" }.take(64)
        }

        private fun uniqueFileName(dir: File, name: String): String {
            val clean = name.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                .ifBlank { "model.bin" }
            if (!File(dir, clean).exists()) return clean
            val base = clean.substringBeforeLast('.')
            val ext = clean.substringAfterLast('.', "")
            var n = 2
            while (File(dir, if (ext.isBlank()) "$base-$n" else "$base-$n.$ext").exists()) n++
            return if (ext.isBlank()) "$base-$n" else "$base-$n.$ext"
        }

        private fun uniqueFolderName(dir: File, name: String): String {
            val clean = name.replace(Regex("[^A-Za-z0-9._-]+"), "_").ifBlank { "mnn-model" }
            if (!File(dir, clean).exists()) return clean
            var n = 2
            while (File(dir, "$clean-$n").exists()) n++
            return "$clean-$n"
        }

        fun readStatusRaw(context: Context): EngineStatus {
            val file = statusFile(context)
            if (!file.isFile) return EngineStatus()
            return runCatching { EngineStatus.fromJson(JSONObject(file.readText())) }
                .getOrDefault(EngineStatus())
        }

        /** Status with a liveness check: a dead service never looks loaded/loading to the UI. */
        fun readStatus(context: Context): EngineStatus {
            val raw = readStatusRaw(context)
            if (raw.phase in setOf("loading", "loaded") && !isServiceAlive(context)) {
                return raw.copy(phase = "stopped", error = STOPPED_BY_ANDROID_MESSAGE)
            }
            return raw
        }

        fun writeStatus(context: Context, status: EngineStatus) {
            writeTextAtomic(statusFile(context), status.toJson().toString())
        }

        fun markStoppedAfterKill(context: Context) {
            val raw = readStatusRaw(context)
            if (raw.phase != "stopped") {
                writeStatus(
                    context,
                    raw.copy(
                        phase = "stopped",
                        error = STOPPED_BY_ANDROID_MESSAGE,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            clearActiveMarker(context)
        }

        fun writeTextAtomic(file: File, text: String) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }

        fun readServerConfig(context: Context): ServerConfig {
            val file = serverConfigFile(context)
            if (!file.isFile) return ServerConfig()
            return runCatching { ServerConfig.fromJson(JSONObject(file.readText())) }
                .getOrDefault(ServerConfig())
        }

        fun writeServerConfig(context: Context, config: ServerConfig) {
            writeTextAtomic(serverConfigFile(context), config.toJson().toString())
        }

        fun saveLastLoad(context: Context, config: LoadConfig) {
            writeTextAtomic(lastLoadFile(context), config.toJson().toString())
        }

        fun readLastLoad(context: Context): LoadConfig? {
            val file = lastLoadFile(context)
            if (!file.isFile) return null
            return runCatching { LoadConfig.fromJson(JSONObject(file.readText())) }.getOrNull()
        }

        fun writeActiveMarker(context: Context, pid: Long) {
            writeTextAtomic(activeMarkerFile(context), JSONObject().put("pid", pid).toString())
        }

        fun clearActiveMarker(context: Context) {
            runCatching { activeMarkerFile(context).delete() }
        }

        fun activePid(context: Context): Long? {
            val file = activeMarkerFile(context)
            if (!file.isFile) return null
            return runCatching { JSONObject(file.readText()).optLong("pid", 0L) }
                .getOrNull()
                ?.takeIf { it > 0L }
        }

        fun isPidAlive(context: Context, pid: Long): Boolean {
            if (pid <= 0L) return false
            if (!File("/proc/$pid").exists()) return false
            val cmdline = runCatching { File("/proc/$pid/cmdline").readText().trim('\u0000') }.getOrNull()
            if (!cmdline.isNullOrBlank()) {
                return cmdline.contains(":local_llm")
            }
            return true
        }

        fun isServiceAlive(context: Context): Boolean {
            val pid = activePid(context) ?: return false
            return isPidAlive(context, pid)
        }

        fun isWiringEnabled(context: Context): Boolean = wiringFile(context).isFile

        fun setWiringEnabled(context: Context, enabled: Boolean) {
            if (enabled) {
                writeTextAtomic(wiringFile(context), JSONObject().put("enabled", true).toString())
            } else {
                runCatching { wiringFile(context).delete() }
            }
        }
    }
}
