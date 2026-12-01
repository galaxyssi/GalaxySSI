import AVFoundation
import BackgroundTasks
import Combine
import CoreImage
import os
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import UserNotifications

private let galaxySSIStartupLogger = Logger(
  subsystem: Bundle.main.bundleIdentifier ?? "com.galaxyssi.chat.ios",
  category: "startup"
)

enum GalaxySSIRuntimePlaintextProtection {
  private static let transientPrefixes = [
    "agent_audio_",
    "galaxyssi_tts_",
    "voice_",
    "voice_cmd_"
  ]
  private static let transientDirectories: Set<String> = [
    "debug-agent-inputs",
    "decrypted",
    "diagnostics",
    "plaintext-previews",
    "peer-voice-drafts",
    "peer-voice-recordings"
  ]
  private static let nestedTransientDirectories = ["galaxyssi/visible-capture"]
  private static let boundaryLock = NSLock()
  private static var boundaryActive = false

  static var isBoundaryActive: Bool {
    boundaryLock.lock()
    defer { boundaryLock.unlock() }
    return boundaryActive
  }

  static var sensitiveDiagnosticsEnabled: Bool {
#if DEBUG
    true
#else
    false
#endif
  }

  static func enterRuntimeBoundary(
    notificationCenter: NotificationCenter = .default,
    fileManager: FileManager = .default
  ) {
    guard setBoundaryActive(true) else { return }
    GalaxySSIRichMediaPlaybackCoordinator.shared.pauseForRuntimeBoundary()
    GalaxySSIPeerImageThumbnailRepository.shared.clearMemoryCache()
    notificationCenter.post(name: .galaxySSIRuntimePlaintextWillClear, object: nil)
    clearKnownTemporaryFiles(fileManager: fileManager)
  }

  static func leaveRuntimeBoundary(notificationCenter: NotificationCenter = .default) {
    guard setBoundaryActive(false) else { return }
    notificationCenter.post(name: .galaxySSIRuntimePlaintextDidRestore, object: nil)
  }

  static func clearKnownTemporaryFiles(
    fileManager: FileManager = .default,
    roots: [URL]? = nil
  ) {
    let cleanupRoots = roots ?? [fileManager.temporaryDirectory] +
      fileManager.urls(for: .cachesDirectory, in: .userDomainMask)
    for root in cleanupRoots.map(\.standardizedFileURL) {
      for directory in transientDirectories {
        try? fileManager.removeItem(at: root.appendingPathComponent(directory, isDirectory: true))
      }
      for directory in nestedTransientDirectories {
        try? fileManager.removeItem(at: root.appendingPathComponent(directory, isDirectory: true))
      }
      guard let children = try? fileManager.contentsOfDirectory(
        at: root,
        includingPropertiesForKeys: [.isRegularFileKey],
        options: [.skipsHiddenFiles]
      ) else { continue }
      for child in children {
        let values = try? child.resourceValues(forKeys: [.isRegularFileKey])
        if values?.isRegularFile == true,
           transientPrefixes.contains(where: { child.lastPathComponent.hasPrefix($0) }) {
          try? fileManager.removeItem(at: child)
        }
      }
    }
  }

  private static func setBoundaryActive(_ active: Bool) -> Bool {
    boundaryLock.lock()
    defer { boundaryLock.unlock() }
    guard boundaryActive != active else { return false }
    boundaryActive = active
    return true
  }
}

extension Data {
  mutating func wipeSensitive() {
    guard !isEmpty else { return }
    resetBytes(in: startIndex..<endIndex)
    removeAll(keepingCapacity: false)
  }
}

extension Array where Element == Int16 {
  mutating func wipeSensitive() {
    for index in indices {
      self[index] = 0
    }
    removeAll(keepingCapacity: false)
  }
}

extension Notification.Name {
  static let galaxySSIOpenContact = Notification.Name("galaxyssi.open_contact")
  static let galaxySSIRuntimePlaintextWillClear = Notification.Name(
    "galaxyssi.runtime_plaintext_will_clear"
  )
  static let galaxySSIRuntimePlaintextDidRestore = Notification.Name(
    "galaxyssi.runtime_plaintext_did_restore"
  )
}

final class GalaxySSIAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
  func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
  ) -> Bool {
    galaxySSIStartupLogger.notice("UIApplication finished launching")
    GalaxySSIAttachmentAtRestCipher.removeLegacyPlaintextRoots()
    GalaxySSIRuntimePlaintextProtection.clearKnownTemporaryFiles()
    UNUserNotificationCenter.current().delegate = self
    GalaxySSIContactReminderNotification.register()
    GalaxySSIHealthCareModelAttentionBackground.register()
    GalaxySSIHealthAppointmentBackground.register()
    AgentKnowledgeBackgroundScheduler.register()
    AgentKnowledgeStorageBackground.register()
    AgentIOSOriginalPageArchiveBackground.register()
    AgentConversationGoalBackground.register()
    AgentConversationalTeamBackground.register()
    return true
  }

  func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    willPresent notification: UNNotification,
    withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    if GalaxySSIHealthCareModelAttention.isIdentifier(notification.request.identifier) {
      Task { @MainActor in
        completionHandler(await GalaxySSIHealthCareModelAttentionRuntime.shared.presentation(notification.request))
      }
      return
    }
    if GalaxySSIContactReminderNotification.reminderID(notification.request.identifier) != nil {
      let quiet = notification.request.content.userInfo[GalaxySSIContactReminderNotification.quietKey] as? Bool == true
      completionHandler(quiet ? [.list] : [])
      return
    }
    if GalaxySSIHealthCareFollowUp.JournalVisibility.shared.suppresses(notification.request.identifier) {
      completionHandler([])
      return
    }
    if GalaxySSIHealthAppointmentNotifications.isAppointment(notification.request) {
      Task { @MainActor in
        completionHandler(await GalaxySSIHealthAppointmentNotifications.presentation(notification.request))
      }
      return
    }
    if notification.request.identifier.hasPrefix(GalaxySSIHealthRecordingReminders.prefix) ||
      notification.request.identifier.hasPrefix(GalaxySSIHealthCareFollowUp.prefix) ||
      GalaxySSIHealthReviewDelivery.token(notification.request.identifier) != nil {
      completionHandler([.banner, .list])
      return
    }
    if GalaxySSIHealthSyncDelivery.token(notification.request.identifier) != nil {
      completionHandler([.banner, .list])
      return
    }
    guard GalaxySSIContactNotificationPresentationPolicy.shouldPresent(
      userInfo: notification.request.content.userInfo,
      applicationIsActive: UIApplication.shared.applicationState == .active
    ) else {
      completionHandler([])
      return
    }
    completionHandler([.banner, .sound, .badge])
  }

  func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    let modelRequest = response.notification.request
    if GalaxySSIHealthCareModelAttention.isIdentifier(modelRequest.identifier) {
      if response.actionIdentifier == UNNotificationDefaultActionIdentifier,
         let raw = modelRequest.content.userInfo[GalaxySSIHealthCareModelAttention.turnKey] as? String,
         let turn = UUID(uuidString: raw) {
        UserDefaults.standard.set(modelRequest.identifier + "|" + turn.uuidString, forKey: GalaxySSIHealthCareModelAttention.pendingKey)
        DispatchQueue.main.async {
          NotificationCenter.default.post(name: GalaxySSIHealthCareModelAttention.openNotification, object: nil)
        }
      }
      completionHandler()
      return
    }
    if let reminderID = GalaxySSIContactReminderNotification.reminderID(response.notification.request.identifier) {
      GalaxySSIContactReminderNotification.recordAction(id: reminderID, action: response.actionIdentifier)
      completionHandler()
      return
    }
    if let token = GalaxySSIHealthReviewDelivery.token(response.notification.request.identifier) {
      if response.actionIdentifier == UNNotificationDefaultActionIdentifier {
        UserDefaults.standard.set(token.uuidString, forKey: GalaxySSIHealthReviewDelivery.pendingKey)
        DispatchQueue.main.async {
          NotificationCenter.default.post(name: GalaxySSIHealthReviewDelivery.openNotification, object: nil)
        }
      }
      completionHandler()
      return
    }
    if response.notification.request.identifier.hasPrefix(GalaxySSIHealthCareFollowUp.prefix) {
      let identifier = response.notification.request.identifier
      if response.actionIdentifier == UNNotificationDefaultActionIdentifier,
         let token = UUID(uuidString: String(identifier.dropFirst(GalaxySSIHealthCareFollowUp.prefix.count))) {
        UserDefaults.standard.set(token.uuidString, forKey: GalaxySSIHealthCareFollowUp.pendingKey)
        DispatchQueue.main.async {
          NotificationCenter.default.post(name: GalaxySSIHealthCareFollowUp.openNotification, object: nil)
        }
      }
      completionHandler()
      return
    }
    let contactId = (response.notification.request.content.userInfo[
      GalaxySSIContactNotificationPresentationPolicy.contactIdKey
    ] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if !contactId.isEmpty {
      UserDefaults.standard.set(contactId, forKey: "galaxyssi.pending_open_contact")
      DispatchQueue.main.async {
        NotificationCenter.default.post(
          name: .galaxySSIOpenContact,
          object: nil,
          userInfo: ["contactId": contactId]
        )
      }
    }
    if response.actionIdentifier == UNNotificationDefaultActionIdentifier,
       let token = GalaxySSIHealthSyncDelivery.token(response.notification.request.identifier) {
      UserDefaults.standard.set(token.uuidString, forKey: GalaxySSIHealthSyncDelivery.pendingKey)
      DispatchQueue.main.async {
        NotificationCenter.default.post(name: GalaxySSIHealthSyncDelivery.openNotification, object: nil)
      }
    }
    completionHandler()
  }

  func application(
    _ application: UIApplication,
    handleEventsForBackgroundURLSession identifier: String,
    completionHandler: @escaping () -> Void
  ) {
    if identifier == AgentIOSDefaultDownloadProvider.backgroundSessionIdentifier {
      AgentIOSDefaultDownloadProvider.shared.handleBackgroundEvents(
        identifier: identifier,
        completionHandler: completionHandler
      )
    } else if identifier == LocalModelArtifactDownloadCoordinator.backgroundSessionIdentifier {
      LocalModelArtifactDownloadCoordinator.handleBackgroundEvents(
        identifier: identifier,
        completionHandler: completionHandler
      )
    } else {
      completionHandler()
    }
  }
}

@MainActor
final class GalaxySSIStartupRuntime {
  let store: GalaxySSIStore
  let coordinator: MessageCoordinator
  let agentStartupRecovery: AgentStartupRecoveryCoordinator
  let voiceAgentRunRecovery: VoiceAgentRunRecoveryCoordinator
  let workflowTriggerCoordinator: AgentWorkflowTriggerCoordinator
  let backgroundScheduler: AgentProactiveBackgroundScheduler

  init?(defaults: UserDefaults = .standard, secrets: GalaxySSISecretStore = KeychainSecretStore.shared) {
    galaxySSIStartupLogger.notice("GalaxySSI runtime restoration started")
    guard UIApplication.shared.isProtectedDataAvailable else { return nil }
    let store = GalaxySSIStore(defaults: defaults, secrets: secrets)
    guard !store.savedStateUnavailable else {
      galaxySSIStartupLogger.error("Saved state unavailable; runtime restoration withheld")
      return nil
    }
    let coordinator = MessageCoordinator(store: store)
    self.store = store
    self.coordinator = coordinator
    self.agentStartupRecovery = AgentStartupRecoveryCoordinator()
    self.voiceAgentRunRecovery = .shared
    self.workflowTriggerCoordinator = AgentWorkflowTriggerCoordinator(coordinator: coordinator)
    self.backgroundScheduler = AgentProactiveBackgroundScheduler(store: store, coordinator: coordinator)
    AgentKnowledgeBackgroundScheduler.bind(database: store.agentKnowledgeDatabase)
    AgentKnowledgeStorageBackground.bind(database: store.agentKnowledgeDatabase)
    galaxySSIStartupLogger.notice("GalaxySSI runtime restoration finished")
  }
}

@MainActor
final class GalaxySSIStartupHandoff: ObservableObject {
  @Published private(set) var runtime: GalaxySSIStartupRuntime?
  @Published private(set) var restorationUnavailable = false
  private var started = false
  private var scenePhase: ScenePhase = .active
  private var requestedConversationID = ""
  private var sceneSelectionRestored = false

  func start() {
    guard !started else { return }
    started = true
    restorationUnavailable = false
    Task { @MainActor [weak self] in
      try? await Task.sleep(nanoseconds: Self.minimumVisibleNanoseconds)
      guard let self, !Task.isCancelled else { return }
      guard let runtime = GalaxySSIStartupRuntime() else {
        self.restorationUnavailable = true
        self.started = false
        return
      }
      activateRequestedConversation(in: runtime.store)
      applyScenePhase(to: runtime.store)
      self.runtime = runtime
    }
  }

  func handleScenePhase(_ phase: ScenePhase) {
    scenePhase = phase
    guard let store = runtime?.store else {
      if phase == .active && restorationUnavailable { start() }
      return
    }
    applyScenePhase(to: store)
  }

  func activateConversation(_ conversationID: String) {
    requestedConversationID = conversationID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard let store = runtime?.store else { return }
    activateRequestedConversation(in: store)
  }

  func restoreSceneConversation(_ conversationID: String) {
    guard !sceneSelectionRestored else { return }
    sceneSelectionRestored = true
    guard requestedConversationID.isEmpty else { return }
    activateConversation(conversationID)
  }

  private func activateRequestedConversation(in store: GalaxySSIStore) {
    guard !requestedConversationID.isEmpty else { return }
    _ = store.switchAgentSession(requestedConversationID)
  }

  private func applyScenePhase(to store: GalaxySSIStore) {
    if scenePhase == .active {
      store.restoreRuntimePlaintextAfterForeground()
      GalaxySSIRuntimePlaintextProtection.leaveRuntimeBoundary()
    } else {
      runtime?.coordinator.voiceAppContexts.clear()
      store.clearRuntimePlaintextForBackground()
      GalaxySSIRuntimePlaintextProtection.enterRuntimeBoundary()
    }
  }

  static let minimumVisibleNanoseconds: UInt64 = 300_000_000
}

@main
struct GalaxySSIApp: App {
  @UIApplicationDelegateAdaptor(GalaxySSIAppDelegate.self) private var appDelegate

  var body: some Scene {
    WindowGroup {
      GalaxySSIAppScene()
    }
  }
}

private struct GalaxySSIAppScene: View {
  @Environment(\.scenePhase) private var scenePhase
  @SceneStorage("galaxyssi.agent.activeConversationID") private var sceneConversationID = ""
  @StateObject private var startup = GalaxySSIStartupHandoff()

  var body: some View {
    Group {
      if let runtime = startup.runtime {
        GalaxySSIRuntimeRoot(runtime: runtime)
      } else if startup.restorationUnavailable {
        GalaxySSISavedStateRecoveryView(retry: startup.start)
      } else {
        GalaxySSIStartupHandoffView()
      }
    }
    .onAppear {
      startup.handleScenePhase(scenePhase)
      startup.restoreSceneConversation(sceneConversationID)
      startup.start()
    }
    .onChange(of: scenePhase, perform: startup.handleScenePhase)
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
      if scenePhase == .active { startup.start() }
    }
    .onContinueUserActivity(GalaxySSIConversationSceneController.activityType) { activity in
      startup.activateConversation(
        GalaxySSIConversationSceneController.conversationID(from: activity)
      )
    }
  }
}

private struct GalaxySSIRuntimeRoot: View {
  @SceneStorage("galaxyssi.agent.activeConversationID") private var sceneConversationID = ""
  let runtime: GalaxySSIStartupRuntime

  var body: some View {
    RootView()
      .onAppear { sceneConversationID = runtime.store.activeAgentConversationId }
      .onReceive(runtime.store.$activeAgentConversationId.removeDuplicates()) { sceneConversationID = $0 }
      .environmentObject(runtime.store)
      .environmentObject(runtime.coordinator)
      .environmentObject(runtime.agentStartupRecovery)
      .environmentObject(runtime.voiceAgentRunRecovery)
      .modifier(GalaxySSIHealthSleepReminderLifecycle(store: runtime.store))
      .modifier(GalaxySSIHealthMotionLifecycle(store: runtime.store))
      .modifier(GalaxySSIHealthReviewNotificationLifecycle(store: runtime.store))
      .modifier(GalaxySSIHealthCareFollowUpLifecycle(store: runtime.store))
      .modifier(AgentConversationGoalLifecycle(store: runtime.store))
      .modifier(AgentConversationalTeamLifecycle(store: runtime.store))
      .modifier(GalaxySSIHealthCareResearchLifecycle(store: runtime.store, coordinator: runtime.coordinator))
      .modifier(GalaxySSIHealthCareModelAttentionLifecycle(store: runtime.store, coordinator: runtime.coordinator))
      .galaxySSITextScale(runtime.store.displaySettings)
      .modifier(GalaxySSIHealthRecordingNotificationLifecycle(store: runtime.store))
      .modifier(GalaxySSIHealthSyncNotificationLifecycle(store: runtime.store))
      .modifier(GalaxySSIContactReminderOverlay(coordinator: runtime.coordinator, store: runtime.store))
      .onAppear {
        galaxySSIStartupLogger.notice("RootView appeared")
        runtime.agentStartupRecovery.start(
          store: runtime.store,
          reconcileLocalTasks: {
            await AgentStartupRecoverySequence.reconcileLocal(
              cancellations: { runtime.coordinator.reconcileInterruptedLocalCancellations() },
              cloud: { runtime.store.reconcileCloudDispatches() },
              interruptedNodes: { runtime.coordinator.reconcileInterruptedLocalPlanNodes() },
              planning: { await runtime.coordinator.recoverInterruptedInitialPlanning() }
            )
          },
          completion: {
            runtime.coordinator.start()
            runtime.voiceAgentRunRecovery.start()
            runtime.workflowTriggerCoordinator.start()
            runtime.backgroundScheduler.start()
          }
        )
        requestNotificationPermissionIfNeeded()
      }
  }

  private func requestNotificationPermissionIfNeeded() {
#if DEBUG
    guard ProcessInfo.processInfo.arguments.galaxySSIScreenshotRoute == nil else { return }
#endif
    UNUserNotificationCenter.current().getNotificationSettings { settings in
      guard settings.authorizationStatus == .notDetermined else { return }
      Task { @MainActor in
        _ = await NotificationService.requestAuthorization()
      }
    }
  }
}

private struct GalaxySSISavedStateRecoveryView: View {
  let retry: () -> Void
  private let language = LanguagePolicySettings.resolveInterface(LanguagePolicySettings.auto)

  var body: some View {
    ScrollView {
      VStack(spacing: 20) {
        GalaxySSILogoView(size: 52, cornerRadius: 12)
        Text(GalaxySSILocalization.string("galaxyssi.startup.storage_unavailable",
          fallback: "Saved data is unavailable", language: language))
          .font(.headline)
        Text(GalaxySSILocalization.string("galaxyssi.startup.storage_recovery",
          fallback: "GalaxySSI could not open saved data. Unlock your iPhone and retry. If the problem continues, keep the app installed to preserve your data.",
          language: language))
          .font(.body)
          .multilineTextAlignment(.center)
          .foregroundColor(.secondary)
        Button(action: retry) {
          Label(GalaxySSILocalization.string("galaxyssi.startup.storage_retry", fallback: "Retry", language: language),
            systemImage: "arrow.clockwise")
            .padding(.vertical, 10)
            .padding(.horizontal, 16)
        }
        .buttonStyle(.bordered)
      }
      .padding(28)
      .frame(maxWidth: 520)
      .frame(maxWidth: .infinity)
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .background(Color.galaxySSIPageBackground.ignoresSafeArea())
  }
}

private struct GalaxySSIStartupHandoffView: View {
  @State private var animated = false

  var body: some View {
    ZStack {
      Color.galaxySSIPageBackground.ignoresSafeArea()
      VStack(spacing: 18) {
        GalaxySSILogoView(size: 76, cornerRadius: 16)
          .scaleEffect(animated ? 1 : 0.94)
          .opacity(animated ? 1 : 0.72)
        ProgressView()
          .progressViewStyle(CircularProgressViewStyle(tint: .galaxySSIAccent))
          .accessibilityLabel(Text(GalaxySSILocalization.string(
            "galaxyssi.startup.loading",
            fallback: "Loading GalaxySSI",
            language: Locale.preferredLanguages.first ?? "en"
          )))
      }
    }
    .onAppear {
      withAnimation(.easeInOut(duration: 0.7).repeatForever(autoreverses: true)) {
        animated = true
      }
    }
  }
}

struct RootView: View {
  @Environment(\.scenePhase) private var scenePhase
  @EnvironmentObject private var store: GalaxySSIStore
  @State private var systemLocaleRevision = 0

  private var interfaceLanguage: String {
    // Re-evaluate automatic language after iOS reports a locale or time change.
    _ = systemLocaleRevision
    return LanguagePolicySettings.resolveInterface(store.languagePolicy.interfaceLanguage)
  }

  var body: some View {
    ZStack {
      launchContent
        .accentColor(.galaxySSIAccent)
        .galaxySSIInterfaceLanguage(interfaceLanguage)
        .id(interfaceLanguage)
      if scenePhase != .active {
        Color.galaxySSIPageBackground
          .ignoresSafeArea()
          .accessibilityHidden(true)
      }
    }
      .onReceive(NotificationCenter.default.publisher(for: NSLocale.currentLocaleDidChangeNotification)) { _ in
        systemLocaleRevision &+= 1
      }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in
        systemLocaleRevision &+= 1
      }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
        systemLocaleRevision &+= 1
      }
      .task {
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        guard !Task.isCancelled else { return }
        await GalaxySSINavigationContentPrewarm.prepare(store: store)
      }
  }

  @ViewBuilder
  private var launchContent: some View {
#if DEBUG
    switch ProcessInfo.processInfo.arguments.galaxySSIScreenshotRoute {
    case "sessions":
      GalaxySSIMainTabView(initialTab: .sessions)
    case "discover":
      GalaxySSIMainTabView(initialTab: .discover)
    case "settings":
      GalaxySSIMainTabView(initialTab: .settings)
    case "add-contact":
      screenshotNavigation { AddContactView() }
    case "my-qr":
      screenshotNavigation { MyContactQRCodeView() }
    case "model-selection":
      screenshotNavigation { GalaxySSIAgentModelSelectionView() }
    case "local-model":
      screenshotNavigation { GalaxySSILocalModelLabView() }
    case "linux-runtime":
      screenshotNavigation { GalaxySSIOnDeviceRuntimeView() }
    case "voice":
      screenshotNavigation { GalaxySSIVoiceAssistantSettingsView() }
    case "permissions":
      screenshotNavigation { OnDeviceAgentPermissionsView() }
    case "memory":
      screenshotNavigation { GalaxySSIAgentMemoryView() }
    case "knowledge":
      screenshotNavigation { GalaxySSIAgentKnowledgeView() }
    case "system-status":
      screenshotNavigation { GalaxySSISystemStatusView() }
    case "cloud-model":
      AddCloudModelView()
    default:
      GalaxySSIMainTabView(initialTab: .agent)
    }
#else
    GalaxySSIMainTabView(initialTab: .agent)
#endif
  }

#if DEBUG
  private func screenshotNavigation<Content: View>(
    @ViewBuilder content: () -> Content
  ) -> some View {
    NavigationView(content: content)
      .navigationViewStyle(.stack)
  }
#endif
}

#if DEBUG
private extension Array where Element == String {
  var galaxySSIScreenshotRoute: String? {
    guard let flag = firstIndex(of: "-GalaxySSIScreenshotRoute"),
          indices.contains(flag + 1) else { return nil }
    return self[flag + 1]
  }
}
#endif

private extension View {
  @ViewBuilder
  func galaxySSITextScale(_ settings: AppDisplaySettings) -> some View {
    if let size = settings.textScale.dynamicTypeSize {
      dynamicTypeSize(size)
    } else {
      self
    }
  }

}

private extension AppTextScaleMode {
  var dynamicTypeSize: DynamicTypeSize? {
    switch self {
    case .system:
      return nil
    case .standard:
      return .large
    case .comfortable:
      return .xLarge
    case .large:
      return .xxLarge
    case .extraLarge:
      return .xxxLarge
    }
  }
}

private struct GalaxySSIConversationVoiceRiskConfirmation: Identifiable {
  let id = UUID()
  var transcript: String
  var risk: VoiceCommandRisk
  var correctionReview: VoiceTranscriptCorrectionReview?
  var sessionId: String
}

struct ConversationView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @Environment(\.dismiss) private var dismiss
  @Environment(\.scenePhase) private var scenePhase
  @State private var conversationVisible = false
  @State private var conversationWindowFocused = false
  @EnvironmentObject private var store: GalaxySSIStore
  @EnvironmentObject private var coordinator: MessageCoordinator
  @State private var draft = ""
  @State private var attachments: [GalaxySSIDraftAttachment] = []
  @State private var attachmentMenuPresented = false
  @State private var fileImporterPresented = false
  @State private var fileAttachmentOwner: String?
  @State private var fileAttachmentRequest: UUID?
  @State private var fileDocumentRecipient: ComposerPeerDocumentRoute?
  @State private var fileDocumentProfile: String?
  @State private var fileDocumentGeneration: UInt64?
  @State private var cameraPickerPresented = false
  @State private var cameraAttachmentOwner: String?
  @State private var attachmentError = ""
  @State private var contactReminderSettingsPresented = false
  @State private var composerTextModeActive = false
  @State private var retryingMessageIDs: Set<UUID> = []
  @State private var transcribingVoiceMessageIDs: Set<UUID> = []
  @State private var peerMessageActions: GalaxySSIPeerMessageActionTarget?
  @State private var peerVoiceTranscriptionError = ""
  @State private var cloudModelSwitchPresented = false
  @State private var runtimeArtifactPreview: GalaxySSIRuntimeArtifactPreview?
  @State private var runtimeArtifactDocument: GalaxySSIRuntimeArtifactDocument?
  @State private var runtimeArtifactExportPresented = false
  @State private var runtimeArtifactExportFilename = ""
  @State private var runtimeArtifactError = ""
  @State private var agentSessionsShortcutActive = false
  @State private var scanShortcutActive = false
  @State private var visibleMessageCount = 100
  @State private var loadingOlderMessages = false
  @State private var messageHistoryHasMore = true
  @State private var initialMessageScrollCompleted = false
  @State private var messageContentHeight: CGFloat = 0
  @State private var messageViewportHeight: CGFloat = 0
  @State private var messageViewportNearLatest = true
  @State private var messageWindowScope = ""
  @State private var messageViewportEpoch = GalaxySSIChatViewportEpoch()
  @State private var messageViewportSuspended = false
  @State private var messageViewportDragging = false
  @State private var pinLatestAfterSend = false
  @State private var visibleMessageAnchor: GalaxySSIChatViewportAnchor?
  @State private var pendingMessageAnchor: GalaxySSIChatViewportAnchor?
  @State private var pickerMessageAnchor: GalaxySSIChatViewportAnchor?
  @State private var pickerViewportDetached = false
  @State private var messageWindowOldest: GalaxySSIChatHistoryCursor?
  @State private var messageWindowNewest: GalaxySSIChatHistoryCursor?
  @State private var messageScroll = GalaxySSIChatScrollReference()
  @State private var newPeerReply = false
  @State private var peerReplySnapshot: GalaxySSIReadingPosition.Snapshot?
  private let messageScrollSpace = "conversation-message-viewport"
  private let messageTail = "conversation-message-tail"
  @State private var pendingVoiceRiskConfirmation: GalaxySSIConversationVoiceRiskConfirmation?
  @State private var visibilityToken = UUID()
  var contactId: String
  var onNavigateToMainTab: ((GalaxySSIMainTab) -> Void)? = nil

  private var contact: GalaxySSIContact {
    store.contact(id: contactId) ?? GalaxySSIContact.hermes()
  }

  private func refreshVisibleContactReadState() {
    guard AgentReplyUnreadPolicy.canRead(
      visible: conversationVisible, active: scenePhase == .active, focused: conversationWindowFocused
    ) else {
      GalaxySSIVisibleConversationTracker.shared.markHidden(token: visibilityToken)
      return
    }
    GalaxySSIVisibleConversationTracker.shared.markVisible(contactId: contact.id, token: visibilityToken)
    if contact.id == "hermes" {
      for conversationId in Set(renderedMessages.map(\.conversationId)) {
        store.markAgentRepliesRead(conversationId: conversationId, rendered: renderedMessages)
      }
    } else {
      store.markContactRead(contact.id)
    }
    NotificationService.cancelIncomingMessage(contactId: contact.id)
  }

  private var deviceInputPolicy: AgentDeviceInputTargetPolicy {
    AgentDeviceProfileDetector.detect().inputTargetPolicy
  }

  private var isSystemNoticeContact: Bool {
    contact.id == "system"
  }

  private var displayedMessages: [ChatMessage] {
    let all = store.messages(for: contact.id)
    guard isAgentSessionContact,
          let active = store.agentSession(id: store.activeAgentConversationId),
          active.status == .active,
          active.mergedIntoConversationId.isBlank else {
      return all
    }
    return all.filter { $0.conversationId == active.id }
  }

  private var renderedMessages: [ChatMessage] {
    let window = displayedMessages.filter { message in
      let cursor = GalaxySSIChatHistoryCursor(message)
      return (messageWindowOldest.map { cursor >= $0 } ?? true) &&
        (messageWindowNewest.map { cursor <= $0 } ?? true)
    }
    return Array(window.suffix(visibleMessageCount))
  }

  private var waitingMessageIDs: Set<UUID> {
    AgentReplyWaitingIndicatorPolicy.waitingMessageIDs(
      messages: displayedMessages,
      pendingTurnIds: coordinator.pendingAgentReplyTurnIds
    )
  }

  private var contactStatusText: String {
    if contact.isDesktopHistoryOnly { return t("galaxyssi.status.disconnected", "Disconnected") }
    if isSystemNoticeContact {
      return t("chat_system_notice", "System Notifications")
    }
    if contact.isDesktopDeviceContact && !coordinator.transportConnected {
      return t("galaxyssi.peer.transport_offline", "GalaxySSI Link offline")
    }
    let setupDetail = contact.setupDetail.trimmingCharacters(in: .whitespacesAndNewlines)
    switch contact.deliveryMode {
    case .cloudAPI:
      return contact.selectedCloudModel?.modelId ?? contact.cloudProvider.ifBlank(t("galaxyssi.status.cloud_model", "Cloud model"))
    case .link, .pcConnector:
      return contact.isCommunicable
        ? t("chat_link_encrypted", "GalaxySSI Link encrypted")
        : setupDetail.ifBlank(t("galaxyssi.status.waiting_pairing", "Waiting for Desktop pairing"))
    case .local:
      return setupDetail.ifBlank(t("galaxyssi.status.local", "Local"))
    }
  }

  private var peerSendPending: Bool {
    coordinator.pendingPeerSendContactIds.contains(contact.id)
  }

  private var contactStatusIsOnline: Bool {
    contact.isCommunicable &&
      (!contact.isDesktopDeviceContact || coordinator.transportConnected)
  }

  private var cloudModelHeaderText: String {
    if let selected = contact.selectedCloudModel {
      return selected.displayName.ifBlank(selected.modelId)
    }
    return contact.cloudProvider.ifBlank(t("galaxyssi.status.cloud_model", "Cloud model"))
  }

  var body: some View {
    let firstRenderedMessageID = renderedMessages.first?.id
    VStack(spacing: 0) {
      conversationHeader
      ScrollViewReader { proxy in
        GeometryReader { viewport in
          ScrollView {
            LazyVStack(spacing: 10) {
              ForEach(Array(renderedMessages.enumerated()), id: \.element.id) { index, message in
                VStack(spacing: 10) {
                  conversationMessageRow(index: index, message: message,
                    firstRenderedMessageID: firstRenderedMessageID, proxy: proxy)
                }
                .id(message.id)
                .background(GalaxySSIReadingParagraphAnchor.RowMarker())
                .background {
                  GeometryReader { row in
                    Color.clear.preference(key: GalaxySSIChatMessageFramesKey.self,
                      value: [message.id: row.frame(in: .named(messageScrollSpace))])
                  }
                }
              }
              if messageWindowNewest != nil {
                Button(t("galaxyssi.agent.latest", "Back to latest")) {
                  openLatestMessageWindow()
                  scrollToMessageTail(proxy)
                }
                Button(t("chat_load_newer", "Show newer messages"), action: loadNewerMessages)
              }
              Color.clear.frame(height: 1).id(messageTail).accessibilityHidden(true)
            }
            .padding(.horizontal, 12)
            .padding(.top, 14)
            .padding(.bottom, 10)
            .background(GalaxySSIChatScrollResolver(reference: messageScroll))
            .background(GalaxySSIReadingParagraphAnchor(scope: peerReadingScope + ":" + messageViewportEpoch.revision.uuidString,
              holding: { scenePhase == .active && store.canRestoreMessageViewport && !messageViewportSuspended && !messageViewportDragging &&
                initialMessageScrollCompleted && !messageViewportNearLatest && pendingMessageAnchor == nil }))
            .background {
              GeometryReader { content in
                Color.clear.preference(
                  key: GalaxySSIChatMessageContentHeightKey.self,
                  value: content.size.height
                )
              }
            }
          }
          .coordinateSpace(name: messageScrollSpace)
          .overlay(alignment: .bottomTrailing) {
            if newPeerReply && !isSystemNoticeContact {
              GalaxySSIAgentLatestButton(title: t("galaxyssi.agent.latest", "Back to latest")) {
                messageViewportEpoch.invalidate()
                newPeerReply = false
                messageViewportNearLatest = true
                pinLatestAfterSend = true
                openLatestMessageWindow()
                scrollToMessageTail(proxy)
              }
              .padding(.trailing, 16).padding(.bottom, 12)
            }
          }
          .simultaneousGesture(DragGesture(minimumDistance: 12)
            .onChanged { value in
              guard !messageViewportDragging, abs(value.translation.height) >= abs(value.translation.width) else { return }
              messageViewportDragging = true
              messageViewportNearLatest = false
              pinLatestAfterSend = false
              pendingMessageAnchor = nil
              pickerMessageAnchor = nil
              loadingOlderMessages = false
              initialMessageScrollCompleted = true
              messageViewportEpoch.invalidate()
            }
            .onEnded { _ in messageViewportDragging = false })
          .background(Color.galaxySSIPageBackground)
          .onAppear {
            messageViewportHeight = viewport.size.height
            resetMessageWindowIfNeeded()
            peerReplySnapshot = .init(scope: peerReadingScope, messages: displayedMessages)
            scrollToInitialMessageIfReady(proxy)
          }
          .onChange(of: viewport.size.height) { height in
            messageViewportHeight = height
            scrollToInitialMessageIfReady(proxy)
            if pinLatestAfterSend { scrollToMessageTail(proxy) }
          }
          .onPreferenceChange(GalaxySSIChatMessageContentHeightKey.self) { height in
            messageContentHeight = height
            scrollToInitialMessageIfReady(proxy)
            if pinLatestAfterSend { scrollToMessageTail(proxy) }
          }
          .onPreferenceChange(GalaxySSIChatMessageFramesKey.self) { frames in
            guard !messageViewportSuspended, pendingMessageAnchor == nil else { return }
            if let (id, top) = GalaxySSIChatMessageViewportPolicy.firstVisible(frames, height: messageViewportHeight),
               let message = renderedMessages.first(where: { $0.id == id }) {
              visibleMessageAnchor = .init(cursor: GalaxySSIChatHistoryCursor(message), top: top)
            }
            let userScrolling = messageViewportDragging || messageScroll.view.map { $0.isTracking || $0.isDragging || $0.isDecelerating } == true
            if userScrolling, let id = renderedMessages.last?.id {
              messageViewportNearLatest = messageWindowNewest == nil &&
                (frames[id].map { $0.maxY <= messageViewportHeight + 1 } ?? false)
              if messageViewportNearLatest { newPeerReply = false }
            }
          }
          .onChange(of: messageViewportEpoch.revision) { _ in
            scrollToInitialMessageIfReady(proxy)
            if pinLatestAfterSend { scrollToMessageTail(proxy) }
          }
          .onChange(of: displayedMessages.count) { _ in
            if !initialMessageScrollCompleted {
              scrollToInitialMessageIfReady(proxy)
            } else if messageWindowNewest == nil, !messageViewportSuspended, !loadingOlderMessages,
                      GalaxySSIChatMessageViewportPolicy.followsLatest(
              systemNotifications: isSystemNoticeContact,
              nearLatest: messageViewportNearLatest
            ), let last = renderedMessages.last {
              withAnimation(deviceInputPolicy.reduceMotion ? nil : Animation.default) {
                proxy.scrollTo(last.id, anchor: .bottom)
              }
            }
            refreshVisibleContactReadState()
          }
          .onChange(of: GalaxySSIReadingPosition.Snapshot(scope: peerReadingScope, messages: displayedMessages)) { value in
            if scenePhase == .active, !messageViewportSuspended, !isSystemNoticeContact, !messageViewportNearLatest,
              GalaxySSIReadingPosition.newReply(previous: peerReplySnapshot, current: value) { newPeerReply = true }
            peerReplySnapshot = value
          }
          .onChange(of: peerReadingScope) { _ in
            newPeerReply = false
            peerReplySnapshot = .init(scope: peerReadingScope, messages: displayedMessages)
          }
          .onChange(of: waitingMessageIDs.count) { _ in
            guard !messageViewportSuspended, messageWindowNewest == nil,
                  GalaxySSIChatMessageViewportPolicy.followsLatest(
              systemNotifications: isSystemNoticeContact,
              nearLatest: messageViewportNearLatest
            ) else { return }
            guard let last = displayedMessages.last else { return }
            let animation: Animation? = deviceInputPolicy.reduceMotion ? nil : .default
            withAnimation(animation) {
              if waitingMessageIDs.contains(last.id) {
                proxy.scrollTo(
                  AgentReplyWaitingIndicatorPolicy.viewID(for: last),
                  anchor: .bottom
                )
              } else {
                proxy.scrollTo(last.id, anchor: .bottom)
              }
            }
          }
        }
      }
      if contact.isDesktopHistoryOnly {
        Text(t("galaxyssi.desktop_disconnect.history_only", "Desktop disconnected. This conversation is read-only."))
          .font(.footnote).foregroundColor(.secondary).padding()
      } else if !isSystemNoticeContact {
        Divider()
          .background(Color.galaxySSISeparator)
        if peerSendPending {
          HStack(spacing: 8) {
            ProgressView()
              .controlSize(.small)
            Text(t("galaxyssi.peer.send_pending", "Sending to device..."))
              .font(.caption)
              .foregroundColor(.galaxySSITextSecondary)
            Spacer(minLength: 0)
          }
          .padding(.horizontal, 14)
          .padding(.top, 8)
        }
        GalaxySSIConversationComposer(
          draft: $draft,
          attachments: $attachments,
          attachmentError: $attachmentError,
          attachmentMenuPresented: $attachmentMenuPresented,
          textModeActive: $composerTextModeActive,
          deviceInputPolicy: deviceInputPolicy,
          voiceSettings: store.voiceSettings,
          attachmentImageLimit: contact.isDesktopDeviceContact || isPhonePersonContact
            ? ComposerImageQuality.contactCompressedBytes : AgentImagePipeline.targetTransportBytes,
          dedicatedPeerVoiceCapture: GalaxySSIPeerVoiceMessageAudio.shouldUseDedicatedCapture(
            purpose: "chat_message",
            isPersonContact: isPhonePersonContact
          ),
          attachmentScope: composerAttachmentScope,
          attachmentPreviewBlocked: cameraPickerPresented || fileImporterPresented,
          onContactReminder: coordinator.canSendContactReminder(to: contact) ? sendContactReminder : nil,
          onContactReminderSettings: { contactReminderSettingsPresented = true },
          onReplaceAttachment: { scope, expected, edited in
            guard scope == composerAttachmentScope else { return false }
            return attachments.replaceComposerAttachment(expected, with: edited)
          },
          onNewSession: createAgentConversationFromChat,
          onOpenSessions: openAgentSessionsFromChat,
          onScan: openContactScannerFromChat,
          onTakePhoto: openCameraAttachmentPicker,
          onAddFile: openComposerFilePicker,
          onSend: sendCurrentMessage,
          onVoiceTranscript: sendVoiceTranscript,
          t: t
        )
        .disabled(peerSendPending)
      }
    }
    .background(Color.galaxySSIPageBackground.ignoresSafeArea())
    .background(navigationShortcuts)
    .background(GalaxySSIConversationFocusProbe(focused: $conversationWindowFocused))
    .navigationBarHidden(true)
    .onAppear {
      conversationVisible = true
      resetMessageWindowIfNeeded()
      resumeMessageViewport()
      refreshVisibleContactReadState()
    }
    .onChange(of: peerMessageActionScope) { _ in peerMessageActions = nil }
    .onChange(of: composerAttachmentScope) { _ in
      resetMessageWindowIfNeeded()
      refreshVisibleContactReadState()
    }
    .onChange(of: fileImporterPresented || cameraPickerPresented, perform: attachmentPickerViewportChanged)
    .onChange(of: scenePhase) { phase in
      if phase != .active { peerMessageActions = nil }
      if phase == .active { resumeMessageViewport() } else { suspendMessageViewport() }
      refreshVisibleContactReadState()
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      peerMessageActions = nil
      suspendMessageViewport()
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextDidRestore)) { _ in
      resumeMessageViewport()
    }
    .onChange(of: conversationWindowFocused) { _ in refreshVisibleContactReadState() }
    .onDisappear {
      peerMessageActions = nil
      conversationVisible = false
      if fileImporterPresented || cameraPickerPresented { pickerViewportDetached = true }
      loadingOlderMessages = false
      messageViewportDragging = false
      messageViewportEpoch.invalidate()
      GalaxySSIVisibleConversationTracker.shared.markHidden(token: visibilityToken)
      attachmentMenuPresented = false
    }
    .onChange(of: coordinator.pairingRevocationRevision) { _ in
      dismissIfRevoked()
    }
    .sheet(isPresented: $contactReminderSettingsPresented) {
      GalaxySSIContactReminderSettingsView(coordinator: coordinator, t: t)
    }
    .confirmationDialog(t("message_actions_title", "Message Actions"), isPresented: Binding(
      get: { peerMessageActions != nil }, set: { if !$0 { peerMessageActions = nil } }),
      titleVisibility: .visible, presenting: peerMessageActions) { target in
      peerMessageActionButtons(target)
    }
    .fileImporter(
      isPresented: $fileImporterPresented,
      allowedContentTypes: [.item],
      allowsMultipleSelection: true
    ) { result in
      switch result {
      case .success(let urls):
        receiveComposerFiles(urls)
      case .failure(let error):
        if fileAttachmentOwner == composerAttachmentScope { attachmentError = error.localizedDescription }
        fileAttachmentOwner = nil
        fileAttachmentRequest = nil
        fileDocumentRecipient = nil
        fileDocumentProfile = nil
        fileDocumentGeneration = nil
      }
    }
    .onChange(of: composerAttachmentScope) { _ in
      fileAttachmentOwner = nil
      fileAttachmentRequest = nil
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      fileAttachmentOwner = nil
      fileAttachmentRequest = nil
      fileDocumentRecipient = nil
      fileDocumentProfile = nil
      fileDocumentGeneration = nil
    }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
      cameraAttachmentOwner = nil
    }
    .fullScreenCover(isPresented: $cameraPickerPresented) {
      CameraAttachmentPickerView(
        onAttachment: { attachment in
          defer {
            cameraAttachmentOwner = nil
            cameraPickerPresented = false
          }
          guard cameraAttachmentOwner == composerAttachmentScope, scenePhase == .active else {
            var discarded = attachment
            discarded.wipeSensitive()
            return
          }
          appendAttachment(attachment)
        },
        onCancel: {
          cameraAttachmentOwner = nil
          cameraPickerPresented = false
        }
      )
    }
    .sheet(item: $runtimeArtifactPreview) { preview in
      GalaxySSIRuntimeArtifactPreviewView(preview: preview)
    }
    .fileExporter(
      isPresented: $runtimeArtifactExportPresented,
      document: runtimeArtifactDocument,
      contentType: runtimeArtifactDocument?.contentType ?? .data,
      defaultFilename: runtimeArtifactExportFilename
    ) { result in
      if case .failure(let error) = result {
        runtimeArtifactError = error.localizedDescription
      }
    }
    .alert(
      t("runtime_artifact.error.title", "Artifact unavailable"),
      isPresented: Binding(
        get: { !runtimeArtifactError.isEmpty },
        set: { if !$0 { runtimeArtifactError = "" } }
      )
    ) {
      Button(t("galaxyssi.common.done", "Done"), role: .cancel) {
        runtimeArtifactError = ""
      }
    } message: {
      Text(runtimeArtifactError)
    }
    .alert(
      t("peer_voice_transcription_failed", "Could not transcribe this voice message"),
      isPresented: Binding(
        get: { !peerVoiceTranscriptionError.isEmpty },
        set: { if !$0 { peerVoiceTranscriptionError = "" } }
      )
    ) {
      Button(t("galaxyssi.common.done", "Done"), role: .cancel) {
        peerVoiceTranscriptionError = ""
      }
    } message: {
      Text(peerVoiceTranscriptionError)
    }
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
          executeRiskConfirmedVoiceTranscript(confirmation)
        },
        secondaryButton: .cancel(Text(t("galaxyssi.voice.risk_confirmation_edit", "Edit"))) {
          editRiskConfirmedVoiceTranscript(confirmation)
        }
      )
    }
    .sheet(isPresented: $cloudModelSwitchPresented) {
      NavigationView {
        GalaxySSICloudModelSwitchView(contactId: contact.id, dismissAfterSelection: true)
          .environmentObject(store)
      }
      .navigationViewStyle(StackNavigationViewStyle())
    }
  }

  private func sendContactReminder() {
    if !coordinator.sendContactReminder(to: contact) {
      attachmentError = t("galaxyssi.contact_reminder.status.failed", "Could not send")
    }
  }

  @ViewBuilder
  private func conversationMessageRow(
    index: Int,
    message: ChatMessage,
    firstRenderedMessageID: UUID?,
    proxy: ScrollViewProxy
  ) -> some View {
    if GalaxySSIConversationDateDivider.shouldShow(
      for: message.createdAt,
      previous: index > 0 ? renderedMessages[index - 1].createdAt : nil
    ) {
      GalaxySSIConversationDateDivider(
        date: message.createdAt,
        language: interfaceLanguage
      )
    }
    let target = GalaxySSIPeerMessageActionTarget(scope: peerMessageActionScope, contactID: contact.id, messageID: message.id)
    MessageBubble(
      message: message,
      myAvatarData: store.profile.avatarData,
      myIdentityFingerprint: store.profile.identityFingerprint,
      remoteContact: contact,
      onAction: handleRichAction,
      isVoiceTranscriptionPending: transcribingVoiceMessageIDs.contains(message.id),
      isRetrying: retryingMessageIDs.contains(message.id),
      onRetry: { retryMessage(message) },
      onDelete: { performPeerMessageAction(.delete, target: target) },
      onMore: {
        if resolvePeerMessage(target) != nil { peerMessageActions = target }
      },
      onCopy: { performPeerMessageAction(.copy, target: target) },
      onTranscribe: { performPeerMessageAction(.transcribe, target: target) }
    )
    if waitingMessageIDs.contains(message.id) {
      AgentReplyWaitingIndicatorView()
        .frame(maxWidth: .infinity, alignment: .leading)
        .id(AgentReplyWaitingIndicatorPolicy.viewID(for: message))
    }
    if message.id == firstRenderedMessageID {
      Color.clear
        .frame(height: 1)
        .onAppear {
          loadOlderMessages(anchorID: message.id, proxy: proxy)
        }
    }
  }

  private var peerMessageActionScope: String { store.profile.identityFingerprint + ":" + composerAttachmentScope }

  private func resolvePeerMessage(_ target: GalaxySSIPeerMessageActionTarget) -> ChatMessage? {
    guard conversationVisible, scenePhase == .active else { return nil }
    return target.resolve(scope: peerMessageActionScope, contactID: contact.id) {
      store.persistedMessage(id: $0, contactId: $1)
    }
  }

  private func performPeerMessageAction(_ action: GalaxySSIPeerMessageAction, target: GalaxySSIPeerMessageActionTarget) {
    guard let message = resolvePeerMessage(target), GalaxySSIPeerMessageActionPolicy.actions(for: message).contains(action)
    else { return }
    switch action {
    case .copy: UIPasteboard.general.string = GalaxySSIMessageActionPolicy.copyText(for: message)
    case .transcribe: transcribePeerVoiceMessage(message)
    case .delete: store.deleteMessage(message.id, contactId: message.contactId)
    }
  }

  @ViewBuilder
  private func peerMessageActionButtons(_ target: GalaxySSIPeerMessageActionTarget) -> some View {
    if let message = resolvePeerMessage(target) {
      let actions = GalaxySSIPeerMessageActionPolicy.actions(for: message)
      if actions.contains(.copy) {
        Button(t("galaxyssi.common.copy", "Copy")) { performPeerMessageAction(.copy, target: target) }
      }
      if actions.contains(.transcribe) {
        Button(t("peer_voice_transcribe", "Transcribe")) { performPeerMessageAction(.transcribe, target: target) }
          .disabled(transcribingVoiceMessageIDs.contains(target.messageID))
      }
      if actions.contains(.delete) {
        Button(t("galaxyssi.message.delete", "Delete Message"), role: .destructive) {
          performPeerMessageAction(.delete, target: target)
        }
      }
    }
  }

  private func resetMessageWindowIfNeeded() {
    guard messageWindowScope != composerAttachmentScope else { return }
    messageWindowScope = composerAttachmentScope
    messageViewportEpoch.invalidate()
    messageViewportSuspended = false
    messageViewportDragging = false
    newPeerReply = false
    peerReplySnapshot = nil
    pinLatestAfterSend = false
    pendingMessageAnchor = nil
    pickerMessageAnchor = nil
    pickerViewportDetached = false
    visibleMessageAnchor = nil
    initialMessageScrollCompleted = false
    messageViewportNearLatest = true
    openLatestMessageWindow()
  }

  private func openLatestMessageWindow() {
    visibleMessageCount = 100
    loadingOlderMessages = false
    messageWindowNewest = nil
    let page = store.loadMessagePage(
      contactId: contact.id,
      conversationId: visibleAgentConversationId,
      pageSize: 100
    )
    messageWindowOldest = page.messages.first.map(GalaxySSIChatHistoryCursor.init)
    messageHistoryHasMore = page.hasMore
  }

  private func suspendMessageViewport() {
    guard !messageViewportSuspended, !messageWindowScope.isEmpty else { return }
    if !pinLatestAfterSend, isSystemNoticeContact || !messageViewportNearLatest {
      pendingMessageAnchor = pendingMessageAnchor ?? visibleMessageAnchor
    }
    messageViewportSuspended = true
    newPeerReply = false
    peerReplySnapshot = nil
    messageViewportDragging = false
    loadingOlderMessages = false
    messageViewportEpoch.invalidate()
  }

  private func attachmentPickerViewportChanged(_ presented: Bool) {
    if presented {
      pickerMessageAnchor = pinLatestAfterSend ? nil : visibleMessageAnchor
      pickerViewportDetached = false
      return
    }
    defer { pickerMessageAnchor = nil; pickerViewportDetached = false }
    guard let anchor = pickerMessageAnchor, !messageViewportSuspended, !pinLatestAfterSend,
          renderedMessages.contains(where: { $0.id.uuidString == anchor.cursor.messageId }) else { return }
    let unchanged = visibleMessageAnchor.map { $0.cursor == anchor.cursor && abs($0.top - anchor.top) < 1 } ?? false
    guard pickerViewportDetached || !unchanged else { return }
    pendingMessageAnchor = anchor
    initialMessageScrollCompleted = false
    messageViewportEpoch.invalidate()
  }

  private func resumeMessageViewport() {
    guard messageViewportSuspended, scenePhase == .active, conversationVisible,
          store.canRestoreMessageViewport else { return }
    messageViewportSuspended = false
    messageViewportEpoch.invalidate()
    initialMessageScrollCompleted = false
    if let anchor = pendingMessageAnchor,
       let window = store.restoreMessageViewport(contactId: contact.id, conversationId: visibleAgentConversationId,
                                                  around: anchor.cursor) {
      visibleMessageCount = 100
      messageWindowOldest = window.oldest
      messageWindowNewest = window.newest
      messageHistoryHasMore = window.hasOlder
    } else {
      pendingMessageAnchor = nil
      openLatestMessageWindow()
    }
  }

  private func scrollToMessageTail(_ proxy: ScrollViewProxy) {
    guard !messageViewportSuspended, messageWindowNewest == nil else { return }
    let ticket = messageViewportEpoch.revision
    DispatchQueue.main.async {
      guard messageViewportEpoch.accepts(ticket), !messageViewportSuspended else { return }
      proxy.scrollTo(messageTail, anchor: .bottom)
    }
  }

  private func scrollToInitialMessageIfReady(_ proxy: ScrollViewProxy) {
    guard !initialMessageScrollCompleted, !messageViewportSuspended,
          messageContentHeight > 0,
          messageViewportHeight > 0 else { return }
    let initialPosition = GalaxySSIChatMessageViewportPolicy.initialPosition(
      systemNotifications: isSystemNoticeContact,
      contentHeight: messageContentHeight,
      viewportHeight: messageViewportHeight
    )
    let initialMessage = initialPosition == .first
      ? renderedMessages.first
      : renderedMessages.last
    let restored = pendingMessageAnchor
    guard let id = restored.flatMap({ UUID(uuidString: $0.cursor.messageId) }) ?? initialMessage?.id else { return }
    let ticket = messageViewportEpoch.revision
    DispatchQueue.main.async {
      guard messageViewportEpoch.accepts(ticket), !messageViewportSuspended, !initialMessageScrollCompleted else { return }
      initialMessageScrollCompleted = true
      proxy.scrollTo(id, anchor: restored != nil || initialPosition == .first ? .top : .bottom)
      if let restored {
        DispatchQueue.main.async {
          guard messageViewportEpoch.accepts(ticket), !messageViewportSuspended else { return }
          messageScroll.adjustTop(by: -restored.top)
          pendingMessageAnchor = nil
        }
      }
    }
  }

  private func dismissIfRevoked() {
    guard coordinator.lastRevokedContactIds.contains(contactId) else { return }
    dismiss()
  }

  private func loadOlderMessages(anchorID: UUID, proxy: ScrollViewProxy) {
    guard initialMessageScrollCompleted,
          !loadingOlderMessages, !messageViewportSuspended, pendingMessageAnchor == nil,
          !pinLatestAfterSend, messageHistoryHasMore else { return }
    loadingOlderMessages = true
    let page = store.loadMessagePage(
      contactId: contact.id,
      conversationId: visibleAgentConversationId,
      before: renderedMessages.first,
      pageSize: 100
    )
    visibleMessageCount += page.messages.count
    messageWindowOldest = page.messages.first.map(GalaxySSIChatHistoryCursor.init) ?? messageWindowOldest
    messageHistoryHasMore = page.hasMore
    let ticket = messageViewportEpoch.revision
    DispatchQueue.main.async {
      guard messageViewportEpoch.accepts(ticket), !messageViewportSuspended else { return }
      proxy.scrollTo(anchorID, anchor: .top)
      loadingOlderMessages = false
    }
  }

  private func loadNewerMessages() {
    guard !messageViewportSuspended, let cursor = messageWindowNewest else { return }
    let page = store.loadNewerMessagePage(contactId: contact.id, conversationId: visibleAgentConversationId, after: cursor)
    visibleMessageCount += page.messages.count
    messageWindowNewest = page.nextCursor
  }

  private var visibleAgentConversationId: String? {
    guard isAgentSessionContact,
          let active = store.agentSession(id: store.activeAgentConversationId),
          active.status == .active,
          active.mergedIntoConversationId.isBlank else { return nil }
    return active.id
  }

  @ViewBuilder
  private var conversationHeader: some View {
    if isSystemNoticeContact {
      ZStack {
        Text(contactTitle)
          .font(.system(size: 17, weight: .semibold))
          .foregroundColor(.galaxySSITextPrimary)
          .lineLimit(1)
        HStack {
          conversationBackButton
          Spacer()
        }
      }
      .padding(.horizontal, 8)
      .frame(height: 56)
      .background(Color.galaxySSIBarBackground)
    } else {
      HStack(spacing: 8) {
        conversationBackButton
        contactIdentityHeader
        Spacer(minLength: 8)
        if contact.isCommunicable && ["person", "device"].contains(contact.type.lowercased()) {
          Button {
            coordinator.voiceAppContexts.openVoice(.init(surface: .contact, contactID: contact.id))
          } label: {
            Image(systemName: "waveform").frame(width: 44, height: 44)
          }
          .buttonStyle(.plain)
          .accessibilityLabel(Text(t("voice_app_open_controls", "Voice controls")))
        }
        if contact.deliveryMode == .cloudAPI {
          Button {
            cloudModelSwitchPresented = true
          } label: {
            HStack(spacing: 5) {
              Image(systemName: "cloud.fill")
                .font(.system(size: 13, weight: .semibold))
              Text(cloudModelHeaderText)
                .font(.system(size: 12, weight: .semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.72)
            }
            .foregroundColor(.galaxySSIInsightText)
            .padding(.horizontal, 8)
            .frame(maxWidth: 126, minHeight: 32)
            .background(Color.galaxySSIInsightBackground)
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
          }
          .buttonStyle(.plain)
        }
      }
      .padding(.horizontal, 8)
      .frame(height: 56)
      .background(Color.galaxySSIBarBackground)
    }
  }

  private var conversationBackButton: some View {
    Button {
      if GalaxySSIPeerComposerActionPolicy.consumesBackAction(
        actionTrayPresented: attachmentMenuPresented
      ) {
        attachmentMenuPresented = false
      } else if composerTextModeActive {
        composerTextModeActive = false
      } else {
        dismiss()
      }
    } label: {
      Image(systemName: "chevron.left")
        .font(.system(size: 22, weight: .semibold))
        .foregroundColor(.galaxySSITextPrimary)
    }
    .buttonStyle(.plain)
    .accessibilityLabel(Text(t("galaxyssi.common.back", "Back")))
  }

  private var contactIdentityHeader: some View {
    HStack(spacing: 8) {
      AvatarView(contact: contact, size: 30)
      VStack(alignment: .leading, spacing: 3) {
        Text(contactTitle)
          .font(.system(size: 16, weight: .semibold))
          .foregroundColor(.galaxySSITextPrimary)
          .lineLimit(1)
        HStack(spacing: 5) {
          Circle()
            .fill(contactStatusIsOnline ? Color.galaxySSIAccent : Color.galaxySSITextSecondary)
            .frame(width: 7, height: 7)
          Text(contactStatusText)
            .font(.system(size: 11))
            .foregroundColor(.galaxySSITextSecondary)
            .lineLimit(1)
        }
      }
    }
  }

  private var contactTitle: String {
    switch contact.id {
    case "system":
      return t("chat_system_notice", "System Notifications")
    case "me":
      return store.profile.name.ifBlank(GalaxySSIDeviceIdentityName.current(profile: store.profile))
    default:
      return contact.displayName
    }
  }

  @ViewBuilder
  private var navigationShortcuts: some View {
    NavigationLink(
      destination: GalaxySSIConversationHubView(),
      isActive: $agentSessionsShortcutActive
    ) {
      EmptyView()
    }
    .hidden()

    NavigationLink(
      destination: AddContactView(
        autoOpenScanner: true,
        onAgentAdded: openScannedAgentConversationFromChat
      ),
      isActive: $scanShortcutActive
    ) {
      EmptyView()
    }
    .hidden()
  }

  private var isAgentSessionContact: Bool {
    !contact.isDesktopHistoryOnly && (contact.id == "hermes" || contact.type == "agent" || contact.deliveryMode == .cloudAPI)
  }

  private var runtimeArtifactManagedRoots: [URL] {
    let root = AgentIOSDefaultOnDeviceRuntimeProvider.defaultRuntimeRootURL()
    return [
      root,
      root.appendingPathComponent("runs", isDirectory: true),
      root.appendingPathComponent("runs/artifacts", isDirectory: true),
      root.appendingPathComponent("artifacts", isDirectory: true)
    ]
  }

  private func handleRichAction(_ action: AgentRichAction) {
    guard action.verb == "preview_runtime_artifact" || action.verb == "save_runtime_artifact" else {
      return
    }
    guard let payload = AgentRuntimeArtifactActionPayload.decode(action.value) else {
      runtimeArtifactError = t("runtime_artifact.error.invalid", "The artifact information is invalid.")
      return
    }
    do {
      let data = try AgentRuntimeArtifactUi.readVerified(
        payload: payload,
        managedRoots: runtimeArtifactManagedRoots
      )
      if action.verb == "preview_runtime_artifact" {
        runtimeArtifactPreview = GalaxySSIRuntimeArtifactPreview(
          title: payload.displayName,
          content: try AgentRuntimeArtifactUi.preview(data: data, path: payload.relativePath)
        )
      } else {
        runtimeArtifactDocument = GalaxySSIRuntimeArtifactDocument(data: data, contentType: payload.exportContentType)
        runtimeArtifactExportFilename = payload.displayName
        runtimeArtifactExportPresented = true
      }
    } catch {
      runtimeArtifactError = error.localizedDescription
    }
  }

  private func sendCurrentMessage() {
    guard !attachments.contains(where: \.requiresInitialComposerImageReview) else {
      attachmentError = t("composer_attachment_review_required", "Review the selected images before sending.")
      return
    }
    let cleanDraft = draft.trimmingCharacters(in: .whitespacesAndNewlines)
    let outgoingAttachments = attachments
    let target = contact
    let scope = composerAttachmentScope
    let text = cleanDraft.ifBlank(attachmentLabel(for: outgoingAttachments))
    let agentGoal = cleanDraft.isEmpty && !outgoingAttachments.isEmpty
      ? t("agent_attachment_default_goal", "Inspect and understand the attached content first. Infer the user's most likely goal from its content, type, conversation context, and common use cases, then directly complete the most helpful relevant action. If several interpretations are reasonable, act on the most probable reversible one and briefly state the assumption. Ask one minimal question only when the content cannot be read or no reasonable intent can be inferred.")
      : ""
    draft = ""
    attachments.removeAll()
    attachmentError = ""
    Task {
      var sensitiveAttachments = outgoingAttachments
      defer { sensitiveAttachments.wipeSensitive() }
      await coordinator.send(
        text,
        to: target,
        attachments: sensitiveAttachments,
        agentGoalOverride: agentGoal,
        onOutgoing: { _ in
          guard scope == composerAttachmentScope, conversationVisible,
                !messageViewportSuspended else { return }
          pendingMessageAnchor = nil
          pickerMessageAnchor = nil
          initialMessageScrollCompleted = true
          pinLatestAfterSend = true
          openLatestMessageWindow()
          messageViewportEpoch.invalidate()
        }
      )
    }
  }

  private func retryMessage(_ message: ChatMessage) {
    guard message.isMine,
          message.deliveryStatus == .failed,
          message.richOutputJson.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          !message.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          retryingMessageIDs.insert(message.id).inserted else {
      return
    }
    Task { @MainActor in
      _ = await coordinator.send(message.content, to: contact, requestKind: message.requestKind)
      retryingMessageIDs.remove(message.id)
    }
  }

  private func transcribePeerVoiceMessage(_ message: ChatMessage) {
    guard transcribingVoiceMessageIDs.insert(message.id).inserted else { return }
    let settings = store.voiceSettings
    let profile = store.profile.identityFingerprint
    let scope = peerMessageActionScope
    Task {
      defer { transcribingVoiceMessageIDs.remove(message.id) }
      do {
        let transcript = try await GalaxySSIPeerVoiceTranscriber.shared.transcribe(
          message: message,
          settings: settings
        )
        guard store.profile.identityFingerprint == profile else { return }
        _ = store.updateVoiceTranscript(transcript, messageId: message.id, contactId: message.contactId)
      } catch {
        guard scope == peerMessageActionScope, conversationVisible, scenePhase == .active else { return }
        peerVoiceTranscriptionError = t(
          "peer_voice_transcription_failed",
          error.localizedDescription.ifBlank("Could not transcribe this voice message")
        )
      }
    }
  }

  private func sendVoiceTranscript(_ submission: GalaxySSIVoiceTranscriptSubmission) {
    let transcript = submission.text.trimmingCharacters(in: .whitespacesAndNewlines)
    if isPhonePersonContact,
       let audioData = submission.audioData,
       !audioData.isEmpty {
      let attachment = phoneVoiceAttachment(
        submission: submission,
        data: audioData
      )
      Task {
        _ = await coordinator.send(
          "",
          to: contact,
          attachments: [attachment],
          peerMessageKind: "voice",
          peerDurationMillis: submission.audioDurationMillis
        )
      }
      return
    }
    guard !transcript.isEmpty else { return }
    draft = transcript
    let risk = DefaultVoiceCommandRiskClassifier.classify(transcript)
    let sessionId = VoiceExecutionLedgerBridge.register(
      sessionId: submission.sessionId,
      text: transcript,
      correctionReview: submission.correctionReview,
      risk: risk
    )
    if let review = submission.correctionReview {
      _ = VoiceCorrectionJournal.shared.persist(
        review: review,
        conversationId: isAgentSessionContact
          ? store.activeAgentConversationId.ifBlank(contact.id)
          : contact.id,
        turnId: review.sessionId,
        risk: risk
      )
    }
    if risk >= .high {
      pendingVoiceRiskConfirmation = GalaxySSIConversationVoiceRiskConfirmation(
        transcript: transcript,
        risk: risk,
        correctionReview: submission.correctionReview,
        sessionId: sessionId
      )
      return
    }
    guard VoiceExecutionLedgerBridge.claimPrimaryDispatch(sessionId: sessionId) else { return }
    sendCurrentMessage()
  }

  private var isPhonePersonContact: Bool {
    contact.type.caseInsensitiveCompare("person") == .orderedSame &&
      !contact.isDesktopDeviceContact &&
      contact.opaquePhoneRoutes?.isOpaqueV2Valid == true
  }

  private func phoneVoiceAttachment(
    submission: GalaxySSIVoiceTranscriptSubmission,
    data: Data
  ) -> GalaxySSIDraftAttachment {
    let identity = submission.sessionId.trimmingCharacters(in: .whitespacesAndNewlines)
      .ifBlank(UUID().uuidString.lowercased())
    let stem = "voice-\(identity.prefix(80))"
    let fileExtension = submission.audioFileExtension.ifBlank("wav")
    let sourceURL = submission.audioSourceURL
    return GalaxySSIDraftAttachment(
      id: identity,
      displayName: "\(stem).\(fileExtension)",
      mimeType: submission.audioMimeType,
      data: data,
      sourceDescription: sourceURL?.absoluteString ?? ""
    )
  }

  private func executeRiskConfirmedVoiceTranscript(
    _ confirmation: GalaxySSIConversationVoiceRiskConfirmation
  ) {
    guard VoiceExecutionLedgerBridge.claimPrimaryDispatch(sessionId: confirmation.sessionId) else {
      return
    }
    draft = confirmation.transcript
    sendCurrentMessage()
  }

  private func editRiskConfirmedVoiceTranscript(
    _ confirmation: GalaxySSIConversationVoiceRiskConfirmation
  ) {
    VoiceExecutionLedgerBridge.markUserEdited(sessionId: confirmation.sessionId)
    if let sessionId = confirmation.correctionReview?.sessionId {
      _ = VoiceCorrectionJournal.shared.markUserEdited(sessionId: sessionId)
    }
    draft = confirmation.transcript
    composerTextModeActive = true
  }

  private func voiceRiskLabel(_ risk: VoiceCommandRisk) -> String {
    switch risk {
    case .critical:
      return t("galaxyssi.voice.risk_critical", "critical")
    case .high:
      return t("galaxyssi.voice.risk_high", "high")
    case .medium:
      return t("galaxyssi.voice.risk_medium", "medium")
    case .low:
      return t("galaxyssi.voice.risk_low", "low")
    case .conversation:
      return t("galaxyssi.voice.risk_conversation", "conversation")
    }
  }

  private func createAgentConversationFromChat() {
    _ = store.createAgentSession(title: t("galaxyssi.agent_session.new", "New session"), useRememberedSelection: true)
    draft = ""
    attachments.wipeSensitive()
    attachmentError = ""
    if let onNavigateToMainTab {
      onNavigateToMainTab(.agent)
    } else {
      agentSessionsShortcutActive = true
    }
  }

  private func openAgentSessionsFromChat() {
    agentSessionsShortcutActive = true
  }

  private func openContactScannerFromChat() {
    scanShortcutActive = true
  }

  private func openScannedAgentConversationFromChat(_ targetIDs: [String]) {
    scanShortcutActive = false
    Task { @MainActor in
      let delays: [UInt64] = [0, 300_000_000, 900_000_000, 1_800_000_000]
      var previousDelay: UInt64 = 0
      for delay in delays {
        if delay > previousDelay {
          try? await Task.sleep(nanoseconds: delay - previousDelay)
        }
        previousDelay = delay
        guard ScannedAgentConversationRouter.open(
          targetIDs: targetIDs,
          store: store,
          title: t("galaxyssi.agent_session.new", "New session")
        ) != nil else { continue }
        draft = ""
        attachments.wipeSensitive()
        attachmentError = ""
        if let onNavigateToMainTab {
          onNavigateToMainTab(.agent)
        } else {
          agentSessionsShortcutActive = true
        }
        return
      }
    }
  }

  private var composerAttachmentScope: String {
    contact.id + ":" + (visibleAgentConversationId ?? "")
  }
  private var peerReadingScope: String { store.profile.identityFingerprint + ":" + composerAttachmentScope }

  private func openCameraAttachmentPicker() {
    guard UIImagePickerController.isSourceTypeAvailable(.camera) else {
      attachmentError = t("agent_attachment_camera_unavailable", "Camera is unavailable")
      return
    }
    switch AVCaptureDevice.authorizationStatus(for: .video) {
    case .denied, .restricted:
      attachmentError = t("galaxyssi.scanner.camera_access_required", "Camera access is required to scan GalaxySSI QR codes.")
    case .authorized, .notDetermined:
      cameraAttachmentOwner = composerAttachmentScope
      cameraPickerPresented = true
    @unknown default:
      cameraAttachmentOwner = composerAttachmentScope
      cameraPickerPresented = true
    }
  }

  private func attachmentLabel(for values: [GalaxySSIDraftAttachment]) -> String {
    switch values.count {
    case 0:
      return ""
    case 1:
      return values[0].label
    default:
      return String(format: t("agent_attachment_count", "%d attachments"), values.count)
    }
  }

  private func openComposerFilePicker() {
    fileAttachmentOwner = composerAttachmentScope
    fileAttachmentRequest = UUID()
    fileDocumentRecipient = ComposerPeerDocumentRoute(contact: contact, links: store.serverLinks)
    fileDocumentProfile = store.profile.identityFingerprint
    fileDocumentGeneration = store.runtimePlaintextGeneration
    fileImporterPresented = true
  }

  private func receiveComposerFiles(_ urls: [URL]) {
    let owner = fileAttachmentOwner, request = fileAttachmentRequest
    let recipient = fileDocumentRecipient, profile = fileDocumentProfile, generation = fileDocumentGeneration
    fileAttachmentOwner = nil
    fileDocumentRecipient = nil
    fileDocumentProfile = nil
    fileDocumentGeneration = nil
    guard recipient != nil || request != nil else { return }
    Task { @MainActor in
      defer { if fileAttachmentRequest == request { fileAttachmentRequest = nil } }
      func runtimeCurrent() -> Bool {
        UIApplication.shared.applicationState == .active && store.canRestoreMessageViewport &&
          profile == store.profile.identityFingerprint && generation == store.runtimePlaintextGeneration
      }
      func isCurrent() -> Bool {
        request != nil && fileAttachmentRequest == request && owner == composerAttachmentScope && conversationVisible &&
          scenePhase == .active && runtimeCurrent()
      }
      func documentTarget() -> GalaxySSIContact? {
        guard runtimeCurrent(), let recipient, let latest = store.contacts.first(where: { $0.id == recipient.contactID }),
              ComposerPeerDocumentRoute(contact: latest, links: store.serverLinks) == recipient else { return nil }
        return latest
      }
      await ComposerFileSelection.deliver(urls, isCurrent: isCurrent,
        isDocumentCurrent: { recipient == nil ? isCurrent() : documentTarget() != nil },
        onImage: appendAttachment, onDocument: { attachment in
        guard recipient != nil else { appendAttachment(attachment); return }
        guard let target = documentTarget() else { return }
        if !(await coordinator.send("", to: target, attachments: [attachment])), isCurrent() {
          attachmentError = coordinator.lastError.ifBlank(t("composer_attachment_send_failed", "Could not send the file."))
        }
      }, onFailure: { attachmentError = $0.localizedDescription })
    }
  }

  private func appendAttachment(_ attachment: GalaxySSIDraftAttachment) {
    guard GalaxySSIAttachmentPayloadBuilder.accepted(attachment, existing: attachments) else {
      attachmentError = t("agent_attachment_rejected", "Some attachments were skipped. You can add up to 10 files, 64 MB each.")
      return
    }
    attachments.append(attachment)
    attachmentError = ""
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct MessageDetailView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @Environment(\.dismiss) private var dismiss
  @EnvironmentObject private var store: GalaxySSIStore
  var message: ChatMessage
  var contact: GalaxySSIContact

  var body: some View {
    NavigationView {
      Form {
        Section(t("galaxyssi.message.section", "Message")) {
          Text(messageSenderName)
          Text(message.content)
            .textSelection(.enabled)
          detailRow(t("galaxyssi.message.sent_time", "Sent Time"), message.createdAt.formatted(date: .abbreviated, time: .standard))
          detailRow(
            t("galaxyssi.common.status", "Status"),
            GalaxySSIChatDeliveryStatus.title(message.deliveryStatus, language: interfaceLanguage)
          )
        }
        Section(t("galaxyssi.security.status", "Security Status")) {
          Text(securityStatusText)
            .foregroundColor(.secondary)
        }
        Section(t("galaxyssi.delivery.trace", "Delivery Trace")) {
          if message.deliveryTrace.isEmpty {
            Text(t("galaxyssi.delivery.no_trace", "No trace yet"))
              .foregroundColor(.secondary)
          } else {
            ForEach(message.deliveryTrace) { event in
              VStack(alignment: .leading, spacing: 4) {
                HStack {
                  Text(event.displayTitle)
                  Spacer()
                  Text(event.createdAt, style: .time)
                    .font(.caption)
                    .foregroundColor(.secondary)
                }
                if !event.detail.isEmpty {
                  Text(event.detail)
                    .font(.caption)
                    .foregroundColor(.secondary)
                    .textSelection(.enabled)
                }
              }
            }
          }
        }
        if hasIdentifiers {
          Section(t("galaxyssi.identifiers", "Identifiers")) {
            if !message.conversationId.isEmpty {
              detailRow(t("galaxyssi.identifier.conversation", "Conversation"), message.conversationId)
            }
            if !message.turnId.isEmpty {
              detailRow(t("galaxyssi.identifier.turn", "Turn"), message.turnId)
            }
            if !message.remoteMessageId.isEmpty {
              detailRow(t("galaxyssi.identifier.remote_message", "Remote Message"), message.remoteMessageId)
            }
          }
        }
      }
      .navigationTitle(t("galaxyssi.message.actions", "Message Actions"))
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button(t("galaxyssi.common.done", "Done")) {
            dismiss()
          }
        }
      }
    }
  }

  private var securityStatusText: String {
    switch contact.deliveryMode {
    case .link, .pcConnector:
      return t("galaxyssi.security.link", "Protected by the GalaxySSI Link end-to-end session")
    case .cloudAPI:
      return t("galaxyssi.security.cloud", "Protected locally; cloud model requests use the configured provider endpoint")
    case .local:
      return t("galaxyssi.security.local", "Stored locally on this device")
    }
  }

  private var messageSenderName: String {
    if message.isMine {
      return t("galaxyssi.message.sent_by_me", "Sent by me")
    }
    switch contact.id {
    case "system":
      return t("chat_system_notice", "System Notifications")
    case "me":
      return store.profile.name.ifBlank(GalaxySSIDeviceIdentityName.current(profile: store.profile))
    default:
      return contact.displayName
    }
  }

  private var hasIdentifiers: Bool {
    !message.conversationId.isEmpty || !message.turnId.isEmpty || !message.remoteMessageId.isEmpty
  }

  private func detailRow(_ title: String, _ value: String) -> some View {
    VStack(alignment: .leading, spacing: 4) {
      Text(title)
        .font(.caption)
        .foregroundColor(.secondary)
      Text(value)
        .font(.system(.caption, design: .monospaced))
        .textSelection(.enabled)
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

private struct MessageBubbleContainerWidthKey: PreferenceKey {
  static var defaultValue: CGFloat = 0

  static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
    value = max(value, nextValue())
  }
}

struct MessageBubble: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @State private var messageContainerWidth: CGFloat = 0

  var message: ChatMessage
  var myAvatarData: Data? = nil
  var myIdentityFingerprint: String = ""
  var remoteContact: GalaxySSIContact? = nil
  var onAction: (AgentRichAction) -> Void = { _ in }
  var onActionWithMessage: ((ChatMessage, AgentRichAction) -> Void)?
  var onFormSubmit: (AgentRichBlock, [String: String]) -> Void = { _, _ in }
  var onParagraphDoubleTap: ((AgentReplyParagraphSpeechSelection) -> Void)? = nil
  var isVoiceTranscriptionPending = false
  var isRetrying = false
  var onRetry: () -> Void = {}
  var onDelete: (() -> Void)? = nil
  var onMore: (() -> Void)? = nil
  var onCopy: (() -> Void)? = nil
  var onTranscribe: (() -> Void)? = nil

  var body: some View {
    if message.isSystem {
      Text(message.content)
        .font(.caption)
        .foregroundColor(.galaxySSITextSecondary)
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(.vertical, 4)
    } else {
      HStack(alignment: .bottom, spacing: 8) {
        if !message.isMine, let remoteContact {
          AvatarView(contact: remoteContact, size: 36)
            .accessibilityHidden(true)
        }
        if message.isMine { Spacer(minLength: 48) }
        VStack(alignment: message.isMine ? .trailing : .leading, spacing: 4) {
          messageContent
          if isVoiceTranscriptionPending {
            Text(t("peer_voice_transcribing", "Transcribing..."))
              .font(.system(size: 14)).foregroundColor(.galaxySSITextSecondary)
          } else if !message.voiceTranscript.isBlank {
            if let onDelete {
              GalaxySSIPeerSelectableTranscript(text: message.voiceTranscript, messageID: message.id, outgoing: message.isMine,
                selection: .init(maximumWidth: bubbleMaxWidth, onDelete: onDelete, onMore: onMore))
            } else {
              Text(message.voiceTranscript).font(.system(size: 14)).foregroundColor(.galaxySSITextSecondary)
                .textSelection(.enabled)
            }
          }
          HStack(spacing: 4) {
            Text(message.createdAt, style: .time)
              .contextMenu { messageContextActions }
            if message.isMine {
              Text(
                GalaxySSIPeerDeliveryPresentation.title(
                  for: message.deliveryStatus,
                  isPeerMessage: remoteContact?.isDesktopDeviceContact == true,
                  language: interfaceLanguage
                )
              )
              if canRetryTextMessage {
                Button(action: onRetry) {
                  if isRetrying {
                    ProgressView().controlSize(.mini)
                  } else {
                    Image(systemName: "arrow.clockwise").font(.caption.weight(.semibold))
                  }
                }
                .buttonStyle(.plain)
                .disabled(isRetrying)
                .frame(width: 28, height: 28)
                .accessibilityLabel(Text(t("galaxyssi.common.retry", "Retry")))
              }
            }
          }
          .font(.caption2)
          .foregroundColor(.galaxySSITextSecondary)
        }
        if message.isMine {
          GalaxySSIProfileAvatar(data: myAvatarData, size: 36, fingerprint: myIdentityFingerprint)
            .accessibilityHidden(true)
        }
        if !message.isMine { Spacer(minLength: 48) }
      }
      .frame(maxWidth: .infinity)
      .background(
        GeometryReader { proxy in
          Color.clear.preference(key: MessageBubbleContainerWidthKey.self, value: proxy.size.width)
        }
      )
      .onPreferenceChange(MessageBubbleContainerWidthKey.self) { width in
        guard width > 0 else { return }
        messageContainerWidth = width
      }
    }
  }

  @ViewBuilder
  private var messageContent: some View {
    let blocks = AgentRichContentCodec.presentationBlocks(content: message.content, richOutputJson: message.richOutputJson)
    if blocks.contains(where: AgentRichSelectableParagraphs.supports) {
      richBubble
    } else {
      richBubble.contextMenu { messageContextActions }
    }
  }

  private var richBubble: some View {
    GalaxySSIRichContentView(
      content: message.content,
      richOutputJson: message.richOutputJson,
      isOutgoing: message.isMine,
      expansionStorageKey: "message:\(message.id.uuidString)",
      onAction: { action in
        if let onActionWithMessage = onActionWithMessage {
          onActionWithMessage(message, action)
        } else {
          onAction(action)
        }
      },
      onFormSubmit: onFormSubmit
    )
    .environment(\.agentReplyParagraphSpeechAction, onParagraphDoubleTap)
    .environment(\.agentInlineRuntimeImages, AgentRuntimeArtifactUi.allowsInlineImages(for: message))
    .environment(\.peerTextSelection, onDelete.map {
      GalaxySSIPeerTextSelectionContext(maximumWidth: max(1, bubbleMaxWidth - 24), onDelete: $0, onMore: onMore)
    })
    .padding(.horizontal, 12)
    .padding(.vertical, 9)
    .foregroundColor(.galaxySSITextPrimary)
    .frame(maxWidth: bubbleMaxWidth, alignment: .leading)
    .background(messageBubbleColor)
    .overlay(
      RoundedRectangle(cornerRadius: 8, style: .continuous)
        .stroke(message.isMine ? Color.clear : Color.galaxySSISeparator, lineWidth: 0.5)
    )
    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
  }

  @ViewBuilder
  private var messageContextActions: some View {
    let actions = GalaxySSIPeerMessageActionPolicy.actions(for: message)
    if actions.contains(.copy), let onCopy {
      Button(action: onCopy) { Label(t("galaxyssi.common.copy", "Copy"), systemImage: "doc.on.doc") }
    }
    if actions.contains(.transcribe), let onTranscribe {
      Button(action: onTranscribe) { Label(t("peer_voice_transcribe", "Transcribe"), systemImage: "waveform") }
        .disabled(isVoiceTranscriptionPending)
    }
    if actions.contains(.delete), let onDelete {
      Button(role: .destructive, action: onDelete) {
        Label(t("galaxyssi.message.delete", "Delete Message"), systemImage: "trash")
      }
    }
  }

  private var messageBubbleColor: Color {
    return message.isMine ? Color.galaxySSISentBubble : Color.galaxySSIIncomingBubble
  }

  private var canRetryTextMessage: Bool {
    message.isMine &&
      message.deliveryStatus == .failed &&
      message.richOutputJson.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
      !message.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
  }

  private var bubbleMaxWidth: CGFloat {
    let width = messageContainerWidth > 0 ? messageContainerWidth : UIScreen.main.bounds.width
    return width * 0.75
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct GalaxySSIRuntimeArtifactPreview: Identifiable {
  let id = UUID()
  let title: String
  let content: String
}

struct GalaxySSIRuntimeArtifactDocument: FileDocument {
  static var readableContentTypes: [UTType] { [.data, .commaSeparatedText, .tabSeparatedText] }
  static var writableContentTypes: [UTType] { readableContentTypes }

  var data: Data
  let contentType: UTType

  init(data: Data = Data(), contentType: UTType = .data) {
    self.data = data
    self.contentType = contentType
  }

  init(configuration: ReadConfiguration) throws {
    data = configuration.file.regularFileContents ?? Data()
    contentType = configuration.contentType
  }

  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
    FileWrapper(regularFileWithContents: data)
  }
}

struct GalaxySSIRuntimeArtifactPreviewView: View {
  @Environment(\.dismiss) private var dismiss
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  let preview: GalaxySSIRuntimeArtifactPreview
  @State private var copied = false

  var body: some View {
    NavigationView {
      ScrollView {
        Text(preview.content)
          .font(.system(size: 13, design: .monospaced))
          .foregroundColor(.galaxySSITextPrimary)
          .textSelection(.enabled)
          .frame(maxWidth: .infinity, alignment: .leading)
          .padding(14)
      }
      .background(Color.galaxySSIPageBackground)
      .navigationTitle(preview.title)
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button(GalaxySSILocalization.string("galaxyssi.common.done", fallback: "Done", language: interfaceLanguage)) {
            dismiss()
          }
        }
        ToolbarItem(placement: .primaryAction) {
          Button {
            UIPasteboard.general.string = preview.content
            copied = true
          } label: {
            Image(systemName: copied ? "checkmark" : "doc.on.doc")
          }
          .accessibilityLabel(
            GalaxySSILocalization.string(
              copied ? "rich_output_copied" : "rich_output_copy",
              fallback: copied ? "Copied" : "Copy",
              language: interfaceLanguage
            )
          )
        }
      }
    }
    .navigationViewStyle(StackNavigationViewStyle())
  }
}

private struct VoiceSettingsRiskConfirmation: Identifiable {
  let id = UUID()
  var plan: VoiceTranscriptRoutePlan
  var risk: VoiceCommandRisk
  var correctionReview: VoiceTranscriptCorrectionReview?
}

struct VoiceSettingsView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @EnvironmentObject private var store: GalaxySSIStore
  @EnvironmentObject private var coordinator: MessageCoordinator
  @ObservedObject private var voiceAgentRunRecovery = VoiceAgentRunRecoveryCoordinator.shared
  @StateObject private var speech = SpeechCaptureService()
  @StateObject private var replySpeech = VoiceProgressiveReplySpeechService()
  @State private var permissionStatus = ""
  @State private var activeVoiceReplySessionId = ""
  @State private var activeVoiceReplyContactId = ""
  @State private var activeVoiceReplyRouteKind: VoiceRouteKind?
  @State private var activeVoiceReplyPlaybackSessionId = ""
  @State private var progressiveVoiceReplySessionId = ""
  @State private var progressiveVoiceReplyText = ""
  @State private var voiceAgentRunListenerId = ""
  @State private var pendingRiskConfirmation: VoiceSettingsRiskConfirmation?

  var body: some View {
    NavigationView {
      Form {
        Section(t("voice_settings_section_voice", "Voice")) {
          Toggle(t("voice_wake_phrase", "Wake phrase"), isOn: binding(\.wakeListeningEnabled))
          Toggle(t("galaxyssi.voice.speech_recognition", "Speech recognition"), isOn: binding(\.speechRecognitionEnabled))
          Toggle(t("galaxyssi.voice.text_to_speech", "Text to speech"), isOn: binding(\.textToSpeechEnabled))
          Toggle(t("galaxyssi.voice.auto_send_transcripts", "Auto-send transcripts"), isOn: binding(\.autoSendTranscripts))
          Toggle(t("voice_speak_replies", "Speak Replies"), isOn: binding(\.speakReplies))
          TextField(t("voice_locale", "Locale"), text: Binding(
            get: { store.voiceSettings.preferredLocaleIdentifier },
            set: { value in store.updateVoiceSettings { $0.preferredLocaleIdentifier = value } }
          ))
          Picker(t("voice_wake_engine", "Wake Engine"), selection: Binding(
            get: { store.voiceSettings.wakeProvider },
            set: { value in store.updateVoiceSettings { $0.wakeProvider = value } }
          )) {
            ForEach(VoiceWakeProvider.allCases) { provider in
              Text(t(provider.displayTitle, provider.displayTitle)).tag(provider)
            }
          }
          Picker(t("voice_asr_recognition_mode_title", "Recognition mode"), selection: Binding(
            get: { store.voiceSettings.asrRecognitionPreference },
            set: { value in
              if value == .onlineFast {
                VoiceFeatureFlags.setOnlineRealtimeASREnabled(true)
              }
              if value == .remoteNode {
                VoiceFeatureFlags.setRemoteWhisperNodeEnabled(true)
              }
              store.updateVoiceSettings { $0.setASRRecognitionPreference(value) }
            }
          )) {
            ForEach(recognitionPreferences) { preference in
              Text(t(recognitionPreferenceLocalizationKey(preference), recognitionPreferenceTitle(preference)))
                .tag(preference)
            }
          }
          NavigationLink(destination: VoiceWhisperModelSettingsView()) {
            HStack {
              Text(t("voice_asr_model", "ASR Model"))
              Spacer()
              Text(VoiceWhisperModelCatalog.model(store.voiceSettings.asrModelId).displayName)
                .foregroundColor(.secondary)
            }
          }
          Picker(t("voice_model_selection", "Model selection"), selection: Binding(
            get: { store.voiceSettings.asrRuntimeMode },
            set: { value in store.updateVoiceSettings { $0.asrRuntimeMode = value } }
          )) {
            ForEach(VoiceWhisperUserVoiceMode.allCases) { mode in
              Text(t(mode.displayTitle, mode.displayTitle)).tag(mode)
            }
          }
          Picker(t("voice_tts_provider", "TTS Provider"), selection: Binding(
            get: { store.voiceSettings.ttsProvider },
            set: { value in store.updateVoiceSettings { $0.ttsProvider = value } }
          )) {
            ForEach(VoiceTTSProvider.allCases) { provider in
              Text(t(provider.displayTitle, provider.displayTitle)).tag(provider)
            }
          }
          TextField(t("voice_microsoft_voice", "Microsoft Voice"), text: Binding(
            get: { store.voiceSettings.microsoftVoice },
            set: { value in store.updateVoiceSettings { $0.microsoftVoice = value } }
          ))
        }
        Section(t("voice_settings_section_wake", "Wake")) {
          HStack {
            Text(t("voice_wake_words", "Wake Words"))
            Spacer()
            Text(WakeWordPolicy.wakeWord)
              .foregroundColor(.secondary)
          }
          VStack(alignment: .leading, spacing: 6) {
            HStack {
              Text(t("voice_wake_threshold", "Wake Threshold"))
              Spacer()
              Text(store.voiceSettings.wakeThreshold.formatted(.number.precision(.fractionLength(2))))
                .foregroundColor(.secondary)
            }
            Slider(
              value: Binding(
                get: { store.voiceSettings.wakeThreshold },
                set: { value in store.updateVoiceSettings { $0.wakeThreshold = value } }
              ),
              in: 0.01...0.99
            )
          }
          TextField(t("voice_welcome_text", "Welcome Text"), text: Binding(
            get: { store.voiceSettings.welcomeText },
            set: { value in store.updateVoiceSettings { $0.welcomeText = value } }
          ))
        }
        Section(t("voice_settings_section_routing", "Routing")) {
          Picker(t("voice_routing_mode", "Voice Routing"), selection: Binding(
            get: { store.voiceSettings.routingMode },
            set: { value in store.updateVoiceSettings { $0.routingMode = value } }
          )) {
            ForEach(VoiceRoutingMode.allCases) { mode in
              Text(t(mode.displayTitle, mode.displayTitle)).tag(mode)
            }
          }
          Picker(t("voice_default_target", "Default Target"), selection: Binding(
            get: { store.voiceSettings.targetContactId },
            set: { value in store.updateVoiceSettings { $0.targetContactId = value } }
          )) {
            ForEach(store.visibleContacts) { contact in
              Text(contact.displayName).tag(contact.id)
            }
          }
        }
        Section(t("voice_settings_section_agent_runs", "Agent runs")) {
          NavigationLink(destination: GalaxySSIVoiceAgentRunsView()) {
            HStack {
              Image(systemName: "waveform.badge.mic")
                .foregroundColor(.galaxySSIAccent)
              Text(t("galaxyssi.voice_agent_runs.title", "Voice Agent runs"))
              Spacer()
              Text("\(voiceAgentRunRecovery.activeSnapshots.count)")
                .foregroundColor(.secondary)
            }
          }
        }
        Section(t("voice_settings_section_recorder", "Recorder")) {
          if speech.isRecording {
            Text(speech.transcript.ifBlank(t("voice_listening", "Listening...")))
            Button(role: .destructive) {
              speech.stop()
            } label: {
              Label(t("voice_stop", "Stop"), systemImage: "stop.circle")
            }
          } else {
            Button {
              Task { await startRecording() }
            } label: {
              Label(t("galaxyssi.voice.recorder", "Hold to Talk"), systemImage: "mic.circle")
            }
          }
          if !permissionStatus.isEmpty {
            Text(permissionStatus)
              .font(.caption)
              .foregroundColor(.secondary)
          }
        }
      }
      .navigationTitle(t("voice_settings_section_voice", "Voice"))
      .onAppear {
        voiceAgentRunRecovery.start()
        coordinator.onIncomingMessage = handleIncomingVoiceReply
        coordinator.onIncomingMessageDelta = handleIncomingVoiceReplyDelta
        voiceAgentRunListenerId = VoiceAgentRunBridgeRegistry.shared.addListener(
          handleVoiceAgentRunUpdate
        )
      }
      .onDisappear {
        cancelRiskConfirmation(pendingRiskConfirmation, reportStatus: false)
        pendingRiskConfirmation = nil
        coordinator.onIncomingMessage = nil
        coordinator.onIncomingMessageDelta = nil
        if !voiceAgentRunListenerId.isEmpty {
          VoiceAgentRunBridgeRegistry.shared.removeListener(voiceAgentRunListenerId)
          voiceAgentRunListenerId = ""
        }
        replySpeech.stop()
        if !activeVoiceReplySessionId.isEmpty {
          _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
            .completed(sessionId: activeVoiceReplySessionId)
          )
          clearActiveVoiceReplySession(activeVoiceReplySessionId)
        }
      }
    }
    .alert(item: $pendingRiskConfirmation) { confirmation in
      Alert(
        title: Text(t("galaxyssi.voice.risk_confirmation_title", "Confirm voice command")),
        message: Text(VoiceRiskConfirmationMessageFormatter.message(
          text: confirmation.plan.text,
          riskLabel: voiceRiskLabel(confirmation.risk),
          correctionReview: confirmation.correctionReview,
          localize: t
        )),
        primaryButton: .default(Text(t("galaxyssi.voice.risk_confirmation_execute", "Execute"))) {
          sendVoiceRoutePlan(confirmation.plan)
        },
        secondaryButton: .cancel(Text(t("galaxyssi.common.cancel", "Cancel"))) {
          cancelRiskConfirmation(confirmation, reportStatus: true)
        }
      )
    }
  }

  private func binding(_ keyPath: WritableKeyPath<VoiceSettings, Bool>) -> Binding<Bool> {
    Binding(
      get: { store.voiceSettings[keyPath: keyPath] },
      set: { value in store.updateVoiceSettings { $0[keyPath: keyPath] = value } }
    )
  }

  private func startRecording() async {
    interruptActiveVoiceReply()
    let granted = await speech.requestAuthorization(settings: store.voiceSettings)
    permissionStatus = granted ? "" : t("Microphone or speech permission is missing.", "Microphone or speech permission is missing.")
    guard granted else { return }
    do {
      speech.onVoiceCommand = handleVoiceCommand
      try speech.start(settings: store.voiceSettings)
    } catch {
      permissionStatus = error.localizedDescription
    }
  }

  private func interruptActiveVoiceReply() {
    let sessionId = activeVoiceReplySessionId
    let hadPlayback = replySpeech.stop()
    guard !sessionId.isEmpty else { return }
    _ = VoiceAgentRunBridgeRegistry.shared.markCancellationRequested(sessionId: sessionId)
    _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
      .cancelled(sessionId: sessionId, reasonCode: "barge_in")
    )
    clearActiveVoiceReplySession(sessionId)
    if hadPlayback {
      permissionStatus = t("voice_reply_interrupted", "Voice reply interrupted.")
    }
  }

  private func handleVoiceCommand(_ command: VoiceInteractionCommand) {
    guard let plan = VoiceTranscriptRoutePolicy.plan(
      command: command,
      settings: store.voiceSettings,
      contacts: store.visibleContacts
    ) else {
      return
    }
    guard plan.shouldSend else {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(.completed(sessionId: plan.sessionId))
      permissionStatus = String(format: t("Transcript ready: %@", "Transcript ready: %@"), plan.text)
      return
    }
    let risk = DefaultVoiceCommandRiskClassifier.classify(plan.text)
    let correctionReview = speech.correctionReview(sessionId: plan.sessionId)
    _ = VoiceExecutionLedgerBridge.register(
      sessionId: plan.sessionId,
      text: plan.text,
      correctionReview: correctionReview,
      risk: risk
    )
    if let correctionReview {
      _ = VoiceCorrectionJournal.shared.persist(
        review: correctionReview,
        conversationId: store.activeAgentConversationId.ifBlank(plan.contact.id),
        turnId: plan.sessionId,
        risk: risk
      )
    }
    if risk >= .high {
      pendingRiskConfirmation = VoiceSettingsRiskConfirmation(
        plan: plan,
        risk: risk,
        correctionReview: correctionReview
      )
      permissionStatus = t(
        "galaxyssi.voice.risk_confirmation_required",
        "Voice command requires confirmation"
      )
      return
    }
    sendVoiceRoutePlan(plan)
  }

  private func sendVoiceRoutePlan(_ plan: VoiceTranscriptRoutePlan) {
    guard VoiceExecutionLedgerBridge.claimPrimaryDispatch(sessionId: plan.sessionId) else {
      permissionStatus = t("galaxyssi.voice.duplicate_ignored", "Duplicate voice request ignored")
      return
    }
    VoiceExecutionLedgerBridge.recordRoute(sessionId: plan.sessionId, decision: plan.routeDecision)
    _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
      .routeSelected(sessionId: plan.sessionId, decision: plan.routeDecision)
    )
    let executionTarget = AgentExecutionTargetStatusPolicy.resolveLabel(
      connectorId: plan.routeDecision.targetId,
      contactId: plan.contact.id,
      runtimeTarget: plan.contact.displayName,
      activeLocalModelName: LocalModelRuntimeSettings.activeProfiles().first?.displayName ?? "",
      contacts: store.contacts
    )
    if !executionTarget.isBlank {
      store.setAgentSessionSelectedModelOrAgent(
        id: store.activeAgentConversationId,
        label: executionTarget
      )
    }
    activeVoiceReplySessionId = plan.sessionId
    activeVoiceReplyContactId = plan.contact.id
    activeVoiceReplyRouteKind = plan.routeDecision.kind
    permissionStatus = String(format: t("Sending voice transcript to %@", "Sending voice transcript to %@"), plan.contact.displayName)
    if plan.routeDecision.kind == .remoteAgent {
      _ = VoiceAgentRunBridgeRegistry.shared.createRun(
        VoiceAgentRunRequest(
          sessionId: plan.sessionId,
          conversationId: store.activeAgentConversationId,
          turnId: plan.sessionId,
          taskId: plan.sessionId,
          sourceMessageId: plan.sessionId,
          contactId: plan.contact.id,
          agentId: plan.contact.galaxySSIId,
          agentName: plan.contact.displayName,
          goal: plan.text,
          idempotencyKey: "voice:\(plan.sessionId)",
          traceId: plan.sessionId,
          createdAtMillis: Int64((Date().timeIntervalSince1970 * 1_000).rounded())
        )
      )
    }
    Task {
      await coordinator.send(
        plan.text,
        to: plan.contact,
        voiceSessionId: plan.routeDecision.kind == .remoteAgent ? plan.sessionId : ""
      )
      await MainActor.run {
        finishVoiceSendIfNoReplyPlaybackStarted(plan)
      }
    }
  }

  private func cancelRiskConfirmation(
    _ confirmation: VoiceSettingsRiskConfirmation?,
    reportStatus: Bool
  ) {
    guard let confirmation else { return }
    let voiceCoordinator = VoiceInteractionCoordinatorRegistry.coordinator
    let current = voiceCoordinator.snapshot()
    if current.sessionId == confirmation.plan.sessionId,
       !current.phase.isTerminal {
      _ = voiceCoordinator.dispatch(
        .cancelled(
          sessionId: confirmation.plan.sessionId,
          reasonCode: "risk_confirmation_cancelled"
        )
      )
    }
    if reportStatus {
      permissionStatus = t(
        "galaxyssi.voice.risk_confirmation_cancelled",
        "Voice command cancelled"
      )
    }
  }

  private func voiceRiskLabel(_ risk: VoiceCommandRisk) -> String {
    switch risk {
    case .critical:
      return t("galaxyssi.voice.risk_critical", "critical")
    case .high:
      return t("galaxyssi.voice.risk_high", "high")
    case .medium:
      return t("galaxyssi.voice.risk_medium", "medium")
    case .low:
      return t("galaxyssi.voice.risk_low", "low")
    case .conversation:
      return t("galaxyssi.voice.risk_conversation", "conversation")
    }
  }

  private func handleIncomingVoiceReply(_ message: ChatMessage) {
    guard let request = VoiceReplyPlaybackPolicy.request(
      message: message,
      settings: store.voiceSettings,
      languagePolicy: store.languagePolicy,
      activeSessionId: activeVoiceReplySessionId,
      activeTargetContactId: activeVoiceReplyContactId
    ) else {
      return
    }
    if activeVoiceReplyRouteKind == .cloudModel,
       progressiveVoiceReplySessionId == request.sessionId {
      appendProgressiveVoiceReply(request: request, content: request.text, isFinal: true)
      return
    }
    switch activeVoiceReplyRouteKind {
    case .remoteAgent:
      _ = VoiceAgentRunBridgeRegistry.shared.markFinalResult(
        sessionId: request.sessionId,
        content: request.text
      )
      let runId = VoiceAgentRunBridgeRegistry.shared.find(sessionId: request.sessionId)?.runId
        ?? message.id.uuidString
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .agentAccepted(sessionId: request.sessionId, runId: runId)
      )
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .agentProgress(sessionId: request.sessionId, runId: runId)
      )
    case .cloudModel:
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .modelDelta(sessionId: request.sessionId, text: request.text)
      )
    case .localAction, .none:
      break
    }
    activeVoiceReplyPlaybackSessionId = request.sessionId
    replySpeech.speak(request) { started in
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .playbackStarted(sessionId: started.sessionId, utteranceId: started.utteranceId)
      )
      permissionStatus = t("Speaking reply", "Speaking reply")
    } onDone: { done, success, _ in
      completeVoiceReplyPlayback(done, success: success)
    }
  }

  private func handleVoiceAgentRunUpdate(_ update: VoiceAgentRunUpdate) {
    guard update.snapshot.sessionId == activeVoiceReplySessionId else { return }
    if update.firstAcceptance {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .agentAccepted(sessionId: update.snapshot.sessionId, runId: update.snapshot.runId)
      )
    }
    if update.firstProgress {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .agentProgress(sessionId: update.snapshot.sessionId, runId: update.snapshot.runId)
      )
    }
    if !update.message.isEmpty {
      permissionStatus = update.message
    }
    switch update.snapshot.state {
    case .failed, .timedOut:
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .failed(
          sessionId: update.snapshot.sessionId,
          failure: VoiceFailure(
            code: update.snapshot.state.rawValue.lowercased(),
            recoverable: true,
            stage: .agentRunning,
            detail: update.message.ifBlank("The remote Agent run failed.")
          )
        )
      )
      clearActiveVoiceReplySession(update.snapshot.sessionId)
    case .cancelled:
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .cancelled(sessionId: update.snapshot.sessionId, reasonCode: "remote_cancelled")
      )
      clearActiveVoiceReplySession(update.snapshot.sessionId)
    case .created, .accepted, .queued, .starting, .running, .waitingInput, .waitingApproval, .cancelling, .completed:
      break
    }
  }

  private func handleIncomingVoiceReplyDelta(_ message: ChatMessage) {
    guard activeVoiceReplyRouteKind == .cloudModel,
          let request = VoiceReplyPlaybackPolicy.request(
            message: message,
            settings: store.voiceSettings,
            languagePolicy: store.languagePolicy,
            activeSessionId: activeVoiceReplySessionId,
            activeTargetContactId: activeVoiceReplyContactId
          ) else {
      return
    }
    _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
      .modelDelta(sessionId: request.sessionId, text: request.text)
    )
    if progressiveVoiceReplySessionId != request.sessionId {
      progressiveVoiceReplySessionId = request.sessionId
      progressiveVoiceReplyText = ""
      activeVoiceReplyPlaybackSessionId = request.sessionId
      replySpeech.beginProgressive(request) { started in
        _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
          .playbackStarted(sessionId: started.sessionId, utteranceId: started.utteranceId)
        )
        permissionStatus = t("Speaking reply", "Speaking reply")
      } onDone: { done, success, _ in
        completeVoiceReplyPlayback(done, success: success)
      }
    }
    appendProgressiveVoiceReply(request: request, content: request.text, isFinal: false)
  }

  private func appendProgressiveVoiceReply(
    request: VoiceReplyPlaybackRequest,
    content: String,
    isFinal: Bool
  ) {
    guard progressiveVoiceReplySessionId == request.sessionId else { return }
    let normalized = String(content.prefix(VoiceReplyPlaybackPolicy.maximumSpokenCharacters))
    let delta: String
    if normalized.hasPrefix(progressiveVoiceReplyText) {
      delta = String(normalized.dropFirst(progressiveVoiceReplyText.count))
    } else {
      delta = normalized
    }
    progressiveVoiceReplyText = normalized
    replySpeech.appendProgressive(delta, isFinal: isFinal)
  }

  private func completeVoiceReplyPlayback(_ done: VoiceReplyPlaybackRequest, success: Bool) {
    let wasActiveSession = activeVoiceReplySessionId == done.sessionId ||
      activeVoiceReplyPlaybackSessionId == done.sessionId
    if success {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(.completed(sessionId: done.sessionId))
    } else {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(
        .cancelled(sessionId: done.sessionId, reasonCode: "tts_cancelled")
      )
    }
    clearActiveVoiceReplySession(done.sessionId)
    if wasActiveSession {
      permissionStatus = ""
    }
  }

  private func finishVoiceSendIfNoReplyPlaybackStarted(_ plan: VoiceTranscriptRoutePlan) {
    if plan.routeDecision.kind == .localAction {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(.localActionCompleted(sessionId: plan.sessionId))
      clearActiveVoiceReplySession(plan.sessionId)
      permissionStatus = ""
      return
    }
    if !store.voiceSettings.speakReplies {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(.completed(sessionId: plan.sessionId))
      clearActiveVoiceReplySession(plan.sessionId)
      permissionStatus = ""
      return
    }
    if plan.routeDecision.kind == .cloudModel,
       activeVoiceReplyPlaybackSessionId != plan.sessionId,
       !replySpeech.isSpeaking,
       activeVoiceReplySessionId == plan.sessionId {
      _ = VoiceInteractionCoordinatorRegistry.coordinator.dispatch(.completed(sessionId: plan.sessionId))
      clearActiveVoiceReplySession(plan.sessionId)
      permissionStatus = ""
    }
  }

  private func clearActiveVoiceReplySession(_ sessionId: String) {
    if activeVoiceReplySessionId == sessionId {
      activeVoiceReplySessionId = ""
      activeVoiceReplyContactId = ""
      activeVoiceReplyRouteKind = nil
    }
    if activeVoiceReplyPlaybackSessionId == sessionId {
      activeVoiceReplyPlaybackSessionId = ""
    }
    if progressiveVoiceReplySessionId == sessionId {
      progressiveVoiceReplySessionId = ""
      progressiveVoiceReplyText = ""
    }
  }

  private func recognitionPreferenceLocalizationKey(_ preference: VoiceRecognitionPreference) -> String {
    switch preference {
    case .automatic:
      return "voice_asr_mode_auto"
    case .onlineFast:
      return "voice_asr_mode_online_fast"
    case .localPrivate:
      return "voice_asr_mode_local_private"
    case .localHighAccuracy:
      return "voice_asr_mode_local_accurate"
    case .remoteNode:
      return "voice_asr_mode_remote_node"
    }
  }

  private var recognitionPreferences: [VoiceRecognitionPreference] {
    var preferences: [VoiceRecognitionPreference] = [
      .automatic,
      .onlineFast,
      .localPrivate,
      .localHighAccuracy,
    ]
    if VoiceFeatureFlags.isRemoteWhisperNodeEnabled(),
       store.voiceSettings.remoteWhisperAllowed,
       !coordinator.verifiedRemoteWhisperNodes.isEmpty {
      preferences.append(.remoteNode)
    }
    return preferences
  }

  private func recognitionPreferenceTitle(_ preference: VoiceRecognitionPreference) -> String {
    switch preference {
    case .automatic:
      return "Automatic"
    case .onlineFast:
      return "Online fast"
    case .localPrivate:
      return "Local private"
    case .localHighAccuracy:
      return "Local high accuracy"
    case .remoteNode:
      return "Remote node"
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct AgentSafetySettingsView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @EnvironmentObject private var store: GalaxySSIStore

  var body: some View {
    Form {
      Section(header: Text(t("agent_preference_mode_section", "Agent Preference Mode"))) {
        Picker(t("agent_preference_mode_section", "Agent Preference Mode"), selection: preferenceModeBinding) {
          ForEach(AgentPreferenceMode.allCases) { mode in
            Text(t(mode.titleKey, mode.titleFallback)).tag(mode)
          }
        }
        Text(t(store.agentPreferenceMode.detailKey, store.agentPreferenceMode.detailFallback))
          .font(.caption)
          .foregroundColor(.secondary)
      }
      Section(header: Text(t("Task Execution", "Task Execution"))) {
        Picker(t("Task execution", "Task execution"), selection: taskExecutionModeBinding) {
          ForEach(AgentTaskExecutionMode.allCases) { mode in
            Text(t(mode.displayTitle, mode.displayTitle)).tag(mode)
          }
        }
        Text(t(store.agentSafetySettings.taskExecutionMode.detail, store.agentSafetySettings.taskExecutionMode.detail))
          .font(.caption)
          .foregroundColor(.secondary)
      }
      Section(header: Text(t("Action Permissions", "Action Permissions"))) {
        Picker(t("Execution Mode", "Execution Mode"), selection: permissionModeBinding) {
          ForEach(AgentPermissionMode.allCases) { mode in
            Text(t(mode.displayTitle, mode.displayTitle)).tag(mode)
          }
        }
        Text(t(store.agentSafetySettings.permissionMode.detail, store.agentSafetySettings.permissionMode.detail))
          .font(.caption)
          .foregroundColor(.secondary)
      }
      Section(header: Text(t("Safety Guards", "Safety Guards"))) {
        Toggle(t("High Risk Guard", "High Risk Guard"), isOn: boolBinding(\.highRiskGuard))
        Toggle(t("Memory Capture", "Memory Capture"), isOn: boolBinding(\.memoryCapture))
        Toggle(t("Pause Execution", "Pause Execution"), isOn: boolBinding(\.executionPaused))
      }
      Section(header: Text(t("Allowed Action Surfaces", "Allowed Action Surfaces"))) {
        Toggle(t("Screen Observation", "Screen Observation"), isOn: boolBinding(\.screenObservationAllowed))
        Toggle(t("Local Actions", "Local Actions"), isOn: boolBinding(\.localActionsAllowed))
        Toggle(t("Connector Calls", "Connector Calls"), isOn: boolBinding(\.connectorCallsAllowed))
        Toggle(t("Device Control", "Device Control"), isOn: boolBinding(\.deviceControlAllowed))
      }
    }
    .navigationTitle(t("Agent Safety", "Agent Safety"))
  }

  private var preferenceModeBinding: Binding<AgentPreferenceMode> {
    Binding(
      get: { store.agentPreferenceMode },
      set: { value in store.updateAgentPreferenceMode(value) }
    )
  }

  private var taskExecutionModeBinding: Binding<AgentTaskExecutionMode> {
    Binding(
      get: { store.agentSafetySettings.taskExecutionMode },
      set: { value in store.updateAgentSafetySettings { $0.taskExecutionMode = value } }
    )
  }

  private var permissionModeBinding: Binding<AgentPermissionMode> {
    Binding(
      get: { store.agentSafetySettings.permissionMode },
      set: { value in store.updateAgentSafetySettings { $0.permissionMode = value } }
    )
  }

  private func boolBinding(_ keyPath: WritableKeyPath<AgentSafetySettings, Bool>) -> Binding<Bool> {
    Binding(
      get: { store.agentSafetySettings[keyPath: keyPath] },
      set: { value in store.updateAgentSafetySettings { $0[keyPath: keyPath] = value } }
    )
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

private extension AgentTaskBudget {
  var costLimitLabel: String {
    maxCostMicros <= 0 ? "Unlimited" : String(format: "$%.2f", Double(maxCostMicros) / 1_000_000.0)
  }

  func localizedCostLimitLabel(language: String) -> String {
    maxCostMicros <= 0
      ? GalaxySSILocalization.string("Unlimited", fallback: "Unlimited", language: language)
      : String(format: "$%.2f", Double(maxCostMicros) / 1_000_000.0)
  }
}

struct HomeAssistantSettingsView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @EnvironmentObject private var store: GalaxySSIStore
  @State private var isCheckingConnection = false
  @State private var connectionStatus = ""
  @State private var connectionStatusIsFailure = false

  var body: some View {
    Form {
      Section(header: Text(t("device_custom_section_connection", "Connection"))) {
        Toggle(t("galaxyssi.device.home_assistant_enable", "Enable Home Assistant"), isOn: boolBinding(\.enabled))
        TextField(t("galaxyssi.device.home_assistant_url", "Server URL"), text: stringBinding(\.baseUrl))
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled(true)
          .keyboardType(.URL)
        SecureField(t("galaxyssi.device.home_assistant_token", "Access Token"), text: stringBinding(\.accessToken))
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled(true)
        if !store.homeAssistantSettings.maskedAccessToken.isEmpty {
          Text(String(format: t("Stored token: %@", "Stored token: %@"), store.homeAssistantSettings.maskedAccessToken))
            .font(.caption)
            .foregroundColor(.secondary)
        }
      }
      Section(header: Text(t("galaxyssi.device.home_assistant_default_target_section", "Default Target"))) {
        TextField(t("galaxyssi.device.home_assistant_default_entity", "Default Entity"), text: stringBinding(\.defaultEntityId))
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled(true)
        Text(t("galaxyssi.device.home_assistant_default_entity_subtitle", "Example: light.living_room"))
          .font(.caption)
          .foregroundColor(.secondary)
      }
      Section(header: Text(t("galaxyssi.common.status", "Status"))) {
        if store.homeAssistantSettings.configured {
          Label(t("galaxyssi.device.home_assistant_configured", "Configured"), systemImage: "checkmark.circle")
            .foregroundColor(.green)
        } else if store.homeAssistantSettings.credentialsConfigured {
          Label(t("galaxyssi.device.home_assistant_configured_disabled", "Configured, disabled"), systemImage: "pause.circle")
            .foregroundColor(.orange)
        } else {
          Label(t("galaxyssi.device.home_assistant_not_configured", "Not configured"), systemImage: "exclamationmark.triangle")
            .foregroundColor(.secondary)
        }
        if !connectionStatus.isEmpty {
          Label(
            connectionStatus,
            systemImage: connectionStatusIsFailure ? "exclamationmark.triangle" : "checkmark.circle"
          )
          .foregroundColor(connectionStatusIsFailure ? .orange : .green)
        }
        Button {
          checkConnection()
        } label: {
          Label(
            isCheckingConnection
              ? t("galaxyssi.device.home_assistant_checking", "Checking connection")
              : t("galaxyssi.device.home_assistant_check_connection", "Check connection"),
            systemImage: isCheckingConnection ? "arrow.triangle.2.circlepath" : "checkmark.shield"
          )
        }
        .disabled(!store.homeAssistantSettings.credentialsConfigured || isCheckingConnection)
      }
    }
    .navigationTitle(t("galaxyssi.device.home_assistant", "Home Assistant"))
    .navigationBarTitleDisplayMode(.inline)
  }

  private func boolBinding(_ keyPath: WritableKeyPath<HomeAssistantSettings, Bool>) -> Binding<Bool> {
    Binding(
      get: { store.homeAssistantSettings[keyPath: keyPath] },
      set: { value in store.updateHomeAssistantSettings { $0[keyPath: keyPath] = value } }
    )
  }

  private func stringBinding(_ keyPath: WritableKeyPath<HomeAssistantSettings, String>) -> Binding<String> {
    Binding(
      get: { store.homeAssistantSettings[keyPath: keyPath] },
      set: { value in store.updateHomeAssistantSettings { $0[keyPath: keyPath] = value } }
    )
  }

  private func checkConnection() {
    guard !isCheckingConnection else { return }
    let settings = store.homeAssistantSettings
    guard settings.credentialsConfigured else { return }
    isCheckingConnection = true
    connectionStatus = t("galaxyssi.device.home_assistant_checking", "Checking connection")
    connectionStatusIsFailure = false
    let nowMillis = Int64((Date().timeIntervalSince1970 * 1_000).rounded())
    DispatchQueue.global(qos: .userInitiated).async {
      let provider = AgentIOSConfiguredHomeAssistantToolProvider(settingsProvider: { settings })
      let result = provider.connectionStatus(nowMillis: nowMillis)
      DispatchQueue.main.async {
        isCheckingConnection = false
        connectionStatus = result.isSuccess
          ? t("galaxyssi.device.home_assistant_connected", "Home Assistant connected")
          : result.message.ifBlank(t(
            "galaxyssi.device.home_assistant_connection_failed",
            "Home Assistant connection failed"
          ))
        connectionStatusIsFailure = !result.isSuccess
      }
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct ResetPrivateDataView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @Environment(\.dismiss) private var dismiss
  @State private var confirmation = ""
  var onReset: () -> Void

  var body: some View {
    NavigationView {
      Form {
        Section(header: Text(t("settings_reset_short", "Reset"))) {
          Text(t(
            "galaxyssi.settings.reset_private_data_warning",
            "This clears your identity, contacts, chats, pairing links, voice settings, agent safety settings, task budget, custom device connectors, Home Assistant configuration, model planner settings, and saved model keys on this device."
          ))
            .foregroundColor(.secondary)
          TextField("RESET", text: $confirmation)
            .textInputAutocapitalization(.characters)
            .autocorrectionDisabled(true)
          Button(role: .destructive) {
            onReset()
            dismiss()
          } label: {
            Label(t("galaxyssi.settings.reset_private_data", "Reset Private Data"), systemImage: "trash")
          }
          .disabled(confirmation != "RESET")
        }
      }
      .navigationTitle(t("settings_reset_short", "Reset"))
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button(t("common_cancel", "Cancel")) {
            dismiss()
          }
        }
      }
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct CloudModelProviderDetailView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @EnvironmentObject private var store: GalaxySSIStore
  @State private var showingAddModel = false
  var contactId: String

  private var contact: GalaxySSIContact? {
    store.contact(id: contactId)
  }

  var body: some View {
    Form {
      if let contact {
        Section(header: Text(t("galaxyssi.cloud.provider_section", "Provider"))) {
          Text(contact.displayName)
          Text(contact.cloudProvider.ifBlank(contact.id))
            .font(.caption)
            .foregroundColor(.secondary)
          if let selected = contact.selectedCloudModel {
            Label(String(format: t("Selected: %@", "Selected: %@"), selected.modelId), systemImage: "checkmark.circle")
          }
        }
        Section(header: Text(t("galaxyssi.cloud.selected_model_section", "Selected Model"))) {
          Picker(t("galaxyssi.cloud.model_picker", "Model"), selection: selectedModelBinding(contact)) {
            ForEach(contact.cloudModels) { model in
              Text(model.displayName).tag(model.modelId)
            }
          }
        }
        Section(header: Text(t("galaxyssi.cloud.models_section", "Models"))) {
          ForEach(contact.cloudModels) { model in
            VStack(alignment: .leading, spacing: 6) {
              HStack {
                Text(model.displayName)
                  .font(.headline)
                Spacer()
                readinessLabel(for: model, contact: contact)
              }
              Text(model.modelId)
                .font(.system(.caption, design: .monospaced))
                .foregroundColor(.secondary)
              Text(model.endpoint)
                .font(.caption)
                .foregroundColor(.secondary)
                .lineLimit(2)
              Text(model.apiStyle.rawValue)
                .font(.caption2)
                .foregroundColor(.secondary)
            }
          }
          .onDelete { offsets in
            let modelIds = offsets.map { contact.cloudModels[$0].modelId }
            for modelId in modelIds {
              store.deleteCloudModel(contactId: contact.id, modelId: modelId)
            }
          }
        }
        Button {
          showingAddModel = true
        } label: {
          Label(t("galaxyssi.cloud.add_model", "Add Model"), systemImage: "plus.circle")
        }
      } else {
        Section(header: Text(t("galaxyssi.cloud.provider_section", "Provider"))) {
          Text(t("galaxyssi.cloud.contact_not_found", "Cloud model contact not found."))
            .foregroundColor(.secondary)
        }
      }
    }
    .navigationTitle(contact?.displayName ?? t("galaxyssi.status.cloud_model", "Cloud Model"))
    .sheet(isPresented: $showingAddModel) {
      AddCloudModelView(initialProvider: contact?.cloudProvider)
    }
  }

  private func selectedModelBinding(_ contact: GalaxySSIContact) -> Binding<String> {
    Binding(
      get: { contact.selectedCloudModelId },
      set: { next in
        store.setSelectedCloudModel(contactId: contact.id, modelId: next)
      }
    )
  }

  private func readinessLabel(for model: CloudModelConfig, contact: GalaxySSIContact) -> some View {
    let ready = CloudModelCredentialPolicy.isAutoRoutable(
      model: model,
      apiKey: store.apiKey(for: model),
      provider: contact.cloudProvider,
      setupStatus: contact.setupStatus
    )
    return Label(
      ready ? t("galaxyssi.status.ready", "Ready") : t("status_needs_setup", "Needs Setup"),
      systemImage: ready ? "checkmark.circle.fill" : "exclamationmark.triangle"
    )
      .font(.caption)
      .foregroundColor(ready ? .green : .orange)
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct AddCloudModelView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  @Environment(\.dismiss) private var dismiss
  @EnvironmentObject private var store: GalaxySSIStore
  @State private var selectedPreset: CloudModelPreset
  @State private var provider: String
  @State private var displayName: String
  @State private var modelId: String
  @State private var endpoint: String
  @State private var apiStyle: GalaxySSICloudAPIStyle
  @State private var apiKey = ""
  @State private var errorText = ""

  init(initialProvider: String? = nil) {
    let preset = CloudModelPreset.androidParity.first {
      $0.provider.localizedCaseInsensitiveCompare(initialProvider ?? "") == .orderedSame
    } ?? CloudModelPreset.androidParity.first!
    _selectedPreset = State(initialValue: preset)
    _provider = State(initialValue: initialProvider?.ifBlank(preset.provider) ?? preset.provider)
    _displayName = State(initialValue: preset.name)
    _modelId = State(initialValue: preset.modelId)
    _endpoint = State(initialValue: preset.endpoint)
    _apiStyle = State(initialValue: preset.apiStyle)
  }

  var body: some View {
    NavigationView {
      Form {
        Picker(t("galaxyssi.cloud.preset", "Preset"), selection: $selectedPreset) {
          ForEach(CloudModelPreset.androidParity) { preset in
            Text("\(preset.provider) \(preset.name)").tag(preset)
          }
        }
        .onChange(of: selectedPreset) { preset in
          provider = preset.provider
          displayName = preset.name
          modelId = preset.modelId
          endpoint = preset.endpoint
          apiStyle = preset.apiStyle
        }
        TextField(t("galaxyssi.cloud.provider_section", "Provider"), text: $provider)
        TextField(t("Display Name", "Display Name"), text: $displayName)
        TextField(t("cloud_model_id", "Model ID"), text: $modelId)
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled(true)
        TextField(t("device_custom_endpoint", "Endpoint"), text: $endpoint)
          .keyboardType(.URL)
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled(true)
        Picker(t("galaxyssi.cloud.api_style", "API Style"), selection: $apiStyle) {
          ForEach(GalaxySSICloudAPIStyle.allCases) { style in
            Text(style.rawValue).tag(style)
          }
        }
        SecureField(t("API Key", "API Key"), text: $apiKey)
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled(true)
        if !errorText.isEmpty {
          Text(errorText)
            .foregroundColor(.red)
        }
      }
      .navigationTitle(t("galaxyssi.cloud.add_model", "Add Model"))
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button(t("common_cancel", "Cancel")) { dismiss() }
        }
        ToolbarItem(placement: .confirmationAction) {
          Button(t("common_save", "Save")) { save() }
            .disabled(!canSave)
        }
      }
    }
  }

  private var canSave: Bool {
    !provider.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
      !modelId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
      !endpoint.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
      CloudModelCredentialPolicy.isStoredCredential(apiKey)
  }

  private func save() {
    do {
      _ = try store.addCloudModelContact(
        displayName: displayName,
        provider: provider,
        modelId: modelId,
        endpoint: endpoint,
        apiKey: apiKey,
        apiStyle: apiStyle
      )
      dismiss()
    } catch {
      errorText = error.localizedDescription
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

struct FriendRequestRow: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var interfaceLanguage
  var request: GalaxySSIFriendRequest

  var body: some View {
    HStack(spacing: 12) {
      ZStack {
        Circle()
          .fill(Color.galaxySSIAccent)
        Image(systemName: "person.badge.plus")
          .foregroundColor(.white)
      }
      .frame(width: 42, height: 42)
      VStack(alignment: .leading, spacing: 4) {
        Text(request.name)
          .font(.system(size: 16, weight: .semibold))
          .foregroundColor(.galaxySSITextPrimary)
        Text(request.galaxySSIId)
          .lineLimit(1)
          .font(.system(size: 12))
          .foregroundColor(.galaxySSITextSecondary)
      }
      Spacer()
      Text(statusLabel(request.status))
        .font(.system(size: 12))
        .foregroundColor(.galaxySSITextSecondary)
        .lineLimit(1)
        .minimumScaleFactor(0.78)
    }
    .padding(.horizontal, 12)
    .padding(.vertical, 10)
    .background(Color.galaxySSISurface)
  }

  private func statusLabel(_ status: GalaxySSIFriendRequestStatus) -> String {
    switch status {
    case .pending:
      return t("galaxyssi.friend_request.pending", "Pending Verification")
    case .approved:
      return t("galaxyssi.friend_request.status_approved", "Approved")
    case .rejected:
      return t("galaxyssi.common.rejected", "Rejected")
    case .deleted:
      return t("galaxyssi.security_center.status_revoked", "Revoked")
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: interfaceLanguage)
  }
}

private extension String {
  var chunkedFingerprint: String {
    String(filter { $0.isLetter || $0.isNumber }.prefix(64))
      .chunked(into: 32)
      .joined(separator: "\n")
  }

  func chunked(into size: Int) -> [String] {
    var chunks: [String] = []
    var index = startIndex
    while index < endIndex {
      let next = self.index(index, offsetBy: size, limitedBy: endIndex) ?? endIndex
      chunks.append(String(self[index..<next]))
      index = next
    }
    return chunks
  }
}
