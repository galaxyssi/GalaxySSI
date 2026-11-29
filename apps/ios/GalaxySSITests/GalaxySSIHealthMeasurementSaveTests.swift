import Foundation
import XCTest
import UIKit
@testable import GalaxySSI

final class GalaxySSIHealthMeasurementSaveTests: XCTestCase {
  @MainActor
  func testLinkedSourceWorkerMatchesLegacyManifestAndExactReportBytes() async throws {
    let fixture = try linkedSourceFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let readings = [fixture.reading, fixture.reading], choices = GalaxySSIHealthLinkedExport.Choices(camera: true)
    let legacy = try GalaxySSIHealthLinkedExport.prepare(readings, batches: [], store: fixture.store, choices: choices)
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan(readings, batches: [], store: fixture.store, choices: choices)
    let cache = try await Task.detached { try plan.prepare(cancellation: Progress.discreteProgress(totalUnitCount: 1)) }.value
    let actual = try GalaxySSIHealthLinkedExport.prepare(readings, batches: [], store: fixture.store, choices: choices, sources: cache)
    XCTAssertEqual(actual.links, legacy.links)
    XCTAssertEqual(actual.files, legacy.files)
    XCTAssertEqual(actual.files.map(\.data), [fixture.bytes])
  }

  @MainActor
  func testLinkedSourceSnapshotCannotReadAnUnselectedOriginal() throws {
    let fixture = try linkedSourceFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan([fixture.reading], batches: [], store: fixture.store,
      choices: .init(uploaded: true))
    XCTAssertTrue(plan.selected.isEmpty)
    XCTAssertThrowsError(try plan.reader.read(fixture.original.id))
    let cache = try plan.prepare(cancellation: Progress.discreteProgress(totalUnitCount: 1))
    let file = fixture.root.appendingPathComponent(fixture.original.id.uuidString), encrypted = try Data(contentsOf: file)
    try encrypted.write(to: file, options: .atomic)
    let result = try GalaxySSIHealthLinkedExport.prepare([fixture.reading], batches: [], store: fixture.store,
      choices: .init(uploaded: true), sources: cache)
    XCTAssertEqual(result.links.map(\.status), [.unselected])
    XCTAssertTrue(result.files.isEmpty)
  }

  @MainActor
  func testLinkedSourceWorkerDisclosesStableUnreadablePayload() async throws {
    let fixture = try linkedSourceFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let file = fixture.root.appendingPathComponent(fixture.original.id.uuidString)
    var encrypted = try Data(contentsOf: file)
    encrypted[encrypted.count - 1] ^= 1
    try encrypted.write(to: file, options: .atomic)
    let choices = GalaxySSIHealthLinkedExport.Choices(camera: true)
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan([fixture.reading], batches: [], store: fixture.store, choices: choices)
    let cache = try await Task.detached { try plan.prepare(cancellation: Progress.discreteProgress(totalUnitCount: 1)) }.value
    let result = try GalaxySSIHealthLinkedExport.prepare([fixture.reading], batches: [], store: fixture.store, choices: choices, sources: cache)
    XCTAssertEqual(result.links.map(\.status), [.unreadable])
    XCTAssertTrue(result.files.isEmpty)
  }

  @MainActor
  func testLinkedSourceCacheRejectsAtomicSourceReplacementAfterRead() async throws {
    let fixture = try linkedSourceFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let choices = GalaxySSIHealthLinkedExport.Choices(camera: true)
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan([fixture.reading], batches: [], store: fixture.store, choices: choices)
    let cache = try await Task.detached { try plan.prepare(cancellation: Progress.discreteProgress(totalUnitCount: 1)) }.value
    let file = fixture.root.appendingPathComponent(fixture.original.id.uuidString), bytes = try Data(contentsOf: file)
    try bytes.write(to: file, options: .atomic)
    XCTAssertThrowsError(try GalaxySSIHealthLinkedExport.prepare([fixture.reading], batches: [], store: fixture.store,
      choices: choices, sources: cache))
  }

  @MainActor
  func testLinkedTableMismatchDoesNotConsumeIncludedOriginalBudget() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: MeasurementSaveSecrets(), fixtureDirectory: root)
    let data = Data(repeating: 37, count: 49 * 1024 * 1024)
    let batch = GalaxySSIHealthTableImport.Batch(id: UUID(), name: "large.csv", at: Date(), data: data, inserted: 0)
    let reading = GalaxySSIHealthReading(metric: .weight, value: 65,
      tableSource: .init(batch: batch.id, row: 1, sha256: "mismatched", columns: ["value": 0]))
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan([reading], batches: [batch], store: store, choices: .init(uploaded: true))
    let cache = try await Task.detached { try plan.prepare(cancellation: Progress.discreteProgress(totalUnitCount: 1)) }.value
    let result = try GalaxySSIHealthLinkedExport.prepare([reading], batches: [batch], store: store,
      choices: .init(uploaded: true), sources: cache)
    XCTAssertEqual(result.links.map(\.status), [.mismatched])
    XCTAssertTrue(result.files.isEmpty)
  }

  @MainActor
  func testLinkedSourcePlanningExcludesHistoricalSecondaryEvidence() throws {
    let fixture = try linkedSourceFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let current = GalaxySSIHealthReading(revision: 2, metric: .weight, value: 65)
    let historical = GalaxySSIHealthReportReview.Evidence(target: .init(record: current.id, revision: 1),
      source: try XCTUnwrap(fixture.reading.reportSource), excerpt: "historical")
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan([current], batches: [], store: fixture.store,
      choices: .init(camera: true), reportEvidence: [historical])
    XCTAssertTrue(plan.selected.isEmpty)
    XCTAssertTrue(plan.reader.originals.isEmpty)
    let cache = try plan.prepare(cancellation: Progress.discreteProgress(totalUnitCount: 1))
    XCTAssertTrue(try GalaxySSIHealthLinkedExport.prepare([current], batches: [], store: fixture.store,
      choices: .init(camera: true), reportEvidence: [historical], sources: cache).links.isEmpty)
  }

  @MainActor
  func testLinkedSourceWorkerHonorsCancellationBeforeDecrypting() throws {
    let fixture = try linkedSourceFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan([fixture.reading], batches: [], store: fixture.store, choices: .init(camera: true))
    let cancellation = Progress.discreteProgress(totalUnitCount: 1)
    cancellation.cancel()
    XCTAssertThrowsError(try plan.prepare(cancellation: cancellation)) { XCTAssertTrue($0 is CancellationError) }
  }

  @MainActor
  private func linkedSourceFixture() throws -> (root: URL, store: GalaxySSIHealthOriginalStore,
      original: GalaxySSIHealthOriginalStore.Original, bytes: Data, reading: GalaxySSIHealthReading) {
    let root = try fixtureRoot()
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: MeasurementSaveSecrets(), fixtureDirectory: root)
    let bytes = UIGraphicsImageRenderer(size: CGSize(width: 10, height: 10)).pngData { _ in }
    try store.store(bytes, name: "camera.png", acquisition: .camera)
    let original = try XCTUnwrap(store.list().originals.first)
    let reading = GalaxySSIHealthReading(metric: .weight, value: 65,
      reportSource: .init(original: original.id, sha256: original.sha256, page: 0, region: 0, fromOCR: true))
    return (root, store, original, bytes, reading)
  }

  @MainActor
  func testPreparedScopedExportRemainsReadableAfterAdoptionAndPrivateCleanup() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: MeasurementSaveSecrets(), fixtureDirectory: root)
    let bytes = Data("consented export".utf8), plan = try store.planScopedExport(bytes: bytes.count)
    let prepared = try await Task.detached { try plan.prepare(bytes) }.value
    defer { prepared.discard() }
    let artifact = try store.adoptScopedExport(prepared)
    prepared.discard()
    XCTAssertEqual(try artifact.read(), bytes)
    XCTAssertNotEqual(try Data(contentsOf: artifact.file), bytes)
    XCTAssertEqual(artifact.bytes, bytes.count)
    XCTAssertEqual(artifact.sha256, GalaxySSIHealthLinkedExport.digest(bytes))
    XCTAssertThrowsError(try store.adoptScopedExport(prepared))
    artifact.discard()
    XCTAssertThrowsError(try artifact.read())
  }

  @MainActor
  func testPreparedScopedExportRejectsOwnerDatasetAndDirectoryChanges() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = MeasurementSaveSecrets(), bytes = Data("data".utf8)
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: secrets, fixtureDirectory: root)
    let plan = try store.planScopedExport(bytes: bytes.count)
    let prepared = try await Task.detached { try plan.prepare(bytes) }.value
    defer { prepared.discard() }
    for target in [GalaxySSIHealthOriginalStore(owner: "other", secrets: secrets, fixtureDirectory: root),
      GalaxySSIHealthOriginalStore(owner: store.owner, secrets: secrets, fixtureDirectory: root, restoreRecordsFile: root.appendingPathComponent("other-records")),
      GalaxySSIHealthOriginalStore(owner: store.owner, secrets: secrets, fixtureDirectory: root.appendingPathComponent("other"))] {
      XCTAssertThrowsError(try target.adoptScopedExport(prepared))
    }
    XCTAssertEqual(try store.adoptScopedExport(prepared).read(), bytes)
  }

  @MainActor
  func testPreparedScopedExportCannotUseAnOldKeyAfterRotation() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = MeasurementSaveSecrets(), bytes = Data("data".utf8)
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: secrets, fixtureDirectory: root)
    let plan = try store.planScopedExport(bytes: bytes.count)
    let prepared = try await Task.detached { try plan.prepare(bytes) }.value
    defer { prepared.discard() }
    secrets.reset()
    let replacement = try store.planScopedExport(bytes: bytes.count)
    withExtendedLifetime(replacement) { XCTAssertThrowsError(try store.adoptScopedExport(prepared)) }
  }

  @MainActor
  func testScopedExportReservationsCountLiveWorkersAndCleanAbandonedFolders() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: MeasurementSaveSecrets(), fixtureDirectory: root)
    let first = try store.planScopedExport(bytes: GalaxySSIHealthOriginalStore.maximumScopedExportBytes)
    let second = try store.planScopedExport(bytes: GalaxySSIHealthOriginalStore.maximumScopedExportBytes)
    let abandoned = root.appendingPathComponent("scoped-exports-v1/preparation").appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: abandoned, withIntermediateDirectories: true)
    withExtendedLifetime((first, second)) {
      XCTAssertThrowsError(try store.planScopedExport(bytes: GalaxySSIHealthOriginalStore.maximumScopedExportBytes))
      XCTAssertFalse(FileManager.default.fileExists(atPath: abandoned.path))
      XCTAssertNoThrow(try store.planScopedExport(bytes: 1))
    }
  }

  @MainActor
  func testPreparedScopedExportRejectsChangedEncryptedPreparation() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let bytes = Data("data".utf8)
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: MeasurementSaveSecrets(), fixtureDirectory: root)
    let plan = try store.planScopedExport(bytes: bytes.count)
    let prepared = try await Task.detached { try plan.prepare(bytes) }.value
    defer { prepared.discard() }
    let folders = try FileManager.default.contentsOfDirectory(at: root.appendingPathComponent("scoped-exports-v1/preparation"),
      includingPropertiesForKeys: nil)
    try Data([0]).write(to: XCTUnwrap(folders.first).appendingPathComponent("payload"))
    XCTAssertThrowsError(try store.adoptScopedExport(prepared))
  }

  @MainActor
  func testScopedExportSealingHonorsPreCancellation() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let bytes = Data("data".utf8)
    let store = GalaxySSIHealthOriginalStore(owner: "owner", secrets: MeasurementSaveSecrets(), fixtureDirectory: root)
    let plan = try store.planScopedExport(bytes: bytes.count)
    let cancelled = await Task.detached { () -> Bool in
      withUnsafeCurrentTask { $0?.cancel() }
      do { _ = try plan.prepare(bytes); return false }
      catch is CancellationError { return true }
      catch { return false }
    }.value
    XCTAssertTrue(cancelled)
  }

  func testDestinationVerifierUsesTheScopedArtifactSizeCeiling() throws {
    let scope = GalaxySSIHealthMeasurementSave.Scope(owner: "owner", dataset: nil)
    let request = GalaxySSIHealthMeasurementSave.Request(scope: scope, receipt: UUID(), format: "csv", rows: 1,
      includesOriginals: false, bytes: GalaxySSIHealthOriginalStore.maximumScopedExportBytes, sha256: "missing")
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    XCTAssertThrowsError(try GalaxySSIHealthMeasurementSave.verify(.init(request: request, destination: url)))
    let oversized = GalaxySSIHealthMeasurementSave.Request(scope: scope, receipt: UUID(), format: "csv", rows: 1,
      includesOriginals: false, bytes: GalaxySSIHealthOriginalStore.maximumScopedExportBytes + 1, sha256: "missing")
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.verify(.init(request: oversized, destination: url)))
  }

  func testBackgroundEncodingUsesTheSameThreeFormatKernels() throws {
    var reading = GalaxySSIHealthReading(metric: .weight, value: Decimal(string: "65.123456789012345678")!)
    reading.notes = " =1+1\nquoted,\"value\""
    let input = try GalaxySSIHealthMeasurementExport.encodingInput([reading], includeNotes: true)
    for format in GalaxySSIHealthMeasurementExport.Format.allCases {
      let result = try GalaxySSIHealthMeasurementSave.encode(input, format: format, bundle: nil,
        cancellation: Progress.discreteProgress(totalUnitCount: 1))
      XCTAssertEqual(result, try GalaxySSIHealthMeasurementExport.encode([reading], as: format, includeNotes: true))
      if format == .csv { XCTAssertNotNil(result.range(of: Data("65.123456789012345678".utf8))) }
    }
  }

  func testBackgroundRowInputFreezesValuesWithoutCodableRoundTrip() throws {
    var reading = GalaxySSIHealthReading(metric: .weight, value: 65)
    reading.notes = "consented note"
    let input = try GalaxySSIHealthMeasurementExport.encodingInput([reading], includeNotes: true)
    let expected = try GalaxySSIHealthMeasurementExport.encode([reading], as: .json, includeNotes: true)
    reading.notes = "later note"
    reading.value = 70
    XCTAssertEqual(try GalaxySSIHealthMeasurementExport.encode(input, as: .json), expected)
    XCTAssertNotEqual(try GalaxySSIHealthMeasurementExport.encode([reading], as: .json, includeNotes: true), expected)
    XCTAssertThrowsError(try GalaxySSIHealthMeasurementExport.encodingInput([], includeNotes: false))
  }

  func testBackgroundBundleRetainsExactFilesAndManifest() throws {
    let original = Data("exact original".utf8)
    let package = GalaxySSIHealthLinkedExport.Package(links: [], files: [.init(path: "originals/source.csv", data: original)])
    let reading = GalaxySSIHealthReading(metric: .weight, value: 65)
    let rows = try GalaxySSIHealthMeasurementExport.encodingInput([reading], includeNotes: false)
    let bundle = try package.encodingInput(format: .csv)
    let result = try GalaxySSIHealthMeasurementSave.encode(rows, format: .csv, bundle: bundle,
      cancellation: Progress.discreteProgress(totalUnitCount: 1))
    let records = try GalaxySSIHealthMeasurementExport.encode(rows, as: .csv)
    XCTAssertEqual(result, try package.zip(measurements: records, format: .csv))
    XCTAssertNotNil(result.range(of: original))
    XCTAssertNotNil(result.range(of: Data("manifest.json".utf8)))
    XCTAssertNotNil(result.range(of: Data("measurements.csv".utf8)))
  }

  func testBackgroundEncodingRejectsExplicitPreCancellation() throws {
    let input = try GalaxySSIHealthMeasurementExport.encodingInput([.init(metric: .weight, value: 65)], includeNotes: false)
    let cancellation = Progress.discreteProgress(totalUnitCount: 1)
    cancellation.cancel()
    XCTAssertThrowsError(try GalaxySSIHealthMeasurementSave.encode(input, format: .csv, bundle: nil, cancellation: cancellation)) {
      XCTAssertTrue($0 is CancellationError)
    }
  }

  func testPreparationGenerationRequiresVisibleUnlockedCurrentContext() {
    let scope = GalaxySSIHealthMeasurementSave.Scope(owner: "owner", dataset: nil)
    let request = GalaxySSIHealthMeasurementSave.Preparation(scope: scope)
    XCTAssertTrue(request.mayPublish(request, scope: scope, active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(nil, scope: scope, active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(.init(scope: scope), scope: scope, active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: .init(owner: "other", dataset: nil), active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: scope, active: false, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: scope, active: true, unlocked: false))
  }

  func testDestinationVerificationCanCancelBetweenReadBlocksAndRetry() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let bytes = Data(repeating: 37, count: 512 * 1024), url = root.appendingPathComponent("export.csv")
    try bytes.write(to: url)
    var checks = 0
    XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.verifyDestination(url, bytes: bytes.count,
      sha256: GalaxySSIHealthLinkedExport.digest(bytes), checkCancellation: {
        checks += 1
        if checks == 4 { throw CancellationError() }
      })) { XCTAssertTrue($0 is CancellationError) }
    XCTAssertEqual(checks, 4)
    XCTAssertEqual(try Data(contentsOf: url), bytes)
    XCTAssertTrue(try GalaxySSIHealthOriginalStore.verifyDestination(url, bytes: bytes.count,
      sha256: GalaxySSIHealthLinkedExport.digest(bytes)))
  }

  func testDestinationCancellationRunsBeforeCoordinationOrFileOpen() {
    var checks = 0
    XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.verifyDestination(
      FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString), bytes: 1, sha256: "invalid",
      checkCancellation: { checks += 1; throw CancellationError() })) { XCTAssertTrue($0 is CancellationError) }
    XCTAssertEqual(checks, 1)
  }

  func testExplicitCancellationSignalDoesNotDependOnCurrentTask() throws {
    let cancellation = Progress.discreteProgress(totalUnitCount: 1)
    cancellation.cancel()
    let input = GalaxySSIHealthMeasurementSave.Verification(request: makeRequest(scope: .init(owner: "owner", dataset: nil)),
      destination: URL(fileURLWithPath: "/tmp/missing-export"))
    XCTAssertThrowsError(try GalaxySSIHealthMeasurementSave.verify(input, cancellation: cancellation)) {
      XCTAssertTrue($0 is CancellationError)
    }
  }

  func testSaveRequestRejectsOtherGenerationScopeAndUnavailablePresentation() {
    let scope = GalaxySSIHealthMeasurementSave.Scope(owner: "owner", dataset: URL(fileURLWithPath: "/tmp/records"))
    let request = makeRequest(scope: scope)
    XCTAssertTrue(request.mayPublish(request, scope: scope, active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(nil, scope: scope, active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(makeRequest(scope: scope), scope: scope, active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: .init(owner: "other", dataset: scope.dataset), active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: .init(owner: scope.owner, dataset: nil), active: true, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: scope, active: false, unlocked: true))
    XCTAssertFalse(request.mayPublish(request, scope: scope, active: true, unlocked: false))
  }

  func testSaveRequestGenerationsRemainDistinctForTheSameReceipt() {
    let scope = GalaxySSIHealthMeasurementSave.Scope(owner: "owner", dataset: nil), receipt = UUID()
    XCTAssertNotEqual(makeRequest(scope: scope, receipt: receipt), makeRequest(scope: scope, receipt: receipt))
  }

  func testVerificationRequiresExactDestinationBytesAndDigest() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let bytes = Data("measurement export".utf8), url = root.appendingPathComponent("export.csv")
    let request = makeRequest(scope: .init(owner: "owner", dataset: nil), bytes: bytes)
    let input = GalaxySSIHealthMeasurementSave.Verification(request: request, destination: url)
    try bytes.write(to: url)
    XCTAssertTrue(try GalaxySSIHealthMeasurementSave.verify(input))
    try Data(bytes.dropLast()).write(to: url)
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.verify(input))
    try (bytes + Data([0])).write(to: url)
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.verify(input))
    try Data(repeating: 0, count: bytes.count).write(to: url)
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.verify(input))
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.verify(.init(request: request, destination: URL(string: "https://example.invalid/export")!)))
  }

  func testVerificationHonorsPreCancellation() async {
    let request = makeRequest(scope: .init(owner: "owner", dataset: nil))
    let input = GalaxySSIHealthMeasurementSave.Verification(request: request, destination: URL(fileURLWithPath: "/tmp/missing-export"))
    let cancelled = await Task.detached { () -> Bool in
      withUnsafeCurrentTask { $0?.cancel() }
      do { _ = try GalaxySSIHealthMeasurementSave.verify(input); return false }
      catch is CancellationError { return true }
      catch { return false }
    }.value
    XCTAssertTrue(cancelled)
  }

  @MainActor
  func testCompletionRequiresPreparedReceiptAndDurableVerifiedReadback() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let records = GalaxySSIHealthRecords(owner: "owner", secrets: MeasurementSaveSecrets(), isolatedFile: root.appendingPathComponent("records"))
    let receipt = try records.beginMeasurementExport(format: .csv, rows: 2, includesOriginals: true)
    let request = makeRequest(scope: .init(owner: records.owner, dataset: records.isolatedFile), receipt: receipt)
    XCTAssertTrue(try GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: true))
    XCTAssertEqual(try records.load().measurementExports?.first?.status, .verified)
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: false))
    XCTAssertEqual(try records.load().measurementExports?.first?.status, .verified)
  }

  @MainActor
  func testCompletionRejectsAnotherOwnerDatasetAndMissingReceipt() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let records = GalaxySSIHealthRecords(owner: "owner", secrets: MeasurementSaveSecrets(), isolatedFile: root.appendingPathComponent("records"))
    let receipt = try records.beginMeasurementExport(format: .csv, rows: 2, includesOriginals: true)
    for request in [makeRequest(scope: .init(owner: "other", dataset: records.isolatedFile), receipt: receipt),
                    makeRequest(scope: .init(owner: records.owner, dataset: nil), receipt: receipt),
                    makeRequest(scope: .init(owner: records.owner, dataset: records.isolatedFile))] {
      XCTAssertFalse(try GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: true))
    }
    XCTAssertEqual(try records.load().measurementExports?.first?.status, .prepared)
  }

  @MainActor
  func testCompletionCannotPromoteAnUnverifiedOrChangedReceipt() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let records = GalaxySSIHealthRecords(owner: "owner", secrets: MeasurementSaveSecrets(), isolatedFile: root.appendingPathComponent("records"))
    let receipt = try records.beginMeasurementExport(format: .json, rows: 3, includesOriginals: false)
    let request = makeRequest(scope: .init(owner: records.owner, dataset: records.isolatedFile), receipt: receipt)
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: true))
    let exact = GalaxySSIHealthMeasurementSave.Request(scope: request.scope, receipt: receipt, format: "json", rows: 3,
      includesOriginals: false, bytes: request.bytes, sha256: request.sha256)
    XCTAssertTrue(try GalaxySSIHealthMeasurementSave.finish(exact, records: records, verified: false))
    XCTAssertFalse(try GalaxySSIHealthMeasurementSave.finish(exact, records: records, verified: true))
    XCTAssertEqual(try records.load().measurementExports?.first?.status, .unverified)
  }

  @MainActor
  func testUnreadableReceiptArchiveCannotReportSuccessfulCompletion() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let file = root.appendingPathComponent("records")
    let records = GalaxySSIHealthRecords(owner: "owner", secrets: MeasurementSaveSecrets(), isolatedFile: file)
    let receipt = try records.beginMeasurementExport(format: .csv, rows: 2, includesOriginals: true)
    let request = makeRequest(scope: .init(owner: records.owner, dataset: file), receipt: receipt)
    try Data([0]).write(to: file)
    XCTAssertThrowsError(try GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: true))
  }

  private func makeRequest(scope: GalaxySSIHealthMeasurementSave.Scope, receipt: UUID = UUID(),
                           bytes: Data = Data("data".utf8)) -> GalaxySSIHealthMeasurementSave.Request {
    .init(scope: scope, receipt: receipt, format: "csv", rows: 2, includesOriginals: true,
      bytes: bytes.count, sha256: GalaxySSIHealthLinkedExport.digest(bytes))
  }

  private func fixtureRoot() throws -> URL {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    return root
  }
}

private final class MeasurementSaveSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func setString(_ value: String, account: String) throws { values[account] = value }
  func string(account: String) -> String? { values[account] }
  func delete(account: String) { values.removeValue(forKey: account) }
  func reset() { values.removeAll() }
}
