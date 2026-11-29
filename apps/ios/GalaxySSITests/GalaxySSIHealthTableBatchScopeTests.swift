import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthTableBatchScopeTests: XCTestCase {
  private typealias Table = GalaxySSIHealthTableImport
  private let bytes = Data("value,time\n60,2025-01-01T12:00:00Z\n".utf8)

  private func batches() -> (Table.Batch, Table.Batch) {
    let donor = Table.Batch(id: UUID(), name: "retained.csv", at: Date(timeIntervalSince1970: 1),
      data: bytes, inserted: 1, sourceDigest: Table.digest(bytes))
    let selected = Table.Batch(id: UUID(), name: "selected.csv", at: Date(timeIntervalSince1970: 2),
      data: Data(), inserted: 0, linked: 1, sourceDigest: Table.digest(bytes))
    return (donor, selected)
  }

  func testBorrowedBytesKeepSelectedBatchMetadataWithoutPersistingThem() throws {
    let (donor, selected) = batches()
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    let snapshot = try encoder.encode([donor, selected])
    let resolved = try XCTUnwrap(Table.Batch.scopedOriginal(for: selected.id, in: [donor, selected]))
    XCTAssertEqual(resolved.id, selected.id)
    XCTAssertEqual(resolved.name, selected.name)
    XCTAssertEqual(resolved.at, selected.at)
    XCTAssertEqual(resolved.inserted, selected.inserted)
    XCTAssertEqual(resolved.linked, selected.linked)
    XCTAssertEqual(resolved.sourceDigest, selected.sourceDigest)
    XCTAssertEqual(resolved.data, bytes)
    XCTAssertTrue(selected.data.isEmpty)
    XCTAssertEqual(try encoder.encode([donor, selected]), snapshot)
    XCTAssertEqual(Table.Batch.original(for: selected.id, in: [donor, selected])?.id, donor.id)
  }

  func testEqualContentDoesNotImportDonorPrimaryLinks() throws {
    let (donor, selected) = batches()
    let resolved = try XCTUnwrap(Table.Batch.scopedOriginal(for: selected.id, in: [donor, selected]))
    let own = reading(batch: selected), other = reading(batch: donor)
    let links = Table.linkedReadings(batch: resolved, revisions: [own, other], current: [own, other], evidence: [])
    XCTAssertEqual(links.map(\.reading.id), [own.id])
    XCTAssertEqual(links.map(\.source.batch), [selected.id])
    XCTAssertEqual(links.map(\.secondary), [false])
  }

  func testSecondaryLinksKeepSelectedHistoricalTargetRevision() throws {
    let (donor, selected) = batches()
    let resolved = try XCTUnwrap(Table.Batch.scopedOriginal(for: selected.id, in: [donor, selected]))
    var historical = reading(batch: donor)
    historical.tableSource = nil
    var current = historical
    current.revision = 2
    current.value = 61
    let own = Table.Evidence(target: .init(record: historical.id, revision: 1), source: source(selected))
    let foreign = Table.Evidence(target: own.target, source: source(donor))
    let links = Table.linkedReadings(batch: resolved, revisions: [historical, current],
      current: [current], evidence: [foreign, own])
    XCTAssertEqual(links.count, 1)
    XCTAssertEqual(links.first?.reading, historical)
    XCTAssertEqual(links.first?.source.batch, selected.id)
    XCTAssertEqual(links.first?.secondary, true)
    XCTAssertEqual(current.value, 61)
  }

  func testSelectedUndoStateIsNotReplacedByDonorState() throws {
    var (donor, selected) = batches()
    let own = reading(batch: selected)
    selected.undone = 0
    var resolved = try XCTUnwrap(Table.Batch.scopedOriginal(for: selected.id, in: [donor, selected]))
    XCTAssertEqual(resolved.undone, 0)
    XCTAssertTrue(Table.linkedReadings(batch: resolved, revisions: [own], current: [own], evidence: []).isEmpty)
    selected.undone = nil
    donor.undone = 1
    resolved = try XCTUnwrap(Table.Batch.scopedOriginal(for: selected.id, in: [donor, selected]))
    XCTAssertNil(resolved.undone)
    XCTAssertEqual(Table.linkedReadings(batch: resolved, revisions: [own], current: [own], evidence: []).count, 1)
  }

  func testLinkedExportKeepsSelectedLinksAndExactRetainedBytes() throws {
    let (donor, selected) = batches()
    let resolved = try XCTUnwrap(Table.Batch.scopedOriginal(for: selected.id, in: [donor, selected]))
    let own = reading(batch: selected), other = reading(batch: donor)
    let links = Table.linkedReadings(batch: resolved, revisions: [own, other], current: [own, other], evidence: [])
    let zip = try Table.exportLinkedReadings(links, batch: resolved)
    let entries = try AgentRuntimePackArchiveReader.inspect(zip)
    func payload(_ name: String) throws -> Data {
      let entry = try XCTUnwrap(entries.first { $0.path == name })
      XCTAssertEqual(entry.method, 0)
      return zip.subdata(in: entry.dataRange)
    }
    struct Manifest: Decodable { let sourcePath: String; let links: [Table.Evidence] }
    let manifest = try JSONDecoder().decode(Manifest.self, from: payload("manifest.json"))
    XCTAssertEqual(manifest.sourcePath, "original.csv")
    XCTAssertEqual(manifest.links.map(\.source.batch), [selected.id])
    XCTAssertEqual(manifest.links.map(\.target.record), [own.id])
    XCTAssertEqual(try payload(manifest.sourcePath), bytes)
    XCTAssertEqual(try payload("measurements.csv"),
      try GalaxySSIHealthMeasurementExport.encode([own], as: .csv, includeNotes: false))
  }

  func testMissingOrMismatchedOriginalFailsClosedButLegacyRetainedBytesRemainReadable() throws {
    let (donor, selected) = batches()
    XCTAssertNil(Table.Batch.scopedOriginal(for: UUID(), in: [donor, selected]))
    XCTAssertNil(Table.Batch.scopedOriginal(for: selected.id, in: [selected]))
    var missing = selected
    missing.sourceDigest = nil
    XCTAssertNil(Table.Batch.scopedOriginal(for: missing.id, in: [donor, missing]))
    var wrong = selected
    wrong.sourceDigest = Table.digest(Data("different".utf8))
    XCTAssertNil(Table.Batch.scopedOriginal(for: wrong.id, in: [donor, wrong]))
    var corrupt = donor
    corrupt.sourceDigest = wrong.sourceDigest
    XCTAssertNil(Table.Batch.scopedOriginal(for: corrupt.id, in: [corrupt]))
    var legacy = donor
    legacy.sourceDigest = nil
    XCTAssertEqual(Table.Batch.scopedOriginal(for: legacy.id, in: [legacy])?.data, bytes)
  }

  private func source(_ batch: Table.Batch) -> Table.Source {
    .init(batch: batch.id, row: 2, sha256: Table.digest(bytes))
  }

  private func reading(batch: Table.Batch) -> GalaxySSIHealthReading {
    .init(revision: 1, metric: .weight, measuredAt: Date(timeIntervalSince1970: 1_735_732_800),
          value: 60, tableSource: source(batch))
  }
}
