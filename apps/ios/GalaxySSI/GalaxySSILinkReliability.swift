import CryptoKit
import Foundation

struct LinkCapabilitySnapshot: Codable, Equatable {
  let binding: String
  let revision: Int64

  init?(payload: [String: Any], binding: String) {
    guard MqttRouteProtocol.hex(binding, count: 64), payload.string("type") == "artifact_blob_capability",
          let revision = try? MqttRouteProtocol.integer(payload, "revision"), revision > 0 else { return nil }
    self.binding = binding
    self.revision = revision
  }
}

struct LinkAttachmentDeclarationKey: Hashable {
  let topic: String
  let contactId: String
  let sourceMessageId: String
  let transferId: String
  let declaration: String

  var isValid: Bool {
    !topic.isBlank && !contactId.isBlank && !sourceMessageId.isBlank && !declaration.isBlank &&
      PendingLinkMessage.normalizedTransferIds([transferId]).first == transferId
  }
}

struct PendingLinkMessage: Codable, Equatable, Identifiable {
  static let heldUnclassified = "held_unclassified"
  static let heldFile = "held_file"
  var isHeld: Bool { status == Self.heldUnclassified || status == Self.heldFile }
  var id: String { messageId }
  var messageId: String
  var topic: String
  var wirePayload: String
  var wirePayloadFile: String?
  var deferredTaskPayload: String?
  var status: String
  var attempts: Int
  var nextAttemptAt: Date
  var createdAt: Date
  var updatedAt: Date
  var requiresValidatedNetwork: Bool
  var blockedByAttachmentTransferIds: [String]
  var attachmentTransferId: String
  var clientSourceMessageId: String
  var contactId: String
  var backgroundLearning: Bool?
  var learningScope: AgentLearningOutboxScope?
  var retryClassified: Bool?
  var attachmentDeclaration: String?
  var capabilitySnapshot: LinkCapabilitySnapshot? = nil
  var fileReadScope: String? = nil
  var pinnedDesktopRunID: String? = nil

  var replaceableCapability: LinkCapabilitySnapshot? {
    guard status == "queued", attempts == 0, clientSourceMessageId.isEmpty,
          attachmentTransferId.isEmpty, blockedByAttachmentTransferIds.isEmpty,
          attachmentDeclaration == nil, deferredTaskPayload == nil, backgroundLearning != true,
          let snapshot = capabilitySnapshot, snapshot.revision > 0, MqttRouteProtocol.hex(snapshot.binding, count: 64)
    else { return nil }
    return snapshot
  }

  var pendingAttachmentDeclaration: LinkAttachmentDeclarationKey? {
    guard ["queued", "publishing", "published"].contains(status), deferredTaskPayload == nil,
          blockedByAttachmentTransferIds.isEmpty, let attachmentDeclaration else { return nil }
    let key = LinkAttachmentDeclarationKey(topic: topic, contactId: contactId,
      sourceMessageId: clientSourceMessageId, transferId: attachmentTransferId, declaration: attachmentDeclaration)
    return key.isValid ? key : nil
  }

  init(
    messageId: String,
    topic: String,
    wirePayload: String,
    wirePayloadFile: String? = nil,
    status: String,
    attempts: Int,
    nextAttemptAt: Date,
    createdAt: Date,
    updatedAt: Date,
    requiresValidatedNetwork: Bool = false,
    blockedByAttachmentTransferIds: [String] = [],
    attachmentTransferId: String = "",
    clientSourceMessageId: String = "",
    contactId: String = "",
    backgroundLearning: Bool = false,
    attachmentDeclaration: String? = nil,
    fileReadScope: String? = nil,
    learningScope: AgentLearningOutboxScope? = nil,
    pinnedDesktopRunID: String? = nil
  ) {
    self.messageId = messageId
    self.topic = topic
    self.wirePayload = wirePayload
    self.wirePayloadFile = wirePayloadFile
    self.status = status
    self.attempts = attempts
    self.nextAttemptAt = nextAttemptAt
    self.createdAt = createdAt
    self.updatedAt = updatedAt
    self.requiresValidatedNetwork = requiresValidatedNetwork
    self.blockedByAttachmentTransferIds = Self.normalizedTransferIds(blockedByAttachmentTransferIds)
    self.attachmentTransferId = Self.normalizedTransferIds([attachmentTransferId]).first ?? ""
    self.clientSourceMessageId = clientSourceMessageId
    self.contactId = contactId
    self.backgroundLearning = backgroundLearning
    self.learningScope = learningScope
    self.retryClassified = true
    self.attachmentDeclaration = attachmentDeclaration
    self.fileReadScope = fileReadScope
    self.pinnedDesktopRunID = pinnedDesktopRunID
  }

  enum CodingKeys: String, CodingKey {
    case messageId
    case topic
    case wirePayload
    case wirePayloadFile = "wire_payload_file"
    case deferredTaskPayload = "deferred_task_payload"
    case status
    case attempts
    case nextAttemptAt
    case createdAt
    case updatedAt
    case requiresValidatedNetwork = "requires_validated_network"
    case blockedByAttachmentTransferIds = "blocked_by_attachment_transfers"
    case attachmentTransferId = "attachment_transfer_id"
    case clientSourceMessageId = "client_source_message_id"
    case contactId = "contact_id"
    case backgroundLearning = "background_learning"
    case learningScope = "learning_scope"
    case retryClassified = "retry_classified"
    case attachmentDeclaration = "attachment_declaration"
    case capabilitySnapshot = "capability_snapshot"
    case fileReadScope = "file_read_scope"
    case pinnedDesktopRunID = "pinned_desktop_run_id"
  }

  init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    capabilitySnapshot = try container.decodeIfPresent(LinkCapabilitySnapshot.self, forKey: .capabilitySnapshot)
    fileReadScope = try container.decodeIfPresent(String.self, forKey: .fileReadScope)
    pinnedDesktopRunID = try container.decodeIfPresent(String.self, forKey: .pinnedDesktopRunID)
    messageId = try container.decode(String.self, forKey: .messageId)
    topic = try container.decode(String.self, forKey: .topic)
    wirePayload = try container.decodeIfPresent(String.self, forKey: .wirePayload) ?? ""
    wirePayloadFile = try container.decodeIfPresent(String.self, forKey: .wirePayloadFile)
    deferredTaskPayload = try container.decodeIfPresent(String.self, forKey: .deferredTaskPayload)
    status = try container.decode(String.self, forKey: .status)
    attempts = try container.decode(Int.self, forKey: .attempts)
    nextAttemptAt = try container.decode(Date.self, forKey: .nextAttemptAt)
    createdAt = try container.decode(Date.self, forKey: .createdAt)
    updatedAt = try container.decode(Date.self, forKey: .updatedAt)
    requiresValidatedNetwork = try container.decodeIfPresent(
      Bool.self,
      forKey: .requiresValidatedNetwork
    ) ?? false
    blockedByAttachmentTransferIds = Self.normalizedTransferIds(
      try container.decodeIfPresent([String].self, forKey: .blockedByAttachmentTransferIds) ?? []
    )
    attachmentTransferId = Self.normalizedTransferIds([
      try container.decodeIfPresent(String.self, forKey: .attachmentTransferId) ?? ""
    ]).first ?? ""
    clientSourceMessageId = try container.decodeIfPresent(String.self, forKey: .clientSourceMessageId) ?? ""
    contactId = try container.decodeIfPresent(String.self, forKey: .contactId) ?? ""
    backgroundLearning = try container.decodeIfPresent(Bool.self, forKey: .backgroundLearning)
    learningScope = try container.decodeIfPresent(AgentLearningOutboxScope.self, forKey: .learningScope)
    retryClassified = try container.decodeIfPresent(Bool.self, forKey: .retryClassified)
    attachmentDeclaration = try container.decodeIfPresent(String.self, forKey: .attachmentDeclaration)
  }

  static func normalizedTransferIds(_ transferIds: [String]) -> [String] {
    var seen = Set<String>()
    return transferIds.compactMap { transferId in
      let clean = transferId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
      guard clean.range(of: transferIdPattern, options: .regularExpression) != nil,
            seen.insert(clean).inserted else {
        return nil
      }
      return clean
    }
  }

  private static let transferIdPattern = #"^[a-f0-9]{64}$"#
}

struct LinkDeliveryEnqueueRequest: Equatable {
  var messageId: String
  var topic: String
  var wirePayload: String
  var requiresValidatedNetwork: Bool
  var blockedByAttachmentTransferIds: [String]
  var clientSourceMessageId: String
  var contactId: String
  var recoverableEnvelope: String = ""
  var attachmentTransferId: String = ""
  var backgroundLearning = false
  var learningScope: AgentLearningOutboxScope? = nil
  var attachmentDeclaration: String? = nil
  var fileReadScope: String? = nil
  var pinnedDesktopRunID: String? = nil
}

struct PendingIncomingLinkMessage: Codable, Equatable, Identifiable {
  var id: String { messageId }
  var messageId: String
  var payload: String
  var createdAt: Date
}

struct KnownLinkCiphertext: Codable, Equatable {
  var messageId: String
  var receiptRequired: Bool
  var createdAt: Date
  var contactReminder: Bool? = nil
  var authenticationRef: String? = nil
  var storedWireHash: String? = nil
}

enum IncomingStageResult: Equatable {
  case staged
  case pending
  case completed
  case invalid
}

struct ExhaustedLinkMessage: Equatable, Identifiable {
  var id: String { messageId }
  var messageId: String
  var clientSourceMessageId: String
  var contactId: String
  var attempts: Int
  var attachmentTransferId: String = ""
}

struct ExhaustedPeerDelivery: Codable, Equatable {
  let messageId: String
  let sourceId: UUID
  let contactId: String
  let topic: String
  let binding: String
  let attempts: Int
  let recordedAt: Date
}

struct PermanentlyRejectedLinkMessage: Equatable, Identifiable {
  var id: String { messageId }
  var messageId: String
  var clientSourceMessageId: String
  var contactId: String
  var reason: String
}

struct AttachmentDependencyRelease: Equatable {
  var matchedMessages: Int
  var releasedMessages: Int
}

final class GalaxySSILinkRecoveryEnvelopeStore {
  private let defaults: UserDefaults
  private let secrets: GalaxySSISecretStore
  private let storageKey: String
  private var values: [String: String]

  init(
    defaults: UserDefaults,
    secrets: GalaxySSISecretStore,
    storageKey: String = "galaxyssi-ios-link-peer-recovery-v1"
  ) {
    self.defaults = defaults
    self.secrets = secrets
    self.storageKey = storageKey
    if let data = GalaxySSIEncryptedUserDefaultsStore.load(
      defaults: defaults,
      key: storageKey,
      secrets: secrets
    ), let decoded = try? JSONDecoder().decode([String: String].self, from: data) {
      values = decoded
    } else {
      values = [:]
    }
  }

  func value(messageId: String) -> String {
    values[messageId] ?? ""
  }

  func set(_ value: String, messageId: String) {
    guard !messageId.isEmpty, !value.isEmpty else { return }
    values[messageId] = value
    persist()
  }

  func remove(messageId: String) {
    guard values.removeValue(forKey: messageId) != nil else { return }
    persist()
  }

  func clear() {
    values.removeAll()
    GalaxySSIEncryptedUserDefaultsStore.destroy(
      defaults: defaults,
      key: storageKey,
      secrets: secrets
    )
  }

  private func persist() {
    guard !values.isEmpty else {
      GalaxySSIEncryptedUserDefaultsStore.destroy(
        defaults: defaults,
        key: storageKey,
        secrets: secrets
      )
      return
    }
    guard let data = try? JSONEncoder().encode(values) else { return }
    _ = GalaxySSIEncryptedUserDefaultsStore.write(
      data,
      defaults: defaults,
      key: storageKey,
      secrets: secrets
    )
  }
}

protocol GalaxySSILinkDeliveryPersisting {
  func loadLinkDeliveryState() throws -> Data?
  func writeLinkDeliveryState(_ data: Data) -> Bool
}

@MainActor
final class GalaxySSILinkDeliveryStore {
  private struct PersistedState: Codable {
    var transportEpoch: String
    var outbox: [PendingLinkMessage]
    var completedInboxIds: [String]
    var pendingIncoming: [String: PendingIncomingLinkMessage]
    var ciphertextBindings: [String: KnownLinkCiphertext]
    var exhaustedPeers: [ExhaustedPeerDelivery]?
  }

  private let defaults: UserDefaults
  private let journal: GalaxySSILinkDeliveryPersisting?
  private var journalHealthy = true
  private let payloadStore: GalaxySSILinkOutboxPayloadStore
  private let recoveryStore: GalaxySSILinkRecoveryEnvelopeStore
  private let storageKey = "galaxyssi-ios-link-delivery-v1"
  private let maximumInboxIds = 4096
  private let maximumPendingIncoming = 256
  private let maximumCiphertextBindings = 4096
  private let maximumPendingAge: TimeInterval = 7 * 24 * 60 * 60
  private static let maximumRecoverableEnvelopeBytes = 64 * 1024

  private var state: PersistedState

  init(
    defaults: UserDefaults = .standard,
    payloadStore: GalaxySSILinkOutboxPayloadStore = GalaxySSILinkOutboxPayloadStore(),
    secrets: GalaxySSISecretStore = KeychainSecretStore.shared,
    journal: GalaxySSILinkDeliveryPersisting? = nil
  ) {
    self.defaults = defaults
    self.journal = journal
    self.payloadStore = payloadStore
    recoveryStore = GalaxySSILinkRecoveryEnvelopeStore(defaults: defaults, secrets: secrets)
    state = PersistedState(
        transportEpoch: "",
        outbox: [],
        completedInboxIds: [],
        pendingIncoming: [:],
        ciphertextBindings: [:]
      )
    do {
      if let data = try journal?.loadLinkDeliveryState() {
        state = try JSONDecoder.linkReliability.decode(PersistedState.self, from: data)
      } else if let data = defaults.data(forKey: storageKey) {
        state = try JSONDecoder.linkReliability.decode(PersistedState.self, from: data)
        journalHealthy = save()
      } else { journalHealthy = save() }
    } catch {
      journalHealthy = false
    }
    compactAttachmentDeclarations()
  }

  // Untyped encrypted rows cannot be classified safely. Leave them and all attempted rows intact.
  private func compactAttachmentDeclarations() {
    guard journalHealthy else { return }
    var earliest: [LinkAttachmentDeclarationKey: Int] = [:]
    var removable: [Int] = []
    for (index, item) in state.outbox.enumerated() {
      guard let key = item.pendingAttachmentDeclaration, hasWirePayload(item) else { continue }
      guard let previous = earliest[key] else { earliest[key] = index; continue }
      let duplicate: Int
      if item.createdAt < state.outbox[previous].createdAt {
        earliest[key] = index
        duplicate = previous
      } else {
        duplicate = index
      }
      let candidate = state.outbox[duplicate]
      if candidate.status == "queued" && candidate.attempts == 0 { removable.append(duplicate) }
    }
    guard !removable.isEmpty else { return }
    let original = state.outbox
    let indices = Set(removable)
    state.outbox = original.enumerated().compactMap { indices.contains($0.offset) ? nil : $0.element }
    guard save() else { state.outbox = original; return }
    for index in removable { deleteOutboxPayload(original[index]) }
  }

  func enqueueAttachmentDeclaration(
    _ key: LinkAttachmentDeclarationKey, now: Date = Date(),
    makeWire: () throws -> (messageId: String, wireText: String)
  ) throws -> Bool {
    guard journalHealthy, key.isValid else { return false }
    if state.outbox.contains(where: { $0.pendingAttachmentDeclaration == key && hasWirePayload($0) }) {
      return true
    }
    let wire = try makeWire()
    guard !wire.messageId.isBlank, !wire.wireText.isBlank,
          !state.outbox.contains(where: { $0.messageId == wire.messageId }) else { return false }
    state.outbox.append(PendingLinkMessage(messageId: wire.messageId, topic: key.topic, wirePayload: wire.wireText,
      status: "queued", attempts: 0, nextAttemptAt: now, createdAt: now, updatedAt: now,
      requiresValidatedNetwork: true, attachmentTransferId: key.transferId,
      clientSourceMessageId: key.sourceMessageId, contactId: key.contactId, attachmentDeclaration: key.declaration))
    if save() { return true }
    state.outbox.removeLast()
    return false
  }

  @discardableResult
  func stageAttachmentControl(messageId: String, payload: String, now: Date = Date()) -> Bool {
    guard journal != nil, journalHealthy, !messageId.isEmpty, !payload.isEmpty,
          !state.completedInboxIds.contains(messageId) else { return false }
    guard state.pendingIncoming[messageId].map(isAttachmentControl) == true ||
      state.pendingIncoming.values.filter(isAttachmentControl).count < maximumPendingIncoming else { return false }
    let previous = state
    state.pendingIncoming[messageId] = PendingIncomingLinkMessage(messageId: messageId, payload: payload,
      createdAt: state.pendingIncoming[messageId]?.createdAt ?? now)
    if save() { return true }
    state = previous
    return false
  }

  // A partial artifact chunk has no whole-artifact receipt to publish.
  @discardableResult
  func completeAttachmentControlWithoutResponse(messageId: String) -> Bool {
    guard journal != nil, journalHealthy, state.pendingIncoming[messageId] != nil else { return false }
    let previous = state
    state.pendingIncoming.removeValue(forKey: messageId)
    if !state.completedInboxIds.contains(messageId) { state.completedInboxIds.append(messageId); trimInbox() }
    if save() { return true }
    state = previous
    return false
  }

  // Commit the response batch and retire its authenticated control in one FULL SQLite transaction.
  @discardableResult
  func commitAttachmentControl(_ requests: [LinkDeliveryEnqueueRequest], messageId: String, now: Date = Date()) -> Bool {
    guard journal != nil, journalHealthy, !messageId.isEmpty, state.pendingIncoming[messageId] != nil, !requests.isEmpty,
          requests.allSatisfy({ !$0.messageId.isEmpty && !$0.topic.isEmpty && !$0.wirePayload.isEmpty && $0.recoverableEnvelope.isEmpty }),
          Set(requests.map(\.messageId)).count == requests.count else { return false }
    let previous = state
    for request in requests {
      if let existing = state.outbox.first(where: { $0.messageId == request.messageId }) {
        guard existing.topic == request.topic,
              existing.contactId == request.contactId, existing.clientSourceMessageId == request.clientSourceMessageId,
              existing.attachmentTransferId == request.attachmentTransferId,
              payloadStore.resolve(inline: existing.wirePayload, fileName: existing.wirePayloadFile) == request.wirePayload else {
          state = previous
          return false
        }
        continue
      }
      state.outbox.append(PendingLinkMessage(messageId: request.messageId, topic: request.topic,
        wirePayload: request.wirePayload, status: "queued", attempts: 0, nextAttemptAt: now,
        createdAt: now, updatedAt: now, requiresValidatedNetwork: request.requiresValidatedNetwork,
        blockedByAttachmentTransferIds: PendingLinkMessage.normalizedTransferIds(request.blockedByAttachmentTransferIds),
        attachmentTransferId: request.attachmentTransferId, clientSourceMessageId: request.clientSourceMessageId,
        contactId: request.contactId, attachmentDeclaration: request.attachmentDeclaration))
    }
    if !messageId.isEmpty {
      state.pendingIncoming.removeValue(forKey: messageId)
      if !state.completedInboxIds.contains(messageId) { state.completedInboxIds.append(messageId); trimInbox() }
    }
    if save() { return true }
    state = previous
    return false
  }

  func enqueueDeferredAttachmentTask(_ task: LinkDeliveryEnqueueRequest, payload: String,
                                     attachments: [LinkDeliveryEnqueueRequest], now: Date = Date()) -> Bool {
    let dependencies = PendingLinkMessage.normalizedTransferIds(task.blockedByAttachmentTransferIds)
    let requests = attachments + [task]
    let ids = Set(requests.map(\.messageId))
    guard journal != nil, journalHealthy, !payload.isEmpty, payload.utf8.count <= 2 * 1024 * 1024,
          !dependencies.isEmpty, !attachments.isEmpty, task.wirePayload.isEmpty,
          ids.count == requests.count, !ids.contains(""),
          requests.allSatisfy({ $0.topic == task.topic && $0.recoverableEnvelope.isEmpty &&
            $0.fileReadScope == task.fileReadScope && $0.pinnedDesktopRunID == task.pinnedDesktopRunID }),
          task.fileReadScope.map({ UUID(uuidString: $0) != nil }) ?? true,
          attachments.allSatisfy({ !$0.wirePayload.isEmpty && dependencies.contains($0.attachmentTransferId) }),
          Set(attachments.map(\.attachmentTransferId)) == Set(dependencies),
          !state.outbox.contains(where: { ids.contains($0.messageId) }) else { return false }
    let previous = state
    for request in requests {
      var item = PendingLinkMessage(messageId: request.messageId, topic: request.topic,
        wirePayload: request.wirePayload, status: "queued", attempts: 0, nextAttemptAt: now,
        createdAt: now, updatedAt: now, requiresValidatedNetwork: request.requiresValidatedNetwork,
        blockedByAttachmentTransferIds: request.blockedByAttachmentTransferIds,
        attachmentTransferId: request.attachmentTransferId, clientSourceMessageId: request.clientSourceMessageId,
        contactId: request.contactId, attachmentDeclaration: request.attachmentDeclaration, fileReadScope: request.fileReadScope,
        pinnedDesktopRunID: request.pinnedDesktopRunID)
      if request.messageId == task.messageId { item.deferredTaskPayload = payload }
      state.outbox.append(item)
    }
    if save() { return true }
    state = previous
    return false
  }

  func commitDeferredTaskCiphertext(_ item: PendingLinkMessage, wirePayload: String) -> Bool {
    guard journal != nil, journalHealthy, !wirePayload.isEmpty,
          let index = state.outbox.firstIndex(where: { $0.messageId == item.messageId }),
          state.outbox[index] == item, item.deferredTaskPayload != nil,
          item.blockedByAttachmentTransferIds.isEmpty else { return false }
    let previous = state
    state.outbox[index].wirePayload = wirePayload
    state.outbox[index].deferredTaskPayload = nil
    if save() { return true }
    state = previous
    return false
  }

  func canPrepareDeferredTask(_ item: PendingLinkMessage) -> Bool {
    journalHealthy && item.deferredTaskPayload != nil && item.blockedByAttachmentTransferIds.isEmpty &&
      state.outbox.contains(item)
  }

  func postponeDeferredTask(_ item: PendingLinkMessage, now: Date = Date()) {
    guard let index = state.outbox.firstIndex(where: { $0 == item }), item.deferredTaskPayload != nil else { return }
    state.outbox[index].nextAttemptAt = now.addingTimeInterval(2)
    save()
  }

  @discardableResult
  func ensureTransportEpoch(_ epoch: String) -> Bool {
    precondition(!epoch.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
    guard state.transportEpoch != epoch else { return false }
    state.transportEpoch = epoch
    state.exhaustedPeers = nil
    state.outbox.forEach(deleteWirePayload)
    state.outbox.removeAll()
    payloadStore.clear()
    recoveryStore.clear()
    save()
    return true
  }

  func enqueue(
    messageId: String,
    topic: String,
    wirePayload: String,
    requiresValidatedNetwork: Bool = false,
    blockedByAttachmentTransferIds: [String] = [],
    attachmentTransferId: String = "",
    clientSourceMessageId: String = "",
    contactId: String = "",
    recoverableEnvelope: String = "",
    backgroundLearning: Bool = false,
    learningScope: AgentLearningOutboxScope? = nil,
    pinnedDesktopRunID: String? = nil,
    now: Date = Date()
  ) {
    enqueueBatch(
      [
        LinkDeliveryEnqueueRequest(
          messageId: messageId,
          topic: topic,
          wirePayload: wirePayload,
          requiresValidatedNetwork: requiresValidatedNetwork,
          blockedByAttachmentTransferIds: blockedByAttachmentTransferIds,
          clientSourceMessageId: clientSourceMessageId,
          contactId: contactId,
          recoverableEnvelope: recoverableEnvelope,
          attachmentTransferId: attachmentTransferId,
          backgroundLearning: backgroundLearning,
          learningScope: learningScope,
          pinnedDesktopRunID: pinnedDesktopRunID
        )
      ],
      now: now
    )
  }

  @discardableResult
  func enqueueContactReminder(_ request: LinkDeliveryEnqueueRequest, now: Date = Date()) -> Bool {
    guard journalHealthy, !request.messageId.isBlank, !request.topic.isBlank,
          !request.wirePayload.isBlank, request.wirePayload.utf8.count <= 16_384 else { return false }
    if let existing = state.outbox.first(where: { $0.messageId == request.messageId }) {
      return existing.contactId == request.contactId && existing.clientSourceMessageId == request.clientSourceMessageId
    }
    let previous = state
    state.outbox.append(PendingLinkMessage(messageId: request.messageId, topic: request.topic,
      wirePayload: request.wirePayload, status: "queued", attempts: 0, nextAttemptAt: now,
      createdAt: now, updatedAt: now, clientSourceMessageId: request.clientSourceMessageId,
      contactId: request.contactId))
    if save() { return true }
    state = previous
    return false
  }

  func enqueueBatch(_ requests: [LinkDeliveryEnqueueRequest], now: Date = Date()) {
    guard !requests.isEmpty else { return }
    var changed = false
    var existingMessageIds = Set(state.outbox.map(\.messageId))
    for request in requests {
      guard !request.messageId.isEmpty,
            !request.topic.isEmpty,
            !request.wirePayload.isEmpty,
            existingMessageIds.insert(request.messageId).inserted else {
        continue
      }
      let transferDependencies = PendingLinkMessage.normalizedTransferIds(
        request.blockedByAttachmentTransferIds
      )
      let wireReference = payloadStore.reference(
        messageId: request.messageId,
        wirePayload: request.wirePayload
      )
      state.outbox.append(
        PendingLinkMessage(
          messageId: request.messageId,
          topic: request.topic,
          wirePayload: wireReference.wirePayload,
          wirePayloadFile: wireReference.wirePayloadFile,
          status: "queued",
          attempts: 0,
          nextAttemptAt: now,
          createdAt: now,
          updatedAt: now,
          requiresValidatedNetwork: request.requiresValidatedNetwork,
          blockedByAttachmentTransferIds: transferDependencies,
          attachmentTransferId: request.attachmentTransferId,
          clientSourceMessageId: request.clientSourceMessageId,
          contactId: request.contactId,
          backgroundLearning: request.backgroundLearning,
          attachmentDeclaration: request.attachmentDeclaration,
          learningScope: request.learningScope,
          pinnedDesktopRunID: request.pinnedDesktopRunID
        )
      )
      if Data(request.recoverableEnvelope.utf8).count <= Self.maximumRecoverableEnvelopeBytes {
        recoveryStore.set(request.recoverableEnvelope, messageId: request.messageId)
      }
      changed = true
    }
    if changed { save() }
  }

  @discardableResult
  func enqueueCapabilitySnapshot(messageId: String, topic: String, wire: String,
      snapshot: LinkCapabilitySnapshot, now: Date = Date()) -> Bool {
    guard journalHealthy, !messageId.isBlank, GalaxySSILinkProtocol.validTopic(topic), !wire.isBlank,
          wire.utf8.count <= 16_384 else { return false }
    if let existing = state.outbox.first(where: { $0.messageId == messageId }) {
      return existing.capabilitySnapshot == snapshot && existing.topic == topic && existing.wirePayload == wire
    }
    let old = state.outbox.filter { $0.replaceableCapability?.binding == snapshot.binding }
    guard old.allSatisfy({ ($0.capabilitySnapshot?.revision ?? Int64.max) < snapshot.revision }) else { return false }
    let previous = state
    let removed = Set(old.map(\.messageId))
    state.outbox.removeAll { removed.contains($0.messageId) }
    var item = PendingLinkMessage(messageId: messageId, topic: topic, wirePayload: wire, status: "queued",
      attempts: 0, nextAttemptAt: now, createdAt: now, updatedAt: now)
    item.capabilitySnapshot = snapshot
    state.outbox.append(item)
    guard save() else { state = previous; return false }
    for item in old {
      payloadStore.delete(fileName: item.wirePayloadFile)
      recoveryStore.remove(messageId: item.messageId)
    }
    return true
  }

  static func recoverablePeerEnvelope(
    payload: [String: Any],
    applicationEnvelope: [String: Any],
    isDirectPhoneContact: Bool
  ) -> String {
    guard isDirectPhoneContact,
          payload.string("type") == "peer_message",
          let data = try? JSONSerialization.data(
            withJSONObject: applicationEnvelope,
            options: [.sortedKeys]
          ),
          data.count <= maximumRecoverableEnvelopeBytes else {
      return ""
    }
    return String(decoding: data, as: UTF8.self)
  }

  @discardableResult
  func reencryptRecoverableMessages(
    contactId: String,
    topic: String,
    now: Date = Date(),
    encrypt: ([String: Any]) -> String?
  ) -> Int {
    let cleanContactId = contactId.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanTopic = topic.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanContactId.isEmpty, !cleanTopic.isEmpty else { return 0 }
    var changed = 0
    for index in state.outbox.indices where state.outbox[index].contactId == cleanContactId && !state.outbox[index].isHeld {
      let messageId = state.outbox[index].messageId
      let encoded = recoveryStore.value(messageId: messageId)
      guard let data = encoded.data(using: .utf8),
            let envelope = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            let wirePayload = encrypt(envelope),
            !wirePayload.isEmpty else {
        continue
      }
      deleteWirePayload(state.outbox[index])
      let reference = payloadStore.reference(messageId: messageId, wirePayload: wirePayload)
      state.outbox[index].topic = cleanTopic
      state.outbox[index].wirePayload = reference.wirePayload
      state.outbox[index].wirePayloadFile = reference.wirePayloadFile
      state.outbox[index].status = "queued"
      state.outbox[index].attempts = 0
      state.outbox[index].nextAttemptAt = now
      state.outbox[index].updatedAt = now
      changed += 1
    }
    if changed > 0 { save() }
    return changed
  }

  func markAttempt(messageId: String, now: Date = Date()) {
    updateOutbox(messageId: messageId) { item in
      item.attempts += 1
      item.status = "publishing"
      item.nextAttemptAt = now.addingTimeInterval(GalaxySSILinkRetryPolicy.delaySeconds(attempt: item.attempts))
      item.updatedAt = now
    }
  }

  func markPublished(messageId: String, now: Date = Date()) {
    updateOutbox(messageId: messageId) { item in
      let attempts = max(item.attempts, 1)
      if item.attachmentDeclaration != nil { item.attempts = attempts }
      item.status = "published"
      item.nextAttemptAt = now.addingTimeInterval(GalaxySSILinkRetryPolicy.delaySeconds(attempt: attempts))
      item.updatedAt = now
    }
  }

  @discardableResult
  func deferUnadmittedAttempt(messageId: String, reservedAttempts: Int, reservedAt: Date, now: Date = Date()) -> Bool {
    guard let index = state.outbox.firstIndex(where: { $0.messageId == messageId }),
          state.outbox[index].status == "publishing", state.outbox[index].attempts == reservedAttempts,
          state.outbox[index].updatedAt == reservedAt, reservedAttempts > 0 else { return false }
    let previous = state
    state.outbox[index].attempts -= 1
    state.outbox[index].status = "queued"
    state.outbox[index].nextAttemptAt = now.addingTimeInterval(2)
    state.outbox[index].updatedAt = now
    if save() { return true }
    state = previous
    return false
  }

  func acknowledge(messageId: String) {
    discard(messageId: messageId)
  }

  func containsOutboxMessage(_ messageId: String) -> Bool {
    state.outbox.contains { $0.messageId == messageId }
  }

  func voiceTextQueueStatus(messageId: String, sourceId: String, contactId: String) -> String? {
    state.outbox.first {
      $0.messageId == messageId && $0.clientSourceMessageId == sourceId && $0.contactId == contactId
    }?.status
  }

  @discardableResult
  func enqueueConfirmedVoiceText(_ request: LinkDeliveryEnqueueRequest, now: Date = Date()) -> Bool {
    guard journal != nil, journalHealthy, !request.messageId.isEmpty, !request.topic.isEmpty,
          !request.clientSourceMessageId.isEmpty, !request.contactId.isEmpty,
          !request.wirePayload.isEmpty, request.wirePayload.utf8.count <= 128 * 1_024,
          request.blockedByAttachmentTransferIds.isEmpty, request.attachmentTransferId.isEmpty,
          !containsOutboxMessage(request.messageId) else { return false }
    let previous = state
    state.outbox.append(PendingLinkMessage(messageId: request.messageId, topic: request.topic,
      wirePayload: request.wirePayload, status: "queued", attempts: 0, nextAttemptAt: now,
      createdAt: now, updatedAt: now, requiresValidatedNetwork: request.requiresValidatedNetwork,
      clientSourceMessageId: request.clientSourceMessageId, contactId: request.contactId))
    if request.recoverableEnvelope.utf8.count <= Self.maximumRecoverableEnvelopeBytes {
      recoveryStore.set(request.recoverableEnvelope, messageId: request.messageId)
    }
    if save() { return true }
    state = previous
    recoveryStore.remove(messageId: request.messageId)
    return false
  }

  func discard(messageId: String) {
    guard !messageId.isEmpty else { return }
    let before = state.outbox.count
    state.outbox
      .filter { $0.messageId == messageId }
      .forEach(deleteOutboxPayload)
    state.outbox.removeAll { $0.messageId == messageId }
    if state.outbox.count != before {
      save()
    }
  }

  @discardableResult
  func discardClientSourceMessage(_ sourceMessageId: String) -> Int {
    guard !sourceMessageId.isEmpty else { return 0 }
    let before = state.outbox.count
    state.outbox
      .filter { $0.clientSourceMessageId == sourceMessageId || $0.messageId == sourceMessageId }
      .forEach(deleteOutboxPayload)
    state.outbox.removeAll {
      $0.clientSourceMessageId == sourceMessageId || $0.messageId == sourceMessageId
    }
    let removed = before - state.outbox.count
    if removed > 0 { save() }
    return removed
  }

  @discardableResult
  func discardAttachmentTransferMessages(_ transferId: String) -> Int {
    guard !transferId.isEmpty else { return 0 }
    let before = state.outbox.count
    state.outbox
      .filter { $0.attachmentTransferId == transferId }
      .forEach(deleteOutboxPayload)
    state.outbox.removeAll { $0.attachmentTransferId == transferId }
    let removed = before - state.outbox.count
    if removed > 0 { save() }
    return removed
  }

  @discardableResult
  func hasAttachmentDependency(source: String, transfer: String) -> Bool {
    !source.isBlank && state.outbox.contains {
      $0.clientSourceMessageId == source && $0.blockedByAttachmentTransferIds.contains(transfer)
    }
  }

  func holdExhaustedAttachmentFiles(maxAttempts: Int, active: Set<String>,
    eligible: (PendingLinkMessage) -> Bool, canHold: (String, String) -> Bool) -> [String] {
    guard maxAttempts > 0 else { return [] }
    let transfers = Set(state.outbox.filter { item in
      !item.isHeld && !item.attachmentTransferId.isEmpty && item.attempts >= maxAttempts &&
        item.nextAttemptAt <= Date() && !active.contains(item.messageId) && eligible(item) &&
        hasAttachmentDependency(source: item.clientSourceMessageId, transfer: item.attachmentTransferId) &&
        canHold(item.clientSourceMessageId, item.attachmentTransferId)
    }.map(\.attachmentTransferId))
    guard !transfers.isEmpty else { return [] }
    let previous = state
    for index in state.outbox.indices where transfers.contains(state.outbox[index].attachmentTransferId) {
      state.outbox[index].status = PendingLinkMessage.heldFile
    }
    guard save() else { state = previous; return [] }
    return transfers.sorted()
  }

  func resumeHeldFile(source: String, transfer: String, now: Date = Date()) -> Bool {
    guard hasAttachmentDependency(source: source, transfer: transfer) else { return false }
    let indexes = state.outbox.indices.filter { state.outbox[$0].clientSourceMessageId == source &&
      state.outbox[$0].attachmentTransferId == transfer && state.outbox[$0].status == PendingLinkMessage.heldFile }
    guard !indexes.isEmpty else { return false }
    let previous = state
    for index in indexes {
      state.outbox[index].status = "queued"; state.outbox[index].attempts = 0
      state.outbox[index].nextAttemptAt = now; state.outbox[index].updatedAt = now
    }
    guard save() else { state = previous; return false }
    return true
  }

  func discardExhausted(
    maxAttempts: Int,
    attachmentMaxAttempts: Int? = nil,
    now: Date = Date(),
    activeMessageIds: Set<String> = [],
    eligible: (PendingLinkMessage) -> Bool = { _ in true },
    peerBinding: (PendingLinkMessage) -> String? = { _ in nil }
  ) -> [ExhaustedLinkMessage] {
    guard maxAttempts > 0 else { return [] }
    let attachmentLimit = attachmentMaxAttempts ?? maxAttempts
    guard attachmentLimit >= maxAttempts else { return [] }
    let source = state.outbox
    var peerFailures = pendingPeerFailures(now: now)
    var recordedPeerIds = Set<String>()
    let candidates = source.filter { item in
      guard !item.isHeld, eligible(item), !activeMessageIds.contains(item.messageId) else { return false }
      guard item.attempts >= attemptLimit(
        for: item,
        maxAttempts: maxAttempts,
        attachmentMaxAttempts: attachmentLimit
      ), item.nextAttemptAt <= now else { return false }
      if item.attachmentTransferId.isEmpty, !item.contactId.isBlank,
         let id = UUID(uuidString: item.clientSourceMessageId.ifBlank(item.messageId)),
         let binding = peerBinding(item), !binding.isBlank {
        let existing = peerFailures.contains { $0.messageId == item.messageId && $0.binding == binding &&
          $0.contactId == item.contactId && $0.topic == item.topic && $0.sourceId == id }
        guard existing || peerFailures.count < 512 else { return false }
        if !existing {
          peerFailures.append(ExhaustedPeerDelivery(messageId: item.messageId, sourceId: id,
            contactId: item.contactId, topic: item.topic, binding: binding, attempts: item.attempts, recordedAt: now))
        }
        recordedPeerIds.insert(item.messageId)
      }
      return true
    }
    guard !candidates.isEmpty else { return [] }

    let exhaustedSourceIds = Set(candidates.compactMap { item -> String? in
      guard !item.attachmentTransferId.isEmpty else { return nil }
      let sourceId = item.clientSourceMessageId.trimmingCharacters(in: .whitespacesAndNewlines)
      return sourceId.isEmpty ? nil : sourceId
    })
    let exhaustedTransferIds = Set(candidates.compactMap { item -> String? in
      guard !item.attachmentTransferId.isEmpty,
            item.clientSourceMessageId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
        return nil
      }
      return item.attachmentTransferId
    })
    let ordinaryMessageIds = Set(candidates.compactMap { item in
      item.attachmentTransferId.isEmpty ? item.messageId : nil
    })

    var exhausted: [ExhaustedLinkMessage] = []
    var handledSources = Set<String>()
    var handledTransfers = Set<String>()
    for item in candidates {
      if recordedPeerIds.contains(item.messageId) { continue }
      if !item.attachmentTransferId.isEmpty {
        let sourceId = item.clientSourceMessageId.trimmingCharacters(in: .whitespacesAndNewlines)
        if !sourceId.isEmpty {
          guard handledSources.insert(sourceId).inserted else { continue }
        } else {
          guard handledTransfers.insert(item.attachmentTransferId).inserted else { continue }
        }
      }
      exhausted.append(
        ExhaustedLinkMessage(
          messageId: item.messageId,
          clientSourceMessageId: item.clientSourceMessageId,
          contactId: item.contactId,
          attempts: item.attempts,
          attachmentTransferId: item.attachmentTransferId
        )
      )
    }

    let previous = state
    var removed: [PendingLinkMessage] = []
    state.outbox = source.filter { item in
      let belongsToSource = exhaustedSourceIds.contains(item.clientSourceMessageId) ||
        exhaustedSourceIds.contains(item.messageId)
      let belongsToTransfer = exhaustedTransferIds.contains(item.attachmentTransferId) ||
        !exhaustedTransferIds.isDisjoint(with: item.blockedByAttachmentTransferIds)
      let shouldRemove = eligible(item) &&
        (ordinaryMessageIds.contains(item.messageId) || belongsToSource || belongsToTransfer)
      if shouldRemove { removed.append(item) }
      return !shouldRemove
    }
    state.exhaustedPeers = peerFailures.isEmpty ? nil : peerFailures
    guard save() else {
      state = previous
      return []
    }
    removed.forEach(deleteOutboxPayload)
    return exhausted
  }

  func pendingPeerFailures(now: Date = Date()) -> [ExhaustedPeerDelivery] {
    let cutoff = now.addingTimeInterval(-maximumPendingAge)
    return (state.exhaustedPeers ?? []).filter { $0.recordedAt >= cutoff }
  }

  func retirePeerFailures(_ failures: [ExhaustedPeerDelivery], now: Date = Date()) {
    guard state.exhaustedPeers != nil else { return }
    let old = state.exhaustedPeers
    let next = pendingPeerFailures(now: now).filter { !failures.contains($0) }
    guard next != old else { return }
    state.exhaustedPeers = next.isEmpty ? nil : next
    if !save() { state.exhaustedPeers = old }
  }

  @discardableResult
  func holdStaleUnclassified(now: Date = Date(), activeMessageIds: Set<String> = []) -> Int {
    guard journalHealthy else { return 0 }
    let cutoff = now.addingTimeInterval(-15 * 60)
    let previous = state
    var held = 0
    for index in state.outbox.indices {
      let item = state.outbox[index]
      guard !item.isHeld, item.retryClassified != true, item.createdAt < cutoff,
            item.clientSourceMessageId.isBlank, item.attachmentTransferId.isBlank,
            item.blockedByAttachmentTransferIds.isEmpty, item.deferredTaskPayload == nil,
            !activeMessageIds.contains(item.messageId), recoveryStore.value(messageId: item.messageId).isEmpty else { continue }
      state.outbox[index].status = PendingLinkMessage.heldUnclassified
      state.outbox[index].updatedAt = now
      held += 1
    }
    guard held > 0 else { return 0 }
    if save() { return held }
    state = previous
    return 0
  }

  @discardableResult
  func recoverInterruptedPublishing(eligible: (PendingLinkMessage) -> Bool = { _ in true }) -> [ExhaustedLinkMessage] {
    let interruptedStatuses: Set<String> = ["preparing", "publishing", "sending"]
    let interrupted = state.outbox.filter { eligible($0) && interruptedStatuses.contains($0.status) }
    guard !interrupted.isEmpty else { return [] }
    interrupted.forEach(deleteOutboxPayload)
    let ids = Set(interrupted.map(\.messageId))
    state.outbox.removeAll { ids.contains($0.messageId) }
    save()
    return interrupted.map {
      ExhaustedLinkMessage(
        messageId: $0.messageId,
        clientSourceMessageId: $0.clientSourceMessageId,
        contactId: $0.contactId,
        attempts: $0.attempts,
        attachmentTransferId: $0.attachmentTransferId
      )
    }
  }

  func pending(
    now: Date = Date(),
    allowValidatedNetworkMessages: Bool = true,
    maxAttempts: Int = Int.max,
    attachmentMaxAttempts: Int? = nil,
    eligible: (PendingLinkMessage) -> Bool = { _ in true }
  ) -> [PendingLinkMessage] {
    guard journalHealthy else { return [] }
    let attachmentLimit = max(maxAttempts, attachmentMaxAttempts ?? maxAttempts)
    let ready = state.outbox
      .compactMap { item -> PendingLinkMessage? in
        guard !item.isHeld, eligible(item) else { return nil }
        if !item.blockedByAttachmentTransferIds.isEmpty {
          return nil
        }
        if item.requiresValidatedNetwork && !allowValidatedNetworkMessages {
          return nil
        }
        if item.attempts >= attemptLimit(
          for: item,
          maxAttempts: maxAttempts,
          attachmentMaxAttempts: attachmentLimit
        ) {
          return nil
        }
        guard item.nextAttemptAt <= now,
              let resolved = resolvedMessage(item) else {
          return nil
        }
        return resolved
      }
      .sorted { left, right in
        if left.nextAttemptAt == right.nextAttemptAt {
          return left.createdAt < right.createdAt
        }
        return left.nextAttemptAt < right.nextAttemptAt
      }
    var routeQueues: [String: [PendingLinkMessage]] = [:]
    var activeRoutes: [String] = []
    for item in ready {
      let route = Self.routeScope(item.topic)
      if routeQueues[route] == nil {
        routeQueues[route] = []
        activeRoutes.append(route)
      }
      routeQueues[route, default: []].append(item)
    }
    var result: [PendingLinkMessage] = []
    while !activeRoutes.isEmpty {
      let route = activeRoutes.removeFirst()
      guard var queue = routeQueues[route], !queue.isEmpty else { continue }
      result.append(queue.removeFirst())
      if !queue.isEmpty {
        activeRoutes.append(route)
      }
      routeQueues[route] = queue
    }
    return result
  }

  // Call only after the legacy publisher is quiesced. Migration must include blocked/future
  // messages and must not delete file-backed wire bytes before the destination commits.
  func outboxMigrationSnapshot(requireDrainedInbox: Bool = false) throws -> [PendingLinkMessage] {
    guard journalHealthy else { throw MqttChunkStorageError.corruptState }
    let data: Data?
    if let journal { data = try journal.loadLinkDeliveryState() }
    else { data = defaults.data(forKey: storageKey) }
    guard let data,
          let persisted = try? JSONDecoder.linkReliability.decode(PersistedState.self, from: data),
          persisted.transportEpoch == state.transportEpoch,
          !requireDrainedInbox || (state.pendingIncoming.isEmpty && persisted.pendingIncoming.isEmpty),
          (try? JSONEncoder.linkReliability.encode(persisted.outbox)) == (try? JSONEncoder.linkReliability.encode(state.outbox)),
          state.outbox.count <= 4096,
          Set(state.outbox.map(\.messageId)).count == state.outbox.count else {
      throw MqttChunkStorageError.corruptState
    }
    var totalBytes = 0
    return try state.outbox.map { item in
      guard var resolved = resolvedMessage(item), !resolved.wirePayload.isEmpty else {
        throw MqttChunkStorageError.corruptState
      }
      totalBytes += resolved.wirePayload.utf8.count
      guard totalBytes <= 64 * 1024 * 1024 else { throw MqttChunkStorageError.capacityExceeded }
      // The destination owns encrypted inline storage, not a path into the legacy payload directory.
      resolved.wirePayloadFile = nil
      return resolved
    }
  }

  func nextRetryDelay(
    now: Date = Date(),
    allowValidatedNetworkMessages: Bool = true,
    maxAttempts: Int = Int.max,
    attachmentMaxAttempts: Int? = nil,
    eligible: (PendingLinkMessage) -> Bool = { _ in true },
    minimumDelay: (PendingLinkMessage) -> TimeInterval = { _ in 0 }
  ) -> TimeInterval? {
    let attachmentLimit = max(maxAttempts, attachmentMaxAttempts ?? maxAttempts)
    return state.outbox
      .filter { item in
        !item.isHeld && eligible(item) && item.blockedByAttachmentTransferIds.isEmpty &&
          hasWirePayload(item) &&
          item.attempts < attemptLimit(
            for: item,
            maxAttempts: maxAttempts,
            attachmentMaxAttempts: attachmentLimit
          ) &&
          !(item.requiresValidatedNetwork && !allowValidatedNetworkMessages)
      }
      .map { max(minimumDelay($0), $0.nextAttemptAt.timeIntervalSince(now)) }
      .min()
  }

  func nextExhaustionDelay(now: Date = Date(), maxAttempts: Int, attachmentMaxAttempts: Int,
                           eligible: (PendingLinkMessage) -> Bool,
                           minimumDelay: (PendingLinkMessage) -> TimeInterval) -> TimeInterval? {
    state.outbox.lazy.filter {
      !$0.isHeld && eligible($0) && $0.attempts >= attemptLimit(for: $0, maxAttempts: maxAttempts,
        attachmentMaxAttempts: attachmentMaxAttempts)
    }.map { max(1, minimumDelay($0), $0.nextAttemptAt.timeIntervalSince(now)) }.min()
  }

  private func attemptLimit(
    for item: PendingLinkMessage,
    maxAttempts: Int,
    attachmentMaxAttempts: Int
  ) -> Int {
    item.attachmentTransferId.isEmpty ? maxAttempts : attachmentMaxAttempts
  }

  func makePendingImmediatelyRetryable(now: Date = Date(), eligible: (PendingLinkMessage) -> Bool = { _ in true }) {
    var changed = false
    for index in state.outbox.indices where !state.outbox[index].isHeld && state.outbox[index].attempts == 0 &&
      eligible(state.outbox[index]) && state.outbox[index].nextAttemptAt > now {
      state.outbox[index].status = "queued"
      state.outbox[index].nextAttemptAt = now
      state.outbox[index].updatedAt = now
      changed = true
    }
    if changed { save() }
  }

  func discardRoutes(_ routes: GalaxySSILinkRoutes) -> Int {
    let topics = routes.sendWindow.union(routes.receiveWindow)
    let before = state.outbox.count
    state.outbox
      .filter { topics.contains($0.topic) }
      .forEach(deleteOutboxPayload)
    state.outbox.removeAll { topics.contains($0.topic) }
    let removed = before - state.outbox.count
    if removed > 0 { save() }
    return removed
  }

  @discardableResult
  func releaseAttachmentDependency(_ transferId: String, now: Date = Date()) -> Int {
    releaseAttachmentDependencyResult(transferId, now: now).releasedMessages
  }

  @discardableResult
  func releaseAttachmentDependencyResult(
    _ transferId: String,
    now: Date = Date()
  ) -> AttachmentDependencyRelease {
    guard let normalized = PendingLinkMessage.normalizedTransferIds([transferId]).first else {
      return AttachmentDependencyRelease(matchedMessages: 0, releasedMessages: 0)
    }
    var changed = false
    var matched = 0
    var released = 0
    for index in state.outbox.indices {
      let before = state.outbox[index].blockedByAttachmentTransferIds.count
      state.outbox[index].blockedByAttachmentTransferIds.removeAll { $0 == normalized }
      guard state.outbox[index].blockedByAttachmentTransferIds.count != before else {
        continue
      }
      matched += 1
      changed = true
      state.outbox[index].updatedAt = now
      if state.outbox[index].blockedByAttachmentTransferIds.isEmpty {
        released += 1
        state.outbox[index].status = "queued"
        state.outbox[index].nextAttemptAt = now
      }
    }
    if changed { save() }
    return AttachmentDependencyRelease(matchedMessages: matched, releasedMessages: released)
  }

  @discardableResult
  func discardBlockedByAttachmentTransfers(_ transferIds: [String]) -> Int {
    let normalized = Set(PendingLinkMessage.normalizedTransferIds(transferIds))
    guard !normalized.isEmpty else { return 0 }
    let before = state.outbox.count
    state.outbox
      .filter { item in
        !Set(item.blockedByAttachmentTransferIds).isDisjoint(with: normalized)
      }
      .forEach(deleteOutboxPayload)
    state.outbox.removeAll { item in
      !Set(item.blockedByAttachmentTransferIds).isDisjoint(with: normalized)
    }
    let removed = before - state.outbox.count
    if removed > 0 { save() }
    return removed
  }

  func claimIncoming(messageId: String) -> Bool {
    guard !messageId.isEmpty else { return false }
    guard !state.completedInboxIds.contains(messageId) else { return false }
    state.completedInboxIds.append(messageId)
    trimInbox()
    save()
    return true
  }

  // A verified phone receipt requires the inbox row and its exact ciphertext proof in one save.
  func stageIncoming(messageId: String, payload: String, phoneAuthenticationRef: String? = nil,
                     now: Date = Date()) -> IncomingStageResult {
    guard journalHealthy, !messageId.isEmpty, !payload.isEmpty else { return .invalid }
    prune(now: now)
    if state.completedInboxIds.contains(messageId) {
      return .completed
    }
    if state.pendingIncoming[messageId] != nil {
      return .pending
    }
    let previous = state.pendingIncoming
    let previousBindings = state.ciphertextBindings
    if let phoneAuthenticationRef {
      guard !phoneAuthenticationRef.isEmpty, (try? MqttDeliveryEnvelope.checkedText(messageId)) != nil,
            let wire = (try? JSONSerialization.jsonObject(with: Data(payload.utf8))) as? [String: Any],
            let wireHash = try? MqttDeliveryEnvelope.contentHash(wire) else { return .invalid }
      let digest = GalaxySSILinkCiphertextReplayPolicy.digest(wire: wire)
      guard state.ciphertextBindings[digest] == nil else { return .invalid }
      state.ciphertextBindings[digest] = KnownLinkCiphertext(messageId: messageId, receiptRequired: true,
        createdAt: now, authenticationRef: phoneAuthenticationRef, storedWireHash: wireHash)
      trimCiphertextBindings(now: now)
      guard state.ciphertextBindings[digest]?.storedWireHash == wireHash else {
        state.ciphertextBindings = previousBindings
        return .invalid
      }
    }
    state.pendingIncoming[messageId] = PendingIncomingLinkMessage(
      messageId: messageId,
      payload: payload,
      createdAt: now
    )
    trimPendingIncoming()
    guard state.pendingIncoming[messageId] != nil, save() else {
      state.pendingIncoming = previous
      state.ciphertextBindings = previousBindings
      return .invalid
    }
    return .staged
  }

  func pendingIncoming(now: Date = Date()) -> [PendingIncomingLinkMessage] {
    guard journalHealthy else { return [] }
    prune(now: now)
    return state.pendingIncoming.values.sorted { $0.createdAt < $1.createdAt }
  }

  func completeIncoming(messageId: String) {
    guard !messageId.isEmpty else { return }
    state.pendingIncoming.removeValue(forKey: messageId)
    if !state.completedInboxIds.contains(messageId) {
      state.completedInboxIds.append(messageId)
      trimInbox()
    }
    save()
  }

  func bindCiphertext(digest: String, messageId: String, receiptRequired: Bool,
                      contactReminder: Bool? = nil, authenticationRef: String? = nil, now: Date = Date()) throws {
    guard !digest.isEmpty, !messageId.isEmpty else { return }
    if let existing = state.ciphertextBindings[digest],
       existing.messageId != messageId {
      throw GalaxySSIError.invalidPayload("ciphertext is already bound to another message.")
    }
    let previous = state.ciphertextBindings
    state.ciphertextBindings[digest] = KnownLinkCiphertext(
      messageId: messageId,
      receiptRequired: receiptRequired,
      createdAt: state.ciphertextBindings[digest]?.createdAt ?? now,
      contactReminder: contactReminder,
      authenticationRef: authenticationRef
    )
    trimCiphertextBindings(now: now)
    guard save() else {
      state.ciphertextBindings = previous
      throw GalaxySSIError.invalidPayload("Ciphertext receipt binding could not be saved.")
    }
  }

  func authenticatedCiphertextProof(digest: String, authenticationRef: String, now: Date = Date()) -> KnownLinkCiphertext? {
    guard journalHealthy, let binding = state.ciphertextBindings[digest],
          binding.authenticationRef == authenticationRef,
          binding.createdAt >= now.addingTimeInterval(-maximumPendingAge),
          binding.contactReminder == true || state.pendingIncoming[binding.messageId] != nil ||
            state.completedInboxIds.contains(binding.messageId) else { return nil }
    return binding
  }

  func authenticatedPhoneStoredHash(messageId: String, digest: String, authenticationRef: String?,
                                    wireHash: String?, now: Date = Date()) -> String? {
    guard let authenticationRef, let wireHash,
          let proof = authenticatedCiphertextProof(digest: digest, authenticationRef: authenticationRef, now: now),
          proof.messageId == messageId, proof.receiptRequired, proof.storedWireHash == wireHash else { return nil }
    return wireHash
  }

  func messageForCiphertext(digest: String, now: Date = Date()) -> KnownLinkCiphertext? {
    prune(now: now)
    return state.ciphertextBindings[digest]
  }

  func clear() {
    state.outbox.forEach(deleteWirePayload)
    state = PersistedState(
      transportEpoch: "",
      outbox: [],
      completedInboxIds: [],
      pendingIncoming: [:],
      ciphertextBindings: [:]
    )
    payloadStore.clear()
    recoveryStore.clear()
    save()
  }

  private func resolvedMessage(_ item: PendingLinkMessage) -> PendingLinkMessage? {
    if item.deferredTaskPayload != nil { return item }
    let wirePayload = payloadStore.resolve(
      inline: item.wirePayload,
      fileName: item.wirePayloadFile
    )
    guard !wirePayload.isEmpty else { return nil }
    var resolved = item
    resolved.wirePayload = wirePayload
    return resolved
  }

  private func hasWirePayload(_ item: PendingLinkMessage) -> Bool {
    item.deferredTaskPayload != nil || !payloadStore.resolve(
      inline: item.wirePayload,
      fileName: item.wirePayloadFile
    ).isEmpty
  }

  private static func routeScope(_ topic: String) -> String {
    let segments = topic.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
    guard segments.count >= 5, segments[0] == "galaxyssichat" else {
      return topic
    }
    return "\(segments[2])/\(segments[3])"
  }

  private func deleteWirePayload(_ item: PendingLinkMessage) {
    payloadStore.delete(fileName: item.wirePayloadFile)
  }

  private func deleteOutboxPayload(_ item: PendingLinkMessage) {
    deleteWirePayload(item)
    recoveryStore.remove(messageId: item.messageId)
  }

  private func updateOutbox(messageId: String, mutate: (inout PendingLinkMessage) -> Void) {
    guard let index = state.outbox.firstIndex(where: { $0.messageId == messageId && !$0.isHeld }) else { return }
    mutate(&state.outbox[index])
    save()
  }

  private func prune(now: Date) {
    let cutoff = now.addingTimeInterval(-maximumPendingAge)
    let originalPending = state.pendingIncoming.count
    let originalCiphertext = state.ciphertextBindings.count
    state.pendingIncoming = state.pendingIncoming.filter { $0.value.createdAt >= cutoff }
    state.ciphertextBindings = state.ciphertextBindings.filter { $0.value.createdAt >= cutoff }
    trimPendingIncoming()
    trimCiphertextBindings(now: now)
    if state.pendingIncoming.count != originalPending ||
      state.ciphertextBindings.count != originalCiphertext {
      save()
    }
  }

  private func trimInbox() {
    if state.completedInboxIds.count > maximumInboxIds {
      state.completedInboxIds = Array(state.completedInboxIds.suffix(maximumInboxIds))
    }
  }

  private func trimPendingIncoming() {
    guard state.pendingIncoming.count > maximumPendingIncoming else { return }
    let controls = state.pendingIncoming.values.filter(isAttachmentControl)
    let ordinary = state.pendingIncoming.values.filter { !isAttachmentControl($0) }
      .sorted { $0.createdAt > $1.createdAt }
      .prefix(max(0, maximumPendingIncoming - controls.count))
    let keep = controls + Array(ordinary)
    state.pendingIncoming = Dictionary(uniqueKeysWithValues: keep.map { ($0.messageId, $0) })
  }

  private func isAttachmentControl(_ pending: PendingIncomingLinkMessage) -> Bool {
    guard let data = pending.payload.data(using: .utf8),
          let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return false }
    return object["type"] as? String == "ios_attachment_control_replay"
  }

  private func trimCiphertextBindings(now: Date) {
    let cutoff = now.addingTimeInterval(-maximumPendingAge)
    let kept = state.ciphertextBindings
      .filter { $0.value.createdAt >= cutoff }
      .sorted { $0.value.createdAt > $1.value.createdAt }
      .prefix(maximumCiphertextBindings)
    state.ciphertextBindings = Dictionary(uniqueKeysWithValues: kept.map { ($0.key, $0.value) })
  }

  @discardableResult
  private func save() -> Bool {
    guard journalHealthy, let data = try? JSONEncoder.linkReliability.encode(state) else { return false }
    if let journal {
      guard journal.writeLinkDeliveryState(data) else { return false }
      defaults.removeObject(forKey: storageKey)
      return true
    }
    defaults.set(data, forKey: storageKey)
    return defaults.data(forKey: storageKey) == data
  }
}

enum GalaxySSILinkDeliveryAckPolicy {
  static func transportMessageId(payload: [String: Any]) -> String {
    if isUUID(payload.string("transport_message_id")) {
      return payload.string("transport_message_id")
    }
    if isUUID(payload.string("source_message_id")) {
      return payload.string("source_message_id")
    }
    if isUUID(payload.string("reply_to")) {
      return payload.string("reply_to")
    }
    return ""
  }

  static func clientSourceMessageId(payload: [String: Any]) -> String {
    let explicit = payload.string("client_source_message_id")
    if !explicit.isEmpty { return explicit }
    let source = payload.string("source_message_id")
    return isUUID(source) ? "" : source
  }

  private static func isUUID(_ value: String) -> Bool {
    !value.isEmpty && UUID(uuidString: value) != nil
  }
}

enum GalaxySSITransportPrivacyPolicy {
  private static let localOnlyTypePrefixes = [
    "evolution_",
    "self_evolution",
    "memory_evolution",
    "global_agent",
    "global_memory",
    "global_cognition",
    "global_research"
  ]

  private static let localOnlyConversationPrefixes = [
    PublicNewsPairedHeadlineBatch.prefix,
    "global-cognition:",
    "global-research:",
    "global-run:",
    "global-replan:",
    "global-autonomous:",
    "global-autonomous-review:",
    "self-evolution:",
    "memory-evolution:"
  ]

  private static let delegatableBackgroundConversationPrefixes = [
    PublicNewsPairedHeadlineBatch.prefix,
    "global-cognition:",
    "global-research:",
    "global-run:",
    "global-replan:",
    "global-autonomous:",
    "global-autonomous-review:"
  ]

  static func isLocalOnly(
    _ payload: [String: Any],
    trustedBackgroundCognitionAuthorized: Bool = false
  ) -> Bool {
    let type = payload.string("type").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    let conversationId = payload.string("conversation_id")
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .lowercased()
    if trustedBackgroundCognitionAuthorized,
       type == "text",
       delegatableBackgroundConversationPrefixes.contains(where: { conversationId.hasPrefix($0) }) {
      return false
    }
    if localOnlyTypePrefixes.contains(where: { type.hasPrefix($0) }) {
      return true
    }
    if localOnlyConversationPrefixes.contains(where: { conversationId.hasPrefix($0) }) {
      return true
    }
    let taskKind = payload.string("task_kind")
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .lowercased()
    return ["self_evolution", "memory_evolution", "global_agent"].contains(taskKind)
  }
}

enum GalaxySSILinkCiphertextReplayPolicy {
  private static let encryptedFields = [
    "scheme",
    "from",
    "to",
    "signal_type",
    "type",
    "message_type",
    "messageType",
    "body"
  ]

  static func digest(wire: [String: Any]) -> String {
    let canonical = encryptedFields.reduce(into: "") { result, key in
      guard let value = wire[key] else { return }
      let text = String(describing: value)
      result += "\(key.count):\(key)=\(text.count):\(text);"
    }
    return Data(SHA256.hash(data: Data(canonical.utf8))).hexString()
  }
}

enum GalaxySSILinkRetryPolicy {
  static let initialDelaySeconds: TimeInterval = 2
  static let minimumPeerReceiptDelaySeconds: TimeInterval = 30
  static let maximumDelaySeconds: TimeInterval = 300

  static func delaySeconds(attempt: Int) -> TimeInterval {
    let exponent = min(max(attempt, 1) - 1, 8)
    return min(
      max(initialDelaySeconds * TimeInterval(1 << exponent), minimumPeerReceiptDelaySeconds),
      maximumDelaySeconds
    )
  }
}

enum MqttPublishGuard {
  static func attempt<T>(_ operation: () throws -> T) -> Result<T, Error> {
    Result { try operation() }
  }
}

enum MqttOutboxDispatchPolicy {
  static func result(connected: Bool, published: Bool) -> MqttPublishResult {
    connected && published ? .published : .queued
  }
}

final class MqttConnectionRetryPolicy {
  private let delaysMillis: [Int64]
  private var attempt = 0
  private let lock = NSLock()

  init(delaysMillis: [Int64] = [2_000, 5_000, 10_000, 20_000, 30_000]) {
    precondition(!delaysMillis.isEmpty)
    precondition(delaysMillis.allSatisfy { $0 >= 0 })
    self.delaysMillis = delaysMillis
  }

  func nextDelayMillis() -> Int64 {
    lock.lock()
    defer { lock.unlock() }
    let delay = delaysMillis[min(attempt, delaysMillis.count - 1)]
    attempt += 1
    return delay
  }

  func reset() {
    lock.lock()
    attempt = 0
    lock.unlock()
  }
}

enum MqttSubscriptionAttemptOutcome: String, Codable, Equatable {
  case stale = "STALE"
  case pending = "PENDING"
  case ready = "READY"
  case retry = "RETRY"
}

final class MqttSubscriptionRecoveryState {
  private var generation = 0
  private var remaining = 0
  private var failed = false
  private let lock = NSLock()

  func begin(subscriptionCount: Int) -> Int {
    precondition(subscriptionCount > 0)
    lock.lock()
    defer { lock.unlock() }
    generation += 1
    remaining = subscriptionCount
    failed = false
    return generation
  }

  func complete(generation attemptGeneration: Int, succeeded: Bool) -> MqttSubscriptionAttemptOutcome {
    lock.lock()
    defer { lock.unlock() }
    guard attemptGeneration == generation, remaining > 0 else {
      return .stale
    }
    if !succeeded {
      failed = true
    }
    remaining -= 1
    if remaining > 0 {
      return .pending
    }
    return failed ? .retry : .ready
  }

  func invalidate() {
    lock.lock()
    generation += 1
    remaining = 0
    failed = false
    lock.unlock()
  }
}

enum GalaxySSIMqttWireChunking {
  static let scheme = "signal-chunk"
  static let defaultDirectLimitBytes = 512 * 1024 - 5
  // Base64 and chunk metadata must still fit the 512 KiB outer privacy bucket.
  static let defaultChunkDataBytes = 380 * 1024
  static let maximumReassembledBytes = 2 * 1024 * 1024
  static let maximumChunkCount = 96
  static let maximumPacketBytes = defaultDirectLimitBytes

  static func isChunk(_ wire: [String: Any]) -> Bool {
    wire.string("scheme") == scheme
  }

  static func encode(
    wirePayload: String,
    directLimitBytes: Int = defaultDirectLimitBytes,
    chunkDataBytes: Int = defaultChunkDataBytes
  ) throws -> [String] {
    precondition(directLimitBytes > 0)
    precondition(chunkDataBytes > 0)
    let bytes = Data(wirePayload.utf8)
    if let rejection = permanentRejectionReason(
      payloadBytes: bytes.count,
      directLimitBytes: directLimitBytes,
      chunkDataBytes: chunkDataBytes
    ) {
      throw GalaxySSIError.invalidPayload(rejection)
    }
    if bytes.count <= directLimitBytes {
      return [wirePayload]
    }
    let count = (bytes.count + chunkDataBytes - 1) / chunkDataBytes
    let digest = sha256(bytes)
    let envelope = (try? JSONSerialization.jsonObject(with: bytes)) as? [String: Any]
    return try (0..<count).map { index in
      let start = index * chunkDataBytes
      let end = min(start + chunkDataBytes, bytes.count)
      let chunk = bytes.subdata(in: start..<end)
      let packet: [String: Any] = [
        "protocol": GalaxySSILinkProtocol.name,
        "version": GalaxySSILinkProtocol.version,
        "scheme": scheme,
        "transfer_id": digest,
        "chunk_index": index,
        "chunk_count": count,
        "total_bytes": bytes.count,
        "sha256": digest,
        "chunk_sha256": sha256(chunk),
        "from": envelope?.string("from") ?? "",
        "to": envelope?.string("to") ?? "",
        "data": chunk.base64EncodedString()
      ]
      let data = try GalaxySSILinkProtocol.jsonData(packet)
      guard data.count <= maximumPacketBytes else {
        throw GalaxySSIError.invalidPayload("MQTT chunk packet exceeds packet limit.")
      }
      return String(decoding: data, as: UTF8.self)
    }
  }

  static func permanentRejectionReason(
    wirePayload: String,
    directLimitBytes: Int = defaultDirectLimitBytes,
    chunkDataBytes: Int = defaultChunkDataBytes
  ) -> String? {
    precondition(directLimitBytes > 0)
    precondition(chunkDataBytes > 0)
    return permanentRejectionReason(
      payloadBytes: wirePayload.utf8.count,
      directLimitBytes: directLimitBytes,
      chunkDataBytes: chunkDataBytes
    )
  }

  private static func permanentRejectionReason(
    payloadBytes: Int,
    directLimitBytes: Int,
    chunkDataBytes: Int
  ) -> String? {
    if payloadBytes <= directLimitBytes { return nil }
    if payloadBytes > maximumReassembledBytes {
      return "MQTT wire payload exceeds reassembly limit."
    }
    let count = (payloadBytes + chunkDataBytes - 1) / chunkDataBytes
    return (2...maximumChunkCount).contains(count)
      ? nil
      : "MQTT wire payload requires too many chunks."
  }

  static func sha256(_ data: Data) -> String {
    Data(SHA256.hash(data: data)).hexString()
  }
}

final class GalaxySSIMqttChunkAssembler {
  private struct PartialTransfer {
    var chunkCount: Int
    var totalBytes: Int
    var sha256: String
    var from: String
    var to: String
    var chunks: [Int: Data]
    var updatedAt: Date
  }

  private let ttlSeconds: TimeInterval
  private let maximumActiveTransfers: Int
  private let now: () -> Date
  private var transfers: [String: PartialTransfer] = [:]

  init(
    ttlSeconds: TimeInterval = 120,
    maximumActiveTransfers: Int = 16,
    now: @escaping () -> Date = Date.init
  ) {
    self.ttlSeconds = ttlSeconds
    self.maximumActiveTransfers = maximumActiveTransfers
    self.now = now
  }

  func accept(scope: String, wire: [String: Any]) throws -> String? {
    let manifest = try MqttChunkManifest.parse(wire)
    _ = try MqttChunkReceipts.fromChunk(wire)
    pruneExpired()
    let transferId = manifest.transfer
    let fullHash = manifest.transfer
    let chunkIndex = manifest.index
    let chunkCount = manifest.count
    let totalBytes = manifest.total
    let from = manifest.source
    let to = manifest.target
    let chunk = manifest.data

    let key = "\(scope):\(transferId)"
    if transfers[key] == nil {
      evictOldestIfNeeded()
      transfers[key] = PartialTransfer(
        chunkCount: chunkCount,
        totalBytes: totalBytes,
        sha256: fullHash,
        from: from,
        to: to,
        chunks: [:],
        updatedAt: now()
      )
    }
    guard var partial = transfers[key],
          partial.chunkCount == chunkCount,
          partial.totalBytes == totalBytes,
          partial.sha256 == fullHash,
          partial.from == from,
          partial.to == to else {
      throw GalaxySSIError.invalidPayload("MQTT chunk metadata mismatch.")
    }
    if let previous = partial.chunks[chunkIndex], previous != chunk {
      throw GalaxySSIError.invalidPayload("Conflicting MQTT chunk duplicate.")
    }
    let storedBytes = partial.chunks.reduce(0) { $0 + ($1.key == chunkIndex ? 0 : $1.value.count) }
    guard storedBytes + chunk.count <= partial.totalBytes else {
      throw GalaxySSIError.invalidPayload("MQTT transfer length check failed.")
    }
    partial.chunks[chunkIndex] = chunk
    partial.updatedAt = now()
    transfers[key] = partial
    guard partial.chunks.count == partial.chunkCount else {
      return nil
    }

    var assembled = Data(capacity: partial.totalBytes)
    for index in 0..<partial.chunkCount {
      guard let chunk = partial.chunks[index] else {
        throw GalaxySSIError.invalidPayload("Missing MQTT chunk.")
      }
      assembled.append(chunk)
    }
    transfers.removeValue(forKey: key)
    guard assembled.count == partial.totalBytes else {
      throw GalaxySSIError.invalidPayload("MQTT transfer length check failed.")
    }
    guard GalaxySSIMqttWireChunking.sha256(assembled) == partial.sha256 else {
      throw GalaxySSIError.invalidPayload("MQTT transfer integrity check failed.")
    }
    guard let result = String(data: assembled, encoding: .utf8),
          let decoded = try? JSONSerialization.jsonObject(with: assembled) as? [String: Any],
          decoded["from"] as? String == from, decoded["to"] as? String == to else {
      throw GalaxySSIError.invalidPayload("MQTT assembled endpoint mismatch.")
    }
    return result
  }

  func clear() {
    transfers.removeAll()
  }

  private func pruneExpired() {
    let cutoff = now().addingTimeInterval(-ttlSeconds)
    transfers = transfers.filter { $0.value.updatedAt >= cutoff }
  }

  private func evictOldestIfNeeded() {
    guard transfers.count >= maximumActiveTransfers,
          let oldest = transfers.min(by: { $0.value.updatedAt < $1.value.updatedAt })?.key else {
      return
    }
    transfers.removeValue(forKey: oldest)
  }
}

private extension JSONEncoder {
  static var linkReliability: JSONEncoder {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    encoder.dateEncodingStrategy = .iso8601
    return encoder
  }
}

private extension JSONDecoder {
  static var linkReliability: JSONDecoder {
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .iso8601
    return decoder
  }
}
