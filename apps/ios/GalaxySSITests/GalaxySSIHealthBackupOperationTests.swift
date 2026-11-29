import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthBackupOperationTests: XCTestCase {
  @MainActor
  func testRetiredPickerStillRetainedByOldCallbackCannotFinishSave() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let (_, oldCallback) = try fixture.history.prepareSave(fixture.ready())
    XCTAssertTrue(GalaxySSIHealthBackupOperation.owns(oldCallback))
    GalaxySSIHealthBackupOperation.release(oldCallback)
    XCTAssertFalse(GalaxySSIHealthBackupOperation.owns(oldCallback))
    try withExtendedLifetime(oldCallback) {
      try fixture.history.recover()
      let before = try fixture.history.entries()
      XCTAssertEqual(before.first?.latestSave, .interrupted)
      XCTAssertNil(before.first?.lastVerifiedAt)
      XCTAssertThrowsError(try fixture.history.finishSave(oldCallback, verified: true))
      XCTAssertEqual(try fixture.history.entries(), before)
    }
  }

  @MainActor
  func testRetiredPickerCannotFinishNewSaveEvenBeforeReconciliation() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let (_, oldCallback) = try fixture.history.prepareSave(fixture.ready())
    GalaxySSIHealthBackupOperation.release(oldCallback)
    let entry = try XCTUnwrap(fixture.history.entries().first)
    let (_, current) = try fixture.history.prepareSave(entry)
    XCTAssertNotEqual(current.token, oldCallback.token)
    let before = try fixture.history.entries()
    XCTAssertThrowsError(try fixture.history.finishSave(oldCallback, verified: true))
    XCTAssertEqual(try fixture.history.entries(), before)
    XCTAssertTrue(fixture.history.isSaving(current.entry))
    try fixture.history.finishSave(current, verified: true)
    let committed = try fixture.history.entries()
    XCTAssertNotNil(committed.first?.lastVerifiedAt)
    XCTAssertThrowsError(try fixture.history.finishSave(oldCallback, verified: false))
    XCTAssertEqual(try fixture.history.entries(), committed)
  }

  @MainActor
  func testPreparedSaveReadsOffMainAndAdoptsOnlyOnce() async throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let entry = try fixture.ready(), plan = try fixture.history.savePlan(entry)
    XCTAssertNil(try fixture.history.entries().first?.saveToken)
    let (prepared, wasMain) = try await Task.detached(priority: .utility) {
      (try plan.read(), Thread.isMainThread)
    }.value
    XCTAssertFalse(wasMain)
    XCTAssertNil(try fixture.history.entries().first?.saveToken)
    let (data, request) = try fixture.history.adoptSave(prepared)
    XCTAssertEqual(data, fixture.data)
    XCTAssertTrue(fixture.history.isSaving(request.entry))
    XCTAssertThrowsError(try fixture.history.adoptSave(prepared))
    try fixture.history.finishSave(request, verified: true)
    XCTAssertThrowsError(try fixture.history.adoptSave(prepared))
    XCTAssertNotNil(try fixture.history.entries().first?.lastVerifiedAt)
  }

  @MainActor
  func testPreparedSaveRejectsForeignScopeAndChangedSaveHistory() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let entry = try fixture.ready(), prepared = try fixture.history.savePlan(entry).read()
    let foreign = GalaxySSIHealthBackupHistory(owner: "other", secrets: fixture.secrets, fixtureDirectory: fixture.root)
    let relocated = GalaxySSIHealthBackupHistory(owner: "fixture", secrets: fixture.secrets,
      fixtureDirectory: fixture.root.appendingPathComponent("other"))
    XCTAssertThrowsError(try foreign.adoptSave(prepared))
    XCTAssertThrowsError(try relocated.adoptSave(prepared))
    let (_, newer) = try fixture.history.prepareSave(entry)
    try fixture.history.finishSave(newer, verified: false)
    let before = try fixture.history.entries()
    XCTAssertThrowsError(try fixture.history.adoptSave(prepared))
    XCTAssertEqual(try fixture.history.entries(), before)
  }

  @MainActor
  func testCancelledPreparedSaveHasNoPendingReceipt() async throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let plan = try fixture.history.savePlan(fixture.ready())
    let worker = Task.detached(priority: .utility) {
      while !Task.isCancelled { await Task.yield() }
      return try plan.read()
    }
    worker.cancel()
    do { _ = try await worker.value; XCTFail("Cancelled read returned prepared bytes") }
    catch { XCTAssertTrue(error is CancellationError) }
    XCTAssertNil(try fixture.history.entries().first?.saveToken)
    XCTAssertNil(try fixture.history.entries().first?.latestSave)
  }

  @MainActor
  func testPreparedSaveRejectsChangedPrivateBytesWithoutStartingReceipt() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let entry = try fixture.ready(), plan = try fixture.history.savePlan(entry)
    let file = fixture.root.appendingPathComponent(entry.id.uuidString)
    for data in [Data(), fixture.data + Data([0]), Data(repeating: 0, count: fixture.data.count)] {
      try data.write(to: file)
      XCTAssertThrowsError(try plan.read())
      XCTAssertNil(try fixture.history.entries().first?.saveToken)
    }
    try fixture.data.write(to: file)
    let (_, request) = try fixture.history.adoptSave(plan.read())
    try fixture.history.finishSave(request, verified: false)
  }

  @MainActor
  func testPreparedSaveCancellationAtEveryReadBoundaryPreservesHistory() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let bytes = Data(repeating: 0x37, count: 64 * 1024 + 5)
    let generation = try fixture.history.beginGeneration()
    try fixture.history.publish(bytes, request: generation)
    let entry = try XCTUnwrap(fixture.history.entries().first)
    let plan = try fixture.history.savePlan(entry), before = try fixture.history.entries()
    var boundaries = 0
    _ = try plan.read(checkCancellation: { boundaries += 1 })
    XCTAssertGreaterThan(boundaries, 4)
    for stop in 1...boundaries {
      var count = 0
      XCTAssertThrowsError(try plan.read(checkCancellation: {
        count += 1; if count == stop { throw CancellationError() }
      })) { XCTAssertTrue($0 is CancellationError) }
      XCTAssertEqual(try fixture.history.entries(), before)
    }
  }

  @MainActor
  func testBackupDestinationVerifierCancellationDoesNotMakeVerifiedReceipt() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let bytes = Data(repeating: 0x42, count: 128 * 1024 + 5)
    let generation = try fixture.history.beginGeneration()
    try fixture.history.publish(bytes, request: generation)
    let entry = try XCTUnwrap(fixture.history.entries().first), file = fixture.root.appendingPathComponent("destination")
    try bytes.write(to: file)
    var boundaries = 0
    XCTAssertTrue(try GalaxySSIHealthBackupHistory.verifyDestination(file, entry: entry,
      checkCancellation: { boundaries += 1 }))
    XCTAssertGreaterThan(boundaries, 4)
    for stop in 1...boundaries {
      var count = 0
      XCTAssertThrowsError(try GalaxySSIHealthBackupHistory.verifyDestination(file, entry: entry,
        checkCancellation: { count += 1; if count == stop { throw CancellationError() } })) {
        XCTAssertTrue($0 is CancellationError)
      }
    }
    XCTAssertNil(try fixture.history.entries().first?.latestSave)
    try (bytes + Data([0])).write(to: file)
    XCTAssertFalse(try GalaxySSIHealthBackupHistory.verifyDestination(file, entry: entry))
    try Data(repeating: 0, count: bytes.count).write(to: file)
    XCTAssertFalse(try GalaxySSIHealthBackupHistory.verifyDestination(file, entry: entry))
  }

  func testBackupInputRequestRejectsStalePickerAndForeignScope() {
    let root = URL(fileURLWithPath: "/synthetic/dataset")
    let request = GalaxySSIHealthBackupOperation.InputRequest(owner: "owner", dataset: root, restoring: true)
    let next = GalaxySSIHealthBackupOperation.InputRequest(owner: "owner", dataset: root, restoring: true)
    XCTAssertTrue(request.matches(request, owner: "owner", dataset: root))
    XCTAssertTrue(request.restoring)
    XCTAssertFalse(request.matches(next, owner: "owner", dataset: root))
    XCTAssertFalse(request.matches(nil, owner: "owner", dataset: root))
    XCTAssertFalse(request.matches(request, owner: "other", dataset: root))
    XCTAssertFalse(request.matches(request, owner: "owner", dataset: nil))
    XCTAssertFalse(request.matches(request, owner: "owner", dataset: root.appendingPathComponent("other")))
    XCTAssertNotEqual(request.token, next.token)
    let verify = GalaxySSIHealthBackupOperation.InputRequest(owner: "owner", dataset: nil, restoring: false)
    XCTAssertFalse(verify.restoring)
    XCTAssertTrue(verify.matches(verify, owner: "owner", dataset: nil))
  }

  func testBackupInputReadPreservesBytesAndRejectsEmptyOrOverLimit() throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: url) }
    let data = Data(repeating: 0xa5, count: 64 * 1024 + 5)
    try data.write(to: url)
    XCTAssertEqual(try GalaxySSIHealthBackupOperation.readInput(url, maximumBytes: data.count), data)
    XCTAssertThrowsError(try GalaxySSIHealthBackupOperation.readInput(url, maximumBytes: data.count - 1))
    XCTAssertThrowsError(try GalaxySSIHealthBackupOperation.readInput(url, maximumBytes: 0))
    XCTAssertThrowsError(try GalaxySSIHealthBackupOperation.readInput(url,
      maximumBytes: GalaxySSIHealthPortableBackup.maximumFileBytes + 1))
    try Data().write(to: url)
    XCTAssertThrowsError(try GalaxySSIHealthBackupOperation.readInput(url))
    XCTAssertThrowsError(try GalaxySSIHealthBackupOperation.readInput(URL(string: "https://example.invalid/backup")!))
  }

  func testBackupInputCancellationAtEveryReadBoundaryReturnsNoBytes() throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: url) }
    let bytes = Data(repeating: 0x33, count: 64 * 1024 + 5)
    try bytes.write(to: url)
    var boundaries = 0
    XCTAssertEqual(try GalaxySSIHealthBackupOperation.readInput(url, maximumBytes: bytes.count,
      checkCancellation: { boundaries += 1 }), bytes)
    XCTAssertGreaterThan(boundaries, 4)
    for stop in 1...boundaries {
      var count = 0
      XCTAssertThrowsError(try GalaxySSIHealthBackupOperation.readInput(url, maximumBytes: bytes.count,
        checkCancellation: { count += 1; if count == stop { throw CancellationError() } })) { error in
        XCTAssertTrue(error is CancellationError)
      }
    }
    XCTAssertEqual(try Data(contentsOf: url), bytes)
    XCTAssertEqual(try GalaxySSIHealthBackupOperation.readInput(url, maximumBytes: bytes.count), bytes)
  }

  @MainActor
  func testBackupInputReadCanRunDetachedWithoutMainThreadIO() async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: url) }
    let bytes = Data("synthetic encrypted package input, not a decryption fixture".utf8)
    try bytes.write(to: url)
    let (data, wasMainThread) = try await Task.detached(priority: .utility) {
      (try GalaxySSIHealthBackupOperation.readInput(url), Thread.isMainThread)
    }.value
    XCTAssertFalse(wasMainThread)
    XCTAssertEqual(data, bytes)
  }

  @MainActor
  func testLegacyEntryHasNoInventedOperationTokens() throws {
    let entry = GalaxySSIHealthBackupHistory.Entry(id: UUID(), at: Date())
    var object = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(entry)) as? [String: Any])
    object.removeValue(forKey: "generationToken"); object.removeValue(forKey: "saveToken")
    let reopened = try JSONDecoder().decode(GalaxySSIHealthBackupHistory.Entry.self,
      from: JSONSerialization.data(withJSONObject: object))
    XCTAssertNil(reopened.generationToken)
    XCTAssertNil(reopened.saveToken)
    XCTAssertNil(reopened.lastVerifiedAt)
  }

  @MainActor
  func testRecoveryPreservesLiveGenerationAndLegacyPublishCannotBypassIt() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let request = try fixture.history.beginGeneration()
    try withExtendedLifetime(request) {
      try fixture.history.recover()
      XCTAssertEqual(try fixture.history.entries().first?.generation, .pending)
      XCTAssertThrowsError(try fixture.history.publish(fixture.data, id: request.entry.id))
      XCTAssertThrowsError(try fixture.history.finishSave(request, verified: true))
      XCTAssertTrue(GalaxySSIHealthBackupOperation.owns(request))
    }
    try fixture.history.publish(fixture.data, request: request)
    XCTAssertEqual(try fixture.history.entries().first?.generation, .ready)
    XCTAssertFalse(GalaxySSIHealthBackupOperation.owns(request))
    let cancelled = try fixture.history.beginGeneration()
    GalaxySSIHealthBackupOperation.release(cancelled)
    try fixture.history.recover()
    XCTAssertEqual(try fixture.history.entries().first?.generation, .interrupted)
    XCTAssertThrowsError(try fixture.history.publish(fixture.data, request: cancelled))
  }

  @MainActor
  func testOldCallbackCannotFinishNewSaveAndFailurePreservesVerifiedTime() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let entry = try fixture.ready()
    let (_, first) = try fixture.history.prepareSave(entry)
    try fixture.history.finishSave(first, verified: true)
    let saved = try XCTUnwrap(fixture.history.entries().first)
    let at = try XCTUnwrap(saved.lastVerifiedAt)
    let (_, next) = try fixture.history.prepareSave(saved)
    XCTAssertNotEqual(first.token, next.token)
    XCTAssertThrowsError(try fixture.history.finishSave(first, verified: true))
    XCTAssertThrowsError(try fixture.history.finishSave(entry.id, verified: true))
    XCTAssertTrue(fixture.history.isSaving(next.entry))
    XCTAssertEqual(try fixture.history.entries().first?.saveToken, next.token)
    try fixture.history.finishSave(next, verified: false)
    XCTAssertEqual(try fixture.history.entries().first?.latestSave, .unverified)
    XCTAssertEqual(try fixture.history.entries().first?.lastVerifiedAt, at)
  }

  @MainActor
  func testRecoveryPreservesLiveSaveThenMarksLostRequestInterrupted() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let entry = try fixture.ready()
    var request: GalaxySSIHealthBackupOperation.Request? = try fixture.history.prepareSave(entry).1
    try withExtendedLifetime(request) {
      try fixture.history.recover()
      XCTAssertEqual(try fixture.history.entries().first?.latestSave, .pending)
      XCTAssertThrowsError(try fixture.history.prepareSave(entry))
    }
    request = nil
    try fixture.history.recover()
    let recovered = try XCTUnwrap(fixture.history.entries().first)
    XCTAssertEqual(recovered.latestSave, .interrupted)
    XCTAssertNil(recovered.lastVerifiedAt)
    let (_, retry) = try fixture.history.prepareSave(recovered)
    try fixture.history.finishSave(retry, verified: false)
  }

  @MainActor
  func testForeignScopeOrForgedRequestCannotReleaseGenuineOwner() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let (_, request) = try fixture.history.prepareSave(fixture.ready())
    let otherOwner = GalaxySSIHealthBackupHistory(owner: "other", secrets: fixture.secrets, fixtureDirectory: fixture.root)
    let otherDirectory = GalaxySSIHealthBackupHistory(owner: "fixture", secrets: fixture.secrets,
      fixtureDirectory: fixture.root.appendingPathComponent("other"))
    XCTAssertThrowsError(try otherOwner.finishSave(request, verified: true))
    XCTAssertThrowsError(try otherDirectory.finishSave(request, verified: true))
    let forged = GalaxySSIHealthBackupOperation.Request(scope: request.scope, kind: .save, entry: request.entry, token: request.token)
    XCTAssertThrowsError(try fixture.history.finishSave(forged, verified: true))
    GalaxySSIHealthBackupOperation.release(forged)
    XCTAssertTrue(GalaxySSIHealthBackupOperation.owns(request))
    try fixture.history.finishSave(request, verified: false)
  }

  @MainActor
  func testFailedReceiptPersistenceCannotReportVerifiedSuccess() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let (_, request) = try fixture.history.prepareSave(fixture.ready())
    fixture.secrets.unavailable = true
    XCTAssertThrowsError(try fixture.history.finishSave(request, verified: true))
    fixture.secrets.unavailable = false
    try fixture.history.recover()
    XCTAssertEqual(try fixture.history.entries().first?.latestSave, .interrupted)
    XCTAssertNil(try fixture.history.entries().first?.lastVerifiedAt)
  }

  @MainActor
  func testChangedMetadataOrPrivateBytesCannotBeginASave() throws {
    let fixture = try Fixture()
    defer { fixture.cleanup() }
    let entry = try fixture.ready()
    var changed = entry
    changed.sha256 = String(repeating: "a", count: 64)
    XCTAssertThrowsError(try fixture.history.prepareSave(changed))
    try Data("corrupt synthetic package".utf8).write(to: fixture.root.appendingPathComponent(entry.id.uuidString))
    XCTAssertThrowsError(try fixture.history.prepareSave(entry))
    XCTAssertNil(try fixture.history.entries().first?.saveToken)
    XCTAssertNil(try fixture.history.entries().first?.latestSave)
  }

  @MainActor
  private struct Fixture {
    let root: URL
    let secrets: BackupOperationSecrets
    let history: GalaxySSIHealthBackupHistory
    let data = Data("synthetic package bytes, not an archive integration fixture".utf8)
    init() throws {
      let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
      try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
      let secrets = BackupOperationSecrets()
      self.root = root; self.secrets = secrets
      history = GalaxySSIHealthBackupHistory(owner: "fixture", secrets: secrets, fixtureDirectory: root)
    }
    func ready() throws -> GalaxySSIHealthBackupHistory.Entry {
      let request = try history.beginGeneration()
      try history.publish(data, request: request)
      return try XCTUnwrap(history.entries().first)
    }
    func cleanup() { try? FileManager.default.removeItem(at: root) }
  }
}

private final class BackupOperationSecrets: GalaxySSISecretStore {
  var unavailable = false
  private var values: [String: String] = [:]
  func setString(_ value: String, account: String) throws {
    guard !unavailable else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
    values[account] = value
  }
  func string(account: String) -> String? { unavailable ? nil : values[account] }
  func delete(account: String) { values.removeValue(forKey: account) }
}
