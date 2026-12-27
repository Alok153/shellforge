package com.termfold.app.chat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.termfold.app.core.CustomProvider
import com.termfold.app.core.CustomProviderWiring
import com.termfold.app.core.CustomProviders
import com.termfold.app.shell.ShellPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** URL helpers shared by the vault, provider form and chat client. Pure JVM for unit tests. */
object ChatUrls {
    const val DEFAULT_API_PATH = "/chat/completions"

    /**
     * Trims whitespace/trailing slashes and folds a pasted full chat-completions endpoint back to
     * its base (so the form always stores `<base>/v1` and keeps [apiPath] meaningful). Localhost
     * and explicitly typed `/v1` paths are preserved.
     */
    fun normalizeBaseUrl(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) return ""
        value = value.trimEnd('/')
        val chatSuffix = "/chat/completions"
        if (value.endsWith(chatSuffix, ignoreCase = true)) {
            value = value.dropLast(chatSuffix.length).trimEnd('/')
        }
        return value
    }

    fun normalizeApiPath(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return DEFAULT_API_PATH
        if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
            return value
        }
        val withSlash = if (value.startsWith("/")) value else "/$value"
        return if (withSlash.length > 1) withSlash.trimEnd('/') else withSlash
    }

    fun chatEndpoint(baseUrl: String, apiPath: String = DEFAULT_API_PATH): String {
        val path = normalizeApiPath(apiPath)
        if (path.startsWith("http://", ignoreCase = true) || path.startsWith("https://", ignoreCase = true)) {
            return path
        }
        val base = normalizeBaseUrl(baseUrl)
        if (base.isEmpty()) return ""
        return base + path
    }

    fun modelsUrl(baseUrl: String): String {
        val base = normalizeBaseUrl(baseUrl)
        if (base.isEmpty()) return ""
        return if (base.endsWith("/models", ignoreCase = true)) base else "$base/models"
    }

    /** Accepts OpenAI `{data:[{id}]}`, `{models:[{id|name}]}` or a raw array of ids/objects. */
    fun parseModelsResponse(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        fun add(raw: String?) {
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        }
        fun parseArray(array: JSONArray?) {
            if (array == null) return
            for (i in 0 until array.length()) {
                when (val item = array.opt(i)) {
                    is String -> add(item)
                    is JSONObject -> add(
                        item.optString("id").ifBlank {
                            item.optString("name").ifBlank { item.optString("model") }
                        },
                    )
                }
            }
        }
        runCatching {
            val root = JSONObject(trimmed)
            when {
                root.has("data") -> parseArray(root.optJSONArray("data"))
                root.has("models") -> parseArray(root.optJSONArray("models"))
                root.has("id") -> add(root.optString("id"))
            }
        }.onFailure { runCatching { parseArray(JSONArray(trimmed)) } }
        return out.toList()
    }
}

/** One cloud provider stored encrypted in the [ProviderVault]. */
data class ChatProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String = "",
    val apiPath: String = ChatUrls.DEFAULT_API_PATH,
    val includeHistory: Boolean = true,
    val syncToShell: Boolean = false,
    val models: List<String> = emptyList(),
    val enabledModels: List<String> = emptyList(),
    val activeModel: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun normalized(): ChatProvider {
        val cleanModels = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val cleanEnabled = enabledModels.map { it.trim() }.filter { it in cleanModels }.distinct()
        val active = activeModel.trim().takeIf { it in cleanEnabled }
            ?: cleanEnabled.firstOrNull().orEmpty()
        return copy(
            id = id.trim(),
            name = name.trim(),
            baseUrl = ChatUrls.normalizeBaseUrl(baseUrl),
            apiKey = apiKey.trim(),
            apiPath = ChatUrls.normalizeApiPath(apiPath),
            models = cleanModels,
            enabledModels = cleanEnabled,
            activeModel = active.takeIf { it in cleanModels }.orEmpty(),
        )
    }

    val endpointUrl: String get() = ChatUrls.chatEndpoint(baseUrl, apiPath)
    val modelsUrl: String get() = ChatUrls.modelsUrl(baseUrl)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("baseUrl", baseUrl)
        .put("apiKey", apiKey)
        .put("apiPath", apiPath)
        .put("includeHistory", includeHistory)
        .put("syncToShell", syncToShell)
        .put("models", JSONArray().apply { models.forEach { put(it) } })
        .put("enabledModels", JSONArray().apply { enabledModels.forEach { put(it) } })
        .put("activeModel", activeModel)
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(json: JSONObject): ChatProvider {
            val name = json.optString("name").trim()
            val id = json.optString("id").trim().ifBlank { ChatProviders.slug(name) }
            fun readArray(key: String): List<String> =
                json.optJSONArray(key)?.let { arr ->
                    (0 until arr.length()).mapNotNull { i -> arr.optString(i).trim().takeIf { it.isNotEmpty() } }
                }.orEmpty()
            return ChatProvider(
                id = id,
                name = name,
                baseUrl = ChatUrls.normalizeBaseUrl(json.optString("baseUrl")),
                apiKey = json.optString("apiKey").trim(),
                apiPath = ChatUrls.normalizeApiPath(json.optString("apiPath").ifBlank { ChatUrls.DEFAULT_API_PATH }),
                includeHistory = json.optBoolean("includeHistory", true),
                syncToShell = json.optBoolean("syncToShell", false),
                models = readArray("models").distinct(),
                enabledModels = readArray("enabledModels").distinct(),
                activeModel = json.optString("activeModel").trim(),
                createdAt = json.optLong("createdAt", System.currentTimeMillis()),
            ).normalized()
        }
    }
}

object ChatProviders {
    fun slug(name: String): String {
        val cleaned = name.trim().lowercase(java.util.Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
        return cleaned.ifBlank { "provider" }
    }

    fun newId(name: String, existingIds: Collection<String>): String {
        val base = slug(name)
        if (base !in existingIds) return base
        var index = 2
        while ("$base-$index" in existingIds) index++
        return "$base-$index"
    }
}

data class ProviderTemplate(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiPath: String = ChatUrls.DEFAULT_API_PATH,
    val keyHint: String = "",
    val note: String = "",
)

object ProviderTemplates {
    val all: List<ProviderTemplate> = listOf(
        ProviderTemplate(
            id = "google-ai-studio",
            name = "Google AI Studio (Gemini)",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            keyHint = "AIza…",
            note = "OpenAI-compatible Gemini endpoint",
        ),
        ProviderTemplate(
            id = "groq",
            name = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            keyHint = "gsk_…",
            note = "Fast Llama / Qwen / Kimi inference",
        ),
        ProviderTemplate(
            id = "openrouter",
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            keyHint = "sk-or-…",
            note = "Multi-model router",
        ),
        ProviderTemplate(
            id = "deepseek",
            name = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            keyHint = "sk-…",
            note = "DeepSeek chat and reasoner",
        ),
        ProviderTemplate(
            id = "custom",
            name = "Custom OpenAI-Compatible",
            baseUrl = "",
            apiPath = ChatUrls.DEFAULT_API_PATH,
            keyHint = "sk-…",
            note = "Ollama, vLLM, LM Studio or any /v1 server",
        ),
    )
}

/** Android Keystore AES-GCM envelope used by [ProviderVault]. */
object VaultCrypto {
    private const val ALIAS = "shellforge_provider_vault_v1"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    fun decrypt(payload: String): String? = runCatching {
        val parts = payload.split(':', limit = 2)
        if (parts.size != 2) return null
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrNull()
}

/**
 * Encrypted API Provider Vault. The JSON envelope (names, base URLs, keys, models) is encrypted
 * with an Android Keystore AES-256-GCM key before being written to app-private preferences.
 */
object ProviderVault {
    private const val PREFS = "shellforge_provider_vault"
    private const val KEY_PAYLOAD = "providers_v1"
    private const val KEY_FAILOVER_POOL = "failover_pool_v1"

    fun encodeFailover(pool: FailoverPool): String = pool.normalized().toJson().toString()

    fun decodeFailover(text: String): FailoverPool =
        runCatching { FailoverPool.fromJson(JSONObject(text)) }.getOrDefault(FailoverPool())

    fun loadFailover(context: Context): FailoverPool {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val payload = prefs.getString(KEY_FAILOVER_POOL, null) ?: return FailoverPool()
        val plain = VaultCrypto.decrypt(payload) ?: return FailoverPool()
        return decodeFailover(plain)
    }

    fun saveFailover(context: Context, pool: FailoverPool): Boolean = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encrypted = VaultCrypto.encrypt(encodeFailover(pool))
        prefs.edit().putString(KEY_FAILOVER_POOL, encrypted).commit()
    }.getOrDefault(false)

    fun encode(providers: List<ChatProvider>): String {
        val array = JSONArray()
        providers.map { it.normalized() }.forEach { array.put(it.toJson()) }
        return JSONObject().put("providers", array).toString()
    }

    fun decode(text: String): List<ChatProvider> {
        if (text.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(text)
            val array = root.optJSONArray("providers") ?: JSONArray(text)
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let { obj -> runCatching { ChatProvider.fromJson(obj) }.getOrNull() }
            }.filter { it.name.isNotBlank() && it.baseUrl.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun load(context: Context): List<ChatProvider> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val payload = prefs.getString(KEY_PAYLOAD, null) ?: return emptyList()
        val plain = VaultCrypto.decrypt(payload) ?: return emptyList()
        return decode(plain)
    }

    fun save(context: Context, providers: List<ChatProvider>): Boolean = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encrypted = VaultCrypto.encrypt(encode(providers))
        prefs.edit().putString(KEY_PAYLOAD, encrypted).commit()
    }.getOrDefault(false)

    /** GET <base>/models with encodeURL-safe query/auth handling. Call from an IO dispatcher. */
    fun fetchModels(
        baseUrl: String,
        apiKey: String,
        apiPath: String = ChatUrls.DEFAULT_API_PATH,
        timeoutMs: Int = 10_000,
    ): Result<List<String>> = runCatching {
        val base = ChatUrls.normalizeBaseUrl(baseUrl)
        require(base.isNotBlank()) { "API Base URL is required" }
        val urlText = ChatUrls.modelsUrl(base)
        val url = URL(urlText)
        require(url.protocol == "http" || url.protocol == "https") {
            "Base URL must start with http:// or https://"
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", "application/json")
                apiKey.trim().takeIf { it.isNotEmpty() }?.let {
                    setRequestProperty("Authorization", "Bearer $it")
                }
                // Google AI Studio also accepts x-goog-api-key; harmless for others to omit.
                if (url.host.contains("googleapis.com", ignoreCase = true) && apiKey.isNotBlank()) {
                    setRequestProperty("x-goog-api-key", apiKey.trim())
                }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText().take(300) }
                }.getOrNull().orEmpty()
                throw IOException("HTTP $code from $urlText${if (detail.isBlank()) "" else ": $detail"}")
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val buffer = CharArray(8 * 1024)
                while (out.length < 2 * 1024 * 1024) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    out.append(buffer, 0, read)
                }
                out.toString()
            }
            ChatUrls.parseModelsResponse(text)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}

/**
 * Optional bridge: vault providers flagged `syncToShell` are exposed as custom providers to
 * OpenCode / Pi when "Use Local Model" is OFF. Non-vault custom providers are never modified.
 */
object ChatProviderSync {
    const val VAULT_ID_PREFIX = "vault-"

    fun customProviders(providers: List<ChatProvider>): List<CustomProvider> =
        providers.asSequence()
            .map { it.normalized() }
            .filter { it.syncToShell && it.name.isNotBlank() && it.baseUrl.isNotBlank() }
            .mapNotNull { provider ->
                val enabled = provider.enabledModels.ifEmpty { provider.models }
                val model = provider.activeModel.ifBlank { enabled.firstOrNull().orEmpty() }
                if (model.isBlank()) return@mapNotNull null
                CustomProvider(
                    id = VAULT_ID_PREFIX + provider.id,
                    name = provider.name,
                    baseUrl = provider.baseUrl,
                    apiKey = provider.apiKey,
                    modelId = model,
                    models = enabled,
                )
            }
            .toList()

    /** Runs on an IO thread. Preserves manual custom providers and only rewrites guest config when READY. */
    fun sync(context: Context, providers: List<ChatProvider>) {
        val existing = CustomProviders.load(context).filterNot { it.id.startsWith(VAULT_ID_PREFIX) }
        val merged = existing + customProviders(providers)
        CustomProviders.save(context, merged)
        if (ShellPaths.isReady(context)) {
            CustomProviderWiring.syncIfLocalOff(context, merged)
        }
    }
}
