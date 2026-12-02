import CoreBluetooth
import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthSourcesView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  @Environment(\.openURL) private var openURL
  let records: GalaxySSIHealthRecords
  let files: () -> AnyView
  let manual: () -> Void
  @State private var snapshot: GalaxySSIHealthSources.Snapshot?
  @State private var task: Task<Void, Never>?
  @State private var token: UUID?
  @State private var owner: String?
  @State private var dataset: URL?
  @State private var visible = false
  @State private var phase = ScenePhase.inactive
  @State private var recovery: Route?
  @State private var route: Route?
  @State private var settingsAttempt: UUID?
  @State private var externalFailed = false

  private struct Route: Identifiable {
    enum Target {
      case motion, sync, appleCopies, bluetooth, files
      case healthKit(GalaxySSIHealthKitImport.Scope?)
      case recovery(GalaxySSIHealthKitImport.Scope)
    }
    let id = UUID()
    let records: GalaxySSIHealthRecords
    let target: Target
  }

  private var ready: Bool {
    visible && phase == .active && scene == .active && owner == records.owner &&
      dataset == records.isolatedFile && UIApplication.shared.isProtectedDataAvailable
  }

  private var originals: GalaxySSIHealthOriginalStore {
    .init(owner: records.owner, secrets: records.secrets, restoreRecordsFile: records.isolatedFile)
  }

  var body: some View {
    List {
      if ready {
        Text(t("sources_summary", "Availability and permissions do not establish a live connection or synchronization."))
          .font(.footnote).foregroundColor(.secondary)
        if let coverage = snapshot?.coverage, !coverage.active.isEmpty {
          Section(t("source_attention", "Data source attention")) {
            ForEach(coverage.active) { incident in
              Button { openRecovery(incident.scope) } label: {
                VStack(alignment: .leading, spacing: 4) {
                  Label(incident.scope.metric.title(language: language), systemImage: "exclamationmark.arrow.circlepath")
                  Text(t("healthkit.recovery_failed", "The last Apple Health query failed.")).foregroundColor(.secondary)
                  Text(incident.failedAt, style: .relative).font(.caption).foregroundColor(.secondary)
                }
              }
            }
          }
        }
        if snapshot != nil && snapshot?.coverage == nil {
          Text(t("healthkit.recovery_unavailable", "Source recovery information is unavailable.")).foregroundColor(.secondary)
          Button(t("sources_retry", "Retry sources"), action: reload)
            .buttonStyle(GalaxySSIHealthCommandStyle()).accessibilityIdentifier("health-sources-retry")
        }
        Section(t("device_sources", "Device sources")) {
          navigationRow(.motion) {
            Label(t("motion.title", "Movement"), systemImage: "figure.walk")
          }
          navigationRow(.sync) {
            Label(t("healthkit_sync.title", "Sync and Data Coverage"), systemImage: "arrow.triangle.2.circlepath")
          }
          navigationRow(.healthKit(nil)) {
            VStack(alignment: .leading, spacing: 4) {
              Text("Apple Health")
              Text(GalaxySSIHealthKitImport.available ? t("platform_available", "Available on this device") :
                t("healthkit.unavailable", "HealthKit is unavailable on this device or in this build.")).foregroundColor(.secondary)
            }
          }
          navigationRow(.appleCopies) {
            Label(t("metric_deletion.apple_health_title", "Local Apple Health Copies"), systemImage: "tray.full")
          }
          VStack(alignment: .leading, spacing: 4) {
            Text(t("bluetooth_devices", "Bluetooth devices"))
            Text(bluetoothAuthorization).foregroundColor(.secondary)
            Text(t("coverage_no_live_bluetooth", "No live Bluetooth session on this screen")).foregroundColor(.secondary)
            if let at = snapshot?.local?.bluetoothAt {
              Text(t("coverage_last_bluetooth", "Latest saved Bluetooth receipt") + ": " + at.formatted())
                .foregroundColor(.secondary)
            }
          }
          navigationRow(.bluetooth) {
            Label(t("bluetooth.title", "Bluetooth Blood Pressure"), systemImage: "waveform.path.ecg")
          }
          GalaxySSIHealthBluetoothHistorySection(records: records)
          Button(action: settings) { Label(t("sources_settings", "Open app settings"), systemImage: "gearshape") }
          if externalFailed { Text(t("sources_external_failed", "System settings could not be opened.")).foregroundColor(.secondary) }
        }
        Section(t("healthkit.coverage_title", "Apple Health Coverage")) {
          ForEach(GalaxySSIHealthKitImport.Scope.allCases) { scope in
            navigationRow(.healthKit(scope)) {
              GalaxySSIHealthKitCoverageRow(scope: scope, ledger: snapshot?.coverage, importHistory: snapshot?.importHistory)
            }
          }
        }
        Section(t("local_sources", "On this device")) {
          navigationRow(.files) {
            VStack(alignment: .leading, spacing: 4) {
              Label(t("sources_files", "Reports and Tables"), systemImage: "doc.on.doc")
              if let local = snapshot?.local, let originals = local.originals {
                Text(String(format: t("sources_file_counts", "%1$lld original entries · %2$lld linked measurements"),
                  Int64(originals), Int64(local.imports))).foregroundColor(.secondary)
                if local.unreadableOriginals > 0 {
                  Text(t("sources_unreadable", "Some original metadata is unreadable.")).font(.footnote).foregroundColor(.secondary)
                }
              } else { Text(localStatus).foregroundColor(.secondary) }
            }
          }
          if let local = snapshot?.local {
            HStack {
              Text(t("confirmed_count", "Confirmed measurements")); Spacer()
              Text(local.measurements.formatted()).foregroundColor(.secondary)
            }
            if let latest = local.manual {
              VStack(alignment: .leading, spacing: 4) {
                Text(t("latest_manual", "Latest manual measurement"))
                Text(latest.metric.title(language: language)).foregroundColor(.secondary)
                Text(latest.at, format: .dateTime).foregroundColor(.secondary)
              }
            } else { Text(t("sources_manual_empty", "No manual measurements yet.")).foregroundColor(.secondary) }
          } else {
            Text(localStatus).foregroundColor(.secondary)
            if snapshot != nil { Button(t("retry", "Reload records"), action: reload) }
          }
          Button(snapshot?.local?.hasDraft == true ? t("resume_draft", "Resume draft") : t("manual", "Record measurement")) {
            guard ready else { return }
            manual()
          }
        }
      }
    }
    .navigationTitle(t("sources", "Devices & Data Sources"))
    .navigationBarTitleDisplayMode(.inline)
    .galaxySSIHealthTheme()
    .galaxySSIHealthFunctionsToolbar()
    .privacySensitive()
    // The navigation anchor outlives private snapshots and transient authorization inactivity.
    .background(NavigationLink(isActive: Binding(get: { route != nil }, set: {
      if !$0 { route = nil }
    })) {
      if let route { destination(route) }
    } label: { EmptyView() }.hidden())
    .onAppear { visible = true; phase = scene; reload() }
    .onDisappear { visible = false; clear() }
    .onChange(of: scene) {
      phase = $0
      if $0 == .active { reload() }
      else { if $0 == .background { clearNavigation() }; clear() }
    }
    .onChange(of: records.owner) { _ in clearNavigation(); owner = nil; dataset = nil; clear(); reload() }
    .onChange(of: records.isolatedFile) { _ in clearNavigation(); owner = nil; dataset = nil; clear(); reload() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged), perform: changed)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.sourceAttentionChanged), perform: changed)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthOriginalStore.indexChanged), perform: changed)
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in reload() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in clearNavigation(); clear() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in clearNavigation(); clear() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in reload() }
    .sheet(item: $recovery) { target in
      NavigationView { destination(target) }.navigationViewStyle(.stack)
    }
  }

  private func navigationRow<Label: View>(_ target: Route.Target, @ViewBuilder label: () -> Label) -> some View {
    Button { open(target) } label: {
      HStack {
        label()
        Spacer()
        Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundColor(.secondary).accessibilityHidden(true)
      }
    }.buttonStyle(.plain)
  }

  private func open(_ target: Route.Target) {
    guard ready else { return }
    route = .init(records: records, target: target)
  }

  private func openRecovery(_ scope: GalaxySSIHealthKitImport.Scope) {
    guard ready else { return }
    recovery = .init(records: records, target: .recovery(scope))
  }

  @ViewBuilder private func destination(_ route: Route) -> some View {
    if route.records.owner == records.owner, route.records.isolatedFile == records.isolatedFile,
       UIApplication.shared.isProtectedDataAvailable {
      switch route.target {
      case .motion: GalaxySSIHealthMotionView(records: route.records)
      case .sync: GalaxySSIHealthKitSyncView(records: route.records)
      case .healthKit(let scope): GalaxySSIHealthKitImportView(records: route.records, focusedScope: scope)
      case .appleCopies: GalaxySSIHealthMetricDeletionView(records: route.records, filter: .appleHealth)
      case .bluetooth: GalaxySSIHealthBluetoothView(records: route.records)
      case .files: files()
      case .recovery(let scope): GalaxySSIHealthKitImportView(records: route.records, recoveryScope: scope)
      }
    }
  }

  private func clearNavigation() { route = nil; recovery = nil }

  private var localStatus: String {
    snapshot == nil ? t("sources_checking", "Checking local sources...") : t("unavailable", "Health records could not be accessed.")
  }

  private var bluetoothAuthorization: String {
    switch CBManager.authorization {
    case .allowedAlways: return t("bluetooth_allowed", "System Bluetooth permission granted")
    case .denied, .restricted: return t("bluetooth_denied", "System Bluetooth permission unavailable")
    case .notDetermined: return t("bluetooth_not_requested", "System Bluetooth permission not requested")
    @unknown default: return t("bluetooth_unknown", "System Bluetooth permission unknown")
    }
  }

  private func changed(_ notification: Notification) {
    if notification.object as? String == records.owner { reload() }
  }

  private func settings() {
    guard ready, let url = URL(string: UIApplication.openSettingsURLString) else { return }
    let attempt = UUID(), captured = records.owner, file = records.isolatedFile
    settingsAttempt = attempt
    openURL(url) { accepted in
      guard ready, settingsAttempt == attempt, captured == owner, file == dataset,
            records.owner == captured, records.isolatedFile == file else { return }
      settingsAttempt = nil
      externalFailed = !accepted
    }
  }

  private func clear() {
    token = nil; task?.cancel(); task = nil; snapshot = nil; externalFailed = false; settingsAttempt = nil
  }

  private func current(_ id: UUID, owner captured: String, dataset file: URL?) -> Bool {
    ready && !Task.isCancelled && token == id && owner == captured && dataset == file &&
      records.owner == captured && records.isolatedFile == file
  }

  private func reload() {
    guard visible, phase == .active, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    clear()
    owner = records.owner; dataset = records.isolatedFile
    let id = UUID(), captured = records.owner, file = records.isolatedFile
    token = id
    task = Task {
      guard current(id, owner: captured, dataset: file) else { return }
      do {
        let directory = try originals.dataFilesDirectory()
        let reader = GalaxySSIHealthSources.Reader(records: try records.dataFilesReader(), attention: try records.sourceAttentionReader(),
          legacy: originals.legacyDataFilesReader(directory: directory), now: Date())
        let worker = Task.detached(priority: .userInitiated) { try reader.read() }
        let value = try await withTaskCancellationHandler(operation: { try await worker.value }, onCancel: { worker.cancel() })
        guard current(id, owner: captured, dataset: file) else { return }
        snapshot = value
      } catch {
        guard current(id, owner: captured, dataset: file) else { return }
        snapshot = .init(local: nil, coverage: nil, importHistory: nil)
      }
      if token == id { task = nil }
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health." + key, fallback: fallback, language: language)
  }
}
