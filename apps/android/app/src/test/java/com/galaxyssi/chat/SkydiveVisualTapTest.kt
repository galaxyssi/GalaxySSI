package com.galaxyssi.chat

import com.galaxyssi.chat.SkydiveGesture.Area
import com.galaxyssi.chat.SkydiveVisualTap.Line
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SkydiveVisualTapTest {
    private val window = Area(10, 80, 1090, 2340)
    private val target = Line("开始导航", Area(820, 2100, 980, 2160))
    private val motion = SkydiveGesture.control("click", "", target.box)!!
    private val button = PhoneUiNode("0/2", "", "", "id/action", "View",
        "740,2050,1060,2190", true, false, false, false, true, null, false)
    private val panel = button.copy(path = "0", bounds = "10,80,1090,2340")
    private val page = PhoneUiSnapshot(42, "fixture", "1", listOf(panel, button), false, viewport = "10 80 1090 2340")
    private val policy = SkydiveVisualTap

    private val arrow = button.copy(bounds = "840,2070,960,2190", description = "Navigate up", offersClick = true)

    @Test fun compactVirtualIconIsNotTheTitleRecognizedAcrossIt() {
        val view = page.copy(nodes = listOf(panel.copy(text = "Menu"), arrow))
        assertEquals("conflicting_label", policy.resolveAt(view, window, target.box.center, listOf(target)).reason)
        val icon = requireNotNull(policy.describedIcon(view, window, target.box.center))
        assertTrue(icon.contains(target.box.center))
        assertEquals(arrow, SkydiveScene.namedButton(view, view, "返回"))
        assertEquals(arrow, SkydiveScene.namedButton(page.copy(nodes = listOf(panel, arrow)),
            page.copy(nodes = listOf(panel, arrow)), "Back"))
        assertNull(SkydiveScene.namedButton(view, view, "callback"))
        assertNull(policy.describedIcon(view, window, SkydiveGesture.Point(410f, 420f)))
    }

    @Test fun onlyProvenForegroundIconIsEligibleAndAllHitRisksStillCount() {
        val lower = panel.copy(path = "0/1", drawingOrder = 1)
        val upper = arrow.copy(drawingOrder = 2)
        fun icon(vararg nodes: PhoneUiNode) = policy.describedIcon(page.copy(nodes = nodes.toList()), window, target.box.center)
        assertNotNull(icon(upper, lower))
        assertNull(icon(upper, lower.copy(drawingOrder = 2)))
        assertNull(icon(upper, lower.copy(drawingOrder = 3)))
        assertNull(icon(upper, lower.copy(drawingOrder = null)))
        for (blocked in listOf(lower.copy(text = "Delete"), lower.copy(text = "Pay"), lower.copy(enabled = false),
            lower.copy(editable = true), lower.copy(clickHint = SkydivePhonePolicy.ClickHint.PROTECTED))) {
            assertNull(icon(upper, blocked))
        }
        assertNull(icon(upper.copy(offersClick = false)))
        assertNull(icon(upper.copy(description = "Payment")))
    }

    @Test fun unlabeledCompactViewNeedsARealButtonAndNoCompetingText() {
        val blank = arrow.copy(description = "")
        val view = page.copy(nodes = listOf(panel, blank))
        assertNull(policy.describedIcon(view, window, target.box.center))
        assertNotNull(policy.iconPatch(view, window, target.box.center, emptyList()))
        assertNull(policy.iconPatch(view, window, target.box.center, listOf(target)))
        assertNull(policy.iconPatch(view.copy(truncated = true), window, target.box.center, emptyList()))
    }

    @Test fun backIsBoundToAFailedClickAndTheSameObservedWindow() {
        val frame = page.copy(nodes = listOf(arrow))
        fun miss(sent: Boolean?, action: String = "click", error: String = "target_unresolved") =
            SkydiveBack.afterMiss(frame, 5L, 100L, action, error, sent)
        assertNull(miss(null))
        assertNull(miss(true))
        assertNull(miss(false, "back", "not_dispatched"))
        assertNull(miss(false, error = "user_takeover_required"))
        val back = requireNotNull(miss(false))
        assertTrue(back.matches(frame, 5L, 120L))
        assertFalse(back.matches(frame, 6L, 120L))
        assertFalse(back.matches(frame, 5L, 32_000L))
        assertFalse(back.matches(frame.copy(windowId = 9), 5L, 120L))
        assertFalse(back.matches(frame.copy(revision = "2", nodes = listOf(button)), 5L, 120L))
        assertFalse(back.matches(frame.copy(truncated = true), 5L, 120L))
    }

    @Test fun imagePointCanResolveARealIconButNotBlankSpaceTextOrAnotherControl() {
        val icon = button.copy(className = "android.widget.ImageButton", offersClick = true)
        fun patch(node: PhoneUiNode, lines: List<Line> = emptyList()) =
            policy.iconPatch(page.copy(nodes = listOf(node)), window, target.box.center, lines)
        val centre = requireNotNull(patch(icon)).center
        assertEquals(target.box.center.x, centre.x, .5f)
        assertEquals(target.box.center.y, centre.y, .5f)
        assertNull(patch(icon, listOf(target)))
        assertNull(patch(icon.copy(enabled = false)))
        assertNull(patch(icon.copy(offersClick = false)))
        assertNull(patch(icon.copy(checked = false)))
        assertNull(patch(icon.copy(viewId = "id/delete_button")))
        assertNull(patch(icon.copy(clickHint = SkydivePhonePolicy.ClickHint.PROTECTED)))
        assertNull(policy.iconPatch(page.copy(nodes = listOf(panel, icon)), window, target.box.center, emptyList()))
        assertNull(policy.iconPatch(page.copy(nodes = emptyList()), window, target.box.center, emptyList()))
        assertFalse(policy.hasContrast(IntArray(100) { 0x303030 }))
        assertTrue(policy.hasContrast(intArrayOf(0x303030, 0xffffff)))
    }
    @Test fun pointResolutionUsesOnlyTheLineUnderThePointer() {
        fun at(lines: List<Line>) = policy.resolveAt(page, window, motion.paths.single().start, lines)
        assertEquals(target, at(listOf(target)).line)
        assertEquals("not_found", at(listOf(target.copy(box = Area(740, 2060, 820, 2090)))).reason)
        assertEquals("ambiguous", at(listOf(target, target.copy(text = "Other"))).reason)
        assertEquals("sensitive", at(listOf(target.copy(text = "支付"))).reason)
        assertNull(at(listOf(target.copy(box = Area(80, 2100, 980, 2160)))).line)
    }

    @Test fun negotiationFailureHasOnlyOneVideoRetry() {
        val recovery = SkydiveVideoRecovery()
        assertTrue(recovery.retry("unavailable"))
        assertFalse(recovery.retry("timeout"))
        assertFalse(SkydiveVideoRecovery().retry("unsupported"))
    }

    private fun choose(view: PhoneUiSnapshot = page, label: String = target.text,
                       lines: List<Line> = listOf(target)) = policy.resolve(view, window, label, lines)

    @Test fun edgeArtifactNeedsExactIndependentButtonReading() = runBlocking {
        val local = target.copy(text = "打开示例")
        val noisy = local.copy(text = "|打开示例")
        var reads = 0
        val result = policy.resolveLabel(page, window, local.text, listOf(noisy)) {
            assertEquals(Area(740, 2050, 1060, 2190), it)
            reads++
            listOf(local)
        }
        assertEquals(1, reads)
        assertEquals(local, result.line)
        assertEquals(local, policy.resolveLabel(page, window, local.text, listOf(local)) {
            error("An exact first pass needs no second read")
        }.line)
    }

    @Test fun cropCannotSubstituteDifferentTextOrLocation() = runBlocking {
        val noisy = target.copy(text = target.text + "|")
        for (local in listOf(emptyList(), listOf(noisy), listOf(target, noisy),
            listOf(target.copy(text = "其他")), listOf(target.copy(box = Area(744, 2100, 808, 2160))))) {
            assertNull(policy.resolveLabel(page, window, target.text, listOf(noisy)) { local }.line)
        }
    }

    @Test fun ambiguousRiskyAndPartialLabelsCannotTriggerCrop() = runBlocking {
        val noisy = target.copy(text = "|" + target.text)
        val second = noisy.copy(box = Area(40, 100, 300, 180))
        val overlap = page.copy(nodes = page.nodes + button.copy(path = "0/3"))
        suspend fun rejected(view: PhoneUiSnapshot, wanted: String, vararg lines: Line) {
            assertNull(policy.resolveLabel(view, window, wanted, lines.toList()) {
                error("Unexpected crop")
            }.line)
        }
        rejected(page, target.text, noisy, second)
        rejected(page, target.text, target, target.copy(box = second.box))
        rejected(page, target.text, target.copy(text = "取消开始导航"))
        rejected(page, "支付", noisy.copy(text = "|支付"))
        rejected(overlap, target.text, noisy)
        rejected(page.copy(truncated = true), target.text, noisy)
    }

    @Test fun anonymousParentsDoNotVetoAVisuallyIdentifiedButton() {
        assertEquals("missing_label", SkydivePhonePolicy.review(page, page.nodes, "click").reason)
        assertEquals(target, choose().line)
        assertEquals(target, choose(label = "开始 导航").line)
        assertEquals(target.box.center, motion.paths.single().start)
    }

    @Test fun drawOnlySurfaceUsesTheExactLineAndTheWindowOffset() {
        val frame = page.copy(nodes = listOf(panel.copy(clickable = false)))
        assertEquals(target, choose(frame).line)
        assertEquals("not_found", choose(frame, "导航").reason)
        assertEquals("invalid_bounds", choose(lines = listOf(target.copy(box = Area(0, 0, 80, 60)))).reason)
    }

    @Test fun duplicateOrOverlappingChoicesNeverSelectTheNearest() {
        assertEquals("ambiguous", choose(lines = listOf(target, target.copy(box = Area(40, 100, 300, 180)))).reason)
        assertEquals("ambiguous", choose(lines = listOf(target, target.copy(text = "Other"))).reason)
        val covering = button.copy(path = "0/3")
        assertEquals("overlap", choose(page.copy(nodes = listOf(button, covering))).reason)
    }

    @Test fun visualLabelCannotOverrideSensitiveOrConflictingSemantics() {
        for (label in listOf("发送", "Send", "Confirm")) {
            assertNotNull(choose(label = label, lines = listOf(target.copy(text = label))).line)
        }
        for (label in listOf("删除", "支 付", "Delete", "验证码", "确认付款", "购买")) {
            assertNull(choose(label = label, lines = listOf(target.copy(text = label))).line)
        }
        for (other in listOf(button.copy(checked = true), button.copy(enabled = false),
            button.copy(password = true), button.copy(editable = true), button.copy(text = "Settings"),
            button.copy(description = "Pay now"), button.copy(viewId = "id/delete_button"),
            button.copy(clickHint = SkydivePhonePolicy.ClickHint.IMPORTANT))) {
            assertNull(choose(page.copy(nodes = listOf(panel, other))).line)
        }
    }

    @Test fun coveredRowsAreBehindTheToolbarEvenWhenTheirOwnLeafOrderIsHigher() {
        val rear = panel.copy(path = "0/2", drawingOrder = 2)
        val row = rear.copy(path = "0/2/0", bounds = "800,2050,1080,2340", drawingOrder = 80)
        val toolbar = panel.copy(path = "0/1", bounds = "10,2020,1090,2260", drawingOrder = 4)
        val front = button.copy(path = "0/1/0", drawingOrder = 1)
        val layered = page.copy(nodes = listOf(rear, row, toolbar, front))
        assertEquals(target, choose(layered).line)
        assertEquals(target, policy.resolveAt(layered, window, target.box.center, listOf(target)).line)
        val changesBehind = layered.copy(nodes = listOf(rear, row.copy(text = "Ticker"), toolbar, front))
        assertTrue(policy.sameRegion(layered, changesBehind, window, motion))
        for (order in listOf(null, 2, 1)) {
            val changed = layered.copy(nodes = listOf(rear, row, toolbar.copy(drawingOrder = order), front))
            assertFalse(policy.sameRegion(layered, changed, window, motion))
        }
        for (order in listOf(null, 2)) {
            val unknown = layered.copy(nodes = listOf(rear, row, toolbar.copy(drawingOrder = order), front))
            assertEquals("overlap", choose(unknown).reason)
        }
        for (risk in listOf("删除", "转账", "支付")) {
            assertNull(choose(layered.copy(nodes = listOf(rear, row, toolbar, front.copy(text = risk)))).line)
        }
        assertNull(choose(layered.copy(nodes = listOf(rear, row, toolbar,
            front.copy(bounds = "870,2050,920,2180")))).line)
    }

    @Test fun windowStampChecksOriginalUnmarkedTilesWithOffsetAndClippedEdges() {
        val area = Area(17, 38, 100, 165)
        val pixels = IntArray(area.width * area.height) { it }
        val read = { dst: IntArray, x: Int, y: Int, width: Int, height: Int ->
            repeat(height) { row ->
                val start = (y + row) * area.width + x
                pixels.copyInto(dst, row * width, start, start + width)
            }
        }
        val stamp = SkydiveWindowStamp(area, read)
        val box = Area(67, 125, 100, 165)
        pixels[0]++
        assertTrue(stamp.matches(box, read))
        assertFalse(stamp.matches(area, read))
        pixels[pixels.lastIndex]++
        assertFalse(stamp.matches(box, read))
        assertFalse(stamp.matches(box.copy(left = 0), read))
    }

    @Test fun incompleteAndProtectedWindowsNeverAuthorizeVisualTaps() {
        for (view in listOf(page.copy(sliced = true), page.copy(truncated = true), page.copy(regional = true),
            page.copy(packageName = "com.android.permissioncontroller"))) assertNull(choose(view).line)
    }

    @Test fun tickerElsewhereCanChangeButTheButtonCannot() {
        val banner = button.copy(path = "0/1", text = "A", bounds = "20,100,600,250")
        val before = page.copy(nodes = page.nodes + banner)
        val next = page.copy(revision = "2", nodes = page.nodes + banner.copy(text = "B"))
        assertTrue(policy.sameRegion(before, next, window, motion))
        for (moved in listOf(next.copy(windowId = 11), next.copy(viewport = "rotated"),
            next.copy(packageName = "other"), next.copy(nodes = listOf(panel)),
            next.copy(nodes = listOf(panel, button.copy(text = "Send"))),
            next.copy(nodes = next.nodes + button.copy(path = "0/3"))))
            assertFalse(policy.sameRegion(before, moved, window, motion))
    }

    @Test fun recycledListRowStillRequiresItsOriginalContext() {
        val title = button.copy(path = "0/2/1", text = "First", bounds = "10,2060,250,2170")
        val old = page.copy(nodes = listOf(panel.copy(scrollable = true), button, title))
        val next = old.copy(nodes = old.nodes.dropLast(1) + title.copy(text = "Second"))
        assertFalse(policy.sameRegion(old, next, window, motion))
    }
}
