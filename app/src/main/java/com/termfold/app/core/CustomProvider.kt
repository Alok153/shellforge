package com.termfold.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * One user-defined OpenAI-compatible provider configured in Settings -> API keys.
 * Persisted app-privately in `custom_providers.json` and wired into OpenCode, Pi and the ACP
 * Repair Agent whenever "Use Local Model" is OFF.
 */
data class CustomProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String = "",
    val modelId: String = "",
    val models: List<String> = emptyList(),
) {
    fun normalized(): CustomProvider = copy(
        id = id.trim(),
        name = name.trim(),
        baseUrl = CustomProviders.normalizeBaseUrl(baseUrl),
        apiKey = apiKey.trim(),
        modelId = modelId.trim(),
        models = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("baseUrl", baseUrl)
        .put("apiKey", apiKey)
        .put("modelId", modelId)
        .put("models", JSONArray().apply { models.forEach { put(it) } })

    companion object {
        fun fromJson(json: JSONObject): CustomProvider {
            val name = json.optString("name").trim()
            val idRaw = json.optString("id").trim()
            val id = idRaw.ifBlank { CustomProviders.slug(name) }
            val models = json.optJSONArray("models")?.let { arr ->
                (0 until arr.length()).mapNotNull { index ->
                    arr.optString(index).trim().takeIf { it.isNotEmpty() }
                }
            }.orEmpty()
            return CustomProvider(
                id = id,
                name = name,
                baseUrl = CustomProviders.normalizeBaseUrl(json.optString("baseUrl")),
                apiKey = json.optString("apiKey").trim(),
                modelId = json.optString("modelId").trim(),
                models = models.distinct(),
            )
        }
    }
}

object CustomProviders {

    const val FILE_NAME = "custom_providers.json"
    const val ENV_PREFIX = "SHELLFORGE_CUSTOM_"

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun load(context: Context): List<CustomProvider> = load(file(context))

    fun load(file: File): List<CustomProvider> {
        if (!file.isFile) return emptyList()
        return decode(runCatching { file.readText() }.getOrDefault(""))
    }

    fun save(context: Context, providers: List<CustomProvider>) =
        save(file(context), providers)

    fun save(file: File, providers: List<CustomProvider>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(encode(providers))
        if (!tmp.renameTo(file)) {
            file.writeText(encode(providers))
            tmp.delete()
        }
    }

    fun encode(providers: List<CustomProvider>): String {
        val array = JSONArray()
        providers.forEach { array.put(it.normalized().toJson()) }
        return JSONObject().put("providers", array).toString(2) + "\n"
    }

    fun decode(text: String): List<CustomProvider> {
        if (text.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(text)
            val array = root.optJSONArray("providers") ?: JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                val obj = array.optJSONObject(index) ?: return@mapNotNull null
                runCatching { CustomProvider.fromJson(obj) }.getOrNull()
            }.filter { it.name.isNotBlank() && it.baseUrl.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun normalizeBaseUrl(raw: String): String =
        raw.trim().trimEnd('/')

    fun modelsUrl(baseUrl: String): String {
        val base = normalizeBaseUrl(baseUrl)
        if (base.isBlank()) return ""
        return if (base.endsWith("/models", ignoreCase = true)) base else "$base/models"
    }

    fun slug(name: String): String {
        val cleaned = name.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
        return cleaned.ifBlank { "provider" }
    }

    fun newId(name: String, existingIds: Collection<String> = emptyList()): String {
        val base = "custom-" + slug(name)
        if (base !in existingIds) return base
        var index = 2
        while ("$base-$index" in existingIds) index++
        return "$base-$index"
    }

    /** Guest env var holding this provider's API key, e.g. SHELLFORGE_CUSTOM_CUSTOM_SEANAAI_API_KEY. */
    fun envKey(providerId: String): String {
        val raw = providerId.trim().uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]+"), "_")
            .trim('_')
        val part = raw.removePrefix("CUSTOM_").trim('_').ifBlank { "PROVIDER" }
        return "$ENV_PREFIX${part}_API_KEY"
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
        }.onFailure {
            runCatching { parseArray(JSONArray(trimmed)) }
        }
        return out.toList()
    }

    /** GET <baseUrl>/models with optional Bearer key. Call from an IO dispatcher. */
    fun fetchModels(
        baseUrl: String,
        apiKey: String,
        timeoutMs: Int = 8_000,
    ): Result<List<String>> = runCatching {
        val urlText = modelsUrl(baseUrl)
        require(urlText.isNotBlank()) { "Base URL is required" }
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
            parseModelsResponse(text)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}
