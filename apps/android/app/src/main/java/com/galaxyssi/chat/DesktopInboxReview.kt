package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.ZoneId
import org.json.JSONObject

internal data class InboxDestination(val desktop: String, val route: String, val fingerprint: String) {
    fun resolve(host: MainActivity) = GalaxySSILinkProtocol.serverLink(host, desktop, route)?.takeIf {
        it.paired && it.fullDesktopExecutor && it.desktopId == desktop && it.routes.clientRouteId == route &&
            it.desktopFingerprint == fingerprint && fingerprint.isNotBlank() &&
            GalaxySSILinkProtocol.isCryptographicallyReady(host, it)
    }
}

internal fun MainActivity.editInboxDigest(task: AgentProactiveTask, returnToList: Boolean) {
    val dialog = runCatching {
        val config = JSONObject(task.action.argumentsJson)
        val spec = requireNotNull(DesktopInboxSchedule.parse(config, ZoneId.of(task.trigger.timeZone)))
        val destination = InboxDestination(config.getString("desktop"), task.action.clientRouteId,
            config.getString("fingerprint"))
        inboxReview(task.action.conversationId, destination, spec, task,
            onAccept = { true }, onDismiss = {}, onSaved = { if (returnToList) showScheduledTasksPage() })
    }.getOrNull()
    if (dialog == null) Toast.makeText(this, R.string.digest_unavailable, Toast.LENGTH_LONG).show()
}

internal fun MainActivity.inboxReview(
    chat: String, destination: InboxDestination, spec: DesktopInboxSchedule,
    existing: AgentProactiveTask? = null, onAccept: () -> Boolean, onDismiss: () -> Unit,
    onSaved: (AgentProactiveTask?) -> Unit
): AlertDialog? {
    val paired = destination.resolve(this) ?: return null
    val account = EditText(this).apply {
        hint = getString(R.string.digest_mailbox)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        isSingleLine = true
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        if (existing != null) setText(JSONObject(existing.action.argumentsJson).getString("account"))
    }
    val clock = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
        setText(spec.time.toString())
        contentDescription = getString(R.string.schedule_time)
    }
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(12), dp(22), dp(12))
        addView(TextView(this@inboxReview).apply {
            text = paired.desktopName.take(80).replace(Regex("[\\p{C}\\p{Zl}\\p{Zp}]"), " ") +
                " · " + destination.fingerprint.take(12) + "\n" + spec.label(this@inboxReview, showTime = false)
            setTextColor(getColorCompat(R.color.text_primary))
            textSize = 15f
        })
        addView(clock)
        addView(account)
        addView(TextView(this@inboxReview).apply {
            setText(R.string.digest_scope)
            setTextColor(getColorCompat(R.color.text_secondary))
            setPadding(0, dp(12), 0, 0)
        })
    }
    val dialog = AlertDialog.Builder(this).setTitle(spec.title(this))
        .setView(ScrollView(this).apply { addView(content) })
        .setPositiveButton(R.string.common_save, null).setNegativeButton(android.R.string.cancel, null).create()
    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    var accepted = false
    dialog.setOnDismissListener { if (!accepted) onDismiss() }
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                val mailbox = account.text.toString().trim()
                if (!DesktopInboxSchedule.validMailbox(mailbox)) {
                    account.error = getString(R.string.digest_mailbox)
                    return@setOnClickListener
                }
                val time = clock.text.toString().trim()
                val revised = runCatching { spec.copy(time = java.time.LocalTime.parse(time)) }.getOrNull()
                if (revised == null || time != revised.time.toString() || time.length != 5 ||
                    time == "00:00" && spec.period == "today") {
                    clock.error = getString(R.string.schedule_time_invalid)
                    return@setOnClickListener
                }
                if (accepted || !dialog.isShowing || !hasWindowFocus() || runtimePlaintextCleared ||
                    getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
                    destination.resolve(this@inboxReview) == null || !onAccept()) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                accepted = true
                dialog.dismiss()
                agentSubmissionExecutor.execute {
                    val saved = runCatching {
                        synchronized(AgentProactiveTaskScheduler) {
                            require(destination.resolve(this@inboxReview) != null)
                            val conversation = requireNotNull(agentTranscriptStore.conversation(chat))
                            require(!conversation.privateMode && !conversation.trackingPaused && conversation.globalTopicKey.isBlank())
                            val next = revised.task(this@inboxReview, chat, destination.desktop, destination.route,
                                destination.fingerprint, mailbox, existing)
                            val store = AgentProactiveTaskStore(applicationContext)
                            if (existing != null) {
                                val current = requireNotNull(store.task(next.taskId))
                                require(current.revision == existing.revision && current.action == existing.action)
                            }
                            val duplicate = ConversationScheduledTasks.tasks(applicationContext, chat).firstOrNull {
                                DesktopInboxSchedule.sameScope(it, next) && it.taskId != next.taskId
                            }
                            if (duplicate != null) {
                                require(existing == null && duplicate.enabled)
                                return@synchronized duplicate
                            }
                            if (existing != null) store.recoverableRuns().filter { it.taskId == existing.taskId }
                                .forEach { AgentProactiveTaskExecutor.cancel(applicationContext, it.runId) }
                            AgentProactiveTaskScheduler.save(applicationContext, next)
                        }
                    }.getOrNull()
                    if (saved != null) runCatching {
                        agentTranscriptStore.append(AgentTranscriptRole.ASSISTANT, getString(R.string.digest_saved),
                            dedupeKey = "digest:" + saved.taskId + ":" + saved.revision, conversationId = chat,
                            richOutputJson = ConversationScheduledTasks.richCard(this@inboxReview, saved))
                    }
                    handler.post {
                        if (!isDestroyed && !isFinishing && !runtimePlaintextCleared) {
                            if (saved == null) Toast.makeText(this@inboxReview, R.string.digest_save_failed,
                                Toast.LENGTH_LONG).show()
                            onSaved(saved)
                        }
                    }
                }
            }
        }
    }
    dialog.show()
    return dialog
}
