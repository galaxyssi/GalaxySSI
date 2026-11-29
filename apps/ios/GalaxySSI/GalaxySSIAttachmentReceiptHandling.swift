import Foundation

struct GalaxySSITransportReceiptRecord: Codable, Equatable, Identifiable, Sendable {
  var id: String
  var peerId: String
  var phonePeer: Bool
  var binding: String
  var receivedMessageId: String
  var wirePayload: String
  var nextAttemptAtMillis: Int64
  var attemptToken: String
  var receivedCiphertextDigest: String?
}

@MainActor
final class GalaxySSITransportReceiptJournal {
  private let fileURL: URL
  private let cipher: GalaxySSIAttachmentAtRestCipher
  private let uptime: () -> TimeInterval
  private var records: [GalaxySSITransportReceiptRecord]
  private var recentlyAcknowledged: [ReplayKey: TimeInterval] = [:]

  private struct ReplayKey: Hashable {
    let receiptId: String
    let ciphertextDigest: String
  }

  init(
    applicationSupportDirectory: URL? = nil,
    cipher: GalaxySSIAttachmentAtRestCipher = .shared,
    uptime: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }
  ) {
    let support = applicationSupportDirectory ?? FileManager.default.urls(
      for: .applicationSupportDirectory, in: .userDomainMask
    ).first ?? FileManager.default.temporaryDirectory
    fileURL = support
      .appendingPathComponent("transport-receipts-v1", isDirectory: true)
      .appendingPathComponent("journal.saenc", isDirectory: false)
    self.cipher = cipher
    self.uptime = uptime
    records = (try? cipher.read(from: fileURL, purpose: Self.purpose))
      .flatMap { try? JSONDecoder().decode([GalaxySSITransportReceiptRecord].self, from: $0) } ?? []
  }

  func enqueue(
    peerId: String,
    phonePeer: Bool,
    binding: String,
    receivedMessageId: String,
    receivedCiphertextDigest: String? = nil,
    verifiedWireHash: String? = nil,
    isReplay: Bool = false,
    nowMillis: Int64? = nil,
    makeWirePayload: () -> String?
  ) throws -> Bool {
    guard verifiedWireHash.map({ MqttRouteProtocol.hex($0, count: 64) }) != false else { return false }
    let nowMillis = nowMillis ?? Self.nowMillis()
    let id = Self.receiptId(
      peerId: peerId,
      phonePeer: phonePeer,
      binding: binding,
      receivedMessageId: receivedMessageId,
      verifiedWireHash: verifiedWireHash
    )
    if records.contains(where: { $0.id == id }) { return true }
    let digest = receivedCiphertextDigest.flatMap { value in value.utf8.count == 64 ? value : nil }
    if isReplay, let digest,
       let expires = recentlyAcknowledged[ReplayKey(receiptId: id, ciphertextDigest: digest)], expires > uptime() {
      return false
    }
    guard let wirePayload = makeWirePayload(), !wirePayload.isEmpty else { return false }
    records.append(GalaxySSITransportReceiptRecord(
      id: id,
      peerId: peerId,
      phonePeer: phonePeer,
      binding: binding,
      receivedMessageId: receivedMessageId,
      wirePayload: wirePayload,
      nextAttemptAtMillis: nowMillis,
      attemptToken: "",
      receivedCiphertextDigest: digest
    ))
    do { try save() }
    catch {
      records.removeLast()
      throw error
    }
    return true
  }

  func due(nowMillis: Int64? = nil, limit: Int = 4) -> [GalaxySSITransportReceiptRecord] {
    let nowMillis = nowMillis ?? Self.nowMillis()
    return Array(records
      .filter { $0.nextAttemptAtMillis <= nowMillis }
      .sorted { $0.nextAttemptAtMillis < $1.nextAttemptAtMillis }
      .prefix(max(1, min(32, limit))))
  }

  func claim(id: String, nowMillis: Int64? = nil) throws -> GalaxySSITransportReceiptRecord? {
    let nowMillis = nowMillis ?? Self.nowMillis()
    guard let index = records.firstIndex(where: { $0.id == id && $0.nextAttemptAtMillis <= nowMillis }) else {
      return nil
    }
    records[index].attemptToken = UUID().uuidString
    records[index].nextAttemptAtMillis = nowMillis + 12_000
    try save()
    return records[index]
  }

  func acknowledge(id: String, attemptToken: String) throws {
    guard !attemptToken.isEmpty, let index = records.firstIndex(where: { $0.id == id && $0.attemptToken == attemptToken })
    else { return }
    let record = records.remove(at: index)
    do { try save() }
    catch {
      records.insert(record, at: index)
      throw error
    }
    if let digest = record.receivedCiphertextDigest {
      let now = uptime()
      recentlyAcknowledged = recentlyAcknowledged.filter { $0.value > now }
      recentlyAcknowledged[ReplayKey(receiptId: id, ciphertextDigest: digest)] = now + 2
      if recentlyAcknowledged.count > 2_048, let earliest = recentlyAcknowledged.min(by: { $0.value < $1.value }) {
        recentlyAcknowledged.removeValue(forKey: earliest.key)
      }
    }
  }

  func discard(id: String) throws {
    let before = records.count
    records.removeAll { $0.id == id }
    if records.count != before { try save() }
  }

  func reconnect(nowMillis: Int64? = nil) throws {
    recentlyAcknowledged.removeAll(keepingCapacity: true)
    let nowMillis = nowMillis ?? Self.nowMillis()
    for index in records.indices {
      records[index].attemptToken = ""
      records[index].nextAttemptAtMillis = min(records[index].nextAttemptAtMillis, nowMillis)
    }
    try save()
  }

  var nextDueMillis: Int64? { records.map(\.nextAttemptAtMillis).min() }

  func isDrainedForCutover() throws -> Bool {
    guard records.isEmpty else { return false }
    guard FileManager.default.fileExists(atPath: fileURL.path) else { return true }
    let saved = try cipher.read(from: fileURL, purpose: Self.purpose)
    return try JSONDecoder().decode([GalaxySSITransportReceiptRecord].self, from: saved).isEmpty
  }

  static func binding(peerId: String, routes: GalaxySSILinkRoutes) -> String {
    AgentBlobProtocol.sha256(Data([
      peerId, routes.clientRouteId, routes.localFingerprint,
      routes.remoteFingerprint, routes.linkSecret
    ].joined(separator: "\u{001f}").utf8))
  }

  private func save() throws {
    try FileManager.default.createDirectory(
      at: fileURL.deletingLastPathComponent(),
      withIntermediateDirectories: true
    )
    try cipher.write(try JSONEncoder().encode(records), to: fileURL, purpose: Self.purpose)
  }

  private static func receiptId(
    peerId: String,
    phonePeer: Bool,
    binding: String,
    receivedMessageId: String,
    verifiedWireHash: String?
  ) -> String {
    let legacy = "\(phonePeer ? "phone" : "desktop")\u{001f}\(peerId)\u{001f}\(binding)\u{001f}\(receivedMessageId)"
    let key = verifiedWireHash.map { "RX_STORED\u{001f}\($0)\u{001f}\(legacy)" } ?? legacy
    return AgentBlobProtocol.sha256(Data(key.utf8))
  }

  private static func nowMillis() -> Int64 {
    Int64(Date().timeIntervalSince1970 * 1_000)
  }

  private static let purpose = "transport-receipt-journal-v1"
}

/// Handles the receipt side of the Agent attachment protocol independently
/// from the main message and response coordinator.
extension MessageCoordinator {
  func handleInputAttachmentReceipt(_ payload: [String: Any], link: ServerLink?, messageId: String = "") {
    let transferId = payload.string("transfer_id").lowercased()
    guard let link,
          let transfer = attachmentTransferStore.find(transferId),
          transfer.scope.desktopId == link.desktopId,
          transfer.scope.clientRouteId == link.routes.clientRouteId,
          payload.string("client_route_id") == transfer.scope.clientRouteId else {
      return
    }
    if payload.string("status") == "stored" {
      guard link.paired else { return }
      let owner = store.profile.identityFingerprint
      Task { [weak self] in
        guard let self else { return }
        let generation: Int?
        do { generation = try await blobOutgoingCoordinator.storedReceiptGeneration(transfer.transferId) }
        catch { return }
        var attempt = transfer
        attempt.fileRetryGeneration = generation ?? 0
        guard storedAttachmentReceiptIsCurrent(payload, transfer: attempt, link: link, owner: owner) else { return }
        if generation != nil {
          guard (try? await blobOutgoingCoordinator.acceptStored(
            payload,
            link: link,
            attachment: attempt
          )) == true else { return }
        }
        guard storedAttachmentReceiptIsCurrent(payload, transfer: attempt, link: link, owner: owner) else { return }
        completeStoredAttachment(payload, transfer: attempt)
      }
      return
    }
    if payload.string("status") == "failed" {
      Task { [weak self] in
        guard let self else { return }
        guard AgentAttachmentDeliveryFailureContract.matches(
          receipt: payload,
          attachment: transfer
        ) else { return }
        if await blobOutgoingCoordinator.owns(transfer.transferId) {
          try? await blobOutgoingCoordinator.cancel(Set([transfer.transferId]))
        }
        handleFailedAttachmentReceipt(payload, transfer: transfer)
      }
      return
    }
    if payload.string("status") == "missing" {
      var scoped = payload
      scoped["status"] = "stored"
      guard link.paired, transfer.matchesStoredReceipt(scoped),
            stageAuthenticatedAttachmentControl(payload, link: link, messageId: messageId) else { return }
      let key = "\(link.desktopId):\(messageId)"
      guard attachmentChunkControlsInFlight.count < 8, attachmentChunkControlsInFlight.insert(key).inserted else { return }
      let owner = store.profile.identityFingerprint
      Task { [weak self] in
        guard let self else { return }
        defer { attachmentChunkControlsInFlight.remove(key) }
        if await blobOutgoingCoordinator.owns(transfer.transferId) {
          guard store.profile.identityFingerprint == owner else { return }
          await blobOutgoingCoordinator.wake()
          deliveryStore.completeIncoming(messageId: messageId)
          return
        }
        guard store.profile.identityFingerprint == owner else { return }
        resendMissingAttachmentChunks(payload, transfer: transfer, link: link, messageId: messageId)
      }
    }
  }

  private func storedAttachmentReceiptIsCurrent(
    _ payload: [String: Any],
    transfer: AgentPreparedOutboundAttachment,
    link: ServerLink,
    owner: String
  ) -> Bool {
    guard store.profile.identityFingerprint == owner, link.paired,
      store.serverLinks.contains(where: { $0.paired && $0.desktopId == link.desktopId && $0.routes == link.routes }),
      attachmentTransferStore.find(transfer.transferId) == transfer,
      transfer.matchesStoredReceipt(payload) else { return false }
    if let key = fileReceiptKey(transfer), let files = store.turnReceiptStore.read(key)?.files {
      guard let receipt = files[AgentTurnReceiptEvidence.hash(transfer.attachmentId)],
        payload.string("attachment_id") == transfer.attachmentId,
        receipt.transfer == transfer.transferId, receipt.generation == transfer.fileRetryGeneration,
        receipt.peer == GalaxySSITransportReceiptJournal.binding(peerId: link.desktopId, routes: link.routes),
        receipt.wire != .closed else { return false }
    }
    return true
  }

  private func resendMissingAttachmentChunks(
    _ payload: [String: Any],
    transfer: AgentPreparedOutboundAttachment,
    link: ServerLink,
    messageId: String
  ) {
    guard let requested = try? AgentAttachmentTransferProtocol.expandMissingRanges(
      payload["missing_ranges"],
      chunkCount: transfer.chunkCount
    ), !requested.isEmpty else { return }
    guard attachmentTransferStore.find(transfer.transferId)?.sha256 == transfer.sha256,
      store.serverLinks.contains(where: { $0.paired && $0.desktopId == link.desktopId &&
      $0.routes.clientRouteId == transfer.scope.clientRouteId }) else { return }
    do {
      let requests = try requested.map { index -> LinkDeliveryEnqueueRequest in
        let wire = try linkWirePayload(transfer.chunkPayload(index: index), link: link)
        return LinkDeliveryEnqueueRequest(messageId: wire.messageId, topic: link.routes.upTopic, wirePayload: wire.wireText,
          requiresValidatedNetwork: transfer.requiresValidatedNetwork, blockedByAttachmentTransferIds: [],
          clientSourceMessageId: transfer.scope.clientMessageId ?? "", contactId: transfer.scope.contactId,
          attachmentTransferId: transfer.transferId)
      }
      guard deliveryStore.commitAttachmentControl(requests, messageId: messageId) else { return }
      scheduleOutboxFlush(after: 0)
    } catch {
      return
    }
  }

  private func completeStoredAttachment(
    _ payload: [String: Any],
    transfer: AgentPreparedOutboundAttachment
  ) {
    guard attachmentTransferStore.acknowledgeStored(
      payload: payload,
      deliveryStore: deliveryStore,
      generation: transfer.fileRetryGeneration
    ) != nil else { return }
    updateFileReceipt(transfer, state: .stored)
    if let contact = store.visibleContacts.first(where: {
      $0.isDesktopDeviceContact && $0.desktopId == transfer.scope.desktopId
    }) {
      var completion = payload
      completion["source_message_id"] = transfer.scope.clientMessageId ?? ""
      completion["attachment_ordinal"] = transfer.ordinal
      completion["name"] = transfer.originalName
      completion["mime_type"] = transfer.mimeType
      completion["size_bytes"] = transfer.originalSizeBytes
      completion["progress"] = 100
      completion["state"] = GalaxySSIPeerAttachmentTransferProgress.complete
      applyPeerAttachmentTransferProgress(completion, contact: contact)
    }
    scheduleOutboxFlush(after: 0)
  }

  private func handleFailedAttachmentReceipt(
    _ payload: [String: Any],
    transfer: AgentPreparedOutboundAttachment
  ) {
    guard let observation = try? attachmentDeliveryFailureStore.record(
      receipt: payload,
      attachment: transfer
    ) else { return }
    updateFileReceipt(transfer, state: .closed)
    _ = deliveryStore.discardAttachmentTransferMessages(transfer.transferId)
    attachmentTransferStore.discard([transfer.transferId], deliveryStore: deliveryStore)
    if let contact = store.visibleContacts.first(where: {
      $0.isDesktopDeviceContact && $0.desktopId == transfer.scope.desktopId
    }) {
      applyPeerAttachmentTransferProgress([
        "transfer_id": transfer.transferId,
        "source_message_id": observation.sourceMessageId,
        "attachment_ordinal": transfer.ordinal,
        "name": transfer.originalName,
        "mime_type": transfer.mimeType,
        "size_bytes": transfer.originalSizeBytes,
        "progress": 0,
        "state": GalaxySSIPeerAttachmentTransferProgress.failed,
        "error_code": observation.errorCode
      ], contact: contact)
    }
    guard let sourceMessageId = Int64(observation.sourceMessageId), sourceMessageId > 0 else {
      scheduleOutboxFlush(after: 0)
      return
    }
    if recordSingleFileDesktopFailure(payload, file: transfer) { scheduleOutboxFlush(after: 0); return }
    _ = connectorResponseBus.publish(AgentConnectorResponse(
      sourceMessageId: sourceMessageId,
      contactId: observation.contactId,
      content: AgentAttachmentDeliveryFailureContract.observation(observation.errorCode),
      conversationId: observation.conversationId,
      turnId: observation.turnId,
      taskId: observation.taskId,
      success: false,
      receivedAtMillis: observation.observedAtMillis,
      deliveryFailureCode: observation.errorCode
    ))
    scheduleOutboxFlush(after: 0)
  }

  func handleDeliveryAck(_ payload: [String: Any]) {
    let acknowledgedIds = [
      GalaxySSILinkDeliveryAckPolicy.transportMessageId(payload: payload),
      GalaxySSILinkDeliveryAckPolicy.clientSourceMessageId(payload: payload)
    ].filter { !$0.isEmpty }
    acknowledgedIds.forEach { messageId in
      deliveryStore.acknowledge(messageId: messageId)
      outboxReceiptWindow.release(messageId)
      if let uuid = UUID(uuidString: messageId) {
        store.appendDeliveryTrace(uuid, stage: "desktop_broker_ack", detail: "Delivery ACK", status: .delivered)
      }
    }
    wakeOutboxAfterReceipt()
  }

  func publishInboundReceipt(link: ServerLink?, receivedMessageId: String,
                             ciphertextDigest: String? = nil, isReplay: Bool = false) {
    guard let link, !receivedMessageId.isEmpty else { return }
    do {
      if try transportReceiptJournal.enqueue(peerId: link.desktopId, phonePeer: false,
        binding: GalaxySSITransportReceiptJournal.binding(peerId: link.desktopId, routes: link.routes),
        receivedMessageId: receivedMessageId, receivedCiphertextDigest: ciphertextDigest, isReplay: isReplay,
        makeWirePayload: { makeInboundReceiptWire(link: link, receivedMessageId: receivedMessageId) }) {
        wakeTransportReceiptDrain()
      }
    } catch {
      lastError = error.localizedDescription
    }
  }

  private func makeInboundReceiptWire(link: ServerLink, receivedMessageId: String) -> String? {
    let ackPayload: [String: Any] = [
      "type": "delivery_ack",
      "transport_message_id": receivedMessageId,
      "source_message_id": receivedMessageId,
      "delivery_status": "accepted",
      "sender": "system",
      "time": Int64(Date().timeIntervalSince1970 * 1000)
    ]
    let wire: Data?
    if GalaxySSISignalEngine.isAvailable {
      if var encrypted = signalEngine.encrypt(ackPayload, remoteName: link.desktopId) {
        encrypted["message_id"] = receivedMessageId
        encrypted["_client_route_id"] = link.routes.clientRouteId
        wire = try? GalaxySSILinkProtocol.jsonData(encrypted)
      } else {
        wire = nil
      }
    } else if let envelope = try? GalaxySSILinkProtocol.makeEnvelope(
      payload: ackPayload,
      sourceId: store.profile.galaxySSIId,
      targetId: link.desktopId
    ) {
      wire = try? GalaxySSILinkProtocol.jsonData([
        "scheme": "galaxyssi-link-ios-preview",
        "from": store.profile.galaxySSIId,
        "to": link.desktopId,
        "envelope": envelope
      ])
    } else {
      wire = nil
    }
    return wire.map { String(decoding: $0, as: UTF8.self) }
  }

  func publishPhoneContactReceipt(contact: GalaxySSIContact, receivedMessageId: String,
                                  ciphertextDigest: String, verifiedWireHash: String? = nil,
                                  isReplay: Bool = false) {
    guard let routes = contact.opaquePhoneRoutes, !receivedMessageId.isEmpty else { return }
    do {
      if try transportReceiptJournal.enqueue(peerId: contact.id, phonePeer: true,
        binding: GalaxySSITransportReceiptJournal.binding(peerId: contact.id, routes: routes),
        receivedMessageId: receivedMessageId, receivedCiphertextDigest: ciphertextDigest,
        verifiedWireHash: verifiedWireHash, isReplay: isReplay,
        makeWirePayload: {
          makePhoneContactReceiptWire(contact: contact, receivedMessageId: receivedMessageId, verifiedWireHash: verifiedWireHash)
        }) {
        wakeTransportReceiptDrain()
      }
    } catch {
      lastError = error.localizedDescription
    }
  }

  private func makePhoneContactReceiptWire(contact: GalaxySSIContact, receivedMessageId: String,
                                           verifiedWireHash: String?) -> String? {
    var ack: [String: Any]
    if let verifiedWireHash {
      guard let stored = try? MqttDeliveryEnvelope.storedReceipt(messageID: receivedMessageId, wireHash: verifiedWireHash)
      else { return nil }
      ack = stored
      ack["message_id"] = UUID().uuidString
    } else {
      ack = ["type": "delivery_ack", "transport_message_id": receivedMessageId, "delivery_status": "accepted"]
    }
    ack["source_message_id"] = receivedMessageId
    ack["sender"] = "system"
    ack["peer_chat"] = true
    ack["time"] = Int64(Date().timeIntervalSince1970 * 1_000)
    guard let envelope = try? GalaxySSILinkProtocol.makeEnvelope(
      payload: ack,
      sourceId: signalEngine.identity.name,
      targetId: contact.galaxySSIId
    ), let encrypted = signalEngine.encrypt(envelope, remoteName: contact.galaxySSIId),
      let wire = try? GalaxySSILinkProtocol.jsonData(encrypted) else {
      return nil
    }
    return String(decoding: wire, as: UTF8.self)
  }

  func desktopReceiptDigest(for wire: [String: Any], topic: String, link: ServerLink?,
                            computed: String? = nil) -> String? {
    guard wire.string("scheme") == "signal", let link, link.paired, link.routes.receiveWindow.contains(topic),
          wire.string("from") == link.desktopId, wire.string("to") == signalEngine.identity.name else { return nil }
    return computed ?? GalaxySSILinkCiphertextReplayPolicy.digest(wire: wire)
  }

  func transportReceiptReadinessChanged(_ ready: Bool) {
    if ready {
      try? transportReceiptJournal.reconnect()
      wakeTransportReceiptDrain()
    } else {
      transportReceiptDrainTask?.cancel()
      transportReceiptDrainTask = nil
    }
  }

  func wakeTransportReceiptDrain() {
    guard mqttClient.relationshipSubscriptionsReady, transportReceiptDrainTask == nil else { return }
    transportReceiptDrainTask = Task { @MainActor [weak self] in
      guard let self else { return }
      defer { transportReceiptDrainTask = nil }
      while !Task.isCancelled, mqttClient.relationshipSubscriptionsReady {
        for record in transportReceiptJournal.due(limit: 2) {
          guard let work = try? transportReceiptJournal.claim(id: record.id) else { continue }
          guard let (topic, routes) = currentTransportReceiptRoute(work),
                GalaxySSITransportReceiptJournal.binding(peerId: work.peerId, routes: routes) == work.binding,
                let wire = work.wirePayload.data(using: .utf8) else {
            try? transportReceiptJournal.discard(id: work.id)
            continue
          }
          let result = await mqttClient.publishTransportReceipt(topic: topic, payload: wire,
            routes: routes, desktopId: work.phonePeer ? nil : work.peerId) {
            Task { @MainActor [weak self] in
              guard let self else { return }
              try? transportReceiptJournal.acknowledge(
                id: work.id,
                attemptToken: work.attemptToken
              )
              wakeTransportReceiptDrain()
            }
          }
          if !result.accepted { break }
        }
        guard let next = transportReceiptJournal.nextDueMillis else { return }
        let now = Int64(Date().timeIntervalSince1970 * 1_000)
        try? await Task.sleep(nanoseconds: UInt64(max(250, next - now)) * 1_000_000)
      }
    }
  }

  private func currentTransportReceiptRoute(
    _ record: GalaxySSITransportReceiptRecord
  ) -> (String, GalaxySSILinkRoutes)? {
    if record.phonePeer {
      guard let contact = store.contact(id: record.peerId),
            contact.isCommunicable,
            let routes = contact.opaquePhoneRoutes else { return nil }
      return (routes.upTopic, routes)
    }
    guard let link = store.serverLinks.first(where: { $0.paired && $0.desktopId == record.peerId }) else {
      return nil
    }
    return (link.routes.controlTopic, link.routes)
  }
}
