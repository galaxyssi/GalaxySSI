import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthStructuredOriginalTests: XCTestCase {
  @MainActor
  func testRecoveredOriginalKeepsVerifiedEncryptedFileIdentity() throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let staged = try stageRecoveryFixture(fixture)
    let encrypted = try Data(contentsOf: staged)
    let inode = try FileManager.default.attributesOfItem(atPath: staged.path)[.systemFileNumber] as? NSNumber
    let final = fixture.root.appendingPathComponent(fixture.original.id.uuidString)
    try Data([0]).write(to: final)
    try fixture.store.withRestoreLease { try fixture.store.reconcileRestores(lease: $0) }
    XCTAssertFalse(FileManager.default.fileExists(atPath: staged.path))
    XCTAssertEqual(try Data(contentsOf: final), encrypted)
    XCTAssertEqual(try FileManager.default.attributesOfItem(atPath: final.path)[.systemFileNumber] as? NSNumber, inode)
    XCTAssertEqual(try fixture.store.read(fixture.original), Data("a,b\n1,2\n".utf8))
  }

  @MainActor
  func testRecoveryAuthenticationFailurePreservesDestinationAndStaging() throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let staged = try stageRecoveryFixture(fixture)
    let final = fixture.root.appendingPathComponent(fixture.original.id.uuidString)
    let original = try Data(contentsOf: final)
    var damaged = try Data(contentsOf: staged)
    damaged[damaged.count - 1] ^= 1
    try damaged.write(to: staged)
    XCTAssertThrowsError(try fixture.store.withRestoreLease { try fixture.store.reconcileRestores(lease: $0) })
    XCTAssertEqual(try Data(contentsOf: final), original)
    XCTAssertEqual(try Data(contentsOf: staged), damaged)
  }

  @MainActor
  func testRecoveryPromotionFailureRetainsEncryptedFileForRetry() throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let staged = try stageRecoveryFixture(fixture)
    let encrypted = try Data(contentsOf: staged)
    let final = fixture.root.appendingPathComponent(fixture.original.id.uuidString)
    try FileManager.default.removeItem(at: final)
    try FileManager.default.createDirectory(at: final, withIntermediateDirectories: false)
    XCTAssertThrowsError(try fixture.store.withRestoreLease { try fixture.store.reconcileRestores(lease: $0) })
    XCTAssertEqual(try Data(contentsOf: staged), encrypted)
    try FileManager.default.removeItem(at: final)
    try fixture.store.withRestoreLease { try fixture.store.reconcileRestores(lease: $0) }
    XCTAssertFalse(FileManager.default.fileExists(atPath: staged.path))
    XCTAssertEqual(try Data(contentsOf: final), encrypted)
  }

  @MainActor
  func testRecoveryDoesNotPromoteUncommittedReceiptFiles() throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let staged = try stageRecoveryFixture(fixture, committed: false)
    let final = fixture.root.appendingPathComponent(fixture.original.id.uuidString)
    let original = try Data(contentsOf: final)
    try fixture.store.withRestoreLease { try fixture.store.reconcileRestores(lease: $0) }
    XCTAssertFalse(FileManager.default.fileExists(atPath: staged.path))
    XCTAssertEqual(try Data(contentsOf: final), original)
  }

  @MainActor
  private func stageRecoveryFixture(_ fixture: (root: URL, store: GalaxySSIHealthOriginalStore,
      original: GalaxySSIHealthOriginalStore.Original), committed: Bool = true) throws -> URL {
    let bytes = try fixture.store.read(fixture.original), receipt = UUID()
    try fixture.store.withRestoreLease { lease in
      try fixture.store.stageRestore([(fixture.original, bytes)], receipt: receipt, lease: lease)
      if committed {
        let records = GalaxySSIHealthRecords(owner: fixture.store.owner, secrets: fixture.store.secrets,
          isolatedFile: fixture.store.restoreRecordsFile)
        try records.commitRestore(records.load(), receipt: receipt, originals: [fixture.original], notify: false)
      }
    }
    return fixture.root.appendingPathComponent("restore-staging").appendingPathComponent(receipt.uuidString)
      .appendingPathComponent(fixture.original.id.uuidString)
  }

  @MainActor
  func testPreparedOriginalImportUsesExistingEncryptedReader() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "prepared-import", secrets: StructuredOriginalSecrets(), fixtureDirectory: root)
    let bytes = Data("a,b\n1,2\n".utf8)
    let input = try GalaxySSIHealthOriginalStore.prepareImportInput(bytes, name: "source.csv")
    let plan = try store.planImport(input)
    let prepared = try await Task.detached { try plan.prepare() }.value
    defer { prepared.discard() }
    guard case .stored = try store.commitImport(prepared) else { return XCTFail("Expected committed original") }
    let original = try XCTUnwrap(store.list().originals.first)
    XCTAssertEqual(try store.read(original), bytes)
    XCTAssertNotEqual(try Data(contentsOf: root.appendingPathComponent(original.id.uuidString)), bytes)
    XCTAssertThrowsError(try store.commitImport(prepared))
  }

  @MainActor
  func testPreparedOriginalDuplicateDoesNotWriteAnotherReceipt() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let before = try GalaxySSIHealthRecords(owner: fixture.store.owner, secrets: fixture.store.secrets, isolatedFile: fixture.store.restoreRecordsFile).load()
    let plan = try fixture.store.planImport(GalaxySSIHealthOriginalStore.prepareImportInput(
      fixture.store.read(fixture.original), name: "renamed.json"))
    let prepared = try await Task.detached { try plan.prepare() }.value
    defer { prepared.discard() }
    guard case .reused = try fixture.store.commitImport(prepared) else { return XCTFail("Expected duplicate reuse") }
    let after = try GalaxySSIHealthRecords(owner: fixture.store.owner, secrets: fixture.store.secrets, isolatedFile: fixture.store.restoreRecordsFile).load()
    XCTAssertEqual(before.restoreReceipts, after.restoreReceipts)
    XCTAssertEqual(try fixture.store.list().originals, [fixture.original])
  }

  @MainActor
  func testPreparedOriginalRepairsUnavailableDuplicateWithExactIdentity() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let bytes = try fixture.store.read(fixture.original)
    try Data([0]).write(to: fixture.root.appendingPathComponent(fixture.original.id.uuidString))
    let plan = try fixture.store.planImport(GalaxySSIHealthOriginalStore.prepareImportInput(bytes, name: "new.csv"))
    let prepared = try await Task.detached { try plan.prepare() }.value
    defer { prepared.discard() }
    guard case .stored = try fixture.store.commitImport(prepared) else { return XCTFail("Expected repair") }
    XCTAssertEqual(try fixture.store.list().originals, [fixture.original])
    XCTAssertEqual(try fixture.store.read(fixture.original), bytes)
  }

  @MainActor
  func testPreparedOriginalRejectsChangedDestinationAfterVerification() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let plan = try fixture.store.planImport(GalaxySSIHealthOriginalStore.prepareImportInput(
      fixture.store.read(fixture.original), name: "source.csv"))
    let prepared = try await Task.detached { try plan.prepare() }.value
    defer { prepared.discard() }
    try Data([0]).write(to: fixture.root.appendingPathComponent(fixture.original.id.uuidString))
    XCTAssertThrowsError(try fixture.store.commitImport(prepared))
  }

  @MainActor
  func testPreparedOriginalCannotCommitIntoAnotherOwnerOrDirectory() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = StructuredOriginalSecrets()
    let store = GalaxySSIHealthOriginalStore(owner: "prepared-import", secrets: secrets, fixtureDirectory: root)
    let plan = try store.planImport(GalaxySSIHealthOriginalStore.prepareImportInput(Data("a".utf8), name: "a.csv"))
    let prepared = try await Task.detached { try plan.prepare() }.value
    defer { prepared.discard() }
    let otherOwner = GalaxySSIHealthOriginalStore(owner: "other-owner", secrets: secrets, fixtureDirectory: root)
    let otherRoot = GalaxySSIHealthOriginalStore(owner: store.owner, secrets: secrets, fixtureDirectory: root.appendingPathComponent("other"))
    XCTAssertThrowsError(try otherOwner.commitImport(prepared))
    XCTAssertThrowsError(try otherRoot.commitImport(prepared))
    XCTAssertTrue(try store.list().originals.isEmpty)
  }

  @MainActor
  func testPreparedOriginalRejectsModifiedEncryptedPreparation() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "prepared-import", secrets: StructuredOriginalSecrets(), fixtureDirectory: root)
    let plan = try store.planImport(GalaxySSIHealthOriginalStore.prepareImportInput(Data("a".utf8), name: "a.csv"))
    let prepared = try await Task.detached { try plan.prepare() }.value
    defer { prepared.discard() }
    let folders = try FileManager.default.contentsOfDirectory(at: root.appendingPathComponent("import-preparation"), includingPropertiesForKeys: nil)
    let payload = try XCTUnwrap(folders.first).appendingPathComponent("payload")
    try Data([0]).write(to: payload)
    XCTAssertThrowsError(try store.commitImport(prepared))
    XCTAssertTrue(try store.list().originals.isEmpty)
  }

  @MainActor
  func testPreparedOriginalHonorsWorkerPreCancellation() async throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "prepared-import", secrets: StructuredOriginalSecrets(), fixtureDirectory: root)
    let plan = try store.planImport(GalaxySSIHealthOriginalStore.prepareImportInput(Data("a".utf8), name: "a.csv"))
    let cancelled = await Task.detached { () -> Bool in
      withUnsafeCurrentTask { $0?.cancel() }
      do { _ = try plan.prepare(); return false }
      catch is CancellationError { return true }
      catch { return false }
    }.value
    XCTAssertTrue(cancelled)
    XCTAssertTrue(try store.list().originals.isEmpty)
  }

  func testPreparedOriginalJanitorSkipsLockedArtifactAndRemovesAbandonedFolder() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let artifact = try GalaxySSIHealthOriginalImportArtifact.make(in: root)
    try Data([0]).write(to: artifact.file)
    let abandoned = root.appendingPathComponent("import-preparation").appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: abandoned, withIntermediateDirectories: true)
    GalaxySSIHealthOriginalImportArtifact.cleanup(in: root)
    XCTAssertTrue(FileManager.default.fileExists(atPath: artifact.file.path))
    XCTAssertFalse(FileManager.default.fileExists(atPath: abandoned.path))
    artifact.discard()
    XCTAssertFalse(FileManager.default.fileExists(atPath: artifact.file.path))
  }

  func testOriginalImportSourcePreservesExactBytesAcrossReadChunks() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = root.appendingPathComponent("source.CSV")
    let data = Data([0xff, 0xfe]) + Data(repeating: 17, count: 64 * 1024 + 23)
    try data.write(to: url)
    let source = try GalaxySSIHealthOriginalImportSource.read(url)
    XCTAssertEqual(source.data, data)
    XCTAssertEqual(source.name, "source.CSV")
    XCTAssertEqual(try Data(contentsOf: url), data)
  }

  func testOriginalImportSourceUsesSeparateNativeAndDocumentBudgets() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = root.appendingPathComponent("source.bin")
    let data = Data(repeating: 17, count: GalaxySSIHealthOriginalStore.maximumFileBytes + 1)
    try data.write(to: url)
    XCTAssertThrowsError(try GalaxySSIHealthOriginalImportSource.read(url))
    let document = root.appendingPathComponent("source.json")
    try FileManager.default.moveItem(at: url, to: document)
    XCTAssertEqual(try GalaxySSIHealthOriginalImportSource.read(document).data, data)
  }

  func testOriginalImportSourceRejectsOversizedDocumentsWithoutDeletingSource() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = root.appendingPathComponent("source.xlsx")
    try Data([17]).write(to: url)
    let handle = try FileHandle(forWritingTo: url)
    try handle.truncate(atOffset: UInt64(GalaxySSIHealthOriginalStore.maximumStructuredFileBytes + 1))
    try handle.close()
    XCTAssertThrowsError(try GalaxySSIHealthOriginalImportSource.read(url))
    XCTAssertTrue(FileManager.default.fileExists(atPath: url.path))
  }

  func testOriginalImportSourceRejectsEmptyAndNonFileURLs() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = root.appendingPathComponent("empty.csv")
    try Data().write(to: url)
    XCTAssertThrowsError(try GalaxySSIHealthOriginalImportSource.read(url))
    XCTAssertThrowsError(try GalaxySSIHealthOriginalImportSource.read(URL(string: "https://example.invalid/source.csv")!))
  }

  func testOriginalImportScopeBindsOwnerDatasetDirectoryAndPickerIdentity() {
    let dataset = URL(fileURLWithPath: "/tmp/original-import-a"), root = URL(fileURLWithPath: "/tmp/originals-a")
    let scope = GalaxySSIHealthOriginalImportSource.Scope(owner: "owner-a", dataset: dataset, root: root)
    XCTAssertTrue(scope.matches(owner: "owner-a", dataset: dataset, root: root))
    XCTAssertFalse(scope.matches(owner: "owner-b", dataset: dataset, root: root))
    XCTAssertFalse(scope.matches(owner: "owner-a", dataset: nil, root: root))
    XCTAssertFalse(scope.matches(owner: "owner-a", dataset: dataset, root: nil))
    XCTAssertNotEqual(scope, GalaxySSIHealthOriginalImportSource.Scope(owner: "owner-a", dataset: dataset, root: root))
  }

  func testOriginalImportSourceHonorsPreCancellationBeforeOpeningURL() async {
    let task = Task.detached { () -> Bool in
      withUnsafeCurrentTask { $0?.cancel() }
      do {
        _ = try GalaxySSIHealthOriginalImportSource.read(FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString))
        return false
      } catch is CancellationError { return true }
      catch { return false }
    }
    let cancelled = await task.value
    XCTAssertTrue(cancelled)
  }

  func testXLSXPreviewNumbersPreserveScaleAndCanonicalNotation() throws {
    for (raw, expected) in [
      ("+0001.2300e+2", "123.00"), ("001.2300", "1.2300"), (".5", "0.5"), ("1.", "1"),
      ("-0.00", "0.00"), ("-0E+2", "0E+2"), ("0.000000", "0.000000"), ("0.0000000", "0E-7"),
      ("0.000001", "0.000001"), ("0.0000001", "1E-7"), ("1.2300E+5", "1.2300E+5"),
      ("1.2300E+4", "12300"), ("000", "0"), ("-0012", "-12")
    ] { XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render(raw), expected, raw) }
  }

  func testXLSXPreviewNumbersDoNotRoundLargeCoefficients() throws {
    let digits = String(repeating: "1234567890", count: 20)
    XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render("+000" + digits + ".2300"), digits + ".2300")
    XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render("1e999999"), "1E+999999")
    XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render("1e-999999"), "1E-999999")
  }

  func testXLSXPreviewNumbersCheckSignedExponentAndScaleBounds() throws {
    for (raw, expected) in [("1E+2147483647", "1E+2147483647"), ("1E-2147483647", "1E-2147483647"),
                            ("1.0E+2147483647", "1.0E+2147483647")] {
      XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render(raw), expected)
    }
    for raw in ["1E2147483648", "1E-2147483648", "1.0E-2147483647", "1E999999999999999999999"] {
      XCTAssertNil(try GalaxySSIHealthXLSXPreviewNumber.render(raw))
    }
    XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render("1E+" + String(repeating: "0", count: 1_000) + "5"), "1E+5")
  }

  func testXLSXPreviewNumbersRejectNonDecimalGrammar() throws {
    for raw in ["", ".", "+", "-", "e1", "1e", "1e+", "1 0", " 1", "1\n", "NaN", "Infinity", "0x1", "1_000", "1,2", "\u{00a0}1"] {
      XCTAssertNil(try GalaxySSIHealthXLSXPreviewNumber.render(raw), raw)
    }
  }

  func testXLSXPreviewNumbersNormalizeBMPDecimalDigitsOnly() throws {
    XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render("\u{ff11}\u{ff12}.\u{ff13}\u{ff10}\u{ff10}e\u{0662}"), "1230.0")
    XCTAssertEqual(try GalaxySSIHealthXLSXPreviewNumber.render("-\u{0660}\u{0660}\u{0661}.\u{0662}\u{0660}"), "-1.20")
    for raw in ["\u{00b2}", "\u{2460}", "\u{00bc}", "\u{1d7cf}", "\u{ff0b}1"] {
      XCTAssertNil(try GalaxySSIHealthXLSXPreviewNumber.render(raw))
    }
  }

  func testXLSXOriginalNumberFormattingDoesNotChangeStringCellsOrClinicalInput() throws {
    let rows = #"<row r="1"><c r="A1"><v>+0001.2300e+2</v></c><c r="B1" t="n"><v>-0.00</v></c><c r="C1" t="str"><v>+0001.2300e+2</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["123.00", "0.00", "+0001.2300e+2"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual(clinical.cells[0], "+0001.2300e+2")
    XCTAssertEqual(clinical.cells[1], "-0.00")
  }

  func testXLSXOriginalMalformedInitialNumericCachesDisplayBlank() throws {
    let rows = #"<row r="1"><c r="A1"><v>NaN</v></c><c r="B1"><v>1e999999999999</v></c><c r="C1" t="b"><v>2</v></c><c r="D1" t="e"><v>#N/A</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["", "", "", "#N/A"]])
  }

  func testXLSXOriginalMalformedRepeatedCacheRetainsPriorParsedValue() throws {
    let rows = #"<row r="1"><c r="A1"><v>1.20</v><v>bad</v></c><c r="B1"><v>bad</v><v>+003</v></c><c r="C1" t="b"><v>1</v><v>2</v></c><c r="D1"><v>1.20</v><v/></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["1.20", "3", "true", ""]])
    XCTAssertEqual(try GalaxySSIHealthXLSX(data).rows("r1")[0].cells[0], "1.20bad")
  }

  func testXLSXOriginalCanonicalNumberClippingLeavesStoredSourceUnchanged() throws {
    let rows = "<row r=\"1\"><c r=\"A1\"><v>" + String(repeating: "0", count: 600) + "123</v></c>" +
      "<c r=\"B1\"><v>" + String(repeating: "9", count: 600) + "</v></c></row>"
    let data = preflightFixture(rows: rows), original = data
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows[0][0], "123")
    XCTAssertEqual(sample.rows[0][1].utf16.count, 512)
    XCTAssertTrue(sample.limited)
    XCTAssertFalse(sample.moreRows)
    XCTAssertEqual(data, original)
  }

  func testJSONOriginalNumberLexemesRemainUnchangedByXLSXFormatting() throws {
    let data = Data("[1.2300e+4,-0.00]".utf8)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample.rows, [["1.2300e+4"], ["-0.00"]])
  }

  func testXLSXPreviewNumberHonorsPreCancellation() async {
    let task = Task.detached { () -> Bool in
      withUnsafeCurrentTask { $0?.cancel() }
      do { _ = try GalaxySSIHealthXLSXPreviewNumber.render("1.2300"); return false }
      catch is CancellationError { return true }
      catch { return false }
    }
    let cancelled = await task.value
    XCTAssertTrue(cancelled)
  }

  func testXLSXSharedFormulaTranslatesRelativeAndAbsoluteDimensions() throws {
    let base = GalaxySSIHealthXLSXSharedFormula.Base(expression: "SUM(A1,$B2,C$3,$D$4)", row: 1, column: 0)
    XCTAssertEqual(try GalaxySSIHealthXLSXSharedFormula.translated(base, row: 2, column: 1), "SUM(B2,$B3,D$3,$D$4)")
    XCTAssertEqual(base.expression, "SUM(A1,$B2,C$3,$D$4)")
  }

  func testXLSXSharedFormulaPreservesQuotedUnicodeAndPinnedLowercaseBehavior() throws {
    let text = "A1&\"B2\"&\"a\"\"C3\"&a1&\u{1f642}&C3"
    let base = GalaxySSIHealthXLSXSharedFormula.Base(expression: text, row: 1, column: 0)
    XCTAssertEqual(try GalaxySSIHealthXLSXSharedFormula.translated(base, row: 2, column: 1),
      "B2&\"B2\"&\"a\"\"C3\"&a1&\u{1f642}&D4")
  }

  func testXLSXOriginalSharedFormulaUsesBaseAddressRatherThanCachedText() throws {
    let rows = #"<row r="2"><c r="B2"><f t="shared" si="0" ref="B2:C3">A1+$B$1</f><v>2</v></c><c r="C2"><f t="shared" si="0"/><v>3</v></c></row><row r="3"><c r="B3"><f t="shared" si="0">ignored</f><v>4</v></c><c r="C3"><f t="shared" si="0"/><v>5</v></c></row>"#
    let data = preflightFixture(rows: rows), original = data
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["", "=A1+$B$1", "=B1+$B$1"], ["", "=A2+$B$1", "=B2+$B$1"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")
    XCTAssertEqual(clinical[0].formulaText[2], "")
    XCTAssertEqual(clinical[1].formulaText[1], "ignored")
    XCTAssertEqual(data, original)
  }

  func testXLSXOriginalSharedFormulaRejectsOrphanAndMalformedIndex() throws {
    for attributes in [#"si="0""#, #"si="x""#, #"si="2147483648""#, ""] {
      let data = preflightFixture(rows: "<row r=\"1\"><c r=\"A1\"><f t=\"shared\" " + attributes + "/><v>1</v></c></row>")
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
      XCTAssertNoThrow(try GalaxySSIHealthXLSX(data).rows("r1"))
    }
  }

  func testXLSXOriginalSharedFormulaSupportsMissingAndSignedIndexes() throws {
    for attribute in ["", #"si="-1""#, #"si="+01""#] {
      let rows = "<row r=\"1\"><c r=\"A1\"><f t=\"shared\" ref=\"A1:B1\" " + attribute +
        ">A1</f><v>1</v></c><c r=\"B1\"><f t=\"shared\" " + attribute + "/><v>2</v></c></row>"
      XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(preflightFixture(rows: rows), fileExtension: "xlsx").sample.rows,
        [["=A1", "=B1"]])
    }
  }

  func testXLSXOriginalSharedFormulaRedefinitionAndOutOfDeclaredRangeFollower() throws {
    let rows = #"<row r="1"><c r="A1"><f t="shared" si="1" ref="A1">A1</f><v>1</v></c><c r="B1"><f t="shared" si="1"/><v>2</v></c></row><row r="2"><c r="A2"><f t="shared" si="1" ref="A2:B2">C2</f><v>3</v></c><c r="B2"><f t="shared" si="1"/><v>4</v></c></row>"#
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(preflightFixture(rows: rows), fileExtension: "xlsx").sample.rows,
      [["=A1", "=B1"], ["=C2", "=D2"]])
  }

  func testXLSXOriginalSharedFormulaClippingIgnoresUnshownCachedText() throws {
    let rows = "<row r=\"1\"><c r=\"A1\"><f t=\"shared\" si=\"0\" ref=\"A1:B1\">A1</f><v>1</v></c>" +
      "<c r=\"B1\"><f t=\"shared\" si=\"0\"/><v>" + String(repeating: "9", count: 600) + "</v></c></row>"
    let sample = try GalaxySSIHealthStructuredOriginal.read(preflightFixture(rows: rows), fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["=A1", "=B1"]])
    XCTAssertFalse(sample.limited)
  }

  func testXLSXOriginalEmptySharedBaseFallsBackToArrayThenCacheWithoutChangingBase() throws {
    let rows = #"<row r="1"><c r="A1"><f t="array" ref="A1:C1">9</f><f t="shared" si="0" ref="A1:B1"/><v>1</v></c><c r="B1"><f t="shared" si="0"/><v>2</v></c><c r="C1"><v>3</v></c></row><row r="2"><c r="A2"><f t="shared" si="0"/><v>4</v></c></row>"#
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(preflightFixture(rows: rows), fileExtension: "xlsx").sample.rows,
      [["=9", "=9", "=9"], ["4", "", ""]])
  }

  func testXLSXSharedFormulaRejectsOutOfBoundsShiftRatherThanInventingReference() {
    let base = GalaxySSIHealthXLSXSharedFormula.Base(expression: "A1", row: 2, column: 1)
    XCTAssertThrowsError(try GalaxySSIHealthXLSXSharedFormula.translated(base, row: 1, column: 0))
  }

  func testXLSXOriginalSharedFormulaStateDoesNotLeakBetweenWorksheets() throws {
    let manifest = #"<workbook xmlns:r="urn:test"><sheets><sheet name="First" r:id="r1"/><sheet name="Second" r:id="r2"/></sheets></workbook>"#
    let relationships = #"<Relationships><Relationship Id="r1" Type="urn:test/worksheet" Target="worksheets/first.xml"/><Relationship Id="r2" Type="urn:test/worksheet" Target="worksheets/second.xml"/></Relationships>"#
    let first = #"<worksheet><sheetData><row r="1"><c r="A1"><f t="shared" si="0" ref="A1">A1</f><v>1</v></c></row></sheetData></worksheet>"#
    let second = #"<worksheet><sheetData><row r="1"><c r="A1"><f t="shared" si="0"/><v>2</v></c></row></sheetData></worksheet>"#
    let data = AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: [
      .init(path: "xl/workbook.xml", data: Data(manifest.utf8)),
      .init(path: "xl/_rels/workbook.xml.rels", data: Data(relationships.utf8)),
      .init(path: "xl/worksheets/first.xml", data: Data(first.utf8)),
      .init(path: "xl/worksheets/second.xml", data: Data(second.utf8))])
    let workbook = try GalaxySSIHealthXLSX(data, originalPreview: true)
    XCTAssertNoThrow(try workbook.previewRows("r1"))
    XCTAssertThrowsError(try workbook.previewRows("r2"))
    XCTAssertNoThrow(try workbook.previewRows("r1"))
  }

  func testXLSXSharedFormulaHonorsPreCancellation() async {
    let task = Task.detached { () -> Bool in
      withUnsafeCurrentTask { $0?.cancel() }
      do {
        _ = try GalaxySSIHealthXLSXSharedFormula.translated(.init(expression: "A1", row: 1, column: 0), row: 2, column: 1)
        return false
      } catch is CancellationError { return true }
      catch { return false }
    }
    let cancelled = await task.value
    XCTAssertTrue(cancelled)
  }

  func testXLSXOriginalArrayFormulaPropagatesToExistingRangeMembersOnly() throws {
    let rows = #"<row r="1"><c r="A1"><f t="array" ref="A1:B2">SUM(C1:C2)</f><v>3</v></c><c r="B1"><v>4</v></c><c r="C1"><v>5</v></c></row><row r="2"><c r="A2"><v>6</v></c><c r="B2"><v>7</v></c><c r="C2"><v>8</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["=SUM(C1:C2)", "=SUM(C1:C2)", "5"], ["=SUM(C1:C2)", "=SUM(C1:C2)", "8"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")
    XCTAssertEqual(clinical[0].formulas, Set([0]))
    XCTAssertTrue(clinical[1].formulas.isEmpty)
    XCTAssertEqual(clinical[1].cells[0], "6")
  }

  func testXLSXOriginalArrayFormulaFallbackRespectsExplicitAndStringCells() throws {
    let strings = Data("<sst><si><t>source</t></si></sst>".utf8)
    let rows = #"<row r="1"><c r="A1"><f t="array" ref="A1:F1">1+2</f><v>3</v></c><c r="B1"><f>4+5</f><v>9</v></c><c r="C1"><f/><v>3</v></c><c r="D1" t="s"><v>0</v></c><c r="E1" t="inlineStr"><is><t>inline</t></is></c><c r="F1" t="b"><v>1</v></c></row>"#
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)], rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["=1+2", "=4+5", "=1+2", "source", "inline", "=1+2"]])
  }

  func testXLSXOriginalEmptyArrayFormulaRemainsPresent() throws {
    let data = preflightFixture(rows: #"<row r="1"><c r="A1"><f t="array" ref="A1:B1"/><v>3</v></c><c r="B1"><v>4</v></c><c r="C1"><v>5</v></c></row>"#)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["=", "=", "5"]])
    let parsed = try GalaxySSIHealthXLSX(data, originalPreview: true).previewRows("r1")[0]
    XCTAssertEqual(parsed.formulaText[1], "")
    XCTAssertTrue(parsed.formulas.contains(1))
  }

  func testXLSXOriginalArrayRangeSupportsAbsoluteLowercaseAndLargeSparseBounds() throws {
    let data = preflightFixture(rows: #"<row r="1"><c r="A1"><f t="array" ref="$a$1:$xfd$1048576">1</f><v>1</v></c></row><row r="1048576"><c r="B1048576"><v>2</v></c></row>"#)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rowNumbers, [1, 1_048_576])
    XCTAssertEqual(sample.rows, [["=1", ""], ["", "=1"]])
    XCTAssertEqual(sample.headers.count, 2)
    XCTAssertFalse(sample.moreRows)
  }

  func testXLSXOriginalRedefinedArrayRangeUsesNewestExpressionForLaterMembers() throws {
    let rows = #"<row r="1"><c r="A1"><f t="array" ref="A1:B3">first</f><v>1</v></c><c r="B1"><v>1</v></c></row><row r="2"><c r="A2"><f t="array" ref="A1:B3">last</f><v>2</v></c><c r="B2"><v>2</v></c></row><row r="3"><c r="A3"><v>3</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["=first", "=first"], ["=last", "=last"], ["=last", ""]])
  }

  func testXLSXOriginalArrayFormulaStateDoesNotLeakBetweenWorksheetReads() throws {
    let rows = #"<row r="1"><c r="A1"><v>9</v></c></row><row r="2"><c r="A2"><f t="array" ref="A1:A3">1</f><v>1</v></c></row><row r="3"><c r="A3"><v>3</v></c></row>"#
    let data = workbookFixture(rows: rows, sheets: 2)
    let workbook = try GalaxySSIHealthXLSX(data, originalPreview: true)
    for id in ["r1", "r2", "r1"] {
      let sample = GalaxySSIHealthTableSourceSample(sheetRows: try workbook.previewRows(id), rowLimit: 20, cellLimit: 512, formulaOnly: true)
      XCTAssertEqual(sample.rows, [["9"], ["=1"], ["=1"]])
    }
  }

  func testXLSXOriginalRejectsInvalidArrayRangesWithoutChangingClinicalAdmission() throws {
    for reference in ["A2:A1", "B1:A1", "A0:B1", "A1:B1048577", "A1:B1:C1", "A$$1", "A1:", "bogus"] {
      let rows = "<row r=\"1\"><c r=\"A1\"><f t=\"array\" ref=\"" + reference + "\">1</f><v>1</v></c></row>"
      let data = preflightFixture(rows: rows)
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
      XCTAssertNoThrow(try GalaxySSIHealthXLSX(data).rows("r1"))
    }
  }

  func testXLSXOriginalArrayWithoutRangeDoesNotDeclareMembersAndSingleCellRangeWorks() throws {
    let rows = #"<row r="1"><c r="A1"><f t="array">1</f><v>1</v></c><c r="B1"><v>2</v></c><c r="C1"><f t="array" ref="C1">3</f><v>3</v></c><c r="D1"><v>4</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["=1", "2", "=3", "4"]])
  }

  func testXLSXOriginalInheritedArrayFormulaDoesNotDisplayOrClipCachedValue() throws {
    let rows = "<row r=\"1\"><c r=\"A1\"><f t=\"array\" ref=\"A1:B1\">1</f><v>1</v></c><c r=\"B1\"><v>" +
      String(repeating: "9", count: 600) + "</v></c></row>"
    let data = preflightFixture(rows: rows), original = data
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["=1", "=1"]])
    XCTAssertFalse(sample.limited)
    XCTAssertEqual(data, original)
  }

  func testXLSXOriginalRepeatedOrdinaryCachedValuesReplaceInsteadOfConcatenate() throws {
    let rows = #"<row r="1"><c r="A1"><v>1</v><v>2</v></c><c r="B1" t="str"><v>first</v><v>last</v></c><c r="C1" t="e"><v>#REF!</v><v>#N/A</v></c><c r="D1" t="b"><v>1</v><v>0</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["2", "last", "#N/A", "false"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual(clinical.cells[0], "12")
    XCTAssertEqual(clinical.cells[1], "firstlast")
    XCTAssertEqual(clinical.cells[3], "10")
  }

  func testXLSXOriginalSharedStringUsesFirstValueAndResetsBetweenCells() throws {
    let strings = Data("<sst><si><t>first</t></si><si><t>second</t></si></sst>".utf8)
    let rows = #"<row r="1"><c r="A1" t="s"><v>0</v><v>1</v></c><c r="B1" t="s"><v>1</v><v>0</v></c><c r="C1" t="s"><v/><v>x</v></c></row>"#
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)], rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["first", "second", ""]])
  }

  func testXLSXOriginalLaterSharedValueCannotRepairInvalidFirstReference() throws {
    let strings = Data("<sst><si><t>first</t></si></sst>".utf8)
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"><v>x</v><v>0</v></c></row>"#)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
  }

  func testXLSXOriginalLastInlineContainerWinsIncludingEmptyContainer() throws {
    let rows = #"<row r="1"><c r="A1" t="inlineStr"><is><t>first</t></is><is><t>last</t></is></c><c r="B1" t="inlineStr"><is><t>first</t></is><is/></c><c r="C1" t="inlineStr"><f>1+2</f><is><t>first</t></is><is><t>last</t></is></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["last", "", "=1+2"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual(clinical.cells[0], "firstlast")
    XCTAssertEqual(clinical.cells[1], "first")
  }

  func testXLSXOriginalRepeatedEmptyCachedValueClearsPriorText() throws {
    let rows = #"<row r="1"><c r="A1"><v>12</v><v/></c><c r="B1" t="str"><v>first</v><v/></c><c r="C1" t="b"><v>1</v><v/></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["", "", ""]])
    XCTAssertEqual(try GalaxySSIHealthXLSX(data).rows("r1")[0].cells[0], "12")
  }

  func testXLSXOriginalSupersededTextDoesNotTriggerDisplayedCellClipping() throws {
    let long = String(repeating: "x", count: 600)
    let rows = "<row r=\"1\"><c r=\"A1\" t=\"str\"><v>" + long +
      "</v><v>last</v></c><c r=\"B1\" t=\"inlineStr\"><is><t>" + long + "</t></is><is><t>last</t></is></c></row>"
    let data = preflightFixture(rows: rows), original = data
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["last", "last"]])
    XCTAssertFalse(sample.limited)
    XCTAssertEqual(data, original)
  }

  func testXLSXOriginalEmptyNoninlineFormulasFallBackToCachedText() throws {
    let rows = #"<row r="1"><c r="A1"><f/><v>12</v></c><c r="B1"><f/></c><c r="C1" t="b"><f/><v>1</v></c><c r="D1" t="e"><f/><v>#N/A</v></c><c r="E1" t="str"><f/><v>cached</v></c></row>"#
    let data = preflightFixture(rows: rows)
    let original = try GalaxySSIHealthXLSX(data, originalPreview: true).previewRows("r1")
    XCTAssertTrue(original[0].formulas.isEmpty)
    XCTAssertTrue(original[0].formulaText.isEmpty)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["12", "", "true", "#N/A", "cached"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual(clinical.formulas, Set(0..<5))
    XCTAssertEqual(clinical.formulaText[0], "")
  }

  func testXLSXOriginalEmptyInlineFormulaIsStillPresent() throws {
    let rows = #"<row r="1"><c r="A1" t="inlineStr"><f/><is><t>cached</t></is></c><c r="B1" t="inlineStr"><is><t>cached</t></is><f/></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["=", "="]])
    let original = try GalaxySSIHealthXLSX(data, originalPreview: true).previewRows("r1")[0]
    XCTAssertEqual(original.formulas, Set([0, 1]))
    XCTAssertEqual(original.formulaText[0], "")
  }

  func testXLSXOriginalSharedStringCellsIgnoreFormulaNodes() throws {
    let strings = Data("<sst><si><t>source</t></si></sst>".utf8)
    let rows = #"<row r="1"><c r="A1" t="s"><f>1+2</f><v>0</v></c><c r="B1" t="s"><v>0</v><f>3+4</f></c><c r="C1" t="s"><f>5+6</f><v/></c></row>"#
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)], rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["source", "source", ""]])
    let original = try GalaxySSIHealthXLSX(data, originalPreview: true).previewRows("r1")[0]
    XCTAssertTrue(original.formulas.isEmpty)
    XCTAssertTrue(original.formulaText.isEmpty)
  }

  func testXLSXOriginalLastFormulaWinsWithoutEvaluatingOrJoiningExpressions() throws {
    let rows = #"<row r="1"><c r="A1"><f>1+2</f><f><![CDATA[3+4]]></f><v>7</v></c><c r="B1"><f>1+2</f><f/><v>3</v></c><c r="C1" t="inlineStr"><f>1+2</f><f/><is><t>cached</t></is></c><c r="D1"><f> </f><v>0</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["=3+4", "3", "=", "= "]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual(clinical.formulaText[0], "1+2")
    XCTAssertEqual(clinical.formulaText[1], "1+2")
    XCTAssertEqual(clinical.formulaText[2], "1+2")
  }

  func testXLSXOriginalStringEscapesRemainLiteralWhileClinicalDecodes() throws {
    let value = "_x0041_/_x000A_/_x005F_x0042_"
    let strings = Data(("<sst><si><t>" + value + "</t></si></sst>").utf8)
    let rows = "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c>" +
      "<c r=\"B1\" t=\"inlineStr\"><is><t>" + value + "</t></is></c>" +
      "<c r=\"C1\" t=\"str\"><v>" + value + "</v></c></row>"
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)], rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [[value, value, value]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual((0..<3).map { clinical.cells[$0] ?? "" }, Array(repeating: "A/\n/_x0042_", count: 3))
  }

  func testXLSXOriginalXMLCharactersAndCDATAStillDecode() throws {
    let rows = #"<row r="1"><c r="A1" t="inlineStr"><is>before&amp;<![CDATA[<text>]]><t>_x0041_</t></is></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["before&<text>_x0041_"]])
  }

  func testXLSXOriginalInlineContainerRetainsMixedAndPhoneticText() throws {
    let rows = #"<row r="1"><c r="A1" t="inlineStr"><is>before<r><t>A</t></r>mid<rPh><t>p</t></rPh><r><t>B</t></r>after</is></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["beforeAmidpBafter"]])
    XCTAssertEqual(try GalaxySSIHealthXLSX(data).rows("r1")[0].cells[0], "ApB")
  }

  func testXLSXOriginalInlineStringIgnoresValuesOutsideContainer() throws {
    let rows = #"<row r="1"><c r="A1" t="inlineStr"><v>wrong</v><t>outside</t><is><t>inside</t></is><v>wrong</v></c><c r="B1" t="inlineStr"><v>wrong</v></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["inside", ""]])
  }

  func testXLSXOriginalAdmitsReferenceReaderCellTypes() throws {
    let rows = #"<row r="1"><c r="A1"><v>7</v></c><c r="B1" t="n"><v>8</v></c><c r="C1" t="b"><v>1</v></c><c r="D1" t="e"><v>#N/A</v></c><c r="E1" t="str"><v>cached</v></c><c r="F1" t="s"/><c r="G1" t="inlineStr"><is><t>inline</t></is></c></row>"#
    let data = preflightFixture(rows: rows)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["7", "8", "true", "#N/A", "cached", "", "inline"]])
  }

  func testXLSXOriginalRejectsUnknownTypesWithoutChangingClinicalDates() throws {
    for type in ["d", "", "N", "unknown"] {
      let rows = "<row r=\"1\"><c r=\"A1\" t=\"" + type + "\"><v>2026-11-29</v></c></row>"
      let data = preflightFixture(rows: rows)
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
      let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
      XCTAssertEqual(clinical.cells[0], "2026-11-29")
      XCTAssertEqual(clinical.isoDates.contains(0), type == "d")
    }
  }

  func testXLSXOriginalEmptySharedStringWithoutTableIsBlank() throws {
    let data = preflightFixture(rows: #"<row r="3"><c r="A3" t="s"/><c r="B3" t="s"><v/></c><c r="C3" t="s"><v></v></c></row>"#)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rowNumbers, [3])
    XCTAssertEqual(sample.rows, [["", "", ""]])
    XCTAssertFalse(sample.limited)
  }

  func testXLSXOriginalEmptySharedStringDoesNotResolveIndexZero() throws {
    let strings = Data("<sst><si><t>first</t></si></sst>".utf8)
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"/><c r="B1" t="s"><v>0</v></c><c r="C1" t="s"><v/></c></row>"#)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows,
      [["", "first", ""]])
  }

  func testXLSXOriginalNonemptyInvalidSharedStringIndexStillFails() throws {
    let strings = Data("<sst><si><t>first</t></si></sst>".utf8)
    for index in [" ", "-1", "x", "2147483648", "-2147483649", "999999999999999999999999999999"] {
      let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
        rows: "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>" + index + "</v></c></row>")
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
    }
    let missing = preflightFixture(rows: #"<row r="1"><c r="A1" t="s"><v>x</v></c></row>"#)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(missing, fileExtension: "xlsx"))
  }

  func testXLSXOriginalMissingSharedStringTableUsesBlankForValidIntegerReferences() throws {
    for reference in ["0", "-1", "+01", "2147483647", "-2147483648"] {
      let data = preflightFixture(rows: "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>" + reference + "</v></c></row>")
      XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [[""]])
      XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1"))
    }
  }

  func testXLSXOriginalSharedStringTableExhaustionIsBlankWithoutPaddingAllocation() throws {
    let strings = Data("<sst><si><t>first</t></si></sst>".utf8)
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"><v>1</v></c><c r="B1" t="s"><v>2147483647</v></c><c r="C1" t="s"><v>+00</v></c></row>"#)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["", "", "first"]])
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1"))
  }

  func testClinicalEmptySharedStringRejectionRemainsUnchanged() throws {
    for cell in [#"<c r="A1" t="s"/>"#, #"<c r="A1" t="s"><v/></c>"#] {
      let data = preflightFixture(rows: "<row r=\"1\">" + cell + "</row>")
      XCTAssertNoThrow(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
      XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1"))
    }
  }

  func testJSONPreviewLayoutAndLookaheadStatus() throws {
    let object = try GalaxySSIHealthStructuredOriginal.read(Data(#"{"a":1}"#.utf8), fileExtension: "json")
    XCTAssertEqual(object.sample.layout, .jsonObject)
    XCTAssertFalse(object.sample.moreRows)
    let array = "[" + (0..<21).map(String.init).joined(separator: ",") + "]"
    let values = try GalaxySSIHealthStructuredOriginal.read(Data(array.utf8), fileExtension: "json")
    XCTAssertEqual(values.sample.layout, .jsonValues)
    XCTAssertTrue(values.sample.moreRows)
    XCTAssertFalse(values.sample.columnsClipped)
  }

  func testCSVLookaheadDoesNotWidenDisplayedColumns() throws {
    let csv = Array(repeating: "a,b", count: 20).joined(separator: "\n") + "\n" +
      Array(repeating: "c", count: 13).joined(separator: ",")
    let preview = try GalaxySSIHealthStructuredOriginal.read(Data(csv.utf8), fileExtension: "csv")
    XCTAssertEqual(preview.sample.headers.count, 2)
    XCTAssertTrue(preview.sample.moreRows)
    XCTAssertFalse(preview.sample.columnsClipped)
  }

  func testJSONPreservesRawNumbersOrderAndNestedDelimiters() throws {
    let data = Data(#"{"id":12345678901234567890123456789012345678901234567890,"n":1.2300e+04,"nested":{"s":"a,b:c","a":[1,2]},"flag":true}"#.utf8)
    let result = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json")
    XCTAssertEqual(result.sample.rows.map { $0[0] }, ["id", "n", "nested", "flag"])
    XCTAssertEqual(result.sample.rows[0][1], "12345678901234567890123456789012345678901234567890")
    XCTAssertEqual(result.sample.rows[1][1], "1.2300e+04")
    XCTAssertEqual(result.sample.rows[2][1], "{\"s\": \"a,b:c\", \"a\": [\u{2026}]}")
    XCTAssertEqual(result.sample.rows[3][1], "true")
  }

  func testJSONScalarArrayEmptyAndMalformedRoots() throws {
    for scalar in ["null", "true", #""a,b:c\"d""#, "-0.00e-2"] {
      let result = try GalaxySSIHealthStructuredOriginal.read(Data(scalar.utf8), fileExtension: "json")
      XCTAssertEqual(result.sample.rows, [[scalar]])
    }
    let array = "[" + (0..<22).map(String.init).joined(separator: ",") + "]"
    let result = try GalaxySSIHealthStructuredOriginal.read(Data(array.utf8), fileExtension: "json")
    XCTAssertEqual(result.sample.rows.count, 20)
    XCTAssertTrue(result.sample.limited)
    for empty in ["[]", "{}"] {
      XCTAssertTrue(try GalaxySSIHealthStructuredOriginal.read(Data(empty.utf8), fileExtension: "json").sample.rows.isEmpty)
    }
    for malformed in ["[1,]", "{\"x\":}", "null trailing"] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(malformed.utf8), fileExtension: "json"))
    }
  }

  func testCSVPreviewIsNotClinicalMappingAndRetainsQuotedRecords() throws {
    let data = Data((0..<600).map { "item\($0)" }.joined(separator: "\r\n").utf8)
    let result = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv")
    XCTAssertEqual(result.sample.rows.count, 20)
    XCTAssertEqual(result.sample.rows[0], ["item0"])
    XCTAssertTrue(result.sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthTableImport.parse(data, json: false))
    let quoted = Data("a,\"b\r\nc\",\"d\"\"e\"\r\n".utf8)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(quoted, fileExtension: "csv").sample.rows,
      [["a", "b\r\nc", "d\"e"]])
  }

  func testWorksheetPreviewDoesNotRequireClinicalColumnOrRowLimits() throws {
    let rows = (1...600).map { "<row r=\"\($0)\"><c r=\"A\($0)\"><v>\($0)</v></c><c r=\"N\($0)\"><v>9</v></c></row>" }.joined()
    let xml = [
      "xl/workbook.xml": #"<workbook xmlns:r="urn:test"><sheets><sheet name="Synthetic" r:id="r1"/></sheets></workbook>"#,
      "xl/_rels/workbook.xml.rels": #"<Relationships><Relationship Id="r1" Type="urn:test/worksheet" Target="worksheets/sheet1.xml"/></Relationships>"#,
      "xl/worksheets/sheet1.xml": "<worksheet><sheetData>" + rows + "</sheetData></worksheet>"
    ]
    let data = AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: xml.map { .init(path: $0.key, data: Data($0.value.utf8)) })
    let result = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx")
    XCTAssertEqual(result.sheetID, "r1")
    XCTAssertEqual(result.sample.rows.count, 20)
    XCTAssertEqual(result.sample.rowNumbers, Array(1...20))
    XCTAssertTrue(result.sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1"))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx", sheetID: "missing"))
  }

  func testUnsupportedAndOversizedSourcesFailClosed() throws {
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data("x".utf8), fileExtension: "exe"))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(repeating: 32,
      count: GalaxySSIHealthStructuredText.maximumBytes + 1), fileExtension: "csv"))
    for bom in [[UInt8(0xef), 0xbb, 0xbf], [0xff, 0xfe], [0xfe, 0xff]] {
      let sample = try GalaxySSIHealthStructuredOriginal.read(Data(bom), fileExtension: "csv").sample
      XCTAssertTrue(sample.rows.isEmpty)
      XCTAssertFalse(sample.limited)
    }
  }

  func testUnicodeCombiningSequencesCannotBypassCellBudget() throws {
    let text = "a" + String(repeating: "\u{0301}", count: 20_000)
    let data = try JSONEncoder().encode(text)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
    XCTAssertTrue(sample.limited)
    XCTAssertEqual(sample.rows[0][0].utf16.count, 512)
    let sheet: [GalaxySSIHealthXLSX.SheetRow] = [
      .init(number: 1, cells: [0: text], formulas: [], isoDates: [], formulaText: [:])
    ]
    let worksheet = GalaxySSIHealthTableSourceSample(sheetRows: sheet, rowLimit: 20, cellLimit: 512)
    XCTAssertTrue(worksheet.limited)
    XCTAssertEqual(worksheet.rows[0][0].utf16.count, 512)
  }

  func testTwoMiBTextBudgetDoesNotRaiseClinicalImportBudget() throws {
    let data = Data(("value,time\n1,now\n" + String(repeating: "x\n", count: 600_000)).utf8)
    XCTAssertGreaterThan(data.count, GalaxySSIHealthTableImport.maximumBytes)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
    XCTAssertEqual(sample.rows.count, 20)
    XCTAssertTrue(sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthTableImport.parse(data, json: false))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(
      Data(repeating: 32, count: GalaxySSIHealthStructuredText.maximumBytes + 1), fileExtension: "json"))
  }

  func testDetectedCSVDelimitersAndUTF16CellLimits() throws {
    for delimiter in [",", ";", "\t"] {
      let data = Data(("value" + delimiter + "notes\r\n\"12\"" + delimiter + "\"a,b;c\tline\"\r\n").utf8)
      let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
      XCTAssertEqual(sample.rows, [["value", "notes"], ["12", "a,b;c\tline"]])
    }
    let cell = String(repeating: "\u{4e2d}", count: 16_384)
    let data = Data((cell + ",ok\n").utf8)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
    XCTAssertEqual(sample.rows[0][0].utf16.count, 512)
    XCTAssertTrue(sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthTableImport.parse(data, json: false))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data((cell + "x,ok\n").utf8), fileExtension: "csv"))
    let wide = Array(repeating: "x", count: 257).joined(separator: ",")
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(wide.utf8), fileExtension: "csv"))
    let beyondProbe = String(repeating: ",", count: 16_384)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(beyondProbe.utf8), fileExtension: "csv"))
  }

  func testBOMTextDecodingAndMalformedRejection() throws {
    let json = #"{"escaped":"\u0061","nested":{"a":[1],"b":{"c":1}}}"#
    let expected = try GalaxySSIHealthStructuredOriginal.read(Data(json.utf8), fileExtension: "json").sample.rows
    let encodings: [(String.Encoding, [UInt8])] = [(.utf8, [0xef, 0xbb, 0xbf]),
      (.utf16LittleEndian, [0xff, 0xfe]), (.utf16BigEndian, [0xfe, 0xff])]
    for (encoding, prefix) in encodings {
      var encoded = Data(prefix)
      encoded.append(try XCTUnwrap(json.data(using: encoding)))
      XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(encoded, fileExtension: "json").sample.rows, expected)
      var csv = Data(prefix)
      csv.append(try XCTUnwrap("a;b\n\"x\";\"\u{1f642}\"".data(using: encoding)))
      XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(csv, fileExtension: "csv").sample.rows,
        [["a", "b"], ["x", "\u{1f642}"]])
    }
    let invalidInputs: [[UInt8]] = [[0xff, 0xfe, 0x00], [0xff, 0xfe, 0x00, 0xd8], [0xef, 0xbb, 0xbf, 0xff]]
    for invalid in invalidInputs {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredText.decode(Data(invalid)))
    }
  }

  func testJSONSixFieldSummariesDoNotExpandNestedContainers() throws {
    let data = Data(#"[{"a":1,"b":2,"c":3,"d":4,"e":5,"f":6,"g":7},{"nested":{"x":1},"array":[1,2]},[1,2]]"#.utf8)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
    XCTAssertEqual(sample.rows[0][0], "{\"a\": 1, \"b\": 2, \"c\": 3, \"d\": 4, \"e\": 5, \"f\": 6, \u{2026}}")
    XCTAssertEqual(sample.rows[1][0], "{\"nested\": {\u{2026}}, \"array\": [\u{2026}]}")
    XCTAssertEqual(sample.rows[2][0], "[\u{2026}]")
    XCTAssertTrue(sample.limited)
    let url = try GalaxySSIHealthStructuredOriginal.read(Data(#""https://example.test/a/b""#.utf8), fileExtension: "json")
    XCTAssertEqual(url.sample.rows[0][0], #""https:\/\/example.test\/a\/b""#)
  }

  func testJSONNumericLexemesDoNotRequireMachineNumberRange() throws {
    let values = ["1e99999", "-1E-99999", "-0", "0.123456789012345678901234567890123456789",
      "9007199254740993", String(repeating: "9", count: 2_048)]
    for value in values {
      let sample = try GalaxySSIHealthStructuredOriginal.read(Data(value.utf8), fileExtension: "json").sample
      let expected = value.count > 512 ? String(value.prefix(511)) + "\u{2026}" : value
      XCTAssertEqual(sample.rows, [[expected]])
      XCTAssertEqual(sample.limited, value.count > 512)
    }
    let nested = Data(#"{"n":1e99999,"object":{"v":-1E-99999},"array":[1e99999]}"#.utf8)
    let sample = try GalaxySSIHealthStructuredOriginal.read(nested, fileExtension: "json").sample
    XCTAssertEqual(sample.rows[0], ["n", "1e99999"])
    XCTAssertEqual(sample.rows[1], ["object", "{\"v\": -1E-99999}"])
  }

  func testJSONNumericMaskNeverRewritesPreviewValuesOrStringKeys() throws {
    let data = Data(#"[0,-0,1e99999,"01",true,false,null]"#.utf8)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
    XCTAssertEqual(sample.rows, ["0", "-0", "1e99999", "\"01\"", "true", "false", "null"].map { [$0] })
    let keys = try GalaxySSIHealthStructuredOriginal.read(Data(#"{"123":4,"1e99999":5}"#.utf8), fileExtension: "json")
    XCTAssertEqual(keys.sample.rows, [["123", "4"], ["1e99999", "5"]])
    let strings = Data(#"["01","NaN","{1:2}","trailing,]","1e99999"]"#.utf8)
    let previews = try GalaxySSIHealthStructuredOriginal.read(strings, fileExtension: "json").sample.rows
    XCTAssertEqual(previews, ["\"01\"", "\"NaN\"", "\"{1:2}\"", "\"trailing,]\"", "\"1e99999\""].map { [$0] })
  }

  func testJSONNumericAndStructuralErrorsCannotBeRepairedByMasking() {
    for invalid in ["01", "-01", "+1", ".1", "1.", "1e", "1e+", "--1", "0x10", "NaN", "Infinity",
      "-Infinity", "1true", "True", "nul", "undefined", "{1:2}", "{0:true}", "{\"ok\":0,2:3}", "[{1:2}]",
      "[1,]", "{\"x\":1,}", "[\"value,\",]", "{true:1}", "{null:1}", "{\"x\" 1}", "[1 2]",
      "true false", "[1,,2]", "{\"x\":}", "\"bad\nstring\""] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(invalid.utf8), fileExtension: "json"), invalid)
    }
  }

  func testJSONWhitespaceDocumentsUseOnlyJSONWhitespace() throws {
    for empty in [" ", " \t\r\n"] {
      let sample = try GalaxySSIHealthStructuredOriginal.read(Data(empty.utf8), fileExtension: "json").sample
      XCTAssertTrue(sample.rows.isEmpty)
      XCTAssertFalse(sample.limited)
    }
    let encodings: [(String.Encoding, [UInt8])] = [(.utf16LittleEndian, [0xff, 0xfe]), (.utf16BigEndian, [0xfe, 0xff])]
    for (encoding, prefix) in encodings {
      var data = Data(prefix)
      data.append(try XCTUnwrap(" \r\n".data(using: encoding)))
      XCTAssertTrue(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample.rows.isEmpty)
    }
    XCTAssertTrue(try GalaxySSIHealthStructuredOriginal.read(Data([0xef, 0xbb, 0xbf]), fileExtension: "json").sample.rows.isEmpty)
    for invalid in ["\u{00a0}null", "null\u{00a0}", "[\u{000b}1]", "null\u{000c}"] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(invalid.utf8), fileExtension: "json"))
    }
    let quoted = try GalaxySSIHealthStructuredOriginal.read(Data("\"a\u{00a0}b\"".utf8), fileExtension: "json")
    XCTAssertEqual(quoted.sample.rows, [["\"a\u{00a0}b\""]])
  }

  func testDenseIntegerArrayKeepsOriginalSampleLexemes() throws {
    let value = "12345678901234567890"
    let data = Data(("[" + Array(repeating: value, count: 10_000).joined(separator: ",") + "]").utf8)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
    XCTAssertEqual(sample.rows, Array(repeating: [value], count: 20))
    XCTAssertTrue(sample.limited)
  }

  func testPreviewWorksheetNameBoundsDoNotChangeClinicalMetadata() throws {
    let name = String(repeating: "n", count: 150)
    let data = workbook(name: name)
    XCTAssertEqual(try GalaxySSIHealthXLSX(data).sheets.first?.name.count, 120)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sheets.first?.name, name)
    let combined = "a" + String(repeating: "\u{0301}", count: 200)
    XCTAssertEqual(combined.count, 1)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(workbook(name: combined), fileExtension: "xlsx"))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(workbook(name: "   "), fileExtension: "xlsx"))
  }

  private func workbook(name: String) -> Data {
    let xml = [
      "xl/workbook.xml": "<workbook xmlns:r=\"urn:test\"><sheets><sheet name=\"" + name + "\" r:id=\"r1\"/></sheets></workbook>",
      "xl/_rels/workbook.xml.rels": #"<Relationships><Relationship Id="r1" Type="urn:test/worksheet" Target="worksheets/sheet1.xml"/></Relationships>"#,
      "xl/worksheets/sheet1.xml": #"<worksheet><sheetData><row r="1"><c r="A1"><v>1</v></c></row></sheetData></worksheet>"#
    ]
    return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: xml.map { .init(path: $0.key, data: Data($0.value.utf8)) })
  }

  @MainActor
  func testRawStorageDoesNotCreateMeasurementsOrRecognitionJobs() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = StructuredOriginalSecrets(), file = root.appendingPathComponent("records")
    let records = GalaxySSIHealthRecords(owner: "structured-fixture", secrets: secrets, isolatedFile: file)
    let store = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: root,
      restoreRecordsFile: file)
    let data = Data(#"{"arbitrary":"not a measurement"}"#.utf8)
    try store.store(data, name: String(repeating: "x", count: 200) + ".json")
    let original = try XCTUnwrap(store.list().originals.first)
    XCTAssertEqual(original.kind, .structured)
    XCTAssertEqual(original.fileExtension, "json")
    XCTAssertEqual(try store.read(original), data)
    try GalaxySSIHealthOriginalStore.validateRestoreOriginal(original, data: data)
    XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.validateRestoreOriginal(original, data: Data("{}".utf8)))
    XCTAssertTrue(try records.load().current.isEmpty)
    XCTAssertTrue(try records.load().tableBatches?.isEmpty ?? true)
    XCTAssertThrowsError(try records.enqueueRecognition(original: original, pageCount: 1))
    XCTAssertThrowsError(try GalaxySSIHealthRecognitionJobs.process(data, kind: .structured, page: 0))
    XCTAssertTrue(try store.withRestoreLease { try store.visitOriginals(after: nil, limit: 10, lease: $0) }.isEmpty)
    XCTAssertFalse(try store.prepareExport([original]).0.isEmpty)
    let reopened = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: root,
      restoreRecordsFile: file)
    XCTAssertEqual(try reopened.read(original), data)
  }

  @MainActor
  func testOpaqueOriginalCanExceedPreviewBudgetWithoutLosingBytes() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = StructuredOriginalSecrets(), file = root.appendingPathComponent("records")
    let records = GalaxySSIHealthRecords(owner: "opaque-fixture", secrets: secrets, isolatedFile: file)
    let store = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: root, restoreRecordsFile: file)
    let data = Data(("[]" + String(repeating: " ", count: GalaxySSIHealthStructuredText.maximumBytes)).utf8)
    try store.store(data, name: "larger-than-preview.json")
    let original = try XCTUnwrap(store.list().originals.first)
    XCTAssertEqual(original.kind, .structured)
    XCTAssertEqual(try store.read(original), data)
    try GalaxySSIHealthOriginalStore.validateRestoreOriginal(original, data: data)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json"))
    let (zip, attempt) = try store.prepareExport([original])
    XCTAssertEqual(try store.readShareArtifact(attempt), zip)
    XCTAssertTrue(try records.load().current.isEmpty)
    XCTAssertThrowsError(try records.enqueueRecognition(original: original, pageCount: 1))
  }

  @MainActor
  func testUnpreviewableOriginalsSurviveEncryptedBackupRestore() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let source = root.appendingPathComponent("source"), target = root.appendingPathComponent("target")
    for folder in [source, target] { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
    let secrets = StructuredOriginalSecrets()
    let records = GalaxySSIHealthRecords(owner: "opaque-fixture", secrets: secrets, isolatedFile: source.appendingPathComponent("records"))
    let destination = GalaxySSIHealthRecords(owner: records.owner, secrets: secrets, isolatedFile: target.appendingPathComponent("records"))
    let store = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: source, restoreRecordsFile: records.isolatedFile)
    let restored = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: target, restoreRecordsFile: destination.isolatedFile)
    let documents: [(String, Data)] = [("broken.json", Data(#"{"broken":}"#.utf8)),
      ("unsupported.xlsx", Data("not an Office package".utf8)), ("binary.csv", Data([0xff, 0x00, 0xfe]))]
    for (name, data) in documents {
      try store.store(data, name: name)
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: URL(fileURLWithPath: name).pathExtension))
    }
    let plan = try GalaxySSIHealthPortableBackup.plan(records: records, originals: store)
    let (plain, summary) = try GalaxySSIHealthPortableBackup.prepare(plan, records: records, originals: store)
    XCTAssertEqual(summary.originals, 3)
    XCTAssertEqual(summary.readings, 0)
    XCTAssertEqual(summary.tables, 0)
    let package = try GalaxySSIHealthPortableBackup.seal(plain, password: "opaque-fixture-password")
    let input = try GalaxySSIHealthPortableBackup.unlock(package, password: "opaque-fixture-password")
    let preview = try GalaxySSIHealthPortableBackup.previewRestore(input, records: destination, originals: restored)
    XCTAssertEqual(preview.originals, 3)
    XCTAssertEqual(preview.missing, 0)
    try GalaxySSIHealthPortableBackup.restore(input, expected: preview, records: destination, originals: restored)
    for (name, data) in documents {
      let item = try XCTUnwrap(restored.list().originals.first { $0.name == name })
      XCTAssertEqual(item.kind, .structured)
      XCTAssertEqual(try restored.read(item), data)
    }
    XCTAssertTrue(try destination.load().current.isEmpty)
    XCTAssertTrue(try destination.load().tableBatches?.isEmpty ?? true)
    XCTAssertTrue(try destination.load().recognitionJobs?.isEmpty ?? true)
  }

  @MainActor
  func testOpaqueRestoreStillRejectsTamperedMetadataAndPayloadBounds() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "opaque-fixture", secrets: StructuredOriginalSecrets(), fixtureDirectory: root)
    let data = Data("unpreviewable".utf8)
    try store.store(data, name: "opaque.json")
    let original = try XCTUnwrap(store.list().originals.first)
    let encoded = try JSONEncoder().encode(original)
    let object = try JSONSerialization.jsonObject(with: encoded)
    let fields = try XCTUnwrap(object as? [String: Any])
    let changes: [String: Any] = ["fileExtension": "exe", "kind": "image", "bytes": original.bytes + 1,
      "sha256": String(repeating: "0", count: 64)]
    for (field, value) in changes {
      var changed = fields
      changed[field] = value
      let metadata = try JSONDecoder().decode(GalaxySSIHealthOriginalStore.Original.self,
        from: JSONSerialization.data(withJSONObject: changed))
      XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.validateRestoreOriginal(metadata, data: data))
    }
    XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.validateRestoreOriginal(original, data: Data()))
    XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.validateRestoreOriginal(original,
      data: Data(repeating: 32, count: GalaxySSIHealthOriginalStore.maximumStructuredFileBytes + 1)))
  }

  @MainActor
  func testOpaqueStorageKeepsTypedFileAndTypeLimits() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "opaque-fixture", secrets: StructuredOriginalSecrets(), fixtureDirectory: root)
    XCTAssertThrowsError(try store.store(Data(), name: "empty.json"))
    XCTAssertThrowsError(try store.store(Data("opaque".utf8), name: "unknown.exe"))
    XCTAssertThrowsError(try store.store(Data(repeating: 32,
      count: GalaxySSIHealthOriginalStore.maximumStructuredFileBytes + 1), name: "oversized.csv"))
    XCTAssertTrue(try store.list().originals.isEmpty)
  }

  func testLargeCSVUsesCompleteLookaheadBeforeUnselectedInvalidTail() throws {
    let prefix = (0..<21).map { "row\($0);value\($0)\n" }.joined()
    var data = Data(prefix.utf8)
    data.append(Data(repeating: 0xff, count: GalaxySSIHealthStructuredText.maximumBytes))
    let original = data
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
    XCTAssertEqual(sample.rows.count, 20)
    XCTAssertEqual(sample.rows[0], ["row0", "value0"])
    XCTAssertEqual(sample.rows[19], ["row19", "value19"])
    XCTAssertTrue(sample.limited)
    XCTAssertEqual(data, original)
    XCTAssertThrowsError(try GalaxySSIHealthTableImport.parse(data, json: false))
  }

  func testLargeUTF16CSVPreservesSelectedBOMAndSurrogateCells() throws {
    let prefix = "a;b\r\n\"x\";\"\u{feff}\u{1f642}\"\r\n" + (2..<21).map { "r\($0);v\($0)\r\n" }.joined()
    let encodings: [(String.Encoding, [UInt8])] = [(.utf16LittleEndian, [0xff, 0xfe]), (.utf16BigEndian, [0xfe, 0xff])]
    for (encoding, bom) in encodings {
      var data = Data(bom)
      data.append(try XCTUnwrap(prefix.data(using: encoding)))
      data.append(Data(repeating: 0xff, count: GalaxySSIHealthStructuredText.maximumBytes + 1))
      let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
      XCTAssertEqual(sample.rows.count, 20)
      XCTAssertEqual(sample.rows[1], ["x", "\u{feff}\u{1f642}"])
      XCTAssertTrue(sample.limited)
    }
  }

  func testCSVReadBudgetCannotBecomeSyntheticEndOfFile() throws {
    var input = try GalaxySSIHealthCSVInput(Data("a,b\nmore".utf8), budget: 4, allowsUTF16: true)
    XCTAssertEqual(try input.next(), 97)
    XCTAssertEqual(try input.next(), 44)
    XCTAssertEqual(try input.next(), 98)
    XCTAssertEqual(try input.next(), 10)
    XCTAssertThrowsError(try input.next())
    var utf16 = try GalaxySSIHealthCSVInput(Data([0xff, 0xfe, 97, 0, 98, 0]), budget: 3, allowsUTF16: true)
    XCTAssertThrowsError(try utf16.next())
    let cell = String(repeating: "a", count: 10_000)
    let row = Array(repeating: cell, count: 12).joined(separator: ",") + "\n"
    let data = Data(String(repeating: row, count: 21).utf8)
    XCTAssertGreaterThan(data.count, GalaxySSIHealthStructuredText.maximumBytes)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv"))
  }

  func testSelectedCSVFieldsAndLookaheadRequireValidEncoding() throws {
    for invalid in [Data([0xff, 10]), Data([0xff, 0xfe, 0x00, 0xd8, 10, 0]), Data([0xff, 0xfe, 97])] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(invalid, fileExtension: "csv"))
    }
    var lookahead = Data(String(repeating: "a,b\n", count: 20).utf8)
    lookahead.append(contentsOf: [0xff, 10])
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(lookahead, fileExtension: "csv"))
    let data = Data("value,time\n\"a\"\"b\",\"line\r\ntext\"".utf8)
    let table = try GalaxySSIHealthTableImport.parse(data, json: false)
    XCTAssertEqual(table.headers, ["value", "time"])
    XCTAssertEqual(table.rows, [["a\"b", "line\r\ntext"]])
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
    XCTAssertEqual(sample.rows[1], ["a\"b", "line\r\ntext"])
  }

  @MainActor
  func testStoredLargeCSVCanPreviewWithoutChangingItsSource() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "csv-window-fixture", secrets: StructuredOriginalSecrets(), fixtureDirectory: root)
    var data = Data(String(repeating: "a,b\n", count: 21).utf8)
    data.append(Data(repeating: 32, count: GalaxySSIHealthStructuredText.maximumBytes))
    try store.store(data, name: "large.csv")
    let item = try XCTUnwrap(store.list().originals.first)
    let saved = try store.read(item)
    XCTAssertEqual(saved, data)
    let sample = try GalaxySSIHealthStructuredOriginal.read(saved, fileExtension: item.fileExtension).sample
    XCTAssertEqual(sample.rows.count, 20)
    XCTAssertTrue(sample.limited)
    XCTAssertEqual(try store.read(item), data)
  }

  func testXLSXOriginalPreviewBudgetIsSeparateFromClinicalImport() throws {
    let data = workbookFixture(rows: #"<row r="3"><c r="A3" t="inlineStr"><is><t>source</t></is></c></row>"#,
      padding: GalaxySSIHealthTableImport.maximumBytes + 1)
    XCTAssertGreaterThan(data.count, GalaxySSIHealthTableImport.maximumBytes)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["source"]])
    XCTAssertEqual(sample.rowNumbers, [3])
    XCTAssertFalse(sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(repeating: 0,
      count: GalaxySSIHealthXLSX.maximumPreviewBytes + 1), fileExtension: "xlsx"))
  }

  func testXLSXOriginalPreviewSupports256SelectableSheets() throws {
    let data = workbookFixture(rows: #"<row r="1"><c r="A1"><v>9</v></c></row>"#, sheets: 256)
    let preview = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx", sheetID: "r256")
    XCTAssertEqual(preview.sheets.count, 256)
    XCTAssertEqual(preview.sheets.last?.name, "Sheet 256")
    XCTAssertEqual(preview.sheetID, "r256")
    XCTAssertEqual(preview.sample.rows, [["9"]])
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data))
    XCTAssertEqual(try GalaxySSIHealthXLSX(workbookFixture(rows: "", sheets: 64)).sheets.count, 64)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(workbookFixture(rows: "", sheets: 257),
      fileExtension: "xlsx"))
  }

  func testXLSXOriginalPreviewRetainsEmptyPhysicalRowsAndLookahead() throws {
    let rows = (1...21).map { "<row r=\"\($0 * 3)\"/>" }.joined()
    let data = workbookFixture(rows: rows)
    let preview = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx")
    XCTAssertEqual(preview.sample.rows.count, 20)
    XCTAssertEqual(preview.sample.rowNumbers, (1...20).map { $0 * 3 })
    XCTAssertTrue(preview.sample.rows.allSatisfy { $0.isEmpty })
    XCTAssertTrue(preview.sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1"))
    XCTAssertTrue(try GalaxySSIHealthStructuredOriginal.read(workbookFixture(rows: ""),
      fileExtension: "xlsx").sample.rows.isEmpty)
  }

  func testXLSXOriginalPreviewShowsFormulaInsteadOfCachedResultAndKeepsErrors() throws {
    let rows = #"<row r="1"><c r="A1"><f>1+60</f><v>61</v></c><c r="B1" t="e"><v>#DIV/0!</v></c><c r="C1"><f/><v>12</v></c></row>"#
    let data = workbookFixture(rows: rows)
    let original = data
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["=1+60", "#DIV/0!", "12"]])
    let clinicalRows = try GalaxySSIHealthXLSX(data).rows("r1")
    XCTAssertEqual(clinicalRows[0].cells[0], "61")
    XCTAssertNil(clinicalRows[0].cells[1])
    let legacy = GalaxySSIHealthTableSourceSample(sheetRows: clinicalRows, rowLimit: 20, cellLimit: 512)
    XCTAssertEqual(legacy.rows, [["=1+60\n61", "", "12"]])
    XCTAssertEqual(data, original)
  }

  func testXLSXFormulaOnlyClippingIgnoresUnshownCache() {
    let rows: [GalaxySSIHealthXLSX.SheetRow] = [
      .init(number: 1, cells: [0: String(repeating: "9", count: 600)], formulas: [0], isoDates: [], formulaText: [0: "1"]),
      .init(number: 2, cells: [0: "0"], formulas: [0], isoDates: [], formulaText: [0: String(repeating: "x", count: 512)])
    ]
    let short = GalaxySSIHealthTableSourceSample(sheetRows: Array(rows.prefix(1)), rowLimit: 20,
      cellLimit: 512, formulaOnly: true)
    XCTAssertEqual(short.rows, [["=1"]])
    XCTAssertFalse(short.limited)
    let long = GalaxySSIHealthTableSourceSample(sheetRows: Array(rows.suffix(1)), rowLimit: 20,
      cellLimit: 512, formulaOnly: true)
    XCTAssertTrue(long.limited)
    XCTAssertEqual(long.rows[0][0].utf16.count, 512)
    XCTAssertTrue(long.rows[0][0].hasSuffix("\u{2026}"))
  }

  func testXLSXPreviewColumnBoundDoesNotBecomeClinicalBound() throws {
    let allowed = workbookFixture(rows: #"<row r="1"><c r="IV1"><v>5</v></c></row>"#)
    let preview = try GalaxySSIHealthStructuredOriginal.read(allowed, fileExtension: "xlsx").sample
    XCTAssertEqual(preview.headers.count, 12)
    XCTAssertTrue(preview.limited)
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(allowed).rows("r1"))
    let beyond = workbookFixture(rows: #"<row r="1"><c r="IW1"><v>5</v></c></row>"#)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(beyond, fileExtension: "xlsx"))
  }

  func testStructuredAndReportFileBudgetsRemainDistinct() {
    XCTAssertEqual(GalaxySSIHealthOriginalStore.maximumFileBytes, 16 * 1024 * 1024)
    XCTAssertEqual(GalaxySSIHealthOriginalStore.maximumStructuredFileBytes, 64 * 1024 * 1024)
    XCTAssertEqual(GalaxySSIHealthOriginalStore.maximumBytes(for: .image), 16 * 1024 * 1024)
    XCTAssertEqual(GalaxySSIHealthOriginalStore.maximumBytes(for: .pdf), 16 * 1024 * 1024)
    XCTAssertEqual(GalaxySSIHealthOriginalStore.maximumBytes(for: .structured), 64 * 1024 * 1024)
    XCTAssertEqual(GalaxySSIHealthPortableBackup.maximumFileBytes, 96 * 1024 * 1024)
  }

  @MainActor
  func testLargeStructuredFileImportReopensAndExportsExactBytes() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root.appendingPathComponent("originals"), withIntermediateDirectories: true)
    let secrets = StructuredOriginalSecrets()
    let store = GalaxySSIHealthOriginalStore(owner: "large-original-fixture", secrets: secrets,
      fixtureDirectory: root.appendingPathComponent("originals"))
    var data = Data(repeating: 32, count: GalaxySSIHealthOriginalStore.maximumFileBytes + 1)
    let prefix = Data(String(repeating: "a,b\n", count: 21).utf8)
    data.replaceSubrange(0..<prefix.count, with: prefix)
    let source = root.appendingPathComponent("large.CSV")
    try data.write(to: source)
    try store.importFile(source)
    let item = try XCTUnwrap(store.list().originals.first)
    XCTAssertEqual(item.kind, .structured)
    XCTAssertEqual(item.fileExtension, "csv")
    XCTAssertEqual(item.bytes, data.count)
    let reopened = GalaxySSIHealthOriginalStore(owner: store.owner, secrets: secrets, fixtureDirectory: store.fixtureDirectory)
    XCTAssertEqual(try reopened.read(item), data)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "csv").sample
    XCTAssertEqual(sample.rows.count, 20)
    XCTAssertTrue(sample.limited)
    let (zip, attempt) = try reopened.prepareExport([item])
    XCTAssertEqual(try reopened.readShareArtifact(attempt), zip)
    let scoped = try reopened.stageScopedExport(data)
    defer { scoped.discard() }
    XCTAssertEqual(try scoped.read(), data)
  }

  @MainActor
  func testLargeStructuredEncryptedBackupRestoreCrossesFormerLimits() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let source = root.appendingPathComponent("source"), target = root.appendingPathComponent("target")
    for folder in [source, target] { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
    let secrets = StructuredOriginalSecrets()
    let records = GalaxySSIHealthRecords(owner: "large-backup-fixture", secrets: secrets, isolatedFile: source.appendingPathComponent("records"))
    let destination = GalaxySSIHealthRecords(owner: records.owner, secrets: secrets, isolatedFile: target.appendingPathComponent("records"))
    let store = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: source, restoreRecordsFile: records.isolatedFile)
    let restored = GalaxySSIHealthOriginalStore(owner: records.owner, secrets: secrets, fixtureDirectory: target, restoreRecordsFile: destination.isolatedFile)
    let data = Data(repeating: 32, count: 37 * 1024 * 1024)
    try store.store(data, name: "opaque.json")
    let original = try XCTUnwrap(store.list().originals.first)
    let plan = try GalaxySSIHealthPortableBackup.plan(records: records, originals: store)
    XCTAssertEqual(plan.summary.estimatedBytes, data.count)
    let (plain, summary) = try GalaxySSIHealthPortableBackup.prepare(plan, records: records, originals: store)
    XCTAssertEqual(summary.originals, 1)
    XCTAssertEqual(summary.missing, 0)
    XCTAssertGreaterThan(plain.count, 48 * 1024 * 1024)
    let package = try GalaxySSIHealthPortableBackup.seal(plain, password: "large-backup-fixture")
    let input = try GalaxySSIHealthPortableBackup.unlock(package, password: "large-backup-fixture")
    let preview = try GalaxySSIHealthPortableBackup.previewRestore(input, records: destination, originals: restored)
    try GalaxySSIHealthPortableBackup.restore(input, expected: preview, records: destination, originals: restored)
    let item = try XCTUnwrap(restored.list().originals.first)
    XCTAssertEqual(item, original)
    XCTAssertEqual(try restored.read(item), data)
    XCTAssertTrue(try destination.load().current.isEmpty)
    XCTAssertTrue(try destination.load().recognitionJobs?.isEmpty ?? true)
  }

  @MainActor
  func testRestoreCannotUseStructuredBudgetForNativeReportKind() throws {
    let data = Data(repeating: 32, count: GalaxySSIHealthOriginalStore.maximumFileBytes + 1)
    let hash = GalaxySSIHealthTableImport.digest(data)
    for kind in GalaxySSIHealthOriginalStore.Kind.allCases {
      let item = GalaxySSIHealthOriginalStore.Original(id: UUID(), name: "budget.csv", kind: kind,
        fileExtension: "csv", importedAt: Date(), bytes: data.count, sha256: hash)
      if kind == .structured { XCTAssertNoThrow(try GalaxySSIHealthOriginalStore.validateRestoreOriginal(item, data: data)) }
      else { XCTAssertThrowsError(try GalaxySSIHealthOriginalStore.validateRestoreOriginal(item, data: data)) }
    }
  }

  @MainActor
  func testDetachedStructuredReaderReturnsAuthenticatedOriginalBytes() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let reader = try fixture.store.structuredPreviewReader(fixture.original)
    let result = await Task.detached { try reader.read() }.result
    XCTAssertEqual(try result.get(), Data("a,b\n1,2\n".utf8))
    try fixture.store.validateOriginalSelection([fixture.original])
  }

  @MainActor
  func testStructuredReaderRequiresCurrentExactSelectionAndRejectsRemoval() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let item = fixture.original
    let changed = GalaxySSIHealthOriginalStore.Original(id: item.id, name: "changed.csv", kind: item.kind,
      fileExtension: item.fileExtension, importedAt: item.importedAt, bytes: item.bytes, sha256: item.sha256)
    XCTAssertThrowsError(try fixture.store.structuredPreviewReader(changed))
    let native = GalaxySSIHealthOriginalStore.Original(id: item.id, name: item.name, kind: .pdf,
      fileExtension: "pdf", importedAt: item.importedAt, bytes: item.bytes, sha256: item.sha256)
    XCTAssertThrowsError(try fixture.store.structuredPreviewReader(native))
    let reader = try fixture.store.structuredPreviewReader(item)
    _ = try fixture.store.remove(fixture.store.previewRemoval(item))
    XCTAssertThrowsError(try fixture.store.structuredPreviewReader(item))
    let result = await Task.detached { try reader.read() }.result
    XCTAssertThrowsError(try result.get())
    XCTAssertThrowsError(try fixture.store.validateOriginalSelection([item]))
  }

  @MainActor
  func testCancelledStructuredReaderDoesNotReturnPlaintext() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let reader = try fixture.store.structuredPreviewReader(fixture.original)
    let worker = Task.detached { () throws -> Data in
      withUnsafeCurrentTask { $0?.cancel() }
      return try reader.read()
    }
    let result = await worker.result
    XCTAssertThrowsError(try result.get()) { XCTAssertTrue($0 is CancellationError) }
    XCTAssertEqual(try fixture.store.read(fixture.original), Data("a,b\n1,2\n".utf8))
  }

  @MainActor
  func testStructuredReaderRejectsHeaderAndPayloadTampering() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let reader = try fixture.store.structuredPreviewReader(fixture.original)
    let file = fixture.root.appendingPathComponent(fixture.original.id.uuidString)
    let encrypted = try Data(contentsOf: file)
    for offset in [4, encrypted.count - 1] {
      var corrupted = encrypted
      corrupted[offset] ^= 1
      try corrupted.write(to: file, options: .atomic)
      let result = await Task.detached { try reader.read() }.result
      XCTAssertThrowsError(try result.get())
    }
    try encrypted.write(to: file, options: .atomic)
    let result = await Task.detached { try reader.read() }.result
    XCTAssertEqual(try result.get(), Data("a,b\n1,2\n".utf8))
  }

  @MainActor
  func testConcurrentStructuredReadsUseIndependentFileHandles() async throws {
    let fixture = try readerFixture()
    defer { try? FileManager.default.removeItem(at: fixture.root) }
    let reader = try fixture.store.structuredPreviewReader(fixture.original)
    let first = Task.detached { try reader.read() }
    let second = Task.detached { try reader.read() }
    let a = await first.result, b = await second.result
    XCTAssertEqual(try a.get(), Data("a,b\n1,2\n".utf8))
    XCTAssertEqual(try b.get(), try a.get())
  }

  func testLargeJSONArrayUsesOnlySelectedPrefixAndLookahead() throws {
    let selected = Array(repeating: "1e99999", count: 20).joined(separator: ",")
    let text = "[" + selected + ",{\"tail\":\"" + String(repeating: "x", count: GalaxySSIHealthStructuredText.maximumBytes) + "\"}]"
    let data = Data(text.utf8), original = data
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
    XCTAssertEqual(sample.rows, Array(repeating: ["1e99999"], count: 20))
    XCTAssertTrue(sample.limited)
    let window = try GalaxySSIHealthJSONPreviewWindow.read(data)
    XCTAssertEqual(window.text, "[" + selected + "]")
    XCTAssertTrue(window.more)
    XCTAssertEqual(data, original)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredJSON.validatedText(data))
  }

  func testLargeJSONObjectKeepsDuplicateKeysAndUnconvertedNumbers() throws {
    let selected = (0..<20).map { "\"same\":\($0)e99999" }.joined(separator: ",")
    let data = Data(("{" + selected + ",\"tail\":\"" + String(repeating: "x", count: GalaxySSIHealthStructuredText.maximumBytes) + "\"}").utf8)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
    XCTAssertEqual(sample.rows, (0..<20).map { ["same", "\($0)e99999"] })
    XCTAssertTrue(sample.limited)
    XCTAssertEqual(try GalaxySSIHealthJSONPreviewWindow.read(data).text, "{" + selected + "}")
  }

  func testLargeJSONWindowPreservesUTF16BOMAndSelectedUnicode() throws {
    let selected = Array(repeating: "\"\u{feff}\u{1f642}\"", count: 20).joined(separator: ",")
    let text = "[" + selected + ",[\"" + String(repeating: "\u{4e2d}", count: GalaxySSIHealthStructuredText.maximumBytes / 2 + 1) + "\"]]"
    let encodings: [(String.Encoding, [UInt8])] = [(.utf16LittleEndian, [0xff, 0xfe]), (.utf16BigEndian, [0xfe, 0xff])]
    for (encoding, bom) in encodings {
      var data = Data(bom)
      data.append(try XCTUnwrap(text.data(using: encoding)))
      XCTAssertGreaterThan(data.count, GalaxySSIHealthStructuredText.maximumBytes)
      let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "json").sample
      XCTAssertEqual(sample.rows.count, 20)
      XCTAssertEqual(sample.rows[0][0], "\"\u{feff}\u{1f642}\"")
      XCTAssertTrue(sample.limited)
    }
  }

  func testSelectedJSONSyntaxCannotBeRepairedByClosingTheWindow() {
    let tail = String(repeating: ",0", count: 22) + "]"
    for invalid in ["[01", "[1 2", "[{\"a\":}", "[{1:2}", "[\"bad\nstring\""] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data((invalid + tail).utf8), fileExtension: "json"))
    }
  }

  func testJSONLookaheadReadsNameOrScalarButNotContainerContents() throws {
    let values = "[" + Array(repeating: "0", count: 20).joined(separator: ",") + ","
    let members = "{" + Array(repeating: "\"a\":0", count: 20).joined(separator: ",") + ","
    for invalid in [values + "]", values + "trueX]", values + "\"unterminated", members + "1:0}", members + "\"unterminated"] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(invalid.utf8), fileExtension: "json"))
    }
    for partial in [values + "[", values + "{", members + "\"next\""] {
      let sample = try GalaxySSIHealthStructuredOriginal.read(Data(partial.utf8), fileExtension: "json").sample
      XCTAssertEqual(sample.rows.count, 20)
      XCTAssertTrue(sample.limited)
    }
  }

  func testExactJSONRowsStillRequireDocumentCompletion() throws {
    let text = "[" + Array(repeating: "0", count: 20).joined(separator: ",") + "]"
    let sample = try GalaxySSIHealthStructuredOriginal.read(Data((text + " \r\n").utf8), fileExtension: "json").sample
    XCTAssertEqual(sample.rows.count, 20)
    XCTAssertFalse(sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data((text + " false").utf8), fileExtension: "json"))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data((text + String(repeating: " ",
      count: GalaxySSIHealthStructuredText.maximumBytes)).utf8), fileExtension: "json"))
  }

  func testJSONWindowBudgetCannotBecomeSyntheticDocumentEnd() {
    let cell = "\"" + String(repeating: "x", count: 110_000) + "\""
    let selected = "[" + Array(repeating: cell, count: 20).joined(separator: ",") + "]"
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(selected.utf8), fileExtension: "json"))
    let prefix = "[" + Array(repeating: "0", count: 20).joined(separator: ",") + ","
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data((prefix + String(repeating: " ",
      count: GalaxySSIHealthStructuredText.maximumBytes) + "0]").utf8), fileExtension: "json"))
    let scalar = "\"" + String(repeating: "x", count: GalaxySSIHealthStructuredText.maximumBytes) + "\""
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(scalar.utf8), fileExtension: "json"))
  }

  @MainActor
  func testLargeStoredJSONPreviewDoesNotReplaceOriginalBytes() throws {
    let root = try fixtureRoot()
    defer { try? FileManager.default.removeItem(at: root) }
    let store = GalaxySSIHealthOriginalStore(owner: "json-window-fixture", secrets: StructuredOriginalSecrets(),
      fixtureDirectory: root, restoreRecordsFile: root.appendingPathComponent("records"))
    let prefix = "[" + Array(repeating: "0", count: 20).joined(separator: ",")
    let data = Data((prefix + ",{\"large\":\"" + String(repeating: "x", count: GalaxySSIHealthStructuredText.maximumBytes) + "\"}]").utf8)
    try store.store(data, name: "large.json")
    let item = try XCTUnwrap(store.list().originals.first)
    let reader = try store.structuredPreviewReader(item)
    let bytes = try reader.read()
    let sample = try GalaxySSIHealthStructuredOriginal.read(bytes, fileExtension: "json").sample
    XCTAssertEqual(sample.rows.count, 20)
    XCTAssertTrue(sample.limited)
    XCTAssertEqual(try store.read(item), data)
  }

  func testXLSXPreflightRejectsMalformedUnselectedWorksheetsAndLateRows() {
    let unselected = preflightFixture([.init(path: "xl/worksheets/unselected.xml", data: Data("<worksheet>".utf8))])
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(unselected, fileExtension: "xlsx"))
    let prefix = (1...21).map { "<row r=\"\($0)\"><c r=\"A\($0)\"><v>1</v></c></row>" }.joined()
    for tail in ["<row r=\"22\">", "<row r=\"21\"/>"] {
      let data = preflightFixture(rows: prefix + tail)
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
    }
  }

  func testXLSXPreflightVerifiesCRCForUnselectedBinaryParts() throws {
    let marker = Data("unselected-crc-fixture-body".utf8)
    var data = preflightFixture([.init(path: "xl/media/extra.bin", data: marker)])
    let range = try XCTUnwrap(data.range(of: marker))
    data[range.lowerBound] ^= 1
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
    XCTAssertNoThrow(try GalaxySSIHealthXLSX(data))
  }

  func testXLSXPreflightRejectsMacroBinaryAndContentTypeDeclarations() {
    let binary = preflightFixture([.init(path: "xl/VbaProject.BIN", data: Data([0]))])
    let types = preflightFixture([.init(path: "[Content_Types].xml", data: Data(#"<Types><Override ContentType="application/test.macroENABLED.main+xml"/></Types>"#.utf8))])
    for data in [binary, types] {
      XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx"))
    }
  }

  func testXLSXPreflightRejectsDuplicateAndUnsafeUnselectedPaths() {
    let entry = AgentRuntimeProjectArchiveEntry(path: "xl/media/extra.bin", data: Data([0]))
    XCTAssertThrowsError(try GalaxySSIHealthXLSXPreflight.parts(preflightFixture([entry, entry])))
    for path in ["../outside.xml", "/absolute.xml", "xl/../extra.xml"] {
      let data = preflightFixture([.init(path: path, data: Data("<extra/>".utf8))])
      XCTAssertThrowsError(try GalaxySSIHealthXLSXPreflight.parts(data))
    }
    // The normal ZIP builder canonicalizes backslashes; retain one in both headers.
    var data = preflightFixture([.init(path: "xl/extra.xml", data: Data("<extra/>".utf8))])
    let clean = Data("xl/extra.xml".utf8), unsafe = Data("xl\\extra.xml".utf8)
    var cursor = 0
    while let span = data.range(of: clean, in: cursor..<data.count) {
      data.replaceSubrange(span, with: unsafe); cursor = span.upperBound
    }
    XCTAssertThrowsError(try GalaxySSIHealthXLSXPreflight.parts(data))
  }

  func testXLSXPreflightEnforcesMetadataAndContiguousTextBudgets() throws {
    let metadata = Data(("<Properties>" + String(repeating: " ", count: GalaxySSIHealthXLSXPreflight.maximumMetadataBytes) + "</Properties>").utf8)
    XCTAssertThrowsError(try GalaxySSIHealthXLSXPreflight.parts(preflightFixture([.init(path: "docProps/custom.xml", data: metadata)])))
    let exact = "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>" + String(repeating: "x", count: 65_536) + "</t></is></c></row>"
    XCTAssertNoThrow(try GalaxySSIHealthXLSXPreflight.parts(preflightFixture(rows: exact)))
    let long = "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t><![CDATA[" + String(repeating: "x", count: 65_537) + "]]></t></is></c></row>"
    XCTAssertThrowsError(try GalaxySSIHealthXLSXPreflight.parts(preflightFixture(rows: long)))
  }

  func testXLSXPreflightValidatesAllPhysicalRowAndCellAddresses() {
    for rows in [#"<row r="1"/><row r="1"/>"#, #"<row r="0"/>"#,
      #"<row r="1"><c r="IW1"/></row>"#, #"<row r="1"><c r="A2"/></row>"#,
      #"<row r="1"><c r="B1"/><c r="A1"/></row>"#] {
      let xml = Data(("<worksheet><sheetData>" + rows + "</sheetData></worksheet>").utf8)
      XCTAssertThrowsError(try GalaxySSIHealthXLSXPreflight.parts(preflightFixture([.init(path: "xl/worksheets/unselected.xml", data: xml)])))
    }
  }

  func testXLSXPreflightDoesNotInheritLegacy500Or2000EntryLimits() throws {
    let extras = (0..<2_001).map { AgentRuntimeProjectArchiveEntry(path: "xl/media/\($0).bin", data: Data()) }
    let data = preflightFixture(extras)
    XCTAssertEqual(try GalaxySSIHealthXLSXPreflight.parts(data).count, 3)
    XCTAssertThrowsError(try AgentDesktopArtifactActions.verifyZip(data: data))
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data))
  }

  func testXLSXVerificationExpansionBudgetIsCheckedBeforeExtraction() throws {
    var data = AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: [.init(path: "budget.bin", data: Data([1]))])
    let central = try XCTUnwrap(data.range(of: Data([0x50, 0x4b, 0x01, 0x02])))
    var declared = UInt32(64 * 1024 * 1024 + 1).littleEndian
    let bytes = withUnsafeBytes(of: &declared) { Data($0) }
    data.replaceSubrange((central.lowerBound + 24)..<(central.lowerBound + 28), with: bytes)
    XCTAssertThrowsError(try AgentDesktopArtifactActions.verifyZip(data: data, maximumExpandedBytes: 64 * 1024 * 1024)) {
      XCTAssertEqual($0 as? AgentDesktopArtifactActionError,
        .unsafeArchive("Archive is over the expansion limit or missing required parts"))
    }
    XCTAssertThrowsError(try AgentDesktopArtifactActions.verifyZip(data: data, maximumEntries: 0))
  }

  func testPreCancelledXLSXPreflightRejectsBeforePackageWork() async {
    let data = preflightFixture()
    let worker = Task.detached { () throws -> [String: Data] in
      withUnsafeCurrentTask { $0?.cancel() }
      return try GalaxySSIHealthXLSXPreflight.parts(data)
    }
    let result = await worker.result
    XCTAssertThrowsError(try result.get()) { XCTAssertTrue($0 is CancellationError) }
  }

  func testXLSXOriginalPreviewAllowsLongInlineTextAndFormulaWithoutChangingClinicalCaps() throws {
    let value = String(repeating: "\u{4e2d}", count: 4_000)
    let text = "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>" + value + "</t></is></c></row>"
    let formula = "<row r=\"1\"><c r=\"A1\"><f>" + String(repeating: "A1+", count: 4_000) + "1</f><v>0</v></c></row>"
    for rows in [text, formula] {
      let data = preflightFixture(rows: rows), original = data
      let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
      XCTAssertEqual(sample.rows[0][0].utf16.count, 512)
      XCTAssertTrue(sample.rows[0][0].hasSuffix("\u{2026}"))
      XCTAssertTrue(sample.limited)
      XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1"))
      XCTAssertEqual(data, original)
    }
  }

  func testXLSXOriginalSharedStringBudgetIsSeparateFromClinicalBytes() throws {
    let value = String(repeating: "\u{1f642}", count: 4_000)
    let strings = Data(("<sst><si><t>" + value + "</t></si></sst>").utf8)
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"><v>0</v></c></row>"#)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows[0][0].utf16.count, 512)
    XCTAssertTrue(sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data))
  }

  func testXLSXOriginalPreviewCanSelectSharedStringsBeyond32000Entries() throws {
    let values = (0..<33_000).map { "<si><t>value\($0)</t></si>" }.joined()
    let strings = Data(("<sst>" + values + "</sst>").utf8)
    XCTAssertLessThan(strings.count, GalaxySSIHealthXLSXPreflight.maximumMetadataBytes)
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"><v>32999</v></c></row>"#)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["value32999"]])
    XCTAssertFalse(sample.limited)
    XCTAssertThrowsError(try GalaxySSIHealthXLSX(data))
  }

  func testXLSXOriginalPreviewIncludesCDATAForStringsAndFormula() throws {
    let strings = Data("<sst><si><t><![CDATA[shared<text>]]></t></si></sst>".utf8)
    let rows = #"<row r="1"><c r="A1" t="inlineStr"><is><t>before<![CDATA[a<b>]]>after</t></is></c><c r="B1" t="s"><v>0</v></c><c r="C1"><f><![CDATA[SUM(A1:B1)]]></f><v>1</v></c></row>"#
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)], rows: rows)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["beforea<b>after", "shared<text>", "=SUM(A1:B1)"]])
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")
    XCTAssertEqual(clinical[0].cells[0], "beforeafter")
    XCTAssertEqual(clinical[0].cells[1], "")
    XCTAssertEqual(clinical[0].formulaText[2], "")
  }

  func testXLSXOriginalSharedStringPreviewExcludesPhoneticAnnotations() throws {
    let strings = Data("<sst><si><r><t>He</t></r><rPh><t>phonetic</t></rPh><r><t>llo</t></r></si></sst>".utf8)
    let data = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"><v>0</v></c></row>"#)
    XCTAssertEqual(try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample.rows, [["Hello"]])
    XCTAssertEqual(try GalaxySSIHealthXLSX(data).rows("r1")[0].cells[0], "Hephoneticllo")
  }

  func testXLSXOriginalBooleanPreviewUsesTextAndBlankForInvalidValues() throws {
    let rows = #"<row r="1"><c r="A1" t="b"><v>1</v></c><c r="B1" t="b"><v>0</v></c><c r="C1" t="b"><v>2</v></c><c r="D1" t="b"><v>true</v></c><c r="E1" t="b"><v/></c><c r="F1" t="b"/></row>"#
    let data = preflightFixture(rows: rows)
    let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
    XCTAssertEqual(sample.rows, [["true", "false", "", "", "", ""]])
    XCTAssertFalse(sample.limited)
    let clinical = try GalaxySSIHealthXLSX(data).rows("r1")[0]
    XCTAssertEqual((0..<6).map { clinical.cells[$0] ?? "" }, ["1", "0", "2", "true", "", ""])
  }

  func testClinicalInlineByteBoundaryRemains8192WhileOriginalPreviewClips() throws {
    for count in [8_192, 8_193] {
      let rows = "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>" + String(repeating: "x", count: count) + "</t></is></c></row>"
      let data = preflightFixture(rows: rows)
      let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
      XCTAssertEqual(sample.rows[0][0].utf16.count, 512)
      XCTAssertTrue(sample.limited)
      if count == 8_192 { XCTAssertNoThrow(try GalaxySSIHealthXLSX(data).rows("r1")) }
      else { XCTAssertThrowsError(try GalaxySSIHealthXLSX(data).rows("r1")) }
    }
  }

  func testXLSXOriginalRichTextCanSpanMultipleBoundedNodes() throws {
    let run = "<r><t>" + String(repeating: "x", count: 40_000) + "</t></r>"
    let strings = Data(("<sst><si>" + run + run + "</si></sst>").utf8)
    let shared = preflightFixture([.init(path: "xl/sharedStrings.xml", data: strings)],
      rows: #"<row r="1"><c r="A1" t="s"><v>0</v></c></row>"#)
    let inline = preflightFixture(rows: "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is>" + run + run + "</is></c></row>")
    for data in [shared, inline] {
      let sample = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: "xlsx").sample
      XCTAssertEqual(sample.rows[0][0].utf16.count, 512)
      XCTAssertTrue(sample.limited)
    }
  }

  private func preflightFixture(_ extras: [AgentRuntimeProjectArchiveEntry] = [],
                                rows: String = #"<row r="1"><c r="A1"><v>1</v></c></row>"#) -> Data {
    let entries: [AgentRuntimeProjectArchiveEntry] = [
      .init(path: "xl/workbook.xml", data: Data(#"<workbook xmlns:r="urn:test"><sheets><sheet name="Fixture" r:id="r1"/></sheets></workbook>"#.utf8)),
      .init(path: "xl/_rels/workbook.xml.rels", data: Data(#"<Relationships><Relationship Id="r1" Type="urn:test/worksheet" Target="worksheets/sheet1.xml"/></Relationships>"#.utf8)),
      .init(path: "xl/worksheets/sheet1.xml", data: Data(("<worksheet><sheetData>" + rows + "</sheetData></worksheet>").utf8))
    ]
    return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: entries + extras)
  }

  @MainActor
  private func readerFixture() throws -> (root: URL, store: GalaxySSIHealthOriginalStore, original: GalaxySSIHealthOriginalStore.Original) {
    let root = try fixtureRoot()
    do {
      let store = GalaxySSIHealthOriginalStore(owner: "reader-fixture", secrets: StructuredOriginalSecrets(),
        fixtureDirectory: root, restoreRecordsFile: root.appendingPathComponent("records"))
      try store.store(Data("a,b\n1,2\n".utf8), name: "source.csv")
      return (root, store, try XCTUnwrap(store.list().originals.first))
    } catch {
      try? FileManager.default.removeItem(at: root)
      throw error
    }
  }

  private func fixtureRoot() throws -> URL {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    return root
  }

  private func workbookFixture(rows: String, sheets: Int = 1, padding: Int = 0) -> Data {
    let manifest = (1...sheets).map { "<sheet name=\"Sheet \($0)\" r:id=\"r\($0)\"/>" }.joined()
    let relationships = (1...sheets).map {
      "<Relationship Id=\"r\($0)\" Type=\"urn:test/worksheet\" Target=\"worksheets/sheet\($0).xml\"/>"
    }.joined()
    var parts = [
      "xl/workbook.xml": Data(("<workbook xmlns:r=\"urn:test\"><sheets>" + manifest + "</sheets></workbook>").utf8),
      "xl/_rels/workbook.xml.rels": Data(("<Relationships>" + relationships + "</Relationships>").utf8)
    ]
    for index in 1...sheets { parts["xl/worksheets/sheet\(index).xml"] = Data(("<worksheet><sheetData>" + rows + "</sheetData></worksheet>").utf8) }
    if padding > 0 { parts["xl/media/fixture.bin"] = Data(repeating: 0, count: padding) }
    return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: parts.map { .init(path: $0.key, data: $0.value) })
  }
}

private final class StructuredOriginalSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func setString(_ value: String, account: String) throws { values[account] = value }
  func string(account: String) -> String? { values[account] }
  func delete(account: String) { values.removeValue(forKey: account) }
}
