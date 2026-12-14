package com.termfold.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.termfold.app.core.AppData
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.DefaultSessions
import com.termfold.app.core.Folder
import com.termfold.app.core.Session
import com.termfold.app.core.SessionKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "termfold")

class FolderStore(private val context: Context) {

    private val key = stringPreferencesKey("folders_json")

    val data: Flow<AppData> = context.dataStore.data.map { preferences ->
        decode(preferences[key])
    }

    suspend fun update(transform: (AppData) -> AppData) {
        context.dataStore.edit { preferences ->
            val next = transform(decode(preferences[key]))
            preferences[key] = encode(next)
        }
    }

    private fun decode(raw: String?): AppData {
        if (raw.isNullOrBlank()) return AppData()
        return runCatching {
            val root = JSONObject(raw)
            val folders = root.optJSONArray("folders") ?: JSONArray()
            AppData(
                folders = List(folders.length()) { index ->
                    folders.getJSONObject(index).toFolder()
                },
                defaultSessions = root.optJSONArray("defaultSessions")
                    ?.let { array -> List(array.length()) { index -> array.getJSONObject(index).toDefaultSession() } }
                    ?.let(DefaultSessions::ensureBase)
                    ?: DefaultSessions.initial(),
            )
        }.getOrElse { AppData() }
    }

    private fun encode(data: AppData): String {
        val folders = JSONArray()
        data.folders.forEach { folders.put(it.toJson()) }
        val defaults = JSONArray()
        data.defaultSessions.forEach { defaults.put(it.toJson()) }
        return JSONObject()
            .put("folders", folders)
            .put("defaultSessions", defaults)
            .toString()
    }

    private fun JSONObject.toFolder(): Folder {
        val sessions = optJSONArray("sessions") ?: JSONArray()
        return Folder(
            id = getString("id"),
            name = getString("name"),
            path = optString("path"),
            tint = optInt("tint"),
            sessions = List(sessions.length()) { index ->
                val session = sessions.getJSONObject(index)
                Session(
                    id = session.getString("id"),
                    name = session.getString("name"),
                    command = session.optString("command"),
                    tint = session.optInt("tint"),
                    acpAgentId = session.optString("acpAgentId"),
                    installCommand = session.optString("installCommand"),
                )
            },
        )
    }

    private fun Folder.toJson(): JSONObject {
        val sessionArray = JSONArray()
        sessions.forEach { session ->
            sessionArray.put(
                JSONObject()
                    .put("id", session.id)
                    .put("name", session.name)
                    .put("command", session.command)
                    .put("tint", session.tint)
                    .put("acpAgentId", session.acpAgentId)
                    .put("installCommand", session.installCommand)
            )
        }
        return JSONObject()
            .put("id", id)
            .put("name", name)
            .put("path", path)
            .put("tint", tint)
            .put("sessions", sessionArray)
    }

    private fun JSONObject.toDefaultSession(): DefaultSession = DefaultSession(
        id = getString("id"),
        name = optString("name"),
        command = optString("command"),
        kind = if (optString("kind").equals("acp", ignoreCase = true)) SessionKind.ACP else SessionKind.SHELL,
        installCommand = optString("installCommand"),
        enabled = optBoolean("enabled", true),
        builtIn = optBoolean("builtIn", false),
        presetKey = optString("presetKey"),
    )

    private fun DefaultSession.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("command", command)
        .put("kind", if (kind == SessionKind.ACP) "acp" else "shell")
        .put("installCommand", installCommand)
        .put("enabled", enabled)
        .put("builtIn", builtIn)
        .put("presetKey", presetKey)
}
