package com.termfold.app.llm

import java.util.Locale
import kotlin.math.roundToInt

/** One selectable parameter-size option inside a grouped model family card. */
data class FamilySizeOption(
    val label: String,
    val cards: List<LocalModelCatalogEntry>,
)

/**
 * One grouped family card: all sizes/flavors/quantizations for one engine + model family.
 * Pure data so grouping, deduplication and device-RAM/storage filtering are unit-testable.
 */
data class ModelFamilyGroup(
    val key: String,
    val engine: EngineKind,
    val family: String,
    val cards: List<LocalModelCatalogEntry>,
) {
    val sizeOptions: List<FamilySizeOption>
        get() = cards.groupBy(ModelFamilyGrouping::sizeLabel)
            .map { (label, entries) ->
                FamilySizeOption(label, entries.sortedWith(compareBy({ ModelFamilyGrouping.flavorSortKey(it) }, { it.name })))
            }
            .sortedWith(compareBy({ ModelFamilyGrouping.sizeSortKey(it.label) }, { it.label }))

    val flavorLabels: List<String>
        get() = cards.map(ModelFamilyGrouping::flavorLabel).distinct()
}

object ModelFamilyGrouping {
    private val sizeRegex = Regex(
        """(?i)\b(\d+(?:\.\d+)?\s*B)(?:[\s-]+A(\d+(?:\.\d+)?)\s*B)?\b""",
    )
    private val expertSizeRegex = Regex("""(?i)\b(E\d+(?:\.\d+)?\s*B)\b""")

    private val forbiddenMediaKeywords = listOf(
        "flux", "stable-diffusion", "whisper", "music", "audio", "video",
        "image-gen", "text-to-image", "text-to-video", "image-to-video", "tts", "speech",
    )

    fun sanitize(entries: List<LocalModelCatalogEntry>): List<LocalModelCatalogEntry> =
        entries.mapNotNull { entry ->
            val haystack = "${entry.id} ${entry.name} ${entry.summary}".lowercase(Locale.US)
            if (forbiddenMediaKeywords.any { haystack.contains(it) }) return@mapNotNull null
            val cleanVariants = entry.variants.mapNotNull { variant ->
                val files = variant.files.filterNot { it.relativePath.endsWith(".task", ignoreCase = true) }
                val mmproj = variant.mmprojFile?.takeIf {
                    !it.relativePath.endsWith(".task", ignoreCase = true)
                }
                if (files.isEmpty()) null else variant.copy(files = files, mmprojFile = mmproj)
            }
            if (cleanVariants.isEmpty()) null else entry.copy(variants = cleanVariants)
        }

    /** Drops duplicate catalog rows (for example the same Hugging Face repo in curated + live). */
    fun dedupe(entries: List<LocalModelCatalogEntry>): List<LocalModelCatalogEntry> {
        val seenUrls = HashSet<String>()
        val seenIds = HashSet<String>()
        val out = ArrayList<LocalModelCatalogEntry>(entries.size)
        for (entry in entries) {
            val urlKey = entry.sourceUrl.trim().trimEnd('/').lowercase(Locale.US)
            val idKey = entry.id.trim().lowercase(Locale.US)
            if ((urlKey.isNotEmpty() && !seenUrls.add(urlKey)) || !seenIds.add(idKey)) continue
            out += entry
        }
        return out
    }

    fun group(
        entries: List<LocalModelCatalogEntry>,
        allowedEngines: Set<EngineKind>? = null,
    ): List<ModelFamilyGroup> =
        dedupe(sanitize(entries))
            .filter { allowedEngines == null || it.engine in allowedEngines }
            .groupBy { it.engine to it.family.trim().ifBlank { it.engine.displayName } }
            .map { (key, cards) ->
                val (engine, family) = key
                ModelFamilyGroup(
                    key = "${engine.name}:${family.lowercase(Locale.US)}",
                    engine = engine,
                    family = family,
                    cards = cards.sortedWith(
                        compareBy(
                            { sizeSortKey(sizeLabel(it)) },
                            { flavorSortKey(it) },
                            { it.name.lowercase(Locale.US) },
                        ),
                    ),
                )
            }
            .sortedWith(compareBy({ it.engine.ordinal }, { it.family.lowercase(Locale.US) }))

    fun sizeLabel(entry: LocalModelCatalogEntry): String {
        val text = "${entry.name} ${entry.id}"
        expertSizeRegex.find(text)?.groupValues?.get(1)?.let { return it.replace(" ", "").uppercase(Locale.US) }
        val match = sizeRegex.find(text) ?: return "Standard"
        val primary = match.groupValues[1].replace(" ", "").uppercase(Locale.US)
        val active = match.groupValues.getOrNull(2).orEmpty()
        return if (active.isNotBlank()) "$primary-A${active.uppercase(Locale.US)}B" else primary
    }

    fun sizeSortKey(label: String): Double {
        val match = Regex("""(\d+(?:\.\d+)?)|E(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
            .find(label) ?: return Double.MAX_VALUE
        return match.groupValues.getOrNull(1).orEmpty().ifBlank { match.groupValues.getOrNull(2).orEmpty() }
            .toDoubleOrNull() ?: Double.MAX_VALUE
    }

    fun flavorLabel(entry: LocalModelCatalogEntry): String {
        val haystack = "${entry.id} ${entry.name}".lowercase(Locale.US)
        return when {
            haystack.contains("abliterated") -> "Abliterated"
            haystack.contains("uncensored") -> "Uncensored"
            haystack.contains("thinking") -> "Thinking"
            haystack.contains("devstral") -> "Devstral"
            haystack.contains("coder") && !entry.family.lowercase(Locale.US).contains("coder") -> "Coder"
            haystack.contains("base") && !haystack.contains("database") -> "Base"
            entry.supportsVision && (haystack.contains("vision") || haystack.contains("vl")) -> "Vision"
            haystack.contains("instruct") || Regex("""\bit\b""").containsMatchIn(haystack) -> "Instruct"
            else -> "Standard"
        }
    }

    fun flavorSortKey(entry: LocalModelCatalogEntry): Int = when (flavorLabel(entry)) {
        "Standard", "Instruct" -> 0
        "Abliterated", "Uncensored" -> 1
        else -> 2
    }

    fun cardsFor(
        group: ModelFamilyGroup,
        sizeLabel: String?,
        flavorLabel: String?,
    ): List<LocalModelCatalogEntry> {
        val sized = group.cards.filter {
            (sizeLabel == null || sizeLabel.isBlank() || ModelFamilyGrouping.sizeLabel(it) == sizeLabel)
        }
        val flavored = sized.filter {
            (flavorLabel == null || flavorLabel.isBlank() || ModelFamilyGrouping.flavorLabel(it) == flavorLabel)
        }
        return flavored.ifEmpty { sized }.ifEmpty { group.cards }
    }

    fun sizeBytes(entry: LocalModelCatalogEntry, variant: LocalModelVariant, includeMmproj: Boolean): Long =
        variant.sizeBytes + if (includeMmproj) variant.mmprojSizeBytes else 0L

    fun isMoe(
        entry: LocalModelCatalogEntry,
        modelBytes: Long,
        totalRamBytes: Long = 0L,
    ): Boolean = MoeDetector.isMoeModel(
        name = "${entry.name} ${entry.id}",
        tags = entry.tags,
        engine = entry.engine,
        modelBytes = modelBytes,
        totalRamBytes = totalRamBytes,
        metadataMoe = entry.isMoe,
        expertCount = entry.expertCount,
    )

    fun isMoeStreamingEligible(
        entry: LocalModelCatalogEntry,
        modelBytes: Long,
        totalRamBytes: Long,
        availableStorageBytes: Long,
    ): Boolean = MoeDetector.streamingEligible(
        isMoe = isMoe(entry, modelBytes, totalRamBytes),
        totalRamBytes = totalRamBytes,
        availableStorageBytes = availableStorageBytes,
        modelBytes = modelBytes,
    )

    fun estimatedRamBytes(
        entry: LocalModelCatalogEntry,
        variant: LocalModelVariant,
        includeMmproj: Boolean,
        contextSize: Int = entry.defaultContext,
        totalRamBytes: Long = 0L,
        moeStreaming: Boolean = false,
    ): Long {
        val bytes = sizeBytes(entry, variant, includeMmproj)
        val resident = if (moeStreaming && isMoe(entry, bytes, totalRamBytes)) {
            MoeDetector.residentEstimateBytes(bytes)
        } else {
            bytes
        }
        val kv = PreflightGuard.defaultKvBytesPerToken(entry.engine) * contextSize.coerceAtLeast(1).toLong()
        return resident + kv + PreflightGuard.DEFAULT_RUNTIME_OVERHEAD_BYTES
    }

    /**
     * True when this option can plausibly run on the device. Sparse MoE models (30B-A3B, 35B-A3B,
     * ...) are kept when the device has >=12 GB RAM and enough storage for disk streaming; the UI
     * then shows the MoE Stream badge. Zero/unknown device stats keep everything visible.
     */
    fun fitsDevice(
        entry: LocalModelCatalogEntry,
        variant: LocalModelVariant,
        totalRamBytes: Long,
        availableStorageBytes: Long,
        includeMmproj: Boolean = false,
        contextSize: Int = entry.defaultContext,
    ): Boolean {
        val bytes = sizeBytes(entry, variant, includeMmproj)
        val unknown = totalRamBytes <= 0L && availableStorageBytes <= 0L
        if (unknown) return true
        if (availableStorageBytes > 0L &&
            availableStorageBytes < bytes + PreflightGuard.DEFAULT_STORAGE_HEADROOM_BYTES
        ) {
            return false
        }
        if (totalRamBytes <= 0L) return true
        val storageForStreaming = if (availableStorageBytes > 0L) availableStorageBytes else Long.MAX_VALUE
        if (isMoeStreamingEligible(entry, bytes, totalRamBytes, storageForStreaming)) return true
        val preflight = PreflightGuard.check(
            PreflightRequest(
                modelBytes = bytes,
                contextSize = contextSize,
                availableRamBytes = totalRamBytes,
                availableStorageBytes = maxOf(availableStorageBytes, bytes + PreflightGuard.DEFAULT_STORAGE_HEADROOM_BYTES),
                kvBytesPerToken = PreflightGuard.defaultKvBytesPerToken(entry.engine),
                totalRamBytes = totalRamBytes,
                moeStreaming = false,
            ),
        )
        return preflight.totalRamOk
    }

    /** Builds the quant pill list for a selected card, hiding options that cannot fit the device. */
    fun fittingVariants(
        entry: LocalModelCatalogEntry,
        totalRamBytes: Long,
        availableStorageBytes: Long,
        includeMmproj: Boolean,
    ): List<LocalModelVariant> = entry.variants.filter {
        fitsDevice(entry, it, totalRamBytes, availableStorageBytes, includeMmproj)
    }

    fun estimatedContext(value: Int): Int = ((value / 512.0).roundToInt() * 512).coerceIn(2048, 16384)
}
