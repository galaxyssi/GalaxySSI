import Combine
import CryptoKit
import Foundation
import Security

protocol GalaxySSISecretStore {
  func setString(_ value: String, account: String) throws
  func string(account: String) -> String?
  func delete(account: String)
}

final class KeychainSecretStore: GalaxySSISecretStore {
  static let shared = KeychainSecretStore()
  private let service = "com.galaxyssi.chat.ios"

  func setString(_ value: String, account: String) throws {
    let data = Data(value.utf8)
    let query: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account
    ]
    let attributes: [String: Any] = [
      kSecValueData as String: data,
      kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
    ]
    let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
    if status == errSecItemNotFound {
      var item = query
      attributes.forEach { item[$0.key] = $0.value }
      let addStatus = SecItemAdd(item as CFDictionary, nil)
      guard addStatus == errSecSuccess else {
        throw GalaxySSIError.invalidPayload("Unable to save secret in Keychain.")
      }
    } else if status != errSecSuccess {
      throw GalaxySSIError.invalidPayload("Unable to update secret in Keychain.")
    }
  }

  func string(account: String) -> String? {
    let query: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
      kSecReturnData as String: true,
      kSecMatchLimit as String: kSecMatchLimitOne
    ]
    var item: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &item)
    guard status == errSecSuccess, let data = item as? Data else { return nil }
    return String(data: data, encoding: .utf8)
  }

  func delete(account: String) {
    let query: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account
    ]
    SecItemDelete(query as CFDictionary)
  }
}

final class InMemorySecretStore: GalaxySSISecretStore {
  private var values: [String: String] = [:]

  func setString(_ value: String, account: String) throws {
    values[account] = value
  }

  func string(account: String) -> String? {
    values[account]
  }

  func delete(account: String) {
    values.removeValue(forKey: account)
  }
}

struct ContactConversationSummary: Equatable {
  var lastMessage: ChatMessage?
  var unreadCount: Int

  var hasUnreadMessages: Bool {
    unreadCount > 0
  }

  var previewText: String {
    guard let lastMessage else { return "" }
    let content = lastMessage.isMine ? lastMessage.content : AgentMarkdownArtifactReferences.removingInternalLinks(lastMessage.content)
    if !content.isBlank { return content }
    for block in AgentRichContentCodec.decode(lastMessage.richOutputJson) {
      let attachmentName = AgentMarkdownArtifactReferences.removingInternalLinks(block.title.ifBlank(block.fallbackText))
        .trimmingCharacters(in: .whitespacesAndNewlines)
      if !attachmentName.isEmpty {
        return attachmentName
      }
    }
    return AgentMarkdownArtifactReferences.removingInternalLinks(AgentRichContentCodec.fallbackText(lastMessage.richOutputJson))
  }
}

@MainActor
final class GalaxySSIStore: ObservableObject {
  @Published private(set) var profile: GalaxySSIProfile {
    didSet {
      if oldValue.identityFingerprint != profile.identityFingerprint {
        GalaxySSIPhoneRouteAgreements.cache.clear()
        AgentInvocationProfile.clearMetadataCache()
      }
    }
  }
  @Published private(set) var contacts: [GalaxySSIContact]
  @Published private(set) var friendRequests: [GalaxySSIFriendRequest]
  @Published internal(set) var messagesByContact: [String: [ChatMessage]] {
    didSet { synchronizeMessageCache(previous: oldValue) }
  }
  @Published private(set) var readAtByContact: [String: Date]
  @Published private(set) var pinnedContactIds: Set<String>
  @Published private(set) var serverLinks: [ServerLink]
  @Published var voiceSettings: VoiceSettings {
    didSet { save() }
  }
  @Published var languagePolicy: LanguagePolicySettings {
    didSet { save() }
  }
  @Published var displaySettings: AppDisplaySettings {
    didSet { save() }
  }
  @Published var agentSafetySettings: AgentSafetySettings {
    didSet { save() }
  }
  @Published var agentPreferenceMode: AgentPreferenceMode {
    didSet {
      agentPreferenceModeStore.save(agentPreferenceMode)
      save()
    }
  }
  @Published var agentTaskBudget: AgentTaskBudget {
    didSet { save() }
  }
  @Published internal(set) var agentTaskRecords: [AgentTaskRecord] {
    didSet { if !committingSupervisedBrowserState { save() } }
  }
  private var committingSupervisedBrowserState = false

  func commitSupervisedBrowserState(expected: AgentTaskRecord?, updated: AgentTaskRecord) -> Bool {
    commitOwnedAgentTaskState(expected: expected, updated: updated)
  }

  func commitOwnedAgentTaskState(expected: AgentTaskRecord?, updated: AgentTaskRecord) -> Bool {
    guard !committingSupervisedBrowserState, !updated.taskId.isBlank,
          agentTask(id: updated.taskId) == expected, expected?.phase != .cancelled,
          expected == nil || expected?.sessionId == updated.sessionId else { return false }
    let before = agentTaskRecords
    let records = before.filter { $0.taskId != updated.taskId } + [updated]
    committingSupervisedBrowserState = true
    defer { committingSupervisedBrowserState = false }
    agentTaskRecords = Array(Self.sortedAgentTasks(records).prefix(200))
    guard agentTaskRecords.contains(updated), save() else {
      agentTaskRecords = before
      return false
    }
    return true
  }
  @Published internal(set) var proactiveTasks: [AgentProactiveTask] {
    didSet { if !committingScheduleState { save() } }
  }
  @Published internal(set) var proactiveRuns: [AgentProactiveRun] {
    didSet { if !committingScheduleState { save() } }
  }
  private var committingScheduleState = false

  func commitConversationScheduleState(tasks: [AgentProactiveTask], runs: [AgentProactiveRun]) -> Bool {
    let oldTasks = proactiveTasks, oldRuns = proactiveRuns
    committingScheduleState = true
    defer { committingScheduleState = false }
    proactiveTasks = tasks
    proactiveRuns = runs
    guard save() else {
      proactiveTasks = oldTasks
      proactiveRuns = oldRuns
      return false
    }
    return true
  }
  @Published internal(set) var globalProactiveMessages: [GlobalProactiveMessage] {
    didSet { if !committingGlobalProactiveState { save() } }
  }
  @Published internal(set) var globalAgentFeedback: [GlobalAgentFeedback] {
    didSet { if !committingGlobalProactiveState { save() } }
  }
  private var committingGlobalProactiveState = false

  func commitGlobalProactiveMessages(expected: [GlobalProactiveMessage], updated: [GlobalProactiveMessage]) -> Bool {
    commitGlobalProactiveState(expectedMessages: expected, messages: updated,
      expectedFeedback: globalAgentFeedback, feedback: globalAgentFeedback)
  }

  func commitGlobalProactiveState(expectedMessages: [GlobalProactiveMessage], messages: [GlobalProactiveMessage],
    expectedFeedback: [GlobalAgentFeedback], feedback: [GlobalAgentFeedback]) -> Bool {
    guard !committingGlobalProactiveState, globalProactiveMessages == expectedMessages,
          globalAgentFeedback == expectedFeedback else { return false }
    committingGlobalProactiveState = true
    defer { committingGlobalProactiveState = false }
    globalProactiveMessages = messages
    globalAgentFeedback = feedback
    guard globalProactiveMessages == messages, globalAgentFeedback == feedback, save() else {
      globalProactiveMessages = expectedMessages
      globalAgentFeedback = expectedFeedback
      return false
    }
    return true
  }
  @Published internal(set) var agentConversations: [AgentConversation] {
    didSet { save() }
  }
  @Published internal(set) var activeAgentConversationId: String {
    didSet {
      agentConversationDatabase.setActiveConversationId(activeAgentConversationId)
      save()
    }
  }
  @Published internal(set) var agentMemoryItems: [AgentMemoryItem]
  internal var publishingCommittedKnowledgeCache = false
  @Published internal(set) var agentKnowledgeItems: [AgentKnowledgeItem] {
    didSet {
      guard !publishingCommittedKnowledgeCache else { return }
      guard agentKnowledgeDatabase.replaceAll(agentKnowledgeItems) else { return }
      AgentKnowledgeSemanticController.shared(database: agentKnowledgeDatabase).startIndexing()
      save()
    }
  }
  @Published internal(set) var agentKnowledgeAccessAudit: [AgentKnowledgeAccessAuditEntry] {
    didSet { save() }
  }
  @Published private(set) var customDeviceConnectors: [CustomDeviceConnector] {
    didSet { save() }
  }
  @Published private(set) var homeAssistantSettings: HomeAssistantSettings {
    didSet { save() }
  }
  @Published var modelPlannerSettings: AgentModelPlannerSettings {
    didSet { save() }
  }
  @Published var globalAgentSettings: GlobalAgentSettings {
    didSet { save() }
  }

  private struct PersistedState: Codable {
    var profile: GalaxySSIProfile
    var contacts: [GalaxySSIContact]
    var friendRequests: [GalaxySSIFriendRequest]
    var messagesByContact: [String: [ChatMessage]]
    var readAtByContact: [String: Date]
    var pinnedContactIds: Set<String>
    var serverLinks: [ServerLink]
    var voiceSettings: VoiceSettings
    var languagePolicy: LanguagePolicySettings
    var displaySettings: AppDisplaySettings
    var agentSafetySettings: AgentSafetySettings
    var agentPreferenceMode: AgentPreferenceMode
    var agentTaskBudget: AgentTaskBudget
    var proactiveTasks: [AgentProactiveTask]
    var proactiveRuns: [AgentProactiveRun]
    var globalProactiveMessages: [GlobalProactiveMessage]
    var globalAgentFeedback: [GlobalAgentFeedback]
    var agentConversations: [AgentConversation]
    var activeAgentConversationId: String
    var agentKnowledgeItems: [AgentKnowledgeItem]
    var agentKnowledgeAccessAudit: [AgentKnowledgeAccessAuditEntry]
    var agentTaskRecords: [AgentTaskRecord]
    var customDeviceConnectors: [CustomDeviceConnector]
    var homeAssistantSettings: HomeAssistantSettings
    var modelPlannerSettings: AgentModelPlannerSettings
    var globalAgentSettings: GlobalAgentSettings

    init(
      profile: GalaxySSIProfile,
      contacts: [GalaxySSIContact],
      friendRequests: [GalaxySSIFriendRequest],
      messagesByContact: [String: [ChatMessage]],
      readAtByContact: [String: Date] = [:],
      pinnedContactIds: Set<String> = [],
      serverLinks: [ServerLink],
      voiceSettings: VoiceSettings,
      languagePolicy: LanguagePolicySettings = .default,
      displaySettings: AppDisplaySettings = .default,
      agentSafetySettings: AgentSafetySettings = .default,
      agentPreferenceMode: AgentPreferenceMode = .cautious,
      agentTaskBudget: AgentTaskBudget = .default,
      proactiveTasks: [AgentProactiveTask] = [],
      proactiveRuns: [AgentProactiveRun] = [],
      globalProactiveMessages: [GlobalProactiveMessage] = [],
      globalAgentFeedback: [GlobalAgentFeedback] = [],
      agentConversations: [AgentConversation] = [],
      activeAgentConversationId: String = "",
      agentKnowledgeItems: [AgentKnowledgeItem] = [],
      agentKnowledgeAccessAudit: [AgentKnowledgeAccessAuditEntry] = [],
      agentTaskRecords: [AgentTaskRecord] = [],
      customDeviceConnectors: [CustomDeviceConnector] = [],
      homeAssistantSettings: HomeAssistantSettings = .default,
      modelPlannerSettings: AgentModelPlannerSettings = .default,
      globalAgentSettings: GlobalAgentSettings = .default
    ) {
      self.profile = profile
      self.contacts = contacts
      self.friendRequests = friendRequests
      self.messagesByContact = messagesByContact
      self.readAtByContact = readAtByContact
      self.pinnedContactIds = pinnedContactIds
      self.serverLinks = serverLinks
      self.voiceSettings = voiceSettings
      self.languagePolicy = languagePolicy
      self.displaySettings = displaySettings
      self.agentSafetySettings = agentSafetySettings
      self.agentPreferenceMode = agentPreferenceMode
      self.agentTaskBudget = agentTaskBudget
      self.proactiveTasks = Array(proactiveTasks.suffix(200))
      self.proactiveRuns = Array(proactiveRuns.suffix(500))
      self.globalProactiveMessages = Array(globalProactiveMessages.suffix(500))
      self.globalAgentFeedback = Array(globalAgentFeedback.suffix(500))
      self.agentConversations = Array(agentConversations.suffix(10_000))
      self.activeAgentConversationId = activeAgentConversationId
      self.agentKnowledgeItems = agentKnowledgeItems
      self.agentKnowledgeAccessAudit = Array(agentKnowledgeAccessAudit.suffix(100))
      self.agentTaskRecords = Array(agentTaskRecords.suffix(200))
      self.customDeviceConnectors = customDeviceConnectors
      self.homeAssistantSettings = homeAssistantSettings
      self.modelPlannerSettings = modelPlannerSettings
      self.globalAgentSettings = globalAgentSettings.normalized
    }

    init(from decoder: Decoder) throws {
      let container = try decoder.container(keyedBy: CodingKeys.self)
      profile = try container.decode(GalaxySSIProfile.self, forKey: .profile)
      contacts = try container.decode([GalaxySSIContact].self, forKey: .contacts)
      friendRequests = try container.decodeIfPresent([GalaxySSIFriendRequest].self, forKey: .friendRequests) ?? []
      messagesByContact = try container.decode([String: [ChatMessage]].self, forKey: .messagesByContact)
      readAtByContact = try container.decodeIfPresent([String: Date].self, forKey: .readAtByContact) ?? [:]
      pinnedContactIds = try container.decodeIfPresent(Set<String>.self, forKey: .pinnedContactIds) ?? []
      serverLinks = try container.decode([ServerLink].self, forKey: .serverLinks)
      voiceSettings = try container.decode(VoiceSettings.self, forKey: .voiceSettings)
      languagePolicy = try container.decodeIfPresent(LanguagePolicySettings.self, forKey: .languagePolicy) ?? .default
      displaySettings = try container.decodeIfPresent(AppDisplaySettings.self, forKey: .displaySettings) ?? .default
      agentSafetySettings = try container.decodeIfPresent(AgentSafetySettings.self, forKey: .agentSafetySettings) ?? .default
      agentPreferenceMode = try container.decodeIfPresent(AgentPreferenceMode.self, forKey: .agentPreferenceMode) ?? .cautious
      agentTaskBudget = try container.decodeIfPresent(AgentTaskBudget.self, forKey: .agentTaskBudget) ?? .default
      proactiveTasks = Array(
        (try container.decodeIfPresent([AgentProactiveTask].self, forKey: .proactiveTasks) ?? [])
          .suffix(200)
      )
      proactiveRuns = Array(
        (try container.decodeIfPresent([AgentProactiveRun].self, forKey: .proactiveRuns) ?? [])
          .suffix(500)
      )
      globalProactiveMessages = Array(
        (try container.decodeIfPresent([GlobalProactiveMessage].self, forKey: .globalProactiveMessages) ?? [])
          .suffix(500)
      )
      globalAgentFeedback = Array(
        (try container.decodeIfPresent([GlobalAgentFeedback].self, forKey: .globalAgentFeedback) ?? [])
          .suffix(500)
      )
      agentConversations = Array(
        (try container.decodeIfPresent([AgentConversation].self, forKey: .agentConversations) ?? [])
          .suffix(10_000)
      )
      activeAgentConversationId = try container.decodeIfPresent(String.self, forKey: .activeAgentConversationId) ?? ""
      agentKnowledgeItems = try container.decodeIfPresent(
        [AgentKnowledgeItem].self,
        forKey: .agentKnowledgeItems
      ) ?? []
      agentKnowledgeAccessAudit = Array(
        (try container.decodeIfPresent([AgentKnowledgeAccessAuditEntry].self, forKey: .agentKnowledgeAccessAudit) ?? [])
          .suffix(100)
      )
      agentTaskRecords = Array(
        (try container.decodeIfPresent([AgentTaskRecord].self, forKey: .agentTaskRecords) ?? [])
          .suffix(200)
      )
      customDeviceConnectors = try container.decodeIfPresent([CustomDeviceConnector].self, forKey: .customDeviceConnectors) ?? []
      homeAssistantSettings = try container.decodeIfPresent(HomeAssistantSettings.self, forKey: .homeAssistantSettings) ?? .default
      modelPlannerSettings = try container.decodeIfPresent(AgentModelPlannerSettings.self, forKey: .modelPlannerSettings) ?? .default
      globalAgentSettings = try container.decodeIfPresent(GlobalAgentSettings.self, forKey: .globalAgentSettings) ?? .default
    }
  }

  let defaults: UserDefaults
  let secrets: GalaxySSISecretStore
  lazy var turnReceiptStore = AgentTurnReceiptStore(defaults: defaults, secrets: secrets)
  let agentConversationDatabase: AgentConversationDatabase
  let chatHistoryDatabase: GalaxySSIChatHistoryDatabase
  let agentKnowledgeDatabase: AgentKnowledgeDatabase
  let memoryDeletionIndex: UserDefaultsAgentMemoryDeletionIndex
  let agentMemoryStore: UserDefaultsAgentMemoryStore
  let agentWorkspaceStore: AgentWorkspaceStore
  private let agentPreferenceModeStore: AgentPreferenceModeStore
  let workflowExecutionHistoryStore: AgentWorkflowExecutionHistoryStore
  let agentTaskHistoryPersistence: AgentTaskHistoryPersistence
  private let phonePairingSessionsKey = "galaxyssi.opaque_phone_pairing_v2.sessions"
  private let phoneAcceptedControlsKey = "galaxyssi.opaque_phone_pairing_v2.accepted_controls"
  private let phoneContactCardsKey = "galaxyssi.phone_contact_cards"
  private let homeAssistantAccessTokenAccount = "home_assistant.access_token"
  private var runtimePlaintextCleared = false
  private(set) var savedStateUnavailable = false
  private(set) var runtimePlaintextGeneration: UInt64 = 0
  var canRestoreMessageViewport: Bool { !runtimePlaintextCleared && !savedStateUnavailable }
  var canReadVoiceReminderSnapshot: Bool { !runtimePlaintextCleared && !savedStateUnavailable }
  var canReadAgentTranscript: Bool { !runtimePlaintextCleared && !savedStateUnavailable }
  static func canRestoreConversationGoalState(defaults: UserDefaults = .standard,
    secrets: GalaxySSISecretStore = KeychainSecretStore.shared) -> Bool {
    guard var data = GalaxySSIEncryptedStateStore.load(defaults: defaults, secrets: secrets) else { return false }
    defer { data.wipeSensitive() }
    guard let state = try? JSONDecoder.galaxySSI.decode(PersistedState.self, from: data) else { return false }
    return !state.profile.identityFingerprint.isBlank
  }
  private var suppressMessageDatabaseSync = false

  init(defaults: UserDefaults = .standard, secrets: GalaxySSISecretStore = KeychainSecretStore.shared,
       workspaceStore: AgentWorkspaceStore = IndexedAgentWorkspaceStore()) {
    let encryptedPresent = defaults.object(forKey: GalaxySSIEncryptedStateStore.stateKey) != nil
    let legacyPresent = defaults.object(forKey: GalaxySSIEncryptedStateStore.legacyStateKey) != nil
    var stateData = encryptedPresent
      ? GalaxySSIEncryptedStateStore.load(defaults: defaults, secrets: secrets)
      : defaults.data(forKey: GalaxySSIEncryptedStateStore.legacyStateKey)
    defer { stateData?.wipeSensitive() }
    let restoredState = stateData.flatMap { try? JSONDecoder.galaxySSI.decode(PersistedState.self, from: $0) }
    let unavailable = (encryptedPresent || legacyPresent) && restoredState == nil
    savedStateUnavailable = unavailable
    if !unavailable {
      defaults.removeObject(forKey: "galaxyssi.phone_contact_cards")
      defaults.removeObject(forKey: "galaxyssi.phone_contact_inbox_route")
    }
    self.defaults = defaults
    self.secrets = secrets
    self.agentConversationDatabase = AgentConversationDatabase(
      fileURL: Self.agentConversationDatabaseURL(defaults: defaults),
      secrets: secrets
    )
    self.chatHistoryDatabase = GalaxySSIChatHistoryDatabase(
      fileURL: Self.chatHistoryDatabaseURL(defaults: defaults),
      secrets: secrets
    )
    self.agentKnowledgeDatabase = AgentKnowledgeDatabase(
      fileURL: Self.agentKnowledgeDatabaseURL(defaults: defaults),
      secrets: secrets
    )
    let deletionIndex = UserDefaultsAgentMemoryDeletionIndex(defaults: defaults, secrets: secrets)
    let memoryStore = UserDefaultsAgentMemoryStore(
      defaults: defaults,
      secrets: secrets,
      deletionIndex: deletionIndex
    )
    let preferenceModeStore = AgentPreferenceModeStore(defaults: defaults)
    self.memoryDeletionIndex = deletionIndex
    self.agentMemoryStore = memoryStore
    self.agentWorkspaceStore = workspaceStore
    self.agentPreferenceModeStore = preferenceModeStore
    self.workflowExecutionHistoryStore = AgentWorkflowExecutionHistoryStore(defaults: defaults)
    let taskHistoryPersistence = AgentTaskHistoryPersistence(defaults: defaults, secrets: secrets)
    self.agentTaskHistoryPersistence = taskHistoryPersistence
    let shouldMigrateLegacyState = !encryptedPresent && legacyPresent
    if let state = restoredState {
      let historyMigration = AgentPeerChatTransport.migrateStoredHistory(state.messagesByContact)
      var restoredProfile = state.profile
      let shouldMigrateProfileName = GalaxySSIDeviceIdentityName.isLegacyDefault(restoredProfile.name)
      if shouldMigrateProfileName {
        restoredProfile.name = GalaxySSIDeviceIdentityName.current(profile: restoredProfile)
      }
      profile = restoredProfile
      var restoredContacts = state.contacts
      for index in restoredContacts.indices where
        restoredContacts[index].type.caseInsensitiveCompare("person") == .orderedSame &&
        restoredContacts[index].opaquePhoneRoutes == nil {
        restoredContacts[index].mqttTopic = nil
        restoredContacts[index].mqttInboxTopic = nil
      }
      contacts = restoredContacts
      friendRequests = state.friendRequests.filter { request in
        request.type.caseInsensitiveCompare("person") != .orderedSame ||
          request.opaquePhoneRoutes != nil
      }
      let shouldMigrateChatHistory = chatHistoryDatabase.count == 0 &&
        !historyMigration.messages.isEmpty
      if shouldMigrateChatHistory {
        _ = chatHistoryDatabase.replaceAll(historyMigration.messages)
      }
      messagesByContact = chatHistoryDatabase.recentMessagesByContact()
      readAtByContact = state.readAtByContact
      pinnedContactIds = state.pinnedContactIds
      serverLinks = state.serverLinks.filter { $0.routes.isOpaqueV2Valid }
      voiceSettings = state.voiceSettings
      languagePolicy = state.languagePolicy
      displaySettings = state.displaySettings
      agentSafetySettings = state.agentSafetySettings
      agentPreferenceMode = state.agentPreferenceMode
      agentTaskBudget = state.agentTaskBudget
      proactiveTasks = state.proactiveTasks
      proactiveRuns = state.proactiveRuns
      globalProactiveMessages = state.globalProactiveMessages
      globalAgentFeedback = state.globalAgentFeedback
      agentTaskRecords = taskHistoryPersistence.restore(state.agentTaskRecords)
      let shouldMigrateAgentConversations = agentConversationDatabase.count() == 0 &&
        !state.agentConversations.isEmpty
      if shouldMigrateAgentConversations {
        _ = agentConversationDatabase.upsertAll(state.agentConversations)
      }
      agentConversations = agentConversationDatabase.page(
        status: nil,
        cursor: nil,
        pageSize: AgentConversationDatabase.maximumPageSize
      ).items
      let restoredActiveConversationId = agentConversationDatabase.activeConversationId
        .ifBlank(state.activeAgentConversationId)
      activeAgentConversationId = restoredActiveConversationId
      agentConversationDatabase.setActiveConversationId(restoredActiveConversationId)
      agentMemoryItems = memoryStore.exportItems()
      let durableKnowledge = (try? agentKnowledgeDatabase.all()) ?? []
      if durableKnowledge.isEmpty, !state.agentKnowledgeItems.isEmpty,
         agentKnowledgeDatabase.replaceAll(state.agentKnowledgeItems) {
        agentKnowledgeItems = state.agentKnowledgeItems
      } else {
        agentKnowledgeItems = durableKnowledge
      }
      agentKnowledgeAccessAudit = state.agentKnowledgeAccessAudit
      customDeviceConnectors = state.customDeviceConnectors.map { connector in
        CustomDeviceConnector(
          id: connector.id,
          name: connector.name,
          transport: connector.transport,
          endpoint: connector.endpoint,
          commandTarget: connector.commandTarget,
          username: connector.username,
          authToken: secrets.string(account: "custom_device_connector.\(connector.id).auth_token") ?? "",
          risk: connector.risk,
          enabled: connector.enabled
        )
      }
      let storedHomeAssistantAccessToken = secrets.string(account: "home_assistant.access_token") ?? ""
      homeAssistantSettings = HomeAssistantSettings(
        enabled: state.homeAssistantSettings.enabled,
        baseUrl: state.homeAssistantSettings.baseUrl,
        accessToken: storedHomeAssistantAccessToken,
        defaultEntityId: state.homeAssistantSettings.defaultEntityId
      )
      modelPlannerSettings = state.modelPlannerSettings
      globalAgentSettings = state.globalAgentSettings.normalized
      if shouldMigrateLegacyState || historyMigration.changed || shouldMigrateProfileName ||
          shouldMigrateAgentConversations || shouldMigrateChatHistory {
        save()
      }
    } else {
      let generatedProfile = unavailable ? nil : (try? GalaxySSIStore.makeProfile(secrets: secrets))
      profile = generatedProfile ?? GalaxySSIProfile(galaxySSIId: "", name: "GalaxySSI", identityFingerprint: "", identityPublicKey: "")
      savedStateUnavailable = generatedProfile == nil
      contacts = unavailable ? [] : [GalaxySSIContact.hermes(), GalaxySSIContact.system()]
      friendRequests = []
      let defaultMessages = GalaxySSIStore.defaultMessages()
      messagesByContact = defaultMessages
      readAtByContact = [:]
      pinnedContactIds = []
      serverLinks = []
      voiceSettings = .default
      languagePolicy = .default
      displaySettings = .default
      agentSafetySettings = .default
      agentPreferenceMode = preferenceModeStore.load()
      agentTaskBudget = .default
      proactiveTasks = []
      proactiveRuns = []
      globalProactiveMessages = []
      globalAgentFeedback = []
      agentTaskRecords = []
      agentConversations = []
      activeAgentConversationId = ""
      agentMemoryItems = unavailable ? [] : memoryStore.exportItems()
      agentKnowledgeItems = []
      agentKnowledgeAccessAudit = []
      customDeviceConnectors = []
      homeAssistantSettings = .default
      modelPlannerSettings = .default
      globalAgentSettings = .default
      if !savedStateUnavailable, !save() { savedStateUnavailable = true }
    }
    if !savedStateUnavailable {
      agentPreferenceModeStore.save(agentPreferenceMode)
      if normalizeVerifiedPhoneRelationshipRoutes() { save() }
      _ = AgentKnowledgeSemanticController.shared(database: agentKnowledgeDatabase)
    }
  }

  var visibleContacts: [GalaxySSIContact] {
    contacts
      .filter { !$0.deleted && $0.id != "system" }
      .sorted { left, right in
        lastMessageDate(for: left.id) > lastMessageDate(for: right.id)
      }
  }

  var chatContacts: [GalaxySSIContact] {
    let contactsForChat = contacts
      .filter { !$0.deleted && $0.id != "system" }
      .sorted { left, right in
        let leftPriority = chatContactPriority(left.id)
        let rightPriority = chatContactPriority(right.id)
        if leftPriority != rightPriority {
          return leftPriority < rightPriority
        }
        return left.displayName.localizedCaseInsensitiveCompare(right.displayName) == .orderedAscending
      }
    guard let systemContact = contacts.first(where: { !$0.deleted && $0.id == "system" }) else {
      return contactsForChat
    }
    return contactsForChat + [systemContact]
  }

  func visibleContacts(matching query: String) -> [GalaxySSIContact] {
    visibleContacts.filter { contactMatchesSearch($0, query: query) }
  }

  func chatContacts(matching query: String) -> [GalaxySSIContact] {
    chatContacts.filter { contactMatchesSearch($0, query: query) }
  }

  var conversationHistoryContacts: [GalaxySSIContact] {
    chatContacts.filter { !$0.isDesktopHistoryOnly } + contacts.filter(\.isDesktopHistoryOnly)
  }

  func contactList(matching query: String) -> [GalaxySSIContact] {
    contacts
      .filter { !$0.deleted && $0.id != "system" }
      .filter { contactMatchesSearch($0, query: query) }
  }

  private func chatContactPriority(_ id: String) -> Int {
    switch id {
    case "hermes": return 0
    case "codex": return 1
    case "claude": return 2
    case "openclaw": return 3
    case "local-llm": return 4
    case "custom-agent": return 6
    default:
      return id.hasPrefix("cloud:") ? 5 : 20
    }
  }

  var cloudModelContacts: [GalaxySSIContact] {
    contacts
      .filter { !$0.deleted && $0.deliveryMode == .cloudAPI }
      .sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
  }

  var pendingFriendRequests: [GalaxySSIFriendRequest] {
    friendRequests
      .filter { $0.status == .pending }
      .sorted { $0.createdAt > $1.createdAt }
  }

  func hasPendingFriendRequest(for galaxySSIId: String) -> Bool {
    friendRequests.contains {
      $0.galaxySSIId == galaxySSIId && $0.status == .pending
    }
  }

  func approvedIncomingPhoneContactIds() -> [String] {
    var seen = Set<String>()
    return friendRequests.compactMap { request in
      guard request.status == .approved,
            request.direction == .incoming,
            request.opaquePhoneRoutes != nil,
            !request.galaxySSIId.isEmpty,
            seen.insert(request.galaxySSIId).inserted else {
        return nil
      }
      return request.galaxySSIId
    }
  }

  var visibleFriendRequests: [GalaxySSIFriendRequest] {
    friendRequests
      .filter { request in
        let verified = contact(id: request.galaxySSIId)?.isCommunicable == true
        return GalaxySSIFriendRequestPresentationPolicy.isVisible(
          request,
          contactIsVerified: verified
        )
      }
      .sorted { $0.createdAt > $1.createdAt }
  }

  var unreadFriendRequestCount: Int {
    GalaxySSIFriendRequestUnreadPolicy.unreadCount(friendRequests)
  }

  @discardableResult
  func markIncomingFriendRequestsRead() -> Int {
    var changed = 0
    for index in friendRequests.indices where
      friendRequests[index].status == .pending &&
      friendRequests[index].direction == .incoming &&
      !friendRequests[index].isRead {
      friendRequests[index].isRead = true
      changed += 1
    }
    if changed > 0 { save() }
    return changed
  }

  func isContactPinned(_ contactId: String) -> Bool {
    !contactId.isEmpty && pinnedContactIds.contains(contactId)
  }

  @discardableResult
  func setContactPinned(_ contactId: String, pinned: Bool) -> Bool {
    guard !contactId.isEmpty, contact(id: contactId) != nil else { return false }
    let changed: Bool
    if pinned {
      changed = pinnedContactIds.insert(contactId).inserted
    } else {
      changed = pinnedContactIds.remove(contactId) != nil
    }
    if changed { save() }
    return changed
  }

  func contact(id: String) -> GalaxySSIContact? {
    contacts.first { $0.id == id || $0.galaxySSIId == id }
  }

  func messages(for contactId: String) -> [ChatMessage] {
    (messagesByContact[contactId] ?? []).filter(chatHistoryDatabase.admitsAgentTurn)
  }

  func persistedMessage(id: UUID, contactId: String) -> ChatMessage? {
    guard let message = chatHistoryDatabase.message(id: id), message.contactId == contactId,
          chatHistoryDatabase.admitsAgentTurn(message) else { return nil }
    return message
  }

  func makeDesktopReplyRecovery() -> AgentDesktopReplyRecovery {
    AgentDesktopReplyRecovery(defaults: defaults, secrets: secrets, journal: chatHistoryDatabase)
  }

  func persistedOutboundTransportSource(id: UUID) -> ChatMessage? {
    guard let message = chatHistoryDatabase.message(id: id), message.isMine, !message.isSystem,
          chatHistoryDatabase.admitsAgentTurn(message) else { return nil }
    return message
  }

  func makeLinkDeliveryStore() -> GalaxySSILinkDeliveryStore {
    GalaxySSILinkDeliveryStore(defaults: defaults, secrets: secrets, journal: chatHistoryDatabase)
  }

  func desktopReplySourcePage(before cursor: GalaxySSIChatHistoryCursor?) throws -> GalaxySSIChatHistoryPage {
    try chatHistoryDatabase.desktopReplySources(before: cursor)
  }

  func deliveredDesktopReplyTurnPage(contactId: String, conversationId: String, before cursor: GalaxySSIChatHistoryCursor?)
    throws -> (turns: Set<String>, next: GalaxySSIChatHistoryCursor?) {
    try chatHistoryDatabase.deliveredDesktopReplyTurnPage(contactId: contactId, conversationId: conversationId, before: cursor)
  }

  func commitDesktopReplyDisposition(_ binding: AgentDesktopReplyBinding, remoteMessageId: String) -> Bool {
    chatHistoryDatabase.commitDesktopReplyDisposition(contactId: binding.displayContactId,
      remoteMessageId: remoteMessageId, conversationId: binding.identity.conversationId, turnId: binding.identity.turnId)
  }

  @discardableResult
  func loadMessagePage(
    contactId: String,
    conversationId: String? = nil,
    before message: ChatMessage? = nil,
    pageSize: Int = GalaxySSIChatHistoryDatabase.defaultPageSize
  ) -> GalaxySSIChatHistoryPage {
    let cursor = message.map(GalaxySSIChatHistoryCursor.init)
    let page = chatHistoryDatabase.page(
      contactId: contactId,
      conversationId: conversationId,
      before: cursor,
      pageSize: pageSize
    )
    mergeMessageViewport(page.messages, contactId: contactId)
    return page
  }

  func loadNewerMessagePage(contactId: String, conversationId: String?, after cursor: GalaxySSIChatHistoryCursor,
                            pageSize: Int = 100) -> GalaxySSIChatHistoryPage {
    let page = chatHistoryDatabase.page(contactId: contactId, conversationId: conversationId,
                                       after: cursor, pageSize: pageSize)
    mergeMessageViewport(page.messages, contactId: contactId)
    return page
  }

  func restoreMessageViewport(contactId: String, conversationId: String?, around anchor: GalaxySSIChatHistoryCursor)
    -> (oldest: GalaxySSIChatHistoryCursor, newest: GalaxySSIChatHistoryCursor?, hasOlder: Bool)? {
    guard let id = UUID(uuidString: anchor.messageId), let center = chatHistoryDatabase.message(id: id),
          center.contactId == contactId, conversationId == nil || center.conversationId == conversationId,
          GalaxySSIChatHistoryCursor(center) == anchor else { return nil }
    let older = chatHistoryDatabase.page(contactId: contactId, conversationId: conversationId, before: anchor, pageSize: 24)
    let newer = chatHistoryDatabase.page(contactId: contactId, conversationId: conversationId, after: anchor, pageSize: 48)
    let window = older.messages + [center] + newer.messages
    mergeMessageViewport(window, contactId: contactId)
    return (window.first.map(GalaxySSIChatHistoryCursor.init) ?? anchor, newer.nextCursor, older.hasMore)
  }

  private func mergeMessageViewport(_ window: [ChatMessage], contactId: String) {
    guard !window.isEmpty else { return }
    var merged = messagesByContact[contactId] ?? []
    let existing = Set(merged.map(\.id))
    merged += window.filter { !existing.contains($0.id) }
    suppressMessageDatabaseSync = true
    messagesByContact[contactId] = merged.sorted { left, right in
      left.createdAt == right.createdAt
        ? left.id.uuidString < right.id.uuidString
        : left.createdAt < right.createdAt
    }
    suppressMessageDatabaseSync = false
  }

  func attachmentRecoveryPage(conversationId: String, before: GalaxySSIChatHistoryCursor?) -> GalaxySSIChatHistoryPage {
    chatHistoryDatabase.page(contactId: nil, conversationId: conversationId, before: before, pageSize: 100)
  }

  func makeManagedResponseLedger() -> UserDefaultsAgentManagedResponseLedger {
    UserDefaultsAgentManagedResponseLedger(defaults: defaults, secrets: secrets)
  }

  func clearRuntimePlaintextForBackground() {
    turnReceiptStore.invalidateLive()
    chatHistoryDatabase.setRowCachingEnabled(false)
    guard !runtimePlaintextCleared else { return }
    runtimePlaintextGeneration &+= 1
    guard save() else { return }
    runtimePlaintextCleared = true
    wipeRuntimeMessageCache()
  }

  @discardableResult
  func restoreRuntimePlaintextAfterForeground() -> Bool {
    guard !savedStateUnavailable else { return false }
    chatHistoryDatabase.setRowCachingEnabled(true)
    guard runtimePlaintextCleared else { return false }
    runtimePlaintextCleared = false
    suppressMessageDatabaseSync = true
    messagesByContact = chatHistoryDatabase.recentMessagesByContact()
    suppressMessageDatabaseSync = false
    if let state = loadPersistedState() {
      readAtByContact = state.readAtByContact
    }
    return true
  }

  func conversationSummary(for contactId: String) -> ContactConversationSummary {
    let readAt = max(readAtByContact[contactId] ?? .distantPast, agentReplyUnreadStore.contactReadAt(contactId))
    return ContactConversationSummary(
      lastMessage: chatHistoryDatabase.latestMessage(contactId: contactId),
      unreadCount: chatHistoryDatabase.unreadCount(contactId: contactId, after: readAt)
    )
  }

  private lazy var agentReplyUnreadStore = AgentReplyUnreadStore(defaults: defaults, secrets: secrets)

  func agentReplyUnreadCount(conversationId: String? = nil) -> Int {
    agentReplyUnreadStore.count(conversationId: conversationId)
  }

  func reconcileAgentReplyUnread() async {
    let snapshot = agentReplyUnreadStore.pendingSnapshot()
    guard !snapshot.isEmpty else { return }
    let identity = profile.identityFingerprint
    let history = chatHistoryDatabase
    let visibility = scheduledReplyVisibility()
    let work = Task.detached(priority: .utility) { () -> ([String: [AgentReplyUnreadStore.PendingMarker]], [String: Set<String>]) in
      var confirmed: [String: [AgentReplyUnreadStore.PendingMarker]] = [:]
      var quietByConversation: [String: Set<String>] = [:]
      for (conversation, markers) in snapshot {
        guard !Task.isCancelled else { return ([:], [:]) }
        history.prepareLegacyUnreadIndex(conversationId: conversation)
        let tokens = Set(markers.map(\.token))
        let missing = history.missingUnreadTokens(conversationId: conversation, candidates: tokens) ?? []
        let quiet = history.quietScheduledUnreadTokens(conversationId: conversation, candidates: tokens, visibility: visibility)
        if !missing.isEmpty || !quiet.isEmpty {
          confirmed[conversation] = markers.filter { missing.contains($0.token) || quiet.contains($0.token) }
        }
        if !quiet.isEmpty { quietByConversation[conversation] = quiet }
      }
      return (confirmed, quietByConversation)
    }
    var (confirmed, quiet) = await withTaskCancellationHandler(operation: { await work.value }, onCancel: { work.cancel() })
    guard !Task.isCancelled, profile.identityFingerprint == identity, scheduledReplyVisibility() == visibility else { return }
    for (conversation, tokens) in quiet {
      let current = history.quietScheduledUnreadTokens(conversationId: conversation, candidates: tokens, visibility: visibility)
      let noLongerQuiet = tokens.subtracting(current)
      confirmed[conversation]?.removeAll { noLongerQuiet.contains($0.token) }
      quiet[conversation] = current
    }
    agentReplyUnreadStore.discardMissing(confirmed, quiet: quiet)
  }

  func discardQuietScheduledUnread(conversationId: String, turnId: String) {
    let visibility = scheduledReplyVisibility()
    guard visibility.mayHide(conversation: conversationId, token: turnId) else { return }
    let markers = agentReplyUnreadStore.pendingSnapshot()[conversationId]?.filter { $0.token == turnId } ?? []
    guard !markers.isEmpty, chatHistoryDatabase.quietScheduledUnreadTokens(conversationId: conversationId,
      candidates: [turnId], visibility: visibility).contains(turnId) else { return }
    agentReplyUnreadStore.discardMissing([conversationId: markers], quiet: [conversationId: [turnId]])
  }

  func markAgentRepliesRead(
    conversationId: String, rendered: [ChatMessage], through cursor: GalaxySSIChatHistoryCursor? = nil
  ) {
    agentReplyUnreadStore.read(conversationId: conversationId, rendered: rendered, through: cursor)
  }

  func markLegacyAgentRepliesRead(through boundary: AgentReplyUnreadPolicy.Boundary) async {
    var cursor: GalaxySSIChatHistoryCursor? = boundary.cursor
    while let before = cursor,
          !Task.isCancelled, activeAgentConversationId == boundary.conversationId,
          agentReplyUnreadStore.hasLegacyPending(conversationId: boundary.conversationId) {
      let page = chatHistoryDatabase.page(
        contactId: "hermes", conversationId: boundary.conversationId, before: before, pageSize: 48
      )
      agentReplyUnreadStore.readLegacyPage(conversationId: boundary.conversationId, messages: page.messages)
      cursor = page.nextCursor
      await Task.yield()
    }
  }

  func removeAgentReplyUnreadConversations(_ ids: Set<String>) {
    agentReplyUnreadStore.removeConversations(ids)
  }

  @discardableResult
  func markContactRead(_ contactId: String, at readAt: Date = Date()) -> Int {
    let unreadBefore = conversationSummary(for: contactId).unreadCount
    let previousReadAt = readAtByContact[contactId] ?? .distantPast
    guard var messages = messagesByContact[contactId] else {
      return unreadBefore
    }
    var changedMessages = false
    for index in messages.indices where !messages[index].isMine && !messages[index].isSystem {
      if messages[index].deliveryStatus != .read {
        messages[index].deliveryStatus = .read
        changedMessages = true
      }
      if !messages[index].deliveryTrace.contains(where: { $0.stage == "read" }) {
        messages[index].deliveryTrace.append(DeliveryTraceEvent(stage: "read", detail: "chat_opened", createdAt: readAt))
        changedMessages = true
      }
    }
    guard unreadBefore > 0 || changedMessages else {
      return unreadBefore
    }
    if changedMessages {
      messagesByContact[contactId] = messages
    }
    readAtByContact[contactId] = max(previousReadAt, readAt)
    agentReplyUnreadStore.markContactRead(contactId, at: readAt)
    save()
    return unreadBefore
  }

  func friendRequest(id: String) -> GalaxySSIFriendRequest? {
    friendRequests.first { $0.id == id }
  }

  func updateProfileName(_ name: String) {
    profile.name = name
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .ifBlank(GalaxySSIDeviceIdentityName.current(profile: profile))
    save()
  }

  @discardableResult
  func updateProfileAvatar(data: Data?) -> Bool {
    guard let data, !data.isEmpty else {
      profile.avatarData = nil
      save()
      return true
    }
    guard data.count <= 2 * 1024 * 1024 else { return false }
    profile.avatarData = data
    save()
    return true
  }

  @discardableResult
  func renameContact(id: String, displayName: String) -> Bool {
    guard let cleaned = GalaxySSIConversationRenamePolicy.normalize(displayName), id != "system",
          let index = contacts.firstIndex(where: { ($0.id == id || $0.galaxySSIId == id) && $0.id != "system" && !$0.deleted && $0.trustState != .deleted }) else {
      return false
    }
    let previous = contacts[index]
    contacts[index].name = cleaned
    contacts[index].displayName = cleaned
    contacts[index].updatedAt = Date()
    guard save() else { contacts[index] = previous; return false }
    if previous.type == "device" { rememberDeviceDefaultDisplayName(previous.desktopId, fallback: previous.desktopName.ifBlank(previous.displayName)) }
    return true
  }

  func renameContact(id: String, displayName: String, expected: String, fingerprint: String?, owner: String) async -> Bool {
    guard let name = GalaxySSIConversationRenamePolicy.normalize(displayName), id != "system",
          !runtimePlaintextCleared, profile.identityFingerprint == owner, let initial = contact(id: id),
          !initial.deleted, initial.trustState != .deleted, initial.name.ifBlank(initial.displayName) == expected,
          fingerprint == nil || initial.identityFingerprint == fingerprint else { return false }
    // Retry against fresh root bytes; never overwrite a concurrent whole-state save.
    for _ in 0..<3 {
      guard !Task.isCancelled, !runtimePlaintextCleared, profile.identityFingerprint == owner,
            let index = contacts.firstIndex(where: { $0.id == initial.id }), contacts[index] == initial,
            let input = GalaxySSIEncryptedStateStore.contactRenameInput(defaults: defaults, secrets: secrets,
              owner: owner, contact: initial, name: name) else { return false }
      let work = Task.detached(priority: .userInitiated) { try? input.prepare() }
      let prepared = await withTaskCancellationHandler(operation: { await work.value }, onCancel: { work.cancel() })
      guard let prepared, !Task.isCancelled, !runtimePlaintextCleared, profile.identityFingerprint == owner,
            let current = contacts.firstIndex(where: { $0.id == initial.id }), contacts[current] == initial else { return false }
      guard GalaxySSIEncryptedStateStore.commitContactRename(prepared, input: input, defaults: defaults) else { continue }
      contacts[current].name = name; contacts[current].displayName = name; contacts[current].updatedAt = input.at
      if initial.type == "device" { rememberDeviceDefaultDisplayName(initial.desktopId, fallback: initial.desktopName.ifBlank(initial.displayName)) }
      return true
    }
    return false
  }

  @discardableResult
  func deleteContact(id: String, deleteMessages: Bool = false, now: Date = Date()) -> Bool {
    guard id != "system" else { return false }
    GalaxySSIPhoneRouteAgreements.cache.clear()
    AgentInvocationProfile.clearMetadataCache()
    let deviceDesktopId = contacts.first { contact in
      (contact.id == id || contact.galaxySSIId == id) && contact.type == "device"
    }?.desktopId.trimmingCharacters(in: .whitespacesAndNewlines)
    if let deviceDesktopId, !deviceDesktopId.isEmpty {
      let removedContactIds = removeDesktopPairing(
        desktopId: deviceDesktopId,
        deleteMessages: deleteMessages,
        preserveHistory: !deleteMessages,
        now: now
      )
      return !removedContactIds.isEmpty
    }
    var deletedIds = Set([id])
    var changed = false

    for index in contacts.indices {
      let contact = contacts[index]
      guard contact.id == id || contact.galaxySSIId == id else { continue }
      deletedIds.insert(contact.id)
      deletedIds.insert(contact.galaxySSIId)
      for model in contact.cloudModels {
        secrets.delete(account: model.keychainAccount)
      }
      contacts[index].deleted = true
      contacts[index].deletedAt = now
      contacts[index].trustState = .deleted
      contacts[index].updatedAt = now
      contacts[index].setupStatus = "deleted"
      contacts[index].setupDetail = contact.id == "hermes"
        ? "Scan and pair again before communicating."
        : "Add and verify this contact again before communicating."
      if contact.id == "hermes" {
        contacts[index].desktopId = ""
        contacts[index].desktopName = ""
        contacts[index].identityFingerprint = ""
      }
      changed = true
    }

    pinnedContactIds.subtract(deletedIds)

    if deletedIds.contains("hermes") {
      serverLinks.removeAll()
    }

    for index in friendRequests.indices {
      let request = friendRequests[index]
      guard deletedIds.contains(request.id) || deletedIds.contains(request.galaxySSIId) else { continue }
      friendRequests[index].status = .deleted
      friendRequests[index].deletedAt = now
      friendRequests[index].readdRequired = true
      changed = true
    }

    if deleteMessages {
      for contactId in deletedIds {
        deletePrivateAttachmentCopies(in: chatHistoryDatabase.messages(contactId: contactId))
        chatHistoryDatabase.deleteContact(contactId)
        messagesByContact.removeValue(forKey: contactId)
        readAtByContact.removeValue(forKey: contactId)
      }
    }

    if changed {
      save()
    }
    return changed
  }

  func deleteMessages(for contactId: String) {
    if contactId == "hermes" { agentReplyUnreadStore.clearAgentReplies() }
    let messages = chatHistoryDatabase.messages(contactId: contactId)
    deletePrivateAttachmentCopies(in: messages)
    chatHistoryDatabase.deleteContact(contactId)
    for message in messages where message.isMine {
      researchCheckpointStore.removeLocalDisclosure(conversation: message.conversationId,
        turn: message.turnId.ifBlank(message.id.uuidString), source: message.id)
      researchCheckpointStore.remove(conversation: message.conversationId,
        turn: message.turnId.ifBlank(message.id.uuidString), source: message.id)
    }
    messagesByContact.removeValue(forKey: contactId)
    readAtByContact.removeValue(forKey: contactId)
    pinnedContactIds.remove(contactId)
    save()
  }

  @discardableResult
  func deleteMessage(_ messageId: UUID, contactId: String? = nil) -> Bool {
    // Commit the scoped deletion and replay marker before changing the UI or removing files.
    guard let removed = chatHistoryDatabase.deleteMessage(id: messageId, contactId: contactId) else { return false }
    if AgentCompletedReplyPlayback.shared.selection?.messageID == messageId {
      AgentCompletedReplyPlayback.shared.stop()
    }
    if removed.isMine {
      researchCheckpointStore.removeLocalDisclosure(conversation: removed.conversationId,
        turn: removed.turnId.ifBlank(removed.id.uuidString), source: removed.id)
      researchCheckpointStore.remove(conversation: removed.conversationId,
        turn: removed.turnId.ifBlank(removed.id.uuidString), source: removed.id)
    }
    agentReplyUnreadStore.remove(removed)
    deletePrivateAttachmentCopies(in: [removed])
    let id = removed.contactId
    if var messages = messagesByContact[id] {
      messages.removeAll { $0.id == messageId }
      if messages.isEmpty {
        messagesByContact.removeValue(forKey: id)
      } else {
        messagesByContact[id] = messages
      }
    }
    save()
    return true
  }

  @discardableResult
  func updateVoiceTranscript(
    _ transcript: String,
    messageId: UUID,
    contactId: String
  ) -> Bool {
    guard var message = persistedMessage(id: messageId, contactId: contactId), !message.isSystem else { return false }
    message.voiceTranscript = transcript.trimmingCharacters(in: .whitespacesAndNewlines)
    guard chatHistoryDatabase.upsert(message) else { return false }
    if let index = messagesByContact[contactId]?.firstIndex(where: { $0.id == messageId }) {
      let previous = suppressMessageDatabaseSync
      suppressMessageDatabaseSync = true
      defer { suppressMessageDatabaseSync = previous }
      messagesByContact[contactId]?[index] = message
    }
    return true
  }

  private func deletePrivateAttachmentCopies(in messages: [ChatMessage]) {
    guard !messages.isEmpty else { return }
    AgentIncomingAttachmentTransferStore().deleteLocalCopies(for: messages)
  }

  func destroyAllPrivateData() {
    AgentConversationGoalRuntime.shared.interrupt()
    AgentConversationalTeamRuntime.shared.interrupt()
    AgentConversationalTeamBackground.schedule(pending: false)
    AgentConversationalTeamStore.destroyAll(defaults: defaults, secrets: secrets)
    AgentConversationGoalBackground.schedule(pending: false)
    AgentConversationGoalStore.destroyAll(defaults: defaults, secrets: secrets)
    let accounts = Set(contacts.flatMap { contact in
      contact.cloudModels.map(\.keychainAccount)
    })
    for account in accounts {
      secrets.delete(account: account)
    }
    for connector in customDeviceConnectors {
      secrets.delete(account: customDeviceAuthTokenAccount(id: connector.id))
    }
    for curve in ProfileSigningCurve.allCases { secrets.delete(account: curve.account) }
    AgentSkillMarkdownSigner.destroyKeys(secrets: secrets)
    secrets.delete(account: homeAssistantAccessTokenAccount)
    GalaxySSIEncryptedStateStore.destroy(defaults: defaults, secrets: secrets)
    agentTaskHistoryPersistence.clear()
    UserDefaultsAgentTeamExecutionStore.destroy(defaults: defaults, secrets: secrets)
    VoiceExecutionLedger.shared.clear()
    UserDefaultsVoiceExecutionRecordStore.destroyPersistentStore(defaults: defaults)
    VoiceCorrectionJournal.destroyPersistentStore(defaults: defaults)
    AgentEvolutionLabRuntimeRegistry.shared.clear()
    defaults.removeObject(forKey: UserDefaultsAgentLearningProposalStore.defaultKey)
    UserDefaultsAgentSkillStore(defaults: defaults, secrets: secrets).clear()
    AgentIOSObsidianStateStore(defaults: defaults, secrets: secrets).clear()
    destroyGlobalAgentBackupData()
    UserDefaultsAgentTranscriptEntryStore.destroyPersistentStore(defaults: defaults, secrets: secrets)
    agentReplyUnreadStore.clear()
    agentConversationDatabase.destroyAllData()
    researchCheckpointStore.removeAll()
    CloudToolInvocationDatabase.destroyPersistentStore(secrets: secrets)
    chatHistoryDatabase.destroyAllData()
    AgentDesktopResultRecovery(ownerId: profile.identityFingerprint, secrets: secrets).destroyAllData()
    UserDefaultsAgentTerminalDeliveryStore.destroyPersistentStore(defaults: defaults, secrets: secrets)
    UserDefaultsAgentManagedResponseLedger(defaults: defaults, secrets: secrets).clear()
    UserDefaultsAgentConnectorResponseStore(defaults: defaults, secrets: secrets).clear()
    AgentManagedConnectorResponseRegistry.shared.clear()
    GalaxySSIEncryptedUserDefaultsStore.destroy(
      defaults: defaults, key: GalaxySSIPairingDeliveryStore.storageKey, secrets: secrets
    )
    UserDefaultsAgentSelfModelStore(defaults: defaults, secrets: secrets).clear()
    AgentTeamExecutionHistoryStore.destroyPersistentStore(defaults: defaults, secrets: secrets)
    UserDefaultsAgentRecordedRunStore(defaults: defaults).clear()
    [
      AgentEvalOpsStore.defaultKey,
      AgentDesktopReplyRecovery.storageKey,
      AgentFailureMemoryStore.defaultKey,
      AgentShadowRoutingStore.defaultKey,
      AgentCognitiveGovernanceStore.defaultKey,
      AgentLabStore.defaultKey,
      AgentMemoryTrustStore.defaultKey,
      AgentShadowReleaseStore.defaultKey,
      AgentAttentionDecisionStore.defaultKey,
      AgentProtocolEndpointGrantStore.defaultKey,
      AgentIOSWorldStore.defaultKey,
      AgentIOSEvalProcessSessionStore.defaultKey,
      AgentContinuousEvalStore.defaultKey,
      GalaxySSIHealthAtlasDiscussion.storageKey
    ].forEach { key in
      GalaxySSIEncryptedUserDefaultsStore.destroy(defaults: defaults, key: key, secrets: secrets)
    }
    agentMemoryStore.clear()
    turnReceiptStore.clear()
    memoryDeletionIndex.clear()
    agentWorkspaceStore.clear()
    FileAgentDataDisclosureStore.destroyPersistentStore()
    resetToFreshState()
    save()
  }










  func upsertCustomDeviceConnector(_ connector: CustomDeviceConnector) {
    let clean = connector.normalized
    let next = Array((customDeviceConnectors.filter { $0.id != clean.id } + [clean]).suffix(CustomDeviceConnector.maximumConnectors))
    try? applyCustomDeviceConnectors(next)
  }

  @discardableResult
  func deleteCustomDeviceConnector(id: String) -> Bool {
    let next = customDeviceConnectors.filter { $0.id != id }
    guard next.count != customDeviceConnectors.count else { return false }
    try? applyCustomDeviceConnectors(next)
    return true
  }
  func updateHomeAssistantSettings(_ mutate: (inout HomeAssistantSettings) -> Void) {
    var next = homeAssistantSettings
    mutate(&next)
    try? applyHomeAssistantSettings(next)
  }

  @discardableResult
  func appendOutgoing(
    _ content: String,
    to contactId: String,
    status: ChatDeliveryStatus = .queued,
    turnId: String = "",
    richOutputJson: String = "",
    messageId: UUID = UUID(),
    requestKind: AgentRequestKind = .conversation,
    readOnlyAnalysis: Bool = false,
    conversationOverride: String? = nil,
    sourceTrace: String? = nil
  ) -> ChatMessage {
    let conversationId = conversationOverride ?? activeConversationId(for: contactId)
    let createdAt = Date()
    let receiptUptime = DispatchTime.now().uptimeNanoseconds
    let message = ChatMessage(
      id: messageId,
      contactId: contactId,
      content: content,
      isMine: true,
      createdAt: createdAt,
      deliveryStatus: status,
      deliveryTrace: [DeliveryTraceEvent(stage: sourceTrace ?? status.rawValue)],
      conversationId: conversationId,
      turnId: turnId.trimmingCharacters(in: .whitespacesAndNewlines).ifBlank(messageId.uuidString),
      richOutputJson: richOutputJson,
      requestKind: requestKind,
      readOnlyAnalysis: readOnlyAnalysis
    )
    messagesByContact[contactId, default: []].append(message)
    recordAgentConversationActivity(
      conversationId: conversationId,
      contactId: contactId,
      content: AgentSessionTitlePolicy.titleSource(content),
      at: createdAt
    )
    if sourceTrace != AgentConversationSchedule.occurrenceStage, sourceTrace != AgentSingleFileRead.stage,
      sourceTrace != AgentConversationGoalRuntime.stage, sourceTrace != AgentConversationalTeamRuntime.stage,
      sourceTrace != GalaxySSIHealthAgentLab.stage {
      captureExplicitAgentCoreMemory(content, conversationId: conversationId, contactId: contactId, eventId: message.id.uuidString)
    }
    if !readOnlyAnalysis, (contactId == "hermes" || contact(id: contactId)?.type.caseInsensitiveCompare("agent") == .orderedSame),
       agentSession(id: message.conversationId) != nil,
       let key = turnReceiptKey(conversation: message.conversationId, turn: message.turnId) {
      turnReceiptStore.begin(key, choice: AgentModelSelectionSettings.selection(for: message.conversationId, defaults: defaults),
        wall: Int64(createdAt.timeIntervalSince1970 * 1_000), uptime: receiptUptime)
    }
    save()
    return message
  }

  func hasIncomingDuplicate(
    _ content: String,
    from contactId: String,
    remoteMessageId: String = "",
    turnId: String = ""
  ) -> Bool {
    let existing = runtimeMessageSnapshot(for: contactId).filter(chatHistoryDatabase.admitsAgentTurn)
    let normalizedRemoteMessageId = remoteMessageId.trimmingCharacters(in: .whitespacesAndNewlines)
    if !normalizedRemoteMessageId.isEmpty,
       (chatHistoryDatabase.containsIncoming(
         contactId: contactId,
         remoteMessageId: normalizedRemoteMessageId
       ) || existing.contains(where: { !$0.isMine && $0.remoteMessageId == normalizedRemoteMessageId })) {
      return true
    }
    let normalizedTurnId = turnId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !normalizedTurnId.isEmpty else { return false }
    return existing.contains {
      !$0.isMine && $0.turnId == normalizedTurnId && $0.content == content
    }
  }

  @discardableResult
  func appendIncoming(
    _ content: String,
    from contactId: String,
    remoteMessageId: String = "",
    status: ChatDeliveryStatus = .delivered,
    traceStage: String = "received",
    detail: String = "",
    conversationId: String = "",
    turnId: String = "",
    richOutputJson: String = ""
  ) -> ChatMessage {
    let owner = chatHistoryDatabase.originalAgentTurnConversation(turnId)
    let resolvedConversationId = conversationId.ifBlank(owner ?? activeConversationId(for: contactId))
    let createdAt = Date()
    let message = ChatMessage(
      contactId: contactId,
      content: content,
      isMine: false,
      createdAt: createdAt,
      deliveryStatus: status,
      deliveryTrace: [DeliveryTraceEvent(stage: traceStage, detail: detail)],
      conversationId: resolvedConversationId,
      turnId: turnId,
      remoteMessageId: remoteMessageId,
      richOutputJson: richOutputJson
    )
    guard chatHistoryDatabase.admitsAgentTurn(message), admitsScheduledReply(conversation: resolvedConversationId, turn: turnId) else { return message }
    messagesByContact[contactId, default: []].append(message)
    recordAgentConversationActivity(conversationId: resolvedConversationId, contactId: contactId, content: content, at: createdAt)
    save()
    return message
  }

  func persistTransportIncoming(
    _ content: String, from contactId: String, remoteMessageId: String,
    conversationId: String, turnId: String, richOutputJson: String,
    replacing pending: ChatMessage? = nil,
    tracePrefix: String = "phone_contact"
  ) throws -> ChatMessage {
    guard pending == nil || (pending?.contactId == contactId && pending?.isMine == false) else {
      throw MqttRouteError.invalidPayload
    }
    var message = pending ?? ChatMessage(contactId: contactId, content: content, isMine: false)
    message.content = content
    message.remoteMessageId = remoteMessageId
    message.conversationId = conversationId.ifBlank(message.conversationId.ifBlank(
      chatHistoryDatabase.originalAgentTurnConversation(turnId) ?? activeConversationId(for: contactId)))
    message.turnId = turnId
    guard admitsScheduledReply(conversation: message.conversationId, turn: turnId) else { throw GalaxySSIChatHistoryError.locallyDeleted }
    message.richOutputJson = richOutputJson
    message.deliveryStatus = .delivered
    message.deliveryTrace.append(DeliveryTraceEvent(stage: tracePrefix + "_received"))
    message.deliveryTrace.append(DeliveryTraceEvent(stage: tracePrefix + "_decrypted", detail: "Signal"))
    let saved = try chatHistoryDatabase.persistTransportIncoming(message, replacing: pending?.id,
      allowAgentStreamReplacement: tracePrefix == "desktop_result")
    if !runtimePlaintextCleared {
      var cached = messagesByContact[contactId] ?? []
      if let index = cached.firstIndex(where: { $0.id == saved.id }) { cached[index] = saved }
      else { cached.append(saved) }
      let previous = suppressMessageDatabaseSync
      suppressMessageDatabaseSync = true
      messagesByContact[contactId] = cached
      suppressMessageDatabaseSync = previous
    }
    recordAgentConversationActivity(conversationId: saved.conversationId, contactId: contactId,
      content: saved.content, at: saved.createdAt)
    save()
    return saved
  }

  func persistManagedBrowserPrimary(_ receipt: AgentManagedBrowserMemberReceipt,
                                    binding: AgentManagedBrowserDispatchBinding,
                                    dispatch: AgentManagedBrowserTeamDispatch) throws -> ChatMessage {
    guard receipt.state == .completed, binding.deliveryMode == .respond,
          binding.profileID == profile.identityFingerprint, binding.owner.runId == dispatch.runID,
          binding.owner.conversationId == dispatch.conversationID, binding.owner.turnId == dispatch.turnID,
          let original = persistedMessage(id: dispatch.outgoingID, contactId: dispatch.contactID),
          original.isMine, original.conversationId == dispatch.conversationID,
          original.turnId.ifBlank(original.id.uuidString) == dispatch.turnID else {
      throw AgentManagedBrowserContinuationStore.Failure.scopeChanged
    }
    let message = ChatMessage(id: receipt.id, contactId: original.contactId, content: receipt.text, isMine: false,
      deliveryStatus: .delivered, deliveryTrace: [DeliveryTraceEvent(stage: "managed_browser_member_result")],
      conversationId: dispatch.conversationID, turnId: original.turnId, remoteMessageId: "managed-browser-" + binding.key)
    let saved = try chatHistoryDatabase.persistTransportIncoming(message)
    if !runtimePlaintextCleared, !messagesByContact[original.contactId, default: []].contains(where: { $0.id == saved.id }) {
      let previous = suppressMessageDatabaseSync
      suppressMessageDatabaseSync = true
      messagesByContact[original.contactId, default: []].append(saved)
      suppressMessageDatabaseSync = previous
      recordAgentConversationActivity(conversationId: saved.conversationId, contactId: saved.contactId,
        content: saved.content, at: saved.createdAt)
      save()
    }
    return saved
  }

  @discardableResult
  func appendSystem(_ content: String, to contactId: String, conversationId: String = "") -> ChatMessage {
    let resolvedConversationId = conversationId.ifBlank(activeConversationId(for: contactId))
    let createdAt = Date()
    let message = ChatMessage(
      contactId: contactId,
      content: content,
      isMine: false,
      isSystem: true,
      createdAt: createdAt,
      deliveryStatus: .local,
      conversationId: resolvedConversationId
    )
    messagesByContact[contactId, default: []].append(message)
    save()
    return message
  }

  @discardableResult
  func appendSystemNotification(_ content: String, eventId: String) -> ChatMessage? {
    let cleanContent = content.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanEventId = eventId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanContent.isEmpty,
          !hasIncomingDuplicate(cleanContent, from: "system", remoteMessageId: cleanEventId) else {
      return nil
    }
    return appendIncoming(
      cleanContent,
      from: "system",
      remoteMessageId: cleanEventId,
      traceStage: "system_notice"
    )
  }

  func markMessage(_ messageId: UUID, contactId: String, status: ChatDeliveryStatus, detail: String = "") {
    guard var messages = messagesByContact[contactId],
          let index = messages.firstIndex(where: { $0.id == messageId }) else {
      return
    }
    messages[index].deliveryStatus = status
    messages[index].deliveryTrace.append(DeliveryTraceEvent(stage: status.rawValue, detail: detail))
    messagesByContact[contactId] = messages
    save()
  }

  func markMessage(_ messageId: UUID, status: ChatDeliveryStatus, detail: String = "") {
    for contactId in Array(messagesByContact.keys) {
      guard var messages = messagesByContact[contactId],
            let index = messages.firstIndex(where: { $0.id == messageId }) else {
        continue
      }
      messages[index].deliveryStatus = status
      messages[index].deliveryTrace.append(DeliveryTraceEvent(stage: status.rawValue, detail: detail))
      messagesByContact[contactId] = messages
      save()
      return
    }
  }

  @discardableResult
  func updateMessageContent(
    _ messageId: UUID,
    contactId: String,
    content: String,
    status: ChatDeliveryStatus? = nil,
    traceStage: String? = nil,
    detail: String = "",
    richOutputJson: String? = nil,
    remoteMessageId: String? = nil
  ) -> ChatMessage? {
    guard var messages = messagesByContact[contactId],
          let index = messages.firstIndex(where: { $0.id == messageId }) else {
      return nil
    }
    messages[index].content = content
    if let status {
      messages[index].deliveryStatus = status
    }
    if let traceStage {
      messages[index].deliveryTrace.append(DeliveryTraceEvent(stage: traceStage, detail: detail))
    }
    if let richOutputJson {
      messages[index].richOutputJson = richOutputJson
    }
    if let remoteMessageId {
      messages[index].remoteMessageId = remoteMessageId
    }
    messagesByContact[contactId] = messages
    save()
    return messages[index]
  }

  @discardableResult
  func completePendingIncomingMessage(
    _ messageId: UUID,
    contactId: String,
    content: String,
    remoteMessageId: String,
    conversationId: String,
    turnId: String,
    richOutputJson: String
  ) -> ChatMessage? {
    guard var messages = messagesByContact[contactId],
          let index = messages.firstIndex(where: { $0.id == messageId && !$0.isMine }) else {
      return nil
    }
    messages[index].content = content
    messages[index].remoteMessageId = remoteMessageId
    messages[index].conversationId = conversationId.ifBlank(messages[index].conversationId)
    messages[index].turnId = turnId.ifBlank(messages[index].turnId)
    messages[index].richOutputJson = richOutputJson
    messages[index].deliveryStatus = .delivered
    messages[index].deliveryTrace.append(
      DeliveryTraceEvent(stage: "phone_contact_received", detail: "Attachment transfer complete")
    )
    messagesByContact[contactId] = messages
    save()
    return messages[index]
  }

  @discardableResult
  func appendDeliveryTrace(
    _ messageId: UUID,
    contactId: String? = nil,
    stage: String,
    detail: String = "",
    status: ChatDeliveryStatus? = nil
  ) -> Bool {
    let contactIds = contactId.map { [$0] } ?? Array(messagesByContact.keys)
    for id in contactIds {
      guard var messages = messagesByContact[id],
            let index = messages.firstIndex(where: { $0.id == messageId }) else {
        continue
      }
      if let status {
        messages[index].deliveryStatus = status
      }
      messages[index].deliveryTrace.append(DeliveryTraceEvent(stage: stage, detail: detail))
      messagesByContact[id] = messages
      save()
      return true
    }
    return false
  }

  @discardableResult
  func persistConnectorProgress(sourceId: UUID, conversationId: String, turnId: String,
                                updates: [AgentConnectorPublicProgress]) -> Bool? {
    guard !updates.isEmpty, var message = chatHistoryDatabase.message(id: sourceId), message.isMine,
          message.conversationId == conversationId, message.turnId.ifBlank(message.id.uuidString) == turnId,
          let session = agentSession(id: conversationId), !session.privateMode, !session.trackingPaused else { return nil }
    let trace = AgentConnectorPublicProgress.reducing(message.deliveryTrace, updates: updates)
    guard trace != message.deliveryTrace else { return true }
    message.deliveryTrace = trace
    guard chatHistoryDatabase.upsert(message) else { return false }
    if var cached = messagesByContact[message.contactId], let index = cached.firstIndex(where: { $0.id == sourceId }) {
      cached[index] = message
      let previous = suppressMessageDatabaseSync
      suppressMessageDatabaseSync = true
      messagesByContact[message.contactId] = cached
      suppressMessageDatabaseSync = previous
    }
    return true
  }

  @discardableResult
  func reconcileCloudDispatches(sourceId: UUID? = nil) -> Int {
    var count = 0
    for receipt in chatHistoryDatabase.pendingCloudDispatches(sourceId: sourceId) {
      guard !AgentCloudDispatchRegistry.shared.contains(receipt.identity) else { continue }
      guard var source = chatHistoryDatabase.message(id: receipt.sourceId) else {
        if chatHistoryDatabase.isDeletedCloudDispatchSource(receipt),
           chatHistoryDatabase.retireCloudDispatch(receipt) { count += 1 }
        continue
      }
      guard receipt.matchesSource(source) else { continue }
      if let session = agentSession(id: receipt.conversationId), session.privateMode || session.trackingPaused { continue }
      guard let replies = chatHistoryDatabase.cloudDispatchReplies(receipt) else { continue }
      let completed = replies.contains(where: receipt.isCommittedReply)
      let interruption = GalaxySSILocalization.string(
        "galaxyssi.agent.cloud_request_interrupted",
        fallback: "The previous cloud request was interrupted. It was not sent again.",
        language: languagePolicy.interfaceLanguage
      )
      let stage = sourceId == nil ? "cloud_request_interrupted" : "cloud_error"
      let partialDetail = sourceId == nil ? interruption : (source.deliveryTrace.last?.detail ?? interruption)
      var savedPartials = true
      for var partial in replies where receipt.isPartialReply(partial) {
        partial.deliveryStatus = .failed
        partial.deliveryTrace.append(DeliveryTraceEvent(stage: stage, detail: partialDetail))
        if !persistExactHistoryMessage(partial) { savedPartials = false }
      }
      guard savedPartials else { continue }
      if completed && ![.delivered, .read].contains(source.deliveryStatus) {
        source.deliveryStatus = .delivered
        source.deliveryTrace.append(DeliveryTraceEvent(stage: "cloud_reply", detail: receipt.modelId))
        guard persistExactHistoryMessage(source) else { continue }
      } else if !completed && source.deliveryStatus != .failed {
        source.deliveryStatus = .failed
        source.deliveryTrace.append(DeliveryTraceEvent(stage: stage, detail: interruption))
        guard persistExactHistoryMessage(source) else { continue }
      }
      if chatHistoryDatabase.retireCloudDispatch(receipt) { count += 1 }
    }
    return count
  }

  func bindManualCloudRequest(_ binding: AgentManualCloudBinding, to outgoing: ChatMessage) -> Bool {
    guard var messages = messagesByContact[outgoing.contactId],
          let index = messages.firstIndex(where: { $0.id == outgoing.id && $0.isMine &&
            $0.conversationId == outgoing.conversationId && $0.turnId == outgoing.turnId }) else { return false }
    if let existing = messages[index].manualCloudBinding, existing != binding { return false }
    messages[index].manualCloudBinding = binding
    messagesByContact[outgoing.contactId] = messages
    return persistedMessage(id: outgoing.id, contactId: outgoing.contactId)?.manualCloudBinding == binding
  }

  func persistExhaustedPeerDelivery(_ failure: ExhaustedPeerDelivery) -> Bool {
    do {
      if let source = try chatHistoryDatabase.persistExhaustedPeerDelivery(failure) {
        refreshCommittedHistoryMessage(source)
      }
      return true
    } catch { return false }
  }

  private func persistExactHistoryMessage(_ message: ChatMessage) -> Bool {
    guard chatHistoryDatabase.upsert(message) else { return false }
    refreshCommittedHistoryMessage(message)
    return true
  }

  func projectPeerAttachmentReceipt(_ transfer: AgentPreparedOutboundAttachment, sourceID: UUID,
                                     contactID: String, failed: Bool = false, wireSourceID: String? = nil) throws {
    guard transfer.scope.clientMessageId == (wireSourceID ?? sourceID.uuidString),
          var message = persistedMessage(id: sourceID, contactId: contactID), message.isMine else {
      throw MqttRouteError.identityChanged
    }
    let output = AgentRichContentCodec.decode(message.richOutputJson)
    var updated = message.richOutputJson
    if output.contains(where: { $0.metadata["transfer_id"] == transfer.transferId }),
       let update = GalaxySSIPeerAttachmentTransferUpdate(payload: [
            "transfer_id": transfer.transferId, "source_message_id": sourceID.uuidString,
            "attachment_ordinal": transfer.ordinal, "name": transfer.originalName, "mime_type": transfer.mimeType,
            "size_bytes": transfer.originalSizeBytes, "sha256": transfer.sha256,
            "progress": failed ? 0 : 100,
            "state": failed ? GalaxySSIPeerAttachmentTransferProgress.failed : GalaxySSIPeerAttachmentTransferProgress.complete
       ]) {
      updated = GalaxySSIPeerAttachmentTransferProgress.applying(update, to: message.richOutputJson)
    }
    guard updated != message.richOutputJson || (failed && message.deliveryStatus != .failed) else { return }
    message.richOutputJson = updated
    if failed { message.deliveryStatus = .failed }
    guard persistExactHistoryMessage(message) else { throw MqttChunkStorageError.databaseFailure }
  }

  private func refreshCommittedHistoryMessage(_ message: ChatMessage) {
    if !runtimePlaintextCleared, var cached = messagesByContact[message.contactId],
       let index = cached.firstIndex(where: { $0.id == message.id }) {
      cached[index] = message
      let previous = suppressMessageDatabaseSync
      suppressMessageDatabaseSync = true
      defer { suppressMessageDatabaseSync = previous }
      messagesByContact[message.contactId] = cached
    }
  }

  // The MQTT completion drain consumes its event only after this throws-or-succeeds boundary.
  func persistTransportDelivery(_ event: MqttDeliveryCompletions.Event, messageContactID: String? = nil) throws {
    let saved = try chatHistoryDatabase.persistTransportDelivery(event, messageContactID: messageContactID)
    guard !runtimePlaintextCleared, var cached = messagesByContact[saved.contactId],
          let index = cached.firstIndex(where: { $0.id == saved.id }) else { return }
    cached[index] = saved
    let previousSuppression = suppressMessageDatabaseSync
    suppressMessageDatabaseSync = true
    defer { suppressMessageDatabaseSync = previousSuppression }
    messagesByContact[saved.contactId] = cached
  }

  @discardableResult
  func addCloudModelContact(
    displayName: String,
    provider: String,
    modelId: String,
    endpoint: String,
    apiKey: String,
    apiStyle: GalaxySSICloudAPIStyle,
    teamPlanConstrainedDecoding: Bool = false
  ) throws -> GalaxySSIContact {
    let providerName = provider.trimmingCharacters(in: .whitespacesAndNewlines).ifBlank("Custom")
    let cleanDisplayName = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanModelId = modelId.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanEndpoint = endpoint.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanAPIKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanModelId.isEmpty else {
      throw GalaxySSIError.invalidPayload("Cloud model ID is required.")
    }
    guard !cleanEndpoint.isEmpty else {
      throw GalaxySSIError.invalidPayload("Cloud endpoint is required.")
    }
    guard CloudModelCredentialPolicy.isStoredCredential(cleanAPIKey) else {
      throw GalaxySSIError.missingAPIKey
    }
    guard !teamPlanConstrainedDecoding || (apiStyle == .openAICompatible && AgentTeamPlanWire.canonicalEndpoint(cleanEndpoint)) else {
      throw GalaxySSIError.invalidPayload(GalaxySSILocalization.string("galaxyssi.conversation_team.schema_endpoint",
        fallback: "Constrained team planning requires a canonical loopback OpenAI endpoint.", language: languagePolicy.interfaceLanguage))
    }
    let now = Date()
    let providerSlug = GalaxySSIStore.slug(providerName)
    let contactId = "cloud:\(providerSlug)"
    let account = "cloud.\(providerSlug).\(GalaxySSIStore.slug(cleanModelId))"
    try secrets.setString(cleanAPIKey, account: account)
    let model = CloudModelConfig(
      id: "\(providerSlug):\(cleanModelId)",
      displayName: cleanDisplayName.ifBlank(cleanModelId),
      provider: providerName,
      modelId: cleanModelId,
      endpoint: cleanEndpoint,
      apiStyle: apiStyle,
      keychainAccount: account,
      updatedAt: now,
      teamPlanConstrainedDecoding: teamPlanConstrainedDecoding ? true : nil
    )
    var contact = contacts.first { $0.id == contactId } ?? GalaxySSIContact(
      id: contactId,
      galaxySSIId: contactId,
      name: providerName,
      displayName: providerName,
      type: "agent",
      agentKind: "cloud-api",
      deliveryMode: .cloudAPI,
      trustState: .verified,
      desktopId: "",
      desktopName: "",
      identityFingerprint: "",
      setupStatus: "ready",
      setupDetail: "Mobile direct cloud model API",
      cloudProvider: providerName,
      cloudModels: [],
      selectedCloudModelId: "",
      deleted: false,
      createdAt: now,
      updatedAt: now
    )
    if let existingIndex = contact.cloudModels.firstIndex(where: { $0.modelId == cleanModelId }) {
      contact.cloudModels[existingIndex] = model
    } else {
      contact.cloudModels.append(model)
    }
    for index in contact.cloudModels.indices {
      let existingModel = contact.cloudModels[index]
      try secrets.setString(cleanAPIKey, account: existingModel.keychainAccount)
      contact.cloudModels[index].updatedAt = now
    }
    contact.selectedCloudModelId = model.modelId
    contact.deleted = false
    contact.deletedAt = nil
    contact.trustState = .verified
    contact.setupStatus = "ready"
    contact.setupDetail = "Mobile direct cloud model API"
    contact.updatedAt = now
    upsert(contact)
    save()
    markCloudProviderConfigurationAvailable(contact)
    return contact
  }

  func apiKey(for model: CloudModelConfig) -> String? {
    secrets.string(account: model.keychainAccount)
  }

  func myContactQRText(now: Date = Date()) throws -> String {
    try GalaxySSIContactExchange.makeContactQRText(profile: profile, serverLinks: serverLinks, now: now)
  }

  func createPhonePairingSession(now: Date = Date()) throws -> [String: String] {
    let token = try GalaxySSILinkProtocol.newLinkSecret()
    let secret = try GalaxySSILinkProtocol.newLinkSecret()
    let topic = GalaxySSILinkProtocol.pairingTopic(secret: secret)
    var sessions = activePhonePairingSessions(now: now)
    sessions.append([
      "token": token,
      "secret": secret,
      "topic": topic,
      "created_at": String(Int64(now.timeIntervalSince1970 * 1_000)),
      "expires_at": String(Int64(now.addingTimeInterval(10 * 60).timeIntervalSince1970 * 1_000))
    ])
    let encoded = try JSONEncoder().encode(Array(sessions.suffix(8)))
    try secrets.setString(encoded.base64EncodedString(), account: phonePairingSessionsKey)
    return sessions.last!
  }

  func activePhonePairingSessions(now: Date = Date()) -> [[String: String]] {
    let nowMillis = Int64(now.timeIntervalSince1970 * 1_000)
    let stored = secrets.string(account: phonePairingSessionsKey)
      .flatMap { Data(base64Encoded: $0) }
      .flatMap { try? JSONDecoder().decode([[String: String]].self, from: $0) } ?? []
    let active = stored.filter { session in
      (Int64(session["expires_at"] ?? "") ?? 0) >= nowMillis &&
        GalaxySSILinkProtocol.validLinkSecret(session["secret"] ?? "") &&
        session["topic"] == GalaxySSILinkProtocol.pairingTopic(secret: session["secret"] ?? "")
    }
    if active.count != stored.count {
      if let encoded = try? JSONEncoder().encode(active) {
        try? secrets.setString(encoded.base64EncodedString(), account: phonePairingSessionsKey)
      }
    }
    return active
  }

  func claimPhonePairingSession(
    topic: String,
    token: String,
    remoteFingerprint: String,
    now: Date = Date()
  ) -> [String: String]? {
    var sessions = activePhonePairingSessions(now: now)
    guard let index = sessions.firstIndex(where: {
      $0["topic"] == topic && $0["token"] == token
    }) else { return nil }
    let claimed = sessions[index]["claimed_fingerprint"] ?? ""
    guard claimed.isEmpty || claimed.caseInsensitiveCompare(remoteFingerprint) == .orderedSame else {
      return nil
    }
    if claimed.isEmpty {
      sessions[index]["claimed_fingerprint"] = remoteFingerprint
      sessions[index]["claimed_at"] = String(Int64(now.timeIntervalSince1970 * 1_000))
      if let encoded = try? JSONEncoder().encode(sessions) {
        try? secrets.setString(encoded.base64EncodedString(), account: phonePairingSessionsKey)
      }
    }
    return sessions[index]
  }

  func acceptPhoneControl(_ controlId: String, now: Date = Date()) -> Bool {
    guard UUID(uuidString: controlId) != nil else { return false }
    let nowMillis = now.timeIntervalSince1970 * 1_000
    var accepted = secrets.string(account: phoneAcceptedControlsKey)
      .flatMap { Data(base64Encoded: $0) }
      .flatMap { try? JSONDecoder().decode([String: Double].self, from: $0) } ?? [:]
    accepted = accepted.filter { $0.value >= nowMillis }
    guard accepted[controlId] == nil else { return false }
    accepted[controlId] = nowMillis + Double(GalaxySSIPhoneContactControl.maximumAgeMillis)
    if accepted.count > 256 {
      accepted = Dictionary(
        uniqueKeysWithValues: accepted
          .sorted { $0.value > $1.value }
          .prefix(256)
          .map { ($0.key, $0.value) }
      )
    }
    if let encoded = try? JSONEncoder().encode(accepted) {
      try? secrets.setString(encoded.base64EncodedString(), account: phoneAcceptedControlsKey)
    }
    return true
  }

  func phoneOpaqueRoutes() -> [GalaxySSILinkRoutes] {
    let contactRoutes = contacts.compactMap(\.opaquePhoneRoutes)
    let requestRoutes = friendRequests.compactMap(\.opaquePhoneRoutes)
    return Array(Set(contactRoutes + requestRoutes))
  }

  func phoneOpaqueRoutes(for galaxySSIId: String) -> GalaxySSILinkRoutes? {
    contacts.first { $0.galaxySSIId == galaxySSIId }?.opaquePhoneRoutes
      ?? friendRequests.first { $0.galaxySSIId == galaxySSIId }?.opaquePhoneRoutes
  }

  @discardableResult
  func upsertOpaquePhoneRequest(
    card: [String: Any],
    linkSecret: String,
    localFingerprint: String,
    clientRouteId: String? = nil,
    direction: GalaxySSIFriendRequestDirection = .incoming,
    now: Date = Date()
  ) throws -> GalaxySSIFriendRequest {
    let data = try GalaxySSILinkProtocol.jsonData(card)
    guard let text = String(data: data, encoding: .utf8) else {
      throw GalaxySSIError.invalidPayload("Phone identity card is not UTF-8.")
    }
    var request = try GalaxySSIContactExchange.importContactQRCode(text, now: now)
    if let clientRouteId {
      request.linkClientRouteId = clientRouteId
    } else {
      request.linkClientRouteId = try GalaxySSILinkProtocol.newRouteId()
    }
    request.linkSecret = linkSecret
    request.linkLocalFingerprint = localFingerprint
    request.direction = direction
    rememberVerifiedPhoneContactCard(card)
    return addFriendRequest(request, now: now)
  }

  func rememberVerifiedPhoneContactCard(_ card: [String: Any]) {
    let galaxySSIId = card.string("galaxyssi_id")
    guard !galaxySSIId.isEmpty,
          !card.string("signature").isEmpty,
          (try? GalaxySSIContactExchange.validateSignedPhoneContactCard(card)) != nil,
          let data = try? GalaxySSILinkProtocol.jsonData(card),
          let text = String(data: data, encoding: .utf8) else {
      return
    }
    var cards = secrets.string(account: phoneContactCardsKey)
      .flatMap { Data(base64Encoded: $0) }
      .flatMap { try? JSONDecoder().decode([String: String].self, from: $0) } ?? [:]
    cards[galaxySSIId] = text
    if let encoded = try? JSONEncoder().encode(cards) {
      try? secrets.setString(encoded.base64EncodedString(), account: phoneContactCardsKey)
    }
  }

  func verifiedPhoneContactCard(for galaxySSIId: String) -> [String: Any]? {
    guard let cards = secrets.string(account: phoneContactCardsKey)
            .flatMap({ Data(base64Encoded: $0) })
            .flatMap({ try? JSONDecoder().decode([String: String].self, from: $0) }),
          let text = cards[galaxySSIId],
          let card = try? GalaxySSIQRCodePayload.decodeObject(from: text, label: "Contact QR"),
          card.string("galaxyssi_id") == galaxySSIId,
          !card.string("signature").isEmpty,
          (try? GalaxySSIContactExchange.validateSignedPhoneContactCard(card)) != nil else {
      return nil
    }
    return card
  }

  @discardableResult
  func importContactQRCodeAsFriendRequest(
    _ contents: String,
    now: Date = Date(),
    localFingerprint: String? = nil,
    identityBoundRoutes: GalaxySSILinkRoutes? = nil
  ) throws -> GalaxySSIFriendRequest {
    let rawCard = try GalaxySSIQRCodePayload.decodeObject(from: contents, label: "Contact QR")
    let card = GalaxySSIContactExchange.normalizeCompactPhoneContactQR(rawCard) ?? rawCard
    var request = try GalaxySSIContactExchange.importContactQRCode(contents, now: now)
    request.direction = .outgoing
    request.isRead = true
    if card.string("type") == GalaxySSIContactExchange.opaqueContactType {
      let localFingerprint = localFingerprint ?? profile.identityFingerprint
      if let identityBoundRoutes, identityBoundRoutes.isOpaqueV2Valid {
        request.linkClientRouteId = identityBoundRoutes.clientRouteId
        request.linkSecret = identityBoundRoutes.linkSecret
        request.linkLocalFingerprint = identityBoundRoutes.localFingerprint
      } else {
        request.linkClientRouteId = try GalaxySSILinkProtocol.newRouteId()
        request.linkSecret = try GalaxySSILinkProtocol.deriveLinkSecret(
          pairingSecret: card.string("pairing_secret"),
          firstFingerprint: localFingerprint,
          secondFingerprint: request.identityFingerprint
        )
        request.linkLocalFingerprint = localFingerprint
      }
      rememberVerifiedPhoneContactCard(card)
    }
    return addFriendRequest(request, now: now)
  }

  @discardableResult
  func refreshTrustedPhoneRelationship(
    remoteCard: [String: Any],
    routes: GalaxySSILinkRoutes,
    now: Date = Date()
  ) -> Bool {
    let remoteId = remoteCard.string("galaxyssi_id")
    guard let index = contacts.firstIndex(where: {
            ($0.id == remoteId || $0.galaxySSIId == remoteId) &&
              !$0.deleted && $0.trustState == .verified
          }),
          let refreshed = GalaxySSIPhoneRelationshipRouteRefresh.apply(
            existing: contacts[index],
            remoteCard: remoteCard,
            routes: routes,
            now: now
          ) else {
      return false
    }
    contacts[index] = refreshed
    rememberVerifiedPhoneContactCard(remoteCard)
    save()
    return true
  }

  private func normalizeVerifiedPhoneRelationshipRoutes(now: Date = Date()) -> Bool {
    guard GalaxySSISignalEngine.isAvailable else { return false }
    let signalEngine = GalaxySSISignalEngine(
      profileName: profile.galaxySSIId,
      defaults: defaults,
      secrets: secrets
    )
    var changed = false
    for index in contacts.indices {
      let contact = contacts[index]
      let remoteId = contact.galaxySSIId.ifBlank(contact.id)
      guard remoteId.hasPrefix("galaxyssi:"),
            contact.type.caseInsensitiveCompare("person") == .orderedSame,
            contact.desktopId.isEmpty,
            !contact.deleted,
            contact.trustState == .verified,
            let remoteCard = verifiedPhoneContactCard(for: remoteId),
            let routes = signalEngine.derivePhoneRelationshipRoutes(
              remoteIdentityPublicKey: remoteCard.string("identity_public_key"),
              expectedRemoteFingerprint: contact.identityFingerprint,
              cacheVerifiedAgreement: true
            ),
            contact.opaquePhoneRoutes != routes,
            let refreshed = GalaxySSIPhoneRelationshipRouteRefresh.apply(
              existing: contact,
              remoteCard: remoteCard,
              routes: routes,
              now: now
            ) else {
        continue
      }
      contacts[index] = refreshed
      changed = true
    }
    return changed
  }

  @discardableResult
  func addFriendRequest(_ request: GalaxySSIFriendRequest, now: Date = Date()) -> GalaxySSIFriendRequest {
    let existingContact = contact(id: request.galaxySSIId)
    let wasDeleted = existingContact?.deleted == true || existingContact?.trustState == .deleted
    var stored = request
    let previous = friendRequests.first { $0.galaxySSIId == stored.galaxySSIId }
    stored.id = previous?.id.ifBlank(stored.id)
      ?? stored.id.ifBlank("req_\(Int64(now.timeIntervalSince1970 * 1000))")
    stored.status = .pending
    stored.createdAt = previous?.createdAt ?? now
    stored.isRead = GalaxySSIFriendRequestUnreadPolicy.isReadForPendingRequest(
      previous: previous,
      direction: stored.direction
    )
    stored.previouslyDeleted = wasDeleted
    stored.readdRequired = wasDeleted
    if stored.mqttInboxTopic.isEmpty {
      stored.mqttInboxTopic = stored.mqttTopic
    }
    if let index = friendRequests.firstIndex(where: { $0.galaxySSIId == stored.galaxySSIId }) {
      friendRequests[index] = stored
    } else {
      friendRequests.append(stored)
    }
    save()
    return stored
  }

  @discardableResult
  func approveFriendRequest(id: String, now: Date = Date()) -> Bool {
    guard let index = friendRequests.firstIndex(where: { $0.id == id }) else {
      return false
    }
    let previousRequests = friendRequests, previousContacts = contacts
    var request = friendRequests[index]
    request.status = .approved
    request.approvedAt = now
    request.deletedAt = nil
    request.readdRequired = false
    friendRequests[index] = request
    let contactId = request.type == "hermes" ? "hermes" : request.galaxySSIId
    let requestType = request.type.ifBlank("person")
    let requestAgentKind = request.agentKind.ifBlank(agentKind(forFriendRequestType: requestType))
    let requestDesktopId = request.desktopId.ifBlank(request.deviceId)
    let setupDetail = approvedContactSetupDetail(for: request)
    let deliveryMode = approvedDeliveryMode(for: request, type: requestType)
    var next = contact(id: contactId) ?? GalaxySSIContact(
      id: contactId,
      galaxySSIId: request.galaxySSIId,
      name: request.name,
      displayName: request.name,
      type: requestType,
      agentKind: requestAgentKind,
      deliveryMode: deliveryMode,
      trustState: .verified,
      desktopId: requestDesktopId,
      desktopName: request.desktopName,
      identityFingerprint: request.identityFingerprint,
      setupStatus: "ready",
      setupDetail: setupDetail,
      cloudProvider: "",
      cloudModels: [],
      selectedCloudModelId: "",
      deleted: false,
      createdAt: now,
      updatedAt: now
    )
    next.galaxySSIId = request.galaxySSIId
    next.name = request.name
    next.displayName = request.name
    next.type = requestType
    next.agentKind = requestAgentKind
    next.deliveryMode = deliveryMode
    next.trustState = .verified
    next.desktopId = requestDesktopId
    next.desktopName = request.desktopName
    next.identityFingerprint = request.identityFingerprint
    next.deviceName = request.deviceName.nonEmpty
    next.deviceManufacturer = request.deviceManufacturer.nonEmpty
    next.deviceModel = request.deviceModel.nonEmpty
    next.devicePlatform = request.devicePlatform.nonEmpty
    next.devicePlatformVersion = request.devicePlatformVersion.nonEmpty
    next.deviceProfileName = request.deviceProfileName.nonEmpty
    next.deviceHostName = request.deviceHostName.nonEmpty
    next.mqttTopic = request.mqttTopic
    next.mqttInboxTopic = request.mqttInboxTopic
    next.linkClientRouteId = request.linkClientRouteId.nonEmpty
    next.linkSecret = request.linkSecret.nonEmpty
    next.linkLocalFingerprint = request.linkLocalFingerprint.nonEmpty
    next.signalBundleRef = request.signalBundleRef
    next.setupStatus = "ready"
    next.setupDetail = setupDetail
    next.agentId = nil
    next.agentId = requestType == "agent" ? next.connectorAgentId : nil
    next.setupNextStep = request.setupNextStep.nonEmpty
    next.desktopAccessProfile = request.desktopAccessProfile.nonEmpty
    next.desktopAccessScopes = request.desktopAccessScopes.isEmpty ? nil : request.desktopAccessScopes
    next.connectorCapabilities = request.connectorCapabilities.isEmpty ? nil : request.connectorCapabilities
    next.connectorCapabilitiesHash = request.connectorCapabilitiesHash.nonEmpty
    next.connectorProtocols = request.connectorProtocols.isEmpty ? nil : request.connectorProtocols
    next.connectorProtocolFeatures = request.connectorProtocolFeatures.isEmpty ? nil : request.connectorProtocolFeatures
    next.connectorAdapterType = request.connectorAdapterType.nonEmpty
    next.connectorProviderProfileJSON = request.connectorProviderProfileJSON
    next.connectorInvocationProfileJSON = request.connectorInvocationProfileJSON
    next.deleted = false
    next.deletedAt = nil
    next.updatedAt = now
    upsert(next)
    guard save() else {
      friendRequests = previousRequests
      contacts = previousContacts
      return false
    }
    if request.opaquePhoneRoutes != nil {
      let language = LanguagePolicySettings.resolveInterface(languagePolicy.interfaceLanguage)
      let content = String(
        format: GalaxySSILocalization.string(
          "galaxyssi.phone_contact.added_notice",
          fallback: "You and %@ are now contacts.",
          language: language
        ),
        request.name
      )
      _ = appendSystemNotification(
        content,
        eventId: "phone-contact-approved:\(request.id)"
      )
    }
    return true
  }

  @discardableResult
  func approveFriendRequest(galaxySSIId: String, now: Date = Date()) -> Bool {
    guard let request = friendRequests.first(where: {
      $0.galaxySSIId == galaxySSIId && $0.status == .pending
    }) else { return false }
    return approveFriendRequest(id: request.id, now: now)
  }

  private func approvedDeliveryMode(
    for request: GalaxySSIFriendRequest,
    type: String
  ) -> GalaxySSIDeliveryMode {
    guard type == "agent" else { return .link }
    let hasDesktopContext = !request.desktopId.isEmpty ||
      !request.desktopName.isEmpty ||
      !request.desktopAccessProfile.isEmpty ||
      !request.connectorAdapterType.isEmpty ||
      !request.connectorCapabilities.isEmpty
    return hasDesktopContext ? .pcConnector : .link
  }

  @discardableResult
  func rejectFriendRequest(id: String, now: Date = Date()) -> Bool {
    guard let index = friendRequests.firstIndex(where: { $0.id == id }) else {
      return false
    }
    friendRequests[index].status = .rejected
    friendRequests[index].rejectedAt = now
    save()
    return true
  }

  @discardableResult
  func rejectFriendRequest(galaxySSIId: String, now: Date = Date()) -> Bool {
    guard let request = friendRequests.first(where: {
      $0.galaxySSIId == galaxySSIId && $0.status == .pending
    }) else { return false }
    return rejectFriendRequest(id: request.id, now: now)
  }

  func exportBackupPayload(includeContacts: Bool = true, includeMessages: Bool = true) -> GalaxySSIBackupPayload {
    let cloudSecrets = exportCloudAPISecrets()
    let globalAgentState = exportGlobalAgentBackupData()
    let transcriptEntries = UserDefaultsAgentTranscriptEntryStore(defaults: defaults, secrets: secrets)
      .listAll(limit: 500)
    let identity = ProfileSigningCurve.forPublicKey(profile.identityPublicKey).flatMap { curve -> GalaxySSIBackupIdentity? in
      guard let key = secrets.string(account: curve.account) else { return nil }
      return GalaxySSIBackupIdentity(
        kind: curve.rawValue, identityPrivateKey: key,
        identityPublicKey: profile.identityPublicKey,
        identityFingerprint: profile.identityFingerprint
      )
    }
    return GalaxySSIBackupPayload(
      identity: identity,
      profile: profile,
      includesContacts: includeContacts,
      includesMessages: includeMessages,
      privacyManifest: GalaxySSIBackupPrivacyManifest(
        includesIdentity: identity != nil,
        includesContacts: includeContacts,
        includesMessages: includeMessages,
        includesServerLinks: true,
        includesVoiceSettings: true,
        includesDisplaySettings: true,
        includesAgentSafetySettings: true,
        includesAgentTaskBudget: true,
        includesAgentKnowledge: !agentKnowledgeItems.isEmpty || !agentKnowledgeAccessAudit.isEmpty,
        includesAgentTaskHistory: !recentAgentTasks(limit: 1).isEmpty,
        includesAutomationTasks: !proactiveTasks.isEmpty || !proactiveRuns.isEmpty ||
          !UserDefaultsAgentWorkflowTriggerStore.shared.list().isEmpty ||
          !workflowExecutionHistoryStore.listAll().isEmpty || !globalProactiveMessages.isEmpty,
        includesAgentConversations: !agentSessions(includeArchived: true).isEmpty,
        includesGlobalAgentState: true,
        includesAgentTranscript: !transcriptEntries.isEmpty,
        includesCustomDeviceConnectors: true,
        includesHomeAssistantSettings: true,
        includesModelPlannerSettings: true,
        includesGlobalAgentSettings: true,
        includesCloudAPISecrets: !cloudSecrets.isEmpty
      ),
      agentData: GalaxySSIBackupAgentData(
        serverLinks: serverLinks,
        memory: exportAgentMemoryItems(),
        memoryDeletionIndex: memoryDeletionIndex.exportTombstones(),
        knowledge: agentKnowledgeItems,
        knowledgeAccessAudit: agentKnowledgeAccessAudit,
        taskHistory: recentAgentTasks(limit: 200),
        transcript: transcriptEntries,
        proactiveTasks: automationTasks(),
        proactiveRuns: Array(proactiveRuns.suffix(500)),
        workflowExecutions: workflowExecutionHistoryStore.exportRecords(),
        workflowTriggers: UserDefaultsAgentWorkflowTriggerStore.shared.list(),
        globalProactiveMessages: Array(globalProactiveMessages.suffix(500)),
        globalAgentFeedback: Array(globalAgentFeedback.suffix(500)),
        globalAgentState: globalAgentState,
        agentConversations: agentSessions(includeArchived: true),
        activeAgentConversationId: activeAgentConversationId,
        voiceSettings: voiceSettings,
        languagePolicy: languagePolicy,
        displaySettings: displaySettings,
        agentSafetySettings: agentSafetySettings,
        agentPreferenceMode: agentPreferenceMode,
        cloudAPISecrets: cloudSecrets,
        taskBudget: agentTaskBudget,
        customDeviceConnectors: customDeviceConnectors,
        homeAssistantSettings: homeAssistantSettings,
        modelPlannerSettings: modelPlannerSettings,
        globalAgentSettings: globalAgentSettings
      ),
      contacts: includeContacts ? contacts : [],
      friendRequests: includeContacts ? friendRequests : [],
      messagesByContact: includeMessages ? chatHistoryDatabase.allMessagesByContact() : [:],
      readAtByContact: includeMessages ? readAtByContact : [:]
    )
  }

  func restoreBackupPayload(_ payload: GalaxySSIBackupPayload, includeMessages: Bool = true) throws {
    let recoveringIdentity = savedStateUnavailable
    if recoveringIdentity {
      guard defaults.object(forKey: GalaxySSIEncryptedStateStore.stateKey) == nil,
            defaults.object(forKey: GalaxySSIEncryptedStateStore.legacyStateKey) == nil,
            let identity = payload.identity,
            let curve = try? identity.validatedCurve(for: payload.profile),
            secrets.string(account: curve.account) == identity.identityPrivateKey else {
        throw GalaxySSIError.invalidPayload("The local profile is unavailable; cannot safely restore this backup.")
      }
    }
    if let identity = payload.identity {
      let curve = try identity.validatedCurve(for: payload.profile)
      try secrets.setString(identity.identityPrivateKey, account: curve.account)
    } else if payload.profile.galaxySSIId != profile.galaxySSIId ||
      payload.profile.identityPublicKey != profile.identityPublicKey ||
      payload.profile.identityFingerprint != profile.identityFingerprint {
      throw GalaxySSIError.invalidPayload("Restoring a different identity requires its signing key.")
    }
    if payload.includesAgentData {
      try importCloudAPISecrets(payload.agentData.cloudAPISecrets)
    }
    profile = payload.profile
    if payload.includesContacts {
      contacts = payload.contacts
      friendRequests = payload.friendRequests
    }
    if includeMessages, payload.includesMessages {
      let restoredMessages = AgentPeerChatTransport
        .migrateStoredHistory(payload.messagesByContact)
        .messages
      _ = chatHistoryDatabase.replaceAll(restoredMessages)
      suppressMessageDatabaseSync = true
      messagesByContact = chatHistoryDatabase.recentMessagesByContact()
      suppressMessageDatabaseSync = false
      readAtByContact = payload.readAtByContact
    }
    if payload.includesAgentData {
      serverLinks = payload.agentData.serverLinks.filter { $0.routes.isOpaqueV2Valid }
      voiceSettings = payload.agentData.voiceSettings
      languagePolicy = payload.agentData.languagePolicy
      displaySettings = payload.agentData.displaySettings
      agentSafetySettings = payload.agentData.agentSafetySettings
      agentPreferenceMode = payload.agentData.agentPreferenceMode
      agentTaskBudget = payload.agentData.taskBudget
      try applyCustomDeviceConnectors(payload.agentData.customDeviceConnectors)
      try applyHomeAssistantSettings(payload.agentData.homeAssistantSettings)
      modelPlannerSettings = payload.agentData.modelPlannerSettings
      globalAgentSettings = payload.agentData.globalAgentSettings.normalized
      agentMemoryItems = agentMemoryStore.restoreBackupItems(
        payload.agentData.memory,
        tombstones: payload.agentData.memoryDeletionIndex
      )
      agentKnowledgeItems = payload.agentData.knowledge ?? []
      agentKnowledgeAccessAudit = Array((payload.agentData.knowledgeAccessAudit ?? []).suffix(100))
      agentTaskRecords = Array((payload.agentData.taskHistory ?? []).suffix(200))
      if let transcript = payload.agentData.transcript {
        UserDefaultsAgentTranscriptEntryStore(defaults: defaults, secrets: secrets).replaceAll(transcript)
      }
      proactiveTasks = Array((payload.agentData.proactiveTasks ?? []).suffix(200))
      proactiveRuns = Array((payload.agentData.proactiveRuns ?? []).suffix(500))
      if let workflowExecutions = payload.agentData.workflowExecutions {
        try workflowExecutionHistoryStore.replaceAll(workflowExecutions)
      }
      if let workflowTriggers = payload.agentData.workflowTriggers {
        try UserDefaultsAgentWorkflowTriggerStore.shared.replaceAll(workflowTriggers)
      }
      globalProactiveMessages = Array((payload.agentData.globalProactiveMessages ?? []).suffix(500))
      globalAgentFeedback = Array((payload.agentData.globalAgentFeedback ?? []).suffix(500))
      if let globalAgentState = payload.agentData.globalAgentState {
        restoreGlobalAgentBackupData(globalAgentState)
      }
      let restoredConversations = Array((payload.agentData.agentConversations ?? []).suffix(10_000))
      _ = agentConversationDatabase.replaceAll(restoredConversations)
      agentConversations = Array(restoredConversations.prefix(AgentConversationDatabase.maximumPageSize))
      activeAgentConversationId = payload.agentData.activeAgentConversationId
      if agentConversationDatabase.read(activeAgentConversationId) == nil {
        activeAgentConversationId = agentConversationDatabase.firstActive()?.id ?? ""
      }
    }
    if recoveringIdentity { savedStateUnavailable = false }
    guard save() else {
      if recoveringIdentity { savedStateUnavailable = true }
      throw GalaxySSIError.invalidPayload("Could not persist the restored profile.")
    }
  }

  @discardableResult
  func setSelectedCloudModel(contactId: String, modelId: String) -> Bool {
    guard var contact = contact(id: contactId),
          let model = CloudModelRequestRoutingPolicy.model(in: contact, modelId: modelId) else {
      return false
    }
    // Persist a derived official preset only after an explicit user selection.
    if let index = contact.cloudModels.firstIndex(where: { $0.modelId == model.modelId }) {
      guard contact.cloudModels[index] == model else { return false }
    } else {
      contact.cloudModels.append(model)
    }
    contact.selectedCloudModelId = model.modelId
    contact.updatedAt = Date()
    upsert(contact)
    save()
    markCloudProviderConfigurationAvailable(contact)
    return true
  }

  @discardableResult
  func deleteCloudModel(contactId: String, modelId: String) -> Bool {
    guard let index = contacts.firstIndex(where: { $0.id == contactId || $0.galaxySSIId == contactId }),
          contacts[index].deliveryMode == .cloudAPI,
          let modelIndex = contacts[index].cloudModels.firstIndex(where: { $0.modelId == modelId }) else {
      return false
    }
    let removed = contacts[index].cloudModels.remove(at: modelIndex)
    secrets.delete(account: removed.keychainAccount)
    if contacts[index].selectedCloudModelId == modelId {
      contacts[index].selectedCloudModelId = contacts[index].cloudModels.first?.modelId ?? ""
    }
    contacts[index].updatedAt = Date()
    if contacts[index].cloudModels.isEmpty {
      contacts[index].deleted = true
      contacts[index].trustState = .deleted
      contacts[index].setupStatus = "needs_setup"
      contacts[index].setupDetail = "Add a cloud model before chatting."
    }
    save()
    return true
  }

  @discardableResult
  func addServerLink(
    from pairing: PairingQRCode,
    rotateClientRoute: Bool = true,
    localFingerprint: String? = nil
  ) throws -> ServerLink {
    let existing = serverLinks.first { $0.desktopId == pairing.desktopId }
    let clientRouteId: String
    if !rotateClientRoute, let existingRouteId = existing?.routes.clientRouteId {
      clientRouteId = existingRouteId
    } else {
      clientRouteId = try GalaxySSILinkProtocol.newRouteId()
    }
    let localFingerprint = localFingerprint ?? profile.identityFingerprint
    let linkSecret = try GalaxySSILinkProtocol.deriveLinkSecret(
      pairingSecret: pairing.pairingSecret.base64URLEncodedString(),
      firstFingerprint: localFingerprint,
      secondFingerprint: pairing.desktopFingerprint
    )
    let routes = GalaxySSILinkRoutes(
      clientRouteId: clientRouteId,
      linkSecret: linkSecret,
      localFingerprint: localFingerprint,
      remoteFingerprint: pairing.desktopFingerprint
    )
    let link = ServerLink(
      desktopId: pairing.desktopId,
      desktopName: pairing.desktopName,
      desktopFingerprint: pairing.desktopFingerprint,
      signalName: pairing.desktopId,
      routes: routes,
      paired: rotateClientRoute ? false : existing?.paired ?? false,
      accessProfile: pairing.access.profile,
      accessScopes: pairing.access.scopes,
      capabilityManifestVersion: existing?.capabilityManifestVersion ?? 0,
      updatedAt: Date()
    )
    serverLinks.removeAll { $0.desktopId == link.desktopId }
    serverLinks.append(link)

    var hermes = contact(id: "hermes") ?? GalaxySSIContact.hermes()
    hermes.trustState = link.paired ? .verified : .unverified
    hermes.deleted = false
    hermes.deletedAt = nil
    hermes.identityFingerprint = link.desktopFingerprint
    hermes.desktopId = link.desktopId
    hermes.desktopName = link.desktopName
    hermes.setupStatus = link.paired ? "ready" : "pairing"
    hermes.setupDetail = link.paired ? "GalaxySSI Link is paired" : "Waiting for desktop confirmation"
    hermes.updatedAt = Date()
    upsert(hermes)
    if link.paired {
      upsertDesktopAgentContacts(from: pairing, link: link)
    }
    save()
    return link
  }

  func markServerPaired(desktopId: String, access: PairingAccess? = nil) {
    guard let index = serverLinks.firstIndex(where: { $0.desktopId == desktopId }) else { return }
    serverLinks[index].paired = true
    serverLinks[index].updatedAt = Date()
    if let access {
      serverLinks[index].accessProfile = access.profile
      serverLinks[index].accessScopes = access.scopes
    }
    if var hermes = contact(id: "hermes") {
      hermes.trustState = .verified
      hermes.setupStatus = "ready"
      hermes.setupDetail = "GalaxySSI Link is paired"
      hermes.updatedAt = Date()
      upsert(hermes)
    }
    for contactIndex in contacts.indices {
      guard contacts[contactIndex].desktopId == desktopId,
            contacts[contactIndex].type == "agent",
            GalaxySSIPairingLifecycle.canRestoreHistory(contacts[contactIndex],
              pairedFingerprint: serverLinks[index].desktopFingerprint) else {
        continue
      }
      contacts[contactIndex].trustState = .verified
      contacts[contactIndex].setupStatus = "ready"
      contacts[contactIndex].setupDetail = "GalaxySSI Link is paired"
      if contacts[contactIndex].isDesktopHistoryOnly {
        contacts[contactIndex].desktop_disconnected = nil
        contacts[contactIndex].deleted = false
        contacts[contactIndex].deletedAt = nil
      }
      contacts[contactIndex].updatedAt = Date()
    }
    save()
  }

  @discardableResult
  func updateDesktopDeviceMetadata(
    desktopId: String,
    payload: [String: Any],
    now: Date = Date()
  ) -> Bool {
    let cleanDesktopId = desktopId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanDesktopId.isEmpty,
          let metadata = GalaxySSIDesktopDeviceMetadata.from(payload: payload, now: now),
          let index = serverLinks.firstIndex(where: { $0.desktopId == cleanDesktopId }) else {
      return false
    }
    let merged = (serverLinks[index].deviceMetadata ?? GalaxySSIDesktopDeviceMetadata(lastSeenAt: now))
      .merged(with: metadata)
    serverLinks[index].deviceMetadata = merged
    serverLinks[index].updatedAt = now
    save()
    return true
  }

  @discardableResult
  func updatePairedDesktopDevice(from payload: [String: Any], link: ServerLink? = nil) -> Bool {
    let desktopId = payload.string("desktop_id").ifBlank(link?.desktopId ?? "")
    guard !desktopId.isEmpty else { return false }
    let device = payload.dictionary("desktop_device") ?? [:]
    let defaultName = (GalaxySSIDesktopDeviceMetadata.from(payload: payload)?.hostName ?? "")
      .ifBlank(payload.string("desktop_display_name"))
      .ifBlank(device.string("display_name"))
      .ifBlank(payload.string("desktop_name"))
      .ifBlank(link?.desktopName ?? "GalaxySSI Desktop")
    let fingerprint = payload.string("desktop_fingerprint")
      .ifBlank(device.string("identity_fingerprint"))
      .ifBlank(payload.string("identity_fingerprint"))
      .ifBlank(payload.string("identity_key_sha256"))
      .ifBlank(link?.desktopFingerprint ?? "")
    let now = Date()
    let existingContact = contact(id: desktopId)
    if let existingContact, existingContact.isDesktopHistoryOnly {
      guard let current = GalaxySSIPairingLifecycle.disconnectTarget(desktopId: desktopId, fingerprint: fingerprint, links: serverLinks),
        link == nil || (link?.desktopId == desktopId && link?.routes == current.routes),
        GalaxySSIPairingLifecycle.canRestoreHistory(existingContact, pairedFingerprint: current.desktopFingerprint) else { return false }
    }
    let storedDefaultName = deviceDefaultDisplayName(for: desktopId)
    let previousDefaultName = storedDefaultName
      .ifBlank(existingContact?.desktopName ?? "")
      .ifBlank(defaultName)
    let existingDisplayName = existingContact?.displayName.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    let userRenamed = existingContact?.type == "device" &&
      !existingDisplayName.isEmpty &&
      existingDisplayName != previousDefaultName
    rememberDeviceDefaultDisplayName(desktopId, fallback: previousDefaultName)

    var contact = existingContact ?? GalaxySSIContact(
      id: desktopId,
      galaxySSIId: desktopId,
      name: defaultName,
      displayName: defaultName,
      type: "device",
      agentKind: "device",
      deliveryMode: .pcConnector,
      trustState: .verified,
      desktopId: desktopId,
      desktopName: defaultName,
      identityFingerprint: fingerprint,
      setupStatus: "ready",
      setupDetail: "GalaxySSI Link is paired",
      cloudProvider: "",
      cloudModels: [],
      selectedCloudModelId: "",
      deleted: false,
      createdAt: now,
      updatedAt: now
    )
    if !userRenamed {
      contact.name = defaultName
      contact.displayName = defaultName
    }
    contact.galaxySSIId = desktopId
    contact.desktop_disconnected = nil
    contact.type = "device"
    contact.agentKind = "device"
    contact.agentId = "desktop"
    contact.deliveryMode = .pcConnector
    contact.trustState = .verified
    contact.desktopId = desktopId
    contact.desktopName = defaultName
    contact.identityFingerprint = fingerprint
    contact.deviceName = device.string("device_name")
      .ifBlank(payload.string("device_name"))
      .ifBlank(defaultName).nonEmpty
    contact.deviceManufacturer = device.string("device_manufacturer")
      .ifBlank(device.string("manufacturer"))
      .ifBlank(payload.string("device_manufacturer"))
      .ifBlank(payload.string("manufacturer")).nonEmpty
    contact.deviceModel = device.string("device_model")
      .ifBlank(device.string("model"))
      .ifBlank(payload.string("device_model"))
      .ifBlank(payload.string("model")).nonEmpty
    contact.devicePlatform = GalaxySSIDesktopDeviceMetadata.from(payload: payload)?.platform.nonEmpty
      ?? device.string("platform").ifBlank(payload.string("platform")).nonEmpty
    contact.devicePlatformVersion = device.string("platform_version")
      .ifBlank(payload.string("platform_version")).nonEmpty
    contact.deviceProfileName = device.string("profile_name")
      .ifBlank(payload.string("profile_name")).nonEmpty
    contact.deviceHostName = GalaxySSIDesktopDeviceMetadata.from(payload: payload)?.hostName.nonEmpty
    contact.setupStatus = "ready"
    contact.setupDetail = "GalaxySSI Link is paired"
    contact.desktopAccessProfile = payload.string("desktop_access_profile")
      .ifBlank(link?.accessProfile ?? "").nonEmpty
    let scopes = payload.stringArray("desktop_access_scopes")
      .ifEmpty(Array(link?.accessScopes ?? []).sorted())
    contact.desktopAccessScopes = scopes.isEmpty ? nil : scopes
    contact.mqttTopic = link?.routes.upTopic
    contact.mqttInboxTopic = link?.routes.downTopic
    contact.deleted = false
    contact.deletedAt = nil
    contact.updatedAt = now
    upsert(contact)
    save()
    return true
  }

  private func deviceDefaultDisplayName(for desktopId: String) -> String {
    UserDefaults.standard.string(forKey: deviceDefaultDisplayNameKey(desktopId)) ?? ""
  }

  private func rememberDeviceDefaultDisplayName(_ desktopId: String, fallback: String) {
    let cleanDesktopId = desktopId.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanFallback = fallback.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanDesktopId.isEmpty,
          !cleanFallback.isEmpty,
          deviceDefaultDisplayName(for: cleanDesktopId).isEmpty else {
      return
    }
    UserDefaults.standard.set(cleanFallback, forKey: deviceDefaultDisplayNameKey(cleanDesktopId))
  }

  private func deviceDefaultDisplayNameKey(_ desktopId: String) -> String {
    "galaxyssi.device.default_display_name.\(desktopId)"
  }

  @discardableResult
  func markCapabilityManifestReceived(desktopId: String, version: Int) -> ServerLink? {
    guard let index = serverLinks.firstIndex(where: { $0.desktopId == desktopId }) else {
      return nil
    }
    let normalizedVersion = max(version, 0)
    guard normalizedVersion > serverLinks[index].capabilityManifestVersion else {
      return serverLinks[index]
    }
    serverLinks[index].capabilityManifestVersion = normalizedVersion
    serverLinks[index].updatedAt = Date()
    save()
    return serverLinks[index]
  }

  func removeServer(desktopId: String) {
    AgentInvocationProfile.clearMetadataCache()
    serverLinks.removeAll { $0.desktopId == desktopId }
    if var hermes = contact(id: "hermes") {
      if let activeLink = serverLinks.first(where: \.paired) ?? serverLinks.first {
        hermes.trustState = activeLink.paired ? .verified : .unverified
        hermes.identityFingerprint = activeLink.desktopFingerprint
        hermes.desktopId = activeLink.desktopId
        hermes.desktopName = activeLink.desktopName
        hermes.setupStatus = activeLink.paired ? "ready" : "pairing"
        hermes.setupDetail = activeLink.paired ? "GalaxySSI Link is paired" : "Waiting for desktop confirmation"
      } else {
        hermes.trustState = .unverified
        hermes.desktopId = ""
        hermes.desktopName = ""
        hermes.setupStatus = "needs_pairing"
        hermes.setupDetail = "Waiting for GalaxySSI Desktop pairing"
      }
      hermes.updatedAt = Date()
      upsert(hermes)
    }
    for contactIndex in contacts.indices {
      guard contacts[contactIndex].desktopId == desktopId else {
        continue
      }
      if contacts[contactIndex].type == "device" {
        contacts[contactIndex].deleted = true
        contacts[contactIndex].deletedAt = Date()
        contacts[contactIndex].trustState = .deleted
      } else if contacts[contactIndex].type == "agent" {
        contacts[contactIndex].trustState = .unverified
        contacts[contactIndex].setupStatus = "needs_pairing"
        contacts[contactIndex].setupDetail = "Desktop pairing revoked"
      } else {
        continue
      }
      contacts[contactIndex].updatedAt = Date()
    }
    save()
  }

  @discardableResult
  func removeDesktopPairing(
    desktopId: String,
    deleteMessages: Bool = false,
    preserveHistory: Bool = true,
    now: Date = Date()
  ) -> Set<String> {
    let cleanDesktopId = desktopId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanDesktopId.isEmpty else { return [] }
    AgentInvocationProfile.clearMetadataCache()
    let prefix = "\(cleanDesktopId):"
    let matchingContacts = contacts.filter { contact in
      contact.id != "system" && contact.id != "hermes" && (!contact.isDesktopHistoryOnly || preserveHistory) && (
        contact.desktopId == cleanDesktopId ||
        contact.id == cleanDesktopId ||
        contact.id.hasPrefix(prefix) ||
        contact.galaxySSIId == cleanDesktopId ||
        contact.galaxySSIId.hasPrefix(prefix)
      )
    }
    var removedIds = Set(
      matchingContacts
        .flatMap { [$0.id, $0.galaxySSIId] }
        .filter { !$0.isEmpty }
    )
    messagesByContact.keys
      .filter { $0 == cleanDesktopId || $0.hasPrefix(prefix) }
      .forEach { removedIds.insert($0) }

    if !preserveHistory { matchingContacts.flatMap(\.cloudModels).forEach { secrets.delete(account: $0.keychainAccount) } }
    let matchingContactIds = Set(matchingContacts.map(\.id))
    if preserveHistory {
      for index in contacts.indices where matchingContactIds.contains(contacts[index].id) {
        contacts[index].desktop_disconnected = true
        contacts[index].deleted = true; contacts[index].deletedAt = now
        contacts[index].trustState = .unverified
        contacts[index].setupStatus = "disconnected"; contacts[index].setupDetail = ""
        contacts[index].updatedAt = now
      }
    } else { contacts.removeAll { matchingContactIds.contains($0.id) } }
    for index in friendRequests.indices where removedIds.contains(friendRequests[index].id) ||
      removedIds.contains(friendRequests[index].galaxySSIId) {
      friendRequests[index].status = .deleted
      friendRequests[index].deletedAt = now
      friendRequests[index].readdRequired = true
    }
    if deleteMessages && !preserveHistory {
      let retainedIds = Set(contacts.filter(\.isDesktopHistoryOnly).flatMap { [$0.id, $0.galaxySSIId] })
      removedIds.subtracting(retainedIds).forEach {
        deletePrivateAttachmentCopies(in: chatHistoryDatabase.messages(contactId: $0))
        chatHistoryDatabase.deleteContact($0)
        messagesByContact.removeValue(forKey: $0)
        readAtByContact.removeValue(forKey: $0)
      }
    }
    serverLinks.removeAll { $0.desktopId == cleanDesktopId }
    if var hermes = contact(id: "hermes") {
      if let activeLink = serverLinks.first(where: \.paired) ?? serverLinks.first {
        hermes.trustState = activeLink.paired ? .verified : .unverified
        hermes.identityFingerprint = activeLink.desktopFingerprint
        hermes.desktopId = activeLink.desktopId
        hermes.desktopName = activeLink.desktopName
        hermes.setupStatus = activeLink.paired ? "ready" : "pairing"
        hermes.setupDetail = activeLink.paired ? "GalaxySSI Link is paired" : "Waiting for desktop confirmation"
      } else {
        hermes.trustState = .unverified
        hermes.identityFingerprint = ""
        hermes.desktopId = ""
        hermes.desktopName = ""
        hermes.setupStatus = "needs_pairing"
        hermes.setupDetail = "Waiting for GalaxySSI Desktop pairing"
      }
      hermes.updatedAt = now
      upsert(hermes)
    }
    save()
    return removedIds
  }

  @discardableResult
  func clearPairedDesktopLocalHistory(_ expected: ServerLink, owner: String) -> Bool {
    guard !runtimePlaintextCleared, !owner.isBlank, profile.identityFingerprint == owner,
      let current = GalaxySSIPairingLifecycle.disconnectTarget(desktopId: expected.desktopId,
        fingerprint: expected.desktopFingerprint, links: serverLinks), current.routes == expected.routes else { return false }
    let prefix = current.desktopId + ":"
    let ids = Set(contacts.filter { $0.id != "hermes" && $0.id != "system" &&
      GalaxySSIPairingLifecycle.canRestoreHistory($0, pairedFingerprint: current.desktopFingerprint) && (
      $0.desktopId == current.desktopId || $0.id == current.desktopId || $0.id.hasPrefix(prefix) ||
      $0.galaxySSIId == current.desktopId || $0.galaxySSIId.hasPrefix(prefix))
    }.flatMap { [$0.id, $0.galaxySSIId] }.filter { !$0.isEmpty && $0 != "hermes" && $0 != "system" })
    let messages = ids.flatMap { chatHistoryDatabase.messages(contactId: $0) }
    do { try chatHistoryDatabase.deleteContactHistories(ids) } catch { return false }
    let previous = suppressMessageDatabaseSync
    suppressMessageDatabaseSync = true
    defer { suppressMessageDatabaseSync = previous }
    for id in ids {
      messagesByContact.removeValue(forKey: id); readAtByContact.removeValue(forKey: id); pinnedContactIds.remove(id)
    }
    for message in messages {
      agentReplyUnreadStore.remove(message)
      if AgentCompletedReplyPlayback.shared.selection?.messageID == message.id { AgentCompletedReplyPlayback.shared.stop() }
      if message.isMine {
        researchCheckpointStore.removeLocalDisclosure(conversation: message.conversationId,
          turn: message.turnId.ifBlank(message.id.uuidString), source: message.id)
        researchCheckpointStore.remove(conversation: message.conversationId,
          turn: message.turnId.ifBlank(message.id.uuidString), source: message.id)
      }
    }
    deletePrivateAttachmentCopies(in: messages)
    _ = save()
    return true
  }

  @discardableResult
  func updateDesktopAgentContacts(from payload: [String: Any], link incomingLink: ServerLink? = nil) -> Int {
    guard let source = GalaxySSIContactExchange.connectorAgentSource(from: payload) else {
      return 0
    }
    let link = incomingLink ?? serverLink(forConnectorPayload: source.parentPayload)
    let updated = upsertDesktopAgentContacts(
      payloads: desktopAgentPayloads(from: source.agents, parentPayload: source.parentPayload, link: link),
      link: link
    )
    if updated > 0 {
      save()
    }
    return updated
  }

  @discardableResult
  func importDesktopAgentQRCodeAsContacts(_ contents: String) throws -> Int {
    let object = try GalaxySSIQRCodePayload.decodeObject(from: contents, label: "Agent QR")
    if let source = GalaxySSIContactExchange.connectorAgentSource(from: object) {
      let link = serverLink(forConnectorPayload: source.parentPayload) ??
        singleDesktopFallbackLink(for: source.parentPayload)
      let updated = upsertDesktopAgentContacts(
        payloads: desktopAgentPayloads(from: source.agents, parentPayload: source.parentPayload, link: link),
        link: link
      )
      if updated > 0 {
        save()
      }
      return updated
    }
    let link = serverLink(forConnectorPayload: object) ?? singleDesktopFallbackLink(for: object)
    guard let payload = singleDesktopAgentPayload(from: object, link: link) else {
      throw GalaxySSIError.invalidPayload("Unsupported Agent QR code.")
    }
    let updated = upsertDesktopAgentContacts(payloads: [payload], link: link)
    if updated > 0 {
      save()
    }
    return updated
  }

  private func upsertDesktopAgentContacts(from pairing: PairingQRCode, link: ServerLink) {
    _ = upsertDesktopAgentContacts(payloads: desktopAgentPayloads(from: pairing, link: link), link: link)
  }

  @discardableResult
  private func upsertDesktopAgentContacts(payloads: [[String: Any]], link incomingLink: ServerLink?) -> Int {
    var updated = 0
    payloads.forEach { payload in
      let link = incomingLink ?? serverLink(forConnectorPayload: payload)
      let agentId = desktopAgentId(from: payload)
      guard !agentId.isEmpty, agentId != "cloud-model",
            payload.string("kind") != "cloud-model",
            payload.string("agent_kind") != "cloud-model" else {
        return
      }
      let desktopId = desktopId(from: payload, link: link)
      guard !desktopId.isEmpty else { return }
      let desktopName = (GalaxySSIDesktopDeviceMetadata.from(payload: payload)?.hostName ?? "")
        .ifBlank(payload.string("desktop_name"))
        .ifBlank(link?.deviceMetadata?.hostName ?? "")
        .ifBlank(link?.desktopName ?? "GalaxySSI Desktop")
      let desktopFingerprint = desktopFingerprint(from: payload, link: link)
      let isPaired = link?.paired == true
      let rawId = payload.string("id")
      let contactId: String
      if rawId.contains(":"), rawId.hasPrefix(desktopId) || rawId.hasPrefix("desktop_") {
        contactId = rawId
      } else {
        contactId = "\(desktopId):\(agentId)"
      }
      let agentName = payload.string("name").ifBlank(agentId)
      let displayName = "\(agentName) · \(desktopName)"
      let kind = payload.string("kind").ifBlank(payload.string("agent_kind")).ifBlank("custom-cli")
      let setupStatus = payload.string("status")
        .ifBlank(payload.string("setup_status"))
        .ifBlank(isPaired ? "ready" : "unknown")
      let setupDetail = payload.string("detail")
        .ifBlank(payload.string("setup_detail"))
        .ifBlank(payload.string("setup"))
        .ifBlank(
          isPaired ? "GalaxySSI Link is paired" : "Waiting for GalaxySSI Desktop status"
        )
      let setupNextStep = payload.string("setup_next_step")
        .ifBlank(payload.string("setup"))
      let desktopAccessProfile = payload.string("desktop_access_profile")
        .ifBlank((link?.accessProfile ?? "").ifBlank(GalaxySSILinkProtocol.accessRestricted))
      let payloadAccessScopes = payload.stringArray("desktop_access_scopes")
      let desktopAccessScopes = (payloadAccessScopes.isEmpty
        ? Array(link?.accessScopes ?? []).sorted()
        : payloadAccessScopes
      )
        .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
        .filter { !$0.isEmpty }
      let capabilityInventory = AgentPinnedDesktopCodexCapability.inventory(payload)
      let connectorCapabilities = capabilityInventory.map { normalizedStrings($0.capabilities) }
      let compactPinAdvertisement = AgentPinnedDesktopCodexCapability.compact(payload)
      let connectorProtocols = connectorProtocols(from: payload)
      let connectorProtocolFeatures = connectorProtocolFeatures(from: payload)
      let connectorAdapterType = connectorAdapterType(from: payload)
      let now = Date()
      let priorContact = contact(id: contactId)
      let preserveCompactMetadata = compactPinAdvertisement && !desktopFingerprint.isBlank && priorContact?.desktopId == desktopId &&
        priorContact?.identityFingerprint.caseInsensitiveCompare(desktopFingerprint) == .orderedSame &&
        priorContact?.deliveryMode.isGalaxySSILinkFamily == true
      var contact = priorContact ?? GalaxySSIContact(
        id: contactId,
        galaxySSIId: contactId,
        name: displayName,
        displayName: displayName,
        type: "agent",
        agentKind: kind,
        deliveryMode: .pcConnector,
        trustState: isPaired ? .verified : .unverified,
        desktopId: desktopId,
        desktopName: desktopName,
        identityFingerprint: desktopFingerprint,
        setupStatus: setupStatus,
        setupDetail: setupDetail,
        cloudProvider: "",
        cloudModels: [],
        selectedCloudModelId: "",
        deleted: false,
        createdAt: now,
        updatedAt: now
      )
      if contact.isDesktopHistoryOnly {
        guard isPaired, let current = GalaxySSIPairingLifecycle.disconnectTarget(desktopId: desktopId,
          fingerprint: desktopFingerprint, links: serverLinks), link?.desktopId == desktopId, current.routes == link?.routes,
          GalaxySSIPairingLifecycle.canRestoreHistory(contact, pairedFingerprint: current.desktopFingerprint) else { return }
      }
      contact.desktop_disconnected = nil
      contact.galaxySSIId = contactId
      contact.name = displayName
      contact.displayName = displayName
      contact.type = "agent"
      contact.agentKind = kind
      contact.agentId = agentId
      contact.deliveryMode = .pcConnector
      contact.trustState = isPaired ? .verified : .unverified
      contact.desktopId = desktopId
      contact.desktopName = desktopName
      contact.identityFingerprint = desktopFingerprint
      contact.setupStatus = setupStatus
      contact.setupDetail = setupDetail
      contact.setupNextStep = setupNextStep.nonEmpty
      contact.desktopAccessProfile = desktopAccessProfile.nonEmpty
      contact.desktopAccessScopes = desktopAccessScopes.isEmpty ? nil : desktopAccessScopes
      contact.mqttTopic = payload.string("mqtt_topic").ifBlank(link?.routes.upTopic ?? "")
      contact.mqttInboxTopic = payload.string("mqtt_inbox_topic").ifBlank(link?.routes.downTopic ?? "")
      if let connectorCapabilities {
        contact.connectorCapabilities = connectorCapabilities.isEmpty ? nil : connectorCapabilities
        contact.connectorCapabilitiesHash = (capabilityInventory?.markerRemoved == true ? "" : payload.string("capabilities_hash"))
          .ifBlank(capabilitiesHash(for: connectorCapabilities)).nonEmpty
      } else if !preserveCompactMetadata {
        contact.connectorCapabilities = nil
        contact.connectorCapabilitiesHash = nil
      }
      contact.pinned_team_codex_v1 = AgentPinnedDesktopCodexCapability.boundAdvertisement(payload, agentID: agentId,
        desktopID: desktopId, fingerprint: desktopFingerprint, link: link) ? true : nil
      if !preserveCompactMetadata || payload["protocols"] != nil {
        contact.connectorProtocols = connectorProtocols.isEmpty ? nil : connectorProtocols
      }
      if !preserveCompactMetadata || payload["protocol_features"] != nil {
        contact.connectorProtocolFeatures = connectorProtocolFeatures.isEmpty ? nil : connectorProtocolFeatures
      }
      if !preserveCompactMetadata || payload["adapter_type"] != nil {
        contact.connectorAdapterType = connectorAdapterType.nonEmpty
      }
      if !preserveCompactMetadata || payload["provider_profile"] != nil {
        contact.connectorProviderProfileJSON = providerProfileJSON(from: payload)
      }
      contact.private_health_report_vision_v1 = payload["private_health_report_vision_v1"] as? Bool == true && isPaired ? true : nil
      if let invocationProfile = invocationProfileJSON(from: payload) {
        if invocationProfile != contact.connectorInvocationProfileJSON {
          AgentInvocationProfile.clearMetadataCache()
          contact.connectorInvocationProfileJSON = invocationProfile
        }
      } else if compactPinAdvertisement && !preserveCompactMetadata {
        AgentInvocationProfile.clearMetadataCache()
        contact.connectorInvocationProfileJSON = nil
      }
      contact.deleted = false
      contact.deletedAt = nil
      contact.updatedAt = now
      upsert(contact)
      updated += 1
    }
    return updated
  }

  private func desktopAgentPayloads(from pairing: PairingQRCode, link: ServerLink) -> [[String: Any]] {
    if let source = GalaxySSIContactExchange.connectorAgentSource(from: pairing.raw) {
      return desktopAgentPayloads(from: source.agents, parentPayload: source.parentPayload, link: link)
    }
    let fallbackAgents = [
      ("hermes", "Hermes Agent", "local-cli"),
      ("codex", "Codex Agent", "local-cli"),
      ("claude", "Claude Code", "local-cli"),
      ("openclaw", "OpenClaw", "local-cli"),
      ("local-llm", "Local LLM", "local-model"),
      ("custom-agent", "Custom Agent", "custom-cli")
    ]
    return fallbackAgents.map { agent in
      let (agentId, name, kind) = agent
      let payload: [String: Any] = [
        "id": "\(link.desktopId):\(agentId)",
        "agent_id": agentId,
        "name": name,
        "display_name": "\(name) · \(link.desktopName)",
        "kind": kind,
        "desktop_id": link.desktopId,
        "desktop_name": link.desktopName,
        "desktop_fingerprint": link.desktopFingerprint,
        "desktop_access_profile": link.accessProfile,
        "desktop_access_scopes": Array(link.accessScopes).sorted(),
        "status": link.paired ? "ready" : "unknown",
        "detail": link.paired ? "GalaxySSI Link is paired" : "Waiting for GalaxySSI Desktop status",
        "setup": "",
        "mqtt_topic": link.routes.upTopic,
        "updated_at": Int64(Date().timeIntervalSince1970 * 1000)
      ]
      return payload
    }
  }

  private func desktopAgentPayloads(
    from agents: [[String: Any]],
    parentPayload: [String: Any],
    link: ServerLink?
  ) -> [[String: Any]] {
    let access = GalaxySSILinkProtocol.pairingAccess(from: parentPayload.dictionary("pairing_access"))
    let server = parentPayload.dictionary("server") ??
      parentPayload.dictionary("desktop") ??
      parentPayload.dictionary("desktop_identity")
    return agents.map { agent in
      var payload = agent
      inheritConnectorValue(
        "desktop_id",
        into: &payload,
        value: parentPayload.string("desktop_id")
          .ifBlank(server?.string("desktop_id") ?? "")
          .ifBlank(server?.string("id") ?? "")
          .ifBlank(link?.desktopId ?? "")
      )
      inheritConnectorValue(
        "desktop_name",
        into: &payload,
        value: parentPayload.string("desktop_name")
          .ifBlank(server?.string("desktop_name") ?? "")
          .ifBlank(server?.string("name") ?? "")
          .ifBlank(link?.desktopName ?? "GalaxySSI Desktop")
      )
      inheritConnectorValue(
        "desktop_fingerprint",
        into: &payload,
        value: parentPayload.string("desktop_fingerprint")
          .ifBlank(parentPayload.string("identity_key_sha256"))
          .ifBlank(parentPayload.string("identity_fingerprint"))
          .ifBlank(server?.string("desktop_fingerprint") ?? "")
          .ifBlank(server?.string("identity_key_sha256") ?? "")
          .ifBlank(server?.string("identity_fingerprint") ?? "")
          .ifBlank(server?.string("fingerprint") ?? "")
          .ifBlank(link?.desktopFingerprint ?? "")
      )
      inheritConnectorValue(
        "desktop_access_profile",
        into: &payload,
        value: parentPayload.string("desktop_access_profile")
          .ifBlank(access?.profile ?? "")
          .ifBlank(link?.accessProfile ?? "")
      )
      inheritConnectorValue(
        "mqtt_topic",
        into: &payload,
        value: parentPayload.string("mqtt_topic").ifBlank(link?.routes.upTopic ?? "")
      )
      if payload.stringArray("desktop_access_scopes").isEmpty {
        let inheritedScopes = parentPayload.stringArray("desktop_access_scopes")
        let fallbackScopes = Array(access?.scopes ?? link?.accessScopes ?? []).sorted()
        let scopes = inheritedScopes.isEmpty ? fallbackScopes : inheritedScopes
        if !scopes.isEmpty {
          payload["desktop_access_scopes"] = scopes
        }
      }
      let compactPinAdvertisement = AgentPinnedDesktopCodexCapability.compact(agent)
      let inheritedMetadataKeys = [
        "capabilities",
        "capabilities_hash",
        "protocols",
        "protocol_features",
        "provider_profile",
        "invocation_profile",
        "adapter",
        "reputation"
      ]
      inheritedMetadataKeys.forEach { key in
        if compactPinAdvertisement, ["adapter", "provider_profile", "invocation_profile"].contains(key) { return }
        if payload[key] == nil, let value = parentPayload[key] {
          payload[key] = key == "capabilities" ? AgentPinnedDesktopCodexCapability.inheritedCapabilities(value) : value
        }
      }
      if payload.string("status").isEmpty {
        inheritConnectorValue("status", into: &payload, value: parentPayload.string("status"))
      }
      if payload.string("detail").isEmpty {
        inheritConnectorValue(
          "detail",
          into: &payload,
          value: parentPayload.string("detail")
            .ifBlank(parentPayload.string("setup_detail"))
            .ifBlank(parentPayload.string("setup"))
        )
      }
      if payload.string("setup_next_step").isEmpty {
        inheritConnectorValue(
          "setup_next_step",
          into: &payload,
          value: parentPayload.string("setup_next_step").ifBlank(parentPayload.string("setup"))
        )
      }
      return payload
    }
  }

  private func singleDesktopAgentPayload(from object: [String: Any], link: ServerLink?) -> [String: Any]? {
    let type = normalizedAgentQRCodeValue(object.string("type"))
    let contactType = normalizedAgentQRCodeValue(object.string("contact_type"))
    let kind = normalizedAgentQRCodeValue(object.string("kind").ifBlank(object.string("agent_kind")))
    let agentId = desktopAgentId(from: object)
    let hasAgentType = [
      "agent",
      "agent_contact",
      "galaxyssi_agent",
      "galaxyssi_agent_contact"
    ].contains(type) ||
      contactType == "agent" ||
      !object.string("agent_id").isEmpty ||
      !object.string("mobile_contact_id").isEmpty ||
      kind.contains("agent") ||
      kind.contains("model") ||
      kind.contains("cli")
    let rawDesktopId = object.string("desktop_id").ifBlank(desktopId(fromRawAgentId: object.string("id")))
    let hasDesktopContext = !rawDesktopId.isEmpty ||
      !object.string("desktop_fingerprint").isEmpty ||
      !object.string("identity_key_sha256").isEmpty ||
      !object.string("identity_fingerprint").isEmpty ||
      link != nil
    guard !agentId.isEmpty, hasAgentType, hasDesktopContext else {
      return nil
    }

    var payload = object
    inheritConnectorValue("desktop_id", into: &payload, value: rawDesktopId.ifBlank(link?.desktopId ?? ""))
    inheritConnectorValue("desktop_name", into: &payload, value: link?.desktopName ?? "GalaxySSI Desktop")
    inheritConnectorValue("desktop_fingerprint", into: &payload, value: link?.desktopFingerprint ?? "")
    inheritConnectorValue("desktop_access_profile", into: &payload, value: link?.accessProfile ?? "")
    inheritConnectorValue("mqtt_topic", into: &payload, value: link?.routes.upTopic ?? "")
    inheritConnectorValue("mqtt_inbox_topic", into: &payload, value: link?.routes.downTopic ?? "")
    if payload.stringArray("desktop_access_scopes").isEmpty {
      let scopes = Array(link?.accessScopes ?? []).sorted()
      if !scopes.isEmpty {
        payload["desktop_access_scopes"] = scopes
      }
    }
    return payload
  }

  private func serverLink(forConnectorPayload payload: [String: Any]) -> ServerLink? {
    let desktopId = payload.string("desktop_id")
    if !desktopId.isEmpty, let link = serverLinks.first(where: { $0.desktopId == desktopId }) {
      return link
    }
    let fingerprint = desktopFingerprint(from: payload, link: nil).lowercased()
    if !fingerprint.isEmpty,
       let link = serverLinks.first(where: { $0.desktopFingerprint.lowercased() == fingerprint }) {
      return link
    }
    return nil
  }

  private func singleDesktopFallbackLink(for payload: [String: Any]) -> ServerLink? {
    guard desktopId(from: payload, link: nil).isEmpty,
          desktopFingerprint(from: payload, link: nil).isEmpty,
          payload.string("server_route_id").isEmpty else {
      return nil
    }
    let pairedLinks = serverLinks.filter(\.paired)
    if pairedLinks.count == 1 {
      return pairedLinks[0]
    }
    if serverLinks.count == 1 {
      return serverLinks[0]
    }
    return nil
  }

  private func desktopId(from payload: [String: Any], link: ServerLink?) -> String {
    payload.string("desktop_id")
      .ifBlank(desktopId(fromRawAgentId: payload.string("id")))
      .ifBlank(link?.desktopId ?? "")
      .ifBlank(desktopId(fromFingerprint: desktopFingerprint(from: payload, link: link)))
  }

  private func desktopId(fromRawAgentId rawId: String) -> String {
    guard rawId.hasPrefix("desktop_"), let separator = rawId.firstIndex(of: ":") else { return "" }
    return String(rawId[..<separator])
  }

  private func desktopId(fromFingerprint fingerprint: String) -> String {
    let normalized = fingerprint
      .replacingOccurrences(of: ":", with: "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .lowercased()
    guard !normalized.isEmpty else { return "" }
    return "desktop_\(String(normalized.prefix(16)))"
  }

  private func desktopFingerprint(from payload: [String: Any], link: ServerLink?) -> String {
    payload.string("desktop_fingerprint")
      .ifBlank(payload.string("identity_key_sha256"))
      .ifBlank(payload.string("identity_fingerprint"))
      .ifBlank(link?.desktopFingerprint ?? "")
  }

  private func inheritConnectorValue(_ key: String, into payload: inout [String: Any], value: String) {
    guard payload.string(key).isEmpty, !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      return
    }
    payload[key] = value
  }

  private func desktopAgentId(from payload: [String: Any]) -> String {
    payload.string("agent_id")
      .ifBlank(payload.string("mobile_contact_id"))
      .ifBlank(payload.string("id").split(separator: ":").last.map(String.init) ?? "")
  }

  private func normalizedAgentQRCodeValue(_ value: String) -> String {
    value.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
  }

  private func connectorProtocols(from payload: [String: Any]) -> [String] {
    let adapter = payload.dictionary("adapter")
    return normalizedStrings(
      payload.stringArray("protocols").ifEmpty(adapter?.stringArray("protocols") ?? [])
    )
  }

  private func connectorProtocolFeatures(from payload: [String: Any]) -> [String] {
    let adapter = payload.dictionary("adapter")
    return normalizedStrings(
      payload.stringArray("protocol_features").ifEmpty(adapter?.stringArray("features") ?? [])
    )
  }

  private func connectorAdapterType(from payload: [String: Any]) -> String {
    let adapter = payload.dictionary("adapter")
    return payload.string("adapter_type")
      .ifBlank(adapter?.string("adapter_type") ?? "")
      .ifBlank(adapter?.string("type") ?? "")
      .ifBlank(payload.string("kind"))
      .ifBlank(payload.string("agent_kind"))
  }

  private func providerProfileJSON(from payload: [String: Any]) -> Data? {
    guard let profile = payload.dictionary("provider_profile"),
          JSONSerialization.isValidJSONObject(profile) else {
      return nil
    }
    return try? JSONSerialization.data(withJSONObject: profile, options: [.sortedKeys])
  }

  private func invocationProfileJSON(from payload: [String: Any]) -> Data? {
    guard let profile = payload.dictionary("invocation_profile"),
          JSONSerialization.isValidJSONObject(profile) else {
      return nil
    }
    return try? JSONSerialization.data(withJSONObject: profile, options: [.sortedKeys])
  }

  private func capabilitiesHash(for capabilities: [String]) -> String {
    guard !capabilities.isEmpty,
          let data = try? JSONSerialization.data(withJSONObject: capabilities, options: []),
          let encoded = String(data: data, encoding: .utf8) else {
      return ""
    }
    return javaHashHex(encoded)
  }

  private func javaHashHex(_ value: String) -> String {
    var hash: Int32 = 0
    for scalar in value.unicodeScalars {
      hash = hash &* 31 &+ Int32(bitPattern: UInt32(scalar.value))
    }
    return String(UInt32(bitPattern: hash), radix: 16)
  }

  private func normalizedStrings(_ values: [String]) -> [String] {
    values
      .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
      .filter { !$0.isEmpty }
  }

  private func agentKind(forFriendRequestType type: String) -> String {
    switch type {
    case "hermes":
      return "desktop-agent"
    case "agent":
      return "contact-agent"
    case "device":
      return "device"
    default:
      return "person"
    }
  }

  private func approvedContactSetupDetail(for request: GalaxySSIFriendRequest) -> String {
    if !request.setupDetail.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      return request.setupDetail
    }
    switch request.type {
    case "agent":
      return request.mqttInboxTopic.isEmpty ? "Verified from Agent QR" : "GalaxySSI Agent QR verified"
    case "device":
      return request.mqttInboxTopic.isEmpty ? "Verified from device QR" : "GalaxySSI device QR verified"
    case "hermes":
      return "Hermes identity verified from QR"
    default:
      return request.mqttInboxTopic.isEmpty ? "Verified from contact QR" : "GalaxySSI contact QR verified"
    }
  }

  private func resetToFreshState() {
    savedStateUnavailable = false
    AgentCompletedReplyPlayback.shared.stop()
    agentTaskHistoryPersistence.clear()
    UserDefaultsAgentGlobalRunSlotStore.destroy(defaults: defaults, secrets: secrets)
    UserDefaultsAgentWorkflowStore.shared.clear()
    UserDefaultsAgentRemoteProactiveEventStore.shared.clear()
    UserDefaultsAgentWorkflowTriggerStore.shared.clear()
    UserDefaultsAgentRemoteProactiveWebhookStore.shared.clear()
    workflowExecutionHistoryStore.clear()
    UserDefaultsAgentSelfModelStore(defaults: defaults, secrets: secrets).clear()
    if let fresh = try? GalaxySSIStore.makeProfile(secrets: secrets) {
      profile = fresh
    } else {
      profile = GalaxySSIProfile(galaxySSIId: "", name: "GalaxySSI", identityFingerprint: "", identityPublicKey: "")
      savedStateUnavailable = true
    }
    contacts = [GalaxySSIContact.hermes(), GalaxySSIContact.system()]
    friendRequests = []
    messagesByContact = GalaxySSIStore.defaultMessages()
    _ = chatHistoryDatabase.replaceAll(messagesByContact)
    readAtByContact = [:]
    serverLinks = []
    voiceSettings = .default
    languagePolicy = .default
    displaySettings = .default
    agentSafetySettings = .default
    agentTaskBudget = .default
    proactiveTasks = []
    proactiveRuns = []
    globalProactiveMessages = []
    globalAgentFeedback = []
    agentTaskRecords = []
    agentConversations = []
    agentConversationDatabase.clear()
    activeAgentConversationId = ""
    agentMemoryItems = []
    agentKnowledgeItems = []
    AgentKnowledgeSemanticController.shared(database: agentKnowledgeDatabase).destroyPrivateData()
    secrets.delete(account: "agent.knowledge.row.aes256.v1")
    secrets.delete(account: "agent.knowledge.index.hmac256.v1")
    secrets.delete(account: "agent.knowledge.vector.aes256.v1")
    agentKnowledgeAccessAudit = []
    customDeviceConnectors = []
    homeAssistantSettings = .default
    modelPlannerSettings = .default
    globalAgentSettings = .default
  }


  private func upsert(_ contact: GalaxySSIContact) {
    if let index = contacts.firstIndex(where: { $0.id == contact.id || $0.galaxySSIId == contact.galaxySSIId }) {
      contacts[index] = contact
    } else {
      contacts.append(contact)
    }
  }

  private func markCloudProviderConfigurationAvailable(_ contact: GalaxySSIContact) {
    guard contact.deliveryMode == .cloudAPI,
          let target = AgentCallableTargetCatalog.build(
            contacts: [contact],
            apiKey: { [weak self] in self?.apiKey(for: $0) }
          ).first(where: { $0.id == contact.id }) else { return }
    let registration = AgentMentionCandidatePolicy.registration(for: target)
    UserDefaultsAgentProviderHealthLedger(defaults: defaults).markConfigurationAvailable(
      registration: registration,
      nowMillis: Int64((contact.updatedAt.timeIntervalSince1970 * 1_000).rounded())
    )
  }

  private func lastMessageDate(for contactId: String) -> Date {
    chatHistoryDatabase.latestMessage(contactId: contactId)?.createdAt ?? .distantPast
  }

  private func contactMatchesSearch(_ contact: GalaxySSIContact, query: String) -> Bool {
    let normalized = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !normalized.isEmpty else { return true }
    let fields = [
      contact.displayName,
      contact.name,
      contact.id,
      contact.galaxySSIId,
      contact.desktopName,
      contact.cloudProvider,
      contact.setupDetail,
      contact.selectedCloudModel?.modelId ?? ""
    ]
    return fields.contains {
      $0.range(of: normalized, options: [.caseInsensitive, .diacriticInsensitive]) != nil
    }
  }

  private func exportCloudAPISecrets() -> [String: String] {
    var exported: [String: String] = [:]
    for contact in contacts {
      for model in contact.cloudModels {
        if let value = secrets.string(account: model.keychainAccount), !value.isEmpty {
          exported[model.keychainAccount] = value
        }
      }
    }
    return exported
  }

  private func importCloudAPISecrets(_ values: [String: String]) throws {
    for (account, value) in values {
      if value.isEmpty {
        secrets.delete(account: account)
      } else {
        try secrets.setString(value, account: account)
      }
    }
  }

  private func applyCustomDeviceConnectors(_ connectors: [CustomDeviceConnector]) throws {
    var unique: [CustomDeviceConnector] = []
    for connector in connectors.map(\.normalized) {
      unique.removeAll { $0.id == connector.id }
      unique.append(connector)
    }
    let normalized = Array(unique.suffix(CustomDeviceConnector.maximumConnectors))
    let nextIds = Set(normalized.map(\.id))
    for connector in customDeviceConnectors where !nextIds.contains(connector.id) {
      secrets.delete(account: customDeviceAuthTokenAccount(id: connector.id))
    }
    for connector in normalized {
      let account = customDeviceAuthTokenAccount(id: connector.id)
      if connector.authToken.isEmpty {
        secrets.delete(account: account)
      } else {
        try secrets.setString(connector.authToken, account: account)
      }
    }
    customDeviceConnectors = normalized
  }

  private func customDeviceAuthTokenAccount(id: String) -> String {
    "custom_device_connector.\(id).auth_token"
  }
  private func applyHomeAssistantSettings(_ settings: HomeAssistantSettings) throws {
    let next = settings.normalized
    if next.accessToken.isEmpty {
      secrets.delete(account: homeAssistantAccessTokenAccount)
    } else {
      try secrets.setString(next.accessToken, account: homeAssistantAccessTokenAccount)
    }
    homeAssistantSettings = next
  }


  static func nowMillis() -> Int64 {
    millis(Date())
  }

  private static func agentConversationDatabaseURL(defaults: UserDefaults) -> URL {
    let key = "galaxyssi_agent_conversation_database_id_v1"
    let identifier = defaults.string(forKey: key)?.ifBlank("") ?? ""
    let stableIdentifier: String
    if identifier.isEmpty {
      stableIdentifier = UUID().uuidString.lowercased()
      defaults.set(stableIdentifier, forKey: key)
    } else {
      stableIdentifier = identifier
    }
    let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
      ?? FileManager.default.temporaryDirectory
    return root
      .appendingPathComponent("GalaxySSI/History", isDirectory: true)
      .appendingPathComponent("agent-conversations-\(stableIdentifier).sqlite", isDirectory: false)
  }

  private static func chatHistoryDatabaseURL(defaults: UserDefaults) -> URL {
    let conversationURL = agentConversationDatabaseURL(defaults: defaults)
    let identifier = conversationURL.deletingPathExtension().lastPathComponent
      .replacingOccurrences(of: "agent-conversations-", with: "")
    return conversationURL.deletingLastPathComponent()
      .appendingPathComponent("chat-history-\(identifier).sqlite", isDirectory: false)
  }

  static func existingAgentKnowledgeDatabase(defaults: UserDefaults = .standard,
    secrets: GalaxySSISecretStore = KeychainSecretStore.shared) -> AgentKnowledgeDatabase? {
    guard let identifier = defaults.string(forKey: "galaxyssi_agent_conversation_database_id_v1"),
      UUID(uuidString: identifier) != nil else { return nil }
    let url = agentKnowledgeDatabaseURL(defaults: defaults)
    guard FileManager.default.fileExists(atPath: url.path) else { return nil }
    return AgentKnowledgeDatabase(fileURL: url, secrets: secrets)
  }

  private static func agentKnowledgeDatabaseURL(defaults: UserDefaults) -> URL {
    let conversationURL = agentConversationDatabaseURL(defaults: defaults)
    let identifier = conversationURL.deletingPathExtension().lastPathComponent
      .replacingOccurrences(of: "agent-conversations-", with: "")
    return conversationURL.deletingLastPathComponent()
      .appendingPathComponent("agent-knowledge-\(identifier).sqlite", isDirectory: false)
  }




  @discardableResult
  func save() -> Bool {
    guard !savedStateUnavailable else { return false }
    if defaults.object(forKey: GalaxySSIEncryptedStateStore.stateKey) != nil,
       loadPersistedState() == nil { return false }
    let persisted = runtimePlaintextCleared ? loadPersistedState() : nil
    let persistedReadAt = runtimePlaintextCleared
      ? (persisted?.readAtByContact ?? [:]).merging(readAtByContact) { max($0, $1) }
      : readAtByContact
    guard let taskHistoryTransaction = try? agentTaskHistoryPersistence.prepare(records: agentTaskRecords) else {
      return false
    }
    let state = PersistedState(
      profile: profile,
      contacts: contacts,
      friendRequests: friendRequests,
      messagesByContact: [:],
      readAtByContact: persistedReadAt,
      pinnedContactIds: pinnedContactIds,
      serverLinks: serverLinks,
      voiceSettings: voiceSettings,
      languagePolicy: languagePolicy,
      displaySettings: displaySettings,
      agentSafetySettings: agentSafetySettings,
      agentPreferenceMode: agentPreferenceMode,
      agentTaskBudget: agentTaskBudget,
      proactiveTasks: proactiveTasks,
      proactiveRuns: proactiveRuns,
      globalProactiveMessages: globalProactiveMessages,
      globalAgentFeedback: globalAgentFeedback,
      agentConversations: [],
      activeAgentConversationId: activeAgentConversationId,
      agentKnowledgeItems: [],
      agentKnowledgeAccessAudit: agentKnowledgeAccessAudit,
      agentTaskRecords: taskHistoryTransaction.rootRecords,
      customDeviceConnectors: customDeviceConnectors.map(\.withoutAuthToken),
      homeAssistantSettings: homeAssistantSettings.withoutAccessToken,
      modelPlannerSettings: modelPlannerSettings,
      globalAgentSettings: globalAgentSettings
    )
    let saved = (try? JSONEncoder.galaxySSI.encode(state)).map {
      GalaxySSIEncryptedStateStore.write($0, defaults: defaults, secrets: secrets)
    } ?? false
    if saved {
      agentTaskHistoryPersistence.commit(taskHistoryTransaction)
    } else {
      agentTaskHistoryPersistence.rollback(taskHistoryTransaction)
    }
    if runtimePlaintextCleared, saved {
      wipeRuntimeMessageCache()
    }
    return saved
  }

  private func loadPersistedState() -> PersistedState? {
    guard var data = GalaxySSIEncryptedStateStore.load(defaults: defaults, secrets: secrets) else { return nil }
    defer { data.wipeSensitive() }
    return try? JSONDecoder.galaxySSI.decode(PersistedState.self, from: data)
  }

  private func runtimeMessageSnapshot(for contactId: String) -> [ChatMessage] {
    if let cached = messagesByContact[contactId], !cached.isEmpty {
      return cached
    }
    return chatHistoryDatabase.page(
      contactId: contactId,
      pageSize: GalaxySSIChatHistoryDatabase.maximumPageSize
    ).messages
  }

  private func wipeRuntimeMessageCache() {
    suppressMessageDatabaseSync = true
    defer { suppressMessageDatabaseSync = false }
    for contactId in Array(messagesByContact.keys) {
      guard var messages = messagesByContact[contactId] else { continue }
      for index in messages.indices {
        messages[index].content.removeAll(keepingCapacity: false)
        messages[index].richOutputJson.removeAll(keepingCapacity: false)
        messages[index].sourceConversationTitle.removeAll(keepingCapacity: false)
        for traceIndex in messages[index].deliveryTrace.indices {
          messages[index].deliveryTrace[traceIndex].detail.removeAll(keepingCapacity: false)
        }
      }
      messagesByContact[contactId] = messages
    }
    messagesByContact.removeAll(keepingCapacity: false)
    readAtByContact.removeAll(keepingCapacity: false)
  }

  private func synchronizeMessageCache(previous: [String: [ChatMessage]]) {
    guard !suppressMessageDatabaseSync else { return }
    let visibility = scheduledReplyVisibility()
    for (contactId, messages) in messagesByContact {
      let oldById = Dictionary(uniqueKeysWithValues: (previous[contactId] ?? []).map { ($0.id, $0) })
      for message in messages where oldById[message.id] != message {
        if chatHistoryDatabase.upsert(message), !visibility.hides(message) {
          let previous = oldById[message.id]
          agentReplyUnreadStore.record(message, previous: previous.flatMap { visibility.hides($0) ? nil : $0 })
        }
      }
    }
  }

  private static func makeProfile(secrets: GalaxySSISecretStore) throws -> GalaxySSIProfile {
    let publicData: Data
    let modernKey = secrets.string(account: ProfileSigningCurve.p384.account)
    let legacyKey = secrets.string(account: ProfileSigningCurve.p256.account)
    guard modernKey == nil || legacyKey == nil else {
      throw GalaxySSIError.invalidPayload("More than one saved signing identity; restore its matching profile backup.")
    }
    if let saved = modernKey {
      publicData = try ProfileSigningCurve.p384.publicBytes(privateKey: saved)
    } else if let saved = legacyKey {
      publicData = try ProfileSigningCurve.p256.publicBytes(privateKey: saved)
    } else {
      let key = P384.Signing.PrivateKey()
      try secrets.setString(key.rawRepresentation.base64EncodedString(), account: ProfileSigningCurve.p384.account)
      publicData = key.publicKey.rawRepresentation
    }
    let digest = Data(SHA256.hash(data: publicData))
    let signalId = "ios_\(digest.prefix(12).base64URLEncodedString())"
    return GalaxySSIProfile(
      galaxySSIId: signalId,
      name: GalaxySSIDeviceIdentityName.current(galaxySSIId: signalId),
      identityFingerprint: digest.hexString(),
      identityPublicKey: publicData.base64URLEncodedString()
    )
  }

  private static func defaultMessages() -> [String: [ChatMessage]] {
    [:]
  }

  private static func slug(_ value: String) -> String {
    let allowed = CharacterSet.alphanumerics
    let scalars = value.lowercased().unicodeScalars.map { scalar -> Character in
      allowed.contains(scalar) ? Character(scalar) : "-"
    }
    let collapsed = String(scalars)
      .split(separator: "-")
      .joined(separator: "-")
    return collapsed.isEmpty ? "custom" : collapsed
  }
}

extension JSONEncoder {
  static var galaxySSI: JSONEncoder {
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .iso8601
    return encoder
  }
}

private extension Array where Element == String {
  func ifEmpty(_ fallback: [String]) -> [String] {
    isEmpty ? fallback : self
  }
}

extension JSONDecoder {
  static var galaxySSI: JSONDecoder {
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .iso8601
    return decoder
  }
}
