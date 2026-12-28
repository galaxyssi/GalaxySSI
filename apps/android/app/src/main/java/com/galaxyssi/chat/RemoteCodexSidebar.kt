package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** A thread belongs to exactly one visible section, regardless of its working directory. */
internal class RemoteCodexSidebar(
    chats: Collection<JSONObject>, projects: Map<String, String>, query: String, archived: Boolean
) {
    val pinned = mutableListOf<JSONObject>()
    val folders = linkedMapOf<String, MutableList<JSONObject>>()
    val recent = mutableListOf<JSONObject>()

    companion object {
        fun mergeRecent(chats: MutableMap<String, JSONObject>, entries: JSONArray?): Boolean {
            if (entries == null) return false
            var changed = false
            for (index in 0 until entries.length()) {
                val row = entries.getJSONObject(index)
                val thread = row.optString("thread")
                if (thread.isBlank() || row.optBoolean("archived")) continue
                val chat = chats[thread]
                if (chat == null) {
                    chats[thread] = row
                    changed = true
                } else if (update(chat, row)) changed = true
            }
            return changed
        }

        fun update(chat: JSONObject, row: JSONObject): Boolean {
            if (row.optString("thread") != chat.optString("thread")) return false
            var changed = false
            for (key in listOf("state", "unread", "title", "updated_at", "project_ref", "folder", "branch")) {
                if (row.isNull(key) || row.opt(key) == chat.opt(key)) continue
                chat.put(key, row.get(key))
                changed = true
            }
            // A full catalog row can retire an old branch; state-only polls cannot.
            if (row.has("project_ref") && row.has("folder") && row.isNull("branch") && chat.has("branch")) {
                chat.remove("branch")
                changed = true
            }
            return changed
        }
    }

    init {
        val filter = query.trim()
        if (!archived) projects.forEach { (ref, name) ->
            if (name.contains(filter, true)) folders[ref] = mutableListOf()
        }
        for (chat in chats) {
            if (chat.optBoolean("archived") != archived) continue
            if (filter.isNotEmpty() && listOf("title", "thread", "branch", "folder").none {
                    chat.optString(it).contains(filter, ignoreCase = true)
                }) continue
            val ref = chat.optString("project_ref")
            when {
                !archived && chat.optInt("pin", -1) >= 0 -> pinned.add(chat)
                !archived && ref in projects -> folders.getOrPut(ref) { mutableListOf() }.add(chat)
                else -> recent.add(chat)
            }
        }
        pinned.sortBy { it.getInt("pin") }
        val byDate = compareByDescending<JSONObject> { it.optLong("updated_at") }
        recent.sortWith(byDate)
        folders.values.forEach { it.sortWith(byDate) }
    }
}
