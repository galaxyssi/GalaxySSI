package com.galaxyssi.chat

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

internal data class SkydiveSetting(val title: String, val route: String)

/** Only these app-owned surfaces and explicitly registered controls are actionable. */
internal class SkydiveScreen private constructor(
    val activity: Activity, val dialog: Dialog?, val name: String, val content: View
) {
    val window: Window get() = dialog?.window ?: activity.window
    val routes: Set<String> get() = when (name) {
        "agent" -> setOf("sessions", "health", "codex", "settings", "models")
        "health" -> setOf("activity_trends", "health_functions", "reports", "report_library")
            .filterTo(linkedSetOf()) { routeControl(it)?.isShown == true }
        "reports" -> setOf("report_library")
        else -> emptySet()
    }

    fun routeControl(target: String): View? = when (target) {
        "sessions" -> content.findViewById<View>(R.id.agentActionSessions)
        "models" -> content.findViewById<View>(R.id.agentModelSelectionTap)
        "settings" -> content.findViewById<View>(R.id.agentSettingsButton)
        "health" -> content.findViewById<View>(R.id.agentActionHealth)
        "codex" -> content.findViewById<View>(R.id.agentActionCodex)
        "reports" -> content.findViewWithTag<View>("health-data-files-entry")
        "report_library" -> content.findViewWithTag<View>("health-originals-entry")
        "health_functions" -> content.findViewWithTag<View>("health-functions")
        "activity_trends" -> content.findViewWithTag<View>("health-activity-comparison")
        else -> null
    }

    internal data class Target(val view: View, val role: String, val label: String, val selected: Boolean,
        val bounds: SkydiveGesture.Area? = view.skydiveBounds(), private val binding: String? = view.tag as? String,
        val draft: SkydiveComposer.Binding? = null) {
        fun json(id: String) = JSONObject().put("id", id).put("role", role)
            .put("label", label).put("selected", selected)
            .put("bounds", bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" })
    }

    internal data class Snapshot(
        val page: String, val root: View, val routes: Set<String>, val targets: Map<String, Target>, val lines: List<String>,
        private val conversation: Any?
    ) {
        fun samePage(other: Snapshot?) = other != null && root === other.root && page == other.page &&
            conversation == other.conversation

        fun permits(other: Snapshot?, action: String, target: String): Boolean {
            if (!samePage(other) || other == null) return false
            if (action == "navigate") return routes == other.routes
            if (action == "observe") return this == other
            return targets[target] != null && targets[target] == other.targets[target]
        }

        fun report(revision: String) = JSONObject().put("page", page).put("revision", revision)
            .put("routes", JSONArray(routes)).put("visible", JSONArray(lines))
            .put("targets", JSONArray(targets.map { (id, target) -> target.json(id) }))
    }

    fun snapshot(): Snapshot {
        val targets = linkedMapOf<String, Target>()
        val destination = when (name) {
            "agent" -> (activity as MainActivity).agentTranscriptStore.activeConversation().id
            "codex" -> (activity as RemoteCodexActivity).skydiveDestination()
            else -> null
        }
        // Reserve composer targets before walking long transcripts. A send binding is local only.
        val editor = if (destination != null) content.findViewById<EditText>(R.id.agentGoalInput) else null
        val submit = if (editor != null) content.findViewById<View>(R.id.agentSubmitButton) else null
        if (editor != null && editor.isShown && editor.isEnabled && editor.alpha > 0f &&
            editor.transformationMethod !is PasswordTransformationMethod && editor.skydiveBounds() != null &&
            role(editor) == "draft") {
            targets["v0"] = Target(editor, "draft", editor.hint?.toString().orEmpty().take(128), false)
            val files = (activity as? MainActivity)?.agentInputAttachments.orEmpty()
            val draft = composer()?.bind(destination, !editor.text.isNullOrBlank(), files)
            if (draft != null && submit != null && submit.isShown && submit.alpha > 0f && submit.isEnabled &&
                submit.isClickable && submit.hasOnClickListeners() && submit.skydiveBounds() != null) {
                targets["v1"] = Target(submit, "send", activity.getString(R.string.common_send), false, draft = draft)
            }
        }
        val lines = mutableListOf<String>()
        var remaining = 5800
        var visited = 0
        val settings = name == "settings" || name == "settings_detail"
        fun visit(v: View, depth: Int): String {
            if (++visited > 900 || depth > 36 || !v.isShown || v.alpha <= 0f || v.id == R.id.skydiveFloat ||
                !v.getGlobalVisibleRect(Rect()) || v is android.webkit.WebView ||
                v is TextView && v.transformationMethod is PasswordTransformationMethod) return ""
            val registration = v.getTag(R.id.skydiveRole)
            if (registration == "private") return ""
            val setting = registration as? SkydiveSetting
            val role = when {
                setting == null -> role(v)
                setting.route in setOf("route:general", "route:voice", "route:health_center", "route:model_hub",
                    "route:skills_hub", "route:notifications_hub") -> "open"
                else -> "highlight_only"
            }
            // Never copy drafts, secrets or user-entered settings into the tool result.
            val text = when {
                settings -> setting?.title
                v is EditText -> v.hint
                v is HealthActivityComparisonChart -> v.visibleSeries()
                v is TextView -> v.text
                else -> v.contentDescription
            }?.toString()?.trim().orEmpty()
            if (text.isNotEmpty() && remaining > 0 && lines.size < 90 && v !is EditText) {
                val line = text.take(minOf(remaining, if (v is HealthActivityComparisonChart) 3500 else 500))
                lines.add(line)
                remaining -= line.length
            }
            val label = StringBuilder(text.take(128))
            if (v is ViewGroup && setting == null) for (i in 0 until v.childCount) {
                val child = visit(v.getChildAt(i), depth + 1)
                if (child.isNotEmpty() && label.length < 128) label.append(' ').append(child)
                if (visited > 900) break
            }
            val title = label.toString().trim().take(128)
            if (v !== editor && v !== submit && role != null && targets.size < 48 && v.isEnabled &&
                (!settings || setting != null || role == "scroll" || role == "back")) {
                val target = Target(v, role, title, v.isSelected || v is CompoundButton && v.isChecked)
                targets["v" + targets.size] = target
            }
            return title
        }
        if (name == "settings") {
            val back = (activity as MainActivity).mainBackButton
            if (back.isShown && back.isEnabled) targets["v0"] = Target(back, "back", "", false)
        }
        visit(content, 0)
        return Snapshot(name, content, routes, targets, lines, destination)
    }

    fun composer() = when (activity) {
        is MainActivity -> activity.skydiveComposer
        is RemoteCodexActivity -> activity.skydiveComposer
        else -> null
    }

    private fun role(view: View): String? {
        val explicit = view.getTag(R.id.skydiveRole) as? String
        if (explicit != null) return explicit
        val tag = view.tag as? String ?: ""
        if (view is HealthActivityComparisonChart || view is HealthTrendChart || view is AgentRichChartView)
            return "visual"
        if (view is EditText) return when {
            name == "agent" && view.id == R.id.agentGoalInput -> "draft"
            name == "report_library" && tag == "health-library-search" -> "search"
            else -> null
        }
        if (view.canScrollVertically(1) || view.canScrollVertically(-1) ||
            view.canScrollHorizontally(1) || view.canScrollHorizontally(-1)) return "scroll"
        if (!view.hasOnClickListeners()) return null
        return when {
            view.id == R.id.featureBackButton || view.id == R.id.mainBackButton ||
                name == "sessions" && view.contentDescription == activity.getString(R.string.conversation_hub_close) ||
                view.contentDescription == activity.getString(R.string.health_back) ||
                view.contentDescription == activity.getString(R.string.remote_codex_back) -> "back"
            name == "agent" && view.id in setOf(R.id.agentActionSessions, R.id.agentActionHealth,
                R.id.agentActionCodex, R.id.agentSettingsButton, R.id.agentActionNewSession, R.id.agentModelSelectionTap,
                R.id.agentAttachButton, R.id.agentActionAddFile, R.id.agentActionCamera, R.id.agentActionScan,
                R.id.agentTrayActionNewSession, R.id.agentTrayActionSessions, R.id.agentTrayActionCamera,
                R.id.agentTrayActionAddFile, R.id.agentTrayActionScan) -> "open"
            name == "models" && (tag == "agent-model-auto" || tag == "agent-model-older" ||
                tag.startsWith("agent-model-provider:") || tag.startsWith("agent-model-option:") ||
                tag.startsWith("agent-model-source:") || tag.startsWith("agent-model-effort:")) -> "option"
            name == "activity_trends" && view is RadioButton &&
                view.text.toString() != activity.getString(R.string.health_trend_custom) -> "option"
            name == "health" && tag in setOf("health-activity-comparison", "health-overview-all-records",
                "health-functions-record-center") -> "open"
            name == "reports" && tag.startsWith("health-data-original-") -> "open"
            name == "report_library" && (tag.startsWith("health-library-original-") ||
                tag in setOf("health-library-previous", "health-library-next")) -> "open"
            name == "report" && tag == "health-open-original" -> "open"
            view.id == R.id.agentCollaborationGoal && name == "agent" -> "open"
            else -> "highlight_only"
        }
    }

    companion object {
        fun dialog(activity: Activity): Dialog? = when (activity) {
            is MainActivity -> activity.agentSessionsDialog?.takeIf { it.isShowing }
                ?: activity.conversationWindow.teamReview.dialog?.takeIf { it is CollaborationGoalSheet && it.isShowing }
            is HealthCaptureActivity -> activity.skydivePreview
            else -> null
        }

        fun current(host: MainActivity, activity: Activity): SkydiveScreen? {
            if (activity.isDestroyed || activity.isFinishing || activity.taskId != host.taskId) return null
            val dialog = dialog(activity)
            val window = dialog?.window ?: activity.window
            if (!window.decorView.hasWindowFocus()) return null
            val root = window.findViewById<View>(android.R.id.content) ?: return null
            fun screen(name: String, view: View = root) = SkydiveScreen(activity, dialog, name, view)
            return when (activity) {
                host -> when {
                    host.runtimePlaintextCleared -> null
                    dialog is CollaborationGoalSheet -> screen("collaboration")
                    dialog != null -> screen("sessions")
                    host.featurePage.isShown && host.featureContent.tag is AgentModelPickerPage -> screen("models", host.featurePage)
                    host.featurePage.isShown && host.controlCenterDestination != null -> screen("settings_detail", host.featurePage)
                    host.featurePage.isShown || host.chatPage.isShown -> null
                    host.mePage.isShown -> screen("settings", host.mePage)
                    host.agentPage.isShown -> {
                        val chat = host.agentTranscriptStore.activeConversation()
                        if (chat.privateMode || chat.trackingPaused) null else screen("agent", host.agentPage)
                    }
                    else -> null
                }
                is HealthCenterActivity -> screen("health")
                is HealthActivityComparisonActivity -> screen("activity_trends")
                is HealthDataFilesActivity -> screen("reports")
                is HealthOriginalLibraryActivity -> screen("report_library")
                is HealthCaptureActivity -> screen(if (dialog == null) "report" else "report_preview")
                is RemoteCodexActivity -> screen("codex")
                else -> null
            }
        }
    }
}
