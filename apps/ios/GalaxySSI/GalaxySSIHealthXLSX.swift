import Foundation

struct GalaxySSIHealthXLSX {
  struct Sheet: Identifiable {
    let id: String
    let name: String
    let path: String
  }

  struct Selection: Codable, Equatable {
    let sheet: String
    let header: Int
  }

  struct SheetRow {
    let number: Int
    let cells: [Int: String]
    let formulas: Set<Int>
    let isoDates: Set<Int>
    let formulaText: [Int: String]
  }

  let sheets: [Sheet]
  let date1904: Bool
  private let parts: [String: Data]
  private let strings: [String]

  static let maximumPreviewBytes = 64 * 1024 * 1024

  init(_ data: Data, originalPreview: Bool = false) throws {
    let budget = originalPreview ? Self.maximumPreviewBytes : GalaxySSIHealthTableImport.maximumBytes
    guard data.count <= budget else { throw GalaxySSIHealthTableImport.Failure.limit }
    if originalPreview { parts = try GalaxySSIHealthXLSXPreflight.parts(data) }
    else { parts = try AgentOfficeDocumentExtractor.readXlsxParts(data) }
    guard let workbook = parts["xl/workbook.xml"], let relationships = parts["xl/_rels/workbook.xml.rels"]
    else { throw GalaxySSIHealthTableImport.Failure.malformed }
    let manifest = WorkbookXML(originalPreview: originalPreview)
    try AgentOfficeDocumentExtractor.parseXML(workbook, delegate: manifest)
    let rels = RelationshipXML()
    try AgentOfficeDocumentExtractor.parseXML(relationships, delegate: rels)
    let available = parts
    sheets = manifest.sheets.compactMap { sheet in
      guard let path = rels.paths[sheet.id], available[path] != nil else { return nil }
      return Sheet(id: sheet.id, name: sheet.name, path: path)
    }
    guard !sheets.isEmpty, sheets.count <= (originalPreview ? 256 : 64), Set(sheets.map(\.id)).count == sheets.count
    else { throw GalaxySSIHealthTableImport.Failure.malformed }
    date1904 = manifest.date1904
    if let raw = parts["xl/sharedStrings.xml"] {
      let parser = StringsXML(originalPreview: originalPreview)
      try AgentOfficeDocumentExtractor.parseXML(raw, delegate: parser)
      strings = parser.values
    } else { strings = [] }
  }

  func rows(_ id: String) throws -> [SheetRow] {
    guard let sheet = sheets.first(where: { $0.id == id }), let part = parts[sheet.path]
    else { throw GalaxySSIHealthTableImport.Failure.mapping }
    let parser = SheetXML(strings: strings)
    try AgentOfficeDocumentExtractor.parseXML(part, delegate: parser)
    guard !parser.rows.isEmpty else { throw GalaxySSIHealthTableImport.Failure.malformed }
    return parser.rows
  }

  func table(_ selection: Selection) throws -> GalaxySSIHealthTableImport.Table {
    let rows = try rows(selection.sheet)
    guard let position = rows.firstIndex(where: { $0.number == selection.header }), position + 1 < rows.count,
          let sheet = sheets.first(where: { $0.id == selection.sheet }) else { throw GalaxySSIHealthTableImport.Failure.mapping }
    let header = rows[position]
    let body = rows.dropFirst(position + 1)
    let used = rows[position...].flatMap { Array($0.cells.keys) + Array($0.formulas) }
    guard let last = used.max(), last >= 1, last < 64 else { throw GalaxySSIHealthTableImport.Failure.limit }
    let columns = 0...last
    return GalaxySSIHealthTableImport.Table(
      headers: columns.map { header.formulas.contains($0) ? "" : header.cells[$0, default: ""] },
      rows: body.map { row in columns.map { row.cells[$0, default: ""] } },
      sheet: sheet.name, sheetPath: sheet.path, rowNumbers: body.map(\.number),
      formulas: body.map(\.formulas), date1904: date1904, isoDates: body.map(\.isoDates))
  }

  func previewRows(_ id: String) throws -> [SheetRow] {
    guard let sheet = sheets.first(where: { $0.id == id }), let part = parts[sheet.path]
    else { throw GalaxySSIHealthTableImport.Failure.mapping }
    let parser = SheetXML(strings: strings, sampleOnly: true, missingSharedStrings: parts["xl/sharedStrings.xml"] == nil)
    do { try AgentOfficeDocumentExtractor.parseXML(part, delegate: parser) }
    catch { if !parser.sampleComplete { throw error } }
    try Task.checkCancellation()
    return parser.rows
  }

  static func column(_ reference: String, row: Int) -> Int? {
    let letters = reference.utf8.prefix { (65...90).contains($0) }
    guard (1...3).contains(letters.count), Int(reference.dropFirst(letters.count)) == row else { return nil }
    return letters.reduce(0) { $0 * 26 + Int($1 - 64) } - 1
  }

  enum Timestamp {
    case resolved(Date, usedDateOnlyTime: Bool)
    case needsTime
    case invalid
  }

  private static let utc = TimeZone(secondsFromGMT: 0) ?? .current

  static func date(serial: Decimal, date1904: Bool, zone: TimeZone) -> Date? {
    excelWallTime(serial: serial, date1904: date1904).flatMap { uniqueWallTime($0, zone: zone) }
  }

  static func excelTimestamp(serial: Decimal, date1904: Bool, zone: TimeZone, chosenMinute: Int?) -> Timestamp {
    guard let parts = excelWallTime(serial: serial, date1904: date1904) else { return .invalid }
    var original = serial, integral = Decimal.zero
    NSDecimalRound(&integral, &original, 0, .down)
    if integral == serial { return dateOnly(parts, zone: zone, chosenMinute: chosenMinute) }
    guard let date = uniqueWallTime(parts, zone: zone) else { return .invalid }
    return .resolved(date, usedDateOnlyTime: false)
  }

  private static func excelWallTime(serial: Decimal, date1904: Bool) -> DateComponents? {
    let number = NSDecimalNumber(decimal: serial).doubleValue
    guard number.isFinite, number >= 0, number < 2_958_466 else { return nil }
    let day = Int(number.rounded(.down))
    if !date1904 && day == 60 { return nil }
    let offset = date1904 || day < 60 ? day : day - 1
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = utc
    let origin = date1904 ? DateComponents(year: 1904, month: 1, day: 1) : DateComponents(year: 1899, month: 12, day: 31)
    guard let base = calendar.date(from: origin), let dayStart = calendar.date(byAdding: .day, value: offset, to: base)
    else { return nil }
    let seconds = min(86_399, Int(((number - Double(day)) * 86_400).rounded()))
    var wall = calendar.dateComponents([.year, .month, .day], from: dayStart)
    wall.hour = seconds / 3600
    wall.minute = (seconds / 60) % 60
    wall.second = seconds % 60
    return wall
  }

  static func isoDate(_ raw: String, zone: TimeZone, dateOnlyMinute: Int?) -> Date? {
    guard case .resolved(let date, _) = isoTimestamp(raw, zone: zone, chosenMinute: dateOnlyMinute) else { return nil }
    return date
  }

  static func isoTimestamp(_ raw: String, zone: TimeZone, chosenMinute: Int?) -> Timestamp {
    guard raw.utf8.count <= 40 else { return .invalid }
    let fields = raw.split(separator: "T", omittingEmptySubsequences: false)
    guard fields.count == 1 || fields.count == 2 else { return .invalid }
    let dayToken = fields[0]
    let prefix = dayToken.prefix(10)
    let day = prefix.split(separator: "-", omittingEmptySubsequences: false)
    guard day.count == 3, let year = digits(day[0], width: 4), year > 0,
          let month = digits(day[1], width: 2), let date = digits(day[2], width: 2) else { return .invalid }
    var parts = DateComponents(year: year, month: month, day: date)
    if fields.count == 1 {
      let suffix = dayToken.dropFirst(10)
      guard let resolvedZone = suffix.isEmpty ? zone : offsetZone(suffix) else { return .invalid }
      return dateOnly(parts, zone: resolvedZone, chosenMinute: chosenMinute)
    }
    guard dayToken.count == 10 else { return .invalid }
    var clock = fields[1]
    var resolvedZone = zone
    if let offset = clock.firstIndex(where: { $0 == "+" || $0 == "-" || $0 == "Z" }) {
      guard let fixed = offsetZone(clock[offset...]) else { return .invalid }
      resolvedZone = fixed
      clock = clock[..<offset]
    }
    let time = clock.split(separator: ":", omittingEmptySubsequences: false)
    guard time.count == 2 || time.count == 3, let hour = digits(time[0], width: 2), hour < 24,
          let minute = digits(time[1], width: 2), minute < 60 else { return .invalid }
    var seconds = 0
    var fraction = 0.0
    if time.count == 3 {
      let second = time[2].split(separator: ".", omittingEmptySubsequences: false)
      guard second.count == 1 || second.count == 2, let integer = digits(second[0], width: 2), integer < 60
      else { return .invalid }
      seconds = integer
      if second.count == 2 {
        let count = second[1].utf8.count
        guard (1...9).contains(count), let value = digits(second[1], width: count) else { return .invalid }
        fraction = Double(value) / pow(10, Double(count))
      }
    }
    parts.hour = hour
    parts.minute = minute
    parts.second = seconds
    guard let date = uniqueWallTime(parts, zone: resolvedZone) else { return .invalid }
    return .resolved(date.addingTimeInterval(fraction), usedDateOnlyTime: false)
  }

  private static func dateOnly(_ day: DateComponents, zone: TimeZone, chosenMinute: Int?) -> Timestamp {
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = utc
    var wall = DateComponents(year: day.year, month: day.month, day: day.day)
    guard wall.isValidDate(in: calendar) else { return .invalid }
    guard let minute = chosenMinute else { return .needsTime }
    guard (0..<1440).contains(minute) else { return .invalid }
    wall.hour = minute / 60
    wall.minute = minute % 60
    wall.second = 0
    guard let date = uniqueWallTime(wall, zone: zone) else { return .invalid }
    return .resolved(date, usedDateOnlyTime: true)
  }

  private static func offsetZone(_ value: Substring) -> TimeZone? {
    if value == "Z" { return utc }
    guard let sign = value.first, sign == "+" || sign == "-" else { return nil }
    let fields = value.dropFirst().split(separator: ":", omittingEmptySubsequences: false)
    guard fields.count == 2, let hours = digits(fields[0], width: 2),
          let minutes = digits(fields[1], width: 2), minutes < 60,
          hours < 18 || (hours == 18 && minutes == 0) else { return nil }
    return TimeZone(secondsFromGMT: (sign == "-" ? -1 : 1) * (hours * 3600 + minutes * 60))
  }

  private static func digits(_ value: Substring, width: Int) -> Int? {
    guard value.utf8.count == width, value.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
    return Int(value)
  }

  private static func uniqueWallTime(_ parts: DateComponents, zone: TimeZone) -> Date? {
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = zone
    guard parts.isValidDate(in: calendar), let tentative = calendar.date(from: parts) else { return nil }
    let beforeDay = calendar.startOfDay(for: tentative).addingTimeInterval(-1)
    let first = calendar.nextDate(after: beforeDay, matching: parts, matchingPolicy: .strict, repeatedTimePolicy: .first)
    let last = calendar.nextDate(after: beforeDay, matching: parts, matchingPolicy: .strict, repeatedTimePolicy: .last)
    return first == last ? first : nil
  }
}

private func tag(_ name: String) -> Substring { name.split(separator: ":").last ?? name[...] }

private final class WorkbookXML: NSObject, XMLParserDelegate {
  var sheets: [(id: String, name: String)] = []
  var date1904 = false
  private let originalPreview: Bool
  init(originalPreview: Bool = false) { self.originalPreview = originalPreview }
  func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
              qualifiedName: String?, attributes attrs: [String: String]) {
    if tag(name) == "workbookPr" { date1904 = ["true", "1"].contains(attrs["date1904"] ?? "") }
    if tag(name) == "sheet", let id = attrs.first(where: { $0.key.hasSuffix(":id") })?.value, let name = attrs["name"] {
      guard sheets.count < (originalPreview ? 256 : 64) else { parser.abortParsing(); return }
      if originalPreview, name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || name.utf16.count > 200 {
        parser.abortParsing(); return
      }
      sheets.append((id, originalPreview ? name : String(name.prefix(120))))
    }
  }
}

private final class RelationshipXML: NSObject, XMLParserDelegate {
  var paths: [String: String] = [:]
  func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
              qualifiedName: String?, attributes attrs: [String: String]) {
    guard tag(name) == "Relationship", attrs["Type"]?.hasSuffix("/worksheet") == true,
          attrs["TargetMode"] != "External", let id = attrs["Id"], let target = attrs["Target"] else { return }
    let path = target.hasPrefix("/") ? String(target.dropFirst()) : "xl/" + target
    let prefix = "xl/worksheets/"
    guard path.hasPrefix(prefix), path.hasSuffix(".xml"), !path.dropFirst(prefix.count).contains("/"),
          paths[id] == nil else { parser.abortParsing(); return }
    paths[id] = path
  }
}

private final class StringsXML: NSObject, XMLParserDelegate {
  var values: [String] = []
  private var current = ""
  private var collecting = false
  private let originalPreview: Bool
  private var phoneticDepth = 0
  init(originalPreview: Bool = false) { self.originalPreview = originalPreview }
  func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
              qualifiedName: String?, attributes: [String: String]) {
    if originalPreview {
      if Task.isCancelled { parser.abortParsing(); return }
      if phoneticDepth > 0 { phoneticDepth += 1; return }
      if tag(name) == "rPh" { phoneticDepth = 1; return }
    }
    if tag(name) == "si" { current = "" }
    if tag(name) == "t" { collecting = true }
  }
  func parser(_ parser: XMLParser, foundCharacters text: String) {
    if originalPreview, Task.isCancelled { parser.abortParsing(); return }
    guard collecting, !originalPreview || phoneticDepth == 0 else { return }
    current += text
    if !originalPreview, current.utf8.count > 8_192 { parser.abortParsing() }
  }
  func parser(_ parser: XMLParser, foundCDATA data: Data) {
    guard originalPreview else { return }
    guard let text = String(data: data, encoding: .utf8) else { parser.abortParsing(); return }
    self.parser(parser, foundCharacters: text)
  }
  func parser(_ parser: XMLParser, didEndElement name: String, namespaceURI: String?, qualifiedName: String?) {
    if originalPreview {
      if Task.isCancelled { parser.abortParsing(); return }
      if phoneticDepth > 0 { phoneticDepth -= 1; return }
    }
    if tag(name) == "t" { collecting = false }
    if tag(name) == "si" {
      guard originalPreview || values.count < 32_000 else { parser.abortParsing(); return }
      values.append(current)
    }
  }
}

private final class SheetXML: NSObject, XMLParserDelegate {
  let strings: [String]
  var rows: [GalaxySSIHealthXLSX.SheetRow] = []
  let sampleOnly: Bool
  private let missingSharedStrings: Bool
  private(set) var sampleComplete = false
  private var row = 0
  private var column = -1
  private var cells: [Int: String] = [:]
  private var formulas = Set<Int>()
  private var isoDates = Set<Int>()
  private var formulaText: [Int: String] = [:]
  private var expression = ""
  private var collectingFormula = false
  private var text = ""
  private var type = ""
  private var collecting = false
  private var formula = false
  private var inlineDepth = 0
  private var sharedValueSeen = false
  private var previewValue = ""
  private var pendingArrayRange: ArrayRange?
  private var arrayFormulas: [ArrayRange: String] = [:]
  private var pendingShared: (index: SharedIndex, definition: Bool)?
  private var sharedFormulas: [SharedIndex: GalaxySSIHealthXLSXSharedFormula.Base] = [:]

  init(strings: [String], sampleOnly: Bool = false, missingSharedStrings: Bool = false) {
    self.strings = strings; self.sampleOnly = sampleOnly; self.missingSharedStrings = missingSharedStrings
  }

  func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
              qualifiedName: String?, attributes attrs: [String: String]) {
    if sampleOnly, inlineDepth > 0 { inlineDepth += 1; return }
    switch tag(name) {
    case "row":
      if sampleOnly, rows.count == 21 { sampleComplete = true; parser.abortParsing(); return }
      if Task.isCancelled { parser.abortParsing(); return }
      let next = attrs["r"].flatMap(Int.init) ?? row + 1
      guard next > row, next <= 1_048_576, rows.count < 501 else { parser.abortParsing(); return }
      row = next
      column = -1
      cells = [:]
      formulas = []
      isoDates = []
      formulaText = [:]
    case "c":
      let next = attrs["r"].flatMap { Self.column($0, row: row) } ?? (attrs["r"] == nil ? column + 1 : -1)
      guard next > column, next < (sampleOnly ? 256 : 64) else { parser.abortParsing(); return }
      column = next
      type = attrs["t", default: "n"]
      if sampleOnly, !["n", "b", "e", "str", "s", "inlineStr"].contains(type) { parser.abortParsing(); return }
      text = ""
      formula = false
      expression = ""
      if sampleOnly { sharedValueSeen = false }
      if sampleOnly { previewValue = "" }
      if sampleOnly { pendingArrayRange = nil }
      if sampleOnly { pendingShared = nil }
    case "is" where sampleOnly && type == "inlineStr":
      text = ""; inlineDepth = 1; collecting = true
    case "v":
      if !sampleOnly || type != "inlineStr" {
        if sampleOnly {
          if type == "s", sharedValueSeen { collecting = false; return }
          if type == "s" { sharedValueSeen = true }
          text = ""
        }
        collecting = true
      }
    case "t" where type == "inlineStr" && !sampleOnly: collecting = true
    case "f":
      if !sampleOnly || type != "s" {
        formula = true; collectingFormula = true
        if sampleOnly { expression = "" }
        if sampleOnly {
          pendingArrayRange = nil
          if type != "inlineStr", attrs["t"] == "array", let reference = attrs["ref"] {
            guard let range = ArrayRange(reference) else { parser.abortParsing(); return }
            pendingArrayRange = range
          }
          pendingShared = nil
          if type != "inlineStr", attrs["t"] == "shared" {
            let index: SharedIndex
            if let raw = attrs["si"] {
              guard let value = Int32(raw) else { parser.abortParsing(); return }
              index = .value(value)
            } else { index = .missing }
            if let reference = attrs["ref"], ArrayRange(reference) == nil { parser.abortParsing(); return }
            pendingShared = (index, attrs["ref"] != nil)
          }
        }
      }
    default: break
    }
  }

  func parser(_ parser: XMLParser, foundCharacters value: String) {
    if sampleOnly, Task.isCancelled { parser.abortParsing(); return }
    if collectingFormula {
      expression += value
      if !sampleOnly, expression.utf8.count > 8_192 { parser.abortParsing() }
      return
    }
    guard collecting else { return }
    text += value
    if !sampleOnly, text.utf8.count > 8_192 { parser.abortParsing() }
  }

  func parser(_ parser: XMLParser, foundCDATA data: Data) {
    guard sampleOnly else { return }
    guard let value = String(data: data, encoding: .utf8) else { parser.abortParsing(); return }
    self.parser(parser, foundCharacters: value)
  }

  func parser(_ parser: XMLParser, didEndElement name: String, namespaceURI: String?, qualifiedName: String?) {
    if sampleOnly, inlineDepth > 0 {
      inlineDepth -= 1
      if inlineDepth == 0 { collecting = false }
      return
    }
    switch tag(name) {
    case "f":
      collectingFormula = false
      if sampleOnly, let range = pendingArrayRange {
        guard arrayFormulas[range] != nil || arrayFormulas.count < 21 * 256 else { parser.abortParsing(); return }
        arrayFormulas[range] = expression
        pendingArrayRange = nil
      }
      if sampleOnly, let shared = pendingShared {
        if shared.definition {
          guard sharedFormulas[shared.index] != nil || sharedFormulas.count < 21 * 256 else { parser.abortParsing(); return }
          sharedFormulas[shared.index] = .init(expression: expression, row: row, column: column)
        } else {
          guard let base = sharedFormulas[shared.index] else { parser.abortParsing(); return }
          do { expression = try GalaxySSIHealthXLSXSharedFormula.translated(base, row: row, column: column) }
          catch { parser.abortParsing(); return }
        }
        pendingShared = nil
      }
    case "v":
      collecting = false
      if sampleOnly, type == "n" {
        if text.isEmpty { previewValue = "" }
        else {
          do { if let rendered = try GalaxySSIHealthXLSXPreviewNumber.render(text) { previewValue = rendered } }
          catch { parser.abortParsing(); return }
        }
      } else if sampleOnly, type == "b" {
        if text.isEmpty { previewValue = "" }
        else if text == "0" || text == "1" { previewValue = text == "1" ? "true" : "false" }
      }
    case "t": collecting = false
    case "c":
      var inheritedArray = false
      if sampleOnly, type != "s", type != "inlineStr", !formula || expression.isEmpty,
         let inherited = arrayFormulas.first(where: { $0.key.contains(row: row, column: column) })?.value {
        expression = inherited; formula = true; inheritedArray = true
      }
      if sampleOnly, type == "s", text.isEmpty {
        cells[column] = ""
      } else if sampleOnly, type == "s" {
        guard let reference = Int32(text), missingSharedStrings || reference >= 0 else { parser.abortParsing(); return }
        let index = Int(reference)
        cells[column] = missingSharedStrings || !strings.indices.contains(index) ? "" : strings[index]
      } else if type == "s" {
        guard let index = Int(text), strings.indices.contains(index) else { parser.abortParsing(); return }
        cells[column] = GalaxySSIHealthXLSXExport.decodeCellEscapes(strings[index])
      } else if type == "inlineStr" || type == "str" {
        cells[column] = sampleOnly ? text : GalaxySSIHealthXLSXExport.decodeCellEscapes(text)
      } else if sampleOnly, type == "b" || type == "n" {
        cells[column] = previewValue
      } else if type != "e" || sampleOnly { cells[column] = text }
      if formula, !sampleOnly || type == "inlineStr" || !expression.isEmpty || inheritedArray {
        formulas.insert(column)
        formulaText[column] = expression
      }
      if type == "d" { isoDates.insert(column) }
    case "row":
      if sampleOnly || !cells.isEmpty || !formulas.isEmpty {
        rows.append(.init(number: row, cells: cells, formulas: formulas, isoDates: isoDates,
                          formulaText: formulaText))
      }
    default: break
    }
  }

  private enum SharedIndex: Hashable { case missing, value(Int32) }

  private struct ArrayRange: Hashable {
    let firstRow: Int
    let lastRow: Int
    let firstColumn: Int
    let lastColumn: Int
    private static let address = try? NSRegularExpression(pattern: #"\A\$?([A-Za-z]{1,3})\$?([0-9]+)\z"#)

    init?(_ reference: String) {
      let ends = reference.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
      guard (1...2).contains(ends.count),
            let first = Self.position(String(ends[0])), let last = Self.position(String(ends[ends.count - 1])),
            first.row <= last.row, first.column <= last.column else { return nil }
      firstRow = first.row; lastRow = last.row
      firstColumn = first.column; lastColumn = last.column
    }

    func contains(row: Int, column: Int) -> Bool {
      (firstRow...lastRow).contains(row) && (firstColumn...lastColumn).contains(column)
    }

    private static func position(_ raw: String) -> (row: Int, column: Int)? {
      guard let address, let match = address.firstMatch(in: raw, range: NSRange(raw.startIndex..., in: raw)),
            let letters = Range(match.range(at: 1), in: raw), let digits = Range(match.range(at: 2), in: raw),
            let row = Int(raw[digits]), (1...1_048_576).contains(row),
            let column = GalaxySSIHealthXLSX.column(raw[letters].uppercased() + String(row), row: row)
      else { return nil }
      return (row, column)
    }
  }

  private static func column(_ reference: String, row: Int) -> Int? {
    GalaxySSIHealthXLSX.column(reference, row: row)
  }
}
