import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthReminderPageOwnershipTests: XCTestCase {
  private let now = Date(timeIntervalSince1970: 1_735_732_800)

  private func file() -> URL { FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString) }

  func testAnotherOwnerCannotAcknowledgeTheDisplayedIncident() throws {
    let firstFile = file(), secondFile = file(), secrets = ReminderPageSecrets()
    defer { try? FileManager.default.removeItem(at: firstFile); try? FileManager.default.removeItem(at: secondFile) }
    let first = GalaxySSIHealthRecords(owner: "synthetic-owner-a", secrets: secrets, isolatedFile: firstFile)
    let second = GalaxySSIHealthRecords(owner: "synthetic-owner-b", secrets: secrets, isolatedFile: secondFile)
    try first.recordHealthKitAuthorizationFailure([.weight], status: .failed, at: now)
    try second.recordHealthKitAuthorizationFailure([.weight], status: .failed, at: now)
    let expected = try XCTUnwrap(first.load().syncIncident(.weight))
    let firstBytes = try Data(contentsOf: firstFile), secondBytes = try Data(contentsOf: secondFile)
    XCTAssertThrowsError(try second.acknowledgeHealthKitIncident(expected, at: now))
    XCTAssertEqual(try Data(contentsOf: firstFile), firstBytes)
    XCTAssertEqual(try Data(contentsOf: secondFile), secondBytes)
    XCTAssertFalse(try XCTUnwrap(second.load().syncIncident(.weight)).handled)
    try first.acknowledgeHealthKitIncident(expected, at: now)
    XCTAssertTrue(try XCTUnwrap(first.load().syncIncident(.weight)).handled)
  }

  func testSameOwnerDifferentDatasetCannotAcknowledgeTheOldIncident() throws {
    let firstFile = file(), secondFile = file(), secrets = ReminderPageSecrets()
    defer { try? FileManager.default.removeItem(at: firstFile); try? FileManager.default.removeItem(at: secondFile) }
    let first = GalaxySSIHealthRecords(owner: "synthetic-owner", secrets: secrets, isolatedFile: firstFile)
    let second = GalaxySSIHealthRecords(owner: "synthetic-owner", secrets: secrets, isolatedFile: secondFile)
    try first.recordHealthKitAuthorizationFailure([.sleep], status: .permission, at: now)
    try second.recordHealthKitAuthorizationFailure([.sleep], status: .permission, at: now)
    let expected = try XCTUnwrap(first.load().syncIncident(.sleep))
    let bytes = try Data(contentsOf: secondFile)
    XCTAssertThrowsError(try second.acknowledgeHealthKitIncident(expected, at: now))
    XCTAssertEqual(try Data(contentsOf: secondFile), bytes)
  }

  func testRetryVersionInvalidatesTheOpenAcknowledgment() throws {
    let target = file()
    defer { try? FileManager.default.removeItem(at: target) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-retry", secrets: ReminderPageSecrets(), isolatedFile: target)
    try records.recordHealthKitAuthorizationFailure([.weight], status: .failed, at: now)
    let expected = try XCTUnwrap(records.load().syncIncident(.weight))
    try records.recordHealthKitAuthorizationFailure([.weight], status: .permission, at: now.addingTimeInterval(1))
    let current = try XCTUnwrap(records.load().syncIncident(.weight)), bytes = try Data(contentsOf: target)
    XCTAssertEqual(current.id, expected.id)
    XCTAssertNotEqual(current.version, expected.version)
    XCTAssertThrowsError(try records.acknowledgeHealthKitIncident(expected, at: now))
    XCTAssertEqual(try Data(contentsOf: target), bytes)
    try records.acknowledgeHealthKitIncident(current, at: now)
  }

  func testPermissionAttemptCannotFollowAnotherPageOwnerOrDataset() {
    let first = URL(fileURLWithPath: "/synthetic/first"), second = URL(fileURLWithPath: "/synthetic/second")
    let request = GalaxySSIHealthKitImportRequest(owner: "synthetic-owner", dataset: first)
    XCTAssertTrue(request.matches(request, owner: "synthetic-owner", dataset: first))
    XCTAssertFalse(request.matches(request, owner: "other-owner", dataset: first))
    XCTAssertFalse(request.matches(request, owner: "synthetic-owner", dataset: second))
    XCTAssertFalse(request.matches(nil, owner: "synthetic-owner", dataset: first))
    XCTAssertFalse(request.matches(.init(owner: "synthetic-owner", dataset: first), owner: "synthetic-owner", dataset: first))
  }

  func testReadingTheIncidentDoesNotHandleItOrCreateMeasurements() throws {
    let target = file()
    defer { try? FileManager.default.removeItem(at: target) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-read", secrets: ReminderPageSecrets(), isolatedFile: target)
    try records.recordHealthKitAuthorizationFailure([.weight], status: .failed, at: now)
    let before = try Data(contentsOf: target)
    let first = try records.load().syncIncidents
    let second = try records.load().syncIncidents
    XCTAssertEqual(first, second)
    XCTAssertFalse(try XCTUnwrap(first.first).handled)
    XCTAssertTrue(try records.load().current.isEmpty)
    XCTAssertEqual(try Data(contentsOf: target), before)
  }

  func testReminderOccurrenceCannotWriteToAnotherDatasetWithTheSameDay() throws {
    let firstFile = file(), secondFile = file(), secrets = ReminderPageSecrets()
    defer { try? FileManager.default.removeItem(at: firstFile); try? FileManager.default.removeItem(at: secondFile) }
    let first = GalaxySSIHealthRecords(owner: "synthetic-day", secrets: secrets, isolatedFile: firstFile)
    let second = GalaxySSIHealthRecords(owner: "synthetic-day", secrets: secrets, isolatedFile: secondFile)
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    let start = now.addingTimeInterval(-21_600)
    try first.saveRecordingReminderSettings(.init(enabled: true), at: start)
    try second.saveRecordingReminderSettings(.init(enabled: true), at: start)
    let item = try XCTUnwrap(first.loadRecordingReminders(at: now, calendar: calendar).history.first)
    let foreign = try XCTUnwrap(second.loadRecordingReminders(at: now, calendar: calendar).history.first)
    XCTAssertEqual(item.day, foreign.day)
    XCTAssertNotEqual(item.version, foreign.version)
    let before = try Data(contentsOf: secondFile)
    XCTAssertThrowsError(try second.updateRecordingReminder(item, complete: true, at: now, calendar: calendar))
    XCTAssertEqual(try Data(contentsOf: secondFile), before)
  }

  func testAcknowledgingFailureDoesNotRetrySyncOrChangeItsCursor() throws {
    let target = file()
    defer { try? FileManager.default.removeItem(at: target) }
    let records = GalaxySSIHealthRecords(owner: "synthetic-no-retry", secrets: ReminderPageSecrets(), isolatedFile: target)
    let checkpoint = try records.beginHealthKitSync(.weight, floor: now.addingTimeInterval(-86_400), reset: false, at: now)
    try records.finishHealthKitSync(.weight, run: checkpoint.run, status: .failed, at: now)
    let before = try records.load()
    try records.acknowledgeHealthKitIncident(try XCTUnwrap(before.syncIncident(.weight)), at: now)
    let after = try records.load()
    XCTAssertEqual(after.healthKitSync, before.healthKitSync)
    XCTAssertTrue(after.current.isEmpty)
    XCTAssertTrue(try XCTUnwrap(after.syncIncident(.weight)).handled)
  }
}

private final class ReminderPageSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func string(account: String) -> String? { values[account] }
  func setString(_ value: String, account: String) throws { values[account] = value }
  func delete(account: String) { values.removeValue(forKey: account) }
}
