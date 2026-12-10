import XCTest
@testable import GalaxySSI

final class GalaxySSIConversationRenameTests: XCTestCase {
  func testNormalizationUsesAndroidUTF16LimitAndSingleLinePolicy() {
    typealias Policy = GalaxySSIConversationRenamePolicy
    XCTAssertEqual(Policy.normalize("  Name  "), "Name")
    XCTAssertEqual(Policy.normalize("\nName\n"), "Name")
    XCTAssertNotNil(Policy.normalize(String(repeating: "x", count: 72)))
    XCTAssertNil(Policy.normalize(String(repeating: "x", count: 73)))
    XCTAssertNotNil(Policy.normalize(String(repeating: "\u{1F680}", count: 36)))
    XCTAssertNil(Policy.normalize(String(repeating: "\u{1F680}", count: 37)))
    for raw in ["", "  ", "a\nb", "a\tb", "a\u{7F}b", "a\u{85}b", "a\u{2028}b", "a\u{2029}b"] {
      XCTAssertNil(Policy.normalize(raw))
    }
  }

  func testAtomicAgentRenamePreservesEveryOtherFieldAndDraftStatus() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let database = AgentConversationDatabase(fileURL: directory.appendingPathComponent("sessions.sqlite"), secrets: InMemorySecretStore())
    let original = AgentConversation(id: "session", title: "Before", createdAt: 1, updatedAt: 100,
      selectedModelOrAgent: "model", contextPolicy: "extended", summary: "summary", status: .archived,
      pinned: true, privateMode: true, inputTokens: 9, outputTokens: 10, trackingPaused: true, latestDialogueAt: 80)
    XCTAssertTrue(database.upsert(original))
    XCTAssertTrue(database.renameTitle(id: original.id, expected: "Before", title: "After"))
    var expected = original; expected.title = "After"
    XCTAssertEqual(database.read(original.id), expected)
    XCTAssertFalse(database.renameTitle(id: original.id, expected: "Before", title: "Stale"))
    XCTAssertFalse(database.renameTitle(id: "deleted", expected: "Before", title: "Resurrected"))
    XCTAssertFalse(database.renameTitle(id: original.id, expected: "After", title: "bad\nname"))
    let draft = AgentConversation(id: "draft", title: "Draft", createdAt: 2, updatedAt: 2)
    XCTAssertTrue(database.saveDraft(draft))
    XCTAssertTrue(database.renameTitle(id: "draft", expected: "Draft", title: "Renamed draft"))
    XCTAssertNil(database.read("draft"))
    XCTAssertEqual(database.readDraft("draft")?.title, "Renamed draft")
  }

  func testRowPatchKeepsIdentityPreviewsStatusAndSearchWhileSeparatingKinds() {
    let agent = GalaxySSIConversationHubItem(id: "same", kind: .agent, title: "Before", subtitle: "model",
      preview: "reply", updatedAt: Date(timeIntervalSince1970: 4), pinned: true, archived: false, searchableMetadata: "provider", unreadCount: 3)
    var contact = agent; contact.kind = .contact; contact.pinned = false
    let source = GalaxySSIConversationHubSections(pinned: [agent], recent: [contact])
    let patched = GalaxySSIConversationHubModels.renamedRows(source, kind: .agent, id: "same", title: "After", query: "reply")
    var expected = agent; expected.title = "After"
    XCTAssertEqual(patched.pinned, [expected])
    XCTAssertEqual(patched.recent, [contact])
    XCTAssertTrue(GalaxySSIConversationHubModels.renamedRows(source, kind: .agent, id: "same", title: "After", query: "Before").pinned.isEmpty)
    let renamed = GalaxySSIConversationHubModels.renamedRows(source, kind: .agent, id: "same", title: "After", query: "")
    XCTAssertTrue(GalaxySSIConversationHubModels.filteredRows(renamed, query: "After").recent.isEmpty)
    XCTAssertEqual(GalaxySSIConversationHubModels.filteredRows(renamed, query: "After").pinned.map(\.id), ["same"])
    XCTAssertEqual(GalaxySSIConversationHubModels.filteredRows(renamed, query: "Before").recent.map(\.kind), [.contact])
  }

  @MainActor
  func testContactPreparationPreservesUnknownRootFieldsAndCASRejectsConcurrentSave() throws {
    let suite = "rename-fixture-" + UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let secrets = InMemorySecretStore(), contact = fixtureContact()
    let object = try JSONSerialization.jsonObject(with: JSONEncoder.galaxySSI.encode(contact))
    var root: [String: Any] = ["profile": ["identityFingerprint": "owner"], "contacts": [object],
      "messagesByContact": ["untouched": ["message"]], "future_field": ["keep": true]]
    XCTAssertTrue(GalaxySSIEncryptedStateStore.write(try JSONSerialization.data(withJSONObject: root), defaults: defaults, secrets: secrets))
    let input = try XCTUnwrap(GalaxySSIEncryptedStateStore.contactRenameInput(defaults: defaults, secrets: secrets, owner: "owner", contact: contact, name: "Remark"))
    let prepared = try input.prepare()
    root["future_field"] = ["newer": true]
    XCTAssertTrue(GalaxySSIEncryptedStateStore.write(try JSONSerialization.data(withJSONObject: root), defaults: defaults, secrets: secrets))
    XCTAssertFalse(GalaxySSIEncryptedStateStore.commitContactRename(prepared, input: input, defaults: defaults))
    let fresh = try XCTUnwrap(GalaxySSIEncryptedStateStore.contactRenameInput(defaults: defaults, secrets: secrets, owner: "owner", contact: contact, name: "Remark"))
    XCTAssertTrue(try GalaxySSIEncryptedStateStore.commitContactRename(fresh.prepare(), input: fresh, defaults: defaults))
    let loaded = try XCTUnwrap(GalaxySSIEncryptedStateStore.load(defaults: defaults, secrets: secrets))
    let decoded = try XCTUnwrap(JSONSerialization.jsonObject(with: loaded) as? [String: Any])
    XCTAssertEqual((decoded["future_field"] as? [String: Bool])?["newer"], true)
    let contacts = try XCTUnwrap(decoded["contacts"] as? [[String: Any]])
    let changed = try JSONDecoder.galaxySSI.decode(GalaxySSIContact.self, from: JSONSerialization.data(withJSONObject: contacts[0]))
    var expected = contact; expected.name = "Remark"; expected.displayName = "Remark"; expected.updatedAt = changed.updatedAt
    XCTAssertEqual(changed, expected)
    let wrongOwner = try XCTUnwrap(GalaxySSIEncryptedStateStore.contactRenameInput(defaults: defaults, secrets: secrets, owner: "other", contact: changed, name: "Blocked"))
    XCTAssertThrowsError(try wrongOwner.prepare())
    var deleted = contact; deleted.deleted = true
    XCTAssertNil(GalaxySSIEncryptedStateStore.contactRenameInput(defaults: defaults, secrets: secrets, owner: "owner", contact: deleted, name: "Blocked"))
  }

  private func fixtureContact() -> GalaxySSIContact {
    .init(id: "contact", galaxySSIId: "peer", name: "Alice", displayName: "Alice", type: "human", agentKind: "",
      deliveryMode: .link, trustState: .verified, desktopId: "", desktopName: "", identityFingerprint: "peer-fingerprint",
      setupStatus: "ready", setupDetail: "", cloudProvider: "", cloudModels: [], selectedCloudModelId: "",
      deleted: false, createdAt: Date(timeIntervalSince1970: 1), updatedAt: Date(timeIntervalSince1970: 2))
  }
}

@MainActor
final class GalaxySSIEncryptedRootRecoveryTests: XCTestCase {
  func testUnreadableKeyNeverRotatesKeyOrWipesHistoryAndFreshOpenRecovers() throws {
    try withSeed { store, defaults, secrets, message in
      let root = defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey)
      let key = secrets.rootKey, writes = secrets.rootKeyWrites
      let identity = secrets.string(account: "identity.p384.private")
      secrets.hideRootKey = true
      let blocked = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertTrue(blocked.savedStateUnavailable)
      XCTAssertTrue(blocked.profile.identityFingerprint.isEmpty)
      XCTAssertTrue(blocked.contacts.isEmpty)
      XCTAssertFalse(blocked.save())
      XCTAssertFalse(blocked.canReadAgentTranscript)
      XCTAssertFalse(blocked.restoreRuntimePlaintextAfterForeground())
      XCTAssertNil(GalaxySSIStartupRuntime(defaults: defaults, secrets: secrets))
      XCTAssertFalse(GalaxySSIEncryptedStateStore.write(Data("replacement".utf8), defaults: defaults, secrets: secrets))
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), root)
      XCTAssertEqual(secrets.rootKey, key)
      XCTAssertEqual(secrets.rootKeyWrites, writes)
      XCTAssertEqual(secrets.string(account: "identity.p384.private"), identity)
      XCTAssertEqual(blocked.chatHistoryDatabase.message(id: message.id), message)
      secrets.hideRootKey = false
      XCTAssertFalse(blocked.save(), "A failed instance cannot save default state after the key returns")
      let restored = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertFalse(restored.savedStateUnavailable)
      XCTAssertEqual(restored.profile, store.profile)
      XCTAssertEqual(restored.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testEncryptedPresencePreventsFallbackToStaleLegacyPlaintext() throws {
    try withSeed { _, defaults, secrets, message in
      let legacy = try XCTUnwrap(GalaxySSIEncryptedStateStore.load(defaults: defaults, secrets: secrets))
      defaults.set(legacy, forKey: GalaxySSIEncryptedStateStore.legacyStateKey)
      let root = defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey)
      secrets.hideRootKey = true
      let blocked = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertTrue(blocked.savedStateUnavailable)
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), root)
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.legacyStateKey), legacy)
      XCTAssertEqual(blocked.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testCorruptCiphertextCannotBeReplacedEvenWithAReadableKey() throws {
    try withSeed { store, defaults, secrets, message in
      var corrupt = try XCTUnwrap(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey))
      corrupt[corrupt.startIndex] ^= 1
      defaults.set(corrupt, forKey: GalaxySSIEncryptedStateStore.stateKey)
      XCTAssertFalse(store.save())
      XCTAssertFalse(GalaxySSIEncryptedStateStore.write(Data("replacement".utf8), defaults: defaults, secrets: secrets))
      let blocked = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertTrue(blocked.savedStateUnavailable)
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), corrupt)
      XCTAssertEqual(blocked.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testAuthenticatedButUndecodableStateIsNotTreatedAsAnEmptyAccount() throws {
    try withSeed { store, defaults, secrets, message in
      XCTAssertTrue(GalaxySSIEncryptedStateStore.write(Data("unsupported-root".utf8), defaults: defaults, secrets: secrets))
      let root = defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey)
      XCTAssertFalse(store.save(), "A running instance must not overwrite a newly unreadable schema")
      let blocked = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertTrue(blocked.savedStateUnavailable)
      XCTAssertFalse(blocked.save())
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), root)
      XCTAssertEqual(blocked.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testWrongRootStorageTypeIsPreservedWithoutKeyReplacement() throws {
    try withSeed { _, defaults, secrets, message in
      defaults.set("unsupported-storage-type", forKey: GalaxySSIEncryptedStateStore.stateKey)
      let writes = secrets.rootKeyWrites
      XCTAssertFalse(GalaxySSIEncryptedStateStore.write(Data("replacement".utf8), defaults: defaults, secrets: secrets))
      let blocked = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertTrue(blocked.savedStateUnavailable)
      XCTAssertEqual(defaults.string(forKey: GalaxySSIEncryptedStateStore.stateKey), "unsupported-storage-type")
      XCTAssertEqual(secrets.rootKeyWrites, writes)
      XCTAssertEqual(blocked.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testMalformedStoredKeyCannotBeSilentlyReplaced() throws {
    try withSeed { _, defaults, secrets, _ in
      let root = defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey)
      secrets.rootKey = "not-base64"
      let writes = secrets.rootKeyWrites
      XCTAssertFalse(GalaxySSIEncryptedStateStore.write(Data("replacement".utf8), defaults: defaults, secrets: secrets))
      XCTAssertTrue(GalaxySSIStore(defaults: defaults, secrets: secrets).savedStateUnavailable)
      XCTAssertEqual(secrets.rootKey, "not-base64")
      XCTAssertEqual(secrets.rootKeyWrites, writes)
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), root)
    }
  }

  func testValidLegacyMigrationRequiresEncryptedRootAbsenceAndRetainsHistory() throws {
    try withSeed { store, defaults, secrets, message in
      let legacy = try XCTUnwrap(GalaxySSIEncryptedStateStore.load(defaults: defaults, secrets: secrets))
      defaults.removeObject(forKey: GalaxySSIEncryptedStateStore.stateKey)
      defaults.set(legacy, forKey: GalaxySSIEncryptedStateStore.legacyStateKey)
      let restored = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertFalse(restored.savedStateUnavailable)
      XCTAssertEqual(restored.profile, store.profile)
      XCTAssertNotNil(defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey))
      XCTAssertNil(defaults.object(forKey: GalaxySSIEncryptedStateStore.legacyStateKey))
      XCTAssertEqual(restored.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testMalformedLegacyStateRemainsBlockedAndUnchanged() throws {
    try withSeed { _, defaults, secrets, message in
      defaults.removeObject(forKey: GalaxySSIEncryptedStateStore.stateKey)
      let legacy = Data("malformed-legacy".utf8)
      defaults.set(legacy, forKey: GalaxySSIEncryptedStateStore.legacyStateKey)
      let blocked = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertTrue(blocked.savedStateUnavailable)
      XCTAssertNil(defaults.object(forKey: GalaxySSIEncryptedStateStore.stateKey))
      XCTAssertEqual(defaults.data(forKey: GalaxySSIEncryptedStateStore.legacyStateKey), legacy)
      XCTAssertEqual(blocked.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testMissingRootNeverClearsAnExistingSeparateChatDatabase() throws {
    try withSeed { _, defaults, secrets, message in
      defaults.removeObject(forKey: GalaxySSIEncryptedStateStore.stateKey)
      let fresh = GalaxySSIStore(defaults: defaults, secrets: secrets)
      XCTAssertFalse(fresh.savedStateUnavailable)
      XCTAssertEqual(fresh.chatHistoryDatabase.message(id: message.id), message)
    }
  }

  func testUnwritableFreshRootDoesNotConstructStartupRuntime() throws {
    let suite = "unwritable-root-" + UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let secrets = RootSecrets()
    secrets.rejectRootWrites = true
    XCTAssertNil(GalaxySSIStartupRuntime(defaults: defaults, secrets: secrets))
    XCTAssertNil(defaults.object(forKey: GalaxySSIEncryptedStateStore.stateKey))
  }

  private final class RootSecrets: GalaxySSISecretStore {
    var hideRootKey = false
    var rejectRootWrites = false
    var rootKeyWrites = 0
    private var values: [String: String] = [:]
    var rootKey: String? {
      get { values["state.encryption.aes256"] }
      set { values["state.encryption.aes256"] = newValue }
    }
    func string(account: String) -> String? {
      if hideRootKey && account == "state.encryption.aes256" { return nil }
      return values[account]
    }
    func setString(_ value: String, account: String) throws {
      if account == "state.encryption.aes256" {
        if rejectRootWrites { throw NSError(domain: "EncryptedRootRecovery", code: 1) }
        rootKeyWrites += 1
      }
      values[account] = value
    }
    func delete(account: String) { values.removeValue(forKey: account) }
  }

  private func withSeed(_ action: (GalaxySSIStore, UserDefaults, RootSecrets, ChatMessage) throws -> Void) throws {
    let suite = "encrypted-root-recovery-" + UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let secrets = RootSecrets()
    let store = GalaxySSIStore(defaults: defaults, secrets: secrets)
    XCTAssertFalse(store.savedStateUnavailable)
    let conversation = store.createAgentConversation(title: "Retained conversation")
    let message = store.appendIncoming("Retained message", from: "hermes", remoteMessageId: "retained-root-message",
      conversationId: conversation.id, turnId: "retained-root-turn")
    XCTAssertNotNil(store.chatHistoryDatabase.message(id: message.id))
    try action(store, defaults, secrets, message)
  }
}
