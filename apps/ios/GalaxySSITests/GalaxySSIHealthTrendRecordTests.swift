import Foundation
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthTrendRecordTests: XCTestCase {
  private typealias Audit = GalaxySSIHealthTrendRecord
  private let dataset = URL(fileURLWithPath: "/synthetic/trend-records")

  private func fixture() throws -> (GalaxySSIHealthRecords.Archive, Audit.Request) {
    let now = Date(timeIntervalSince1970: 1_800_000_000)
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    var old = GalaxySSIHealthReading(metric: .weight, measuredAt: now, value: 65,
      conditions: "after waking", notes: "Earlier synthetic note")
    old.revision = 1
    var selected = old
    selected.revision = 2; selected.value = 66; selected.notes = "Pinned synthetic note"
    var other = GalaxySSIHealthReading(metric: .weight, measuredAt: now, value: 80)
    other.revision = 1
    var archive = GalaxySSIHealthRecords.Archive()
    archive.derivesOverview = true
    archive.revisions = [old, selected, other]
    let spec = GalaxySSIHealthTrendAnalysis.Spec(metric: .weight, component: .value, unit: selected.unit,
      source: .all, device: nil, origin: .all, aggregation: .mean, through: now, days: 7, calendar: calendar)
    let point = try XCTUnwrap(spec.chart(archive.current).points.last)
    let request = Audit.Request(owner: "fixture", dataset: dataset, spec: spec,
      versions: spec.versions(archive.current), point: point, record: selected)
    return (archive, request)
  }

  func testPinnedFieldsAndHistoryStayWithinOneContributingRecord() throws {
    let (archive, request) = try fixture()
    let snapshot = try Audit.resolve(request, in: archive, owner: "fixture", dataset: dataset)
    XCTAssertEqual(snapshot.pinned.reading, request.record)
    XCTAssertEqual(snapshot.pinned.reading.notes, "Pinned synthetic note")
    XCTAssertEqual(snapshot.current?.reading, request.record)
    XCTAssertEqual(snapshot.history.map { $0.reading.revision }, [2, 1])
    XCTAssertTrue(snapshot.history.allSatisfy { $0.reading.id == request.record.id })
    XCTAssertEqual(snapshot.history.last?.reading.notes, "Earlier synthetic note")
  }

  func testWrongOwnerDatasetAndRevokedSummaryCannotResolve() throws {
    var (archive, request) = try fixture()
    XCTAssertThrowsError(try Audit.resolve(request, in: archive, owner: "other", dataset: dataset))
    XCTAssertThrowsError(try Audit.resolve(request, in: archive, owner: "fixture", dataset: nil))
    archive.derivesOverview = false
    XCTAssertThrowsError(try Audit.resolve(request, in: archive, owner: "fixture", dataset: dataset))
  }

  func testEditedAndDeletedContributorsCannotSilentlyReplacePinnedRevision() throws {
    var (archive, request) = try fixture()
    var revised = request.record
    revised.revision += 1; revised.value = 99
    archive.revisions.append(revised)
    XCTAssertThrowsError(try Audit.resolve(request, in: archive, owner: "fixture", dataset: dataset))
    revised.revision += 1; revised.deleted = true
    archive.revisions.append(revised)
    XCTAssertThrowsError(try Audit.resolve(request, in: archive, owner: "fixture", dataset: dataset))
  }

  func testNonContributorAndChangedPointDayAreRejected() throws {
    let (archive, request) = try fixture()
    var outsider = request.record
    outsider.id = UUID()
    let forged = Audit.Request(owner: request.owner, dataset: dataset, spec: request.spec,
      versions: request.versions, point: request.point, record: outsider)
    XCTAssertThrowsError(try Audit.resolve(forged, in: archive, owner: "fixture", dataset: dataset))
    let point = GalaxySSIHealthTrend.Point(id: request.point.id, day: request.point.day.addingTimeInterval(-86_400),
      readings: request.point.readings, mean: request.point.mean)
    let changed = Audit.Request(owner: request.owner, dataset: dataset, spec: request.spec,
      versions: request.versions, point: point, record: request.record)
    XCTAssertThrowsError(try Audit.resolve(changed, in: archive, owner: "fixture", dataset: dataset))
  }

  func testHistoricalSecondaryEvidenceIsNotPromotedToThePinnedRevision() throws {
    var (archive, request) = try fixture()
    let current = GalaxySSIHealthReportReview.Source(original: UUID(), sha256: String(repeating: "a", count: 64),
      page: 0, region: 1, fromOCR: true)
    let historical = GalaxySSIHealthReportReview.Source(original: UUID(), sha256: String(repeating: "b", count: 64),
      page: 2, region: 3, fromOCR: true)
    archive.reportEvidence = [
      .init(target: .init(record: request.record.id, revision: 2), source: current, excerpt: "Pinned source text"),
      .init(target: .init(record: request.record.id, revision: 1), source: historical, excerpt: "Historical source text")
    ]
    let snapshot = try Audit.resolve(request, in: archive, owner: "fixture", dataset: dataset)
    XCTAssertEqual(snapshot.pinned.reports.map(\.source), [current])
    XCTAssertEqual(snapshot.pinned.reports.first?.excerpt, "Pinned source text")
    XCTAssertEqual(snapshot.history.last?.reports.map(\.source), [historical])
  }

  func testTableEvidenceRequiresTheExactRecordAndRevision() throws {
    var (archive, request) = try fixture()
    let source = GalaxySSIHealthTableImport.Source(batch: UUID(), row: 7, sha256: String(repeating: "c", count: 64))
    archive.tableEvidence = [
      .init(target: .init(record: request.record.id, revision: 2), source: source),
      .init(target: .init(record: UUID(), revision: 2), source: source),
      .init(target: .init(record: request.record.id, revision: 1), source: source)
    ]
    let snapshot = try Audit.resolve(request, in: archive, owner: "fixture", dataset: dataset)
    XCTAssertEqual(snapshot.pinned.tables, [source])
    XCTAssertEqual(snapshot.history.last?.tables, [source])
  }
}
