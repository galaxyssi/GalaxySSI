package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceDesktopRevisionTest {
    private val gate = VoiceDesktopRevision
    private val tools = AgentDesktopRemoteNativeTools

    private fun row(target: String = "desktop", answerOnly: Boolean = false) = JSONObject()
        .put("voice_route", VoiceTaskRoute("pc", "route", target, "codex", answerOnly).toJson())
        .also { gate.begin(it) }

    @Test fun pinnedInboxFiltersAreImmutableAndDispatchSurvivesReloadOnlyAsAnObservation() {
        val read = VoiceInboxRead("today", sender = "team@example.org")
        val route = VoiceTaskRoute("pc", "route", "desktop", "codex")
        val saved = route.toJson().put(VoiceInboxRead.BINDING, read.digest)
        assertFalse(saved.toString().contains("team@example.org"))
        assertFalse(route.allowsTool(tools.MAIL_DOCUMENTS))
        assertFalse(route.allowsTool(tools.CONNECTED_INBOX))
        assertTrue(VoiceInboxRead.matches(saved, read.arguments + ("detail" to "previews")))
        assertFalse(VoiceInboxRead.matches(saved, read.arguments - "sender"))
        assertFalse(VoiceInboxRead.matches(saved, read.arguments + ("period" to "yesterday")))
        assertFalse(VoiceInboxRead.matches(saved, read.arguments + ("detail" to "excerpts")))
        val turn = row().put("voice_route", saved)
        assertFalse(gate.dispatch(turn, "pc", "route", tools.WINDOW_REVIEW, "identify"))
        assertFalse(gate.dispatch(turn, "pc", "route", tools.TERMINAL_RUN))
        assertTrue(gate.dispatch(turn, "pc", "route", tools.CONNECTED_INBOX))
        assertFalse(gate.dispatch(JSONObject(turn.toString()), "pc", "route", tools.CONNECTED_INBOX))
    }

    @Test fun revisionBeforeTransferPreventsEveryLaterDispatchEvenAfterReload() {
        val turn = row()
        for (tool in listOf(tools.FILE_SEARCH, tools.FILE_COMPARE))
            assertTrue(gate.dispatch(turn, "pc", "route", tool))
        assertTrue(gate.retire(turn, "pc", "route"))
        val saved = JSONObject(turn.toString())
        gate.begin(saved)
        assertTrue(gate.retired(saved))
        assertFalse(gate.retire(saved, "pc", "route"))
        for (tool in tools.toolIds) assertFalse(gate.dispatch(saved, "pc", "route", tool))
    }

    @Test fun effectAdmissionPreventsReplacementEvenBeforeAnAckOrOnUncertainDelivery() {
        for (tool in listOf(tools.FILE_RETURN, tools.TERMINAL_RUN, tools.FILE_WRITE_TEXT,
            tools.ARCHIVE_CREATE, tools.OFFICE_CONVERT, "future-unknown-action")) {
            val turn = row()
            assertTrue(gate.dispatch(turn, "pc", "route", tool))
            val saved = JSONObject(turn.toString())
            gate.begin(saved)
            assertFalse(gate.retire(saved, "pc", "route"))
            assertTrue(gate.dispatch(saved, "pc", "route", tools.FILE_SHA256))
        }
    }

    @Test fun onlyInspectionCanBeReplacedNeverWindowSwitchOrScrolling() {
        for (stage in listOf("locate", "locate_tabs", "identify", "preview", "open_preview", "open_tab", "scroll_up", "scroll_down")) {
            val turn = row()
            assertTrue(gate.dispatch(turn, "pc", "route", tools.WINDOW_REVIEW, stage))
            assertEquals(stage in listOf("locate", "locate_tabs", "identify", "preview"), gate.retire(turn, "pc", "route"))
        }
    }

    @Test fun aLostWindowFrameDoesNotAuthorizeNewDiscoveryAfterRestart() {
        val turn = row()
        assertTrue(gate.dispatch(turn, "pc", "route", tools.WINDOW_REVIEW, "locate"))
        val restored = JSONObject(turn.toString())
        assertTrue(gate.windowStarted(restored))
        assertFalse(gate.dispatch(restored, "pc", "route", tools.WINDOW_REVIEW, "identify"))
        assertFalse(gate.dispatch(restored, "pc", "route", tools.WINDOW_REVIEW, "locate"))
    }

    @Test fun oneUseFrameIsScopedAndExpiresWithoutFallback() {
        val frames = VoiceWindowFrames()
        val key = VoiceWindowFrames.Scope("chat", "turn", "pc", "route", "session", "orders")
        val image = DesktopControlScreenshot(byteArrayOf(1), 1, 1, 1, 1, 0L)
        val frame = VoiceWindowFrames.Frame("token", "revision", image, 200L)
        frames.keep(key, frame, 100L)
        for (other in listOf(key.copy(chat = "other"), key.copy(turn = "other"), key.copy(desktop = "other"),
            key.copy(route = "other"), key.copy(session = "other"), key.copy(query = null))) {
            assertNull(frames.take(other, 101L))
        }
        assertSame(frame, frames.take(key, 102L))
        assertNull(frames.take(key, 103L))
        frames.keep(key, frame, 104L)
        frames.forget("turn")
        assertNull(frames.take(key, 105L))
        frames.keep(key, frame, 106L)
        assertNull(frames.take(key, 200L))
    }

    @Test fun rePairingWithAnotherKeyCannotInheritEarlierApproval() {
        val binding = VoiceTaskRoute("pc", "route", "desktop", "codex", fingerprint = "initial-key").toJson()
        assertFalse(binding.toString().contains("initial-key"))
        assertTrue(VoiceTaskRoute.samePeer(binding, "initial-key"))
        assertFalse(VoiceTaskRoute.samePeer(binding, "new-key"))
        assertFalse(VoiceTaskRoute.samePeer(binding, ""))
    }

    @Test fun aSharedScreenCannotRequestNewPowersOrRedispatchALookup() {
        fun request(files: Boolean) = row().apply {
            getJSONObject("voice_route").put("window_source_v1", "WeChat").put("window_files_v1", files)
        }
        for (files in listOf(false, true)) {
            val turn = request(files)
            fun send(id: String) = gate.dispatch(turn, "pc", "route", id)
            assertFalse(send(tools.FILE_SEARCH))
            assertTrue(gate.dispatch(turn, "pc", "route", tools.WINDOW_REVIEW, "locate"))
            assertFalse(send(tools.CONNECTED_INBOX))
            assertFalse(send(tools.TERMINAL_RUN))
            assertFalse(send(tools.FILE_COMPARE))
            assertEquals(files, send(tools.FILE_SEARCH))
            assertFalse(send(tools.FILE_RETURN))
            if (files) {
                assertFalse(gate.dispatch(JSONObject(turn.toString()), "pc", "route", tools.FILE_SEARCH))
                assertFalse(gate.dispatch(turn, "pc", "route", tools.WINDOW_REVIEW, "scroll_down"))
                assertTrue(send(tools.FILE_COMPARE))
                assertTrue(send(tools.FILE_RETURN))
                assertFalse(send(tools.FILE_RETURN))
            }
        }
    }

    @Test fun approvedFrameHasOnlyOneConsumerAndCannotCrossAnAuthorizationSession() {
        val frames = VoiceWindowFrames()
        val scope = VoiceWindowFrames.Scope("chat", "turn", "pc", "route", "session", "WeChat")
        val image = DesktopControlScreenshot(byteArrayOf(1), 1, 1, 1, 1, 0L)
        val frame = VoiceWindowFrames.Frame("token", "revision", image, 200L)
        frames.keep(scope, frame, 100L)
        assertNull(frames.takeForLookup("chat", "turn", "pc", "route", "other", 110L))
        assertSame(frame, frames.takeForLookup("chat", "turn", "pc", "route", "session", 120L))
        assertNull(frames.take(scope, 130L))
        assertNull(frames.takeForLookup("chat", "turn", "pc", "route", "session", 135L))
        frames.keep(scope, frame, 140L)
        assertNull(frames.takeForLookup("chat", "turn", "pc", "route", "session", 200L))
    }

    @Test fun onlyExactPinnedEligiblePlanCanBeRetired() {
        val turn = row()
        assertFalse(gate.retire(turn, "other", "route"))
        assertFalse(gate.retire(turn, "pc", "other"))
        assertFalse(gate.dispatch(turn, "pc", "other", tools.FILE_RETURN))
        assertFalse(gate.retire(row("phone"), "pc", "route"))
        assertFalse(gate.retire(row(answerOnly = true), "pc", "route"))
        assertFalse(gate.retire(JSONObject().put("voice_route", turn.getJSONObject("voice_route")), "pc", "route"))
        assertTrue(gate.retire(turn, "pc", "route"))
    }
}
