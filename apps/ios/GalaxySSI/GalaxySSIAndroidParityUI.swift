import AVFoundation
import Combine
import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct AgentReplyRuntimeIndex {
  private var remoteByKey: [String: AgentRemoteTaskStatusSnapshot] = [:]
  private var voiceByKey: [String: VoiceAgentRunSnapshot] = [:]

  init(remoteTasks: [AgentRemoteTaskStatusSnapshot], voiceRuns: [VoiceAgentRunSnapshot]) {
    for task in remoteTasks where !AgentRemoteTaskStatusPolicy.isTerminal(task.status) {
      bindRemote(task, key: Self.turnKey(task.conversationId, task.turnId))
      bindRemote(task, key: Self.turnKey(task.conversationId, task.taskId))
      if task.sourceMessageId > 0 {
        bindRemote(task, key: Self.sourceKey(String(task.sourceMessageId)))
      }
    }
    for run in voiceRuns {
      bindVoice(run, key: Self.turnKey(run.conversationId, run.turnId))
      bindVoice(run, key: Self.turnKey(run.conversationId, run.taskId))
      bindVoice(run, key: Self.sourceKey(run.sourceMessageId))
    }
  }

  func remoteTask(
    for message: ChatMessage,
    activeConversationId: String
  ) -> AgentRemoteTaskStatusSnapshot? {
    candidates(message: message, activeConversationId: activeConversationId, values: remoteByKey)
      .max { lhs, rhs in
        lhs.updatedAtMillis == rhs.updatedAtMillis
          ? lhs.id < rhs.id
          : lhs.updatedAtMillis < rhs.updatedAtMillis
      }
  }

  func voiceRun(
    for message: ChatMessage,
    activeConversationId: String
  ) -> VoiceAgentRunSnapshot? {
    candidates(message: message, activeConversationId: activeConversationId, values: voiceByKey)
      .max { lhs, rhs in
        lhs.updatedAtMillis == rhs.updatedAtMillis
          ? lhs.runId < rhs.runId
          : lhs.updatedAtMillis < rhs.updatedAtMillis
      }
  }

  private mutating func bindRemote(_ task: AgentRemoteTaskStatusSnapshot, key: String?) {
    guard let key else { return }
    if let existing = remoteByKey[key], existing.updatedAtMillis > task.updatedAtMillis { return }
    remoteByKey[key] = task
  }

  private mutating func bindVoice(_ run: VoiceAgentRunSnapshot, key: String?) {
    guard let key else { return }
    if let existing = voiceByKey[key], existing.updatedAtMillis > run.updatedAtMillis { return }
    voiceByKey[key] = run
  }

  private func candidates<Value>(
    message: ChatMessage,
    activeConversationId: String,
    values: [String: Value]
  ) -> [Value] {
    let conversationId = message.conversationId.ifBlank(activeConversationId)
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let turnId = message.turnId.trimmingCharacters(in: .whitespacesAndNewlines)
    return [
      Self.turnKey(conversationId, turnId),
      Self.sourceKey(Self.sourceId(message.remoteMessageId))
    ]
      .compactMap { $0 }
      .compactMap { values[$0] }
  }

  private static func turnKey(_ conversationId: String, _ turnId: String) -> String? {
    let conversation = conversationId.trimmingCharacters(in: .whitespacesAndNewlines)
    let turn = turnId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !conversation.isEmpty, !turn.isEmpty else { return nil }
    return "turn:\(conversation)\u{001f}\(turn)"
  }

  private static func sourceKey(_ sourceId: String) -> String? {
    let source = sourceId.trimmingCharacters(in: .whitespacesAndNewlines)
    return source.isEmpty ? nil : "source:\(source)"
  }

  private static func sourceId(_ remoteMessageId: String) -> String {
    let value = remoteMessageId.trimmingCharacters(in: .whitespacesAndNewlines)
    return value.hasPrefix("agent-stream-")
      ? String(value.dropFirst("agent-stream-".count))
      : value
  }
}

struct AgentHomeView: View {
  var onNavigateToMainTab: ((GalaxySSIMainTab) -> Void)? = nil
  var atlasHandoffToken: UUID? = nil

  @Environment(\.galaxySSIInterfaceLanguage) var interfaceLanguage
  @Environment(\.scenePhase) var scenePhase
  @State var homeVisible = false
  @StateObject var transcriptWindow = AgentTranscriptWindow()
  @StateObject var homeNativeCatalog = AgentHomeNativeCatalogLoader()
  @State var transcriptRuntimeCleared = false
  @State var committedTurnProgress = AgentCommittedTurnProgress()
  @State private var homeWindowFocused = false
  @State private var screenAssistantCapture = GalaxySSIScreenAssistantCapture.noWindow
  @State var agentUnreadCount = 0
  @State var replyUnreadRevision = 0
  @EnvironmentObject var store: GalaxySSIStore
  @EnvironmentObject var coordinator: MessageCoordinator
  @ObservedObject var voiceAgentRunRecovery = VoiceAgentRunRecoveryCoordinator.shared
  @StateObject var agentReplySpeechRuntime = AgentReplySpeechRuntime()
  @SceneStorage("galaxyssi.agent.draft") private var storedDraft = ""
  @State var teamDraftRevision = UUID()
  @StateObject var modelTeamReview = AgentLocalTeamReviewWindow()
  var draft: String {
    get { storedDraft }
    nonmutating set {
      if storedDraft != newValue { teamDraftRevision = UUID(); conversationalTeamLaunch = nil; modelTeamReview.invalidate() }
      storedDraft = newValue
    }
  }
  @State var attachments: [GalaxySSIDraftAttachment] = []
  @State var actionTrayPresented = false
  @State var voiceTranscriptionPending = false
  @SceneStorage("galaxyssi.agent.transcriptAutoFollow") var transcriptAutoFollow = true
  @State var transcriptShowLatestButton = false
  @State var pendingAgentSwipeDirection = ""
  @State var agentSwipeRequest = 0
  @State var transcriptContentMinY: CGFloat = 0
  @State var transcriptTopLoadTriggered = false
  @State var visibleAgentMessageLimit = 24
  @State var olderTranscriptAnchor: UUID?
  @State var retryingAgentMessageIDs: Set<UUID> = []
  @State var retryingAgentTaskIDs: Set<String> = []
  @State var timelineActionTaskIDsInFlight: Set<String> = []
  @State var pendingPrimaryActionTaskID: String?
  @State var fileImporterPresented = false
  @State var fileAttachmentOwner: String?
  @State var fileAttachmentRequest: UUID?
  @State var photoPickerPresented = false
  @State var photoAttachmentOwner: String?
  @State var screenshotPickerPresented = false
  @State var screenCaptureSourcePresented = false
  @State var screenPagePickerPresented = false
  @State var screenPageImportIsPDF = true
  @State var screenLinkPickerPresented = false
  @State var screenLinkWeChatOnly = false
  @State var screenLinkConversationID = ""
  @State var screenPageImportConversationID = ""
  @State var screenPageImportRequestID: UUID?
  @State var screenPageImportTask: Task<Void, Never>?
  @State var screenAssistantConversationID = ""
  @State var screenAssistantCompact = true
  @State var screenAssistantCollapsed = false
  @State var screenAssistantStartedAt: Date?
  @State var screenAssistantRunID: UUID?
  @State var screenAssistantOwnedTurns: [ChatMessage] = []
  @State var screenAssistantSubmissions: [UUID: Task<Void, Never>] = [:]
  @State var composerSubmissionID: UUID?
  @State var healthCareSubmission: GalaxySSIHealthCareComposerSubmission?
  @State var conversationGoalLaunch: AgentConversationGoalLaunch?
  @State var conversationalTeamLaunch: AgentConversationalTeamLaunch?
  @State var localLabLaunch: GalaxySSIHealthAgentLab.Launch?
  @State var localLabGroupRequest: GalaxySSIHealthAgentLab.Launch?
  @State var screenAssistantStopping = false
  @State var screenAssistantVoiceCancellationRequest = 0
  @State var agentVoiceCaptureDictationOnly = false
  @State var screenAssistantAttachmentIDs: Set<String> = []
  @State private var screenAssistantRecoveryRequests: Set<String> = []
  @State var cameraPickerPresented = false
  @State var cameraAttachmentOwner: String?
  @State var scanShortcutActive = false
  @State var scanSelectionRequestID = UUID()
  @State var pendingScannedAgentIDs: [String] = []
  @State var agentSessionsShortcutActive = false
  @State private var agentSettingsShortcutActive = false
  @State var agentPermissionsShortcutActive = false
  @State var agentModelSelectionShortcutActive = false
  @State var agentNativeToolsShortcutActive = false
  @State var agentMemoryShortcutActive = false
  @State var agentKnowledgeShortcutActive = false
  @State var agentScreenContextShortcutActive = false
  @State var agentInsightsShortcutActive = false
  @State var agentHealthShortcutActive = false
  @State private var conversationHubShortcutActive = false
  @State var contactsShortcutActive = false
  @State private var discoverShortcutActive = false
  @State var scanStatus = ""
  @State var scanStatusIsError = false
  @State var recentTasksShortcutActive = false
  @State var recentTaskForDetails: AgentTaskRecord?
  @State var attachmentError = ""
  @State var doorAccessLaunch: GalaxySSIDoorAccessView.Launch?
  @State var homeActionEditorSelection: GalaxySSIAgentRuntimeActionSelection?
  @State var composerFocusRequest = 0
  @StateObject var homeAudit = AgentHomeAuditLoader()
  @State var modelSelection = AgentModelSelection()
  @State var voiceAttachmentSnapshot: [GalaxySSIDraftAttachment] = []
  @State var voiceAppAnchor: VoiceAppCaptureAnchor?
  @State var voiceAppCaptureInvalidated = false
  @State var voicePendingAttachments: [GalaxySSIDraftAttachment] = []
  @State var agentVoiceDraftSnapshot: AgentVoiceDraftSnapshot?
  @State var runtimeArtifactPreview: GalaxySSIRuntimeArtifactPreview?
  @State var runtimeArtifactDocument: GalaxySSIRuntimeArtifactDocument?
  @State var runtimeArtifactExportPresented = false
  @State var runtimeArtifactExportFilename = ""
  @State var runtimeArtifactExportSourceURI = ""
  @State var runtimeArtifactError = ""
  @State var runtimeArtifactStatus = ""
  @State private var publicPageExportDocument: GalaxySSIPublicPageHTMLExportDocument?
  @State var publicPageExportPresented = false
  @State private var publicPageExportFilename = ""
  @State var richActionStatus = ""
  @State var recoveringAgentTaskIDs: Set<String> = []
  @State var approvalActionsInFlight: Set<String> = []
  @State var cancellingRemoteTaskIDs: Set<String> = []
  @State var cancellingVoiceRunIDs: Set<String> = []
  @State var pendingHighRiskApprovalTask: AgentTaskRecord?
  @State var homeTaskPendingDeletion: AgentTaskRecord?
  @State var agentClipboardContext = AgentClipboardContext()
  @State var agentDeviceStatusContext = AgentDeviceStatusContext()
  @State var agentScreenContextCapturedAtMillis =
    Int64((Date().timeIntervalSince1970 * 1_000).rounded())
  @State var agentNotificationContext = AgentNotificationContext()
  @State var pendingVoiceRiskConfirmation: AgentHomeVoiceRiskConfirmation?

  var contact: GalaxySSIContact {
    store.contact(id: "hermes") ?? GalaxySSIContact.hermes()
  }

  var activeAgentSession: AgentConversation? {
    store.agentSession(id: store.activeAgentConversationId)
  }

  private var agentVoiceSettings: VoiceSettings {
    var settings = store.voiceSettings
    settings.preferredLocaleIdentifier = store.languagePolicy.asrLocaleIdentifier
    settings.routingMode = .nativeAgent
    settings.targetContactId = contact.id
    return settings
  }

  private var screenAssistantRecoveryKey: String? {
    guard scenePhase == .active,
          !screenAssistantConversationID.isEmpty,
          screenAssistantConversationID == store.activeAgentConversationId,
          let startedAt = screenAssistantStartedAt else { return nil }
    return transcriptMessages.last { message in
      message.isMine && message.conversationId == screenAssistantConversationID &&
        message.createdAt >= startedAt && waitingMessageIDs.contains(message.id)
    }?.id.uuidString
  }

  var screenAssistantBubblePhase: AgentPhase? {
    guard !screenAssistantConversationID.isEmpty,
          screenAssistantConversationID == store.activeAgentConversationId else { return nil }
    let ownedIDs = Set(screenAssistantOwnedTurns.map(\.id))
    guard let outgoing = transcriptMessages.last(where: { $0.isMine && !$0.isSystem && ownedIDs.contains($0.id) }) else { return nil }
    let turn = outgoing.turnId.ifBlank(outgoing.id.uuidString)
    if let active = AgentScreenAnalysisCancellationPolicy.activePhase(for: outgoing,
      localTasks: store.agentTasks(forSession: outgoing.conversationId, limit: 500),
      remoteTasks: Array(coordinator.remoteAgentTaskStatuses.values)) { return active }
    if let task = store.agentTask(id: turn), task.sessionId == screenAssistantConversationID { return task.phase }
    if let reply = transcriptMessages.last(where: { !$0.isMine && !$0.isSystem && $0.turnId == outgoing.turnId }) {
      return reply.deliveryStatus == .delivered ? .completed : (reply.deliveryStatus == .failed ? .failed : .executing)
    }
    return outgoing.deliveryStatus == .failed ? .failed : .waitingResponse
  }

  var body: some View {
    NavigationView {
      VStack(spacing: 0) {
        header
        GeometryReader { viewport in
        VStack(spacing: 0) {
          if screenAssistantConversationID == store.activeAgentConversationId && !screenAssistantConversationID.isEmpty && !screenAssistantCollapsed {
            screenAssistantControls
            agentOutput
              .frame(maxHeight: screenAssistantCompact ? 260 : .infinity)
              .clipped()
            if screenAssistantCompact { Spacer(minLength: 0) }
          } else {
            if let session = store.agentSession(id: store.activeAgentConversationId),
               GalaxySSIHealthCareAgentScope.concernID(session) != nil {
              GalaxySSIHealthCareEntry(records: .init(owner: store.profile.identityFingerprint, secrets: store.secrets),
                conversationID: session.id)
                .id([store.profile.identityFingerprint, session.id])
            }
            agentOutput
          }
        }
        .frame(maxHeight: .infinity)
        }
      }
      .safeAreaInset(edge: .bottom, spacing: 0) {
        agentComposer
          .disabled(screenPageImportTask != nil)
          .background(Color.galaxySSIPageBackground)
      }
      .background(Color.galaxySSIPageBackground.ignoresSafeArea())
      .task(id: screenAssistantRecoveryKey) {
        guard let key = screenAssistantRecoveryKey,
              !screenAssistantRecoveryRequests.contains(key) else { return }
        do { try await Task.sleep(nanoseconds: 90_000_000_000) }
        catch { return }
        guard !Task.isCancelled, screenAssistantRecoveryKey == key,
              screenAssistantRecoveryRequests.insert(key).inserted else { return }
        coordinator.resumePendingAgentDelivery()
      }
      .navigationBarHidden(atlasHandoffToken == nil)
      .background(GalaxySSIScreenPagePDFImporter(isPresented: $screenPagePickerPresented,
        requestID: screenPageImportRequestID,
        isPDF: screenPageImportIsPDF,
        onResult: { requestID, isPDF, result in
          if isPDF { importScreenPagePDF(result, requestID: requestID) }
          else { importScreenAnalysisFile(result, requestID: requestID) }
        })
        .id(screenPageImportRequestID))
      .confirmationDialog(t("galaxyssi.screen_page.source", "Page input"),
        isPresented: $screenCaptureSourcePresented, titleVisibility: .visible) {
        Button(t("galaxyssi.screen_page.screenshot", "Screenshot")) {
          beginScreenAssistantScreenshot()
        }
        Button(t("galaxyssi.screen_page.pdf", "Full-page PDF"), action: beginScreenPagePDFImport)
        Button(t("galaxyssi.screen_page.file", "File"), action: beginScreenAnalysisFileImport)
        Button(t("galaxyssi.screen_page.link", "Link"), action: beginScreenAnalysisLink)
        Button(t("galaxyssi.screen_page.wechat_link", "WeChat Article Link")) {
          beginScreenAnalysisLink(weChatOnly: true)
        }
        Button(t("galaxyssi.common.cancel", "Cancel"), role: .cancel) {}
      }
      .background(GalaxySSIConversationFocusProbe(focused: $homeWindowFocused))
      .background(GalaxySSIScreenCaptureProbe(capture: $screenAssistantCapture))
      .background(
        GalaxySSIAgentHomeNavigationRoutesView(
          recentTasksShortcutActive: $recentTasksShortcutActive,
          agentSessionsShortcutActive: $agentSessionsShortcutActive,
          agentSettingsShortcutActive: $agentSettingsShortcutActive,
          agentPermissionsShortcutActive: $agentPermissionsShortcutActive,
          agentModelSelectionShortcutActive: $agentModelSelectionShortcutActive,
          agentNativeToolsShortcutActive: $agentNativeToolsShortcutActive,
          agentMemoryShortcutActive: $agentMemoryShortcutActive,
          agentKnowledgeShortcutActive: $agentKnowledgeShortcutActive,
          agentScreenContextShortcutActive: $agentScreenContextShortcutActive,
          agentInsightsShortcutActive: $agentInsightsShortcutActive,
          agentHealthShortcutActive: $agentHealthShortcutActive,
          conversationHubShortcutActive: $conversationHubShortcutActive,
          contactsShortcutActive: $contactsShortcutActive,
          discoverShortcutActive: $discoverShortcutActive,
          recentTaskForDetails: recentTaskForDetails,
          screen: agentScreenSnapshot.screen,
          screenSections: agentScreenSnapshot.sections,
          onModelSelectionChanged: {
            modelSelection = AgentModelSelectionSettings.selection(
              for: store.activeAgentConversationId
            )
          },
          onScreenCommand: prefillAgentScreenCommand,
          onRefreshScreen: refreshAgentScreenContext,
          t: t
        )
      )
      .onAppear {
        homeVisible = true
        installComposerInputBridge()
        installAgentHomeTapBridge()
        installAgentHomeLongPressBridge()
        installAgentHomeBackBridge()
        installAgentHomeSwipeBridge()
        guard scenePhase == .active, store.canReadAgentTranscript else { return }
        coordinator.resumePendingAgentDelivery()
        ensureActiveAgentSession()
        refreshTranscriptWindow()
        refreshCommittedTurnProgress()
        presentPendingPhonePublicPageExport()
        voiceAgentRunRecovery.start()
        refreshVisibleAgentReplyReadState()
        _ = coordinator.requestCapabilityManifestRefresh()
        refreshAgentRouteState()
        consumeHealthAtlasHandoff()
      }
      .onDisappear {
        homeNativeCatalog.invalidate()
        modelTeamReview.invalidate()
        conversationalTeamLaunch = nil
        cancelScreenPagePDFImport()
        invalidateVoiceAppAnchor()
        homeVisible = false
        homeAudit.invalidate()
        clearAgentTranscriptWindow()
        AgentIOSComposerInputBridge.shared.removeHandler()
        AgentIOSAgentHomeActionBridge.shared.removeTapHandler()
        AgentIOSAgentHomeActionBridge.shared.removeLongPressHandler()
        AgentIOSAgentHomeActionBridge.shared.removeBackHandler()
        AgentIOSAgentHomeSwipeBridge.shared.removeHandler()
      }
      .onChange(of: scenePhase) { phase in
        if phase != .active { homeNativeCatalog.invalidate() }
        if phase != .active { modelTeamReview.invalidate() }
        guard phase == .active else {
          clearAgentRuntimePlaintextPresentation()
          return
        }
        guard homeVisible else { return }
        ensureActiveAgentSession()
        refreshTranscriptWindow()
        coordinator.resumePendingAgentDelivery()
        _ = coordinator.requestCapabilityManifestRefresh()
        refreshAgentRouteState()
        retryPendingScannedAgentSelection()
        coordinator.refreshAgentHomeState()
        refreshCommittedTurnProgress()
        refreshVisibleAgentReplyReadState()
      }
      .onChange(of: homeWindowFocused) { _ in refreshVisibleAgentReplyReadState() }
      .task(id: auditRefreshIdentity) { refreshAgentRuntimeAuditRecords() }
      .onChange(of: agentReplyReadBoundary) { _ in refreshVisibleAgentReplyReadState() }
      .task(id: agentReplyReadBoundary) {
        guard let boundary = agentReplyReadBoundary else { return }
        await store.markLegacyAgentRepliesRead(through: boundary)
      }
      .task(id: nativeCatalogRefreshKey) {
        guard canPresentNativeCatalog else { homeNativeCatalog.invalidate(); return }
        homeNativeCatalog.refresh(identity: store.profile.identityFingerprint)
        while !Task.isCancelled, canPresentNativeCatalog {
          do { try await Task.sleep(nanoseconds: 30_000_000_000) } catch { return }
          guard !Task.isCancelled, canPresentNativeCatalog else { return }
          homeNativeCatalog.refreshIfActive(identity: store.profile.identityFingerprint)
        }
      }
      .onReceive(NotificationCenter.default.publisher(for: .galaxySSIWorkspaceDidPersist)
        .debounce(for: .milliseconds(75), scheduler: RunLoop.main)) { _ in
        guard homeVisible, scenePhase == .active else { return }
        refreshCommittedTurnProgress()
      }
      .onReceive(NotificationCenter.default.publisher(for: .galaxySSIReplyUnreadDidChange)) { _ in
        replyUnreadRevision &+= 1
        refreshVisibleAgentReplyReadState()
      }
      .onReceive(
        NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)
      ) { _ in
        transcriptRuntimeCleared = true
        homeNativeCatalog.invalidate()
        clearAgentRuntimePlaintextPresentation()
      }
      .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextDidRestore)) { _ in
        transcriptRuntimeCleared = false
        refreshTranscriptWindow()
      }
      .onReceive(store.$messagesByContact.map { _ in () }
        .debounce(for: .milliseconds(75), scheduler: RunLoop.main)) { _ in
        refreshTranscriptWindow()
      }
      .onChange(of: transcriptWindow.snapshot.loadedLimit) { limit in
        guard limit > 0, isCurrentTranscriptWindow(transcriptWindow.snapshot.owner) else { return }
        olderTranscriptAnchor = transcriptWindow.snapshot.prependAnchor
        visibleAgentMessageLimit = limit
      }
      .onChange(of: transcriptWindow.snapshot.messages) { rows in
        if !rows.isEmpty && transcriptWindow.snapshot.prependAnchor == nil {
          visibleAgentMessageLimit = transcriptWindow.snapshot.loadedLimit
        }
        refreshVisibleAgentReplyReadState()
      }
      .onChange(of: agentScreenSnapshot) { snapshot in
        coordinator.updateAgentScreenContext(snapshot.screen)
      }
      .onReceive(store.$activeAgentConversationId.removeDuplicates()) { selected in
        guard transcriptWindow.snapshot.owner?.conversationID != selected else { return }
        clearAgentTranscriptWindow()
        // Published sends before the store setter finishes; select the current ID on the next turn.
        Task { @MainActor in refreshTranscriptWindow() }
      }
      .onChange(of: store.activeAgentConversationId) { _ in
        resetAgentSessionPresentation()
        refreshTranscriptWindow()
        refreshCommittedTurnProgress()
        refreshAgentRouteState()
        refreshVisibleAgentReplyReadState()
      }
      .onChange(of: photoPickerPresented) { presented in
        if presented { photoAttachmentOwner = store.activeAgentConversationId }
      }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
        cameraAttachmentOwner = nil
      }
      .onReceive(
        NotificationCenter.default.publisher(for: .galaxySSIDesktopPairingDidComplete)
      ) { notification in
        let agentIDs = notification.userInfo?["agentIDs"] as? [String] ?? []
        guard !agentIDs.isEmpty else { return }
        scanStatus = t(
          "galaxyssi.agent.scan.selecting",
          "Agent added. Selecting it for this session..."
        )
        scanStatusIsError = false
        focusScannedAgents(agentIDs)
      }
      .onReceive(
        NotificationCenter.default.publisher(for: .galaxySSIAgentRoutingDidUpdate)
      ) { _ in
        if canPresentNativeCatalog { homeNativeCatalog.refreshIfActive(identity: store.profile.identityFingerprint) }
        refreshAgentRouteState()
        retryPendingScannedAgentSelection()
      }
      .onChange(of: coordinator.artifactDownloadCompletedRevision) { _ in
        let savedPath = coordinator.artifactDownloadSavedPath
        runtimeArtifactStatus = savedPath.isEmpty
          ? t(
            "runtime_artifact.download_completed",
            "Artifact download completed and is ready on this device."
          )
          : String(
            format: t(
              "runtime_artifact.download_saved",
              "Artifact downloaded to %@."
            ),
            savedPath
          )
      }
      .onChange(of: coordinator.artifactDownloadFailure) { failure in
        guard !failure.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        runtimeArtifactError = failure
      }
      .onChange(of: coordinator.pendingPhonePublicPageExport) { _ in
        presentPendingPhonePublicPageExport()
      }
      .sheet(item: $doorAccessLaunch) { launch in
        GalaxySSIDoorAccessView(launch: launch)
      }
      .modifier(GalaxySSIHealthCareComposerSheet(submission: $healthCareSubmission))
      .modifier(GalaxySSIConversationalTeamSheet(launch: $conversationalTeamLaunch, valid: teamLaunchIsCurrent) { launch in
        if launch.source == nil, teamLaunchIsCurrent(launch) { draft = "" }
      })
      .onChange(of: attachments.map(\.id)) { _ in conversationalTeamLaunch = nil; modelTeamReview.invalidate() }
      .onChange(of: store.profile.identityFingerprint) { _ in modelTeamReview.invalidate() }
      .onChange(of: store.activeAgentConversationId) { _ in modelTeamReview.invalidate() }
      .onReceive(modelTeamReview.$proposal) { value in
        if value != nil { Task { @MainActor in await Task.yield(); offerModelTeamReview() } }
      }
      .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in modelTeamReview.invalidate() }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
        modelTeamReview.invalidate(); conversationalTeamLaunch = nil
      }
      .modifier(GalaxySSIConversationGoalSheet(launch: $conversationGoalLaunch) { launch in
        if store.profile.identityFingerprint == launch.owner, store.activeAgentConversationId == launch.conversation,
          AgentTurnReceiptEvidence.hash(draft.trimmingCharacters(in: .whitespacesAndNewlines)) == launch.draftSHA { draft = "" }
      })
      .modifier(GalaxySSIHealthAgentLabSheet(launch: $localLabLaunch))
      .onChange(of: scenePhase) { if $0 != .active { localLabGroupRequest = nil } }
      .onChange(of: store.profile.identityFingerprint) { _ in localLabGroupRequest = nil }
      .alert(t("galaxyssi.health.local_lab.group_title", "Open a private conversation"),
        isPresented: Binding(get: { localLabGroupRequest != nil }, set: { if !$0 { localLabGroupRequest = nil } })) {
        if let request = localLabGroupRequest {
          Button(t("galaxyssi.health.local_lab.private", "Open privately")) { openPrivateLocalLab(request) }
        }
        Button(t("galaxyssi.common.cancel", "Cancel"), role: .cancel) { localLabGroupRequest = nil }
      } message: {
        Text(t("galaxyssi.health.local_lab.group_notice", "Saved health results stay on this phone. Open a private conversation instead of sharing them with the group."))
      }
      .sheet(isPresented: $screenshotPickerPresented) {
        GalaxySSIScreenshotInputView { attachment in
          guard !screenAssistantStopping else { return }
          cancelScreenPagePDFImport()
          appendAttachment(attachment)
          screenshotPickerPresented = false
          guard attachments.contains(where: { $0.id == attachment.id }) else { return }
          if draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            draft = t("galaxyssi.screen_assistant.prompt", "Analyze this screenshot, summarize the important content and suggest next steps.")
          }
          screenAssistantConversationID = store.activeAgentConversationId
          screenAssistantCompact = true
          screenAssistantCollapsed = false
          screenAssistantStartedAt = Date()
          screenAssistantRunID = UUID()
          screenAssistantOwnedTurns = []
          screenAssistantSubmissions = [:]
          screenAssistantAttachmentIDs = [attachment.id]
        }
      }
      .sheet(isPresented: $screenLinkPickerPresented) {
        GalaxySSIScreenAnalysisLinkPicker(t: t, weChatOnly: screenLinkWeChatOnly,
          onAdd: addScreenAnalysisLink)
      }
      .galaxySSIAgentHomePresentationRoutes(
        scanShortcutActive: $scanShortcutActive,
        fileImporterPresented: $fileImporterPresented,
        photoPickerPresented: $photoPickerPresented,
        cameraPickerPresented: $cameraPickerPresented,
        attachmentError: $attachmentError,
        homeActionEditorSelection: $homeActionEditorSelection,
        runtimeArtifactPreview: $runtimeArtifactPreview,
        runtimeArtifactDocument: $runtimeArtifactDocument,
        runtimeArtifactExportPresented: $runtimeArtifactExportPresented,
        runtimeArtifactExportFilename: $runtimeArtifactExportFilename,
        runtimeArtifactError: $runtimeArtifactError,
        runtimeArtifactStatus: $runtimeArtifactStatus,
        richActionStatus: $richActionStatus,
        pendingHighRiskApprovalTask: $pendingHighRiskApprovalTask,
        homeTaskPendingDeletion: $homeTaskPendingDeletion,
        t: t,
        onAgentAdded: { agentIDs in
          scanStatus = t(
            "galaxyssi.agent.scan.selecting",
            "Agent added. Selecting it for this session..."
          )
          scanStatusIsError = false
          _ = coordinator.requestCapabilityManifestRefresh(force: true)
          focusScannedAgents(agentIDs)
        },
        onAddAttachments: receiveComposerFiles,
        onAppendAttachment: { attachment in
          guard scenePhase == .active else { return }
          if attachment.sourceDescription == "camera" {
            let owner = cameraAttachmentOwner
            cameraAttachmentOwner = nil
            guard owner == store.activeAgentConversationId else { return }
          } else if attachment.sourceDescription == "photo-library" {
            let owner = photoAttachmentOwner
            photoAttachmentOwner = nil
            guard owner == store.activeAgentConversationId else { return }
          }
          appendAttachment(attachment)
        },
        onUpdatePendingAction: { taskId, actionId, description, input in
          coordinator.updatePendingLocalNativeAction(
            taskId: taskId,
            actionId: actionId,
            description: description,
            input: input
          )
        },
        onMovePendingAction: { taskId, actionId, offset in
          coordinator.movePendingLocalNativeAction(
            taskId: taskId,
            actionId: actionId,
            offset: offset
          )
        },
        onRemovePendingAction: { taskId, actionId in
          coordinator.removePendingLocalNativeAction(
            taskId: taskId,
            actionId: actionId
          )
        },
        onArtifactExport: { result in
          if case .success(let url) = result,
             !runtimeArtifactExportSourceURI.isEmpty {
            coordinator.markDesktopArtifactSaved(
              sourceURI: runtimeArtifactExportSourceURI,
              savedURI: url.absoluteString
            )
            runtimeArtifactExportSourceURI = ""
          } else if case .failure(let error) = result {
            runtimeArtifactExportSourceURI = ""
            runtimeArtifactError = error.localizedDescription
          }
        },
        onApproveHighRisk: approveHighRiskTask,
        onDeleteTask: { task in
          handleAgentRuntimeTaskAction(.delete, task: task)
        }
      )
    }
    .navigationViewStyle(StackNavigationViewStyle())
    .overlay { screenAssistantRestoreControl }
    .alert(item: $pendingVoiceRiskConfirmation) { confirmation in
      Alert(
        title: Text(t("galaxyssi.voice.risk_confirmation_title", "Confirm voice command")),
        message: Text(VoiceRiskConfirmationMessageFormatter.message(
          text: confirmation.transcript,
          riskLabel: voiceRiskLabel(confirmation.risk),
          correctionReview: confirmation.correctionReview,
          localize: t
        )),
        primaryButton: .default(Text(t("galaxyssi.voice.risk_confirmation_execute", "Execute"))) {
          executeAgentVoiceRiskConfirmation(confirmation)
        },
        secondaryButton: .cancel(Text(t("galaxyssi.voice.risk_confirmation_edit", "Edit"))) {
          editAgentVoiceRiskConfirmation(confirmation)
        }
      )
    }
    .fileExporter(
      isPresented: $publicPageExportPresented,
      document: publicPageExportDocument,
      contentType: .html,
      defaultFilename: publicPageExportFilename
    ) { result in
      if case .failure(let error) = result {
        runtimeArtifactError = error.localizedDescription
      }
    }
  }

  var screenAssistantLauncherVisible: Bool {
    GalaxySSIScreenAssistantAvailability.resolve(
      enabled: store.displaySettings.screenAssistantEnabled, foreground: scenePhase == .active,
      capture: screenAssistantCapture
    ).showsLauncher(
      onAgentHome: homeVisible,
      sourcePickerPresented: screenshotPickerPresented || cameraPickerPresented || photoPickerPresented ||
        fileImporterPresented || scanShortcutActive || screenPagePickerPresented ||
        screenLinkPickerPresented || screenCaptureSourcePresented
    )
  }

  func restoreScreenAssistantPresentation() {
    agentSettingsShortcutActive = false
    recentTasksShortcutActive = false
    agentSessionsShortcutActive = false
    agentPermissionsShortcutActive = false
    agentModelSelectionShortcutActive = false
    agentNativeToolsShortcutActive = false
    agentMemoryShortcutActive = false
    agentKnowledgeShortcutActive = false
    agentScreenContextShortcutActive = false
    agentInsightsShortcutActive = false
    agentHealthShortcutActive = false
    conversationHubShortcutActive = false
    contactsShortcutActive = false
    discoverShortcutActive = false
    if screenAssistantConversationID.isEmpty {
      screenAssistantConversationID = store.activeAgentConversationId
      screenAssistantCompact = true
    } else if screenAssistantConversationID != store.activeAgentConversationId {
      _ = store.switchAgentSession(screenAssistantConversationID)
    }
    screenAssistantCollapsed = false
  }

  private func presentPendingPhonePublicPageExport() {
    guard let export = coordinator.consumePendingPhonePublicPageExport() else { return }
    publicPageExportDocument = GalaxySSIPublicPageHTMLExportDocument(data: export.data)
    publicPageExportFilename = export.displayName
    publicPageExportPresented = true
  }

  var runtimeArtifactManagedRoots: [URL] {
    let root = AgentIOSDefaultOnDeviceRuntimeProvider.defaultRuntimeRootURL()
    return [
      root,
      root.appendingPathComponent("runs", isDirectory: true),
      root.appendingPathComponent("runs/artifacts", isDirectory: true),
      root.appendingPathComponent("artifacts", isDirectory: true)
    ]
  }

  func loadOlderTranscriptMessages() {
    guard hasOlderTranscriptMessages, olderTranscriptAnchor == nil,
          isCurrentTranscriptWindow(transcriptWindow.snapshot.owner) else { return }
    if !transcriptWindow.snapshot.messages.isEmpty {
      if transcriptWindow.loadOlder(pageSize: Self.agentTranscriptPageSize) {
        transcriptTopLoadTriggered = transcriptContentMinY >= -8
        transcriptAutoFollow = false
      }
      return
    }
    transcriptTopLoadTriggered = transcriptContentMinY >= -8
    olderTranscriptAnchor = transcriptMessages.first?.id
    visibleAgentMessageLimit += Self.agentTranscriptPageSize
  }

  func agentTask(for message: ChatMessage) -> AgentTaskRecord? {
    let turnID = message.turnId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !turnID.isEmpty else { return nil }
    let conversation = message.conversationId.ifBlank(store.activeAgentConversationId)
    return store.agentTask(id: turnID).flatMap {
      $0.sessionId == conversation ? $0 : nil
    }
  }

  func retryBlockedAgentTask(_ task: AgentTaskRecord) {
    guard task.blocked || task.phase == .blocked else { return }
    retryAgentTask(task, mode: .replan)
  }

  enum AgentTaskRestartMode {
    case retry
    case replan
  }

  func retryAgentTask(_ task: AgentTaskRecord, mode: AgentTaskRestartMode) {
    let current = store.agentTask(id: task.taskId) ?? task
    if AgentOutcomeContinuation.isUnverified(current) {
      guard retryingAgentTaskIDs.insert(task.taskId).inserted else { return }
      Task { @MainActor in
        _ = await coordinator.replanLocalNativeAction(taskId: task.taskId)
        retryingAgentTaskIDs.remove(task.taskId)
        richActionStatus = store.agentTask(id: task.taskId)?.verification ?? current.verification
        resumePendingAgentDeliveryAfterTaskAction()
      }
      return
    }
    if mode == .retry,
       coordinator.retryFailedLocalNativeAction(taskId: task.taskId) {
      richActionStatus = t(
        "galaxyssi.agent.task_control.action_retrying",
        "Retrying the failed action..."
      )
      return
    }
    guard AgentTaskCenterPolicy.isReusableGoal(task.goal),
          retryingAgentTaskIDs.insert(task.taskId).inserted else {
      return
    }
    let request: String
    switch mode {
    case .retry:
      request = task.goal
    case .replan:
      request = String(
        format: t(
          "galaxyssi.agent.task_control.replan_prompt",
          "Re-plan and continue this Agent task: %@"
        ),
        task.goal
      )
    }
    richActionStatus = mode == .replan
      ? t("galaxyssi.agent.task_control.replanning", "Re-planning task...")
      : t("galaxyssi.agent_tasks.retrying", "Retrying task...")
    Task { @MainActor in
      if mode == .replan,
         await coordinator.replanLocalNativeAction(taskId: task.taskId) {
        retryingAgentTaskIDs.remove(task.taskId)
        richActionStatus = t("galaxyssi.agent.task_control.replanned", "Task re-planned")
        resumePendingAgentDeliveryAfterTaskAction()
        return
      }
      if let destination = store.agentSessionDestination(id: task.sessionId) {
        _ = store.switchAgentSession(destination)
      }
      guard let kind = AgentRequestKind.forTask(task, messages: store.agentSessionMessages(task.sessionId)) else {
        retryingAgentTaskIDs.remove(task.taskId)
        richActionStatus = t("galaxyssi.agent.original_request_unavailable", "The original Agent request is no longer available.")
        return
      }
      let source = UUID(uuidString: task.taskId).flatMap { store.chatHistoryDatabase.message(id: $0) }
      let sent = await coordinator.send(request, to: contact, requestKind: kind,
                                        researchRetrySource: source?.conversationId == task.sessionId ? source : nil)
      retryingAgentTaskIDs.remove(task.taskId)
      resumePendingAgentDeliveryAfterTaskAction()
      if !sent {
        richActionStatus = t(
          "galaxyssi.agent_tasks.retry_failed",
          "The task could not be sent"
        )
      }
    }
  }

  private var header: some View {
    let presentation = headerPresentation
    return GalaxySSIAgentHomeHeaderView(
      sessionTitle: presentation.sessionTitle,
      modelStatusLabel: presentation.modelStatusLabel,
      brandSubtitle: t("galaxyssi.agent.brand.subtitle", "Superintelligent agent"),
      newConversationLabel: t("new_conversation", "New conversation"),
      settingsNavigationLabel: t("galaxyssi.tab.settings", "Settings"),
      openWindowLabel: t("galaxyssi.agent.open_window", "Open in New Window"),
      modelSelectionDestination: GalaxySSIAgentModelSelectionView {
        modelSelection = AgentModelSelectionSettings.selection(for: store.activeAgentConversationId)
      },
      onOpenSettings: {
        actionTrayPresented = false
        agentSettingsShortcutActive = true
      },
      onOpenWindow: GalaxySSIConversationSceneController.supportsIndependentWindows
        ? {
            GalaxySSIConversationSceneController.open(
              conversationID: store.activeAgentConversationId
            )
          }
        : nil,
      onNewConversation: createAgentConversation
    )
  }

  private var canReadAgentReplies: Bool {
    AgentReplyUnreadPolicy.canRead(visible: homeVisible, active: scenePhase == .active, focused: homeWindowFocused)
  }

  private var agentReplyReadBoundary: AgentReplyUnreadPolicy.Boundary? {
    return AgentReplyUnreadPolicy.boundary(
      conversationId: store.activeAgentConversationId, rendered: transcriptMessages,
      isAtLatest: canReadAgentReplies && transcriptAutoFollow && !transcriptShowLatestButton && olderTranscriptAnchor == nil
    )
  }

  func refreshVisibleAgentReplyReadState() {
    if canReadAgentReplies {
      store.markAgentRepliesRead(
        conversationId: store.activeAgentConversationId, rendered: transcriptMessages,
        through: agentReplyReadBoundary?.cursor
      )
    }
    agentUnreadCount = store.agentReplyUnreadCount()
  }

  func openMainTab(_ tab: GalaxySSIMainTab) {
    if tab != .agent {
      // Android dismisses transient Agent composer UI before switching pages.
      actionTrayPresented = false
      voiceTranscriptionPending = false
    }
    if let onNavigateToMainTab {
      onNavigateToMainTab(tab)
      return
    }
    switch tab {
    case .settings:
      agentSettingsShortcutActive = true
    case .sessions:
      conversationHubShortcutActive = true
    case .discover:
      discoverShortcutActive = true
    case .voice, .agent:
      break
    }
  }

  var headerPresentation: GalaxySSIAgentHomeHeaderPresentation {
    GalaxySSIAgentHomeHeaderPresentation.make(
      session: activeAgentSession,
      contact: contact,
      selection: modelSelection,
      liveExecutionTargetLabel: liveExecutionTargetLabel,
      contacts: store.contacts,
      automaticTarget: coordinator.displayedAutoRouteTarget(conversationId: store.activeAgentConversationId),
      language: interfaceLanguage
    )
  }

  private var agentComposer: some View {
    GalaxySSIAgentComposerView(
      draft: Binding(get: { draft }, set: { draft = $0 }),
      actionTrayPresented: $actionTrayPresented,
      voiceTranscriptionPending: $voiceTranscriptionPending,
      attachments: attachments,
      attachmentError: attachmentError,
      canSend: canSend,
      hasPendingPrimaryAction: primaryActionResumesTask ||
        primaryActionApprovesTask ||
        primaryActionNeedsHighRiskConfirmation,
      pendingPrimaryActionResumesTask: primaryActionResumesTask,
      pendingPrimaryActionApprovesTask: primaryActionApprovesTask,
      pendingPrimaryActionWaitingForResponse: primaryActionWaitingForResponse,
      pendingPrimaryActionNeedsHighRiskConfirmation: primaryActionNeedsHighRiskConfirmation,
      primaryActionInFlight: pendingPrimaryActionTaskID != nil,
      deviceInputPolicy: deviceInputPolicy,
      voiceSettings: agentVoiceSettings,
      focusRequest: composerFocusRequest,
      attachmentScope: store.activeAgentConversationId,
      attachmentPreviewBlocked: cameraPickerPresented || photoPickerPresented || fileImporterPresented,
      chatUnreadCount: unreadTotal,
      onRemoveAttachment: { attachment in
        attachments.removeAndWipe(id: attachment.id)
      },
      onReplaceAttachment: { scope, expected, edited in
        guard scope == store.activeAgentConversationId else { return false }
        return attachments.replaceComposerAttachment(expected, with: edited)
      },
      onImageAttachment: appendAttachment,
      onOpenFeed: { agentInsightsShortcutActive = true },
      onNewSession: createAgentConversation,
      onOpenSessions: {
        actionTrayPresented = false
        agentSessionsShortcutActive = true
      },
      onScan: {
        scanShortcutActive = true
      },
      onTakePhoto: openCameraAttachmentPicker,
      onAddFile: {
        fileAttachmentOwner = store.activeAgentConversationId
        fileAttachmentRequest = UUID()
        fileImporterPresented = true
      },
      onOpenHealth: { agentHealthShortcutActive = true },
      onAnalyzeScreenshot: presentScreenCaptureSources,
      onSend: { sendAgentMessage() },
      onPendingPrimaryAction: handlePendingAgentTaskAction,
      onVoiceStart: beginAgentVoiceCapture,
      onVoiceCancelled: {
        invalidateVoiceAppAnchor()
        voiceTranscriptionPending = false
        voicePendingAttachments.removeAll()
        agentVoiceDraftSnapshot = nil
        restoreAgentVoiceAttachments()
      },
      onVoiceTranscript: sendAgentVoiceTranscript,
      voiceCancellationRequest: screenAssistantVoiceCancellationRequest,
      t: t
    )
  }

  func prefillAgentScreenCommand(_ command: String) {
    let cleanCommand = command.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanCommand.isEmpty else { return }
    switch cleanCommand.lowercased() {
    case "type text into agent goal input":
      actionTrayPresented = false
      attachmentError = ""
      composerFocusRequest += 1
      refreshAgentScreenContext()
      return
    case "paste clipboard":
      let clipboardText = UIPasteboard.general.string ?? ""
      guard !clipboardText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
        attachmentError = t("galaxyssi.agent.input.clipboard_empty", "Clipboard is empty.")
        return
      }
      draft = clipboardText
      actionTrayPresented = false
      attachmentError = ""
      composerFocusRequest += 1
      refreshAgentScreenContext()
      return
    case "swipe up", "swipe down":
      pendingAgentSwipeDirection = cleanCommand.lowercased() == "swipe up" ? "up" : "down"
      agentSwipeRequest += 1
      actionTrayPresented = false
      attachmentError = ""
      return
    default:
      break
    }
    if let targetID = agentHomeControlID(for: cleanCommand),
       activateAgentHomeControl(targetID) {
      actionTrayPresented = false
      attachmentError = ""
      refreshAgentScreenContext()
      return
    }
    draft = cleanCommand
    actionTrayPresented = false
    attachmentError = ""
    composerFocusRequest += 1
  }

  private func agentHomeControlID(for command: String) -> String? {
    switch command.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
    case "new session": return "new-session"
    case "show agent sessions": return "sessions"
    case "scan agent qr code": return "scan"
    case "take a photo": return "take-photo"
    case "attach photos": return "add-photos"
    case "attach a file": return "add-file"
    case "choose agent model": return "model-selection"
    case "show native tools": return "native-tools"
    case "open agent memory": return "memory"
    case "open agent knowledge": return "knowledge"
    case "show screen context": return "screen-context"
    case "refresh screen context": return "refresh-screen-context"
    case "show new agent insights": return "insights"
    case "show recent agent tasks": return "recent-tasks"
    case "cycle agent permission mode": return "permission-mode"
    case "cycle agent task execution mode": return "task-execution-mode"
    case "toggle agent high-risk guard": return "high-risk-guard"
    case "toggle agent memory capture": return "memory-capture"
    case "toggle agent execution pause": return "execution-paused"
    case "open permissions": return "permissions"
    case "open agent": return "agent"
    case "open messages": return "messages"
    case "open contacts": return "contacts"
    case "open discover": return "discover"
    case "open settings": return "settings"
    default: return nil
    }
  }

  func cycleAgentPermissionMode() {
    let modes = AgentPermissionMode.allCases
    guard let index = modes.firstIndex(of: store.agentSafetySettings.permissionMode) else {
      store.updateAgentSafetySettings { $0.permissionMode = .askBeforeAction }
      return
    }
    store.updateAgentSafetySettings { $0.permissionMode = modes[(index + 1) % modes.count] }
  }

  func cycleAgentTaskExecutionMode() {
    let modes = AgentTaskExecutionMode.allCases
    guard let index = modes.firstIndex(of: store.agentSafetySettings.taskExecutionMode) else {
      store.updateAgentSafetySettings { $0.taskExecutionMode = .autoComplete }
      return
    }
    store.updateAgentSafetySettings { $0.taskExecutionMode = modes[(index + 1) % modes.count] }
  }

  func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }

  func mergedSourceLabel(for message: ChatMessage) -> String? {
    let sourceId = message.sourceConversationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !sourceId.isEmpty else { return nil }
    let sourceTitle = message.sourceConversationTitle
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .ifBlank(String(sourceId.prefix(12)))
    return String(
      format: t(
        "galaxyssi.agent.session.merged_from",
        "Merged from session: %@"
      ),
      sourceTitle
    )
  }
}
