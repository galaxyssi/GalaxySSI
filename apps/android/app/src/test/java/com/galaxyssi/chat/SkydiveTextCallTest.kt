package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class SkydiveTextCallTest {
    private fun node(path: String, id: String, text: String = "", edit: Boolean = false, click: Boolean = false) =
        PhoneUiNode(path, text, "", "com.samsung.android.incallui:id/" + id, "View", "1,2,3,4",
            click, false, edit, false, true, null, false)

    private fun frame(caption: String = "Hello", draft: String = "") = PhoneUiSnapshot(
        14, TextCallPage.PACKAGE, "1", listOf(
            node("0", "text_call_main"),
            node("0/1", "btc_card_caller_info_container", "private"),
            node("0/2", "switch_to_voice_call_container", "Talk", click = true),
            node("0/3", "text_call_conversation_container"),
            node("0/3/1", "message", caption),
            node("0/3/2", "quick_reply", "No thanks", click = true),
            node("0/3/3", "editor", draft, edit = true),
            node("0/3/4", "send_button", click = true),
            node("0/4", "btc_card_end_call_button", "End", click = true)
        ), false)

    @Test fun selectsOnlyConversationCaptionsAndUniqueReplyControls() {
        val frame = frame()
        val page = TextCallPage.parse(frame)!!
        assertEquals(listOf("Hello"), page.lines)
        assertEquals("0/3/3", page.editor?.path)
        assertEquals("0/3/4", page.send?.path)
        val ambiguous = frame.copy(nodes = frame.nodes + node("0/5", "btn_send", click = true))
        assertNull(TextCallPage.parse(ambiguous)!!.send)
        assertNull(TextCallPage.parse(frame.copy(nodes = frame.nodes.filterNot { it.path == "0/3/4" }))!!.send)
    }

    @Test fun neverUsesAnOrdinaryDialerScreenOrDifferentWindow() {
        val frame = frame()
        assertNull(TextCallPage.parse(frame.copy(packageName = "another.app")))
        assertNull(TextCallPage.parse(frame.copy(sliced = true)))
        assertNull(TextCallPage.parse(frame.copy(nodes = frame.nodes.drop(1))))
        assertNull(TextCallPage.parse(frame.copy(nodes = frame.nodes.filterNot { it.path == "0/2" })))
        assertFalse(TextCallPage.parse(frame)!!.sameCall(TextCallPage.parse(frame.copy(windowId = 15))!!))
        val changed = frame.copy(nodes = frame.nodes.map { if (it.path == "0/1") it.copy(text = "other") else it })
        assertFalse(TextCallPage.parse(frame)!!.sameCall(TextCallPage.parse(changed)!!))
    }

    @Test fun revisionExpiresAndCannotBeReusedOrTransferred() {
        val turn = TextCallTurn()
        val page = TextCallPage.parse(frame())!!
        val revision = turn.issue(page, 100)
        assertNull(TextCallTurn().consume(revision, 101))
        assertSame(page, turn.consume(revision, 102))
        assertNull(turn.consume(revision, 103))
        assertNull(turn.consume(turn.issue(page, 200), 46_000))
        assertFalse(page.unchanged(TextCallPage.parse(frame("New speech"))!!))
    }

    @Test fun userDraftAndOwnEchoCannotTriggerAnotherReply() {
        val turn = TextCallTurn()
        val page = TextCallPage.parse(frame())!!
        assertFalse(turn.canReply(TextCallPage.parse(frame(draft = "Private draft"))!!))
        assertTrue(turn.canReply(page))
        turn.attempted(page, "I am an AI assistant")
        assertFalse(turn.canReply(page))
        assertFalse(turn.canReply(TextCallPage.parse(frame("I am an AI assistant"))!!))
        assertTrue(turn.canReply(TextCallPage.parse(frame("One more question"))!!))
    }
}
