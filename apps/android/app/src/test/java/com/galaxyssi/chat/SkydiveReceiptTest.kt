package com.galaxyssi.chat

import android.Manifest.permission.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkydiveReceiptTest {
    @Test fun locatingAControlDoesNotActivateItEvenOnReceiptRetry() {
        for (action in listOf("move", "highlight")) {
            val result = JSONObject().put("ok", true).put("revision", "7")
            assertEquals("positioned", SkydiveReceipt.describe(action, result))
            val retry = SkydiveReceipt.retry(result)
            assertFalse(retry.getBoolean("dispatched"))
            assertFalse(retry.getBoolean("state_verified"))
            assertEquals(action, retry.getJSONObject("step_v1").getString("action"))
            assertEquals("positioned", retry.getJSONObject("step_v1").getString("phase"))
        }
    }

    @Test fun screenChangesAndNewReadsDoNotUpgradeDispatchEvidence() {
        val result = JSONObject().put("ok", true).put("status", "screen_changed")
            .put("observation", JSONObject().put("ok", true).put("revision", "8"))
        assertEquals("unknown", SkydiveReceipt.describe("click", result))
        assertEquals("dispatched", SkydiveReceipt.describe("click", result.put("dispatched", true)))
        assertEquals("not_dispatched", SkydiveReceipt.describe("click", result.put("dispatched", false)))
        assertEquals("observation", SkydiveReceipt.describe("verify", result))
        assertEquals("read_failed", SkydiveReceipt.describe("observe", result.put("ok", false)))
    }

    @Test fun deniedAccessDoesNotLoopAndLaterGrantDoesNotReprompt() = runBlocking {
        val access = SkydiveCallAccess()
        val allowed = mutableSetOf(READ_PHONE_STATE)
        val denied = access.check("place_call", false, allowed::contains) {
            assertEquals(listOf(CALL_PHONE), it)
            false
        }!!
        assertTrue(denied.getBoolean("needs_user"))
        assertFalse(denied.getBoolean("dispatched"))
        assertEquals(CALL_PHONE, denied.getString("permission"))
        assertNotNull(access.check("place_call", false, allowed::contains) { error("repeat prompt") })
        allowed.add(CALL_PHONE)
        assertNull(access.check("place_call", false, allowed::contains) { error("unnecessary prompt") })
    }

    @Test fun partialGrantIsNotPermissionAndAChangedCallerCannotBeAnswered() = runBlocking {
        val access = SkydiveCallAccess()
        val allowed = mutableSetOf<String>()
        val partial = access.check("place_call", false, allowed::contains) {
            allowed.add(CALL_PHONE)
            true
        }!!
        assertEquals(READ_PHONE_STATE, partial.getString("permission"))
        allowed.add(READ_PHONE_STATE)
        val stale = access.check("answer_call", false, allowed::contains) {
            assertEquals(listOf(ANSWER_PHONE_CALLS), it)
            allowed.addAll(it)
            true
        }!!
        assertEquals("recheck_incoming_call", stale.getString("error"))
        assertFalse(stale.getBoolean("dispatched"))
        assertNull(access.check("answer_call", false, allowed::contains) { error("already granted") })
    }

    @Test fun firstOutgoingCallGetsOnlyTheMissingAndroidGrants() = runBlocking {
        val allowed = mutableSetOf<String>()
        val access = SkydiveCallAccess()
        assertNull(access.check("place_call", false, allowed::contains) {
            assertEquals(listOf(CALL_PHONE, READ_PHONE_STATE), it)
            allowed.addAll(it)
            true
        })
        assertNull(access.check("call_state", false, allowed::contains) { error("already granted") })
    }

    @Test fun controlReceiptSurvivesLossOfItsOptionalImage() {
        val sent = JSONObject().put("ok", true).put("status", "submitted_verify_outcome")
            .put("dispatched", true).put("live_frame_v1", JSONObject()).put("phone_queue_ms", 25)
        assertTrue(SkydiveReceipt.attachReference(false, sent))
        assertFalse(SkydiveReceipt.attachReference(true, sent))
        val retry = SkydiveReceipt.retry(sent)
        assertFalse(retry.has("live_frame_v1"))
        assertTrue(sent.has("live_frame_v1"))
        assertTrue(retry.getBoolean("dispatched"))
        assertEquals("submitted_verify_outcome", retry.getString("status"))
    }

    @Test fun failedImageNeverAuthorizesAnImageClick() {
        val retry = SkydiveReceipt.retry(JSONObject().put("ok", true).put("status", "shared_once")
            .put("jpeg", "image").put("pointer_window", true).put("revision", "123"))
        assertEquals("window_image_unavailable", retry.getString("error"))
        assertFalse(retry.getBoolean("ok"))
        assertFalse(retry.has("revision"))
        assertFalse(retry.has("pointer_window"))
        val view = JSONObject().put("visual_only", true)
        assertTrue(SkydiveReceipt.attachReference(true, view))
        assertEquals("controls_timeout", SkydiveReceipt.retry(view).getString("error"))
        val receipt = SkydiveReceipt.retry(JSONObject().put("observation", view).put("dispatched", true))
        assertTrue(receipt.getBoolean("dispatched"))
        assertFalse(receipt.has("observation"))
    }

    @Test fun normalNumbersOnlyNoDialerCommandsOrPauses() {
        assertEquals("+12025550100", SkydiveCallPlan.number("+1 (202) 555-0100"))
        assertEquals("12345", SkydiveCallPlan.number("12345"))
        for (bad in listOf("", "tel:1234", "123,456", "123;1", "123\n4", "*#06#", "+1234567890123456"))
            assertNull(SkydiveCallPlan.number(bad))
    }

    @Test fun phonePermissionsArePerOperation() {
        assertEquals(listOf(CALL_PHONE, READ_PHONE_STATE), SkydiveCallPlan.permissions("place_call", false))
        assertEquals(listOf(READ_PHONE_STATE), SkydiveCallPlan.permissions("call_state", false))
        assertEquals(listOf(ANSWER_PHONE_CALLS, READ_PHONE_STATE), SkydiveCallPlan.permissions("answer_call", false))
        assertTrue(SkydiveCallPlan.permissions("answer_call", true).isEmpty())
        assertTrue(SkydiveCallPlan.permissions("flashlight", false).isEmpty())
    }
}
