import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthImageReviewNotificationTests: XCTestCase {
  private typealias Delivery = GalaxySSIHealthReviewDelivery
  private typealias Job = GalaxySSIHealthReviewReminders.Job
  private typealias Original = GalaxySSIHealthOriginalStore.Original
  private typealias Review = GalaxySSIHealthReportReview.Item

  private func fixture(_ kind: GalaxySSIHealthOriginalStore.Kind = .image) -> (Original, Review, Job) {
    let at = Date(timeIntervalSince1970: 1_735_732_800)
    let original = Original(id: UUID(), name: "fixture", kind: kind, fileExtension: kind == .pdf ? "pdf" : "png",
      importedAt: at, bytes: 4, sha256: String(repeating: "a", count: 64))
    let review = Review(version: UUID(), source: .init(original: original.id, sha256: original.sha256,
      page: 0, region: 0, fromOCR: true), excerpt: "synthetic", reading: .init(metric: .weight, measuredAt: at, value: 60))
    let job = Job(target: original.id, kind: .report, versions: [review.version], at: at)
    return (original, review, job)
  }

  func testImageAndPDFResolveThroughSameReportGate() {
    for kind in [GalaxySSIHealthOriginalStore.Kind.image, .pdf] {
      let (original, review, job) = fixture(kind)
      XCTAssertEqual(Delivery.reportOriginal(for: job, in: [original], reviews: [review]), original)
    }
    let (structured, review, job) = fixture(.structured)
    XCTAssertNil(Delivery.reportOriginal(for: job, in: [structured], reviews: [review]))
  }

  func testEqualContentCannotSubstituteAnotherOriginal() {
    let (original, review, job) = fixture()
    let copy = Original(id: UUID(), name: original.name, kind: original.kind, fileExtension: original.fileExtension,
      importedAt: original.importedAt, bytes: original.bytes, sha256: original.sha256)
    XCTAssertNil(Delivery.reportOriginal(for: job, in: [copy], reviews: [review]))
    let foreignReview = Review(version: review.version, source: .init(original: copy.id, sha256: copy.sha256,
      page: 0, region: 0, fromOCR: true), excerpt: review.excerpt, reading: review.reading)
    XCTAssertNil(Delivery.reportOriginal(for: job, in: [original], reviews: [foreignReview]))
  }

  func testMissingOrChangedDigestAndVersionCannotRoute() {
    let (original, review, job) = fixture()
    XCTAssertNil(Delivery.reportOriginal(for: job, in: [], reviews: [review]))
    XCTAssertNil(Delivery.reportOriginal(for: job, in: [original], reviews: []))
    var wrongSource = review.source
    wrongSource = .init(original: original.id, sha256: String(repeating: "b", count: 64),
      page: 0, region: 0, fromOCR: true)
    let changed = Review(version: review.version, source: wrongSource, excerpt: review.excerpt, reading: review.reading)
    XCTAssertNil(Delivery.reportOriginal(for: job, in: [original], reviews: [changed]))
    let stale = Job(target: job.target, kind: .report, versions: [UUID()], at: job.at)
    XCTAssertNil(Delivery.reportOriginal(for: stale, in: [original], reviews: [review]))
    let table = Job(target: job.target, kind: .table, versions: job.versions, at: job.at)
    XCTAssertNil(Delivery.reportOriginal(for: table, in: [original], reviews: [review]))
  }

  func testImageJobUsesExistingPrivateTicketAndDoesNotReplay() throws {
    let (original, review, job) = fixture()
    XCTAssertNotNil(Delivery.reportOriginal(for: job, in: [original], reviews: [review]))
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    var state = GalaxySSIHealthReviewReminders.State()
    state.enabled = true
    state.notificationPreferences = .init(enabled: true, quietStart: 0, quietEnd: 0)
    let plan = Delivery.plan(jobs: [job], state: state, now: job.at, calendar: calendar,
      permitted: true, scheduled: [], delivered: [])
    let ticket = try XCTUnwrap(plan.pending.first)
    let request = Delivery.request(ticket, title: "GalaxySSI reminder", body: "Open GalaxySSI to review.", now: job.at)
    XCTAssertFalse(request.identifier.contains(original.id.uuidString))
    XCTAssertTrue(request.content.userInfo.isEmpty)
    XCTAssertTrue(request.content.attachments.isEmpty)
    state.deliveries = plan.tickets
    let later = ticket.due.addingTimeInterval(1)
    let delivered = Delivery.plan(jobs: [job], state: state, now: later, calendar: calendar,
      permitted: true, scheduled: [], delivered: [ticket.token])
    XCTAssertTrue(delivered.pending.isEmpty)
    XCTAssertEqual(delivered.keepDelivered, [ticket.token])
    XCTAssertEqual(Delivery.target(for: ticket.token, jobs: [job], state: state, now: later), job)
    state.actions[job.key] = .init(versions: job.versions, action: .handled)
    XCTAssertNil(Delivery.target(for: ticket.token, jobs: [job], state: state, now: later))
  }
}
