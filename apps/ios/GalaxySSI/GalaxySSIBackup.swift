import CryptoKit
import Foundation
import Security
import SwiftUI
import UniformTypeIdentifiers

enum ProfileSigningCurve: String, CaseIterable {
  case p256 = "ios-p256-signing"
  case p384 = "ios-p384-signing"

  var account: String { self == .p256 ? "identity.p256.private" : "identity.p384.private" }

  static func forPublicKey(_ encoded: String) -> Self? {
    guard let raw = Data(base64URLEncoded: encoded) else { return nil }
    if (try? P256.Signing.PublicKey(rawRepresentation: raw)) != nil { return .p256 }
    if (try? P384.Signing.PublicKey(rawRepresentation: raw)) != nil { return .p384 }
    return nil
  }

  func publicBytes(privateKey: String) throws -> Data {
    guard let data = Data(base64Encoded: privateKey) else {
      throw GalaxySSIError.invalidPayload("Invalid profile signing key.")
    }
    switch self {
    case .p256: return try P256.Signing.PrivateKey(rawRepresentation: data).publicKey.rawRepresentation
    case .p384: return try P384.Signing.PrivateKey(rawRepresentation: data).publicKey.rawRepresentation
    }
  }
}

struct GalaxySSIBackupIdentity: Codable, Equatable {
  var kind: String
  var identityPrivateKey: String
  var identityPublicKey: String
  var identityFingerprint: String

  init(
    kind: String = "ios-p256-signing",
    identityPrivateKey: String,
    identityPublicKey: String,
    identityFingerprint: String
  ) {
    self.kind = kind
    self.identityPrivateKey = identityPrivateKey
    self.identityPublicKey = identityPublicKey
    self.identityFingerprint = identityFingerprint
  }

  enum CodingKeys: String, CodingKey {
    case kind
    case identityPrivateKey = "identity_private_key"
    case identityPublicKey = "identity_public_key"
    case identityFingerprint = "identity_fingerprint"
  }

  func validatedCurve(for profile: GalaxySSIProfile) throws -> ProfileSigningCurve {
    guard let curve = ProfileSigningCurve(rawValue: kind) else {
      throw GalaxySSIError.invalidPayload("Unsupported backup identity.")
    }
    let bytes = try curve.publicBytes(privateKey: identityPrivateKey)
    let digest = Data(SHA256.hash(data: bytes))
    guard bytes.base64URLEncodedString() == identityPublicKey, identityPublicKey == profile.identityPublicKey,
          digest.hexString() == identityFingerprint, identityFingerprint == profile.identityFingerprint,
          profile.galaxySSIId == "ios_\(digest.prefix(12).base64URLEncodedString())" else {
      throw GalaxySSIError.invalidPayload("Backup signing key does not match its profile.")
    }
    return curve
  }
}

struct GalaxySSIBackupPrivacyManifest: Codable, Equatable {
  var includesIdentity: Bool
  var includesContacts: Bool
  var includesMessages: Bool
  var includesServerLinks: Bool
  var includesVoiceSettings: Bool
  var includesDisplaySettings: Bool
  var includesAgentSafetySettings: Bool
  var includesAgentTaskBudget: Bool
  var includesAgentKnowledge: Bool
  var includesAgentTaskHistory: Bool
  var includesAutomationTasks: Bool
  var includesAgentConversations: Bool
  var includesGlobalAgentState: Bool
  var includesAgentTranscript: Bool
  var includesCustomDeviceConnectors: Bool
  var includesHomeAssistantSettings: Bool
  var includesModelPlannerSettings: Bool
  var includesGlobalAgentSettings: Bool
  var includesCloudAPISecrets: Bool

  init(
    includesIdentity: Bool,
    includesContacts: Bool,
    includesMessages: Bool,
    includesServerLinks: Bool,
    includesVoiceSettings: Bool,
    includesDisplaySettings: Bool = false,
    includesAgentSafetySettings: Bool = false,
    includesAgentTaskBudget: Bool = false,
    includesAgentKnowledge: Bool = false,
    includesAgentTaskHistory: Bool = false,
    includesAutomationTasks: Bool = false,
    includesAgentConversations: Bool = false,
    includesGlobalAgentState: Bool = false,
    includesAgentTranscript: Bool = false,
    includesCustomDeviceConnectors: Bool = false,
    includesHomeAssistantSettings: Bool = false,
    includesModelPlannerSettings: Bool = false,
    includesGlobalAgentSettings: Bool = false,
    includesCloudAPISecrets: Bool
  ) {
    self.includesIdentity = includesIdentity
    self.includesContacts = includesContacts
    self.includesMessages = includesMessages
    self.includesServerLinks = includesServerLinks
    self.includesVoiceSettings = includesVoiceSettings
    self.includesDisplaySettings = includesDisplaySettings
    self.includesAgentSafetySettings = includesAgentSafetySettings
    self.includesAgentTaskBudget = includesAgentTaskBudget
    self.includesAgentKnowledge = includesAgentKnowledge
    self.includesAgentTaskHistory = includesAgentTaskHistory
    self.includesAutomationTasks = includesAutomationTasks
    self.includesAgentConversations = includesAgentConversations
    self.includesGlobalAgentState = includesGlobalAgentState
    self.includesAgentTranscript = includesAgentTranscript
    self.includesCustomDeviceConnectors = includesCustomDeviceConnectors
    self.includesHomeAssistantSettings = includesHomeAssistantSettings
    self.includesModelPlannerSettings = includesModelPlannerSettings
    self.includesGlobalAgentSettings = includesGlobalAgentSettings
    self.includesCloudAPISecrets = includesCloudAPISecrets
  }

  static let empty = GalaxySSIBackupPrivacyManifest(
    includesIdentity: false,
    includesContacts: false,
    includesMessages: false,
    includesServerLinks: false,
    includesVoiceSettings: false,
    includesDisplaySettings: false,
    includesAgentSafetySettings: false,
    includesAgentTaskBudget: false,
    includesAgentKnowledge: false,
    includesAgentTaskHistory: false,
    includesAutomationTasks: false,
    includesAgentConversations: false,
    includesGlobalAgentState: false,
    includesAgentTranscript: false,
    includesCustomDeviceConnectors: false,
    includesHomeAssistantSettings: false,
    includesModelPlannerSettings: false,
    includesGlobalAgentSettings: false,
    includesCloudAPISecrets: false
  )

  enum CodingKeys: String, CodingKey {
    case includesIdentity = "includes_identity"
    case includesContacts = "includes_contacts"
    case includesMessages = "includes_messages"
    case includesServerLinks = "includes_server_links"
    case includesVoiceSettings = "includes_voice_settings"
    case includesDisplaySettings = "includes_display_settings"
    case includesAgentSafetySettings = "includes_agent_safety_settings"
    case includesAgentTaskBudget = "includes_agent_task_budget"
    case includesAgentKnowledge = "includes_agent_knowledge"
    case includesAgentTaskHistory = "includes_agent_task_history"
    case includesAutomationTasks = "includes_automation_tasks"
    case includesAgentConversations = "includes_agent_conversations"
    case includesGlobalAgentState = "includes_global_agent_state"
    case includesAgentTranscript = "includes_agent_transcript"
    case includesCustomDeviceConnectors = "includes_custom_device_connectors"
    case includesHomeAssistantSettings = "includes_home_assistant_settings"
    case includesModelPlannerSettings = "includes_model_planner_settings"
    case includesGlobalAgentSettings = "includes_global_agent_settings"
    case includesCloudAPISecrets = "includes_cloud_api_secrets"
  }

  init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    includesIdentity = try container.decodeIfPresent(Bool.self, forKey: .includesIdentity) ?? false
    includesContacts = try container.decodeIfPresent(Bool.self, forKey: .includesContacts) ?? false
    includesMessages = try container.decodeIfPresent(Bool.self, forKey: .includesMessages) ?? false
    includesServerLinks = try container.decodeIfPresent(Bool.self, forKey: .includesServerLinks) ?? false
    includesVoiceSettings = try container.decodeIfPresent(Bool.self, forKey: .includesVoiceSettings) ?? false
    includesDisplaySettings = try container.decodeIfPresent(Bool.self, forKey: .includesDisplaySettings) ?? false
    includesAgentSafetySettings = try container.decodeIfPresent(Bool.self, forKey: .includesAgentSafetySettings) ?? false
    includesAgentTaskBudget = try container.decodeIfPresent(Bool.self, forKey: .includesAgentTaskBudget) ?? false
    includesAgentKnowledge = try container.decodeIfPresent(Bool.self, forKey: .includesAgentKnowledge) ?? false
    includesAgentTaskHistory = try container.decodeIfPresent(Bool.self, forKey: .includesAgentTaskHistory) ?? false
    includesAutomationTasks = try container.decodeIfPresent(Bool.self, forKey: .includesAutomationTasks) ?? false
    includesAgentConversations = try container.decodeIfPresent(Bool.self, forKey: .includesAgentConversations) ?? false
    includesGlobalAgentState = try container.decodeIfPresent(Bool.self, forKey: .includesGlobalAgentState) ?? false
    includesAgentTranscript = try container.decodeIfPresent(Bool.self, forKey: .includesAgentTranscript) ?? false
    includesCustomDeviceConnectors = try container.decodeIfPresent(Bool.self, forKey: .includesCustomDeviceConnectors) ?? false
    includesHomeAssistantSettings = try container.decodeIfPresent(Bool.self, forKey: .includesHomeAssistantSettings) ?? false
    includesModelPlannerSettings = try container.decodeIfPresent(Bool.self, forKey: .includesModelPlannerSettings) ?? false
    includesGlobalAgentSettings = try container.decodeIfPresent(Bool.self, forKey: .includesGlobalAgentSettings) ?? false
    includesCloudAPISecrets = try container.decodeIfPresent(Bool.self, forKey: .includesCloudAPISecrets) ?? false
  }
}

struct GalaxySSIBackupAgentData: Codable, Equatable {
  var serverLinks: [ServerLink]
  var memory: [AgentMemoryItem]?
  var memoryDeletionIndex: [AgentMemoryDeletionTombstone]?
  var knowledge: [AgentKnowledgeItem]?
  var knowledgeAccessAudit: [AgentKnowledgeAccessAuditEntry]?
  var taskHistory: [AgentTaskRecord]?
  var transcript: [AgentTranscriptEntry]?
  var proactiveTasks: [AgentProactiveTask]?
  var proactiveRuns: [AgentProactiveRun]?
  var workflowExecutions: [AgentWorkflowExecutionRecord]?
  var workflowTriggers: [AgentWorkflowTrigger]?
  var globalProactiveMessages: [GlobalProactiveMessage]?
  var globalAgentFeedback: [GlobalAgentFeedback]?
  var globalAgentState: GalaxySSIGlobalAgentBackupData?
  var agentConversations: [AgentConversation]?
  var activeAgentConversationId: String
  var voiceSettings: VoiceSettings
  var languagePolicy: LanguagePolicySettings
  var displaySettings: AppDisplaySettings
  var agentSafetySettings: AgentSafetySettings
  var agentPreferenceMode: AgentPreferenceMode
  var cloudAPISecrets: [String: String]
  var taskBudget: AgentTaskBudget
  var customDeviceConnectors: [CustomDeviceConnector]
  var homeAssistantSettings: HomeAssistantSettings
  var modelPlannerSettings: AgentModelPlannerSettings
  var globalAgentSettings: GlobalAgentSettings

  static let empty = GalaxySSIBackupAgentData(
    serverLinks: [],
    memory: nil,
    memoryDeletionIndex: nil,
    knowledge: nil,
    knowledgeAccessAudit: nil,
    taskHistory: nil,
    transcript: nil,
    proactiveTasks: nil,
    proactiveRuns: nil,
    workflowExecutions: nil,
    workflowTriggers: nil,
    globalProactiveMessages: nil,
    globalAgentFeedback: nil,
    globalAgentState: nil,
    agentConversations: nil,
    activeAgentConversationId: "",
    voiceSettings: .default,
    languagePolicy: .default,
    displaySettings: .default,
    agentSafetySettings: .default,
    agentPreferenceMode: .cautious,
    cloudAPISecrets: [:],
    taskBudget: .default,
    customDeviceConnectors: [],
    homeAssistantSettings: .default,
    modelPlannerSettings: .default,
    globalAgentSettings: .default
  )

  init(
    serverLinks: [ServerLink],
    memory: [AgentMemoryItem]? = nil,
    memoryDeletionIndex: [AgentMemoryDeletionTombstone]? = nil,
    knowledge: [AgentKnowledgeItem]? = nil,
    knowledgeAccessAudit: [AgentKnowledgeAccessAuditEntry]? = nil,
    taskHistory: [AgentTaskRecord]? = nil,
    transcript: [AgentTranscriptEntry]? = nil,
    proactiveTasks: [AgentProactiveTask]? = nil,
    proactiveRuns: [AgentProactiveRun]? = nil,
    workflowExecutions: [AgentWorkflowExecutionRecord]? = nil,
    workflowTriggers: [AgentWorkflowTrigger]? = nil,
    globalProactiveMessages: [GlobalProactiveMessage]? = nil,
    globalAgentFeedback: [GlobalAgentFeedback]? = nil,
    globalAgentState: GalaxySSIGlobalAgentBackupData? = nil,
    agentConversations: [AgentConversation]? = nil,
    activeAgentConversationId: String = "",
    voiceSettings: VoiceSettings,
    languagePolicy: LanguagePolicySettings = .default,
    displaySettings: AppDisplaySettings = .default,
    agentSafetySettings: AgentSafetySettings = .default,
    agentPreferenceMode: AgentPreferenceMode = .cautious,
    cloudAPISecrets: [String: String],
    taskBudget: AgentTaskBudget = .default,
    customDeviceConnectors: [CustomDeviceConnector] = [],
    homeAssistantSettings: HomeAssistantSettings = .default,
    modelPlannerSettings: AgentModelPlannerSettings = .default,
    globalAgentSettings: GlobalAgentSettings = .default
  ) {
    self.serverLinks = serverLinks
    self.memory = memory.map { Array($0.suffix(AgentMemoryPolicy.maxItems)) }
    self.memoryDeletionIndex = memoryDeletionIndex.map {
      AgentMemoryCausalDeletionPolicy.merge(current: [], incoming: $0)
    }
    self.knowledge = knowledge
    self.knowledgeAccessAudit = knowledgeAccessAudit.map { Array($0.suffix(100)) }
    self.taskHistory = taskHistory.map { Array($0.suffix(200)) }
    self.transcript = transcript.map { Array($0.suffix(500)) }
    self.proactiveTasks = proactiveTasks.map { Array($0.suffix(200)) }
    self.proactiveRuns = proactiveRuns.map { Array($0.suffix(500)) }
    self.workflowExecutions = workflowExecutions.map { Array($0.suffix(500)) }
    self.workflowTriggers = workflowTriggers.map { Array($0.suffix(100)) }
    self.globalProactiveMessages = globalProactiveMessages.map { Array($0.suffix(500)) }
    self.globalAgentFeedback = globalAgentFeedback.map { Array($0.suffix(500)) }
    self.globalAgentState = globalAgentState
    self.agentConversations = agentConversations.map { Array($0.suffix(10_000)) }
    self.activeAgentConversationId = activeAgentConversationId
    self.voiceSettings = voiceSettings
    self.languagePolicy = languagePolicy
    self.displaySettings = displaySettings
    self.agentSafetySettings = agentSafetySettings
    self.agentPreferenceMode = agentPreferenceMode
    self.cloudAPISecrets = cloudAPISecrets
    self.taskBudget = taskBudget
    self.customDeviceConnectors = Array(customDeviceConnectors.suffix(CustomDeviceConnector.maximumConnectors))
    self.homeAssistantSettings = homeAssistantSettings
    self.modelPlannerSettings = modelPlannerSettings
    self.globalAgentSettings = globalAgentSettings
  }

  enum CodingKeys: String, CodingKey {
    case serverLinks = "server_links"
    case memory
    case memoryDeletionIndex = "memory_deletion_index"
    case knowledge
    case knowledgeAccessAudit = "knowledge_access_audit"
    case taskHistory = "task_history"
    case transcript
    case proactiveTasks = "proactive_tasks"
    case proactiveRuns = "proactive_runs"
    case workflowExecutions = "workflow_executions"
    case workflowTriggers = "workflow_triggers"
    case globalProactiveMessages = "global_proactive_messages"
    case globalAgentFeedback = "global_agent_feedback"
    case globalAgentState = "global_super_agent"
    case agentConversations = "agent_conversations"
    case activeAgentConversationId = "active_agent_conversation_id"
    case voiceSettings = "voice_settings"
    case languagePolicy = "language_policy"
    case displaySettings = "display_settings"
    case agentSafetySettings = "agent_safety_settings"
    case agentPreferenceMode = "agent_preference_mode"
    case cloudAPISecrets = "cloud_api_secrets"
    case taskBudget = "task_budget"
    case customDeviceConnectors = "custom_device_connectors"
    case homeAssistantSettings = "home_assistant"
    case modelPlannerSettings = "model_planner"
    case globalAgentSettings = "global_agent"
  }

  init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    serverLinks = try container.decodeIfPresent([ServerLink].self, forKey: .serverLinks) ?? []
    memory = try container.decodeIfPresent([AgentMemoryItem].self, forKey: .memory).map {
      Array($0.suffix(AgentMemoryPolicy.maxItems))
    }
    memoryDeletionIndex = try container.decodeIfPresent(
      [AgentMemoryDeletionTombstone].self,
      forKey: .memoryDeletionIndex
    ).map {
      AgentMemoryCausalDeletionPolicy.merge(current: [], incoming: $0)
    }
    knowledge = try container.decodeIfPresent([AgentKnowledgeItem].self, forKey: .knowledge)
    knowledgeAccessAudit = try container.decodeIfPresent(
      [AgentKnowledgeAccessAuditEntry].self,
      forKey: .knowledgeAccessAudit
    ).map {
      Array($0.suffix(100))
    }
    taskHistory = try container.decodeIfPresent([AgentTaskRecord].self, forKey: .taskHistory).map {
      Array($0.suffix(200))
    }
    transcript = try container.decodeIfPresent([AgentTranscriptEntry].self, forKey: .transcript).map {
      Array($0.suffix(500))
    }
    proactiveTasks = try container.decodeIfPresent([AgentProactiveTask].self, forKey: .proactiveTasks).map {
      Array($0.suffix(200))
    }
    proactiveRuns = try container.decodeIfPresent([AgentProactiveRun].self, forKey: .proactiveRuns).map {
      Array($0.suffix(500))
    }
    workflowExecutions = try container.decodeIfPresent(
      [AgentWorkflowExecutionRecord].self,
      forKey: .workflowExecutions
    ).map {
      Array($0.suffix(500))
    }
    workflowTriggers = try container.decodeIfPresent([AgentWorkflowTrigger].self, forKey: .workflowTriggers).map {
      Array($0.suffix(100))
    }
    globalProactiveMessages = try container.decodeIfPresent([GlobalProactiveMessage].self, forKey: .globalProactiveMessages).map {
      Array($0.suffix(500))
    }
    globalAgentFeedback = try container.decodeIfPresent([GlobalAgentFeedback].self, forKey: .globalAgentFeedback).map {
      Array($0.suffix(500))
    }
    globalAgentState = try container.decodeIfPresent(
      GalaxySSIGlobalAgentBackupData.self,
      forKey: .globalAgentState
    )
    agentConversations = try container.decodeIfPresent([AgentConversation].self, forKey: .agentConversations).map {
      Array($0.suffix(10_000))
    }
    activeAgentConversationId = try container.decodeIfPresent(String.self, forKey: .activeAgentConversationId) ?? ""
    voiceSettings = try container.decodeIfPresent(VoiceSettings.self, forKey: .voiceSettings) ?? .default
    languagePolicy = try container.decodeIfPresent(LanguagePolicySettings.self, forKey: .languagePolicy) ?? .default
    displaySettings = try container.decodeIfPresent(AppDisplaySettings.self, forKey: .displaySettings) ?? .default
    agentSafetySettings = try container.decodeIfPresent(AgentSafetySettings.self, forKey: .agentSafetySettings) ?? .default
    agentPreferenceMode = try container.decodeIfPresent(AgentPreferenceMode.self, forKey: .agentPreferenceMode) ?? .cautious
    cloudAPISecrets = try container.decodeIfPresent([String: String].self, forKey: .cloudAPISecrets) ?? [:]
    taskBudget = try container.decodeIfPresent(AgentTaskBudget.self, forKey: .taskBudget) ?? .default
    customDeviceConnectors = Array(
      (try container.decodeIfPresent([CustomDeviceConnector].self, forKey: .customDeviceConnectors) ?? [])
        .suffix(CustomDeviceConnector.maximumConnectors)
    )
    homeAssistantSettings = try container.decodeIfPresent(HomeAssistantSettings.self, forKey: .homeAssistantSettings) ?? .default
    modelPlannerSettings = try container.decodeIfPresent(AgentModelPlannerSettings.self, forKey: .modelPlannerSettings) ?? .default
    globalAgentSettings = try container.decodeIfPresent(GlobalAgentSettings.self, forKey: .globalAgentSettings) ?? .default
  }
}

struct GalaxySSIBackupPayload: Codable, Equatable {
  var platform: String
  var exportedAt: Int64
  var identity: GalaxySSIBackupIdentity?
  var profile: GalaxySSIProfile
  var includesContacts: Bool
  var includesMessages: Bool
  var includesAgentData: Bool
  var privacyManifest: GalaxySSIBackupPrivacyManifest
  var agentData: GalaxySSIBackupAgentData
  var contacts: [GalaxySSIContact]
  var friendRequests: [GalaxySSIFriendRequest]
  var messagesByContact: [String: [ChatMessage]]
  var readAtByContact: [String: Date]

  init(
    platform: String = "ios",
    exportedAt: Int64 = GalaxySSIBackupManager.currentTimestampMilliseconds(),
    identity: GalaxySSIBackupIdentity?,
    profile: GalaxySSIProfile,
    includesContacts: Bool,
    includesMessages: Bool,
    includesAgentData: Bool = true,
    privacyManifest: GalaxySSIBackupPrivacyManifest,
    agentData: GalaxySSIBackupAgentData,
    contacts: [GalaxySSIContact],
    friendRequests: [GalaxySSIFriendRequest] = [],
    messagesByContact: [String: [ChatMessage]],
    readAtByContact: [String: Date] = [:]
  ) {
    self.platform = platform
    self.exportedAt = exportedAt
    self.identity = identity
    self.profile = profile
    self.includesContacts = includesContacts
    self.includesMessages = includesMessages
    self.includesAgentData = includesAgentData
    self.privacyManifest = privacyManifest
    self.agentData = agentData
    self.contacts = contacts
    self.friendRequests = friendRequests
    self.messagesByContact = messagesByContact
    self.readAtByContact = readAtByContact
  }

  enum CodingKeys: String, CodingKey {
    case platform
    case exportedAt = "exported_at"
    case identity
    case profile
    case includesContacts = "includes_contacts"
    case includesMessages = "includes_messages"
    case includesAgentData = "includes_agent_data"
    case privacyManifest = "privacy_manifest"
    case agentData = "agent_data"
    case contacts
    case friendRequests = "friend_requests"
    case messagesByContact = "messages"
    case readAtByContact = "read_at_by_contact"
  }

  init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    platform = try container.decode(String.self, forKey: .platform)
    exportedAt = try container.decode(Int64.self, forKey: .exportedAt)
    identity = try container.decodeIfPresent(GalaxySSIBackupIdentity.self, forKey: .identity)
    profile = try container.decode(GalaxySSIProfile.self, forKey: .profile)
    includesContacts = try container.decode(Bool.self, forKey: .includesContacts)
    includesMessages = try container.decode(Bool.self, forKey: .includesMessages)
    includesAgentData = try container.decodeIfPresent(Bool.self, forKey: .includesAgentData) ?? true
    privacyManifest = try container.decode(GalaxySSIBackupPrivacyManifest.self, forKey: .privacyManifest)
    agentData = try container.decode(GalaxySSIBackupAgentData.self, forKey: .agentData)
    contacts = try container.decode([GalaxySSIContact].self, forKey: .contacts)
    friendRequests = try container.decodeIfPresent([GalaxySSIFriendRequest].self, forKey: .friendRequests) ?? []
    messagesByContact = try container.decode([String: [ChatMessage]].self, forKey: .messagesByContact)
    readAtByContact = try container.decodeIfPresent([String: Date].self, forKey: .readAtByContact) ?? [:]
  }
}

struct GalaxySSIBackupRoot: Codable, Equatable {
  var version: Int
  var type: String
  var kdf: String
  var iterations: Int
  var cipher: String
  var salt: String
  var iv: String
  var ciphertext: String
  var createdAt: Int64

  enum CodingKeys: String, CodingKey {
    case version
    case type
    case kdf
    case iterations
    case cipher
    case salt
    case iv
    case ciphertext
    case createdAt = "created_at"
  }
}

struct GalaxySSIStreamingBackupChunk: Codable, Equatable {
  var index: Int
  var plaintextByteCount: Int
  var nonce: String
  var ciphertext: String

  enum CodingKeys: String, CodingKey {
    case index
    case plaintextByteCount = "plaintext_byte_count"
    case nonce
    case ciphertext
  }
}

struct GalaxySSIStreamingKnowledgeRecord: Codable, Equatable {
  var index: Int
  var identitySHA256: String
  var plaintextByteCount: Int
  var nonce: String
  var ciphertext: String

  enum CodingKeys: String, CodingKey {
    case index
    case identitySHA256 = "identity_sha256"
    case plaintextByteCount = "plaintext_byte_count"
    case nonce
    case ciphertext
  }
}

struct GalaxySSIStreamingBackupRoot: Codable, Equatable {
  var version: Int
  var type: String
  var kdf: String
  var iterations: Int
  var cipher: String
  var salt: String
  var chunkByteCount: Int
  var plaintextByteCount: Int
  var chunks: [GalaxySSIStreamingBackupChunk]
  var payloadSHA256: String
  var knowledgeRowCount: Int? = nil
  var knowledgeRecords: [GalaxySSIStreamingKnowledgeRecord]? = nil
  var footer: String
  var createdAt: Int64

  enum CodingKeys: String, CodingKey {
    case version
    case type
    case kdf
    case iterations
    case cipher
    case salt
    case chunkByteCount = "chunk_byte_count"
    case plaintextByteCount = "plaintext_byte_count"
    case chunks
    case payloadSHA256 = "payload_sha256"
    case knowledgeRowCount = "knowledge_row_count"
    case knowledgeRecords = "knowledge_records"
    case footer
    case createdAt = "created_at"
  }
}

enum GalaxySSIBackupManager {
  static let legacyVersion = 1
  static let chunkedVersion = 2
  static let version = 3
  static let type = "galaxyssi_backup"
  static let kdf = "pbkdf2-hmac-sha256"
  static let cipher = "aes-256-gcm"
  static let legacyIterations = 180_000
  static let iterations = 600_000
  private static let supportedIterations = 1...iterations
  static let minimumPasswordLength = 8
  static let chunkByteCount = 64 * 1024

  private static let keyByteCount = 32
  private static let saltByteCount = 16
  private static let nonceByteCount = 12
  private static let gcmTagByteCount = 16

  @MainActor
  static func exportBackup(
    store: GalaxySSIStore,
    password: String,
    includeContacts: Bool = true,
    includeMessages: Bool = true,
    iterations: Int = GalaxySSIBackupManager.iterations
  ) throws -> Data {
    let payload = store.exportBackupPayload(
      includeContacts: includeContacts,
      includeMessages: includeMessages
    )
    return try encryptPayload(payload, password: password, iterations: iterations)
  }

  static func encryptPayload(
    _ payload: GalaxySSIBackupPayload,
    password: String,
    iterations: Int = GalaxySSIBackupManager.iterations
  ) throws -> Data {
    try encryptPayload(
      payload,
      password: password,
      iterations: iterations,
      archiveVersion: version
    )
  }

  static func encryptChunkedPayloadForCompatibility(
    _ payload: GalaxySSIBackupPayload,
    password: String,
    iterations: Int = GalaxySSIBackupManager.iterations
  ) throws -> Data {
    try encryptPayload(
      payload,
      password: password,
      iterations: iterations,
      archiveVersion: chunkedVersion
    )
  }

  private static func encryptPayload(
    _ payload: GalaxySSIBackupPayload,
    password: String,
    iterations: Int,
    archiveVersion: Int
  ) throws -> Data {
    try validatePassword(password)
    try validateIterations(iterations)
    var metadataPayload = payload
    let knowledge = archiveVersion == version ? (metadataPayload.agentData.knowledge ?? []) : []
    if archiveVersion == version { metadataPayload.agentData.knowledge = nil }
    let payloadData = try backupEncoder.encode(metadataPayload)
    let salt = try randomData(count: saltByteCount)
    let key = SymmetricKey(data: try pbkdf2SHA256(
      password: password,
      salt: salt,
      iterations: iterations,
      keyByteCount: keyByteCount
    ))
    let expectedChunkCount = expectedStreamingChunkCount(for: payloadData.count)
    var chunks: [GalaxySSIStreamingBackupChunk] = []
    chunks.reserveCapacity(expectedChunkCount)
    var footerInput = streamingHeaderAuthenticationData(
      archiveVersion: archiveVersion,
      iterations: iterations,
      salt: salt,
      plaintextByteCount: payloadData.count,
      chunkCount: expectedChunkCount,
      knowledgeRowCount: archiveVersion == version ? knowledge.count : nil
    )

    for index in 0..<expectedChunkCount {
      let lowerBound = index * chunkByteCount
      let upperBound = min(lowerBound + chunkByteCount, payloadData.count)
      let plaintext = payloadData.subdata(in: lowerBound..<upperBound)
      let nonceData = try randomData(count: nonceByteCount)
      let sealed = try AES.GCM.seal(
        plaintext,
        using: key,
        nonce: try AES.GCM.Nonce(data: nonceData),
        authenticating: chunkAuthenticationData(
          archiveVersion: archiveVersion,
          index: index,
          plaintextByteCount: plaintext.count,
          totalPlaintextByteCount: payloadData.count,
          chunkCount: expectedChunkCount
        )
      )
      var combined = sealed.ciphertext
      combined.append(sealed.tag)
      footerInput.append(nonceData)
      footerInput.append(combined)
      chunks.append(GalaxySSIStreamingBackupChunk(
        index: index,
        plaintextByteCount: plaintext.count,
        nonce: nonceData.base64EncodedString(),
        ciphertext: combined.base64EncodedString()
      ))
    }

    var knowledgeRecords: [GalaxySSIStreamingKnowledgeRecord] = []
    knowledgeRecords.reserveCapacity(knowledge.count)
    var identities = Set<String>()
    for (index, item) in knowledge.enumerated() {
      try validateKnowledgeRecord(item)
      let identity = Data(SHA256.hash(data: Data(item.id.utf8))).hexString()
      guard identities.insert(identity).inserted else {
        throw GalaxySSIError.invalidPayload("Knowledge backup contains duplicate identities.")
      }
      let plaintext = try backupEncoder.encode(item)
      let nonceData = try randomData(count: nonceByteCount)
      let sealed = try AES.GCM.seal(
        plaintext,
        using: key,
        nonce: try AES.GCM.Nonce(data: nonceData),
        authenticating: knowledgeAuthenticationData(
          index: index,
          identity: identity,
          plaintextByteCount: plaintext.count,
          rowCount: knowledge.count
        )
      )
      var combined = sealed.ciphertext
      combined.append(sealed.tag)
      footerInput.append(Data(identity.utf8))
      footerInput.append(nonceData)
      footerInput.append(combined)
      knowledgeRecords.append(GalaxySSIStreamingKnowledgeRecord(
        index: index,
        identitySHA256: identity,
        plaintextByteCount: plaintext.count,
        nonce: nonceData.base64EncodedString(),
        ciphertext: combined.base64EncodedString()
      ))
    }

    let footer = Data(HMAC<SHA256>.authenticationCode(for: footerInput, using: key))
    let root = GalaxySSIStreamingBackupRoot(
      version: archiveVersion,
      type: type,
      kdf: kdf,
      iterations: iterations,
      cipher: cipher,
      salt: salt.base64EncodedString(),
      chunkByteCount: chunkByteCount,
      plaintextByteCount: payloadData.count,
      chunks: chunks,
      payloadSHA256: Data(SHA256.hash(data: payloadData)).hexString(),
      knowledgeRowCount: archiveVersion == version ? knowledge.count : nil,
      knowledgeRecords: archiveVersion == version ? knowledgeRecords : nil,
      footer: footer.base64EncodedString(),
      createdAt: currentTimestampMilliseconds()
    )
    return try backupEncoder.encode(root)
  }

  static func importBackup(data: Data, password: String) throws -> GalaxySSIBackupPayload {
    try validatePassword(password)
    let envelope = try backupDecoder.decode(BackupEnvelopeVersion.self, from: data)
    let payloadData: Data
    var knowledge: [AgentKnowledgeItem]?
    switch envelope.version {
    case legacyVersion:
      payloadData = try decryptRoot(decodeRoot(from: data), password: password)
    case chunkedVersion, version:
      let archive = try decryptStreamingRoot(decodeStreamingRoot(from: data), password: password)
      payloadData = archive.payload
      knowledge = archive.knowledge
    default:
      throw GalaxySSIError.invalidPayload("Backup file format is not supported.")
    }
    var payload = try backupDecoder.decode(GalaxySSIBackupPayload.self, from: payloadData)
    if let knowledge { payload.agentData.knowledge = knowledge }
    return payload
  }

  static func decodeRoot(from data: Data) throws -> GalaxySSIBackupRoot {
    try backupDecoder.decode(GalaxySSIBackupRoot.self, from: data)
  }

  static func decodeStreamingRoot(from data: Data) throws -> GalaxySSIStreamingBackupRoot {
    try backupDecoder.decode(GalaxySSIStreamingBackupRoot.self, from: data)
  }

  static func encryptLegacyPayload(
    _ payload: GalaxySSIBackupPayload,
    password: String,
    iterations: Int = GalaxySSIBackupManager.legacyIterations
  ) throws -> Data {
    try validatePassword(password)
    try validateIterations(iterations)
    let payloadData = try backupEncoder.encode(payload)
    let salt = try randomData(count: saltByteCount)
    let iv = try randomData(count: nonceByteCount)
    let key = SymmetricKey(data: try pbkdf2SHA256(
      password: password,
      salt: salt,
      iterations: iterations,
      keyByteCount: keyByteCount
    ))
    let sealed = try AES.GCM.seal(payloadData, using: key, nonce: try AES.GCM.Nonce(data: iv))
    var combined = sealed.ciphertext
    combined.append(sealed.tag)
    return try backupEncoder.encode(GalaxySSIBackupRoot(
      version: legacyVersion,
      type: type,
      kdf: kdf,
      iterations: iterations,
      cipher: cipher,
      salt: salt.base64EncodedString(),
      iv: iv.base64EncodedString(),
      ciphertext: combined.base64EncodedString(),
      createdAt: currentTimestampMilliseconds()
    ))
  }

  static func pbkdf2SHA256(
    password: String,
    salt: Data,
    iterations: Int,
    keyByteCount: Int
  ) throws -> Data {
    try validateIterations(iterations)
    guard keyByteCount > 0 else {
      throw GalaxySSIError.invalidPayload("Backup KDF parameters are invalid.")
    }
    let passwordKey = SymmetricKey(data: Data(password.utf8))
    var derived = Data()
    var blockIndex: UInt32 = 1

    while derived.count < keyByteCount {
      var blockSalt = salt
      blockSalt.append(contentsOf: [
        UInt8((blockIndex >> 24) & 0xff),
        UInt8((blockIndex >> 16) & 0xff),
        UInt8((blockIndex >> 8) & 0xff),
        UInt8(blockIndex & 0xff)
      ])

      var previous = Data(HMAC<SHA256>.authenticationCode(for: blockSalt, using: passwordKey))
      var block = [UInt8](previous)
      if iterations > 1 {
        for _ in 1..<iterations {
          previous = Data(HMAC<SHA256>.authenticationCode(for: previous, using: passwordKey))
          let previousBytes = [UInt8](previous)
          for offset in block.indices {
            block[offset] ^= previousBytes[offset]
          }
        }
      }
      derived.append(contentsOf: block)
      blockIndex += 1
    }
    return Data(derived.prefix(keyByteCount))
  }

  static func currentTimestampMilliseconds() -> Int64 {
    Int64(Date().timeIntervalSince1970 * 1000)
  }

  static func defaultFilename() -> String {
    "galaxyssi_backup_\(currentTimestampMilliseconds()).hcbak"
  }

  private static func decryptRoot(_ root: GalaxySSIBackupRoot, password: String) throws -> Data {
    guard root.version == legacyVersion,
          root.type == type,
          root.kdf == kdf,
          root.cipher == cipher else {
      throw GalaxySSIError.invalidPayload("Backup file format is not supported.")
    }
    try validateIterations(root.iterations)
    guard let salt = Data(base64Encoded: root.salt),
          let iv = Data(base64Encoded: root.iv),
          let combined = Data(base64Encoded: root.ciphertext),
          salt.count == saltByteCount,
          iv.count == nonceByteCount,
          combined.count > gcmTagByteCount else {
      throw GalaxySSIError.invalidPayload("Backup envelope is malformed.")
    }
    let key = SymmetricKey(data: try pbkdf2SHA256(
      password: password,
      salt: salt,
      iterations: root.iterations,
      keyByteCount: keyByteCount
    ))
    let ciphertext = combined.prefix(combined.count - gcmTagByteCount)
    let tag = combined.suffix(gcmTagByteCount)
    do {
      let sealed = try AES.GCM.SealedBox(
        nonce: try AES.GCM.Nonce(data: iv),
        ciphertext: Data(ciphertext),
        tag: Data(tag)
      )
      return try AES.GCM.open(sealed, using: key)
    } catch {
      throw GalaxySSIError.invalidPayload("Backup password is incorrect or the file is damaged.")
    }
  }

  private static func decryptStreamingRoot(
    _ root: GalaxySSIStreamingBackupRoot,
    password: String
  ) throws -> (payload: Data, knowledge: [AgentKnowledgeItem]?) {
    try validateIterations(root.iterations)
    guard [chunkedVersion, version].contains(root.version),
          root.type == type,
          root.kdf == kdf,
          root.cipher == cipher,
          root.chunkByteCount == chunkByteCount,
          root.plaintextByteCount >= 0,
          let salt = Data(base64Encoded: root.salt),
          salt.count == saltByteCount,
          let expectedFooter = Data(base64Encoded: root.footer),
          expectedFooter.count == SHA256.byteCount else {
      throw GalaxySSIError.invalidPayload("Backup envelope is malformed.")
    }
    let expectedChunkCount = expectedStreamingChunkCount(for: root.plaintextByteCount)
    guard root.chunks.count == expectedChunkCount else {
      throw GalaxySSIError.invalidPayload("Backup archive is incomplete.")
    }
    var footerInput = streamingHeaderAuthenticationData(
      archiveVersion: root.version,
      iterations: root.iterations,
      salt: salt,
      plaintextByteCount: root.plaintextByteCount,
      chunkCount: expectedChunkCount,
      knowledgeRowCount: root.version == version ? root.knowledgeRowCount : nil
    )
    var decodedChunks: [(nonce: Data, combined: Data, plaintextByteCount: Int)] = []
    decodedChunks.reserveCapacity(expectedChunkCount)
    var totalByteCount = 0

    for (expectedIndex, chunk) in root.chunks.enumerated() {
      guard chunk.index == expectedIndex,
            chunk.plaintextByteCount >= 0,
            chunk.plaintextByteCount <= chunkByteCount,
            chunk.plaintextByteCount <= root.plaintextByteCount - totalByteCount,
            let nonce = Data(base64Encoded: chunk.nonce),
            nonce.count == nonceByteCount,
            let combined = Data(base64Encoded: chunk.ciphertext),
            matchesSealedLength(combined.count, plaintext: chunk.plaintextByteCount) else {
        throw GalaxySSIError.invalidPayload("Backup archive contains an invalid chunk.")
      }
      totalByteCount += chunk.plaintextByteCount
      footerInput.append(nonce)
      footerInput.append(combined)
      decodedChunks.append((nonce, combined, chunk.plaintextByteCount))
    }
    let knowledgeRecords = root.knowledgeRecords ?? []
    let knowledgeRowCount = root.knowledgeRowCount ?? 0
    if root.version == version {
      guard knowledgeRowCount >= 0, knowledgeRecords.count == knowledgeRowCount else {
        throw GalaxySSIError.invalidPayload("Backup archive knowledge section is incomplete.")
      }
      for (index, record) in knowledgeRecords.enumerated() {
        guard record.index == index,
              record.identitySHA256.count == 64,
              record.plaintextByteCount > 0,
              let nonce = Data(base64Encoded: record.nonce), nonce.count == nonceByteCount,
              let combined = Data(base64Encoded: record.ciphertext),
              matchesSealedLength(combined.count, plaintext: record.plaintextByteCount) else {
          throw GalaxySSIError.invalidPayload("Backup archive contains an invalid knowledge record.")
        }
        footerInput.append(Data(record.identitySHA256.utf8))
        footerInput.append(nonce)
        footerInput.append(combined)
      }
    } else if root.knowledgeRowCount != nil || root.knowledgeRecords != nil {
      throw GalaxySSIError.invalidPayload("Backup archive contains unsupported knowledge records.")
    }
    guard totalByteCount == root.plaintextByteCount else {
      throw GalaxySSIError.invalidPayload("Backup archive byte count does not match its footer.")
    }
    // Derive the key only after all unauthenticated lengths and record counts agree.
    let key = SymmetricKey(data: try pbkdf2SHA256(
      password: password,
      salt: salt,
      iterations: root.iterations,
      keyByteCount: keyByteCount
    ))
    let actualFooter = Data(HMAC<SHA256>.authenticationCode(for: footerInput, using: key))
    guard actualFooter.constantTimeEquals(expectedFooter) else {
      throw GalaxySSIError.invalidPayload("Backup password is incorrect or the file is damaged.")
    }

    var plaintext = Data()
    plaintext.reserveCapacity(root.plaintextByteCount)
    do {
      for (index, chunk) in decodedChunks.enumerated() {
        let ciphertext = chunk.combined.prefix(chunk.combined.count - gcmTagByteCount)
        let tag = chunk.combined.suffix(gcmTagByteCount)
        let sealed = try AES.GCM.SealedBox(
          nonce: try AES.GCM.Nonce(data: chunk.nonce),
          ciphertext: Data(ciphertext),
          tag: Data(tag)
        )
        plaintext.append(try AES.GCM.open(
          sealed,
          using: key,
          authenticating: chunkAuthenticationData(
            archiveVersion: root.version,
            index: index,
            plaintextByteCount: chunk.plaintextByteCount,
            totalPlaintextByteCount: root.plaintextByteCount,
            chunkCount: expectedChunkCount
          )
        ))
      }
    } catch {
      throw GalaxySSIError.invalidPayload("Backup password is incorrect or the file is damaged.")
    }
    guard plaintext.count == root.plaintextByteCount,
          Data(SHA256.hash(data: plaintext)).hexString() == root.payloadSHA256.lowercased() else {
      throw GalaxySSIError.invalidPayload("Backup archive payload digest does not match.")
    }
    guard root.version == version else { return (plaintext, nil) }
    var knowledge: [AgentKnowledgeItem] = []
    knowledge.reserveCapacity(knowledgeRowCount)
    var identities = Set<String>()
    do {
      for record in knowledgeRecords {
        let nonce = Data(base64Encoded: record.nonce)!
        let combined = Data(base64Encoded: record.ciphertext)!
        let sealed = try AES.GCM.SealedBox(
          nonce: try AES.GCM.Nonce(data: nonce),
          ciphertext: Data(combined.prefix(combined.count - gcmTagByteCount)),
          tag: Data(combined.suffix(gcmTagByteCount))
        )
        let data = try AES.GCM.open(
          sealed,
          using: key,
          authenticating: knowledgeAuthenticationData(
            index: record.index,
            identity: record.identitySHA256,
            plaintextByteCount: record.plaintextByteCount,
            rowCount: knowledgeRowCount
          )
        )
        let item = try decodeKnowledgeRecord(data)
        let identity = Data(SHA256.hash(data: Data(item.id.utf8))).hexString()
        guard identity == record.identitySHA256.lowercased(), identities.insert(identity).inserted else {
          throw GalaxySSIError.invalidPayload("Knowledge backup identity validation failed.")
        }
        knowledge.append(item)
      }
    } catch let error as GalaxySSIError {
      throw error
    } catch {
      throw GalaxySSIError.invalidPayload("Backup password is incorrect or the file is damaged.")
    }
    return (plaintext, knowledge)
  }

  private static func streamingHeaderAuthenticationData(
    archiveVersion: Int,
    iterations: Int,
    salt: Data,
    plaintextByteCount: Int,
    chunkCount: Int,
    knowledgeRowCount: Int? = nil
  ) -> Data {
    var value = "\(type)|\(archiveVersion)|\(kdf)|\(cipher)|\(iterations)|\(salt.base64EncodedString())|\(chunkByteCount)|\(plaintextByteCount)|\(chunkCount)"
    if archiveVersion == version { value += "|\(knowledgeRowCount ?? -1)" }
    return Data(value.utf8)
  }

  private static func chunkAuthenticationData(
    archiveVersion: Int,
    index: Int,
    plaintextByteCount: Int,
    totalPlaintextByteCount: Int,
    chunkCount: Int
  ) -> Data {
    Data("\(type)|\(archiveVersion)|\(index)|\(plaintextByteCount)|\(totalPlaintextByteCount)|\(chunkCount)".utf8)
  }

  private static func knowledgeAuthenticationData(
    index: Int,
    identity: String,
    plaintextByteCount: Int,
    rowCount: Int
  ) -> Data {
    Data("\(type)|\(version)|knowledge|\(index)|\(identity)|\(plaintextByteCount)|\(rowCount)".utf8)
  }

  private static func validateKnowledgeRecord(_ item: AgentKnowledgeItem) throws {
    guard !item.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          !item.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          !item.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          item.chunkIndex >= 0,
          item.chunkCount > 0,
          item.chunkIndex < item.chunkCount,
          item.allowedAgentIds.count <= 128 else {
      throw GalaxySSIError.invalidPayload("Knowledge backup contains an invalid record.")
    }
  }

  private static func decodeKnowledgeRecord(_ data: Data) throws -> AgentKnowledgeItem {
    guard let object = try JSONSerialization.jsonObject(with: data) as? [String: Any],
          let id = object["id"] as? String, !id.isEmpty,
          let kind = object["kind"] as? String, AgentKnowledgeKind.allCases.map(\.rawValue).contains(kind),
          let cloud = object["cloud_access"] as? String,
          AgentKnowledgeCloudAccess.allCases.map(\.rawValue).contains(cloud),
          let agent = object["agent_access"] as? String,
          AgentKnowledgeAgentAccess.allCases.map(\.rawValue).contains(agent),
          object["chunk_index"] is NSNumber,
          object["chunk_count"] is NSNumber,
          object["updated_at_millis"] is NSNumber else {
      throw GalaxySSIError.invalidPayload("Knowledge backup contains an unsupported policy or record.")
    }
    let item = try backupDecoder.decode(AgentKnowledgeItem.self, from: data)
    try validateKnowledgeRecord(item)
    guard item.id == id, item.kind.rawValue == kind,
          item.cloudAccess.rawValue == cloud, item.agentAccess.rawValue == agent else {
      throw GalaxySSIError.invalidPayload("Knowledge backup record was normalized during validation.")
    }
    return item
  }

  private static func expectedStreamingChunkCount(for plaintextByteCount: Int) -> Int {
    guard plaintextByteCount > 0 else { return 1 }
    return (plaintextByteCount / chunkByteCount) + (plaintextByteCount % chunkByteCount == 0 ? 0 : 1)
  }

  static func matchesSealedLength(_ measured: Int, plaintext declared: Int) -> Bool {
    measured >= gcmTagByteCount && measured - gcmTagByteCount == declared
  }

  private static func validateIterations(_ count: Int) throws {
    guard supportedIterations.contains(count) else {
      throw GalaxySSIError.invalidPayload("Unsupported backup KDF iteration count.")
    }
  }

  private static func validatePassword(_ password: String) throws {
    guard password.count >= minimumPasswordLength else {
      throw GalaxySSIError.invalidPayload("Backup password must be at least 8 characters.")
    }
  }

  private static func randomData(count: Int) throws -> Data {
    var bytes = [UInt8](repeating: 0, count: count)
    let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
    guard status == errSecSuccess else {
      throw GalaxySSIError.invalidPayload("Unable to create secure backup randomness.")
    }
    return Data(bytes)
  }

  private static var backupEncoder: JSONEncoder {
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .iso8601
    encoder.outputFormatting = [.sortedKeys]
    return encoder
  }

  private static var backupDecoder: JSONDecoder {
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .iso8601
    return decoder
  }
}

private struct BackupEnvelopeVersion: Decodable {
  var version: Int
}

private extension Data {
  func constantTimeEquals(_ other: Data) -> Bool {
    guard count == other.count else { return false }
    return zip(self, other).reduce(UInt8(0)) { partial, pair in
      partial | (pair.0 ^ pair.1)
    } == 0
  }
}

struct GalaxySSIBackupDocument: FileDocument {
  static var readableContentTypes: [UTType] { [.data] }
  static var writableContentTypes: [UTType] { [.data] }

  var data: Data

  init(data: Data = Data()) {
    self.data = data
  }

  init(configuration: ReadConfiguration) throws {
    data = configuration.file.regularFileContents ?? Data()
  }

  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
    FileWrapper(regularFileWithContents: data)
  }
}
