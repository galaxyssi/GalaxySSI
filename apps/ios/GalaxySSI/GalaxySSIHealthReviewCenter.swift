import Foundation

enum GalaxySSIHealthReviewCenter {
  typealias Reminders = GalaxySSIHealthReviewReminders

  enum Filter: String, CaseIterable { case pending, handled, all }
  enum Status: Equatable {
    case pending, snoozed(Date), handled, saved, undone

    var complete: Bool {
      switch self {
      case .handled, .saved, .undone: return true
      case .pending, .snoozed: return false
      }
    }
  }

  struct Entry: Identifiable {
    enum Target {
      case review(Reminders.Job)
      case table(GalaxySSIHealthTableImport.Batch)
    }
    let target: Target
    let status: Status

    var id: String {
      switch target {
      case .review(let job): return job.key
      case .table(let batch): return "saved-table:" + batch.id.uuidString
      }
    }

    var at: Date {
      switch target {
      case .review(let job): return job.at
      case .table(let batch): return batch.at
      }
    }

    func matches(_ other: Self) -> Bool {
      guard status == other.status else { return false }
      switch (target, other.target) {
      case (.review(let a), .review(let b)): return a == b
      case (.table(let a), .table(let b)):
        return a.id == b.id && a.name == b.name && a.at == b.at && a.data == b.data &&
          a.inserted == b.inserted && a.undone == b.undone && a.linked == b.linked && a.sourceDigest == b.sourceDigest
      default: return false
      }
    }
  }

  struct Page {
    let entries: [Entry]
    let hasMore: Bool
  }

  // This read-only center is deliberately separate from notification admission and delivery tickets.
  @MainActor
  static func entries(in archive: GalaxySSIHealthRecords.Archive, filter: Filter, now: Date) -> [Entry] {
    let state = archive.reviewReminderState ?? .init()
    guard state.enabled else { return [] }
    var entries = Reminders.jobs(in: archive).map { job -> Entry in
      let status: Status
      if let entry = state.actions[job.key], entry.versions == job.versions {
        switch entry.action {
        case .handled: status = .handled
        case .snoozed(let until): status = until > now ? .snoozed(until) : .pending
        }
      } else { status = .pending }
      return Entry(target: .review(job), status: status)
    }
    entries += (archive.tableBatches ?? []).map { batch in
      Entry(target: .table(batch), status: batch.undone == nil ? .saved : .undone)
    }
    return entries.filter {
      switch filter {
      case .pending: return !$0.status.complete
      case .handled: return $0.status.complete
      case .all: return true
      }
    }.sorted { ($0.at, $0.id) > ($1.at, $1.id) }
  }

  static func page(_ entries: [Entry], after cursor: Entry?, limit: Int = Reminders.pageSize) -> Page {
    let limit = min(Reminders.pageSize, max(1, limit))
    let candidates = entries.lazy.filter { entry in
      guard let cursor else { return true }
      return (entry.at, entry.id) < (cursor.at, cursor.id)
    }.prefix(limit + 1)
    return Page(entries: Array(candidates.prefix(limit)), hasMore: candidates.count > limit)
  }
}
