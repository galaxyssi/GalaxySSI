import Foundation
import UIKit
import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthImageEvidenceTests: XCTestCase {
  private struct Fixture {
    let root: URL
    let records: GalaxySSIHealthRecords
    let store: GalaxySSIHealthOriginalStore
    let original: GalaxySSIHealthOriginalStore.Original
    let bytes: Data
    let date: Date
  }

  private func fixture(pdf: Bool = false) throws -> Fixture {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let secrets = ImageEvidenceSecrets()
    let file = root.appendingPathComponent("records")
    let records = GalaxySSIHealthRecords(owner: "fixture", secrets: secrets, isolatedFile: file)
    let store = GalaxySSIHealthOriginalStore(owner: "fixture", secrets: secrets,
      fixtureDirectory: root, restoreRecordsFile: file)
    let bytes: Data
    if pdf {
      bytes = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 10, height: 10)).pdfData { $0.beginPage() }
    } else {
      let image = UIGraphicsImageRenderer(size: CGSize(width: 10, height: 10)).image { context in
        UIColor.white.setFill(); context.fill(CGRect(x: 0, y: 0, width: 10, height: 10))
      }
      bytes = try XCTUnwrap(image.pngData())
    }
    try store.store(bytes, name: pdf ? "fixture.pdf" : "fixture.png")
    let original = try XCTUnwrap(store.list().originals.first)
    let date = Date()
    try records.write(.init(metric: .weight, measuredAt: date, value: 65))
    return Fixture(root: root, records: records, store: store, original: original, bytes: bytes, date: date)
  }

  private func stage(_ f: Fixture, region: Int, page: Int = 0) throws
    -> (GalaxySSIHealthReportReview.Item, GalaxySSIHealthReportReview.Target) {
    let source = GalaxySSIHealthReportReview.Source(original: f.original.id, sha256: f.original.sha256,
      page: page, region: region, fromOCR: true, evidenceKey: "synthetic-image-\(region)")
    let item = GalaxySSIHealthReportReview.Item(version: UUID(), source: source, excerpt: "Synthetic image evidence",
      reading: .init(metric: .weight, measuredAt: f.date, value: 65, reportSource: source))
    try f.records.stageReportItem(item, replacing: nil)
    return (item, try XCTUnwrap(GalaxySSIHealthReportReview.exactTarget(for: item, current: f.records.load().current)))
  }

  private func database(_ f: Fixture) throws -> Data { try Data(contentsOf: f.root.appendingPathComponent("records")) }

  func testImageLinksReopenWithoutAddingAnotherMeasurement() throws {
    let f = try fixture(); defer { try? FileManager.default.removeItem(at: f.root) }
    let (a, target) = try stage(f, region: 0), (b, otherTarget) = try stage(f, region: 1)
    XCTAssertEqual(target, otherTarget)
    XCTAssertEqual(f.original.kind, .image)
    try f.records.linkReportDuplicates([a.version: target, b.version: target], original: f.original, store: f.store)
    let reopened = GalaxySSIHealthRecords(owner: f.records.owner, secrets: f.records.secrets,
      isolatedFile: f.records.isolatedFile)
    let archive = try reopened.load()
    XCTAssertEqual(archive.current.count, 1)
    XCTAssertEqual(archive.reportEvidence?.count, 2)
    XCTAssertTrue(archive.reportReview?.isEmpty == true)
    XCTAssertTrue(archive.reportEvidence?.allSatisfy { $0.target == target } == true)
    XCTAssertThrowsError(try f.records.stageReportItem(a, replacing: nil))
    XCTAssertEqual(try f.store.read(f.original), f.bytes)
  }

  func testMixedStaleTargetsAreAtomicAndDoNotConsumeImageDrafts() throws {
    let f = try fixture(); defer { try? FileManager.default.removeItem(at: f.root) }
    let (a, target) = try stage(f, region: 0), (b, _) = try stage(f, region: 1)
    let before = try database(f)
    let stale = GalaxySSIHealthReportReview.Target(record: target.record, revision: target.revision + 1)
    XCTAssertThrowsError(try f.records.linkReportDuplicates([a.version: target, b.version: stale],
      original: f.original, store: f.store))
    XCTAssertEqual(try database(f), before)
    XCTAssertNil(try f.records.load().reportEvidence)
    XCTAssertEqual(try f.records.load().reportReview?.count, 2)
    var edited = try XCTUnwrap(f.records.load().current.first)
    edited.notes = "Changed after consent"; try f.records.write(edited)
    XCTAssertThrowsError(try f.records.linkReportDuplicates([a.version: target], original: f.original, store: f.store))
  }

  func testImagePageBoundaryDoesNotPartiallyLinkValidSelections() throws {
    let f = try fixture(); defer { try? FileManager.default.removeItem(at: f.root) }
    let (a, target) = try stage(f, region: 0), (b, _) = try stage(f, region: 1, page: 1)
    let before = try database(f)
    XCTAssertThrowsError(try f.records.linkReportDuplicates([a.version: target, b.version: target],
      original: f.original, store: f.store))
    XCTAssertEqual(try database(f), before)
    XCTAssertNil(try f.records.load().reportEvidence)
  }

  func testImageLinkRejectsWrongScopeAndTamperedCiphertextBeforeWriting() throws {
    let f = try fixture(); defer { try? FileManager.default.removeItem(at: f.root) }
    let (item, target) = try stage(f, region: 0)
    let before = try database(f)
    let other = GalaxySSIHealthOriginalStore(owner: "other", secrets: f.records.secrets,
      fixtureDirectory: f.root, restoreRecordsFile: f.records.isolatedFile)
    XCTAssertThrowsError(try f.records.linkReportDuplicates([item.version: target], original: f.original, store: other))
    let changed = GalaxySSIHealthOriginalStore(owner: f.records.owner, secrets: f.records.secrets,
      fixtureDirectory: f.root, restoreRecordsFile: f.root.appendingPathComponent("other-records"))
    XCTAssertThrowsError(try f.records.linkReportDuplicates([item.version: target], original: f.original, store: changed))
    let file = f.root.appendingPathComponent(f.original.id.uuidString)
    var ciphertext = try Data(contentsOf: file)
    ciphertext[ciphertext.count - 1] ^= 1; try ciphertext.write(to: file)
    XCTAssertThrowsError(try f.records.linkReportDuplicates([item.version: target], original: f.original, store: f.store))
    XCTAssertEqual(try database(f), before)
  }

  func testRemovedAndReimportedEqualImageCannotReplaceConsentedSource() throws {
    let f = try fixture(); defer { try? FileManager.default.removeItem(at: f.root) }
    let (item, target) = try stage(f, region: 0)
    try f.store.remove(f.store.previewRemoval(f.original))
    try f.store.store(f.bytes, name: f.original.name)
    let replacement = try XCTUnwrap(f.store.list().originals.first)
    XCTAssertNotEqual(replacement.id, f.original.id)
    XCTAssertEqual(replacement.sha256, f.original.sha256)
    let before = try database(f)
    XCTAssertThrowsError(try f.records.linkReportDuplicates([item.version: target], original: f.original, store: f.store))
    XCTAssertThrowsError(try f.records.linkReportDuplicates([item.version: target], original: replacement, store: f.store))
    XCTAssertEqual(try database(f), before)
  }

  func testImageExportRetainsExactPNGAndPDFLegacyEntryCompatibility() throws {
    let f = try fixture(); defer { try? FileManager.default.removeItem(at: f.root) }
    let (item, target) = try stage(f, region: 0)
    try f.records.linkReportDuplicates([item.version: target], original: f.original, store: f.store)
    let archive = try f.records.load()
    let links = GalaxySSIHealthReportReview.linked(original: f.original, revisions: archive.revisions,
      current: archive.current, evidence: archive.reportEvidence ?? [])
    let zip = try GalaxySSIHealthReportReview.export(links, original: f.original, bytes: f.bytes)
    let entries = try AgentRuntimePackArchiveReader.inspect(zip)
    XCTAssertEqual(Set(entries.map(\.path)), Set(["measurements.csv", "original.png", "manifest.json"]))
    let image = try XCTUnwrap(entries.first { $0.path == "original.png" })
    XCTAssertEqual(image.method, 0)
    XCTAssertEqual(zip.subdata(in: image.dataRange), f.bytes)
    XCTAssertThrowsError(try GalaxySSIHealthReportReview.export(links, original: f.original, bytes: f.bytes + Data([0])))
    let alien = GalaxySSIHealthReportReview.Linked(reading: item.reading,
      source: .init(original: UUID(), sha256: f.original.sha256, page: 0, region: 0, fromOCR: true), secondary: true)
    XCTAssertThrowsError(try GalaxySSIHealthReportReview.export([alien], original: f.original, bytes: f.bytes))
    let pdf = try fixture(pdf: true); defer { try? FileManager.default.removeItem(at: pdf.root) }
    let (pdfItem, pdfTarget) = try stage(pdf, region: 0)
    try pdf.records.linkReportDuplicates([pdfItem.version: pdfTarget], original: pdf.original, store: pdf.store)
    let saved = try pdf.records.load()
    let pdfLinks = GalaxySSIHealthReportReview.linked(original: pdf.original, revisions: saved.revisions,
      current: saved.current, evidence: saved.reportEvidence ?? [])
    for data in [try GalaxySSIHealthReportReview.export(pdfLinks, pdf: pdf.bytes),
                 try GalaxySSIHealthReportReview.export(pdfLinks, original: pdf.original, bytes: pdf.bytes)] {
      let entry = try XCTUnwrap(AgentRuntimePackArchiveReader.inspect(data).first { $0.path == "original.pdf" })
      XCTAssertEqual(data.subdata(in: entry.dataRange), pdf.bytes)
    }
  }
}

private final class ImageEvidenceSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func setString(_ value: String, account: String) throws { values[account] = value }
  func string(account: String) -> String? { values[account] }
  func delete(account: String) { values.removeValue(forKey: account) }
}
