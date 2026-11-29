import CryptoKit
import Foundation

enum GalaxySSIHealthTableImport {
  static let maximumBytes = 1_048_576
  private static let maximumRows = 500
  private static let maximumColumns = 64

  enum Failure: Error { case malformed, limit, mapping, stale }
  enum DateStyle: String, CaseIterable, Codable {
    case iso, localTime, day, excel, localMinute, slashYearFirst, slashDayFirst, slashMonthFirst

    var formatLabel: String {
      switch self {
      case .iso: return "ISO 8601"
      case .localTime: return "yyyy-MM-dd HH:mm:ss"
      case .day: return "yyyy-MM-dd"
      case .localMinute: return "yyyy-MM-dd HH:mm"
      case .slashYearFirst: return "yyyy/MM/dd HH:mm"
      case .slashDayFirst: return "dd/MM/yyyy HH:mm"
      case .slashMonthFirst: return "MM/dd/yyyy HH:mm"
      case .excel: return "Excel"
      }
    }
  }
  enum Status: String { case ready, duplicate, missing, invalid }

  struct DateOnlyDecision: Codable, Equatable {
    let sourceDate: String
    let chosenMinute: Int
    let resolvedTime: Date

    var clock: String {
      Self.clock(chosenMinute)
    }

    static func clock(_ minute: Int) -> String {
      String(format: "%02lld:%02lld", Int64(minute / 60), Int64(minute % 60))
    }
  }

  struct Source: Codable, Equatable {
    let batch: UUID
    let row: Int
    let sha256: String
    var sheet: String?
    var worksheetPath: String?
    var columns: [String: Int]?
    var dateOnlyDecision: DateOnlyDecision?
    var excelDate1904: Bool?
  }

  struct EvidenceTarget: Codable, Equatable {
    let record: UUID
    let revision: Int
  }

  struct Evidence: Codable, Equatable {
    let target: EvidenceTarget
    let source: Source
  }

  struct LinkedReading: Equatable, Identifiable {
    let reading: GalaxySSIHealthReading
    let source: Source
    let secondary: Bool
    var id: String { "\(reading.id):\(reading.revision):\(source.row):\(secondary)" }
  }

  static func linkedReadings(batch: Batch, revisions: [GalaxySSIHealthReading],
                             current: [GalaxySSIHealthReading], evidence: [Evidence]) -> [LinkedReading] {
    guard batch.undone == nil else { return [] }
    let hash = digest(batch.data)
    let live = Set(current.map(\.id))
    let primary = current.compactMap { reading -> LinkedReading? in
      guard let source = reading.tableSource, source.batch == batch.id, source.sha256 == hash else { return nil }
      return .init(reading: reading, source: source, secondary: false)
    }
    let secondary = evidence.compactMap { link -> LinkedReading? in
      guard link.source.batch == batch.id, link.source.sha256 == hash, live.contains(link.target.record),
            let reading = revisions.last(where: {
              $0.id == link.target.record && $0.revision == link.target.revision && !$0.deleted
            }) else { return nil }
      return .init(reading: reading, source: link.source, secondary: true)
    }
    return (primary + secondary).sorted { ($0.source.row, $0.id) < ($1.source.row, $1.id) }
  }

  static func exportLinkedReadings(_ linked: [LinkedReading], batch: Batch) throws -> Data {
    struct Manifest: Encodable {
      let version = 1
      let sourcePath: String
      let links: [Evidence]
    }
    var seen = Set<String>()
    let readings = linked.map(\.reading).filter { seen.insert("\($0.id):\($0.revision)").inserted }
    let csv = try GalaxySSIHealthMeasurementExport.encode(readings, as: .csv, includeNotes: false)
    let ext = URL(fileURLWithPath: batch.name).pathExtension.lowercased()
    let path = "original." + (["csv", "xlsx", "json"].contains(ext) ? ext : "data")
    let links = linked.map { Evidence(target: .init(record: $0.reading.id, revision: $0.reading.revision), source: $0.source) }
    return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: [
      .init(path: "measurements.csv", data: csv), .init(path: path, data: batch.data),
      .init(path: "manifest.json", data: try JSONEncoder().encode(Manifest(sourcePath: path, links: links)))
    ])
  }

  struct Batch: Codable, Identifiable {
    let id: UUID
    let name: String
    let at: Date
    let data: Data
    let inserted: Int
    var undone: Int?
    var linked: Int?
    var sourceDigest: String?

    static func scopedOriginal(for id: UUID, in batches: [Self]) -> Self? {
      guard let entry = batches.first(where: { $0.id == id }),
            let retained = original(for: id, in: batches) else { return nil }
      if let expected = entry.sourceDigest,
         GalaxySSIHealthTableImport.digest(retained.data) != expected { return nil }
      // Equal bytes may be retained by another import; its identity and undo state are not ours.
      return Self(id: entry.id, name: entry.name, at: entry.at, data: retained.data,
                  inserted: entry.inserted, undone: entry.undone, linked: entry.linked,
                  sourceDigest: entry.sourceDigest)
    }

    static func original(for id: UUID, in batches: [Self]) -> Self? {
      guard let entry = batches.first(where: { $0.id == id }) else { return nil }
      if !entry.data.isEmpty { return entry }
      guard let digest = entry.sourceDigest else { return nil }
      return batches.first { !$0.data.isEmpty && GalaxySSIHealthTableImport.digest($0.data) == digest }
    }
  }

  struct Table {
    let headers: [String]
    let rows: [[String]]
    var sheet: String?
    var sheetPath: String?
    var rowNumbers: [Int]?
    var formulas: [Set<Int>]?
    var date1904: Bool?
    var isoDates: [Set<Int>]?
  }

  struct Mapping: Equatable, Codable {
    var metric = GalaxySSIHealthMetric.bloodPressure
    var value = -1
    var date = -1
    var lower = -1
    var pulse = -1
    var notes = -1
    var confirmedUnit = false
    var dateStyle = DateStyle.iso
    var localZone = TimeZone.current
    var useFormulaCache = false
    var unitOverride: String?
    var dateOnlyMinute: Int?

    var sourceColumns: [String: Int] {
      var result = ["value": value, "measured_at": date, "notes": notes]
      if metric == .bloodPressure { result["diastolic"] = lower; result["pulse"] = pulse }
      return result.filter { $0.value >= 0 }
    }
  }

  struct Row: Identifiable {
    let id: Int
    let status: Status
    let reading: GalaxySSIHealthReading?
    let rawValue: String
    let rawDate: String
    var duplicateTarget: EvidenceTarget?
    var needsDateOnlyTime = false
    var dateOnlyDecision: DateOnlyDecision?
    var excelDate1904: Bool?

    func source(batch: UUID, sha256: String, table: Table, mapping: Mapping) -> Source {
      .init(batch: batch, row: id, sha256: sha256, sheet: table.sheet, worksheetPath: table.sheetPath,
            columns: mapping.sourceColumns, dateOnlyDecision: dateOnlyDecision, excelDate1904: excelDate1904)
    }
  }

  static func parse(_ data: Data, json: Bool) throws -> Table {
    guard !data.isEmpty, data.count <= maximumBytes else { throw Failure.limit }
    if json { return try parseJSON(data) }
    return try parseCSV(data)
  }

  static func preview(_ table: Table, mapping: Mapping, current: [GalaxySSIHealthReading]) throws -> [Row] {
    let isPressure = mapping.metric == .bloodPressure
    let required = isPressure ? [mapping.value, mapping.date, mapping.lower] : [mapping.value, mapping.date]
    let optional = (isPressure ? [mapping.pulse, mapping.notes] : [mapping.notes]).filter { $0 >= 0 }
    let used = required + optional
    guard mapping.confirmedUnit, mapping.dateStyle != .excel || table.date1904 != nil,
          Set(used).count == used.count,
          used.allSatisfy({ table.headers.indices.contains($0) }) else { throw Failure.mapping }
    let now = Date()
    var accepted = current.filter { $0.metric == mapping.metric }
    return table.rows.enumerated().map { index, values in
      func cell(_ column: Int) -> String { values.indices.contains(column) ? values[column] : "" }
      func token(_ column: Int) -> String { cell(column).trimmingCharacters(in: .whitespacesAndNewlines) }
      let rawValue = token(mapping.value), rawDate = token(mapping.date)
      func row(_ status: Status, _ reading: GalaxySSIHealthReading? = nil,
               decision: DateOnlyDecision? = nil, excelDate1904: Bool? = nil, needsTime: Bool = false) -> Row {
        Row(id: table.rowNumbers?[index] ?? index + 1, status: status, reading: reading, rawValue: rawValue,
            rawDate: rawDate, needsDateOnlyTime: needsTime, dateOnlyDecision: decision, excelDate1904: excelDate1904)
      }
      if !mapping.useFormulaCache, let formulas = table.formulas?[index],
         used.contains(where: { formulas.contains($0) }) { return row(.invalid) }
      guard required.allSatisfy({ !token($0).isEmpty }) else { return row(.missing) }
      let parsed: GalaxySSIHealthXLSX.Timestamp
      var excelDate1904: Bool?
      if table.isoDates?[index].contains(mapping.date) == true {
        parsed = GalaxySSIHealthXLSX.isoTimestamp(rawDate, zone: mapping.localZone, chosenMinute: mapping.dateOnlyMinute)
      } else if mapping.dateStyle == .excel, let serial = number(rawDate), let date1904 = table.date1904 {
        excelDate1904 = date1904
        parsed = GalaxySSIHealthXLSX.excelTimestamp(serial: serial, date1904: date1904,
          zone: mapping.localZone, chosenMinute: mapping.dateOnlyMinute)
      } else {
        parsed = textTimestamp(rawDate, mapping: mapping)
      }
      let time: Date
      let decision: DateOnlyDecision?
      switch parsed {
      case .needsTime: return row(.missing, needsTime: true)
      case .invalid: return row(.invalid)
      case .resolved(let date, let usedDateOnlyTime):
        time = date
        decision = usedDateOnlyTime ? mapping.dateOnlyMinute.map {
          .init(sourceDate: rawDate, chosenMinute: $0, resolvedTime: date)
        } : nil
      }
      let reported = GalaxySSIHealthReportedResult.parse(rawValue, metric: mapping.metric)
      let value = reported == nil ? number(rawValue) : nil
      guard value != nil || reported != nil, time <= now else { return row(.invalid) }
      let lower = isPressure ? number(token(mapping.lower)) : nil
      let pulseText = isPressure ? token(mapping.pulse) : ""
      let pulse = number(pulseText)
      guard pulseText.isEmpty || pulse != nil else { return row(.invalid) }
      let reading = GalaxySSIHealthReading(metric: mapping.metric, measuredAt: time, value: value,
        diastolic: lower, pulse: pulse, notes: cell(mapping.notes), reported: reported, reportedNotation: rawValue,
        unitOverride: reported?.kind == .qualitative ? "" : mapping.unitOverride)
      guard reading.isValid else { return row(.invalid) }
      guard !accepted.contains(where: { $0.sameMeasurement(as: reading) }) else {
        var duplicate = row(.duplicate, reading, decision: decision, excelDate1904: excelDate1904)
        let exact = current.filter { !$0.deleted && $0.revision > 0 && $0.measuredAt == reading.measuredAt &&
          $0.sameMeasurement(as: reading) }
        if exact.count == 1, let match = exact.first {
          duplicate.duplicateTarget = EvidenceTarget(record: match.id, revision: match.revision)
        }
        return duplicate
      }
      accepted.append(reading)
      return row(.ready, reading, decision: decision, excelDate1904: excelDate1904)
    }
  }

  private static func textTimestamp(_ raw: String, mapping: Mapping) -> GalaxySSIHealthXLSX.Timestamp {
    let style = mapping.dateStyle
    if style == .excel { return .invalid }
    let normalized: String
    if style == .iso {
      normalized = raw.replacingOccurrences(of: "t", with: "T").replacingOccurrences(of: "z", with: "Z")
    } else {
      let fields = raw.split(separator: " ", omittingEmptySubsequences: false)
      guard let day = fields.first, fields.count <= 2 else { return .invalid }
      let date: String
      switch style {
      case .slashYearFirst, .slashDayFirst, .slashMonthFirst:
        let parts = day.split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 3 else { return .invalid }
        if style == .slashYearFirst { date = parts.joined(separator: "-") }
        else if style == .slashDayFirst { date = "\(parts[2])-\(parts[1])-\(parts[0])" }
        else { date = "\(parts[2])-\(parts[0])-\(parts[1])" }
      default:
        date = String(day)
      }
      guard date.utf8.count == 10, !date.contains("T") else { return .invalid }
      if fields.count == 2 {
        let clock = fields[1]
        let width = style == .localTime ? 8 : 5
        guard style != .day, clock.utf8.count == width,
              clock.utf8.allSatisfy({ (48...57).contains($0) || $0 == 58 }) else { return .invalid }
        normalized = date + "T" + clock
      } else {
        normalized = date
      }
    }
    return GalaxySSIHealthXLSX.isoTimestamp(normalized, zone: mapping.localZone, chosenMinute: mapping.dateOnlyMinute)
  }

  static func digest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  private static func number(_ text: String) -> Decimal? {
    guard text.utf8.count <= 64,
          text.range(of: #"^[+-]?(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)$"#, options: .regularExpression) != nil
    else { return nil }
    return Decimal(string: text, locale: Locale(identifier: "en_US_POSIX"))
  }

  private static func parseCSV(_ data: Data) throws -> Table {
    let rows = try csvRecords(data)
    guard let header = rows.first, header.count >= 2, rows.count > 1,
          rows.dropFirst().allSatisfy({ $0.count <= header.count }) else { throw Failure.malformed }
    return Table(headers: header, rows: Array(rows.dropFirst()))
  }

  static func csvRecords(_ data: Data, sampleOnly: Bool = false, delimiter: UInt8 = 44) throws -> [[String]] {
    let budget = sampleOnly ? GalaxySSIHealthStructuredText.maximumBytes : maximumBytes
    let sourceLimit = sampleOnly ? GalaxySSIHealthOriginalStore.maximumStructuredFileBytes : maximumBytes
    guard !data.isEmpty, data.count <= sourceLimit, [UInt8(44), 59, 9].contains(delimiter), sampleOnly || delimiter == 44
    else { throw Failure.limit }
    try Task.checkCancellation()
    if !sampleOnly {
      guard String(data: data, encoding: .utf8) != nil else { throw Failure.malformed }
    }
    var input = try GalaxySSIHealthCSVInput(data, budget: budget, allowsUTF16: sampleOnly)
    let fieldBytes = sampleOnly ? GalaxySSIHealthStructuredText.maximumCellUnits * (input.width == 1 ? 3 : 2) : 8_192
    var lastCancellationCheck = input.cursor
    var rows: [[String]] = [], row: [String] = [], field: [UInt8] = []
    var quoted = false, closed = false
    func endField() throws {
      guard row.count < (sampleOnly ? 16_384 : maximumColumns), field.count <= fieldBytes else { throw Failure.limit }
      let value: String
      if sampleOnly { value = try input.decoded(field) }
      else { value = String(decoding: field, as: UTF8.self) }
      guard !sampleOnly || value.utf16.count <= GalaxySSIHealthStructuredText.maximumCellUnits else { throw Failure.limit }
      row.append(value)
      field.removeAll(keepingCapacity: true)
      closed = false
    }
    func endRow() throws {
      try endField()
      if sampleOnly || row.contains(where: { !$0.isEmpty }) {
        guard rows.count < (sampleOnly ? 21 : maximumRows + 1) else { throw Failure.limit }
        rows.append(row)
      }
      row.removeAll(keepingCapacity: true)
    }
    while true {
      if sampleOnly, rows.count == 21 { return rows }
      if input.cursor - lastCancellationCheck >= 4096 {
        try Task.checkCancellation()
        lastCancellationCheck = input.cursor
      }
      guard let byte = try input.next() else { break }
      if quoted {
        if byte == 34 {
          if try input.peek() == 34 { input.append(34, to: &field); _ = try input.next() }
          else { quoted = false; closed = true }
        } else { input.append(byte, to: &field) }
      } else if byte == UInt16(delimiter) {
        try endField()
      } else if byte == 13 || byte == 10 {
        if byte == 13, try input.peek() == 10 { _ = try input.next() }
        try endRow()
      } else if !closed, byte == 34, field.isEmpty {
        quoted = true
      } else if !closed, byte != 34 {
        input.append(byte, to: &field)
      } else { throw Failure.malformed }
      if field.count > fieldBytes { throw Failure.limit }
    }
    guard !quoted else { throw Failure.malformed }
    if !row.isEmpty || !field.isEmpty || closed { try endRow() }
    return rows
  }

  private struct JSONRow: Decodable {
    let cells: [String: Cell]
    init(from decoder: Decoder) throws {
      cells = try decoder.singleValueContainer().decode([String: Cell].self)
    }
  }

  private struct JSONEnvelope: Decodable { let measurements: [JSONRow] }

  private struct Cell: Decodable {
    let text: String
    init(from decoder: Decoder) throws {
      let value = try decoder.singleValueContainer()
      if value.decodeNil() { text = "" }
      else if let string = try? value.decode(String.self) { text = string }
      else if let decimal = try? value.decode(Decimal.self), !decimal.isNaN {
        text = NSDecimalNumber(decimal: decimal).description(withLocale: Locale(identifier: "en_US_POSIX"))
      } else if let boolean = try? value.decode(Bool.self) { text = boolean ? "true" : "false" }
      else { throw Failure.malformed }
      guard text.utf8.count <= 8_192 else { throw Failure.limit }
    }
  }

  private static func parseJSON(_ data: Data) throws -> Table {
    let decoder = JSONDecoder()
    let rows: [JSONRow]
    if let array = try? decoder.decode([JSONRow].self, from: data) { rows = array }
    else { rows = try decoder.decode(JSONEnvelope.self, from: data).measurements }
    guard !rows.isEmpty, rows.count <= maximumRows else { throw Failure.limit }
    var columns = Set<String>()
    for row in rows {
      columns.formUnion(row.cells.keys)
      guard columns.count <= maximumColumns else { throw Failure.limit }
    }
    let headers = columns.sorted()
    guard headers.count >= 2 else { throw Failure.malformed }
    return Table(headers: headers, rows: rows.map { row in headers.map { row.cells[$0]?.text ?? "" } })
  }
}
