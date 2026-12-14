package com.termfold.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Writes the tiny provider-config files both terminals need for NVIDIA NIM.
 *
 * OpenCode gets a private config selected with OPENCODE_CONFIG, and Pi gets a private agent
 * directory selected with PI_CODING_AGENT_DIR. Neither touches the user's existing configuration,
 * and both read the key from the env vault at request time, so rotating NVIDIA_API_KEY does not
 * require rewriting anything here.
 */
object NvidiaWiring {

    const val CONFIG_DIR = "/root/.shellforge/nvidia"
    const val OPENCODE_CONFIG = "$CONFIG_DIR/opencode.json"
    const val PI_DIR = "$CONFIG_DIR/pi"

    fun ensure(rootfs: File, models: List<FreeModel>) {
        val nvidia = models.filter { it.isNvidia }
            .ifEmpty { FreeAgentsCatalog.curatedNvidiaModels() }
            .distinctBy { it.id }
        val configDir = File(rootfs, CONFIG_DIR.trimStart('/'))
        writeIfChanged(File(configDir, "opencode.json"), openCodeConfig(nvidia))
        writeIfChanged(File(configDir, "pi/models.json"), piConfig(nvidia))
    }

    private fun openCodeConfig(models: List<FreeModel>): String {
        val modelMap = JSONObject()
        models.forEach { model ->
            modelMap.put(
                model.id,
                JSONObject()
                    .put("name", model.shortName)
                    .put("limit", JSONObject().put("context", 128_000).put("output", 16_384)),
            )
        }
        val provider = JSONObject()
            .put("npm", "@ai-sdk/openai-compatible")
            .put("name", "NVIDIA NIM")
            .put(
                "options",
                JSONObject()
                    .put("baseURL", NVIDIA_BASE_URL)
                    .put("apiKey", "{env:NVIDIA_API_KEY}"),
            )
            .put("models", modelMap)
        return JSONObject()
            .put("\$schema", "https://opencode.ai/config.json")
            .put("provider", JSONObject().put("nvidia", provider))
            .toString(2) + "\n"
    }

    private fun piConfig(models: List<FreeModel>): String {
        val list = JSONArray()
        models.forEach { model ->
            list.put(
                JSONObject()
                    .put("id", model.id)
                    .put("name", model.shortName)
                    .put("reasoning", false)
                    .put("input", JSONArray().put("text"))
                    .put("contextWindow", 128_000)
                    .put("maxTokens", 16_384),
            )
        }
        val provider = JSONObject()
            .put("name", "NVIDIA NIM")
            .put("baseUrl", NVIDIA_BASE_URL)
            .put("api", "openai-completions")
            .put("apiKey", "\$NVIDIA_API_KEY")
            .put("models", list)
        return JSONObject()
            .put("\$schema", "https://pi.dev/schemas/models.schema.json")
            .put("providers", JSONObject().put("nvidia", provider))
            .toString(2) + "\n"
    }

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}
