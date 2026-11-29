import Foundation

private enum GlobalProactiveDigestDelivery {
  static let minimumItems = 3
  static let maximumItems = 12
  static let maximumCharacters = 12_000
  static let maximumWaitMillis: Int64 = 12 * 60 * 60 * 1_000
}

extension GalaxySSIStore {
  @discardableResult
  func markPublicAttentionNotified(_ id: String) -> Bool {
    let before = globalProactiveMessages
    guard let index = globalProactiveMessages.firstIndex(where: { $0.id == id && $0.notifiedAtMillis == 0 })
    else { return false }
    var updated = before
    updated[index].notifiedAtMillis = Self.nowMillis()
    return commitGlobalProactiveMessages(expected: before, updated: updated)
  }

  func globalProactiveInboxItems(limit: Int = 50) -> [GlobalProactiveInboxItem] {
    GlobalProactiveInboxPolicy.project(
      messages: globalProactiveMessages,
      feedback: globalAgentFeedback,
      limit: limit
    )
  }

  func globalProactiveInboxNewCount(limit: Int = 100) -> Int {
    GlobalProactiveInboxPolicy.newCount(globalProactiveInboxItems(limit: limit))
  }

  @discardableResult
  func appendGlobalProactiveMessage(_ message: GlobalProactiveMessage) -> GlobalProactiveMessage? {
    if let existing = globalProactiveMessages.first(where: { $0.id == message.id }) {
      return commitGlobalProactiveMessages(expected: globalProactiveMessages, updated: globalProactiveMessages) ? existing : nil
    }
    return appendGlobalProactiveMessages([message]).first
  }

  @discardableResult
  func appendGlobalProactiveMessages(_ messages: [GlobalProactiveMessage]) -> [GlobalProactiveMessage] {
    guard !messages.isEmpty else { return [] }
    let before = globalProactiveMessages
    let now = Self.nowMillis()
    var seen = Set(globalProactiveMessages.map(\.id))
    let retainedFloor = globalProactiveMessages.count >= 500
      ? globalProactiveMessages.map(\.createdAtMillis).min() ?? 0 : 0
    let additions = messages.compactMap { message -> GlobalProactiveMessage? in
      var stored = message
      if stored.createdAtMillis <= 0 { stored.createdAtMillis = now }
      guard stored.createdAtMillis >= retainedFloor, seen.insert(stored.id).inserted else { return nil }
      if stored.status == .delivered && stored.deliveredAtMillis <= 0 { stored.deliveredAtMillis = now }
      return stored
    }
    guard !additions.isEmpty else { return [] }
    let next = Array((globalProactiveMessages + additions).sorted {
      ($0.createdAtMillis, $0.id) < ($1.createdAtMillis, $1.id)
    }.suffix(500))
    guard next != globalProactiveMessages else { return [] }
    guard commitGlobalProactiveMessages(expected: before, updated: next) else { return [] }
    GlobalProactiveDeliveryBus.signalReady()
    let retained = Set(next.map(\.id))
    return additions.filter { retained.contains($0.id) }
  }

  @discardableResult
  func deliverPendingGlobalProactiveMessages(
    nowMillis: Int64 = GlobalRealtimeClock.nowMillis()
  ) -> [GlobalProactiveMessage] {
    let settings = globalAgentSettings
    let eligible = globalProactiveMessages.filter {
      GlobalProactiveDeliveryPolicy.allowsInboxDelivery($0, settings: settings)
    }
    guard !eligible.isEmpty else { return [] }

    let profile = GlobalAgentLearningPolicy.profile(
      feedback: globalAgentFeedback,
      nowMillis: nowMillis
    )
    var history = globalProactiveInterventionHistory()
    var delivered: [GlobalProactiveMessage] = []

    for message in eligible
      .filter({ $0.target != .globalDigest })
      .filter({ GlobalProactiveDeliveryPolicy.isRecoverable($0, nowMillis: nowMillis) })
      .sorted(by: { $0.createdAtMillis < $1.createdAtMillis }) {
      guard GlobalProactiveDeliveryPolicy.canDeliver(
        message: message,
        settings: settings,
        profile: profile,
        history: history,
        nowMillis: nowMillis
      ) else { continue }

      let conversations = agentSessions(includeArchived: true)
      guard let route = resolveGlobalProactiveRoute(
        message: message,
        conversations: conversations,
        settings: settings
      ) else { continue }

      let groupId = message.deliveryGroupId.ifBlank(message.id)
      guard claimGlobalProactiveMessage(
        messageId: message.id,
        conversationId: route.conversationId,
        deliveryGroupId: groupId,
        nowMillis: nowMillis
      ) else { continue }

      let dedupeKey = "global-agent:\(message.id)"
      guard persistGlobalProactiveTranscript(globalProactiveTranscriptText(message),
        conversationId: route.conversationId, turnId: dedupeKey, remoteMessageId: dedupeKey,
        traceStage: "global_agent_proactive_delivery") else {
        releaseGlobalProactiveDelivery(messageIds: [message.id], conversationId: route.conversationId,
          deliveryGroupId: groupId)
        continue
      }

      guard completeGlobalProactiveMessage(
        messageId: message.id,
        conversationId: route.conversationId,
        deliveryGroupId: groupId,
        countBudget: !message.deliveryBudgetCounted,
        nowMillis: nowMillis
      ) else { continue }
      if let completed = globalProactiveMessages.first(where: { $0.id == message.id }) {
        delivered.append(completed)
        history.notificationTimestamps.append(max(nowMillis, 0))
        let topic = GlobalAgentText.normalize(message.topic)
        if !topic.isEmpty {
          history.lastTopicNotificationMillis[topic] = max(nowMillis, 0)
        }
        history.countedDeliveryGroupIds.append(groupId)
      }
    }

    let digestHistory = globalProactiveInterventionHistory()
    let retryGroups = Dictionary(grouping: eligible.filter {
      $0.target == .globalDigest && !$0.deliveryGroupId.isBlank
    }, by: \.deliveryGroupId).values.filter { group in
      guard let first = group.first, !first.deliveryConversationId.isBlank,
            let destination = agentSession(id: first.deliveryConversationId),
            GlobalProactiveConversationRouter.isEligible(destination),
            group.count <= GlobalProactiveDigestDelivery.maximumItems,
            globalProactiveMessages.filter({ $0.deliveryGroupId == first.deliveryGroupId }).count == group.count,
            GlobalProactiveDeliveryPolicy.dailyBudgetAvailable(settings: settings, profile: profile,
              history: digestHistory, nowMillis: nowMillis) else { return false }
      return group.allSatisfy {
        $0.deliveryConversationId == first.deliveryConversationId &&
          GlobalProactiveDeliveryPolicy.isRecoverable($0, nowMillis: nowMillis) &&
          GlobalProactiveDeliveryPolicy.canDeliver(message: $0, settings: settings, profile: profile,
            history: digestHistory, nowMillis: nowMillis)
      }
    }.sorted { ($0.map(\.createdAtMillis).min() ?? 0, $0.first?.deliveryGroupId ?? "") <
      ($1.map(\.createdAtMillis).min() ?? 0, $1.first?.deliveryGroupId ?? "") }
    let digestMessages = retryGroups.first?.sorted { ($0.createdAtMillis, $0.id) < ($1.createdAtMillis, $1.id) } ??
      GlobalProactiveDeliveryPolicy.digestBatch(
      messages: eligible.filter { $0.deliveryGroupId.isBlank },
      settings: settings,
      profile: profile,
      history: digestHistory,
      nowMillis: nowMillis,
      minimumItems: GlobalProactiveDigestDelivery.minimumItems,
      maximumItems: GlobalProactiveDigestDelivery.maximumItems,
      maximumWaitMillis: GlobalProactiveDigestDelivery.maximumWaitMillis
    )
    if !digestMessages.isEmpty {
      delivered.append(contentsOf: deliverGlobalProactiveDigest(
        messages: digestMessages,
        settings: settings,
        nowMillis: nowMillis
      ))
    }
    AgentCognitiveEvalBridge.recordDelivered(delivered)
    return delivered
  }

  private func deliverGlobalProactiveDigest(
    messages: [GlobalProactiveMessage],
    settings: GlobalAgentSettings,
    nowMillis: Int64
  ) -> [GlobalProactiveMessage] {
    let chinese = messages.contains { GlobalAgentText.containsCjk($0.content) }
    let title = chinese ? "GalaxySSI \u{6458}\u{8981}" : "GalaxySSI digest"
    let topicKey = GlobalProactiveConversationRouter.topicKey("global-digest")
    let conversations = agentSessions(includeArchived: true)
    let existing = conversations
      .filter {
        GlobalProactiveConversationRouter.isEligible($0) && $0.globalTopicKey == topicKey
      }
      .max { $0.updatedAt < $1.updatedAt }

    let target: AgentConversation?
    if let claimedConversation = messages.first?.deliveryConversationId, !claimedConversation.isBlank {
      guard messages.allSatisfy({ $0.deliveryConversationId == claimedConversation }),
            let claimed = conversations.first(where: { $0.id == claimedConversation }),
            GlobalProactiveConversationRouter.isEligible(claimed) else { return [] }
      target = claimed
    } else if let existing {
      target = existing
    } else if settings.autoCreateConversationsEnabled {
      target = createAgentConversation(title: title, globalTopicKey: topicKey)
    } else {
      target = conversations.first(where: { GlobalProactiveConversationRouter.isEligible($0) })
    }
    guard let target else { return [] }

    let messageIds = Set(messages.map(\.id))
    let groupId = messages
      .compactMap { $0.deliveryGroupId.trimmingCharacters(in: .whitespacesAndNewlines) }
      .first(where: { !$0.isEmpty })
      ?? GlobalAgentText.stableKey(
        "global-digest",
        messages.map(\.id).sorted().joined(separator: "|")
      )
    let claimed = claimGlobalProactiveMessages(
      messageIds: messageIds,
      conversationId: target.id,
      deliveryGroupId: groupId,
      nowMillis: nowMillis
    )
    guard claimed.count == messageIds.count else { return [] }

    let content = messages.enumerated().map { index, message in
      let topic = message.topic.trimmingCharacters(in: .whitespacesAndNewlines)
      let topicPrefix = topic.isEmpty ? "" : "[\(topic)] "
      return "\(index + 1). \(topicPrefix)\(message.content.trimmingCharacters(in: .whitespacesAndNewlines))"
    }.joined(separator: "\n\n")
    let dedupeKey = "global-agent-digest:\(groupId)"
    guard persistGlobalProactiveTranscript(
      "\(title)\n\n\(String(content.prefix(GlobalProactiveDigestDelivery.maximumCharacters)))",
      conversationId: target.id, turnId: "digest:\(groupId)", remoteMessageId: dedupeKey,
      traceStage: "global_agent_digest_delivery") else {
      releaseGlobalProactiveDelivery(messageIds: messageIds, conversationId: target.id,
        deliveryGroupId: groupId)
      return []
    }

    return completeGlobalProactiveMessages(
      messageIds: messageIds,
      conversationId: target.id,
      deliveryGroupId: groupId,
      countBudget: claimed.allSatisfy { !$0.deliveryBudgetCounted },
      nowMillis: nowMillis
    )
  }

  func persistGlobalProactiveTranscript(_ content: String, conversationId: String, turnId: String,
    remoteMessageId: String, traceStage: String) -> Bool {
    guard canReadAgentTranscript, !conversationId.isBlank, !turnId.isBlank, !remoteMessageId.isBlank,
          let conversation = agentSession(id: conversationId),
          GlobalProactiveConversationRouter.isEligible(conversation) else { return false }
    let existing = agentSessionMessages(conversationId).filter {
      $0.remoteMessageId == remoteMessageId || $0.turnId == turnId
    }
    guard existing.count <= 1, existing.allSatisfy({
      !$0.isMine && !$0.isSystem && $0.contactId == "hermes" && $0.conversationId == conversationId &&
        $0.turnId == turnId && $0.remoteMessageId == remoteMessageId && $0.content == content && $0.richOutputJson.isEmpty
    }) else { return false }
    let proposed = ChatMessage(contactId: "hermes", content: content, isMine: false,
      deliveryStatus: .delivered, deliveryTrace: [DeliveryTraceEvent(stage: traceStage)],
      conversationId: conversationId, turnId: turnId, remoteMessageId: remoteMessageId)
    do {
      let saved = try chatHistoryDatabase.persistTransportIncoming(proposed)
      guard saved.richOutputJson.isEmpty else { return false }
      if !messagesByContact["hermes", default: []].contains(where: { $0.id == saved.id }) {
        messagesByContact["hermes", default: []].append(saved)
        recordAgentConversationActivity(conversationId: conversationId, contactId: "hermes",
          content: content, at: saved.createdAt)
        save()
      }
      return true
    } catch {
      return false
    }
  }

  private func releaseGlobalProactiveDelivery(messageIds: Set<String>, conversationId: String,
    deliveryGroupId: String) {
    let before = globalProactiveMessages
    var updated = before
    for index in updated.indices where messageIds.contains(updated[index].id) {
      guard updated[index].status == .delivering,
            updated[index].deliveryConversationId == conversationId,
            updated[index].deliveryGroupId == deliveryGroupId else { continue }
      updated[index].status = .pending
      updated[index].deliveryLeaseExpiresAtMillis = 0
      updated[index].lastDeliveryError = "Transcript persistence failed"
    }
    if updated != before { _ = commitGlobalProactiveMessages(expected: before, updated: updated) }
  }

  @discardableResult
  private func claimGlobalProactiveMessage(
    messageId: String,
    conversationId: String,
    deliveryGroupId: String,
    nowMillis: Int64,
    leaseMillis: Int64 = 120_000
  ) -> Bool {
    let before = globalProactiveMessages
    guard let index = globalProactiveMessages.firstIndex(where: { $0.id == messageId }) else { return false }
    var message = globalProactiveMessages[index]
    guard GlobalProactiveDeliveryPolicy.isRecoverable(message, nowMillis: nowMillis) else { return false }
    message.status = .delivering
    message.deliveryConversationId = conversationId
    message.deliveryGroupId = deliveryGroupId
    message.deliveryLeaseExpiresAtMillis = max(nowMillis, 0) + max(leaseMillis, 1)
    message.deliveryAttemptCount += 1
    message.lastDeliveryError = ""
    var updated = before
    updated[index] = message
    return commitGlobalProactiveMessages(expected: before, updated: updated)
  }

  private func claimGlobalProactiveMessages(
    messageIds: Set<String>,
    conversationId: String,
    deliveryGroupId: String,
    nowMillis: Int64,
    leaseMillis: Int64 = 120_000
  ) -> [GlobalProactiveMessage] {
    guard !messageIds.isEmpty else { return [] }
    let before = globalProactiveMessages
    let indexes = globalProactiveMessages.indices.filter { messageIds.contains(globalProactiveMessages[$0].id) }
    guard indexes.count == messageIds.count,
          indexes.allSatisfy({ GlobalProactiveDeliveryPolicy.isRecoverable(globalProactiveMessages[$0], nowMillis: nowMillis) }) else {
      return []
    }

    var updated = globalProactiveMessages
    for index in indexes {
      var message = updated[index]
      message.status = .delivering
      message.deliveryConversationId = conversationId
      message.deliveryGroupId = deliveryGroupId
      message.deliveryLeaseExpiresAtMillis = max(nowMillis, 0) + max(leaseMillis, 1)
      message.deliveryAttemptCount += 1
      message.lastDeliveryError = ""
      updated[index] = message
    }
    guard commitGlobalProactiveMessages(expected: before, updated: updated) else { return [] }
    return indexes.map { updated[$0] }
  }

  @discardableResult
  private func completeGlobalProactiveMessage(
    messageId: String,
    conversationId: String,
    deliveryGroupId: String,
    countBudget: Bool,
    nowMillis: Int64
  ) -> Bool {
    let before = globalProactiveMessages
    guard let index = globalProactiveMessages.firstIndex(where: { $0.id == messageId }) else { return false }
    var message = globalProactiveMessages[index]
    guard message.status == .delivering,
          message.deliveryConversationId == conversationId,
          message.deliveryGroupId == deliveryGroupId else { return false }
    message.status = .delivered
    message.deliveryLeaseExpiresAtMillis = 0
    message.deliveredAtMillis = max(nowMillis, 0)
    message.deliveredConversationId = conversationId
    message.deliveryGroupId = deliveryGroupId
    message.deliveryBudgetCounted = message.deliveryBudgetCounted || countBudget
    message.lastDeliveryError = ""
    var updated = before
    updated[index] = message
    return commitGlobalProactiveMessages(expected: before, updated: updated)
  }

  private func completeGlobalProactiveMessages(
    messageIds: Set<String>,
    conversationId: String,
    deliveryGroupId: String,
    countBudget: Bool,
    nowMillis: Int64
  ) -> [GlobalProactiveMessage] {
    guard !messageIds.isEmpty else { return [] }
    let before = globalProactiveMessages
    let indexes = globalProactiveMessages.indices.filter { messageIds.contains(globalProactiveMessages[$0].id) }
    guard indexes.count == messageIds.count,
          indexes.allSatisfy({
            let message = globalProactiveMessages[$0]
            return message.status == .delivering && message.deliveryConversationId == conversationId &&
              message.deliveryGroupId == deliveryGroupId
          }) else {
      return []
    }

    var updated = globalProactiveMessages
    for index in indexes {
      var message = updated[index]
      message.status = .delivered
      message.deliveryLeaseExpiresAtMillis = 0
      message.deliveredAtMillis = max(nowMillis, 0)
      message.deliveredConversationId = conversationId
      message.deliveryGroupId = deliveryGroupId
      message.deliveryBudgetCounted = message.deliveryBudgetCounted || countBudget
      message.lastDeliveryError = ""
      updated[index] = message
    }
    guard commitGlobalProactiveMessages(expected: before, updated: updated) else { return [] }
    return indexes.map { updated[$0] }
  }

  private func resolveGlobalProactiveRoute(
    message: GlobalProactiveMessage,
    conversations: [AgentConversation],
    settings: GlobalAgentSettings
  ) -> GlobalProactiveDeliveryRoute? {
    let route = GlobalProactiveConversationRouter.resolve(
      message: message,
      conversations: conversations,
      autoCreateConversationsEnabled: settings.autoCreateConversationsEnabled
    )
    guard let route else { return nil }
    let resolved: GlobalProactiveDeliveryRoute
    if route.createConversation {
      let conversation = createAgentConversation(
        title: route.title,
        parentConversationId: route.parentConversationId,
        globalTopicKey: route.topicKey
      )
      resolved = GlobalProactiveDeliveryRoute(
        kind: route.kind,
        conversationId: conversation.id,
        createConversation: false,
        title: route.title,
        parentConversationId: route.parentConversationId,
        topicKey: route.topicKey,
        bindTopic: route.bindTopic
      )
    } else {
      resolved = route
    }

    if resolved.bindTopic, let destination = agentSession(id: resolved.conversationId),
       let notice = GlobalProactiveTopicNoticePolicy.create(message: message, destination: destination) {
      let richOutput = AgentRichContentCodec.encode([
        AgentRichBlock(id: "\(notice.taskId):text", type: .notice, text: notice.text),
        AgentRichBlock(
          id: "\(notice.taskId):actions",
          type: .actions,
          actions: [AgentRichAction(
            id: "\(notice.taskId):open",
            label: notice.actionLabel,
            verb: "open_conversation",
            value: notice.destinationConversationId,
            style: "primary"
          )]
        )
      ])
      let alreadyNotified = agentSessionMessages(notice.parentConversationId).contains {
        $0.remoteMessageId == notice.dedupeKey || $0.turnId == notice.taskId
      }
      if !alreadyNotified {
        _ = appendIncoming(
          notice.text,
          from: "hermes",
          remoteMessageId: notice.dedupeKey,
          traceStage: "global_agent_topic_notice",
          conversationId: notice.parentConversationId,
          turnId: notice.taskId,
          richOutputJson: richOutput
        )
      }
    }
    return resolved
  }

  private func globalProactiveTranscriptText(_ message: GlobalProactiveMessage) -> String {
    let title = message.title.trimmingCharacters(in: .whitespacesAndNewlines)
    let content = message.content.trimmingCharacters(in: .whitespacesAndNewlines)
    if title.isEmpty { return content }
    if content.isEmpty { return title }
    return "\(title)\n\n\(content)"
  }

  private func globalProactiveInterventionHistory() -> GlobalInterventionHistory {
    var topicTimestamps: [String: Int64] = [:]
    var timestamps: [Int64] = []
    for message in globalProactiveMessages where message.status == .delivered {
      let timestamp = max(message.deliveredAtMillis, message.createdAtMillis)
      guard timestamp > 0 else { continue }
      timestamps.append(timestamp)
      let topic = GlobalAgentText.normalize(message.topic)
      if !topic.isEmpty {
        topicTimestamps[topic] = max(topicTimestamps[topic] ?? 0, timestamp)
      }
    }
    return GlobalInterventionHistory(
      notificationTimestamps: timestamps,
      lastTopicNotificationMillis: topicTimestamps,
      countedDeliveryGroupIds: globalProactiveMessages
        .filter { $0.deliveryBudgetCounted }
        .map(\.deliveryGroupId)
    )
  }

  @discardableResult
  func markGlobalProactiveInboxViewed(_ item: GlobalProactiveInboxItem) -> Bool {
    let before = globalProactiveMessages
    let updated = GlobalProactiveInboxPolicy.markViewed(
      messages: globalProactiveMessages,
      messageIds: item.messageIds,
      nowMillis: Self.nowMillis()
    )
    guard updated != globalProactiveMessages else { return false }
    return commitGlobalProactiveMessages(expected: before, updated: Array(updated.suffix(500)))
  }

  @discardableResult
  func recordGlobalInsightFeedback(
    inboxItem: GlobalProactiveInboxItem,
    kind: GlobalAgentFeedbackKind
  ) -> Bool {
    let targetIds = inboxItem.messageIds
    guard !targetIds.isEmpty else { return false }
    let beforeMessages = globalProactiveMessages, beforeFeedback = globalAgentFeedback
    let now = Self.nowMillis()
    var matched = 0
    var updatedMessages = globalProactiveMessages
    var updatedFeedback = globalAgentFeedback.filter { !targetIds.contains($0.proactiveMessageId) }

    for index in updatedMessages.indices where targetIds.contains(updatedMessages[index].id) {
      matched += 1
      var message = updatedMessages[index]
      message.viewedAtMillis = max(message.viewedAtMillis, now)
      switch kind {
      case .helpful:
        if message.status == .pending || message.status == .notified || message.status == .delivering {
          message.status = .delivered
          message.deliveredAtMillis = max(message.deliveredAtMillis, now)
        }
      case .notRelevant, .tooFrequent:
        message.status = .dismissed
      }
      updatedMessages[index] = message
      updatedFeedback.append(
        GlobalAgentFeedback(
          proactiveMessageId: message.id,
          deliveryGroupId: message.deliveryGroupId.ifBlank(inboxItem.key),
          conversationId: message.deliveredConversationId
            .ifBlank(inboxItem.destinationConversationId)
            .ifBlank(message.sourceConversationId),
          topic: message.topic.ifBlank(inboxItem.topic),
          target: message.target,
          kind: kind,
          createdAtMillis: now
        )
      )
    }

    guard matched > 0 else { return false }
    guard commitGlobalProactiveState(expectedMessages: beforeMessages, messages: Array(updatedMessages.suffix(500)),
      expectedFeedback: beforeFeedback, feedback: Array(updatedFeedback.suffix(500))) else { return false }
    for message in updatedMessages where targetIds.contains(message.id) {
      AgentCognitiveEvalBridge.recordFeedback(messageId: message.id, kind: kind)
    }
    return true
  }
}
