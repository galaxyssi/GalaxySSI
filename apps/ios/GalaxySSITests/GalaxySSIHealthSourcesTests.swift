import CryptoKit
import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthSourcesTests: XCTestCase {
  private struct Payload: Encodable {
    var version = 1
    var revisions: [GalaxySSIHealthReading] = []
    var originalIndex: GalaxySSIHealthOriginalStore.Index?
    var draft: GalaxySSIHealthDraft?
    var derivesOverview: Bool?
  }

  func testMissingArchiveIsEmptyButCorruptionIsNotEmpty() throws {
    let now = Date(timeIntervalSince1970: 1_000)
    let empty = try GalaxySSIHealthSources.project(nil, now: now).local
    XCTAssertEqual(empty.measurements, 0)
    XCTAssertEqual(empty.imports, 0)
    XCTAssertNil(empty.originals)
    XCTAssertNil(empty.manual)
    XCTAssertFalse(empty.hasDraft)
    XCTAssertThrowsError(try GalaxySSIHealthSources.project(Data("invalid".utf8), now: now))
    var payload = Payload()
    payload.version = 2
    XCTAssertThrowsError(try GalaxySSIHealthSources.project(JSONEncoder().encode(payload), now: now))
  }

  func testLatestManualUsesMeasurementTimeAndIgnoresFutureDeletedAndUnconfirmedRows() throws {
    let now = Date(timeIntervalSince1970: 1_000)
    var first = GalaxySSIHealthReading(metric: .glucose, measuredAt: now.addingTimeInterval(-50), value: 5)
    first.revision = 1
    var revised = first
    revised.revision = 2
    revised.measuredAt = now.addingTimeInterval(-200)
    var recent = first
    recent.id = UUID()
    recent.measuredAt = now.addingTimeInterval(-10)
    var future = first
    future.id = UUID()
    future.measuredAt = now.addingTimeInterval(1)
    var deleted = recent
    deleted.revision = 2
    deleted.deleted = true
    var unconfirmed = recent
    unconfirmed.id = UUID()
    unconfirmed.revision = 0
    var payload = Payload()
    payload.revisions = [first, recent, future, revised, deleted, unconfirmed]
    payload.draft = .init()
    let local = try GalaxySSIHealthSources.project(JSONEncoder().encode(payload), now: now).local
    XCTAssertEqual(local.measurements, 2)
    XCTAssertEqual(local.manual?.at, revised.measuredAt)
    XCTAssertTrue(local.hasDraft)
    XCTAssertEqual(local.imports, 0)
    XCTAssertNil(local.bluetoothAt)
  }

  func testImportedReadingsCountOnceAndDoNotBecomeLatestManual() throws {
    let now = Date(timeIntervalSince1970: 1_000)
    var manual = GalaxySSIHealthReading(metric: .glucose, measuredAt: now.addingTimeInterval(-50), value: 5)
    manual.revision = 1
    var report = manual
    report.id = UUID()
    report.measuredAt = now
    report.reportSource = .init(original: UUID(), sha256: String(repeating: "a", count: 64), page: 0, region: 0, fromOCR: true)
    report.tableSource = .init(batch: UUID(), row: 1, sha256: String(repeating: "b", count: 64))
    var healthKit = manual
    healthKit.id = UUID()
    healthKit.measuredAt = now
    healthKit.healthKitSource = .init(key: "synthetic-key", origin: nil, name: nil)
    var payload = Payload()
    payload.revisions = [manual, report, healthKit]
    payload.originalIndex = .init()
    let local = try GalaxySSIHealthSources.project(JSONEncoder().encode(payload), now: now).local
    XCTAssertEqual(local.measurements, 3)
    XCTAssertEqual(local.imports, 1)
    XCTAssertEqual(local.originals, 0)
    XCTAssertEqual(local.manual?.at, manual.measuredAt)
  }

  func testOriginalEntriesAreUniqueAndExcludePendingRemoval() throws {
    let kept = UUID(), pending = UUID()
    var index = GalaxySSIHealthOriginalStore.Index()
    index.unreadableLegacy = [kept, pending]
    index.removals.pending = [pending]
    var local = try GalaxySSIHealthSources.project(nil, now: Date()).local
    GalaxySSIHealthSources.apply(index, to: &local)
    XCTAssertEqual(local.originals, 1)
    XCTAssertEqual(local.unreadableOriginals, 1)
    XCTAssertEqual(local.imports, 0)
  }

  func testAttentionRequiresAuthenticatedOwnerContext() throws {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: file) }
    let key = SymmetricKey(size: .bits256), context = Data("synthetic-source-owner".utf8)
    let missing = GalaxySSIHealthSources.AttentionReader(file: file, context: context, key: nil)
    XCTAssertTrue(try missing.read().active.isEmpty)
    let payload = try JSONEncoder().encode(GalaxySSIHealthSourceAttention())
    let sealed = try XCTUnwrap(AES.GCM.seal(payload, using: key, authenticating: context).combined)
    try sealed.write(to: file)
    XCTAssertTrue(try GalaxySSIHealthSources.AttentionReader(file: file, context: context, key: key).read().active.isEmpty)
    XCTAssertThrowsError(try missing.read())
    XCTAssertThrowsError(try GalaxySSIHealthSources.AttentionReader(file: file, context: Data("other-owner".utf8), key: key).read())
  }
}
