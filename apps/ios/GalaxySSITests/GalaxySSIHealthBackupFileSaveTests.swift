import CryptoKit
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthBackupFileSaveTests: XCTestCase {
  private let bytes = Data(repeating: 0x63, count: 128 * 1024)

  private func fixture(_ body: (GalaxySSIHealthBackupHistory, GalaxySSIHealthBackupHistory.Entry, URL) throws -> Void) throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
    defer { try? FileManager.default.removeItem(at: root) }
    let history = GalaxySSIHealthBackupHistory(owner: "synthetic-file-save", secrets: FileSaveSecrets(), fixtureDirectory: root)
    let id = try history.begin()
    try history.publish(bytes, id: id)
    try body(history, XCTUnwrap(history.entries().first), root)
  }

  func testPreparedFileIsASeparateExactSnapshot() throws {
    try fixture { history, entry, root in
      let prepared = try history.savePlan(entry).prepareFile()
      let (snapshot, attempt) = try history.adoptFileSave(prepared)
      defer { GalaxySSIHealthBackupOperation.release(attempt) }
      XCTAssertNotEqual(snapshot.file, root.appendingPathComponent(entry.id.uuidString))
      XCTAssertEqual(try snapshotData(snapshot), bytes)
      XCTAssertTrue(GalaxySSIHealthBackupOperation.owns(attempt))
    }
  }

  func testPruningPrivateCopyDoesNotInvalidateAlreadyPreparedBytes() throws {
    try fixture { history, entry, root in
      let prepared = try history.savePlan(entry).prepareFile()
      try FileManager.default.removeItem(at: root.appendingPathComponent(entry.id.uuidString))
      let (snapshot, attempt) = try history.adoptFileSave(prepared)
      defer { GalaxySSIHealthBackupOperation.release(attempt) }
      XCTAssertEqual(try snapshotData(snapshot), bytes)
      XCTAssertFalse(history.hasCopy(entry))
    }
  }

  func testChangedDigestCannotStartASaveAttempt() throws {
    try fixture { history, entry, root in
      let plan = try history.savePlan(entry)
      try Data(repeating: 0, count: bytes.count).write(to: root.appendingPathComponent(entry.id.uuidString))
      XCTAssertThrowsError(try plan.prepareFile())
      XCTAssertNil(try history.entries().first?.latestSave)
    }
  }

  func testShortAndExtendedFilesCannotStartASaveAttempt() throws {
    for changed in [Data(bytes.dropLast()), bytes + Data([0])] {
      try fixture { history, entry, root in
        let plan = try history.savePlan(entry)
        try changed.write(to: root.appendingPathComponent(entry.id.uuidString))
        XCTAssertThrowsError(try plan.prepareFile())
        XCTAssertNil(try history.entries().first?.latestSave)
      }
    }
  }

  func testCancellationDoesNotPublishAPendingSave() throws {
    try fixture { history, entry, _ in
      let plan = try history.savePlan(entry)
      var checkpoints = 0
      XCTAssertThrowsError(try plan.prepareFile(checkCancellation: {
        checkpoints += 1
        if checkpoints == 3 { throw CancellationError() }
      })) { XCTAssertTrue($0 is CancellationError) }
      XCTAssertNil(try history.entries().first?.latestSave)
      XCTAssertEqual(try history.readCopy(entry), bytes)
    }
  }

  func testStaleFileAdoptionCannotReplaceAnActiveAttempt() throws {
    try fixture { history, entry, _ in
      let prepared = try history.savePlan(entry).prepareFile()
      let (_, first) = try history.prepareSave(entry)
      defer { GalaxySSIHealthBackupOperation.release(first) }
      XCTAssertThrowsError(try history.adoptFileSave(prepared))
      XCTAssertTrue(GalaxySSIHealthBackupOperation.owns(first))
      XCTAssertEqual(try history.entries().first?.saveToken, first.token)
    }
  }

  func testAnotherOwnerCannotAdoptThePreparedFile() throws {
    try fixture { history, entry, root in
      let prepared = try history.savePlan(entry).prepareFile()
      let otherRoot = root.appendingPathComponent("other", isDirectory: true)
      try FileManager.default.createDirectory(at: otherRoot, withIntermediateDirectories: false)
      let other = GalaxySSIHealthBackupHistory(owner: "synthetic-other", secrets: FileSaveSecrets(), fixtureDirectory: otherRoot)
      XCTAssertThrowsError(try other.adoptFileSave(prepared))
      XCTAssertTrue(try other.entries().isEmpty)
      XCTAssertNil(try history.entries().first?.latestSave)
    }
  }

  func testLaterUnverifiedAttemptPreservesPreviousVerifiedTime() throws {
    try fixture { history, entry, _ in
      let (_, first) = try history.adoptFileSave(history.savePlan(entry).prepareFile())
      try history.finishSave(first, verified: true)
      let saved = try XCTUnwrap(history.entries().first)
      let date = try XCTUnwrap(saved.lastVerifiedAt)
      let (_, second) = try history.adoptFileSave(history.savePlan(saved).prepareFile())
      try history.finishSave(second, verified: false)
      let failed = try XCTUnwrap(history.entries().first)
      XCTAssertEqual(failed.latestSave, .unverified)
      XCTAssertEqual(failed.lastVerifiedAt, date)
    }
  }

  func testPrivateCopiesCannotCertifyAnExternalSave() throws {
    try fixture { history, entry, root in
      let (snapshot, request) = try history.adoptFileSave(history.savePlan(entry).prepareFile())
      defer { GalaxySSIHealthBackupOperation.release(request) }
      XCTAssertFalse(snapshot.isExternalDestination(snapshot.file))
      XCTAssertFalse(snapshot.isExternalDestination(root.appendingPathComponent(entry.id.uuidString)))
      XCTAssertFalse(snapshot.isExternalDestination(URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library/private-copy")))
      XCTAssertFalse(snapshot.isExternalDestination(try XCTUnwrap(URL(string: "https://invalid.example/synthetic"))))
    }
  }

  func testLegacyDataSaveStillUsesTheSameAttemptAuthority() throws {
    try fixture { history, entry, _ in
      let (data, request) = try history.prepareSave(entry)
      XCTAssertEqual(data, bytes)
      try history.finishSave(request, verified: false)
      XCTAssertEqual(try history.entries().first?.latestSave, .unverified)
    }
  }

  func testSnapshotFolderIsRemovedWhenReleased() throws {
    var releasedFolder: URL?
    try fixture { history, entry, _ in
      releasedFolder = try {
        let (snapshot, request) = try history.adoptFileSave(history.savePlan(entry).prepareFile())
        defer { GalaxySSIHealthBackupOperation.release(request) }
        return withExtendedLifetime(snapshot) {
          XCTAssertTrue(FileManager.default.fileExists(atPath: snapshot.file.path))
          return snapshot.file.deletingLastPathComponent()
        }
      }()
    }
    XCTAssertFalse(FileManager.default.fileExists(atPath: try XCTUnwrap(releasedFolder).path))
  }

  func testSyntheticDocumentReadbackChecksExactBytesNotPickerSuccess() throws {
    try fixture { history, entry, _ in
      let (snapshot, request) = try history.adoptFileSave(history.savePlan(entry).prepareFile())
      defer { GalaxySSIHealthBackupOperation.release(request) }
      let documents = try FileManager.default.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
      let destination = documents.appendingPathComponent(UUID().uuidString + ".galaxyhealth")
      defer { try? FileManager.default.removeItem(at: destination) }
      try bytes.write(to: destination)
      XCTAssertTrue(try snapshot.verifyDestination(destination))
      try Data([0]).write(to: destination)
      XCTAssertFalse(try snapshot.verifyDestination(destination))
    }
  }

  private func snapshotData(_ snapshot: GalaxySSIHealthBackupFileSnapshot) throws -> Data {
    try withExtendedLifetime(snapshot) { try Data(contentsOf: snapshot.file) }
  }
}

private final class FileSaveSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func string(account: String) -> String? { values[account] }
  func setString(_ value: String, account: String) throws { values[account] = value }
  func delete(account: String) { values.removeValue(forKey: account) }
}
