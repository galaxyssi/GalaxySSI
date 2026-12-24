package com.galaxyssi.chat

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.Executors

class RemoteCodexActivity : Activity() {
    private companion object { const val NEW = "new" }
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private val ui by lazy { RemoteCodexViews(this) }
    private val images by lazy {
        RemoteCodexImages(ui, loader) { key ->
            link!!.send(JSONObject().put("op", "image").put("thread", selected)
                .put("catalog", catalog).put("image", key))
        }
    }
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var threadIndicator: LinearLayout
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var searchBar: View
    private lateinit var archive: ImageView
    private lateinit var editor: EditText
    private lateinit var composer: View
    private lateinit var picker: View
    private lateinit var logo: View
    private lateinit var send: ImageView
    private lateinit var list: ListView
    private var targets = emptyList<CodexVoiceLink.Companion.PairedTarget>()
    private var peer: CodexVoiceLink.Companion.PairedTarget? = null
    private var link: RemoteCodexLink? = null
    private val chats = linkedMapOf<String, JSONObject>()
    private val projects = linkedMapOf<String, String>()
    private val expanded = mutableSetOf<String>()
    private var showAllPins = false
    private var archived = false
    private var sidebarReady = false
    private var nativeSidebar = false
    private var dotAvailable = false
    private var dotRequest = ""
    private var dotUnread: Int? = null
    private var retries = 0
    private var incomplete = false
    private var more = false
    private var requestedQuery = ""
    private var requestedArchive = false
    private val searchList = Runnable {
        if (selected.isEmpty() && sidebarReady && link != null) {
            offset = 0
            retries = 0
            incomplete = false
            more = false
            message(R.string.remote_codex_loading)
            requestList()
        }
    }
    private val collapsed = mutableSetOf<String>()
    private val turns = mutableMapOf<String, RemoteCodexTurn>()
    private val drafts = mutableMapOf<String, String>()
    private var catalog = ""
    private var offset = 0
    private var selected = ""
    private var last = ""
    private var timeline = RemoteCodexTimeline()
    private var reading = ""
    private var loading = ""
    private var older = false
    private var foreground = false
    private val poll = Runnable { if (foreground && selected.isNotEmpty() && reading.isEmpty()) history() }
    private var statesRequest = ""
    private val statesPoll = object : Runnable {
        override fun run() {
            if (!foreground || selected.isNotEmpty()) return
            if (nativeSidebar && !archived && search.text.isBlank() && dotRequest.isEmpty() &&
                list.firstVisiblePosition <= 1) {
                dotRequest = link!!.send(JSONObject().put("op", "dot_status").put("catalog", catalog))
                val id = dotRequest
                main.postDelayed({
                    if (dotRequest == id) {
                        dotRequest = ""
                        updateDot(null)
                    }
                }, 9500L)
            }
            if (sidebarReady && !archived && statesRequest.isEmpty()) {
                val ids = (0 until list.childCount).mapNotNull { list.getChildAt(it)?.tag as? String }
                    .filter { it in chats }.distinct().take(24)
                val recent = nativeSidebar && search.text.isBlank() && loading.isEmpty()
                if (ids.isNotEmpty() || recent) {
                    statesRequest = link!!.send(JSONObject().put("op", "states")
                        .put("catalog", catalog).put("threads", JSONArray(ids)).put("details", true)
                        .put("recent", recent))
                    val id = statesRequest
                    main.postDelayed({ if (statesRequest == id) statesRequest = "" }, 15000L)
                }
            }
            main.postDelayed(this, 4000L)
        }
    }

    private fun watchList() {
        main.removeCallbacks(statesPoll)
        if (foreground && selected.isEmpty()) main.postDelayed(statesPoll, 500L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        build()
        discover()
    }

    private fun build() = with(ui) {
        val root = row(true).apply { setBackgroundColor(getColor(R.color.surface_bg)) }
        val header = row()
        header.addView(action(R.drawable.ic_navigation_back, R.string.remote_codex_back, ::back))
        logo = icon(R.drawable.logo_codex_product, 30)
        header.addView(logo)
        title = text(getString(R.string.remote_codex_title), 17, bold = true)
        subtitle = text("", 12, muted = true)
        header.addView(row(true).apply {
            setPadding(dp(8), dp(9), 0, dp(9))
            listOf(title, subtitle).forEach {
                it.maxLines = 1
                it.ellipsize = TextUtils.TruncateAt.END
                addView(it)
            }
            setOnClickListener { if (selected.isEmpty()) chooseComputer() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        threadIndicator = row().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        header.addView(threadIndicator)
        picker = action(R.drawable.ic_chevron_down, R.string.remote_codex_desktop, ::chooseComputer)
        header.addView(picker)
        header.addView(action(R.drawable.ic_composer_rotate, R.string.remote_codex_refresh) {
            if (selected.isNotEmpty()) history(activateDot = selected == DOT) else discover()
        })
        root.addView(header, -1, -2)
        root.addView(View(this@RemoteCodexActivity).apply { setBackgroundColor(getColor(R.color.separator)) }, -1, dp(1))
        search = EditText(this@RemoteCodexActivity).apply {
            hint = getString(R.string.remote_codex_search)
            textSize = 14f
            setSingleLine()
            background = box(R.color.page_bg, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_hub_search, 0, 0, 0)
            compoundDrawablePadding = dp(7)
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
            doAfterTextChanged {
                main.removeCallbacks(searchList)
                if (selected.isEmpty()) {
                    showProjects()
                    list.setSelection(0)
                    if (sidebarReady) main.postDelayed(searchList, 300L)
                }
            }
        }
        archive = action(R.drawable.ic_hub_archive, R.string.remote_codex_archived_label) {
            archived = !archived
            updateArchive()
            search.setText("")
            list.setSelection(0)
        }
        searchBar = row().apply {
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            addView(archive)
        }
        root.addView(searchBar, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(16), dp(6), dp(6), dp(4))
        })
        status = text("", 13, muted = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        root.addView(status, -1, -2)
        list = ListView(this@RemoteCodexActivity).apply {
            adapter = ui
            divider = null
            isVerticalScrollBarEnabled = true
            setSelector(android.R.color.transparent)
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        editor = EditText(this@RemoteCodexActivity).apply {
            hint = getString(R.string.remote_codex_hint)
            textSize = 15f
            maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = null
            setPadding(dp(14), dp(8), dp(6), dp(8))
        }
        send = action(R.drawable.ic_agent_arrow_up, R.string.remote_codex_send, ::submit).apply {
            background = box(R.color.text_primary, 24)
            setColorFilter(getColor(R.color.surface_bg))
        }
        editor.doAfterTextChanged { updateSend() }
        composer = row().apply {
            background = box(R.color.surface_bg, 26, true)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(editor, LinearLayout.LayoutParams(0, -2, 1f))
            addView(send)
            visibility = View.GONE
        }
        root.addView(composer, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(13), dp(6), dp(13), dp(12))
        })
        setContentView(root)
    }

    private fun message(id: Int = 0) {
        status.visibility = if (id == 0) View.GONE else View.VISIBLE
        status.text = if (id == 0) "" else getString(id)
    }

    private fun activityState(thread: String) =
        remoteCodexState(chats[thread]?.optString("state").orEmpty(), turns[thread]?.phase)

    private fun updateIndicator() {
        val value = activityState(selected)
        if (threadIndicator.tag == value) return
        threadIndicator.tag = value
        threadIndicator.removeAllViews()
        ui.indicator(value)?.let { threadIndicator.addView(it) }
    }

    private fun updateArchive() {
        archive.setColorFilter(getColor(if (archived) R.color.composer_send_icon else R.color.agent_session_title))
        archive.isSelected = archived
        search.setHint(if (archived) R.string.remote_codex_archived_label else R.string.remote_codex_search)
        showProjects()
    }

    private fun discover() {
        if (selected.isNotEmpty()) return
        message(R.string.remote_codex_loading)
        val app = applicationContext
        loader.execute {
            val found = runCatching { CodexVoiceLink.pairedTargets(app, "").filter { it.fullExecutor } }
            main.post {
                if (isDestroyed || isFinishing || selected.isNotEmpty()) return@post
                targets = found.getOrDefault(emptyList())
                connect(targets.firstOrNull { it == peer } ?: targets.firstOrNull())
            }
        }
    }

    private fun chooseComputer() {
        if (selected.isNotEmpty()) return
        if (targets.isEmpty()) return discover()
        AlertDialog.Builder(this).setTitle(R.string.remote_codex_desktop)
            .setItems(targets.map { it.label }.toTypedArray()) { _, index -> connect(targets[index]) }.show()
    }

    private fun connect(target: CodexVoiceLink.Companion.PairedTarget?) {
        main.removeCallbacks(searchList)
        sidebarReady = false
        nativeSidebar = false
        dotAvailable = false
        dotUnread = null
        if (target != peer) {
            link?.close()
            link = null
            drafts.clear()
            turns.clear()
            collapsed.clear()
            expanded.clear()
            showAllPins = false
            archived = false
            updateArchive()
            last = ""
            search.setText("")
        }
        peer = target
        chats.clear()
        projects.clear()
        statesRequest = ""
        more = false
        incomplete = false
        retries = 0
        dotRequest = ""
        catalog = ""
        offset = 0
        loading = ""
        subtitle.text = target?.label.orEmpty()
        showProjects()
        if (target == null) return message(R.string.remote_codex_missing)
        if (link == null) link = RemoteCodexLink(target, ::receive)
        message(R.string.remote_codex_loading)
        requestList()
    }

    private fun requestList() {
        if (offset == 0) {
            requestedQuery = search.text.toString().trim()
            requestedArchive = archived
        }
        loading = request("list", JSONObject().put("offset", offset)
            .put("view", if (requestedArchive) "archived" else "active").put("query", requestedQuery), "")
    }

    private fun retryList(id: String): Boolean {
        if (id != loading || retries >= 3) return false
        val delay = 750L shl retries++
        main.postDelayed({ if (loading == id) requestList() }, delay)
        return true
    }

    private fun request(op: String, data: JSONObject, thread: String = selected): String {
        val id = link!!.send(data.put("op", op).put("thread", thread).put("catalog", catalog))
        if (op != "send" && op != "create") main.postDelayed({
            if (loading == id || reading == id) {
                if (loading == id) {
                    if (retryList(id)) return@postDelayed
                    loading = ""
                    incomplete = chats.isNotEmpty()
                }
                if (reading == id) {
                    reading = ""
                    if (selected == DOT) scheduleDotRefresh()
                }
                if (thread == selected) message(if (incomplete && thread.isEmpty())
                    R.string.remote_codex_partial else R.string.remote_codex_timeout)
                updateSend()
            }
        }, 45000)
        return id
    }

    private fun label(chat: JSONObject) = chat.optString("title").ifBlank { getString(R.string.remote_codex_untitled) }

    private fun updateDot(value: Int?) {
        if (dotUnread == value) return
        dotUnread = value
        if (foreground && selected.isEmpty() && !archived && search.text.isBlank()) showProjects()
    }

    private fun scheduleDotRefresh() {
        main.removeCallbacks(poll)
        if (foreground && selected == DOT) main.postDelayed(poll, 5000L)
    }

    private fun showProjects() {
        val query = search.text.toString().trim()
        val sidebar = RemoteCodexSidebar(chats.values, projects, query, archived)
        val rows = mutableListOf<() -> View>()
        if (!archived && query.isEmpty()) {
            rows.add { ui.navigation(getString(R.string.remote_codex_new), R.drawable.ic_hub_compose) {
                if (sidebarReady) open(NEW) else message(R.string.remote_codex_wait)
            } }
            rows.add { ui.navigation(getString(R.string.remote_codex_dot_title), 0, badge = dotUnread) {
                when {
                    peer == null -> message(R.string.remote_codex_missing)
                    catalog.isEmpty() -> message(R.string.remote_codex_wait)
                    else -> open(DOT)
                }
            } }
        }
        val navigationCount = rows.size
        fun section(label: Int): Boolean {
            val key = label.toString()
            val visible = key !in collapsed || query.isNotEmpty()
            rows.add { ui.section(label, visible) {
                if (!collapsed.add(key)) collapsed.remove(key)
                showProjects()
            } }
            return visible
        }
        fun conversations(entries: List<JSONObject>, nested: Boolean = false) {
            for (chat in entries) {
                val thread = chat.getString("thread")
                val stamp = chat.optLong("updated_at") * 1000
                val now = System.currentTimeMillis()
                val time = if (now - stamp < 60000) getString(R.string.remote_codex_recent)
                    else DateUtils.getRelativeTimeSpanString(stamp, now, DateUtils.MINUTE_IN_MILLIS,
                        DateUtils.FORMAT_ABBREV_RELATIVE).toString()
                val name = label(chat)
                rows.add {
                    ui.chat(name, time, activityState(thread), thread == last,
                        chat.optBoolean("unread"), nested) { open(thread) }.apply { tag = thread }
                }
            }
        }
        if (sidebar.pinned.isNotEmpty() && section(R.string.remote_codex_pinned)) {
            val all = showAllPins || query.isNotEmpty()
            conversations(if (all) sidebar.pinned else sidebar.pinned.take(5))
            if (sidebar.pinned.size > 5 && query.isEmpty()) rows.add {
                ui.text(if (all) getString(R.string.remote_codex_less)
                    else getString(R.string.remote_codex_all, sidebar.pinned.size), 13, muted = true).apply {
                    setPadding(ui.dp(20), 0, 0, 0)
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = ui.dp(40)
                    setOnClickListener { showAllPins = !showAllPins; showProjects() }
                }
            }
        }
        if (sidebar.folders.isNotEmpty() && section(R.string.remote_codex_projects)) {
            for ((ref, name) in projects) {
                val entries = sidebar.folders[ref] ?: continue
                val visible = ref in expanded || query.isNotEmpty()
                rows.add { ui.navigation(name, R.drawable.ic_codex_folder, expanded = visible) {
                    if (!expanded.add(ref)) expanded.remove(ref)
                    showProjects()
                } }
                if (visible) {
                    if (entries.isEmpty()) rows.add {
                        ui.text(getString(if (loading.isNotEmpty()) R.string.remote_codex_loading
                            else R.string.remote_codex_empty), 13, muted = true).apply {
                            setPadding(ui.dp(51), ui.dp(6), 0, ui.dp(10))
                        }
                    }
                    conversations(entries, nested = true)
                }
            }
        }
        if (sidebar.recent.isNotEmpty() && section(if (archived) R.string.remote_codex_archived_label
            else R.string.remote_codex_recents)) conversations(sidebar.recent)
        if ((more || incomplete) && loading.isEmpty()) rows.add {
            ui.text(getString(R.string.remote_codex_next), 14, muted = true).apply {
                minimumHeight = ui.dp(48)
                gravity = Gravity.CENTER
                setOnClickListener {
                    if (loading.isEmpty()) {
                        retries = 0
                        incomplete = false
                        message(R.string.remote_codex_loading)
                        requestList()
                        showProjects()
                    }
                }
            }
        }
        if (catalog.isNotEmpty() && loading.isEmpty()) message(when {
            incomplete -> R.string.remote_codex_partial
            rows.size == navigationCount -> R.string.remote_codex_empty
            else -> 0
        })
        ui.replace(rows)
    }

    private fun open(thread: String) {
        main.removeCallbacks(searchList)
        main.removeCallbacks(statesPoll)
        statesRequest = ""
        images.clear()
        val chat = when (thread) {
            DOT -> JSONObject().put("title", getString(R.string.remote_codex_dot_title))
            NEW -> JSONObject().put("title", getString(R.string.remote_codex_new))
            else -> chats[thread] ?: return
        }
        selected = thread
        if (thread != DOT) last = thread
        timeline = RemoteCodexTimeline()
        searchBar.visibility = View.GONE
        logo.visibility = View.GONE
        picker.visibility = View.GONE
        title.text = label(chat)
        subtitle.text = listOfNotNull(chat.optString("folder").takeIf { it.isNotBlank() },
            chat.opt("branch") as? String, peer?.label)
            .joinToString(" · ")
        editor.setHint(if (thread == NEW) R.string.remote_codex_new_hint else R.string.remote_codex_hint)
        composer.visibility = if (thread == DOT || chat.optBoolean("archived")) View.GONE else View.VISIBLE
        editor.setText(drafts[thread].orEmpty())
        editor.setSelection(editor.length())
        hideKeyboard()
        updateSend()
        message(if (thread == NEW) 0 else R.string.remote_codex_history)
        render(true)
        history(activateDot = thread == DOT)
    }

    private fun history(previous: Boolean = false, activateDot: Boolean = false) {
        if (selected.isBlank() || selected == NEW || reading.isNotEmpty()) return
        main.removeCallbacks(poll)
        older = previous
        if (selected == DOT && !dotAvailable) return message(R.string.remote_codex_dot_upgrade)
        reading = if (selected == DOT) request("dot_history", timeline.dotQuery(previous, activateDot))
            else request("history", timeline.query(previous).put("rich", true))
    }

    private fun updateSend() {
        send.isEnabled = selected != DOT && editor.text.isNotBlank() && turns[selected]?.pending != true &&
            (if (selected == NEW) sidebarReady else
                timeline.revision.isNotEmpty() && chats[selected]?.optBoolean("archived") == false)
        send.alpha = if (send.isEnabled) 1f else .42f
    }

    private fun submit() {
        if (!send.isEnabled) return
        if (editor.length() > 16000) return message(R.string.remote_codex_limit)
        val prompt = editor.text.toString()
        val id = if (selected == NEW) request("create", JSONObject().put("text", prompt), "")
            else request("send", JSONObject().put("text", prompt))
        val turn = RemoteCodexTurn(id, prompt)
        turns[selected] = turn
        monitor(turn)
        editor.setText("")
        drafts.remove(selected)
        hideKeyboard()
        message()
        render(true)
    }

    private fun monitor(turn: RemoteCodexTurn) {
        val state = turn.phase
        val text = turn.reply
        main.postDelayed({
            val thread = turns.entries.find { it.value === turn }?.key
            if (thread != null && turn.pending) {
                if (turn.phase == state && turn.reply == text)
                    receive(JSONObject().put("thread", thread).put("request_id", turn.request).put("op", "unknown"))
                else monitor(turn)
            }
        }, if (state == "sent") 60000L else 180000L)
    }

    private fun error(code: String) = when (code) {
        "offline" -> R.string.remote_codex_offline
        "dot_closed" -> R.string.remote_codex_dot_closed
        "dot_unavailable" -> R.string.remote_codex_dot_failed
        "project_busy" -> R.string.remote_codex_busy
        "project_stale", "project_not_found", "project_changed", "project_branch_changed",
        "project_checkout_unavailable" -> R.string.remote_codex_changed
        "project_branch_required" -> R.string.remote_codex_resume_upgrade
        "project_archived" -> R.string.remote_codex_archived
        "project_unconfirmed" -> R.string.remote_codex_uncertain
        "project_incomplete", "project_policy" -> R.string.remote_codex_review
        else -> R.string.remote_codex_failed
    }

    private fun receive(event: JSONObject) {
        val id = event.optString("request_id")
        var thread = event.optString("thread")
        val op = event.optString("op")
        if (id.isBlank()) return
        if (images.receive(event)) return
        if (id == statesRequest) {
            statesRequest = ""
            if (op == "states" && selected.isEmpty() && !archived) {
                val states = event.getJSONArray("states")
                var changed = false
                for (index in 0 until states.length()) {
                    val row = states.getJSONObject(index)
                    val chat = chats[row.getString("thread")] ?: continue
                    if (RemoteCodexSidebar.update(chat, row)) changed = true
                }
                if (search.text.isBlank() && loading.isEmpty() &&
                    RemoteCodexSidebar.mergeRecent(chats, event.optJSONArray("recent"))) changed = true
                if (changed) showProjects()
            }
            return
        }
        if (id == dotRequest) {
            dotRequest = ""
            updateDot(if (op == "dot_status") event.optInt("unread", -1).takeIf { it >= 0 } else null)
            return
        }
        if (thread.isEmpty()) {
            val previous = turns.entries.find { it.value.request == id }?.key
            if (previous != null) {
                thread = previous
                val entry = event.optJSONObject("created")
                if (previous == NEW && entry != null && entry.optString("thread").isNotBlank()) {
                    thread = entry.getString("thread")
                    chats[thread] = entry
                    turns[thread] = turns.remove(NEW)!!
                    drafts.remove(NEW)?.let { drafts[thread] = it }
                    if (last == NEW) last = thread
                    if (selected == NEW) {
                        selected = thread
                        title.text = label(entry)
                        editor.setHint(R.string.remote_codex_hint)
                        updateSend()
                    } else if (selected.isEmpty()) showProjects()
                }
            }
        }
        val turn = turns[thread]
        if (turn != null && turn.accept(event)) {
            if (op == "done") chats[thread]?.put("state", "completed")
            if (selected.isEmpty()) showProjects()
            if (thread != selected) return
            if (op == "error" || op == "unknown") {
                message(if (op == "unknown") R.string.remote_codex_uncertain else error(event.optString("code")))
                if (op == "error" && editor.text.isEmpty()) editor.setText(turn.prompt)
            }
            updateSend()
            render()
            if (op == "running" && foreground) history()
            if (op == "done" || op == "unknown") {
                reading = ""
                history()
            }
            return
        }
        if (op == "error") {
            if (id != reading && id != loading) return
            if (id == reading) {
                reading = ""
                if (selected == DOT) scheduleDotRefresh()
            }
            if (id == loading) {
                if (event.optString("code") in setOf("offline", "project_busy") && retryList(id)) return
                loading = ""
                incomplete = chats.isNotEmpty()
            }
            if (thread == selected) message(if (thread.isEmpty() && incomplete)
                R.string.remote_codex_partial else error(event.optString("code")))
            updateSend()
            return
        }
        when {
            id == loading && op == "list" && event.optInt("offset") == offset -> {
                loading = ""
                retries = 0
                catalog = event.getString("catalog")
                if (offset == 0) {
                    statesRequest = ""
                    sidebarReady = event.optInt("sidebar_version") >= 1
                    nativeSidebar = event.optInt("sidebar_version") >= 2
                    dotAvailable = event.optBoolean("dot_history")
                    chats.clear()
                    projects.clear()
                    val folders = event.optJSONArray("projects")
                    for (index in 0 until (folders?.length() ?: 0)) {
                        val folder = folders!!.getJSONObject(index)
                        projects[folder.getString("ref")] = folder.getString("name")
                    }
                }
                val data = event.getJSONArray("entries")
                for (i in 0 until data.length()) {
                    val chat = data.getJSONObject(i)
                    chats[chat.getString("thread")] = chat
                }
                offset += data.length()
                val total = event.getInt("total")
                more = offset < total && data.length() > 0
                if (sidebarReady && selected.isEmpty() &&
                    (requestedQuery != search.text.toString().trim() || requestedArchive != archived)) {
                    main.removeCallbacks(searchList)
                    searchList.run()
                    return
                }
                if (more && sidebarReady && offset < event.optInt("priority") + 30) {
                    if (selected.isEmpty()) status.text = getString(R.string.remote_codex_loading_count, offset, total)
                    requestList()
                }
                if (selected.isEmpty()) showProjects()
                watchList()
            }
            selected == DOT && thread == DOT && id == reading && op == "dot_history" -> {
                reading = ""
                val first = timeline.revision.isEmpty()
                val changed = timeline.mergeDot(event, older)
                message(if (timeline.items.isEmpty()) R.string.remote_codex_dot_empty else 0)
                if (changed) render(first, older)
                scheduleDotRefresh()
            }
            selected != DOT && thread == selected && id == reading && op == "history" -> {
                reading = ""
                val first = timeline.revision.isEmpty()
                timeline.merge(event, older)
                chats[thread]?.put("state", timeline.state)
                if (turn != null && turn.phase in setOf("done", "unknown") && !timeline.busy &&
                    timeline.items.any { turn.owns(it) && it.role == "assistant" }) turns.remove(thread)
                updateIndicator()
                if (turn?.phase !in setOf("unknown", "error")) message(when {
                    chats[selected]?.optBoolean("archived") == true -> R.string.remote_codex_archived
                    timeline.state in setOf("failed", "interrupted", "unknown") -> ui.state(timeline.state)
                    timeline.busy -> 0
                    timeline.items.isEmpty() && !timeline.hasOlder -> R.string.remote_codex_empty_chat
                    else -> 0
                })
                updateSend()
                if (!event.optBoolean("unchanged")) render(first, older)
                if (foreground) main.postDelayed(poll, if (timeline.busy) 2500L else 8000L)
            }
        }
    }

    private fun render(bottom: Boolean = false, prepend: Boolean = false) {
        updateIndicator()
        val rows = mutableListOf<() -> View>()
        val first = list.firstVisiblePosition
        val offsetY = list.getChildAt(0)?.top ?: 0
        val previous = ui.count
        val follow = list.lastVisiblePosition == previous - 1 &&
            (list.getChildAt(list.childCount - 1)?.bottom ?: 0) <= list.height + ui.dp(22)
        if (timeline.hasOlder) rows.add {
            ui.text(getString(R.string.remote_codex_older), 13, muted = true).apply {
                gravity = Gravity.CENTER
                minimumHeight = ui.dp(48)
                setOnClickListener { history(true) }
            }
        }
        val live = turns[selected]
        timeline.items.forEach { item ->
            if (live?.pending != true || !live.owns(item) || item.role != "assistant" || live.reply.isEmpty())
                rows.add {
                    when (item.role) {
                        "image", "userImage" -> images.row(item.text, item.role == "userImage")
                        "dotTable" -> ui.dotTable(item.text)
                        else -> ui.entry(item.role, item.text)
                    }
                }
        }
        turns[selected]?.let { turn ->
            val saved = timeline.items.any { turn.owns(it) }
            if (!saved && turn.phase != "error") rows.add { ui.entry("user", turn.prompt) }
            if (turn.pending || turn.phase == "done") {
                val state = when (activityState(selected)) {
                    "queued" -> getString(R.string.remote_codex_queued)
                    "sent" -> getString(R.string.remote_codex_sent)
                    else -> ""
                }
                if (state.isNotEmpty() || turn.reply.isNotBlank())
                    rows.add { ui.entry("assistant", turn.reply, state) }
            }
        }
        ui.replace(rows)
        if (prepend) list.setSelectionFromTop((first + rows.size - previous).coerceAtLeast(0), offsetY)
        else if ((bottom || follow) && rows.isNotEmpty()) list.setSelection(rows.lastIndex)
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(list.windowToken, 0)
    }

    private fun back() {
        if (selected.isEmpty()) return finish()
        if (selected == DOT) timeline = RemoteCodexTimeline() else drafts[selected] = editor.text.toString()
        images.clear()
        selected = ""
        updateIndicator()
        reading = ""
        main.removeCallbacks(poll)
        hideKeyboard()
        searchBar.visibility = View.VISIBLE
        picker.visibility = View.VISIBLE
        logo.visibility = View.VISIBLE
        composer.visibility = View.GONE
        title.setText(R.string.remote_codex_title)
        subtitle.text = peer?.label
        message()
        showProjects()
        watchList()
        if (sidebarReady && (requestedQuery != search.text.toString().trim() || requestedArchive != archived))
            searchList.run()
        list.setSelection(0)
    }

    @Deprecated("Activity back navigation")
    override fun onBackPressed() = back()

    override fun onResume() {
        super.onResume()
        foreground = true
        watchList()
        history()
    }

    override fun onPause() {
        foreground = false
        if (selected == DOT) reading = ""
        main.removeCallbacks(statesPoll)
        main.removeCallbacks(poll)
        super.onPause()
    }

    override fun onDestroy() {
        images.clear()
        link?.close()
        loader.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
