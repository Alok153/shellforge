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

data class ForgeModelMatch(
    val card: LocalModelCatalogEntry,
    val variant: LocalModelVariant,
    val score: Int,
)

/**
 * Pure matching between files under `AKN ForgeFactory/{gguf,litertlm,mnn}` (plus optional
 * registry record metadata) and curated + live Hugging Face cards. Matching order:
 *   1. exact card/variant ID (folder name, file base or registry id),
 *   2. normalized filename against any card variant file / note basename,
 *   3. `(engine + normalized family + size + quant)`.
 */
object ForgeModelMatcher {
    private val sizeRegex = Regex("""(?i)(\d+(?:\.\d+)?)\s*B(?:[\s-]+A\d+(?:\.\d+)?\s*B)?\b""")
    private val quantRegex = Regex(
        """(?i)(?:UD[-_])?(?:IQ\d(?:_[A-Z0-9]+)*|Q\d(?:_[A-Z0-9]+)+|Q\d|F16|BF16|F32|INT[48])""",
    )

    fun normalize(value: String): String =
        value.lowercase(java.util.Locale.US).replace(Regex("[^a-z0-9]+"), "")

    fun normalizeFamily(value: String): String = normalize(value)

    fun normalizeSize(value: String?): String? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val match = sizeRegex.find(raw) ?: return null
        return normalize(match.groupValues[1] + "b")
    }

    fun normalizeQuant(value: String?): String? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val match = quantRegex.find(raw) ?: return null
        return match.value
            .uppercase(java.util.Locale.US)
            .replace(Regex("^UD[-_]+"), "")
            .replace(Regex("[^A-Z0-9]+"), "")
            .takeIf { it.isNotBlank() }
    }

    fun fileNameKey(pathOrName: String?): String {
        if (pathOrName.isNullOrBlank()) return ""
        val base = pathOrName.replace('\\', '/').substringAfterLast('/')
        val noExt = base.substringBeforeLast('.')
        return normalize(noExt.ifBlank { base })
    }

    fun parseQuant(value: String?): String? = normalizeQuant(value)

    fun parseSize(value: String?): String? = normalizeSize(value)

    fun inferFamily(value: String?): String? {
        val raw = value?.replace('\\', '/')?.substringAfterLast('/')?.substringBeforeLast('.')?.trim().orEmpty()
        if (raw.isBlank()) return null
        val match = sizeRegex.find(raw) ?: return null
        val prefix = raw.substring(0, match.range.first)
            .replace(Regex("""[-_.\s]+$"""), "")
            .substringAfterLast('/')
        return prefix.takeIf { it.isNotBlank() }?.let(::normalize)
    }

    private fun variantFileKeys(variant: LocalModelVariant): Set<String> = buildSet {
        variant.files.forEach { file ->
            fileNameKey(file.relativePath).takeIf { it.isNotBlank() }?.let { add(it) }
        }
        fileNameKey(variant.note).takeIf { it.isNotBlank() }?.let { add(it) }
    }

    fun match(
        engine: EngineKind,
        fileName: String,
        relativePath: String,
        record: ForgeFactoryRecord? = null,
        catalog: List<LocalModelCatalogEntry> = LocalModelsCatalog.models,
    ): ForgeModelMatch? {
        if (catalog.isEmpty()) return null
        val fileKeys = listOf(fileNameKey(fileName), fileNameKey(relativePath)).filter { it.isNotBlank() }
        val relativeNormalized = relativePath.replace('\\', '/').trim('/')
        val parentFolder = relativeNormalized.split('/').dropLast(1).lastOrNull().orEmpty()
        val recordId = record?.id?.trim().orEmpty()
        val normRecordId = normalize(recordId)
        val folderKey = normalize(parentFolder)
        val sizeKeys = listOfNotNull(record?.size, fileName, parentFolder, relativePath)
            .mapNotNull(::parseSize)
            .toSet()
        val quantKeys = listOfNotNull(
            record?.quant,
            record?.variant,
            record?.id,
            fileName,
            relativePath,
        ).mapNotNull(::parseQuant).toSet()
        val familyCandidates = listOfNotNull(
            record?.family?.takeIf { it.isNotBlank() },
            inferFamily(fileName),
            inferFamily(parentFolder),
            inferFamily(relativePath),
        ).map(::normalizeFamily).filter { it.isNotBlank() }.toSet()

        fun variantForCard(card: LocalModelCatalogEntry): LocalModelVariant? {
            val idMatch = card.variants.firstOrNull { v ->
                val normalizedIds = setOf(
                    normalize("${card.id}-${v.id}"),
                    normalize("${card.id}-${v.label}"),
                    normalize("${card.id}_${v.id}"),
                    normalize("${card.id}_${v.label}"),
                )
                (normRecordId.isNotBlank() && normRecordId in normalizedIds) ||
                    (record?.variant?.takeIf { it.isNotBlank() }?.let { rv ->
                        normalize(rv) == normalize(v.id) || normalize(rv) == normalize(v.label)
                    } == true)
            }
            val fileMatch = card.variants.firstOrNull { v ->
                fileKeys.any { key -> key in variantFileKeys(v) }
            }
            val quantMatch = card.variants.firstOrNull { v ->
                val variantQuant = parseQuant(ForgeFactory.quantForVariant(v))
                variantQuant != null && variantQuant in quantKeys
            }
            return idMatch ?: fileMatch ?: quantMatch ?: card.variants.firstOrNull()
        }

        var best: ForgeModelMatch? = null
        fun consider(card: LocalModelCatalogEntry, variant: LocalModelVariant, score: Int) {
            if (best == null || score > best!!.score) {
                best = ForgeModelMatch(card, variant, score)
            }
        }

        catalog.forEach { card ->
            if (card.engine != engine || card.variants.isEmpty()) return@forEach
            val cardId = card.id.trim()
            val normCardId = normalize(cardId)

            // 1. Exact variant ID such as "qwen3.5-4b-gguf-q4_k_m".
            val variantIdMatch = card.variants.firstOrNull { v ->
                normRecordId.isNotBlank() && (
                    normRecordId == normalize("${card.id}-${v.id}") ||
                        normRecordId == normalize("${card.id}-${v.label}") ||
                        normRecordId == normalize("${card.id}_${v.id}") ||
                        normRecordId == normalize("${card.id}_${v.label}")
                    )
            }
            if (variantIdMatch != null) {
                consider(card, variantIdMatch, 1100)
                return@forEach
            }

            // 2. Exact card ID in registry, file base or containing folder.
            val cardExact = (normRecordId.isNotBlank() && normRecordId == normCardId) ||
                (normCardId.isNotBlank() && (fileKeys.any { it == normCardId } || folderKey == normCardId))
            if (cardExact) {
                variantForCard(card)?.let { consider(card, it, 1000) }
                return@forEach
            }

            val cardFamily = normalizeFamily(card.family)
            val cardSize = normalizeSize(ModelFamilyGrouping.sizeLabel(card))
            card.variants.forEach { variant ->
                val variantKeys = variantFileKeys(variant)
                val filenameMatch = fileKeys.any { it.isNotBlank() && it in variantKeys }
                if (filenameMatch) {
                    val sizeBonus = if (record?.sizeBytes?.let { it > 0L } == true) 10 else 0
                    consider(card, variant, 800 + sizeBonus)
                    return@forEach
                }
                val variantQuant = parseQuant(ForgeFactory.quantForVariant(variant))
                val quantMatches = variantQuant != null && variantQuant in quantKeys
                val familyMatches = cardFamily.isNotBlank() && cardFamily in familyCandidates
                val sizeMatches = cardSize != null && cardSize in sizeKeys
                if (quantMatches && familyMatches && sizeMatches) {
                    consider(card, variant, 500)
                }
            }
        }
        return best
    }
}

/**
 * Pure filesystem scan for the shared `AKN ForgeFactory` directory. Returns ready-to-use
 * [LocalModelEntry] rows (source = "external") for every model file/folder, auto-links sibling
 * `mmproj*.gguf` projectors (never lists projectors as models), and matches curated + live
 * catalog cards by ID, normalized filename or engine/family/size/quant. Also includes existing
 * `registry.json` records whose files exist outside the standard engine folders.
 */
fun scanForgeFactoryModels(
    root: File,
    records: List<ForgeFactoryRecord> = emptyList(),
    catalog: List<LocalModelCatalogEntry> = LocalModelsCatalog.models,
): List<LocalModelEntry> {
    if (!root.isDirectory) return emptyList()
    val recordByRelative = records.associateBy { it.relativePath.trim('/') }
    val out = ArrayList<LocalModelEntry>()

    fun recordFor(relative: String, isDirectory: Boolean): ForgeFactoryRecord? {
        recordByRelative[relative]?.let { return it }
        if (isDirectory) {
            return records.firstOrNull {
                val path = it.relativePath.trim('/')
                path == relative || path.startsWith("$relative/")
            }
        }
        return null
    }

    fun resolveRecordMmproj(root: File, record: ForgeFactoryRecord?): File? {
        val raw = record?.mmprojPath?.trim().orEmpty()
        if (raw.isBlank()) return null
        val resolved = if (raw.startsWith('/')) {
            File(raw)
        } else {
            ForgeFactory.resolveRelative(root, raw)
        }
        return resolved?.takeIf { it.isFile }
    }

    fun addEntry(file: File, engine: EngineKind, sizeBytes: Long, mmproj: File?, record: ForgeFactoryRecord?) {
        val relative = ForgeFactory.relativePath(root, file)
            ?: record?.relativePath?.takeIf { ForgeFactory.isSafeRelativePath(it) }
            ?: return
        val effectiveMmproj = mmproj ?: if (engine == EngineKind.LLAMA_CPP) {
            resolveRecordMmproj(root, record)
        } else {
            null
        }
        val match = ForgeModelMatcher.match(
            engine = engine,
            fileName = file.name,
            relativePath = relative,
            record = record,
            catalog = catalog,
        )
        val matchedCard = match?.card
        val matchedVariant = match?.variant
        val baseName = if (file.isDirectory) file.name else file.nameWithoutExtension
        val id = record?.id?.takeIf { it.isNotBlank() }
            ?: if (matchedCard != null && matchedVariant != null) {
                "${matchedCard.id}-${matchedVariant.id}"
            } else {
                "ext-" + LocalModelStore.sanitize(relative).take(48)
            }
        val quant = when {
            matchedVariant != null -> ForgeFactory.quantForVariant(matchedVariant)
            record?.quant?.isNotBlank() == true -> record!!.quant!!
            engine == EngineKind.MNN -> "int4"
            else -> ForgeModelMatcher.parseQuant(file.name)
                ?: ForgeModelMatcher.parseQuant(relative)
                ?: "default"
        }
        val family = matchedCard?.family?.takeIf { it.isNotBlank() }
            ?: record?.family?.takeIf { it.isNotBlank() }
            ?: ForgeModelMatcher.inferFamily(file.name)
            ?: ForgeModelMatcher.inferFamily(relative)
            ?: ""
        val name = when {
            matchedCard != null && matchedVariant != null ->
                ModelFamilyGrouping.composeModelTitle(
                    matchedCard.name,
                    matchedCard.family,
                    matchedVariant.label,
                )
            record?.variant?.isNotBlank() == true ->
                ModelFamilyGrouping.composeModelTitle(baseName, family, record!!.variant)
            else -> ModelFamilyGrouping.dedupeTitle(baseName, family)
        }
        val variantLabel = matchedVariant?.label
            ?: record?.variant?.takeIf { it.isNotBlank() }
            ?: ""
        out += LocalModelEntry(
            id = id,
            name = name,
            engine = engine,
            path = file.absolutePath,
            sizeBytes = sizeBytes,
            source = "external",
            curatedId = matchedCard?.id,
            variantId = matchedVariant?.id,
            variantLabel = variantLabel,
            mmprojPath = effectiveMmproj?.absolutePath,
            supportsVision = engine == EngineKind.LITERT_LM || effectiveMmproj != null,
            defaultBackend = if (engine == EngineKind.LITERT_LM) {
                matchedCard?.defaultBackend ?: BackendPreference.AUTO
            } else {
                BackendPreference.CPU
            },
            defaultContext = matchedCard?.defaultContext ?: 4096,
            addedAt = record?.addedAt?.takeIf { it > 0L } ?: file.lastModified(),
            family = family,
            quant = quant,
            relativePath = relative,
        )
    }

    // GGUF files: group by folder, attach sibling mmproj*.gguf, skip projectors as standalone.
    val ggufRoot = ForgeFactory.engineDir(root, EngineKind.LLAMA_CPP)
    val ggufFiles = if (ggufRoot.isDirectory) {
        ggufRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            .sortedBy { it.absolutePath }
            .toList()
    } else {
        emptyList()
    }
    ggufFiles.groupBy { it.parentFile?.absolutePath.orEmpty() }.values.forEach { files ->
        val projectors = files.filter { it.name.contains("mmproj", ignoreCase = true) }
        files.filterNot { it.name.contains("mmproj", ignoreCase = true) }.forEach { model ->
            val sibling = projectors.firstOrNull { it.parentFile == model.parentFile }
            val rel = ForgeFactory.relativePath(root, model)
            addEntry(
                file = model,
                engine = EngineKind.LLAMA_CPP,
                sizeBytes = model.length(),
                mmproj = sibling,
                record = rel?.let { recordFor(it, false) },
            )
        }
    }

    // LiteRT-LM packages anywhere under litertlm/.
    val litertRoot = ForgeFactory.engineDir(root, EngineKind.LITERT_LM)
    if (litertRoot.isDirectory) {
        litertRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".litertlm", ignoreCase = true) }
            .sortedBy { it.absolutePath }
            .forEach { file ->
                val rel = ForgeFactory.relativePath(root, file)
                addEntry(
                    file = file,
                    engine = EngineKind.LITERT_LM,
                    sizeBytes = file.length(),
                    mmproj = null,
                    record = rel?.let { recordFor(it, false) },
                )
            }
    }

    // MNN folders: first directory carrying llm_config.json (skip nested subfolders).
    val mnnRoot = ForgeFactory.engineDir(root, EngineKind.MNN)
    fun scanMnn(dir: File) {
        if (!dir.isDirectory) return
        if (File(dir, ModelFormatDetector.MNN_CONFIG).isFile) {
            val size = runCatching {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }.getOrDefault(0L)
            val rel = ForgeFactory.relativePath(root, dir)
            addEntry(
                file = dir,
                engine = EngineKind.MNN,
                sizeBytes = size,
                mmproj = null,
                record = rel?.let { recordFor(it, true) },
            )
            return
        }
        dir.listFiles()?.sortedBy { it.name }?.filter { it.isDirectory }?.forEach(::scanMnn)
    }
    scanMnn(mnnRoot)

    // Registry records pointing at model files outside the three engine folders.
    records.forEach { record ->
        val file = ForgeFactory.resolveRelative(root, record.relativePath) ?: return@forEach
        if (!file.exists()) return@forEach
        if (file.name.contains("mmproj", ignoreCase = true)) return@forEach
        val already = out.any {
            runCatching { File(it.path).canonicalPath == file.canonicalPath }.getOrDefault(false)
        }
        if (already) return@forEach
        val engine = EngineKind.fromKey(record.engine) ?: when {
            file.isDirectory && File(file, ModelFormatDetector.MNN_CONFIG).isFile -> EngineKind.MNN
            file.name.endsWith(".litertlm", ignoreCase = true) -> EngineKind.LITERT_LM
            else -> EngineKind.LLAMA_CPP
        }
        if (engine == EngineKind.MNN &&
            !(file.isDirectory && File(file, ModelFormatDetector.MNN_CONFIG).isFile)
        ) {
            return@forEach
        }
        val size = if (file.isDirectory) {
            runCatching { file.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)
        } else {
            file.length()
        }
        val sibling = if (engine == EngineKind.LLAMA_CPP) {
            file.parentFile?.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) &&
                    it.name.contains("mmproj", ignoreCase = true)
                }
                ?.minByOrNull { it.name }
        } else {
            null
        }
        addEntry(file, engine, size, sibling, record)
    }

    return out.distinctBy { runCatching { File(it.path).canonicalPath }.getOrDefault(it.path) }
        .sortedBy { it.relativePath ?: it.name }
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
