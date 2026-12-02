import SwiftUI
import UIKit

enum GalaxySSIHealthReviewReminders {
  static let maximumTableDrafts = 12
  static let pageSize = 30

  struct TableDraft: Codable, Identifiable {
    let id: UUID
    var version = UUID()
    let name: String
    let at: Date
    let data: Data
    let mapping: GalaxySSIHealthTableImport.Mapping
    let worksheet: GalaxySSIHealthXLSX.Selection?
    let retainOriginal: Bool
    var reportBatchID: UUID? = nil
  }

  enum Action: Codable, Equatable {
    case handled
    case snoozed(Date)

    func hides(at now: Date) -> Bool {
      switch self {
      case .handled: return true
      case .snoozed(let until): return now < until
      }
    }
  }

  struct State: Codable {
    struct Entry: Codable {
      let versions: [UUID]
      let action: Action
    }
    var enabled = false
    var actions: [String: Entry] = [:]
    var notificationPreferences: GalaxySSIHealthReviewDelivery.Preferences?
    var deliveries: [String: GalaxySSIHealthReviewDelivery.Ticket]?
  }

  struct Page {
    let jobs: [Job]
    let hasMore: Bool
  }

  struct Job: Identifiable, Equatable {
    enum Kind: String { case report, table }
    let target: UUID
    let kind: Kind
    let versions: [UUID]
    let at: Date
    var recognition: UUID? = nil
    var reportVersions: [UUID]? = nil
    var key: String { kind.rawValue + ":" + target.uuidString }
    var id: String { key }
  }

  @MainActor
  static func jobs(in archive: GalaxySSIHealthRecords.Archive) -> [Job] {
    let reports = Dictionary(grouping: archive.reportReview ?? []) { $0.source.original }
    let recognized = Dictionary(grouping: pendingRecognition(in: archive)) { $0.original.id }
    var result = Set(reports.keys).union(recognized.keys).map { id in
      let items = reports[id] ?? [], jobs = recognized[id] ?? []
      let latest = jobs.max { ($0.addedAt, $0.id.uuidString) < ($1.addedAt, $1.id.uuidString) }
      return Job(target: id, kind: .report,
        versions: (jobs.isEmpty ? items.map(\.version) : jobs.map(\.version)).sorted { $0.uuidString < $1.uuidString },
        at: (jobs.isEmpty ? items.map { $0.stagedAt ?? $0.reading.measuredAt } : jobs.map(\.addedAt)).max() ?? .distantPast,
        recognition: latest?.id, reportVersions: jobs.isEmpty ? nil : items.map(\.version))
    }
    for draft in archive.tableReviews ?? [] {
      result.append(.init(target: draft.id, kind: .table, versions: [draft.version], at: draft.at))
    }
    return result.sorted { ($0.at, $0.key) > ($1.at, $1.key) }
  }

  @MainActor
  static func pendingRecognition(in archive: GalaxySSIHealthRecords.Archive) -> [GalaxySSIHealthRecognitionJobs.Job] {
    let removed = (archive.originalIndex?.removals.pending ?? []).union(archive.originalIndex?.removals.metadata.map(\.id) ?? [])
    return (archive.recognitionJobs ?? []).filter { job in
      guard job.phase == .completed, job.original.kind.isReport, !removed.contains(job.original.id),
            job.reportImportOutcome?.releaseOriginal != true else { return false }
      // Like Android REVIEW jobs, extracted text remains reviewable until explicitly handled.
      return job.reviewPages.contains { !$0.lines.isEmpty } || job.reportVision?.rows.isEmpty == false
    }
  }

  static func visible(_ jobs: [Job], state: State, now: Date) -> [Job] {
    guard state.enabled else { return [] }
    return jobs.filter {
      guard let entry = state.actions[$0.key], entry.versions == $0.versions else { return true }
      return !entry.action.hides(at: now)
    }
  }

  static func page(_ jobs: [Job], after cursor: Job?, limit: Int = pageSize) -> Page {
    let candidates = jobs.lazy.filter { job in
      guard let cursor else { return true }
      return (job.at, job.key) < (cursor.at, cursor.key)
    }.prefix(limit + 1)
    return Page(jobs: Array(candidates.prefix(limit)), hasMore: candidates.count > limit)
  }
}

@MainActor
struct GalaxySSIHealthReviewReminderView: View {
  private typealias Center = GalaxySSIHealthReviewCenter
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  let records: GalaxySSIHealthRecords
  @State private var enabled = false
  @State private var readable = true
  @State private var entries: [Center.Entry] = []
  @State private var filter = Center.Filter.pending
  @State private var originalNames: [UUID: String] = [:]
  @State private var tableNames: [UUID: String] = [:]
  @State private var hasMore = false
  @State private var wakeAt: Date?
  @State private var failed = false
  @State private var route: Route?

  private enum Route: Identifiable {
    case recognition(UUID)
    case review(GalaxySSIHealthReviewReminders.Job, GalaxySSIHealthOriginalStore.Original?)
    case table(UUID, String)
    var id: String {
      switch self {
      case .recognition(let id): return "recognition:" + id.uuidString
      case .review(let job, _): return job.id
      case .table(let id, _): return "saved-table:" + id.uuidString
      }
    }
  }

  private var originals: GalaxySSIHealthOriginalStore {
    GalaxySSIHealthOriginalStore(owner: records.owner, secrets: records.secrets, restoreRecordsFile: records.isolatedFile)
  }

  var body: some View {
    List {
      if scene == .active && readable {
        Toggle(t("enabled", "Show report and table review reminders"), isOn: Binding(
          get: { enabled }, set: { value in
            do { try records.setReviewRemindersEnabled(value); reload() } catch { failed = true }
          }))
        if enabled {
          GalaxySSIHealthReviewNotificationSettings(records: records)
          Picker(t("filter", "Reviews"), selection: $filter) {
            Text(t("filter_pending", "Pending")).tag(Center.Filter.pending)
            Text(t("filter_handled", "Handled")).tag(Center.Filter.handled)
            Text(t("filter_all", "All")).tag(Center.Filter.all)
          }.pickerStyle(.segmented)
          if entries.isEmpty { Text(t("empty_filter", "No reviews in this view")).foregroundColor(.secondary) }
          ForEach(entries) { entry in
            VStack(alignment: .leading, spacing: 6) {
              Button { open(entry) } label: {
                Label(title(entry), systemImage: icon(entry))
              }
              Text(status(entry)).font(.caption).foregroundColor(.secondary)
              if !entry.status.complete {
                HStack {
                  Button(t("snooze_hour", "Snooze for one hour")) { update(entry, .snoozed(Date().addingTimeInterval(3_600))) }
                  Spacer()
                  Button(t("handled", "Mark handled")) { update(entry, .handled) }
                }
                .font(.subheadline)
                .buttonStyle(.borderless)
              }
            }
          }
          if hasMore { Button(t("more", "Show more reviews")) { loadPage(after: entries.last) } }
        }
        if failed { Text(t("failed", "The review changed or is unavailable.")).foregroundColor(.secondary) }
      }
    }
    .navigationTitle(t("title", "Health Review Reminders"))
    .galaxySSIHealthTheme()
    .onAppear(perform: resume)
    .onChange(of: filter) { _ in reload() }
    .onChange(of: records.owner) { _ in clear(); resume() }
    .onChange(of: records.isolatedFile) { _ in clear(); resume() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in resume() }
    .onChange(of: scene) {
      if $0 == .active { resume() }
      else { suspend() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.reviewInputsChanged)) {
      if $0.object as? String == records.owner { reload() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged)) {
      if $0.object as? String == records.owner { reload() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.trendInputsChanged)) {
      if $0.object as? String == records.owner { reload() }
    }
    .task(id: wakeAt) {
      guard let wakeAt else { return }
      do {
        let delay = min(86_400, max(0, wakeAt.timeIntervalSinceNow))
        try await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
        try Task.checkCancellation()
        reload()
      } catch {}
    }
    .sheet(item: $route, onDismiss: reload) { destination in
      NavigationView {
        Group {
          switch destination {
          case .recognition(let id):
            GalaxySSIHealthRecognitionJobsView(records: records, store: originals, initialLocalReview: id)
          case .review(let job, let original):
            if let original {
              GalaxySSIHealthReportBatchView(records: records, store: originals, original: original)
            } else {
              GalaxySSIHealthTableImportView(records: records, resumeReviewID: job.target,
                                              resumeReviewVersion: job.versions.first)
            }
          case .table(let id, let digest):
            GalaxySSIHealthTableSourceView(records: records, batchID: id, expectedDigest: digest)
          }
        }
        .toolbar { ToolbarItem(placement: .cancellationAction) {
          Button(t("close", "Close")) { route = nil }
        } }
      }
      .navigationViewStyle(.stack)
    }
  }

  private func reload() { loadPage(after: nil) }
  private func resume() { readable = true; reload() }
  private func suspend() { readable = false; clear() }

  private func clear() {
    entries = []; originalNames = [:]; tableNames = [:]; hasMore = false; wakeAt = nil; route = nil
  }

  private func loadPage(after cursor: Center.Entry?) {
    guard scene == .active, readable, UIApplication.shared.isProtectedDataAvailable else { clear(); return }
    do {
      let archive = try records.load()
      let state = archive.reviewReminderState ?? .init()
      enabled = state.enabled
      let now = Date()
      let available = GalaxySSIHealthReviewReminders.jobs(in: archive)
      let candidates = Center.entries(in: archive, filter: filter, now: now)
      let page = Center.page(candidates, after: cursor)
      let seen = Set(entries.map(\.id))
      entries = cursor == nil ? page.entries : entries + page.entries.filter { !seen.contains($0.id) }
      hasMore = page.hasMore
      wakeAt = enabled ? available.compactMap { job -> Date? in
        guard let entry = state.actions[job.key], entry.versions == job.versions,
              case .snoozed(let date) = entry.action, date > now else { return nil }
        return date
      }.min() : nil
      tableNames = Dictionary(uniqueKeysWithValues: (archive.tableReviews ?? []).map { ($0.id, $0.name) })
      originalNames = entries.contains { if case .review(let job) = $0.target { return job.kind == .report }; return false }
        ? Dictionary(uniqueKeysWithValues: try originals.list().originals.map { ($0.id, $0.name) }) : [:]
      failed = false
    } catch { clear(); failed = true }
  }

  private func open(_ entry: Center.Entry) {
    do {
      guard scene == .active, readable, UIApplication.shared.isProtectedDataAvailable else { return }
      let archive = try records.load()
      guard Center.entries(in: archive, filter: .all, now: Date()).contains(where: { $0.matches(entry) }) else {
        throw GalaxySSIHealthRecords.Failure.stale
      }
      switch entry.target {
      case .table(let batch):
        guard let source = GalaxySSIHealthTableImport.Batch.scopedOriginal(for: batch.id, in: archive.tableBatches ?? [])
        else { throw GalaxySSIHealthRecords.Failure.stale }
        route = .table(batch.id, GalaxySSIHealthTableImport.digest(source.data))
      case .review(let job):
        try openReview(job, archive: archive)
      }
    } catch { reload(); failed = true }
  }

  private func openReview(_ job: GalaxySSIHealthReviewReminders.Job, archive: GalaxySSIHealthRecords.Archive) throws {
    if let id = job.recognition {
      guard let recognition = GalaxySSIHealthReviewReminders.pendingRecognition(in: archive).first(where: {
        $0.id == id && $0.original.id == job.target && job.versions.contains($0.version)
      }), try originals.list().originals.contains(recognition.original) else { throw GalaxySSIHealthRecords.Failure.stale }
      route = .recognition(id)
      return
    }
    let original: GalaxySSIHealthOriginalStore.Original?
    if job.kind == .report {
      guard let item = GalaxySSIHealthReviewDelivery.reportOriginal(for: job, in: try originals.list().originals,
        reviews: archive.reportReview ?? [])
      else { throw GalaxySSIHealthRecords.Failure.stale }
      original = item
    } else { original = nil }
    route = .review(job, original)
  }

  private func update(_ entry: Center.Entry, _ action: GalaxySSIHealthReviewReminders.Action) {
    do {
      guard scene == .active, readable, UIApplication.shared.isProtectedDataAvailable, !entry.status.complete,
            case .review(let job) = entry.target,
            Center.entries(in: try records.load(), filter: .pending, now: Date()).contains(where: { $0.matches(entry) })
      else { throw GalaxySSIHealthRecords.Failure.stale }
      try records.updateReviewReminder(job, action: action); reload()
    }
    catch { failed = true }
  }

  private func title(_ entry: Center.Entry) -> String {
    switch entry.target {
    case .table(let batch): return batch.name
    case .review(let job):
      return job.kind == .report ? originalNames[job.target] ?? t("report", "Report review") :
        tableNames[job.target] ?? t("table", "Table review")
    }
  }

  private func icon(_ entry: Center.Entry) -> String {
    if case .review(let job) = entry.target, job.kind == .report { return "doc.text.magnifyingglass" }
    return "tablecells"
  }

  private func status(_ entry: Center.Entry) -> String {
    switch entry.status {
    case .pending: return t("filter_pending", "Pending")
    case .snoozed(let until): return String(format: t("snoozed_until", "Snoozed until %@"), until.formatted(date: .abbreviated, time: .shortened))
    case .handled: return t("status_handled", "Handled")
    case .saved: return t("status_saved", "Saved")
    case .undone: return t("status_undone", "Undone")
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.review_reminder." + key, fallback: fallback, language: language)
  }
}
