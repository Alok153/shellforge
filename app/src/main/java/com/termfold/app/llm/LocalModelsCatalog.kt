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
    /** Explicit genuine MoE metadata from GGUF/Hugging Face/catalog adapters. */
    val isMoe: Boolean = false,
    /** Number of routed experts when known; >1 marks a genuine sparse MoE model. */
    val expertCount: Int = 0,
) {
    fun variant(id: String?): LocalModelVariant? = variants.firstOrNull { it.id == id } ?: variants.firstOrNull()
}

/**
 * Pure model-format detection used by SAF import and unit tests:
 *
 *  - `.gguf` -> llama.cpp;
 *  - `.litertlm` -> LiteRT-LM;
 *  - `.mnn` or a folder carrying `llm_config.json` -> MNN.
 */
object ModelFormatDetector {

    const val MNN_CONFIG = "llm_config.json"

    fun detectFile(nameOrPath: String): EngineKind? {
        val name = nameOrPath.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.US)
        return when {
            name.endsWith(".gguf") -> EngineKind.LLAMA_CPP
            name.endsWith(".litertlm") -> EngineKind.LITERT_LM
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
        EngineKind.LITERT_LM -> ".litertlm LiteRT-LM"
        EngineKind.MNN -> "MNN folder (llm_config.json)"
    }
}

/**
 * Curated offline coding models. Only text/code models plus optional screenshot vision models are
 * listed — no image, audio, video or music generation models.
 */
object LocalModelsCatalog {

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
                        CatalogFile("Qwen2.5-Coder-0.5B-Instruct-Q4_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-0.5B-Instruct-Q4_K_M.gguf", 397_808_288L),
                    ),
                ),
                LocalModelVariant(
                    id = "q8_0",
                    label = "Q8_0",
                    files = listOf(
                        CatalogFile("Qwen2.5-Coder-0.5B-Instruct-Q8_0.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-0.5B-Instruct-Q8_0.gguf", 531_068_576L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-0.5B-Instruct-GGUF",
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
                        CatalogFile("Qwen2.5-Coder-1.5B-Instruct-Q3_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-1.5B-Instruct-Q3_K_M.gguf", 824_178_976L),
                    ),
                ),
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        CatalogFile("Qwen2.5-Coder-1.5B-Instruct-Q4_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-1.5B-Instruct-Q4_K_M.gguf", 986_048_800L),
                    ),
                ),
                LocalModelVariant(
                    id = "q5_k_m",
                    label = "Q5_K_M",
                    files = listOf(
                        CatalogFile("Qwen2.5-Coder-1.5B-Instruct-Q5_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-1.5B-Instruct-Q5_K_M.gguf", 1_125_050_656L),
                    ),
                ),
                LocalModelVariant(
                    id = "q8_0",
                    label = "Q8_0",
                    files = listOf(
                        CatalogFile("Qwen2.5-Coder-1.5B-Instruct-Q8_0.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-1.5B-Instruct-Q8_0.gguf", 1_646_573_344L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-1.5B-Instruct-GGUF",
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
                        CatalogFile("Qwen2.5-Coder-3B-Instruct-Q3_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-3B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-3B-Instruct-Q3_K_M.gguf", 1_590_476_032L),
                    ),
                ),
                LocalModelVariant(
                    id = "q4_k_m",
                    label = "Q4_K_M",
                    files = listOf(
                        CatalogFile("Qwen2.5-Coder-3B-Instruct-Q4_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-3B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-3B-Instruct-Q4_K_M.gguf", 1_929_903_360L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-3B-Instruct-GGUF",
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
                        CatalogFile("Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf", "https://huggingface.co/bartowski/Qwen2.5-Coder-7B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf", 4_683_074_336L),
                    ),
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-7B-Instruct-GGUF",
            tags = listOf("Flagship"),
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
                        CatalogFile("gemma-4-E2B-it-Q4_K_M.gguf", "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf", 3_106_738_272L),
                    ),
                    mmprojFile = CatalogFile("mmproj-F16.gguf", "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/mmproj-F16.gguf", 985_654_080L),
                    note = "+mmproj optional (985 MB); LiteRT-LM card handles images",
                ),
            ),
            supportsVision = true,
            maxContext = 16384,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF",
            tags = listOf("+mmproj", "Vision projector"),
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
                        CatalogFile("gemma-4-E2B-it.litertlm", "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm", 2481831936L),
                    ),
                    note = "Auto / CPU / GPU / NPU selectable",
                ),
                LocalModelVariant(
                    id = "web",
                    label = "Web / CPU",
                    files = listOf(
                        CatalogFile("gemma-4-E2B-it-web.litertlm", "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it-web.litertlm", 2008432640L),
                    ),
                    note = "Smaller web/CPU package",
                ),
                LocalModelVariant(
                    id = "gpu",
                    label = "GPU",
                    files = listOf(
                        CatalogFile("gemma-4-E2B-it-gpu.litertlm", "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it-gpu.litertlm", 2386877044L),
                    ),
                    note = "GPU-prioritized package",
                ),
            ),
            supportsVision = true,
            maxContext = 16384,
            defaultBackend = BackendPreference.AUTO,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm",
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
                        CatalogFile("gemma-4-E4B-it.litertlm", "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm", 3486040064L),
                    ),
                    note = "Needs a flagship phone",
                ),
                LocalModelVariant(
                    id = "web",
                    label = "Web / CPU",
                    files = listOf(
                        CatalogFile("gemma-4-E4B-it-web.litertlm", "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it-web.litertlm", 2969059328L),
                    ),
                    note = "Smaller web/CPU package",
                ),
                LocalModelVariant(
                    id = "gpu",
                    label = "GPU",
                    files = listOf(
                        CatalogFile("gemma-4-E4B-it-gpu.litertlm", "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it-gpu.litertlm", 3357796980L),
                    ),
                    note = "GPU-prioritized package",
                ),
            ),
            supportsVision = true,
            maxContext = 16384,
            defaultBackend = BackendPreference.AUTO,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm",
            tags = listOf("Vision", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-3n-e2b-litert",
            name = "Gemma 3n E2B",
            family = "Gemma 3n",
            engine = EngineKind.LITERT_LM,
            summary = "Gemma 3n E2B LiteRT-LM package with optional screenshot vision for UI debugging.",
            variants = listOf(
                LocalModelVariant(
                    id = "int4",
                    label = "LiteRT-LM int4",
                    files = listOf(
                        CatalogFile("gemma-3n-E2B-it-int4.litertlm", "https://huggingface.co/google/gemma-3n-E2B-it-litert-lm/resolve/main/gemma-3n-E2B-it-int4.litertlm", 3655827456L),
                    ),
                    note = "Portable int4 package",
                ),
                LocalModelVariant(
                    id = "int4_web",
                    label = "Web / CPU",
                    files = listOf(
                        CatalogFile("gemma-3n-E2B-it-int4-Web.litertlm", "https://huggingface.co/google/gemma-3n-E2B-it-litert-lm/resolve/main/gemma-3n-E2B-it-int4-Web.litertlm", 3038117888L),
                    ),
                    note = "Smaller web/CPU package",
                ),
            ),
            supportsVision = true,
            maxContext = 8192,
            defaultBackend = BackendPreference.AUTO,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/google/gemma-3n-E2B-it-litert-lm",
            tags = listOf("Vision", "LiteRT-LM"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-3n-e4b-litert",
            name = "Gemma 3n E4B",
            family = "Gemma 3n",
            engine = EngineKind.LITERT_LM,
            summary = "Gemma 3n E4B LiteRT-LM package with optional screenshot vision for UI debugging.",
            variants = listOf(
                LocalModelVariant(
                    id = "int4",
                    label = "LiteRT-LM int4",
                    files = listOf(
                        CatalogFile("gemma-3n-E4B-it-int4.litertlm", "https://huggingface.co/google/gemma-3n-E4B-it-litert-lm/resolve/main/gemma-3n-E4B-it-int4.litertlm", 4919541760L),
                    ),
                    note = "Portable int4 package",
                ),
                LocalModelVariant(
                    id = "int4_web",
                    label = "Web / CPU",
                    files = listOf(
                        CatalogFile("gemma-3n-E4B-it-int4-Web.litertlm", "https://huggingface.co/google/gemma-3n-E4B-it-litert-lm/resolve/main/gemma-3n-E4B-it-int4-Web.litertlm", 4275044352L),
                    ),
                    note = "Smaller web/CPU package",
                ),
            ),
            supportsVision = true,
            maxContext = 8192,
            defaultBackend = BackendPreference.AUTO,
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/google/gemma-3n-E4B-it-litert-lm",
            tags = listOf("Vision", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-1.5b-litert",
            name = "Qwen2.5 1.5B LiteRT-LM",
            family = "Qwen2.5",
            engine = EngineKind.LITERT_LM,
            summary = "Qwen2.5 1.5B Instruct packaged as .litertlm for LiteRT-LM.",
            variants = listOf(
                LocalModelVariant(
                    id = "q8_ekv4096",
                    label = "Q8 · 4K KV",
                    files = listOf(
                        CatalogFile("Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm", "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm", 1597922856L),
                    ),
                    note = "Recommended quantized package",
                ),
                LocalModelVariant(
                    id = "f32_ekv4096",
                    label = "F32 · 4K KV",
                    files = listOf(
                        CatalogFile("Qwen2.5-1.5B-Instruct_multi-prefill-seq_f32_ekv4096.litertlm", "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_f32_ekv4096.litertlm", 6182436864L),
                    ),
                    note = "Full-precision package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct",
            tags = listOf("LiteRT-LM", "Recommended"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-1.5b-litert",
            name = "Qwen2.5-Coder 1.5B LiteRT-LM",
            family = "Qwen2.5 Coder",
            engine = EngineKind.LITERT_LM,
            summary = "Qwen2.5-Coder 1.5B Instruct packaged as .litertlm for LiteRT-LM.",
            variants = listOf(
                LocalModelVariant(
                    id = "int4",
                    label = "LiteRT-LM int4",
                    files = listOf(
                        CatalogFile("Qwen2.5-Coder-1.5B-Instruct_int4.litertlm", "https://huggingface.co/litert-community/Qwen2.5-Coder-1.5B-Instruct/resolve/main/Qwen2.5-Coder-1.5B-Instruct_int4.litertlm", 1118076928L),
                    ),
                    note = "Code-tuned package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/Qwen2.5-Coder-1.5B-Instruct",
            tags = listOf("LiteRT-LM", "Coding"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-3b-litert",
            name = "Qwen2.5-Coder 3B LiteRT-LM",
            family = "Qwen2.5 Coder",
            engine = EngineKind.LITERT_LM,
            summary = "Qwen2.5-Coder 3B Instruct packaged as .litertlm for LiteRT-LM.",
            variants = listOf(
                LocalModelVariant(
                    id = "int4",
                    label = "LiteRT-LM",
                    files = listOf(
                        CatalogFile("Qwen2.5_Coder_3B_It.litertlm", "https://huggingface.co/litert-community/Qwen2.5-Coder-3B-Instruct/resolve/main/Qwen2.5_Coder_3B_It.litertlm", 3433083824L),
                    ),
                    note = "Needs a 6 GB+ phone",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/Qwen2.5-Coder-3B-Instruct",
            tags = listOf("LiteRT-LM", "Coding"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-0.6b-litert",
            name = "Qwen3 0.6B LiteRT-LM",
            family = "Qwen3",
            engine = EngineKind.LITERT_LM,
            summary = "Qwen3 0.6B .litertlm package for fast local coding chats.",
            variants = listOf(
                LocalModelVariant(
                    id = "standard",
                    label = "LiteRT-LM",
                    files = listOf(
                        CatalogFile("Qwen3-0.6B.litertlm", "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm", 613722264L),
                    ),
                    note = "Standard package",
                ),
                LocalModelVariant(
                    id = "dynamic_int4",
                    label = "Dynamic int4",
                    files = listOf(
                        CatalogFile("Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm", "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm", 343490560L),
                    ),
                    note = "Smaller dynamic int4 package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/Qwen3-0.6B",
            tags = listOf("LiteRT-LM", "Fast"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-1.7b-litert",
            name = "Qwen3 1.7B LiteRT-LM",
            family = "Qwen3",
            engine = EngineKind.LITERT_LM,
            summary = "Qwen3 1.7B .litertlm package balancing speed and reasoning.",
            variants = listOf(
                LocalModelVariant(
                    id = "standard",
                    label = "LiteRT-LM",
                    files = listOf(
                        CatalogFile("Qwen3_1.7B.litertlm", "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/main/Qwen3_1.7B.litertlm", 1754890240L),
                    ),
                    note = "Standard package",
                ),
                LocalModelVariant(
                    id = "dynamic_int4",
                    label = "Dynamic int4",
                    files = listOf(
                        CatalogFile("Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", 977184032L),
                    ),
                    note = "Smaller dynamic int4 package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/Qwen3-1.7B",
            tags = listOf("LiteRT-LM", "Recommended"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-4b-litert",
            name = "Qwen3 4B LiteRT-LM",
            family = "Qwen3",
            engine = EngineKind.LITERT_LM,
            summary = "Qwen3 4B .litertlm package with int4 and int8 variants.",
            variants = listOf(
                LocalModelVariant(
                    id = "mixed_int4",
                    label = "Mixed int4",
                    files = listOf(
                        CatalogFile("qwen3_4b_mixed_int4.litertlm", "https://huggingface.co/litert-community/Qwen3-4B/resolve/main/qwen3_4b_mixed_int4.litertlm", 2272935936L),
                    ),
                    note = "Recommended quantized package",
                ),
                LocalModelVariant(
                    id = "channelwise_int8",
                    label = "Channelwise int8",
                    files = listOf(
                        CatalogFile("qwen3_4b_channelwise_int8_float32kv.litertlm", "https://huggingface.co/litert-community/Qwen3-4B/resolve/main/qwen3_4b_channelwise_int8_float32kv.litertlm", 5672367472L),
                    ),
                    note = "Higher precision package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/Qwen3-4B",
            tags = listOf("LiteRT-LM", "Coding"),
        ),
        LocalModelCatalogEntry(
            id = "deepseek-r1-1.5b-litert",
            name = "DeepSeek-R1-Distill-Qwen 1.5B LiteRT-LM",
            family = "DeepSeek R1",
            engine = EngineKind.LITERT_LM,
            summary = "DeepSeek-R1 distilled Qwen 1.5B .litertlm package for local reasoning.",
            variants = listOf(
                LocalModelVariant(
                    id = "q8_ekv4096",
                    label = "Q8 · 4K KV",
                    files = listOf(
                        CatalogFile("DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.litertlm", "https://huggingface.co/litert-community/DeepSeek-R1-Distill-Qwen-1.5B/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.litertlm", 1833451520L),
                    ),
                    note = "Quantized reasoning package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "MIT",
            sourceUrl = "https://huggingface.co/litert-community/DeepSeek-R1-Distill-Qwen-1.5B",
            tags = listOf("LiteRT-LM", "Reasoning"),
        ),
        LocalModelCatalogEntry(
            id = "phi-4-mini-litert",
            name = "Phi-4 Mini LiteRT-LM",
            family = "Phi-4",
            engine = EngineKind.LITERT_LM,
            summary = "Phi-4-mini-instruct packaged as .litertlm for LiteRT-LM.",
            variants = listOf(
                LocalModelVariant(
                    id = "q8_ekv4096",
                    label = "Q8 · 4K KV",
                    files = listOf(
                        CatalogFile("Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm", "https://huggingface.co/litert-community/Phi-4-mini-instruct/resolve/main/Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm", 3910090752L),
                    ),
                    note = "Needs a flagship phone",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "MIT",
            sourceUrl = "https://huggingface.co/litert-community/Phi-4-mini-instruct",
            tags = listOf("LiteRT-LM", "Reasoning"),
        ),
        LocalModelCatalogEntry(
            id = "llama-3.2-1b-litert",
            name = "Llama 3.2 1B LiteRT-LM",
            family = "Llama 3.2",
            engine = EngineKind.LITERT_LM,
            summary = "Llama 3.2 1B Instruct .litertlm package for small local chats.",
            variants = listOf(
                LocalModelVariant(
                    id = "mixed_int4_gpu",
                    label = "Mixed int4 · GPU",
                    files = listOf(
                        CatalogFile("llama3_2_1b_mixed_int4_gpu.litertlm", "https://huggingface.co/litert-community/Llama-3.2-1B/resolve/main/llama3_2_1b_mixed_int4_gpu.litertlm", 963903488L),
                    ),
                    note = "Compact GPU-ready package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Llama 3.2 Community License",
            sourceUrl = "https://huggingface.co/litert-community/Llama-3.2-1B",
            tags = listOf("LiteRT-LM", "Fast"),
        ),
        LocalModelCatalogEntry(
            id = "llama-3.2-3b-litert",
            name = "Llama 3.2 3B LiteRT-LM",
            family = "Llama 3.2",
            engine = EngineKind.LITERT_LM,
            summary = "Llama 3.2 3B Instruct .litertlm package for local coding help.",
            variants = listOf(
                LocalModelVariant(
                    id = "mixed_int4_gpu",
                    label = "Mixed int4 · GPU",
                    files = listOf(
                        CatalogFile("llama3_2_3b_mixed_int4_gpu.litertlm", "https://huggingface.co/litert-community/Llama-3.2-3B/resolve/main/llama3_2_3b_mixed_int4_gpu.litertlm", 2207940608L),
                    ),
                    note = "Needs a 6 GB+ phone",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Llama 3.2 Community License",
            sourceUrl = "https://huggingface.co/litert-community/Llama-3.2-3B",
            tags = listOf("LiteRT-LM", "Recommended"),
        ),
        LocalModelCatalogEntry(
            id = "smollm2-1.7b-litert",
            name = "SmolLM2 1.7B LiteRT-LM",
            family = "SmolLM2",
            engine = EngineKind.LITERT_LM,
            summary = "SmolLM2 1.7B Instruct packed as .litertlm for lightweight local tasks.",
            variants = listOf(
                LocalModelVariant(
                    id = "dynamic_int8",
                    label = "Dynamic int8",
                    files = listOf(
                        CatalogFile("SmolLM2-1_7B-Instruct_dynamic_wi8_afp32.litertlm", "https://huggingface.co/litert-community/SmolLM2-1.7B-Instruct/resolve/main/SmolLM2-1_7B-Instruct_dynamic_wi8_afp32.litertlm", 1730949280L),
                    ),
                    note = "Lightweight package",
                ),
            ),
            maxContext = 8192,
            defaultBackend = BackendPreference.CPU,
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/litert-community/SmolLM2-1.7B-Instruct",
            tags = listOf("LiteRT-LM", "Fast"),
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
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/config.json", 463L),
                        CatalogFile("configuration.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/configuration.json", 46L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/llm.mnn", 1243656L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/llm.mnn.json", 2987082L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/llm.mnn.weight", 869191922L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/llm_config.json", 3158L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN/resolve/main/tokenizer.mtok", 4109683L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-1.5B-Instruct-MNN",
            tags = listOf("MNN", "OpenCL"),
        ),
        LocalModelCatalogEntry(
            id = "qwen2.5-coder-3b-mnn",
            name = "Qwen2.5-Coder 3B MNN",
            family = "Qwen2.5 Coder",
            engine = EngineKind.MNN,
            summary = "Community MNN-LLM build of Qwen2.5-Coder 3B (llm_config.json + weights).",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN/resolve/main/config.json", 210L),
                        CatalogFile("llm.mnn", "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN/resolve/main/llm.mnn", 627648L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN/resolve/main/llm.mnn.json", 1262102L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN/resolve/main/llm.mnn.weight", 1930130882L),
                        CatalogFile("llm_config.json", "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN/resolve/main/llm_config.json", 2932L),
                        CatalogFile("tokenizer.txt", "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN/resolve/main/tokenizer.txt", 3193484L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/DexopT/Qwen2.5-Coder-3B-Instruct-abliterated-MNN",
            tags = listOf("MNN", "Community"),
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
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/config.json", 502L),
                        CatalogFile("embeddings_bf16.bin", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/embeddings_bf16.bin", 1089994752L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/llm.mnn", 488928L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/llm.mnn.json", 985051L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/llm.mnn.weight", 4421083378L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/llm_config.json", 2905L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN/resolve/main/tokenizer.mtok", 4109674L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen2.5-Coder-7B-Instruct-MNN",
            tags = listOf("MNN", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-0.6b-mnn",
            name = "Qwen3 0.6B MNN",
            family = "Qwen3",
            engine = EngineKind.MNN,
            summary = "Smallest Qwen3 MNN-LLM text model for fast on-device coding chats.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN/resolve/main/config.json", 457L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN/resolve/main/llm.mnn", 1285272L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN/resolve/main/llm.mnn.json", 3083058L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN/resolve/main/llm.mnn.weight", 413503970L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN/resolve/main/llm_config.json", 4865L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN/resolve/main/tokenizer.mtok", 4111426L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen3-0.6B-MNN",
            tags = listOf("MNN", "Fast"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-1.7b-mnn",
            name = "Qwen3 1.7B MNN",
            family = "Qwen3",
            engine = EngineKind.MNN,
            summary = "Compact Qwen3 MNN-LLM model balancing speed and reasoning.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/config.json", 457L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm.mnn", 1285272L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm.mnn.json", 3083331L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm.mnn.weight", 1124274658L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm_config.json", 4867L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/tokenizer.mtok", 4111426L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN",
            tags = listOf("MNN", "Recommended"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-4b-mnn",
            name = "Qwen3 4B MNN",
            family = "Qwen3",
            engine = EngineKind.MNN,
            summary = "Mid-size Qwen3 MNN-LLM model for everyday code and agent tasks.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/config.json", 407L),
                        CatalogFile("configuration.json", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/configuration.json", 46L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/llm.mnn", 1337752L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/llm.mnn.json", 3175434L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/llm.mnn.weight", 2458506930L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/llm_config.json", 4868L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/tokenizer.mtok", 4111426L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN",
            tags = listOf("MNN", "Recommended"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-8b-mnn",
            name = "Qwen3 8B MNN",
            family = "Qwen3",
            engine = EngineKind.MNN,
            summary = "8B Qwen3 MNN-LLM model with stronger code reasoning.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/config.json", 463L),
                        CatalogFile("embeddings_bf16.bin", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/embeddings_bf16.bin", 1244659712L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/llm.mnn", 1337752L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/llm.mnn.json", 3175716L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/llm.mnn.weight", 4022949314L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/llm_config.json", 4651L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN/resolve/main/tokenizer.mtok", 4111426L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen3-8B-MNN",
            tags = listOf("MNN", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-14b-mnn",
            name = "Qwen3 14B MNN",
            family = "Qwen3",
            engine = EngineKind.MNN,
            summary = "14B Qwen3 MNN-LLM model for high-RAM phones.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/config.json", 414L),
                        CatalogFile("configuration.json", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/configuration.json", 46L),
                        CatalogFile("embeddings_bf16.bin", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/embeddings_bf16.bin", 1555824640L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/llm.mnn", 1363992L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/llm.mnn.json", 3221439L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/llm.mnn.weight", 7435495466L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/llm_config.json", 4651L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN/resolve/main/tokenizer.mtok", 4111426L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen3-14B-MNN",
            tags = listOf("MNN", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "qwen3-30b-a3b-mnn",
            name = "Qwen3 30B A3B MNN",
            family = "Qwen3",
            engine = EngineKind.MNN,
            summary = "Sparse MoE Qwen3 30B A3B in MNN-LLM format for large-memory devices.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/config.json", 502L),
                        CatalogFile("embeddings_bf16.bin", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/embeddings_bf16.bin", 622329856L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/llm.mnn", 3621360L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/llm.mnn.json", 10636477L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/llm.mnn.weight", 17001034938L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/llm_config.json", 4656L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN/resolve/main/tokenizer.mtok", 4111426L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Apache-2.0",
            sourceUrl = "https://huggingface.co/taobao-mnn/Qwen3-30B-A3B-MNN",
            tags = listOf("MNN", "MoE"),
        ),
        LocalModelCatalogEntry(
            id = "deepseek-r1-1.5b-mnn",
            name = "DeepSeek-R1-Distill-Qwen 1.5B MNN",
            family = "DeepSeek R1",
            engine = EngineKind.MNN,
            summary = "DeepSeek-R1 distilled Qwen 1.5B reasoning model in MNN-LLM format.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/config.json", 547L),
                        CatalogFile("embeddings_int4.bin", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/embeddings_int4.bin", 145858560L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/llm.mnn", 1341960L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/llm.mnn.json", 3292326L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/llm.mnn.weight", 869191922L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/llm_config.json", 2844L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN/resolve/main/tokenizer.mtok", 4109435L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "MIT",
            sourceUrl = "https://huggingface.co/taobao-mnn/DeepSeek-R1-1.5B-Qwen-MNN",
            tags = listOf("MNN", "Reasoning"),
        ),
        LocalModelCatalogEntry(
            id = "deepseek-r1-7b-mnn",
            name = "DeepSeek-R1-Distill-Qwen 7B MNN",
            family = "DeepSeek R1",
            engine = EngineKind.MNN,
            summary = "DeepSeek-R1 distilled Qwen 7B reasoning model in MNN-LLM format.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/config.json", 212L),
                        CatalogFile("configuration.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/configuration.json", 46L),
                        CatalogFile("embeddings_bf16.bin", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/embeddings_bf16.bin", 1089994752L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/llm.mnn", 1342008L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/llm.mnn.json", 3292461L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/llm.mnn.weight", 3543468274L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/llm_config.json", 2637L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN/resolve/main/tokenizer.mtok", 4109435L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "MIT",
            sourceUrl = "https://huggingface.co/taobao-mnn/DeepSeek-R1-7B-Qwen-MNN",
            tags = listOf("MNN", "Reasoning"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-3-1b-mnn",
            name = "Gemma 3 1B MNN",
            family = "Gemma 3",
            engine = EngineKind.MNN,
            summary = "Gemma 3 1B MNN-LLM folder for low-RAM devices.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN/resolve/main/config.json", 210L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN/resolve/main/llm.mnn", 1561024L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN/resolve/main/llm.mnn.json", 995446L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN/resolve/main/llm.mnn.weight", 1042970532L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN/resolve/main/llm_config.json", 2210L),
                        CatalogFile("tokenizer.txt", "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN/resolve/main/tokenizer.txt", 6346065L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/taobao-mnn/gemma-3-1b-it-qat-q4_0-gguf-MNN",
            tags = listOf("MNN", "Fast"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-3-4b-mnn",
            name = "Gemma 3 4B MNN",
            family = "Gemma 3",
            engine = EngineKind.MNN,
            summary = "Gemma 3 4B MNN-LLM folder with multimodal weights for UI debugging.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/config.json", 345L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/llm.mnn", 3580976L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/llm.mnn.json", 1300178L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/llm.mnn.weight", 3352671348L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/llm_config.json", 2496L),
                        CatalogFile("tokenizer.txt", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/tokenizer.txt", 6346065L),
                        CatalogFile("visual.mnn", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/visual.mnn", 403080L),
                        CatalogFile("visual.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn/resolve/main/visual.mnn.weight", 452999448L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/taobao-mnn/gemma-3-4b-it-q4_0-mnn",
            tags = listOf("MNN", "Vision"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-4-e2b-mnn",
            name = "Gemma 4 E2B MNN",
            family = "Gemma 4",
            engine = EngineKind.MNN,
            summary = "Gemma 4 E2B MNN-LLM folder with compact text and visual-projector weights.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("audio.mnn", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/audio.mnn", 1428288L),
                        CatalogFile("audio.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/audio.mnn.weight", 589877376L),
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/config.json", 678L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/llm.mnn", 2276992L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/llm.mnn.json", 4895844L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/llm.mnn.weight", 1436474178L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/llm_config.json", 1415L),
                        CatalogFile("ple_embeddings_int4.bin", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/ple_embeddings_int4.bin", 1468006400L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/tokenizer.mtok", 10068633L),
                        CatalogFile("visual.mnn", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/visual.mnn", 1060528L),
                        CatalogFile("visual.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN/resolve/main/visual.mnn.weight", 225904812L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/taobao-mnn/gemma-4-E2B-it-MNN",
            tags = listOf("MNN", "Vision"),
        ),
        LocalModelCatalogEntry(
            id = "gemma-4-e4b-mnn",
            name = "Gemma 4 E4B MNN",
            family = "Gemma 4",
            engine = EngineKind.MNN,
            summary = "Gemma 4 E4B MNN-LLM folder for larger devices.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("audio.mnn", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/audio.mnn", 1428400L),
                        CatalogFile("audio.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/audio.mnn.weight", 593027200L),
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/config.json", 678L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/llm.mnn", 3585584L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/llm.mnn.json", 7804930L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/llm.mnn.weight", 2936840364L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/llm_config.json", 1416L),
                        CatalogFile("ple_embeddings_int4.bin", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/ple_embeddings_int4.bin", 1761607680L),
                        CatalogFile("tokenizer.mtok", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/tokenizer.mtok", 10068633L),
                        CatalogFile("visual.mnn", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/visual.mnn", 1060528L),
                        CatalogFile("visual.mnn.weight", "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN/resolve/main/visual.mnn.weight", 226744492L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Gemma Terms of Use",
            sourceUrl = "https://huggingface.co/taobao-mnn/gemma-4-E4B-it-MNN",
            tags = listOf("MNN", "Flagship"),
        ),
        LocalModelCatalogEntry(
            id = "llama-3.2-3b-mnn",
            name = "Llama 3.2 3B MNN",
            family = "Llama 3.2",
            engine = EngineKind.MNN,
            summary = "Llama 3.2 3B Instruct in MNN-LLM format for on-device coding assistance.",
            variants = listOf(
                LocalModelVariant(
                    id = "mnn",
                    label = "MNN int4",
                    files = listOf(
                        CatalogFile("config.json", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/config.json", 159L),
                        CatalogFile("embeddings_bf16.bin", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/embeddings_bf16.bin", 788004864L),
                        CatalogFile("llm.mnn", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/llm.mnn", 1845680L),
                        CatalogFile("llm.mnn.json", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/llm.mnn.json", 11477599L),
                        CatalogFile("llm.mnn.weight", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/llm.mnn.weight", 1807077618L),
                        CatalogFile("llm_config.json", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/llm_config.json", 341L),
                        CatalogFile("tokenizer.txt", "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN/resolve/main/tokenizer.txt", 1407771L),
                    ),
                    note = "Directory import keeps llm_config.json",
                ),
            ),
            license = "Llama 3.2 Community License",
            sourceUrl = "https://huggingface.co/taobao-mnn/Llama-3.2-3B-Instruct-MNN",
            tags = listOf("MNN", "Recommended"),
        ),
LocalModelCatalogEntry(
    id = "qwen3.5-4b-gguf",
    name = "Qwen3.5 4B GGUF + mmproj",
    family = "Qwen3.5",
    engine = EngineKind.LLAMA_CPP,
    summary = "Qwen3.5 hybrid 4B coding model with optional mmproj screenshot vision for llama.cpp.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3.5-4B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf", 2740937888L),
            ),
            mmprojFile = CatalogFile("mmproj-BF16.gguf", "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/mmproj-BF16.gguf", 675569344L),
            note = "Recommended · +mmproj optional",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3.5-4B-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-IQ4_XS.gguf", 2477053088L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3.5-4B-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q3_K_M.gguf", 2293388448L),
            ),
            note = "Smaller download",
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Qwen3.5-4B-Q8_0.gguf", "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q8_0.gguf", 4482403488L),
            ),
            note = "Higher precision",
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF",
    tags = listOf("Recommended", "+mmproj", "Vision"),
),
LocalModelCatalogEntry(
    id = "qwen3.5-9b-gguf",
    name = "Qwen3.5 9B GGUF + mmproj",
    family = "Qwen3.5",
    engine = EngineKind.LLAMA_CPP,
    summary = "Larger Qwen3.5 9B coding and reasoning model with optional screenshot vision.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3.5-9B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q4_K_M.gguf", 5680522464L),
            ),
            mmprojFile = CatalogFile("mmproj-BF16.gguf", "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/mmproj-BF16.gguf", 921705024L),
            note = "Recommended · +mmproj optional",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3.5-9B-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-IQ4_XS.gguf", 5168653536L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3.5-9B-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q3_K_M.gguf", 4673643744L),
            ),
            note = "Smaller download",
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Qwen3.5-9B-Q8_0.gguf", "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q8_0.gguf", 9527502048L),
            ),
            note = "Higher precision",
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF",
    tags = listOf("+mmproj", "Vision", "Flagship"),
),
LocalModelCatalogEntry(
    id = "qwen3.5-9b-abliterated-gguf",
    name = "Qwen3.5 9B Abliterated GGUF + mmproj",
    family = "Qwen3.5",
    engine = EngineKind.LLAMA_CPP,
    summary = "Community abliterated Qwen3.5 9B for less restricted local coding chats.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf", "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf", 5627045248L),
            ),
            mmprojFile = CatalogFile("Huihui-Qwen3.5-9B-abliterated.mmproj-f16.gguf", "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-9B-abliterated.mmproj-f16.gguf", 918166016L),
            note = "Recommended · +mmproj optional",
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Huihui-Qwen3.5-9B-abliterated.Q3_K_M.gguf", "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-9B-abliterated.Q3_K_M.gguf", 4616185216L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Huihui-Qwen3.5-9B-abliterated.Q8_0.gguf", "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-9B-abliterated.Q8_0.gguf", 9527502208L),
            ),
            note = "Higher precision",
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF",
    tags = listOf("Uncensored", "+mmproj"),
),
LocalModelCatalogEntry(
    id = "qwen3-4b-gguf",
    name = "Qwen3 4B GGUF",
    family = "Qwen3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Qwen3 4B coding and reasoning model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3-4B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf", 2497281312L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3-4B-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-IQ4_XS.gguf", 2270752032L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3-4B-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q3_K_M.gguf", 2075618592L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Qwen3-4B-Q8_0.gguf", "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q8_0.gguf", 4280405792L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3-4B-GGUF",
    tags = listOf("Recommended"),
),
LocalModelCatalogEntry(
    id = "qwen3-8b-gguf",
    name = "Qwen3 8B GGUF",
    family = "Qwen3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Qwen3 8B coding and reasoning model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3-8B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q4_K_M.gguf", 5027784512L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3-8B-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-IQ4_XS.gguf", 4581287744L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3-8B-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q3_K_M.gguf", 4124161856L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Qwen3-8B-Q8_0.gguf", "https://huggingface.co/unsloth/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q8_0.gguf", 8709519168L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3-8B-GGUF",
    tags = listOf("Stronger coding"),
),
LocalModelCatalogEntry(
    id = "qwen3-14b-gguf",
    name = "Qwen3 14B GGUF",
    family = "Qwen3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Qwen3 14B coding and reasoning model for flagship phones.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3-14B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-14B-GGUF/resolve/main/Qwen3-14B-Q4_K_M.gguf", 9001753984L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3-14B-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3-14B-GGUF/resolve/main/Qwen3-14B-IQ4_XS.gguf", 8135040384L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3-14B-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-14B-GGUF/resolve/main/Qwen3-14B-Q3_K_M.gguf", 7321313664L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Qwen3-14B-Q8_0.gguf", "https://huggingface.co/unsloth/Qwen3-14B-GGUF/resolve/main/Qwen3-14B-Q8_0.gguf", 15698534784L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3-14B-GGUF",
    tags = listOf("Flagship"),
),
LocalModelCatalogEntry(
    id = "qwen3-30b-a3b-gguf",
    name = "Qwen3 30B A3B GGUF (MoE)",
    family = "Qwen3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Sparse 30B-A3B MoE reasoning model with MoE disk streaming on 12 GB+ devices.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3-30B-A3B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-30B-A3B-GGUF/resolve/main/Qwen3-30B-A3B-Q4_K_M.gguf", 18556686912L),
            ),
            note = "MoE Stream eligible",
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3-30B-A3B-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-30B-A3B-GGUF/resolve/main/Qwen3-30B-A3B-Q3_K_M.gguf", 14711847488L),
            ),
            note = "MoE Stream eligible",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3-30B-A3B-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3-30B-A3B-GGUF/resolve/main/Qwen3-30B-A3B-IQ4_XS.gguf", 16378073664L),
            ),
            note = "MoE Stream eligible",
        )
    ),
    defaultContext = 4096,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3-30B-A3B-GGUF",
    tags = listOf("MoE", "MoE Stream"),
),
LocalModelCatalogEntry(
    id = "qwen3-coder-30b-a3b-gguf",
    name = "Qwen3 Coder 30B A3B GGUF (MoE)",
    family = "Qwen3 Coder",
    engine = EngineKind.LLAMA_CPP,
    summary = "Agentic coding MoE with 3B active parameters; streams routed experts from storage on 12 GB+ phones.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3-Coder-30B-A3B-Instruct-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-Coder-30B-A3B-Instruct-GGUF/resolve/main/Qwen3-Coder-30B-A3B-Instruct-Q4_K_M.gguf", 18556689568L),
            ),
            note = "MoE Stream eligible",
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3-Coder-30B-A3B-Instruct-Q3_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-Coder-30B-A3B-Instruct-GGUF/resolve/main/Qwen3-Coder-30B-A3B-Instruct-Q3_K_M.gguf", 14711850144L),
            ),
            note = "MoE Stream eligible",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Qwen3-Coder-30B-A3B-Instruct-IQ4_XS.gguf", "https://huggingface.co/unsloth/Qwen3-Coder-30B-A3B-Instruct-GGUF/resolve/main/Qwen3-Coder-30B-A3B-Instruct-IQ4_XS.gguf", 16378076320L),
            ),
            note = "MoE Stream eligible",
        )
    ),
    defaultContext = 4096,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Qwen3-Coder-30B-A3B-Instruct-GGUF",
    tags = listOf("MoE", "Coder", "MoE Stream"),
),
LocalModelCatalogEntry(
    id = "qwen3-30b-a3b-abliterated-gguf",
    name = "Qwen3 30B A3B Abliterated GGUF (MoE)",
    family = "Qwen3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Community abliterated sparse MoE reasoning model with MoE disk streaming.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Qwen3-30B-A3B-abliterated.Q4_K_M.gguf", "https://huggingface.co/mradermacher/Qwen3-30B-A3B-abliterated-GGUF/resolve/main/Qwen3-30B-A3B-abliterated.Q4_K_M.gguf", 18556686304L),
            ),
            note = "MoE Stream eligible",
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Qwen3-30B-A3B-abliterated.Q3_K_M.gguf", "https://huggingface.co/mradermacher/Qwen3-30B-A3B-abliterated-GGUF/resolve/main/Qwen3-30B-A3B-abliterated.Q3_K_M.gguf", 14711846880L),
            ),
            note = "MoE Stream eligible",
        )
    ),
    defaultContext = 4096,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/mradermacher/Qwen3-30B-A3B-abliterated-GGUF",
    tags = listOf("Uncensored", "MoE"),
),
LocalModelCatalogEntry(
    id = "qwen3-coder-30b-a3b-abliterated-gguf",
    name = "Qwen3 Coder 30B A3B Abliterated GGUF (MoE)",
    family = "Qwen3 Coder",
    engine = EngineKind.LLAMA_CPP,
    summary = "Uncensored agentic coding MoE with sparse expert disk streaming.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated.Q4_K_M.gguf", "https://huggingface.co/mradermacher/Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated-GGUF/resolve/main/Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated.Q4_K_M.gguf", 18556689600L),
            ),
            note = "MoE Stream eligible",
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated.Q3_K_M.gguf", "https://huggingface.co/mradermacher/Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated-GGUF/resolve/main/Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated.Q3_K_M.gguf", 14711850176L),
            ),
            note = "MoE Stream eligible",
        )
    ),
    defaultContext = 4096,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3-Coder-30B-A3B-Instruct-abliterated-GGUF",
    tags = listOf("Uncensored", "MoE"),
),
LocalModelCatalogEntry(
    id = "gemma-4-e4b-gguf",
    name = "Gemma 4 E4B GGUF + mmproj",
    family = "Gemma 4",
    engine = EngineKind.LLAMA_CPP,
    summary = "Gemma 4 E4B GGUF build for llama.cpp; the optional +mmproj downloads the vision projector.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("gemma-4-E4B-it-Q4_K_M.gguf", "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_K_M.gguf", 4977171584L),
            ),
            mmprojFile = CatalogFile("mmproj-F16.gguf", "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/mmproj-F16.gguf", 990372672L),
            note = "Recommended · +mmproj optional",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("gemma-4-E4B-it-IQ4_XS.gguf", "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-IQ4_XS.gguf", 4715416704L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("gemma-4-E4B-it-Q3_K_M.gguf", "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q3_K_M.gguf", 4058137728L),
            ),
            note = "Smaller download",
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("gemma-4-E4B-it-Q8_0.gguf", "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q8_0.gguf", 8192953472L),
            ),
            note = "Higher precision",
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Gemma Terms of Use",
    sourceUrl = "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF",
    tags = listOf("+mmproj", "Vision", "Flagship"),
),
LocalModelCatalogEntry(
    id = "gemma-4-e2b-abliterated-gguf",
    name = "Gemma 4 E2B Abliterated GGUF",
    family = "Gemma 4",
    engine = EngineKind.LLAMA_CPP,
    summary = "Community abliterated Gemma 4 E2B GGUF for creative local coding chats.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("gemma-4-E2B-it-abliterated.Q4_K_M.gguf", "https://huggingface.co/mradermacher/gemma-4-E2B-it-abliterated-GGUF/resolve/main/gemma-4-E2B-it-abliterated.Q4_K_M.gguf", 3427874208L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("gemma-4-E2B-it-abliterated.Q3_K_M.gguf", "https://huggingface.co/mradermacher/gemma-4-E2B-it-abliterated-GGUF/resolve/main/gemma-4-E2B-it-abliterated.Q3_K_M.gguf", 3201344928L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("gemma-4-E2B-it-abliterated.Q8_0.gguf", "https://huggingface.co/mradermacher/gemma-4-E2B-it-abliterated-GGUF/resolve/main/gemma-4-E2B-it-abliterated.Q8_0.gguf", 4967490976L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Gemma Terms of Use",
    sourceUrl = "https://huggingface.co/mradermacher/gemma-4-E2B-it-abliterated-GGUF",
    tags = listOf("Uncensored"),
),
LocalModelCatalogEntry(
    id = "gemma-3-1b-gguf",
    name = "Gemma 3 1B GGUF",
    family = "Gemma 3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Compact Gemma 3 1B GGUF for low-RAM phones.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("gemma-3-1b-it-Q4_K_M.gguf", "https://huggingface.co/unsloth/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q4_K_M.gguf", 806058272L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("gemma-3-1b-it-Q3_K_M.gguf", "https://huggingface.co/unsloth/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q3_K_M.gguf", 722416160L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("gemma-3-1b-it-Q8_0.gguf", "https://huggingface.co/unsloth/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q8_0.gguf", 1069306400L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Gemma Terms of Use",
    sourceUrl = "https://huggingface.co/unsloth/gemma-3-1b-it-GGUF",
    tags = listOf("Fast", "Low RAM"),
),
LocalModelCatalogEntry(
    id = "gemma-3-4b-gguf",
    name = "Gemma 3 4B GGUF + mmproj",
    family = "Gemma 3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Gemma 3 4B GGUF with optional mmproj screenshot vision for llama.cpp.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("gemma-3-4b-it-Q4_K_M.gguf", "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-Q4_K_M.gguf", 2489894016L),
            ),
            mmprojFile = CatalogFile("mmproj-F16.gguf", "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/mmproj-F16.gguf", 851251328L),
            note = "Recommended · +mmproj optional",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("gemma-3-4b-it-IQ4_XS.gguf", "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-IQ4_XS.gguf", 2263241856L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("gemma-3-4b-it-Q3_K_M.gguf", "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-Q3_K_M.gguf", 2098459776L),
            ),
            note = "Smaller download",
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("gemma-3-4b-it-Q8_0.gguf", "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-Q8_0.gguf", 4130402176L),
            ),
            note = "Higher precision",
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Gemma Terms of Use",
    sourceUrl = "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF",
    tags = listOf("+mmproj", "Vision"),
),
LocalModelCatalogEntry(
    id = "gemma-3-12b-gguf",
    name = "Gemma 3 12B GGUF + mmproj",
    family = "Gemma 3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Gemma 3 12B GGUF with optional mmproj screenshot vision for flagship phones.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("gemma-3-12b-it-Q4_K_M.gguf", "https://huggingface.co/unsloth/gemma-3-12b-it-GGUF/resolve/main/gemma-3-12b-it-Q4_K_M.gguf", 7300778336L),
            ),
            mmprojFile = CatalogFile("mmproj-F16.gguf", "https://huggingface.co/unsloth/gemma-3-12b-it-GGUF/resolve/main/mmproj-F16.gguf", 854200448L),
            note = "Recommended · +mmproj optional",
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("gemma-3-12b-it-Q3_K_M.gguf", "https://huggingface.co/unsloth/gemma-3-12b-it-GGUF/resolve/main/gemma-3-12b-it-Q3_K_M.gguf", 6008818016L),
            ),
            note = "Smaller download",
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("gemma-3-12b-it-Q8_0.gguf", "https://huggingface.co/unsloth/gemma-3-12b-it-GGUF/resolve/main/gemma-3-12b-it-Q8_0.gguf", 12510212576L),
            ),
            note = "Higher precision",
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Gemma Terms of Use",
    sourceUrl = "https://huggingface.co/unsloth/gemma-3-12b-it-GGUF",
    tags = listOf("+mmproj", "Vision", "Flagship"),
),
LocalModelCatalogEntry(
    id = "deepseek-r1-1.5b-gguf",
    name = "DeepSeek-R1-Distill-Qwen 1.5B GGUF",
    family = "DeepSeek R1",
    engine = EngineKind.LLAMA_CPP,
    summary = "DeepSeek-R1 distilled Qwen 1.5B reasoning model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf", 1117321312L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Qwen-1.5B-Q3_K_M.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q3_K_M.gguf", 924456544L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Qwen-1.5B-Q8_0.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q8_0.gguf", 1894532416L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "MIT",
    sourceUrl = "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-1.5B-GGUF",
    tags = listOf("Reasoning"),
),
LocalModelCatalogEntry(
    id = "deepseek-r1-7b-gguf",
    name = "DeepSeek-R1-Distill-Qwen 7B GGUF",
    family = "DeepSeek R1",
    engine = EngineKind.LLAMA_CPP,
    summary = "DeepSeek-R1 distilled Qwen 7B reasoning model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-7B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf", 4683073248L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Qwen-7B-Q3_K_M.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-7B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-7B-Q3_K_M.gguf", 3808390880L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Qwen-7B-Q8_0.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-7B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-7B-Q8_0.gguf", 8098524896L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "MIT",
    sourceUrl = "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-7B-GGUF",
    tags = listOf("Reasoning"),
),
LocalModelCatalogEntry(
    id = "deepseek-r1-8b-gguf",
    name = "DeepSeek-R1-Distill-Llama 8B GGUF",
    family = "DeepSeek R1",
    engine = EngineKind.LLAMA_CPP,
    summary = "DeepSeek-R1 distilled Llama 8B reasoning model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Llama-8B-Q4_K_M.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Llama-8B-GGUF/resolve/main/DeepSeek-R1-Distill-Llama-8B-Q4_K_M.gguf", 4920737216L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Llama-8B-Q3_K_M.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Llama-8B-GGUF/resolve/main/DeepSeek-R1-Distill-Llama-8B-Q3_K_M.gguf", 4018920896L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Llama-8B-IQ4_XS.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Llama-8B-GGUF/resolve/main/DeepSeek-R1-Distill-Llama-8B-IQ4_XS.gguf", 4464082368L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("DeepSeek-R1-Distill-Llama-8B-Q8_0.gguf", "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Llama-8B-GGUF/resolve/main/DeepSeek-R1-Distill-Llama-8B-Q8_0.gguf", 8540773088L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "MIT",
    sourceUrl = "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Llama-8B-GGUF",
    tags = listOf("Reasoning"),
),
LocalModelCatalogEntry(
    id = "llama-3.2-1b-gguf",
    name = "Llama 3.2 1B Instruct GGUF",
    family = "Llama 3.2",
    engine = EngineKind.LLAMA_CPP,
    summary = "Llama 3.2 1B Instruct GGUF for low-RAM local coding chats.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Llama-3.2-1B-Instruct-Q4_K_M.gguf", "https://huggingface.co/unsloth/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf", 807694368L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Llama-3.2-1B-Instruct-Q3_K_M.gguf", "https://huggingface.co/unsloth/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q3_K_M.gguf", 690843680L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Llama-3.2-1B-Instruct-Q8_0.gguf", "https://huggingface.co/unsloth/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q8_0.gguf", 1321082528L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Llama 3.2 Community License",
    sourceUrl = "https://huggingface.co/unsloth/Llama-3.2-1B-Instruct-GGUF",
    tags = listOf("Fast"),
),
LocalModelCatalogEntry(
    id = "llama-3.2-3b-gguf",
    name = "Llama 3.2 3B Instruct GGUF",
    family = "Llama 3.2",
    engine = EngineKind.LLAMA_CPP,
    summary = "Llama 3.2 3B Instruct GGUF for mid-range phones.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Llama-3.2-3B-Instruct-Q4_K_M.gguf", "https://huggingface.co/unsloth/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf", 2019377600L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Llama-3.2-3B-Instruct-Q3_K_M.gguf", "https://huggingface.co/unsloth/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q3_K_M.gguf", 1687159232L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Llama-3.2-3B-Instruct-IQ4_XS.gguf", "https://huggingface.co/unsloth/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-IQ4_XS.gguf", 1829110208L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Llama-3.2-3B-Instruct-Q8_0.gguf", "https://huggingface.co/unsloth/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q8_0.gguf", 3421898816L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Llama 3.2 Community License",
    sourceUrl = "https://huggingface.co/unsloth/Llama-3.2-3B-Instruct-GGUF",
    tags = listOf("Recommended"),
),
LocalModelCatalogEntry(
    id = "llama-3.3-70b-gguf",
    name = "Llama 3.3 70B Instruct GGUF",
    family = "Llama 3.3",
    engine = EngineKind.LLAMA_CPP,
    summary = "Llama 3.3 70B Instruct large model for high-memory devices with fast storage.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Llama-3.3-70B-Instruct-Q4_K_M.gguf", "https://huggingface.co/unsloth/Llama-3.3-70B-Instruct-GGUF/resolve/main/Llama-3.3-70B-Instruct-Q4_K_M.gguf", 42520398432L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Llama-3.3-70B-Instruct-Q3_K_M.gguf", "https://huggingface.co/unsloth/Llama-3.3-70B-Instruct-GGUF/resolve/main/Llama-3.3-70B-Instruct-Q3_K_M.gguf", 34267499104L),
            ),
        )
    ),
    defaultContext = 4096,
    maxContext = 16384,
    license = "Llama 3.3 Community License",
    sourceUrl = "https://huggingface.co/unsloth/Llama-3.3-70B-Instruct-GGUF",
    tags = listOf("Flagship"),
),
LocalModelCatalogEntry(
    id = "phi-4-14b-gguf",
    name = "Phi-4 14B GGUF",
    family = "Phi-4",
    engine = EngineKind.LLAMA_CPP,
    summary = "Phi-4 14B reasoning and coding model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("phi-4-Q4_K_M.gguf", "https://huggingface.co/bartowski/phi-4-GGUF/resolve/main/phi-4-Q4_K_M.gguf", 9053114816L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("phi-4-IQ4_XS.gguf", "https://huggingface.co/bartowski/phi-4-GGUF/resolve/main/phi-4-IQ4_XS.gguf", 7941378496L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("phi-4-Q3_K_M.gguf", "https://huggingface.co/bartowski/phi-4-GGUF/resolve/main/phi-4-Q3_K_M.gguf", 7363269056L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("phi-4-Q8_0.gguf", "https://huggingface.co/bartowski/phi-4-GGUF/resolve/main/phi-4-Q8_0.gguf", 15580500416L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "MIT",
    sourceUrl = "https://huggingface.co/bartowski/phi-4-GGUF",
    tags = listOf("Stronger coding"),
),
LocalModelCatalogEntry(
    id = "phi-4-mini-gguf",
    name = "Phi-4-mini 3.8B GGUF",
    family = "Phi-4",
    engine = EngineKind.LLAMA_CPP,
    summary = "Phi-4-mini instruct GGUF balancing reasoning and speed.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Phi-4-mini-instruct-Q4_K_M.gguf", "https://huggingface.co/unsloth/Phi-4-mini-instruct-GGUF/resolve/main/Phi-4-mini-instruct-Q4_K_M.gguf", 2491874272L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Phi-4-mini-instruct-Q3_K_M.gguf", "https://huggingface.co/unsloth/Phi-4-mini-instruct-GGUF/resolve/main/Phi-4-mini-instruct-Q3_K_M.gguf", 2117532640L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Phi-4-mini-instruct.Q8_0.gguf", "https://huggingface.co/unsloth/Phi-4-mini-instruct-GGUF/resolve/main/Phi-4-mini-instruct.Q8_0.gguf", 4084611040L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "MIT",
    sourceUrl = "https://huggingface.co/unsloth/Phi-4-mini-instruct-GGUF",
    tags = listOf("Recommended"),
),
LocalModelCatalogEntry(
    id = "mistral-7b-instruct-gguf",
    name = "Mistral 7B Instruct v0.3 GGUF",
    family = "Mistral",
    engine = EngineKind.LLAMA_CPP,
    summary = "Mistral 7B Instruct v0.3 general coding and writing model in GGUF format.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Mistral-7B-Instruct-v0.3-Q4_K_M.gguf", "https://huggingface.co/bartowski/Mistral-7B-Instruct-v0.3-GGUF/resolve/main/Mistral-7B-Instruct-v0.3-Q4_K_M.gguf", 4372812000L),
            ),
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Mistral-7B-Instruct-v0.3-IQ4_XS.gguf", "https://huggingface.co/bartowski/Mistral-7B-Instruct-v0.3-GGUF/resolve/main/Mistral-7B-Instruct-v0.3-IQ4_XS.gguf", 3911962848L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Mistral-7B-Instruct-v0.3-Q3_K_M.gguf", "https://huggingface.co/bartowski/Mistral-7B-Instruct-v0.3-GGUF/resolve/main/Mistral-7B-Instruct-v0.3-Q3_K_M.gguf", 3522941152L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Mistral-7B-Instruct-v0.3-Q8_0.gguf", "https://huggingface.co/bartowski/Mistral-7B-Instruct-v0.3-GGUF/resolve/main/Mistral-7B-Instruct-v0.3-Q8_0.gguf", 7702565088L),
            ),
        )
    ),
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/bartowski/Mistral-7B-Instruct-v0.3-GGUF",
    tags = listOf("Coder"),
),
LocalModelCatalogEntry(
    id = "devstral-small-2505-gguf",
    name = "Devstral Small 24B GGUF + mmproj",
    family = "Devstral",
    engine = EngineKind.LLAMA_CPP,
    summary = "Mistral Devstral agentic coding model in GGUF format; optional +mmproj projector.",
    variants = listOf(
        LocalModelVariant(
            id = "q4_k_m",
            label = "Q4_K_M",
            files = listOf(
                CatalogFile("Devstral-Small-2505-Q4_K_M.gguf", "https://huggingface.co/unsloth/Devstral-Small-2505-GGUF/resolve/main/Devstral-Small-2505-Q4_K_M.gguf", 14333916224L),
            ),
            mmprojFile = CatalogFile("mmproj-F16.gguf", "https://huggingface.co/unsloth/Devstral-Small-2505-GGUF/resolve/main/mmproj-F16.gguf", 878053440L),
            note = "Agentic coding · +mmproj optional",
        ),
        LocalModelVariant(
            id = "iq4_xs",
            label = "IQ4_XS",
            files = listOf(
                CatalogFile("Devstral-Small-2505-IQ4_XS.gguf", "https://huggingface.co/unsloth/Devstral-Small-2505-GGUF/resolve/main/Devstral-Small-2505-IQ4_XS.gguf", 12779893824L),
            ),
        ),
        LocalModelVariant(
            id = "q3_k_m",
            label = "Q3_K_M",
            files = listOf(
                CatalogFile("Devstral-Small-2505-Q3_K_M.gguf", "https://huggingface.co/unsloth/Devstral-Small-2505-GGUF/resolve/main/Devstral-Small-2505-Q3_K_M.gguf", 11474089024L),
            ),
        ),
        LocalModelVariant(
            id = "q8_0",
            label = "Q8_0",
            files = listOf(
                CatalogFile("Devstral-Small-2505-Q8_0.gguf", "https://huggingface.co/unsloth/Devstral-Small-2505-GGUF/resolve/main/Devstral-Small-2505-Q8_0.gguf", 25054786624L),
            ),
        )
    ),
    supportsVision = true,
    defaultContext = 8192,
    maxContext = 16384,
    license = "Apache-2.0",
    sourceUrl = "https://huggingface.co/unsloth/Devstral-Small-2505-GGUF",
    tags = listOf("+mmproj", "Flagship"),
)
    )

    fun byId(id: String): LocalModelCatalogEntry? = models.firstOrNull { it.id == id }
}
