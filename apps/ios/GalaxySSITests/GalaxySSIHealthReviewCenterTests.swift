import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthReviewCenterTests: XCTestCase {
  private typealias Center = GalaxySSIHealthReviewCenter
  private typealias Reminders = GalaxySSIHealthReviewReminders
  private let now = Date(timeIntervalSince1970: 1_735_732_800)

  private func draft() -> Reminders.TableDraft {
    .init(id: UUID(), name: "synthetic.csv", at: now, data: Data("value,time".utf8),
      mapping: .init(), worksheet: nil, retainOriginal: false)
  }

  private func archive() -> GalaxySSIHealthRecords.Archive {
    var archive = GalaxySSIHealthRecords.Archive()
    archive.reviewReminderState = .init(enabled: true)
    return archive
  }

  func testPendingIncludesSnoozedAndHandledFilterUsesCurrentVersions() throws {
    var archive = archive()
    archive.tableReviews = (0..<4).map { _ in draft() }
    let jobs = Reminders.jobs(in: archive)
    archive.reviewReminderState?.actions[jobs[0].key] = .init(versions: jobs[0].versions, action: .handled)
    archive.reviewReminderState?.actions[jobs[1].key] = .init(versions: jobs[1].versions, action: .snoozed(now.addingTimeInterval(60)))
    archive.reviewReminderState?.actions[jobs[2].key] = .init(versions: jobs[2].versions, action: .snoozed(now.addingTimeInterval(-1)))
    let pending = Center.entries(in: archive, filter: .pending, now: now)
    XCTAssertEqual(pending.count, 3)
    XCTAssertEqual(pending.first { $0.id == jobs[1].key }?.status, .snoozed(now.addingTimeInterval(60)))
    XCTAssertEqual(pending.first { $0.id == jobs[2].key }?.status, .pending)
    XCTAssertEqual(Center.entries(in: archive, filter: .handled, now: now).map(\.id), [jobs[0].key])
    XCTAssertEqual(Center.entries(in: archive, filter: .all, now: now).count, 4)
    XCTAssertEqual(Reminders.visible(jobs, state: try XCTUnwrap(archive.reviewReminderState), now: now).count, 2)
  }

  func testOldActionDoesNotHideChangedReviewVersion() throws {
    var archive = archive()
    archive.tableReviews = [draft()]
    let job = try XCTUnwrap(Reminders.jobs(in: archive).first)
    archive.reviewReminderState?.actions[job.key] = .init(versions: job.versions, action: .handled)
    archive.tableReviews?[0].version = UUID()
    XCTAssertEqual(Center.entries(in: archive, filter: .pending, now: now).first?.status, .pending)
    XCTAssertTrue(Center.entries(in: archive, filter: .handled, now: now).isEmpty)
  }

  func testSavedAndUndoneTablesAreHistoryNotNotificationJobs() throws {
    var archive = archive()
    let saved = batch()
    var undone = batch()
    undone.undone = 0
    archive.tableBatches = [saved, undone]
    let entries = Center.entries(in: archive, filter: .handled, now: now)
    XCTAssertEqual(entries.count, 2)
    XCTAssertEqual(entries.first { $0.id == "saved-table:" + saved.id.uuidString }?.status, .saved)
    XCTAssertEqual(entries.first { $0.id == "saved-table:" + undone.id.uuidString }?.status, .undone)
    XCTAssertTrue(Center.entries(in: archive, filter: .pending, now: now).isEmpty)
    XCTAssertTrue(Reminders.jobs(in: archive).isEmpty)
    var state = try XCTUnwrap(archive.reviewReminderState)
    state.notificationPreferences = .init(enabled: true, quietStart: 0, quietEnd: 0)
    XCTAssertTrue(GalaxySSIHealthReviewDelivery.plan(jobs: Reminders.jobs(in: archive), state: state, now: now,
      calendar: .current, permitted: true, scheduled: [], delivered: []).pending.isEmpty)
  }

  func testPaginationIsStableForEqualDatesAndClampedToThirty() {
    var archive = archive()
    archive.tableBatches = (0..<70).map { _ in batch() }
    let entries = Center.entries(in: archive, filter: .all, now: now)
    let first = Center.page(entries, after: nil, limit: 100)
    let second = Center.page(entries, after: first.entries.last)
    let third = Center.page(entries, after: second.entries.last)
    XCTAssertEqual(first.entries.count, 30)
    XCTAssertEqual(second.entries.count, 30)
    XCTAssertEqual(third.entries.count, 10)
    XCTAssertTrue(first.hasMore)
    XCTAssertFalse(third.hasMore)
    XCTAssertEqual((first.entries + second.entries + third.entries).map(\.id), entries.map(\.id))
    XCTAssertEqual(Set(entries.map(\.id)).count, 70)
    XCTAssertEqual(Center.page(entries, after: nil, limit: 0).entries.count, 1)
  }

  func testEntrySnapshotRejectsChangedActionVersionAndSource() {
    let job = Reminders.Job(target: UUID(), kind: .table, versions: [UUID()], at: now)
    let entry = Center.Entry(target: .review(job), status: .pending)
    XCTAssertTrue(entry.matches(entry))
    XCTAssertFalse(entry.matches(.init(target: .review(job), status: .handled)))
    let changed = Reminders.Job(target: job.target, kind: job.kind, versions: [UUID()], at: now)
    XCTAssertFalse(entry.matches(.init(target: .review(changed), status: .pending)))
    let source = batch()
    let saved = Center.Entry(target: .table(source), status: .saved)
    XCTAssertTrue(saved.matches(saved))
    var mismatched = source
    mismatched.sourceDigest = "different"
    XCTAssertFalse(saved.matches(.init(target: .table(mismatched), status: .saved)))
    mismatched = source
    mismatched.undone = 0
    XCTAssertFalse(saved.matches(.init(target: .table(mismatched), status: .undone)))
    XCTAssertFalse(saved.matches(entry))
  }

  func testOptOutHidesHistoryWithoutDeletingIt() {
    var archive = archive()
    archive.tableBatches = [batch()]
    archive.reviewReminderState?.enabled = false
    XCTAssertTrue(Center.entries(in: archive, filter: .all, now: now).isEmpty)
    XCTAssertEqual(archive.tableBatches?.count, 1)
    archive.reviewReminderState = nil
    XCTAssertTrue(Center.entries(in: archive, filter: .handled, now: now).isEmpty)
  }

  private func batch() -> GalaxySSIHealthTableImport.Batch {
    .init(id: UUID(), name: "synthetic.csv", at: now, data: Data(), inserted: 0, linked: 1,
      sourceDigest: GalaxySSIHealthTableImport.digest(Data("value,time".utf8)))
  }
}
