package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.ImageView
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Separate from native full-access confirmations. No model argument can accept a prompt. */
internal object AgentWindowReview {
    const val WIRE_TOOL = "desktop.window.review"
    private val replies = ConcurrentHashMap<String, ArrayBlockingQueue<JSONObject>>()
    private val busy = AtomicBoolean()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun receive(action: String, receipt: JSONObject) {
        replies[action]?.offer(receipt)
    }

    private data class Target(val id: String, val label: String, val session: String, val route: String)

    private fun targets(context: Context): List<Target> = GalaxySSILinkProtocol.allServerLinks(context)
        .filter { it.paired && GalaxySSILinkProtocol.isCryptographicallyReady(context, it) }
        .mapNotNull { link ->
            val pc = DesktopRemoteControl.snapshot(context, link.desktopId)
            val auth = pc.currentAuthorization ?: return@mapNotNull null
            if (!pc.enabled || auth.status != "active" || WIRE_TOOL !in auth.allowedTools ||
                auth.desktopSessionId.isBlank() || auth.desktopSessionExpiresAt <= System.currentTimeMillis()
            ) return@mapNotNull null
            Target(pc.desktopId, clean(pc.desktopName) + " · " + link.desktopFingerprint.takeLast(8),
                auth.desktopSessionId, link.routes.clientRouteId)
        }

    private fun clean(value: String) = value.filterNot {
        it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
    }.take(100)

    fun availability(context: Context): AgentNativeToolAvailability {
        val ready = GalaxySSIMqttClient.isConnected() && GalaxySSIMqttClient.isSecureReady() && targets(context).isNotEmpty()
        return AgentNativeToolAvailability(
            if (ready) AgentNativeToolAvailabilityStatus.AVAILABLE else AgentNativeToolAvailabilityStatus.REQUIRES_SETUP,
            if (ready) "Window review requires a foreground phone confirmation"
            else "Connect an authorized PC with window review enabled", System.currentTimeMillis())
    }

    fun invoke(context: Context, call: AgentNativeToolInvocation): AgentNativeToolExecutionResult {
        if (Looper.myLooper() == Looper.getMainLooper() || !busy.compareAndSet(false, true))
            return rejected()
        var scrollSent = false
        try {
            val host = AppForegroundTracker.singleAgentHost() ?: return rejected()
            val turn = call.context.turnId
            val op = call.input["operation"] as? String ?: return rejected()
            if (turn.isBlank() || op !in setOf("inspect", "scroll_up", "scroll_down")) return rejected()
            val requested = VoiceTaskRoute.desktop(context, call.context, call.input["desktop_id"] as? String ?: "")
            val choices = targets(context).filter { requested.isBlank() || it.id == requested }
            if (choices.isEmpty()) return rejected()
            val selected = ask(host, call, R.string.window_choose, choices = choices.map { it.label })
            val pc = choices.getOrNull(selected) ?: return rejected()

            fun exchange(stage: String, window: String, revision: String): JSONObject {
                call.checkpoint()
                check(pc in targets(context) && AppForegroundTracker.isActivityForeground(host))
                val action = UUID.randomUUID().toString()
                val waiting = ArrayBlockingQueue<JSONObject>(1)
                replies[action] = waiting
                try {
                    val input = JSONObject().put("stage", stage).put("window", window).put("revision", revision)
                    if (stage.startsWith("scroll_")) scrollSent = true
                    check(DesktopRemoteControl.reviewWindow(pc.id, action, input, pc.session))
                    val receipt = await(waiting, call)
                    check(pc in targets(context) && receipt.getString("status") == "succeeded" &&
                        receipt.getString("tool_id") == WIRE_TOOL)
                    return receipt.getJSONObject("output")
                } finally {
                    replies.remove(action)
                }
            }

            return review(op, ::exchange, { title, prompt, accept, image ->
                ask(host, call, prompt, pc.label + "\n" + clean(title), accept, image) == 0
            }) { image ->
                call.checkpoint()
                check(pc in targets(context) && AppForegroundTracker.isActivityForeground(host))
                attach(context, turn, image)
            }
        } catch (e: Exception) {
            call.checkpoint()
            return rejected(scrollSent)
        } finally {
            busy.set(false)
        }
    }

    internal fun review(
        op: String,
        exchange: (String, String, String) -> JSONObject,
        approve: (String, Int, Int, DesktopControlScreenshot?) -> Boolean,
        share: (DesktopControlScreenshot) -> Unit
    ): AgentNativeToolExecutionResult {
        require(op in setOf("inspect", "scroll_up", "scroll_down"))
        val identity = exchange("identify", "", "")
        val window = identity.getString("window")
        val title = identity.getString("title")
        check(identity.getString("stage") == "identify" && window.matches(Regex("[a-f0-9]{64}")))
        if (!approve(title, R.string.window_preview, R.string.window_preview_once, null)) return rejected()
        fun load(stage: String, revision: String): Pair<JSONObject, DesktopControlScreenshot> {
            val output = exchange(stage, window, revision)
            check(output.getString("stage") == stage && output.getString("window") == window)
            return output to requireNotNull(DesktopRemoteControl.screenshotFrom(output.getJSONObject("screenshot")))
        }
        val preview = load("preview", "")
        val scroll = op != "inspect"
        val (frame, image) = if (scroll) {
            val prompt = if (op == "scroll_up") R.string.window_up else R.string.window_down
            if (!approve(title, prompt, R.string.window_scroll_once, preview.second)) return rejected()
            load(op, preview.first.getString("revision"))
        } else preview
        val changed = scroll && frame.getBoolean("frame_changed")
        val shared = approve(title, R.string.window_share, R.string.window_share_once, image)
        if (shared) share(image) else if (!scroll) return rejected()
        return AgentNativeToolExecutionResult.success(
            mapOf("image_shared" to shared, "scroll_dispatched" to scroll, "frame_changed" to changed),
            "Only a visual change can be observed, not task completion. Do not retry without a new user request.",
            metadata = mapOf("remote_verification_status" to if (!scroll || changed) "passed" else "skipped",
                "remote_verification_evidence" to mapOf("signed_frame" to true, "changed" to changed)))
    }

    private fun rejected(uncertain: Boolean = false) = AgentNativeToolExecutionResult.failure(
        if (uncertain) "window_operation_uncertain" else "window_review_unavailable",
        if (uncertain) "Scroll may have happened. Do not repeat."
        else "Window review was declined or unavailable. Do not retry or use a different tool.")

    private fun <T> await(queue: ArrayBlockingQueue<T>, call: AgentNativeToolInvocation): T {
        repeat(300) {
            call.checkpoint()
            queue.poll(100, TimeUnit.MILLISECONDS)?.let { return it }
        }
        error("Review expired")
    }

    private fun ask(host: MainActivity, call: AgentNativeToolInvocation, prompt: Int,
                    label: String = "", accept: Int = 0, image: DesktopControlScreenshot? = null,
                    choices: List<String> = emptyList()): Int {
        val result = ArrayBlockingQueue<Int>(1)
        val open = AtomicBoolean(true)
        var dialog: AlertDialog? = null
        fun valid() = open.get() && !call.isCancellationRequested && !call.isTimedOut &&
            AppForegroundTracker.singleAgentHost() === host && !host.isFinishing && !host.isDestroyed &&
            !host.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
            host.agentVoiceConversation?.canReviewWindow() == true &&
            host.agentTranscriptStore.activeConversation().id == call.context.conversationId
        fun decide(index: Int) { result.offer(if (valid()) index else -1) }
        main.post {
            if (!valid()) { result.offer(-1); return@post }
            val builder = AlertDialog.Builder(host).setTitle(prompt).setNegativeButton(android.R.string.cancel, null)
            if (choices.isNotEmpty()) builder.setItems(choices.toTypedArray()) { _, i -> decide(i) }
            else builder.setMessage(label).setPositiveButton(accept) { _, _ -> decide(0) }
            if (image != null) {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(image.jpegBytes, 0, image.jpegBytes.size, options)
                if (options.outWidth !in 1..4096 || options.outHeight !in 1..4096 ||
                    options.outWidth * options.outHeight > 4_000_000) { result.offer(-1); return@post }
                val bitmap = BitmapFactory.decodeByteArray(image.jpegBytes, 0, image.jpegBytes.size)
                    ?: run { result.offer(-1); return@post }
                builder.setView(ImageView(host).apply { adjustViewBounds = true; setImageBitmap(bitmap) })
            }
            dialog = builder.create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnDismissListener { result.offer(-1) }
                show()
                val current = this
                main.post(object : Runnable {
                    override fun run() {
                        if (!current.isShowing) return
                        if (!valid()) current.dismiss() else main.postDelayed(this, 250)
                    }
                })
                getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
                listView?.filterTouchesWhenObscured = true
            }
        }
        return try { await(result, call) } finally {
            open.set(false)
            main.post { dialog?.dismiss() }
        }
    }

    private fun attach(context: Context, turn: String, image: DesktopControlScreenshot) {
        val dir = File(context.filesDir, "agent-link-outgoing-attachments-v2/window-review")
        dir.mkdirs()
        val file = File.createTempFile("window-", ".jpg", dir)
        file.writeBytes(image.jpegBytes)
        val uri = LocalAttachmentUris.forFile(context, file, file.name, "image/jpeg")
        val attachment = AgentInputAttachment("window:$turn", uri, file.name, "image/jpeg", file.length())
        AgentTurnAttachmentRegistry.put(turn, AgentTurnAttachmentRegistry.get(turn)
            .filterNot { it.id == attachment.id } + attachment)
    }
}
