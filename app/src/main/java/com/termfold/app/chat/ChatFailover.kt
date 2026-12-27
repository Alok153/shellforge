package com.termfold.app.chat

import org.json.JSONArray
import org.json.JSONObject

/** One ordered entry in the optional Auto-Failover Pool. */
data class FailoverTarget(
    val id: String,
    /** Vault provider id OR [LOCAL_PROVIDER_ID] for the currently loaded local model. */
    val providerId: String,
    val model: String = "",
    val label: String = "",
) {
    val isLocal: Boolean get() = providerId == LOCAL_PROVIDER_ID

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("providerId", providerId)
        .put("model", model)
        .put("label", label)

    companion object {
        const val LOCAL_PROVIDER_ID = "local"

        fun fromJson(json: JSONObject): FailoverTarget = FailoverTarget(
            id = json.optString("id").trim(),
            providerId = json.optString("providerId").trim(),
            model = json.optString("model").trim(),
            label = json.optString("label").trim(),
        )
    }
}

data class FailoverPool(
    val enabled: Boolean = false,
    val targets: List<FailoverTarget> = emptyList(),
) {
    fun normalized(): FailoverPool = copy(
        targets = targets.filter { it.id.isNotBlank() && (it.providerId.isNotBlank()) }
            .distinctBy { it.id },
    )

    fun toJson(): JSONObject {
        val array = JSONArray()
        normalized().targets.forEach { array.put(it.toJson()) }
        return JSONObject().put("enabled", enabled).put("targets", array)
    }

    companion object {
        fun fromJson(json: JSONObject?): FailoverPool {
            if (json == null) return FailoverPool()
            val array = json.optJSONArray("targets") ?: JSONArray()
            val targets = (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { runCatching { FailoverTarget.fromJson(it) }.getOrNull() }
            }.filter { it.id.isNotBlank() && it.providerId.isNotBlank() }
            return FailoverPool(
                enabled = json.optBoolean("enabled", false),
                targets = targets,
            ).normalized()
        }
    }
}

/**
 * Router with per-target cooldown (default 60s). Pure JVM: callers supply the clock so failover
 * rotation, cooldown expiry and local fallback are unit-testable without HTTP.
 */
class FailoverRouter(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val cooldownUntil = LinkedHashMap<String, Long>()

    fun isCoolingDown(targetId: String, nowMs: Long): Boolean {
        val until = cooldownUntil[targetId] ?: return false
        if (nowMs >= until) {
            cooldownUntil.remove(targetId)
            return false
        }
        return true
    }

    /** Targets in user order, skipping cooling-down entries. Falls back to all if all cooled. */
    fun healthyTargets(targets: List<FailoverTarget>, nowMs: Long): List<FailoverTarget> {
        val healthy = targets.filter { !isCoolingDown(it.id, nowMs) }
        return if (healthy.isNotEmpty()) healthy else targets
    }

    fun markFailure(targetId: String, nowMs: Long): Long {
        val until = nowMs + cooldownMs
        cooldownUntil[targetId] = until
        return until
    }

    fun markSuccess(targetId: String) {
        cooldownUntil.remove(targetId)
    }

    fun cooldownRemainingMs(targetId: String, nowMs: Long): Long =
        ((cooldownUntil[targetId] ?: 0L) - nowMs).coerceAtLeast(0L)

    fun clear() = cooldownUntil.clear()

    companion object {
        const val DEFAULT_COOLDOWN_MS = 60_000L
        private const val PREF_COOLDOWN_MS = 60_000L
    }
}

/** Resolved runtime endpoint for one failover attempt. */
data class ResolvedFailoverTarget(
    val target: FailoverTarget,
    val endpointUrl: String,
    val apiKey: String,
    val model: String,
    val label: String,
    val isLocal: Boolean,
)

/**
 * Resolves a persisted [FailoverPool] order against the vault providers and local server config.
 * Missing/deleted providers are skipped; an optional final local target only resolves when a
 * model is loaded in memory (maybe with CLI wiring off).
 */
object FailoverResolver {
    fun targets(
        pool: FailoverPool,
        providers: List<ChatProvider>,
        local: ResolvedLocalEndpoint?,
    ): List<ResolvedFailoverTarget> {
        val byId = providers.associateBy { it.id }
        val out = ArrayList<ResolvedFailoverTarget>()
        pool.normalized().targets.forEach { target ->
            if (target.isLocal) {
                if (local != null) {
                    out += ResolvedFailoverTarget(
                        target = target,
                        endpointUrl = local.endpointUrl,
                        apiKey = local.apiKey,
                        model = local.model,
                        label = target.label.ifBlank { "Local · ${local.model}" },
                        isLocal = true,
                    )
                }
                return@forEach
            }
            val provider = byId[target.providerId] ?: return@forEach
            val enabled = provider.enabledModels.ifEmpty { provider.models }
            val chosen = target.model.takeIf { it.isNotBlank() && (enabled.isEmpty() || it in enabled) }
                ?: provider.activeModel.takeIf { it.isNotBlank() }
                ?: enabled.firstOrNull().orEmpty()
            if (chosen.isBlank()) return@forEach
            out += ResolvedFailoverTarget(
                target = target,
                endpointUrl = provider.endpointUrl,
                apiKey = provider.apiKey,
                model = chosen,
                label = target.label.ifBlank { "${provider.name} · $chosen" },
                isLocal = false,
            )
        }
        return out
    }

    fun buildPoolTargets(providers: List<ChatProvider>, includeLocal: Boolean): List<FailoverTarget> {
        val out = ArrayList<FailoverTarget>()
        providers.forEach { provider ->
            val models = provider.enabledModels.ifEmpty { provider.models }
            val chosen = provider.activeModel.takeIf { it.isNotBlank() } ?: models.firstOrNull()
            if (chosen != null) {
                out += FailoverTarget(
                    id = "cloud:${provider.id}:$chosen",
                    providerId = provider.id,
                    model = chosen,
                    label = "${provider.name} · $chosen",
                )
            }
        }
        if (includeLocal) {
            out += FailoverTarget(
                id = "local:active",
                providerId = FailoverTarget.LOCAL_PROVIDER_ID,
                model = "",
                label = "Local active model",
            )
        }
        return out
    }
}

data class ResolvedLocalEndpoint(
    val endpointUrl: String,
    val apiKey: String,
    val model: String,
)
