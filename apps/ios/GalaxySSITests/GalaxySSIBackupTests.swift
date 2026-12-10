import CryptoKit
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIBackupTests: XCTestCase {
  func testSigningIdentityUpgradePreservesBothCurvesAndRejectsMixedBackups() throws {
    let secrets = InMemorySecretStore()
    let legacy = P256.Signing.PrivateKey()
    try secrets.setString(legacy.rawRepresentation.base64EncodedString(), account: ProfileSigningCurve.p256.account)
    let defaults = try XCTUnwrap(UserDefaults(suiteName: UUID().uuidString))
    let old = GalaxySSIStore(defaults: defaults, secrets: secrets)
    let oldPayload = old.exportBackupPayload()
    XCTAssertEqual(oldPayload.identity?.kind, ProfileSigningCurve.p256.rawValue)
    let fresh = makeStore()
    let newPayload = fresh.exportBackupPayload()
    XCTAssertEqual(newPayload.identity?.kind, ProfileSigningCurve.p384.rawValue)
    var mixed = oldPayload
    mixed.identity = newPayload.identity
    XCTAssertThrowsError(try fresh.restoreBackupPayload(mixed))
    XCTAssertEqual(fresh.exportBackupPayload().identity, newPayload.identity)
    var dataOnly = oldPayload
    dataOnly.identity = nil
    XCTAssertThrowsError(try fresh.restoreBackupPayload(dataOnly))
    XCTAssertEqual(fresh.profile, newPayload.profile)
    XCTAssertNoThrow(try old.restoreBackupPayload(dataOnly))
    try fresh.restoreBackupPayload(oldPayload)
    XCTAssertEqual(fresh.exportBackupPayload().identity, oldPayload.identity)
    try fresh.restoreBackupPayload(newPayload)
    XCTAssertEqual(fresh.exportBackupPayload().identity, newPayload.identity)
  }

  func testMissingProfileWithTwoSigningKeysRequiresMatchingBackup() throws {
    let secrets = InMemorySecretStore()
    let first = GalaxySSIStore(defaults: try XCTUnwrap(UserDefaults(suiteName: UUID().uuidString)), secrets: secrets)
    let backup = first.exportBackupPayload()
    try secrets.setString(P256.Signing.PrivateKey().rawRepresentation.base64EncodedString(), account: ProfileSigningCurve.p256.account)
    let defaults = try XCTUnwrap(UserDefaults(suiteName: UUID().uuidString))
    let store = GalaxySSIStore(defaults: defaults, secrets: secrets)
    XCTAssertTrue(store.savedStateUnavailable)
    XCTAssertThrowsError(try store.restoreBackupPayload(makeStore().exportBackupPayload()))
    try store.restoreBackupPayload(backup)
    XCTAssertFalse(store.savedStateUnavailable)
    XCTAssertEqual(GalaxySSIStore(defaults: defaults, secrets: secrets).profile, backup.profile)
  }

  func testPBKDF2SHA256MatchesKnownVector() throws {
    let key = try GalaxySSIBackupManager.pbkdf2SHA256(
      password: "password",
      salt: Data("salt".utf8),
      iterations: 1,
      keyByteCount: 32
    )

    XCTAssertEqual(key.hexString(), "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b")
  }

  func testEncryptedBackupRootUsesAuthenticatedChunkEnvelope() throws {
    let data = try GalaxySSIBackupManager.exportBackup(
      store: makeStore(),
      password: "password123",
      includeContacts: true,
      includeMessages: true,
      iterations: 32
    )
    let root = try GalaxySSIBackupManager.decodeStreamingRoot(from: data)

    XCTAssertEqual(GalaxySSIBackupManager.iterations, 600_000)
    XCTAssertEqual(root.version, 3)
    XCTAssertEqual(root.type, "galaxyssi_backup")
    XCTAssertEqual(root.kdf, "pbkdf2-hmac-sha256")
    XCTAssertEqual(root.cipher, "aes-256-gcm")
    XCTAssertEqual(root.iterations, 32)
    XCTAssertEqual(Data(base64Encoded: root.salt)?.count, 16)
    XCTAssertEqual(root.chunkByteCount, 64 * 1024)
    XCTAssertFalse(root.chunks.isEmpty)
    XCTAssertEqual(root.chunks.map(\.plaintextByteCount).reduce(0, +), root.plaintextByteCount)
    XCTAssertEqual(Data(base64Encoded: root.chunks[0].nonce)?.count, 12)
    XCTAssertEqual(Data(base64Encoded: root.footer)?.count, 32)
    XCTAssertEqual(root.knowledgeRowCount, 0)
    XCTAssertTrue((root.knowledgeRecords ?? []).isEmpty)
  }

  func testKnowledgeRowsUseIndividuallyAuthenticatedRecords() throws {
    let store = makeStore()
    let imported = store.importAgentKnowledge(
      title: "Private runbook",
      content: "Rotate the local service key after a recovery.",
      source: "local:runbook"
    )
    XCTAssertEqual(imported.count, 1)

    let encrypted = try GalaxySSIBackupManager.exportBackup(
      store: store,
      password: "password123",
      iterations: 32
    )
    var root = try GalaxySSIBackupManager.decodeStreamingRoot(from: encrypted)
    XCTAssertEqual(root.knowledgeRowCount, 1)
    XCTAssertEqual(root.knowledgeRecords?.count, 1)
    XCTAssertEqual(root.knowledgeRecords?.first?.identitySHA256.count, 64)
    let restored = try GalaxySSIBackupManager.importBackup(data: encrypted, password: "password123")
    XCTAssertEqual(restored.agentData.knowledge, imported)

    var record = try XCTUnwrap(root.knowledgeRecords?.first)
    var ciphertext = try XCTUnwrap(Data(base64Encoded: record.ciphertext))
    ciphertext[0] ^= 0x01
    record.ciphertext = ciphertext.base64EncodedString()
    root.knowledgeRecords = [record]
    XCTAssertThrowsError(try GalaxySSIBackupManager.importBackup(
      data: JSONEncoder().encode(root),
      password: "password123"
    ))
  }

  func testBackupRestoresCloudAPISecretsAndLocalState() throws {
    let store = makeStore()
    store.updateProfileName("Alice")
    _ = try store.addCloudModelContact(
      displayName: "Model A",
      provider: "OpenAI",
      modelId: "model-a",
      endpoint: "https://api.example.com/v1/chat/completions",
      apiKey: "sk-test",
      apiStyle: .openAICompatible
    )
    store.updateVoiceSettings {
      $0.wakeListeningEnabled = true
      $0.preferredLocaleIdentifier = "en-US"
      $0.wakeWords = ["GalaxySSI", "custom wake"]
      $0.wakeProvider = .androidASR
      $0.wakeModel = VoiceSettings.defaultWakeModel
      $0.wakeThreshold = 0.72
      $0.welcomeText = "Ready for voice work."
      $0.asrProvider = .localWhisperCpp
      $0.asrModelId = "base"
      $0.asrRuntimeMode = .accurate
      $0.ttsProvider = .microsoftEdge
      $0.microsoftVoice = MicrosoftTTSVoiceCatalog.xiaoxiaoDragonHDFlash
      $0.targetContactId = "cloud:openai"
      $0.speakReplies = false
      $0.routingMode = .contact
    }
    store.updateLanguagePolicy {
      $0.responseLanguage = "zh-CN"
      $0.asrLanguage = "en-US"
      $0.ttsLanguage = "zh-TW"
    }
    store.updateDisplaySettings {
      $0.textScale = .extraLarge
    }
    store.updateAgentSafetySettings {
      $0.taskExecutionMode = .planOnly
      $0.permissionMode = .autoLowRisk
      $0.highRiskGuard = false
      $0.memoryCapture = false
      $0.connectorCallsAllowed = false
      $0.executionPaused = true
    }
    store.selectAgentTaskBudgetProfile(.privateMode)
    store.updateAgentTaskBudget {
      $0.maxInputTokens = 42_000
      $0.networkPolicy = .offlineOnly
      $0.allowPaidProviders = false
    }
    store.upsertCustomDeviceConnector(
      CustomDeviceConnector(
        id: "custom-device-office",
        name: "Office Light",
        transport: .mqtt,
        endpoint: "mqtt://broker.local",
        commandTarget: "topic/light/office",
        username: "user",
        authToken: "device-token",
        risk: .high
      )
    )
    store.updateHomeAssistantSettings {
      $0.enabled = true
      $0.baseUrl = "http://homeassistant.local:8123/"
      $0.accessToken = "ha-token"
      $0.defaultEntityId = "light.office"
    }
    store.updateModelPlannerSettings {
      $0.enabled = true
      $0.cloudContactId = "cloud:openai"
      $0.dynamicReplanning = false
      $0.maxReplans = 5
      $0.shareAgentOutputsWithPlanner = true
      $0.maxToolCalls = 24
      $0.noProgressTimeoutSeconds = 600
    }
    _ = try store.addServerLink(from: pairingQRCode())
    store.markServerPaired(desktopId: "desktop-test")
    store.appendIncoming("desktop hello", from: "hermes")
    store.markContactRead("hermes", at: Date(timeIntervalSince1970: 2_000_000_000))
    store.appendOutgoing("hello desktop", to: "hermes", status: .sent)

    let encrypted = try GalaxySSIBackupManager.exportBackup(
      store: store,
      password: "password123",
      includeContacts: true,
      includeMessages: true,
      iterations: 32
    )
    let payload = try GalaxySSIBackupManager.importBackup(data: encrypted, password: "password123")
    XCTAssertTrue(payload.privacyManifest.includesDisplaySettings)
    XCTAssertTrue(payload.privacyManifest.includesAgentSafetySettings)
    XCTAssertTrue(payload.privacyManifest.includesAgentTaskBudget)
    XCTAssertTrue(payload.privacyManifest.includesCustomDeviceConnectors)
    XCTAssertTrue(payload.privacyManifest.includesHomeAssistantSettings)
    XCTAssertTrue(payload.privacyManifest.includesModelPlannerSettings)
    let restored = makeStore()
    try restored.restoreBackupPayload(payload)

    XCTAssertEqual(restored.profile.name, "Alice")
    XCTAssertEqual(restored.voiceSettings.preferredLocaleIdentifier, "en_US")
    XCTAssertEqual(restored.languagePolicy.responseLanguage, "zh-CN")
    XCTAssertEqual(restored.languagePolicy.ttsLanguage, "zh-TW")
    XCTAssertEqual(restored.displaySettings.textScale, .extraLarge)
    XCTAssertEqual(restored.agentSafetySettings.taskExecutionMode, .planOnly)
    XCTAssertEqual(restored.agentSafetySettings.permissionMode, .autoLowRisk)
    XCTAssertFalse(restored.agentSafetySettings.highRiskGuard)
    XCTAssertFalse(restored.agentSafetySettings.memoryCapture)
    XCTAssertFalse(restored.agentSafetySettings.connectorCallsAllowed)
    XCTAssertTrue(restored.agentSafetySettings.executionPaused)
    XCTAssertEqual(restored.agentTaskBudget.profile, .custom)
    XCTAssertEqual(restored.agentTaskBudget.maxInputTokens, 42_000)
    XCTAssertEqual(restored.agentTaskBudget.networkPolicy, .offlineOnly)
    XCTAssertFalse(restored.agentTaskBudget.allowPaidProviders)
    XCTAssertEqual(restored.customDeviceConnectors.count, 1)
    XCTAssertEqual(restored.customDeviceConnectors[0].id, "custom-device-office")
    XCTAssertEqual(restored.customDeviceConnectors[0].transport, .mqtt)
    XCTAssertEqual(restored.customDeviceConnectors[0].authToken, "device-token")
    XCTAssertEqual(restored.customDeviceConnectors[0].risk, .high)
    XCTAssertTrue(restored.homeAssistantSettings.configured)
    XCTAssertEqual(restored.homeAssistantSettings.baseUrl, "http://homeassistant.local:8123")
    XCTAssertEqual(restored.homeAssistantSettings.accessToken, "ha-token")
    XCTAssertEqual(restored.homeAssistantSettings.defaultEntityId, "light.office")
    XCTAssertTrue(restored.modelPlannerSettings.enabled)
    XCTAssertEqual(restored.modelPlannerSettings.cloudContactId, "cloud:openai")
    XCTAssertFalse(restored.modelPlannerSettings.dynamicReplanning)
    XCTAssertEqual(restored.modelPlannerSettings.maxReplans, 5)
    XCTAssertTrue(restored.modelPlannerSettings.shareAgentOutputsWithPlanner)
    XCTAssertEqual(restored.modelPlannerSettings.maxToolCalls, 24)
    XCTAssertEqual(restored.modelPlannerSettings.noProgressTimeoutSeconds, 600)
    XCTAssertTrue(restored.voiceSettings.wakeListeningEnabled)
    XCTAssertEqual(restored.voiceSettings.wakeWords, ["GalaxySSI", "custom wake"])
    XCTAssertEqual(restored.voiceSettings.wakeProvider, .androidASR)
    XCTAssertEqual(restored.voiceSettings.wakeModel, VoiceSettings.defaultWakeModel)
    XCTAssertEqual(restored.voiceSettings.wakeThreshold, 0.72)
    XCTAssertEqual(restored.voiceSettings.welcomeText, "Ready for voice work.")
    XCTAssertEqual(restored.voiceSettings.asrProvider, .localWhisperCpp)
    XCTAssertEqual(restored.voiceSettings.asrModelId, "base")
    XCTAssertEqual(restored.voiceSettings.asrRuntimeMode, .accurate)
    XCTAssertEqual(restored.voiceSettings.ttsProvider, .microsoftEdge)
    XCTAssertEqual(restored.voiceSettings.microsoftVoice, MicrosoftTTSVoiceCatalog.xiaoxiaoDragonHDFlash)
    XCTAssertEqual(restored.voiceSettings.targetContactId, "cloud:openai")
    XCTAssertFalse(restored.voiceSettings.speakReplies)
    XCTAssertEqual(restored.voiceSettings.routingMode, .contact)
    XCTAssertEqual(restored.serverLinks.first?.desktopId, "desktop-test")
    XCTAssertEqual(restored.messages(for: "hermes").last?.content, "hello desktop")
    XCTAssertEqual(restored.conversationSummary(for: "hermes").unreadCount, 0)
    let cloudContact = try XCTUnwrap(restored.contact(id: "cloud:openai"))
    XCTAssertEqual(cloudContact.cloudModels.count, 1)
    XCTAssertEqual(restored.apiKey(for: cloudContact.cloudModels[0]), "sk-test")
  }

  func testBackupRejectsWrongPassword() throws {
    let encrypted = try GalaxySSIBackupManager.exportBackup(
      store: makeStore(),
      password: "password123",
      includeContacts: true,
      includeMessages: true,
      iterations: 32
    )

    XCTAssertThrowsError(try GalaxySSIBackupManager.importBackup(data: encrypted, password: "not-right"))
  }

  func testBackupRejectsTamperedChunkBeforeReturningPayload() throws {
    let encrypted = try GalaxySSIBackupManager.exportBackup(
      store: makeStore(),
      password: "password123",
      iterations: 32
    )
    var root = try GalaxySSIBackupManager.decodeStreamingRoot(from: encrypted)
    var chunk = try XCTUnwrap(Data(base64Encoded: root.chunks[0].ciphertext))
    chunk[0] ^= 0x01
    root.chunks[0].ciphertext = chunk.base64EncodedString()
    let tampered = try JSONEncoder().encode(root)

    XCTAssertThrowsError(try GalaxySSIBackupManager.importBackup(
      data: tampered,
      password: "password123"
    ))
  }

  func testBackupRejectsMissingFinalChunk() throws {
    let store = makeStore()
    for offset in 0..<300 {
      store.appendIncoming(String(repeating: "x", count: 500), from: "peer-\(offset)")
    }
    let encrypted = try GalaxySSIBackupManager.exportBackup(
      store: store,
      password: "password123",
      iterations: 32
    )
    var root = try GalaxySSIBackupManager.decodeStreamingRoot(from: encrypted)
    XCTAssertGreaterThan(root.chunks.count, 1)
    root.chunks.removeLast()
    let truncated = try JSONEncoder().encode(root)

    XCTAssertThrowsError(try GalaxySSIBackupManager.importBackup(
      data: truncated,
      password: "password123"
    ))
  }

  func testLegacyVersionOneBackupRemainsImportable() throws {
    let payload = makeStore().exportBackupPayload()
    let legacy = try GalaxySSIBackupManager.encryptLegacyPayload(
      payload,
      password: "password123",
      iterations: 32
    )

    let imported = try GalaxySSIBackupManager.importBackup(data: legacy, password: "password123")
    XCTAssertEqual(imported.platform, payload.platform)
    XCTAssertEqual(imported.profile, payload.profile)
    XCTAssertEqual(imported.privacyManifest, payload.privacyManifest)
    XCTAssertEqual(imported.agentData, payload.agentData)
  }

  func testVersionTwoChunkedBackupRemainsImportable() throws {
    let store = makeStore()
    _ = store.importAgentKnowledge(
      title: "Legacy knowledge",
      content: "This row remains readable from a version two archive.",
      source: "local:legacy"
    )
    let payload = store.exportBackupPayload()
    let chunked = try GalaxySSIBackupManager.encryptChunkedPayloadForCompatibility(
      payload,
      password: "password123",
      iterations: 32
    )

    XCTAssertEqual(try GalaxySSIBackupManager.decodeStreamingRoot(from: chunked).version, 2)
    XCTAssertEqual(
      try GalaxySSIBackupManager.importBackup(data: chunked, password: "password123"),
      payload
    )
  }

  func testLegacyReaderRejectsUnsupportedKDFCountAsAParameterError() throws {
    let password = "password123"
    let legacy = try GalaxySSIBackupManager.encryptLegacyPayload(
      makeStore().exportBackupPayload(), password: password, iterations: 1
    )
    var root = try GalaxySSIBackupManager.decodeRoot(from: legacy)
    for count in [0, GalaxySSIBackupManager.iterations + 1] {
      root.iterations = count
      XCTAssertThrowsError(try GalaxySSIBackupManager.importBackup(
        data: JSONEncoder().encode(root), password: password
      )) { error in
        XCTAssertEqual(error.localizedDescription,
          GalaxySSIError.invalidPayload("Unsupported backup KDF iteration count.").localizedDescription)
      }
    }
  }

  func testWritersRejectKDFCountsOutsideReaderPolicy() {
    let payload = makeStore().exportBackupPayload()
    let count = GalaxySSIBackupManager.iterations + 1
    XCTAssertThrowsError(try GalaxySSIBackupManager.encryptLegacyPayload(payload, password: "password123", iterations: count))
    XCTAssertThrowsError(try GalaxySSIBackupManager.encryptPayload(payload, password: "password123", iterations: count))
  }

  func testSealedByteCountsUseMeasuredLengthAndRequireWholeTag() {
    XCTAssertTrue(GalaxySSIBackupManager.matchesSealedLength(16, plaintext: 0))
    XCTAssertTrue(GalaxySSIBackupManager.matchesSealedLength(17, plaintext: 1))
    XCTAssertFalse(GalaxySSIBackupManager.matchesSealedLength(15, plaintext: 0))
    XCTAssertFalse(GalaxySSIBackupManager.matchesSealedLength(17, plaintext: -1))
    XCTAssertFalse(GalaxySSIBackupManager.matchesSealedLength(17, plaintext: Int.max))
  }

  func testBackupRejectsShortPassword() {
    XCTAssertThrowsError(try GalaxySSIBackupManager.exportBackup(
      store: makeStore(),
      password: "short",
      includeContacts: true,
      includeMessages: true,
      iterations: 32
    ))
  }

  private func makeStore() -> GalaxySSIStore {
    let suite = "GalaxySSIBackupTests-\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suite)!
    defaults.removePersistentDomain(forName: suite)
    return GalaxySSIStore(defaults: defaults, secrets: InMemorySecretStore())
  }

  private func pairingQRCode() -> PairingQRCode {
    PairingQRCode(
      desktopId: "desktop-test",
      desktopName: "Test Mac",
      desktopFingerprint: String(repeating: "a", count: 64),
      pairingTopic: GalaxySSILinkProtocol.pairingTopic(
        secret: Data(repeating: 3, count: 32).base64URLEncodedString()
      ),
      pairingToken: String(repeating: "t", count: 43),
      pairingSecret: Data(repeating: 3, count: 32),
      access: PairingAccess(
        profile: GalaxySSILinkProtocol.accessRestricted,
        scopes: [
          GalaxySSILinkProtocol.scopeAgentChat,
          GalaxySSILinkProtocol.scopeExplicitAttachments,
          GalaxySSILinkProtocol.scopeTaskWorkspace
        ]
      ),
      controlAuthorizationToken: "",
      raw: [:]
    )
  }
}
