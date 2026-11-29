import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthKitImportView: View {
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.calendar) private var calendar
  @Environment(\.timeZone) private var timeZone
  @Environment(\.dismiss) private var dismiss
  let records: GalaxySSIHealthRecords
  var recoveryScope: GalaxySSIHealthKitImport.Scope? = nil
  var focusedScope: GalaxySSIHealthKitImport.Scope? = nil
  @State private var scopes: Set<GalaxySSIHealthKitImport.Scope> = []
  @State private var days = 14
  @State private var preview: Preview?
  @State private var task: Task<Void, Never>?
  @State private var request: GalaxySSIHealthKitImportRequest?
  @State private var pageOwner: String?
  @State private var pageDataset: URL?
  @State private var visible = false
  @State private var pagePhase = ScenePhase.inactive
  @State private var imported: Int?
  @State private var problem: String?
  @State private var sourceLedger: GalaxySSIHealthSourceAttention?
  @State private var sourceStateUnavailable = false
  @State private var importHistory: [GalaxySSIHealthKitImport.Scope: Date]?

  private struct Preview {
    let request: GalaxySSIHealthKitImportRequest
    let scopes: Set<GalaxySSIHealthKitImport.Scope>
    let interval: DateInterval
    let calendar: Calendar
    let rows: [GalaxySSIHealthReading]
  }

  private var incident: GalaxySSIHealthSourceAttention.Incident? {
    sourceLedger?.active.first { $0.scope == recoveryScope }
  }

  private var requestedScope: GalaxySSIHealthKitImport.Scope? { recoveryScope ?? focusedScope }

  var body: some View {
    Form {
      if scene == .active && pageOwner == records.owner && pageDataset == records.isolatedFile {
        NavigationLink {
          GalaxySSIHealthMetricDeletionView(records: records, filter: .appleHealth)
        } label: {
          Label(GalaxySSIHealthMetricDeletion.text("apple_health_title", "Local Apple Health Copies", language: language),
                systemImage: "tray.full")
        }
        if let focusedScope {
          Section(t("coverage_title", "Apple Health Coverage")) {
            GalaxySSIHealthKitCoverageRow(scope: focusedScope, ledger: sourceLedger, importHistory: importHistory)
          }
        }
        if GalaxySSIHealthKitImport.available {
          if let recoveryScope {
            Section(t("recovery_title", "Source recovery")) {
              Text(recoveryScope.metric.title(language: language))
              if let incident {
                Text(t("recovery_failed", "The last Apple Health query failed."))
                Text(incident.failedAt, style: .relative).foregroundColor(.secondary)
                Button(t("recovery_acknowledge", "Acknowledge")) {
                  saveSourceState { $0.acknowledge(incident) }
                }
                .disabled(task != nil)
              } else if sourceLedger != nil {
                Text(t("recovery_clear", "No unresolved read failure for this data type."))
                  .foregroundColor(.secondary)
              }
            }
          } else if focusedScope == nil {
            Section(t("scopes", "Read scopes")) {
              ForEach(GalaxySSIHealthKitImport.Scope.allCases) { scope in
                Toggle(scope.metric.title(language: language), isOn: Binding(
                  get: { scopes.contains(scope) },
                  set: { enabled in
                    var updated = scopes
                    if enabled { updated.insert(scope) } else { updated.remove(scope) }
                    saveSourceState { $0.selected = updated }
                    preview = nil
                  }
                ))
              }
            }
            .disabled(task != nil || sourceLedger == nil)
          }
          Picker(t("period", "Recent days"), selection: $days) {
            ForEach([7, 14, 30], id: \.self) { Text(String($0)).tag($0) }
          }
          .onChange(of: days) { _ in preview = nil }
          .disabled(task != nil)
          Text(t("rationale", "Selected Apple Health data is read only after you request a preview. Confirmed copies stay in the local health archive. Manage system access in Apple Health."))
            .foregroundColor(.secondary)
          Button(t("preview", "Authorize and preview"), action: prepare).disabled(task != nil || scopes.isEmpty)
          if let preview {
            Section(t("preview_title", "Import preview")) {
              if preview.rows.isEmpty { Text(t("empty", "No readable data. There may be no matching records, or access may be limited.")) }
              ForEach(GalaxySSIHealthKitImport.Scope.allCases.filter { preview.scopes.contains($0) }) { scope in
                HStack {
                  Text(scope.metric.title(language: language))
                  Spacer()
                  Text(String(preview.rows.filter { $0.metric == scope.metric }.count))
                }
              }
              Button(t("save", "Confirm local import")) { save(preview) }.disabled(task != nil || preview.rows.isEmpty)
            }
          }
          if requestedScope == nil {
            Button(t("disconnect", "Clear import selection")) {
              clear()
              saveSourceState { $0.selected.removeAll() }
            }
          }
        } else {
          Text(t("unavailable", "HealthKit is unavailable on this device or in this build."))
        }
        if task != nil {
          ProgressView()
          Button(GalaxySSILocalization.string("galaxyssi.common.cancel", fallback: "Cancel", language: language), action: clear)
        }
        if let imported { Text(String(format: t("saved", "%lld new measurements imported"), Int64(imported))) }
        if let problem { Text(problem).foregroundColor(.secondary) }
        if sourceStateUnavailable {
          Text(t("recovery_unavailable", "Source recovery information is unavailable.")).foregroundColor(.secondary)
          Button(GalaxySSILocalization.string("galaxyssi.health.sources_retry", fallback: "Retry sources", language: language)) {
            loadSourceState()
            loadImportHistory()
          }.disabled(task != nil)
        }
      }
    }
    .navigationTitle("Apple Health")
    .galaxySSIHealthTheme()
    .privacySensitive()
    .toolbar {
      if recoveryScope != nil {
        ToolbarItem(placement: .cancellationAction) {
          Button(t("recovery_close", "Close")) { dismiss() }
        }
      }
    }
    .onAppear { visible = true; pagePhase = scene; bindPage() }
    .onChange(of: records.owner) { _ in bindPage() }
    .onChange(of: records.isolatedFile) { _ in bindPage() }
    .onChange(of: recoveryScope) { _ in bindPage() }
    .onChange(of: focusedScope) { _ in bindPage() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in revokePage() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in revokePage() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
      if visible && scene == .active { bindPage() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.sourceAttentionChanged)) { note in
      if note.object as? String == records.owner { loadSourceState() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged)) { note in
      if note.object as? String == records.owner { loadImportHistory() }
    }
    .onChange(of: scene) { phase in
      pagePhase = phase
      if phase == .active { if pageOwner == nil { bindPage() } else { loadSourceState(); loadImportHistory() } }
      else { importHistory = nil }
      if phase == .background { revokePage() }
    }
    .onDisappear { visible = false; revokePage() }
  }

  private func prepare() {
    var local = calendar
    local.timeZone = timeZone
    let now = Date()
    guard let start = local.date(byAdding: .day, value: -days, to: local.startOfDay(for: now)) else { return }
    let interval = DateInterval(start: start, end: now)
    let selection = scopes
    preview = nil
    run { owned in
      let provider = GalaxySSIHealthKitImport()
      try await provider.authorize(selection)
      try await waitForForeground(owned)
      try requireCurrent(owned)
      let rows = try await provider.read(selection, interval: interval, calendar: local,
        onSourceRead: { recordRead($0, $1, request: owned) })
      try await waitForForeground(owned)
      try requireCurrent(owned)
      guard scene == .active, selection == scopes else { throw GalaxySSIHealthKitImport.Failure.changed }
      preview = Preview(request: owned, scopes: selection, interval: interval, calendar: local, rows: rows)
    }
  }

  private func save(_ expected: Preview) {
    guard expected.request.owner == records.owner, expected.request.dataset == records.isolatedFile else { clear(); return }
    run { owned in
      let fresh = try await GalaxySSIHealthKitImport().read(
        expected.scopes, interval: expected.interval, calendar: expected.calendar,
        onSourceRead: { recordRead($0, $1, request: owned) }
      )
      try await waitForForeground(owned)
      try requireCurrent(owned)
      guard scene == .active, expected.scopes == scopes,
            GalaxySSIHealthKitImport.stamp(fresh) == GalaxySSIHealthKitImport.stamp(expected.rows)
      else { preview = nil; throw GalaxySSIHealthKitImport.Failure.changed }
      imported = try records.importHealthKit(fresh)
      preview = nil
    }
  }

  private func recordRead(_ scope: GalaxySSIHealthKitImport.Scope, _ result: GalaxySSIHealthSourceAttention.ReadResult,
                          request: GalaxySSIHealthKitImportRequest) {
    guard current(request), !Task.isCancelled else { return }
    saveSourceState { $0.readFinished(scope, result: result, now: Date()) }
  }

  private func loadSourceState() {
    guard visible, pagePhase == .active, scene == .active, pageOwner == records.owner, pageDataset == records.isolatedFile,
          UIApplication.shared.isProtectedDataAvailable else { return }
    do {
      let loaded = try records.loadSourceAttention()
      sourceLedger = loaded
      scopes = requestedScope.map { Set([$0]) } ?? loaded.selected
      sourceStateUnavailable = false
    } catch {
      sourceLedger = nil
      scopes = requestedScope.map { Set([$0]) } ?? []
      sourceStateUnavailable = true
    }
  }

  private func loadImportHistory() {
    guard visible, pagePhase == .active, scene == .active, focusedScope != nil, pageOwner == records.owner,
          pageDataset == records.isolatedFile, UIApplication.shared.isProtectedDataAvailable else { return }
    importHistory = (try? records.load()).map { $0.healthKitImportedAt ?? [:] }
  }

  private func saveSourceState(_ update: (inout GalaxySSIHealthSourceAttention) -> Void) {
    guard visible, pagePhase == .active, scene == .active, pageOwner == records.owner, pageDataset == records.isolatedFile,
          UIApplication.shared.isProtectedDataAvailable else { return }
    do {
      try records.updateSourceAttention(update)
      loadSourceState()
    } catch {
      loadSourceState()
      sourceStateUnavailable = true
    }
  }

  private func run(_ action: @escaping @MainActor (GalaxySSIHealthKitImportRequest) async throws -> Void) {
    guard visible, pagePhase == .active, scene == .active, task == nil, pageOwner == records.owner, pageDataset == records.isolatedFile,
          UIApplication.shared.isProtectedDataAvailable else { return }
    let owned = GalaxySSIHealthKitImportRequest(owner: records.owner, dataset: records.isolatedFile)
    request = owned
    problem = nil
    imported = nil
    task = Task {
      do { try requireCurrent(owned); try await action(owned) }
      catch {
        if current(owned), !Task.isCancelled {
          if case GalaxySSIHealthKitImport.Failure.excessive = error {
            problem = t("excessive", "Too many records. Select fewer scopes or a shorter period.")
          } else { problem = t("failed", "The read failed or data changed. Prepare a fresh preview.") }
        }
      }
      if request == owned { task = nil; request = nil }
    }
  }

  private func clear() {
    request = nil
    task?.cancel()
    task = nil; preview = nil; imported = nil; problem = nil
  }

  private func current(_ owned: GalaxySSIHealthKitImportRequest, allowInactive: Bool = false) -> Bool {
    visible && (pagePhase == .active || (allowInactive && pagePhase == .inactive)) && UIApplication.shared.isProtectedDataAvailable &&
      owned.matches(request, owner: pageOwner ?? "", dataset: pageDataset) &&
      owned.owner == records.owner && owned.dataset == records.isolatedFile
  }

  private func requireCurrent(_ owned: GalaxySSIHealthKitImportRequest, allowInactive: Bool = false) throws {
    try Task.checkCancellation()
    guard current(owned, allowInactive: allowInactive) else { throw GalaxySSIHealthKitImport.Failure.changed }
  }

  private func waitForForeground(_ owned: GalaxySSIHealthKitImportRequest) async throws {
    for _ in 0..<80 {
      try requireCurrent(owned, allowInactive: true)
      if pagePhase == .active { return }
      try await Task.sleep(nanoseconds: 25_000_000)
    }
    throw GalaxySSIHealthKitImport.Failure.changed
  }

  private func revokePage() {
    clear(); pageOwner = nil; pageDataset = nil
    scopes = []; sourceLedger = nil; importHistory = nil; sourceStateUnavailable = false
  }

  private func bindPage() {
    revokePage()
    guard visible, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    pageOwner = records.owner; pageDataset = records.isolatedFile
    loadSourceState(); loadImportHistory()
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.healthkit." + key, fallback: fallback, language: language)
  }
}

@MainActor
struct GalaxySSIHealthKitCoverageRow: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  let scope: GalaxySSIHealthKitImport.Scope
  let ledger: GalaxySSIHealthSourceAttention?
  let importHistory: [GalaxySSIHealthKitImport.Scope: Date]?

  var body: some View {
    VStack(alignment: .leading, spacing: 4) {
      Text(scope.metric.title(language: language)).foregroundColor(.primary)
      Group {
        if let ledger {
          Text(ledger.selected.contains(scope) ? t("coverage_selected", "Selected in GalaxySSI")
                                              : t("coverage_unselected", "Not selected in GalaxySSI"))
        } else {
          Text(t("coverage_selection_unavailable", "App selection unavailable"))
        }
        Text(GalaxySSIHealthKitImport.available ? t("coverage_system_unknown", "System read access: not disclosed")
                                               : t("coverage_system_unavailable", "HealthKit unavailable"))
        if let read = ledger?.readHistory?[scope] {
          Text(resultTitle(read.result) + ": " + date(read.at))
          if let at = read.lastSamplesAt, read.result != .samples {
            Text(t("coverage_last_samples", "Last read with data") + ": " + date(at))
          }
        } else if ledger != nil {
          Text(t("coverage_no_query", "No query recorded"))
        }
        if let importHistory {
          if let at = importHistory[scope] {
            Text(t("coverage_last_import", "Last import of new records") + ": " + date(at))
          } else { Text(t("coverage_no_import", "No import of new records recorded")) }
        } else {
          Text(t("coverage_import_unavailable", "Import history unavailable"))
        }
      }
      .font(.caption)
      .foregroundColor(.secondary)
    }
  }

  private func resultTitle(_ result: GalaxySSIHealthSourceAttention.ReadResult) -> String {
    switch result {
    case .samples: return t("coverage_last_samples", "Last read with data")
    case .empty: return t("coverage_query_empty", "Last query returned no data")
    case .failed: return t("coverage_query_failed", "Last query failed")
    }
  }

  private func date(_ value: Date) -> String {
    value.formatted(date: .abbreviated, time: .shortened)
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.healthkit." + key, fallback: fallback, language: language)
  }
}
