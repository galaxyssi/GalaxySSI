import UIKit
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthOCRBatchTests: XCTestCase {
  private typealias Batch = GalaxySSIHealthOCRBatch
  private typealias Review = GalaxySSIHealthReportReview
  private let at = Date(timeIntervalSince1970: 1_735_732_800)

  func testCandidatesReuseLabParserAndDoNotInventTimeOrUnits() throws {
    let job = fixture(["Weight 60", "BP 120/80 mmHg", "Glucose 5.2 mmol/L"])
    let rows = Batch.candidates(job: job)
    XCTAssertEqual(rows.count, 3)
    XCTAssertEqual(rows.first { $0.prefill.metric == .weight }?.prefill.unit, "")
    XCTAssertEqual(rows.first { $0.prefill.metric == .bloodPressure }?.prefill.values["diastolic"], "80")
    XCTAssertEqual(rows.first { $0.prefill.metric == .glucose }?.prefill.unit, "mmol/L")
    var archive = GalaxySSIHealthRecords.Archive()
    archive.recognitionJobs = [job]
    XCTAssertTrue(Batch.rows(job: job, archive: archive).allSatisfy { !$0.selectable })
    XCTAssertTrue(archive.current.isEmpty)
    XCTAssertEqual(Batch.candidates(job: job).map(\.id), rows.map(\.id))
    var other = job
    other.id = UUID()
    XCTAssertNotEqual(Batch.candidates(job: other).map(\.id), rows.map(\.id))
  }

  func testReferenceRangesAndAmbiguousQuantitiesAreNotMeasurements() {
    XCTAssertTrue(Batch.candidates(job: fixture(["Weight 60-70 kg", "Weight 1e3 kg", "Reference BP 120/80 mmHg"])).isEmpty)
    let combined = Batch.candidates(job: fixture(["SYS 120 mmHg", "DIA 80 mmHg", "PUL 70 bpm"]))
    XCTAssertEqual(combined.count, 1)
    XCTAssertEqual(combined.first?.prefill.values["pulse"], "70")
    XCTAssertTrue(Batch.candidates(job: fixture(["SYS 120", "SYS 130", "DIA 80"])).isEmpty)
  }

  func testDeviceLabelsOnlyAlignWithUniqueNearbyNumbers() throws {
    var job = fixture(["SYS", "120", "DIA", "80"])
    job.captureSource = .init(batchID: UUID(), mode: .device, order: 2, cropRevision: nil)
    let first = CGRect(x: 0.1, y: 0.1, width: 0.2, height: 0.05)
    let second = CGRect(x: 0.1, y: 0.6, width: 0.2, height: 0.05)
    let texts = ["SYS", "120", "DIA", "80"]
    job.pages = [.init(index: 0, fromOCR: true, lines: texts.enumerated().map { i, text in
      GalaxySSIHealthRecognitionJobs.line(.init(id: i, text: text, bounds: i < 2 ? first : second, highlight: nil))
    })]
    let candidate = try XCTUnwrap(Batch.candidates(job: job).first)
    XCTAssertEqual(candidate.prefill.values["value"], "120")
    XCTAssertEqual(candidate.prefill.values["diastolic"], "80")
    XCTAssertEqual(candidate.prefill.unit, "")
    XCTAssertEqual(candidate.source.captureSource?.order, 2)
    XCTAssertNotNil(candidate.bounds)
  }

  func testPagingAndSelectionBoundsApplyAcrossCandidatePages() throws {
    let job = fixture((0..<101).map { "Weight \(60 + $0) kg" })
    var archive = GalaxySSIHealthRecords.Archive()
    archive.recognitionJobs = [job]
    archive.reportReview = Batch.candidates(job: job).map(reviewed)
    let rows = Batch.rows(job: job, archive: archive)
    XCTAssertEqual(Batch.page(rows, offset: 0).rows.count, 20)
    XCTAssertEqual(Batch.page(rows, offset: 100).rows.count, 1)
    XCTAssertEqual(Batch.page(rows, offset: 999).offset, 100)
    let selected = Set(try XCTUnwrap(archive.reportReview).prefix(100).map(\.version))
    XCTAssertNoThrow(try Batch.validate(selected, expected: job, archive: archive))
    XCTAssertThrowsError(try Batch.validate(Set(try XCTUnwrap(archive.reportReview).map(\.version)), expected: job, archive: archive))
  }

  func testSelectionRejectsChangedJobsDraftsAndSavedSources() throws {
    let job = fixture(["Weight 60 kg"])
    let candidate = try XCTUnwrap(Batch.candidates(job: job).first)
    let item = reviewed(candidate)
    for (date, allowed) in [(Date(timeIntervalSince1970: 0), false),
                            (Date().addingTimeInterval(30), true), (Date().addingTimeInterval(3_600), false)] {
      var reading = item.reading
      reading.measuredAt = date
      let changed = Review.Item(version: UUID(), source: item.source, excerpt: item.excerpt, reading: reading)
      XCTAssertEqual(Batch.Row(candidate: candidate, reviewed: changed, saved: false).selectable, allowed)
    }
    var archive = GalaxySSIHealthRecords.Archive()
    archive.recognitionJobs = [job]; archive.reportReview = [item]
    archive.ocrBatchSelections = [job.id: .init(jobVersion: job.version, versions: [item.version])]
    var rows = Batch.rows(job: job, archive: archive)
    XCTAssertEqual(Batch.restoredSelection(job: job, archive: archive, rows: rows), [item.version])
    archive.reportReview = [reviewed(candidate)]
    rows = Batch.rows(job: job, archive: archive)
    XCTAssertTrue(Batch.restoredSelection(job: job, archive: archive, rows: rows).isEmpty)
    var changed = job
    changed.version = UUID()
    XCTAssertThrowsError(try Batch.validate([item.version], expected: changed, archive: archive))
    var saved = item.reading
    saved.revision = 1
    archive.revisions = [saved]
    XCTAssertTrue(Batch.rows(job: job, archive: archive).allSatisfy { $0.saved && !$0.selectable })
  }

  func testStaleOrDuplicateBatchDoesNotPartiallySaveAndSelectionIsEncrypted() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = OCRBatchSecrets(), file = root.appendingPathComponent("records")
    let records = GalaxySSIHealthRecords(owner: "synthetic", secrets: secrets, isolatedFile: file)
    let originals = GalaxySSIHealthOriginalStore(owner: "synthetic", secrets: secrets,
      fixtureDirectory: root.appendingPathComponent("originals"), restoreRecordsFile: file)
    let bytes = UIGraphicsImageRenderer(size: CGSize(width: 16, height: 16)).pngData { context in
      UIColor.white.setFill(); context.fill(CGRect(x: 0, y: 0, width: 16, height: 16))
    }
    try originals.store(bytes, name: "synthetic.png")
    let original = try XCTUnwrap(originals.list().originals.first)
    let queued = try records.enqueueRecognition(original: original, pageCount: 1)
    let run = try records.beginRecognitionJob(id: queued.id, expected: queued.version)
    let page = try XCTUnwrap(fixture(["Weight 60 kg", "Weight 61 kg"]).pages.first)
    try records.commitRecognitionPage(id: queued.id, run: run, page: page)
    let job = try XCTUnwrap(records.load().recognitionJobs?.first)
    var items = Batch.candidates(job: job).map(reviewed)
    for item in items { try records.stageReportItem(item, replacing: nil) }
    let oldSelection = Set(items.map(\.version))
    let fields = Batch.Fields(metric: .weight, unit: "", value: "unfinished-synthetic-value",
      lower: "", pulse: "", reference: "", date: nil, dateConfirmed: false, ownership: false)
    let partial = try records.saveOCRPartialDraft(job: job, source: items[0].source, fields: fields,
      replacing: nil, reviewed: items[0].version)
    XCTAssertEqual(try records.load().ocrPartialDrafts?.first?.fields, fields)
    XCTAssertNil(try records.load().reportReview?.first { $0.source == items[0].source })
    XCTAssertThrowsError(try records.confirmOCRBatch(job: job, versions: oldSelection, originals: originals))
    XCTAssertThrowsError(try records.saveOCRPartialDraft(job: job, source: items[0].source, fields: fields,
      replacing: nil, reviewed: nil))
    XCTAssertEqual(try records.load().ocrPartialDrafts?.first?.version, partial)
    XCTAssertNil(try Data(contentsOf: file).range(of: Data(fields.value.utf8)))
    let updated = Review.Item(version: UUID(), source: items[0].source, excerpt: items[0].excerpt, reading: items[0].reading)
    try records.stageReportItem(updated, replacing: nil)
    items[0] = updated
    XCTAssertEqual(try records.load().ocrPartialDrafts?.count, 0)
    let selected = Set(items.map(\.version))
    try records.saveOCRBatchSelection(job: job, versions: selected)
    XCTAssertEqual(try records.load().ocrBatchSelections?[job.id]?.versions, selected)
    XCTAssertNil(try Data(contentsOf: file).range(of: Data(items[0].version.uuidString.utf8)))
    try records.write(.init(metric: .weight, measuredAt: at, value: 61))
    let before = try records.load()
    XCTAssertThrowsError(try records.confirmOCRBatch(job: job, versions: selected, originals: originals))
    XCTAssertEqual(try records.load().revisions, before.revisions)
    XCTAssertEqual(try records.load().reportReview, before.reportReview)
    var stale = job
    stale.version = UUID()
    XCTAssertThrowsError(try records.confirmOCRBatch(job: stale, versions: selected, originals: originals))
    let first = try XCTUnwrap(items.first { $0.reading.value == 60 })
    try records.confirmOCRBatch(job: job, versions: [first.version], originals: originals)
    XCTAssertEqual(try records.load().current.count, 2)
    let remaining = try XCTUnwrap(items.first { $0.reading.value == 61 })
    _ = try records.saveOCRPartialDraft(job: job, source: remaining.source, fields: fields,
      replacing: nil, reviewed: remaining.version)
    try records.removeRecognitionJob(id: job.id, expected: job.version)
    XCTAssertEqual(try records.load().ocrPartialDrafts?.count, 0)
  }

  private func reviewed(_ candidate: Batch.Candidate) -> Review.Item {
    .init(version: UUID(), source: candidate.source, excerpt: candidate.excerpt,
      reading: .init(metric: candidate.prefill.metric, measuredAt: at,
        value: Decimal(string: candidate.prefill.values["value"] ?? ""),
        diastolic: candidate.prefill.values["diastolic"].flatMap { Decimal(string: $0) },
        unitOverride: candidate.prefill.unit, reportSource: candidate.source))
  }
  private func fixture(_ texts: [String]) -> GalaxySSIHealthRecognitionJobs.Job {
    let original = GalaxySSIHealthOriginalStore.Original(id: UUID(), name: "synthetic.png", kind: .image,
      fileExtension: "png", importedAt: at, bytes: 1, sha256: String(repeating: "a", count: 64))
    let lines = texts.enumerated().map { i, text in
      GalaxySSIHealthRecognitionJobs.line(.init(id: i, text: text,
        bounds: CGRect(x: 0.1, y: 0.2, width: 0.3, height: 0.05), highlight: nil))
    }
    return .init(original: original, addedAt: at, pageCount: 1, phase: .completed,
      pages: [.init(index: 0, fromOCR: true, lines: lines)])
  }
}

private final class OCRBatchSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func string(account: String) -> String? { values[account] }
  func setString(_ value: String, account: String) throws { values[account] = value }
  func delete(account: String) { values.removeValue(forKey: account) }
}
