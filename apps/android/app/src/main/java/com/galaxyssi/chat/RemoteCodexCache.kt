package com.galaxyssi.chat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Display-only first page. Never restore a catalog, permission, unread bit or live status. */
internal object RemoteCodexCache {
    private const val STORE = "remote_codex_sidebar_v1"
    private val fields = listOf("thread", "title", "updated_at", "project_ref", "folder", "pin")

    fun key(desktop: String, route: String, fingerprint: String): String {
        val identity = JSONArray().put(desktop).put(route).put(fingerprint).toString()
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }
    }

    fun snapshot(projects: Map<String, String>, chats: Collection<JSONObject>): String {
        val folders = JSONArray()
        projects.forEach { (ref, name) -> folders.put(JSONObject().put("ref", ref).put("name", name)) }
        val entries = JSONArray()
        val sidebar = RemoteCodexSidebar(chats, projects, "", false)
        val grouped = sidebar.folders.values.flatMap { it.take(4) }
        for (row in (sidebar.pinned.take(24) + grouped.take(48) + sidebar.recent.take(30))) {
            val copy = JSONObject()
            for (field in fields) if (!row.isNull(field)) copy.put(field, row.get(field))
            entries.put(copy)
        }
        return JSONObject().put("projects", folders).put("entries", entries).toString()
    }

    private fun key(peer: CodexVoiceLink.Companion.PairedTarget) =
        key(peer.desktop, peer.route, peer.fingerprint)

    fun read(context: Context, peer: CodexVoiceLink.Companion.PairedTarget): JSONObject? {
        if (!peer.fullExecutor || peer.fingerprint.isBlank()) return null
        return runCatching {
            val value = AgentEncryptedPreferences(context, STORE).readString(key(peer), "")
            if (value.isBlank()) null else JSONObject(value)
        }.getOrNull()
    }

    fun save(context: Context, peer: CodexVoiceLink.Companion.PairedTarget, value: String) {
        if (!peer.fullExecutor || peer.fingerprint.isBlank()) return
        runCatching {
            val preferences = AgentEncryptedPreferences(context, STORE)
            val key = key(peer)
            if (preferences.readString(key, "") != value) preferences.writeString(key, value)
        }
    }
}
