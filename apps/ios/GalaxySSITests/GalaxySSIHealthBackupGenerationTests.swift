import UIKit
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthBackupGenerationTests: XCTestCase {
  typealias Backup = GalaxySSIHealthPortableBackup

  @MainActor
  func testUnchangedGenerationValidationIsReadOnly() throws {
    let f = try Fixture(); defer { f.cleanup() }
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let scope = try Backup.freezeGeneration(plan, records: f.records, originals: f.originals)
    let before = try Data(contentsOf: f.file)
    try Backup.validateGeneration(scope, records: f.records, originals: f.originals)
    XCTAssertEqual(try Data(contentsOf: f.file), before)
    XCTAssertNoThrow(try Backup.prepare(plan, records: f.records, originals: f.originals))
  }

  @MainActor
  func testMeasurementChangeDuringEncryptionCannotPublishReadyHistory() throws {
    let f = try Fixture(); defer { f.cleanup() }
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let scope = try Backup.freezeGeneration(plan, records: f.records, originals: f.originals)
    let history = GalaxySSIHealthBackupHistory(owner: "fixture", secrets: f.secrets,
      fixtureDirectory: f.root.appendingPathComponent("history"))
    let request = try history.beginGeneration()
    try f.records.write(.init(metric: .weight, value: 60))
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: f.records, originals: f.originals))
    GalaxySSIHealthBackupOperation.release(request)
    try history.recover()
    XCTAssertEqual(try history.entries().first?.generation, .interrupted)
    XCTAssertNil(try history.entries().first?.bytes)
    XCTAssertThrowsError(try Backup.freezeGeneration(plan, records: f.records, originals: f.originals))
  }

  @MainActor
  func testOriginalChangeInvalidatesFrozenScope() throws {
    let f = try Fixture(); defer { f.cleanup() }
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let scope = try Backup.freezeGeneration(plan, records: f.records, originals: f.originals)
    try f.originals.store(f.pdf, name: "synthetic.pdf")
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: f.records, originals: f.originals))
    XCTAssertThrowsError(try Backup.prepare(plan, records: f.records, originals: f.originals))
  }

  @MainActor
  func testEqualEmptyPlansDoNotAuthorizeAnotherOwnerOrDataset() throws {
    let f = try Fixture(); defer { f.cleanup() }
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let scope = try Backup.freezeGeneration(plan, records: f.records, originals: f.originals)
    let relocated = GalaxySSIHealthRecords(owner: "fixture", secrets: f.secrets,
      isolatedFile: f.root.appendingPathComponent("other-records"))
    XCTAssertEqual(try Backup.plan(records: relocated, originals: f.originals), plan)
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: relocated, originals: f.originals))
    let foreign = GalaxySSIHealthRecords(owner: "other", secrets: f.secrets, isolatedFile: f.file)
    XCTAssertThrowsError(try Backup.plan(records: foreign, originals: f.originals))
    XCTAssertThrowsError(try Backup.prepare(plan, records: foreign, originals: f.originals))
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: foreign, originals: f.originals))
  }

  @MainActor
  func testOriginalDirectoryAndIndexIdentityRemainBound() throws {
    let f = try Fixture(); defer { f.cleanup() }
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let scope = try Backup.freezeGeneration(plan, records: f.records, originals: f.originals)
    var moved = f.originals
    moved.fixtureDirectory = f.root.appendingPathComponent("other-originals")
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: f.records, originals: moved))
    moved = f.originals
    moved.restoreRecordsFile = f.root.appendingPathComponent("other-index")
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: f.records, originals: moved))
  }

  @MainActor
  func testUnreadablePayloadCannotSilentlyChangePreviewToIncompleteBackup() throws {
    let f = try Fixture(); defer { f.cleanup() }
    try f.originals.store(f.pdf, name: "synthetic.pdf")
    let original = try XCTUnwrap(f.originals.list().originals.first)
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let path = f.directory.appendingPathComponent(original.id.uuidString)
    var bytes = try Data(contentsOf: path)
    bytes[bytes.index(before: bytes.endIndex)] ^= 1
    try bytes.write(to: path)
    XCTAssertEqual(try f.originals.list().originals, [original])
    XCTAssertThrowsError(try Backup.prepare(plan, records: f.records, originals: f.originals))
    XCTAssertTrue(try f.records.load().current.isEmpty)
  }

  @MainActor
  func testMissingOriginalMetadataChangesInvalidateEvenEqualCounts() throws {
    let f = try Fixture(); defer { f.cleanup() }
    try f.originals.store(f.pdf, name: "synthetic.pdf")
    let original = try XCTUnwrap(f.originals.list().originals.first)
    try FileManager.default.removeItem(at: f.directory.appendingPathComponent(original.id.uuidString))
    let plan = try Backup.plan(records: f.records, originals: f.originals)
    let scope = try Backup.freezeGeneration(plan, records: f.records, originals: f.originals)
    let previous = try XCTUnwrap(f.records.load().originalIndex)
    var index = previous
    index.originals[original.id] = .init(id: original.id, name: "changed.pdf", kind: original.kind,
      fileExtension: original.fileExtension, importedAt: original.importedAt, bytes: original.bytes, sha256: original.sha256)
    try f.records.setOriginalIndex(index, expected: previous)
    let changed = try Backup.plan(records: f.records, originals: f.originals)
    XCTAssertEqual(changed.summary, plan.summary)
    XCTAssertNotEqual(changed.originalDigests, plan.originalDigests)
    XCTAssertThrowsError(try Backup.validateGeneration(scope, records: f.records, originals: f.originals))
  }

  @MainActor
  private struct Fixture {
    let root: URL, file: URL, directory: URL
    let secrets: GenerationSecrets
    let records: GalaxySSIHealthRecords
    let originals: GalaxySSIHealthOriginalStore
    var pdf: Data {
      UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 100, height: 100)).pdfData { $0.beginPage() }
    }
    init() throws {
      root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
      file = root.appendingPathComponent("records"); directory = root.appendingPathComponent("originals")
      try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
      secrets = GenerationSecrets()
      records = .init(owner: "fixture", secrets: secrets, isolatedFile: file)
      originals = .init(owner: "fixture", secrets: secrets, fixtureDirectory: directory, restoreRecordsFile: file)
    }
    func cleanup() { try? FileManager.default.removeItem(at: root) }
  }
}

private final class GenerationSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func string(account: String) -> String? { values[account] }
  func setString(_ value: String, account: String) throws { values[account] = value }
  func delete(account: String) { values.removeValue(forKey: account) }
}
