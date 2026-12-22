package com.termfold.app.llm

import java.util.Locale

/** One downloadable file of a curated model (single file, or every file of an MNN folder). */
data class CatalogFile(
    val relativePath: String,
    val url: String,
    val sizeBytes: Long,
)

/** A selectable quantization / package for a curated local model. */
data class LocalModelVariant(
    val id: String,
    val label: String,
    val files: List<CatalogFile>,
    val mmprojFile: CatalogFile? = null,
    val note: String = "",
) {
    val sizeBytes: Long get() = files.sumOf { it.sizeBytes }
    val mmprojSizeBytes: Long get() = mmprojFile?.sizeBytes ?: 0L
    val totalBytesWithMmproj: Long get() = sizeBytes + mmprojSizeBytes
}

/** A hand-curated offline coding model card. Weights are downloaded on demand, never bundled. */
data class LocalModelCatalogEntry(
    val id: String,
    val name: String,
    val family: String,
    val engine: EngineKind,
    val summary: String,
    val variants: List<LocalModelVariant>,
    val supportsVision: Boolean = false,
    val defaultContext: Int = 4096,
    val maxContext: Int = 16384,
    val defaultBackend: BackendPreference = BackendPreference.CPU,
    val license: String,
    val sourceUrl: String,
    val tags: List<String> = emptyList(),
) {
    fun variant(id: String?): LocalModelVariant? = variants.firstOrNull { it.id == id } ?: variants.firstOrNull()
}

/**
 * Pure model-format detection used by SAF import and unit tests:
 *
 *  - `.gguf` -> llama.cpp;
 *  - `.litertlm` / `.task` -> LiteRT-LM;
 *  - `.mnn` or a folder carrying `llm_config.json` -> MNN.
 */
object ModelFormatDetector {

    const val MNN_CONFIG = "llm_config.json"

    fun detectFile(nameOrPath: String): EngineKind? {
        val name = nameOrPath.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.US)
        return when {
            name.endsWith(".gguf") -> EngineKind.LLAMA_CPP
            name.endsWith(".litertlm") || name.endsWith(".task") -> EngineKind.LITERT_LM
            name.endsWith(".mnn") -> EngineKind.MNN
            else -> null
        }
    }

    /** Detects a chosen folder from its relative file names. `llm_config.json` wins for MNN. */
    fun detectFolder(fileNames: Collection<String>): EngineKind? {
        val normalized = fileNames.map {
            it.replace('\\', '/').trimStart('/').lowercase(Locale.US)
        }
        if (normalized.any { it == MNN_CONFIG || it.endsWith("/$MNN_CONFIG") }) {
            return EngineKind.MNN
        }
        val detected = normalized.mapNotNull(::detectFile).toSet()
        return when {
            EngineKind.LLAMA_CPP in detected -> EngineKind.LLAMA_CPP
            EngineKind.LITERT_LM in detected -> EngineKind.LITERT_LM
            EngineKind.MNN in detected -> EngineKind.MNN
            else -> null
        }
    }

    fun describe(engine: EngineKind): String = when (engine) {
        EngineKind.LLAMA_CPP -> ".gguf llama.cpp"
        EngineKind.LITERT_LM -> ".litertlm / .task LiteRT-LM"
        EngineKind.MNN -> "MNN folder (llm_config.json)"
    }
}

/**
 * Curated offline coding models. Only text/code models plus optional screenshot vision models are
 * listed — no image, audio, video or music generation models.
 */
object LocalModelsCatalog {

    private fun gguf(repo: String, file: String, sizeBytes: Long): CatalogFile =
        CatalogFile(file, "https://huggingface.co/$repo/resolve/main/$file", sizeBytes)

    private fun mnnFile(repo: String, path: String, sizeBytes: Long): CatalogFile =
        CatalogFile(path, "https://huggingface.co/$repo/resolve/main/$path", sizeBytes)

    private val qwen05b = "bartowski/Qwen2.5-Coder-0.5B-Instruct-GGUF"
    private val qwen15b = "bartowski/Qwen2.5-Coder-1.5B-Instruct-GGUF"
    private val qwen3b = "bartowski/Qwen2.5-Coder-3B-Instruct-GGUF"
    private val qwen7b = "bartowski/Qwen2.5-Coder-7B-Instruct-GGUF"
    private val gemma4e2bGguf = "unsloth/gemma-4-E2B-it-GGUF"
    private val gemma4e2bLitert = "litert-community/gemma-4-E2B-it-litert-lm"
    private val gemma4e4bLitert = "litert-community/gemma-4-E4B-it-litert-lm"
    private val mnn15b = "taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN"
    private val mnn7b = "taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN"

    val models: List<LocalModelCatalogEntry> = listOf(
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-0.5b",
            name = "Qwen2.5-Coder 0.5B Instruct",
            family = "Qwen2.5 Coder",
            engine = EngineKind.LLAMA_CPP,
            summary = "Tiny coding model for quick edits, completions and low-RAM phones.",
            variants = listOf(
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        gguf(qwen05b, "Qwen2.5-Coder-0.5B-Instruct-Q4_K_M.gguf", 397_808_288L),
                    ),
                ),
                LocalModelVariant(
                    id = "q8_0",
                    label = "Q8_0",
                    files = listOf(
                        gguf(qwen05b, "Qwen2.5-Coder-0.5B-Instruct-Q8_0.gguf", 531_068_576L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/$qwen05b",
            tags = listOf("Fast", "Low RAM"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-1.5b",
            name = "Qwen2.5-Coder 1.5B Instruct",
            family = "Qwen2.5 Coder",
            engine = EngineKind.LLAMA_CPP,
            summary = "Balanced everyday coding model: strong code Q&A, patches and small refactors.",
            variants = listOf(
                LocalModelVariant(
                    id = "q3_k_m",
                    label = "Q3_K_M",
                    files = listOf(
                        gguf(qwen15b, "Qwen2.5-Coder-1.5B-Instruct-Q3_K_M.gguf", 824_178_976L),
                    ),
                ),
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        gguf(qwen15b, "Qwen2.5-Coder-1.5B-Instruct-Q4_K_M.gguf", 986_048_800L),
                    ),
                ),
                LocalModelVariant(
                    id = "q5_k_m",
                    label = "Q5_K_M",
                    files = listOf(
                        gguf(qwen15b, "Qwen2.5-Coder-1.5B-Instruct-Q5_K_M.gguf", 1_125_050_656L),
                    ),
                ),
                LocalModelVariant(
                    id = "q8_0",
                    label = "Q8_0",
                    files = listOf(
                        gguf(qwen15b, "Qwen2.5-Coder-1.5B-Instruct-Q8_0.gguf", 1_646_573_344L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/$qwen15b",
            tags = listOf("Recommended"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-3b",
            name = "Qwen2.5-Coder 3B Instruct",
            family = "Qwen2.5 Coder",
            engine = EngineKind.LLAMA_CPP,
            summary = "Bigger coder with stronger multi-file understanding; needs a 6 GB+ phone.",
            variants = listOf(
                LocalModelVariant(
                    id = "q3_k_m",
                    label = "Q3_K_M",
                    files = listOf(
                        gguf(qwen3b, "Qwen2.5-Coder-3B-Instruct-Q3_K_M.gguf", 1_590_476_032L),
                    ),
                ),
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        gguf(qwen3b, "Qwen2.5-Coder-3B-Instruct-Q4_K_M.gguf", 1_929_903_360L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/$qwen3b",
            tags = listOf("Stronger coding"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-7b",
            name = "Qwen2.5-Coder 7B Instruct",
            family = "Qwen2.5 Coder",
            engine = EngineKind.LLAMA_CPP,
            summary = "High-quality coding model for flagship phones with ample free RAM.",
            variants = listOf(
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        gguf(qwen7b, "Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf", 4_683_074_336L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/$qwen7b",
            tags = listOf("Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-4-e2b",
            name = "Gemma 4 E2B",
            family = "Gemma 4",
            engine = EngineKind.LITERT_LM,
            summary = "Google LiteRT-LM mobile package with optional screenshot vision input.",
            variants = listOf(
                LocalModelVariant(
                    id = "litertlm",
                    label = "LiteRT-LM",
                    files = listOf(
                        CatalogFile(
                            "gemma-4-E2B-it.litertlm",
                            "https://huggingface.co/$gemma4e2bLitert/resolve/main/gemma-4-E2B-it.litertlm",
                            2_481_831_936L,
                        ),
                    ),
                    note = "Auto / CPU / GPU / NPU selectable",
                ),
            ),
            supportsVision = true,
            maxContext = 16384,
            defaultBackend = BackendPreference.AUTO,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/$gemma4e2bLitert",
            tags = listOf("Vision", "Screenshot debugging"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-4-e4b",
            name = "Gemma 4 E4B",
            family = "Gemma 4",
            engine = EngineKind.LITERT_LM,
            summary = "Larger Gemma 4 LiteRT-LM package for harder coding tasks, with screenshot vision.",
            variants = listOf(
                LocalModelVariant(
                    id = "litertlm",
                    label = "LiteRT-LM",
                    files = listOf(
                        CatalogFile(
                            "gemma-4-E4B-it.litertlm",
                            "https://huggingface.co/$gemma4e4bLitert/resolve/main/gemma-4-E4B-it.litertlm",
                            3_486_040_064L,
                        ),
                    ),
                    note = "Needs a flagship phone",
                ),
            ),
            supportsVision = true,
            maxContext = 16384,
            defaultBackend = BackendPreference.AUTO,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/$gemma4e4bLitert",
            tags = listOf("Vision", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-4-e2b-gguf",
            name = "Gemma 4 E2B GGUF + mmproj",
            family = "Gemma 4",
            engine = EngineKind.LLAMA_CPP,
            summary = "GGUF build for llama.cpp; the optional +mmproj downloads the vision projector.",
            variants = listOf(
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        gguf(gemma4e2bGguf, "gemma-4-E2B-it-Q4_K_M.gguf", 3_106_738_272L),
                    ),
                    mmprojFile = gguf(gemma4e2bGguf, "mmproj-F16.gguf", 985_654_080L),
                    note = "+mmproj optional (985 MB); LiteRT-LM card handles images",
                ),
            ),
            supportsVision = true,
            maxContext = 16384,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/$gemma4e2bGguf",
            tags = listOf("+mmproj", "Vision projector"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-1.5b-mnn",
            name = "Qwen2.5-Coder 1.5B MNN",
            family = "Qwen2.5 Coder",
            engine = EngineKind.MNN,
            summary = "Alibaba MNN-LLM folder (llm_config.json + weights) with CPU/OpenCL and thread control.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        mnnFile(mnn15b, "config.json", 463L),
                        mnnFile(mnn15b, "configuration.json", 46L),
                        mnnFile(mnn15b, "export_args.json", 1_127L),
                        mnnFile(mnn15b, "llm.mnn", 1_243_656L),
                        mnnFile(mnn15b, "llm.mnn.json", 2_987_082L),
                        mnnFile(mnn15b, "llm.mnn.weight", 869_191_922L),
                        mnnFile(mnn15b, "llm_config.json", 3_158L),
                        mnnFile(mnn15b, "refresh_metadata.json", 21_987L),
                        mnnFile(mnn15b, "tokenizer.mtok", 4_109_683L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/$mnn15b",
            tags = listOf("MNN", "OpenCL"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-7b-mnn",
            name = "Qwen2.5-Coder 7B MNN",
            family = "Qwen2.5 Coder",
            engine = EngineKind.MNN,
            summary = "7B Qwen coder in MNN-LLM format for flagship devices.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        mnnFile(mnn7b, "config.json", 502L),
                        mnnFile(mnn7b, "embeddings_bf16.bin", 1_089_994_752L),
                        mnnFile(mnn7b, "export_args.json", 1_093L),
                        mnnFile(mnn7b, "llm.mnn", 488_928L),
                        mnnFile(mnn7b, "llm.mnn.json", 985_051L),
                        mnnFile(mnn7b, "llm.mnn.weight", 4_421_083_378L),
                        mnnFile(mnn7b, "llm_config.json", 2_905L),
                        mnnFile(mnn7b, "tokenizer.mtok", 4_109_674L),
                    ),
                    note = "Needs a flagship phone",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/$mnn7b",
            tags = listOf("MNN", "Flagship"),
        ),
    )

    fun byId(id: String): LocalModelCatalogEntry? = models.firstOrNull { it.id == id }
}
