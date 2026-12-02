import CoreGraphics
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthRecognitionReminderTests: XCTestCase {
  private typealias Reminders = GalaxySSIHealthReviewReminders
  private let at = Date(timeIntervalSince1970: 1_735_732_800)

  private func job() -> GalaxySSIHealthRecognitionJobs.Job {
    let original = GalaxySSIHealthOriginalStore.Original(id: UUID(), name: "synthetic.png", kind: .image,
      fileExtension: "png", importedAt: at, bytes: 1, sha256: String(repeating: "a", count: 64))
    let line = GalaxySSIHealthRecognitionJobs.line(.init(id: 0, text: "Weight 60 kg",
      bounds: CGRect(x: 0.1, y: 0.2, width: 0.3, height: 0.05), highlight: nil))
    return .init(original: original, addedAt: at, pageCount: 1, phase: .completed,
      pages: [.init(index: 0, fromOCR: true, lines: [line])])
  }

  func testCompletedRecognitionAppearsBeforeAnyDraftWithoutConfirmingMeasurements() throws {
    var archive = GalaxySSIHealthRecords.Archive()
    let recognition = job()
    archive.recognitionJobs = [recognition]
    archive.reviewReminderState = .init(enabled: true)
    let reminder = try XCTUnwrap(Reminders.jobs(in: archive).first)
    XCTAssertEqual(reminder.target, recognition.original.id)
    XCTAssertEqual(reminder.recognition, recognition.id)
    XCTAssertEqual(reminder.versions, [recognition.version])
    XCTAssertEqual(reminder.at, recognition.addedAt)
    XCTAssertEqual(GalaxySSIHealthReviewCenter.entries(in: archive, filter: .pending, now: at).count, 1)
    XCTAssertTrue(archive.current.isEmpty)
    XCTAssertNil(archive.reportReview)
  }

  func testNonReviewablePhasesEmptyOutputsAndRemovedSourcesAreExcluded() {
    var archive = GalaxySSIHealthRecords.Archive()
    var recognition = job()
    for phase in [GalaxySSIHealthRecognitionJobs.Phase.queued, .running, .interrupted, .cancelled, .failed] {
      recognition.phase = phase
      archive.recognitionJobs = [recognition]
      XCTAssertTrue(Reminders.jobs(in: archive).isEmpty)
    }
    recognition.phase = .completed
    recognition.pages = []
    archive.recognitionJobs = [recognition]
    XCTAssertTrue(Reminders.jobs(in: archive).isEmpty)
    recognition = job()
    archive.recognitionJobs = [recognition]
    archive.originalIndex = .init()
    archive.originalIndex?.removals.pending = [recognition.original.id]
    XCTAssertTrue(Reminders.jobs(in: archive).isEmpty)
    archive.originalIndex?.removals.pending = []
    recognition.reportImportOutcome = .init(releaseOriginal: true)
    archive.recognitionJobs = [recognition]
    XCTAssertTrue(Reminders.jobs(in: archive).isEmpty)
  }

  func testStagingDoesNotDuplicateOrReplayHandledRecognition() throws {
    var archive = GalaxySSIHealthRecords.Archive()
    let recognition = job()
    archive.recognitionJobs = [recognition]
    let before = try XCTUnwrap(Reminders.jobs(in: archive).first)
    var state = Reminders.State(enabled: true)
    state.actions[before.key] = .init(versions: before.versions, action: .handled)
    let source = GalaxySSIHealthReportReview.Source(original: recognition.original.id,
      sha256: recognition.original.sha256, page: 0, region: 0, fromOCR: true)
    archive.reportReview = [.init(version: UUID(), source: source, excerpt: "Synthetic weight",
      reading: .init(metric: .weight, measuredAt: at, value: 60, reportSource: source), stagedAt: at.addingTimeInterval(60))]
    let after = Reminders.jobs(in: archive)
    XCTAssertEqual(after.count, 1)
    XCTAssertEqual(after.first?.key, before.key)
    XCTAssertEqual(after.first?.versions, before.versions)
    XCTAssertEqual(after.first?.at, before.at)
    XCTAssertEqual(after.first?.recognition, before.recognition)
    XCTAssertTrue(Reminders.visible(after, state: state, now: at).isEmpty)
    archive.reportReview = []
    XCTAssertEqual(Reminders.jobs(in: archive), [before])
  }

  func testSnoozedRecognitionReappearsOnlyWhenDueOrVersionChanges() throws {
    var archive = GalaxySSIHealthRecords.Archive()
    let recognition = job()
    archive.recognitionJobs = [recognition]
    let reminder = try XCTUnwrap(Reminders.jobs(in: archive).first)
    var state = Reminders.State(enabled: true)
    state.actions[reminder.key] = .init(versions: reminder.versions, action: .snoozed(at.addingTimeInterval(60)))
    XCTAssertTrue(Reminders.visible([reminder], state: state, now: at).isEmpty)
    XCTAssertEqual(Reminders.visible([reminder], state: state, now: at.addingTimeInterval(60)), [reminder])
    archive.recognitionJobs?[0].version = UUID()
    XCTAssertEqual(Reminders.visible(Reminders.jobs(in: archive), state: state, now: at).count, 1)
  }

  func testStagedNotificationProofIsSeparateFromStableRecognitionDisposition() throws {
    var archive = GalaxySSIHealthRecords.Archive()
    let recognition = job()
    archive.recognitionJobs = [recognition]
    let raw = try XCTUnwrap(Reminders.jobs(in: archive).first)
    XCTAssertNil(GalaxySSIHealthReviewDelivery.reportOriginal(for: raw, in: [recognition.original], reviews: []))
    let source = GalaxySSIHealthReportReview.Source(original: recognition.original.id,
      sha256: recognition.original.sha256, page: 0, region: 0, fromOCR: true)
    let item = GalaxySSIHealthReportReview.Item(version: UUID(), source: source, excerpt: "Synthetic weight",
      reading: .init(metric: .weight, measuredAt: at, value: 60, reportSource: source))
    archive.reportReview = [item]
    let staged = try XCTUnwrap(Reminders.jobs(in: archive).first)
    XCTAssertEqual(staged.versions, raw.versions)
    XCTAssertEqual(staged.reportVersions, [item.version])
    XCTAssertEqual(GalaxySSIHealthReviewDelivery.reportOriginal(for: staged, in: [recognition.original],
      reviews: [item]), recognition.original)
    let changed = GalaxySSIHealthReportReview.Item(version: UUID(), source: item.source,
      excerpt: item.excerpt, reading: item.reading)
    XCTAssertNil(GalaxySSIHealthReviewDelivery.reportOriginal(for: staged, in: [recognition.original], reviews: [changed]))
    XCTAssertNil(GalaxySSIHealthReviewDelivery.reportOriginal(for: staged, in: [], reviews: [item]))
  }

  func testMultipleRecognitionsOfOneOriginalRemainOneStableReview() throws {
    var archive = GalaxySSIHealthRecords.Archive()
    let first = job()
    var second = first
    second.id = UUID()
    second.version = UUID()
    archive.recognitionJobs = [first, second]
    let expected = try XCTUnwrap(Reminders.jobs(in: archive).first)
    XCTAssertEqual(Reminders.jobs(in: archive).count, 1)
    XCTAssertEqual(expected.versions, [first.version, second.version].sorted { $0.uuidString < $1.uuidString })
    archive.recognitionJobs = [second, first]
    XCTAssertEqual(Reminders.jobs(in: archive), [expected])
    let other = job()
    archive.recognitionJobs?.append(other)
    XCTAssertEqual(Reminders.jobs(in: archive).count, 2)
  }
}
