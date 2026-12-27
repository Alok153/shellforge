package com.termfold.app.llm

import android.content.Context
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * Persisted runtime tuning for one model. Null fields mean "use the model's catalog/entry
 * default"; once the user changes a control the concrete value is saved under one canonical key
 * shared by the catalog card, its downloaded entry and any imported/scanned entry matched to the
 * same catalog variant.
 */
data class ModelRuntimeSettings(
    /** Hardware backend selection (CPU/GPU/Auto/Hybrid/NPU); serialized also as `backend`. */
    val hardwareMode: BackendPreference? = null,
    val contextSize: Int? = null,
    val thinkingMode: Boolean? = null,
    val includeVision: Boolean? = null,
    val precision: String? = null,
    val moeStreaming: Boolean? = null,
    val nCpuMoe: Int? = null,
    val moeCacheMib: Int? = null,
    /** LiteRT-LM GPU speculative decoding (MTP); ignored for CPU/NPU/non-LiteRT engines. */
    val speculativeDecoding: Boolean? = null,
) {
    fun withHardwareMode(value: BackendPreference): ModelRuntimeSettings =
        copy(hardwareMode = value)

    fun withContextSize(value: Int): ModelRuntimeSettings =
        copy(contextSize = value.coerceIn(MIN_CONTEXT, MAX_CONTEXT))

    fun withThinkingMode(value: Boolean): ModelRuntimeSettings =
        copy(thinkingMode = value)

    fun withIncludeVision(value: Boolean): ModelRuntimeSettings =
        copy(includeVision = value)

    fun withPrecision(value: String): ModelRuntimeSettings =
        copy(precision = value.lowercase().takeIf { it in VALID_PRECISIONS } ?: "low")

    fun withMoeStreaming(value: Boolean): ModelRuntimeSettings =
        copy(moeStreaming = value)

    fun withNCpuMoe(value: Int): ModelRuntimeSettings =
        copy(nCpuMoe = value.coerceIn(0, 128))

    fun withMoeCacheMib(value: Int): ModelRuntimeSettings =
        copy(moeCacheMib = value.coerceAtLeast(0))

    fun withSpeculativeDecoding(value: Boolean): ModelRuntimeSettings =
        copy(speculativeDecoding = value)

    fun toJson(): JSONObject = JSONObject().apply {
        hardwareMode?.let {
            put("hardwareMode", it.name)
            put("backend", it.name)
        }
        contextSize?.let { put("contextSize", it) }
        thinkingMode?.let { put("thinkingMode", it) }
        includeVision?.let { put("includeVision", it) }
        precision?.let { put("precision", it) }
        moeStreaming?.let { put("moeStreaming", it) }
        nCpuMoe?.let { put("nCpuMoe", it) }
        moeCacheMib?.let { put("moeCacheMib", it) }
        speculativeDecoding?.let { put("speculativeDecoding", it) }
    }

    val isDefault: Boolean
        get() = this == ModelRuntimeSettings()

    companion object {
        const val MIN_CONTEXT = 2048
        const val MAX_CONTEXT = 32768
        const val DEFAULT_MOE_CACHE_MIB = 512
        val VALID_PRECISIONS = setOf("low", "medium", "high")

        fun fromJson(json: JSONObject): ModelRuntimeSettings {
            val backendRaw = when {
                json.has("hardwareMode") && !json.isNull("hardwareMode") ->
                    json.optString("hardwareMode")
                json.has("backend") && !json.isNull("backend") ->
                    json.optString("backend")
                else -> ""
            }
            return ModelRuntimeSettings(
                hardwareMode = backendRaw.takeIf { it.isNotBlank() }
                    ?.let { BackendPreference.fromKey(it) },
                contextSize = if (json.has("contextSize") && !json.isNull("contextSize")) {
                    json.optInt("contextSize").takeIf { it > 0 }?.coerceIn(MIN_CONTEXT, MAX_CONTEXT)
                } else {
                    null
                },
                thinkingMode = if (json.has("thinkingMode") && !json.isNull("thinkingMode")) {
                    json.optBoolean("thinkingMode")
                } else {
                    null
                },
                includeVision = if (json.has("includeVision") && !json.isNull("includeVision")) {
                    json.optBoolean("includeVision")
                } else {
                    null
                },
                precision = if (json.has("precision") && !json.isNull("precision")) {
                    json.optString("precision").lowercase().takeIf { it in VALID_PRECISIONS }
                } else {
                    null
                },
                moeStreaming = if (json.has("moeStreaming") && !json.isNull("moeStreaming")) {
                    json.optBoolean("moeStreaming")
                } else {
                    null
                },
                nCpuMoe = if (json.has("nCpuMoe") && !json.isNull("nCpuMoe")) {
                    json.optInt("nCpuMoe").coerceIn(0, 128)
                } else {
                    null
                },
                moeCacheMib = if (json.has("moeCacheMib") && !json.isNull("moeCacheMib")) {
                    json.optInt("moeCacheMib").coerceAtLeast(0)
                } else {
                    null
                },
                speculativeDecoding = if (json.has("speculativeDecoding") && !json.isNull("speculativeDecoding")) {
                    json.optBoolean("speculativeDecoding")
                } else {
                    null
                },
            )
        }
    }
}

/** Concrete tuning values after applying catalog/entry defaults to stored settings. */
data class ResolvedModelRuntimeSettings(
    val hardwareMode: BackendPreference,
    val contextSize: Int,
    val thinkingMode: Boolean,
    val includeVision: Boolean,
    val precision: String,
    val moeStreaming: Boolean,
    val nCpuMoe: Int,
    val moeCacheMib: Int,
    val speculativeDecoding: Boolean = false,
)

/**
 * Canonical key mapping between catalog cards/variants and installed/downloaded/scanned/imported
 * entries. Both a catalog card `(curatedId, variantId)` and every entry matched to that variant
 * resolve to the exact same `catalog:<curatedId>:<variantId>` key.
 */
object RuntimeSettingsKeys {
    const val CATALOG_PREFIX = "catalog:"
    const val ENTRY_PREFIX = "entry:"

    fun catalog(curatedId: String, variantId: String): String =
        "$CATALOG_PREFIX${curatedId.trim()}:${variantId.trim()}"

    fun entry(entryId: String): String = "$ENTRY_PREFIX${entryId.trim()}"

    fun forCatalog(card: LocalModelCatalogEntry, variant: LocalModelVariant): String =
        catalog(card.id, variant.id)

    fun matchEntry(
        entry: LocalModelEntry,
        catalog: List<LocalModelCatalogEntry> = LocalModelsCatalog.models,
    ): ForgeModelMatch? {
        if (catalog.isEmpty()) return null
        // Exact stored IDs from download / scan are authoritative.
        if (!entry.curatedId.isNullOrBlank() && !entry.variantId.isNullOrBlank()) {
            return ForgeModelMatch(
                card = catalog.firstOrNull { it.id == entry.curatedId }
                    ?: return null,
                variant = catalog.firstOrNull { it.id == entry.curatedId }
                    ?.variants?.firstOrNull { it.id == entry.variantId }
                    ?: return null,
                score = Int.MAX_VALUE,
            )
        }
        val fileName = entry.path
            .substringBefore('?')
            .substringAfterLast('/')
            .ifBlank { entry.name }
        val relativePath = entry.relativePath?.takeIf { it.isNotBlank() } ?: entry.name
        val direct = ForgeModelMatcher.match(
            engine = entry.engine,
            fileName = fileName,
            relativePath = relativePath,
            catalog = catalog,
        )
        if (direct != null) return direct
        val record = ForgeFactoryRecord(
            id = entry.id,
            engine = entry.engine.name,
            family = entry.family,
            variant = entry.variantLabel,
            quant = entry.quant,
            relativePath = relativePath,
            sizeBytes = entry.sizeBytes,
        )
        return ForgeModelMatcher.match(
            engine = entry.engine,
            fileName = fileName,
            relativePath = relativePath,
            record = record,
            catalog = catalog,
        )
    }

    fun forEntry(
        entry: LocalModelEntry,
        catalog: List<LocalModelCatalogEntry> = LocalModelsCatalog.models,
    ): String {
        // Stored curated/variant IDs win even when the catalog card is from an offline cache.
        if (!entry.curatedId.isNullOrBlank() && !entry.variantId.isNullOrBlank()) {
            return catalog(entry.curatedId, entry.variantId)
        }
        val curated = entry.curatedId?.takeIf { it.isNotBlank() }
        if (curated != null) {
            val card = catalog.firstOrNull { it.id == curated }
            val variant = card?.variants?.firstOrNull { variant ->
                (!entry.variantId.isNullOrBlank() && variant.id == entry.variantId) ||
                    (entry.variantLabel.isNotBlank() &&
                        variant.label.equals(entry.variantLabel, ignoreCase = true)) ||
                    (entry.quant.isNotBlank() &&
                        ForgeFactory.quantForVariant(variant).equals(entry.quant, ignoreCase = true))
            }
            if (variant != null) return catalog(card.id, variant.id)
        }
        val match = matchEntry(entry, catalog)
        if (match != null) return catalog(match.card.id, match.variant.id)
        return entry(entry.id)
    }

    fun parseCatalogKey(key: String): Pair<String, String>? {
        if (!key.startsWith(CATALOG_PREFIX)) return null
        val rest = key.removePrefix(CATALOG_PREFIX)
        val sep = rest.lastIndexOf(':')
        if (sep <= 0 || sep >= rest.length - 1) return null
        return rest.substring(0, sep) to rest.substring(sep + 1)
    }
}

/** Resolves effective runtime values from defaults + persisted overrides. */
object RuntimeSettingsResolver {
    fun clampContext(
        value: Int,
        maxContext: Int = ModelRuntimeSettings.MAX_CONTEXT,
    ): Int {
        val safeMax = maxContext.coerceIn(ModelRuntimeSettings.MIN_CONTEXT, ModelRuntimeSettings.MAX_CONTEXT)
        return ((value / 512.0).roundToInt() * 512).coerceIn(
            ModelRuntimeSettings.MIN_CONTEXT,
            safeMax,
        )
    }

    fun resolve(
        stored: ModelRuntimeSettings?,
        defaultBackend: BackendPreference,
        defaultContext: Int,
        defaultIncludeVision: Boolean,
        engine: EngineKind,
        supportsThinking: Boolean,
        isMoe: Boolean,
        streamingEligible: Boolean,
        npuSupported: Boolean,
        defaultPrecision: String = "low",
        defaultNCpuMoe: Int = 0,
        defaultMoeCacheMib: Int = ModelRuntimeSettings.DEFAULT_MOE_CACHE_MIB,
        maxContext: Int = ModelRuntimeSettings.MAX_CONTEXT,
        defaultSpeculativeDecoding: Boolean = false,
    ): ResolvedModelRuntimeSettings {
        var backend = stored?.hardwareMode ?: defaultBackend
        if (backend == BackendPreference.NPU && !npuSupported) backend = BackendPreference.AUTO
        if (engine != EngineKind.LLAMA_CPP && backend == BackendPreference.HYBRID) {
            backend = BackendPreference.GPU
        }
        val context = clampContext(stored?.contextSize ?: defaultContext, maxContext)
        val thinking = supportsThinking && (stored?.thinkingMode ?: false)
        val vision = stored?.includeVision ?: defaultIncludeVision
        val precision = stored?.precision?.takeIf { it in ModelRuntimeSettings.VALID_PRECISIONS }
            ?: defaultPrecision.lowercase().takeIf { it in ModelRuntimeSettings.VALID_PRECISIONS }
            ?: "low"
        val moeAvailable = engine == EngineKind.LLAMA_CPP && isMoe
        val streaming = moeAvailable && streamingEligible &&
            (stored?.moeStreaming ?: true)
        val nCpuMoe = if (moeAvailable) {
            (stored?.nCpuMoe ?: defaultNCpuMoe).coerceIn(0, 128)
        } else {
            0
        }
        val moeCache = if (moeAvailable) {
            (stored?.moeCacheMib ?: defaultMoeCacheMib).coerceAtLeast(0)
        } else {
            0
        }
        val speculative = engine == EngineKind.LITERT_LM &&
            backend != BackendPreference.CPU &&
            backend != BackendPreference.NPU &&
            (stored?.speculativeDecoding ?: defaultSpeculativeDecoding)
        return ResolvedModelRuntimeSettings(
            hardwareMode = backend,
            contextSize = context,
            thinkingMode = thinking,
            includeVision = vision,
            precision = precision,
            moeStreaming = streaming,
            nCpuMoe = nCpuMoe,
            moeCacheMib = moeCache,
            speculativeDecoding = speculative,
        )
    }
}

/** Runtime-relevant facts about a downloaded/ready/imported entry and its catalog match. */
data class EntryRuntimeProfile(
    val key: String,
    val engine: EngineKind,
    val matchedCard: LocalModelCatalogEntry?,
    val matchedVariant: LocalModelVariant?,
    val supportsThinking: Boolean,
    val isMoe: Boolean,
    val streamingEligible: Boolean,
    val visionAvailable: Boolean,
    val npuSupported: Boolean,
    val defaultBackend: BackendPreference,
    val defaultContext: Int,
    val defaultIncludeVision: Boolean,
    /** Upper context limit for this device (4k on 8 GB, 16k mid-range, 32k on >=12 GB). */
    val maxContext: Int = ModelRuntimeSettings.MAX_CONTEXT,
)

/** Resolves canonical key, MoE/thinking/vision capabilities and defaults for ready entries. */
object EntryRuntimeProfiles {
    fun profile(
        entry: LocalModelEntry,
        catalog: List<LocalModelCatalogEntry> = LocalModelsCatalog.models,
        totalRamBytes: Long = 0L,
        availableStorageBytes: Long = 0L,
        npuAvailable: Boolean = false,
    ): EntryRuntimeProfile {
        val match = RuntimeSettingsKeys.matchEntry(entry, catalog)
        val matchedCard = match?.card
        val matchedVariant = match?.variant
        val key = when {
            !entry.curatedId.isNullOrBlank() && !entry.variantId.isNullOrBlank() ->
                RuntimeSettingsKeys.catalog(entry.curatedId, entry.variantId)
            match != null -> RuntimeSettingsKeys.catalog(match.card.id, match.variant.id)
            else -> RuntimeSettingsKeys.forEntry(entry, catalog)
        }
        val supportsThinking = OpenAiProtocol.supportsThinkingMode(
            entry.id,
            entry.name,
            entry.family,
            entry.quant,
            matchedCard?.id,
            matchedCard?.name,
            matchedCard?.family,
            matchedVariant?.label,
            matchedCard?.tags?.joinToString(" "),
        )
        val isMoe = entry.engine == EngineKind.LLAMA_CPP && MoeDetector.isMoeModel(
            name = "${entry.name} ${entry.family} ${entry.quant}",
            tags = buildList {
                add(entry.family)
                add(entry.quant)
                matchedCard?.family?.let { add(it) }
                matchedCard?.tags?.let { addAll(it) }
            },
            engine = entry.engine,
            modelBytes = entry.sizeBytes,
            totalRamBytes = totalRamBytes,
            metadataMoe = matchedCard?.isMoe == true,
            expertCount = matchedCard?.expertCount ?: 0,
        )
        val streamingEligible = entry.engine == EngineKind.LLAMA_CPP &&
            MoeDetector.streamingEligible(
                isMoe = isMoe,
                totalRamBytes = totalRamBytes,
                availableStorageBytes = availableStorageBytes,
                modelBytes = entry.sizeBytes,
            )
        val visionAvailable = when (entry.engine) {
            EngineKind.LITERT_LM -> entry.supportsVision ||
                !entry.mmprojPath.isNullOrBlank() ||
                matchedCard?.supportsVision == true
            EngineKind.LLAMA_CPP -> !entry.mmprojPath.isNullOrBlank()
            EngineKind.MNN -> false
        }
        // mmproj/vision is strictly opt-in: new models start text-only until the user enables it.
        val defaultIncludeVision = false
        val fallbackContext = matchedCard?.defaultContext?.takeIf { it > 0 }
            ?: entry.defaultContext.takeIf { it > 0 }
            ?: 4096
        val deviceDefaultContext = if (totalRamBytes > 0L) {
            ContextPolicy.defaultContextForRam(totalRamBytes)
        } else {
            fallbackContext
        }
        val maxContext = if (totalRamBytes > 0L) {
            ContextPolicy.maxContextForRam(totalRamBytes)
        } else {
            ModelRuntimeSettings.MAX_CONTEXT
        }
        return EntryRuntimeProfile(
            key = key,
            engine = entry.engine,
            matchedCard = matchedCard,
            matchedVariant = matchedVariant,
            supportsThinking = supportsThinking,
            isMoe = isMoe,
            streamingEligible = streamingEligible,
            visionAvailable = visionAvailable,
            npuSupported = entry.engine == EngineKind.LITERT_LM && npuAvailable,
            defaultBackend = if (entry.engine == EngineKind.LITERT_LM) {
                matchedCard?.defaultBackend ?: entry.defaultBackend
            } else {
                BackendPreference.AUTO
            },
            defaultContext = deviceDefaultContext.coerceAtMost(maxContext),
            defaultIncludeVision = defaultIncludeVision,
            maxContext = maxContext,
        )
    }

    /** Resolves the exact runtime values used by both the Tune panel and Load. */
    fun resolve(
        profile: EntryRuntimeProfile,
        stored: ModelRuntimeSettings?,
    ): ResolvedModelRuntimeSettings = RuntimeSettingsResolver.resolve(
        stored = stored,
        defaultBackend = profile.defaultBackend,
        defaultContext = profile.defaultContext,
        defaultIncludeVision = profile.defaultIncludeVision,
        engine = profile.engine,
        supportsThinking = profile.supportsThinking,
        isMoe = profile.isMoe,
        streamingEligible = profile.streamingEligible,
        npuSupported = profile.npuSupported,
        maxContext = profile.maxContext,
    )
}

/** Pure file-backed JSON map store: `local_llm/runtime_settings.json`. */
class RuntimeSettingsStore(private val file: File) {
    constructor(context: Context) : this(LocalModelStore.runtimeSettingsFile(context))

    fun load(): Map<String, ModelRuntimeSettings> = readFile(file)

    @Synchronized
    fun put(key: String, settings: ModelRuntimeSettings) {
        val current = readFile(file).toMutableMap()
        if (settings.isDefault) current.remove(key) else current[key] = settings
        writeFile(file, current)
    }

    @Synchronized
    fun replaceAll(settings: Map<String, ModelRuntimeSettings>) {
        writeFile(file, settings.filterValues { !it.isDefault })
    }

    companion object {
        private val lock = Any()

        fun readFile(file: File): Map<String, ModelRuntimeSettings> {
            if (!file.isFile) return emptyMap()
            return readText(runCatching { file.readText() }.getOrDefault(""))
        }

        fun writeFile(file: File, settings: Map<String, ModelRuntimeSettings>) {
            val text = encode(settings)
            synchronized(lock) {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    file.writeText(text)
                    tmp.delete()
                }
            }
        }

        fun readText(text: String): Map<String, ModelRuntimeSettings> {
            if (text.isBlank()) return emptyMap()
            return runCatching {
                val root = JSONObject(text)
                // Accept either a top-level key->settings object or {"settings": {...}}.
                val map = root.optJSONObject("settings") ?: root
                val out = LinkedHashMap<String, ModelRuntimeSettings>()
                map.keys().forEach { key ->
                    val obj = map.optJSONObject(key) ?: return@forEach
                    runCatching { ModelRuntimeSettings.fromJson(obj) }
                        .getOrNull()
                        ?.takeIf { !it.isDefault }
                        ?.let { out[key] = it }
                }
                out
            }.getOrDefault(emptyMap())
        }

        fun encode(settings: Map<String, ModelRuntimeSettings>): String {
            val root = JSONObject()
            settings.toSortedMap().forEach { (key, value) ->
                if (!value.isDefault) root.put(key, value.toJson())
            }
            return root.toString(2)
        }
    }
}
