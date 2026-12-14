package com.termfold.app.core

import android.content.Context
import com.termfold.app.shell.ShellPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Where a model came from. Tracker/OpenRouter entries share the OpenRouter launch path. */
const val SOURCE_NVIDIA = "NVIDIA NIM"
const val SOURCE_OPENROUTER = "OpenRouter"
const val NVIDIA_BASE_URL = "https://integrate.api.nvidia.com/v1"

/**
 * A free-to-use coding CLI that can be installed inside the bundled Debian environment.
 *
 * The catalog is intentionally data-only: adding an entry to the global Default Sessions never
 * installs anything by itself. The session's first launch runs [installCommand] when the binary is
 * missing, exactly like a hand-written default session.
 */
data class FreeAgent(
    val id: String,
    val name: String,
    val command: String,
    val kind: SessionKind = SessionKind.SHELL,
    val installCommand: String = "",
    val tags: List<String> = emptyList(),
    val summary: String = "",
    /** What the free tier includes, in one line. */
    val freeModels: String = "",
    /** How the first launch signs in, or where to paste a key. */
    val login: String = "",
    val docsUrl: String = "",
    /** GitHub stars when the entry came from a repository search; 0 when unknown. */
    val stars: Int = 0,
    /** Last repository push date (`yyyy-MM-dd`) or npm publish date. */
    val updated: String = "",
    /** `owner/repo` for a GitHub-backed entry, empty otherwise. */
    val repo: String = "",
    /** Where discovery found it: fallback, GitHub or npm. */
    val source: String = "fallback",
)

/** One model that a provider currently lists as free of charge. */
data class FreeModel(
    val id: String,
    val name: String,
    val contextLength: Int = 0,
    val provider: String = "",
    /** Where the entry was discovered (OpenRouter, a tracker README, ...). */
    val source: String = "",
    /** Outputs the model can produce. Empty means the source did not say (assume text). */
    val outputModalities: List<String> = emptyList(),
) {
    /** NVIDIA NIM models use a different key and an OpenAI-compatible base URL. */
    val isNvidia: Boolean
        get() = source == SOURCE_NVIDIA

    /** The key the OC/Pi launch needs, or empty when the model has no known provider. */
    val requiredKey: String
        get() = if (isNvidia) "NVIDIA_API_KEY" else "OPENROUTER_API_KEY"

    val keyUrl: String
        get() = if (isNvidia) "https://build.nvidia.com" else "https://openrouter.ai/keys"

    /** True only for models that answer in text: image, audio, video and music generators are out. */
    val textCapable: Boolean
        get() = !isNonTextModelId(id) && outputModalities.none(::isNonTextOutput)

    /** `DeepSeek: DeepSeek R1 (free)` -> `DeepSeek R1`; never repeats the raw provider id. */
    val shortName: String
        get() {
            val raw = name.trim().takeIf { it.isNotBlank() && !it.equals(id, ignoreCase = true) }
                ?: id.substringAfter('/')
                    .substringBefore(':')
                    .replace('-', ' ')
                    .replace('_', ' ')
                    .trim()
                    .replaceFirstChar { it.uppercase() }
            val prefixes = listOf(provider.trim(), providerDisplayName(provider))
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase(Locale.US) }
            val withoutProvider = prefixes
                .firstOrNull { raw.startsWith("$it:", ignoreCase = true) }
                ?.let { raw.substring(it.length + 1).trim() }
                ?: raw
            val stripped = withoutProvider
                .replace(Regex("\\s*\\((?:free|free tier)\\)\\s*$", RegexOption.IGNORE_CASE), "")
                .trim()
            return stripped.ifBlank { raw }
        }
}

/**
 * Outputs the Free AI Hub must never list: these are generation/embedding endpoints, not coding
 * assistants, and a coding session cannot use them as a chat model.
 */
private val NON_TEXT_OUTPUTS = setOf(
    "audio",
    "image",
    "video",
    "music",
    "speech",
    "tts",
    "embedding",
    "embeddings",
    "rerank",
)

/**
 * Lyria and similar generator families are sometimes reported without modalities. Their ids are
 * still unambiguous, so keep a conservative list of generation markers here.
 */
private val NON_TEXT_ID_MARKERS = listOf(
    "lyria",
    "music",
    "audio",
    "speech",
    "tts",
    "whisper",
    "image",
    "imagen",
    "video",
    "sora",
    "veo",
    "stable-diffusion",
    "dall-e",
    "flux",
    "embed",
    "rerank",
)

internal fun isNonTextOutput(value: String): Boolean =
    value.trim().lowercase(Locale.US) in NON_TEXT_OUTPUTS

internal fun isNonTextModelId(id: String): Boolean {
    val normalized = id.trim().lowercase(Locale.US)
    return NON_TEXT_ID_MARKERS.any { marker -> normalized.contains(marker) }
}

/** Display name for a provider id from an OpenRouter-style model id. */
fun providerDisplayName(provider: String): String {
    val id = provider.trim().lowercase(Locale.US)
    return when (id) {
        "openai" -> "OpenAI"
        "anthropic" -> "Anthropic"
        "google" -> "Google"
        "meta-llama" -> "Meta"
        "mistralai" -> "Mistral"
        "deepseek" -> "DeepSeek"
        "qwen" -> "Qwen"
        "x-ai" -> "xAI"
        "nvidia" -> "NVIDIA"
        "nvidia nim" -> "NVIDIA NIM"
        "microsoft" -> "Microsoft"
        "cohere" -> "Cohere"
        "amazon" -> "Amazon"
        "ai21" -> "AI21"
        "nousresearch" -> "Nous Research"
        "perplexity" -> "Perplexity"
        "liquid" -> "Liquid AI"
        "moonshotai" -> "Moonshot"
        "z-ai" -> "Z.ai"
        "minimax" -> "MiniMax"
        "baidu" -> "Baidu"
        "bytedance" -> "ByteDance"
        "tencent" -> "Tencent"
        "inclusionai" -> "InclusionAI"
        "stepfun" -> "StepFun"
        "arcee-ai" -> "Arcee AI"
        "tngtech" -> "TNG"
        "cognitivecomputations" -> "Cognitive Computations"
        "openrouter" -> "OpenRouter"
        "kilo-auto" -> "Kilo"
        else -> id.split('-', '_', ' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
            .ifBlank { "Other" }
    }
}

/** Stable key for grouping and de-duplicating a model id. */
internal fun modelIdKey(id: String): String = id.trim().lowercase(Locale.US)

/** Collapses case/whitespace duplicates and keeps the entry with the richest metadata. */
internal fun dedupeModels(models: List<FreeModel>): List<FreeModel> {
    val merged = LinkedHashMap<String, FreeModel>()
    models.forEach { raw ->
        val id = raw.id.trim()
        if (id.isEmpty()) return@forEach
        // The same model id can exist on OpenRouter and NVIDIA NIM with different keys and
        // endpoints, so the source is part of the identity.
        val key = modelIdKey(id) + "|" + if (raw.source == SOURCE_NVIDIA) "nvidia" else "openrouter"
        val provider = raw.provider.trim().ifBlank { id.substringBefore('/') }
        val model = raw.copy(
            id = id,
            provider = provider,
            outputModalities = raw.outputModalities
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .distinct(),
        )
        val existing = merged[key]
        merged[key] = if (existing == null) {
            model
        } else {
            existing.copy(
                name = existing.name.ifBlank { model.name },
                contextLength = maxOf(existing.contextLength, model.contextLength),
                provider = existing.provider.ifBlank { model.provider },
                source = existing.source.ifBlank { model.source },
                outputModalities = (existing.outputModalities + model.outputModalities).distinct(),
            )
        }
    }
    return merged.values.toList()
}

/** A snapshot of live discovery plus the small offline fallback. */
data class CatalogSnapshot(
    val agents: List<FreeAgent>,
    val models: List<FreeModel> = emptyList(),
    val fromCache: Boolean,
    val updatedAt: Long = 0L,
    /** True when the snapshot was written by a successful live refresh. */
    val live: Boolean = false,
)

/**
 * Zero-curation discovery for the Free AI Hub.
 *
 * Nothing in the app ships as a manually curated list of hundreds of entries. The small asset is
 * only the seven-agent offline fallback; everything else comes from live sources:
 *
 *  - OpenRouter's model API, filtered to models whose prompt *and* completion price are zero;
 *  - public "free LLM API" tracker READMEs;
 *  - GitHub repository search for terminal coding agents;
 *  - the npm registry search endpoint.
 *
 * A successful refresh is cached for twelve hours. The cache is a normal JSON file, so a later
 * launch works without a connection. GitHub requests use `GITHUB_TOKEN` from the env vault when
 * one is configured, which raises the anonymous rate limit.
 */
object FreeAgentsCatalog {

    const val ASSET = "free-agents-catalog.json"

    private const val CACHE_NAME = "free-agents-catalog-cache.json"
    private const val CACHE_TTL_MS = 12L * 60 * 60 * 1000
    private const val MAX_AGENTS = 48
    private const val MAX_MODELS = 100

    /**
     * A small, always-available NVIDIA NIM fallback. It is merged with the live
     * `/v1/models` answer when NVIDIA_API_KEY is set; without a key the hub still shows what is
     * available and asks for the key when a model is launched.
     */
    fun curatedNvidiaModels(): List<FreeModel> = listOf(
        FreeModel(
            id = "nvidia/nemotron-3.5-lightning-30b-a3b",
            name = "Nemotron 3.5 Lightning 30B A3B",
            provider = SOURCE_NVIDIA,
            source = SOURCE_NVIDIA,
            outputModalities = listOf("text"),
        ),
        FreeModel(
            id = "nvidia/nemotron-3-ultra-550b-a55b",
            name = "Nemotron 3 Ultra 550B A55B",
            provider = SOURCE_NVIDIA,
            source = SOURCE_NVIDIA,
            outputModalities = listOf("text"),
        ),
        FreeModel(
            id = "deepseek-ai/deepseek-v4-flash",
            name = "DeepSeek V4 Flash",
            provider = SOURCE_NVIDIA,
            source = SOURCE_NVIDIA,
            outputModalities = listOf("text"),
        ),
        FreeModel(
            id = "moonshotai/kimi-k3",
            name = "Kimi K3",
            provider = SOURCE_NVIDIA,
            source = SOURCE_NVIDIA,
            outputModalities = listOf("text"),
        ),
        FreeModel(
            id = "openai/gpt-oss-120b",
            name = "GPT-OSS 120B",
            provider = SOURCE_NVIDIA,
            source = SOURCE_NVIDIA,
            outputModalities = listOf("text"),
        ),
        FreeModel(
            id = "meta/llama-3.3-70b-instruct",
            name = "Llama 3.3 70B Instruct",
            provider = SOURCE_NVIDIA,
            source = SOURCE_NVIDIA,
            outputModalities = listOf("text"),
        ),
    )

    /**
     * Well-known trackers whose READMEs are parsed as an extra model source. Repositories come and
     * go, so a missing one is skipped; GitHub search below adds newer trackers automatically.
     */
    private val TRACKER_REPOS = listOf(
        "mnfst/awesome-free-llm-apis",
        "raullenchai/free-llm-api-resources",
        "nejib1/free-llm",
    )

    private val GITHUB_AGENT_QUERIES = listOf(
        "terminal coding agent in:name,description,readme stars:>100",
        "ai coding cli in:name,description,readme stars:>100",
        "claude code cli in:name,description,readme stars:>50",
    )

    private val NPM_AGENT_QUERIES = listOf(
        "coding agent cli",
        "terminal ai agent",
    )

    private val KNOWN_MODEL_PROVIDERS = setOf(
        "openai", "anthropic", "google", "meta-llama", "mistralai", "deepseek", "qwen",
        "x-ai", "nvidia", "microsoft", "cohere", "amazon", "ai21", "nousresearch",
        "openrouter", "perplexity", "liquid", "moonshotai", "z-ai", "minimax", "baidu",
        "bytedance", "tencent", "inclusionai", "stepfun", "arcee-ai", "tngtech",
        "cognitivecomputations", "scaledown", "recursive", "stealth", "aion-labs", "kilo-auto",
    )

    fun bundled(context: Context): List<FreeAgent> = runCatching {
        val raw = context.assets.open(ASSET).use { it.readBytes().decodeToString() }
        parse(raw)
    }.getOrDefault(emptyList())

    fun cacheFile(context: Context): File = File(context.filesDir, CACHE_NAME)

    /** The last cached or fallback snapshot. Never performs network work. */
    fun load(context: Context): CatalogSnapshot {
        val curated = curatedNvidiaModels()
        val cache = cacheFile(context)
        if (cache.isFile) {
            runCatching {
                val snapshot = parseSnapshot(cache.readText())
                if (snapshot.agents.isNotEmpty() || snapshot.models.isNotEmpty()) {
                    return snapshot.copy(
                        models = dedupeModels(snapshot.models + curated),
                        fromCache = true,
                        updatedAt = cache.lastModified(),
                        live = true,
                    )
                }
            }
        }
        return CatalogSnapshot(
            agents = bundled(context),
            models = curated,
            fromCache = false,
            live = false,
        )
    }

    /** True when the cache is missing or older than the twelve-hour TTL. */
    fun isStale(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val cache = cacheFile(context)
        if (!cache.isFile) return true
        return now - cache.lastModified() > CACHE_TTL_MS
    }

    /**
     * Refreshes silently when the cache is old. Returns null when the cached snapshot is fresh,
     * otherwise the result of [refresh] so the caller can show an error if the user asked.
     */
    suspend fun autoRefresh(context: Context): Result<CatalogSnapshot>? {
        if (!isStale(context)) return null
        return refresh(context)
    }

    /**
     * Runs every live source, tolerating individual failures, then writes one cache file.
     * At least one source must answer or the refresh fails and leaves the old cache alone.
     */
    suspend fun refresh(context: Context): Result<CatalogSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val token = runCatching {
                EnvVault.load(ShellPaths.rootfsDir(context))["GITHUB_TOKEN"]
            }.getOrNull()?.takeIf { it.isNotBlank() }
            val nvidiaToken = runCatching {
                EnvVault.load(ShellPaths.rootfsDir(context))["NVIDIA_API_KEY"]
            }.getOrNull()?.takeIf { it.isNotBlank() }

            val result = coroutineScope {
                val openRouter = async(Dispatchers.IO) { runCatching { openRouterModels() }.getOrDefault(emptyList()) }
                val trackers = async(Dispatchers.IO) { runCatching { trackerModels(token) }.getOrDefault(emptyList()) }
                val nvidia = async(Dispatchers.IO) {
                    runCatching { nvidiaModels(nvidiaToken) }
                        .getOrDefault(NvidiaBatch(curatedNvidiaModels(), live = false))
                }
                val github = async(Dispatchers.IO) { runCatching { githubAgents(token) }.getOrDefault(emptyList()) }
                val npm = async(Dispatchers.IO) { runCatching { npmAgents() }.getOrDefault(emptyList()) }
                val nvidiaBatch = nvidia.await()
                LiveSources(
                    models = openRouter.await() + trackers.await() + nvidiaBatch.models,
                    agents = github.await() + npm.await(),
                    nvidiaLive = nvidiaBatch.live,
                )
            }

            require(
                result.models.any { !it.isNvidia } ||
                    result.nvidiaLive ||
                    result.agents.isNotEmpty(),
            ) {
                "No live source answered. Check the connection and try again."
            }

            val fallback = bundled(context)
            val agents = mergeAgents(fallback, result.agents)
            val models = dedupeModels(result.models.filter { it.textCapable })
                .sortedWith(compareByDescending<FreeModel> { it.contextLength }.thenBy { it.id })
                .take(MAX_MODELS)
            val snapshot = CatalogSnapshot(
                agents = agents.take(MAX_AGENTS),
                models = models,
                fromCache = true,
                updatedAt = System.currentTimeMillis(),
                live = true,
            )
            writeCache(context, snapshot)
            snapshot
        }
    }

    /** Whether the command is already available in the bundled environment. */
    fun installed(context: Context, agent: FreeAgent): Boolean {
        val binary = agent.command.trim().substringBefore(' ')
        if (binary.isBlank()) return false
        val rootfs = ShellPaths.rootfsDir(context)
        val dirs = listOf(
            "usr/local/bin",
            "opt/node/bin",
            "usr/bin",
            "bin",
            "usr/local/sbin",
            "sbin",
            "root/.local/bin",
            "root/.bun/bin",
            "root/.npm-global/bin",
            "root/.cargo/bin",
            "root/.local/share/pnpm",
        )
        return dirs.any { dir ->
            val file = File(rootfs, "$dir/$binary")
            file.isFile && file.canExecute()
        }
    }

    /** Parses the bundled fallback shape: an array, or an object with `agents`. */
    fun parse(raw: String): List<FreeAgent> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val array = if (text.startsWith("[")) {
            JSONArray(text)
        } else {
            val root = JSONObject(text)
            root.optJSONArray("agents")
                ?: root.optJSONArray("catalog")
                ?: root.optJSONArray("items")
                ?: JSONArray()
        }
        val out = ArrayList<FreeAgent>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            out += agentFromJson(obj) ?: continue
        }
        return out.distinctBy { it.id }
    }

    /** Parses the cache file written by [refresh]. */
    fun parseSnapshot(raw: String): CatalogSnapshot {
        val text = raw.trim()
        if (text.isEmpty()) return CatalogSnapshot(emptyList(), fromCache = false)
        val root = if (text.startsWith("[")) {
            JSONObject().put("agents", JSONArray(text))
        } else {
            JSONObject(text)
        }
        val agents = root.optJSONArray("agents")?.let { array ->
            List(array.length()) { index -> array.optJSONObject(index) }
                .mapNotNull { it?.let(::agentFromJson) }
        }.orEmpty()
        val models = root.optJSONArray("models")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                val obj = array.optJSONObject(index) ?: return@mapNotNull null
                val id = obj.optString("id").trim()
                if (id.isEmpty()) return@mapNotNull null
                val modalities = obj.optJSONArray("outputModalities")?.let { values ->
                    List(values.length()) { values.optString(it) }
                        .map { it.trim().lowercase(Locale.US) }
                        .filter { it.isNotEmpty() }
                        .distinct()
                }.orEmpty()
                FreeModel(
                    id = id,
                    name = obj.optString("name").trim(),
                    contextLength = obj.optInt("context", 0),
                    provider = obj.optString("provider").trim().ifEmpty { id.substringBefore('/') },
                    source = obj.optString("source").trim(),
                    outputModalities = modalities,
                )
            }
        }.orEmpty()
        return CatalogSnapshot(
            agents = agents.distinctBy { it.id },
            models = dedupeModels(models.filter { it.textCapable }),
            fromCache = true,
            live = true,
        )
    }

    private fun agentFromJson(obj: JSONObject): FreeAgent? {
        val name = obj.optString("name").trim().ifEmpty { obj.optString("title").trim() }
        val command = obj.optString("command").trim()
        if (name.isEmpty() || command.isEmpty()) return null
        val tags = obj.optJSONArray("tags")?.let { tagsArray ->
            List(tagsArray.length()) { index -> tagsArray.optString(index) }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }.orEmpty()
        val id = obj.optString("id").trim().ifEmpty {
            name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        }
        return FreeAgent(
            id = id,
            name = name,
            command = command,
            kind = if (obj.optString("kind").equals("acp", ignoreCase = true)) {
                SessionKind.ACP
            } else {
                SessionKind.SHELL
            },
            installCommand = obj.optString("installCommand").trim()
                .ifEmpty { obj.optString("install").trim() },
            tags = tags,
            summary = obj.optString("summary").trim()
                .ifEmpty { obj.optString("description").trim() },
            freeModels = obj.optString("free").trim()
                .ifEmpty { obj.optString("freeModels").trim() },
            login = obj.optString("login").trim(),
            docsUrl = obj.optString("docsUrl").trim()
                .ifEmpty { obj.optString("docs").trim() }
                .ifEmpty { obj.optString("url").trim() },
            stars = obj.optInt("stars", 0),
            updated = dateOnly(obj.optString("updated").trim()),
            repo = obj.optString("repo").trim(),
            source = obj.optString("source").trim().ifEmpty { "fallback" },
        )
    }

    private fun writeCache(context: Context, snapshot: CatalogSnapshot) {
        val agents = JSONArray()
        snapshot.agents.forEach { agent ->
            agents.put(
                JSONObject()
                    .put("id", agent.id)
                    .put("name", agent.name)
                    .put("command", agent.command)
                    .put("kind", if (agent.kind == SessionKind.ACP) "acp" else "shell")
                    .put("installCommand", agent.installCommand)
                    .put("tags", JSONArray(agent.tags))
                    .put("summary", agent.summary)
                    .put("free", agent.freeModels)
                    .put("login", agent.login)
                    .put("docsUrl", agent.docsUrl)
                    .put("stars", agent.stars)
                    .put("updated", agent.updated)
                    .put("repo", agent.repo)
                    .put("source", agent.source)
            )
        }
        val models = JSONArray()
        snapshot.models.forEach { model ->
            models.put(
                JSONObject()
                    .put("id", model.id)
                    .put("name", model.name)
                    .put("context", model.contextLength)
                    .put("provider", model.provider)
                    .put("source", model.source)
                    .put("outputModalities", JSONArray(model.outputModalities))
            )
        }
        val raw = JSONObject()
            .put("version", 6)
            .put("updatedAt", snapshot.updatedAt)
            .put("agents", agents)
            .put("models", models)
            .toString(2)
        val cache = cacheFile(context)
        val temp = File(cache.parentFile, "${cache.name}.tmp")
        temp.writeText(raw)
        if (!temp.renameTo(cache)) {
            cache.writeText(raw)
            temp.delete()
        }
    }

    // ---- live sources -------------------------------------------------------------------------

    private data class LiveSources(
        val agents: List<FreeAgent>,
        val models: List<FreeModel>,
        val nvidiaLive: Boolean = false,
    )

    private data class NvidiaBatch(val models: List<FreeModel>, val live: Boolean)

    /** OpenRouter exposes pricing per million tokens as strings; free means both are zero. */
    private fun openRouterModels(): List<FreeModel> {
        val raw = get("https://openrouter.ai/api/v1/models", token = null, accept = "application/json")
        return parseOpenRouterModels(raw)
    }

    /**
     * NVIDIA's OpenAI-compatible `/v1/models` endpoint lists every NIM model the key can reach.
     * The curated rows stay in the result, so a missing key or an offline refresh still gives the
     * hub useful launch targets.
     */
    private fun nvidiaModels(token: String?): NvidiaBatch {
        val curated = curatedNvidiaModels()
        if (token.isNullOrBlank()) return NvidiaBatch(curated, live = false)
        val raw = getNvidia("$NVIDIA_BASE_URL/models", token)
        return NvidiaBatch(dedupeModels(parseNvidiaModels(raw) + curated), live = true)
    }

    /**
     * Parses NVIDIA NIM's `{"data":[{"id":"..."}]}` answer. NIM publishes no pricing or modality
     * metadata here, so the usual generator markers are filtered and everything else is treated
     * as a text chat model.
     */
    internal fun parseNvidiaModels(raw: String): List<FreeModel> {
        val data = runCatching { JSONObject(raw).optJSONArray("data") }.getOrNull() ?: return emptyList()
        val out = ArrayList<FreeModel>()
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            if (id.isEmpty() || isNonTextModelId(id)) continue
            out += FreeModel(
                id = id,
                name = humanizeModelId(id),
                provider = SOURCE_NVIDIA,
                source = SOURCE_NVIDIA,
                outputModalities = listOf("text"),
            )
        }
        return dedupeModels(out)
    }

    private fun humanizeModelId(id: String): String =
        id.substringAfter('/')
            .substringBefore(':')
            .replace('-', ' ')
            .replace('_', ' ')
            .trim()
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { word ->
                when (word.lowercase(Locale.US)) {
                    "gpt" -> "GPT"
                    "oss" -> "OSS"
                    "llm" -> "LLM"
                    "ai" -> "AI"
                    else -> word.replaceFirstChar { it.uppercase() }
                }
            }

    /**
     * Parses OpenRouter's `/models` JSON. Text is the only output this hub promises, so models
     * whose [architecture] declares image, audio, video or music output are dropped before they
     * reach the cache. Both `output_modalities` and the older `modality` string are checked; a
     * missing declaration is kept for older feeds unless the id is a known generator such as Lyria.
     */
    internal fun parseOpenRouterModels(raw: String): List<FreeModel> {
        val data = runCatching { JSONObject(raw).optJSONArray("data") }.getOrNull() ?: return emptyList()
        val out = ArrayList<FreeModel>()
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            if (id.isEmpty()) continue
            val pricing = obj.optJSONObject("pricing") ?: continue
            val prompt = pricing.optString("prompt").trim()
            val completion = pricing.optString("completion").trim()
            if (prompt.toDoubleOrNull() != 0.0 || completion.toDoubleOrNull() != 0.0) continue
            if (isNonTextModelId(id)) continue
            val architecture = obj.optJSONObject("architecture")
            val modalities = outputModalitiesOf(architecture)
            if (modalities.any(::isNonTextOutput)) continue
            out += FreeModel(
                id = id,
                name = obj.optString("name").trim(),
                contextLength = obj.optInt("context_length", 0),
                provider = id.substringBefore('/'),
                source = "OpenRouter",
                outputModalities = modalities,
            )
        }
        return dedupeModels(out)
    }

    /**
     * OpenRouter reports outputs as `architecture.output_modalities` (new) or in the output half
     * of `architecture.modality`, for example `text+image->text`. Both are merged here.
     */
    private fun outputModalitiesOf(architecture: JSONObject?): List<String> {
        val listed = architecture
            ?.optJSONArray("output_modalities")
            ?.let { values ->
                List(values.length()) { values.optString(it) }
                    .map { it.trim().lowercase(Locale.US) }
                    .filter { it.isNotEmpty() }
            }
            .orEmpty()
        val fromModality = architecture
            ?.optString("modality")
            .orEmpty()
            .trim()
            .lowercase(Locale.US)
            .substringAfterLast("->")
            .split('+', ',', '|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return (listed + fromModality).distinct()
    }

    /**
     * Reads public trackers and extracts model identifiers from backticks and OpenRouter links.
     * Trackers list models that are not all in OpenRouter's own feed, so this is a useful second
     * source. READMEs are fetched from raw.githubusercontent first, which avoids spending GitHub
     * API quota; each repository is read in parallel and a failed one is simply skipped.
     */
    private suspend fun trackerModels(token: String?): List<FreeModel> = coroutineScope {
        val searched = runCatching {
            githubSearchRepos("free llm api resources", token, perPage = 2)
                .map { it.repo }
        }.getOrDefault(emptyList())
        val sources = (TRACKER_REPOS + searched).distinct()
        val parts = sources.map { repo ->
            async(Dispatchers.IO) {
                val markdown = runCatching {
                    get(
                        "https://raw.githubusercontent.com/$repo/HEAD/README.md",
                        token = null,
                        accept = "text/plain",
                    )
                }.recoverCatching {
                    get(
                        "https://api.github.com/repos/$repo/readme",
                        token = token,
                        accept = "application/vnd.github.raw+json",
                    )
                }.getOrNull() ?: return@async emptyList()
                val found = LinkedHashMap<String, FreeModel>()
                MODEL_TOKEN.findAll(markdown).forEach { match ->
                    val id = match.groupValues[1].trimEnd('.', ',', ')')
                    val provider = id.substringBefore('/')
                    if (provider !in KNOWN_MODEL_PROVIDERS && !id.endsWith(":free")) {
                        return@forEach
                    }
                    found[id] = modelFromTracker(id, repo)
                }
                OPENROUTER_MODEL_URL.findAll(markdown).forEach { match ->
                    val id = match.groupValues[1].substringBefore('?').substringBefore('#')
                    val provider = id.substringBefore('/')
                    if (provider in TRACKER_URL_IGNORES || !id.contains('/')) return@forEach
                    if (!id.endsWith(":free") && provider !in KNOWN_MODEL_PROVIDERS) return@forEach
                    found[id] = modelFromTracker(id, repo)
                }
                found.values.toList()
            }
        }
        parts.awaitAll().flatten()
    }

    private fun modelFromTracker(id: String, source: String) = FreeModel(
        id = id.trim(),
        name = id.substringAfter('/').removeSuffix(":free")
            .replace('-', ' ').replace('_', ' ').trim()
            .replaceFirstChar { it.uppercase() },
        provider = id.substringBefore('/').trim(),
        source = source,
        outputModalities = listOf("text"),
    )

    /** Repository search for terminal agents; stars and pushed date come straight from GitHub. */
    private fun githubAgents(token: String?): List<FreeAgent> {
        val repos = ArrayList<GitHubRepo>()
        GITHUB_AGENT_QUERIES.forEach { query ->
            repos += runCatching { githubSearchRepos(query, token, perPage = 10) }.getOrDefault(emptyList())
        }
        return repos.distinctBy { it.repo.lowercase() }.mapNotNull { repo ->
            // Star lists, tutorials and prompt collections match the search terms but are not
            // runnable CLIs; one-tap sessions must never install a reading list.
            if (NON_CLI_TEXT.containsMatchIn("${repo.name} ${repo.description}")) return@mapNotNull null
            val command = commandFor(repo.name) ?: return@mapNotNull null
            val npm = repo.language in setOf("TypeScript", "JavaScript")
            FreeAgent(
                id = "gh:${repo.repo}",
                name = repo.name.replace('-', ' ').replace('_', ' ').trim()
                    .replaceFirstChar { it.uppercase() },
                command = command,
                installCommand = if (npm) "npm install -g ${repo.name}" else "",
                tags = listOfNotNull(
                    "Open Source",
                    if (repo.stars >= 1_000) "Popular" else null,
                    repo.language.takeIf { it.isNotBlank() },
                ),
                summary = repo.description,
                freeModels = "Free to run with your own key or a local model.",
                login = "See the project README for setup.",
                docsUrl = repo.url,
                stars = repo.stars,
                updated = repo.updated,
                repo = repo.repo,
                source = "GitHub",
            )
        }
    }

    /** npm's registry search gives installable package names and publish dates without a key. */
    private fun npmAgents(): List<FreeAgent> {
        val out = ArrayList<FreeAgent>()
        NPM_AGENT_QUERIES.forEach { query ->
            val url = "https://registry.npmjs.org/-/v1/search?text=" +
                URLEncoder.encode(query, "UTF-8") + "&size=20"
            val raw = runCatching { get(url, token = null, accept = "application/json") }.getOrNull()
                ?: return@forEach
            val objects = runCatching { JSONObject(raw).optJSONArray("objects") }.getOrNull()
                ?: return@forEach
            for (i in 0 until objects.length()) {
                val pkg = objects.optJSONObject(i)?.optJSONObject("package") ?: continue
                val name = pkg.optString("name").trim()
                if (name.isEmpty()) continue
                val description = pkg.optString("description").trim()
                if (!AGENT_DESCRIPTION.containsMatchIn("$name $description")) continue
                val command = commandFor(name.substringAfterLast('/')) ?: continue
                val links = pkg.optJSONObject("links")
                val repoUrl = links?.optString("repository").orEmpty()
                    .ifEmpty { links?.optString("homepage").orEmpty() }
                out += FreeAgent(
                    id = "npm:$name",
                    name = name.substringAfterLast('/').replace('-', ' ').replace('_', ' ').trim()
                        .replaceFirstChar { it.uppercase() },
                    command = command,
                    installCommand = "npm install -g $name",
                    tags = listOf("Free Tier", "Open Source"),
                    summary = description,
                    freeModels = "Free to run with your own key or a local model.",
                    login = "See the package README for setup.",
                    docsUrl = if (repoUrl.isNotBlank()) repoUrl else "https://www.npmjs.com/package/$name",
                    updated = dateOnly(pkg.optString("date")),
                    repo = githubRepoFromUrl(repoUrl),
                    source = "npm",
                )
            }
        }
        return out
    }

    private data class GitHubRepo(
        val repo: String,
        val name: String,
        val description: String,
        val stars: Int,
        val updated: String,
        val language: String,
        val url: String,
    )

    private fun githubSearchRepos(query: String, token: String?, perPage: Int): List<GitHubRepo> {
        val url = "https://api.github.com/search/repositories?q=" +
            URLEncoder.encode(query, "UTF-8") + "&sort=stars&order=desc&per_page=$perPage"
        val raw = get(url, token, accept = "application/vnd.github+json")
        val items = JSONObject(raw).optJSONArray("items") ?: return emptyList()
        return List(items.length()) { index ->
            val obj = items.optJSONObject(index) ?: return@List null
            val full = obj.optString("full_name").trim()
            val name = obj.optString("name").trim()
            if (full.isEmpty() || name.isEmpty()) return@List null
            GitHubRepo(
                repo = full,
                name = name,
                description = obj.optString("description").trim(),
                stars = obj.optInt("stargazers_count", 0),
                updated = obj.optString("pushed_at").take(10),
                language = obj.optString("language").trim(),
                url = obj.optString("html_url").trim().ifEmpty { "https://github.com/$full" },
            )
        }.filterNotNull()
    }

    private fun mergeAgents(fallback: List<FreeAgent>, live: List<FreeAgent>): List<FreeAgent> {
        val seen = fallback.map { it.command }.toMutableSet()
        val merged = fallback.toMutableList()
        live.sortedWith(
            compareByDescending<FreeAgent> { it.stars }
                .thenByDescending { it.updated }
                .thenBy { it.name.lowercase() },
        ).forEach { agent ->
            if (!seen.add(agent.command)) return@forEach
            merged += agent
        }
        return merged
    }

    private val AGENT_DESCRIPTION = Regex("(?i)(agent|copilot|assistant|claude|codex|gemini|llm|\\bai\\b)")
    private val NON_CLI_TEXT = Regex(
        "(?i)(awesome|resources|curated list|tutorial|course|papers|prompts|cheatsheet|" +
            "reading list|newsletter|web ?ui|chat ?ui|ui kit)",
    )
    private val MODEL_TOKEN = Regex("`([a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._:-]+)`")
    private val OPENROUTER_MODEL_URL =
        Regex("openrouter\\.ai/([a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._:-]+)")
    private val TRACKER_URL_IGNORES = setOf("docs", "api", "models", "model", "pricing", "blog")

    private fun commandFor(name: String): String? {
        val command = name.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-')
        if (command.length < 2) return null
        return command
    }

    private fun githubRepoFromUrl(raw: String): String {
        val cleaned = raw.trim().removeSuffix(".git")
        val match = Regex("github\\.com[/:]([^/\\s]+/[^/\\s#?]+)").find(cleaned) ?: return ""
        return match.groupValues[1]
    }

    private fun get(url: String, token: String?, accept: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 25_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "ShellForge-FreeAIHub")
            setRequestProperty("Accept", accept)
            if (url.startsWith("https://api.github.com/")) {
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer ${token.trim()}")
                }
            }
            instanceFollowRedirects = true
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readBytes().decodeToString() }.orEmpty()
            if (code == 403 || code == 429) {
                val remaining = connection.getHeaderField("X-RateLimit-Remaining")
                if (url.startsWith("https://api.github.com/") && remaining == "0") {
                    throw IOException(
                        "GitHub rate limit reached. Add GITHUB_TOKEN in Settings > API keys, then retry.",
                    )
                }
            }
            if (code !in 200..299) throw IOException("HTTP $code from ${url.substringBefore('?')}")
            return body
        } finally {
            connection.disconnect()
        }
    }

    /** NVIDIA NIM uses a normal bearer token, not the GitHub-specific headers above. */
    private fun getNvidia(url: String, token: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 25_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "ShellForge-FreeAIHub")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${token.trim()}")
            instanceFollowRedirects = true
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readBytes().decodeToString() }.orEmpty()
            if (code !in 200..299) throw IOException("HTTP $code from $url")
            return body
        } finally {
            connection.disconnect()
        }
    }

    /** `2026-12-08T10:11:12Z` -> `2026-12-08`, for cache rows that stored a full timestamp. */
    private fun dateOnly(raw: String): String {
        if (raw.length <= 10) return raw
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(raw))
        }.getOrDefault(raw.take(10))
    }
}
