package com.termfold.app.core

import android.content.Context
import com.termfold.app.llm.LocalModelStore
import com.termfold.app.shell.ShellPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Writes private OpenCode / Pi configs and guest env exports for user-defined
 * OpenAI-compatible providers whenever "Use Local Model" is OFF. Mirrors [NvidiaWiring] so the
 * user's own configs stay untouched, and restores the previous env values when the last custom
 * provider is removed.
 */
object CustomProviderWiring {

    const val CONFIG_DIR = "/root/.shellforge/custom"
    const val OPENCODE_CONFIG = "$CONFIG_DIR/opencode.json"
    const val PI_DIR = "$CONFIG_DIR/pi"
    const val ENV_OPENCODE_CONFIG = "OPENCODE_CONFIG"
    const val ENV_PI_DIR = "PI_CODING_AGENT_DIR"
    const val ENV_PROVIDER = "SHELLFORGE_CUSTOM_PROVIDER"
    const val ENV_PROVIDER_URL = "SHELLFORGE_CUSTOM_PROVIDER_URL"
    const val ENV_PROVIDER_MODEL = "SHELLFORGE_CUSTOM_PROVIDER_MODEL"

    private const val BACKUP_NAME = ".env_backup.json"

    fun signature(providers: List<CustomProvider>): String =
        CustomProviders.encode(providers)

    fun validProviders(providers: List<CustomProvider>): List<CustomProvider> =
        providers.map { it.normalized() }.filter {
            it.id.isNotBlank() && it.name.isNotBlank() &&
                it.baseUrl.isNotBlank() && it.modelId.isNotBlank()
        }

    fun openCodeConfigJson(providers: List<CustomProvider>): String {
        val valid = validProviders(providers)
        val providerMap = JSONObject()
        valid.forEach { provider ->
            val modelMap = JSONObject()
            val ids = (listOf(provider.modelId) + provider.models)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            ids.forEach { id ->
                modelMap.put(
                    id,
                    JSONObject()
                        .put("name", if (id == provider.modelId) provider.name else id)
                        .put(
                            "limit",
                            JSONObject().put("context", 128_000).put("output", 16_384),
                        ),
                )
            }
            val options = JSONObject().put("baseURL", provider.baseUrl)
            if (provider.apiKey.isNotBlank()) {
                options.put("apiKey", "{env:${CustomProviders.envKey(provider.id)}}")
            }
            val entry = JSONObject()
                .put("npm", "@ai-sdk/openai-compatible")
                .put("name", provider.name)
                .put("options", options)
                .put("models", modelMap)
            providerMap.put(provider.id, entry)
        }
        val root = JSONObject()
            .put("\$schema", "https://opencode.ai/config.json")
            .put("provider", providerMap)
        valid.firstOrNull()?.let { provider ->
            root.put("model", "${provider.id}/${provider.modelId}")
        }
        return root.toString(2) + "\n"
    }

    fun piConfigJson(providers: List<CustomProvider>): String {
        val valid = validProviders(providers)
        val providersJson = JSONObject()
        valid.forEach { provider ->
            val ids = (listOf(provider.modelId) + provider.models)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val list = JSONArray()
            ids.forEach { id ->
                list.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", if (id == provider.modelId) provider.name else id)
                        .put("reasoning", false)
                        .put("input", JSONArray().put("text"))
                        .put("contextWindow", 128_000)
                        .put("maxTokens", 16_384),
                )
            }
            val entry = JSONObject()
                .put("name", provider.name)
                .put("baseUrl", provider.baseUrl)
                .put("api", "openai-completions")
                .put("models", list)
            if (provider.apiKey.isNotBlank()) {
                entry.put("apiKey", "\$${CustomProviders.envKey(provider.id)}")
            }
            providersJson.put(provider.id, entry)
        }
        return JSONObject()
            .put("\$schema", "https://pi.dev/schemas/models.schema.json")
            .put("providers", providersJson)
            .toString(2) + "\n"
    }

    /** Syncs guest configs + env from [providers]; idempotent (writes only when changed). */
    fun apply(rootfs: File, providers: List<CustomProvider>) {
        val valid = validProviders(providers)
        val openCodeFile = File(rootfs, OPENCODE_CONFIG.trimStart('/'))
        val piFile = File(rootfs, "$PI_DIR/models.json".trimStart('/'))
        if (valid.isEmpty()) {
            runCatching { if (openCodeFile.isFile) openCodeFile.delete() }
            runCatching { if (piFile.isFile) piFile.delete() }
            restoreEnv(rootfs)
            return
        }
        writeIfChanged(openCodeFile, openCodeConfigJson(valid))
        writeIfChanged(piFile, piConfigJson(valid))
        writeEnv(rootfs, valid)
    }

    fun syncIfLocalOff(context: Context, providers: List<CustomProvider> = CustomProviders.load(context)) {
        if (LocalModelStore.isWiringEnabled(context)) return
        apply(ShellPaths.rootfsDir(context), providers)
    }

    /** Extra environment for the ACP Repair Agent when local wiring is OFF. */
    fun repairEnv(context: Context): Map<String, String> =
        repairEnv(CustomProviders.load(context))

    fun repairEnv(providers: List<CustomProvider>): Map<String, String> {
        val valid = validProviders(providers)
        if (valid.isEmpty()) return emptyMap()
        val env = LinkedHashMap<String, String>()
        env[ENV_OPENCODE_CONFIG] = OPENCODE_CONFIG
        env[ENV_PI_DIR] = PI_DIR
        valid.forEach { provider ->
            if (provider.apiKey.isNotBlank()) {
                env[CustomProviders.envKey(provider.id)] = provider.apiKey
            }
        }
        val first = valid.firstOrNull {
            it.baseUrl.isNotBlank() && it.modelId.isNotBlank()
        } ?: return env
        env[ENV_PROVIDER] = first.id
        env[ENV_PROVIDER_URL] = first.baseUrl
        env[ENV_PROVIDER_MODEL] = first.modelId
        return env
    }

    private fun writeEnv(rootfs: File, providers: List<CustomProvider>) {
        val current = LinkedHashMap(EnvVault.load(rootfs))
        val backupFile = File(File(rootfs, CONFIG_DIR.trimStart('/')), BACKUP_NAME)
        if (!backupFile.isFile) {
            val backup = JSONObject()
            listOf(ENV_OPENCODE_CONFIG, ENV_PI_DIR).forEach { key ->
                current[key]?.takeIf { it.isNotBlank() }?.let { backup.put(key, it) }
            }
            current.keys.filter { it.startsWith(CustomProviders.ENV_PREFIX) }.forEach { key ->
                current[key]?.let { backup.put(key, it) }
            }
            runCatching {
                backupFile.parentFile?.mkdirs()
                backupFile.writeText(backup.toString())
            }
        }
        val desired = LinkedHashMap(current)
        val desiredKeys = providers.filter { it.apiKey.isNotBlank() }
            .map { CustomProviders.envKey(it.id) }
            .toSet()
        current.keys
            .filter { it.startsWith(CustomProviders.ENV_PREFIX) && it !in desiredKeys }
            .forEach { desired.remove(it) }
        providers.forEach { provider ->
            val key = CustomProviders.envKey(provider.id)
            if (provider.apiKey.isNotBlank()) desired[key] = provider.apiKey else desired.remove(key)
        }
        desired[ENV_OPENCODE_CONFIG] = OPENCODE_CONFIG
        desired[ENV_PI_DIR] = PI_DIR
        if (desired != current) {
            EnvVault.save(rootfs, desired)
            EnvVault.ensureHook(rootfs)
        }
    }

    private fun restoreEnv(rootfs: File) {
        val backupFile = File(File(rootfs, CONFIG_DIR.trimStart('/')), BACKUP_NAME)
        val backup = if (backupFile.isFile) {
            runCatching { JSONObject(backupFile.readText()) }.getOrNull()
        } else {
            JSONObject()
        }
        val current = LinkedHashMap(EnvVault.load(rootfs))
        val keys = LinkedHashSet<String>()
        keys += listOf(ENV_OPENCODE_CONFIG, ENV_PI_DIR)
        current.keys.filter { it.startsWith(CustomProviders.ENV_PREFIX) }.forEach { keys += it }
        backup?.keys()?.asSequence()?.forEach { keys += it }
        var changed = false
        keys.forEach { key ->
            val previous = backup?.optString(key)?.takeIf { backup.has(key) && it.isNotBlank() }
            when {
                previous != null -> {
                    if (current[key] != previous) {
                        current[key] = previous
                        changed = true
                    }
                }
                key.startsWith(CustomProviders.ENV_PREFIX) -> {
                    if (current.remove(key) != null) changed = true
                }
                key == ENV_OPENCODE_CONFIG && current[key] == OPENCODE_CONFIG -> {
                    current.remove(key)
                    changed = true
                }
                key == ENV_PI_DIR && current[key] == PI_DIR -> {
                    current.remove(key)
                    changed = true
                }
            }
        }
        if (changed) {
            EnvVault.save(rootfs, current)
            EnvVault.ensureHook(rootfs)
        }
        if (backupFile.isFile) runCatching { backupFile.delete() }
    }

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}
