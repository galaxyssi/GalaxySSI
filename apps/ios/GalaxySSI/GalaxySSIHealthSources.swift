import CryptoKit
import Foundation

enum GalaxySSIHealthSources {
  struct Manual { let metric: GalaxySSIHealthMetric; let at: Date }
  struct Local {
    let measurements: Int
    let imports: Int
    var originals: Int?
    var unreadableOriginals = 0
    let manual: Manual?
    let hasDraft: Bool
    let bluetoothAt: Date?
  }

  // The completed snapshot contains value metadata only, never stores or native device objects.
  struct Snapshot: @unchecked Sendable {
    let local: Local?
    let coverage: GalaxySSIHealthSourceAttention?
    let importHistory: [GalaxySSIHealthKitImport.Scope: Date]?
  }

  private struct Archive: Decodable {
    let version: Int
    let revisions: [GalaxySSIHealthReading]
    let originalIndex: GalaxySSIHealthOriginalStore.Index?
    let draft: GalaxySSIHealthDraft?
    let derivesOverview: Bool?
    let healthKitImportedAt: [GalaxySSIHealthKitImport.Scope: Date]?
  }

  struct Projection {
    var local: Local
    let importHistory: [GalaxySSIHealthKitImport.Scope: Date]
  }

  static func project(_ data: Data?, now: Date) throws -> Projection {
    guard let data else {
      return .init(local: .init(measurements: 0, imports: 0, originals: nil, manual: nil, hasDraft: false, bluetoothAt: nil), importHistory: [:])
    }
    let archive = try JSONDecoder().decode(Archive.self, from: data)
    guard archive.version == 1 else { throw CocoaError(.fileReadCorruptFile) }
    var latest: [UUID: GalaxySSIHealthReading] = [:]
    for reading in archive.revisions {
      try Task.checkCancellation()
      latest[reading.id] = reading
    }
    let current = latest.values.filter { !$0.deleted && $0.revision > 0 }
    var manual: GalaxySSIHealthReading?
    var imports = 0
    var bluetooth: Date?
    for reading in current {
      try Task.checkCancellation()
      if reading.reportSource != nil || reading.tableSource != nil { imports += 1 }
      if archive.derivesOverview == true, let at = reading.bluetoothReceipt?.receivedAt {
        bluetooth = max(bluetooth ?? at, at)
      }
      if reading.measuredAt <= now, reading.bluetoothReceipt == nil, reading.tableSource == nil,
         reading.healthKitSource == nil, reading.reportSource == nil,
         manual.map({ ($0.measuredAt, $0.id.uuidString) < (reading.measuredAt, reading.id.uuidString) }) ?? true {
        manual = reading
      }
    }
    var local = Local(measurements: current.count, imports: imports, originals: nil,
      manual: manual.map { .init(metric: $0.metric, at: $0.measuredAt) }, hasDraft: archive.draft != nil, bluetoothAt: bluetooth)
    if let index = archive.originalIndex { apply(index, to: &local) }
    return .init(local: local, importHistory: archive.healthKitImportedAt ?? [:])
  }

  static func apply(_ index: GalaxySSIHealthOriginalStore.Index, to local: inout Local) {
    let removed = index.removals.pending.union(index.removals.metadata.map(\.id))
    local.originals = Set(index.originals.keys).union(index.unreadableLegacy).subtracting(removed).count
    local.unreadableOriginals = index.unreadableLegacy.subtracting(removed).count
  }

  struct AttentionReader: Sendable {
    let file: URL
    let context: Data
    let key: SymmetricKey?
    func read() throws -> GalaxySSIHealthSourceAttention {
      try Task.checkCancellation()
      let data: Data
      do { data = try Data(contentsOf: file) }
      catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
        return .init()
      }
      guard data.count <= 65_536, let key else { throw CocoaError(.fileReadCorruptFile) }
      let payload = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key, authenticating: context)
      try Task.checkCancellation()
      return try JSONDecoder().decode(GalaxySSIHealthSourceAttention.self, from: payload)
    }
  }

  struct Reader: Sendable {
    let records: GalaxySSIHealthDataFiles.Reader
    let attention: AttentionReader
    let legacy: GalaxySSIHealthOriginalStore.LegacyIndexReader
    let now: Date
    func read() throws -> Snapshot {
      var projection: Projection?
      do {
        var value = try records.sources(now: now)
        if value.local.originals == nil {
          let index = try legacy.read()
          value = try records.sources(now: now)
          if value.local.originals == nil { apply(index, to: &value.local) }
        }
        projection = value
      } catch { if Task.isCancelled { throw CancellationError() } }
      let coverage: GalaxySSIHealthSourceAttention?
      do { coverage = try attention.read() }
      catch { if Task.isCancelled { throw CancellationError() }; coverage = nil }
      try Task.checkCancellation()
      return .init(local: projection?.local, coverage: coverage, importHistory: projection?.importHistory)
    }
  }
}
