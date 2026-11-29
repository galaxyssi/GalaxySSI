import Foundation

enum GalaxySSIHealthLinkedSourcePreparation {
  struct Table: Equatable, Sendable {
    let name: String
    let data: Data
    let expected: Set<String>
  }

  struct Plan: Sendable {
    let reader: GalaxySSIHealthOriginalStore.LinkedExportReadSnapshot
    let selected: Set<UUID>
    let tables: [UUID: Table]

    func matches(_ other: Plan) -> Bool {
      reader.matches(other.reader) && selected == other.selected && tables == other.tables
    }

    func prepare(cancellation: Progress) throws -> Cache {
      try check(cancellation)
      var reports: [UUID: Data] = [:], hashes: [UUID: String] = [:]
      var bytes = 0
      for id in selected.sorted(by: { $0.uuidString < $1.uuidString }) {
        try check(cancellation)
        let data: Data
        do { data = try reader.read(id) }
        catch is CancellationError { throw CancellationError() }
        catch GalaxySSIHealthOriginalStore.Failure.stale { throw GalaxySSIHealthOriginalStore.Failure.stale }
        catch { continue }
        try check(cancellation)
        bytes += data.count
        guard bytes <= 48 * 1024 * 1024 else { throw GalaxySSIHealthOriginalStore.Failure.limit }
        reports[id] = data
      }
      for (id, table) in tables {
        try check(cancellation)
        let hash = GalaxySSIHealthLinkedExport.digest(table.data)
        try check(cancellation)
        hashes[id] = hash
        if table.expected.contains(hash) {
          bytes += table.data.count
          guard bytes <= 48 * 1024 * 1024 else { throw GalaxySSIHealthOriginalStore.Failure.limit }
        }
      }
      try check(cancellation)
      return .init(plan: self, reports: reports, tableHashes: hashes)
    }

    private func check(_ cancellation: Progress) throws {
      if cancellation.isCancelled { throw CancellationError() }
      try Task.checkCancellation()
    }
  }

  struct Cache: Sendable {
    let plan: Plan
    fileprivate let reports: [UUID: Data]
    fileprivate let tableHashes: [UUID: String]

    func report(_ original: GalaxySSIHealthOriginalStore.Original) throws -> Data {
      guard plan.reader.originals[original.id] == original, let data = reports[original.id]
      else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
      return data
    }

    func reportDigest(_ original: GalaxySSIHealthOriginalStore.Original) -> String? {
      reports[original.id] != nil && plan.reader.originals[original.id] == original ? original.sha256 : nil
    }

    func table(_ batch: GalaxySSIHealthTableImport.Batch) throws -> Data {
      guard let table = plan.tables[batch.id], table.name == batch.name, table.data == batch.data
      else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      return table.data
    }

    func tableDigest(_ id: UUID) -> String? { tableHashes[id] }
  }
}
