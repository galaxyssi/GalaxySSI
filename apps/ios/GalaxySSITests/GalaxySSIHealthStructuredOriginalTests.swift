import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthStructuredOriginalTests: XCTestCase {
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

  func testUnsupportedAndOversizedSourcesFailClosed() {
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data("x".utf8), fileExtension: "exe"))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data(repeating: 32,
      count: GalaxySSIHealthStructuredText.maximumBytes + 1), fileExtension: "csv"))
    XCTAssertThrowsError(try GalaxySSIHealthStructuredOriginal.read(Data([0xff, 0xfe]), fileExtension: "csv"))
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
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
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
}

private final class StructuredOriginalSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func setString(_ value: String, account: String) throws { values[account] = value }
  func string(account: String) -> String? { values[account] }
  func delete(account: String) { values.removeValue(forKey: account) }
}
