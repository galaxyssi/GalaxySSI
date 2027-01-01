package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class SkydiveGateTest {
    @Test fun fallbackNeedsNegotiationAndConsumesExactlyOneCurrentRevision() {
        val gate = SkydiveGate()
        val revision = gate.complete()
        fun back(id: Int, rev: String = revision, enabled: Boolean = true, target: Boolean = false) =
            gate.begin(id.toString().padStart(32, '0'), 0, "back", rev, target, enabled)
        assertNotNull(back(1, enabled = false))
        assertNotNull(back(2, target = true))
        assertEquals("observe_again", back(3, "old"))
        assertNull(back(4))
        assertEquals("busy", back(5))
        gate.complete()
        assertEquals("duplicate_or_invalid", back(4))
        assertEquals("observe_again", back(6))
    }

    @Test fun launchedBeforeOverlayIsReadyOnlyWaitsForFocusAndPointer() = runBlocking {
        var ms = 0L
        val ready = SkydiveHandoff.await({ true }, {
            val foreground = ms >= 38
            val pointer = ms >= 250
            foreground && pointer
        }) { ms += it }
        assertTrue(ready)
        assertTrue(ms in 250L..325L)
        assertTrue(SkydiveHandoff.await({ true }, { true }) { fail("Already ready") })
    }

    @Test fun stoppedOrLockedDuringHandoffCannotBecomeReady() = runBlocking {
        var active = true
        var polls = 0
        assertFalse(SkydiveHandoff.await({ active }, { ++polls > 1 }) { active = false })
        assertEquals(1, polls)
        var elapsed = 0L
        assertFalse(SkydiveHandoff.await({ true }, { false }) { elapsed += it })
        assertEquals(2000L, elapsed)
    }

    private val area = SkydiveGesture.Area(80, 150, 1081, 651)

    @Test fun onlyOneProjectionRequestAcrossReconnectsAndDelayedApproval() {
        val stream = SkydiveStream()
        assertEquals(SkydiveStream.Binding.REQUEST, stream.bind(SkydiveFrames()))
        stream.detach()
        val first = SkydiveFrames()
        assertEquals(SkydiveStream.Binding.WAIT, stream.bind(first))
        stream.grant()
        val outstanding = first.offer(byteArrayOf(1))!!
        stream.detach()
        assertNull(stream.frames)
        assertNull(first.take(outstanding))
        assertNull(first.offer(byteArrayOf(2)))
        val second = SkydiveFrames()
        assertEquals(SkydiveStream.Binding.RESUME, stream.bind(second))
        val fresh = second.offer(byteArrayOf(3))!!
        first.consumed(outstanding)
        assertArrayEquals(byteArrayOf(3), second.take(fresh))
        stream.close()
        assertFalse(stream.resumable)
        assertEquals(SkydiveStream.Binding.OFF, stream.bind(SkydiveFrames()))
    }

    @Test fun stoppedOrDeclinedProjectionNeverRepromptsDuringTheCall() {
        for (grant in listOf(false, true)) {
            val stream = SkydiveStream()
            stream.bind(SkydiveFrames())
            if (grant) stream.grant()
            stream.detach()
            stream.close()
            assertFalse(stream.awaiting)
            assertTrue(runCatching { stream.grant() }.isFailure)
            val queue = SkydiveFrames()
            assertEquals(SkydiveStream.Binding.OFF, stream.bind(queue))
            assertFalse(queue.ready())
            assertNull(stream.frames)
        }
    }

    @Test fun stableViewRequiresConsecutiveSamplesEvenAtDeadline() {
        val stable = SkydiveHandoff.Stability("start")
        assertFalse(stable.sample("start"))
        assertFalse(stable.sample("start"))
        assertTrue(stable.sample("start", acceptUnchanged = true))
        assertFalse(stable.sample("transition"))
        assertFalse(stable.sample(null))
        assertFalse(stable.sample("transition"))
        assertFalse(stable.sample("final", acceptUnchanged = true))
        assertTrue(stable.sample("final"))
    }

    @Test fun visualMarkersStayInTheirWindowAndLeaveControlCentersVisible() {
        val controls = mapOf("p8" to SkydiveGesture.Area(80, 150, 112, 178),
            "p9" to SkydiveGesture.Area(114, 150, 154, 180),
            "p11" to SkydiveGesture.Area(1020, 598, 1081, 651))
        val boxes = SkydiveMarks.layout(area, controls)
        assertEquals(controls.keys, boxes.keys)
        boxes.forEach { (id, box) ->
            assertTrue(box.left >= area.left && box.right <= area.right &&
                box.top >= area.top && box.bottom <= area.bottom)
            assertFalse(controls.values.any { box.contains(it.center) })
            assertFalse(boxes.any { (other, b) -> other != id && box.left < b.right &&
                box.top < b.bottom && box.right > b.left && box.bottom > b.top })
        }
        assertTrue(SkydiveMarks.layout(SkydiveGesture.Area(0, 0, 4, 4), controls).isEmpty())
    }

    @Test fun screenFramesAreSingleUseAndBoundToTheLivePeer() {
        val frames = SkydiveFrames()
        val a = byteArrayOf(10)
        val first = frames.offer(a)!!
        assertNull(frames.take(first + 1))
        assertNull(frames.offer(a))
        frames.consumed(first)
        assertFalse(frames.ready())
        assertSame(a, frames.take(first))
        assertNull(frames.take(first))
        assertFalse(frames.ready())
        frames.consumed(first)
        val next = frames.offer(byteArrayOf(20))!!
        frames.consumed(first)
        assertFalse(frames.ready())
        frames.close()
        assertNull(frames.take(next))
        assertNull(frames.offer(a))
    }

    @Test fun projectionRotatesAndStaysWithinEvenVideoBounds() {
        assertEquals(720 to 1280, SkydiveFrames.size(1440, 2560))
        assertEquals(1280 to 720, SkydiveFrames.size(2560, 1440))
        assertEquals(620 to 998, SkydiveFrames.size(621, 999))
    }

    @Test fun onlyModelChosenTargetsDriveThePointerAndInputIsNotATap() {
        assertEquals(area.center, SkydiveGesture.control("click", "", area)!!.paths.single().start)
        assertEquals(area.center, SkydiveGesture.control("select", "", area)!!.paths.single().end)
        assertTrue(SkydiveGesture.control("long_click", "", area)!!.duration >= 500)
        assertNull(SkydiveGesture.control("back", "", area))
        assertNull(SkydiveGesture.control("input", "draft", area))
        assertNull(begin(90, "observe"))
        val revision = gate.complete()
        assertEquals("observe_and_click_visible_back_control", begin(91, "back", revision))
        assertNull(begin(92, "click", revision))
    }

    @Test fun scrollMapsContentDirectionToOppositeFingerMovement() {
        fun path(direction: String) = SkydiveGesture.control("scroll", direction, area)!!.paths.single()
        assertTrue(path("down").start.y > path("down").end.y)
        assertTrue(path("up").start.y < path("up").end.y)
        assertTrue(path("left").start.x < path("left").end.x)
        assertTrue(path("right").start.x > path("right").end.x)
        assertNull(SkydiveGesture.control("scroll", "unknown", area))
    }

    @Test fun visualCoordinatesDoNotAuthorizeUnknownOverlappingOrSensitiveTargets() {
        val button = PhoneUiNode("0/1", "Back", "", "", "Button", "1,2,3,4", true,
            true, false, false, true, null, false)
        fun decide(vararg nodes: PhoneUiNode, action: String = "click"): SkydivePhonePolicy.Decision {
            val frame = PhoneUiSnapshot(2, "fixture", "2", nodes.toList(), false)
            return SkydivePhonePolicy.gestureDecision(frame, frame.nodes, action)
        }
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, decide(button))
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, decide(button, action = "long_click"))
        assertEquals(SkydivePhonePolicy.Decision.REOBSERVE, decide())
        assertEquals(SkydivePhonePolicy.Decision.REOBSERVE, decide(button.copy(text = "")))
        assertEquals(SkydivePhonePolicy.Decision.REOBSERVE, decide(button, button.copy(path = "0/2")))
        assertEquals(SkydivePhonePolicy.Decision.CONFIRM, decide(button.copy(text = "Delete")))
        assertEquals(SkydivePhonePolicy.Decision.MANUAL, decide(button.copy(text = "Pay now")))
        assertEquals(SkydivePhonePolicy.Decision.MANUAL, decide(button.copy(password = true)))
    }

    private val icon = PhoneUiNode("0/2", "", "", "", "ImageButton", "10,10,60,60",
        true, true, false, false, true, null, false)

    private fun review(vararg nodes: PhoneUiNode, action: String = "click", truncated: Boolean = false) =
        SkydivePhonePolicy.review(PhoneUiSnapshot(12, "example", "r", nodes.toList(), truncated), nodes.toList(), action)

    @Test fun navigationRequiresAnExactBackControlAndACurrentTap() {
        val nav = icon.copy(viewId = "example:id/btn_back")
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, review(nav).decision)
        assertEquals("Back", review(nav).title)
        assertEquals("missing_label", review(nav, action = "long_click").reason)
        assertEquals("missing_label", review(nav, action = "drag").reason)
        assertEquals("missing_label", review(nav, truncated = true).reason)
        assertEquals("missing_label", review(icon.copy(viewId = "example:id/callback")).reason)
        assertEquals("missing_label", review(icon.copy(viewId = "example:id/back_to_checkout")).reason)
        assertEquals("protected", review(icon.copy(viewId = "example:id/checkout")).reason)
        assertEquals("protected", review(icon.copy(text = "Checkout")).reason)
        assertEquals("disabled", review(nav.copy(enabled = false)).reason)
        assertEquals("missing_label", review(nav.copy(checked = false)).reason)
        assertEquals(SkydivePhonePolicy.Decision.MANUAL, review(nav.copy(password = true)).decision)
    }

    @Test fun accessibilityHintsHelpOnlyWhenTheyAgreeAndDoNotOverrideRisk() {
        fun hinted(click: String?, tooltip: String?) =
            icon.copy(clickHint = SkydivePhonePolicy.clickHint(click, tooltip))
        assertEquals("Back", review(hinted(null, "向上导航")).title)
        assertEquals("Back", review(hinted("Go back", "返回")).title)
        assertEquals("conflicting_hints", review(hinted("Back", "Preview").copy(viewId = "id/back")).reason)
        assertEquals("conflicting_hints", review(hinted("Back", "提交").copy(viewId = "id/back")).reason)
        assertEquals("sensitive", review(hinted("Back", "删除").copy(viewId = "id/back")).reason)
        assertEquals("protected", review(hinted("返回", "Pay now")).reason)
        assertEquals("sensitive", review(hinted("Back", null).copy(viewId = "id/delete_button")).reason)
    }

    @Test fun sameBackTargetMayHaveNestedViewsButNeverMergeSeparateButtons() {
        val outer = icon.copy(text = "返回")
        val child = icon.copy(path = "0/2/0", description = "Navigate up", bounds = "20,20,50,50")
        assertEquals("nested_navigation", review(outer, child).reason)
        assertEquals("nested_navigation", review(child, outer, action = "select").reason)
        assertEquals("overlap", review(outer, child, truncated = true).reason)
        assertEquals("overlap", review(outer, child, action = "long_click").reason)
        assertEquals("overlap", review(outer, child.copy(path = "0/20")).reason)
        assertEquals("overlap", review(outer, child.copy(description = "Details")).reason)
        assertEquals("overlap", review(outer, child.copy(description = "发送")).reason)
        assertEquals("protected", review(outer, child.copy(description = "付款")).reason)
        assertEquals("missing_label", review(outer, child.copy(description = "")).reason)
    }

    @Test fun scrollingAListIsNotAnImplicitTapOnItsRows() {
        val list = icon.copy(path = "0", scrollable = true, clickable = false, longClickable = false)
        assertEquals("scroll", review(list, icon, action = "scroll").reason)
        assertEquals("missing_label", review(list, icon, action = "click").reason)
        assertEquals("missing_label", review(list, icon, action = "swipe").reason)
        assertEquals("protected", review(list, icon.copy(password = true), action = "scroll").reason)
    }

    @Test fun alignedImageAndNamedIconCanResolveWithoutAnApprovalWindow() {
        val named = icon.copy(clickHint = SkydivePhonePolicy.clickHint(null, "Search"))
        fun resolve(vararg nodes: PhoneUiNode, action: String = "click", truncated: Boolean = false) =
            SkydivePhonePolicy.review(PhoneUiSnapshot(12, "fixture", "r", nodes.toList(), truncated),
                nodes.toList(), action, alignedImage = true)
        assertEquals("visual_named_action", resolve(named).reason)
        assertEquals("missing_label", review(named).reason)
        assertEquals("no_control", resolve().reason)
        assertEquals("missing_label", resolve(icon).reason)
        assertEquals("missing_label", resolve(named, truncated = true).reason)
        assertEquals("missing_label", resolve(named, action = "long_click").reason)
        assertEquals("sensitive", resolve(named.copy(viewId = "id/delete_button")).reason)
        assertEquals("protected", resolve(named.copy(password = true)).reason)
        assertEquals(SkydivePhonePolicy.Decision.REOBSERVE, resolve(named, named.copy(path = "0/4")).decision)
        assertEquals(SkydivePhonePolicy.Decision.REOBSERVE,
            resolve(icon.copy(clickHint = SkydivePhonePolicy.clickHint("Click", null))).decision)
    }

    @Test fun foregroundButtonTextAndActionHintsUseTheSamePolicy() {
        val policy = SkydivePhonePolicy
        for (label in listOf("发送", "发送短信", "Send", "Submit", "确认", "分享", "拨号", "打开通知")) {
            val button = icon.copy(description = label, viewId = "example:id/send_button")
            assertEquals(SkydivePhonePolicy.Decision.PROCEED, review(button).decision)
            assertEquals(SkydivePhonePolicy.ClickHint.NAMED, policy.clickHint(label, null))
            assertTrue(policy.ordinaryLabel(label))
        }
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, review(icon.copy(text = "启用", checked = false)).decision)
        assertEquals("sensitive", review(icon.copy(text = "确认删除")).reason)
        assertEquals("protected", review(icon.copy(text = "确认付款")).reason)
        assertTrue(policy.protectedPage(PhoneUiSnapshot(12, "example", "r",
            listOf(icon.copy(text = "发送验证码")), false)))
    }

    @Test fun imageTargetCentersUseTheSameOriginAndScaleAsThePointer() {
        assertEquals("500,500", area.coordinates(area.center))
        assertEquals("0,1000", area.coordinates(area.point(0, 1000)))
        assertEquals("1000,0", area.coordinates(area.point(1000, 0)))
        assertEquals("200,770", area.coordinates(area.point(200, 770)))
    }

    @Test fun timeoutClearsTheOldLeaseNotTheUsersAbilityToClickAgain() {
        assertNull(begin(21, "observe"))
        val first = gate.complete()
        assertNull(begin(22, "click", first))
        gate.invalidate()
        assertEquals("duplicate_or_invalid", begin(22, "click", first))
        assertNull(begin(23, "observe"))
        val fresh = gate.complete()
        assertNull(begin(24, "click", fresh))
    }

    @Test fun pointerIsRelativeToVisibleTargetAndStaysInsideBounds() {
        val click = SkydiveGesture.parse("click", "1000,0", area)!!
        assertEquals(SkydiveGesture.Point(1080f, 150f), click.paths.single().start)
        assertEquals(area.center, SkydiveGesture.parse("move", "500,500", area)!!.paths.single().start)
        assertTrue(SkydiveGesture.parse("long_click", "0,1000", area)!!.duration > click.duration)
        for (bad in listOf("-1,4", "0,1001", "4", "2,3,4", "NaN,20", "0.1,0")) {
            assertNull(SkydiveGesture.parse("click", bad, area))
        }
        assertNull(SkydiveGesture.parse("swipe", "5,5,5,5", area))
        assertNull(SkydiveGesture.parse("click", "2,2", area.copy(right = 79)))
    }

    @Test fun dragHoldsThenMovesWhileSwipeStartsImmediately() {
        val drag = SkydiveGesture.parse("drag", "100,800,900,200", area)!!
        val swipe = SkydiveGesture.parse("swipe", "100,800,900,200", area)!!
        assertTrue(drag.hold >= 500)
        assertEquals(0L, swipe.hold)
        assertEquals(drag.paths, swipe.paths)
        assertEquals(area.center, drag.paths.single().at(0.5f))
    }

    @Test fun pinchMovesTwoSimultaneousFingersSymmetricallyAndRejectsOffscreenTouches() {
        val spread = SkydiveGesture.parse("pinch", "500,500,100,300", area)!!
        val shrink = SkydiveGesture.parse("pinch", "500,500,300,100", area)!!
        assertEquals(2, spread.paths.size)
        val (left, right) = spread.paths
        assertTrue(left.start.x > left.end.x && right.start.x < right.end.x)
        assertEquals(area.center.x * 2, left.end.x + right.end.x, 0.01f)
        assertEquals(left.start, shrink.paths.first().end)
        assertNull(SkydiveGesture.parse("pinch", "0,20,20,360", area))
        assertNull(SkydiveGesture.parse("pinch", "500,500,200,200", area))
    }

    @Test fun gesturesRequireCurrentObservationAndCannotBeReplayed() {
        SkydiveGesture.actions.forEachIndexed { idx, action ->
            val n = idx * 4
            assertNull(begin(n, "observe"))
            val fresh = gate.complete()
            assertEquals("observe_again", begin(n + 1, action, "stale"))
            assertNull(begin(n + 2, action, fresh))
            gate.invalidate()
            assertEquals("duplicate_or_invalid", begin(n + 2, action, fresh))
            assertEquals("observe_again", begin(n + 3, action, fresh))
        }
    }

    private val gate = SkydiveGate()
    private fun begin(number: Int, action: String, revision: String = "", age: Long = 0) =
        gate.begin(number.toString().padStart(32, '0'), age, action, revision)

    @Test fun oneLeaseOneActionAndNoReplayedCommands() {
        assertEquals("observe_again", begin(1, "click"))
        assertNull(begin(2, "observe"))
        val initial = gate.complete()
        assertNull(begin(3, "navigate", initial))
        assertEquals("busy", begin(4, "input", initial))
        val next = gate.complete()
        assertEquals("duplicate_or_invalid", begin(3, "navigate", next))
        assertEquals("observe_again", begin(5, "click", initial))
        assertNull(begin(6, "select", next))
    }

    @Test fun anImageNeedsTheExactObservedViewRevision() {
        assertNull(begin(1, "observe"))
        val first = gate.complete()
        assertNull(begin(2, "verify"))
        val second = gate.complete()
        assertEquals("observe_again", gate.begin("a".repeat(32), 0, "observe", first, hasTarget = true))
        assertNull(gate.begin("b".repeat(32), 0, "observe", second, hasTarget = true))
    }

    @Test fun reconnectForgetsTargetsButNotDuplicates() {
        assertNull(begin(1, "observe"))
        val initial = gate.complete()
        gate.invalidate()
        assertEquals("observe_again", begin(2, "scroll", initial))
        assertEquals("duplicate_or_invalid", begin(1, "observe"))
        assertNull(begin(3, "verify"))
        assertNotEquals(initial, gate.complete())
    }

    @Test fun globalActionsRequireObservationAndClarificationDoesNotAuthorizeClicks() {
        assertEquals("observe_again", begin(1, "long_click"))
        assertNull(begin(2, "device"))
        gate.invalidate()
        assertNull(begin(3, "ask"))
        assertNull(begin(4, "stop"))
        gate.invalidate()
        assertEquals("observe_again", begin(5, "navigate"))
    }

    @Test fun externalControlsRespectTheirCapabilitiesAndSensitiveFields() {
        val edit = PhoneUiNode("0/1", "existing draft", "", "", "EditText", "1,2,3,4", true,
            false, true, false, true, null, false)
        val policy = SkydivePhonePolicy
        assertEquals("", policy.visible(edit))
        assertEquals("set_text", policy.operation("input", "draft", edit))
        assertNull(policy.operation("input", "draft", edit.copy(password = true)))
        assertNull(policy.operation("scroll", "down", edit))
        assertEquals("scroll_forward", policy.operation("scroll", "down", edit.copy(scrollable = true)))
        assertEquals(SkydivePhonePolicy.Decision.CONFIRM, policy.decide("set_text", "", edit))
        val button = edit.copy(editable = false)
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, policy.decide("click", "Search", button))
        assertEquals(SkydivePhonePolicy.Decision.PROCEED, policy.decide("click", "Send", button))
        assertEquals(SkydivePhonePolicy.Decision.MANUAL, policy.decide("click", "Pay now", button))
        assertTrue(policy.protectedText("Verification code 123456"))
        assertTrue(policy.protectedText("验证码 123456"))
        val frame = PhoneUiSnapshot(2, "third.party", "2", listOf(button.copy(text = ""), button.copy(path = "0/1/0", text = "删除")), false)
        assertEquals("删除", policy.label(frame, frame.nodes.first()))
        assertTrue(policy.protectedPage(frame.copy(packageName = "com.android.permissioncontroller")))
        assertFalse(policy.protectedPage(frame))
    }

    @Test fun neverAcceptDelayedOrUnknownOperations() {
        assertEquals("expired", begin(1, "observe", age = 10001))
        assertEquals("expired", begin(2, "observe", age = -5001))
        assertEquals("unsupported", begin(3, "delete"))
        assertEquals("duplicate_or_invalid", gate.begin("bad", 0, "stop", ""))
        assertNull(begin(4, "observe"))
        assertNull(begin(5, "stop"))
    }
}
