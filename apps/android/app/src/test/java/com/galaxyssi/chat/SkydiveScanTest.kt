package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class SkydiveScanTest {
    private val key = SkydiveScan.Window(3, "fixture", "0 0 1000 2000")
    private val button = PhoneUiNode("0/1", "Search", "", "id/search", "Button",
        "300,100,400,200", true, false, false, false, true, null, false, offersClick = true)
    private val ticker = button.copy(path = "0/2", text = "Changing", viewId = "id/card", bounds = "10,530,320,620")
    private val viewport = SkydiveGesture.Area(0, 0, 1000, 2000)
    private val tap = SkydiveGesture.control("click", "", SkydiveScene.bounds(button, viewport)!!)!!
    private fun page(rev: String, vararg nodes: PhoneUiNode) =
        PhoneUiSnapshot(key.id, key.pkg, rev, nodes.toList(), false, viewport = key.viewport)
    private val visits = mutableListOf<String>()

    private fun scan(size: Int, previous: SkydiveScan.Cursor? = null, window: SkydiveScan.Window = key,
                     priority: String? = null, region: SkydiveScan.Region? = null, budget: Int = 10): SkydiveScan.Slice {
        visits.clear()
        return SkydiveScan.read(window, "0", previous, priority, region,
            child = { parent, index -> "$parent/$index".also { visits.add(it) } },
            count = { if (it == "0") size else 0 },
            describe = { _, path -> if (path == "0") null else button.copy(path = path, text = "Item $path") },
            expired = { visits.size >= budget })
    }

    @Test fun bigFlatPageYieldsBothEndsBeforeBudgetAndContinuesBeyondFirstSlice() {
        val first = scan(1500)
        assertTrue(first.incomplete)
        assertEquals(10, visits.size)
        assertTrue(first.cursor.hot.containsAll(listOf("0/0", "0/1499")))
        val second = scan(1500, first.cursor)
        assertTrue(second.nodes.any { it.path !in first.cursor.hot })
        assertTrue(second.nodes.any { it.path in first.cursor.hot })
        assertEquals(second.nodes.map { it.path }.distinct().size, second.nodes.size)
        scan(1500, second.cursor, priority = "0/710")
        assertEquals("0/710", visits.first())
        scan(1500, second.cursor, window = key.copy(viewport = "rotated"), priority = "0/710")
        assertEquals("0/0", visits.first())
    }

    @Test fun aStalePathCannotProduceContentFromThePreviousWindow() {
        val first = scan(400)
        val reduced = scan(2, first.cursor)
        assertEquals(listOf("0/0", "0/1"), reduced.nodes.map { it.path })
        assertFalse(reduced.incomplete)
        val empty = scan(0, first.cursor, window = key.copy(id = 99))
        assertTrue(empty.nodes.isEmpty())
    }

    @Test fun rotatingCardAndUnrelatedNewNodesDoNotInvalidateSearch() {
        val old = page("1", button, ticker)
        val now = page("2", ticker.copy(text = "Another"), button, ticker.copy(path = "0/3"))
        val stable = requireNotNull(SkydiveScene.stableControls(old, now))
        assertEquals(listOf(button), SkydiveScene.targets(stable))
        assertFalse(SkydiveScene.sameMap(old, stable))
        assertTrue(SkydiveScene.sameTouch(old, now, button, viewport, tap))
        assertFalse(SkydiveScene.sameTouch(old, now, null, viewport, tap))
        assertNull(SkydiveScene.stableControls(old, now.copy(windowId = 22)))
        val moved = page("3", button.copy(bounds = "500,100,600,200"))
        assertTrue(SkydiveScene.targets(SkydiveScene.stableControls(old, moved)!!).isEmpty())
    }

    @Test fun nodeRecheckReadsOnlyTargetRegionAndKnownOverlaps() {
        val previous = scan(500)
        val region = SkydiveScene.region(page("old", button, ticker), button, viewport, tap)
        val local = scan(500, previous.cursor, region = region)
        assertEquals(listOf("0/1"), visits)
        assertFalse(local.incomplete)
        val old = page("old", button, ticker)
        val rechecked = page("latest", button).copy(regional = true)
        assertTrue(SkydiveScene.sameTouch(old, rechecked, button, viewport, tap))
        assertFalse(SkydiveScene.exact(old, rechecked.copy(revision = "old")))
        assertFalse(SkydiveScene.sameTouch(old, rechecked.copy(nodes = listOf(button.copy(text = "Other"))),
            button, viewport, tap))
    }

    @Test fun unseenRowChildrenAreNotStableAndPartialFramesNeverAuthorizeRawCoordinates() {
        val row = ticker.copy(path = "0", scrollable = true, clickable = false)
        val first = page("1", row, button).copy(sliced = true,
            scan = SkydiveScan.Cursor(key, listOf(button.path), listOf("0/3")))
        val next = first.copy(revision = "2")
        assertFalse(SkydiveScene.exact(first, first))
        assertFalse(SkydiveScene.sameMap(first, first))
        assertTrue(SkydiveScene.matches(first, next, button))
        val pending = next.copy(scan = next.scan!!.copy(pending = listOf("0/1/3")))
        assertFalse(SkydiveScene.matches(first, pending, button))
        assertFalse(SkydiveScene.sameTouch(first, next, null, viewport, tap))
    }
}
