package com.galaxyssi.chat

import android.app.Dialog
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

private const val CONVERSATION_HUB_ROW_END_INSET_DP = 14
private const val CONVERSATION_HUB_PAGE_SIZE = 24

internal fun MainActivity.showAgentSessionsPage(showArchived: Boolean = false) {
    if (restoreHiddenConversationHub?.invoke() == true) return
    showConversationHub(ConversationHubTab.CONVERSATIONS, showArchived)
}

internal fun MainActivity.showConversationHub(
    initialTab: ConversationHubTab = ConversationHubTab.CONVERSATIONS,
    showArchived: Boolean = false,
    afterFirstFramePresented: (() -> Unit)? = null,
    restoredNavigation: ConversationHubNavigationState? = null
) {
    suspendedConversationHub = null
    agentSessionsDialog?.dismiss()
    val dialog = Dialog(this)
    agentSessionsDialog = dialog
    var selectedTab = initialTab
    var archivedMode = showArchived
    var conversations: List<AgentConversation>? = null
    var agentConversationItems: List<ConversationHubItem>? = null
    var conversationPageCursor: AgentConversationPageCursor? = null
    var conversationHasMore = true
    var conversationPageLoading = false
    var conversationPageGeneration = 0
    var loadedConversationStatus: AgentConversationStatus? = null
    var archivedConversationCount = 0
    var contacts: List<Contact>? = null
    var contactConversationSummaries: List<ConversationHubContactSummary>? = null
    val returnState = ConversationHubReturnState()
    var ignoreBackEventsThrough = 0L
    val contentGeneration = navigationContentGate.begin()
    val previousHostStatusBarColor = window.statusBarColor
    val previousHostSystemUiVisibility = window.decorView.systemUiVisibility
    val previousHostStatusBarContrast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isStatusBarContrastEnforced
    } else {
        null
    }
    lateinit var renderBody: () -> Unit
    var reader: Dialog? = null
    val messageSearch = ConversationMessageSearch(applicationContext) {
        if (dialog.isShowing && reader == null && !runtimePlaintextCleared) renderBody()
    }
    var loadConversationPage: (Boolean) -> Unit = {}
    var captureConversationScroll: () -> Unit = {}
    var restoreConversationScrollOnNextRender = restoredNavigation?.anchor != null
    var restoreContactScrollOnNextRender = restoredNavigation?.tab == ConversationHubTab.CONTACTS
    var windowRefresh: (() -> Unit)? = null
    var windowRefreshPending = false
    val handleBack = {
        when (ConversationHubBackPolicy.action(selectedTab, archivedMode)) {
            ConversationHubBackAction.SHOW_CONVERSATIONS -> {
                val canReuseActivePage = conversations != null &&
                    loadedConversationStatus == AgentConversationStatus.ACTIVE
                selectedTab = ConversationHubTab.CONVERSATIONS
                archivedMode = false
                if (canReuseActivePage) {
                    restoreConversationScrollOnNextRender = true
                    renderBody()
                } else {
                    loadConversationPage(true)
                }
            }
            ConversationHubBackAction.DISMISS -> dialog.dismiss()
        }
    }

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(getColorCompat(R.color.page_bg))
        setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
    }
    var firstFrameView: View? = null
    var firstFrameListener: ViewTreeObserver.OnDrawListener? = null
    val searchInput = EditText(this).apply {
        setTag(R.id.skydiveRole, "search")
        hint = getString(R.string.conversation_hub_search_hint)
        setSingleLine(true)
        textSize = 14f
        setTextColor(getColorCompat(R.color.text_primary))
        setHintTextColor(getColorCompat(R.color.text_secondary))
        setPadding(dp(8), 0, 0, 0)
        background = null
    }
    val searchShell = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), 0, dp(10), 0)
        background = hubShape(Color.parseColor("#F1F2F4"), 8f)
        visibility = View.GONE
    }
    searchShell.addView(ImageView(this).apply {
        setImageResource(R.drawable.ic_hub_search)
        imageTintList = ColorStateList.valueOf(getColorCompat(R.color.text_secondary))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }, LinearLayout.LayoutParams(dp(20), dp(20)))
    searchShell.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    val closeSearch = {
        if (searchShell.visibility == View.VISIBLE) {
            searchShell.visibility = View.GONE
            searchInput.text?.clear()
            searchInput.clearFocus()
            getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
    }
    val header = conversationHubHeader(
        onBack = {
            closeSearch()
            handleBack()
        },
        onSearch = {
            val opening = searchShell.visibility != View.VISIBLE
            if (opening) {
                searchShell.visibility = View.VISIBLE
                searchInput.post {
                    searchInput.requestFocus()
                    getSystemService(InputMethodManager::class.java)
                        .showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
                }
            } else {
                closeSearch()
            }
        },
        onContacts = {
            captureConversationScroll()
            closeSearch()
            selectedTab = ConversationHubTab.CONTACTS
            archivedMode = false
            renderBody()
        },
        onNewConversation = {
            if (dialog.isShowing && !initialAgentHydrationPending && !conversationWindow.openingWindow) {
                dialog.dismiss()
                createAgentConversation()
            }
        }
    )
    root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)))
    root.addView(searchShell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
        marginStart = dp(12)
        marginEnd = dp(12)
        topMargin = dp(10)
        bottomMargin = dp(5)
    })

    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), 0, dp(16), dp(24))
    }
    val contactScroll = ScrollView(this).apply {
        isFillViewport = true
        clipToPadding = false
        addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val conversationAdapter = ConversationHubListAdapter { row ->
        when (row) {
            is ConversationHubRow.Message -> conversationHubListRow(title = row.hit.ownerTitle,
                subtitle = if (row.hit.filename) getString(R.string.chat_search_attachment, row.hit.snippet) else row.hit.snippet,
                trailing = listTime(row.hit.time), iconRes = R.drawable.ic_hub_search, detailLines = 2, onClick = {
                    captureConversationScroll()
                    getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(searchInput.windowToken, 0)
                    reader = messageHistoryReader(row.hit, searchInput.text.toString().trim()) {
                        reader = null
                        if (dialog.isShowing && !runtimePlaintextCleared) {
                            restoreConversationScrollOnNextRender = true; renderBody()
                        }
                    }
                })
            ConversationHubRow.MoreMessages -> conversationHubListRow(getString(R.string.chat_search_more),
                iconRes = R.drawable.ic_chevron_down, onClick = messageSearch::next)
            is ConversationHubRow.Conversation -> conversationHubConversationRow(
                item = row.item,
                conversations = conversations.orEmpty(),
                onItemsChanged = {
                    dialog.dismiss()
                    showConversationHub(ConversationHubTab.CONVERSATIONS, archivedMode)
                },
                onRenamed = { name ->
                    captureConversationScroll()
                    restoreConversationScrollOnNextRender = true
                    if (row.item.kind == ConversationHubItemKind.AGENT) {
                        conversations = conversations?.map { if (it.id == row.item.id) it.copy(title = name) else it }
                        val title = conversations?.firstOrNull { it.id == row.item.id }?.let { agentConversationDisplayTitle(it) } ?: name
                        agentConversationItems = agentConversationItems?.map { if (it.id == row.item.id) it.copy(title = title) else it }
                    } else {
                        contacts = contacts?.map { if (it.id == row.item.id) it.copy(name = name) else it }
                        val title = contacts?.firstOrNull { it.id == row.item.id }?.let { displayContactName(it) } ?: name
                        contactConversationSummaries = contactConversationSummaries?.map { if (it.contactId == row.item.id) it.copy(title = title) else it }
                    }
                    renderBody()
                },
                onOpenAgent = {
                    captureConversationScroll()
                    closeSearch()
                    returnState.markHiddenFor(ConversationHubItemKind.AGENT)
                    dialog.hide()
                },
                onOpenContact = { contactId ->
                    captureConversationScroll()
                    closeSearch()
                    contactConversationSummaries = ConversationHubModels.clearContactUnread(
                        contactConversationSummaries.orEmpty(),
                        contactId
                    )
                    returnState.markHiddenFor(ConversationHubItemKind.CONTACT)
                    dialog.hide()
                    showChatPage(contactById(contactId))
                }
            )
            is ConversationHubRow.Action -> conversationHubActionRow(
                title = row.title,
                subtitle = row.subtitle,
                iconRes = row.iconRes,
                trailing = row.trailing,
                iconTint = row.iconTint,
                iconBackground = row.iconBackground
            ) {
                val nextArchivedMode = row.action == ConversationHubAction.SHOW_ARCHIVED
                if (archivedMode != nextArchivedMode) {
                    archivedMode = nextArchivedMode
                    messageSearch.reset(searchInput.text.toString(), archivedMode)
                    loadConversationPage(true)
                } else {
                    renderBody()
                }
            }
            is ConversationHubRow.Empty -> conversationHubEmptyRow(row.message)
        }
    }
    val linearLayoutManager = LinearLayoutManager(this)
    var savedConversationScrollAnchor: ConversationHubScrollAnchor? = restoredNavigation?.anchor
    val conversationList = RecyclerView(this).apply {
        layoutManager = linearLayoutManager
        adapter = conversationAdapter
        itemAnimator = null
        setHasFixedSize(false)
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0 || selectedTab != ConversationHubTab.CONVERSATIONS) return
                if (linearLayoutManager.findLastVisibleItemPosition() >= conversationAdapter.itemCount - 8) {
                    loadConversationPage(false)
                }
            }
        })
    }
    captureConversationScroll = {
        if (conversationList.visibility == View.VISIBLE && conversationAdapter.itemCount > 0) {
            val firstPosition = linearLayoutManager.findFirstVisibleItemPosition()
            val firstRow = conversationAdapter.currentList.getOrNull(firstPosition)
            val firstView = linearLayoutManager.findViewByPosition(firstPosition)
            if (firstRow != null && firstRow !is ConversationHubRow.Empty && firstView != null) {
                savedConversationScrollAnchor = ConversationHubScrollAnchor(
                    stableRowId = firstRow.stableId,
                    topOffset = firstView.top - conversationList.paddingTop,
                    position = firstPosition
                )
            }
        }
    }
    val contentHost = FrameLayout(this).apply {
        addView(
            conversationList,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        addView(
            contactScroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }
    root.addView(contentHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

    renderBody = {
        when (selectedTab) {
            ConversationHubTab.CONVERSATIONS -> {
                conversationList.visibility = View.VISIBLE
                contactScroll.visibility = View.GONE
                val snapshot = conversations
                val agentItems = agentConversationItems
                val contactSnapshot = contactConversationSummaries
                val ready = contactSnapshot != null && snapshot != null
                val query = searchInput.text.toString().trim()
                val safeAgentItems = if (query.isEmpty()) agentItems.orEmpty() else {
                    val ordinary = snapshot.orEmpty().filter(LocalMessageSearch::ordinary).mapTo(hashSetOf()) { it.id }
                    agentItems.orEmpty().filter { it.id in ordinary }
                }
                val homeRows = if (!ready) {
                    listOf(ConversationHubRow.Empty(getString(R.string.navigation_content_loading)))
                } else {
                    conversationHubRows(
                        query = searchInput.text?.toString().orEmpty(),
                        archived = archivedMode,
                        agentItems = safeAgentItems,
                        contacts = contactSnapshot.orEmpty(),
                        archivedConversationCount = archivedConversationCount
                    )
                }
                val rows = if (!messageSearch.active || query.isEmpty()) homeRows else buildList {
                    addAll(homeRows.filterIsInstance<ConversationHubRow.Conversation>())
                    addAll(messageSearch.hits.map(ConversationHubRow::Message))
                    when {
                        messageSearch.busy -> add(ConversationHubRow.Empty(getString(R.string.chat_search_busy)))
                        messageSearch.failed -> add(ConversationHubRow.Empty(getString(R.string.chat_search_failed)))
                        messageSearch.more -> add(ConversationHubRow.MoreMessages)
                        isEmpty() -> add(ConversationHubRow.Empty(getString(R.string.agent_session_no_results)))
                    }
                    addAll(homeRows.filterIsInstance<ConversationHubRow.Action>())
                }
                val scrollAnchor = savedConversationScrollAnchor.takeIf {
                    restoreConversationScrollOnNextRender && ready
                }
                conversationAdapter.submitList(rows) {
                    if (
                        scrollAnchor != null &&
                        selectedTab == ConversationHubTab.CONVERSATIONS &&
                        dialog.isShowing
                    ) {
                        val anchorPosition = scrollAnchor.restoredPosition(conversationAdapter.currentList.map { it.stableId })
                        if (anchorPosition >= 0) {
                            linearLayoutManager.scrollToPositionWithOffset(
                                anchorPosition,
                                scrollAnchor.topOffset
                            )
                            restoreConversationScrollOnNextRender = false
                        }
                    }
                }
            }
            ConversationHubTab.CONTACTS -> {
                conversationList.visibility = View.GONE
                contactScroll.visibility = View.VISIBLE
                body.removeAllViews()
                contacts?.let { snapshot ->
                    renderConversationHubContacts(
                        body,
                        searchInput.text?.toString().orEmpty(),
                        dialog,
                        snapshot
                    )
                    if (restoreContactScrollOnNextRender) {
                        restoreContactScrollOnNextRender = false
                        contactScroll.post { contactScroll.scrollTo(0, restoredNavigation?.contactScrollY ?: 0) }
                    }
                } ?: body.addView(conversationHubEmptyRow(getString(R.string.navigation_content_loading)))
            }
        }
    }
    val contactsChangedListener: (List<Contact>) -> Unit = { latest ->
        if (dialog.isShowing) {
            contacts = latest
            val contactsById = latest.associateBy(Contact::id)
            contactConversationSummaries = summaries.mapNotNull { (contactId, summary) ->
                if (summary.lastAt <= 0L) return@mapNotNull null
                val rawContact = AppStore.contactById(this, contactId)
                if (!ConversationHubContactHistoryPolicy.includes(rawContact)) {
                    return@mapNotNull null
                }
                val contact = contactsById[contactId] ?: contactById(contactId)
                ConversationHubContactSummary(
                    contactId = contactId,
                    title = displayContactName(contact),
                    lastMessage = summary.lastMessage,
                    updatedAt = summary.lastAt,
                    pinned = ContactConversationPreferences.isPinned(this, contactId),
                    unreadCount = summary.unreadCount,
                    archived = DesktopPairingLifecycle.isHistoryOnly(rawContact)
                )
            }
            renderBody()
        }
    }
    searchInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            messageSearch.reset(if (selectedTab == ConversationHubTab.CONVERSATIONS) s?.toString().orEmpty() else "", archivedMode)
            renderBody()
            if (!s.isNullOrBlank() && selectedTab == ConversationHubTab.CONVERSATIONS) {
                loadConversationPage(false)
            }
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })
    val runAfterFirstFrame: (() -> Unit) -> Unit = { callback ->
        val previousFrameView = firstFrameView
        val previousFrameListener = firstFrameListener
        if (previousFrameView != null && previousFrameListener != null && previousFrameView.viewTreeObserver.isAlive) {
            previousFrameView.viewTreeObserver.removeOnDrawListener(previousFrameListener)
        }
        val frameView = dialog.window?.decorView ?: root
        val listener = object : ViewTreeObserver.OnDrawListener {
            private var dispatched = false

            override fun onDraw() {
                if (dispatched) return
                dispatched = true
                frameView.postOnAnimation {
                    if (frameView.viewTreeObserver.isAlive) {
                        frameView.viewTreeObserver.removeOnDrawListener(this)
                    }
                    firstFrameView = null
                    firstFrameListener = null
                    if (dialog.isShowing) callback()
                }
            }
        }
        firstFrameView = frameView
        firstFrameListener = listener
        frameView.viewTreeObserver.addOnDrawListener(listener)
        frameView.invalidate()
    }
    lateinit var restoreAction: () -> Boolean
    restoreAction = restore@{
        if (agentSessionsDialog !== dialog) return@restore false
        val hiddenDestination = returnState.consumeHiddenDestination() ?: return@restore false
        ignoreBackEventsThrough = SystemClock.uptimeMillis()
        restoreConversationScrollOnNextRender = true
        dialog.show()
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            applyConversationHubSystemBars(this)
        }
        applyConversationHubHostStatusBar()
        renderBody()
        windowRefresh?.invoke()
        if (hiddenDestination == ConversationHubItemKind.CONTACT) {
            runAfterFirstFrame {
                showAgentHomeFromChat(preserveNavigationContent = true)
            }
        }
        true
    }
    restoreHiddenConversationHub = restoreAction
    val captureNavigation: () -> ConversationHubNavigationState = {
        if (dialog.isShowing && !restoreConversationScrollOnNextRender) captureConversationScroll()
        ConversationHubNavigationState(selectedTab, archivedMode, dialog.isShowing,
            returnState.hiddenDestination, savedConversationScrollAnchor,
            conversations?.size ?: restoredNavigation?.loadedAgentCount ?: 0, contactScroll.scrollY)
    }
    captureConversationHubNavigation = captureNavigation
    dialog.setContentView(root)
    dialog.setOnKeyListener { _, keyCode, event ->
        if (keyCode != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
        if (event.eventTime <= ignoreBackEventsThrough) return@setOnKeyListener true
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            closeSearch()
            handleBack()
        }
        true
    }
    var windowRefreshCount = restoredNavigation?.loadedAgentCount ?: 0
    dialog.setOnDismissListener {
        messageSearch.close()
        reader?.dismiss()
        if (conversationWindow.refreshList === windowRefresh) conversationWindow.refreshList = null
        val frameView = firstFrameView
        val frameListener = firstFrameListener
        if (frameView != null && frameListener != null && frameView.viewTreeObserver.isAlive) {
            frameView.viewTreeObserver.removeOnDrawListener(frameListener)
        }
        firstFrameView = null
        firstFrameListener = null
        returnState.clear()
        conversationAdapter.submitList(emptyList())
        conversationList.recycledViewPool.clear()
        if (agentSessionsDialog === dialog) agentSessionsDialog = null
        if (restoreHiddenConversationHub === restoreAction) restoreHiddenConversationHub = null
        if (captureConversationHubNavigation === captureNavigation) captureConversationHubNavigation = null
        if (conversationHubContactsChangedListener === contactsChangedListener) {
            conversationHubContactsChangedListener = null
        }
        navigationContentGate.invalidateIfCurrent(contentGeneration)
        window.statusBarColor = previousHostStatusBarColor
        window.decorView.systemUiVisibility = previousHostSystemUiVisibility
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && previousHostStatusBarContrast != null) {
            window.isStatusBarContrastEnforced = previousHostStatusBarContrast
        }
    }
    dialog.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(getColorCompat(R.color.page_bg)))
        setWindowAnimations(0)
        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    dialog.show()
    dialog.window?.apply {
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        applyConversationHubSystemBars(this)
    }
    applyConversationHubHostStatusBar()
    renderBody()
    afterFirstFramePresented?.let(runAfterFirstFrame)
    conversationHubContactsChangedListener = contactsChangedListener
    loadConversationPage = loadPage@{ reset ->
        if (!dialog.isShowing || !navigationContentGate.isCurrent(contentGeneration)) return@loadPage
        if (!reset && (conversationPageLoading || !conversationHasMore)) return@loadPage
        val retainedCount = windowRefreshCount
        windowRefreshCount = 0
        if (reset) {
            conversationPageGeneration += 1
            conversationPageCursor = null
            conversationHasMore = true
            conversationPageLoading = false
            loadedConversationStatus = null
            if (retainedCount == 0) {
                conversations = null
                agentConversationItems = null
                renderBody()
            }
        }
        val generation = conversationPageGeneration
        val requestedCursor = conversationPageCursor
        val requestedStatus = if (archivedMode) {
            AgentConversationStatus.ARCHIVED
        } else {
            AgentConversationStatus.ACTIVE
        }
        conversationPageLoading = true
        val requestStartedAt = SystemClock.elapsedRealtime()
        navigationContentExecutor.execute {
            val queryStartedAt = SystemClock.elapsedRealtime()
            val page = runCatching {
                var refreshed = agentTranscriptStore.conversationPage(
                    status = requestedStatus,
                    cursor = requestedCursor,
                    pageSize = CONVERSATION_HUB_PAGE_SIZE
                )
                val items = refreshed.items.toMutableList()
                while (refreshed.hasMore && items.size < retainedCount) {
                    refreshed = agentTranscriptStore.conversationPage(requestedStatus, refreshed.nextCursor, CONVERSATION_HUB_PAGE_SIZE)
                    items.addAll(refreshed.items)
                }
                refreshed.copy(items = items)
            }.getOrElse { AgentConversationPage(emptyList(), null, false) }
            val queryElapsedMillis = SystemClock.elapsedRealtime() - queryStartedAt
            val workspaceSnapshot = runCatching { EncryptedAgentWorkspaceStore(applicationContext).list() }
                .getOrDefault(emptyList())
            val pageItems = toConversationHubItems(page.items, workspaceSnapshot)
            val archivedCountSnapshot = if (reset) {
                runCatching {
                    agentTranscriptStore.conversationCount(AgentConversationStatus.ARCHIVED)
                }.getOrDefault(0)
            } else {
                null
            }
            handler.post {
                if (
                    !dialog.isShowing ||
                    !navigationContentGate.isCurrent(contentGeneration) ||
                    generation != conversationPageGeneration ||
                    requestedStatus != if (archivedMode) {
                        AgentConversationStatus.ARCHIVED
                    } else {
                        AgentConversationStatus.ACTIVE
                    }
                ) return@post
                val merged = if (requestedCursor == null) {
                    page.items
                } else {
                    (conversations.orEmpty() + page.items).distinctBy(AgentConversation::id)
                }
                conversations = merged
                agentConversationItems = if (requestedCursor == null) pageItems
                    else (agentConversationItems.orEmpty() + pageItems).distinctBy(ConversationHubItem::id)
                loadedConversationStatus = requestedStatus
                conversationPageCursor = page.nextCursor
                conversationHasMore = page.hasMore
                conversationPageLoading = false
                archivedCountSnapshot?.let { archivedConversationCount = it }
                renderBody()
                Log.i(
                    "GalaxySSIConversationHub",
                    "agent_page query_ms=$queryElapsedMillis " +
                        "total_ms=${SystemClock.elapsedRealtime() - requestStartedAt} " +
                        "page=${page.items.size} loaded=${merged.size} has_more=${page.hasMore}"
                )
                if (!searchInput.text.isNullOrBlank() && conversationHasMore) {
                    loadConversationPage(false)
                }
                if (windowRefreshPending && !conversationPageLoading) {
                    windowRefreshPending = false
                    windowRefresh?.invoke()
                }
            }
        }
    }
    windowRefresh = {
        if (dialog.isShowing && conversationPageLoading) windowRefreshPending = true
        if (dialog.isShowing && !conversationPageLoading) {
            captureConversationScroll()
            restoreConversationScrollOnNextRender = true
            windowRefreshCount = conversations.orEmpty().size.coerceAtLeast(CONVERSATION_HUB_PAGE_SIZE)
            loadConversationPage(true)
        }
    }
    conversationWindow.refreshList = windowRefresh
    loadConversationPage(true)
    navigationContentExecutor.execute {
        val loadStartedAt = System.currentTimeMillis()
        val contactSnapshot = runCatching(::buildDirectoryContacts).getOrDefault(emptyList())
        val contactsById = contactSnapshot.associateBy(Contact::id)
        val chatSummarySnapshot = runCatching {
            ChatHistoryStore.pruneInternalTransportMessages(this)
            ChatHistoryStore.contactSummaries(this).mapNotNull { summary ->
                val rawContact = AppStore.contactById(this, summary.contactId)
                if (!ConversationHubContactHistoryPolicy.includes(rawContact)) {
                    return@mapNotNull null
                }
                val message = storedChatMessage(summary.contactId, summary.lastMessage) ?: return@mapNotNull null
                val contact = contactsById[summary.contactId] ?: contactById(summary.contactId)
                val preview = conversationHubMessagePreview(message)
                ConversationHubContactSummary(
                    contactId = summary.contactId,
                    title = displayContactName(contact),
                    lastMessage = preview,
                    updatedAt = message.timestamp,
                    pinned = ContactConversationPreferences.isPinned(this, summary.contactId),
                    unreadCount = summary.unreadCount,
                    archived = DesktopPairingLifecycle.isHistoryOnly(rawContact)
                )
            }
        }.getOrDefault(emptyList())
        handler.post {
            if (dialog.isShowing && navigationContentGate.isCurrent(contentGeneration)) {
                contacts = contactSnapshot
                contactConversationSummaries = chatSummarySnapshot
                renderBody()
                Log.i(
                    "GalaxySSIConversationHub",
                    "loaded total_ms=${System.currentTimeMillis() - loadStartedAt} " +
                        "agents=${conversations?.size ?: 0} contacts=${chatSummarySnapshot.size}"
                )
            }
        }
        val backfillStartedAt = System.currentTimeMillis()
        val backfilled = runCatching {
            agentTranscriptStore.backfillLatestMessagePreviews()
        }.getOrDefault(0)
        if (backfilled > 0) {
            handler.post {
                if (dialog.isShowing && navigationContentGate.isCurrent(contentGeneration)) {
                    loadConversationPage(true)
                }
            }
            Log.i(
                "GalaxySSIConversationHub",
                "preview_backfill total_ms=${System.currentTimeMillis() - backfillStartedAt} " +
                    "conversations=$backfilled"
            )
        }
    }
}

private fun MainActivity.toConversationHubItems(
    conversations: List<AgentConversation>,
    workspaces: List<AgentWorkspace>
): List<ConversationHubItem> =
    conversations.map { conversation ->
        val latest = runCatching { agentTranscriptStore.previewEntry(conversation.latestMessageEntryId) }.getOrNull()
        val workspace = ConversationHubAgentStatusPolicy.workspace(conversation.id, latest, workspaces)
        val team = CollaborationCurrentStateStore.latest(conversation.id)
        val unreadCount = AgentReplyUnreadStore.count(this, conversation.id)
        val state = ConversationHubAgentStatusPolicy.resolve(workspace, latest,
            unreadCount > 0, team, team?.let(CollaborationCurrentStateStore::status))
        val progress = workspace?.eventJournal?.lastOrNull { it.kind == AgentTaskEventKinds.PROGRESS }
            ?.message?.takeIf { state == ConversationHubAgentStatus.RUNNING || state == ConversationHubAgentStatus.WAITING_RESPONSE }
            ?.let(::localizedAgentProcessText)?.replace(Regex("\\s+"), " ")?.take(160).orEmpty()
        val subtitle = if (state == ConversationHubAgentStatus.READ || state == ConversationHubAgentStatus.COMPLETE_UNREAD) {
            conversation.latestMessagePreview
        } else progress.ifBlank { getString(state.labelRes()) }
        ConversationHubItem(
            id = conversation.id,
            kind = ConversationHubItemKind.AGENT,
            title = agentConversationDisplayTitle(conversation),
            subtitle = subtitle,
            updatedAt = ConversationHubModels.messageActivityAt(conversation),
            pinned = conversation.pinned,
            archived = conversation.status == AgentConversationStatus.ARCHIVED,
            searchableMetadata = conversation.selectedModelOrAgent,
            unreadCount = unreadCount,
            agentStatus = state
        )
    }

private fun MainActivity.applyConversationHubHostStatusBar() {
    val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    window.statusBarColor = getColorCompat(R.color.page_bg)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isStatusBarContrastEnforced = false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val lightStatusBar = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        window.decorView.systemUiVisibility = if (nightMode) {
            window.decorView.systemUiVisibility and lightStatusBar.inv()
        } else {
            window.decorView.systemUiVisibility or lightStatusBar
        }
    }
}

private fun MainActivity.applyConversationHubSystemBars(targetWindow: Window) {
    val pageColor = getColorCompat(R.color.page_bg)
    val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    targetWindow.apply {
        addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        clearFlags(
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setDecorFitsSystemWindows(false)
        }
        statusBarColor = pageColor
        navigationBarColor = Color.TRANSPARENT
        decorView.setBackgroundColor(pageColor)
        decorView.elevation = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            navigationBarDividerColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            isStatusBarContrastEnforced = false
            isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            if (!nightMode) {
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
            if (!nightMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            decorView.systemUiVisibility = flags
        }
    }
}
private fun MainActivity.conversationHubHeader(
    onBack: () -> Unit,
    onSearch: () -> Unit,
    onContacts: () -> Unit,
    onNewConversation: () -> Unit
): View = FrameLayout(this).apply {
    addView(ImageButton(this@conversationHubHeader).apply {
        setImageResource(R.drawable.ic_navigation_back)
        contentDescription = getString(R.string.conversation_hub_close)
        setBackgroundColor(Color.TRANSPARENT)
        scaleType = ImageView.ScaleType.CENTER
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener { onBack() }
    }, FrameLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
    addView(TextView(this@conversationHubHeader).apply {
        text = getString(R.string.agent_sessions_title)
        textSize = 18f
        gravity = Gravity.CENTER
        setTextColor(getColorCompat(R.color.text_primary))
        setTypeface(typeface, Typeface.BOLD)
    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
    addView(LinearLayout(this@conversationHubHeader).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(conversationHubHeaderAction(
            R.drawable.ic_hub_search,
            getString(R.string.conversation_hub_search_hint),
            onSearch
        ))
        addView(conversationHubHeaderAction(
            R.drawable.ic_hub_contacts_compact,
            getString(R.string.conversation_hub_tab_contacts),
            onContacts
        ))
        addView(conversationHubHeaderAction(
            R.drawable.ic_hub_compose,
            getString(R.string.agent_session_new),
            onNewConversation
        ))
    }, FrameLayout.LayoutParams(dp(138), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
        marginEnd = dp(2)
    })
}

private fun MainActivity.conversationHubHeaderAction(
    iconRes: Int,
    description: String,
    onClick: () -> Unit
): View = ImageButton(this).apply {
    setImageResource(iconRes)
    if (iconRes == R.drawable.ic_hub_search) setTag(R.id.skydiveRole, "open_search")
    imageTintList = ColorStateList.valueOf(getColorCompat(R.color.text_primary))
    contentDescription = description
    setBackgroundColor(Color.TRANSPARENT)
    setPadding(dp(12), dp(12), dp(12), dp(12))
    setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(dp(46), dp(48))
}

private fun MainActivity.conversationHubRows(
    query: String,
    archived: Boolean,
    agentItems: List<ConversationHubItem>,
    contacts: List<ConversationHubContactSummary>,
    archivedConversationCount: Int
): List<ConversationHubRow> = buildList {
    if (archived) {
        add(ConversationHubRow.Action(
            stableId = "action:active",
            title = getString(R.string.conversation_hub_back_to_conversations),
            subtitle = getString(R.string.conversation_hub_archived_subtitle),
            iconRes = R.drawable.ic_hub_archive,
            trailing = "",
            iconTint = Color.parseColor("#3478F6"),
            iconBackground = Color.parseColor("#EEF4FF"),
            action = ConversationHubAction.SHOW_ACTIVE
        ))
    }

    val sections = ConversationHubModels.unifiedConversations(agentItems, contacts, query, archived)
    val items = sections.pinned + sections.recent
    if (items.isEmpty()) {
        add(ConversationHubRow.Empty(getString(R.string.agent_session_no_results)))
    } else {
        addAll(items.map(ConversationHubRow::Conversation))
    }
    if (!archived) {
        add(ConversationHubRow.Action(
            stableId = "action:archived",
            title = getString(R.string.agent_session_archived),
            subtitle = "",
            iconRes = R.drawable.ic_hub_archive,
            trailing = (archivedConversationCount + contacts.count { it.archived }).takeIf { it > 0 }?.toString().orEmpty(),
            iconTint = getColorCompat(R.color.text_secondary),
            iconBackground = Color.TRANSPARENT,
            action = ConversationHubAction.SHOW_ARCHIVED
        ))
    }
}

private fun MainActivity.conversationHubMessagePreview(message: ChatMessage): String {
    val preview = ConversationHubPreviewPolicy.classify(
        content = message.voiceTranscript.ifBlank { message.content },
        attachments = message.attachments
    )
    return when (preview.kind) {
        ConversationHubPreviewKind.TEXT -> preview.text
        ConversationHubPreviewKind.VOICE -> getString(
            R.string.conversation_hub_preview_voice,
            preview.durationSeconds
        )
        ConversationHubPreviewKind.IMAGE -> getString(R.string.conversation_hub_preview_image)
        ConversationHubPreviewKind.FILE -> when {
            preview.name.isNotBlank() && preview.sizeBytes > 0L -> getString(
                R.string.conversation_hub_preview_file_named_size,
                preview.name,
                formatBytes(preview.sizeBytes)
            )
            preview.name.isNotBlank() -> getString(R.string.conversation_hub_preview_file_named, preview.name)
            else -> getString(R.string.conversation_hub_preview_file)
        }
    }
}

private fun MainActivity.conversationHubConversationRow(
    item: ConversationHubItem,
    conversations: List<AgentConversation>,
    onItemsChanged: () -> Unit,
    onRenamed: (String) -> Unit,
    onOpenAgent: () -> Unit,
    onOpenContact: (String) -> Unit
): View {
    val contact = item.takeIf { it.kind == ConversationHubItemKind.CONTACT }
        ?.let { contactById(it.id) }
    return conversationHubListRow(
        title = item.title,
        subtitle = item.subtitle,
        trailing = item.updatedAt.takeIf { it > 0L }?.let(::listTime).orEmpty(),
        iconRes = if (contact != null) {
            contactAvatarRes(contact)
        } else {
            R.drawable.ic_agent_history
        },
        contact = contact,
        tintIcon = item.kind != ConversationHubItemKind.CONTACT,
        unreadCount = item.unreadCount,
        agentStatus = item.agentStatus,
        voiceChat = item.id.takeIf { item.kind == ConversationHubItemKind.AGENT },
        onClick = {
            if (item.kind == ConversationHubItemKind.CONTACT) {
                onOpenContact(item.id)
                return@conversationHubListRow
            }
            val conversation = conversations.firstOrNull { it.id == item.id } ?: return@conversationHubListRow
            val destination = agentTranscriptStore.resolveMergedConversationId(conversation.id) ?: conversation.id
            if (destination == conversation.id && conversation.status == AgentConversationStatus.ARCHIVED) {
                agentTranscriptStore.restoreConversation(conversation.id)
            }
            conversationWindow.beforeSelection()
            if (!agentTranscriptStore.switchConversation(destination)) return@conversationHubListRow
            conversationWindow.selected(destination)
            onOpenAgent()
            resetAgentTranscriptRendering(destination)
            refreshAgentConversationHeader()
            refreshAgentTranscriptWindow()
        },
        onLongClick = { anchor ->
            showConversationHubConversationActions(anchor, item, conversations, onItemsChanged, onRenamed)
            true
        }
    ).apply {
        val available = item.kind == ConversationHubItemKind.AGENT &&
            conversations.any { it.id == item.id && it.status == AgentConversationStatus.ACTIVE && !it.privateMode && !it.trackingPaused }
        setTag(R.id.skydiveRole, if (available) "open_chat" else "private")
    }
}

private fun MainActivity.renderConversationHubContacts(
    body: LinearLayout,
    query: String,
    dialog: Dialog,
    contactsSnapshot: List<Contact>
) {
    body.addView(conversationHubActionRow(
        getString(R.string.new_friends),
        getString(R.string.conversation_hub_new_friends_subtitle),
        R.drawable.ic_hub_new_friends,
        unreadCount = AppStore.unreadFriendRequestCount(this),
        iconTint = Color.parseColor("#08A66C"),
        iconBackground = Color.parseColor("#EAF8F2")
    ) {
        dialog.dismiss()
        showFriendRequestsDialog()
    })
    body.addView(conversationHubActionRow(
        getString(R.string.conversation_hub_tab_groups),
        getString(R.string.conversation_hub_groups_subtitle),
        R.drawable.ic_hub_groups,
        iconTint = Color.parseColor("#8A4DF0"),
        iconBackground = Color.parseColor("#F4EDFF")
    ) {
        dialog.dismiss()
        showGroupFeaturePage()
    })
    body.addView(conversationHubActionRow(
        getString(R.string.conversation_hub_add_cloud_model),
        getString(R.string.add_cloud_model_subtitle),
        R.drawable.ic_hub_cloud_model,
        iconTint = Color.parseColor("#536DFE"),
        iconBackground = Color.parseColor("#EEF1FF")
    ) {
        dialog.dismiss()
        showCloudProviderPage(returnToContacts = true)
    })
    body.addView(conversationHubActionRow(
        getString(R.string.conversation_hub_add_smart_device),
        getString(R.string.conversation_hub_add_smart_device_subtitle),
        R.drawable.ic_device_node,
        iconTint = Color.parseColor("#E68A2E"),
        iconBackground = Color.parseColor("#FFF4E8")
    ) {
        dialog.dismiss()
        showDeviceFeaturePage(returnToContacts = true)
    })
    body.addView(conversationHubActionRow(
        getString(R.string.conversation_hub_scan_add),
        getString(R.string.conversation_hub_scan_add_subtitle),
        R.drawable.ic_hub_scan,
        iconTint = Color.parseColor("#12A8C4"),
        iconBackground = Color.parseColor("#EAF9FC")
    ) {
        dialog.dismiss()
        scanMode = "contact"
        startSecurityScan()
    })

    val contacts = ConversationHubModels.contacts(contactsSnapshot, query)
    if (contacts.isEmpty()) {
        addConversationHubSection(body, getString(R.string.conversation_hub_contacts_section))
        body.addView(conversationHubEmptyRow(getString(R.string.conversation_hub_no_contacts)))
        return
    }
    contacts.groupBy { ConversationHubModels.contactSection(it.name) }.forEach { (section, members) ->
        addConversationHubSection(body, section)
        members.forEach { contact ->
            body.addView(conversationHubListRow(
                title = contact.name,
                iconRes = contactAvatarRes(contact),
                contact = contact,
                tintIcon = false,
                onClick = {
                    dialog.dismiss()
                    showContactDetail(contact)
                    setFeatureBackAction {
                        hideFeaturePage()
                        showConversationHub(ConversationHubTab.CONTACTS)
                    }
                },
                onLongClick = {
                    confirmDeleteContact(contact)
                    true
                }
            ))
        }
    }
}

private fun MainActivity.conversationHubActionRow(
    title: String,
    subtitle: String,
    iconRes: Int,
    trailing: String = "",
    unreadCount: Int = 0,
    iconTint: Int = getColorCompat(R.color.galaxyssi_green),
    iconBackground: Int = Color.parseColor("#ECF9F2"),
    onClick: () -> Unit
): View = conversationHubBaseRow(
    title = title,
    subtitle = subtitle,
    iconRes = iconRes,
    contact = null,
    tintIcon = true,
    trailing = trailing,
    unreadCount = unreadCount,
    iconTint = iconTint,
    iconBackground = iconBackground,
    showChevron = true,
    onClick = onClick,
    onLongClick = null
)

private fun MainActivity.conversationHubListRow(
    title: String,
    voiceChat: String? = null,
    subtitle: String = "",
    trailing: String = "",
    iconRes: Int,
    contact: Contact? = null,
    tintIcon: Boolean = true,
    unreadCount: Int = 0,
    detailLines: Int = 1,
    agentStatus: ConversationHubAgentStatus? = null,
    onClick: () -> Unit,
    onLongClick: ((View) -> Boolean)? = null
): View = conversationHubBaseRow(
    title = title,
    subtitle = subtitle,
    iconRes = iconRes,
    contact = contact,
    tintIcon = tintIcon,
    trailing = trailing,
    unreadCount = unreadCount,
    detailLines = detailLines,
    iconTint = getColorCompat(R.color.galaxyssi_green),
    iconBackground = Color.parseColor("#ECF9F2"),
    showChevron = false,
    agentStatus = agentStatus,
    voiceChat = voiceChat,
    onClick = onClick,
    onLongClick = onLongClick
)

private fun MainActivity.conversationHubBaseRow(
    title: String,
    voiceChat: String? = null,
    subtitle: String,
    iconRes: Int,
    contact: Contact?,
    tintIcon: Boolean,
    trailing: String,
    unreadCount: Int,
    iconTint: Int,
    iconBackground: Int,
    showChevron: Boolean,
    detailLines: Int = 1,
    agentStatus: ConversationHubAgentStatus? = null,
    onClick: () -> Unit,
    onLongClick: ((View) -> Boolean)?
): View = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    val contentRow = LinearLayout(this@conversationHubBaseRow).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(if (subtitle.isBlank()) 62 else 76)
        setPadding(dp(4), dp(8), dp(CONVERSATION_HUB_ROW_END_INSET_DP), dp(8))
        background = conversationHubSelectableBackground()
        addView(FrameLayout(this@conversationHubBaseRow).apply {
            background = hubShape(agentStatus?.let { Color.parseColor(it.backgroundColor()) }
                ?: if (tintIcon) iconBackground else Color.TRANSPARENT, 8f)
            val icon = if (agentStatus != null) ConversationHubStatusIcon(this@conversationHubBaseRow, agentStatus)
            else ImageView(this@conversationHubBaseRow).apply {
                if (contact != null) {
                    bindContactAvatar(this, contact)
                } else {
                    setImageResource(iconRes)
                    if (tintIcon) imageTintList = ColorStateList.valueOf(iconTint)
                }
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            addView(icon, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
        addView(LinearLayout(this@conversationHubBaseRow).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            val heading = TextView(this@conversationHubBaseRow).apply {
                text = title
                if (agentStatus == ConversationHubAgentStatus.COMPLETE_UNREAD) setTypeface(typeface, Typeface.BOLD)
                textSize = 16f
                setTextColor(getColorCompat(R.color.text_primary))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            if (voiceChat == null) addView(heading) else addView(LinearLayout(this@conversationHubBaseRow).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(heading, LinearLayout.LayoutParams(-2, -2, 1f))
                addView(ConversationCallBadge(this@conversationHubBaseRow, voiceChat))
            }, LinearLayout.LayoutParams(-2, -2))
            if (subtitle.isNotBlank()) addView(TextView(this@conversationHubBaseRow).apply {
                text = subtitle
                textSize = 13f
                setTextColor(getColorCompat(R.color.text_secondary))
                maxLines = detailLines
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(LinearLayout(this@conversationHubBaseRow).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (trailing.isNotBlank()) addView(TextView(this@conversationHubBaseRow).apply {
                text = trailing
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(getColorCompat(R.color.text_secondary))
                setPadding(dp(4), 0, 0, 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
            if (unreadCount > 0) addView(TextView(this@conversationHubBaseRow).apply {
                text = if (unreadCount > 99) "99+" else unreadCount.toString()
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                minWidth = dp(20)
                background = hubShape(getColorCompat(R.color.galaxyssi_blue), 10f)
                setPadding(dp(5), 0, dp(5), 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20)).apply {
                marginStart = dp(5)
            })
            if (showChevron) addView(ImageView(this@conversationHubBaseRow).apply {
                setImageResource(R.drawable.ic_arrow_right)
                imageTintList = ColorStateList.valueOf(getColorCompat(R.color.text_secondary))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, LinearLayout.LayoutParams(dp(24), dp(36)).apply { marginStart = dp(2) })
        })
        setOnClickListener { onClick() }
        onLongClick?.let { handler -> setOnLongClickListener { handler(it) } }
    }
    addView(contentRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    addView(View(this@conversationHubBaseRow).apply {
        setBackgroundColor(getColorCompat(R.color.separator))
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
        marginStart = dp(64)
        marginEnd = dp(CONVERSATION_HUB_ROW_END_INSET_DP)
    })
}

private fun MainActivity.conversationHubSelectableBackground() = TypedValue().let { value ->
    theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
    getDrawable(value.resourceId)
}

private fun MainActivity.conversationHubEmptyRow(label: String): View = TextView(this).apply {
    text = label
    textSize = 14f
    gravity = Gravity.CENTER
    setTextColor(getColorCompat(R.color.text_secondary))
    setPadding(dp(12), dp(28), dp(12), dp(28))
}

private fun MainActivity.addConversationHubSection(parent: LinearLayout, title: String) {
    parent.addView(TextView(this).apply {
        text = title
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(getColorCompat(R.color.text_secondary))
        setPadding(dp(2), dp(15), 0, dp(7))
    })
}

private fun MainActivity.hubShape(fill: Int, radiusDp: Float, stroke: Int? = null, strokeWidth: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dp(radiusDp.toInt()).toFloat()
        if (stroke != null && strokeWidth > 0) setStroke(dp(strokeWidth), stroke)
    }
