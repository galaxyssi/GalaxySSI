package com.galaxyssi.chat

import android.Manifest.permission.ANSWER_PHONE_CALLS
import android.Manifest.permission.CALL_PHONE
import android.Manifest.permission.READ_PHONE_STATE
import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.telecom.Call
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object SkydiveCallPlan {
    val targets = setOf("call_status", "place_call", "answer_call", "call_text_request", "call_text_read", "call_text_reply")

    fun number(value: String): String? = value.trim().replace(Regex("[ ()-]"), "")
        .takeIf { it.matches(Regex("\\+?[0-9]{3,15}")) }

    fun permissions(target: String, managed: Boolean): List<String> = when {
        target == "place_call" -> listOf(CALL_PHONE, READ_PHONE_STATE)
        target == "answer_call" && !managed -> listOf(ANSWER_PHONE_CALLS, READ_PHONE_STATE)
        target == "call_status" && managed -> emptyList()
        target in setOf("call_status", "call_state", "telephony") -> listOf(READ_PHONE_STATE)
        else -> emptyList()
    }
}

/** Do not queue work in a permission callback. Recheck grants before returning to the live request. */
internal class SkydiveCallAccess {
    private val asked = mutableSetOf<String>()

    suspend fun check(target: String, managed: Boolean, granted: (String) -> Boolean,
                      request: suspend (List<String>) -> Boolean): JSONObject? {
        val missing = SkydiveCallPlan.permissions(target, managed).filterNot(granted)
        if (missing.isEmpty()) return null
        val denied = JSONObject().put("ok", false).put("dispatched", false)
        if (missing.none { it in asked }) {
            asked.addAll(missing)
            if (request(missing) && missing.all(granted)) {
                // The original ringing party may have hung up while the system sheet was open.
                return if (target == "answer_call") denied.put("error", "recheck_incoming_call") else null
            }
        }
        return denied.put("error", "android_permission_required").put("needs_user", true)
            .put("permission", missing.firstOrNull { !granted(it) } ?: missing.first())
    }
}

/** Session-local, user-directed actions. Telecom owns SIM selection, media and final call state. */
@Suppress("DEPRECATION")
internal class SkydiveCalls(private val host: Activity, private val foreground: () -> Activity?) {
    private val access = SkydiveCallAccess()
    private var bound: WeakReference<Call>? = null
    private var lease = ""
    private var lastRequest: Pair<String, Long>? = null

    fun reset() {
        bound = null
        lease = ""
    }

    private fun calls() = GalaxySSIInCallService.current.get()?.calls.orEmpty()
        .filterNot { it.state == Call.STATE_DISCONNECTED }

    private fun error(code: String) = JSONObject().put("ok", false).put("error", code).put("dispatched", false)
    private fun status(code: String) = JSONObject().put("ok", true).put("status", code)
    private fun requested(code: String) = status(code).put("dispatched", true).put("state_verified", false)

    suspend fun permissionError(target: String) = access.check(target, calls().isNotEmpty(),
        { host.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED },
        { SkydiveCallPermissionActivity.ask(host, foreground(), it) })

    private fun state() = when (host.getSystemService(TelephonyManager::class.java).callState) {
        TelephonyManager.CALL_STATE_RINGING -> "ringing"
        TelephonyManager.CALL_STATE_OFFHOOK -> "off_hook"
        TelephonyManager.CALL_STATE_IDLE -> "idle"
        else -> "unknown"
    }

    private fun describe(active: List<Call>): JSONObject {
        reset()
        val only = active.singleOrNull()
        val phase = when {
            active.isEmpty() -> state()
            active.size > 1 -> "multiple"
            only?.state == Call.STATE_RINGING -> "ringing"
            only?.state == Call.STATE_ACTIVE -> "active"
            only?.state == Call.STATE_HOLDING -> "holding"
            only?.state == Call.STATE_SELECT_PHONE_ACCOUNT -> "select_account"
            only?.state == Call.STATE_DIALING -> "dialing"
            else -> "transition"
        }
        val result = status("call_status").put("call_state", phase).put("sim_audio", false)
            .put("rtt_active", only?.isRttActive == true)
        if (only != null && phase == "active") {
            bound = WeakReference(only)
            lease = UUID.randomUUID().toString()
            result.put("call_revision", lease)
        }
        return result
    }

    suspend fun run(target: String, value: String, revision: String, active: () -> Boolean): JSONObject {
        if (target !in SkydiveCallPlan.targets || !active()) return error("inactive")
        if (target !in setOf("place_call", "call_text_reply") && value.isNotEmpty()) return error("invalid_input")
        val number = if (target == "place_call") SkydiveCallPlan.number(value)
            ?: return error("invalid_phone_number") else null
        if (number != null && PhoneNumberUtils.isLocalEmergencyNumber(host, number))
            return error("use_system_dialer")
        permissionError(target)?.let { return it }
        if (!active()) return error("inactive")
        val current = calls()
        if (target == "call_status") return describe(current)
        val telecom = host.getSystemService(TelecomManager::class.java) ?: return error("unavailable")
        if (number != null || target == "answer_call") {
            val now = SystemClock.elapsedRealtime()
            if (lastRequest?.let { it.first == target && now - it.second < 10_000 } == true)
                return error("call_request_pending")
            if (current.size > 1) return error("multiple_calls")
            val call = current.singleOrNull()
            if (number != null) {
                if (call != null || state() != "idle" || telecom.isInCall) return error("call_in_progress")
                if (!active()) return error("inactive")
                lastRequest = target to now
                telecom.placeCall(Uri.fromParts("tel", number, null), Bundle())
                return requested("outgoing_requested")
            }
            if (call != null && call.state != Call.STATE_RINGING || call == null && state() != "ringing")
                return error("no_ringing_call")
            if (!active()) return error("inactive")
            lastRequest = target to now
            if (call != null) call.answer(VideoProfile.STATE_AUDIO_ONLY)
            else telecom.acceptRingingCall(VideoProfile.STATE_AUDIO_ONLY)
            return requested("answer_requested")
        }

        // RTT is a negotiated text stream, not a transcript of SIM audio. A read or
        // write is tied to one specific active call, even if another call takes its place.
        val call = current.singleOrNull() ?: return error("call_text_unavailable")
        if (call.state != Call.STATE_ACTIVE || call !== bound?.get() || revision != lease)
            return error("call_changed")
        if (target == "call_text_request") {
            if (call.isRttActive) return describe(current)
            reset()
            call.sendRttRequest()
            return requested("call_text_requested")
        }
        val text = call.rttCall?.takeIf { call.isRttActive } ?: return error("call_text_unavailable")
        if (target == "call_text_reply" && (value.isBlank() || value.length > 500 || value.any { it.isISOControl() }))
            return error("invalid_input")
        reset()
        return withContext(Dispatchers.IO) {
            if (!active() || calls().singleOrNull() !== call || call.state != Call.STATE_ACTIVE ||
                !call.isRttActive || call.rttCall !== text) return@withContext error("call_changed")
            if (target == "call_text_read") {
                val update = text.readImmediately().orEmpty()
                status(if (update.isEmpty()) "call_text_waiting" else "call_text_received").put("text", update)
            } else {
                text.write(value)
                requested("call_text_written")
            }
        }
    }
}
