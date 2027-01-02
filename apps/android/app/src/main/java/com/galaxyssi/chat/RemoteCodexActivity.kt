package com.galaxyssi.chat

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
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
    private val voice: RemoteCodexVoice by lazy {
        RemoteCodexVoice(this, ui, ::voiceTarget, { timeline.items }, ::submitVoice, ::updateSend)
    }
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
    private lateinit var searchButton: ImageView
    private lateinit var archive: ImageView
    private lateinit var editor: EditText
    private lateinit var acceptHint: TextView
    private lateinit var composer: RemoteCodexComposer
    internal val skydiveComposer = SkydiveComposer()
    private lateinit var dictation: RemoteCodexDictation
    private lateinit var picker: View
    private lateinit var computers: ScrollView
    private lateinit var logo: View
    private lateinit var send: ImageView
    private lateinit var list: ListView
    private var targets = emptyList<CodexVoiceLink.Companion.PairedTarget>()
    private var notice: RemoteCodexNotices.Destination? = null
    private var peer: CodexVoiceLink.Companion.PairedTarget? = null
    private var link: RemoteCodexLink? = null
    private val chats = linkedMapOf<String, JSONObject>()
    private val projects = linkedMapOf<String, String>()
    private val expanded = mutableSetOf<String>()
    private var showAllPins = false
    private var archived = false
    private var sidebarReady = false
    private var nativeSidebar = false
    private var indexedSidebar = false
    private var indexing = false
    private var recentRevision = ""
    private var dotAvailable = false
    private var draftModes = false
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
    private val turns = RemoteCodexTurns()
    private val drafts = mutableMapOf<String, String>()
    private var catalog = ""
    private var offset = 0
    private var selected = ""
    private var last = ""
    private var timeline = RemoteCodexTimeline()
    private var reading = ""
    private var loading = ""
    private var older = false
    private var pendingOlder = false
    private var foreground = false
    private val poll = Runnable { if (foreground && selected.isNotEmpty() && reading.isEmpty()) history() }
    private var statesRequest = ""
    private var nextSidebarRefresh = 0L
    private val statesPoll = object : Runnable {
        override fun run() {
            if (!foreground || selected.isNotEmpty() || (archived && !indexing)) return
            val now = SystemClock.elapsedRealtime()
            val full = now >= nextSidebarRefresh
            if (full && !archived && nativeSidebar && search.text.isBlank() && dotRequest.isEmpty() &&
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
            if (sidebarReady && statesRequest.isEmpty()) {
                if (full) nextSidebarRefresh = now + RemoteCodexPolling.SIDEBAR_MS
                val visible = (0 until list.childCount).mapNotNull { list.getChildAt(it)?.tag as? String }
                    .filter { it in chats }
                val ids = if (archived) emptyList() else RemoteCodexPolling.threads(visible, full, ::activityState)
                val recent = full && !archived && nativeSidebar && search.text.isBlank() && loading.isEmpty()
                if (ids.isNotEmpty() || recent || (full && indexing)) {
                    val query = JSONObject().put("op", "states")
                        .put("catalog", catalog).put("threads", JSONArray(ids)).put("details", full)
                        .put("recent", recent)
                    if (indexedSidebar) {
                        val known = JSONObject()
                        for (id in ids) known.put(id, chats[id]?.optString(if (full) "state_rev" else "state"))
                        query.put("known", known).put("recent_rev", recentRevision)
                    }
                    statesRequest = link!!.send(query)
                    val id = statesRequest
                    main.postDelayed({ if (statesRequest == id) statesRequest = "" }, 15000L)
                }
            }
            main.postDelayed(this, RemoteCodexPolling.ACTIVE_MS)
        }
    }

    private fun watchList() {
        main.removeCallbacks(statesPoll)
        nextSidebarRefresh = 0L
        if (foreground && selected.isEmpty()) main.postDelayed(statesPoll, 500L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notice = RemoteCodexNotices.destination(intent)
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
        picker = icon(R.drawable.ic_chevron_down, 20)
        val titleRow = row().apply {
            addView(title, LinearLayout.LayoutParams(-2, -2, 1f))
            addView(picker)
        }
        header.addView(row(true).apply {
            setPadding(dp(8), dp(9), 0, dp(9))
            listOf(title, subtitle).forEach {
                it.maxLines = 1
                it.ellipsize = TextUtils.TruncateAt.END
            }
            addView(titleRow, -2, -2)
            addView(subtitle)
            setOnClickListener { if (selected.isEmpty()) chooseComputer() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        threadIndicator = row().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        header.addView(threadIndicator)
        searchButton = action(R.drawable.ic_hub_search, R.string.remote_codex_search, ::toggleSearch)
        searchButton.setTag(R.id.skydiveRole, "open_search")
        header.addView(searchButton)
        header.addView(action(R.drawable.ic_composer_rotate, R.string.remote_codex_refresh) {
            if (selected.isNotEmpty()) history(activateDot = selected == DOT) else discover()
        })
        root.addView(header, -1, -2)
        root.addView(View(this@RemoteCodexActivity).apply { setBackgroundColor(getColor(R.color.separator)) }, -1, dp(1))
        computers = ScrollView(this@RemoteCodexActivity).apply {
            visibility = View.GONE
            setBackgroundColor(getColor(R.color.page_bg))
        }
        root.addView(computers, -1, -2)
        search = EditText(this@RemoteCodexActivity).apply {
            setTag(R.id.skydiveRole, "search")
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
            visibility = View.GONE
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
            var startY = 0f
            var towardHistory = false
            var consumed = false
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            fun loadAtTop() {
                if (!towardHistory || consumed || canScrollVertically(-1) ||
                    selected.isBlank() || selected == NEW || !timeline.hasOlder) return
                consumed = true
                if (reading.isEmpty()) history(true) else if (!older) pendingOlder = true
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startY = event.y
                        consumed = false
                        towardHistory = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        towardHistory = event.y - startY > slop
                        loadAtTop()
                    }
                    MotionEvent.ACTION_CANCEL -> towardHistory = false
                }
                false
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, state: Int) {
                    if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) towardHistory = false
                }
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    if (first == 0 && visible > 0) loadAtTop()
                }
            })
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        acceptHint = text(getString(R.string.remote_codex_use), 14, bold = true).apply {
            visibility = View.GONE
            gravity = android.view.Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(6), 0, dp(6), 0)
            contentDescription = getString(R.string.remote_codex_accept_hint)
            tooltipText = contentDescription
            isFocusable = true
            setOnClickListener {
                val hint = timeline.availableHint(editor.text.isEmpty(), turns[selected]?.pending == true)
                if (selected != NEW && hint.isNotEmpty()) {
                    editor.setText(hint)
                    editor.setSelection(editor.length())
                    editor.requestFocus()
                }
            }
        }
        root.addView(voice.strip, LinearLayout.LayoutParams(-1, -2))
        composer = RemoteCodexComposer(this@RemoteCodexActivity, ui, voice, acceptHint)
        composer.visibility = View.GONE
        editor = composer.editor
        editor.setTag(R.id.skydiveRole, "draft")
        send = composer.send
        send.setOnClickListener { submit() }
        send.setOnLongClickListener { showDraftModes() }
        dictation = RemoteCodexDictation(this@RemoteCodexActivity, composer, ::voiceTarget, { voice.inCall }) { result ->
            if (foreground) {
                editor.setText(result.text)
                editor.setSelection(editor.length())
                if (result.send && send.isEnabled) submit()
            }
        }
        editor.doAfterTextChanged {
            skydiveComposer.edited()
            if (selected == DOT) timeline.editDot(it.toString())
            updateSend()
        }
        root.addView(composer, LinearLayout.LayoutParams(-1, -2))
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

    private fun setSearchVisible(visible: Boolean) {
        searchBar.visibility = if (visible) View.VISIBLE else View.GONE
        searchButton.setImageResource(if (visible) R.drawable.ic_agent_progress_close else R.drawable.ic_hub_search)
        searchButton.contentDescription = getString(if (visible) R.string.remote_codex_close_search
            else R.string.remote_codex_search)
        searchButton.tooltipText = searchButton.contentDescription
    }

    private fun toggleSearch() {
        closeComputers()
        if (searchBar.visibility == View.VISIBLE) {
            hideKeyboard()
            search.clearFocus()
            setSearchVisible(false)
            if (archived || search.text.isNotEmpty()) {
                archived = false
                updateArchive()
                search.setText("")
            }
        } else {
            setSearchVisible(true)
            search.requestFocus()
            search.post {
                if (search.isShown && search.hasFocus())
                    getSystemService(InputMethodManager::class.java).showSoftInput(search, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun discover() {
        if (selected.isNotEmpty()) return
        closeComputers()
        message(R.string.remote_codex_loading)
        val app = applicationContext
        loader.execute {
            val found = runCatching { CodexVoiceLink.pairedTargets(app, "").filter { it.fullExecutor } }
            main.post {
                if (isDestroyed || isFinishing || selected.isNotEmpty()) return@post
                targets = found.getOrDefault(emptyList())
                val destination = notice
                connect(if (destination != null) targets.singleOrNull(destination::matches)
                    else targets.firstOrNull { it == peer } ?: targets.firstOrNull())
            }
        }
    }

    private fun closeComputers() {
        computers.visibility = View.GONE
        picker.rotation = 0f
    }

    private fun chooseComputer() {
        if (selected.isNotEmpty()) return
        if (computers.visibility == View.VISIBLE) return closeComputers()
        if (targets.isEmpty()) return discover()
        hideKeyboard()
        search.clearFocus()
        val options = ui.row(true)
        for (target in targets) {
            options.addView(ui.computer(target.label, target == peer) {
                closeComputers()
                notice = null
                if (target != peer) connect(target)
            }, -1, ui.dp(48))
        }
        computers.removeAllViews()
        computers.addView(options)
        computers.layoutParams.height = ui.dp(48) * minOf(targets.size, 4)
        computers.visibility = View.VISIBLE
        computers.scrollTo(0, 0)
        picker.rotation = 180f
    }

    private fun connect(target: CodexVoiceLink.Companion.PairedTarget?) {
        dictation.cancel()
        voice.stop()
        closeComputers()
        main.removeCallbacks(searchList)
        sidebarReady = false
        nativeSidebar = false
        indexedSidebar = false
        indexing = false
        recentRevision = ""
        dotAvailable = false
        draftModes = false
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
        val reuse = target != null && target == peer && !archived && search.text.isBlank() && chats.isNotEmpty()
        peer = target
        if (!reuse) {
            chats.clear()
            projects.clear()
        }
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
        message(if (reuse) R.string.remote_codex_cached else R.string.remote_codex_loading)
        requestList()
        if (!reuse && !archived && search.text.isBlank()) {
            val current = link
            loader.execute {
                val saved = RemoteCodexCache.read(applicationContext, target) ?: return@execute
                main.post {
                    if (isDestroyed || current !== link || catalog.isNotEmpty() || loading.isEmpty() ||
                        archived || search.text.isNotBlank() || selected.isNotEmpty()) return@post
                    applyPage(saved, true)
                    showProjects()
                    if (chats.isNotEmpty()) message(R.string.remote_codex_cached)
                }
            }
        }
    }

    private fun applyPage(event: JSONObject, first: Boolean): Int {
        if (first) {
            chats.clear()
            projects.clear()
            val folders = event.optJSONArray("projects")
            for (index in 0 until (folders?.length() ?: 0)) {
                val folder = folders!!.getJSONObject(index)
                projects[folder.getString("ref")] = folder.getString("name")
            }
        }
        val data = event.optJSONArray("entries") ?: return 0
        for (i in 0 until data.length()) {
            val chat = data.getJSONObject(i)
            chats[chat.getString("thread")] = chat
        }
        return data.length()
    }

    private fun rememberList() {
        val target = peer ?: return
        if (requestedArchive || requestedQuery.isNotEmpty() || catalog.isEmpty() || isDestroyed) return
        val value = RemoteCodexCache.snapshot(projects, chats.values)
        loader.execute { RemoteCodexCache.save(applicationContext, target, value) }
    }

    private fun requestList() {
        if (offset == 0) {
            requestedQuery = search.text.toString().trim()
            requestedArchive = archived
        }
        val query = JSONObject().put("offset", offset).put("sidebar_version", 3).put("notify_v1", true)
            .put("notify_preview_v1", true)
            .put("view", if (requestedArchive) "archived" else "active").put("query", requestedQuery)
        if (offset == 0 && !requestedArchive && requestedQuery.isBlank())
            notice?.thread?.takeUnless { it == DOT }?.let { query.put("focus_thread", it) }
        loading = request("list", query, "")
    }

    private fun retryList(id: String): Boolean {
        if (id != loading || retries >= 3) return false
        val delay = 750L shl retries++
        main.postDelayed({ if (loading == id) requestList() }, delay)
        return true
    }

    private fun request(op: String, data: JSONObject, thread: String = selected): String {
        val write = op in setOf("send", "create", "dot_send", "steer")
        if (write) data.put("quota_v1", true)
        val id = link!!.send(data.put("op", op).put("thread", thread).put("catalog", catalog))
        if (!write) main.postDelayed({
            if (loading == id || reading == id) {
                if (loading == id) {
                    if (retryList(id)) return@postDelayed
                    loading = ""
                    incomplete = chats.isNotEmpty()
                }
                if (reading == id) {
                    reading = ""
                    if (thread == DOT) timeline.dotReadFailed()
                    scheduleHistoryRefresh(retry = true)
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

    private fun scheduleHistoryRefresh(retry: Boolean = false) {
        main.removeCallbacks(poll)
        if (!foreground || selected.isEmpty() || selected == NEW) return
        if (pendingOlder) {
            pendingOlder = false
            if (!retry && timeline.hasOlder && !list.canScrollVertically(-1)) return history(true)
        }
        val delay = when {
            retry -> timeline.retryDelay
            else -> RemoteCodexPolling.historyDelay(timeline.busy, activityState(selected))
        }
        main.postDelayed(poll, delay)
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
                        chat.optBoolean("unread"), nested) {
                        if (catalog.isNotEmpty()) open(thread) else message(R.string.remote_codex_wait)
                    }.apply { tag = thread; setTag(R.id.skydiveRole, "open_thread") }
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
            indexing -> R.string.remote_codex_indexing
            rows.size == navigationCount -> R.string.remote_codex_empty
            else -> 0
        })
        ui.replace(rows)
    }

    private fun open(thread: String) {
        notice = null
        dictation.cancel()
        voice.stop()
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
        pendingOlder = false
        timeline = RemoteCodexTimeline()
        closeComputers()
        searchButton.visibility = View.GONE
        setSearchVisible(false)
        logo.visibility = View.GONE
        picker.visibility = View.GONE
        title.text = label(chat)
        subtitle.text = listOfNotNull(chat.optString("folder").takeIf { it.isNotBlank() },
            chat.opt("branch") as? String, peer?.label)
            .joinToString(" · ")
        composer.visibility = if (thread == DOT || !chat.optBoolean("archived")) View.VISIBLE else View.GONE
        editor.setText(drafts[thread].orEmpty())
        editor.setSelection(editor.length())
        hideKeyboard()
        updateSend()
        message(if (thread == NEW) 0 else R.string.remote_codex_history)
        render(true)
        history(activateDot = thread == DOT)
    }

    private fun history(previous: Boolean = false, activateDot: Boolean = false) {
        if (selected.isBlank() || selected == NEW) return
        // Explicit refresh takes precedence over a passive read. Its old reply
        // is ignored by request ID. Never open the native window twice.
        if (reading.isNotEmpty() && !(selected == DOT && activateDot && !timeline.openingDot && !older)) return
        main.removeCallbacks(poll)
        older = previous
        if (selected == DOT && !dotAvailable) return message(R.string.remote_codex_dot_upgrade)
        if (selected == DOT && turns[DOT]?.pending == true) return
        if (selected == DOT && activateDot) message(R.string.remote_codex_dot_opening)
        if (selected == DOT && previous) message(R.string.remote_codex_loading_older)
        val wantHint = foreground && editor.text.isEmpty() && turns[selected]?.pending != true
        reading = if (selected == DOT) request("dot_history", timeline.dotQuery(previous, activateDot, wantHint))
            else request("history", timeline.query(previous, wantHint, turns[selected]).put("rich", true))
    }

    private fun updateSend() {
        if (!::composer.isInitialized) return
        val suggestion = if (selected == NEW) ""
            else timeline.availableHint(editor.text.isEmpty(), turns[selected]?.pending == true)
        acceptHint.visibility = if (suggestion.isNotEmpty()) View.VISIBLE else View.GONE
        val hint = suggestion.ifEmpty { getString(R.string.remote_codex_hint) }
        if (editor.hint?.toString() != hint) editor.hint = hint
        val canSend = when (selected) {
            NEW -> sidebarReady
            DOT -> dotAvailable && !timeline.waitingToSendDot
            else -> (timeline.revision.isNotEmpty() || turns.parent(selected) != null) &&
                chats[selected]?.optBoolean("archived") == false
        }
        composer.render(canSend)
    }

    internal fun skydiveDestination() = voiceTarget()

    private fun voiceTarget(): RemoteVoiceTarget? {
        val computer = peer ?: return null
        if (link == null || selected.isEmpty() || composer.visibility != View.VISIBLE) return null
        when (selected) {
            NEW -> if (!sidebarReady) return null
            DOT -> if (!dotAvailable || !timeline.canSendDot) return null
            // A newly created thread has a verified ID before its first history page arrives.
            else -> if ((timeline.revision.isEmpty() && selected !in turns) ||
                chats[selected]?.optBoolean("archived") != false) return null
        }
        return RemoteVoiceTarget(computer, selected, timeline.dotTarget,
            selected == NEW || chats[selected]?.optBoolean("private_chat") == true)
    }

    private fun submitVoice(prompt: String): RemoteCodexTurn? {
        if (!foreground || voiceTarget() == null ||
            timeline.waitingToSendDot || prompt.isBlank() || prompt.length > 16000) return null
        return dispatch(prompt, fromVoice = true)
    }

    private fun showDraftModes(): Boolean {
        if (!send.isEnabled || selected == NEW || chats[selected]?.optBoolean("private_chat") == true) return false
        if (!draftModes) {
            message(R.string.remote_codex_draft_upgrade)
            return true
        }
        val page = timeline
        val thread = selected
        val target = page.dotTarget
        val computer = peer
        val draft = editor.text.toString()
        android.widget.PopupMenu(this, send).apply {
            menu.add(0, 1, 0, R.string.remote_codex_draft_merge)
            menu.add(0, 2, 1, R.string.remote_codex_draft_separate)
            setOnMenuItemClickListener { item ->
                if (foreground && draftModes && page === timeline && thread == selected &&
                    target == timeline.dotTarget && computer == peer && draft == editor.text.toString()) {
                    submit(if (item.itemId == 1) DraftMode.MERGE else DraftMode.SEPARATE)
                }
                true
            }
            show()
        }
        return true
    }

    private fun submit(mode: DraftMode = DraftMode.PHONE) {
        if (!send.isEnabled) return
        if (editor.length() > 16000) return message(R.string.remote_codex_limit)
        if (dispatch(editor.text.toString(), fromVoice = false, mode = mode) != null) skydiveComposer.accepted()
    }

    private fun dispatch(prompt: String, fromVoice: Boolean, mode: DraftMode = DraftMode.PHONE): RemoteCodexTurn? {
        val steer = turns.steering(selected, timeline)
        val id = if (steer != null) {
            request("steer", mode.applyTo(steer.put("text", prompt)), if (selected == NEW) "" else selected)
        } else when (selected) {
            NEW -> request("create", JSONObject().put("text", prompt), "")
            DOT -> {
                if (!timeline.canSendDot) {
                    if (fromVoice) return null
                    timeline.awaitDot(prompt, mode)
                    updateSend()
                    history(activateDot = true)
                    return null
                }
                val data = timeline.dotMessage(prompt) ?: return null
                // Only a post-submit snapshot may replace the optimistic message.
                reading = ""
                main.removeCallbacks(poll)
                request("dot_send", mode.applyTo(data))
            }
            else -> request("send", mode.applyTo(JSONObject().put("text", prompt)).put("receipt", true).put("interactive", true))
        }
        val turn = RemoteCodexTurn(id, prompt, timeline.dotTarget, followup = steer != null, mode = mode)
        turns.add(selected, turn)
        monitor(turn)
        if (fromVoice) updateSend() else {
            editor.setText("")
            drafts.remove(selected)
            hideKeyboard()
        }
        message()
        render(true)
        return turn
    }

    private fun monitor(turn: RemoteCodexTurn) {
        val state = turn.phase
        val progress = turn.progress
        main.postDelayed({
            val thread = turns.threadFor(turn.request)
            if (thread != null && turn.pending) {
                if (turn.progress == progress)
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
        "steer_stale" -> R.string.remote_codex_steer_stale
        "steer_unavailable" -> R.string.remote_codex_steer_unavailable
        "project_stale" -> R.string.remote_codex_stale
        "project_not_found" -> R.string.remote_codex_not_found
        "project_changed" -> R.string.remote_codex_changed
        "project_branch_changed", "project_checkout_unavailable" -> R.string.remote_codex_checkout
        "project_branch_required" -> R.string.remote_codex_resume_upgrade
        "project_archived" -> R.string.remote_codex_archived
        "project_unconfirmed" -> R.string.remote_codex_uncertain
        "project_preflight" -> R.string.remote_codex_preflight
        "native_closed" -> R.string.remote_codex_native_closed
        "native_target" -> R.string.remote_codex_native_target
        "native_draft" -> R.string.remote_codex_native_draft
        "native_draft_empty" -> R.string.remote_codex_draft_empty
        "native_draft_partial" -> R.string.remote_codex_draft_partial
        "native_draft_long" -> R.string.remote_codex_draft_long
        "native_draft_mode" -> R.string.remote_codex_draft_upgrade
        "native_input" -> R.string.remote_codex_native_input
        "native_write" -> R.string.remote_codex_native_write
        "native_button" -> R.string.remote_codex_native_button
        "native_verify" -> R.string.remote_codex_native_verify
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
            if (op == "states" && indexing && event.optBoolean("index_ready") &&
                selected.isEmpty() && loading.isEmpty()) {
                offset = 0
                retries = 0
                requestList()
                return
            }
            if (op == "states" && selected.isEmpty() && !archived) {
                val states = event.getJSONArray("states")
                var changed = false
                for (index in 0 until states.length()) {
                    val row = states.getJSONObject(index)
                    val chat = chats[row.getString("thread")] ?: continue
                    if (row.has("state_rev")) chat.put("state_rev", row.getString("state_rev"))
                    else chat.remove("state_rev")
                    if (RemoteCodexSidebar.update(chat, row)) changed = true
                }
                if (search.text.isBlank() && loading.isEmpty()) {
                    if (event.has("recent_rev")) recentRevision = event.getString("recent_rev")
                    if (RemoteCodexSidebar.mergeRecent(chats, event.optJSONArray("recent"))) {
                        changed = true
                        rememberList()
                    }
                }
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
            val previous = turns.threadFor(id)
            if (previous != null) {
                thread = previous
                val entry = event.optJSONObject("created")
                if (previous == NEW && entry != null && entry.optString("thread").isNotBlank()) {
                    thread = entry.getString("thread")
                    chats[thread] = entry
                    turns.move(NEW, thread)
                    drafts.remove(NEW)?.let { drafts[thread] = it }
                    if (last == NEW) last = thread
                    if (selected == NEW) {
                        selected = thread
                        voice.created(thread)
                        title.text = label(entry)
                        updateSend()
                    } else if (selected.isEmpty()) showProjects()
                }
            }
        }
        val turn = turns.all(thread).firstOrNull { it.request == id }
        if (thread == DOT && op == "dot_sent" && turn?.request == id) {
            voice.progress(turn, op)
            turns.remove(DOT, turn)
            if (selected == DOT) {
                reading = ""
                if (timeline.dotTarget.isNotEmpty() && timeline.dotTarget == event.optString("dot_target")) {
                    // The send receipt has legacy snapshot keys. Keep stable Dot rows
                    // and the optimistic bubble until the fresh window arrives.
                    if (!timeline.dotWindow && turns[DOT]?.pending != true) {
                        timeline.mergeDot(event, false)
                        render(true)
                    }
                    message()
                    updateSend()
                }
                history()
            }
            return
        }
        if (op == "limits" && turn?.request == id) {
            event.put("text", VoiceQuota.describe(this, event.optJSONObject("snapshot"), System.currentTimeMillis()))
        }
        if (turn != null && turn.accept(event)) {
            voice.progress(turn, if (op == "limits") "done" else op)
            if (op == "done") chats[thread]?.put("state", "completed")
            if (selected.isEmpty()) showProjects()
            if (thread != selected || !turn.matchesEditor(thread, timeline.dotTarget)) {
                // A failed send belongs to its own thread, never the currently open editor.
                val key = turn.draftKey(thread)
                turn.unsentDraft(drafts[key])?.let { drafts[key] = it }
                if (thread == selected && !turn.pending) {
                    updateSend()
                    history()
                }
                return
            }
            turn.unsentDraft(editor.text)?.let {
                editor.setText(it)
                editor.setSelection(editor.length())
            }
            updateSend()
            render()
            if (op == "running" && foreground) history()
            if (op == "done" || op == "steered" || turn.uncertain ||
                op == "error" && turn.followup || thread == DOT && op in setOf("error", "limits")) {
                reading = ""
                history()
            }
            return
        }
        if (op == "error") {
            if (id != reading && id != loading) return
            var showError = true
            if (id == reading) {
                reading = ""
                if (event.optString("code") == "offline" ||
                    (selected == DOT && !older && !timeline.openingDot && event.optString("code") == "dot_closed"))
                    showError = timeline.readFailed()
                if (selected == DOT) timeline.dotReadFailed()
                if (selected == DOT || event.optString("code") in setOf("offline", "project_busy", "project_unavailable"))
                    scheduleHistoryRefresh(retry = true)
            }
            if (id == loading) {
                if (event.optString("code") in setOf("offline", "project_busy") && retryList(id)) return
                loading = ""
                incomplete = chats.isNotEmpty()
            }
            if (showError && thread == selected) message(when {
                thread.isEmpty() && incomplete -> R.string.remote_codex_partial
                thread == DOT && timeline.canSendDot && event.optString("code") == "dot_closed" ->
                    R.string.remote_codex_dot_inactive
                else -> error(event.optString("code"))
            })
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
                    indexedSidebar = event.optInt("sidebar_version") >= 3
                    indexing = event.optBoolean("indexing")
                    recentRevision = ""
                    dotAvailable = event.optBoolean("dot_history")
                    draftModes = event.optBoolean("draft_modes_v1")
                }
                val destination = notice?.takeIf { offset == 0 && !requestedArchive && requestedQuery.isBlank() &&
                    selected.isEmpty() && peer?.let(it::matches) == true }
                val count = applyPage(event, offset == 0)
                offset += count
                val total = event.getInt("total")
                more = offset < total && count > 0
                if (sidebarReady && selected.isEmpty() &&
                    (requestedQuery != search.text.toString().trim() || requestedArchive != archived)) {
                    main.removeCallbacks(searchList)
                    searchList.run()
                    return
                }
                if (destination != null) {
                    val threadId = destination.thread
                    event.optJSONObject("focus_entry")?.takeIf {
                        it.optString("thread") == threadId && !it.optBoolean("archived")
                    }?.let { chats[threadId] = it }
                    if (threadId == DOT && dotAvailable || threadId in chats) {
                        showProjects()
                        open(threadId)
                        return
                    }
                    if (!indexing) {
                        notice = null
                        showProjects()
                        message(R.string.remote_codex_not_found)
                        watchList()
                        return
                    }
                }
                if (more && sidebarReady && offset < event.optInt("prefetch", event.optInt("priority") + 30)) {
                    if (selected.isEmpty()) status.text = getString(R.string.remote_codex_loading_count, offset, total)
                    requestList()
                } else rememberList()
                if (selected.isEmpty()) showProjects()
                watchList()
            }
            selected == DOT && thread == DOT && id == reading && op == "dot_history" -> {
                val page = timeline.dotPage(event)
                if (page == null) {
                    val progress = timeline.dotProgress
                    // A lost packet must not replace good rows or stall until the full RPC timeout.
                    main.postDelayed({
                        if (reading == id && timeline.dotProgress == progress) {
                            receive(JSONObject().put("op", "error").put("thread", DOT)
                                .put("request_id", id).put("code", "dot_unavailable"))
                        }
                    }, 6000L)
                    return
                }
                reading = ""
                val previousRevision = timeline.revision
                val first = previousRevision.isEmpty()
                val firstTarget = timeline.dotTarget.isEmpty()
                val changed = timeline.mergeDot(page, older)
                if (!older && !timeline.dotPartial) voice.dotSnapshot()
                val requested = timeline.waitingToSendDot
                val mode = timeline.requestedMode
                val sendNow = timeline.finishDotOpen(editor.text.toString(), previousRevision)
                if (timeline.dotTarget.isNotEmpty()) {
                    if (firstTarget && editor.text.isEmpty()) {
                        drafts.remove(DOT + timeline.dotTarget)?.let {
                            editor.setText(it)
                            editor.setSelection(it.length)
                        }
                    }
                }
                message(when {
                    !timeline.canSendDot -> R.string.remote_codex_dot_failed
                    requested && !sendNow -> R.string.remote_codex_dot_review
                    timeline.dotPartial -> R.string.remote_codex_dot_partial
                    timeline.items.isEmpty() -> R.string.remote_codex_dot_empty
                    else -> 0
                })
                updateSend()
                if (changed) render(first, older)
                if (sendNow && foreground) return submit(mode)
                scheduleHistoryRefresh()
            }
            selected != DOT && thread == selected && id == reading && op == "history" -> {
                reading = ""
                val first = timeline.revision.isEmpty()
                timeline.merge(event, older)
                chats[thread]?.put("state", timeline.state)
                val resolved = turns.all(thread).filter { it.reconcile(event, timeline) }
                resolved.forEach { turns.remove(thread, it) }
                updateIndicator()
                // A successful read restores connectivity, not a failed submission.
                message(when {
                    chats[selected]?.optBoolean("archived") == true -> R.string.remote_codex_archived
                    timeline.state in setOf("failed", "interrupted", "unknown") -> ui.state(timeline.state)
                    timeline.busy -> 0
                    timeline.items.isEmpty() && !timeline.hasOlder -> R.string.remote_codex_empty_chat
                    else -> 0
                })
                updateSend()
                if (resolved.isNotEmpty() || event.has("verified_turn") || !event.optBoolean("unchanged")) render(first, older)
                scheduleHistoryRefresh()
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
        val live = turns.all(selected).filter { it.matchesEditor(selected, timeline.dotTarget) }
        timeline.items.forEach { item ->
            if (item.role != "assistant" || live.none { it.pending && it.owns(item) && it.reply.isNotEmpty() })
                rows.add {
                    when (item.role) {
                        "image", "userImage" -> images.row(item.text, item.role == "userImage")
                        "dotTable" -> ui.dotTable(item.text)
                        else -> ui.entry(item.role, item.text)
                    }
                }
        }
        live.forEach { turn ->
            val saved = timeline.items.any { turn.owns(it) }
            if (!saved && (!turn.restoreDraft || editor.text.toString() != turn.prompt))
                rows.add { ui.entry("user", turn.prompt) }
            turn.failureCode?.let { code ->
                val notice = if (code == "offline") R.string.remote_codex_unsent else error(code)
                rows.add { ui.entry("assistant", "", getString(notice)) }
            }
            if (turn.pending || turn.phase in setOf("done", "limits", "steered")) {
                val state = when (turn.phase) {
                    "steered" -> getString(R.string.remote_codex_steered)
                    "queued" -> getString(R.string.remote_codex_queued)
                    "sent" -> getString(R.string.remote_codex_sent)
                    "received" -> getString(R.string.remote_codex_received)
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
        if (computers.visibility == View.VISIBLE) return closeComputers()
        if (searchBar.visibility == View.VISIBLE) return toggleSearch()
        if (selected.isEmpty()) return finish()
        dictation.cancel()
        voice.stop()
        if (selected == DOT) {
            drafts[DOT + timeline.dotTarget] = editor.text.toString()
            if (timeline.dotTarget.isNotEmpty()) drafts.remove(DOT)
            timeline = RemoteCodexTimeline()
        } else drafts[selected] = editor.text.toString()
        images.clear()
        selected = ""
        updateIndicator()
        reading = ""
        main.removeCallbacks(poll)
        hideKeyboard()
        searchButton.visibility = View.VISIBLE
        setSearchVisible(archived || search.text.isNotEmpty())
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
        dictation.cancel()
        pendingOlder = false
        if (selected == DOT) {
            reading = ""
            timeline.dotReadFailed()
            updateSend()
        }
        main.removeCallbacks(statesPoll)
        main.removeCallbacks(poll)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RemoteCodexVoice.PERMISSION) voice.permissionResult()
    }

    override fun onStop() {
        voice.stop()
        super.onStop()
    }

    override fun onDestroy() {
        dictation.destroy()
        voice.stop()
        images.clear()
        link?.close()
        loader.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
