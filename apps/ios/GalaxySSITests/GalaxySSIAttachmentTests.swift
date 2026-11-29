import XCTest
import UIKit
@testable import GalaxySSI

final class GalaxySSIAttachmentTests: XCTestCase {
  func testDownloadsRetainSameNamedFilesPrivatelyWithoutOverwriting() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let privateDirectory = GalaxySSIPrivateChatFiles.directory("Downloads", applicationSupport: root)
    let staged = root.appendingPathComponent("staging")
    let a = Data("first".utf8)
    let b = Data("second".utf8)
    try a.write(to: staged)
    let first = try AgentIOSDownloadFilePolicy.retainDownload(staged, in: privateDirectory, id: 1, fileName: "report.pdf")
    XCTAssertFalse(FileManager.default.fileExists(atPath: staged.path))
    try b.write(to: staged)
    let second = try AgentIOSDownloadFilePolicy.retainDownload(staged, in: privateDirectory, id: 2, fileName: "report.pdf")
    XCTAssertNotEqual(first, second)
    XCTAssertTrue(GalaxySSIPrivateChatFiles.contains(first, in: privateDirectory))
    XCTAssertTrue(GalaxySSIPrivateChatFiles.contains(second, in: privateDirectory))
    XCTAssertEqual(try Data(contentsOf: first), a)
    XCTAssertEqual(try Data(contentsOf: second), b)
    XCTAssertEqual(AgentIOSDownloadFilePolicy.relativePath(for: first.lastPathComponent), "app_private/report.pdf")
    try a.write(to: staged)
    XCTAssertThrowsError(try AgentIOSDownloadFilePolicy.retainDownload(staged, in: privateDirectory,
      id: 3, fileName: "../escape.pdf"))
    let symlink = privateDirectory.appendingPathComponent("escape.pdf")
    try FileManager.default.createSymbolicLink(at: symlink, withDestinationURL: staged)
    XCTAssertFalse(GalaxySSIPrivateChatFiles.contains(symlink, in: privateDirectory))
  }

  @MainActor
  func testImageClipboardPreservesEncodedBytesAndDoesNotCopyAPath() throws {
    let clipboard = UIPasteboard.general.items
    defer { UIPasteboard.general.items = clipboard }
    let renderer = UIGraphicsImageRenderer(size: CGSize(width: 80, height: 40))
    let image = renderer.image { context in
      UIColor.green.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 80, height: 40))
    }
    let png = try XCTUnwrap(image.pngData())
    XCTAssertTrue(GalaxySSIImageClipboard.copy(png))
    XCTAssertNil(UIPasteboard.general.string)
    XCTAssertEqual(GalaxySSIImageClipboard.read(), png)
    XCTAssertEqual(GalaxySSIImageClipboard.prepared(png, original: true, crop: nil), png)
    let compressed = try XCTUnwrap(GalaxySSIImageClipboard.prepared(png, original: false, crop: nil))
    XCTAssertEqual(GalaxySSIImageClipboard.validated(compressed)?.preferredMIMEType, "image/jpeg")
    let cropped = try XCTUnwrap(GalaxySSIImageClipboard.prepared(png, original: true,
      crop: CGRect(x: 0, y: 0, width: 0.5, height: 1)))
    let cropImage = try XCTUnwrap(UIImage(data: cropped))
    XCTAssertEqual(cropImage.size.width * cropImage.scale, image.size.width * image.scale / 2)
    XCTAssertFalse(GalaxySSIImageClipboard.copy(Data("https://example.com/image.png".utf8)))
    UIPasteboard.general.string = "https://example.com/image.png"
    XCTAssertNil(GalaxySSIImageClipboard.read())
  }
  @MainActor
  func testScreenPageDownloadPreservesOriginalAndUsesStableCaptureFilename() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let id = UUID()
    let pdf = screenPagePDF(["Original article"])
    let saved = try AgentIOSScreenPagePDFDownloads.save(pdf: pdf, captureID: id, applicationSupport: root)
    XCTAssertEqual(saved.deletingLastPathComponent(), GalaxySSIPrivateChatFiles.directory("ScreenPagePDFs", applicationSupport: root))
    XCTAssertEqual(saved.lastPathComponent, "article-\(id.uuidString.lowercased()).pdf")
    XCTAssertEqual(try Data(contentsOf: saved), pdf)
    XCTAssertEqual(try AgentIOSScreenPagePDFDownloads.save(pdf: pdf, captureID: id, applicationSupport: root), saved)
    XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: saved.deletingLastPathComponent().path),
      [saved.lastPathComponent])
    XCTAssertThrowsError(try AgentIOSScreenPagePDFDownloads.save(pdf: Data(), captureID: id, applicationSupport: root))
    XCTAssertEqual(try Data(contentsOf: saved), pdf)
  }

  @MainActor
  func testScreenPagePDFCreatesOriginalAndEscapedPaginatedEvidence() throws {
    let pdf = screenPagePDF(["First page <script>hidden()</script>", "Second page"])
    let result = try AgentIOSScreenPagePDFCapture.collect(data: pdf)
    XCTAssertEqual(result.pageCount, 2)
    XCTAssertEqual(result.extractedPages, 2)
    XCTAssertFalse(result.truncated)
    XCTAssertEqual(result.attachments.map(\.mimeType), ["application/pdf", "text/plain", "text/html"])
    XCTAssertEqual(result.attachments[0].data, pdf)
    let text = String(decoding: result.attachments[1].data, as: UTF8.self)
    let html = String(decoding: result.attachments[2].data, as: UTF8.self)
    XCTAssertTrue(text.contains("[Page 2]"))
    XCTAssertTrue(text.contains("Second page"))
    XCTAssertTrue(html.contains("&lt;script&gt;"))
    XCTAssertFalse(html.contains("<script>"))
    XCTAssertTrue(html.contains("default-src 'none'"))
    let limited = try AgentIOSScreenPagePDFCapture.collect(data: pdf, maximumCharacters: 2)
    XCTAssertTrue(limited.truncated)
    XCTAssertEqual(limited.extractedPages, 1)
    XCTAssertEqual(limited.attachments[0].data, pdf)

    let root = FileManager.default.temporaryDirectory.appendingPathComponent("PagePDF-" + UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let staged = try AgentAttachmentWorkspaceStager.stage(conversationId: "owner", turnId: "turn-1",
      attachments: result.attachments, projectRoot: root)
    XCTAssertEqual(staged.count, 3)
    XCTAssertTrue(staged.allSatisfy { $0.relativePath.hasPrefix("inputs/turn-1/") })
    let owner = root.appendingPathComponent(AgentWorkspaceScope.id(conversationId: "owner"))
    XCTAssertEqual(try Data(contentsOf: owner.appendingPathComponent(staged[0].relativePath)), pdf)
    XCTAssertFalse(FileManager.default.fileExists(atPath:
      root.appendingPathComponent(AgentWorkspaceScope.id(conversationId: "other")).path))
  }

  @MainActor
  func testScreenPagePDFDoesNotTreatImageOnlyPagesAsVerifiedText() throws {
    let result = try AgentIOSScreenPagePDFCapture.collect(data: screenPagePDF([""]))
    XCTAssertEqual(result.emptyTextPages, 1)
    let text = String(decoding: result.attachments[1].data, as: UTF8.self)
    XCTAssertTrue(text.contains("Image-only pages have not been OCR-verified"))
    XCTAssertThrowsError(try AgentIOSScreenPagePDFCapture.collect(data: Data("not a PDF".utf8)))
    XCTAssertThrowsError(try AgentIOSScreenPagePDFCapture.collect(data:
      screenPagePDF(Array(repeating: "", count: AgentIOSScreenPagePDFCapture.maximumPages + 1)))) { error in
      XCTAssertEqual(error as? AgentIOSScreenPagePDFError, .pageLimit)
    }
  }

  @MainActor
  func testCancelledScreenPagePDFCollectionProducesNoBundle() async {
    let pdf = screenPagePDF(["Page"])
    let task = Task { try AgentIOSScreenPagePDFCapture.collect(data: pdf) }
    task.cancel()
    do {
      _ = try await task.value
      XCTFail("Cancelled collection must not produce attachments")
    } catch {
      XCTAssertTrue(error is CancellationError)
    }
  }

  @MainActor
  private func screenPagePDF(_ pages: [String]) -> Data {
    UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 400, height: 600)).pdfData { context in
      for text in pages {
        context.beginPage()
        (text as NSString).draw(at: CGPoint(x: 20, y: 20), withAttributes: [.font: UIFont.systemFont(ofSize: 14)])
      }
    }
  }

  func testLatestVisualContextUsesOnlyTheNewestUserImage() throws {
    let older = ChatMessage(
      contactId: "hermes", content: "", isMine: true, turnId: "turn-1",
      richOutputJson: AgentRichContentCodec.encode([
        AgentRichBlock(id: "old-image", type: .image, metadata: ["source": "user_attachment"])
      ])
    )
    let assistant = ChatMessage(
      contactId: "hermes", content: "result", isMine: false, turnId: "assistant-turn",
      richOutputJson: AgentRichContentCodec.encode([
        AgentRichBlock(id: "assistant-image", type: .image, metadata: ["source": "assistant_output"])
      ])
    )
    let latest = ChatMessage(
      contactId: "hermes", content: "", isMine: true, turnId: "turn-2",
      richOutputJson: AgentRichContentCodec.encode([
        AgentRichBlock(id: "homework-image", type: .image, metadata: ["source": "user_attachment"]),
        AgentRichBlock(id: "document", type: .file, metadata: ["source": "user_attachment"])
      ])
    )

    let reference = try XCTUnwrap(AgentConversationAttachmentContinuity.latestVisualReference(
      messages: [older, assistant, latest],
      currentTurnId: "turn-3"
    ))

    XCTAssertEqual(reference.turnId, "turn-2")
    XCTAssertEqual(reference.blocks.map(\.id), ["homework-image"])
  }

  func testRuntimePlaintextCleanupRemovesOnlyKnownTransientFiles() throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIRuntimePlaintextTests-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let recordingDirectory = root.appendingPathComponent("peer-voice-recordings", isDirectory: true)
    let captureDirectory = root.appendingPathComponent("galaxyssi/visible-capture", isDirectory: true)
    try FileManager.default.createDirectory(at: recordingDirectory, withIntermediateDirectories: true)
    try FileManager.default.createDirectory(at: captureDirectory, withIntermediateDirectories: true)
    let transientAudio = root.appendingPathComponent("voice_cmd_private.wav")
    let retained = root.appendingPathComponent("retained-model.bin")
    try Data([1]).write(to: transientAudio)
    try Data([2]).write(to: retained)

    GalaxySSIRuntimePlaintextProtection.clearKnownTemporaryFiles(roots: [root])

    XCTAssertFalse(FileManager.default.fileExists(atPath: recordingDirectory.path))
    XCTAssertFalse(FileManager.default.fileExists(atPath: captureDirectory.path))
    XCTAssertFalse(FileManager.default.fileExists(atPath: transientAudio.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: retained.path))
  }

  func testAttachmentAtRestLifecycleRemovesLegacyPlaintextRootsOnly() throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSILegacyAttachmentTests-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let legacy = root.appendingPathComponent("peer-incoming-attachments-v1", isDirectory: true)
    let encrypted = root.appendingPathComponent("peer-incoming-attachments-v2", isDirectory: true)
    try FileManager.default.createDirectory(at: legacy, withIntermediateDirectories: true)
    try FileManager.default.createDirectory(at: encrypted, withIntermediateDirectories: true)
    try Data("plaintext".utf8).write(to: legacy.appendingPathComponent("data.bin"))
    try Data("ciphertext".utf8).write(to: encrypted.appendingPathComponent("data.saenc"))

    GalaxySSIAttachmentAtRestCipher.removeLegacyPlaintextRoots(roots: [root])

    XCTAssertFalse(FileManager.default.fileExists(atPath: legacy.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: encrypted.path))
  }

  func testDraftAttachmentWipeClearsPayloadAndSource() {
    var attachments = [GalaxySSIDraftAttachment(
      displayName: "private.txt",
      mimeType: "text/plain",
      data: Data("sensitive".utf8),
      sourceDescription: "file:///private.txt"
    )]

    attachments.wipeSensitive()

    XCTAssertTrue(attachments.isEmpty)
  }

  func testAttachmentAtRestCipherAuthenticatesPurposeAndRejectsTampering() throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSICipherTests-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let file = root.appendingPathComponent("attachment.saenc")
    let plaintext = Data("private attachment".utf8)

    try cipher.write(plaintext, to: file, purpose: "test:attachment")

    XCTAssertTrue(cipher.isEncryptedFile(file))
    XCTAssertNotEqual(try Data(contentsOf: file), plaintext)
    XCTAssertEqual(try cipher.read(from: file, purpose: "test:attachment"), plaintext)
    XCTAssertThrowsError(try cipher.read(from: file, purpose: "test:other"))

    var tampered = try Data(contentsOf: file)
    tampered[tampered.index(before: tampered.endIndex)] ^= 0xff
    try tampered.write(to: file, options: [.atomic])
    XCTAssertThrowsError(try cipher.read(from: file, purpose: "test:attachment"))

    try cipher.write(plaintext, to: file, purpose: "test:attachment")
    let truncated = try Data(contentsOf: file).dropLast(12)
    try Data(truncated).write(to: file, options: [.atomic])
    XCTAssertThrowsError(try cipher.read(from: file, purpose: "test:attachment"))
  }

  func testAttachmentAtRestCipherMigratesLegacyPlaintext() throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSICipherMigrationTests-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let file = root.appendingPathComponent("legacy.bin")
    let plaintext = Data([9, 8, 7, 6])
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    try plaintext.write(to: file)

    XCTAssertEqual(
      try cipher.readMigratingPlaintext(from: file, purpose: "legacy:test"),
      plaintext
    )
    XCTAssertTrue(cipher.isEncryptedFile(file))
    XCTAssertEqual(try cipher.read(from: file, purpose: "legacy:test"), plaintext)
  }

  func testOutgoingPeerVoiceMovesFromCacheToDurableMessageStorage() throws {
    let container = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIPeerVoiceStoreTests-\(UUID().uuidString)", isDirectory: true)
    let root = container.appendingPathComponent("files/peer-message-attachments-v1", isDirectory: true)
    let cache = container.appendingPathComponent("cache", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: container) }
    try FileManager.default.createDirectory(at: cache, withIntermediateDirectories: true)
    let source = cache.appendingPathComponent("recording.m4a")
    let bytes = Data([1, 2, 3, 4])
    try bytes.write(to: source)
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = GalaxySSIPeerMessageAttachmentStore(
      rootURL: root,
      cacheRootURLs: [cache],
      cipher: cipher
    )

    let stored = try store.persistOutgoingVoice(
      sourceURL: source,
      messageID: "42",
      fileExtension: "m4a"
    )

    XCTAssertFalse(FileManager.default.fileExists(atPath: source.path))
    XCTAssertTrue(cipher.isEncryptedFile(stored))
    XCTAssertEqual(try cipher.read(from: stored, purpose: "peer-voice:42"), bytes)
    XCTAssertTrue(stored.path.replacingOccurrences(of: "\\", with: "/")
      .hasSuffix("peer-message-attachments-v1/outgoing/voice/msg_42.m4a.saenc"))
    let playback = try XCTUnwrap(store.resolveOutgoingVoice(displayName: "voice-42.m4a"))
    XCTAssertNotEqual(playback, stored)
    XCTAssertEqual(try Data(contentsOf: playback), bytes)
  }

  func testOutgoingOpusVoiceEncryptsDirectlyFromMemory() throws {
    let container = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIOpusVoiceStoreTests-\(UUID().uuidString)", isDirectory: true)
    let root = container.appendingPathComponent("files/peer-message-attachments-v2", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: container) }
    let bytes = Data("OggS-memory-only-opus".utf8)
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = GalaxySSIPeerMessageAttachmentStore(
      rootURL: root,
      cacheRootURLs: [],
      cipher: cipher
    )

    let stored = try store.persistOutgoingVoice(
      sourceURL: nil,
      fallbackData: bytes,
      messageID: "opus-42",
      fileExtension: "opus"
    )

    XCTAssertTrue(cipher.isEncryptedFile(stored))
    XCTAssertTrue(stored.lastPathComponent.hasSuffix("msg_opus-42.opus.saenc"))
    XCTAssertEqual(try cipher.read(from: stored, purpose: "peer-voice:opus-42"), bytes)
    let playback = try XCTUnwrap(store.resolveOutgoingVoice(displayName: "voice-opus-42.opus"))
    XCTAssertEqual(try Data(contentsOf: playback), bytes)
  }

  func testEncryptedPeerVoiceResolvesInMemoryWithoutPlaintextMaterialization() throws {
    let container = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIInMemoryVoiceTests-\(UUID().uuidString)", isDirectory: true)
    let root = container.appendingPathComponent("attachments", isDirectory: true)
    let cache = container.appendingPathComponent("cache", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: container) }
    let bytes = Data("OggS-encrypted-in-memory".utf8)
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = GalaxySSIPeerMessageAttachmentStore(
      rootURL: root,
      cacheRootURLs: [cache],
      cipher: cipher
    )
    let stored = try store.persistOutgoingVoice(
      sourceURL: nil,
      fallbackData: bytes,
      messageID: "memory-voice",
      fileExtension: "opus"
    )

    XCTAssertEqual(
      store.resolveAudioData(displayName: "voice-memory-voice.opus", sourceURL: stored),
      bytes
    )
    XCTAssertFalse(FileManager.default.fileExists(atPath: cache.path))
    let storedFiles = try FileManager.default.subpathsOfDirectory(atPath: root.path)
    XCTAssertEqual(storedFiles.filter { $0.hasSuffix(".saenc") }.count, 1)
    for relativePath in storedFiles where !relativePath.hasSuffix(".saenc") {
      var isDirectory = ObjCBool(false)
      XCTAssertTrue(FileManager.default.fileExists(
        atPath: root.appendingPathComponent(relativePath).path,
        isDirectory: &isDirectory
      ))
      XCTAssertTrue(isDirectory.boolValue)
    }
  }

  func testInMemoryVoiceResolutionMigratesLegacyCacheToEncryptedStorage() throws {
    let container = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSILegacyMemoryVoiceTests-\(UUID().uuidString)", isDirectory: true)
    let root = container.appendingPathComponent("attachments", isDirectory: true)
    let cache = container.appendingPathComponent("cache", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: container) }
    try FileManager.default.createDirectory(at: cache, withIntermediateDirectories: true)
    let source = cache.appendingPathComponent("voice-legacy-memory.m4a")
    let bytes = Data("legacy-audio".utf8)
    try bytes.write(to: source)
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = GalaxySSIPeerMessageAttachmentStore(
      rootURL: root,
      cacheRootURLs: [cache],
      cipher: cipher
    )

    XCTAssertEqual(
      store.resolveAudioData(displayName: "voice-legacy-memory.m4a", sourceURL: source),
      bytes
    )
    XCTAssertFalse(FileManager.default.fileExists(atPath: source.path))
    let encrypted = root
      .appendingPathComponent("outgoing", isDirectory: true)
      .appendingPathComponent("voice", isDirectory: true)
      .appendingPathComponent("msg_legacy-memory.m4a.saenc")
    XCTAssertTrue(cipher.isEncryptedFile(encrypted))
    XCTAssertEqual(try cipher.read(from: encrypted, purpose: "peer-voice:legacy-memory"), bytes)
  }

  func testLegacyCachedPeerVoiceMigratesWhenResolvedForPlayback() throws {
    let container = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIPeerVoiceMigrationTests-\(UUID().uuidString)", isDirectory: true)
    let root = container.appendingPathComponent("files/peer-message-attachments-v1", isDirectory: true)
    let cache = container.appendingPathComponent("cache", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: container) }
    try FileManager.default.createDirectory(at: cache, withIntermediateDirectories: true)
    let source = cache.appendingPathComponent("voice-legacy-id.wav")
    try Data([5, 6, 7]).write(to: source)
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = GalaxySSIPeerMessageAttachmentStore(
      rootURL: root,
      cacheRootURLs: [cache],
      cipher: cipher
    )

    let resolved = try XCTUnwrap(
      store.resolveAudio(displayName: "voice-legacy-id.wav", sourceURL: source)
    )

    XCTAssertFalse(FileManager.default.fileExists(atPath: source.path))
    XCTAssertEqual(try Data(contentsOf: resolved), Data([5, 6, 7]))
    XCTAssertTrue(resolved.lastPathComponent.hasSuffix("voice-legacy-id.wav"))
  }

  func testCompletedIncomingAttachmentFollowsChatLifetime() {
    let month: TimeInterval = 30 * 24 * 60 * 60
    let now = Date(timeIntervalSince1970: month * 3)
    let old = Date(timeIntervalSince1970: 1)

    XCTAssertFalse(GalaxySSIPeerMessageAttachmentStore.shouldPruneIncoming(
      receivedAt: old,
      hasCompletedData: true,
      now: now,
      maximumAge: month
    ))
    XCTAssertTrue(GalaxySSIPeerMessageAttachmentStore.shouldPruneIncoming(
      receivedAt: old,
      hasCompletedData: false,
      now: now,
      maximumAge: month
    ))
  }

  func testAttachmentDescriptorsMatchAndroidWireNames() {
    let attachment = GalaxySSIDraftAttachment(
      id: "att-1",
      displayName: "note.txt",
      mimeType: "text/plain",
      data: Data("hello".utf8)
    )

    let descriptors = GalaxySSIAttachmentPayloadBuilder.descriptors(for: [attachment])
    let item = descriptors.first

    XCTAssertEqual(item?["id"] as? String, "att-1")
    XCTAssertEqual(item?["name"] as? String, "note.txt")
    XCTAssertEqual(item?["mime_type"] as? String, "text/plain")
    XCTAssertEqual(item?["size"] as? Int, 5)
    XCTAssertEqual(item?["data_b64"] as? String, Data("hello".utf8).base64EncodedString())
    XCTAssertEqual(item?["transport_size"] as? Int, 5)
    XCTAssertEqual(item?["transport_lossless"] as? Bool, true)
    XCTAssertNotNil(item?["sha256"] as? String)
  }

  func testAttachmentDescriptorsRespectInlineBudget() {
    let large = GalaxySSIDraftAttachment(
      displayName: "large.bin",
      mimeType: "application/octet-stream",
      data: Data(repeating: 1, count: GalaxySSIAttachmentPayloadBuilder.maximumInlineBytes + 1)
    )

    let item = GalaxySSIAttachmentPayloadBuilder.descriptors(for: [large]).first

    XCTAssertNil(item?["data_b64"])
    XCTAssertEqual(item?["inline_status"] as? String, "metadata_only")
  }

  func testRejectsOversizedAndTooManyAttachments() {
    let oversized = GalaxySSIDraftAttachment(
      displayName: "huge.bin",
      mimeType: "application/octet-stream",
      data: Data(repeating: 0, count: GalaxySSIAttachmentPayloadBuilder.maximumAttachmentBytes + 1)
    )
    let small = GalaxySSIDraftAttachment(displayName: "a.txt", mimeType: "text/plain", data: Data("a".utf8))
    let existing = Array(repeating: small, count: GalaxySSIAttachmentPayloadBuilder.maximumAttachmentCount)

    XCTAssertFalse(GalaxySSIAttachmentPayloadBuilder.accepted(oversized, existing: []))
    XCTAssertFalse(GalaxySSIAttachmentPayloadBuilder.accepted(small, existing: existing))
  }

  func testSanitizesUnsafeNames() {
    XCTAssertEqual(GalaxySSIAttachmentPayloadBuilder.sanitizeName(" ..bad/name?.txt "), "bad_name_.txt")
    XCTAssertEqual(GalaxySSIAttachmentPayloadBuilder.sanitizeName(""), "attachment")
  }

  func testPhotoAttachmentDetectsPngMimeType() {
    let pngHeader = Data([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a])
    let attachment = GalaxySSIAttachmentPayloadBuilder.makePhotoAttachment(
      data: pngHeader,
      suggestedName: "image.png"
    )

    XCTAssertEqual(attachment.mimeType, "image/png")
    XCTAssertTrue(attachment.isImage)
  }

  func testAnimatedImageTimingAddsDelayToZeroDurationGifFrames() {
    let gif = Data([
      0x47, 0x49, 0x46,
      0x38, 0x39, 0x61,
      0x21, 0xf9, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00
    ])

    let normalized = AgentAnimatedImageTiming.normalizeZeroFrameDelays(gif)

    XCTAssertEqual(normalized[10], 8)
    XCTAssertEqual(normalized[11], 0)
  }

  func testAnimatedImageTimingPreservesExistingGifTiming() {
    let gif = Data([
      0x47, 0x49, 0x46,
      0x38, 0x39, 0x61,
      0x21, 0xf9, 0x04, 0x00, 0x0a, 0x00, 0x00, 0x00
    ])

    XCTAssertEqual(AgentAnimatedImageTiming.normalizeZeroFrameDelays(gif), gif)
  }

  func testPhotoAttachmentNormalizesGifTiming() {
    let gif = Data([
      0x47, 0x49, 0x46,
      0x38, 0x39, 0x61,
      0x21, 0xf9, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00
    ])

    let attachment = GalaxySSIAttachmentPayloadBuilder.makePhotoAttachment(
      data: gif,
      suggestedName: "loop.gif"
    )

    XCTAssertEqual(attachment.mimeType, "image/gif")
    XCTAssertEqual(attachment.data[10], 8)
    let original = try? XCTUnwrap(attachment.applyingComposerImageQuality(.original))
    XCTAssertEqual(original?.data, gif)
    XCTAssertEqual(original?.composerImageQuality, .original)
  }

  func testAgentWorkspaceScopeMatchesAndroidStableIdsAndToolBinding() {
    let workspaceId = AgentWorkspaceScope.id(conversationId: "conversation-1")
    let scopedInput = AgentWorkspaceScope.bindToolInput(
      toolId: "galaxyssi.workspace.file.read_text",
      input: ["path": "note.txt"],
      workspaceId: workspaceId
    )
    let untouchedInput = AgentWorkspaceScope.bindToolInput(
      toolId: "galaxyssi.other.tool",
      input: ["path": "note.txt"],
      workspaceId: workspaceId
    )

    XCTAssertEqual(workspaceId, "b2fba169-5c07-35d8-b801-003335d67dc7")
    XCTAssertEqual(AgentWorkspaceScope.id(conversationId: " ", sessionId: "session-1"), AgentWorkspaceScope.id(conversationId: "session-1"))
    XCTAssertEqual(scopedInput["workspace_id"] as? String, workspaceId)
    XCTAssertEqual(scopedInput["path"] as? String, "note.txt")
    XCTAssertNil(untouchedInput["workspace_id"])
  }

  func testAgentAttachmentWorkspaceStagerWritesMetadataAndFiles() throws {
    let root = temporaryAttachmentRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let first = GalaxySSIDraftAttachment(
      displayName: " ..bad/name?.txt ",
      mimeType: "text/plain",
      data: Data("hello".utf8)
    )
    let second = GalaxySSIDraftAttachment(
      displayName: " ..bad/name?.txt ",
      mimeType: "text/plain",
      data: Data("world".utf8)
    )

    let staged = try AgentAttachmentWorkspaceStager.stage(
      conversationId: "conversation-1",
      turnId: "turn-1",
      attachments: [first, second],
      projectRoot: root
    )
    let workspace = root.appendingPathComponent(AgentWorkspaceScope.id(conversationId: "conversation-1"), isDirectory: true)
    let inputDirectory = workspace
      .appendingPathComponent("inputs", isDirectory: true)
      .appendingPathComponent("turn-1", isDirectory: true)
    let firstUrl = inputDirectory.appendingPathComponent("bad_name_.txt")
    let secondUrl = inputDirectory.appendingPathComponent("bad_name_-2.txt")
    let encoded = try JSONEncoder().encode(staged[0])
    let object = try XCTUnwrap(JSONSerialization.jsonObject(with: encoded) as? [String: Any])

    XCTAssertEqual(staged.count, 2)
    XCTAssertEqual(staged[0].name, " ..bad/name?.txt ")
    XCTAssertEqual(staged[0].relativePath, "inputs/turn-1/bad_name_.txt")
    XCTAssertEqual(staged[0].mimeType, "text/plain")
    XCTAssertEqual(staged[0].sizeBytes, 5)
    XCTAssertEqual(staged[0].sha256, GalaxySSIAttachmentPayloadBuilder.sha256(first.data))
    XCTAssertEqual(staged[1].relativePath, "inputs/turn-1/bad_name_-2.txt")
    XCTAssertEqual(try Data(contentsOf: firstUrl), first.data)
    XCTAssertEqual(try Data(contentsOf: secondUrl), second.data)
    XCTAssertEqual(object["relative_path"] as? String, "inputs/turn-1/bad_name_.txt")
    XCTAssertEqual(object["mime_type"] as? String, "text/plain")
    XCTAssertEqual((object["size_bytes"] as? NSNumber)?.int64Value, 5)
  }

  func testAgentAttachmentWorkspaceStagerRejectsUnsafeTurnIds() throws {
    let root = temporaryAttachmentRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let attachment = GalaxySSIDraftAttachment(
      displayName: "note.txt",
      mimeType: "text/plain",
      data: Data("hello".utf8)
    )

    XCTAssertThrowsError(
      try AgentAttachmentWorkspaceStager.stage(
        conversationId: "conversation-1",
        turnId: "../turn",
        attachments: [attachment],
        projectRoot: root
      )
    ) { error in
      XCTAssertEqual(error as? AgentAttachmentWorkspaceStagingError, .invalidTurnId)
    }
    XCTAssertFalse(FileManager.default.fileExists(atPath: root.path))
  }

  func testAttachmentWorkspaceRestoresSelectedImageQuality() throws {
    let root = temporaryAttachmentRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let input = GalaxySSIDraftAttachment(id: "selected-image", displayName: "picked.png",
      mimeType: "image/png", data: Data([1, 2, 3]), composerImageQuality: .original)
    let staged = try AgentAttachmentWorkspaceStager.stage(conversationId: "conversation", turnId: "turn",
      attachments: [input], projectRoot: root)
    XCTAssertEqual(staged.first?.imageQuality, .original)
    let restored = AgentAttachmentWorkspaceStager.restore(conversationId: "conversation", turnId: "turn",
      blocks: [.init(id: input.id, type: .image, title: input.displayName,
                     mimeType: input.mimeType, metadata: ["source": "user_attachment"])],
      projectRoot: root, matchExactIDs: true)
    XCTAssertEqual(restored.first?.attachment.composerImageQuality, .original)
    XCTAssertEqual(restored.first?.attachment.data, input.data)
  }

  @MainActor
  func testComposerFilePickerSeparatesGenericImageAndDocumentAndStopsStaleSelection() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let image = root.appendingPathComponent("picture.bin")
    let document = root.appendingPathComponent("document.pdf")
    let png = UIGraphicsImageRenderer(size: CGSize(width: 10, height: 10)).pngData { context in
      UIColor.red.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 10, height: 10))
    }
    try png.write(to: image)
    let pdf = Data("%PDF-1.4\nfixture".utf8)
    try pdf.write(to: document)
    var current = true
    var imageResults: [GalaxySSIDraftAttachment] = [], documents: [GalaxySSIDraftAttachment] = []
    await ComposerFileSelection.deliver([image, document], isCurrent: { current }, onImage: {
      imageResults.append($0)
      current = false
    }, onDocument: { documents.append($0) }, onFailure: { XCTFail("\($0)") })
    XCTAssertEqual(imageResults.first?.mimeType, "image/png")
    XCTAssertEqual(imageResults.first?.data, png)
    XCTAssertEqual(imageResults.first?.requiresInitialComposerImageReview, true)
    XCTAssertTrue(documents.isEmpty)
    await ComposerFileSelection.deliver([document], isCurrent: { true }, onImage: {
      _ in XCTFail("Document must not open image review")
    }, onDocument: { documents.append($0) }, onFailure: { XCTFail("\($0)") })
    XCTAssertEqual(documents.first?.data, pdf)
    documents.removeAll()
    current = true
    imageResults.removeAll()
    await ComposerFileSelection.deliver([image, image, document], isCurrent: { current },
      isDocumentCurrent: { true }, onImage: {
        imageResults.append($0)
        current = false
      }, onDocument: { documents.append($0) }, onFailure: { XCTFail("\($0)") })
    XCTAssertEqual(imageResults.count, 1, "A stale image must not reach the new composer")
    XCTAssertEqual(documents.map(\.data), [pdf], "The original recipient still receives the document")
  }

  func testAgentAttachmentTransferProtocolMatchesAndroidRangesAndStableIdentity() throws {
    let routeId = try GalaxySSILinkProtocol.newRouteId()
    let scope = try AgentAttachmentTransferScope(
      contactId: "contact-1",
      desktopId: "desktop-1",
      clientRouteId: routeId,
      conversationId: "conversation-1",
      taskId: "task-1",
      turnId: "turn-1",
      clientMessageId: "client-message-1"
    )
    let digest = AgentAttachmentTransferProtocol.sha256(Data("content".utf8))
    let transferId = try AgentAttachmentTransferProtocol.transferId(
      scope: scope,
      attachmentId: "att-1",
      sha256: digest
    )
    let sameTransferId = try AgentAttachmentTransferProtocol.transferId(
      scope: scope,
      attachmentId: "att-1",
      sha256: digest
    )
    let nextTurnScope = try AgentAttachmentTransferScope(
      contactId: "contact-1",
      desktopId: "desktop-1",
      clientRouteId: routeId,
      conversationId: "conversation-1",
      taskId: "task-1",
      turnId: "turn-2"
    )

    XCTAssertEqual(transferId, sameTransferId)
    XCTAssertNotEqual(
      transferId,
      try AgentAttachmentTransferProtocol.transferId(
        scope: nextTurnScope,
        attachmentId: "att-1",
        sha256: digest
      )
    )
    XCTAssertEqual(transferId.count, 64)
    XCTAssertEqual(
      AgentAttachmentTransferProtocol.missingRanges([0, 1, 2, 5, 7, 8, 9]),
      [[0, 2], [5, 5], [7, 9]]
    )
    XCTAssertEqual(
      try AgentAttachmentTransferProtocol.expandMissingRanges([[0, 2], [5, 5], [7, 9]], chunkCount: 10),
      [0, 1, 2, 5, 7, 8, 9]
    )
    XCTAssertThrowsError(
      try AgentAttachmentTransferProtocol.expandMissingRanges([[0, 10]], chunkCount: 10)
    )
    XCTAssertEqual(
      AgentOutboundAttachmentTransferStore.maxAttachmentBytes,
      Int64(AgentOutboundAttachmentTransferStore.chunkBytes * AgentOutboundAttachmentTransferStore.maxChunks)
    )
  }

  @MainActor
  func testAgentOutboundAttachmentTransferStorePreparesChunksAndAcknowledgesStoredReceipt() throws {
    let root = temporaryOutboundTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let routeId = try GalaxySSILinkProtocol.newRouteId()
    let scope = try AgentAttachmentTransferScope(
      contactId: "contact-1",
      desktopId: "desktop-1",
      clientRouteId: routeId,
      conversationId: "conversation-1",
      taskId: "task-1",
      turnId: "turn-1",
      clientMessageId: "client-message-1"
    )
    let attachmentData = Data(repeating: 7, count: AgentOutboundAttachmentTransferStore.chunkBytes + 3)
    let attachment = GalaxySSIDraftAttachment(
      id: "att-1",
      displayName: " ..bad/name?.bin ",
      mimeType: "application/octet-stream",
      data: attachmentData
    )
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = AgentOutboundAttachmentTransferStore(rootURL: root, cipher: cipher)

    let prepared = try XCTUnwrap(
      try store.prepare(
        scope: scope,
        attachments: [attachment],
        mediaProfile: AgentMediaNetworkPolicy.profile(for: .normal)
      ).first
    )
    let descriptor = prepared.descriptor()
    let manifest = prepared.manifestPayload(resume: false, nowMillis: 123)
    let firstChunk = try prepared.chunkPayload(index: 0, nowMillis: 456)
    let secondChunk = try prepared.chunkPayload(index: 1, nowMillis: 789)

    XCTAssertEqual(prepared.chunkCount, 2)
    XCTAssertEqual(descriptor["id"] as? String, "att-1")
    XCTAssertEqual(descriptor["name"] as? String, "bad_name_.bin")
    XCTAssertEqual(descriptor["transport_status"] as? String, "chunked")
    XCTAssertEqual(descriptor["chunk_count"] as? Int, 2)
    XCTAssertEqual(descriptor["sha256"] as? String, prepared.sha256)
    XCTAssertEqual(manifest["type"] as? String, "input_attachment_manifest")
    XCTAssertEqual(manifest["resume"] as? Bool, false)
    XCTAssertEqual(manifest["eager_chunks"] as? Bool, false)
    XCTAssertEqual(manifest["transfer_id"] as? String, prepared.transferId)
    XCTAssertEqual(firstChunk["type"] as? String, "input_attachment_chunk")
    XCTAssertEqual(firstChunk["chunk_index"] as? Int, 0)
    XCTAssertEqual(firstChunk["chunk_size"] as? Int, AgentOutboundAttachmentTransferStore.chunkBytes)
    XCTAssertEqual(secondChunk["chunk_index"] as? Int, 1)
    XCTAssertEqual(secondChunk["chunk_size"] as? Int, 3)
    let storedChunk = root
      .appendingPathComponent(prepared.transferId, isDirectory: true)
      .appendingPathComponent("chunks/chunk-000000.bin")
    XCTAssertTrue(cipher.isEncryptedFile(storedChunk))
    XCTAssertNotEqual(try Data(contentsOf: storedChunk), Data(attachmentData.prefix(
      AgentOutboundAttachmentTransferStore.chunkBytes
    )))
    XCTAssertEqual(store.pending().map(\.transferId), [prepared.transferId])
    XCTAssertEqual(store.find(prepared.transferId)?.sha256, prepared.sha256)

    let receipt: [String: Any] = [
      "status": "stored",
      "transfer_id": prepared.transferId,
      "sha256": prepared.sha256,
      "client_route_id": scope.clientRouteId,
      "conversation_id": scope.conversationId,
      "task_id": scope.taskId,
      "turn_id": scope.turnId,
      "contact_id": scope.contactId,
      "source_message_id": "client-message-1"
    ]
    let suite = "attachment-receipt-\(UUID().uuidString)"
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let delivery = GalaxySSILinkDeliveryStore(defaults: defaults,
      payloadStore: GalaxySSILinkOutboxPayloadStore(rootURL: root.deletingLastPathComponent().appendingPathComponent("outbox")),
      secrets: InMemorySecretStore())
    XCTAssertNil(store.acknowledgeStored(payload: receipt, deliveryStore: delivery))
    XCTAssertNotNil(store.find(prepared.transferId))
    delivery.enqueue(messageId: UUID().uuidString, topic: String(repeating: "s", count: 43), wirePayload: "{}",
      blockedByAttachmentTransferIds: [prepared.transferId])
    XCTAssertTrue(prepared.matchesStoredReceipt(receipt))
    var identifiedReceipt = receipt
    identifiedReceipt["attachment_id"] = prepared.attachmentId
    XCTAssertTrue(prepared.matchesStoredReceipt(identifiedReceipt))
    let invalidIDs: [Any] = ["wrong", "", NSNull(), 42, true, ["id": prepared.attachmentId]]
    for invalidID in invalidIDs {
      var invalid = receipt
      invalid["attachment_id"] = invalidID
      XCTAssertFalse(prepared.matchesStoredReceipt(invalid))
      XCTAssertNil(store.acknowledgeStored(payload: invalid, deliveryStore: delivery))
      XCTAssertNotNil(store.find(prepared.transferId))
    }
    for field in ["status", "transfer_id", "sha256", "client_route_id", "conversation_id", "task_id", "turn_id", "contact_id", "source_message_id"] {
      var invalid = receipt
      invalid[field] = "wrong"
      XCTAssertFalse(prepared.matchesStoredReceipt(invalid), field)
      XCTAssertNil(store.acknowledgeStored(payload: invalid, deliveryStore: delivery), field)
      XCTAssertNotNil(store.find(prepared.transferId), field)
    }
    let acknowledged = try XCTUnwrap(store.acknowledgeStored(payload: receipt, deliveryStore: delivery))
    XCTAssertEqual(acknowledged.transferId, prepared.transferId)
    XCTAssertEqual(acknowledged.matchedMessages, 1)
    XCTAssertEqual(acknowledged.releasedMessages, 1)
    XCTAssertNil(store.acknowledgeStored(payload: receipt, deliveryStore: delivery))
    XCTAssertTrue(store.pending().isEmpty)
  }

  func testHistoricalImageManifestRetainsSourceTurnWhenReopened() throws {
    let root = temporaryOutboundTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let scope = try AgentAttachmentTransferScope(contactId: "contact", desktopId: "desktop",
      clientRouteId: GalaxySSILinkProtocol.newRouteId(), conversationId: "conversation",
      taskId: "task", turnId: "current")
    let attachment = GalaxySSIDraftAttachment(id: "image", displayName: "old.png", mimeType: "image/png",
      data: Data([1, 2, 3]), historicalSourceTurnId: "earlier")
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = AgentOutboundAttachmentTransferStore(rootURL: root, cipher: cipher)
    let prepared = try XCTUnwrap(store.prepare(scope: scope, attachments: [attachment],
      mediaProfile: AgentMediaNetworkPolicy.profile(for: .normal), preserveOriginalBytes: true).first)
    let reopened = AgentOutboundAttachmentTransferStore(rootURL: root, cipher: cipher)
    let recovered = try XCTUnwrap(reopened.find(prepared.transferId))
    XCTAssertEqual(recovered.descriptor()["historical_source_turn_id"] as? String, "earlier")
    XCTAssertEqual(recovered.manifestPayload(resume: true)["historical_source_turn_id"] as? String, "earlier")
    XCTAssertEqual(recovered.manifestPayload(resume: true)["turn_id"] as? String, "current")
    XCTAssertEqual(try recovered.plaintextChunk(index: 0), attachment.data)
  }

  @MainActor
  func testRetriedStoredReceiptUsesExplicitCurrentGeneration() throws {
    let root = temporaryOutboundTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let scope = try AgentAttachmentTransferScope(contactId: "contact", desktopId: "desktop",
      clientRouteId: GalaxySSILinkProtocol.newRouteId(), conversationId: "conversation",
      taskId: "task", turnId: "turn", clientMessageId: "source")
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = AgentOutboundAttachmentTransferStore(rootURL: root, cipher: cipher)
    var prepared = try XCTUnwrap(store.prepare(scope: scope,
      attachments: [GalaxySSIDraftAttachment(id: "file", displayName: "report.txt", mimeType: "text/plain",
        data: Data("original".utf8))], mediaProfile: AgentMediaNetworkPolicy.profile(for: .normal),
      preserveOriginalBytes: true).first)
    var receipt = prepared.manifestPayload(resume: false)
    receipt["status"] = "stored"
    receipt["source_message_id"] = "source"
    for generation in 1...3 {
      prepared.fileRetryGeneration = generation
      receipt["file_retry_generation"] = generation
      XCTAssertTrue(prepared.matchesStoredReceipt(receipt))
      for stale in 0..<generation {
        var old = receipt
        old["file_retry_generation"] = stale
        XCTAssertFalse(prepared.matchesStoredReceipt(old))
      }
    }
    let suite = "attachment-retry-receipt-\(UUID().uuidString)"
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let delivery = GalaxySSILinkDeliveryStore(defaults: defaults,
      payloadStore: GalaxySSILinkOutboxPayloadStore(rootURL: root.deletingLastPathComponent().appendingPathComponent("outbox")),
      secrets: InMemorySecretStore())
    delivery.enqueue(messageId: UUID().uuidString, topic: String(repeating: "s", count: 43), wirePayload: "{}",
      blockedByAttachmentTransferIds: [prepared.transferId])
    XCTAssertNil(store.acknowledgeStored(payload: receipt, deliveryStore: delivery))
    XCTAssertNotNil(store.find(prepared.transferId))
    XCTAssertNotNil(store.acknowledgeStored(payload: receipt, deliveryStore: delivery, generation: 3))
    XCTAssertNil(store.find(prepared.transferId))
  }

  func testPeerAttachmentTransferPreservesOriginalImageBytes() throws {
    let root = temporaryOutboundTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let scope = try AgentAttachmentTransferScope(
      contactId: "contact-1",
      desktopId: "desktop-1",
      clientRouteId: try GalaxySSILinkProtocol.newRouteId(),
      conversationId: "peer:conversation-1",
      taskId: "peer:message-1",
      turnId: "peer-turn:message-1"
    )
    let original = Data((0..<(AgentOutboundAttachmentTransferStore.chunkBytes + 17)).map {
      UInt8($0 % 251)
    })
    let attachment = GalaxySSIDraftAttachment(
      id: "original-image",
      displayName: "original.png",
      mimeType: "image/png",
      data: original,
      composerImageQuality: .original
    )
    let store = AgentOutboundAttachmentTransferStore(
      rootURL: root,
      cipher: GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    )

    let prepared = try XCTUnwrap(try store.prepare(
      scope: scope,
      attachments: [attachment],
      mediaProfile: AgentMediaNetworkPolicy.profile(for: .constrained),
      preserveOriginalBytes: true
    ).first)
    let reconstructed = try (0..<prepared.chunkCount).reduce(into: Data()) { data, index in
      let payload = try prepared.chunkPayload(index: index)
      data.append(try XCTUnwrap(Data(base64Encoded: try XCTUnwrap(payload["data_b64"] as? String))))
    }

    XCTAssertEqual(prepared.transportProfile, "peer-original")
    XCTAssertEqual(prepared.sizeBytes, Int64(original.count))
    XCTAssertEqual(prepared.originalSizeBytes, Int64(original.count))
    XCTAssertFalse(prepared.requiresValidatedNetwork)
    XCTAssertEqual(reconstructed, original)

    let photo = UIGraphicsImageRenderer(size: CGSize(width: 96, height: 96)).pngData { context in
      UIColor.blue.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 96, height: 96))
    }
    let compressed = GalaxySSIDraftAttachment(id: "compressed-image", displayName: "photo.png",
      mimeType: "image/png", data: photo, composerImageQuality: .compressed)
    let peer = try XCTUnwrap(store.prepare(scope: scope, attachments: [compressed],
      mediaProfile: AgentMediaNetworkPolicy.profile(for: .constrained), preserveOriginalBytes: true).first)
    XCTAssertEqual(peer.transportProfile, "peer-compressed")
    XCTAssertLessThanOrEqual(peer.sizeBytes, Int64(ComposerImageQuality.contactCompressedBytes))
    XCTAssertFalse(peer.requiresValidatedNetwork)
  }

  func testPeerAttachmentPlanBlocksMessageAndDefersLargeOrNonMediaChunks() throws {
    let root = temporaryOutboundTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let scope = try AgentAttachmentTransferScope(
      contactId: "contact-1",
      desktopId: "peer-1",
      clientRouteId: try GalaxySSILinkProtocol.newRouteId(),
      conversationId: "peer:conversation-1",
      taskId: "peer:message-1",
      turnId: "peer-turn:message-1"
    )
    let store = AgentOutboundAttachmentTransferStore(
      rootURL: root,
      cipher: GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    )
    let prepared = try store.prepare(
      scope: scope,
      attachments: [
        GalaxySSIDraftAttachment(
          id: "small-image",
          displayName: "small.jpg",
          mimeType: "image/jpeg",
          data: Data(repeating: 1, count: 32)
        ),
        GalaxySSIDraftAttachment(
          id: "document",
          displayName: "document.zip",
          mimeType: "application/zip",
          data: Data(repeating: 2, count: 32)
        ),
        GalaxySSIDraftAttachment(
          id: "large-image",
          displayName: "large.jpg",
          mimeType: "image/jpeg",
          data: Data(repeating: 3, count: 1_024 * 1_024 + 1)
        )
      ],
      mediaProfile: AgentMediaNetworkPolicy.profile(for: .normal),
      preserveOriginalBytes: true
    )
    let plan = AgentAttachmentPublishOrder.peerMessagePlan(
      prepared,
      eagerAttachment: { attachment in
        GalaxySSIPeerAttachmentTransferProgress.shouldAutoReceive(attachment.mimeType)
      }
    )

    XCTAssertEqual(
      plan.transferSteps.map(\.type),
      ["input_attachment_manifest", "input_attachment_chunk", "input_attachment_manifest", "input_attachment_manifest"]
    )
    XCTAssertEqual(plan.transferSteps.map(\.eagerChunks), [true, true, false, false])
    XCTAssertEqual(plan.blockedTransferIds, prepared.map(\.transferId))
    XCTAssertEqual(try plan.transferSteps[0].payload()["eager_chunks"] as? Bool, true)
    XCTAssertEqual(try plan.transferSteps[2].payload()["eager_chunks"] as? Bool, false)
  }

  func testRecoveryAttachmentPublicationKeepsLargeTransfersReceiverDriven() throws {
    let root = temporaryOutboundTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let requestId = String(repeating: "f", count: 32)
    let scope = try AgentAttachmentTransferScope(contactId: "contact", desktopId: "desktop",
      clientRouteId: try GalaxySSILinkProtocol.newRouteId(), conversationId: "conversation", taskId: "task", turnId: "turn",
      clientMessageId: UUID().uuidString, attachmentRequestId: requestId)
    let store = AgentOutboundAttachmentTransferStore(rootURL: root,
      cipher: GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore()))
    let small = try XCTUnwrap(store.prepare(scope: scope,
      attachments: [GalaxySSIDraftAttachment(id: "small", displayName: "small.bin", mimeType: "application/octet-stream", data: Data([1, 2, 3]))],
      mediaProfile: AgentMediaNetworkPolicy.profile(for: .normal), preserveOriginalBytes: true).first)
    let large = (0..<10).map { index -> AgentPreparedOutboundAttachment in
      var attachment = small
      attachment.attachmentId = "restored-\(index)"
      attachment.sizeBytes = 16 * 1_024 * 1_024
      attachment.chunkCount = 64
      return attachment
    }
    let recovery = AgentAttachmentPublishOrder.initialSteps(large)
    XCTAssertEqual(recovery.count, 10)
    XCTAssertTrue(recovery.allSatisfy { $0.chunkIndex == nil && !$0.eagerChunks && $0.attachment.scope.attachmentRequestId == requestId })
    let eager = AgentAttachmentPublishOrder.initialSteps([small])
    XCTAssertEqual(eager.map(\.type), ["input_attachment_manifest", "input_attachment_chunk"])
    XCTAssertTrue(eager.allSatisfy(\.eagerChunks))
    XCTAssertEqual(try eager[0].payload()["attachment_request_id"] as? String, requestId)
  }

  func testPeerImageTransferProgressUpdatesRichContentMetadata() throws {
    let block = AgentRichBlock(
      id: "image-1",
      type: .image,
      title: "photo.png",
      mimeType: "image/png",
      metadata: [:]
    )
    let update = try XCTUnwrap(GalaxySSIPeerAttachmentTransferUpdate(payload: [
      "transfer_id": String(repeating: "a", count: 64),
      "source_message_id": UUID().uuidString,
      "attachment_ordinal": 0,
      "name": "photo.png",
      "mime_type": "image/png",
      "size_bytes": 1_000,
      "sha256": String(repeating: "b", count: 64),
      "progress": 42,
      "state": GalaxySSIPeerAttachmentTransferProgress.downloading
    ]))

    let richOutput = GalaxySSIPeerAttachmentTransferProgress.applying(
      update,
      to: AgentRichContentCodec.encode([block])
    )
    let updated = try XCTUnwrap(AgentRichContentCodec.decode(richOutput).first)

    XCTAssertEqual(updated.metadata["transfer_id"], update.transferId)
    XCTAssertEqual(updated.metadata["transfer_progress"], "42")
    XCTAssertEqual(
      GalaxySSIPeerAttachmentTransferProgress.activeProgress(metadata: updated.metadata),
      42
    )
    XCTAssertEqual(
      GalaxySSIPeerAttachmentTransferProgress.percent(receivedBytes: 999, sizeBytes: 1_000),
      99
    )
    let second = try XCTUnwrap(GalaxySSIPeerAttachmentTransferUpdate(payload: [
      "transfer_id": String(repeating: "c", count: 64),
      "source_message_id": update.sourceMessageId,
      "attachment_ordinal": 1,
      "name": "second.png",
      "mime_type": "image/png",
      "size_bytes": 2_000,
      "sha256": String(repeating: "d", count: 64),
      "progress": 10,
      "state": GalaxySSIPeerAttachmentTransferProgress.downloading
    ]))
    XCTAssertEqual(
      AgentRichContentCodec.decode(
        GalaxySSIPeerAttachmentTransferProgress.applying(second, to: richOutput)
      ).count,
      2
    )
  }

  func testPeerImageThumbnailIdentityIgnoresProgressAndEncodingIsBounded() throws {
    var block = AgentRichBlock(
      id: "image-1",
      type: .image,
      title: "photo.png",
      uri: "file:///private/photo.saenc",
      mimeType: "image/png",
      metadata: [
        "transfer_id": String(repeating: "a", count: 64),
        "transfer_progress": "10",
        "transfer_state": GalaxySSIPeerAttachmentTransferProgress.downloading
      ]
    )
    let identity = GalaxySSIPeerImageThumbnailPolicy.cacheIdentity(block)
    block.metadata["transfer_progress"] = "100"
    block.metadata["transfer_state"] = GalaxySSIPeerAttachmentTransferProgress.complete
    XCTAssertEqual(GalaxySSIPeerImageThumbnailPolicy.cacheIdentity(block), identity)
    block.metadata["sha256"] = String(repeating: "b", count: 64)
    XCTAssertNotEqual(GalaxySSIPeerImageThumbnailPolicy.cacheIdentity(block), identity)

    let source = UIGraphicsImageRenderer(size: CGSize(width: 640, height: 480)).image { context in
      UIColor.systemBlue.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 640, height: 480))
    }
    let png = try XCTUnwrap(source.pngData())
    let thumbnail = try XCTUnwrap(
      GalaxySSIPeerImageThumbnailRepository.encodeThumbnail(png, maxPixelSize: 512)
    )
    XCTAssertLessThanOrEqual(thumbnail.count, 100_000)
    XCTAssertTrue(GalaxySSIImageResourceDecoder.canDecode(thumbnail))
  }

  func testPeerImageThumbnailLoadsDifferentSizesWithoutRacingEncryptedCache() throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIPeerThumbnailTests-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let sourceURL = root.appendingPathComponent("photo.png.saenc")
    let transferID = String(repeating: "a", count: 64)
    let source = UIGraphicsImageRenderer(size: CGSize(width: 640, height: 480)).image { context in
      UIColor.systemBlue.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 640, height: 480))
    }
    try cipher.write(
      try XCTUnwrap(source.pngData()),
      to: sourceURL,
      purpose: "peer-image:\(transferID)"
    )
    let block = AgentRichBlock(
      id: "image-concurrent",
      type: .image,
      title: "photo.png",
      uri: sourceURL.absoluteString,
      mimeType: "image/png",
      metadata: [
        "source": "peer_message",
        "storage": "attachment_aes_256_gcm",
        "encryption_purpose": "peer-image:\(transferID)",
        "transfer_id": transferID
      ]
    )
    let repository = GalaxySSIPeerImageThumbnailRepository(cipher: cipher)
    let loaded = expectation(description: "Both thumbnail sizes load")
    loaded.expectedFulfillmentCount = 2
    var thumbnails: [Data] = []
    let resultLock = NSLock()

    for size in [504, 420] {
      repository.load(block: block, maxPixelSize: size) { data in
        if let data {
          resultLock.lock()
          thumbnails.append(data)
          resultLock.unlock()
        }
        loaded.fulfill()
      }
    }

    wait(for: [loaded], timeout: 20)
    XCTAssertEqual(thumbnails.count, 2)
    XCTAssertTrue(thumbnails.allSatisfy(GalaxySSIImageResourceDecoder.canDecode))
    for size in [504, 420] {
      let variant = GalaxySSIPeerImageThumbnailPolicy.variant(block, maxPixelSize: size)
      let storedURL = root.appendingPathComponent(".peer-image-thumbnail-v2-\(variant).saenc")
      XCTAssertTrue(cipher.isEncryptedFile(storedURL))
      let stored = try cipher.read(from: storedURL, purpose: "peer-thumbnail-v2:\(variant)")
      XCTAssertTrue(GalaxySSIImageResourceDecoder.canDecode(stored))
    }
  }

  func testPeerThumbnailsIsolateSharedDirectoryAndRepairCorruptVariants() throws {
    let manager = FileManager.default
    let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    try manager.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? manager.removeItem(at: root) }
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let repository = GalaxySSIPeerImageThumbnailRepository(cipher: cipher)
    func image(_ color: UIColor) throws -> Data {
      try XCTUnwrap(UIGraphicsImageRenderer(size: CGSize(width: 100, height: 100)).image { context in
        color.setFill()
        context.fill(CGRect(x: 0, y: 0, width: 100, height: 100))
      }.pngData())
    }
    func block(_ file: URL, bytes: Data) -> AgentRichBlock {
      AgentRichBlock(id: file.lastPathComponent, type: .image, title: "photo.png", uri: file.absoluteString,
        mimeType: "image/png", metadata: ["source": "peer_message", "storage": "app_private_file",
          "sha256": AgentAttachmentTransferProtocol.sha256(bytes)])
    }
    func load(_ block: AgentRichBlock) throws -> Data {
      let loaded = expectation(description: "Load \(block.id)")
      var data: Data?
      repository.load(block: block) { data = $0; loaded.fulfill() }
      wait(for: [loaded], timeout: 10)
      return try XCTUnwrap(data)
    }
    let red = try image(.red), blue = try image(.blue)
    let firstFile = root.appendingPathComponent("first.png")
    let secondFile = root.appendingPathComponent("second.png")
    let legacy = root.appendingPathComponent(".peer-image-thumbnail-v1.saenc")
    try red.write(to: firstFile)
    try blue.write(to: secondFile)
    try cipher.write(blue, to: legacy, purpose: "peer-thumbnail:image")
    let first = block(firstFile, bytes: red), second = block(secondFile, bytes: blue)
    let firstThumbnail = try load(first)
    let secondThumbnail = try load(second)
    XCTAssertNotEqual(firstThumbnail, secondThumbnail)
    XCTAssertFalse(manager.fileExists(atPath: legacy.path))
    let variant = GalaxySSIPeerImageThumbnailPolicy.variant(first, maxPixelSize: 512)
    let cache = root.appendingPathComponent(".peer-image-thumbnail-v2-\(variant).saenc")
    try cipher.write(Data("not an image".utf8), to: cache, purpose: "peer-thumbnail-v2:\(variant)")
    repository.clearMemoryCache()
    let rebuilt = try load(first)
    XCTAssertEqual(try cipher.read(from: cache, purpose: "peer-thumbnail-v2:\(variant)"), rebuilt)
    XCTAssertEqual(try Data(contentsOf: firstFile), red)
    XCTAssertEqual(repository.originalData(for: second), blue)
    try manager.removeItem(at: secondFile)
    repository.clearMemoryCache()
    XCTAssertEqual(try load(first), rebuilt)

    let replaced = block(firstFile, bytes: blue)
    try blue.write(to: firstFile, options: .atomic)
    XCTAssertNotEqual(GalaxySSIPeerImageThumbnailPolicy.cacheIdentity(first),
                      GalaxySSIPeerImageThumbnailPolicy.cacheIdentity(replaced))
    XCTAssertNotEqual(try load(replaced), rebuilt)
    let stale = expectation(description: "Purged memory hit is not delivered")
    stale.isInverted = true
    repository.load(block: replaced) { _ in stale.fulfill() }
    repository.clearMemoryCache()
    wait(for: [stale], timeout: 0.2)
  }

  func testIncomingPeerAttachmentAssemblesResumesAndResolvesDurably() throws {
    let root = temporaryIncomingTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let routes = GalaxySSILinkRoutes(
      clientRouteId: String(repeating: "c", count: 22),
      linkSecret: String(repeating: "d", count: 43),
      localFingerprint: String(repeating: "b", count: 64),
      remoteFingerprint: String(repeating: "a", count: 64)
    )
    let localId = "galaxyssi:local"
    let remoteId = "galaxyssi:remote"
    let bytes = Data("verified phone image".utf8)
    let digest = AgentAttachmentTransferProtocol.sha256(bytes)
    let manifest: [String: Any] = [
      "type": "input_attachment_manifest",
      "transfer_id": digest,
      "sha256": digest,
      "size_bytes": bytes.count,
      "chunk_count": 1,
      "client_route_id": routes.clientRouteId,
      "contact_id": localId,
      "conversation_id": "peer:conversation",
      "task_id": "peer:task",
      "turn_id": "peer:turn",
      "client_message_id": "client-message-1",
      "name": "photo.png",
      "mime_type": "image/png",
      "resume": true
    ]
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = AgentIncomingAttachmentTransferStore(rootURL: root, cipher: cipher)

    let missing = try XCTUnwrap(
      store.ingest(
        payload: manifest,
        sourceId: remoteId,
        localGalaxySSIId: localId,
        routes: routes
      )
    )
    XCTAssertEqual(missing["status"] as? String, "missing")
    XCTAssertEqual(missing["missing_ranges"] as? [[Int]], [[0, 0]])
    let pendingDownload = try XCTUnwrap(store.pendingDownloads().first)
    XCTAssertEqual(pendingDownload.transferId, digest)
    XCTAssertEqual(pendingDownload.sourceId, remoteId)
    let resumeReceipt = try XCTUnwrap(store.resumeReceipt(for: pendingDownload))
    XCTAssertEqual(resumeReceipt["status"] as? String, "missing")
    XCTAssertEqual(resumeReceipt["missing_ranges"] as? [[Int]], [[0, 0]])
    XCTAssertEqual(resumeReceipt["resume"] as? Bool, true)
    let pendingProgress = try XCTUnwrap(store.progressEvent(
      payload: manifest,
      sourceId: remoteId,
      localGalaxySSIId: localId
    ))
    XCTAssertEqual(pendingProgress["progress"] as? Int, 0)
    XCTAssertEqual(
      pendingProgress["state"] as? String,
      GalaxySSIPeerAttachmentTransferProgress.downloading
    )

    var chunk = manifest
    chunk["type"] = "input_attachment_chunk"
    chunk["chunk_index"] = 0
    chunk["chunk_size"] = bytes.count
    chunk["chunk_sha256"] = digest
    chunk["data_b64"] = bytes.base64EncodedString()
    let stored = try XCTUnwrap(
      store.ingest(
        payload: chunk,
        sourceId: remoteId,
        localGalaxySSIId: localId,
        routes: routes
      )
    )
    XCTAssertEqual(stored["status"] as? String, "stored")
    XCTAssertEqual(stored["source_message_id"] as? String, "client-message-1")
    let completedProgress = try XCTUnwrap(store.progressEvent(
      payload: chunk,
      sourceId: remoteId,
      localGalaxySSIId: localId
    ))
    XCTAssertEqual(completedProgress["progress"] as? Int, 100)
    XCTAssertEqual(
      completedProgress["state"] as? String,
      GalaxySSIPeerAttachmentTransferProgress.complete
    )
    XCTAssertTrue(store.pendingDownloads().isEmpty)

    let descriptor: [String: Any] = [
      "transfer_id": digest,
      "sha256": digest,
      "size": bytes.count,
      "name": "ignored.png",
      "mime_type": "image/png"
    ]
    let resolved = try XCTUnwrap(
      store.resolveMessageAttachments(
        sourceId: remoteId,
        payload: ["attachments": [descriptor]]
      )?.first
    )
    let fileURL = try XCTUnwrap(URL(string: resolved["uri"] as? String ?? ""))
    XCTAssertTrue(cipher.isEncryptedFile(fileURL))
    XCTAssertEqual(resolved["storage"] as? String, "attachment_aes_256_gcm")
    XCTAssertEqual(
      try cipher.read(from: fileURL, purpose: "incoming-data:\(digest)"),
      bytes
    )

    let reopened = AgentIncomingAttachmentTransferStore(rootURL: root, cipher: cipher)
    XCTAssertNotNil(
      reopened.resolveMessageAttachments(
        sourceId: remoteId,
        payload: ["attachments": [descriptor]]
      )
    )
  }

  func testIncomingPeerAttachmentRejectsWrongRouteAndTamperedChunk() throws {
    let root = temporaryIncomingTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let routes = GalaxySSILinkRoutes(
      clientRouteId: String(repeating: "e", count: 22),
      linkSecret: String(repeating: "f", count: 43),
      localFingerprint: String(repeating: "1", count: 64),
      remoteFingerprint: String(repeating: "2", count: 64)
    )
    let bytes = Data("trusted".utf8)
    let digest = AgentAttachmentTransferProtocol.sha256(bytes)
    var manifest: [String: Any] = [
      "type": "input_attachment_manifest",
      "transfer_id": digest,
      "sha256": digest,
      "size_bytes": bytes.count,
      "chunk_count": 1,
      "client_route_id": "wrong-route",
      "contact_id": "galaxyssi:local",
      "conversation_id": "peer:conversation",
      "task_id": "peer:task",
      "turn_id": "peer:turn",
      "name": "document.bin",
      "mime_type": "application/octet-stream",
      "eager_chunks": true
    ]
    let store = AgentIncomingAttachmentTransferStore(
      rootURL: root,
      cipher: GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    )
    XCTAssertNil(
      store.ingest(
        payload: manifest,
        sourceId: "galaxyssi:remote",
        localGalaxySSIId: "galaxyssi:local",
        routes: routes
      )
    )

    manifest["client_route_id"] = routes.clientRouteId
    XCTAssertNil(
      store.ingest(
        payload: manifest,
        sourceId: "galaxyssi:remote",
        localGalaxySSIId: "galaxyssi:local",
        routes: routes
      )
    )
    var chunk = manifest
    chunk["type"] = "input_attachment_chunk"
    chunk["chunk_index"] = 0
    chunk["chunk_size"] = bytes.count
    chunk["chunk_sha256"] = String(repeating: "0", count: 64)
    chunk["data_b64"] = bytes.base64EncodedString()
    XCTAssertNil(
      store.ingest(
        payload: chunk,
        sourceId: "galaxyssi:remote",
        localGalaxySSIId: "galaxyssi:local",
        routes: routes
      )
    )
    XCTAssertNil(
      store.resolveMessageAttachments(
        sourceId: "galaxyssi:remote",
        payload: [
          "attachments": [[
            "transfer_id": digest,
            "sha256": digest,
            "size": bytes.count
          ]]
        ]
      )
    )
  }

  func testDurablePeerAttachmentRetriesOutOfOrderAndReplaysStoredWithoutRewriting() throws {
    let root = temporaryIncomingTransferRoot()
    defer { try? FileManager.default.removeItem(at: root.deletingLastPathComponent()) }
    let routes = GalaxySSILinkRoutes(clientRouteId: String(repeating: "e", count: 22),
      linkSecret: String(repeating: "f", count: 43), localFingerprint: String(repeating: "1", count: 64),
      remoteFingerprint: String(repeating: "2", count: 64))
    let bytes = Data("durable attachment".utf8)
    let digest = AgentAttachmentTransferProtocol.sha256(bytes)
    let cipher = GalaxySSIAttachmentAtRestCipher(secrets: InMemorySecretStore())
    let store = AgentIncomingAttachmentTransferStore(rootURL: root, cipher: cipher)
    let manifest: [String: Any] = ["type": "input_attachment_manifest", "transfer_id": digest, "sha256": digest,
      "size_bytes": bytes.count, "chunk_count": 1, "client_route_id": routes.clientRouteId, "contact_id": "local",
      "client_message_id": "message", "name": "file.txt", "eager_chunks": true]
    var chunk = manifest
    chunk["type"] = "input_attachment_chunk"
    chunk["chunk_index"] = 0
    chunk["chunk_size"] = bytes.count
    chunk["chunk_sha256"] = digest
    chunk["data_b64"] = bytes.base64EncodedString()
    func ingest(_ payload: [String: Any], source: String = "remote") throws -> [String: Any]? {
      try store.ingestDurably(payload: payload, sourceId: source, localGalaxySSIId: "local", routes: routes)
    }
    XCTAssertThrowsError(try ingest(chunk))
    XCTAssertNil(try ingest(manifest))
    XCTAssertThrowsError(try ingest(manifest, source: "other-peer"))
    XCTAssertEqual(try ingest(chunk)?["status"] as? String, "stored")
    let descriptor: [String: Any] = ["transfer_id": digest, "sha256": digest, "size": bytes.count,
      "uri": "https://example.invalid/untrusted", "artifact_id": "untrusted"]
    let message = ["attachments": [descriptor]]
    let resolved = try XCTUnwrap(store.resolveMessageAttachments(sourceId: "remote", payload: message,
      routes: routes, localGalaxySSIId: "local")?.first)
    let url = try XCTUnwrap(URL(string: resolved.string("uri")))
    XCTAssertTrue(url.isFileURL)
    XCTAssertNil(resolved["artifact_id"])
    XCTAssertNil(store.resolveMessageAttachments(sourceId: "remote", payload: message, routes: routes, localGalaxySSIId: "different"))
    let before = try Data(contentsOf: url)
    let reopened = AgentIncomingAttachmentTransferStore(rootURL: root, cipher: cipher)
    XCTAssertEqual(try reopened.ingestDurably(payload: chunk, sourceId: "remote", localGalaxySSIId: "local",
      routes: routes)?["status"] as? String, "stored")
    XCTAssertEqual(try Data(contentsOf: url), before)
    XCTAssertEqual(try cipher.read(from: url, purpose: "incoming-data:\(digest)"), bytes)
  }

  func testDeletingPeerAttachmentRemovesOnlyPrivateTransferCopies() throws {
    let root = temporaryIncomingTransferRoot()
    let container = root.deletingLastPathComponent()
    defer { try? FileManager.default.removeItem(at: container) }
    let digest = String(repeating: "a", count: 64)
    let transferDirectory = root.appendingPathComponent(digest, isDirectory: true)
    let privateFile = transferDirectory.appendingPathComponent("data.saenc")
    let exportedFile = container.appendingPathComponent("exported.bin")
    let modelFile = container.appendingPathComponent("local-model.gguf")
    try FileManager.default.createDirectory(at: transferDirectory, withIntermediateDirectories: true)
    try Data("private".utf8).write(to: privateFile)
    try Data("exported".utf8).write(to: exportedFile)
    try Data("model".utf8).write(to: modelFile)
    let blocks = [
      AgentRichBlock(
        id: "private",
        type: .file,
        title: "private.bin",
        uri: privateFile.absoluteString,
        metadata: ["transfer_id": digest]
      ),
      AgentRichBlock(
        id: "exported",
        type: .file,
        title: "exported.bin",
        uri: exportedFile.absoluteString
      ),
      AgentRichBlock(
        id: "model",
        type: .file,
        title: "local-model.gguf",
        uri: modelFile.absoluteString
      )
    ]

    AgentIncomingAttachmentTransferStore(rootURL: root).deleteLocalCopies(for: blocks)

    XCTAssertFalse(FileManager.default.fileExists(atPath: transferDirectory.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: exportedFile.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: modelFile.path))
  }

  func testPeerMessageCopyFallsBackToAttachmentNames() {
    let blocks = [
      AgentRichBlock(id: "one", type: .image, title: "photo.png"),
      AgentRichBlock(id: "two", type: .file, title: "report.pdf")
    ]
    let message = ChatMessage(
      contactId: "friend",
      content: "",
      isMine: false,
      richOutputJson: AgentRichContentCodec.encode(blocks)
    )

    XCTAssertEqual(GalaxySSIMessageActionPolicy.copyText(for: message), "photo.png\nreport.pdf")
  }

  private func temporaryAttachmentRoot() -> URL {
    FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIAttachmentTests-\(UUID().uuidString)", isDirectory: true)
      .appendingPathComponent("agent-native-workspaces", isDirectory: true)
  }

  private func temporaryOutboundTransferRoot() -> URL {
    FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIOutboundAttachmentTests-\(UUID().uuidString)", isDirectory: true)
      .appendingPathComponent("agent-link-outgoing-attachments-v1", isDirectory: true)
  }

  private func temporaryIncomingTransferRoot() -> URL {
    FileManager.default.temporaryDirectory
      .appendingPathComponent("GalaxySSIIncomingAttachmentTests-\(UUID().uuidString)", isDirectory: true)
      .appendingPathComponent("peer-incoming-attachments-v1", isDirectory: true)
  }
}
