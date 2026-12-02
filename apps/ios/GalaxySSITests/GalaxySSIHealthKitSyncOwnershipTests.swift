import HealthKit
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthKitSyncOwnershipTests: XCTestCase {
  private typealias Runner = GalaxySSIHealthKitQueryRunner
  private typealias Sync = GalaxySSIHealthKitSync
  private let at = Date(timeIntervalSince1970: 1_735_732_800)

  func testAnchoredCallbackTransfersRowsDeletionCountAndAnchor() async throws {
    let harness = Harness()
    let task = Task { try await harness.run() }
    defer { task.cancel() }
    try await started(harness, count: 1)
    harness.completions[0](.success(.anchored([], 2, nil)))
    guard case .anchored(let rows, let deleted, let anchor) = try await task.value else { return XCTFail("Wrong payload") }
    XCTAssertTrue(rows.isEmpty)
    XCTAssertEqual(deleted, 2)
    XCTAssertNil(anchor)
  }

  func testCancelledAnchorCannotFinishReplacementWaiter() async throws {
    let harness = Harness()
    let old = Task { try await harness.run() }
    defer { old.cancel() }
    try await started(harness, count: 1)
    old.cancel()
    do { _ = try await old.value; XCTFail("Cancelled read returned") } catch is CancellationError {}
    let replacement = Task { let result = try await harness.run(); harness.completed += 1; return result }
    defer { replacement.cancel() }
    try await started(harness, count: 2)
    harness.completions[0](.success(.anchored([], 99, nil)))
    for _ in 0..<5 { await Task.yield() }
    XCTAssertEqual(harness.completed, 0)
    harness.completions[1](.success(.anchored([], 1, nil)))
    guard case .anchored(_, let deleted, _) = try await replacement.value else { return XCTFail("Wrong payload") }
    XCTAssertEqual(deleted, 1)
    XCTAssertEqual(harness.completed, 1)
  }

  func testRevokedRequestDoesNotCreateEncryptedStorage() async throws {
    let file = temporary()
    defer { try? FileManager.default.removeItem(at: file) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-sync", secrets: SyncSecrets(), isolatedFile: file)
    do {
      _ = try await Sync.run(scope: .weight, records: records, floor: at, reset: false, isActive: { false },
        read: { _ in XCTFail("A revoked request queried its provider"); throw FixtureFailure.failed }, onCheckpoint: { _ in })
      XCTFail("Revoked request started")
    } catch is CancellationError {}
    XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
  }

  func testLatePageCannotWriteReadingsCursorOrFailureAfterRevocation() async throws {
    let file = temporary()
    defer { try? FileManager.default.removeItem(at: file) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-sync", secrets: SyncSecrets(), isolatedFile: file)
    var active = true
    var before: Data?
    let reading = GalaxySSIHealthReading(metric: .weight, measuredAt: at, value: 60,
      healthKitSource: .init(key: String(repeating: "a", count: 64), origin: "synthetic", name: nil))
    do {
      _ = try await Sync.run(scope: .weight, records: records, floor: at.addingTimeInterval(-1), reset: false,
        isActive: { active }, read: { _ in
          before = try Data(contentsOf: file)
          active = false
          return .init(rows: [reading], anchor: Data([9]), providerCount: 1, more: false)
        }, onCheckpoint: { _ in })
      XCTFail("Late page committed")
    } catch is CancellationError {}
    XCTAssertEqual(try Data(contentsOf: file), try XCTUnwrap(before))
    let archive = try records.load()
    XCTAssertTrue(archive.current.isEmpty)
    XCTAssertEqual(archive.healthKitSync?["weight"]?.status, .running)
    XCTAssertNil(archive.healthKitSync?["weight"]?.anchor)
    XCTAssertTrue(archive.syncIncidents.isEmpty)
  }

  func testTaskCancellationDoesNotRewriteItsCheckpoint() async throws {
    let file = temporary()
    defer { try? FileManager.default.removeItem(at: file) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-sync", secrets: SyncSecrets(), isolatedFile: file)
    var before: Data?
    let task = Task {
      try await Sync.run(scope: .weight, records: records, floor: at, reset: false, isActive: { true },
        read: { _ in
          before = try Data(contentsOf: file)
          try await Task.sleep(nanoseconds: 10_000_000_000)
          throw FixtureFailure.failed
        }, onCheckpoint: { _ in })
    }
    defer { task.cancel() }
    for _ in 0..<1_000 { if before != nil { break }; await Task.yield() }
    guard let before else {
      task.cancel(); _ = try? await task.value
      return XCTFail("Synthetic provider did not start")
    }
    task.cancel()
    do { _ = try await task.value; XCTFail("Cancelled run returned") } catch is CancellationError {}
    XCTAssertEqual(try Data(contentsOf: file), before)
  }

  func testCurrentProviderFailureStillPersistsItsIncident() async throws {
    let file = temporary()
    defer { try? FileManager.default.removeItem(at: file) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-sync", secrets: SyncSecrets(), isolatedFile: file)
    do {
      _ = try await Sync.run(scope: .weight, records: records, floor: at, reset: false, isActive: { true },
        read: { _ in throw FixtureFailure.failed }, onCheckpoint: { _ in })
      XCTFail("Provider failure was lost")
    } catch FixtureFailure.failed {}
    let archive = try records.load()
    XCTAssertEqual(archive.healthKitSync?["weight"]?.status, .failed)
    XCTAssertEqual(archive.syncIncident(.weight)?.status, .failed)
  }

  func testActivePageBudgetRemainsResumable() async throws {
    let file = temporary()
    defer { try? FileManager.default.removeItem(at: file) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-sync", secrets: SyncSecrets(), isolatedFile: file)
    var pages = 0
    let checkpoint = try await Sync.run(scope: .weight, records: records, floor: at, reset: false,
      isActive: { true }, read: { _ in
        pages += 1
        return .init(rows: [], anchor: Data([UInt8(pages)]), providerCount: Sync.pageSize, more: true)
      }, onCheckpoint: { _ in })
    XCTAssertEqual(pages, Sync.pagesPerRun)
    XCTAssertEqual(checkpoint.status, .interrupted)
    XCTAssertEqual(try records.load().healthKitSync?["weight"]?.anchor, Data([UInt8(pages)]))
  }

  private func temporary() -> URL {
    FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
  }

  private func started(_ harness: Harness, count: Int) async throws {
    for _ in 0..<1_000 {
      if harness.completions.count >= count { return }
      await Task.yield()
    }
    XCTFail("Synthetic query did not start")
    throw FixtureFailure.failed
  }

  private enum FixtureFailure: Error { case failed }

  @MainActor
  private final class Harness {
    var completions: [Runner.Completion] = []
    var completed = 0
    let runner = Runner(execute: { _ in })
    func run() async throws -> Runner.Value {
      try await runner.run { completion in
        completions.append(completion)
        return HKAnchoredObjectQuery(type: HKObjectType.quantityType(forIdentifier: .bodyMass)!,
          predicate: nil, anchor: nil, limit: 1) { _, _, _, _, _ in }
      }
    }
  }
}

private final class SyncSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func string(account: String) -> String? { values[account] }
  func setString(_ value: String, account: String) throws { values[account] = value }
  func delete(account: String) { values.removeValue(forKey: account) }
}
