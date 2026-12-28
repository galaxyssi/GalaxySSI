package com.galaxyssi.chat

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class RemoteCodexSidebarTest {
    @Test fun cacheKeySeparatesComputersRoutesAndRepairedDevices() {
        val original = RemoteCodexCache.key("computer", "route", "fingerprint")
        assertEquals(original, RemoteCodexCache.key("computer", "route", "fingerprint"))
        assertNotEquals(original, RemoteCodexCache.key("other", "route", "fingerprint"))
        assertNotEquals(original, RemoteCodexCache.key("computer", "other", "fingerprint"))
        assertNotEquals(original, RemoteCodexCache.key("computer", "route", "new"))
    }

    @Test fun cacheRestoresDisplayMetadataOnly() {
        val row = chat("test", 8, "a").put("state", "input").put("text", "private")
            .put("unread", true).put("catalog", "authorization").put("image", "image-token")
        val snapshot = JSONObject(RemoteCodexCache.snapshot(projects, listOf(row)))
        val saved = snapshot.getJSONArray("entries").getJSONObject(0)
        assertEquals("test", saved.getString("thread"))
        assertEquals("a", saved.getString("project_ref"))
        for (field in listOf("state", "unread", "text", "image", "catalog")) assertFalse(saved.has(field))
    }

    @Test fun cacheBoundsRecentHistoryAndExcludesArchivedThreads() {
        val rows = (1..120).map { chat(it.toString(), it.toLong()) }
        rows.last().put("archived", true)
        val entries = JSONObject(RemoteCodexCache.snapshot(emptyMap(), rows)).getJSONArray("entries")
        assertEquals(30, entries.length())
        assertEquals("119", entries.getJSONObject(0).getString("thread"))
    }

    private val projects = linkedMapOf("b" to "Beta", "a" to "Alpha")
    private fun chat(name: String, date: Long, ref: String = "", pin: Int = -1) = JSONObject()
        .put("thread", name).put("title", name).put("project_ref", ref).put("pin", pin)
        .put("updated_at", date).put("folder", projects[ref] ?: "new-chat")
    private val chats = listOf(chat("one", 10, "a"), chat("two", 2, "b", 0), chat("three", 7),
        chat("four", 21, "a", 1), chat("five", 8, "a"), chat("six", 13, "unknown"),
        chat("archived", 6, "a", 4).put("archived", true))
    private fun List<JSONObject>.ids() = map { it.getString("thread") }

    @Test fun pinOrderWinsOverTimestampsWithoutDuplicates() {
        val view = RemoteCodexSidebar(chats, projects, "", false)
        assertEquals(listOf("two", "four"), view.pinned.ids())
        assertEquals(listOf("b", "a"), view.folders.keys.toList())
        assertTrue(view.folders.getValue("b").isEmpty())
        assertEquals(listOf("one", "five"), view.folders.getValue("a").ids())
        assertEquals(listOf("six", "three"), view.recent.ids())
    }

    @Test fun searchAcrossCollapsedGroupsAndKeepArchiveSeparate() {
        val view = RemoteCodexSidebar(chats, projects, "ALPHA", false)
        assertEquals(listOf("four"), view.pinned.ids())
        assertEquals(listOf("a"), view.folders.keys.toList())
        assertEquals(listOf("one", "five"), view.folders.getValue("a").ids())
        val archive = RemoteCodexSidebar(chats, projects, "", true)
        assertEquals(listOf("archived"), archive.recent.ids())
        assertTrue(archive.folders.isEmpty() && archive.pinned.isEmpty())
    }

    @Test fun oldDesktopDoesNotTurnWorkingDirectoriesIntoProjects() {
        val view = RemoteCodexSidebar(chats, emptyMap(), "", false)
        assertTrue(view.folders.isEmpty())
        assertEquals(6, view.pinned.size + view.recent.size)
    }

    @Test fun sameTitlesRemainDistinctAndRenameResortsByActivity() {
        val first = chat("first", 7).put("title", "Same").put("unread", true)
        val second = chat("second", 9).put("title", "Same")
        fun recent() = RemoteCodexSidebar(listOf(first, second), projects, "", false).recent.ids()
        assertEquals(listOf("second", "first"), recent())
        val row = JSONObject().put("thread", "first").put("title", "Renamed")
            .put("updated_at", 10).put("state", "running")
        assertFalse(RemoteCodexSidebar.update(second, row))
        assertTrue(RemoteCodexSidebar.update(first, row))
        assertFalse(RemoteCodexSidebar.update(first, row))
        assertEquals("Renamed", first.getString("title"))
        assertEquals("Same", second.getString("title"))
        assertTrue(first.getBoolean("unread"))
        assertEquals(listOf("first", "second"), recent())
        assertTrue(RemoteCodexSidebar.update(first, row.put("unread", false).put("state", "completed")))
        assertFalse(first.getBoolean("unread"))
    }

    @Test fun relocatedThreadUpdatesTheCachedGroupWithoutChangingIdentity() {
        val row = chat("one", 1, "a").put("branch", "old")
        val existing = linkedMapOf("one" to row)
        assertFalse(RemoteCodexSidebar.update(row, JSONObject().put("thread", "one")))
        assertEquals("old", row.getString("branch"))
        val recent = JSONArray().put(chat("one", 2, "b"))
        assertTrue(RemoteCodexSidebar.mergeRecent(existing, recent))
        assertFalse(RemoteCodexSidebar.mergeRecent(existing, recent))
        assertFalse(row.has("branch"))
        assertEquals("Beta", row.getString("folder"))
        val sidebar = RemoteCodexSidebar(existing.values, projects, "", false)
        assertEquals(listOf("one"), sidebar.folders.getValue("b").ids())
        assertTrue(sidebar.folders.getValue("a").isEmpty())
    }

    @Test fun liveRecentPageAddsOncePreservesReadStateAndIgnoresArchives() {
        val current = chat("a", 1).put("state", "running").put("unread", true)
        val existing = linkedMapOf("a" to current)
        val incoming = JSONArray().put(chat("a", 3)).put(chat("b", 5))
            .put(chat("archived", 9).put("archived", true))
        assertTrue(RemoteCodexSidebar.mergeRecent(existing, incoming))
        assertFalse(RemoteCodexSidebar.mergeRecent(existing, incoming))
        assertEquals(listOf("b", "a"), RemoteCodexSidebar(existing.values, projects, "", false).recent.ids())
        assertTrue(current.getBoolean("unread"))
        assertEquals("running", current.getString("state"))
    }
}
