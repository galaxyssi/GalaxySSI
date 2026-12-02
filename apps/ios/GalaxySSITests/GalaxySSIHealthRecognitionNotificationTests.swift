import CoreGraphics
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthRecognitionNotificationTests: XCTestCase {
  private typealias Delivery = GalaxySSIHealthReviewDelivery
  private typealias Reminder = GalaxySSIHealthReviewReminders.Job
  private typealias Recognition = GalaxySSIHealthRecognitionJobs.Job
  private let at = Date(timeIntervalSince1970: 1_735_732_800)

  private func fixture() -> (Recognition, Reminder, GalaxySSIHealthRecords.Archive) {
    let original = GalaxySSIHealthOriginalStore.Original(id: UUID(), name: "synthetic-private.pdf", kind: .pdf,
      fileExtension: "pdf", importedAt: at, bytes: 4, sha256: String(repeating: "a", count: 64))
    let line = GalaxySSIHealthRecognitionJobs.line(.init(id: 0, text: "Weight 60 kg",
      bounds: CGRect(x: 0.1, y: 0.2, width: 0.3, height: 0.05), highlight: nil))
    let raw = Recognition(original: original, addedAt: at, pageCount: 1, phase: .completed,
      pages: [.init(index: 0, fromOCR: true, lines: [line])])
    let reminder = Reminder(target: original.id, kind: .report, versions: [raw.version], at: at)
    var archive = GalaxySSIHealthRecords.Archive()
    archive.recognitionJobs = [raw]
    return (raw, reminder, archive)
  }

  func testOCRAndVisionRecognitionNeedNoStagedReview() {
    let (raw, reminder, archive) = fixture()
    XCTAssertNil(archive.reportReview)
    XCTAssertEqual(Delivery.recognition(for: reminder, in: archive, originals: [raw.original]), raw)
    var model = raw
    model.pages = []
    model.reportVision = .init(rows: [.init(metric: .weight, values: ["value": "60"], unit: "kg",
      reference: "", source: "Synthetic weight")], collected: "", partial: false)
    var changed = archive
    changed.recognitionJobs = [model]
    XCTAssertEqual(Delivery.recognition(for: reminder, in: changed, originals: [model.original]), model)
  }

  func testAnotherTargetVersionOrTableCannotBorrowRecognition() {
    let (raw, reminder, archive) = fixture()
    let foreign = Reminder(target: UUID(), kind: .report, versions: reminder.versions, at: at)
    let stale = Reminder(target: reminder.target, kind: .report, versions: [UUID()], at: at)
    let table = Reminder(target: reminder.target, kind: .table, versions: reminder.versions, at: at)
    for job in [foreign, stale, table] {
      XCTAssertNil(Delivery.recognition(for: job, in: archive, originals: [raw.original]))
    }
    XCTAssertNil(Delivery.recognition(for: reminder, in: .init(), originals: [raw.original]))
  }

  func testOriginalMetadataAndDigestMustMatchExactly() {
    let (raw, reminder, archive) = fixture()
    let source = raw.original
    let digest = GalaxySSIHealthOriginalStore.Original(id: source.id, name: source.name, kind: source.kind,
      fileExtension: source.fileExtension, importedAt: source.importedAt, bytes: source.bytes,
      sha256: String(repeating: "b", count: 64))
    let foreign = GalaxySSIHealthOriginalStore.Original(id: UUID(), name: source.name, kind: source.kind,
      fileExtension: source.fileExtension, importedAt: source.importedAt, bytes: source.bytes, sha256: source.sha256)
    for originals in [[], [digest], [foreign]] {
      XCTAssertNil(Delivery.recognition(for: reminder, in: archive, originals: originals))
    }
  }

  func testIncompleteEmptyRemovedAndReleasedJobsCannotAdmit() {
    let (raw, reminder, snapshot) = fixture()
    var archive = snapshot
    for phase in [GalaxySSIHealthRecognitionJobs.Phase.queued, .running, .failed, .interrupted, .cancelled] {
      var changed = raw
      changed.phase = phase
      archive.recognitionJobs = [changed]
      XCTAssertNil(Delivery.recognition(for: reminder, in: archive, originals: [raw.original]))
    }
    var empty = raw
    empty.pages = []
    archive.recognitionJobs = [empty]
    XCTAssertNil(Delivery.recognition(for: reminder, in: archive, originals: [raw.original]))
    archive = snapshot
    archive.originalIndex = .init()
    archive.originalIndex?.removals.pending = [raw.original.id]
    XCTAssertNil(Delivery.recognition(for: reminder, in: archive, originals: [raw.original]))
    archive.originalIndex?.removals.pending = []
    archive.originalIndex?.removals.metadata = [raw.original]
    XCTAssertNil(Delivery.recognition(for: reminder, in: archive, originals: [raw.original]))
    var released = raw
    released.reportImportOutcome = .init(releaseOriginal: true)
    archive = snapshot
    archive.recognitionJobs = [released]
    XCTAssertNil(Delivery.recognition(for: reminder, in: archive, originals: [raw.original]))
  }

  func testMultipleMatchingRecognitionsChooseStableNewestIdentity() throws {
    let (first, _, initial) = fixture()
    var second = first
    second.id = UUID()
    second.version = UUID()
    var archive = initial
    archive.recognitionJobs = [first, second]
    let reminder = Reminder(target: first.original.id, kind: .report, versions: [first.version, second.version], at: at)
    let expected = [first, second].max { $0.id.uuidString < $1.id.uuidString }
    XCTAssertEqual(Delivery.recognition(for: reminder, in: archive, originals: [first.original]), expected)
    archive.recognitionJobs = [second, first]
    XCTAssertEqual(Delivery.recognition(for: reminder, in: archive, originals: [first.original]), expected)
  }

  func testRecognitionUsesGenericPrivateNoticeAndExistingNoReplayPolicy() throws {
    let (raw, job, _) = fixture()
    var state = GalaxySSIHealthReviewReminders.State(enabled: true)
    state.notificationPreferences = .init(enabled: true, quietStart: 0, quietEnd: 0)
    let plan = Delivery.plan(jobs: [job], state: state, now: at, calendar: .current,
      permitted: true, scheduled: [], delivered: [])
    let ticket = try XCTUnwrap(plan.pending.first)
    let request = Delivery.request(ticket, title: "GalaxySSI reminder", body: "Open GalaxySSI to review.", now: at)
    XCTAssertFalse(request.identifier.contains(raw.id.uuidString))
    XCTAssertFalse(request.identifier.contains(raw.original.id.uuidString))
    XCTAssertFalse(request.content.body.contains(raw.original.name))
    XCTAssertTrue(request.content.userInfo.isEmpty)
    XCTAssertTrue(request.content.attachments.isEmpty)
    state.deliveries = plan.tickets
    let after = ticket.due.addingTimeInterval(1)
    XCTAssertTrue(Delivery.plan(jobs: [job], state: state, now: after, calendar: .current,
      permitted: true, scheduled: [], delivered: [ticket.token]).pending.isEmpty)
    XCTAssertEqual(Delivery.target(for: ticket.token, jobs: [job], state: state, now: after), job)
    state.actions[job.key] = .init(versions: job.versions, action: .handled)
    XCTAssertNil(Delivery.target(for: ticket.token, jobs: [job], state: state, now: after))
  }

  func testOptInPauseSnoozeAndVersionStillGateRecognitionTickets() throws {
    let (_, job, _) = fixture()
    var state = GalaxySSIHealthReviewReminders.State()
    XCTAssertTrue(Delivery.plan(jobs: [job], state: state, now: at, calendar: .current,
      permitted: true, scheduled: [], delivered: []).pending.isEmpty)
    state.enabled = true
    state.notificationPreferences = .init(enabled: true, quietStart: 0, quietEnd: 0)
    XCTAssertTrue(Delivery.plan(jobs: [job], state: state, now: at, calendar: .current,
      permitted: false, scheduled: [], delivered: []).pending.isEmpty)
    let due = at.addingTimeInterval(3_600)
    state.actions[job.key] = .init(versions: job.versions, action: .snoozed(due))
    let plan = Delivery.plan(jobs: [job], state: state, now: at, calendar: .current,
      permitted: true, scheduled: [], delivered: [])
    let ticket = try XCTUnwrap(plan.pending.first)
    XCTAssertGreaterThanOrEqual(ticket.due, due)
    state.deliveries = plan.tickets
    XCTAssertNil(Delivery.target(for: ticket.token, jobs: [job], state: state, now: at))
    let changed = Reminder(target: job.target, kind: .report, versions: [UUID()], at: at)
    XCTAssertNil(Delivery.target(for: ticket.token, jobs: [changed], state: state, now: ticket.due))
    state.notificationPreferences?.pausedUntil = ticket.due.addingTimeInterval(10)
    XCTAssertNil(Delivery.target(for: ticket.token, jobs: [job], state: state, now: ticket.due))
  }
}
