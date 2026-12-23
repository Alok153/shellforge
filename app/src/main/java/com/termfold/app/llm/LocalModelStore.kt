package com.termfold.app.llm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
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
    val family: String = "",
    val quant: String = "",
    /** Path relative to the shared AKN ForgeFactory root, when stored there. */
    val relativePath: String? = null,
    /** Persisted SAF content URI when no direct POSIX path is accessible. */
    val uriReference: String? = null,
) {
    val isImported: Boolean get() = source == "imported"
    val isDownloadedOrReady: Boolean get() = source == "imported" || source == "external"

    fun exists(): Boolean {
        if (!uriReference.isNullOrBlank() || path.startsWith("content://")) return true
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
        .put("family", family)
        .put("quant", quant)
        .put("relativePath", relativePath ?: JSONObject.NULL)
        .put("uriReference", uriReference ?: JSONObject.NULL)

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
        moeStreaming: Boolean = false,
        isMoe: Boolean = false,
        moeCacheMib: Int = 512,
        cacheReuse: Int = 256,
        cacheRamMib: Int = 1024,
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
        moeStreaming = moeStreaming,
        isMoe = isMoe,
        moeCacheMib = moeCacheMib,
        cacheReuse = cacheReuse,
        cacheRamMib = cacheRamMib,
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
            family = json.optString("family"),
            quant = json.optString("quant"),
            relativePath = json.optStringOrNull("relativePath"),
            uriReference = json.optStringOrNull("uriReference"),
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
            val root = forgeRoot(context)
            val rel = target.relativePath ?: ForgeFactory.relativePath(root, file)
            val hasUri = !target.uriReference.isNullOrBlank() || target.path.startsWith("content://")
            val insideForge = rel != null && ForgeFactory.isSafeRelativePath(rel)
            if (!hasUri) {
                if (target.source == "curated" && insideForge) {
                    if (file.isDirectory) {
                        file.deleteRecursively()
                    } else {
                        val parent = file.parentFile
                        val engineDir = ForgeFactory.engineDir(root, target.engine)
                        if (parent != null && parent.parentFile?.absolutePath == engineDir.absolutePath) {
                            parent.deleteRecursively()
                        } else {
                            file.delete()
                        }
                        target.mmprojPath?.takeIf { it.startsWith(root.absolutePath) }?.let { File(it).delete() }
                    }
                } else if (target.source == "curated") {
                    if (file.isDirectory) file.deleteRecursively()
                    else file.parentFile?.takeIf { it.parentFile?.absolutePath == modelsDir(context).absolutePath }
                        ?.deleteRecursively()
                } else if (!insideForge) {
                    // Legacy imported copies live in app-private storage and are safe to delete.
                    if (file.isDirectory) file.deleteRecursively() else file.delete()
                }
                // Zero-copy imported models directly in shared storage stay untouched; only the
                // ShellForge index/registry entry is removed.
            }
            if (insideForge) {
                runCatching {
                    ForgeFactory.removeRegistry(ForgeFactory.registryFile(root), rel, target.id)
                }
            }
            val remaining = entries.filter { it.id != id }
            saveRegistry(remaining)
            true
        }
    }

    /**
     * Zero-copy import of `.gguf` or `.litertlm`. If the SAF document maps to a readable direct
     * POSIX path (for example a file in shared storage / `AKN ForgeFactory`), that path is stored
     * as-is. Otherwise the persisted content URI reference is recorded without copying gigabytes
     * into app-private storage. MNN folders use [importFolder].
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
            val directFile = directReadableFile(uri)
            val baseId = sanitize(if (directFile != null) directFile.name else displayName.substringBeforeLast('.'))
            val id = uniqueId(baseId)
            val entry = if (directFile != null) {
                val size = directFile.length().takeIf { it > 0L }
                    ?: reportedSize.coerceAtLeast(0L)
                val root = forgeRoot(context)
                val relative = ForgeFactory.relativePath(root, directFile)
                LocalModelEntry(
                    id = id,
                    name = displayName.substringBeforeLast('.').ifBlank { displayName },
                    engine = engine,
                    path = directFile.absolutePath,
                    sizeBytes = size,
                    source = "imported",
                    mmprojPath = if (engine == EngineKind.LITERT_LM) "builtin" else null,
                    supportsVision = engine == EngineKind.LITERT_LM,
                    defaultBackend = if (engine == EngineKind.LITERT_LM) BackendPreference.AUTO else BackendPreference.CPU,
                    defaultContext = 4096,
                    addedAt = System.currentTimeMillis(),
                    quant = ForgeFactory.quantForVariant(
                        LocalModelVariant("import", "", listOf(CatalogFile(directFile.name, "", size))),
                    ),
                    relativePath = relative,
                )
            } else {
                runCatching {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val size = reportedSize.takeIf { it > 0L }
                    ?: DocumentFile.fromSingleUri(context, uri)?.length()?.takeIf { it > 0L }
                    ?: 0L
                LocalModelEntry(
                    id = id,
                    name = displayName.substringBeforeLast('.').ifBlank { displayName },
                    engine = engine,
                    path = uri.toString(),
                    sizeBytes = size,
                    source = "imported",
                    mmprojPath = if (engine == EngineKind.LITERT_LM) "builtin" else null,
                    supportsVision = engine == EngineKind.LITERT_LM,
                    defaultBackend = if (engine == EngineKind.LITERT_LM) BackendPreference.AUTO else BackendPreference.CPU,
                    defaultContext = 4096,
                    addedAt = System.currentTimeMillis(),
                    quant = ForgeFactory.quantForVariant(
                        LocalModelVariant("import", "", listOf(CatalogFile(displayName, "", size))),
                    ),
                    uriReference = uri.toString(),
                )
            }
            upsert(entry)
            onProgress(1f)
            entry
        }

    /**
     * Zero-copy MNN folder import. Stores a direct POSIX folder path when accessible or a
     * persisted SAF tree URI reference otherwise; `llm_config.json` must be at the top level.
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
            val directDir = directReadableFile(uri)?.takeIf { it.isDirectory }
                ?: SafPathResolver.directPathFromUriString(uri.toString(), externalRootPath())
                    ?.let(::File)
                    ?.takeIf { it.isDirectory && File(it, ModelFormatDetector.MNN_CONFIG).isFile }
            val baseId = sanitize(tree.name ?: directDir?.name ?: "mnn-model")
            val id = uniqueId(baseId)
            val total = directDir?.let { dir ->
                runCatching {
                    dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                }.getOrDefault(0L)
            } ?: collected.sumOf { it.first.length().coerceAtLeast(0L) }
            val entry = if (directDir != null) {
                val root = forgeRoot(context)
                val relative = ForgeFactory.relativePath(root, directDir)
                LocalModelEntry(
                    id = id,
                    name = tree.name?.ifBlank { "MNN model" } ?: "MNN model",
                    engine = EngineKind.MNN,
                    path = directDir.absolutePath,
                    sizeBytes = total,
                    source = "imported",
                    supportsVision = false,
                    defaultBackend = BackendPreference.CPU,
                    defaultContext = 4096,
                    addedAt = System.currentTimeMillis(),
                    quant = "int4",
                    relativePath = relative,
                )
            } else {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                LocalModelEntry(
                    id = id,
                    name = tree.name?.ifBlank { "MNN model" } ?: "MNN model",
                    engine = EngineKind.MNN,
                    path = uri.toString(),
                    sizeBytes = total,
                    source = "imported",
                    supportsVision = false,
                    defaultBackend = BackendPreference.CPU,
                    defaultContext = 4096,
                    addedAt = System.currentTimeMillis(),
                    quant = "int4",
                    uriReference = uri.toString(),
                )
            }
            upsert(entry)
            onProgress(1f)
            entry
        }

    /**
     * Downloads a curated model variant (and optionally its `+mmproj` projector) directly into
     * the shared `AKN ForgeFactory/{gguf,litertlm,mnn}` folders when All Files Access is granted,
     * falling back to app-private storage otherwise. Existing complete files are reused, so an
     * interrupted download can be resumed with the same button.
     */
    suspend fun downloadCurated(
        card: LocalModelCatalogEntry,
        variant: LocalModelVariant,
        includeMmproj: Boolean,
        onProgress: (Float) -> Unit = {},
    ): LocalModelEntry = withContext(Dispatchers.IO) {
        val total = variant.sizeBytes + if (includeMmproj) variant.mmprojSizeBytes else 0L
        val root = forgeRoot(context)
        val externalDir = ForgeFactory.engineDir(root, card.engine)
        val useExternal = hasStoragePermission(context) && runCatching {
            externalDir.mkdirs()
            externalDir.isDirectory && externalDir.canWrite()
        }.getOrDefault(false)
        val baseDir = if (useExternal) externalDir else modelsDir(context)
        val targetDir = File(baseDir, sanitize("${card.id}-${variant.id}"))
        val preflight = PreflightGuard.preflight(
            context = context,
            modelBytes = total,
            contextSize = card.defaultContext,
            engine = card.engine,
            storagePath = baseDir,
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
                    setRequestProperty("User-Agent", "ShellForge/2.9 local-models")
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
        val relative = if (useExternal) ForgeFactory.relativePath(root, File(modelPath)) else null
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
            supportsVision = includeMmproj && (card.engine == EngineKind.LITERT_LM || variant.mmprojFile != null),
            defaultBackend = card.defaultBackend,
            defaultContext = card.defaultContext,
            addedAt = System.currentTimeMillis(),
            family = card.family,
            quant = ForgeFactory.quantForVariant(variant),
            relativePath = relative,
        )
        upsert(entry)
        onProgress(1f)
        entry
    }

    fun externalRootPath(): String = externalRootPath(context)

    private fun directReadableFile(uri: Uri): File? {
        val direct = SafPathResolver.directPathFromUriString(uri.toString(), externalRootPath())
            ?: return null
        return runCatching { File(direct) }.getOrNull()?.takeIf { it.exists() && it.canRead() }
    }

    /**
     * Scans `/storage/emulated/0/AKN ForgeFactory/{gguf,litertlm,mnn}` and adds/refreshes entries
     * under Downloaded / Ready. Existing curated entries are enriched rather than duplicated.
     */
    suspend fun scanExternal(): List<LocalModelEntry> = withContext(Dispatchers.IO) {
        if (!hasStoragePermission(context)) return@withContext emptyList()
        val root = forgeRoot(context)
        if (!root.isDirectory) return@withContext emptyList()
        val records = ForgeFactory.readRegistry(ForgeFactory.registryFile(root))
        val byRelative = records.associateBy { it.relativePath }
        val scanned = ArrayList<LocalModelEntry>()

        fun recordFor(relative: String, directoryRelative: String? = null): ForgeFactoryRecord? {
            byRelative[relative]?.let { return it }
            if (directoryRelative != null) {
                return records.firstOrNull {
                    it.relativePath == directoryRelative || it.relativePath.startsWith("$directoryRelative/")
                }
            }
            return null
        }

        fun addEntry(
            file: File,
            engine: EngineKind,
            sizeBytes: Long,
            mmproj: File? = null,
        ) {
            val relative = ForgeFactory.relativePath(root, file) ?: return
            val record = recordFor(relative, if (file.isDirectory) relative else null)
            val baseName = if (file.isDirectory) file.name else file.nameWithoutExtension
            val id = record?.id?.takeIf { it.isNotBlank() } ?: ("ext-" + sanitize(relative).take(48))
            val family = record?.family.orEmpty()
            val quant = record?.quant?.takeIf { it.isNotBlank() }
                ?: run {
                    val label = record?.variant ?: baseName
                    Regex("(?i)(Q\\d(?:_[A-Z]+)?(?:_[KLM])?|IQ\\d(?:_[A-Z]+)?|F16|BF16|F32|INT[48])")
                        .find(label)?.value?.uppercase(Locale.US)
                        ?: if (engine == EngineKind.MNN) "int4" else "default"
                }
            scanned += LocalModelEntry(
                id = id,
                name = record?.variant?.takeIf { it.isNotBlank() }?.let { "$baseName · $it" } ?: baseName,
                engine = engine,
                path = file.absolutePath,
                sizeBytes = sizeBytes,
                source = "external",
                variantLabel = record?.variant.orEmpty(),
                mmprojPath = mmproj?.absolutePath,
                supportsVision = engine == EngineKind.LITERT_LM || mmproj != null,
                defaultBackend = if (engine == EngineKind.LITERT_LM) BackendPreference.AUTO else BackendPreference.CPU,
                defaultContext = 4096,
                addedAt = record?.addedAt?.takeIf { it > 0L } ?: file.lastModified(),
                family = family,
                quant = quant,
                relativePath = relative,
            )
        }

        // GGUF files (skip standalone mmproj projectors; attach sibling projectors to main model).
        val ggufRoot = ForgeFactory.engineDir(root, EngineKind.LLAMA_CPP)
        val ggufFiles = ggufRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }.toList()
        ggufFiles.groupBy { it.parentFile }.forEach { (dir, files) ->
            val projectors = files.filter { it.name.contains("mmproj", ignoreCase = true) }
            files.filterNot { it.name.contains("mmproj", ignoreCase = true) }.forEach { model ->
                val sibling = projectors.firstOrNull { it.parentFile == model.parentFile }
                addEntry(model, EngineKind.LLAMA_CPP, model.length(), sibling)
            }
        }

        // LiteRT-LM packages.
        val litertRoot = ForgeFactory.engineDir(root, EngineKind.LITERT_LM)
        litertRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".litertlm", ignoreCase = true) }
            .forEach { addEntry(it, EngineKind.LITERT_LM, it.length()) }

        // MNN folders: deepest directory that carries llm_config.json.
        val mnnRoot = ForgeFactory.engineDir(root, EngineKind.MNN)
        fun scanMnn(dir: File) {
            if (!dir.isDirectory) return
            if (File(dir, ModelFormatDetector.MNN_CONFIG).isFile) {
                val size = runCatching {
                    dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                }.getOrDefault(0L)
                addEntry(dir, EngineKind.MNN, size)
                return
            }
            dir.listFiles()?.filter { it.isDirectory }?.forEach(::scanMnn)
        }
        scanMnn(mnnRoot)

        if (scanned.isEmpty()) return@withContext emptyList()
        synchronized(lock) {
            val internal = readRegistry()
            val byPath = internal.associateBy { it.path }
            val byRel = internal.mapNotNull { e -> e.relativePath?.let { it to e } }.toMap()
            val merged = internal.toMutableList()
            scanned.forEach { candidate ->
                val existingIndex = merged.indexOfFirst { it.path == candidate.path || (candidate.relativePath != null && it.relativePath == candidate.relativePath) }
                if (existingIndex >= 0) {
                    val existing = merged[existingIndex]
                    merged[existingIndex] = existing.copy(
                        family = existing.family.ifBlank { candidate.family },
                        quant = existing.quant.ifBlank { candidate.quant },
                        relativePath = existing.relativePath ?: candidate.relativePath,
                        mmprojPath = existing.mmprojPath ?: candidate.mmprojPath,
                        supportsVision = existing.supportsVision || candidate.supportsVision,
                        sizeBytes = if (existing.sizeBytes > 0) existing.sizeBytes else candidate.sizeBytes,
                    )
                } else {
                    val unique = if (merged.any { it.id == candidate.id }) {
                        candidate.copy(id = uniqueId(candidate.id, merged))
                    } else {
                        candidate
                    }
                    merged += unique
                }
            }
            saveRegistry(merged)
        }
        scanned.distinctBy { it.path }
    }

    private fun upsert(entry: LocalModelEntry) {
        synchronized(lock) {
            val entries = readRegistry().filter { it.id != entry.id } + entry
            saveRegistry(entries)
            val root = forgeRoot(context)
            val hasDirectForgePath = entry.relativePath != null ||
                runCatching { entry.path.startsWith(root.canonicalPath + File.separator) }.getOrDefault(false)
            if (hasDirectForgePath && entry.source != "external") {
                runCatching {
                    ForgeFactory.recordFor(entry, root)?.let { record ->
                        ForgeFactory.upsertRegistry(ForgeFactory.registryFile(root), record)
                    }
                }
            }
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

    private fun uniqueId(base: String): String = uniqueId(base, readRegistry())

    private fun uniqueId(base: String, entries: List<LocalModelEntry>): String {
        val existing = entries.map { it.id }.toSet()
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

        fun externalRootPath(context: Context): String {
            val external = runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull()
            return external?.takeIf { it.isNotBlank() } ?: "/storage/emulated/0"
        }

        fun forgeRoot(context: Context): File =
            ForgeFactory.rootDir(File(externalRootPath(context)))

        /** Android 11+ requires All Files Access to read/write the shared AKN ForgeFactory folder. */
        fun hasStoragePermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            }
            return runCatching {
                context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED ||
                    context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }

        fun storagePermissionIntent(context: Context): Intent? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    )
                }.getOrElse {
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                }
            } else {
                null
            }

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
                .sanitized()
        }

        /** Status with a liveness check: a dead service never looks loaded/loading to the UI. */
        fun readStatus(context: Context): EngineStatus {
            val raw = readStatusRaw(context)
            if (raw.phase in setOf("loading", "loaded") && !isServiceAlive(context)) {
                return raw.copy(phase = "stopped", error = STOPPED_BY_ANDROID_MESSAGE).sanitized()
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
