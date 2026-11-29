import CryptoKit
import Foundation

enum GalaxySSIHealthOCRBatch {
  static let pageSize = 20
  static let selectionLimit = 100
  typealias Review = GalaxySSIHealthReportReview

  static func text(_ key: String, _ fallback: String, _ language: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.ocr_batch." + key, fallback: fallback, language: language)
  }

  struct Selection: Codable, Equatable {
    let jobVersion: UUID
    let versions: Set<UUID>
  }

  struct Fields: Codable, Equatable {
    var metric: GalaxySSIHealthMetric?
    var unit: String
    var value: String
    var lower: String
    var pulse: String
    var reference: String
    var date: Date?
    var dateConfirmed: Bool
    var ownership: Bool

    var bounded: Bool {
      [unit, value, lower, pulse, reference].allSatisfy { $0.utf8.count <= 2000 } &&
        (date.map { $0.timeIntervalSince1970.isFinite } ?? true)
    }
  }

  struct Draft: Codable, Equatable {
    let version: UUID
    let job: UUID
    let jobVersion: UUID
    let source: Review.Source
    let fields: Fields
  }

  struct Candidate: Identifiable, Equatable {
    let source: Review.Source
    let excerpt: String
    let prefill: GalaxySSIHealthReportVision.Row
    let bounds: CGRect?
    var id: String { source.evidenceKey ?? "" }
  }

  struct Row: Identifiable {
    let candidate: Candidate
    let reviewed: Review.Item?
    let saved: Bool
    var id: String { candidate.id }
    var selectable: Bool {
      guard !saved, let reviewed, !reviewed.requiresUnitReview else { return false }
      return reviewed.reading.isValid && !reviewed.reading.deleted && reviewed.reading.revision == 0 &&
        reviewed.reading.reportSource == reviewed.source && reviewed.reading.measuredAt.timeIntervalSince1970 > 0 &&
        reviewed.reading.measuredAt <= Date().addingTimeInterval(60)
    }
  }

  struct Page {
    let rows: [Row]
    let offset: Int
    let total: Int
    var previous: Bool { offset > 0 }
    var next: Bool { offset + rows.count < total }
  }

  static func rows(job: GalaxySSIHealthRecognitionJobs.Job, archive: GalaxySSIHealthRecords.Archive) -> [Row] {
    let saved = Set(archive.revisions.compactMap(\.reportSource) + (archive.reportEvidence ?? []).map(\.source))
    let pending = Dictionary((archive.reportReview ?? []).map { ($0.source, $0) }, uniquingKeysWith: { first, _ in first })
    return candidates(job: job).map { candidate in
      let item = pending[candidate.source]
      let matches = item?.source.recognition == nil && item?.source.captureSource == candidate.source.captureSource &&
        item?.excerpt == candidate.excerpt
      return Row(candidate: candidate, reviewed: matches ? item : nil, saved: saved.contains(candidate.source))
    }
  }

  static func page(_ rows: [Row], offset: Int) -> Page {
    let last = max(0, (rows.count - 1) / pageSize * pageSize)
    let offset = min(last, max(0, offset / pageSize * pageSize))
    return Page(rows: Array(rows.dropFirst(offset).prefix(pageSize)), offset: offset, total: rows.count)
  }

  static func validSelection(_ versions: Set<UUID>, rows: [Row]) -> Set<UUID> {
    guard versions.count <= selectionLimit else { return [] }
    return versions.intersection(rows.filter(\.selectable).compactMap { $0.reviewed?.version })
  }

  static func restoredSelection(job: GalaxySSIHealthRecognitionJobs.Job, archive: GalaxySSIHealthRecords.Archive,
                                rows: [Row]) -> Set<UUID> {
    guard let stored = archive.ocrBatchSelections?[job.id], stored.jobVersion == job.version else { return [] }
    return validSelection(stored.versions, rows: rows)
  }

  static func validate(_ versions: Set<UUID>, expected: GalaxySSIHealthRecognitionJobs.Job,
                       archive: GalaxySSIHealthRecords.Archive) throws {
    guard !versions.isEmpty, versions.count <= selectionLimit, expected.phase != .running,
          archive.recognitionJobs?.contains(expected) == true,
          validSelection(versions, rows: rows(job: expected, archive: archive)) == versions
    else { throw GalaxySSIHealthRecords.Failure.stale }
  }

  static func candidates(job: GalaxySSIHealthRecognitionJobs.Job) -> [Candidate] {
    var result: [Candidate] = []
    for page in job.reviewPages {
      func append(_ metric: GalaxySSIHealthMetric, values: [String: String], unit: String,
                  lines: [GalaxySSIHealthRecognitionJobs.Line], reference: String = "") {
        guard let first = lines.first else { return }
        let excerpt = String(lines.map(\.text).joined(separator: "\n").prefix(500))
        let row = GalaxySSIHealthReportVision.Row(metric: metric, values: values, unit: unit, reference: reference, source: excerpt)
        let identity = job.id.uuidString + ":" + String(page.index) + ":" + row.id + ":" + lines.map(\.id).joined(separator: ":")
        let key = SHA256.hash(data: Data(identity.utf8)).map { String(format: "%02x", $0) }.joined()
        let source = Review.Source(original: job.original.id, sha256: job.original.sha256, page: page.index,
          region: first.ordinal, fromOCR: page.fromOCR, evidenceKey: key, captureSource: job.captureSource)
        let box = lines.dropFirst().reduce(first.bounds) { $0.union($1.bounds) }
        let bounded = [box.minX, box.minY, box.width, box.height].allSatisfy(\.isFinite) &&
          !box.isEmpty && box.minX >= 0 && box.minY >= 0 && box.maxX <= 1 && box.maxY <= 1
        result.append(.init(source: source, excerpt: excerpt, prefill: row, bounds: bounded ? box : nil))
      }
      var components: [String: [(GalaxySSIHealthRecognitionJobs.Line, String)]] = [:]
      for line in job.captureSource?.mode == .device ? aligned(page.lines) : page.lines {
        if let lab = GalaxySSIHealthOCRLabRow.parse(line.text) {
          append(lab.metric, values: ["value": lab.notation], unit: lab.unit ?? "", lines: [line], reference: lab.reference ?? "")
          continue
        }
        if let pair = match(pairPattern, in: line.text), safe(line.text, value: NSUnionRange(pair.range(at: 1), pair.range(at: 2))) {
          append(.bloodPressure, values: ["value": capture(pair, 1, line.text).replacingOccurrences(of: ",", with: "."),
            "diastolic": capture(pair, 2, line.text).replacingOccurrences(of: ",", with: ".")],
            unit: unit(line.text, metric: .bloodPressure), lines: [line])
          continue
        }
        for (field, pattern) in componentPatterns {
          guard let found = match(pattern, in: line.text), safe(line.text, value: found.range(at: 1)) else { continue }
          let value = capture(found, 1, line.text).replacingOccurrences(of: ",", with: ".")
          if field == "weight" { append(.weight, values: ["value": value], unit: unit(line.text, metric: .weight), lines: [line]) }
          else { components[field, default: []].append((line, value)) }
        }
      }
      let upper = components["systolic"] ?? [], lower = components["diastolic"] ?? [], pulse = components["pulse"] ?? []
      if upper.count == 1, lower.count == 1 {
        var lines = [upper[0].0, lower[0].0]
        var values = ["value": upper[0].1, "diastolic": lower[0].1]
        if pulse.count == 1 { values["pulse"] = pulse[0].1; lines.append(pulse[0].0) }
        let units = lines.map(\.text) + (job.captureSource?.mode == .device ? page.lines.map(\.text) : [])
        append(.bloodPressure, values: values, unit: unit(units.joined(separator: "\n"), metric: .bloodPressure), lines: lines)
      } else if upper.isEmpty, lower.isEmpty {
        for (line, value) in pulse { append(.heartRate, values: ["value": value], unit: unit(line.text, metric: .heartRate), lines: [line]) }
      }
    }
    var seen = Set<String>()
    return result.filter { seen.insert($0.id).inserted }
  }

  private static let number = #"([0-9]+(?:[.,][0-9]+)?)"#
  private static let pairPattern = #"(?:\u8840\u538B|\bBP\b|blood pressure)[\s:\uFF1A=]*(?:mmHg|kPa)?[\s:\uFF1A=]*"# + number + #"\s*[/\uFF0F]\s*"# + number
  private static let componentLabels = [
    "systolic": #"(?:\u6536\u7F29\u538B|\u9AD8\u538B|\bSYS\b|\bsystolic\b)"#,
    "diastolic": #"(?:\u8212\u5F20\u538B|\u4F4E\u538B|\bDIA\b|\bdiastolic\b)"#,
    "pulse": #"(?:\u8109\u640F|\u5FC3\u7387|\bPUL\b|\bpulse\b|\bheart rate\b)"#,
    "weight": #"(?:\u4F53\u91CD|\bweight\b)"#
  ]
  private static let componentPatterns = componentLabels.mapValues {
    $0 + #"[\s:\uFF1A=()\uFF08\uFF09]*(?:(?:mmHg|kPa|bpm|kg|lb)[\s:\uFF1A=()\uFF08\uFF09]*)?"# + number
  }
  private static let unitPatterns = ["mmHg": #"mmHg|\u6BEB\u7C73\u6C5E\u67F1"#, "kPa": #"\bkPa\b"#,
    "kg": #"\bkg\b|\u5343\u514B|\u516C\u65A4"#, "lb": #"\blbs?\b|\u78C5"#, "bpm": #"\bbpm\b|\u6B21\s*/\s*\u5206"#]
  private static let referencePattern = #"\u53C2\u8003|\u6B63\u5E38\u8303\u56F4|reference|range"#
  private static let unsafePrefix = #"[<>\u2264\u2265\u00B1~\uFF5E-]"#
  private static let unsafeSuffix = #"^\s*(?:[-\u2013\u2014~\uFF5E\u00B1/\uFF0F]|[.,][0-9]|[eE][+-]?[0-9]|\u81F3\s*[0-9])"#
  private static let regexes: [String: NSRegularExpression] = {
    let patterns = [number, "^" + number + "$", pairPattern, referencePattern, unsafePrefix, unsafeSuffix] +
      Array(componentLabels.values) + Array(componentPatterns.values) + Array(unitPatterns.values)
    return Dictionary(uniqueKeysWithValues: Set(patterns).compactMap { pattern in
      (try? NSRegularExpression(pattern: pattern, options: .caseInsensitive)).map { (pattern, $0) }
    })
  }()

  private static func unit(_ text: String, metric: GalaxySSIHealthMetric) -> String {
    let found = metric.units.filter { unitPatterns[$0].flatMap { match($0, in: text) } != nil }
    return found.count == 1 ? found[0] : ""
  }
  private static func aligned(_ lines: [GalaxySSIHealthRecognitionJobs.Line]) -> [GalaxySSIHealthRecognitionJobs.Line] {
    lines.map { line in
      guard componentLabels.filter({ $0.key != "weight" }).values.contains(where: { match($0, in: line.text) != nil }),
            match(number, in: line.text) == nil else { return line }
      let nearby = lines.filter {
        match("^" + number + "$", in: $0.text.trimmingCharacters(in: .whitespaces)) != nil &&
          abs($0.bounds.midY - line.bounds.midY) <= max(0.025, line.bounds.height)
      }
      guard nearby.count == 1, let value = nearby.first, line.text.count + value.text.count < 500 else { return line }
      return .init(id: line.id, ordinal: line.ordinal, text: line.text + "\n" + value.text, bounds: line.bounds.union(value.bounds))
    }
  }
  private static func safe(_ text: String, value: NSRange) -> Bool {
    guard let range = Range(value, in: text), match(referencePattern, in: text) == nil else { return false }
    let before = String(text[..<range.lowerBound].suffix(3))
    let after = String(text[range.upperBound...])
    return match(unsafePrefix, in: before) == nil && match(unsafeSuffix, in: after) == nil
  }
  private static func match(_ pattern: String, in text: String) -> NSTextCheckingResult? {
    guard text.utf8.count <= 8_192, let regex = regexes[pattern] else { return nil }
    return regex.firstMatch(in: text, range: NSRange(text.startIndex..<text.endIndex, in: text))
  }
  private static func capture(_ found: NSTextCheckingResult, _ group: Int, _ text: String) -> String {
    Range(found.range(at: group), in: text).map { String(text[$0]) } ?? ""
  }
}
