import CryptoKit
import Foundation

enum GalaxySSIHealthLinkedExport {
  struct Choices: Equatable {
    var camera = false
    var uploaded = false
    var unknown = false
    var enabled: Bool { camera || uploaded || unknown }
  }

  enum Status: String, Codable, CaseIterable {
    case included, unselected, missing, unreadable, mismatched
  }

  struct Link: Codable, Equatable {
    let record: UUID
    let revision: Int
    let original: UUID
    let source: String
    let location: Int
    let region: Int?
    let evidenceKey: String?
    let worksheet: String?
    let worksheetPath: String?
    let columns: [String: Int]?
    let secondary: Bool
    let status: Status
    let sha256: String
    let path: String?
  }

  struct Package {
    let links: [Link]
    let files: [AgentRuntimeProjectArchiveEntry]

    func zip(measurements: Data, format: GalaxySSIHealthMeasurementExport.Format) throws -> Data {
      try encodingInput(format: format).zip(measurements: measurements)
    }

    func encodingInput(format: GalaxySSIHealthMeasurementExport.Format) throws -> EncodingInput {
      struct Manifest: Encodable {
        let version = 1
        let dataFile: String
        let links: [Link]
      }
      let path = "measurements." + format.rawValue
      let encoder = JSONEncoder()
      encoder.outputFormatting = [.sortedKeys]
      let manifest = try encoder.encode(Manifest(dataFile: path, links: links))
      return .init(path: path, manifest: manifest, files: files.map { .init(path: $0.path, data: $0.data) })
    }
  }

  struct EncodingInput: Sendable {
    struct File: Sendable { let path: String; let data: Data }
    fileprivate let path: String
    fileprivate let manifest: Data
    fileprivate let files: [File]

    func zip(measurements: Data) throws -> Data {
      let entries = [AgentRuntimeProjectArchiveEntry(path: path, data: measurements),
                     .init(path: "manifest.json", data: manifest)] + files.map { AgentRuntimeProjectArchiveEntry(path: $0.path, data: $0.data) }
      guard entries.reduce(0, { $0 + $1.data.count }) <= 64 * 1024 * 1024 else {
        throw GalaxySSIHealthOriginalStore.Failure.limit
      }
      return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: entries)
    }
  }

  @MainActor
  static func prepare(_ readings: [GalaxySSIHealthReading], batches: [GalaxySSIHealthTableImport.Batch],
                      store: GalaxySSIHealthOriginalStore, choices: Choices,
                      reportEvidence: [GalaxySSIHealthReportReview.Evidence] = [],
                      tableEvidence: [GalaxySSIHealthTableImport.Evidence] = [],
                      sources: GalaxySSIHealthLinkedSourcePreparation.Cache? = nil) throws -> Package {
    try store.withRestoreLease { lease in
      try store.reconcileRestores(lease: lease)
      if let sources {
        let current = try sourceReadPlan(readings, batches: batches, store: store, choices: choices,
          reportEvidence: reportEvidence, tableEvidence: tableEvidence, lease: lease)
        guard sources.plan.matches(current) else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      }
      return try prepare(readings, batches: batches, store: store, choices: choices,
                         reportEvidence: reportEvidence, tableEvidence: tableEvidence, lease: lease, sources: sources)
    }
  }

  @MainActor
  private static func prepare(_ readings: [GalaxySSIHealthReading], batches: [GalaxySSIHealthTableImport.Batch],
    store: GalaxySSIHealthOriginalStore, choices: Choices, reportEvidence: [GalaxySSIHealthReportReview.Evidence],
    tableEvidence: [GalaxySSIHealthTableImport.Evidence], lease: GalaxySSIHealthOriginalStore.RestoreLease,
    sources: GalaxySSIHealthLinkedSourcePreparation.Cache?) throws -> Package {
    let originals: [UUID: GalaxySSIHealthOriginalStore.Original], removed: Set<UUID>
    if let sources {
      originals = sources.plan.reader.originals
      removed = sources.plan.reader.removed
    } else {
      let listing = try store.list(lease: lease)
      originals = Dictionary(uniqueKeysWithValues: listing.originals.map { ($0.id, $0) })
      removed = Set(listing.removed.map(\.id)).union(listing.pendingRemovals)
    }
    let reports = Dictionary(grouping: reportEvidence, by: \.target)
    let tables = Dictionary(grouping: tableEvidence) {
      GalaxySSIHealthReportReview.Target(record: $0.target.record, revision: $0.target.revision)
    }
    var bytes = 0
    var links: [Link] = []
    var files: [String: Data] = [:]
    var checks: [String: Status] = [:]
    func append(_ reading: GalaxySSIHealthReading, original: UUID, source: String, location: Int,
                expected: String, path: String?, status: Status, secondary: Bool, region: Int? = nil, evidenceKey: String? = nil,
                table: GalaxySSIHealthTableImport.Source? = nil) throws {
      guard links.count < 20_000 else { throw GalaxySSIHealthOriginalStore.Failure.limit }
      links.append(.init(record: reading.id, revision: reading.revision, original: original, source: source,
                         location: location, region: region, evidenceKey: evidenceKey,
                         worksheet: table?.sheet, worksheetPath: table?.worksheetPath,
                         columns: table?.columns, secondary: secondary, status: status, sha256: expected,
                         path: status == .included ? path : nil))
    }
    func verified(_ path: String, expected: String, cachedDigest: String? = nil, read: () throws -> Data) throws -> Status {
      let check = path + ":" + expected
      if let status = checks[check] { return status }
      let status: Status
      if let data = try? read() {
        if (cachedDigest ?? digest(data)) != expected { status = .mismatched }
        else {
          if files[path] == nil {
            bytes += data.count
            guard bytes <= 48 * 1024 * 1024 else { throw GalaxySSIHealthOriginalStore.Failure.limit }
            files[path] = data
          }
          status = .included
        }
      } else { status = .unreadable }
      checks[check] = status
      return status
    }
    func appendReport(_ report: GalaxySSIHealthReportReview.Source, reading: GalaxySSIHealthReading,
                      secondary: Bool) throws {
      guard let original = originals[report.original] else {
        let exists = try !removed.contains(report.original) &&
          (sources?.plan.reader.present.contains(report.original) ?? store.containsOriginalFile(report.original))
        try append(reading, original: report.original, source: "report", location: report.page,
                   expected: report.sha256, path: nil, status: exists ? .unreadable : .missing,
                   secondary: secondary, region: report.region, evidenceKey: report.evidenceKey)
        return
      }
      let selected: Bool
      switch original.acquisition {
      case .camera?: selected = choices.camera
      case .uploaded?: selected = choices.uploaded
      case nil: selected = choices.unknown
      }
      let path = original.entryPath
      let status: Status
      if !selected { status = .unselected }
      else if !original.kind.isReport || original.sha256 != report.sha256 ||
        (original.kind == .image && (!report.fromOCR || report.page != 0)) { status = .mismatched }
      else {
        status = try verified(path, expected: report.sha256, cachedDigest: sources?.reportDigest(original)) {
          if let sources { return try sources.report(original) }
          return try store.read(original, lease: lease)
        }
      }
      try append(reading, original: original.id, source: original.acquisition?.rawValue ?? "unknown",
                 location: report.page, expected: report.sha256, path: path, status: status,
                 secondary: secondary, region: report.region, evidenceKey: report.evidenceKey)
    }
    func appendTable(_ table: GalaxySSIHealthTableImport.Source, reading: GalaxySSIHealthReading,
                     secondary: Bool) throws {
      let batch = GalaxySSIHealthTableImport.Batch.original(for: table.batch, in: batches)
      let ext = batch.map { URL(fileURLWithPath: $0.name).pathExtension.lowercased() } ?? ""
      let path = "tables/" + (batch?.id ?? table.batch).uuidString.lowercased() + "." +
        (["csv", "json", "xlsx"].contains(ext) ? ext : "data")
      let status: Status
      if !choices.uploaded { status = .unselected }
      else if let batch, !batch.data.isEmpty {
        status = try verified(path, expected: table.sha256, cachedDigest: sources?.tableDigest(batch.id)) {
          if let sources { return try sources.table(batch) }
          return batch.data
        }
      }
      else { status = .missing }
      try append(reading, original: table.batch, source: "table", location: table.row,
                 expected: table.sha256, path: path, status: status, secondary: secondary, table: table)
    }
    for reading in readings {
      if let report = reading.reportSource { try appendReport(report, reading: reading, secondary: false) }
      if let table = reading.tableSource { try appendTable(table, reading: reading, secondary: false) }
      let target = GalaxySSIHealthReportReview.Target(record: reading.id, revision: reading.revision)
      for evidence in reports[target] ?? [] { try appendReport(evidence.source, reading: reading, secondary: true) }
      for evidence in tables[target] ?? [] { try appendTable(evidence.source, reading: reading, secondary: true) }
    }
    return Package(links: links, files: files.keys.sorted().compactMap { path in
      files[path].map { .init(path: path, data: $0) }
    })
  }

  @MainActor
  static func sourceReadPlan(_ readings: [GalaxySSIHealthReading], batches: [GalaxySSIHealthTableImport.Batch],
    store: GalaxySSIHealthOriginalStore, choices: Choices,
    reportEvidence: [GalaxySSIHealthReportReview.Evidence] = [],
    tableEvidence: [GalaxySSIHealthTableImport.Evidence] = []) throws -> GalaxySSIHealthLinkedSourcePreparation.Plan {
    try store.withRestoreLease { lease in
      try store.reconcileRestores(lease: lease)
      return try sourceReadPlan(readings, batches: batches, store: store, choices: choices,
        reportEvidence: reportEvidence, tableEvidence: tableEvidence, lease: lease)
    }
  }

  @MainActor
  private static func sourceReadPlan(_ readings: [GalaxySSIHealthReading], batches: [GalaxySSIHealthTableImport.Batch],
    store: GalaxySSIHealthOriginalStore, choices: Choices, reportEvidence: [GalaxySSIHealthReportReview.Evidence],
    tableEvidence: [GalaxySSIHealthTableImport.Evidence], lease: GalaxySSIHealthOriginalStore.RestoreLease)
    throws -> GalaxySSIHealthLinkedSourcePreparation.Plan {
    let targets = Set(readings.map { GalaxySSIHealthReportReview.Target(record: $0.id, revision: $0.revision) })
    let reports = readings.compactMap(\.reportSource) + reportEvidence.filter { targets.contains($0.target) }.map(\.source)
    let tables = readings.compactMap(\.tableSource) + tableEvidence.filter {
      targets.contains(.init(record: $0.target.record, revision: $0.target.revision))
    }.map(\.source)
    guard reports.count + tables.count <= 20_000 else { throw GalaxySSIHealthOriginalStore.Failure.limit }
    let listing = try store.list(lease: lease), referenced = Set(reports.map(\.original))
    let originals = Dictionary(uniqueKeysWithValues: listing.originals.filter { referenced.contains($0.id) }.map { ($0.id, $0) })
    var selected: Set<UUID> = []
    for report in reports {
      guard let original = originals[report.original], original.sha256 == report.sha256,
            original.kind == .image || original.kind == .pdf,
            original.kind != .image || (report.fromOCR && report.page == 0) else { continue }
      let allowed: Bool
      switch original.acquisition {
      case .camera?: allowed = choices.camera
      case .uploaded?: allowed = choices.uploaded
      case nil: allowed = choices.unknown
      }
      if allowed { selected.insert(original.id) }
    }
    var chosenTables: [UUID: GalaxySSIHealthLinkedSourcePreparation.Table] = [:]
    if choices.uploaded {
      for source in tables {
        guard let batch = GalaxySSIHealthTableImport.Batch.original(for: source.batch, in: batches), !batch.data.isEmpty else { continue }
        chosenTables[batch.id] = .init(name: batch.name, data: batch.data,
          expected: (chosenTables[batch.id]?.expected ?? []).union([source.sha256]))
      }
    }
    let removed = Set(listing.removed.map(\.id)).union(listing.pendingRemovals)
    return .init(reader: try store.linkedExportReadSnapshot(originals: originals, referenced: referenced, selected: selected,
      removed: removed, lease: lease), selected: selected, tables: chosenTables)
  }

  static func digest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }
}
