import XCTest
import SQLite3
@testable import GalaxySSI

final class GlobalProactiveDeliveryTests: XCTestCase {
  func testPublicAttentionDispatchExcludesPrivateContextAndUsesScopedRoute() throws {
    var settings = GlobalAgentSettings()
    var preferences = PublicAttentionPreferences()
    preferences.enabled = true
    preferences.allowPairedModel = true
    settings.publicAttention = preferences
    var state = GlobalResearchExecutorState()
    PublicAttentionResearchPolicy.reconcile(&state, settings: settings, nowMillis: 100_000)
    let privateRoute = GlobalResearchExecutorResource(id: "private-model", transport: .cloudModel)
    let publicRoute = GlobalResearchExecutorResource(id: "paired-public", transport: .pairedAgent)
    let step = try XCTUnwrap(GlobalResearchExecutorPolicy.executeNext(state: state, resources: [privateRoute],
      publicAttentionResources: [publicRoute], context: .init(conversationContext: "PRIVATE_CHAT_MARKER",
        realtimeContext: "PRIVATE_REALTIME_MARKER", worldContext: "PRIVATE_MEMORY_MARKER"), nowMillis: 100_000))
    let request = try XCTUnwrap(step.state.dispatchRequests.first)
    XCTAssertEqual(step.state.dispatchRequests.count, 1)
    XCTAssertEqual(request.resourceId, publicRoute.id)
    XCTAssertTrue(request.conversationId.hasPrefix(PublicAttentionResearchPolicy.conversationPrefix))
    XCTAssertFalse(request.prompt.contains("PRIVATE_"))
    XCTAssertFalse(settings.allowPairedAgentCognition)
    XCTAssertTrue(PublicAttentionResearchPolicy.allows(request, settings: settings))
    var reply = AgentConnectorResponse(sourceMessageId: request.sourceMessageId, contactId: request.contactId,
      conversationId: request.conversationId, turnId: request.turnId, taskId: request.taskId)
    XCTAssertTrue(PublicAttentionResearchPolicy.matches(reply, request: request))
    reply.turnId = "different-turn"
    XCTAssertFalse(PublicAttentionResearchPolicy.matches(reply, request: request))
    settings.publicAttention?.allowPairedModel = false
    XCTAssertFalse(PublicAttentionResearchPolicy.allows(request, settings: settings))
  }

  func testPublicAttentionAcceptsOnlyExactOriginalExcerptsOnSupportedPublishers() throws {
    let quote = "This release includes a new API for running the task without connecting to a remote service."
    let data = try JSONSerialization.data(withJSONObject: ["items": [
      ["url": "https://github.blog/release", "quote": quote],
      ["url": "https://127.0.0.1/internal", "quote": quote],
      ["url": "https://github.blog/release", "quote": quote]
    ]])
    let candidates = PublicAttentionResearchPolicy.candidates(String(decoding: data, as: UTF8.self))
    XCTAssertEqual(candidates.count, 1)
    let candidate = try XCTUnwrap(candidates.first)
    let changed = PublicNewsOriginalBody(title: "Publisher", paragraphs: [quote + " Additional context."])
    let excerpt = try XCTUnwrap(PublicAttentionResearchPolicy.capturedExcerpt(candidate, in: changed))
    XCTAssertEqual(PublicAttentionResearchPolicy.sourceLinks(excerpt), [candidate.url])
    XCTAssertNil(PublicAttentionResearchPolicy.capturedExcerpt(candidate,
      in: PublicNewsOriginalBody(title: "Publisher", paragraphs: [quote.replacingOccurrences(of: "without", with: "by")])))
  }

  func testPublicAttentionAlertRespectsModeAndTopicOptIn() {
    var settings = GlobalAgentSettings()
    var preferences = PublicAttentionPreferences()
    preferences.enabled = true
    settings.publicAttention = preferences
    var finding = message(id: "finding")
    finding.sourceConversationId = "attention-research:macro"
    finding.status = .delivered
    finding.urgent = false
    XCTAssertFalse(PublicAttentionResearchPolicy.shouldAlert(finding, settings: settings))
    settings.publicAttention?.alertMode = .all
    XCTAssertTrue(PublicAttentionResearchPolicy.shouldAlert(finding, settings: settings))
    settings.publicAttention?.alertMode = .silent
    XCTAssertFalse(PublicAttentionResearchPolicy.shouldAlert(finding, settings: settings))
    settings.publicAttention?.alertMode = .all
    settings.publicAttention?.enabled = false
    XCTAssertFalse(PublicAttentionResearchPolicy.shouldAlert(finding, settings: settings))
  }

  func testAttentionCatalogAndPreferencesSurviveGlobalSettingsRoundTrip() throws {
    XCTAssertEqual(PublicAttentionCatalog.defaults.count, 31)
    XCTAssertEqual(Set(PublicAttentionCatalog.defaults.map(\.id)).count, 31)
    XCTAssertEqual(PublicAttentionCatalog.defaults.filter { $0.group == .finance }.count, 15)
    var preferences = PublicAttentionPreferences()
    let definition = try XCTUnwrap(PublicAttentionCatalog.defaults.first)
    var edited = definition
    edited.enabled = false
    edited.scope = "Central bank publications only"
    preferences.setTopic(edited, relativeTo: definition)
    let custom = PublicAttentionCatalog.Topic(id: UUID().uuidString, group: .custom, title: "Custom", scope: "Public releases")
    preferences.setTopic(custom, relativeTo: nil)
    preferences.toggleSaved("finding", retaining: ["finding"])
    let settings = GlobalAgentSettings(publicAttention: preferences).normalized
    let roundTrip = try JSONDecoder().decode(GlobalAgentSettings.self, from: JSONEncoder().encode(settings))
    XCTAssertEqual(roundTrip.publicAttention, preferences)
    XCTAssertEqual(roundTrip.publicAttention?.catalog.count, 32)
    XCTAssertEqual(roundTrip.publicAttention?.topics[definition.id]?.scope, edited.scope)
    XCTAssertEqual(roundTrip.publicAttention?.topics[definition.id]?.enabled, false)
    XCTAssertEqual(roundTrip.publicAttention?.savedKeys, ["finding"])
    XCTAssertNil(try JSONDecoder().decode(GlobalAgentSettings.self, from: Data("{}".utf8)).publicAttention)
  }

  func testPublicAttentionTaskLifecycleLeavesUnrelatedResearchAlone() throws {
    var state = GlobalResearchExecutorState()
    let privateTask = GlobalResearchTask(id: "private", sourceEventId: "private-event",
      sourceConversationId: "private-chat", topic: "Private topic", question: "Private context",
      depth: .quickFact, preferredSources: [], createdAtMillis: 1, updatedAtMillis: 1)
    state.upsert(privateTask)
    var settings = GlobalAgentSettings()
    PublicAttentionResearchPolicy.reconcile(&state, settings: settings, nowMillis: 2)
    XCTAssertEqual(state.tasks, [privateTask])
    var preferences = PublicAttentionPreferences()
    preferences.enabled = true
    settings.publicAttention = preferences
    PublicAttentionResearchPolicy.reconcile(&state, settings: settings, nowMillis: 3)
    XCTAssertEqual(state.tasks.count, 32)

    var tracked = try XCTUnwrap(state.task(id: "attention-research:macro"))
    tracked.status = .running
    tracked.result = "Previously observed public announcement"
    tracked.lastResultFingerprint = "baseline"
    state.upsert(tracked)
    PublicAttentionResearchPolicy.reconcile(&state, settings: settings, nowMillis: 4)
    XCTAssertEqual(state.task(id: tracked.id), tracked)

    let topic = try XCTUnwrap(PublicAttentionCatalog.defaults.first)
    preferences.setEnabled(false, topic: topic)
    settings.publicAttention = preferences
    PublicAttentionResearchPolicy.reconcile(&state, settings: settings, nowMillis: 5)
    XCTAssertEqual(state.task(id: tracked.id)?.status, .paused)
    XCTAssertEqual(state.task(id: tracked.id)?.result, tracked.result)
    preferences.setEnabled(true, topic: topic)
    settings.publicAttention = preferences
    PublicAttentionResearchPolicy.reconcile(&state, settings: settings, nowMillis: 6)
    XCTAssertEqual(state.task(id: tracked.id)?.status, .queued)
    XCTAssertEqual(state.task(id: tracked.id)?.lastResultFingerprint, tracked.lastResultFingerprint)
    XCTAssertEqual(state.task(id: privateTask.id), privateTask)
  }

  func testDeliveryWakeKeepsOneSuccessorWhenResultsArriveDuringDelivery() {
    var state = GlobalProactiveDeliveryWake.State()
    XCTAssertTrue(state.request())
    XCTAssertFalse(state.request())
    state.begin()
    XCTAssertFalse(state.request())
    XCTAssertFalse(state.request())
    XCTAssertTrue(state.end())
    state.begin()
    XCTAssertFalse(state.end())
    XCTAssertTrue(state.request())
  }

  @MainActor
  func testBatchPublicationDoesNotRewriteOrWakeForDeliveredReplays() throws {
    let suite = "proactive-replay-\(UUID().uuidString)"
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let store = GalaxySSIStore(defaults: defaults, secrets: InMemorySecretStore())
    let original = message(id: "committed")
    var delivered = original
    delivered.status = .delivered
    var wakes = 0
    let listener = GlobalProactiveDeliveryListener { wakes += 1 }
    GlobalProactiveDeliveryBus.addListener(listener)
    defer { GlobalProactiveDeliveryBus.removeListener(listener) }
    XCTAssertEqual(store.appendGlobalProactiveMessages([delivered, original]).count, 1)
    XCTAssertEqual(wakes, 1)
    XCTAssertTrue(store.appendGlobalProactiveMessages([original]).isEmpty)
    XCTAssertTrue(store.appendGlobalProactiveMessages([]).isEmpty)
    XCTAssertEqual(store.appendGlobalProactiveMessage(original)?.status, .delivered)
    XCTAssertEqual(wakes, 1)
  }

  func testNewsEligibilityDoesNotEnableOrUnpauseLearning() {
    let news = message(id: "attention-feed:news-1")
    let insight = message(id: "world-model:insight")
    var settings = GlobalAgentSettings(enabled: false, proactiveInsightsEnabled: false)
    XCTAssertTrue(GlobalProactiveDeliveryPolicy.allowsInboxDelivery(news, settings: settings))
    XCTAssertTrue(GlobalProactiveDeliveryPolicy.allowsNotification(news, settings: settings))
    XCTAssertFalse(GlobalProactiveDeliveryPolicy.allowsInboxDelivery(insight, settings: settings))
    XCTAssertFalse(GlobalProactiveDeliveryPolicy.allowsNotification(insight, settings: settings))
    settings.notificationsEnabled = false
    XCTAssertTrue(GlobalProactiveDeliveryPolicy.allowsInboxDelivery(news, settings: settings))
    XCTAssertFalse(GlobalProactiveDeliveryPolicy.allowsNotification(news, settings: settings))
    XCTAssertFalse(settings.enabled)
  }

  @MainActor
  func testPausedStoreRetainsInsightsAndDeliversOnlyNewsAcrossReload() throws {
    let suite = "paused-learning-\(UUID().uuidString)"
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let secrets = InMemorySecretStore()
    let store = GalaxySSIStore(defaults: defaults, secrets: secrets)
    let conversation = store.createAgentSession(title: "News and insights")
    var news = message(id: "attention-feed:news-1")
    var insight = message(id: "world-model:insight")
    news.sourceConversationId = conversation.id
    insight.sourceConversationId = conversation.id
    news.urgent = true
    insight.urgent = true
    store.updateGlobalAgentSettings { $0.enabled = false }
    store.appendGlobalProactiveMessage(news)
    store.appendGlobalProactiveMessage(insight)
    XCTAssertTrue(store.save())

    let reopened = GalaxySSIStore(defaults: defaults, secrets: secrets)
    XCTAssertFalse(reopened.globalAgentSettings.enabled)
    XCTAssertNotNil(reopened.agentSession(id: conversation.id))
    XCTAssertEqual(reopened.deliverPendingGlobalProactiveMessages().map(\.id), [news.id])
    XCTAssertEqual(reopened.globalProactiveMessages.first { $0.id == insight.id }?.status, .pending)
    XCTAssertEqual(reopened.globalProactiveMessages.first { $0.id == news.id }?.status, .delivered)
    XCTAssertTrue(reopened.deliverPendingGlobalProactiveMessages().isEmpty)
    XCTAssertTrue(GalaxySSIGlobalAgentRuntimeBridge.processResearchCycle(store: reopened).dispatchRequests.isEmpty)
    XCTAssertEqual(GalaxySSIGlobalAgentRuntimeBridge.processLongHorizonCycle(store: reopened).reconciledGoalCount, 0)
    XCTAssertFalse(reopened.globalAgentSettings.enabled)
  }

  func testForegroundDeliverySignalCanBeSubscribedAndRemoved() {
    var calls = 0
    let listener = GlobalProactiveDeliveryListener {
      calls += 1
    }

    GlobalProactiveDeliveryBus.addListener(listener)
    GlobalProactiveDeliveryBus.signalReady()
    GlobalProactiveDeliveryBus.removeListener(listener)
    GlobalProactiveDeliveryBus.signalReady()

    XCTAssertEqual(calls, 1)
  }

  func testCurrentConversationDeliveryUsesItsEligibleSource() {
    let source = conversation(id: "source", title: "Current work")

    let route = GlobalProactiveConversationRouter.resolve(
      message: message(target: .currentConversation),
      conversations: [source],
      autoCreateConversationsEnabled: true
    )

    XCTAssertEqual(route?.kind, .source)
    XCTAssertEqual(route?.conversationId, source.id)
    XCTAssertEqual(route?.bindTopic, false)
  }

  func testRenamedAgentWorkspaceIsReusedThroughStableTopicOwnership() {
    let topicKey = GlobalProactiveConversationRouter.topicKey(topic)
    let renamed = conversation(
      id: "topic-workspace",
      title: "A user-selected title",
      createdByAgent: true,
      globalTopicKey: topicKey
    )

    let route = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [renamed],
      autoCreateConversationsEnabled: true
    )

    XCTAssertEqual(route?.kind, .boundTopic)
    XCTAssertEqual(route?.conversationId, renamed.id)
    XCTAssertEqual(route?.createConversation, false)
  }

  func testStrongestGraphWorkspaceWinsBeforeMostRecentlyUpdatedWorkspace() {
    let strongest = conversation(id: "strongest", title: "Primary project", updatedAt: 10)
    let newest = conversation(id: "newest", title: "Secondary project", updatedAt: 100)

    let route = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [newest, strongest],
      relatedConversationIds: [strongest.id, newest.id],
      autoCreateConversationsEnabled: true
    )

    XCTAssertEqual(route?.kind, .relatedTopic)
    XCTAssertEqual(route?.conversationId, strongest.id)
    XCTAssertEqual(route?.bindTopic, true)
  }

  func testPrivateOrPausedSourceCannotLeakIntoAnotherWorkspace() {
    let privateSource = conversation(id: "source", title: "Private", privateMode: true)
    let publicTopic = conversation(id: "topic", title: topic, createdByAgent: true)

    let privateRoute = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [privateSource, publicTopic],
      autoCreateConversationsEnabled: true
    )
    let pausedSource = conversation(id: "source", title: "Paused", trackingPaused: true)
    let pausedRoute = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [pausedSource, publicTopic],
      autoCreateConversationsEnabled: true
    )

    XCTAssertNil(privateRoute)
    XCTAssertNil(pausedRoute)
  }

  func testDeletedExternalSourceCannotRecreateItsTopicWorkspace() {
    let route = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [],
      autoCreateConversationsEnabled: true,
      excludedConversationIds: ["source"]
    )

    XCTAssertNil(route)
  }

  func testUnmatchedDurableTopicCreatesOneOwnedChildWorkspace() {
    let route = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [conversation(id: "source", title: "Current work")],
      autoCreateConversationsEnabled: true
    )

    XCTAssertEqual(route?.kind, .createTopic)
    XCTAssertEqual(route?.createConversation, true)
    XCTAssertEqual(route?.parentConversationId, "source")
    XCTAssertEqual(route?.topicKey, GlobalProactiveConversationRouter.topicKey(topic))
  }

  func testAgentCreatedTopicProducesOneSourceWorkspaceNoticeContract() {
    let destination = conversation(
      id: "topic-workspace",
      title: "Runtime reliability",
      createdByAgent: true,
      parentConversationId: "source"
    )

    let notice = GlobalProactiveTopicNoticePolicy.create(
      message: message(target: .newConversation),
      destination: destination
    )

    XCTAssertEqual(notice?.parentConversationId, "source")
    XCTAssertEqual(notice?.destinationConversationId, "topic-workspace")
    XCTAssertEqual(notice?.dedupeKey, "global-agent-topic-created:topic-workspace")
    XCTAssertEqual(notice?.actionLabel, "Open topic")
    XCTAssertTrue(notice?.text.contains("Runtime reliability") == true)
  }

  func testSourceNoticeCannotBeCreatedForUserOwnedOrUnrelatedWorkspace() {
    let userOwned = conversation(id: "user-topic", title: "User topic")
    let unrelated = conversation(
      id: "agent-topic",
      title: "Agent topic",
      createdByAgent: true,
      parentConversationId: "different-source"
    )

    XCTAssertNil(GlobalProactiveTopicNoticePolicy.create(
      message: message(target: .newConversation),
      destination: userOwned
    ))
    XCTAssertNil(GlobalProactiveTopicNoticePolicy.create(
      message: message(target: .newConversation),
      destination: unrelated
    ))
  }

  func testDisabledAutoCreationFallsBackToEligibleSource() {
    let source = conversation(id: "source", title: "Current work")

    let route = GlobalProactiveConversationRouter.resolve(
      message: message(target: .newConversation),
      conversations: [source],
      autoCreateConversationsEnabled: false
    )

    XCTAssertEqual(route?.kind, .sourceFallback)
    XCTAssertEqual(route?.conversationId, source.id)
  }

  func testExternalConversationFallsBackToMostRecentWorkspaceWhenCreationIsDisabled() {
    let older = conversation(id: "older", title: "Older workspace", updatedAt: 10)
    let recent = conversation(id: "recent", title: "Recent workspace", updatedAt: 20)
    var external = message(target: .currentConversation)
    external.sourceConversationId = "contact:external"

    let route = GlobalProactiveConversationRouter.resolve(
      message: external,
      conversations: [older, recent],
      autoCreateConversationsEnabled: false
    )

    XCTAssertEqual(route?.kind, .sourceFallback)
    XCTAssertEqual(route?.conversationId, recent.id)
  }

  private func message(
    id: String = "message",
    target: GlobalProactiveTarget = .currentConversation
  ) -> GlobalProactiveMessage {
    GlobalProactiveMessage(
      id: id,
      sourceEventId: "event",
      sourceConversationId: "source",
      target: target,
      title: "GalaxySSI insight",
      content: "A material result is ready.",
      topic: topic,
      urgent: false,
      createdAtMillis: 1
    )
  }

  private func conversation(
    id: String,
    title: String,
    updatedAt: Int64 = 1,
    privateMode: Bool = false,
    trackingPaused: Bool = false,
    createdByAgent: Bool = false,
    globalTopicKey: String = "",
    parentConversationId: String = ""
  ) -> AgentConversation {
    AgentConversation(
      id: id,
      title: title,
      createdAt: 1,
      updatedAt: updatedAt,
      privateMode: privateMode,
      createdByAgent: createdByAgent,
      parentConversationId: parentConversationId,
      trackingPaused: trackingPaused,
      globalTopicKey: globalTopicKey
    )
  }

  private let topic = "GalaxySSI global autonomy"
}

@MainActor
final class GlobalProactiveTranscriptCommitTests: XCTestCase {
  func testFailedSingleCommitReleasesWithoutCountingAndRetryDeliversOnce() throws {
    try withFixture { store, conversation, database in
      let now = GalaxySSIStore.nowMillis()
      store.globalProactiveMessages = [pending("single", conversation: conversation.id, now: now)]
      try failWrites(database)
      XCTAssertTrue(store.deliverPendingGlobalProactiveMessages(nowMillis: now).isEmpty)
      let failed = try XCTUnwrap(store.globalProactiveMessages.first)
      XCTAssertEqual(failed.status, .pending)
      XCTAssertEqual(failed.lastDeliveryError, "Transcript persistence failed")
      XCTAssertEqual(failed.deliveryLeaseExpiresAtMillis, 0)
      XCTAssertFalse(failed.deliveryBudgetCounted)
      XCTAssertEqual(failed.deliveredAtMillis, 0)
      XCTAssertTrue(store.agentSessionMessages(conversation.id).isEmpty)
      XCTAssertFalse(store.messagesByContact["hermes", default: []].contains { $0.remoteMessageId == "global-agent:single" })
      try execute(database, "DROP TRIGGER fail_proactive_commit")
      XCTAssertEqual(store.deliverPendingGlobalProactiveMessages(nowMillis: now + 1).map(\.id), ["single"])
      XCTAssertEqual(store.agentSessionMessages(conversation.id).filter { $0.remoteMessageId == "global-agent:single" }.count, 1)
      XCTAssertTrue(store.globalProactiveMessages[0].deliveryBudgetCounted)
      XCTAssertTrue(store.deliverPendingGlobalProactiveMessages(nowMillis: now + 2).isEmpty)
    }
  }

  func testFailedDigestRetriesItsOriginalMembershipBeforeNewArrivals() throws {
    try withFixture { store, conversation, database in
      let now = GalaxySSIStore.nowMillis()
      store.globalProactiveMessages = (0..<3).map { pending("digest-\($0)", conversation: conversation.id, now: now, digest: true) }
      try failWrites(database)
      XCTAssertTrue(store.deliverPendingGlobalProactiveMessages(nowMillis: now).isEmpty)
      XCTAssertTrue(store.globalProactiveMessages.allSatisfy { $0.status == .pending && !$0.deliveryBudgetCounted })
      let group = try XCTUnwrap(store.globalProactiveMessages.first?.deliveryGroupId)
      XCTAssertFalse(group.isEmpty)
      store.globalProactiveMessages.append(pending("new", conversation: conversation.id, now: now + 1, digest: true))
      let newerTarget = store.createAgentConversation(title: "New digest",
        globalTopicKey: GlobalProactiveConversationRouter.topicKey("global-digest"))
      try execute(database, "DROP TRIGGER fail_proactive_commit")
      XCTAssertEqual(Set(store.deliverPendingGlobalProactiveMessages(nowMillis: now + 2).map(\.id)), Set((0..<3).map { "digest-\($0)" }))
      XCTAssertEqual(store.globalProactiveMessages.first { $0.id == "new" }?.status, .pending)
      let rows = store.agentSessionMessages(conversation.id).filter { $0.remoteMessageId == "global-agent-digest:\(group)" }
      XCTAssertEqual(rows.count, 1)
      XCTAssertFalse(rows.first?.content.contains("content-new") == true)
      XCTAssertTrue(store.agentSessionMessages(newerTarget.id).isEmpty)
    }
  }

  func testExactReplayAndIdentityCollisionsNeverRewriteTheCommittedRow() throws {
    try withFixture { store, conversation, _ in
      func write(_ content: String = "original", turn: String = "global-agent:exact", remote: String = "global-agent:exact") -> Bool {
        store.persistGlobalProactiveTranscript(content, conversationId: conversation.id, turnId: turn,
          remoteMessageId: remote, traceStage: "global_agent_proactive_delivery")
      }
      XCTAssertTrue(write())
      let original = try XCTUnwrap(store.agentSessionMessages(conversation.id).first)
      XCTAssertTrue(write())
      XCTAssertFalse(write("changed"))
      XCTAssertFalse(write(turn: "different-turn"))
      XCTAssertFalse(write(remote: "different-remote"))
      XCTAssertEqual(store.agentSessionMessages(conversation.id), [original])
      let other = store.createAgentConversation(title: "Other")
      XCTAssertFalse(store.persistGlobalProactiveTranscript("original", conversationId: other.id,
        turnId: original.turnId, remoteMessageId: original.remoteMessageId, traceStage: "global_agent_proactive_delivery"))
      XCTAssertTrue(store.agentSessionMessages(other.id).isEmpty)
    }
  }

  func testPersistedTranscriptBeforeCompletionIsRecoveredWithoutDuplicate() throws {
    try withFixture { store, conversation, _ in
      let now = GalaxySSIStore.nowMillis()
      var message = pending("recover", conversation: conversation.id, now: now)
      message.status = .delivering
      message.deliveryConversationId = conversation.id
      message.deliveryGroupId = message.id
      message.deliveryLeaseExpiresAtMillis = now - 1
      store.globalProactiveMessages = [message]
      XCTAssertTrue(store.persistGlobalProactiveTranscript(message.title + "\n\n" + message.content,
        conversationId: conversation.id, turnId: "global-agent:recover", remoteMessageId: "global-agent:recover",
        traceStage: "global_agent_proactive_delivery"))
      let original = try XCTUnwrap(store.agentSessionMessages(conversation.id).first)
      XCTAssertEqual(store.deliverPendingGlobalProactiveMessages(nowMillis: now).map(\.id), [message.id])
      XCTAssertEqual(store.agentSessionMessages(conversation.id), [original])
    }
  }

  func testExistingTranscriptDoesNotBypassACommitFailure() throws {
    try withFixture { store, conversation, database in
      let now = GalaxySSIStore.nowMillis()
      let message = pending("stored", conversation: conversation.id, now: now)
      XCTAssertTrue(store.persistGlobalProactiveTranscript(message.title + "\n\n" + message.content,
        conversationId: conversation.id, turnId: "global-agent:stored", remoteMessageId: "global-agent:stored",
        traceStage: "global_agent_proactive_delivery"))
      store.globalProactiveMessages = [message]
      try failWrites(database)
      XCTAssertTrue(store.deliverPendingGlobalProactiveMessages(nowMillis: now).isEmpty)
      XCTAssertEqual(store.globalProactiveMessages[0].status, .pending)
      XCTAssertFalse(store.globalProactiveMessages[0].deliveryBudgetCounted)
      XCTAssertEqual(store.agentSessionMessages(conversation.id).count, 1)
    }
  }

  func testMissingAndBlankTargetsCannotCommitOrPublishCacheRows() throws {
    try withFixture { store, _, _ in
      for target in ["", "missing"] {
        XCTAssertFalse(store.persistGlobalProactiveTranscript("content", conversationId: target,
          turnId: "global-agent:missing", remoteMessageId: "global-agent:missing", traceStage: "global_agent_proactive_delivery"))
      }
      XCTAssertFalse(store.messagesByContact["hermes", default: []].contains { $0.remoteMessageId == "global-agent:missing" })
    }
  }

  func testPrivatePausedAndArchivedTargetsCannotReceiveNewTranscripts() throws {
    try withFixture { store, conversation, _ in
      func write() -> Bool {
        store.persistGlobalProactiveTranscript("content", conversationId: conversation.id,
          turnId: "global-agent:scope", remoteMessageId: "global-agent:scope", traceStage: "global_agent_proactive_delivery")
      }
      XCTAssertTrue(store.setAgentSessionTrackingPaused(id: conversation.id, paused: true))
      XCTAssertFalse(write())
      XCTAssertTrue(store.setAgentSessionTrackingPaused(id: conversation.id, paused: false))
      XCTAssertTrue(store.setAgentSessionPrivateMode(id: conversation.id, privateMode: true))
      XCTAssertFalse(write())
      XCTAssertTrue(store.setAgentSessionPrivateMode(id: conversation.id, privateMode: false))
      XCTAssertTrue(store.archiveAgentSession(id: conversation.id))
      XCTAssertFalse(write())
      XCTAssertTrue(store.agentSessionMessages(conversation.id).isEmpty)
    }
  }

  func testInvalidRetryDestinationDoesNotStarveANewIndependentDigest() throws {
    try withFixture { store, conversation, database in
      let now = GalaxySSIStore.nowMillis()
      store.globalProactiveMessages = (0..<3).map { pending("old-\($0)", conversation: conversation.id, now: now, digest: true) }
      try failWrites(database)
      XCTAssertTrue(store.deliverPendingGlobalProactiveMessages(nowMillis: now).isEmpty)
      try execute(database, "DROP TRIGGER fail_proactive_commit")
      XCTAssertTrue(store.archiveAgentSession(id: conversation.id))
      let destination = store.createAgentConversation(title: "Independent digest",
        globalTopicKey: GlobalProactiveConversationRouter.topicKey("global-digest"))
      store.globalProactiveMessages.append(contentsOf: (0..<3).map {
        pending("fresh-\($0)", conversation: destination.id, now: now + 1, digest: true)
      })
      XCTAssertEqual(Set(store.deliverPendingGlobalProactiveMessages(nowMillis: now + 2).map(\.id)),
        Set((0..<3).map { "fresh-\($0)" }))
      XCTAssertTrue(store.globalProactiveMessages.filter { $0.id.hasPrefix("old-") }.allSatisfy {
        $0.status == .pending && !$0.deliveryBudgetCounted
      })
      XCTAssertEqual(store.agentSessionMessages(destination.id).count, 1)
      XCTAssertTrue(store.agentSessionMessages(conversation.id).isEmpty)
    }
  }

  private func pending(_ id: String, conversation: String, now: Int64, digest: Bool = false) -> GlobalProactiveMessage {
    GlobalProactiveMessage(id: id, sourceEventId: "event-" + id, sourceConversationId: conversation,
      target: digest ? .globalDigest : .currentConversation, title: "Insight", content: "content-" + id,
      topic: "topic-" + id, urgent: true, createdAtMillis: now)
  }

  private func failWrites(_ database: OpaquePointer) throws {
    try execute(database, "CREATE TRIGGER fail_proactive_commit BEFORE INSERT ON chat_messages BEGIN SELECT RAISE(ABORT,'forced'); END")
  }

  private func execute(_ database: OpaquePointer, _ sql: String) throws {
    guard sqlite3_exec(database, sql, nil, nil, nil) == SQLITE_OK else {
      throw NSError(domain: "GlobalProactiveTranscriptCommitTests", code: Int(sqlite3_errcode(database)))
    }
  }

  private func withFixture(_ action: (GalaxySSIStore, AgentConversation, OpaquePointer) throws -> Void) throws {
    let suite = "GlobalProactiveTranscriptCommitTests-" + UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let store = GalaxySSIStore(defaults: defaults, secrets: InMemorySecretStore())
    store.globalAgentSettings.enabled = true
    store.globalAgentSettings.proactiveInsightsEnabled = true
    store.globalAgentSettings.autoCreateConversationsEnabled = false
    store.globalAgentSettings.dailyMessageBudget = 12
    let conversation = store.createAgentConversation(title: "Proactive commit",
      globalTopicKey: GlobalProactiveConversationRouter.topicKey("global-digest"))
    let identifier = try XCTUnwrap(defaults.string(forKey: "galaxyssi_agent_conversation_database_id_v1"))
    let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
      ?? FileManager.default.temporaryDirectory
    let file = root.appendingPathComponent("GalaxySSI/History/chat-history-\(identifier).sqlite")
    var database: OpaquePointer?
    XCTAssertEqual(sqlite3_open(file.path, &database), SQLITE_OK)
    let opened = try XCTUnwrap(database)
    defer { sqlite3_close(opened) }
    try action(store, conversation, opened)
  }
}

@MainActor
final class GlobalProactiveStateCommitTests: XCTestCase {
  func testFailedJointSaveRollsBackBothArraysAndPreservesCiphertext() throws {
    try withStore { store, secrets, defaults, conversation in
      let message = pending("joint", conversation: conversation.id)
      XCTAssertNotNil(store.appendGlobalProactiveMessage(message))
      let before = store.globalProactiveMessages, feedback = store.globalAgentFeedback
      let encrypted = defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey)
      var changed = message
      changed.status = .dismissed
      let vote = GlobalAgentFeedback(proactiveMessageId: message.id, deliveryGroupId: message.id,
        conversationId: conversation.id, topic: message.topic, target: message.target,
        kind: .notRelevant, createdAtMillis: GalaxySSIStore.nowMillis())
      secrets.rejectState = true
      XCTAssertFalse(store.commitGlobalProactiveState(expectedMessages: before, messages: [changed],
        expectedFeedback: feedback, feedback: [vote]))
      XCTAssertEqual(store.globalProactiveMessages, before)
      XCTAssertEqual(store.globalAgentFeedback, feedback)
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), encrypted)
      secrets.rejectState = false
      let reopened = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertEqual(reopened.globalProactiveMessages, before)
      XCTAssertEqual(reopened.globalAgentFeedback, feedback)
    }
  }

  func testJointSaveWritesOnceAndReopensMessagesAndFeedbackTogether() throws {
    try withStore { store, secrets, defaults, conversation in
      let message = pending("one-write", conversation: conversation.id)
      let vote = GlobalAgentFeedback(proactiveMessageId: message.id, deliveryGroupId: message.id,
        conversationId: conversation.id, topic: message.topic, target: message.target,
        kind: .helpful, createdAtMillis: GalaxySSIStore.nowMillis())
      let reads = secrets.stateReads
      XCTAssertTrue(store.commitGlobalProactiveState(expectedMessages: store.globalProactiveMessages, messages: [message],
        expectedFeedback: store.globalAgentFeedback, feedback: [vote]))
      XCTAssertEqual(secrets.stateReads, reads + 1)
      let reopened = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertEqual(reopened.globalProactiveMessages, [message])
      XCTAssertEqual(reopened.globalAgentFeedback, [vote])
    }
  }

  func testStaleMessageOrFeedbackExpectationStopsBeforeStorage() throws {
    try withStore { store, secrets, _, conversation in
      let message = pending("current", conversation: conversation.id)
      XCTAssertNotNil(store.appendGlobalProactiveMessage(message))
      let reads = secrets.stateReads
      XCTAssertFalse(store.commitGlobalProactiveMessages(expected: [], updated: []))
      let stale = GlobalAgentFeedback(proactiveMessageId: "stale", deliveryGroupId: "stale",
        conversationId: conversation.id, topic: "stale", target: .currentConversation,
        kind: .helpful, createdAtMillis: 1)
      XCTAssertFalse(store.commitGlobalProactiveState(expectedMessages: [message], messages: [],
        expectedFeedback: [stale], feedback: []))
      XCTAssertEqual(secrets.stateReads, reads)
      XCTAssertEqual(store.globalProactiveMessages, [message])
      XCTAssertTrue(store.globalAgentFeedback.isEmpty)
    }
  }

  func testAppendFailuresReturnNoReceiptAndDoNotWakeDelivery() throws {
    try withStore { store, secrets, _, conversation in
      let original = pending("original", conversation: conversation.id)
      XCTAssertNotNil(store.appendGlobalProactiveMessage(original))
      var wakes = 0
      let listener = GlobalProactiveDeliveryListener { wakes += 1 }
      GlobalProactiveDeliveryBus.addListener(listener)
      defer { GlobalProactiveDeliveryBus.removeListener(listener) }
      secrets.rejectState = true
      let other = pending("other", conversation: conversation.id)
      XCTAssertTrue(store.appendGlobalProactiveMessages([other]).isEmpty)
      XCTAssertNil(store.appendGlobalProactiveMessage(other))
      XCTAssertNil(store.appendGlobalProactiveMessage(original))
      XCTAssertEqual(store.globalProactiveMessages, [original])
      XCTAssertEqual(wakes, 0)
    }
  }

  func testFailedSingleAndDigestClaimsNeverWriteTranscriptOrAdvanceAttempts() throws {
    for digest in [false, true] {
      try withStore { store, secrets, defaults, conversation in
        let messages = (0..<(digest ? 3 : 1)).map { pending("claim-\($0)", conversation: conversation.id, digest: digest) }
        XCTAssertEqual(store.appendGlobalProactiveMessages(messages).count, messages.count)
        secrets.rejectState = true
        XCTAssertTrue(store.deliverPendingGlobalProactiveMessages().isEmpty)
        XCTAssertEqual(store.globalProactiveMessages, messages)
        XCTAssertTrue(store.agentSessionMessages(conversation.id).isEmpty)
        secrets.rejectState = false
        let reopened = GalaxySSIStore(defaults: defaults, secrets: secrets)
        XCTAssertEqual(reopened.globalProactiveMessages, messages)
        XCTAssertTrue(reopened.globalProactiveMessages.allSatisfy { $0.deliveryAttemptCount == 0 && !$0.deliveryBudgetCounted })
      }
    }
  }

  func testFailedViewedNotificationAndFeedbackUpdatesStayRetryable() throws {
    try withStore { store, secrets, defaults, conversation in
      var message = pending("feedback", conversation: conversation.id)
      message.status = .delivered
      message.deliveredAtMillis = GalaxySSIStore.nowMillis()
      XCTAssertNotNil(store.appendGlobalProactiveMessage(message))
      let item = try XCTUnwrap(store.globalProactiveInboxItems().first)
      let encrypted = defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey)
      secrets.rejectState = true
      XCTAssertFalse(store.markPublicAttentionNotified(message.id))
      XCTAssertFalse(store.markGlobalProactiveInboxViewed(item))
      XCTAssertFalse(store.recordGlobalInsightFeedback(inboxItem: item, kind: .notRelevant))
      XCTAssertEqual(store.globalProactiveMessages, [message])
      XCTAssertTrue(store.globalAgentFeedback.isEmpty)
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), encrypted)
      secrets.rejectState = false
      XCTAssertTrue(store.markPublicAttentionNotified(message.id))
      XCTAssertTrue(store.markGlobalProactiveInboxViewed(item))
      XCTAssertTrue(store.recordGlobalInsightFeedback(inboxItem: item, kind: .notRelevant))
      let reopened = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertEqual(reopened.globalAgentFeedback.first?.kind, .notRelevant)
      XCTAssertEqual(reopened.globalProactiveMessages.first?.status, .dismissed)
    }
  }

  func testCompletionSaveFailureRetainsCommittedTranscriptForLeaseRecovery() throws {
    try withStore { store, secrets, defaults, conversation in
      let now = GalaxySSIStore.nowMillis()
      var claimed = pending("recover-state", conversation: conversation.id)
      claimed.status = .delivering
      claimed.deliveryConversationId = conversation.id
      claimed.deliveryGroupId = claimed.id
      claimed.deliveryLeaseExpiresAtMillis = now + 1_000
      XCTAssertNotNil(store.appendGlobalProactiveMessage(claimed))
      XCTAssertTrue(store.persistGlobalProactiveTranscript(claimed.title + "\n\n" + claimed.content,
        conversationId: conversation.id, turnId: "global-agent:" + claimed.id,
        remoteMessageId: "global-agent:" + claimed.id, traceStage: "global_agent_proactive_delivery"))
      var completed = claimed
      completed.status = .delivered
      completed.deliveryBudgetCounted = true
      secrets.rejectState = true
      XCTAssertFalse(store.commitGlobalProactiveMessages(expected: [claimed], updated: [completed]))
      XCTAssertEqual(store.globalProactiveMessages, [claimed])
      XCTAssertEqual(store.agentSessionMessages(conversation.id).count, 1)
      secrets.rejectState = false
      let reopened = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertEqual(reopened.globalProactiveMessages, [claimed])
      XCTAssertEqual(reopened.deliverPendingGlobalProactiveMessages(nowMillis: now + 1_001).map(\.id), [claimed.id])
      XCTAssertEqual(reopened.agentSessionMessages(conversation.id).count, 1)
    }
  }

  private func pending(_ id: String, conversation: String, digest: Bool = false) -> GlobalProactiveMessage {
    GlobalProactiveMessage(id: id, sourceEventId: id, sourceConversationId: conversation,
      target: digest ? .globalDigest : .currentConversation, title: "Insight", content: "Content-" + id,
      topic: id, urgent: true, createdAtMillis: GalaxySSIStore.nowMillis())
  }

  private final class StateFailureSecrets: GalaxySSISecretStore {
    var rejectState = false
    var stateReads = 0
    private var values: [String: String] = [:]
    func string(account: String) -> String? {
      if account == "state.encryption.aes256" {
        stateReads += 1
        if rejectState { return nil }
      }
      return values[account]
    }
    func setString(_ value: String, account: String) throws {
      if rejectState && account == "state.encryption.aes256" {
        throw NSError(domain: "GlobalProactiveStateCommitTests", code: 1)
      }
      values[account] = value
    }
    func delete(account: String) { values.removeValue(forKey: account) }
  }

  private func withStore(_ action: (GalaxySSIStore, StateFailureSecrets, UserDefaults, AgentConversation) throws -> Void) throws {
    let suite = "GlobalProactiveStateCommitTests-" + UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let secrets = StateFailureSecrets()
    let store = GalaxySSIStore(defaults: defaults, secrets: secrets)
    store.globalAgentSettings.enabled = true
    store.globalAgentSettings.proactiveInsightsEnabled = true
    store.globalAgentSettings.autoCreateConversationsEnabled = false
    store.globalAgentSettings.dailyMessageBudget = 12
    let conversation = store.createAgentConversation(title: "State commit",
      globalTopicKey: GlobalProactiveConversationRouter.topicKey("global-digest"))
    try action(store, secrets, defaults, conversation)
  }
}
