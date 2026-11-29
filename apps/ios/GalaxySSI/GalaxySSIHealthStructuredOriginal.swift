import Foundation
import UniformTypeIdentifiers

enum GalaxySSIHealthStructuredOriginal {
  static let extensions: Set<String> = ["csv", "json", "xlsx"]
  static let workbookType = UTType(filenameExtension: "xlsx") ?? .spreadsheet
  static var contentTypes: [UTType] { [.commaSeparatedText, .json, workbookType] }

  struct Sheet: Identifiable, Sendable {
    let id: String
    let name: String
  }
  struct Preview: Sendable {
    let sheets: [Sheet]
    let sheetID: String
    let sample: GalaxySSIHealthTableSourceSample
  }

  static func read(_ data: Data, fileExtension: String, sheetID: String = "",
                   jsonHeaders: [String] = ["Key", "Value"]) throws -> Preview {
    let budget: Int
    switch fileExtension {
    case "csv": budget = GalaxySSIHealthOriginalStore.maximumStructuredFileBytes
    case "json": budget = GalaxySSIHealthOriginalStore.maximumStructuredFileBytes
    case "xlsx": budget = GalaxySSIHealthXLSX.maximumPreviewBytes
    default: budget = GalaxySSIHealthStructuredText.maximumBytes
    }
    guard !data.isEmpty, data.count <= budget,
          extensions.contains(fileExtension), jsonHeaders.count == 2 else { throw GalaxySSIHealthTableImport.Failure.limit }
    try Task.checkCancellation()
    if fileExtension == "xlsx" {
      let workbook = try GalaxySSIHealthXLSX(data, originalPreview: true)
      let sheets = workbook.sheets.map { Sheet(id: $0.id, name: $0.name) }
      guard let first = sheets.first else { throw GalaxySSIHealthTableImport.Failure.malformed }
      let selected = sheetID.isEmpty ? first.id : sheetID
      let rows = try workbook.previewRows(selected)
      return Preview(sheets: sheets, sheetID: selected,
        sample: .init(sheetRows: rows, rowLimit: 20, cellLimit: 512, formulaOnly: true))
    }
    let rows: [[String]], headers: [String]
    var contentLimited = false
    var layout = GalaxySSIHealthTableSourceSample.Layout.table
    var moreRows = false
    if fileExtension == "csv" {
      rows = try csvSample(data)
      headers = Array(repeating: "", count: min(256, rows.prefix(20).map(\.count).max() ?? 1))
    } else {
      let window = try GalaxySSIHealthJSONPreviewWindow.read(data)
      let text = window.text
      moreRows = window.more
      layout = text.first == "{" ? .jsonObject : .jsonValues
      if text.isEmpty { rows = []; headers = [jsonHeaders.last ?? "Value"] }
      else if text.first == "{" {
        rows = try fragments(String(text.dropFirst().dropLast()), delimiter: 44, limit: 21).map { field in
          let pair = try fragments(field, delimiter: 58, limit: 2)
          guard pair.count == 2 else { throw GalaxySSIHealthTableImport.Failure.malformed }
          let key = try JSONDecoder().decode(String.self, from: Data(pair[0].utf8))
          return [key, try jsonCell(pair[1], limited: &contentLimited)]
        }
        headers = jsonHeaders
      } else if text.first == "[" {
        rows = try fragments(String(text.dropFirst().dropLast()), delimiter: 44, limit: 21).map { [try jsonCell($0, limited: &contentLimited)] }
        headers = [jsonHeaders.last ?? "Value"]
      } else { rows = [[try jsonCell(text, limited: &contentLimited)]]; headers = [jsonHeaders.last ?? "Value"] }
    }
    try Task.checkCancellation()
    let sample = GalaxySSIHealthTableSourceSample(.init(headers: headers, rows: rows), rowLimit: 20, cellLimit: 512,
      contentLimited: contentLimited, layout: layout, moreRows: moreRows)
    return Preview(sheets: [], sheetID: "", sample: sample)
  }

  private static func csvSample(_ data: Data) throws -> [[String]] {
    var selected: [[String]]?, score = (-1, -1, -1), exceededProbeLimit = false
    for delimiter in [UInt8(44), 59, 9] {
      try Task.checkCancellation()
      do {
        let rows = try GalaxySSIHealthTableImport.csvRecords(data, sampleOnly: true, delimiter: delimiter)
        let widths = Dictionary(grouping: rows.map(\.count), by: { $0 }).mapValues(\.count)
        let multi = rows.filter { $0.count > 1 }.count
        let consensus = widths.filter { $0.key > 1 }.values.max() ?? 0
        let width = widths.keys.max() ?? 1
        if selected == nil || (multi, consensus, width) > score { selected = rows; score = (multi, consensus, width) }
      } catch is CancellationError { throw CancellationError() }
      catch GalaxySSIHealthTableImport.Failure.limit { exceededProbeLimit = true }
      catch { continue }
    }
    guard let selected else { throw GalaxySSIHealthTableImport.Failure.malformed }
    guard selected.allSatisfy({ $0.count <= 256 }),
          !exceededProbeLimit || selected.contains(where: { $0.count > 1 })
    else { throw GalaxySSIHealthTableImport.Failure.limit }
    return selected
  }

  private static func quote(_ text: String) throws -> String {
    let encoder = JSONEncoder()
    // Keep slash escaping, matching Android's JSONObject.quote display.
    return String(decoding: try encoder.encode(GalaxySSIHealthStructuredText.clipped(text)), as: UTF8.self)
  }

  private static func jsonCell(_ raw: String, nested: Bool = false, limited: inout Bool) throws -> String {
    try Task.checkCancellation()
    if raw.first == "[" { limited = true; return "[\u{2026}]" }
    if raw.first == "{" {
      if nested { limited = true; return "{\u{2026}}" }
      let fields = try fragments(String(raw.dropFirst().dropLast()), delimiter: 44, limit: 7)
      if fields.count > 6 { limited = true }
      let summary = try fields.prefix(6).map { field -> String in
        let pair = try fragments(field, delimiter: 58, limit: 2)
        guard pair.count == 2 else { throw GalaxySSIHealthTableImport.Failure.malformed }
        let key = try JSONDecoder().decode(String.self, from: Data(pair[0].utf8))
        if key.utf16.count > 512 { limited = true }
        return try quote(key) + ": " + jsonCell(pair[1], nested: true, limited: &limited)
      }.joined(separator: ", ")
      let rendered = "{" + summary + (fields.count > 6 ? ", \u{2026}}" : "}")
      if rendered.utf16.count > 512 { limited = true }
      return GalaxySSIHealthStructuredText.clipped(rendered)
    }
    if raw.first == "\"" {
      let decoded = try JSONDecoder().decode(String.self, from: Data(raw.utf8))
      let rendered = try quote(decoded)
      if decoded.utf16.count > 512 || rendered.utf16.count > 512 { limited = true }
      return GalaxySSIHealthStructuredText.clipped(rendered)
    }
    if raw.utf16.count > 512 { limited = true }
    return GalaxySSIHealthStructuredText.clipped(raw)
  }

  private static func fragments(_ text: String, delimiter: UInt8, limit: Int) throws -> [String] {
    let bytes = Array(text.utf8)
    guard !text.trimmingCharacters(in: GalaxySSIHealthStructuredJSON.whitespace).isEmpty else { return [] }
    var result: [String] = [], start = 0, depth = 0, quoted = false, escaped = false
    for (index, byte) in bytes.enumerated() {
      if index.isMultiple(of: 4096) { try Task.checkCancellation() }
      if quoted {
        if escaped { escaped = false }
        else if byte == 92 { escaped = true }
        else if byte == 34 { quoted = false }
      } else if byte == 34 { quoted = true }
      else if byte == 123 || byte == 91 { depth += 1 }
      else if byte == 125 || byte == 93 { depth -= 1 }
      else if byte == delimiter, depth == 0, result.count < limit - 1 {
        result.append(String(decoding: bytes[start..<index], as: UTF8.self).trimmingCharacters(in: GalaxySSIHealthStructuredJSON.whitespace))
        start = index + 1
      } else if byte == delimiter, depth == 0, result.count == limit - 1, delimiter == 44 {
        result.append(String(decoding: bytes[start..<index], as: UTF8.self).trimmingCharacters(in: GalaxySSIHealthStructuredJSON.whitespace))
        return result
      }
    }
    result.append(String(decoding: bytes[start...], as: UTF8.self).trimmingCharacters(in: GalaxySSIHealthStructuredJSON.whitespace))
    return result
  }
}
