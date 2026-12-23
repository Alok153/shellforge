package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * One entry in the shared external `AKN ForgeFactory/registry.json` file.
 *
 * The registry lives on shared external storage so models downloaded by ShellForge — or placed
 * there from a PC / file manager — are visible without copying multi-GB weights into app-private
 * storage. The field names are part of the cross-app contract.
 */
data class ForgeFactoryRecord(
    val id: String,
    val engine: String,
    val family: String = "",
    val size: String = "",
    val variant: String = "",
    val quant: String = "",
    val relativePath: String,
    val sizeBytes: Long = 0L,
    val mmprojPath: String? = null,
    val addedAt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("engine", engine)
        .put("family", family)
        .put("size", size)
        .put("variant", variant)
        .put("quant", quant)
        .put("relativePath", relativePath)
        .put("sizeBytes", sizeBytes)
        .put("mmprojPath", mmprojPath ?: JSONObject.NULL)
        .put("addedAt", addedAt)

    companion object {
        fun fromJson(json: JSONObject): ForgeFactoryRecord? {
            val relative = json.optString("relativePath").trim()
            if (relative.isBlank()) return null
            val id = json.optString("id").trim()
                .ifBlank { sanitizeId(relative) }
            return ForgeFactoryRecord(
                id = id,
                engine = json.optString("engine").trim().ifBlank { EngineKind.LLAMA_CPP.name },
                family = json.optString("family").trim(),
                size = json.optString("size").trim(),
                variant = json.optString("variant").trim(),
                quant = json.optString("quant").trim(),
                relativePath = relative.replace('\\', '/').trimStart('/'),
                sizeBytes = json.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                mmprojPath = json.optStringOrNull("mmprojPath"),
                addedAt = json.optLong("addedAt", 0L),
            )
        }

        private fun sanitizeId(raw: String): String {
            val cleaned = raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-', '.', '_')
            return "ff-" + cleaned.ifBlank { "model" }.take(52)
        }
    }
}

/**
 * Pure layout/serialization helpers for the shared `AKN ForgeFactory` external model directory:
 *
 * ```
 * /storage/emulated/0/AKN ForgeFactory/
 *   gguf/
 *   litertlm/
 *   mnn/
 *   registry.json
 * ```
 */
object ForgeFactory {
    const val ROOT_NAME = "AKN ForgeFactory"
    const val REGISTRY_NAME = "registry.json"
    const val GGUF_DIR = "gguf"
    const val LITERT_DIR = "litertlm"
    const val MNN_DIR = "mnn"

    fun rootDir(externalStorageRoot: File): File = File(externalStorageRoot, ROOT_NAME)

    fun engineFolder(engine: EngineKind): String = when (engine) {
        EngineKind.LLAMA_CPP -> GGUF_DIR
        EngineKind.LITERT_LM -> LITERT_DIR
        EngineKind.MNN -> MNN_DIR
    }

    fun engineDir(root: File, engine: EngineKind): File = File(root, engineFolder(engine))

    fun registryFile(root: File): File = File(root, REGISTRY_NAME)

    fun ensureLayout(root: File) {
        root.mkdirs()
        EngineKind.entries.forEach { File(root, engineFolder(it)).mkdirs() }
    }

    /** POSIX-style path relative to the ForgeFactory root, or null when [file] is outside it. */
    fun relativePath(root: File, file: File): String? {
        val rootCanonical = runCatching { root.canonicalFile }.getOrDefault(root.absoluteFile)
        val fileCanonical = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
        val prefix = rootCanonical.path + File.separator
        if (!fileCanonical.path.startsWith(prefix)) return null
        return fileCanonical.path.removePrefix(prefix).replace(File.separatorChar, '/')
    }

    fun resolveRelative(root: File, relativePath: String): File? {
        if (!isSafeRelativePath(relativePath)) return null
        val candidate = File(root, relativePath.replace('/', File.separatorChar))
        val rootCanonical = runCatching { root.canonicalFile }.getOrDefault(root.absoluteFile)
        val candidateCanonical = runCatching { candidate.canonicalFile }.getOrDefault(candidate.absoluteFile)
        if (!candidateCanonical.path.startsWith(rootCanonical.path + File.separator)) return null
        return candidate
    }

    fun isSafeRelativePath(path: String): Boolean {
        val clean = path.replace('\\', '/').trim()
        if (clean.isBlank() || clean.startsWith('/')) return false
        return clean.split('/').none { it.isBlank() || it == "." || it == ".." }
    }

    fun quantForVariant(variant: LocalModelVariant): String {
        val directLabel = variant.label.trim()
        val fileText = variant.files.joinToString(" ") { it.relativePath }
        val match = Regex(
            """(?i)(?:UD[-_])?(?:IQ\d(?:_[A-Z0-9]{1,5})*|Q\d(?:_[A-Z0-9]{1,5})*|MXFP4|BF16|F16|F32|INT[48]|FP[48])""",
        ).find("$directLabel $fileText")
        if (match != null) return match.value.uppercase(Locale.US)
        if (directLabel.isNotBlank()) return directLabel.take(24)
        return "default"
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.0f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun recordFor(entry: LocalModelEntry, root: File): ForgeFactoryRecord? {
        val rel = entry.relativePath?.takeIf { isSafeRelativePath(it) }
            ?: relativePath(root, File(entry.path))
            ?: return null
        val mmprojRel = entry.mmprojPath
            ?.takeIf { it.isNotBlank() && it != "builtin" }
            ?.let { relativePath(root, File(it)) }
        return ForgeFactoryRecord(
            id = entry.id,
            engine = entry.engine.name,
            family = entry.family,
            size = formatSize(entry.sizeBytes),
            variant = entry.variantLabel,
            quant = entry.quant,
            relativePath = rel,
            sizeBytes = entry.sizeBytes,
            mmprojPath = mmprojRel,
            addedAt = entry.addedAt,
        )
    }

    fun readRegistry(file: File): List<ForgeFactoryRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val text = file.readText()
            val array = when {
                text.trimStart().startsWith("[") -> JSONArray(text)
                else -> JSONObject(text).optJSONArray("models") ?: JSONArray()
            }
            val out = ArrayList<ForgeFactoryRecord>(array.length())
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { obj ->
                    ForgeFactoryRecord.fromJson(obj)?.let { out += it }
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    fun writeRegistry(file: File, records: List<ForgeFactoryRecord>) {
        val array = JSONArray()
        records.forEach { array.put(it.toJson()) }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(array.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(array.toString(2))
            tmp.delete()
        }
    }

    fun upsertRegistry(file: File, record: ForgeFactoryRecord): List<ForgeFactoryRecord> {
        val existing = readRegistry(file)
        val merged = existing.filter {
            it.relativePath != record.relativePath && it.id != record.id
        } + record
        writeRegistry(file, merged)
        return merged
    }

    fun removeRegistry(file: File, relativePath: String?, id: String?): List<ForgeFactoryRecord> {
        val existing = readRegistry(file)
        val merged = existing.filter { record ->
            val pathMatch = relativePath != null && record.relativePath == relativePath
            val idMatch = id != null && record.id == id
            !pathMatch && !idMatch
        }
        if (merged.size != existing.size) writeRegistry(file, merged)
        return merged
    }
}

/**
 * Pure helper that recovers a direct POSIX path from Android SAF/external-storage URI strings.
 * Returns null when the document is backed by a provider with no directly readable file path.
 */
object SafPathResolver {
    fun directPathFromUriString(uri: String, externalStorageRoot: String): String? {
        if (uri.isBlank()) return null
        if (uri.startsWith("file://")) {
            return runCatching { java.net.URI(uri).path }.getOrNull()?.takeIf { it.startsWith("/") }
        }
        val decoded = runCatching { java.net.URLDecoder.decode(uri, "UTF-8") }.getOrDefault(uri)
        val afterScheme = decoded.substringAfter("://", "")
        val authority = afterScheme.substringBefore('/').substringBefore('?')
        if (authority != "com.android.externalstorage.documents") return null
        val marker = "/document/"
        val index = decoded.indexOf(marker)
        if (index < 0) return null
        val docId = decoded.substring(index + marker.length).substringBefore('?').trim('/')
        if (docId.isBlank()) return null
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val relative = docId.substring(colon + 1)
        if (volume.isBlank() || relative.isBlank() ||
            relative.split('/').any { it.isBlank() || it == "." || it == ".." }
        ) {
            return null
        }
        val base = when (volume.lowercase(Locale.US)) {
            "primary", "emulated" -> externalStorageRoot.trimEnd('/')
            else -> "/storage/$volume"
        }
        return "$base/${relative.trimStart('/')}"
    }
}
