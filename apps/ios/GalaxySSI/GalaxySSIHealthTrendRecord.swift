import Foundation

@MainActor
enum GalaxySSIHealthTrendRecord {
  struct Request {
    let owner: String
    let dataset: URL?
    let spec: GalaxySSIHealthTrendAnalysis.Spec
    let versions: [String]
    let point: GalaxySSIHealthTrend.Point
    let record: GalaxySSIHealthReading
  }

  struct Report: Identifiable {
    let source: GalaxySSIHealthReportReview.Source
    let excerpt: String?
    var id: GalaxySSIHealthReportReview.Source { source }
  }

  struct Entry: Identifiable {
    let reading: GalaxySSIHealthReading
    let reports: [Report]
    let tables: [GalaxySSIHealthTableImport.Source]
    var id: Int { reading.revision }
  }

  struct Snapshot {
    let pinned: Entry
    let current: Entry?
    let history: [Entry]
  }

  static func resolve(_ request: Request, in archive: GalaxySSIHealthRecords.Archive,
                      owner: String, dataset: URL?) throws -> Snapshot {
    guard owner == request.owner, dataset == request.dataset else { throw GalaxySSIHealthRecords.Failure.stale }
    guard archive.derivesOverview == true else { throw GalaxySSIHealthRecords.Failure.permission }
    let current = archive.current
    guard request.record.revision > 0, !request.record.deleted,
          archive.revisions.contains(request.record), request.point.readings.contains(request.record),
          request.spec.versions(current) == request.versions,
          let expected = request.point.value(request.spec.aggregation, component: request.spec.component),
          let fresh = request.spec.chart(current).chartData(request.spec.aggregation, component: request.spec.component)
            .first(where: { $0.id == request.point.id }),
          fresh.matches(.init(point: request.point, value: expected)),
          fresh.point.readings.contains(request.record) else { throw GalaxySSIHealthRecords.Failure.stale }
    func entry(_ reading: GalaxySSIHealthReading) -> Entry {
      var reports: [Report] = []
      var tables: [GalaxySSIHealthTableImport.Source] = []
      if let source = reading.reportSource { reports.append(.init(source: source, excerpt: nil)) }
      if let source = reading.tableSource { tables.append(source) }
      for link in archive.reportEvidence ?? [] where
        link.target.record == reading.id && link.target.revision == reading.revision {
        if !reports.contains(where: { $0.source == link.source }) {
          reports.append(.init(source: link.source, excerpt: link.excerpt))
        }
      }
      for link in archive.tableEvidence ?? [] where
        link.target.record == reading.id && link.target.revision == reading.revision {
        if !tables.contains(link.source) { tables.append(link.source) }
      }
      return Entry(reading: reading, reports: reports, tables: tables)
    }
    return Snapshot(pinned: entry(request.record), current: current.first { $0.id == request.record.id }.map(entry),
      history: archive.revisions.filter { $0.id == request.record.id }
        .sorted { $0.revision > $1.revision }.map(entry))
  }
}
