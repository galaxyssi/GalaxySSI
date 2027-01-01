package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class SkydiveGateTest {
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
        assertEquals(SkydivePhonePolicy.Decision.CONFIRM, policy.decide("click", "Send", button))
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
