package com.galaxyssi.chat

import android.app.Activity
import android.app.Dialog
import android.content.Intent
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
        "agent" -> setOf("sessions", "health", "codex", "settings", "models", "reports")
        "health" -> setOf("activity_trends", "reports")
        "reports" -> setOf("report_library")
        else -> emptySet()
    }

    fun navigate(target: String): Boolean {
        if (target !in routes) return false
        when (target) {
            "sessions" -> (activity as MainActivity).showAgentSessionsPage()
            "models" -> (activity as MainActivity).showAgentModelSelectionPage()
            "settings" -> (activity as MainActivity).showMainTab(PAGE_SETTINGS)
            "health" -> launch(HealthCenterActivity::class.java)
            "codex" -> launch(RemoteCodexActivity::class.java)
            "reports" -> launch(HealthDataFilesActivity::class.java)
            "report_library" -> launch(HealthOriginalLibraryActivity::class.java)
            "activity_trends" -> launch(HealthActivityComparisonActivity::class.java)
            else -> return false
        }
        return true
    }

    private fun launch(type: Class<out Activity>) = activity.startActivity(Intent(activity, type))

    @Suppress("DEPRECATION")
    fun back(): Boolean {
        when {
            dialog != null -> dialog.onBackPressed()
            name == "agent" -> return false
            name == "models" || name == "settings_detail" -> (activity as MainActivity).performFeatureBack()
            name == "settings" -> (activity as MainActivity).showMainTab(PAGE_AGENT)
            else -> activity.onBackPressed()
        }
        return true
    }

    internal data class Target(val view: View, val role: String, val label: String, val selected: Boolean) {
        fun json(id: String) = JSONObject().put("id", id).put("role", role)
            .put("label", label).put("selected", selected)
    }

    internal data class Snapshot(
        val page: String, val root: View, val routes: Set<String>, val targets: Map<String, Target>, val lines: List<String>
    ) {
        fun report(revision: String) = JSONObject().put("page", page).put("revision", revision)
            .put("routes", JSONArray(routes)).put("visible", JSONArray(lines))
            .put("targets", JSONArray(targets.map { (id, target) -> target.json(id) }))
    }

    fun snapshot(): Snapshot {
        val targets = linkedMapOf<String, Target>()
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
            if (role != null && targets.size < 48 && v.isEnabled && (!settings || setting != null || role == "scroll")) {
                val target = Target(v, role, title, v.isSelected || v is CompoundButton && v.isChecked)
                targets["v" + targets.size] = target
            }
            return title
        }
        visit(content, 0)
        return Snapshot(name, content, routes, targets, lines)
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
            name == "agent" && view.id in setOf(R.id.agentActionSessions, R.id.agentActionHealth,
                R.id.agentActionCodex, R.id.agentSettingsButton, R.id.agentActionNewSession) -> "open"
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
