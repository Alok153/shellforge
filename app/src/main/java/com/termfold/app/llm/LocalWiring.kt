package com.termfold.app.llm

import android.content.Context
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.EnvVault
import com.termfold.app.core.SessionKind
import com.termfold.app.shell.ShellPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One default-session preset that starts a CLI agent against the local endpoint. */
data class LocalPreset(
    val name: String,
    val command: String,
    val installCommand: String,
    val kind: SessionKind = SessionKind.SHELL,
)

/** One model advertised in the generated OpenCode / Pi configs. */
data class WiredLocalModel(
    val id: String,
    val name: String,
    val contextSize: Int,
    val supportsVision: Boolean,
)

/**
 * Writes the guest-side configs for the "Use Local Model" 1-tap preset.
 *
 * Everything lives under `/root/.shellforge/local/` in the Debian guest so the user's own
 * OpenCode/Pi setup is never overwritten while the toggle is off. Free-Pi is intentionally not
 * wired here: its CLI does not accept a local provider id from `--model`, so leaving it out keeps
 * the toggle honest. Environment values are saved through [EnvVault] (with a backup restored on
 * disable) so shells, Pi, OpenCode and the Repair Agent all see `SHELLFORGE_LOCAL_LLM_URL`.
 */
object LocalWiring {

    const val CONFIG_DIR = "/root/.shellforge/local"
    const val OPENCODE_CONFIG = "$CONFIG_DIR/opencode.json"
    const val PI_DIR = "$CONFIG_DIR/pi"
    const val PROVIDER_ID = "shellforge-local"

    const val ENV_URL = "SHELLFORGE_LOCAL_LLM_URL"
    const val ENV_TOKEN = "SHELLFORGE_LOCAL_LLM_TOKEN"
    const val ENV_MODEL = "SHELLFORGE_LOCAL_LLM_MODEL"
    const val ENV_OPENCODE_CONFIG = "OPENCODE_CONFIG"
    const val ENV_PI_DIR = "PI_CODING_AGENT_DIR"
    const val OPENCODE_HTTP_TIMEOUT_MS = 300_000

    private val managedEnvKeys = listOf(
        ENV_URL,
        ENV_TOKEN,
        ENV_MODEL,
        ENV_OPENCODE_CONFIG,
        ENV_PI_DIR,
    )

    fun presets(modelId: String): List<LocalPreset> {
        val id = modelId.ifBlank { "local-model" }
        return listOf(
            LocalPreset(
                name = "OpenCode · Local",
                command = "$ENV_OPENCODE_CONFIG=$OPENCODE_CONFIG opencode",
                installCommand = "npm install -g opencode-ai",
            ),
            LocalPreset(
                name = "Pi · Local",
                command = "$ENV_PI_DIR=$PI_DIR pi --model $PROVIDER_ID/$id",
                installCommand = "npm install -g --ignore-scripts @earendil-works/pi-coding-agent",
            ),
        )
    }

    /** The model id used for presets and env: loaded model first, then the newest installed one. */
    fun selectedModelId(status: EngineStatus, models: List<LocalModelEntry>): String {
        status.modelId?.takeIf { it.isNotBlank() }?.let { return it }
        return models.firstOrNull()?.id.orEmpty()
    }

    /** Rewrites OpenCode/Pi launcher commands in default sessions for a newly loaded model. */
    fun syncLauncherCommands(defaults: List<DefaultSession>, modelId: String): List<DefaultSession> {
        val presets = presets(modelId).associateBy { it.name }
        return defaults.mapNotNull { session ->
            val command = session.command.trim()
            if (session.name.equals("Free-Pi · Local", ignoreCase = true) &&
                (command.contains(PROVIDER_ID, ignoreCase = true) || command.contains("free-pi", ignoreCase = true))
            ) {
                return@mapNotNull null
            }
            val preset = presets[session.name] ?: return@mapNotNull session
            if (session.command == preset.command) session else session.copy(command = preset.command)
        }
    }

    fun wiredModels(models: List<LocalModelEntry>, status: EngineStatus): List<WiredLocalModel> {
        val out = LinkedHashMap<String, WiredLocalModel>()
        models.forEach { entry ->
            val context = if (status.modelId == entry.id && status.contextSize > 0) {
                status.contextSize
            } else {
                entry.defaultContext
            }
            out[entry.id] = WiredLocalModel(
                id = entry.id,
                name = entry.name,
                contextSize = context,
                supportsVision = entry.supportsVision,
            )
        }
        val loadedId = status.modelId
        if (!loadedId.isNullOrBlank() && loadedId !in out) {
            out[loadedId] = WiredLocalModel(
                id = loadedId,
                name = status.modelName ?: loadedId,
                contextSize = status.contextSize.takeIf { it > 0 } ?: 4096,
                supportsVision = false,
            )
        }
        return out.values.toList()
    }

    /** Enables the 1-tap preset: writes guest configs, exports env vars and marks wiring on. */
    fun enable(
        context: Context,
        models: List<LocalModelEntry>,
        status: EngineStatus,
        server: ServerConfig,
    ) {
        val rootfs = ShellPaths.rootfsDir(context)
        backupEnvOnce(context, rootfs)
        writeGuestFiles(rootfs, models, status, server)
        writeEnv(context, rootfs, models, status, server)
        LocalModelStore.setWiringEnabled(context, true)
    }

    /** Removes env/config wiring while keeping downloaded models and the service untouched. */
    fun disable(context: Context) {
        val rootfs = ShellPaths.rootfsDir(context)
        val localFiles = listOf(
            File(rootfs, OPENCODE_CONFIG.trimStart('/')),
            File(rootfs, "$PI_DIR/models.json".trimStart('/')),
        )
        localFiles.forEach { runCatching { if (it.isFile) it.delete() } }
        restoreEnv(context, rootfs)
        LocalModelStore.setWiringEnabled(context, false)
    }

    /** Re-syncs configs/env while the toggle is on; cheap no-op when nothing changed. */
    fun syncIfEnabled(context: Context) {
        if (!LocalModelStore.isWiringEnabled(context)) return
        val status = LocalModelStore.readStatus(context)
        // Publish OpenCode/Pi wiring only once a model is actually loaded; while a load is in
        // progress (or failed) the existing wiring is preserved without rewriting/re-triggering.
        if (!status.isLoaded) return
        val rootfs = ShellPaths.rootfsDir(context)
        val models = LocalModelStore(context).list()
        val server = LocalModelStore.readServerConfig(context)
        writeGuestFiles(rootfs, models, status, server)
        writeEnv(context, rootfs, models, status, server)
    }

    /** Extra environment for the ACP Repair Agent so it talks to the local endpoint when wired. */
    fun repairEnv(context: Context): Map<String, String> {
        if (!LocalModelStore.isWiringEnabled(context)) return emptyMap()
        val server = LocalModelStore.readServerConfig(context)
        val status = LocalModelStore.readStatus(context)
        val modelId = status.modelId?.takeIf { it.isNotBlank() }
        val env = LinkedHashMap<String, String>()
        env[ENV_URL] = server.baseUrl
        env[ENV_TOKEN] = server.token.ifBlank { "local" }
        if (modelId != null) env[ENV_MODEL] = modelId
        env[ENV_OPENCODE_CONFIG] = OPENCODE_CONFIG
        env[ENV_PI_DIR] = PI_DIR
        return env
    }

    fun openCodeConfigJson(
        models: List<WiredLocalModel>,
        server: ServerConfig,
        selectedModelId: String,
    ): String {
        val modelMap = JSONObject()
        models.forEach { model ->
            val context = model.contextSize.coerceIn(512, 131_072)
            modelMap.put(
                model.id,
                JSONObject()
                    .put("name", model.name)
                    .put(
                        "limit",
                        JSONObject()
                            .put("context", context)
                            // Full-file HTML/code write calls need generous output budget.
                            .put("output", outputLimitForContext(context)),
                    ),
            )
        }
        val provider = JSONObject()
            .put("npm", "@ai-sdk/openai-compatible")
            .put("name", "AKN Foundry Local Models")
            .put(
                "options",
                JSONObject()
                    .put("baseURL", server.baseUrl)
                    .put("apiKey", "{env:$ENV_TOKEN}")
                    .put("timeout", OPENCODE_HTTP_TIMEOUT_MS),
            )
            .put(
                "settings",
                JSONObject()
                    .put("timeout", OPENCODE_HTTP_TIMEOUT_MS)
                    .put("headerTimeout", OPENCODE_HTTP_TIMEOUT_MS)
                    .put("chunkTimeout", OPENCODE_HTTP_TIMEOUT_MS),
            )
            .put("models", modelMap)
        val root = JSONObject()
            .put("\$schema", "https://opencode.ai/config.json")
            .put("provider", JSONObject().put(PROVIDER_ID, provider))
        if (selectedModelId.isNotBlank() && modelMap.has(selectedModelId)) {
            root.put("model", "$PROVIDER_ID/$selectedModelId")
        }
        val selectedContext = models.firstOrNull { it.id == selectedModelId }?.contextSize
            ?: models.firstOrNull()?.contextSize
        if (selectedContext != null && selectedContext <= 8192) {
            // Small local contexts fail OpenCode turn-1 compaction with "Nothing to compact yet".
            root.put("compaction", JSONObject().put("auto", false))
        }
        return root.toString(2) + "\n"
    }

    /** Larger output budgets for 16k+ coding contexts so full-file writes are not truncated. */
    fun outputLimitForContext(contextSize: Int): Int = when {
        contextSize >= 16384 -> 8192
        contextSize >= 8192 -> 4096
        else -> 4096
    }

    /** Disable OpenCode auto-compaction for contexts too small to compact safely. */
    fun compactionAutoAllowed(contextSize: Int): Boolean = contextSize > 8192

    fun piModelsJson(
        models: List<WiredLocalModel>,
        server: ServerConfig,
        existing: JSONObject? = null,
    ): String {
        val list = JSONArray()
        models.forEach { model ->
            val input = if (model.supportsVision) {
                JSONArray().put("text").put("image")
            } else {
                JSONArray().put("text")
            }
            list.put(
                JSONObject()
                    .put("id", model.id)
                    .put("name", model.name)
                    .put("reasoning", false)
                    .put("input", input)
                    .put("contextWindow", model.contextSize.coerceIn(512, 131_072))
                    .put("maxTokens", 4096),
            )
        }
        val provider = JSONObject()
            .put("name", "AKN Foundry Local Models")
            .put("baseUrl", server.baseUrl)
            .put("api", "openai-completions")
            .put("apiKey", "\$$ENV_TOKEN")
            .put("models", list)
        val root = existing?.let { JSONObject(it.toString()) } ?: JSONObject()
        if (!root.has("\$schema")) root.put("\$schema", "https://pi.dev/schemas/models.schema.json")
        val providers = root.optJSONObject("providers") ?: JSONObject()
        providers.put(PROVIDER_ID, provider)
        root.put("providers", providers)
        return root.toString(2) + "\n"
    }

    private fun writeGuestFiles(
        rootfs: File,
        models: List<LocalModelEntry>,
        status: EngineStatus,
        server: ServerConfig,
    ) {
        val wired = wiredModels(models, status)
        val selected = selectedModelId(status, models)
        writeIfChanged(
            File(rootfs, OPENCODE_CONFIG.trimStart('/')),
            openCodeConfigJson(wired, server, selected),
        )
        writeIfChanged(
            File(rootfs, "$PI_DIR/models.json".trimStart('/')),
            piModelsJson(wired, server),
        )
    }

    private fun writeEnv(
        context: Context,
        rootfs: File,
        models: List<LocalModelEntry>,
        status: EngineStatus,
        server: ServerConfig,
    ) {
        val current = EnvVault.load(rootfs)
        val desired = LinkedHashMap(current)
        desired[ENV_URL] = server.baseUrl
        desired[ENV_TOKEN] = server.token.ifBlank { "local" }
        val modelId = selectedModelId(status, models)
        if (modelId.isNotBlank()) desired[ENV_MODEL] = modelId
        desired[ENV_OPENCODE_CONFIG] = OPENCODE_CONFIG
        desired[ENV_PI_DIR] = PI_DIR
        val changed = managedEnvKeys.any { key ->
            current[key].orEmpty() != desired[key].orEmpty()
        }
        if (!changed) return
        EnvVault.save(rootfs, desired)
        EnvVault.ensureHook(rootfs)
    }

    private fun backupEnvOnce(context: Context, rootfs: File) {
        val backupFile = File(LocalModelStore.localDir(context), "env_backup.json")
        if (backupFile.isFile) return
        val current = EnvVault.load(rootfs)
        val backup = JSONObject()
        managedEnvKeys.forEach { key ->
            if (current.containsKey(key)) backup.put(key, current[key])
        }
        runCatching { LocalModelStore.writeTextAtomic(backupFile, backup.toString()) }
    }

    private fun restoreEnv(context: Context, rootfs: File) {
        val backupFile = File(LocalModelStore.localDir(context), "env_backup.json")
        val backup = if (backupFile.isFile) {
            runCatching { JSONObject(backupFile.readText()) }.getOrNull()
        } else {
            null
        }
        val current = LinkedHashMap(EnvVault.load(rootfs))
        managedEnvKeys.forEach { key ->
            val previous = backup?.optString(key)?.takeIf { backup.has(key) && it.isNotBlank() }
            if (previous != null) current[key] = previous else current.remove(key)
        }
        EnvVault.save(rootfs, current)
        EnvVault.ensureHook(rootfs)
        runCatching { backupFile.delete() }
    }

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}
