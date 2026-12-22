package com.termfold.app.llm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** One Model repo entry from Hugging Face's model list API. */
data class HfRepoSummary(
    val id: String,
    val tags: List<String> = emptyList(),
    val pipelineTag: String = "",
    val siblings: List<String> = emptyList(),
)

/** One sibling file from `GET /api/models/{repo}?blobs=true`. */
data class HfRepoFile(val path: String, val sizeBytes: Long)

/** A Hugging Face model detail response with blob sizes. */
data class HfRepoDetail(
    val id: String,
    val tags: List<String> = emptyList(),
    val pipelineTag: String = "",
    val license: String = "",
    val files: List<HfRepoFile> = emptyList(),
)

/** Persisted live-sync result. */
data class HfCatalogCache(
    val entries: List<LocalModelCatalogEntry> = emptyList(),
    val updatedAt: Long = 0L,
)

/**
 * Live Hugging Face catalog for the Local Models download tab.
 *
 * Only two authors are queried: `taobao-mnn` for MNN folders containing `llm_config.json` and
 * `litert-community` for repositories shipping `.litertlm` files. Every parser/filter is pure and
 * covered by JVM tests; [sync] only does the HTTP calls and delegates to those functions.
 *
 * Media-generation, speech/ASR/TTS, embedding/reranker and classifier repositories are excluded.
 * `.task` and `.tflite` files are never included, even when a repository ships them next to a
 * supported file.
 */
object HuggingFaceCatalog {
    const val AUTHOR_MNN = "taobao-mnn"
    const val AUTHOR_LITERT = "litert-community"
    const val CACHE_FILE = "local_llm/hf_catalog_cache.json"

    private const val LIST_BASE = "https://huggingface.co/api/models"
    private const val DETAIL_BASE = "https://huggingface.co/api/models"
    private const val FETCH_CONCURRENCY = 6

    fun listUrl(author: String): String =
        "$LIST_BASE?author=$author&limit=100&expand[]=siblings&expand[]=tags"

    fun detailUrl(repo: String): String = "$DETAIL_BASE/$repo?blobs=true"

    fun resolveUrl(repo: String, path: String): String {
        val encoded = path.split('/').joinToString("/") { segment ->
            java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
        return "https://huggingface.co/$repo/resolve/main/$encoded"
    }

    fun cacheFile(context: Context): File = File(context.filesDir, CACHE_FILE)

    // ---- Pure parsers ----------------------------------------------------------------

    fun parseList(json: String): List<HfRepoSummary> {
        val array = JSONArray(json)
        val out = ArrayList<HfRepoSummary>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { obj.optString("modelId") }.trim()
            if (id.isBlank() || '/' !in id) continue
            val tags = obj.optJSONArray("tags").stringList()
            val siblings = obj.optJSONArray("siblings").objectList().mapNotNull { sibling ->
                sibling.optString("rfilename").ifBlank { sibling.optString("path") }.takeIf { it.isNotBlank() }
            }
            out += HfRepoSummary(
                id = id,
                tags = tags,
                pipelineTag = obj.optString("pipeline_tag").trim(),
                siblings = siblings,
            )
        }
        return out
    }

    fun parseDetail(json: String): HfRepoDetail {
        val obj = JSONObject(json)
        val tags = obj.optJSONArray("tags").stringList()
        val files = obj.optJSONArray("siblings").objectList().mapNotNull { sibling ->
            val path = sibling.optString("rfilename").ifBlank { sibling.optString("path") }.trim()
            if (path.isBlank()) return@mapNotNull null
            val size = when {
                sibling.has("size") && !sibling.isNull("size") -> sibling.optLong("size", 0L)
                sibling.optJSONObject("lfs") != null -> sibling.optJSONObject("lfs")?.optLong("size", 0L) ?: 0L
                else -> 0L
            }
            HfRepoFile(path, size)
        }
        val explicitLicense = obj.optString("license").trim()
        val tagLicense = tags.firstOrNull { it.startsWith("license:", ignoreCase = true) }
            ?.substringAfter(':')?.trim().orEmpty()
        return HfRepoDetail(
            id = obj.optString("id").ifBlank { obj.optString("modelId") }.trim(),
            tags = tags,
            pipelineTag = obj.optString("pipeline_tag").trim(),
            license = explicitLicense.ifBlank { tagLicense },
            files = files,
        )
    }

    /**
     * List-level candidate filter. It uses the repository name/tags and optional sibling names
     * returned by `expand[]=siblings` so sync only requests `?blobs=true` for plausible repos.
     */
    fun isCandidate(author: String, summary: HfRepoSummary): Boolean {
        if (!summary.id.startsWith("$author/")) return false
        if (!isAllowedTextRepo(summary.id, summary.tags, summary.pipelineTag)) return false
        if (summary.siblings.isEmpty()) return true
        return when (author) {
            AUTHOR_LITERT -> summary.siblings.any { it.lowercase(Locale.US).endsWith(".litertlm") }
            AUTHOR_MNN -> summary.siblings.any {
                it.substringAfterLast('/').equals(ModelFormatDetector.MNN_CONFIG, ignoreCase = true)
            }
            else -> false
        }
    }

    /** Builds one catalog card from a detail response, or null when the repo is unsupported. */
    fun entryFor(author: String, detail: HfRepoDetail): LocalModelCatalogEntry? {
        if (detail.id.isBlank() || !detail.id.startsWith("$author/")) return null
        if (!isAllowedTextRepo(detail.id, detail.tags, detail.pipelineTag)) return null
        return when (author) {
            AUTHOR_LITERT -> buildLitertEntry(detail)
            AUTHOR_MNN -> buildMnnEntry(detail)
            else -> null
        }
    }

    // ---- Filtering -------------------------------------------------------------------

    private val blockedPipelines = setOf(
        "automatic-speech-recognition",
        "text-to-speech",
        "text-to-audio",
        "audio-to-audio",
        "audio-classification",
        "text-to-image",
        "image-to-image",
        "image-to-video",
        "text-to-video",
        "video-to-video",
        "image-classification",
        "image-segmentation",
        "object-detection",
        "depth-estimation",
        "image-feature-extraction",
        "sentence-similarity",
        "feature-extraction",
        "zero-shot-image-classification",
        "zero-shot-audio-classification",
        "text-classification",
        "token-classification",
        "reranking",
    )

    private val blockedTags = setOf(
        "text-to-speech",
        "automatic-speech-recognition",
        "text-to-audio",
        "audio-classification",
        "text-to-image",
        "image-to-image",
        "image-to-video",
        "text-to-video",
        "image-classification",
        "image-segmentation",
        "object-detection",
        "image-feature-extraction",
        "sentence-similarity",
        "feature-extraction",
        "whisper",
        "tts",
        "asr",
        "speech",
        "audio",
        "music",
        "voice",
        "diffusion",
        "embedding",
        "reranker",
        "reranking",
        "classification",
        "segmentation",
        "detection",
    )

    /** Substrings in the repository name/tags that mean media or non-chat infrastructure. */
    private val excludedKeywords = listOf(
        "whisper", "speech", "tts", "asr", "audio", "music", "voice", "sound", "vocoder",
        "wav2vec", "stable-diffusion", "diffusion", "flux", "sdxl", "controlnet", "vae",
        "text-to-image", "image-to-image", "image-gen", "imagegen", "text-to-video",
        "image-to-video", "video-gen", "video-generation", "video", "sora", "transcrib",
        "embedding", "embed-", "rerank", "bge-", "gte_", "sentence-transformers", "clip",
        "segmentation", "object-detection", "classification", "depth-estimation", "pose",
        "ocr", "omni",
    )

    fun isAllowedTextRepo(id: String, tags: List<String>, pipelineTag: String): Boolean {
        val name = id.substringAfter('/').lowercase(Locale.US)
        val tagText = tags.joinToString(" ").lowercase(Locale.US)
        val haystack = "$name $tagText"
        if (excludedKeywords.any { haystack.contains(it) }) return false
        val pipeline = pipelineTag.lowercase(Locale.US)
        if (pipeline.isNotBlank() && pipeline in blockedPipelines) return false
        if (tags.any { it.lowercase(Locale.US) in blockedTags }) return false
        return true
    }

    // ---- Entry builders --------------------------------------------------------------

    private fun buildLitertEntry(detail: HfRepoDetail): LocalModelCatalogEntry? {
        val files = detail.files
            .filter { file ->
                val lower = file.path.lowercase(Locale.US)
                lower.endsWith(".litertlm") &&
                    !lower.endsWith(".task") &&
                    file.sizeBytes > 0L &&
                    safeRelativePath(file.path)
            }
            .sortedBy { it.path.lowercase(Locale.US) }
        if (files.isEmpty()) return null

        val repoName = detail.id.substringAfter('/')
        val supportsVision = detectVision(detail.id, detail.tags, detail.pipelineTag)
        val variants = files.mapIndexed { index, file ->
            val stem = file.path.substringAfterLast('/').removeSuffix(".litertlm").removeSuffix(".LITERTLM")
            val label = litertVariantLabel(stem, index, files.size)
            LocalModelVariant(
                id = "v$index",
                label = label,
                files = listOf(
                    CatalogFile(
                        relativePath = file.path,
                        url = resolveUrl(detail.id, file.path),
                        sizeBytes = file.sizeBytes,
                    ),
                ),
                note = file.path,
            )
        }
        val hash = shortHash(detail.id)
        return LocalModelCatalogEntry(
            id = "hf-litert-$hash",
            name = prettyRepoName(repoName),
            family = "Hugging Face · LiteRT-LM",
            engine = EngineKind.LITERT_LM,
            summary = "Live Hugging Face LiteRT-LM package from ${detail.id.substringBefore('/')} (.litertlm only).",
            variants = variants,
            supportsVision = supportsVision,
            defaultContext = if (mentionsGemma4(repoName)) 16384 else 8192,
            maxContext = if (mentionsGemma4(repoName)) 16384 else 32768,
            defaultBackend = if (supportsVision) BackendPreference.AUTO else BackendPreference.CPU,
            license = detail.license.ifBlank { "See model card" },
            sourceUrl = "https://huggingface.co/${detail.id}",
            tags = buildList {
                add("LiteRT-LM")
                if (supportsVision) add("Vision")
                add("Hugging Face")
            },
        )
    }

    private fun buildMnnEntry(detail: HfRepoDetail): LocalModelCatalogEntry? {
        val files = detail.files
            .filter { file -> isMnnModelFile(file.path) && file.sizeBytes > 0L }
            .sortedBy { it.path.lowercase(Locale.US) }
        // Strip a common repository subfolder (one-folder uploads) so llm_config.json and the
        // weights land at the root of the dedicated model directory expected by MNN-LLM.
        val prefix = commonDirectoryPrefix(files.map { it.path })
        val normalized = files.map { file ->
            val rel = if (prefix.isNotEmpty() && file.path.startsWith(prefix)) {
                file.path.removePrefix(prefix)
            } else {
                file.path
            }
            file to rel
        }
        val hasConfig = normalized.any { (_, rel) ->
            rel.equals(ModelFormatDetector.MNN_CONFIG, ignoreCase = true)
        }
        val hasGraph = normalized.any { (_, rel) ->
            rel.substringAfterLast('/').equals("llm.mnn", ignoreCase = true)
        }
        if (!hasConfig || !hasGraph) return null

        val repoName = detail.id.substringAfter('/')
        val hash = shortHash(detail.id)
        return LocalModelCatalogEntry(
            id = "hf-mnn-$hash",
            name = prettyRepoName(repoName),
            family = "Hugging Face · MNN",
            engine = EngineKind.MNN,
            summary = "Live Hugging Face MNN-LLM folder from ${detail.id.substringBefore('/')} (llm_config.json + weights).",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN folder",
                    files = normalized.map { (file, rel) ->
                        CatalogFile(
                            relativePath = rel,
                            url = resolveUrl(detail.id, file.path),
                            sizeBytes = file.sizeBytes,
                        )
                    },
                    note = "${files.size} files · kept in one folder",
                ),
            ),
            supportsVision = false,
            defaultContext = 4096,
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = detail.license.ifBlank { "See model card" },
            sourceUrl = "https://huggingface.co/${detail.id}",
            tags = listOf("MNN", "Hugging Face"),
        )
    }

    private fun commonDirectoryPrefix(paths: List<String>): String {
        val dirs = paths.map { path ->
            val slash = path.lastIndexOf('/')
            if (slash <= 0) emptyList() else path.substring(0, slash).split('/')
        }
        if (dirs.isEmpty() || dirs.any { it.isEmpty() }) return ""
        var common = dirs.first().toMutableList()
        for (dir in dirs.drop(1)) {
            var i = 0
            while (i < common.size && i < dir.size && common[i] == dir[i]) i++
            common = common.subList(0, i).toMutableList()
            if (common.isEmpty()) return ""
        }
        return if (common.isEmpty()) "" else common.joinToString("/") + "/"
    }

    private fun isMnnModelFile(path: String): Boolean {
        if (!safeRelativePath(path)) return false
        val base = path.substringAfterLast('/')
        if (base.startsWith('.')) return false
        val lower = base.lowercase(Locale.US)
        if (lower.endsWith(".task") || lower.endsWith(".tflite") || lower.endsWith(".gguf")) return false
        if (lower.endsWith(".litertlm")) return false
        if (lower == "export_args.json" || lower == "refresh_metadata.json") return false
        if (lower.startsWith("readme") || lower.startsWith("license") || lower.startsWith("notice")) return false
        val ext = lower.substringAfterLast('.', "")
        return ext in setOf("json", "mnn", "weight", "bin", "txt", "mtok", "model", "vocab", "dat", "spm", "bpe")
    }

    private fun safeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith('/') || path.contains('\\')) return false
        val parts = path.split('/')
        return parts.none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun detectVision(id: String, tags: List<String>, pipelineTag: String): Boolean {
        val text = (id + " " + tags.joinToString(" ") + " " + pipelineTag).lowercase(Locale.US)
        if (pipelineTag.equals("image-text-to-text", ignoreCase = true)) return true
        return listOf(
            "vision", "-vl", "vl-", "gemma-3n", "gemma-4", "gemma4", "multimodal",
            "smolvlm", "fastvlm", "lfm2.5-vl", "image-text-to-text", "medgemma", "internvl",
        ).any { text.contains(it) }
    }

    private fun mentionsGemma4(name: String): Boolean =
        name.contains("gemma-4", ignoreCase = true) || name.contains("gemma4", ignoreCase = true)

    private fun prettyRepoName(repoName: String): String {
        val cleaned = repoName
            .removeSuffix("-MNN")
            .removeSuffix("-mnn")
            .removeSuffix("-litert-lm")
            .removeSuffix("-litertlm")
            .replace(Regex("[-_]+"), " ")
            .trim()
        return cleaned.ifBlank { repoName }.take(80)
    }

    private fun litertVariantLabel(stem: String, index: Int, total: Int): String {
        val lower = stem.lowercase(Locale.US)
        val qualifiers = linkedSetOf<String>()
        if ("web" in lower) qualifiers += "Web / CPU"
        if ("gpu" in lower) qualifiers += "GPU"
        if ("npu" in lower || "mediatek" in lower || "mt699" in lower || "qualcomm" in lower || "intel" in lower || "sm8" in lower) {
            qualifiers += "NPU"
        }
        if ("q8" in lower) qualifiers += "Q8"
        if ("q4" in lower) qualifiers += "Q4"
        if ("int4" in lower || "wi4" in lower) qualifiers += "int4"
        if ("int8" in lower || "wi8" in lower) qualifiers += "int8"
        if ("f32" in lower || "float32" in lower || "fp32" in lower) qualifiers += "F32"
        if ("mixed" in lower) qualifiers += "Mixed"
        val label = when {
            qualifiers.isNotEmpty() -> qualifiers.joinToString(" · ")
            total == 1 -> "LiteRT-LM package"
            else -> stem.take(28)
        }
        return if (total > 1) "$label #${index + 1}" else label
    }

    private fun shortHash(value: String): String {
        val h = value.hashCode()
        return Integer.toHexString(h).padStart(8, '0').takeLast(8)
    }

    // ---- Live sync -------------------------------------------------------------------

    /**
     * Fetches both author lists, filters candidates, fetches blob sizes only for candidates and
     * returns cards sorted by name. Failures in one repository are skipped; list fetch failures
     * propagate so the UI can report why Refresh failed.
     */
    suspend fun sync(
        fetch: suspend (String) -> String,
        onProgress: (Float) -> Unit = {},
    ): List<LocalModelCatalogEntry> = coroutineScope {
        val authors = listOf(AUTHOR_MNN, AUTHOR_LITERT)
        val candidates = ArrayList<Pair<String, HfRepoSummary>>()
        var listFailures = 0
        var lastListError: Throwable? = null
        for ((index, author) in authors.withIndex()) {
            val summaries = try {
                parseList(fetch(listUrl(author)))
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                listFailures++
                lastListError = t
                emptyList()
            }
            summaries.filter { isCandidate(author, it) }.forEach { candidates += author to it }
            onProgress(0.05f * (index + 1) / authors.size)
        }
        if (listFailures == authors.size && lastListError != null) {
            throw lastListError
        }
        if (candidates.isEmpty()) {
            onProgress(1f)
            return@coroutineScope emptyList()
        }
        val semaphore = Semaphore(FETCH_CONCURRENCY)
        val completed = AtomicInteger(0)
        val total = candidates.size
        val entries = candidates.map { (author, summary) ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val detail = runCatching {
                        val parsed = parseDetail(fetch(detailUrl(summary.id)))
                        if (parsed.id.isBlank()) parsed.copy(id = summary.id) else parsed
                    }.getOrNull()
                    val done = completed.incrementAndGet()
                    onProgress(0.05f + 0.95f * done / total)
                    if (detail == null) null else entryFor(author, detail)
                }
            }
        }.awaitAll().filterNotNull()
        entries.distinctBy { it.id }
            .sortedWith(compareBy<LocalModelCatalogEntry> { it.name.lowercase(Locale.US) }.thenBy { it.id })
    }

    /** Network sync from Hugging Face; writes the local cache on success. */
    suspend fun sync(
        context: Context,
        onProgress: (Float) -> Unit = {},
    ): List<LocalModelCatalogEntry> = withContext(Dispatchers.IO) {
        val entries = sync(fetch = { url -> fetchText(url) }, onProgress = onProgress)
        runCatching { saveCache(cacheFile(context), HfCatalogCache(entries, System.currentTimeMillis())) }
        entries
    }

    private fun fetchText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 35_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ShellForge/2.8.2 local-models")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code from Hugging Face")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    // ---- Local cache -----------------------------------------------------------------

    fun loadCache(file: File): HfCatalogCache {
        if (!file.isFile) return HfCatalogCache()
        return runCatching {
            val root = JSONObject(file.readText())
            val entries = root.optJSONArray("entries").objectList().mapNotNull { entryFromJson(it) }
            HfCatalogCache(entries, root.optLong("updatedAt", 0L))
        }.getOrDefault(HfCatalogCache())
    }

    fun saveCache(file: File, cache: HfCatalogCache) {
        val array = JSONArray()
        cache.entries.forEach { array.put(entryToJson(it)) }
        val root = JSONObject()
            .put("updatedAt", cache.updatedAt)
            .put("entries", array)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString())
            tmp.delete()
        }
    }

    private fun JSONArray?.stringList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val value = optString(i, "").trim()
            if (value.isNotEmpty()) out += value
        }
        return out
    }

    private fun JSONArray?.objectList(): List<JSONObject> {
        if (this == null) return emptyList()
        val out = ArrayList<JSONObject>(length())
        for (i in 0 until length()) optJSONObject(i)?.let { out += it }
        return out
    }

    private fun catalogFileToJson(file: CatalogFile): JSONObject = JSONObject()
        .put("relativePath", file.relativePath)
        .put("url", file.url)
        .put("sizeBytes", file.sizeBytes)

    private fun catalogFileFromJson(obj: JSONObject): CatalogFile? {
        val path = obj.optString("relativePath")
        val url = obj.optString("url")
        val size = obj.optLong("sizeBytes", 0L)
        if (path.isBlank() || !url.startsWith("https://") || size <= 0L) return null
        return CatalogFile(path, url, size)
    }

    private fun entryToJson(entry: LocalModelCatalogEntry): JSONObject = JSONObject()
        .put("id", entry.id)
        .put("name", entry.name)
        .put("family", entry.family)
        .put("engine", entry.engine.name)
        .put("summary", entry.summary)
        .put("supportsVision", entry.supportsVision)
        .put("defaultContext", entry.defaultContext)
        .put("maxContext", entry.maxContext)
        .put("defaultBackend", entry.defaultBackend.name)
        .put("license", entry.license)
        .put("sourceUrl", entry.sourceUrl)
        .put("tags", JSONArray(entry.tags))
        .put("variants", JSONArray().apply {
            entry.variants.forEach { variant ->
                val obj = JSONObject()
                    .put("id", variant.id)
                    .put("label", variant.label)
                    .put("note", variant.note)
                    .put("files", JSONArray().apply {
                        variant.files.forEach { put(catalogFileToJson(it)) }
                    })
                variant.mmprojFile?.let { obj.put("mmprojFile", catalogFileToJson(it)) }
                put(obj)
            }
        })

    private fun entryFromJson(obj: JSONObject): LocalModelCatalogEntry? = runCatching {
        val engine = EngineKind.fromKey(obj.optString("engine")) ?: return@runCatching null
        val variants = obj.optJSONArray("variants").objectList().mapNotNull { variantObj ->
            val files = variantObj.optJSONArray("files").objectList().mapNotNull { catalogFileFromJson(it) }
            if (files.isEmpty()) return@mapNotNull null
            val id = variantObj.optString("id").ifBlank { "v0" }
            val label = variantObj.optString("label").ifBlank { id }
            LocalModelVariant(
                id = id,
                label = label,
                files = files,
                mmprojFile = variantObj.optJSONObject("mmprojFile")?.let { catalogFileFromJson(it) },
                note = variantObj.optString("note"),
            )
        }
        if (variants.isEmpty()) return@runCatching null
        val tags = obj.optJSONArray("tags").stringList()
        LocalModelCatalogEntry(
            id = obj.optString("id"),
            name = obj.optString("name"),
            family = obj.optString("family"),
            engine = engine,
            summary = obj.optString("summary"),
            variants = variants,
            supportsVision = obj.optBoolean("supportsVision", false),
            defaultContext = obj.optInt("defaultContext", 8192),
            maxContext = obj.optInt("maxContext", 32768),
            defaultBackend = BackendPreference.fromKey(obj.optString("defaultBackend")),
            license = obj.optString("license").ifBlank { "See model card" },
            sourceUrl = obj.optString("sourceUrl"),
            tags = tags,
        )
    }.getOrNull()
}
