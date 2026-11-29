import Foundation
import os

private struct MqttTimedIngress {
  let ingress: MqttAuthenticatedIngress
  let queued = MqttInboundDebugTiming.start(.queue)
}

// Owns one journal-backed Signal engine and one broker configuration. The application
// supplies durable projections and the foreground/recovery cadence; it owns migration.
@MainActor
final class MqttBusinessTransportRuntime {
  struct Peer {
    let binding: MqttPeerBinding
    let remoteSignalName: String
  }

  private let pool: GalaxySSIMqttBrokerPool
  private let routes: MqttPeerRoutes
  private let dispatcher: MqttDeliveryDispatch
  private let journal: MqttSignalStateJournal
  private let sends: MqttBusinessSendDrain
  private let receipts: MqttBusinessReceipts
  private let completions: MqttBusinessDeliveryDrain
  private let receiptRetry = MqttReceiptRetry()
  private let chunkFeedback = MqttChunkFeedback()
  private let privateReports = GalaxySSIHealthReportCodexExchange()
  private let projectInbound: @MainActor (MqttBusinessInbox.Pending) async throws -> Void
  private let monotonic: () -> Int64
  private let onFailure: @MainActor (Error) -> Void
  let engine: GalaxySSISignalEngine

  private var identities: [MqttBusinessIdentity] = []
  private var remoteNames: [String: String] = [:]
  private var inboxCursor = ""
  private var ingressTask: Task<Void, Never>?
  private var started = false
  private var stopped = false
  private var polling = false
  private var peerChatProjection: MqttPeerChatProjection?
  private var configuredDirectPeers: [Peer] = []
  private var configuredDirectRoutes: [String: GalaxySSILinkRoutes] = [:]
  private var directConfiguration: MqttBrokerPathConfiguration?
  private var incomingAttachments: AgentIncomingAttachmentTransferStore?
  private var outgoingAttachments: AgentOutboundAttachmentTransferStore?
  private var outgoingBlobs: AgentBlobOutgoingCoordinator?
  private var desktopArtifacts: AgentDesktopArtifactStore?
  private var lastArtifactRecoveryScan: Int64?
  private var desktopConnector: MqttDesktopConnectorProjection?
  private var receiveDesktopRevocation: (@MainActor (MqttPeerChatProjection.Destination) throws -> Void)?
  private var revokingScopes: Set<String> = []
  private var receiveDesktopBlobControl: (@MainActor ([String: Any], MqttPeerChatProjection.Destination, MqttBusinessIdentity) async throws -> Void)?
  private var evidenceQueries = AgentDesktopEvidenceQueries<MqttBusinessIdentity>()
  private final class LogicalReceiptWire { var payload: [String: Any]? }
  private enum DesktopPeerArtifactPending: Error { case awaitingChunks }
  private let attachmentQueue = DispatchQueue(label: "galaxyssi.mqtt.peer-attachments", qos: .utility)

  // The caller must first quiesce legacy Signal, inbox and outbox writers. Once this returns a
  // marker, that account must reopen the new runtime; it must not restart the old sender.
  static func prepareLegacyCutover(journal: MqttSignalStateJournal, legacyOutbox: GalaxySSILinkDeliveryStore,
                                   expectedLocalFingerprint: String, peers: [Peer], defaults: UserDefaults,
                                   secrets: GalaxySSISecretStore,
                                   classify: (PendingLinkMessage) -> MqttMultipathPolicy.Traffic?) throws
    -> MqttSignalStateJournal.LegacyCutover {
    if let existing = try journal.legacyCutover() {
      guard existing.localFingerprint == expectedLocalFingerprint else { throw MqttRouteError.identityChanged }
      return existing
    }
    #if canImport(LibSignalClient)
    let legacy = try GalaxySSISignalProtocolStore.legacyMigrationSnapshot(defaults: defaults, secrets: secrets)
    guard legacy.localFingerprint == expectedLocalFingerprint else { throw MqttRouteError.identityChanged }
    var byTopic: [String: Peer] = [:]
    for peer in peers where peer.binding.enabled {
      try peer.binding.validate()
      guard peer.binding.sender == expectedLocalFingerprint, !peer.remoteSignalName.isBlank,
            legacy.trustedFingerprints["\(peer.remoteSignalName)|1"] == peer.binding.receiver else {
        throw MqttRouteError.identityChanged
      }
      for topic in peer.binding.sendTopics {
        guard byTopic.updateValue(peer, forKey: topic) == nil else { throw MqttRouteError.invalidPayload }
      }
    }
    let queue = try legacyOutbox.outboxMigrationSnapshot(requireDrainedInbox: true)
    let entries = try queue.map { item -> MqttSignalStateJournal.LegacyOutboxEntry in
      guard let peer = byTopic[item.topic], let traffic = classify(item), item.deferredTaskPayload == nil,
            let wire = try JSONSerialization.jsonObject(with: Data(item.wirePayload.utf8)) as? [String: Any],
            wire["scheme"] as? String == "signal", wire["from"] as? String == legacy.localName,
            wire["to"] as? String == peer.remoteSignalName,
            wire["message_id"] == nil || wire["message_id"] as? String == item.messageId,
            wire[MqttDeliveryEnvelope.field] == nil else { throw MqttRouteError.invalidPayload }
      let device = try MqttRouteProtocol.integer(wire, "device_id")
      guard (1...127).contains(device),
            legacy.trustedFingerprints["\(peer.remoteSignalName)|\(device)"] == peer.binding.receiver
      else { throw MqttRouteError.identityChanged }
      return .init(identity: try MqttBusinessIdentity(peer.binding), message: item, traffic: traffic)
    }
    return try journal.activateLegacy(localFingerprint: expectedLocalFingerprint, signalState: legacy.state, entries: entries)
    #else
    throw MqttDeliveryDispatch.Failure.unavailable
    #endif
  }

  static func canCutOver(_ destinations: [MqttPeerChatProjection.Destination], serverLinks: [ServerLink],
                         phoneRoutes: [GalaxySSILinkRoutes], hasPendingPairing: Bool) -> Bool {
    guard !hasPendingPairing, !destinations.isEmpty,
          Set(destinations.map { $0.peer.binding.scope }).count == destinations.count,
          Set(destinations.map(\.routes)).count == destinations.count,
          serverLinks.allSatisfy(\.paired),
          Set(serverLinks.map(\.desktopId)).count == serverLinks.count,
          destinations.filter(\.desktop).count == serverLinks.count,
          destinations.filter({ !$0.desktop }).count == phoneRoutes.count,
          Set(destinations.filter({ !$0.desktop }).map(\.routes)) == Set(phoneRoutes) else { return false }
    return serverLinks.allSatisfy { link in
      destinations.contains { $0.desktop && $0.peer.remoteSignalName == link.desktopId && $0.routes == link.routes }
    }
  }

  init(profileName: String, journal: MqttSignalStateJournal, routeState: MqttRouteState,
       defaults: UserDefaults = .standard, secrets: GalaxySSISecretStore = KeychainSecretStore.shared,
       pool: GalaxySSIMqttBrokerPool = .init(),
       wall: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1_000) },
       monotonic: @escaping () -> Int64 = { Int64(ProcessInfo.processInfo.systemUptime * 1_000) },
       projectInbound: @escaping @MainActor (MqttBusinessInbox.Pending) async throws -> Void,
       projectCompletion: @escaping @MainActor (MqttDeliveryCompletions.Event) async throws -> Void,
       onFailure: @escaping @MainActor (Error) -> Void = { _ in }) throws {
    guard GalaxySSISignalEngine.isAvailable else { throw MqttDeliveryDispatch.Failure.unavailable }
    self.journal = journal
    self.pool = pool
    self.monotonic = monotonic
    self.projectInbound = projectInbound
    self.onFailure = onFailure
    let engine = try GalaxySSISignalEngine(profileName: profileName, journal: journal, defaults: defaults, secrets: secrets)
    if let cutover = try journal.legacyCutover(), cutover.localFingerprint != engine.identity.fingerprint {
      throw MqttRouteError.identityChanged
    }
    self.engine = engine
    let routes = MqttPeerRoutes(pool: pool, persistence: routeState, wall: wall, now: monotonic,
      onFailure: { _, error in Task { @MainActor in onFailure(error) } })
    self.routes = routes
    let dispatcher = pool.makeDeliveryDispatcher(brokerCompleted: { _, _ in }, now: monotonic)
    self.dispatcher = dispatcher
    let date = { Date(timeIntervalSince1970: Double(wall()) / 1_000) }
    sends = MqttBusinessSendDrain(outbox: journal.outbox, routes: routes, dispatcher: dispatcher,
      chunks: journal.outgoingChunks, engine: engine, now: date)
    let receipts = MqttBusinessReceipts(routes: routes, outbox: journal.outbox, dispatcher: dispatcher, now: date)
    self.receipts = receipts
    completions = MqttBusinessDeliveryDrain(journal: journal, receipts: receipts, routes: routes, now: wall,
      apply: { try await projectCompletion($0) })
  }

  convenience init(peerChatStore store: GalaxySSIStore, localFingerprint: String,
                   journal: MqttSignalStateJournal, routeState: MqttRouteState,
                   pool: GalaxySSIMqttBrokerPool = .init(),
                   incomingAttachments: AgentIncomingAttachmentTransferStore = .init(),
                   outgoingAttachments: AgentOutboundAttachmentTransferStore = .init(),
                   outgoingBlobs: AgentBlobOutgoingCoordinator? = nil,
                   desktopArtifacts: AgentDesktopArtifactStore? = nil,
                   desktopConnector: MqttDesktopConnectorProjection? = nil,
                   receiveDesktopBlobControl: (@MainActor ([String: Any], MqttPeerChatProjection.Destination, MqttBusinessIdentity) async throws -> Void)? = nil,
                   receiveDesktopRevocation: (@MainActor (MqttPeerChatProjection.Destination) throws -> Void)? = nil,
                   onFailure: @escaping @MainActor (Error) -> Void = { _ in }) throws {
    guard let cutover = try journal.legacyCutover(), cutover.localFingerprint == localFingerprint else {
      throw MqttDeliveryDispatch.Failure.unavailable
    }
    let projection = MqttPeerChatProjection(store: store, localFingerprint: localFingerprint)
    try self.init(profileName: store.profile.galaxySSIId, journal: journal, routeState: routeState,
      defaults: store.defaults, secrets: store.secrets, pool: pool,
      projectInbound: { _ = try projection.projectInbound($0) },
      projectCompletion: { event in
        if let desktopConnector, let target = try projection.currentDestination(event.identity), target.desktop {
          if !event.attachmentTransferID.isEmpty,
             [MqttMultipathPolicy.Traffic.control.rawValue, MqttMultipathPolicy.Traffic.chunk.rawValue].contains(event.traffic) { return }
          if target.contactId != event.contactID {
            try desktopConnector.projectCompletion(event, target: target)
          } else if event.traffic != MqttMultipathPolicy.Traffic.control.rawValue ||
                      !event.sourceMessageID.isEmpty || !event.attachmentTransferID.isEmpty {
            try projection.projectCompletion(event)
          }
        } else {
          try projection.projectCompletion(event)
        }
      }, onFailure: onFailure)
    guard engine.identity.fingerprint == localFingerprint else { throw MqttRouteError.identityChanged }
    peerChatProjection = projection
    self.incomingAttachments = incomingAttachments
    self.outgoingAttachments = outgoingAttachments
    self.outgoingBlobs = outgoingBlobs
    self.desktopArtifacts = desktopArtifacts
    self.desktopConnector = desktopConnector
    self.receiveDesktopBlobControl = receiveDesktopBlobControl
    self.receiveDesktopRevocation = receiveDesktopRevocation
  }

  func startDirectPeerChat(configuration: MqttBrokerPathConfiguration) throws {
    guard let projection = peerChatProjection else { throw MqttDeliveryDispatch.Failure.unavailable }
    let destinations = projection.currentDestinations()
    guard Set(destinations.map { $0.peer.binding.scope }).count == destinations.count else {
      throw MqttRouteError.identityChanged
    }
    let peers = destinations.map(\.peer)
    try start(configuration: configuration, peers: peers)
    configuredDirectPeers = peers
    configuredDirectRoutes = Dictionary(uniqueKeysWithValues: destinations.map { ($0.peer.binding.scope, $0.routes) })
    directConfiguration = configuration
  }

  var hasReadyPeer: Bool { started && !stopped && identities.contains { routes.isReady(scope: $0.scope) } }

  func isDesktopRevoking(_ desktopID: String) -> Bool {
    revokingScopes.contains { remoteNames[$0] == desktopID }
  }

  func enqueueDirectPeerText(messageId: UUID, contactId: String, messageKind: String = "",
                             durationMillis: Int64 = 0) throws -> MqttBusinessOutbox.Entry {
    guard let projection = peerChatProjection else { throw MqttDeliveryDispatch.Failure.unavailable }
    try refreshDirectPeerBindings()
    let request = try projection.outgoingRequest(for: messageId, contactId: contactId,
      messageKind: messageKind, durationMillis: durationMillis)
    guard let entry = try enqueue([request]).first else { throw MqttRouteError.invalidPayload }
    return entry
  }

  func enqueueDirectPeerAttachments(messageId: UUID, contactId: String,
                                    attachments: [AgentPreparedOutboundAttachment], messageKind: String = "",
                                    durationMillis: Int64 = 0, blobTransfers: Set<String> = []) throws -> MqttBusinessOutbox.Entry {
    guard let projection = peerChatProjection, !attachments.isEmpty, started, !stopped else {
      throw MqttDeliveryDispatch.Failure.unavailable
    }
    try refreshDirectPeerBindings()
    let requests = try projection.outgoingRequests(for: messageId, contactId: contactId, attachments: attachments,
      messageKind: messageKind, durationMillis: durationMillis, blobTransfers: blobTransfers)
    guard let body = requests.last else { throw MqttRouteError.invalidPayload }
    if let existing = try routes.withOutgoing(identity: body.identity, topics: [body.topic], commit: {
      try journal.outbox.entry(identity: body.identity, messageID: body.messageID)
    }) {
      guard try body.matchesIntent(existing.requestHash, storedTopic: existing.message.topic),
            body.matches(existing.message, allowRotatedTopic: true) else {
        throw MqttChunkStorageError.corruptState
      }
      return existing
    }
    guard let entry = try enqueue(requests).last else { throw MqttRouteError.invalidPayload }
    return entry
  }

  func enqueueDesktopConnectorRequest(_ payload: [String: Any], desktopId: String,
                                      attachments: [AgentPreparedOutboundAttachment] = [], blobTransfers: Set<String> = [],
                                      ownerContactID: String? = nil) throws -> MqttBusinessOutbox.Entry {
    guard let projection = peerChatProjection, let desktopConnector else { throw MqttDeliveryDispatch.Failure.unavailable }
    try refreshDirectPeerBindings()
    let matches = projection.store.contacts.compactMap { projection.destination(for: $0) }.filter {
      $0.desktop && $0.peer.remoteSignalName == desktopId
    }
    guard matches.count == 1, let target = matches.first else { throw MqttRouteError.identityChanged }
    let requests = try desktopConnector.outgoingRequests(payload, target: target, attachments: attachments,
      blobTransfers: blobTransfers, ownerContactID: ownerContactID)
    guard let entry = try enqueue(requests).last else { throw MqttRouteError.invalidPayload }
    return entry
  }

  func enqueueDesktopBlobControl(_ payload: [String: Any], desktopId: String) throws {
    guard let projection = peerChatProjection else { throw MqttDeliveryDispatch.Failure.unavailable }
    try refreshDirectPeerBindings()
    let candidates = projection.currentDestinations().filter {
      $0.desktop && $0.peer.remoteSignalName == desktopId && $0.routeId == payload.string("client_route_id")
    }
    guard candidates.count == 1, let target = candidates.first else { throw MqttRouteError.identityChanged }
    let request = try payload.string("type") == AgentBlobArtifactContract.receiptType
      ? MqttPeerChatProjection.desktopBlobReceiptRequest(payload, target: target)
      : MqttPeerChatProjection.desktopBlobCapabilityRequest(payload, target: target)
    try enqueueExactControl(request)
  }

  func enqueueDesktopConnectorCancellation(_ payload: [String: Any], desktopId: String) throws {
    guard started, !stopped, let projection = peerChatProjection, let desktopConnector
    else { throw MqttDeliveryDispatch.Failure.unavailable }
    try refreshDirectPeerBindings()
    let matches = projection.currentDestinations().filter {
      $0.desktop && $0.peer.remoteSignalName == desktopId && $0.routeId == payload.string("client_route_id") &&
        !revokingScopes.contains($0.peer.binding.scope)
    }
    guard matches.count == 1, let target = matches.first else { throw MqttRouteError.identityChanged }
    try enqueueExactControl(desktopConnector.outgoingCancellation(payload, target: target))
  }

  func publishScopedMemberRecallResult(_ payload: [String: Any], link: ServerLink,
      valid: () -> Bool) async throws -> Bool {
    guard started, !stopped, valid(), let projection = peerChatProjection,
      AgentScopedMemberRecall.acceptsResponse(payload) else { return false }
    try refreshDirectPeerBindings()
    let matches = projection.currentDestinations().filter {
      $0.desktop && $0.peer.remoteSignalName == link.desktopId && $0.routes == link.routes &&
        !revokingScopes.contains($0.peer.binding.scope)
    }
    guard matches.count == 1, let target = matches.first,
      payload.string("client_route_id") == target.routeId else { return false }
    var response = payload
    response["message_id"] = UUID().uuidString
    let request = try MqttSignalSendRequest(identity: MqttBusinessIdentity(target.peer.binding), payload: response,
      remoteName: link.desktopId, topic: target.peer.binding.sendTopic, clientRouteID: target.routeId,
      traffic: .control, contactID: payload.string("contact_id"))
    let wire = try routes.withOutgoing(identity: request.identity, topics: [request.topic]) {
      try engine.makeScopedMemberRecallResultWire(request)
    }
    guard valid(), !stopped else { return false }
    return await routes.publishTransientControl(topic: request.topic, wire: wire, secret: target.peer.binding.secret).accepted
  }

  private func desktopBlobDestination(_ attachment: AgentPreparedOutboundAttachment) throws -> MqttPeerChatProjection.Destination {
    guard started, !stopped, let projection = peerChatProjection else { throw MqttDeliveryDispatch.Failure.unavailable }
    try refreshDirectPeerBindings()
    let matches = projection.currentDestinations().filter {
      $0.desktop && $0.peer.remoteSignalName == attachment.scope.desktopId && $0.routeId == attachment.scope.clientRouteId
    }
    guard matches.count == 1, let target = matches.first, !revokingScopes.contains(target.peer.binding.scope)
    else { throw MqttRouteError.identityChanged }
    return target
  }

  func journalBlobDisposition(_ attachment: AgentPreparedOutboundAttachment, binding: String) throws
    -> AgentBlobOutgoingCoordinator.JournalDisposition {
    let target = try desktopBlobDestination(attachment)
    let identity = try MqttBusinessIdentity(target.peer.binding)
    guard identity.binding == binding, let source = attachment.scope.clientMessageId,
          let bodyID = MqttAttachmentBodyIdentity.bodyID(source: source, taskID: attachment.scope.taskId),
          let projection = peerChatProjection else { return .retire }
    return try routes.withIdentity(identity) {
      guard let body = try journal.outbox.entry(identity: identity, messageID: bodyID) else {
        if try journal.outbox.completions.event(identity: identity, messageID: bodyID) != nil { return .retire }
        if let sourceID = UUID(uuidString: source), let message = projection.store.persistedOutboundTransportSource(id: sourceID) {
          return message.deliveryStatus == .failed ? .retire : .wait
        }
        if UUID(uuidString: source) == nil {
          return desktopConnector?.isCurrentManagedAttachmentSource(contactID: attachment.scope.contactId, source: source, target: target) == true ? .wait : .retire
        }
        return desktopConnector?.isCurrentSendOwner(contactID: attachment.scope.contactId, source: source, target: target) == true
          ? .wait : .retire
      }
      guard body.message.clientSourceMessageId == source,
            body.message.blockedByAttachmentTransferIds.contains(attachment.transferId),
            let request = body.deferredRequest, request.blobAttachmentDependencies?.contains(attachment.transferId) == true,
            try queuedAttachmentOwner(attachment, body: request, target: target, projection: projection)?.maySend == true
      else { return .retire }
      return .upload
    }
  }

  func expireFileRetry(_ file: AgentPreparedOutboundAttachment) throws {
    let target = try desktopBlobDestination(file)
    let identity = try MqttBusinessIdentity(target.peer.binding)
    try routes.withIdentity(identity) { try journal.expireFileRetry(identity: identity, transfer: file) }
  }

  func enqueueDesktopBlobOffer(_ payload: [String: Any], attachment: AgentPreparedOutboundAttachment) throws {
    let target = try desktopBlobDestination(attachment)
    let identity = try MqttBusinessIdentity(target.peer.binding)
    guard try journalBlobDisposition(attachment, binding: identity.binding) == .upload else {
      throw MqttRouteError.identityChanged
    }
    try enqueueExactControl(MqttPeerChatProjection.desktopBlobOfferRequest(payload, attachment: attachment,
      target: target, peerChat: attachment.scope.contactId == target.peer.remoteSignalName))
  }

  private func queuedAttachmentOwner(_ transfer: AgentPreparedOutboundAttachment, body: MqttSignalSendRequest,
                                    target: MqttPeerChatProjection.Destination, projection: MqttPeerChatProjection) throws
    -> MqttDesktopConnectorProjection.TaskOwner? {
    guard body.attachmentDependencies.contains(transfer.transferId) else { throw MqttRouteError.invalidPayload }
    if body.contactID == target.contactId {
      guard let sourceID = UUID(uuidString: body.sourceMessageID),
            projection.matches(transfer, target: target, source: body.sourceMessageID) else { throw MqttRouteError.identityChanged }
      return projection.store.persistedMessage(id: sourceID, contactId: target.contactId)
        .map { .init(message: $0) }
    }
    guard target.desktop, let desktopConnector else { throw MqttRouteError.identityChanged }
    return try desktopConnector.attachmentOwner(transfer, body: body, target: target)
  }

  private func enqueueExactControl(_ request: MqttSignalSendRequest) throws {
    do {
      guard try enqueue([request]).count == 1 else { throw MqttChunkStorageError.corruptState }
    } catch MqttChunkStorageError.alreadyDelivered {
      guard let event = try journal.outbox.completions.event(identity: request.identity, messageID: request.messageID),
            try request.matchesIntent(event.requestHash, storedTopic: event.topic) else {
        throw MqttChunkStorageError.corruptState
      }
    }
  }

  // Only the topic window may change in place. Approval and relationship material stay pinned.
  func refreshDirectPeerBindings() throws {
    guard let projection = peerChatProjection, started, !stopped, !configuredDirectPeers.isEmpty else { return }
    let current = Dictionary(grouping: projection.currentDestinations(), by: { $0.peer.binding.scope })
    let retained = try configuredDirectPeers.compactMap { peer -> Peer? in
      guard let matches = current[peer.binding.scope], matches.count == 1, let match = matches.first else { return nil }
      guard let original = configuredDirectRoutes[peer.binding.scope], match.routes == original,
            match.peer.remoteSignalName == peer.remoteSignalName,
            try MqttBusinessIdentity(match.peer.binding) == MqttBusinessIdentity(peer.binding) else { return nil }
      return match.peer
    }
    guard retained.count != configuredDirectPeers.count ||
          zip(retained, configuredDirectPeers).contains(where: { $0.0.binding != $0.1.binding }) else { return }
    let removed = retained.count != configuredDirectPeers.count
    let retainedIdentities = try retained.map { try MqttBusinessIdentity($0.binding) }
    for identity in identities where !retainedIdentities.contains(identity) {
      chunkFeedback.forget(scope: identity.scope)
    }
    try routes.replace(retained.map(\.binding))
    configuredDirectPeers = retained
    identities = retainedIdentities
    remoteNames = Dictionary(uniqueKeysWithValues: retained.map { ($0.binding.scope, $0.remoteSignalName) })
    if removed, var configuration = directConfiguration {
      let scopes = Set(retained.map(\.binding.scope))
      configuredDirectRoutes = configuredDirectRoutes.filter { scopes.contains($0.key) }
      let approved = Set(configuredDirectRoutes.values)
      configuration.serverLinks = configuration.serverLinks.filter { approved.contains($0.routes) }
      configuration.phoneRoutes = configuration.phoneRoutes.filter { approved.contains($0) }
      directConfiguration = configuration
      routes.synchronize([:])
      pool.connect(configuration)
    }
  }

  func start(configuration: MqttBrokerPathConfiguration, peers: [Peer]) throws {
    guard !started, !stopped else { throw MqttDeliveryDispatch.Failure.unavailable }
    let local = engine.identity.fingerprint
    let configuredRoutes = configuration.serverLinks.filter(\.paired).map(\.routes) + configuration.phoneRoutes
    for peer in peers {
      let binding = peer.binding
      guard binding.sender == local, !peer.remoteSignalName.isBlank,
            configuredRoutes.contains(where: {
              $0.isOpaqueV2Valid && $0.localFingerprint == local && $0.remoteFingerprint == binding.receiver &&
                $0.linkSecret == binding.secret && binding.sendTopics.isSubset(of: $0.sendWindow) &&
                binding.receiveTopics == $0.receiveWindow
            }) else { throw MqttRouteError.identityChanged }
    }
    let identities = try peers.filter { $0.binding.enabled }.map { try MqttBusinessIdentity($0.binding) }
    try routes.replace(peers.map(\.binding))
    self.identities = identities
    remoteNames = Dictionary(uniqueKeysWithValues: peers.map { ($0.binding.scope, $0.remoteSignalName) })
    var captured: AsyncStream<MqttTimedIngress>.Continuation?
    let ingressStream = AsyncStream<MqttTimedIngress>(bufferingPolicy: .bufferingOldest(32)) { captured = $0 }
    guard let continuation = captured else { throw MqttDeliveryDispatch.Failure.unavailable }
    pool.onPathState = { [weak routes = self.routes] in routes?.synchronize($0) }
    pool.onAuthenticatedIngress = { ingress in _ = continuation.yield(MqttTimedIngress(ingress: ingress)) }
    ingressTask = Task { [weak self] in
      defer { continuation.finish() }
      for await queued in ingressStream {
        guard !Task.isCancelled, let self, !self.stopped else { return }
        queued.queued.finish()
        let ingress = queued.ingress
        do { try await self.receive(ingress) } catch { self.onFailure(error) }
      }
    }
    started = true
    pool.connect(configuration)
  }

  func transportDiagnostics() async -> MqttTransportDiagnostics {
    guard started, !stopped else { return .unavailable }
    let snapshot = await pool.diagnostics(now: monotonic())
    return started && !stopped ? snapshot : .unavailable
  }

  func enqueue(_ requests: [MqttSignalSendRequest]) throws -> [MqttBusinessOutbox.Entry] {
    guard started, !stopped, requests.allSatisfy({ !revokingScopes.contains($0.identity.scope) })
    else { throw MqttDeliveryDispatch.Failure.unavailable }
    return try routes.enqueue(requests, using: engine)
  }

  func poll(validatedNetwork: Bool) async throws {
    guard started, !stopped, !polling else { return }
    polling = true
    defer { polling = false }
    try Task.checkCancellation()
    try refreshDirectPeerBindings()
    await routes.maintenance()
    guard !stopped else { return }
    await dispatcher.tick()
    await receiptRetry.drain(now: monotonic())
    for send in chunkFeedback.drain(now: monotonic()) { await send() }
    guard !stopped else { return }
    let outbound = try await sends.drain(identities: identities, validatedNetwork: validatedNetwork,
      interactiveFinal: { [weak self] entry in try await self?.isInteractiveConnectorRequest(entry) ?? false }) { [weak self] entry in
      try await self?.authorizeConnectorSend(entry) ?? false
    }
    outbound.failures.forEach { onFailure($0.error) }
    guard !stopped else { return }
    let projected = try await completions.drain()
    projected.failures.forEach { onFailure($0.error) }
    guard !stopped else { return }
    try await drainInbound()
    if !stopped { await pumpDesktopArtifactRecovery() }
    if !stopped { await pumpDesktopRecoveryQueries() }
    if !stopped { pumpDesktopResultReceipts() }
    if !stopped { desktopConnector?.resumeEvidenceJobs?(self) }
  }

  private func isInteractiveConnectorRequest(_ entry: MqttBusinessOutbox.Entry) throws -> Bool {
    guard [MqttMultipathPolicy.Traffic.message.rawValue, MqttMultipathPolicy.Traffic.final.rawValue].contains(entry.traffic),
          entry.message.attachmentTransferId.isEmpty, !entry.message.clientSourceMessageId.isBlank,
          let projection = peerChatProjection, entry.identity.scope.hasPrefix("direct:"),
          let target = try projection.currentDestination(entry.identity), target.desktop,
          target.contactId != entry.message.contactId,
          let contact = projection.store.contact(id: entry.message.contactId), contact.trustState == .verified,
          !contact.isDesktopDeviceContact, contact.deliveryMode.isGalaxySSILinkFamily,
          contact.desktopId == target.peer.remoteSignalName,
          let identity = desktopConnector?.identities.identity(contactId: contact.id, sourceMessageId: entry.message.clientSourceMessageId),
          identity.isComplete, identity.clientRouteId == target.routeId else { return false }
    return try authorizeConnectorSend(entry)
  }

  private func authorizeConnectorSend(_ entry: MqttBusinessOutbox.Entry) throws -> Bool {
    guard !stopped, !revokingScopes.contains(entry.identity.scope) else { return false }
    guard let projection = peerChatProjection, entry.identity.scope.hasPrefix("direct:") else { return true }
    guard let target = try projection.currentDestination(entry.identity) else { return false }
    guard target.desktop, target.contactId != entry.message.contactId else { return true }
    if UUID(uuidString: entry.message.clientSourceMessageId) == nil,
       let registered = desktopConnector?.identities.identity(contactId: entry.message.contactId, sourceMessageId: entry.message.clientSourceMessageId),
       !entry.message.attachmentTransferId.isEmpty || UUID(uuidString: registered.taskId)?.uuidString == entry.message.messageId {
      return desktopConnector?.isCurrentManagedAttachmentSource(contactID: entry.message.contactId,
        source: entry.message.clientSourceMessageId, target: target) == true
    }
    return desktopConnector?.isCurrentSendOwner(contactID: entry.message.contactId,
      source: entry.message.clientSourceMessageId, target: target) == true
  }

  func notifyDesktopRevocation(_ link: ServerLink) async -> Bool {
    guard started, !stopped, let projection = peerChatProjection else { return false }
    do {
      try refreshDirectPeerBindings()
      let matches = projection.currentDestinations().filter {
        $0.desktop && $0.peer.remoteSignalName == link.desktopId && $0.routes == link.routes
      }
      guard matches.count == 1, let target = matches.first else { return false }
      let identity = try MqttBusinessIdentity(target.peer.binding)
      guard revokingScopes.insert(identity.scope).inserted else { return false }
      let request = try MqttPeerChatProjection.desktopRevocationRequest(target: target)
      guard routes.readyForTopic(request.topic) else { return false }
      let wire = try routes.withOutgoing(identity: identity, topics: [request.topic]) {
        try engine.makePairingRevocationWire(request)
      }
      return await routes.publishTransientControl(topic: request.topic, wire: wire, secret: target.peer.binding.secret) == .published
    } catch { return false }
  }

  func finishDesktopRevocation(_ link: ServerLink) throws {
    try refreshDirectPeerBindings()
    guard !configuredDirectPeers.contains(where: { $0.remoteSignalName == link.desktopId }) else {
      throw MqttRouteError.identityChanged
    }
    guard engine.forgetRemote(remoteName: link.desktopId) else { throw MqttChunkStorageError.databaseFailure }
    revokingScopes.formIntersection(configuredDirectPeers.map { $0.binding.scope })
  }

  private func evidenceDestination(_ binding: AgentDesktopReplyBinding,
      diagnose: (AgentDesktopEvidenceQueryTrace.Stage) -> Void = { _ in }) -> MqttPeerChatProjection.Destination? {
    guard started, !stopped, let projection = peerChatProjection else { diagnose(.transportDisconnected); return nil }
    guard !isDesktopRevoking(binding.desktopId) else { diagnose(.desktopUnpaired); return nil }
    let links = projection.store.serverLinks.filter { $0.desktopId == binding.desktopId }
    guard !links.isEmpty else { diagnose(.desktopUnavailable); return nil }
    let paired = links.filter(\.paired)
    guard !paired.isEmpty else { diagnose(.desktopUnpaired); return nil }
    guard paired.count == 1, paired.first?.routes.clientRouteId == binding.identity.clientRouteId else {
      diagnose(.staleRoute)
      return nil
    }
    guard let contact = projection.store.contact(id: binding.contactId), contact.id == binding.contactId,
          contact.isCommunicable, !contact.isDesktopDeviceContact, contact.desktopId == binding.desktopId,
          contact.deliveryMode.isGalaxySSILinkFamily, contact.connectorAgentId == binding.agentId else {
      diagnose(.contactChanged)
      return nil
    }
    guard engine.hasSession(remoteName: binding.desktopId) else { diagnose(.signalUnavailable); return nil }
    let matches = projection.store.contacts.compactMap { projection.destination(for: $0) }.filter {
      $0.desktop && $0.peer.remoteSignalName == binding.desktopId && $0.routeId == binding.identity.clientRouteId
    }
    guard matches.count == 1, let target = matches.first,
          let identity = try? MqttBusinessIdentity(target.peer.binding) else {
      diagnose(.routeNotReady)
      return nil
    }
    let topic = target.peer.binding.sendTopic
    guard (try? routes.withIdentity(identity) { routes.readyForTopic(topic) }) == true else {
      diagnose(.blockedRoute(routes.blockedReason(topic: topic)))
      return nil
    }
    return target
  }

  func canQueryDesktopEvidence(_ request: AgentDesktopToolEvidenceWire.Request) -> Bool {
    let started = AgentDesktopEvidenceQueryTrace.now
    return evidenceDestination(request.binding) { stage in
      AgentDesktopEvidenceQueryTrace.record(stage, nonce: request.nonce, started: started)
    } != nil
  }

  private func publishPrivateReport(_ request: GalaxySSIHealthReportCodex.Request, payload: [String: Any]) async -> Bool {
    guard !stopped, let binding = request.evidenceBinding else { return false }
    do {
      try refreshDirectPeerBindings()
      guard let target = evidenceDestination(binding),
            GalaxySSIHealthReportCodex.acceptsOutgoing(payload, desktop: target.peer.remoteSignalName, route: target.routeId)
      else { return false }
      let outgoing = try MqttSignalSendRequest(identity: MqttBusinessIdentity(target.peer.binding), payload: payload,
        remoteName: target.peer.remoteSignalName, topic: target.peer.binding.sendTopic, clientRouteID: target.routeId,
        traffic: .control, contactID: request.target.route.connector.contactId)
      let wire = try routes.withOutgoing(identity: outgoing.identity, topics: [outgoing.topic]) {
        try engine.makePrivateHealthReportWire(outgoing)
      }
      return await routes.publishTransientControl(topic: outgoing.topic, wire: wire, secret: target.peer.binding.secret).accepted
    } catch { return false }
  }

  func transcribePrivateHealthReport(_ request: GalaxySSIHealthReportCodex.Request, jpeg: Data,
      instructions: String, published: () -> Void, valid: () -> Bool) async throws -> String {
    try Task.checkCancellation()
    guard valid() else { throw MqttRouteError.identityChanged }
    guard started, !stopped, let binding = request.evidenceBinding else { throw GalaxySSIHealthReportDelivery.Problem.notSent }
    let payload = try request.payload(jpeg: jpeg, instructions: instructions)
    try privateReports.begin(request)
    var sent = false
    var completed = false
    defer {
      let terminal = privateReports.outcome(request) != nil
      privateReports.finish(request)
      if sent, !completed, !terminal {
        Task { @MainActor [weak self] in _ = await self?.publishPrivateReport(request, payload: request.cancellation) }
      }
    }
    let text = try await GalaxySSIHealthReportDelivery.receive(publish: {
      let waiting = DispatchTime.now().uptimeNanoseconds
      while evidenceDestination(binding) == nil {
        try Task.checkCancellation()
        guard valid(), !stopped else { throw MqttRouteError.identityChanged }
        guard DispatchTime.now().uptimeNanoseconds - waiting < 12_000_000_000 else { return false }
        try refreshDirectPeerBindings()
        try await Task.sleep(nanoseconds: 200_000_000)
      }
      try Task.checkCancellation()
      guard valid(), !stopped else { throw MqttRouteError.identityChanged }
      let accepted = await publishPrivateReport(request, payload: payload)
      if accepted && !sent { sent = true; published() }
      return accepted
    }, probe: {
      try await probePrivateReportAdmission(request, valid: valid)
    }, outcome: { privateReports.outcome(request) }, valid: { valid() && !stopped })
    completed = true
    return text
  }

  private func probePrivateReportAdmission(_ request: GalaxySSIHealthReportCodex.Request,
      valid: () -> Bool) async throws -> GalaxySSIHealthReportDelivery.Admission {
    let waiting = DispatchTime.now().uptimeNanoseconds
    guard let nonce = privateReports.beginAdmission(request, now: waiting) else { return .unknown }
    defer { privateReports.finishAdmission(request, nonce: nonce) }
    guard let payload = request.admissionQuery(nonce: nonce), let binding = request.evidenceBinding else { return .unknown }
    do {
      try Task.checkCancellation()
      guard valid(), !stopped else { throw MqttRouteError.identityChanged }
      try refreshDirectPeerBindings()
      guard let target = evidenceDestination(binding),
            request.acceptsAdmissionQuery(payload, nonce: nonce, desktop: target.peer.remoteSignalName, route: target.routeId)
      else { return .unknown }
      let outgoing = try MqttSignalSendRequest(identity: MqttBusinessIdentity(target.peer.binding), payload: payload,
        remoteName: target.peer.remoteSignalName, topic: target.peer.binding.sendTopic, clientRouteID: target.routeId,
        traffic: .control, contactID: request.target.route.connector.contactId)
      let wire = try routes.withOutgoing(identity: outgoing.identity, topics: [outgoing.topic]) {
        try engine.makeRecoveryQueryWire(outgoing)
      }
      guard await routes.publishTransientControl(topic: outgoing.topic, wire: wire, secret: target.peer.binding.secret).accepted else { return .unknown }
    } catch is CancellationError { throw CancellationError() }
    catch { guard valid(), !stopped else { throw MqttRouteError.identityChanged }; return .unknown }
    while DispatchTime.now().uptimeNanoseconds - waiting < 8_000_000_000 {
      try Task.checkCancellation()
      guard valid(), !stopped else { throw MqttRouteError.identityChanged }
      if privateReports.outcome(request) != nil { return .unknown }
      if let admission = privateReports.admission(request, nonce: nonce) { return admission }
      try await Task.sleep(nanoseconds: 200_000_000)
    }
    return .unknown
  }

  func queryDesktopEvidence(_ request: AgentDesktopToolEvidenceWire.Request,
                            payload: AgentMcpJSONObject,
                            timeoutNanoseconds: UInt64 = 8_000_000_000) async -> AgentDesktopEvidenceReply? {
    let traceStarted = AgentDesktopEvidenceQueryTrace.now
    func trace(_ stage: AgentDesktopEvidenceQueryTrace.Stage) {
      AgentDesktopEvidenceQueryTrace.record(stage, nonce: request.nonce, started: traceStarted)
    }
    guard !Task.isCancelled else { return nil }
    guard let connector = desktopConnector else { trace(.queryUnavailable); return nil }
    do {
      try refreshDirectPeerBindings()
      guard let target = evidenceDestination(request.binding, diagnose: trace) else { return nil }
      guard let next = evidenceQueries.begin(request, payload: payload, transport: try MqttBusinessIdentity(target.peer.binding),
        now: traceStarted) else { trace(.queryUnavailable); return nil }
      if case .retained(let reply) = next { return reply }
      guard case .waiting(let ticket) = next else { return nil }
      var retain = false
      defer { evidenceQueries.finish(ticket, retainAfterTimeout: retain) }
      guard let object = try JSONSerialization.jsonObject(with: Data(AgentMcpJSONCodec.stringify(ticket.payload).utf8)) as? [String: Any]
      else { return nil }
      let outgoing = try connector.evidenceQueryRequest(ticket.request, payload: object, target: target)
      let wire = try routes.withOutgoing(identity: outgoing.identity, topics: [outgoing.topic]) {
        try engine.makeRecoveryQueryWire(outgoing)
      }
      trace(.publishStarted)
      let started = DispatchTime.now().uptimeNanoseconds
      guard await routes.publishTransientControl(topic: outgoing.topic, wire: wire, secret: target.peer.binding.secret).accepted,
            !stopped, !Task.isCancelled
      else { trace(.publishRejected); return nil }
      trace(.publishAccepted)
      let spent = DispatchTime.now().uptimeNanoseconds - started
      let remaining = timeoutNanoseconds > spent ? timeoutNanoseconds - spent : 0
      let timer = Task { @MainActor [weak self] in
        do { try await Task.sleep(nanoseconds: remaining) } catch { return }
        self?.evidenceQueries.timeout(ticket, now: AgentDesktopEvidenceQueryTrace.now)
      }
      defer { timer.cancel() }
      for await reply in ticket.stream {
        guard !stopped, !Task.isCancelled else { return nil }
        return reply
      }
      retain = !stopped && !Task.isCancelled
      if retain { trace(.timedOut) }
    } catch { trace(.publishRejected); onFailure(error) }
    return nil
  }

  private func pumpDesktopRecoveryQueries() async {
    guard let projection = peerChatProjection, let connector = desktopConnector,
          let recoveryQueries = connector.recoveryQueries else { return }
    let destinations = Dictionary(grouping: projection.store.contacts.compactMap { projection.destination(for: $0) }
      .filter(\.desktop), by: { $0.peer.remoteSignalName })
    let work = recoveryQueries { binding in
      guard let targets = destinations[binding.desktopId], targets.count == 1, let target = targets.first,
            target.routeId == binding.identity.clientRouteId,
            !revokingScopes.contains(target.peer.binding.scope),
            let identity = try? MqttBusinessIdentity(target.peer.binding) else { return false }
      return (try? routes.withIdentity(identity) { routes.readyForTopic(target.peer.binding.sendTopic) }) == true
    }
    for payload in work {
      guard !stopped, !Task.isCancelled else { return }
      do {
        try refreshDirectPeerBindings()
        guard let targets = destinations[payload.string("desktop_id")], targets.count == 1,
              let target = targets.first, !revokingScopes.contains(target.peer.binding.scope) else { continue }
        let request = try connector.recoveryQueryRequest(payload, target: target)
        let wire = try routes.withOutgoing(identity: request.identity, topics: [request.topic]) {
          try engine.makeRecoveryQueryWire(request)
        }
        _ = await routes.publishTransientControl(topic: request.topic, wire: wire, secret: target.peer.binding.secret)
      } catch { onFailure(error) }
    }
  }

  private func pumpDesktopResultReceipts() {
    guard let projection = peerChatProjection, let connector = desktopConnector,
          let recovery = connector.resultRecovery?() else { return }
    let now = Int64(Date().timeIntervalSince1970 * 1_000)
    let destinations = Dictionary(grouping: projection.store.contacts.compactMap { projection.destination(for: $0) }
      .filter(\.desktop), by: { $0.peer.remoteSignalName })
    for work in recovery.receipts.due(nowMillis: now) {
      guard let targets = destinations[work.receipt.desktopId], targets.count == 1, let target = targets.first else { continue }
      do {
        if work.state == .confirmed {
          try connector.validateResultReceipt(work.receipt, target: target)
          try routes.withIdentity(MqttBusinessIdentity(target.peer.binding)) { _ = recovery.cleanup(work.receipt) }
          continue
        }
        let request = try connector.resultReceiptRequest(work, target: target)
        try routes.withOutgoing(identity: request.identity, topics: [request.topic]) {
          if let event = try journal.outbox.completions.event(identity: request.identity, messageID: request.messageID) {
            guard try request.matchesIntent(event.requestHash, storedTopic: event.topic) else { throw MqttChunkStorageError.corruptState }
            _ = recovery.receipts.claim(work, nowMillis: now)
          } else if let existing = try journal.outbox.entry(identity: request.identity, messageID: request.messageID) {
            guard try request.matchesIntent(existing.requestHash, storedTopic: existing.message.topic) else {
              throw MqttChunkStorageError.corruptState
            }
          } else {
            _ = try enqueue([request])
          }
        }
      } catch { onFailure(error) }
    }
  }

  func stop() async {
    guard !stopped else { return }
    stopped = true
    privateReports.removeAll()
    evidenceQueries.removeAll()
    let worker = ingressTask
    worker?.cancel()
    ingressTask = nil
    pool.disconnect()
    routes.synchronize([:])
    await sends.close()
    await completions.close()
    await dispatcher.close()
    await receiptRetry.clear()
    chunkFeedback.clear()
    await worker?.value
  }

  private func receive(_ ingress: MqttAuthenticatedIngress) async throws {
    let timing = MqttInboundDebugTiming.start(.handle)
    defer { timing.finish() }
    try refreshDirectPeerBindings()
    let received = try await routes.receive(ingress)
    guard !stopped, !received.handled, let packet = received.packet else { return }
    if packet.payload["type"] as? String == MqttDeliveryEnvelope.receiptType {
      _ = try await receipts.accept(packet)
      return
    }
    guard let remoteName = remoteNames[packet.scope] else { return }
    switch packet.payload["type"] as? String {
    case MqttChunkReceipts.state:
      try routes.acceptChunkState(packet, chunks: journal.outgoingChunks)
      return
    case MqttChunkReceipts.probe:
      try await receiveChunks(packet, remoteName: remoteName, probe: true)
      return
    default: break
    }
    if packet.payload["scheme"] as? String == "signal-chunk" {
      try await receiveChunks(packet, remoteName: remoteName, probe: false)
      return
    }
    guard packet.payload["scheme"] as? String == "signal" else { return }
    let accepted = try MqttInboundDebugTiming.measure(.signalDecryptStore) {
      try routes.decryptAndStore(packet, using: engine, remoteName: remoteName)
    }
    guard let receipt = accepted.receipt else { return }
    if packet.payload[MqttDeliveryEnvelope.field] != nil {
      let frame = try MqttDeliveryEnvelope.parseVerifiedFrame(packet.payload, sender: packet.sender,
        receiver: packet.receiver, ingressBroker: packet.ingress.brokerID)
      _ = await receiptRetry.offer(scope: packet.scope, message: receipt.messageID, attempt: frame.attempt.attemptID,
        now: monotonic()) { [weak routes = self.routes, journal = self.journal] in
          guard let routes else { return false }
          return try await routes.publishStoredReceipt(packet, inbox: journal.inbox)
        }
    } else {
      await offerLogicalReceipt(packet, proof: receipt, remoteName: remoteName)
    }
  }

  private func receiveChunks(_ packet: MqttPeerRoutes.VerifiedPacket, remoteName: String, probe: Bool) async throws {
    let (state, proof) = try routes.withCurrentIdentity(packet) { identity in
      try storeChunks(packet, identity: identity, remoteName: remoteName, probe: probe)
    }
    if let state {
      let feedback = try MqttChunkReceipts.parseState(state)
      let send = chunkFeedback.offer(scope: packet.scope, transfer: feedback.query.transfer,
        request: feedback.query.request, revision: feedback.revision, now: monotonic(),
        urgent: proof != nil || probe || feedback.storedIndices.count == feedback.query.count) {
          [weak self] in
          guard let self, !self.stopped else { return false }
          return (try? await self.routes.publishIngressReply(packet, payload: state)) == true
        }
      await send?()
    }
    if !stopped, let proof { await offerLogicalReceipt(packet, proof: proof, remoteName: remoteName) }
  }

  private func offerLogicalReceipt(_ packet: MqttPeerRoutes.VerifiedPacket, proof: MqttBusinessInbox.Receipt,
                                   remoteName: String) async {
    let cache = LogicalReceiptWire()
    let ingress = packet.ingress
    let retryIdentity = [proof.identity.binding, ingress.configurationID, ingress.brokerID,
      String(ingress.generation), proof.wireHash].joined(separator: "\0")
    let attempt = "logical:" + MqttRouteProtocol.digest(Data(retryIdentity.utf8))
    _ = await receiptRetry.offer(scope: packet.scope, message: proof.messageID, attempt: attempt,
      now: monotonic()) { [weak self] in
        guard let self else { return false }
        return try await self.publishLogicalReceipt(packet, proof: proof, remoteName: remoteName, cache: cache)
      }
  }

  private func publishLogicalReceipt(_ packet: MqttPeerRoutes.VerifiedPacket, proof: MqttBusinessInbox.Receipt,
                                     remoteName: String, cache: LogicalReceiptWire) async throws -> Bool {
    guard !stopped else { return false }
    let inbox = journal.inbox
    let stillValid = {
      try inbox.storedReceipt(identity: proof.identity, messageID: proof.messageID, wireHash: proof.wireHash) != nil
    }
    let destination = try peerChatProjection?.currentDestination(proof.identity)
    let peerChat = destination?.desktop == false
    let payload: [String: Any]? = try routes.withReceiptIdentity(packet) { identity in
      guard identity == proof.identity, try stillValid() else { return nil }
      if cache.payload == nil {
        cache.payload = try engine.makeStoredReceiptWire(identity: identity, messageID: proof.messageID,
          wireHash: proof.wireHash, remoteName: remoteName, peerChat: peerChat)
      }
      return cache.payload
    }
    guard let payload else { return false }
    return try await routes.publishIngressReply(packet, payload: payload, stillValid: stillValid)
  }

  private func storeChunks(_ packet: MqttPeerRoutes.VerifiedPacket, identity: MqttBusinessIdentity,
                           remoteName: String, probe: Bool) throws -> ([String: Any]?, MqttBusinessInbox.Receipt?) {
    let chunks = journal.incomingChunks
    let query: MqttChunkReceipts.Query
    let sendState: Bool
    let transfer: String
    let assembled: String?
    if probe {
      let request = try MqttChunkReceipts.parse(packet.payload)
      let snapshot = try chunks.snapshot(authenticatedScope: identity.binding, query: request)
      if let proof = snapshot.proof {
        return (snapshot.state, try journal.inbox.storedReceipt(identity: identity,
          messageID: proof.messageID, wireHash: proof.wireHash))
      }
      query = request
      sendState = true
      transfer = request.transfer
      assembled = try chunks.recoverComplete(authenticatedScope: identity.binding, query: request)
    } else {
      let chunk = try MqttChunkManifest.parse(packet.payload)
      guard packet.payload["protocol"] as? String == GalaxySSILinkProtocol.name,
            try MqttRouteProtocol.integer(packet.payload, "version") == Int64(GalaxySSILinkProtocol.version),
            chunk.source == remoteName, chunk.target == engine.identity.name else {
        throw MqttRouteError.invalidPayload
      }
      let request = try MqttChunkReceipts.fromChunk(packet.payload)
      query = try request ?? MqttChunkReceipts.Query(transfer: chunk.transfer, manifest: chunk.manifestHash,
        count: chunk.count, request: MqttChunkReceipts.newRequest())
      sendState = request != nil
      transfer = chunk.transfer
      assembled = try chunks.accept(authenticatedScope: identity.binding, wire: packet.payload)
    }

    var proof: MqttBusinessInbox.Receipt?
    if let assembled {
      guard let wire = try JSONSerialization.jsonObject(with: Data(assembled.utf8)) as? [String: Any] else {
        throw MqttRouteError.invalidPayload
      }
      let accepted = try MqttInboundDebugTiming.measure(.signalDecryptStore) {
        try engine.decryptAndStore(wire, identity: identity, remoteName: remoteName,
          ingressBroker: packet.ingress.brokerID)
      }
      if let receipt = accepted.receipt {
        proof = try journal.inbox.storedReceipt(identity: identity, messageID: receipt.messageID, wireHash: receipt.wireHash)
        if let proof {
          _ = try chunks.releaseAfterStore(authenticatedScope: identity.binding, transfer: transfer,
            storedWireHash: proof.wireHash, messageID: proof.messageID)
        }
      }
    }
    let snapshot = try chunks.snapshot(authenticatedScope: identity.binding, query: query)
    if proof == nil, let saved = snapshot.proof {
      proof = try journal.inbox.storedReceipt(identity: identity, messageID: saved.messageID, wireHash: saved.wireHash)
    }
    return (sendState ? snapshot.state : nil, proof)
  }

  private func drainInbound() async throws {
    let page = try journal.inbox.pending(afterKey: inboxCursor, limit: 16)
    for item in page {
      try Task.checkCancellation()
      guard !stopped else { return }
      inboxCursor = item.key
      do {
        let timing = MqttInboundDebugTiming.start(.inboxDispatch)
        defer { timing.finish() }
        guard let payload = try JSONSerialization.jsonObject(with: item.payload) as? [String: Any] else {
          throw MqttRouteError.invalidPayload
        }
        if payload["type"] as? String == "delivery_ack" { continue }
        if revokingScopes.contains(item.identity.scope) && payload.string("type") != "pairing_revoked" { continue }
        try routes.withIdentity(item.identity) {}
        if payload.string("type") == "input_attachment_receipt",
           let projection = peerChatProjection, let attachments = outgoingAttachments {
          try await processOutgoingAttachmentReceipt(item, payload: payload, projection: projection, attachments: attachments)
          continue
        }
        if let projection = peerChatProjection, let attachments = incomingAttachments {
          try await projectDirectInbound(item, payload: payload, projection: projection, attachments: attachments)
        } else {
          try await projectInbound(item)
        }
        guard !stopped else { return }
        try routes.withIdentity(item.identity) {
          guard try journal.inbox.complete(identity: item.identity, messageID: item.messageID) else {
            throw MqttChunkStorageError.corruptState
          }
        }
        if payload.string("type") == "pairing_revoked" {
          try refreshDirectPeerBindings()
          revokingScopes.formIntersection(configuredDirectPeers.map { $0.binding.scope })
        }
      } catch DesktopPeerArtifactPending.awaitingChunks {
        continue
      } catch {
        if error is CancellationError { throw error }
        onFailure(error)
      }
    }
    if page.count < 16 { inboxCursor = "" }
  }

  private func processOutgoingAttachmentReceipt(_ item: MqttBusinessInbox.Pending, payload: [String: Any],
      projection: MqttPeerChatProjection, attachments: AgentOutboundAttachmentTransferStore) async throws {
    guard let target = try projection.currentDestination(item.identity),
          payload.string("client_route_id") == target.routeId,
          payload.string("message_id") == item.messageID,
          ["stored", "missing", "failed"].contains(payload.string("status")) else { throw MqttRouteError.invalidPayload }
    let transferID = payload.string("transfer_id").lowercased()
    let source = payload.string("source_message_id")
    guard MqttRouteProtocol.hex(transferID, count: 64),
          let bodyID = MqttAttachmentBodyIdentity.bodyID(source: source, taskID: payload.string("task_id")) else { throw MqttRouteError.invalidPayload }
    func awaitingAttachment() throws -> MqttSignalSendRequest? {
      try routes.withIdentity(item.identity) {
        guard let body = try journal.outbox.entry(identity: item.identity, messageID: bodyID),
              body.message.blockedByAttachmentTransferIds.contains(transferID) else { return nil }
        guard let request = body.deferredRequest, request.attachmentDependencies.contains(transferID),
              body.message.clientSourceMessageId == source else {
          throw MqttChunkStorageError.corruptState
        }
        return request
      }
    }
    func complete() throws {
      try routes.withIdentity(item.identity) {
        guard try journal.inbox.complete(identity: item.identity, messageID: item.messageID) else {
          throw MqttChunkStorageError.corruptState
        }
      }
    }
    guard try awaitingAttachment() != nil else { try complete(); return }
    let preparedTransfer = try await onAttachmentQueue {
      guard let value = attachments.find(transferID) else { throw AgentAttachmentTransferError.contentUnavailable }
      return value
    }
    try Task.checkCancellation()
    guard !stopped else { throw CancellationError() }
    try refreshDirectPeerBindings()
    guard let body = try awaitingAttachment() else { try complete(); return }
    let blob = body.blobAttachmentDependencies?.contains(transferID) == true
    var attempt = preparedTransfer
    if blob {
      guard let outgoingBlobs, let currentGeneration = try await outgoingBlobs.storedReceiptGeneration(transferID)
      else { throw MqttRouteError.identityChanged }
      attempt.fileRetryGeneration = currentGeneration
      guard let incomingGeneration = AgentFileRetryPolicy.generation(payload) else { throw MqttRouteError.invalidPayload }
      if incomingGeneration < currentGeneration { try complete(); return }
    }
    guard !stopped else { throw CancellationError() }
    try refreshDirectPeerBindings()
    try routes.withIdentity(item.identity) {}
    let transfer = attempt
    var proof = payload
    proof["status"] = "stored"
    guard transfer.matchesStoredReceipt(proof) else {
      throw MqttRouteError.identityChanged
    }
    if blob {
      if payload.string("status") == "missing" { try complete(); return }
      guard AgentBlobProtocol.receiptMatches(attachment: transfer, receipt: proof) else { throw MqttRouteError.identityChanged }
    }
    if payload.string("status") == "failed", UUID(uuidString: source) == nil {
      guard blob, let record = desktopConnector?.recordManagedAttachmentFailure,
            try MqttAttachmentBodyIdentity.matches(body, transfer: transfer, bodyID: bodyID),
            AgentAttachmentDeliveryFailureContract.matches(receipt: payload, attachment: transfer) else { throw MqttRouteError.identityChanged }
      try record(payload, transfer)
      try routes.withIdentity(item.identity) { try journal.consumeFailedBlobAttachment(item, bodyID: bodyID, transfer: transfer) }
      return
    }
    guard let owner = try queuedAttachmentOwner(transfer, body: body, target: target, projection: projection)
    else { try complete(); return }
    if payload.string("status") == "failed" {
      guard blob else { throw MqttRouteError.invalidPayload }
      if owner.maySend, let outgoingBlobs,
        let key = projection.store.fileReceiptKey(transfer),
        let saved = projection.store.turnReceiptStore.read(key)?.files?[AgentTurnReceiptEvidence.hash(transfer.attachmentId)],
        saved.transfer == transferID,
        saved.peer == GalaxySSITransportReceiptJournal.binding(peerId: transfer.scope.desktopId, routes: target.routes),
        let link = projection.store.serverLinks.first(where: { $0.paired && $0.desktopId == transfer.scope.desktopId && $0.routes == target.routes }),
        AgentFileRetryPolicy.recoverable(payload, file: transfer),
        try await outgoingBlobs.holdRecoverable(payload, attachment: transfer, link: link) {
        guard !stopped, projection.store.profile.identityFingerprint == key.owner else { throw CancellationError() }
        try routes.withIdentity(item.identity) {}
        guard projection.store.turnReceiptStore.changeFile(key, item: transfer.attachmentId, {
          $0.fold(transfer: transferID, state: .failed, generation: transfer.fileRetryGeneration)
        }) else { throw AgentAttachmentTransferError.commitFailed }
        try complete()
        return
      }
      if let key = projection.store.fileReceiptKey(transfer) {
        _ = projection.store.turnReceiptStore.changeFile(key, item: transfer.attachmentId) {
          $0.fold(transfer: transferID, state: .closed, generation: transfer.fileRetryGeneration)
        }
      }
      try routes.withIdentity(item.identity) {
        if let team = owner.team {
          guard let record = desktopConnector?.recordTeamAttachmentFailure else { throw MqttRouteError.identityChanged }
          try record(team)
        }
        if owner.projectsAttachmentToTranscript {
          try projection.store.projectPeerAttachmentReceipt(transfer, sourceID: owner.message.id,
            contactID: owner.message.contactId, failed: true, wireSourceID: source)
        }
        try journal.consumeFailedBlobAttachment(item, bodyID: bodyID, transfer: transfer)
      }
      return
    }
    guard owner.maySend else { try complete(); return }
    if payload.string("status") == "stored" {
      if let key = projection.store.fileReceiptKey(transfer), projection.store.turnReceiptStore.read(key)?.files != nil {
        guard projection.store.turnReceiptStore.changeFile(key, item: transfer.attachmentId, {
          guard payload.string("attachment_id") == transfer.attachmentId,
            $0.peer == GalaxySSITransportReceiptJournal.binding(peerId: transfer.scope.desktopId, routes: target.routes)
          else { return false }
          return $0.fold(transfer: transferID, state: .stored, generation: transfer.fileRetryGeneration)
        }) else { throw AgentAttachmentTransferError.commitFailed }
      }
      try routes.withIdentity(item.identity) {
        if owner.projectsAttachmentToTranscript {
          try projection.store.projectPeerAttachmentReceipt(transfer, sourceID: owner.message.id,
            contactID: owner.message.contactId, wireSourceID: source)
        }
        try journal.consumeStoredAttachment(item, bodyID: bodyID, transfer: transfer)
      }
      return
    }

    let indices = try AgentAttachmentTransferProtocol.expandMissingRanges(payload["missing_ranges"], chunkCount: transfer.chunkCount)
    guard !indices.isEmpty else { throw MqttRouteError.invalidPayload }
    var scheduled = 0
    for index in indices {
      let id = try MqttPeerChatProjection.stableID([item.key, transferID, String(index), "missing"])
      if try journal.outbox.entry(identity: item.identity, messageID: id) != nil ||
        journal.outbox.completions.event(identity: item.identity, messageID: id) != nil { continue }
      // The durable request and deterministic chunk IDs are the restart cursor.
      guard scheduled < 4 else { return }
      var chunk = try await onAttachmentQueue { try transfer.chunkPayload(index: index, nowMillis: item.createdAt) }
      try Task.checkCancellation()
      guard !stopped else { throw CancellationError() }
      try refreshDirectPeerBindings()
      guard let current = try awaitingAttachment(),
            try queuedAttachmentOwner(transfer, body: current, target: target, projection: projection)?.maySend == true
      else { try complete(); return }
      chunk["message_id"] = id
      if body.contactID == target.contactId { chunk["peer_chat"] = true }
      let request = try MqttSignalSendRequest(identity: item.identity, payload: chunk, remoteName: target.peer.remoteSignalName,
        topic: target.peer.binding.sendTopic, clientRouteID: target.routeId, traffic: .chunk,
        requiresValidatedNetwork: transfer.requiresValidatedNetwork, attachmentTransferID: transferID,
        sourceMessageID: body.contactID == target.contactId ? "" : source, contactID: body.contactID)
      do { _ = try enqueue([request]) }
      catch MqttChunkStorageError.alreadyDelivered { }
      catch MqttChunkStorageError.capacityExceeded { return }
      scheduled += 1
    }
    try complete()
  }

  private func projectDirectInbound(_ item: MqttBusinessInbox.Pending, payload: [String: Any],
                                    projection: MqttPeerChatProjection, attachments: AgentIncomingAttachmentTransferStore) async throws {
    guard let target = try projection.currentDestination(item.identity),
          payload["message_id"] as? String == item.messageID else { throw MqttRouteError.identityChanged }
    let type = payload.string("type")
    if AgentScopedMemberRecall.handles(payload) {
      guard target.desktop, let receive = desktopConnector?.receiveScopedMemberRecall else { throw MqttRouteError.identityChanged }
      try await receive(payload, target)
      return
    }
    if target.desktop, privateReports.handlesAdmission(payload) {
      privateReports.receiveAdmission(payload, desktop: target.peer.remoteSignalName, route: target.routeId)
      return
    }
    if target.desktop, payload.string("conversation_id").hasPrefix(GalaxySSIHealthReportCodex.prefix) {
      if let receipt = privateReports.receive(payload, desktop: target.peer.remoteSignalName, route: target.routeId),
         let id = UUID(uuidString: String(payload.string("conversation_id").dropFirst(GalaxySSIHealthReportCodex.prefix.count))),
         let contact = projection.store.contact(id: payload.string("contact_id")),
         let link = projection.store.serverLinks.first(where: { $0.desktopId == target.peer.remoteSignalName && $0.paired }) {
        let route = GalaxySSIHealthDesktopResearch.Route(connector: .init(contactId: contact.id, desktopId: link.desktopId,
          clientRouteId: target.routeId, modelId: contact.connectorInvocationProfile.defaultModelId, reasoningEffort: .automatic),
          desktopFingerprint: link.desktopFingerprint)
        let request = GalaxySSIHealthReportCodex.Request(target: .init(route: route, authority: contact.desktopName), id: id)
        var acknowledgement = receipt.payload
        acknowledgement["message_id"] = UUID().uuidString
        _ = await publishPrivateReport(request, payload: acknowledgement)
      }
      return
    }
    if type == "pairing_revoked" {
      guard MqttPeerChatProjection.acceptsDesktopRevocation(payload, target: target),
            let receiveDesktopRevocation else { throw MqttRouteError.identityChanged }
      revokingScopes.insert(item.identity.scope)
      try receiveDesktopRevocation(target)
      if !engine.forgetRemote(remoteName: target.peer.remoteSignalName) { onFailure(MqttChunkStorageError.databaseFailure) }
      return
    }
    if type == AgentBlobRelayConfiguration.payloadType || type == AgentBlobArtifactContract.offerType {
      guard target.desktop, let receiveDesktopBlobControl else { throw MqttRouteError.identityChanged }
      try await receiveDesktopBlobControl(payload, target, item.identity)
      return
    }
    if type == "agent_task_evidence" {
      let nonce = payload.string("request_id")
      let now = AgentDesktopEvidenceQueryTrace.now
      let started = evidenceQueries.started(nonce)
      func trace(_ stage: AgentDesktopEvidenceQueryTrace.Stage) {
        AgentDesktopEvidenceQueryTrace.record(stage, nonce: nonce, started: started ?? now)
      }
      guard target.desktop else { trace(.routeMismatch); throw MqttRouteError.identityChanged }
      guard started != nil else { trace(.noRequest); return }
      guard let response = try? JSONDecoder().decode(AgentMcpJSONObject.self, from: item.payload) else {
        trace(.invalidResponse)
        throw MqttRouteError.identityChanged
      }
      switch evidenceQueries.receive(response, transport: item.identity, desktop: target.peer.remoteSignalName,
        now: now, diagnose: trace) {
      case .active: trace(response.string("status") == "unavailable" ? .unavailableResponse : .responseReceived)
      case .late: trace(.responseLate)
      case .rejected: throw MqttRouteError.identityChanged
      case .unknown, .discarded, .duplicate: break
      }
      return
    }
    if target.desktop, let desktopConnector, MqttDesktopConnectorProjection.handles(payload) {
      try desktopConnector.project(item, payload: payload, target: target)
      return
    }
    if target.desktop, type == "artifact_chunk" {
      try await storeDesktopPeerArtifact(item, payload: payload, projection: projection, target: target)
      return
    }
    let localName = engine.identity.name
    let remoteName = target.peer.remoteSignalName
    let route = target.routes
    if type == "input_attachment_manifest" || type == "input_attachment_chunk" {
      guard !target.desktop else { throw MqttRouteError.invalidPayload }
      let receipt: [String: Any]? = try await onAttachmentQueue {
        try attachments.ingestDurably(payload: payload, sourceId: remoteName, localGalaxySSIId: localName, routes: route)
      }
      try Task.checkCancellation()
      guard !stopped else { throw CancellationError() }
      try refreshDirectPeerBindings()
      if let receipt {
        let request = try projection.attachmentReceiptRequest(receipt, for: item)
        do { _ = try enqueue([request]) }
        catch MqttChunkStorageError.alreadyDelivered { }
      }
      return
    }
    if let descriptors = payload["attachments"] as? [[String: Any]], !descriptors.isEmpty {
      if target.desktop {
        guard type == "peer_message", descriptors.count <= 12, let desktopArtifacts else {
          throw MqttRouteError.invalidPayload
        }
        let source = try projection.desktopPeerSource(payload, target: target)
        guard UUID(uuidString: source) == UUID(uuidString: item.messageID) else { throw MqttRouteError.identityChanged }
        let resolved: [[String: Any]]
        if descriptors.contains(where: { $0.string("artifact_uri").hasPrefix("galaxyssi-artifact://blob/") }) {
          let artifacts = try projection.desktopPeerBlobDescriptors(descriptors, payload: payload, item: item, target: target)
          resolved = try await onAttachmentQueue {
            try zip(artifacts, descriptors).map { artifact, descriptor in
              guard let stored = try desktopArtifacts.verifiedPeerBlobDescriptor(artifact,
                durationMillis: descriptor.int64("duration_ms")) else { throw DesktopPeerArtifactPending.awaitingChunks }
              return stored
            }
          }
        } else {
          let artifacts = try descriptors.map { try MqttDesktopPeerArtifact($0, source: source, identity: item.identity) }
          guard Set(artifacts.map(\.localID)).count == artifacts.count else { throw MqttRouteError.invalidPayload }
          resolved = try await onAttachmentQueue {
            try zip(artifacts, descriptors).map { artifact, descriptor in
              guard let stored = try desktopArtifacts.verifiedPeerDescriptor(artifact, durationMillis: descriptor.int64("duration_ms"))
              else { throw DesktopPeerArtifactPending.awaitingChunks }
              return stored
            }
          }
        }
        try Task.checkCancellation()
        guard !stopped else { throw CancellationError() }
        try refreshDirectPeerBindings()
        try routes.withIdentity(item.identity) {
          _ = try projection.projectInbound(item, resolvedAttachments: resolved)
        }
        return
      }
      guard !target.desktop, descriptors.count <= 64, type == "peer_message" || type == "text" else {
        throw MqttRouteError.invalidPayload
      }
      let resolved: [[String: Any]] = try await onAttachmentQueue {
        guard let value = attachments.resolveMessageAttachments(sourceId: remoteName, payload: payload,
          routes: route, localGalaxySSIId: localName) else { throw AgentAttachmentTransferError.contentUnavailable }
        return value
      }
      try Task.checkCancellation()
      guard !stopped else { throw CancellationError() }
      try refreshDirectPeerBindings()
      _ = try projection.projectInbound(item, resolvedAttachments: resolved)
    } else {
      _ = try projection.projectInbound(item)
    }
  }

  private func storeDesktopPeerArtifact(_ item: MqttBusinessInbox.Pending, payload: [String: Any],
      projection: MqttPeerChatProjection, target: MqttPeerChatProjection.Destination) async throws {
    guard let desktopArtifacts, payload["peer_chat"] as? Bool == true, payload["phone_owned"] as? Bool == true,
          item.payload.count <= 512 * 1_024 else { throw MqttRouteError.invalidPayload }
    let source = try projection.desktopPeerSource(payload, target: target)
    guard payload.string("task_id") == source else { throw MqttRouteError.identityChanged }
    let artifact = try MqttDesktopPeerArtifact(payload, source: source, identity: item.identity)
    let recovery = AgentDesktopArtifactRecovery.Binding(payload: payload, desktopID: target.peer.remoteSignalName,
      routeID: target.routeId, owner: .journal(item.identity))
    let result = try await onAttachmentQueue {
      try desktopArtifacts.ingest(artifact.storagePayload(payload), recovery: recovery)
    }
    try Task.checkCancellation()
    guard !stopped else { throw CancellationError() }
    try refreshDirectPeerBindings()
    try routes.withIdentity(item.identity) {}
    guard result.completed else { return }
    let id = try MqttPeerChatProjection.stableID([artifact.localID, artifact.digest, "desktop-artifact-stored"])
    let receipt: [String: Any] = ["type": "artifact_receipt", "message_id": id, "desktop_id": target.peer.remoteSignalName,
      "artifact_id": artifact.id, "artifact_uri": artifact.uri, "task_id": artifact.taskID, "sha256": artifact.digest,
      "status": "stored", "client_route_id": target.routeId]
    let request = try MqttSignalSendRequest(identity: item.identity, payload: receipt, remoteName: target.peer.remoteSignalName,
      topic: target.peer.binding.sendTopic, clientRouteID: target.routeId, traffic: .control, contactID: target.contactId)
    do { _ = try enqueue([request]) }
    catch MqttChunkStorageError.alreadyDelivered { }
  }

  private func pumpDesktopArtifactRecovery() async {
    guard let desktopArtifacts, let projection = peerChatProjection, !Task.isCancelled,
          projection.currentDestinations().contains(where: { $0.desktop && routes.readyForTopic($0.peer.binding.sendTopic) })
    else { return }
    let tick = monotonic()
    guard lastArtifactRecoveryScan.map({ tick < $0 || tick - $0 >= AgentDesktopArtifactRecovery.scanMillis }) ?? true
    else { return }
    lastArtifactRecoveryScan = tick
    let now = AgentControlPlaneClock.nowMillis()
    let candidates = try? await onAttachmentQueue { desktopArtifacts.recoveryCandidates(journal: true, now: now) }
    func destination(_ binding: AgentDesktopArtifactRecovery.Binding) -> MqttPeerChatProjection.Destination? {
      guard case .journal(let identity) = binding.owner, !revokingScopes.contains(identity.scope),
            let target = try? projection.currentDestination(identity), target.desktop,
            target.peer.remoteSignalName == binding.desktopID, target.routeId == binding.routeID,
            routes.readyForTopic(target.peer.binding.sendTopic) else { return nil }
      return target
    }
    var attempts = 0
    for candidate in candidates ?? [] {
      guard !stopped, !Task.isCancelled, attempts < AgentDesktopArtifactRecovery.maximumRequests else { break }
      guard destination(candidate.binding) != nil, case .journal(let identity) = candidate.binding.owner,
            let request = try? await onAttachmentQueue({ try desktopArtifacts.claimRecovery(candidate, now: now) })
      else { continue }
      attempts += 1
      guard !stopped, !Task.isCancelled, let target = destination(request.binding) else { continue }
      do {
        let outgoing = try MqttSignalSendRequest(identity: identity, payload: request.payload(),
          remoteName: target.peer.remoteSignalName, topic: target.peer.binding.sendTopic,
          clientRouteID: target.routeId, traffic: .control, contactID: target.contactId)
        let wire = try routes.withOutgoing(identity: identity, topics: [outgoing.topic]) {
          try engine.makeRecoveryQueryWire(outgoing)
        }
        _ = await routes.publishTransientControl(topic: outgoing.topic, wire: wire, secret: target.peer.binding.secret)
      } catch { onFailure(error) }
    }
  }

  private func onAttachmentQueue<T>(_ work: @escaping () throws -> T) async throws -> T {
    try await withCheckedThrowingContinuation { continuation in
      attachmentQueue.async { continuation.resume(with: Result { try work() }) }
    }
  }
}

// Stages are a fixed allowlist. No payload, route, identity or error text can enter
// this diagnostic channel. Release builds take no timestamps and emit no logs.
enum MqttInboundDebugTiming {
  enum Stage: String, CaseIterable {
    case queue
    case handle
    case wireOpen = "wire_open"
    case signalDecryptStore = "signal_decrypt_store"
    case inboxDispatch = "inbox_dispatch"
  }
  #if DEBUG
  private static let logger = Logger(subsystem: "com.galaxyssi.chat.ios", category: "mqtt-latency")
  #endif

  struct Span {
    private let stage: Stage
    #if DEBUG
    private let started: UInt64
    #endif
    init(_ stage: Stage) {
      self.stage = stage
      #if DEBUG
      started = DispatchTime.now().uptimeNanoseconds
      #endif
    }
    func finish() {
      #if DEBUG
      let elapsed = MqttInboundDebugTiming.elapsedMillis(start: started, end: DispatchTime.now().uptimeNanoseconds)
      MqttInboundDebugTiming.logger.debug("mqtt_inbound stage=\(stage.rawValue, privacy: .public) ms=\(elapsed, privacy: .public)")
      #endif
    }
  }
  static func start(_ stage: Stage) -> Span { Span(stage) }
  static func measure<T>(_ stage: Stage, _ work: () throws -> T) rethrows -> T {
    let span = start(stage)
    defer { span.finish() }
    return try work()
  }
  static func elapsedMillis(start: UInt64, end: UInt64) -> UInt64 {
    end >= start ? (end - start) / 1_000_000 : 0
  }
}
