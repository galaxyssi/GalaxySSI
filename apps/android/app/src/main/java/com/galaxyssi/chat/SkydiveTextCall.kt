package com.galaxyssi.chat

import android.app.Activity
import android.os.SystemClock
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A visible Samsung Text Call is neither carrier RTT nor access to the SIM audio stream. */
internal class TextCallPage private constructor(
    val frame: PhoneUiSnapshot, val identity: List<String>, val lines: List<String>,
    val editor: PhoneUiNode?, val send: PhoneUiNode?
) {
    fun sameCall(other: TextCallPage) = frame.windowId == other.frame.windowId && identity == other.identity
    fun unchanged(other: TextCallPage) = sameCall(other) && lines == other.lines

    companion object {
        const val PACKAGE = "com.samsung.android.incallui"
        private val sendNames = setOf("send", "send message", "发送", "发送信息", "发送消息", "傳送", "發送")
        private val sendIds = setOf("text_call_send_button", "btc_send_button", "send_button", "btn_send",
            "text_call_input_send_button", "text_call_send", "send_message_button")
        private val PhoneUiNode.id get() = viewId.substringAfterLast('/')
        private fun PhoneUiNode.below(parent: PhoneUiNode) = path.startsWith(parent.path + "/")

        fun parse(frame: PhoneUiSnapshot): TextCallPage? {
            if (frame.packageName != PACKAGE || frame.sliced || frame.truncated ||
                SkydivePhonePolicy.protectedPage(frame)) return null
            val root = frame.nodes.singleOrNull { it.id == "text_call_main" } ?: return null
            val nodes = frame.nodes.filter { it.below(root) }
            val conversation = nodes.singleOrNull { it.id == "text_call_conversation_container" } ?: return null
            val header = nodes.singleOrNull { it.id == "btc_card_caller_info_container" } ?: return null
            if (nodes.none { it.id == "switch_to_voice_call_container" }) return null
            // Never include the contact header, phone number, draft, controls or quick replies in captions.
            val identity = nodes.filter { it.below(header) || it === header }
                .flatMap { listOf(it.text, it.description) }.filter(String::isNotBlank)
            val excluded = nodes.filter { it.clickable || it.editable || it.id.contains("quick_reply") ||
                it.id.contains("suggestion") }
            val lines = nodes.asSequence().filter { node ->
                node.below(conversation) && node.text.isNotBlank() && !node.below(header) &&
                    excluded.none { it === node || node.below(it) && it.below(conversation) }
            }.map { it.text.trim() }.toList().takeLast(8)
            val fields = nodes.filter { it.editable && !it.below(header) }
            val editor = fields.singleOrNull()?.takeIf { it.enabled && !it.textTruncated }
            val send = nodes.singleOrNull { node ->
                node.enabled && node.clickable && !node.editable && !node.below(header) &&
                    (node.id in sendIds || node.description.trim().lowercase() in sendNames)
            }
            return TextCallPage(frame, identity, lines, editor, send)
        }

    }
}

/** A reply ticket is local to one foreground call and one observed exchange. */
internal class TextCallTurn {
    var page: TextCallPage? = null
        private set
    private var revision = ""
    private var issued = 0L
    private var submitted: List<String>? = null
    private var lastReply = ""
    var introduced = false
        private set

    fun issue(view: TextCallPage, now: Long): String {
        page = view
        issued = now
        revision = UUID.randomUUID().toString()
        return revision
    }

    fun consume(id: String, now: Long): TextCallPage? {
        if (id.isBlank() || id != revision || now - issued !in 0L..45_000L) return null
        revision = ""
        return page
    }

    fun canReply(view: TextCallPage): Boolean {
        if (view.editor?.text != "") return false
        val previous = submitted ?: return true
        return view.lines.isNotEmpty() && view.lines != previous && view.lines.last() != lastReply
    }

    fun attempted(view: TextCallPage, text: String) {
        introduced = true
        submitted = view.lines
        lastReply = text
    }
}

@Suppress("DEPRECATION")
internal class SkydiveTextCall(private val host: Activity) {
    companion object {
        val targets = setOf("samsung_text_read", "samsung_text_wait", "samsung_text_reply")
    }

    private val manager get() = host.getSystemService(TelephonyManager::class.java)
    private var listener: PhoneStateListener? = null
    @Volatile private var turn = TextCallTurn()

    fun reset() {
        turn = TextCallTurn()
        listener?.let { runCatching { manager.listen(it, PhoneStateListener.LISTEN_NONE) } }
        listener = null
    }

    private fun watch() {
        if (listener != null) return
        val observer = object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                if (listener === this && state != TelephonyManager.CALL_STATE_OFFHOOK) turn = TextCallTurn()
            }
        }
        manager.listen(observer, PhoneStateListener.LISTEN_CALL_STATE)
        listener = observer
    }

    private fun failure(code: String) = JSONObject().put("ok", false).put("error", code)
        .put("dispatched", false)

    suspend fun run(target: String, value: String, revision: String, request: String, active: () -> Boolean): JSONObject {
        val reply = target == "samsung_text_reply"
        if (target !in targets || !reply && value.isNotEmpty() ||
            reply && (value.isBlank() || value.length > 320 || value.any { it.isISOControl() }))
            return failure("invalid_input")
        if (!active() || manager.callState != TelephonyManager.CALL_STATE_OFFHOOK) {
            reset()
            return failure("no_active_call")
        }
        watch()
        val session = turn
        val previous = if (target == "samsung_text_read") null
            else session.consume(revision, SystemClock.elapsedRealtime()) ?: return failure("call_changed")
        val service = GalaxySSIAccessibilityService.targetService() ?: return failure("inactive")
        val reader = PhoneUiTargetReader(service, navigationHints = true)
        fun current() = turn === session && active() && service === GalaxySSIAccessibilityService.targetService() &&
            manager.callState == TelephonyManager.CALL_STATE_OFFHOOK
        suspend fun read(): TextCallPage? {
            if (!current()) return null
            val frame = reader.read {
                if (reader.focusedIdentity()?.pkg == TextCallPage.PACKAGE) reader.snapshot(focusedOnly = true)
                else null
            } ?: return null
            return TextCallPage.parse(frame)?.takeIf { current() }
        }
        fun report(page: TextCallPage, status: String) = JSONObject().put("ok", true).put("status", status)
            .put("channel", "samsung_text_call").put("captions", JSONArray(page.lines))
            .put("call_revision", session.issue(page, SystemClock.elapsedRealtime()))
            .put("editor_available", page.editor != null).put("reply_ready", session.canReply(page))
            .put("introduced", session.introduced)

        var page = read() ?: return failure("samsung_text_not_visible")
        if (session.page?.sameCall(page) == false) {
            reset()
            return failure("call_changed")
        }
        if (!reply) {
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (previous != null && previous.unchanged(page) && SystemClock.elapsedRealtime() < deadline) {
                delay(550)
                page = read() ?: return failure("samsung_text_not_visible")
            }
            if (previous != null && !previous.sameCall(page)) return failure("call_changed")
            return report(page, if (previous?.unchanged(page) == true) "samsung_text_waiting" else "samsung_text_visible")
        }
        if (previous?.unchanged(page) != true) return failure("call_captions_changed")
        if (!session.canReply(page)) return failure("call_reply_not_ready")
        val message = if (session.introduced) value else host.getString(R.string.skydive_phone_intro) + " " + value
        // Mutations stay on the serialized action lane, never on the cancellable read lane.
        suspend fun dispatch(before: TextCallPage, node: PhoneUiNode, operation: String): Boolean =
            withContext(Dispatchers.IO) {
                PhoneAssistantTaskControl.screenOperation(request, { !current() }) {
                    if (PhoneAssistantTaskControl.hasActiveTask()) return@screenOperation false
                    val frame = reader.snapshot(focusedOnly = true) ?: return@screenOperation false
                    val fresh = TextCallPage.parse(frame) ?: return@screenOperation false
                    if (!before.unchanged(fresh) || before.editor != fresh.editor ||
                        operation == "click" && fresh.send != node) return@screenOperation false
                    reader.dispatch(frame, frame.windowId, frame.revision, node.path, operation,
                        if (operation == "set_text") message else "", focusedOnly = true, active = ::current)
                }
            }
        if (!dispatch(page, page.editor ?: return failure("call_editor_missing"), "set_text"))
            return failure("call_input_unverified")
        val typed = page
        for (i in 1..6) {
            delay(110)
            page = read() ?: return failure("call_input_unverified")
            if (!typed.unchanged(page)) return failure("call_captions_changed")
            if (page.editor?.text == message && page.send != null) break
        }
        if (page.editor?.text != message) return failure("call_input_unverified")
        val button = page.send ?: return failure("call_send_missing")
        session.attempted(page, message)
        if (!dispatch(page, button, "click")) return failure("call_send_unverified").apply { remove("dispatched") }
        val receipt = JSONObject().put("ok", true).put("dispatched", true).put("state_verified", false)
            .put("status", "samsung_text_submitted").put("channel", "samsung_text_call")
        repeat(6) {
            delay(160)
            val after = read() ?: return receipt
            if (!page.sameCall(after)) return receipt
            if (after.editor?.text == "" && after.lines != page.lines && message in after.lines)
                return report(after, "samsung_text_on_screen").put("dispatched", true).put("state_verified", true)
        }
        return receipt.put("call_revision", session.issue(page, SystemClock.elapsedRealtime()))
    }
}
