package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class SkydiveSceneTest {
    private val button = PhoneUiNode("0/1", "Explore", "", "id/explore", "Button",
        "300,100,400,200", true, false, false, false, true, null, false)
    private val timer = button.copy(path = "0/0", text = "12:01", viewId = "clock",
        className = "TextView", bounds = "0,0,200,80", clickable = false)
    private val window = SkydiveGesture.Area(0, 0, 1000, 2000)
    private val tap = SkydiveGesture.control("click", "", SkydiveScene.bounds(button, window)!!)!!
    private val base = PhoneUiSnapshot(9, "fixture", "a", listOf(timer, button), false, viewport = "0 0 1000 2000")
    private fun changed(vararg nodes: PhoneUiNode) = base.copy(revision = "b", nodes = nodes.toList())

    @Test fun unrelatedTextCanTickWithoutInvalidatingAnIdentifiedButton() {
        val next = changed(timer.copy(text = "12:02"), button)
        assertTrue(SkydiveScene.settled(base, next))
        assertTrue(SkydiveScene.sameTouch(base, next, button, window, tap))
        assertFalse(SkydiveScene.sameTouch(base, next, null, window, tap))
        assertFalse(SkydiveScene.sameTouch(base, next.copy(truncated = true), button, window, tap))
    }

    @Test fun samePixelsInAnotherWindowOrAfterRotationAreNotAuthorization() {
        listOf(base.copy(viewport = "rotated"), base.copy(packageName = "other"),
            base.copy(windowId = 10)).forEach { next ->
            assertFalse(SkydiveScene.sameTouch(base, next, button, window, tap))
            assertFalse(SkydiveScene.settled(base, next))
        }
    }

    @Test fun newIndexDoesNotRetargetOldLeaseAndAnOverlayInvalidatesTheTouch() {
        val earlier = timer.copy(clickable = true, text = "Clock")
        val next = changed(earlier, button)
        assertEquals(earlier, SkydiveScene.targets(next).first())
        assertTrue(SkydiveScene.sameTouch(base, next, button, window, tap))
        val overlay = earlier.copy(bounds = button.bounds, text = "Confirm")
        assertFalse(SkydiveScene.sameTouch(base, changed(overlay, button), button, window, tap))
        for (other in listOf(button.copy(enabled = false), button.copy(text = "Send"),
            button.copy(bounds = "0,0,60,60"), button.copy(className = "Toggle"),
            button.copy(clickHint = SkydivePhonePolicy.ClickHint.IMPORTANT))) {
            assertFalse(SkydiveScene.sameTouch(base, changed(timer, other), button, window, tap))
        }
    }

    @Test fun recycledRowAndReplacedDescendantLabelsInvalidateTheTarget() {
        val list = timer.copy(path = "0", scrollable = true, text = "")
        val child = button.copy(path = "0/1/0")
        val title = timer.copy(path = "0/1/1", text = "Alice")
        val old = base.copy(nodes = listOf(list, child, title))
        assertFalse(SkydiveScene.matches(old, changed(list, child, title.copy(text = "Bob")), child))
        val previous = base.copy(nodes = listOf(button, title))
        assertFalse(SkydiveScene.matches(previous, changed(button, title.copy(text = "Delete")), button))
    }

    @Test fun onlyAnExplicitMatchingHintIsEmptyAndDraftChangesInvalidateInput() {
        val field = button.copy(editable = true, editorHint = "Search", text = "")
        val empty = SkydiveScene.editorText("Search", "Search", true)
        assertEquals("", empty)
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, SkydivePhonePolicy.decide("set_text", "", field))
        for (text in listOf(SkydiveScene.editorText("Search", "Search", false),
            SkydiveScene.editorText("Draft", "Search", true), SkydiveScene.editorText(" ", "", true))) {
            val draft = field.copy(text = text)
            assertEquals(SkydivePhonePolicy.Decision.CONFIRM, SkydivePhonePolicy.decide("set_text", "", draft))
            assertFalse(SkydiveScene.matches(base.copy(nodes = listOf(field)), changed(draft), field))
            assertEquals("", SkydivePhonePolicy.visible(draft))
        }
        assertTrue(SkydivePhonePolicy.protectedPage(changed(field.copy(editorHint = "Verification code"))))
    }

    @Test fun nearbyControlsAreOnlyHintsForTheNextRead() {
        val point = SkydiveGesture.Point(280f, 140f)
        val miss = SkydiveGesture.parse("click", window.coordinates(point), window)!!
        val hits = SkydiveScene.hits(base, window, miss)
        assertTrue(hits.isEmpty())
        assertEquals(SkydivePhonePolicy.Decision.REOBSERVE, SkydivePhonePolicy.review(base, hits, "click").decision)
        assertEquals(listOf("p0"), SkydiveScene.nearby(base, window, point))
        assertTrue(SkydiveScene.nearby(changed(button.copy(password = true)), window, point).isEmpty())
        assertTrue(SkydiveScene.nearby(base, window, window.center).isEmpty())
    }

    @Test fun onlyIdenticalNestedControlsCollapseAfterRiskReview() {
        fun review(other: PhoneUiNode) = SkydivePhonePolicy.review(changed(button, other), listOf(button, other), "click")
        val nested = button.copy(path = "0/1/0")
        assertEquals("nested_control", review(nested).reason)
        assertEquals("overlap", review(nested.copy(path = "0/2")).reason)
        assertEquals("overlap", review(nested.copy(text = "More")).reason)
        assertEquals("overlap", review(nested.copy(text = "Send")).reason)
        assertEquals("sensitive", review(nested.copy(text = "Delete")).reason)
        assertEquals("protected", review(nested.copy(text = "Pay now")).reason)
    }

    @Test fun nativeClickUsesRevalidatedAndroidActionAndNeverAnUnrelatedButton() {
        val leaf = button.copy(path = "0/1/1", offersClick = true)
        val outer = button.copy(text = "Tools")
        fun choose(target: PhoneUiNode?, vararg nodes: PhoneUiNode, action: String = "click"): PhoneUiNode? {
            val frame = changed(*nodes)
            val check = SkydivePhonePolicy.review(frame, frame.nodes, action)
            return SkydiveScene.nativeTarget(frame, target, frame.nodes, action, check)
        }
        assertEquals(leaf, choose(leaf.copy(), leaf))
        assertEquals(leaf, choose(leaf.copy(), outer, leaf))
        assertNull(choose(null, outer, leaf))
        assertNull(choose(leaf, outer.copy(path = "0/2"), leaf))
        assertEquals(leaf, choose(leaf, outer.copy(text = "Send"), leaf))
        assertNull(choose(leaf, outer.copy(text = "Delete"), leaf))
        assertNull(choose(leaf, outer.copy(text = "Pay now"), leaf))
        assertNull(choose(button, button))
        assertNull(choose(leaf, leaf, action = "long_click"))
        val long = leaf.copy(offersLongClick = true)
        assertEquals(long, choose(long, long, action = "long_click"))
        assertNull(choose(null, leaf.copy(enabled = false)))
        assertNull(choose(null, leaf.copy(password = true)))
        assertNull(choose(null, leaf.copy(text = "")))
        assertNull(choose(null, leaf.copy(editable = true)))
    }

    @Test fun visualTapFindsOnlyTheUniqueNestedActionOnAnAlignedFrame() {
        val child = button.copy(path = "0/1/1", text = "Details", offersClick = true, bounds = "320,110,380,180")
        fun resolve(parent: PhoneUiNode = button, leaf: PhoneUiNode = child,
                    aligned: Boolean = true, truncated: Boolean = false): PhoneUiNode? {
            val frame = changed(leaf, parent).copy(truncated = truncated)
            val hits = SkydiveScene.hits(frame, window, tap)
            val review = SkydivePhonePolicy.review(frame, hits, "click", aligned)
            return SkydiveScene.nativeTarget(frame, null, hits, "click", review, aligned)
        }
        assertEquals(child, resolve())
        assertNull(resolve(aligned = false))
        assertNull(resolve(truncated = true))
        assertNull(resolve(leaf = child.copy(path = "0/10/1")))
        assertNull(resolve(leaf = child.copy(bounds = button.bounds)))
        assertNull(resolve(leaf = child.copy(bounds = "280,110,380,180")))
        assertNull(resolve(leaf = child.copy(offersClick = false)))
        assertEquals(child.copy(text = "Send"), resolve(leaf = child.copy(text = "Send")))
        assertNull(resolve(leaf = child.copy(text = "Delete")))
        assertNull(resolve(parent = button.copy(text = "Delete")))
        assertNull(resolve(parent = button.copy(clickHint = SkydivePhonePolicy.ClickHint.PROTECTED)))
    }

    @Test fun partialOverlapCanRevealTheSameRowButNeverAnAdjacentButton() {
        val other = button.copy(path = "0/2", text = "Details", bounds = "330,100,370,200")
        fun resolve(adjacent: PhoneUiNode, truncated: Boolean = false) =
            SkydiveScene.clearTap(changed(button, adjacent).copy(truncated = truncated), window, button, "click", tap)
        val alternate = requireNotNull(resolve(other))
        assertNotEquals(tap, alternate)
        assertEquals(listOf(button), SkydiveScene.hits(changed(button, other), window, alternate))
        assertNull(resolve(other.copy(bounds = button.bounds)))
        assertNull(resolve(other.copy(text = "Delete")))
        assertNull(resolve(other.copy(password = true)))
        assertNull(resolve(other, truncated = true))
        assertNull(SkydiveScene.clearTap(changed(button, other), window, button, "click", alternate))
        assertNull(SkydiveScene.clearTap(changed(button, other), window, button, "long_click", tap))
    }

    @Test fun ordinaryToolAndNativeComposerDoNotRequireExtraReview() {
        val read = AgentNativeToolDescriptor(
            id = AgentAndroidSystemNativeTools.AUDIO_STATUS, version = "1.0.0",
            title = "Audio", description = "Audio status", location = AgentNativeToolLocation.ANDROID_SYSTEM,
            inputSchema = AgentNativeJsonSchema.objectSchema(), outputSchema = AgentNativeJsonSchema.objectSchema(),
            risk = AgentNativeToolRisk.LOW, effect = AgentNativeToolEffect.READ_ONLY)
        val compose = read.copy(id = AgentAndroidSystemNativeTools.SMS_COMPOSE_HANDOFF,
            effect = AgentNativeToolEffect.MUTATION, risk = AgentNativeToolRisk.MEDIUM)
        assertFalse(SkydiveApproval.requiresReview(read))
        assertFalse(SkydiveApproval.requiresReview(compose))
        assertTrue(SkydiveApproval.requiresReview(compose.copy(id = AgentAndroidSystemNativeTools.SMS_SEND,
            risk = AgentNativeToolRisk.HIGH)))
        assertTrue(SkydiveApproval.requiresReview(read.copy(requiredPermissions = listOf(
            AgentNativePermissionRequirement(android.Manifest.permission.READ_CALENDAR, "Calendar")))))
        assertTrue(SkydiveApproval.requiresReview(read.copy(requiredConsents = listOf(
            AgentNativeConsentRequirement("test.once", "Consent")))))
        assertTrue(SkydiveApproval.requiresReview(read.copy(effect = null)))
    }

    @Test fun stopBubbleStaysAccessibleAndParksOutsideTouchPath() {
        val safe = window.copy(top = 120, bottom = 1800)
        val bubble = SkydiveGesture.Area(305, 125, 415, 235)
        val free = requireNotNull(SkydiveScene.parkingSpot(bubble, safe, tap))
        assertNotEquals(bubble, free)
        assertFalse(SkydiveScene.obstructs(free, tap))
        assertTrue(safe.contains(free.center))
        assertEquals(bubble.width, free.width)
        assertEquals(free, SkydiveScene.parkingSpot(free, safe, tap))
        assertNull(SkydiveScene.parkingSpot(bubble, safe.copy(right = 100), tap))
        val drag = SkydiveGesture.parse("drag", "350,0,350,1000", window)!!
        assertTrue(SkydiveScene.obstructs(bubble, drag))
        assertFalse(SkydiveScene.obstructs(SkydiveScene.parkingSpot(bubble, safe, drag)!!, drag))
    }

    @Test fun refreshedImageRequiresTheSameActionMapNotTheSameClock() {
        assertTrue(SkydiveScene.sameMap(base, changed(timer.copy(text = "12:02"), button)))
        assertFalse(SkydiveScene.sameMap(base, changed(timer, button.copy(offersClick = true))))
        val icon = button.copy(text = "")
        val child = timer.copy(path = "0/1/0", text = "Explore")
        assertFalse(SkydiveScene.sameMap(base.copy(nodes = listOf(icon, child)),
            changed(icon, child.copy(text = "Delete"))))
    }

    @Test fun callbackAndNodeResultsNeverAuthorizeReplayOnUncertainty() {
        assertEquals(false, SkydiveDispatch.NOT_SENT.sent)
        assertEquals(true, SkydiveDispatch.CANCELLED.sent)
        assertEquals(true, SkydiveDispatch.TIMED_OUT.sent)
        assertNull(SkydiveDispatch.NODE_UNVERIFIED.sent)
    }
}
