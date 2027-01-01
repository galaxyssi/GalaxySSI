package com.galaxyssi.chat

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.Dialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.Annotation
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.UpdateAppearance
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.zxing.BarcodeFormat
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.qrcode.QRCodeWriter
import com.rementia.openwakeword.lib.WakeWordEngine
import com.rementia.openwakeword.lib.model.DetectionMode
import com.rementia.openwakeword.lib.model.WakeWordModel
import com.galaxyssi.chat.GalaxySSIMqttClient.Listener
import com.galaxyssi.chat.ui.AgentComposerUiPolicy
import com.galaxyssi.chat.ui.AppleHoldToTalkController
import com.galaxyssi.chat.ui.VoiceWaveformView
import com.galaxyssi.chat.voice.TranscriptHypothesis
import com.galaxyssi.chat.voice.VoiceFailure
import com.galaxyssi.chat.voice.VoiceFeatureFlags
import com.galaxyssi.chat.voice.VoiceInteractionCommand
import com.galaxyssi.chat.voice.VoiceInteractionCoordinator
import com.galaxyssi.chat.voice.VoiceInteractionCoordinatorRegistry
import com.galaxyssi.chat.voice.VoiceInteractionEvent
import com.galaxyssi.chat.voice.VoiceInteractionPhase
import com.galaxyssi.chat.voice.VoiceRouteDecision
import com.galaxyssi.chat.voice.VoiceRouteKind
import com.galaxyssi.chat.voice.VoiceSessionConfig
import com.galaxyssi.chat.voice.VoiceTtsRequest
import com.galaxyssi.chat.voice.VoiceTtsRequestRegistry
import com.galaxyssi.chat.voice.audio.AdaptiveEndpointConfig
import com.galaxyssi.chat.voice.audio.AndroidPcmRecorder
import com.galaxyssi.chat.voice.audio.DirectPcmFramePacket
import com.galaxyssi.chat.voice.audio.EndpointReason
import com.galaxyssi.chat.voice.audio.PcmCaptureConfig
import com.galaxyssi.chat.voice.audio.PcmSnapshot
import com.galaxyssi.chat.voice.audio.PcmStopReason
import com.galaxyssi.chat.voice.audio.PcmWaveFileAdapter
import com.galaxyssi.chat.voice.audio.VadDecision
import com.galaxyssi.chat.voice.audio.VoiceAudioHub
import com.galaxyssi.chat.voice.audio.VoiceAudioHubListener
import com.galaxyssi.chat.voice.asr.AsrNetworkType
import com.galaxyssi.chat.voice.asr.AsrProviderSelector
import com.galaxyssi.chat.voice.asr.AsrSessionConfig
import com.galaxyssi.chat.voice.asr.VoiceRecognitionPreference
import com.galaxyssi.chat.voice.asr.online.CachingRealtimeAsrCredentialSource
import com.galaxyssi.chat.voice.asr.online.HttpRealtimeAsrCredentialSource
import com.galaxyssi.chat.voice.asr.online.OnlineAsrCompletion
import com.galaxyssi.chat.voice.asr.online.OnlineRealtimeAsrTurn
import com.galaxyssi.chat.voice.asr.online.RealtimeAsrPreconnector
import com.galaxyssi.chat.voice.asr.online.RealtimeAsrProvider
import com.galaxyssi.chat.voice.asr.online.RealtimeAsrTurnAction
import com.galaxyssi.chat.voice.asr.remote.RemoteWhisperNodeClient
import com.galaxyssi.chat.voice.asr.remote.RemoteWhisperNodeRegistry
import com.galaxyssi.chat.voice.asr.remote.RemoteWhisperRoutingPolicy
import com.galaxyssi.chat.voice.asr.remote.GalaxySSILinkRemoteWhisperTransport
import com.galaxyssi.chat.voice.asr.local.AbortReason
import com.galaxyssi.chat.voice.asr.local.AsrConfig as HighAccuracyAsrConfig
import com.galaxyssi.chat.voice.asr.local.AsrEvent as HighAccuracyAsrEvent
import com.galaxyssi.chat.voice.asr.local.AsrPerformanceMode
import com.galaxyssi.chat.voice.asr.local.DefaultWhisperDecodeScheduler
import com.galaxyssi.chat.voice.asr.local.HighAccuracyAsrResult
import com.galaxyssi.chat.voice.asr.local.AsrTranscriptCompletenessPolicy
import com.galaxyssi.chat.voice.asr.local.HighAccuracyLocalAsrController
import com.galaxyssi.chat.voice.asr.local.HighAccuracyLocalAsrTurn
import com.galaxyssi.chat.voice.asr.local.LiveWhisperTranscriptionSession
import com.galaxyssi.chat.voice.asr.local.LiveWhisperTranscriptUpdate
import com.galaxyssi.chat.voice.asr.local.NativeWhisperCode
import com.galaxyssi.chat.voice.asr.local.LargeTurboQnnModelAction
import com.galaxyssi.chat.voice.asr.local.LargeTurboQnnModelManager
import com.galaxyssi.chat.voice.asr.local.LargeTurboQnnModelStatus
import com.galaxyssi.chat.voice.asr.local.QnnAsrEligibility
import com.galaxyssi.chat.voice.asr.local.QnnModelDownloadNetworkPolicy
import com.galaxyssi.chat.voice.asr.local.QnnWhisperPackageManager
import com.galaxyssi.chat.voice.asr.local.QnnWhisperPackageStatus
import com.galaxyssi.chat.voice.asr.local.WhisperDecodeScheduler
import com.galaxyssi.chat.voice.asr.local.largeTurboQnnModelAction
import com.galaxyssi.chat.voice.benchmark.WhisperBenchmarkManager
import com.galaxyssi.chat.voice.benchmark.WhisperBenchmarkDeferredException
import com.galaxyssi.chat.voice.benchmark.WhisperBenchmarkProgress
import com.galaxyssi.chat.voice.benchmark.WhisperBenchmarkRecord
import com.galaxyssi.chat.voice.benchmark.WhisperBenchmarkStage
import com.galaxyssi.chat.voice.benchmark.WhisperProviderChoice
import com.galaxyssi.chat.voice.benchmark.WhisperUserVoiceMode
import com.galaxyssi.chat.voice.correction.AndroidVoiceExecutionRecordStore
import com.galaxyssi.chat.voice.correction.CorrectionDecision
import com.galaxyssi.chat.voice.correction.DefaultVoiceCommandRiskClassifier
import com.galaxyssi.chat.voice.correction.TranscriptDiff
import com.galaxyssi.chat.voice.correction.VoiceCommandRisk
import com.galaxyssi.chat.voice.correction.VoiceCorrectionContextRecord
import com.galaxyssi.chat.voice.correction.VoiceCorrectionJournal
import com.galaxyssi.chat.voice.correction.VoiceExecutionLedger
import com.galaxyssi.chat.voice.correction.VoiceEntityType
import com.galaxyssi.chat.voice.correction.VoiceSecondPassCoordinator
import com.galaxyssi.chat.voice.correction.VoiceSecondPassRequest
import com.galaxyssi.chat.voice.correction.VoiceSecondPassResult
import com.galaxyssi.chat.voice.correction.VoiceSecondPassTriggerPolicy
import com.galaxyssi.chat.voice.audio.VoiceAudioSession
import com.galaxyssi.chat.voice.audio.VoiceAudioSessionConfig
import com.galaxyssi.chat.voice.agent.VoiceAgentEvent
import com.galaxyssi.chat.voice.agent.VoiceAgentRunBridge
import com.galaxyssi.chat.voice.agent.VoiceAgentRunListener
import com.galaxyssi.chat.voice.agent.VoiceAgentRunSnapshot
import com.galaxyssi.chat.voice.agent.VoiceAgentRunState
import com.galaxyssi.chat.voice.agent.VoiceAgentRunUpdate
import com.galaxyssi.chat.voice.metrics.VoiceLatencyTelemetry
import com.galaxyssi.chat.voice.metrics.VoiceLatencyTraceContext
import com.galaxyssi.chat.voice.metrics.VoiceTraceEvents
import com.galaxyssi.chat.voice.model.WhisperExecutionMode
import com.galaxyssi.chat.voice.model.WhisperCertificationLevel
import com.galaxyssi.chat.voice.model.WhisperMemoryAdmissionPolicy
import com.galaxyssi.chat.voice.model.WhisperModelFamily
import com.galaxyssi.chat.voice.model.WhisperModelFallbackPolicy
import com.galaxyssi.chat.voice.reliability.AndroidVoiceReliabilityController
import com.galaxyssi.chat.voice.reliability.VoicePipelineFeature
import com.galaxyssi.chat.voice.reliability.VoicePerformanceHealth
import com.galaxyssi.chat.voice.reliability.VoiceResourceMode
import com.galaxyssi.chat.voice.reliability.VoiceWorkloadProfile
import com.galaxyssi.chat.voice.modelstream.ModelStreamCancelReason
import com.galaxyssi.chat.voice.modelstream.CommittedSpeechChunk
import com.galaxyssi.chat.voice.modelstream.DefaultSentenceCommitter
import com.galaxyssi.chat.voice.modelstream.ModelStreamEvent
import com.galaxyssi.chat.voice.modelstream.ModelStreamUiMerger
import com.galaxyssi.chat.voice.modelstream.ModelStreamUiUpdate
import com.galaxyssi.chat.voice.modelstream.ModelUsage
import com.galaxyssi.chat.voice.modelstream.SentenceCommitter
import com.galaxyssi.chat.voice.tts.BargeInActions
import com.galaxyssi.chat.voice.tts.BargeInController
import com.galaxyssi.chat.voice.tts.BargeInTaskKind
import com.galaxyssi.chat.voice.tts.ProgressiveTtsUtteranceRegistry
import com.galaxyssi.chat.voice.tts.ProgressiveTtsUtteranceRequest
import com.galaxyssi.chat.voice.tts.TtsCancelReason
import com.galaxyssi.chat.voice.tts.TtsChunkPlayback
import com.galaxyssi.chat.voice.tts.TtsChunkPlaybackCallbacks
import com.galaxyssi.chat.voice.tts.TtsChunkPlayer
import com.galaxyssi.chat.voice.tts.TtsChunkScheduler
import com.galaxyssi.chat.voice.tts.TtsChunkSchedulerCallbacks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun MainActivity.displayContactName(contact: Contact): String = when (contact.id) {
    CONTACT_SYSTEM.id -> getString(R.string.chat_system_notice)
    CONTACT_ME.id -> AppStore.profile(this).optString("name")
        .ifBlank { GalaxySSIDeviceIdentityName.current(this) }
    else -> contact.name
}

internal fun MainActivity.showChatPage(contact: Contact) {
    val raw = AppStore.contactById(this, contact.id)
    val historyOnly = DesktopPairingLifecycle.isHistoryOnly(raw)
    // All entry points (history, contacts, notifications and configuration) share this boundary.
    if (contact.id != CONTACT_SYSTEM.id && !historyOnly && AgentContactNavigationPolicy.opensAgentConversation(raw)) {
        openAgentContactConversation(contact, requireNotNull(raw))
        return
    }
    selectedContact = contact
    peerChatViewport.select(contact.id, systemNotifications = contact.id == CONTACT_SYSTEM.id)
    readingArrow(R.id.peerReadingLatest, false)
    loadPeerComposerAttachments(contact.id)
    setChatActionTrayRequested(false)
    AppForegroundTracker.onConversationVisible(this, contact.id)
    val isCloud = raw?.optString("delivery_mode") == "cloud_api"
    val isAgentResource = isCloud ||
        raw?.optString("delivery_mode") == "pc_connector" ||
        raw?.optString("agent_kind").orEmpty().isNotBlank()
    val notificationsOnly = contact.id == CONTACT_SYSTEM.id
    chatTitle.text = displayContactName(contact)
    chatModelTag.visibility = if (isCloud) View.VISIBLE else View.GONE
    chatAvatar.visibility = if (notificationsOnly) View.GONE else View.VISIBLE
    chatHeaderContent.gravity = if (notificationsOnly) Gravity.CENTER else Gravity.CENTER_VERTICAL
    chatHeaderContent.setPadding(if (notificationsOnly) 0 else dp(6), 0, if (notificationsOnly) 0 else dp(6), 0)
    val showLinkSubtitle = historyOnly || (!notificationsOnly && !isAgentResource)
    chatSubtitleRow.visibility = if (showLinkSubtitle) View.VISIBLE else View.GONE
    statusDot.visibility = if (showLinkSubtitle && !historyOnly) View.VISIBLE else View.GONE
    chatSubtitle.visibility = chatSubtitleRow.visibility
    chatSubtitle.text = getString(if (historyOnly) R.string.desktop_disconnected_history else R.string.chat_link_encrypted)
    securityButton.layoutParams = securityButton.layoutParams.apply {
        width = if (notificationsOnly) dp(34) else dp(1)
        height = if (notificationsOnly) ViewGroup.LayoutParams.MATCH_PARENT else dp(1)
    }
    securityButton.visibility = if (notificationsOnly) View.INVISIBLE else View.GONE
    chatModelButton.visibility = if (isCloud) View.VISIBLE else View.GONE
    chatModelButton.background = getDrawable(R.drawable.model_selector_background)
    chatModelLabel.text = if (isCloud) selectedCloudModelLabel(contact.id) else ""
    chatModelButton.setOnClickListener {
        if (isCloud) showCloudModelSwitchPage(contact)
    }
    if (!notificationsOnly) bindContactAvatar(chatAvatar, contact)
    exitChatComposerTextMode(hideKeyboard = true)
    messageAdapter = MessageAdapter(currentMessages,
        onPlayVoiceMessage = { msgId -> playVoiceMessage(msgId) },
        onMessageActions = { position -> showMessageActions(position) },
        onDeleteMessage = { messageId -> deleteMessageById(messageId) },
        onOpenAttachment = { attachment -> openPeerAttachment(attachment) },
        onImageMessageActions = { position, attachment -> showMessageActions(position, attachment) })
    messageList.adapter = messageAdapter
    (messageList.layoutManager as? LinearLayoutManager)?.let { layout ->
        layout.stackFromEnd = ChatMessageViewportPolicy.stackFromEnd()
        layout.reverseLayout = false
    }
    chatInputBar.visibility = if (notificationsOnly || historyOnly) View.GONE else View.VISIBLE
    wakePage.visibility = View.GONE
    mainPage.visibility = View.GONE
    featurePage.visibility = View.GONE
    chatPage.visibility = View.VISIBLE
    agentVoiceConversation?.onNavigationChanged()
    markContactRead(contact.id)
    loadLatestChatHistory(
        contactId = contact.id,
        force = ChatHistoryLoadPolicy.shouldReload(
            inMemoryMessagesEmpty = currentMessages.isEmpty(),
            markedLoaded = loadedHistoryContacts.contains(contact.id)
        ) || historyHasNewer[contact.id] == true,
        scrollAfterLoad = !notificationsOnly,
        scrollToStartAfterLoad = ChatMessageViewportPolicy.anchorToStartOnOpen(notificationsOnly)
    )
    refreshDirectoryContacts()
}

internal fun MainActivity.showAgentHomeFromChat(
    preserveNavigationContent: Boolean = false
) {
    AppForegroundTracker.onConversationHidden(this)
    chatPage.visibility = View.GONE
    wakePage.visibility = View.GONE
    mainPage.visibility = View.VISIBLE
    showMainTab(PAGE_AGENT, preserveNavigationContent)
}

internal fun MainActivity.scrollToBottom() {
    schedulePeerChatBottomAlignment()
}

internal fun MainActivity.scrollToMessageListStart() {
    if ((messageList.adapter?.itemCount ?: currentMessages.size) <= 0) return
    (messageList.layoutManager as? LinearLayoutManager)
        ?.scrollToPositionWithOffset(0, 0)
        ?: messageList.scrollToPosition(0)
}

internal fun MainActivity.showContactPage() {
    returnFromContactChatToConversationHub()
}

internal fun MainActivity.returnFromContactChatToConversationHub() {
    AppForegroundTracker.onConversationHidden(this)
    setChatActionTrayRequested(false)
    wakePage.visibility = View.GONE
    if (restoreHiddenConversationHub?.invoke() == true) return
    showConversationHub(
        initialTab = ConversationHubTab.CONVERSATIONS,
        afterFirstFramePresented = {
            showAgentHomeFromChat(preserveNavigationContent = true)
        }
    )
}

internal fun MainActivity.configureMainTabs() {
    findViewById<View>(R.id.aiAgentButton).setOnClickListener { showAgentFeaturePage() }
    findViewById<View>(R.id.deviceCenterButton).setOnClickListener { showDeviceFeaturePage() }
    findViewById<View>(R.id.automationButton).setOnClickListener { showAutomationFeaturePage() }
    findViewById<View>(R.id.securityCenterButton).setOnClickListener { showSecurityFeaturePage() }
    findViewById<View>(R.id.labButton).setOnClickListener { showLocalModelFeaturePage() }
    findViewById<TextView>(R.id.scanButton).setOnClickListener {
        scanMode = "contact"
        startSecurityScan()
    }
    findViewById<TextView>(R.id.myQrButton).setOnClickListener { showMyQrPayload() }
    findViewById<TextView>(R.id.createGroupButton).setOnClickListener { showCreateGroupFeaturePage() }
    backButton.setOnClickListener { showContactPage() }
    setFeatureBackAction()
}

internal fun MainActivity.configureAgentPage() {
    singleAgentTranscriptAdapter = AgentTranscriptRecyclerAdapter(this)
    collaborationTranscriptAdapter = CollaborationTranscriptRecyclerAdapter(this)
    configureTranscriptList(findViewById(R.id.agentOutputList), singleAgentTranscriptAdapter)
    configureTranscriptList(findViewById(R.id.collaborationOutputList), collaborationTranscriptAdapter)
    selectConversationOutputPage(false)
    configureAgentPageControls()
}

private fun MainActivity.configureTranscriptList(list: RecyclerView, transcriptAdapter: AgentTranscriptRecyclerAdapter) {
    agentOutputList = list
    agentOutputLayout = AgentTranscriptLayoutManager(this)
    agentTranscriptAdapter = transcriptAdapter
    var olderPageRequestedForGesture = false
    agentOutputList.apply {
        layoutManager = agentOutputLayout
        adapter = agentTranscriptAdapter
        itemAnimator = null
        setItemViewCacheSize(4)
        recycledViewPool.setMaxRecycledViews(0, 8)
        addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var downY = 0f

            override fun onInterceptTouchEvent(
                recyclerView: RecyclerView,
                event: MotionEvent
            ): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = event.y
                        olderPageRequestedForGesture = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (
                            !olderPageRequestedForGesture &&
                            AgentTranscriptScrollPolicy.shouldLoadOlderFromPull(
                                downY = downY,
                                currentY = event.y,
                                canScrollUp = recyclerView.canScrollVertically(-1),
                                hydrationPending = initialAgentHydrationPending,
                                thresholdPx = dp(12)
                            )
                        ) {
                            olderPageRequestedForGesture = true
                            loadOlderAgentTranscriptEntries()
                        }
                    }
                }
                return false
            }
        })
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        agentTranscriptUserScrollActive = true
                        agentTranscriptScrollGeneration++
                        conversationWindow.cancelPendingScroll()
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        agentTranscriptUserScrollActive = false
                        refreshReplyUnreadDot()
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!recyclerView.canScrollVertically(1)) refreshReplyUnreadDot()
                val itemCount = agentTranscriptAdapter.itemCount
                val lastPosition = agentOutputLayout.findLastVisibleItemPosition()
                val lastView = agentOutputLayout.findViewByPosition(lastPosition)
                val remaining = if (lastPosition == itemCount - 1 && lastView != null) {
                    lastView.bottom - (recyclerView.height - recyclerView.paddingBottom)
                } else {
                    Int.MAX_VALUE
                }
                agentTranscriptAutoFollow = AgentTranscriptScrollPolicy.nextAutoFollow(
                    current = agentTranscriptAutoFollow,
                    userScrollActive = agentTranscriptUserScrollActive,
                    itemCount = itemCount,
                    lastVisiblePosition = lastPosition,
                    remainingPx = remaining,
                    thresholdPx = 1
                )
                if (agentTranscriptAutoFollow) readingArrow(R.id.agentReadingLatest, false)
                if (AgentTranscriptScrollPolicy.shouldLoadOlderFromScroll(
                        dy = dy,
                        firstVisiblePosition = agentOutputLayout.findFirstVisibleItemPosition(),
                        hydrationPending = initialAgentHydrationPending
                    ) && !olderPageRequestedForGesture
                ) {
                    olderPageRequestedForGesture = true
                    loadOlderAgentTranscriptEntries()
                }
            }
        })
    }
    ReadingParagraphAnchor(list) { list === agentOutputList && !agentTranscriptAutoFollow &&
        !runtimePlaintextCleared && !agentTranscriptUserScrollActive }.install()
    attachAgentReplySpeechStopGesture()
    findViewById<View>(R.id.agentReadingLatest).setOnClickListener {
        conversationWindow.cancelPendingScroll()
        agentTranscriptAutoFollow = true
        readingArrow(R.id.agentReadingLatest, false)
        scrollAgentTranscriptToBottom()
    }
}

private fun MainActivity.configureAgentPageControls() {
    installCollaborationGoalControl()
    findViewById<View>(R.id.agentSessionTitleTap).setOnClickListener { showAgentSessionsPage() }
    findViewById<View>(R.id.agentModelSelectionTap).setOnClickListener {
        if (collaborationHeaderLabel(agentTranscriptStore.activeConversation().id) != null) showCollaborationMembers()
        else showAgentModelSelectionPage()
    }
    agentSettingsButton.setOnClickListener { showMainTab(PAGE_SETTINGS) }
    findViewById<View>(R.id.agentActionSkydive).setOnClickListener { agentVoiceConversation?.toggleSkydive() }
    findViewById<View>(R.id.agentInsightBar).setOnClickListener { showGlobalInsightsDialog() }
    agentMemoryCaptureButton.setOnClickListener {
        val next = !mobileNativeAgent.safetySettings().memoryCapture
        renderAgentState(mobileNativeAgent.updateMemoryCapture(next))
    }
    agentMemoryText.setOnClickListener { showAgentMemoryPage() }
    agentKnowledgeText.setOnClickListener { showAgentKnowledgePage() }
    agentAttachButton.setOnClickListener { showAgentAttachmentMenu() }
    listOf(R.id.agentActionNewSession, R.id.agentTrayActionNewSession).forEach { id ->
        findViewById<View>(id).setOnClickListener {
            setAgentActionTrayExpanded(false)
            if (!initialAgentHydrationPending && !conversationWindow.openingWindow) createAgentConversation()
        }
    }
    listOf(R.id.agentActionSessions, R.id.agentTrayActionSessions).forEach { id ->
        findViewById<View>(id).setOnClickListener {
            setAgentActionTrayExpanded(false)
            showAgentSessionsPage()
        }
    }
    findViewById<View>(R.id.agentTrayActionScan).setOnClickListener {
        setAgentActionTrayExpanded(false)
        scanMode = "contact"
        startSecurityScan()
    }
    listOf(R.id.agentActionCamera, R.id.agentTrayActionCamera).forEach { id ->
        findViewById<View>(id).setOnClickListener {
            setAgentActionTrayExpanded(false)
            openAgentCamera()
        }
    }
    listOf(R.id.agentActionAddFile, R.id.agentTrayActionAddFile).forEach { id ->
        findViewById<View>(id).setOnClickListener {
            setAgentActionTrayExpanded(false)
            openAgentAttachmentPicker(imagesOnly = false)
        }
    }
    findViewById<View>(R.id.agentActionCodex).setOnClickListener {
        startActivity(Intent(this, RemoteCodexActivity::class.java))
    }
    findViewById<View>(R.id.agentActionHealth).setOnClickListener {
        startActivity(Intent(this, HealthCenterActivity::class.java))
    }
    findViewById<View>(R.id.agentActionScan).setOnClickListener {
        scanMode = "contact"
        startSecurityScan()
    }
    agentSubmitButton.setOnClickListener {
        Log.d("GalaxySSIAgent", "Agent submit clicked")
        exitAgentComposerTextMode(hideKeyboard = true)
        handleAgentPrimaryAction()
    }
    agentGoalInput.setOnEditorActionListener { _, _, _ -> false }
    agentGoalInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            skydiveComposer.edited()
            updateAgentSubmitButtonAppearance(s?.isNotBlank() == true || agentInputAttachments.isNotEmpty())
        }
        override fun afterTextChanged(s: Editable?) {
            maybeShowAgentMentionPicker(s)
        }
    })
    agentGoalInput.setOnFocusChangeListener { _, hasFocus ->
        if (hasFocus) setAgentActionTrayExpanded(false)
    }
    updateAgentSubmitButtonAppearance(agentGoalInput.text?.isNotBlank() == true || agentInputAttachments.isNotEmpty())
    agentScreenSearchInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            latestAgentScreenContext?.let { renderAgentScreenDetails(it) }
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })
    agentHoldToTalkController = AppleHoldToTalkController(
        activity = this,
        pressTarget = agentGoalInput,
        instruction = agentRecordingInstruction,
        idleContent = agentComposerRow,
        recordingGroup = agentRecordingCenter,
        waveform = agentRecordingWaveform,
        transcript = agentRecordingTranscript,
        timer = agentRecordingTimer,
        hasPermission = {
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        },
        requestPermission = {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO)
        },
        startRecording = { startRecording("agent_input") },
        currentAmplitude = { currentVoiceAmplitude() },
        finishRecording = { send -> stopAgentInputRecording(send) },
        onTap = { enterAgentComposerTextMode() },
        onRecordingStarted = {
            setAgentActionTrayExpanded(false)
            agentGoalInput.clearFocus()
            getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(agentGoalInput.windowToken, 0)
        },
        stableTranscriptColor = Color.WHITE,
        unstableTranscriptColor = Color.parseColor("#E8FFE9"),
        idleInstructionRes = R.string.agent_voice_recording_hint,
        recordingInstructionRes = R.string.agent_voice_recording_hint,
        holdStartDelayMillis = 280L
    )
    agentRecordingWaveform.useDenseRecordingStyle()
    agentRecordingWaveform.setColors(Color.WHITE, getColorCompat(R.color.apple_voice_cancel))
    agentGoalInput.setOnTouchListener { view, event ->
        if (agentComposerTextMode) false else agentHoldToTalkController.onTouch(view, event)
    }
    installAgentComposerKeyboardObserver()
    exitAgentComposerTextMode(hideKeyboard = false)
    if (VoiceFeatureFlags.isAgentVoiceRunBridgeEnabled(this)) {
        restoreVoiceAgentRunCards()
    }
}

internal fun MainActivity.maybeShowLegacyAgentMentionPicker(editable: Editable?) {
    editable ?: return
    val cursor = agentGoalInput.selectionStart
    if (cursor <= 0 || cursor > editable.length || editable[cursor - 1] != '@') return
    val anchorStart = cursor - 1
    val registry = AppStoreAgentConnectorRegistry(this)
    fun currentCandidates(): List<AgentRegistration> {
        val reservedByComposer = AgentMentionText.selections(editable)
            .groupingBy(AgentRequestedMember::agentId)
            .eachCount()
        return AgentMentionCandidatePolicy.select(
            targets = registry.availableTargets(),
            registrations = registry.registrations(),
            reservedByAgentId = reservedByComposer,
            limit = MAX_AGENT_MENTION_CHOICES
        )
    }
    fun label(registration: AgentRegistration): String = getString(
        R.string.agent_mention_candidate,
        registration.displayName,
        registration.activeRuns,
        registration.maxParallelRuns.coerceAtLeast(1)
    )
    var candidates = currentCandidates()
    if (candidates.isEmpty()) {
        Toast.makeText(this, getString(R.string.agent_mention_no_available), Toast.LENGTH_SHORT).show()
        showCollaborationMembers()
        return
    }
    val labels = candidates.map(::label).toMutableList()
    val adapter = object : ArrayAdapter<String>(
        this,
        android.R.layout.simple_list_item_1,
        labels
    ) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            return (super.getView(position, convertView, parent) as TextView).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
                compoundDrawablePadding = 0
                minHeight = dp(52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), paddingTop, dp(16), paddingBottom)
            }
        }
    }
    val popupWidth = minOf(
        dp(392),
        resources.displayMetrics.widthPixels - dp(16)
    )
    val popup = ListPopupWindow(this).apply {
        anchorView = agentGoalInput
        width = popupWidth
        horizontalOffset = agentGoalInput.width - popupWidth + dp(48)
        isModal = false
        inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
        setAdapter(adapter)
        setPromptView(collaborationSettingsEntry { dismiss(); showCollaborationMembers() })
        promptPosition = ListPopupWindow.POSITION_PROMPT_BELOW
        setOnItemClickListener { _, _, position, _ ->
            val registration = candidates.getOrNull(position) ?: return@setOnItemClickListener
            val current = agentGoalInput.text ?: return@setOnItemClickListener
            if (anchorStart >= current.length || current[anchorStart] != '@') {
                dismiss()
                return@setOnItemClickListener
            }
            AgentMentionText.insert(
                editable = current,
                start = anchorStart,
                end = anchorStart + 1,
                agentId = registration.agentId,
                displayName = registration.displayName,
                color = getColorCompat(R.color.composer_send_icon)
            )
            val insertedAnnotation = current.getSpans(
                anchorStart,
                current.length,
                Annotation::class.java
            ).firstOrNull { annotation ->
                annotation.key == AGENT_MENTION_ANNOTATION_KEY &&
                    annotation.value == registration.agentId &&
                    current.getSpanStart(annotation) == anchorStart
            }
            val insertionEnd = insertedAnnotation
                ?.let(current::getSpanEnd)
                ?.plus(1)
                ?.coerceAtMost(current.length)
                ?: agentGoalInput.selectionStart
            agentGoalInput.setSelection(insertionEnd)
            dismiss()
        }
    }
    val refreshHandler = Handler(Looper.getMainLooper())
    val refresh = object : Runnable {
        override fun run() {
            if (!popup.isShowing) return
            val refreshed = currentCandidates()
            if (refreshed.isEmpty()) {
                popup.dismiss()
                return
            }
            candidates = refreshed
            adapter.clear()
            adapter.addAll(refreshed.map(::label))
            adapter.notifyDataSetChanged()
            refreshHandler.postDelayed(this, AGENT_MENTION_REFRESH_MILLIS)
        }
    }
    popup.setOnDismissListener { refreshHandler.removeCallbacks(refresh) }
    popup.show()
    refreshHandler.postDelayed(refresh, AGENT_MENTION_REFRESH_MILLIS)
}

private const val MAX_AGENT_MENTION_CHOICES = 12
private const val AGENT_MENTION_REFRESH_MILLIS = 1_000L

internal fun MainActivity.loadOlderAgentTranscriptEntries() {
    if (isFinishing || isDestroyed || runtimePlaintextCleared ||
        agentTranscriptPageLoading || agentTranscriptAllLoaded || agentRenderedConversationId.isBlank()) return
    agentTranscriptPageLoading = true
    val conversationId = agentRenderedConversationId
    val owner = agentTranscriptWindow.loadOwner()
    val beforeSequence = agentTranscriptWindow.nextBeforeSequence
    if (beforeSequence == null) {
        agentTranscriptAllLoaded = true
        agentTranscriptPageLoading = false
        return
    }
    thread(name = "galaxyssi-agent-transcript-page") {
        val pageResult = runCatching {
            agentTranscriptStore.page(
                conversationId = conversationId,
                beforeSequenceExclusive = beforeSequence,
                pageSize = AGENT_TRANSCRIPT_PAGE_ITEMS
            )
        }
        runOnUiThread {
            if (isFinishing || isDestroyed || runtimePlaintextCleared ||
                conversationId != agentRenderedConversationId || !agentTranscriptWindow.ownsLoad(owner)) {
                return@runOnUiThread
            }
            val page = pageResult.getOrElse {
                agentTranscriptPageLoading = false
                return@runOnUiThread
            }
            val added = agentTranscriptWindow.prependOlder(conversationId, page)
            agentTranscriptAllLoaded = !page.hasMore
            if (added > 0) {
                renderAgentTranscript(agentTranscriptWindow.entries)
            }
            agentTranscriptPageLoading = false
        }
    }
}

internal fun MainActivity.clearAgentTranscriptRows() {
    readingArrow(R.id.agentReadingLatest, false)
    agentTranscriptScrollGeneration++
    if (isAgentTranscriptAdapterInitialized()) {
        singleAgentTranscriptAdapter.clear()
        collaborationTranscriptAdapter.clear()
    }
    renderedAgentTranscriptIds.clear()
    renderedAgentTranscriptSignatures.clear()
    renderedAgentTranscriptSourceEntries = emptyList()
}

internal fun MainActivity.resetAgentTranscriptRendering(conversationId: String = "") {
    agentTranscriptRefreshRequested = false
    dismissAgentPlanProgressOverlay()
    clearAgentTranscriptRows()
    expandedAgentTranscriptEntries.clear()
    expandedAgentTranscriptText.clear()
    agentTranscriptExpansionInFlight.clear()
    agentResponseSectionExpansion.clear()
    agentTranscriptPageLoading = false
    agentTranscriptAllLoaded = false
    agentRenderedConversationId = conversationId
    agentTranscriptWindow.reset(conversationId)
    loadCollaborationGroup()
}

internal fun MainActivity.deleteAgentTranscriptByDedupeKey(
    conversationId: String,
    dedupeKey: String
): Boolean {
    val removed = agentTranscriptStore.deleteByDedupeKey(conversationId, dedupeKey)
    if (removed) {
        val removeVisibleEntry = {
            if (agentTranscriptWindow.conversationId == conversationId) {
                agentTranscriptWindow.entries
                    .filter { it.dedupeKey == dedupeKey }
                    .map(AgentTranscriptEntry::id)
                    .forEach(agentTranscriptWindow::remove)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeVisibleEntry()
        } else {
            handler.post(removeVisibleEntry)
        }
    }
    return removed
}

internal fun MainActivity.requestAgentTranscriptWindowRefresh(conversationId: String) {
    val cleanConversationId = conversationId.trim()
    if (cleanConversationId.isBlank()) return
    if (Looper.myLooper() != Looper.getMainLooper()) {
        handler.post { requestAgentTranscriptWindowRefresh(cleanConversationId) }
        return
    }
    if (isFinishing || isDestroyed || runtimePlaintextCleared || agentRenderedConversationId != cleanConversationId) return
    agentTranscriptRefreshConversationId = cleanConversationId
    agentTranscriptRefreshPageSize = maxOf(
        INITIAL_VISIBLE_AGENT_TRANSCRIPT_ITEMS,
        agentTranscriptWindow.entries.size
    )
    agentTranscriptRefreshRequested = true
    startNextAgentTranscriptWindowRefresh()
}

private fun MainActivity.startNextAgentTranscriptWindowRefresh() {
    if (isFinishing || isDestroyed || runtimePlaintextCleared ||
        agentTranscriptRefreshInProgress || !agentTranscriptRefreshRequested) return
    val conversationId = agentTranscriptRefreshConversationId
    val owner = agentTranscriptWindow.loadOwner()
    val pageSize = agentTranscriptRefreshPageSize
    agentTranscriptRefreshRequested = false
    agentTranscriptRefreshInProgress = true
    agentTranscriptContentExecutor.execute {
        val startedAt = SystemClock.elapsedRealtime()
        val pageResult = runCatching {
            agentTranscriptStore.page(
                conversationId = conversationId,
                pageSize = pageSize
            )
        }
        handler.post {
            pageResult.onSuccess { page ->
                if (!isFinishing && !isDestroyed && !runtimePlaintextCleared &&
                    agentRenderedConversationId == conversationId && agentTranscriptWindow.ownsLoad(owner)) {
                    agentTranscriptWindow.replace(conversationId, page)
                    agentTranscriptAllLoaded = !page.hasMore
                    retirePersistedAgentConnectorStreams(
                        conversationId,
                        agentTranscriptWindow.entries
                    )
                    renderAgentTranscript(agentTranscriptWindow.entries)
                }
            }.onFailure { error ->
                Log.w(
                    "GalaxySSIAgent",
                    "Background transcript refresh failed conversation=${conversationId.take(8)}",
                    error
                )
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (elapsed >= AGENT_TRANSCRIPT_PERF_LOG_THRESHOLD_MS) {
                Log.d(
                    "GalaxySSIPerf",
                    "transcript_refresh_async conversation=${conversationId.take(8)} " +
                        "page_size=$pageSize elapsed_ms=$elapsed"
                )
            }
            agentTranscriptRefreshInProgress = false
            startNextAgentTranscriptWindowRefresh()
        }
    }
}

internal fun MainActivity.refreshAgentTranscriptWindow(
    conversationId: String = agentTranscriptStore.activeConversation().id
) {
    if (isDestroyed || isFinishing || runtimePlaintextCleared) return
    requestAgentTranscriptWindowRefresh(conversationId)
}

internal fun MainActivity.publishRemoteAgentTaskCancellation(state: AgentUiState): Boolean? {
    val result = state.lastActionResult
    val taskId = result?.metadata?.get("remote_task_id").orEmpty()
    val contactId = result?.metadata?.get("contact_id").orEmpty()
    val sourceMessageId = result?.metadata?.get("source_message_id")?.toLongOrNull() ?: 0L
    val conversationId = result?.metadata?.get("conversation_id").orEmpty()
    val turnId = result?.metadata?.get("turn_id").orEmpty()
    if (VoiceTaskRoute.isDirect(turnId)) return VoiceDesktopStop.requestDirect(this, conversationId, turnId)
    if (taskId.isBlank() || contactId.isBlank() || sourceMessageId <= 0L ||
        conversationId.isBlank() || turnId.isBlank()
    ) {
        return null
    }
    val sent = GalaxySSIMqttClient.publishAgentTaskCancel(
        taskId = taskId,
        contactId = contactId,
        sourceMessageId = sourceMessageId,
        conversationId = conversationId,
        turnId = turnId,
        topicOverride = AppStore.outgoingTopicForContact(this, contactId)
    )
    if (sent) {
        completedConnectorTaskIds.add(taskId)
        supersededConnectorSourceIds.add(sourceMessageId)
        activeAgentTasks.remove(sourceMessageId)
    }
    return sent
}

internal fun MainActivity.startAgentScreenUnderstanding() {
    if (AgentScreenCaptureService.requestCapture(this)) {
        Toast.makeText(this, getString(R.string.agent_screen_capture_running), Toast.LENGTH_SHORT).show()
        return
    }
    val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
    startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_AGENT_SCREEN_CAPTURE)
}

internal fun MainActivity.handleAgentPrimaryAction() {
    if (agentGoalInput.text?.toString()?.trim().isNullOrBlank() && agentInputAttachments.isEmpty()) {
        updateAgentSubmitButtonAppearance(hasInput = false)
        return
    }
    submitAgentGoal(onTurnCreated = { skydiveComposer.accepted() })
}

internal fun MainActivity.runAgentOperationAsync(
    onComplete: (AgentUiState) -> Unit = {},
    operation: () -> AgentUiState
) {
    if (agentOperationInFlight) return
    agentOperationInFlight = true
    thread(name = "galaxyssi-agent-operation") {
        val runtime = mobileNativeAgent
        val turnId = agentRuntimeTurnIds[runtime].orEmpty()
        if (turnId.isNotBlank()) bindAgentExecutionLoop(runtime, turnId)
        val outcome = runCatching {
            var state = operation()
            if (turnId.isNotBlank()) {
                state = finalizeAgentExecutionLoop(runtime, turnId, state)
                persistAgentWorkspaceSnapshot(turnId, state, runtime)
            }
            state
        }
        runOnUiThread {
            agentOperationInFlight = false
            val state = outcome.getOrElse { runtime.snapshot() }
            renderAgentState(state)
            onComplete(state)
            consumePendingAgentConnectorResponses()
            outcome.exceptionOrNull()?.let { error ->
                Toast.makeText(this@runAgentOperationAsync, error.message ?: "Agent operation failed", Toast.LENGTH_LONG).show()
            }
        }
    }
}

internal fun MainActivity.agentTimelineRuntime(entry: AgentTranscriptEntry): MobileNativeAgent? {
    val candidates = buildList {
        addAll(activeAgentTasks.values)
        addAll(provisionalAgentTasks)
        add(mobileNativeAgent)
    }.distinct()
    val linkedTurnId = entry.turnId.ifBlank { entry.taskId }
    if (linkedTurnId.isNotBlank()) {
        candidates.firstOrNull { runtime ->
            agentRuntimeTurnIds[runtime] == linkedTurnId
        }?.let { return it }
    }
    return null
}

internal fun MainActivity.rememberAgentExecutionPresentation(
    taskId: String,
    presentation: AgentExecutionPresentation
) {
    if (taskId.isBlank()) return
    val previousPhase = agentExecutionPresentations[taskId]?.phase
    agentExecutionPresentations.compute(taskId) { _, previous ->
        presentation.copy(voiceRun = presentation.voiceRun ?: previous?.voiceRun)
    }
    if (previousPhase != presentation.phase) runOnUiThread {
        if (!isFinishing && !isDestroyed && isAgentTranscriptAdapterInitialized()) {
            renderedAgentTranscriptSourceEntries.filter { it.role == AgentTranscriptRole.PROCESS &&
                (it.taskId == taskId || it.turnId == taskId) }.forEach { entry ->
                scheduleAgentProcessCompletionLookup(entry, entry.turnId)
                agentTranscriptAdapter.indexOfEntry(entry.id).takeIf { it >= 0 }
                    ?.let(agentTranscriptAdapter::notifyItemChanged)
            }
        }
    }
    if (agentExecutionPresentations.size <= 512) return
    agentExecutionPresentations.entries
        .asSequence()
        .filter { !it.value.cancellable }
        .sortedBy { entry ->
            entry.value.completedAtMillis.takeIf { it > 0L }
                ?: entry.value.startedAtMillis
        }
        .take(agentExecutionPresentations.size - 384)
        .forEach { agentExecutionPresentations.remove(it.key, it.value) }
}

internal fun MainActivity.agentExecutionPresentation(
    entry: AgentTranscriptEntry,
    processEntries: List<AgentTranscriptEntry>,
    startedAtMillis: Long,
    completedAtMillis: Long?
): AgentExecutionPresentation {
    agentExecutionPresentations[entry.taskId]?.let { remote ->
        return remote.copy(
            completedAtMillis = completedAtMillis ?: remote.completedAtMillis,
            cancellable = remote.cancellable && completedAtMillis == null
        )
    }
    val state = lastRenderedAgentState?.takeIf { rendered ->
        rendered.sessionId == entry.taskId || rendered.sessionId == entry.turnId
    }
    val route = state?.plan?.route
    val orphanResolution = AgentTimelineOrphanPolicy.resolve(
        hasRuntime = state != null,
        startedAtMillis = startedAtMillis,
        completedAtMillis = completedAtMillis
    )
    val phase = state?.phase ?: orphanResolution.phase
    val effectiveCompletedAtMillis = completedAtMillis
        ?: orphanResolution.completedAtMillis.takeIf { it > 0L }
    val latestStep = state?.pendingAction?.description
        .orEmpty()
        .ifBlank {
            processEntries.lastOrNull()
                ?.text
                ?.takeUnless { it.contains(" \u00b7 ") }
                .orEmpty()
        }
        .ifBlank { agentExecutionPhaseText(phase) }
    return AgentExecutionPresentationPolicy.local(
        route = route ?: AgentRoute(),
        action = state?.pendingAction ?: state?.plan?.actions?.lastOrNull { action ->
            action.status in setOf(
                AgentActionStatus.RUNNING,
                AgentActionStatus.WAITING_RESPONSE,
                AgentActionStatus.COMPLETED
            )
        },
        selectedAgentOrModel = state?.plan?.selectedAgentOrModel.orEmpty(),
        phase = phase,
        currentStep = localizedAgentProcessText(latestStep),
        startedAtMillis = startedAtMillis,
        completedAtMillis = effectiveCompletedAtMillis ?: 0L
    )
}

internal fun MainActivity.agentExecutionHostText(kind: AgentExecutionLocationKind): String =
    getString(when (kind) {
        AgentExecutionLocationKind.PHONE -> R.string.agent_execution_host_phone
        AgentExecutionLocationKind.DESKTOP -> R.string.agent_execution_host_desktop
        AgentExecutionLocationKind.CLOUD -> R.string.agent_execution_host_cloud
        AgentExecutionLocationKind.CONNECTED_DEVICE -> R.string.agent_execution_host_device
        AgentExecutionLocationKind.UNKNOWN -> R.string.agent_execution_host_automatic
    })

internal fun MainActivity.agentExecutionRuntimeText(
    presentation: AgentExecutionPresentation
): String = presentation.runtimeLabelHint.ifBlank {
    agentExecutionRuntimeText(presentation.runtimeKind)
}

internal fun MainActivity.agentExecutionRuntimeText(kind: AgentExecutionRuntimeKind): String =
    getString(when (kind) {
        AgentExecutionRuntimeKind.PHONE_NATIVE -> R.string.agent_execution_runtime_android
        AgentExecutionRuntimeKind.PHONE_LINUX -> R.string.agent_execution_runtime_linux
        AgentExecutionRuntimeKind.PHONE_LOCAL_MODEL ->
            R.string.agent_execution_runtime_local_model
        AgentExecutionRuntimeKind.PHONE_CLOUD_API ->
            R.string.agent_execution_runtime_cloud_api
        AgentExecutionRuntimeKind.DESKTOP_AGENT ->
            R.string.agent_execution_runtime_desktop_agent
        AgentExecutionRuntimeKind.DESKTOP_TOOL ->
            R.string.agent_execution_runtime_desktop_tool
        AgentExecutionRuntimeKind.CONNECTED_DEVICE ->
            R.string.agent_execution_runtime_connected_device
        AgentExecutionRuntimeKind.KNOWLEDGE ->
            R.string.agent_execution_runtime_knowledge
        AgentExecutionRuntimeKind.UNKNOWN ->
            R.string.agent_execution_runtime_automatic
    })

internal fun MainActivity.agentExecutionHostTextColor(kind: AgentExecutionLocationKind): Int =
    Color.parseColor(when (kind) {
        AgentExecutionLocationKind.PHONE -> "#16875B"
        AgentExecutionLocationKind.DESKTOP -> "#2268C8"
        AgentExecutionLocationKind.CLOUD -> "#6250C5"
        AgentExecutionLocationKind.CONNECTED_DEVICE -> "#9A6200"
        AgentExecutionLocationKind.UNKNOWN -> "#66717C"
    })

internal fun MainActivity.agentExecutionHostBackgroundColor(kind: AgentExecutionLocationKind): Int =
    Color.parseColor(when (kind) {
        AgentExecutionLocationKind.PHONE -> "#EAF7F0"
        AgentExecutionLocationKind.DESKTOP -> "#EAF2FF"
        AgentExecutionLocationKind.CLOUD -> "#F0EEFF"
        AgentExecutionLocationKind.CONNECTED_DEVICE -> "#FFF4E5"
        AgentExecutionLocationKind.UNKNOWN -> "#F0F2F4"
    })

internal fun MainActivity.agentExecutionPhaseText(phase: AgentPhase): String = getString(when (phase) {
    AgentPhase.OBSERVING -> R.string.agent_status_observing
    AgentPhase.PLANNING -> R.string.agent_status_planning
    AgentPhase.WAITING_CONFIRMATION -> R.string.agent_status_waiting_confirmation
    AgentPhase.EXECUTING -> R.string.agent_status_executing
    AgentPhase.VERIFYING -> R.string.agent_status_verifying
    AgentPhase.WAITING_RESPONSE -> R.string.agent_status_waiting_response
    AgentPhase.PAUSED -> R.string.agent_status_paused
    AgentPhase.CANCELLED -> R.string.agent_status_cancelled
    AgentPhase.BLOCKED -> R.string.agent_status_blocked
    AgentPhase.COMPLETED -> R.string.agent_status_completed
    AgentPhase.FAILED -> R.string.agent_status_failed
})

internal fun MainActivity.showAgentTimelineMenu(
    entry: AgentTranscriptEntry,
    anchor: View,
    includeCancel: Boolean = true
) {
    val runtime = agentTimelineRuntime(entry)
    if (runtime == null) {
        Toast.makeText(
            this,
            getString(R.string.agent_loop_timeline_action_unavailable),
            Toast.LENGTH_SHORT
        ).show()
        return
    }
    val actions = AgentExecutionLoopTimelinePolicy.actionsForState(runtime.snapshot())
        .filter { includeCancel || it != AgentExecutionLoopTimelineAction.CANCEL }
    if (actions.isEmpty()) {
        Toast.makeText(
            this,
            getString(R.string.agent_loop_timeline_action_unavailable),
            Toast.LENGTH_SHORT
        ).show()
        return
    }
    PopupMenu(this, anchor).apply {
        actions.forEachIndexed { order, action ->
            menu.add(0, action.ordinal, order, agentTimelineActionLabel(action))
        }
        setOnMenuItemClickListener { item ->
            actions.firstOrNull { it.ordinal == item.itemId }?.let { action ->
                runAgentTimelineAction(entry, runtime, action)
                true
            } ?: false
        }
        show()
    }
}

internal fun MainActivity.agentTimelineActionLabel(action: AgentExecutionLoopTimelineAction): String =
    getString(when (action) {
        AgentExecutionLoopTimelineAction.PAUSE -> R.string.agent_pause_button
        AgentExecutionLoopTimelineAction.RESUME -> R.string.agent_resume_button
        AgentExecutionLoopTimelineAction.RETRY -> R.string.common_retry
        AgentExecutionLoopTimelineAction.REPLAN -> R.string.agent_loop_timeline_replan_action
        AgentExecutionLoopTimelineAction.CANCEL -> R.string.common_cancel
    })

internal fun MainActivity.requestVoiceDesktopStop(conversationId: String, turnId: String) {
    if (!agentTimelineOperationsInFlight.add(turnId)) return
    agentSubmissionExecutor.execute {
        val sent = runCatching {
            VoiceDesktopStop.requestDirect(applicationContext, conversationId, turnId)
        }.getOrDefault(false)
        val label = if (sent) R.string.voice_desktop_stop_requested else R.string.voice_desktop_unknown
        VoiceDesktopProgress.notify(conversationId, turnId, label)
        runOnUiThread {
            agentTimelineOperationsInFlight.remove(turnId)
            if (!isDestroyed && !isFinishing && agentTranscriptStore.activeConversation().id == conversationId)
                Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }
    }
}

internal fun MainActivity.runAgentTimelineAction(
    entry: AgentTranscriptEntry,
    runtime: MobileNativeAgent,
    action: AgentExecutionLoopTimelineAction
) {
    if (action !in AgentExecutionLoopTimelinePolicy.actionsForState(runtime.snapshot())) {
        Toast.makeText(
            this,
            getString(R.string.agent_loop_timeline_action_unavailable),
            Toast.LENGTH_SHORT
        ).show()
        return
    }
    val selectedTurn = entry.turnId.ifBlank { agentRuntimeTurnIds[runtime].orEmpty() }
    if (action == AgentExecutionLoopTimelineAction.CANCEL && VoiceTaskRoute.isDirect(selectedTurn)) {
        requestVoiceDesktopStop(entry.conversationId, selectedTurn)
        return
    }
    var remoteCancellationFailed = false
    runAgentTimelineOperation(
        entry = entry,
        runtime = runtime,
        onComplete = {
            if (remoteCancellationFailed) {
                Toast.makeText(
                    this,
                    getString(R.string.agent_loop_timeline_remote_cancel_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    ) {
        when (action) {
            AgentExecutionLoopTimelineAction.PAUSE -> runtime.pauseCurrentTask()
            AgentExecutionLoopTimelineAction.RESUME -> runtime.resumeCurrentTask()
            AgentExecutionLoopTimelineAction.RETRY -> runtime.retryFailedAction()
            AgentExecutionLoopTimelineAction.REPLAN -> runtime.replanCurrentTask()
            AgentExecutionLoopTimelineAction.CANCEL -> {
                val turnId = entry.turnId.ifBlank {
                    agentRuntimeTurnIds[runtime].orEmpty()
                }
                turnId.takeIf(String::isNotBlank)
                    ?.let { AgentTaskRuntime.supervisor(this).cancelWorkspace(it, "User cancelled the Agent task") }
                remoteCancellationFailed =
                    publishRemoteAgentTaskCancellation(runtime.snapshot()) == false
                runtime.cancelCurrentTask()
            }
        }
    }
}

internal fun MainActivity.runAgentTimelineOperation(
    entry: AgentTranscriptEntry,
    runtime: MobileNativeAgent,
    onComplete: (AgentUiState) -> Unit = {},
    operation: () -> AgentUiState
) {
    val turnId = entry.turnId.ifBlank { agentRuntimeTurnIds[runtime].orEmpty() }
    val operationKey = turnId.ifBlank { runtime.snapshot().sessionId }
    if (!agentTimelineOperationsInFlight.add(operationKey)) return
    val conversationId = entry.conversationId.ifBlank {
        agentRuntimeConversationIds[runtime].orEmpty()
    }
    thread(name = "galaxyssi-agent-timeline-operation") {
        if (turnId.isNotBlank()) bindAgentExecutionLoop(runtime, turnId)
        val outcome = runCatching {
            var state = operation()
            if (turnId.isNotBlank()) {
                state = finalizeAgentExecutionLoop(runtime, turnId, state)
                persistAgentWorkspaceSnapshot(turnId, state, runtime)
            }
            state
        }
        runOnUiThread {
            agentTimelineOperationsInFlight.remove(operationKey)
            val state = outcome.getOrElse { runtime.snapshot() }
            renderAgentState(state, conversationId, turnId)
            onComplete(state)
            outcome.exceptionOrNull()?.let { error ->
                Toast.makeText(
                    this@runAgentTimelineOperation,
                    error.message ?: getString(R.string.agent_loop_timeline_action_unavailable),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

internal fun MainActivity.activeAgentTurnForConversation(
    conversationId: String,
    excludingTurnId: String,
    onlyTurnId: String? = null
): ActiveAgentTurn? {
    return buildList {
        addAll(activeAgentTasks.values)
        addAll(provisionalAgentTasks)
        add(mobileNativeAgent)
    }
        .distinct()
        .mapNotNull { runtime ->
            val runtimeConversationId = agentRuntimeConversationIds[runtime].orEmpty()
            val runtimeTurnId = agentRuntimeTurnIds[runtime].orEmpty()
            val state = runtime.snapshot()
            val persistedTaskPhase = state.plan?.planId?.let { planId ->
                state.recentTasks.firstOrNull { it.taskId == planId }?.phase
            }
            if (
                runtimeConversationId == conversationId &&
                runtimeTurnId.isNotBlank() &&
                (onlyTurnId == null || runtimeTurnId == onlyTurnId) &&
                runtimeTurnId != excludingTurnId &&
                AgentActiveTurnPolicy.isRuntimeActive(
                    phase = state.phase,
                    loopPhase = state.executionLoop?.phase,
                    persistedTaskPhase = persistedTaskPhase
                )
            ) {
                ActiveAgentTurn(runtime, runtimeTurnId, state)
            } else {
                null
            }
        }
        .lastOrNull()
}

internal fun MainActivity.cancelActiveAgentTurn(
    active: ActiveAgentTurn,
    interventionTurnId: String
) {
    if (VoiceTaskRoute.isDirect(active.turnId)) {
        requestVoiceDesktopStop(agentRuntimeConversationIds[active.runtime].orEmpty(), active.turnId)
        return
    }
    // Waiting tasks release their execution lease, so cancellation must address
    // the durable workspace rather than an optional in-memory cancellation source.
    AgentTaskRuntime.supervisor(this).cancelWorkspace(
        active.turnId,
        "Superseded by a newer user instruction"
    )
    if (active.isDesktopTask) {
        publishRemoteAgentTaskCancellation(active.state)
    }
    PhoneExecutionAuthority.requestCancellation(active.state.sessionId)
    val cancelled = finalizeAgentExecutionLoop(active.runtime, active.turnId, active.runtime.cancelCurrentTask())
    persistAgentWorkspaceSnapshot(active.turnId, cancelled, active.runtime)
    val runId = agentRunIdsByTurn[active.turnId].orEmpty()
    agentRunRecorder.run(runId)?.let { run ->
        appendRunControlEvent(
            run = run,
            messageId = active.turnId,
            taskId = active.turnId,
            agentId = active.state.plan?.selectedAgentOrModel.orEmpty()
                .ifBlank { "galaxyssi-mobile" },
            type = AgentRunControlEventType.RUN_CANCELLED,
            payload = mapOf(
                "intervention_turn_id" to interventionTurnId,
                "reason" to "superseded_by_user"
            )
        )
    }
    activeAgentTasks.entries
        .filter { it.value === active.runtime }
        .forEach { activeAgentTasks.remove(it.key, it.value) }
    provisionalAgentTasks.remove(active.runtime)
    if (agentTranscriptStore.activeConversation().id ==
        agentRuntimeConversationIds[active.runtime]
    ) {
        runOnUiThread {
            renderAgentState(cancelled, agentRuntimeConversationIds[active.runtime].orEmpty(), active.turnId)
        }
    }
}

internal fun MainActivity.interruptActiveAgentTurn(
    active: ActiveAgentTurn,
    conversationId: String,
    interventionTurnId: String
) {
    if (VoiceTaskRoute.isDirect(active.turnId)) {
        requestVoiceDesktopStop(conversationId, active.turnId)
        AgentTurnAttachmentRegistry.remove(interventionTurnId)
        return
    }
    cancelActiveAgentTurn(active, interventionTurnId)
    agentTranscriptStore.append(
        AgentTranscriptRole.PROCESS,
        getString(R.string.agent_task_status_cancelled),
        dedupeKey = "active-turn-interrupt:$interventionTurnId",
        conversationId = conversationId,
        turnId = interventionTurnId,
        taskId = interventionTurnId
    )
    AgentTurnAttachmentRegistry.remove(interventionTurnId)
    runOnUiThread {
        refreshAgentTranscriptWindow(conversationId)
    }
}

internal fun MainActivity.submitAgentGoal(
    voiceTraceId: String = "",
    pendingVoiceDedupeKey: String = "",
    pendingVoiceConversationId: String = "",
    goalOverride: String? = null,
    attachmentsOverride: List<AgentInputAttachment>? = null,
    displayGoalOverride: String? = null,
    onTurnCreated: ((String) -> Unit)? = null,
    isSubmissionCancelled: () -> Boolean = { false },
    healthCareSubmission: HealthCareDiscussionPreview? = null,
    fileReadSource: AgentFileKey? = null,
    voiceRoute: VoiceTaskRoute? = null,
    voiceWritten: VoiceWrittenInput? = null,
    userDictation: Boolean = false,
    collaborationInput: CollaborationGoalInput? = null
) {
    if (isSubmissionCancelled()) return
    val submissionStartedAt = SystemClock.elapsedRealtime()
    val goal = (if (voiceRoute?.direct == true) goalOverride else goalOverride?.trim())
        ?: agentGoalInput.text?.toString()?.trim().orEmpty()
    val displayGoal = displayGoalOverride?.trim()?.takeIf(String::isNotBlank) ?: goal
    val explicitMembers = if (goalOverride == null) {
        (agentGoalInput.text as? Spanned)?.let(AgentMentionText::selections).orEmpty()
    } else {
        emptyList()
    }
    val draftAttachments = AgentVoiceAttachmentSubmissionPolicy.select(
        goalOverride = goalOverride,
        composerAttachments = agentInputAttachments,
        attachmentSnapshot = attachmentsOverride
    )
    if (voiceWritten != null && (voiceRoute == null || draftAttachments.size >= 10)) return
    val composerFiles = voiceWritten?.composerFiles
    if (composerFiles != null && (voiceRoute?.answerOnly != true || composerFiles != draftAttachments)) return
    if (voiceRoute?.answerOnly == true && (voiceRoute.target != "desktop" || voiceWritten == null ||
            composerFiles == null && draftAttachments.isNotEmpty() ||
            voiceWritten.file.sizeBytes !in 1L..(if (composerFiles == null) VoiceInlineInput.MAX_BYTES
                else VoiceMessageContext.MAX_BYTES).toLong())) return
    val attachments = if (voiceWritten == null) draftAttachments else draftAttachments + voiceWritten.file
    if (goal.isBlank() && attachments.isEmpty()) {
        Toast.makeText(this, getString(R.string.agent_empty_goal), Toast.LENGTH_SHORT).show()
        return
    }
    val conversation = pendingVoiceConversationId
        .takeIf(String::isNotBlank)
        ?.let(agentTranscriptStore::conversation)
        ?: agentTranscriptStore.activeConversation()
    if (voiceRoute != null && (conversation.id != pendingVoiceConversationId || conversation.globalTopicKey.isNotBlank() ||
            goalOverride == null || !VoiceTaskFiles.valid(voiceRoute.target, draftAttachments, composerFiles ?: agentInputAttachments) ||
            healthCareSubmission != null || fileReadSource != null)) return
    if (fileReadSource != null && (conversation.id != fileReadSource.chat || conversation.globalTopicKey.isNotBlank() ||
            attachments.singleOrNull()?.id != fileReadSource.item)) return
    conversationWindow.teamReview.invalidate()
    if (goalOverride == null && handleConversationGoal(conversation, goal,
            attachments.isNotEmpty() || explicitMembers.isNotEmpty())) return
    if (healthCareSubmission == null && conversation.globalTopicKey.startsWith(HealthCareDiscussionPolicy.TOPIC_PREFIX)) {
        healthCareDiscussion.confirm(conversation, goal, attachments) { approved ->
            if (isSubmissionCancelled()) return@confirm
            if (goalOverride == null && agentGoalInput.text?.toString()?.trim() != goal) return@confirm
            submitAgentGoal(voiceTraceId, pendingVoiceDedupeKey, conversation.id, goalOverride,
                attachmentsOverride, displayGoalOverride, onTurnCreated, isSubmissionCancelled, approved)
        }
        return
    }
    // Only the user's composer/dictation may choose a new execution destination.
    // Never promote model-generated overrides, screen contents or file recovery text.
    val ordinaryInput = voiceRoute == null && healthCareSubmission == null && fileReadSource == null &&
        (goalOverride == null || userDictation || voiceTraceId.isNotBlank()) &&
        this !is ScreenAssistantChatActivity && conversation.globalTopicKey.isBlank()
    val delegation = if (ordinaryInput && collaborationInput == null) {
        AgentCodexDelegation.parse(goal, explicitMembers)
    } else null
    val directVoice = voiceRoute?.direct == true || delegation != null
    if (!directVoice && !ensureCollaborationLoaded(conversation.id) {
        if (goalOverride != null || (agentTranscriptStore.activeConversation().id == conversation.id &&
            agentGoalInput.text?.toString()?.trim() == goal)) {
            submitAgentGoal(voiceTraceId, pendingVoiceDedupeKey, pendingVoiceConversationId, goalOverride,
                attachmentsOverride, displayGoalOverride, onTurnCreated, isSubmissionCancelled, healthCareSubmission, fileReadSource,
                voiceRoute, voiceWritten, userDictation, collaborationInput)
        }
    }) return
    val pinnedGroup = CollaborationGroupStore.cached(conversation.id)?.takeIf { !directVoice && it.confirmedDesktopTurn.isNotBlank() }
    if (collaborationInput == null && ordinaryInput && !directVoice && pinnedGroup == null && goalOverride == null &&
        voiceTraceId.isBlank() && attachments.isEmpty() && explicitMembers.isEmpty() &&
        offerCollaborationGoal(conversation, goal)) return
    if (collaborationInput == null && !directVoice && pinnedGroup == null && goalOverride == null && handleAutoGoalTeam(conversation, goal,
            attachments.isNotEmpty() || explicitMembers.isNotEmpty())) return
    if (pinnedGroup != null) {
        val refusal = when {
            !PinnedDesktopTeam.ordinary(conversation) || goalOverride != null || healthCareSubmission != null ||
                fileReadSource != null || voiceTraceId.isNotBlank() || pendingVoiceDedupeKey.isNotBlank() ||
                this is ScreenAssistantChatActivity || runtimePlaintextCleared ||
                getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false -> R.string.desktop_team_unavailable
            attachments.isNotEmpty() || explicitMembers.isNotEmpty() -> R.string.auto_goal_team_extras
            PinnedDesktopFollowup.intent(goal) == null && !PinnedDesktopTeam.eligibleObjective(goal) -> R.string.auto_goal_team_health
            else -> null
        }
        if (refusal != null) {
            Toast.makeText(this, refusal, Toast.LENGTH_LONG).show()
            return
        }
    }
    val selectedMembers = if (directVoice) emptyList() else collaborationRequestedMembers(conversation.id, explicitMembers, goalOverride == null)
    if (collaborationInput != null && (pinnedGroup != null || selectedMembers.size < 2 ||
            selectedMembers.any { it.collaborationGroupId != conversation.id })) {
        Toast.makeText(this, R.string.collaboration_no_active_members, Toast.LENGTH_LONG).show()
        return
    }
    val requestedMembers = collaborationInput?.select(selectedMembers) ?: selectedMembers
    if (!directVoice && pinnedGroup == null && healthCareSubmission == null && goalOverride == null && attachments.isEmpty() && conversation.globalTopicKey.isBlank()) {
        if (CollaborationGroupStore.cached(conversation.id) != null || requestedMembers.isNotEmpty()) {
            if (offerPrivateLabQuery(conversation.id, goal)) return
        } else if (submitLocalHealthQuery(conversation.id, goal)) return
    }
    if (fileReadSource != null && requestedMembers.isNotEmpty()) {
        Toast.makeText(this, R.string.agent_file_group_unavailable, Toast.LENGTH_SHORT).show()
        return
    }
    if (!directVoice && CollaborationGroupStore.cached(conversation.id)?.members?.isNotEmpty() == true && requestedMembers.isEmpty()) {
        Toast.makeText(this, R.string.collaboration_no_active_members, Toast.LENGTH_LONG).show()
        return
    }
    if (requestedMembers.size > CollaborationGroup.MAX_MEMBERS) {
        Toast.makeText(this, getString(R.string.collaboration_dispatch_limit, CollaborationGroup.MAX_MEMBERS), Toast.LENGTH_LONG).show()
        return
    }
    if (voiceRoute != null && (pinnedGroup != null || requestedMembers.isNotEmpty())) return
    val turnId = if (delegation != null) VoiceTaskRoute.newDirectTurn()
        else healthCareSubmission?.grant?.turnId ?: voiceRoute?.newTurn(composerFiles != null) ?: UUID.randomUUID().toString()
    if (healthCareSubmission != null && (healthCareSubmission.grant.conversationId != conversation.id ||
            healthCareSubmission.question != goal)) return
    val submittedModel = AgentModelSelectionSettings.selection(this, conversation.id)
    if (delegation == null) AgentTurnReceipt.begin(this, conversation.id, turnId, submittedModel,
        voice = voiceTraceId.isNotBlank() || voiceRoute != null, voiceRoute = voiceRoute,
        allowVoiceRecall = voiceRoute != null && VoicePriorTask.allowed(conversation),
        agentInput = goal.takeIf { ordinaryInput && attachments.isEmpty() && requestedMembers.isEmpty() &&
            explicitMembers.isEmpty() && pinnedGroup == null }.orEmpty())
    onAgentTurnSubmitted(conversation.id, turnId, goal, attachments)
    if (fileReadSource != null) AgentTurnReceipt.bindFileRead(this, fileReadSource, turnId)
    onTurnCreated?.invoke(turnId)
    AgentStableAutoRouteStore.beginTurn(this, conversation.id, turnId)
    com.galaxyssi.chat.metrics.AgentLatencyTelemetry.beginTurn(turnId)
    agentVoiceConversation?.onTurnSubmitted(voiceTraceId, turnId, displayGoal)
    AppVoiceControlBridge.bindTurn(voiceTraceId, conversation.id, turnId)
    AgentTurnMentionRegistry.put(turnId, requestedMembers)
    val preparedContext = if (initialAgentHydrationPending || fileReadSource != null || pinnedGroup != null || voiceRoute != null || directVoice) {
        null
    } else {
        agentTranscriptStore.preparedContext(conversation.id)
    }
    preparedContext?.let { prepared -> agentContextBeforeTurn[turnId] = prepared }
    val cachedPriorVisualReference = if (!directVoice && pinnedGroup == null && voiceRoute == null && attachments.isEmpty()) {
        AgentConversationVisualContext.latest(preparedContext)
            ?: agentTranscriptWindow.takeIf { it.conversationId == conversation.id }?.let { window ->
                AgentConversationVisualContext.latest(window.entries)
            }
    } else {
        null
    }
    if (agentContextBeforeTurn.size > 2_000) {
        agentContextBeforeTurn.keys.take(400).forEach(agentContextBeforeTurn::remove)
    }
    if (voiceTraceId.isNotBlank()) {
        activeVoiceTraceId = voiceTraceId
        voiceTraceIdsByTurn[turnId] = voiceTraceId
        voiceTurnContextsByTraceId[voiceTraceId] = VoiceTurnContext(conversation.id, turnId)
        if (voiceTurnContextsByTraceId.size > 256) {
            voiceTurnContextsByTraceId.keys.take(64).forEach(voiceTurnContextsByTraceId::remove)
        }
    }
    voiceCoordinatorSession(voiceTraceId).takeIf(String::isNotBlank)?.let { sessionId ->
        voiceCoordinatorIdsByTurn[turnId] = sessionId
    }
    if (agentTranscriptStore.activeConversation().id == conversation.id && (voiceTraceId.isBlank() || agentTranscriptAutoFollow)) {
        conversationWindow.followLatestForSubmission(conversation.id)
        agentTranscriptAutoFollow = true
    }
    pendingAgentReplyIndicators[turnId] = PendingAgentReplyIndicator(
        conversationId = conversation.id,
        turnId = turnId,
        startedAtMillis = System.currentTimeMillis()
    )
    if (pendingAgentReplyIndicators.size > MAX_PENDING_AGENT_REPLY_INDICATORS) {
        pendingAgentReplyIndicators.values
            .sortedBy(PendingAgentReplyIndicator::startedAtMillis)
            .take(pendingAgentReplyIndicators.size - MAX_PENDING_AGENT_REPLY_INDICATORS)
            .forEach { pendingAgentReplyIndicators.remove(it.turnId, it) }
    }
    val attachmentLabel = when (attachments.size) {
        0 -> ""
        1 -> "[${attachments.first().displayName}]"
        else -> getString(R.string.agent_attachment_count, attachments.size)
    }
    if (voiceRoute == null && !directVoice) AgentTurnAttachmentRegistry.put(turnId, attachments)
    if (goalOverride == null) {
        agentGoalInput.setText("")
        agentInputAttachments.clear()
        renderAgentInputAttachments()
        agentGoalInput.clearFocus()
        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(agentGoalInput.windowToken, 0)
    } else if (voiceRoute == null && fileReadSource == null && attachmentsOverride != null && attachments.isNotEmpty()) {
        val consumedAttachmentIds = attachments.mapTo(hashSetOf(), AgentInputAttachment::id)
        if (agentInputAttachments.removeAll { it.id in consumedAttachmentIds }) {
            renderAgentInputAttachments()
        }
    }
    val baseGoal = if (AgentVisualTurnPolicy.imageOnly(goal, attachments)) ""
        else goal.ifBlank { getString(R.string.agent_attachment_default_goal) }
    agentTurnGoals[turnId] = displayGoal.ifBlank { attachmentLabel }.ifBlank { baseGoal }
    if (agentTurnGoals.size > 2_000) {
        agentTurnGoals.keys.take(400).forEach(agentTurnGoals::remove)
    }
    val submittedText = displayGoal.ifBlank { attachmentLabel }
    val modelReviewRevision = conversationWindow.teamReview.revision.takeIf {
        !directVoice && goalOverride == null && displayGoalOverride == null && voiceTraceId.isBlank() && pendingVoiceDedupeKey.isBlank() &&
            healthCareSubmission == null && fileReadSource == null && this !is ScreenAssistantChatActivity &&
            allowsModelTeamTurn(conversation, goal, attachments.isNotEmpty(), requestedMembers.isNotEmpty() ||
                explicitMembers.isNotEmpty() || CollaborationGroupStore.cached(conversation.id) != null)
    }
    // Storage requires a nonempty text field. Keep its filename label separate from an actual caption.
    val richOutputJson = AgentRichContentCodec.encode((composerFiles ?: attachments).map { file ->
        val block = file.richBlock()
        block.copy(metadata = block.metadata + ("input_caption" to displayGoal.isNotBlank().toString()))
    })
    agentSubmissionExecutor.execute {
        val previous = if (delegation == AgentCodexDelegation.PREVIOUS && attachments.isEmpty()) {
            runCatching {
                val entry = agentTranscriptStore.page(conversation.id).entries.lastOrNull {
                    it.role == AgentTranscriptRole.USER && (pendingVoiceDedupeKey.isEmpty() || it.dedupeKey != pendingVoiceDedupeKey)
                }
                if (entry != null && entry.textChunkCount > 0) agentTranscriptStore.fullEntry(entry.id) else entry
            }.getOrNull()
        } else null
        if (pendingVoiceDedupeKey.isNotBlank()) {
            agentTranscriptStore.upsert(
                AgentTranscriptRole.USER,
                submittedText,
                dedupeKey = pendingVoiceDedupeKey,
                conversationId = conversation.id,
                turnId = turnId,
                taskId = turnId,
                richOutputJson = richOutputJson
            )
        } else {
            agentTranscriptStore.append(
                AgentTranscriptRole.USER,
                submittedText,
                conversationId = conversation.id,
                turnId = turnId,
                taskId = turnId,
                richOutputJson = richOutputJson
            )
        }
        Log.i(
            "GalaxySSILatency",
            "agent_submit stage=user_persisted turn=${turnId.take(8)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - submissionStartedAt}"
        )
        if (pinnedGroup != null) {
            routePinnedDesktopFollowup(pinnedGroup, turnId, goal, isSubmissionCancelled)
            return@execute
        }
        fun notSent(reason: Int) {
            AgentTurnAttachmentRegistry.remove(turnId)
            AgentTurnMentionRegistry.remove(turnId)
            agentTranscriptStore.upsert(AgentTranscriptRole.ASSISTANT, getString(reason),
                dedupeKey = "delivery-failed:voice-$turnId", conversationId = conversation.id,
                turnId = turnId, taskId = turnId)
            AgentTurnReceipt.voicePhase(this, conversation.id, turnId, AgentPhase.FAILED)
            runOnUiThread {
                pendingAgentReplyIndicators.remove(turnId)
                agentVoiceConversation?.taskPhase(conversation.id, turnId, AgentPhase.FAILED)
                if (!isDestroyed && agentTranscriptStore.activeConversation().id == conversation.id)
                    refreshAgentTranscriptWindow(conversation.id)
            }
        }
        val route = if (delegation == null) voiceRoute else {
            val targets = runCatching {
                val preferred = explicitMembers.singleOrNull()?.agentId?.takeIf { it.endsWith(":codex") }
                    ?: submittedModel.targetId
                CodexVoiceLink.pairedTargets(applicationContext, preferred).filter { it.fullExecutor }
            }.getOrDefault(emptyList())
            val selected = targets.singleOrNull()?.directRoute()
            AgentTurnReceipt.begin(this, conversation.id, turnId, submittedModel,
                voice = userDictation || voiceTraceId.isNotBlank(), voiceRoute = selected)
            if (selected == null) {
                notSent(if (targets.isEmpty()) R.string.agent_codex_destination_missing
                    else R.string.agent_codex_destination_ambiguous)
                return@execute
            }
            selected
        }
        val phoneClock = voiceRoute?.takeUnless { it.direct || it.answerOnly }?.let { route ->
            VoiceTimerIntent.parse(route.target, goal, attachments.isNotEmpty())
                ?.bind(AgentDeviceOperationStore(applicationContext).timers(conversation.id))
                ?: VoiceClockIntent.parse(route.target, goal, attachments.isNotEmpty())?.action()
        }
        val voiceGoal = if (route != null && attachments.isNotEmpty()) {
            val manifest = runCatching {
                VoiceTaskFiles.stage(applicationContext, conversation.id, turnId, attachments, voiceWritten)
            }.getOrElse {
                notSent(R.string.voice_task_file_failed)
                return@execute
            }
            AgentVisualTurnPolicy.goalWithAttachmentEvidence(goal, attachments, manifest)
        } else if (delegation != null) {
            delegation.instruction(goal, conversation.id, previous) ?: run {
                notSent(R.string.agent_codex_previous_missing)
                return@execute
            }
        } else goal
        val priorVisualReference = if (route == null && attachments.isEmpty()) {
            cachedPriorVisualReference ?: AgentConversationVisualContext.latest(
                agentTranscriptStore.context(
                    conversationId = conversation.id,
                    excludeTurnId = turnId
                )
            )
        } else {
            null
        }
        val healthHistory = healthCareSubmission?.let { approved -> HealthCareStore(applicationContext).use { care ->
            HealthCareDiscussionPolicy.historyForGrant(agentTranscriptStore.context(conversation.id, excludeTurnId = turnId),
                approved.grant, care::discussionGrant)
        } }
        val reviewPin = if (modelReviewRevision != null && submittedModel.mode == AgentModelSelectionMode.MANUAL &&
            !AgentTaskRequirementAnalyzer.analyze(goal).localOnly)
            runCatching { PinnedCloudTeamAdmission.selectedRoute(applicationContext, submittedModel) }.getOrNull() else null
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (isSubmissionCancelled()) {
                if (route?.target == "desktop") {
                    AgentTurnAttachmentRegistry.remove(turnId)
                    VoiceDesktopStop.beforeDispatch(applicationContext, conversation.id, turnId)
                }
                return@runOnUiThread
            }
            if (route != null) {
                val mode = mobileNativeAgent.safetySettings().taskExecutionMode
                if (phoneClock != null && !PhoneAssistantTaskControl.isReadOnly(turnId) &&
                    AgentTaskExecutionModePolicy.resolve(goal, mode).mode != AgentTaskExecutionMode.PLAN_ONLY) {
                    agentVoiceConversation?.taskPhase(conversation.id, turnId, AgentPhase.EXECUTING)
                    executeDirectSystemAction(phoneClock, conversation.id, turnId)
                    return@runOnUiThread
                }
                // Consume only reviewed files that are still in this conversation's draft.
                if (composerFiles == null && attachments.isNotEmpty() && agentTranscriptStore.activeConversation().id == conversation.id &&
                    agentInputAttachments.removeAll(attachments.toSet())) renderAgentInputAttachments()
                executeConcurrentAgentGoal(
                    voiceGoal, AgentConversationContext(conversation.id, "", emptyList(), privateMode = true, trackingPaused = true),
                    conversation.id, turnId, deterministicAction = route.planner(submittedModel),
                    isSubmissionCancelled = isSubmissionCancelled,
                    executionMode = mode, voiceRoute = route
                )
                refreshAgentTranscriptWindow(conversation.id)
                return@runOnUiThread
            }
            if (fileReadSource != null) {
                agentContextBeforeTurn.remove(turnId)
                stageAgentGoalAttachments(goal, baseGoal, conversation, turnId, attachments,
                    isSubmissionCancelled = isSubmissionCancelled, isolatedFileRead = true)
                refreshAgentTranscriptWindow(conversation.id)
                return@runOnUiThread
            }
            if (healthCareSubmission != null) {
                if (healthHistory?.conversationId != conversation.id || !healthHistory.privateMode || !healthHistory.trackingPaused) {
                    pendingAgentReplyIndicators.remove(turnId)
                    Toast.makeText(this, R.string.health_care_discussion_expired, Toast.LENGTH_LONG).show()
                    refreshAgentTranscriptWindow(conversation.id)
                    return@runOnUiThread
                }
                executeConcurrentAgentGoal(
                    goal = HealthCareDiscussionPolicy.prompt(goal, healthCareSubmission.snapshot),
                    conversationContext = healthHistory,
                    conversationId = conversation.id,
                    turnId = turnId,
                    deterministicAction = healthCareSubmission.action,
                    executionMode = AgentTaskExecutionMode.AUTO_COMPLETE,
                    isSubmissionCancelled = isSubmissionCancelled,
                    approvedHealthDiscussion = true
                )
                refreshAgentConversationHeader()
                refreshAgentTranscriptWindow(conversation.id)
                return@runOnUiThread
            }
            if (pendingVoiceDedupeKey.isNotBlank() &&
                agentTranscriptWindow.conversationId == conversation.id
            ) {
                agentTranscriptWindow.entries
                    .filter { it.dedupeKey == pendingVoiceDedupeKey }
                    .map(AgentTranscriptEntry::id)
                    .forEach(agentTranscriptWindow::remove)
            }
            prepareAgentTurnContent(conversation.id, turnId, baseGoal, attachments) { contentGoal, contentAttachments, contentCancelled ->
                val cancelled = { isSubmissionCancelled() || contentCancelled() }
                if (cancelled()) return@prepareAgentTurnContent
                val priorReference = priorVisualReference.takeIf { contentGoal == baseGoal }
                if (contentAttachments.isEmpty() && priorReference == null) {
                    if (modelReviewRevision != null && contentGoal == goal && priorVisualReference == null) {
                        conversationWindow.teamReview.bind(modelReviewRevision, conversation.id, turnId, reviewPin)
                    }
                    continueAgentGoalSubmission(
                        goal = contentGoal,
                        conversationId = conversation.id,
                        turnId = turnId,
                        originalGoal = goal,
                        isSubmissionCancelled = cancelled
                    )
                } else {
                    stageAgentGoalAttachments(
                        goal = goal,
                        baseGoal = contentGoal,
                        conversation = conversation,
                        turnId = turnId,
                        attachments = contentAttachments,
                        priorVisualReference = priorReference,
                        isSubmissionCancelled = cancelled
                    )
                }
                Log.i(
                    "GalaxySSILatency",
                    "agent_submit stage=route_scheduled turn=${turnId.take(8)} " +
                        "elapsed_ms=${SystemClock.elapsedRealtime() - submissionStartedAt}"
                )
            }
            refreshGlobalAgentCognition()
            refreshAgentConversationHeader()
            refreshAgentTranscriptWindow(conversation.id)
        }
        if (!conversation.privateMode && !conversation.trackingPaused) AgentLearningAnalyzer.correctionFeedback(displayGoal)?.let { feedback ->
            agentRunRecorder.addFeedback(conversation.id, feedback)?.let { correctedRun ->
                agentLearningEngine.observeFeedback(correctedRun, agentRunRecorder.recentRuns())
            }
        }
    }
}

internal fun MainActivity.stageAgentGoalAttachments(
    goal: String,
    baseGoal: String,
    conversation: AgentConversation,
    turnId: String,
    attachments: List<AgentInputAttachment>,
    priorVisualReference: AgentConversationVisualReference? = null,
    isSubmissionCancelled: () -> Boolean = { false },
    isolatedFileRead: Boolean = false
) {
    thread(name = "galaxyssi-agent-attachments") {
        if (isSubmissionCancelled()) return@thread
        if (isolatedFileRead && (attachments.size != 1 || priorVisualReference != null)) return@thread
        val executionAttachments = if (attachments.isNotEmpty()) {
            attachments
        } else {
            priorVisualReference?.let { reference ->
                AgentAttachmentWorkspaceStager.restore(
                    applicationContext,
                    conversation.id,
                    reference.turnId,
                    reference.blocks
                ).map { it.copy(historicalSourceTurnId = reference.turnId) }
            }.orEmpty()
        }
        if (executionAttachments.isEmpty()) {
            runOnUiThread {
                if (isSubmissionCancelled()) return@runOnUiThread
                continueAgentGoalSubmission(
                    goal = baseGoal,
                    conversationId = conversation.id,
                    turnId = turnId,
                    originalGoal = goal,
                    isSubmissionCancelled = isSubmissionCancelled
                )
            }
            return@thread
        }
        AgentTurnAttachmentRegistry.put(turnId, executionAttachments)
        val staged = runCatching {
            AgentAttachmentWorkspaceStager.stage(
                applicationContext,
                conversation.id,
                turnId,
                executionAttachments
            )
        }.getOrDefault(emptyList())
        val attachmentManifest = buildString {
            executionAttachments.forEach { attachment ->
                if (attachment.isHistoricalReference) {
                    append(AgentVisualTurnPolicy.historyLabel(attachment.historicalSourceTurnId)).append('\n')
                }
                append("- ").append(attachment.displayName)
                append(" (").append(attachment.mimeType).append(", ")
                append(AgentInputAttachment.humanSize(attachment.sizeBytes)).append(")\n")
            }
            if (staged.isNotEmpty()) {
                append("Phone project paths:\n")
                staged.forEach { item ->
                    append("- ").append(item.relativePath)
                        .append(" | sha256=").append(item.sha256).append("\n")
                }
            }
        }
        val executionGoal = AgentVisualTurnPolicy.goalWithAttachmentEvidence(
            baseGoal, executionAttachments,
            AgentUntrustedEvidenceBoundary.wrapText(
                "attachment_manifest",
                "${conversation.id}/$turnId",
                attachmentManifest
            )
        )
        if (isolatedFileRead) {
            if (!isSubmissionCancelled()) executeConcurrentAgentGoal(executionGoal,
                AgentConversationContext(conversation.id, "", emptyList(), conversation.privateMode, trackingPaused = true),
                conversation.id, turnId, deterministicAction = attachmentConnectorAction(executionGoal, conversation.id),
                isSubmissionCancelled = isSubmissionCancelled, isolatedFileRead = true)
            return@thread
        }
        runOnUiThread {
            if (isSubmissionCancelled()) return@runOnUiThread
            continueAgentGoalSubmission(
                executionGoal,
                conversation.id,
                turnId,
                forcedAction = if (staged.isEmpty() && executionAttachments.any { !it.isHistoricalReference })
                    attachmentConnectorAction(executionGoal, conversation.id)
                    ?.let { PhoneAssistantTaskControl.bindReadOnlyScope(it, turnId) } else null,
                originalGoal = goal,
                isSubmissionCancelled = isSubmissionCancelled
            )
        }
        if (goal.isNotBlank() && !conversation.privateMode && !conversation.trackingPaused) {
            executionAttachments.filterNot { attachment ->
                ScreenAssistantPageStore(applicationContext).owns(attachment.uri) ||
                    attachment.mimeType.startsWith("image/") ||
                    attachment.mimeType.startsWith("video/") ||
                    attachment.mimeType.startsWith("audio/")
            }.forEach { attachment ->
                runCatching { AgentKnowledgeImporter(applicationContext).importDocument(attachment.uri) }
            }
        }
    }
}

internal fun MainActivity.attachmentConnectorAction(goal: String, conversationId: String): AgentAction? {
    val targets = AppStoreAgentConnectorRegistry(this).availableTargets()
    val selection = AgentModelSelectionSettings.selection(this, conversationId)
    val target = if (selection.mode == AgentModelSelectionMode.MANUAL) {
        AgentModelSelectionPolicy.selectedTarget(selection, targets)
    } else AgentStableAutoRouteStore.target(this, conversationId, targets)
    if (target == null) return null
    return AgentAction(
        id = "attachment-${target.id}",
        kind = AgentActionKind.CALL_CONNECTOR,
        target = target.title,
        risk = AgentRisk.LOW,
        status = AgentActionStatus.PENDING_CONFIRMATION,
        description = "Process the attached input with ${target.title}",
        parameters = buildMap {
            put("connector_id", target.id)
            put("prompt", goal)
            if (selection.mode == AgentModelSelectionMode.MANUAL) {
                put("manual_target_locked", "true")
                put("manual_model_id", selection.modelId)
                put("agent_model_id", selection.modelId)
                put("agent_reasoning_effort", selection.reasoningEffort.wireValue)
            }
        },
        requiresConfirmation = false
    )
}

internal fun MainActivity.continueAgentGoalSubmission(
    goal: String,
    conversationId: String,
    turnId: String,
    forcedAction: AgentAction? = null,
    originalGoal: String = goal,
    executionModeOverride: AgentTaskExecutionMode? = null,
    isSubmissionCancelled: () -> Boolean = { false },
    collaborationChecked: Boolean = false,
    scheduleChecked: Boolean = false
) {
    if (isSubmissionCancelled()) return
    if (!scheduleChecked && forcedAction == null && AgentTurnAttachmentRegistry.current(turnId).isEmpty() &&
        (AgentDeviceIntent.exactTimerSeconds(originalGoal) != null || AgentDeviceIntent.followup(originalGoal) != null ||
            VoiceTimerIntent.qualifiedControl(originalGoal) != null)) {
        agentRoutingExecutor.execute {
            if (isSubmissionCancelled()) return@execute
            if (handleConversationDeviceOperation(originalGoal, conversationId, turnId)) {
                agentContextBeforeTurn.remove(turnId)
                AgentTurnMentionRegistry.remove(turnId)
            } else runOnUiThread {
                continueAgentGoalSubmission(goal, conversationId, turnId, forcedAction, originalGoal,
                    executionModeOverride, isSubmissionCancelled, collaborationChecked, scheduleChecked = true)
            }
        }
        return
    }
    if (!collaborationChecked && forcedAction == null &&
        CollaborationGroupStore.cached(conversationId)?.members?.isNotEmpty() == true &&
        AgentTurnAttachmentRegistry.current(turnId).isEmpty() && !AgentLocalControlCommandPolicy.matches(goal)) {
        routeCollaborationFollowup(conversationId, turnId, goal, isSubmissionCancelled) {
            continueAgentGoalSubmission(goal, conversationId, turnId, forcedAction, originalGoal,
                executionModeOverride, isSubmissionCancelled, collaborationChecked = true, scheduleChecked = true)
        }
        return
    }
    val routingStartedAt = SystemClock.elapsedRealtime()
    val voiceTraceId = voiceTraceIdsByTurn[turnId].orEmpty()
    VoiceLatencyTelemetry.record(
        this,
        voiceTraceId,
        VoiceTraceEvents.ROUTE_STARTED,
        once = true
    )
    val taskExecutionMode = executionModeOverride
        ?: AgentTaskExecutionModePolicy.resolve(
            originalGoal.ifBlank { goal },
            mobileNativeAgent.safetySettings().taskExecutionMode
        ).mode
    val hasRequestedMembers = AgentTurnMentionRegistry.peek(turnId).isNotEmpty()
    val explicitMultiAgentRequest = AgentExplicitMultiAgentIntentPolicy.matches(
        originalGoal.ifBlank { goal }
    )
    val localAgentControlCommand = AgentLocalControlCommandPolicy.matches(goal)
    val doorRequest = originalGoal.takeIf {
        !hasRequestedMembers && !explicitMultiAgentRequest &&
            it.length <= 80 && AgentTurnAttachmentRegistry.get(turnId).isEmpty()
    }
    val doorConfiguration = doorRequest?.let { DoorAccessNativeTool.configuration(this, agentSkillRuntime) }
    val doorCommand = doorRequest?.let { doorConfiguration?.parse(it) }
    if (doorRequest != null && doorCommand != null) {
        val listOnly = taskExecutionMode == AgentTaskExecutionMode.PLAN_ONLY && doorCommand is DoorAccessCommand.Open
        val configuration = requireNotNull(doorConfiguration)
        val action = requireNotNull(DoorAccessNativeTool.actionFor(doorRequest, turnId, configuration, this))
        agentContextBeforeTurn.remove(turnId)
        AgentTurnMentionRegistry.remove(turnId)
        AgentTurnAttachmentRegistry.remove(turnId)
        selectVoiceCoordinatorRoute(voiceTraceId, VoiceRouteKind.LOCAL_ACTION, "galaxyssi-mobile")
        voiceCoordinatorSession(voiceTraceId).takeIf(String::isNotBlank)?.let { sessionId ->
            dispatchVoiceCoordinator(VoiceInteractionEvent.LocalActionCompleted(sessionId))
            voiceCoordinatorIdsByTurn.remove(turnId)
        }
        val run = agentRunRecorder.begin(conversationId, originalGoal, activeSkillId = DoorAccessNativeTool.SKILL_ID)
        agentRunIdsByTurn[turnId] = run.runId
        DoorAccessNativeTool.authorize(conversationId, turnId, doorRequest, configuration, listOnly)
        executeDirectSystemAction(action, conversationId, turnId)
        return
    }
    if (
        !hasRequestedMembers &&
        !explicitMultiAgentRequest &&
        !localAgentControlCommand &&
        taskExecutionMode != AgentTaskExecutionMode.PLAN_ONLY &&
        handleAgentSkillCommand(goal, conversationId, turnId)
    ) return
    agentRoutingExecutor.execute {
        if (isSubmissionCancelled()) return@execute
        Log.i("GalaxySSILatency", "agent_route stage=worker_started turn=${turnId.take(8)} " +
            "queue_ms=${SystemClock.elapsedRealtime() - routingStartedAt}")
        if (initialAgentHydrationPending) {
            val hydrationWaitStartedAt = SystemClock.elapsedRealtime()
            initialAgentHydrationReady.await()
            Log.i(
                "GalaxySSILatency",
                "agent_route stage=hydration_ready turn=${turnId.take(8)} " +
                    "wait_ms=${SystemClock.elapsedRealtime() - hydrationWaitStartedAt}"
            )
        }
        val contextReadStartedAt = SystemClock.elapsedRealtime()
        if (isSubmissionCancelled()) return@execute
        val baseConversationContext = agentContextBeforeTurn.remove(turnId)
            ?: agentTranscriptStore.context(
                conversationId = conversationId,
                excludeTurnId = turnId
            )
        Log.i(
            "GalaxySSILatency",
            "agent_route stage=context_loaded turn=${turnId.take(8)} " +
                "read_ms=${SystemClock.elapsedRealtime() - contextReadStartedAt} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        val correctionContext = voiceCorrectionJournal.contextBlock(conversationId)
        val correctedConversationContext = if (correctionContext.isBlank()) {
            baseConversationContext
        } else {
            baseConversationContext.copy(
                summary = listOf(baseConversationContext.summary, correctionContext)
                    .filter(String::isNotBlank)
                    .joinToString("\n\n")
            )
        }
        val storedOperation = if (AgentSupervisedProjectContinuationPolicy.wantsContext(originalGoal) &&
            !PhoneAssistantTaskControl.isReadOnly(turnId)) AgentDeviceOperationStore(applicationContext).get(conversationId) else null
        val pendingOperation = AgentSupervisedProjectContinuationPolicy.scopedOperation(correctedConversationContext, storedOperation)
        val localConversationContext = if (pendingOperation == null) correctedConversationContext else
            correctedConversationContext.copy(summary = listOf(correctedConversationContext.summary, pendingOperation.context())
                .filter(String::isNotBlank).joinToString("\n"))
        val turnAttachments = AgentTurnAttachmentRegistry.get(turnId)
        val clarification = if (AgentTurnMentionRegistry.peek(turnId).firstOrNull()?.collaborationGoalInput != null)
            AgentClarificationDecision(AgentClarificationMode.EXECUTE) else AgentClarificationPolicy.decide(
            goal = originalGoal,
            hasAttachments = turnAttachments.isNotEmpty(),
            hasConversationContext = localConversationContext.summary.isNotBlank() ||
                localConversationContext.turns.isNotEmpty(),
            preferenceMode = mobileNativeAgent.preferenceMode()
        )
        if (clarification.mode == AgentClarificationMode.ASK_LOCALLY) {
            AgentTurnMentionRegistry.remove(turnId)
            agentTranscriptStore.append(
                AgentTranscriptRole.ASSISTANT,
                agentClarificationQuestion(clarification.question),
                dedupeKey = "clarification:$turnId",
                conversationId = conversationId,
                turnId = turnId,
                taskId = turnId
            )
            AgentTurnAttachmentRegistry.remove(turnId)
            Log.d(
                "GalaxySSIAgent",
                "clarification_completed turn=${turnId.take(8)} question=${clarification.question.name}"
            )
            runOnUiThread { refreshAgentTranscriptWindow(conversationId) }
            return@execute
        }
        var executionGoal = if (clarification.mode == AgentClarificationMode.ASK_WITH_MODEL &&
            !AgentVisualTurnPolicy.imageOnly(originalGoal, turnAttachments)) {
            buildString {
                append(getString(R.string.agent_attachment_default_goal))
                if (turnAttachments.isNotEmpty()) {
                    append("\nAttachment names: ")
                    append(turnAttachments.joinToString(", ") { it.displayName })
                }
            }
        } else {
            goal
        }
        AgentSupervisedProjectContinuationPolicy.mergedGoal(
            latestRequest = originalGoal.ifBlank { executionGoal },
            conversationContext = localConversationContext,
            independentRequest = PhoneAssistantTaskControl.isReadOnly(turnId),
            operation = storedOperation
        )?.let { resumedGoal ->
            executionGoal = resumedGoal
            clearSupersededAgentFailureEntries(conversationId)
            Log.i(
                "GalaxySSIAgent",
                "restored supervised phone project context turn=${turnId.take(8)}"
            )
        }
        val activeTurn = if (taskExecutionMode == AgentTaskExecutionMode.PLAN_ONLY ||
            PhoneAssistantTaskControl.isReadOnly(turnId)) {
            null
        } else {
            activeAgentTurnForConversation(conversationId, turnId)
        }
        val activeTurnDecision = activeTurn?.let { active ->
            AgentActiveTurnPolicy.decide(
                request = originalGoal.ifBlank { executionGoal },
                activeGoal = active.state.currentGoal,
                hasNewAttachments = turnAttachments.isNotEmpty()
            )
        }
        if (
            activeTurn != null &&
            activeTurnDecision?.disposition == AgentActiveTurnDisposition.INTERRUPT
        ) {
            AgentTurnMentionRegistry.remove(turnId)
            interruptActiveAgentTurn(activeTurn, conversationId, turnId)
            return@execute
        }
        var interventionDisposition = ""
        var activeDesktopSteerAction: AgentAction? = null
        if (
            activeTurn != null &&
            activeTurnDecision?.disposition == AgentActiveTurnDisposition.STEER
        ) {
            if (activeTurn.isDesktopTask) {
                interventionDisposition = "steer"
                activeDesktopSteerAction = activeTurn.state.plan
                    ?.actions
                    ?.lastOrNull { it.kind == AgentActionKind.CALL_CONNECTOR }
                    ?.let { previous ->
                        previous.copy(
                            id = "steer-$turnId",
                            status = AgentActionStatus.PENDING_CONFIRMATION,
                            description = previous.description,
                            parameters = previous.parameters + ("prompt" to executionGoal),
                            requiresConfirmation = false,
                            result = "",
                            evidence = ""
                        )
                    }
            } else {
                interventionDisposition = "supersede"
                cancelActiveAgentTurn(activeTurn, turnId)
                executionGoal = AgentActiveTurnPolicy.supersedingGoal(
                    activeGoal = activeTurn.state.currentGoal,
                    intervention = executionGoal,
                    kind = activeTurnDecision.interventionKind
                )
            }
        }
        val modelExecutionSiteDecisionRequired =
            !hasRequestedMembers &&
            !PhoneAssistantTaskControl.isReadOnly(turnId) &&
            AgentSupervisedProjectRoutingPolicy.requiresModelDirectedExecution(
                executionGoal,
                localConversationContext
            ) && activeDesktopSteerAction == null
        if (
            !hasRequestedMembers &&
            !explicitMultiAgentRequest &&
            !localAgentControlCommand &&
            !modelExecutionSiteDecisionRequired &&
            taskExecutionMode != AgentTaskExecutionMode.PLAN_ONLY
        ) {
            AgentFastLocalResponse.reply(executionGoal, localConversationContext)?.let { response ->
                if (AgentResponseSelfCheck.evaluate(executionGoal, response).accepted) {
                    selectVoiceCoordinatorRoute(
                        voiceTraceId,
                        VoiceRouteKind.LOCAL_ACTION,
                        "galaxyssi-mobile"
                    )
                    agentTranscriptStore.append(
                        AgentTranscriptRole.ASSISTANT,
                        response,
                        dedupeKey = "fast-local:$turnId",
                        conversationId = conversationId,
                        turnId = turnId,
                        taskId = turnId
                    )
                    voiceCoordinatorSession(voiceTraceId).takeIf(String::isNotBlank)?.let { sessionId ->
                        dispatchVoiceCoordinator(VoiceInteractionEvent.LocalActionCompleted(sessionId))
                        voiceCoordinatorIdsByTurn.remove(turnId)
                    }
                    Log.d("GalaxySSIAgent", "fast_local_completed turn=${turnId.take(8)}")
                    runOnUiThread { refreshAgentTranscriptWindow(conversationId) }
                    return@execute
                }
                Log.w("GalaxySSIAgent", "fast_local_response_self_check_failed turn=${turnId.take(8)}")
            }
        }
        val routeSelectionGoal = executionGoal
        val routeSelectionFuture = if (
            !hasRequestedMembers &&
            !explicitMultiAgentRequest &&
            taskExecutionMode != AgentTaskExecutionMode.PLAN_ONLY &&
            !localAgentControlCommand &&
            !modelExecutionSiteDecisionRequired &&
            forcedAction == null &&
            !AgentScreenObservationPolicy.requiresObservation(routeSelectionGoal)
        ) {
            agentRouteSelectionExecutor.submit<AgentAction?> {
                deterministicSystemActionFor(routeSelectionGoal, localConversationContext)
            }
        } else {
            null
        }
        val conversationContext = if (modelExecutionSiteDecisionRequired) {
            // Project execution already receives the durable conversation summary,
            // recent turns, project ledger and tool observations. Loading the whole
            // personal world model here blocks the foreground route and duplicates
            // context without improving the next executable decision.
            localConversationContext.copy(globalContext = "")
        } else {
            globalSuperAgentRuntime.augmentContext(localConversationContext, executionGoal)
        }
        Log.i(
            "GalaxySSILatency",
            "agent_route stage=context_augmented turn=${turnId.take(8)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        val skillMatch = if (
            hasRequestedMembers ||
                explicitMultiAgentRequest ||
                localAgentControlCommand ||
                modelExecutionSiteDecisionRequired ||
                taskExecutionMode == AgentTaskExecutionMode.PLAN_ONLY
        ) {
            null
        } else {
            val doorSkill = agentSkillRuntime.list(enabledOnly = true)
                .filter { installation ->
                    installation.id == DoorAccessNativeTool.SKILL_ID &&
                        installation.autoInvoke &&
                        DoorAccessNativeTool.configuration(installation.manifest)?.parse(executionGoal) != null
                }.maxByOrNull { it.installedAtMillis }
            if (doorSkill != null) {
                AgentSkillMatch(doorSkill, 1.0, mapOf("request" to executionGoal), explicit = true)
            } else {
                agentSkillMatcher.match(executionGoal)
            }
        }
        Log.i(
            "GalaxySSILatency",
            "agent_route stage=skill_matched turn=${turnId.take(8)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        val requestedForcedAction = if (
            hasRequestedMembers ||
                localAgentControlCommand ||
                modelExecutionSiteDecisionRequired ||
                taskExecutionMode == AgentTaskExecutionMode.PLAN_ONLY
        ) {
            null
        } else {
            forcedAction ?: activeDesktopSteerAction
        }
        val resolvedForcedAction = requestedForcedAction?.let { action ->
            if (clarification.mode == AgentClarificationMode.ASK_WITH_MODEL) {
                action.copy(parameters = action.parameters + ("prompt" to executionGoal))
            } else {
                action
            }
        }
        val deterministicAction = if (
            hasRequestedMembers ||
            explicitMultiAgentRequest ||
            localAgentControlCommand ||
            modelExecutionSiteDecisionRequired ||
            (resolvedForcedAction == null && skillMatch?.installation?.id == DoorAccessNativeTool.SKILL_ID)
        ) {
            null
        } else {
            resolvedForcedAction
                ?: routeSelectionFuture?.let { future ->
                    runCatching { future.get() }
                        .onFailure { error ->
                            Log.w("GalaxySSILatency", "agent_route preselection_failed", error)
                        }
                        .getOrNull()
                }
                ?: deterministicSystemActionFor(executionGoal, conversationContext)
        }
        Log.i(
            "GalaxySSILatency",
            "agent_route stage=action_resolved turn=${turnId.take(8)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        Log.d(
            "GalaxySSIAgent",
            "route_resolved turn=${turnId.take(8)} tool=${deterministicAction?.parameters?.get("tool_id").orEmpty()} " +
                "action=${deterministicAction?.id.orEmpty()} skill=${skillMatch != null} " +
                "model_execution_site=$modelExecutionSiteDecisionRequired " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        if (isSubmissionCancelled()) return@execute
        val run = agentRunRecorder.begin(
            conversationId = conversationId,
            request = executionGoal,
            activeSkillId = if (deterministicAction == null) skillMatch?.installation?.id.orEmpty() else ""
        )
        Log.i(
            "GalaxySSILatency",
            "agent_route stage=run_recorded turn=${turnId.take(8)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        val selectedRouteAction = resolvedForcedAction ?: deterministicAction
        val selectedAgentId = selectedRouteAction
            ?.parameters?.get("connector_id")
            .orEmpty()
            .ifBlank { "galaxyssi-mobile" }
        if (selectedRouteAction != null) {
            if (selectedAgentId != "galaxyssi-mobile") {
                if (selectedRouteAction.parameters[AGENT_TEAM_SPEC_PARAMETER].isNullOrBlank()) {
                    AgentStableAutoRouteStore.recordDispatch(this, conversationId, turnId, selectedAgentId)
                }
                updateAgentExecutionTarget(
                    conversationId = conversationId,
                    connectorId = selectedAgentId,
                    fallbackTarget = selectedRouteAction.target
                )
            }
            selectVoiceCoordinatorRoute(
                voiceTraceId,
                if (selectedAgentId == "galaxyssi-mobile") {
                    VoiceRouteKind.LOCAL_ACTION
                } else {
                    VoiceRouteKind.REMOTE_AGENT
                },
                selectedAgentId
            )
        }
        VoiceLatencyTelemetry.record(
            this,
            voiceTraceId,
            VoiceTraceEvents.ROUTE_SELECTED,
            mapOf(
                "agent_provider" to selectedAgentId.substringAfterLast(':'),
                "execution_mode" to taskExecutionMode.wireValue
            ),
            once = true
        )
        agentRunIdsByTurn[turnId] = run.runId
        val backgroundDirectAction = selectedRouteAction?.takeIf { action ->
            action.canBypassAgentReasoningLoop() &&
                !AgentDirectExecutionPolicy.requiresUiThread(action)
        }
        backgroundDirectAction?.let { action ->
            Log.d(
                "GalaxySSIAgent",
                "route_direct turn=${turnId.take(8)} action=${action.id}"
            )
            executeDirectSystemAction(
                action = action,
                conversationId = conversationId,
                turnId = turnId,
                conversationContext = conversationContext,
                goal = executionGoal,
                executionMode = taskExecutionMode
            )
        }
        val createdEventPayload: AgentNativeJsonObject =
            if (activeTurn != null && interventionDisposition.isNotBlank()) {
                mapOf(
                    "task_disposition" to interventionDisposition,
                    "active_turn_id" to activeTurn.turnId,
                    "intervention_kind" to activeTurnDecision
                        ?.interventionKind
                        ?.name
                        .orEmpty()
                        .lowercase(Locale.ROOT)
                )
            } else {
                emptyMap()
            }
        appendRunControlEvents(
            run = run,
            messageId = turnId,
            taskId = turnId,
            agentId = selectedAgentId,
            events = listOf(
                AgentRunControlEventType.RUN_CREATED to createdEventPayload,
                AgentRunControlEventType.RUN_STARTED to emptyMap()
            )
        )
        Log.i(
            "GalaxySSILatency",
            "agent_route stage=run_events_recorded turn=${turnId.take(8)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        Log.d(
            "GalaxySSIAgent",
            "run_recorded turn=${turnId.take(8)} elapsed_ms=${SystemClock.elapsedRealtime() - routingStartedAt}"
        )
        if (isSubmissionCancelled()) return@execute
        when {
            backgroundDirectAction != null -> Unit
            resolvedForcedAction != null -> {
                Log.d(
                    "GalaxySSIAgent",
                    "route_forced_connector turn=${turnId.take(8)} action=${resolvedForcedAction.id}"
                )
                executeConcurrentAgentGoal(
                    executionGoal,
                    conversationContext,
                    conversationId,
                    turnId,
                    resolvedForcedAction,
                    taskExecutionMode,
                    isSubmissionCancelled
                )
            }
            deterministicAction != null && deterministicAction.canBypassAgentReasoningLoop() -> {
                Log.d(
                    "GalaxySSIAgent",
                    "route_direct turn=${turnId.take(8)} action=${deterministicAction.id}"
                )
                if (AgentDirectExecutionPolicy.requiresUiThread(deterministicAction)) {
                    runOnUiThread {
                        executeDirectSystemAction(
                            action = deterministicAction,
                            conversationId = conversationId,
                            turnId = turnId,
                            conversationContext = conversationContext,
                            goal = executionGoal,
                            executionMode = taskExecutionMode
                        )
                    }
                } else {
                    executeDirectSystemAction(
                        action = deterministicAction,
                        conversationId = conversationId,
                        turnId = turnId,
                        conversationContext = conversationContext,
                        goal = executionGoal,
                        executionMode = taskExecutionMode
                    )
                }
            }
            deterministicAction != null -> {
                Log.d(
                    "GalaxySSIAgent",
                    "route_protected turn=${turnId.take(8)} action=${deterministicAction.id}"
                )
                executeConcurrentAgentGoal(
                    executionGoal,
                    conversationContext,
                    conversationId,
                    turnId,
                    deterministicAction,
                    taskExecutionMode,
                    isSubmissionCancelled
                )
            }
            skillMatch != null &&
                executeMatchedSkill(
                    skillMatch,
                    conversationId,
                    turnId,
                    executionGoal,
                    conversationContext
                ) -> Unit
            else -> executeConcurrentAgentGoal(
                executionGoal,
                conversationContext,
                conversationId,
                turnId,
                executionMode = taskExecutionMode,
                isSubmissionCancelled = isSubmissionCancelled
            )
        }
    }
}

internal fun AgentAction.canBypassAgentReasoningLoop(): Boolean =
    kind != AgentActionKind.CALL_CONNECTOR &&
        AgentConfirmationPolicy.tier(this) == AgentConfirmationTier.DIRECT

internal fun MainActivity.clearSupersededAgentFailureEntries(conversationId: String) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        agentTaskLivenessExecutor.execute { clearSupersededAgentFailureEntries(conversationId) }
        return
    }
    val staleEntries = agentTranscriptStore.list(conversationId).filter { entry ->
        entry.dedupeKey.startsWith("task-watchdog:") ||
            entry.dedupeKey.startsWith("task-watchdog-timeout:") ||
            entry.dedupeKey.startsWith("agent-recovery:")
    }
    if (staleEntries.isEmpty()) return
    staleEntries.map(AgentTranscriptEntry::dedupeKey)
        .distinct()
        .forEach { dedupeKey ->
            agentTranscriptStore.deleteByDedupeKey(conversationId, dedupeKey)
        }
    runOnUiThread {
        if (agentTranscriptWindow.conversationId == conversationId) {
            staleEntries.map(AgentTranscriptEntry::id).forEach(agentTranscriptWindow::remove)
        }
        requestAgentTranscriptWindowRefresh(conversationId)
    }
}
