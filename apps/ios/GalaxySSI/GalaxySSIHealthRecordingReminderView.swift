import SwiftUI
import UIKit
import UserNotifications

@MainActor
struct GalaxySSIHealthRecordingNotificationLifecycle: ViewModifier {
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @ObservedObject var store: GalaxySSIStore
  @State private var generation = UUID()
  @State private var visible = false
  @State private var readable = false
  @State private var reconciling = false
  @State private var rerun = false
  @State private var committing = false

  func body(content: Content) -> some View {
    content
      .onAppear { visible = true; readable = true; refresh() }
      .onDisappear { visible = false; suspend() }
      .onChange(of: scene) { if $0 == .active { readable = true; refresh() } else { suspend() } }
      .onChange(of: store.profile.identityFingerprint) { _ in
        readable = true; generation = UUID(); refresh()
      }
      .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in suspend() }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in suspend() }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
        readable = true; refresh()
      }
      .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in refresh() }
      .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged)) {
        if $0.object as? String == store.profile.identityFingerprint && !committing { refresh() }
      }
      .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecordingReminders.changed)) {
        if $0.object as? String == store.profile.identityFingerprint && !committing { refresh() }
      }
      .task(id: generation) { await schedule() }
  }

  private func refresh() {
    guard visible, readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    if reconciling { rerun = true }
    generation = UUID()
  }

  private func suspend() {
    readable = false; rerun = false; generation = UUID()
  }

  private func current(_ pass: UUID, owner: String) -> Bool {
    visible && readable && scene == .active && !Task.isCancelled && generation == pass &&
      owner == store.profile.identityFingerprint && UIApplication.shared.isProtectedDataAvailable
  }

  private func ownCommit<T>(_ action: () throws -> T) rethrows -> T {
    committing = true
    defer { committing = false }
    return try action()
  }

  private func schedule() async {
    let pass = generation
    let owner = store.profile.identityFingerprint
    guard current(pass, owner: owner) else { return }
    // Retired submissions clean up before another pass can reuse a date-scoped identifier.
    guard !reconciling else { rerun = true; return }
    reconciling = true
    defer {
      reconciling = false
      if rerun {
        rerun = false
        if visible && readable && scene == .active { generation = UUID() }
      }
    }
    let records = GalaxySSIHealthRecords(owner: owner, secrets: store.secrets)
    let center = UNUserNotificationCenter.current()
    let authorization = await center.notificationSettings().authorizationStatus
    guard current(pass, owner: owner) else { return }
    let pending = await center.pendingNotificationRequests().filter {
      $0.identifier.hasPrefix(GalaxySSIHealthRecordingReminders.prefix)
    }
    guard current(pass, owner: owner) else { return }
    let delivered = await center.deliveredNotifications().filter {
      $0.request.identifier.hasPrefix(GalaxySSIHealthRecordingReminders.prefix)
    }
    guard current(pass, owner: owner) else { return }
    let now = Date()
    let calendar = Calendar.autoupdatingCurrent
    guard let ledger = try? ownCommit({ try records.loadRecordingReminders(at: now, calendar: calendar) }),
          current(pass, owner: owner) else { return }
    let permitted = GalaxySSIHealthSyncDelivery.permitted(authorization)
    let upcoming = permitted
      ? ledger.upcoming(at: now, calendar: calendar) : []
    let desired = Set(upcoming.map { GalaxySSIHealthRecordingReminders.notificationID(owner: owner, day: $0.0) })
    center.removePendingNotificationRequests(withIdentifiers: pending.filter { !desired.contains($0.identifier) }.map(\.identifier))
    let retained = Set(ledger.keepsDelivered(at: now, calendar: calendar).map {
      GalaxySSIHealthRecordingReminders.notificationID(owner: owner, day: $0)
    })
    center.removeDeliveredNotifications(withIdentifiers: delivered.map(\.request.identifier).filter {
      !permitted || !retained.contains($0)
    })
    for (day, due) in upcoming {
      guard current(pass, owner: owner) else { return }
      let id = GalaxySSIHealthRecordingReminders.notificationID(owner: owner, day: day)
      if let previous = pending.first(where: { $0.identifier == id })?.trigger as? UNCalendarNotificationTrigger,
         let date = previous.nextTriggerDate(), abs(date.timeIntervalSince(due)) < 1 { continue }
      let content = UNMutableNotificationContent()
      content.title = GalaxySSIHealthRecordingReminderView.text("notification_title", "GalaxySSI reminder", language: language)
      content.body = GalaxySSIHealthRecordingReminderView.text("notification_body", "Open GalaxySSI to review.", language: language)
      let date = GalaxySSIHealthRecordingReminders.calendarTriggerDate(due)
      let trigger = UNCalendarNotificationTrigger(dateMatching: date, repeats: false)
      do {
        try await center.add(UNNotificationRequest(identifier: id, content: content, trigger: trigger))
        guard current(pass, owner: owner) else { throw GalaxySSIHealthRecords.Failure.stale }
        let fresh = try records.load().recordingReminders
        guard current(pass, owner: owner), fresh?.settings.version == ledger.settings.version,
              fresh?.history == ledger.history else { throw GalaxySSIHealthRecords.Failure.stale }
      } catch {
        center.removePendingNotificationRequests(withIdentifiers: [id])
        center.removeDeliveredNotifications(withIdentifiers: [id])
        return
      }
    }
  }
}

@MainActor
struct GalaxySSIHealthRecordingReminderView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  @Environment(\.openURL) private var openURL
  let records: GalaxySSIHealthRecords
  let record: (GalaxySSIHealthMetric) -> Void
  @State private var ledger = GalaxySSIHealthRecordingReminders.Ledger()
  @State private var draft = GalaxySSIHealthRecordingReminders.Settings()
  @State private var filter = Filter.pending
  @State private var limit = 30
  @State private var failed = false
  @State private var incidents: [GalaxySSIHealthKitSync.Incident] = []
  @State private var confirmingIncident = false
  @State private var incidentToAcknowledge: GalaxySSIHealthKitSync.Incident?
  @State private var syncNotifications = false
  @State private var syncAuthorization: UNAuthorizationStatus?
  @State private var pageOwner: String?
  @State private var pageDataset: URL?
  @State private var pagePhase = ScenePhase.inactive
  @State private var visible = false
  @State private var loaded = false
  @State private var loading = false
  @State private var committing = false
  @State private var authorizationTask: Task<Void, Never>?
  @State private var authorizationRequest: GalaxySSIHealthKitImportRequest?
  @State private var authorizationPrompt = false
  @State private var route: Route?

  private struct Route {
    enum Target { case recording(String), sync(GalaxySSIHealthKitImport.Scope) }
    let owner: String
    let dataset: URL?
    let target: Target
  }

  private var ready: Bool {
    visible && pagePhase == .active && scene == .active && pageOwner == records.owner &&
      pageDataset == records.isolatedFile && UIApplication.shared.isProtectedDataAvailable
  }
  private var canAct: Bool { ready && loaded }

  private enum Filter: String, CaseIterable { case pending, handled, all }

  var body: some View {
    List {
      if canAct {
        Section(t("preferences", "Recording preferences")) {
          Toggle(t("enabled", "Daily recording plan"), isOn: edit(\.enabled))
          if draft.enabled {
            Picker(t("category", "Measurement"), selection: edit(\.category)) {
              ForEach(GalaxySSIHealthRecordingReminders.Category.allCases) { item in
                Text(item.metric.title(language: language)).tag(item)
              }
            }
            DatePicker(t("time", "Daily time"), selection: timeBinding, displayedComponents: .hourAndMinute)
          }
        }
        Section(t("delivery", "Health notification delivery")) {
          Toggle(t("notifications", "System notifications"), isOn: edit(\.notifications))
          Toggle(t("model_reviews", "Agent assessment updates"), isOn: Binding(
            get: { canAct && draft.allowsModelReviews }, set: { if canAct { draft.modelReviews = $0 } }))
          if draft.notifications, let syncAuthorization, !GalaxySSIHealthReviewDelivery.permitted(syncAuthorization) {
            Button(t("notification_permission", "Allow notifications in Settings")) {
              if syncAuthorization == .notDetermined { refreshSyncAuthorization(request: true) }
              else if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
            }
          }
          hourPicker(t("quiet_start", "Quiet hours begin"), value: edit(\.quietStart))
          hourPicker(t("quiet_end", "Quiet hours end"), value: edit(\.quietEnd))
          Toggle(t("pause", "Pause for 24 hours"), isOn: Binding(
            get: { canAct && (draft.pausedUntil ?? .distantPast) > Date() },
            set: { if canAct { draft.pausedUntil = $0 ? Date().addingTimeInterval(86_400) : nil } }))
          if let until = draft.pausedUntil, until > Date() {
            incidentDate(t("paused_until", "Paused until"), at: until)
          }
        }
        Section {
          Picker(t("filter", "Filter"), selection: $filter) {
            Text(t("pending", "Pending")).tag(Filter.pending)
            Text(t("handled", "Handled")).tag(Filter.handled)
            Text(t("all", "All")).tag(Filter.all)
          }.pickerStyle(.segmented)
        }
        Section(t("history", "Recording reminders")) {
          let items = ledger.history.filter {
            let handled = $0.completedAt != nil || $0.disabled || expired($0)
            return filter == .all || (filter == .handled ? handled : !handled)
          }
          if items.isEmpty { Text(t("empty", "No reminders")).foregroundColor(.secondary) }
          ForEach(items.prefix(limit)) { item in
            Button { openRecording(item) } label: {
              HStack {
                VStack(alignment: .leading, spacing: 4) {
                  Text(item.category.metric.title(language: language))
                  Text(item.scheduledAt, style: .date).foregroundColor(.secondary)
                  Text(status(item)).foregroundColor(.secondary)
                }
                Spacer()
                Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundColor(.secondary).accessibilityHidden(true)
              }
            }.buttonStyle(.plain)
          }
          if items.count > limit { Button(t("more", "Show more")) { limit += 30 } }
        }
        connections
        if failed { Text(t("failed", "The reminder changed or could not be saved.")).foregroundColor(.secondary) }
      } else if ready {
        Text(t("failed", "The reminder changed or could not be saved.")).foregroundColor(.secondary)
        Button(GalaxySSILocalization.string("galaxyssi.health.retry", fallback: "Reload records", language: language)) {
          reload(resetDraft: true); refreshSyncAuthorization()
        }
      }
    }
    .navigationTitle(t("title", "Health Recording Reminders"))
    .galaxySSIHealthTheme()
    .privacySensitive()
    .background(NavigationLink(isActive: Binding(get: { route != nil }, set: { if !$0 { route = nil } })) {
      destination
    } label: { EmptyView() }.hidden())
    .toolbar {
      if canAct {
        ToolbarItem(placement: .confirmationAction) {
          Button(t("save", "Save preferences"), action: save).disabled(draft == ledger.settings)
        }
      }
    }
    .onAppear { visible = true; pagePhase = scene; resumePage() }
    .onDisappear { visible = false; suspendPage(clearRoute: false) }
    .onChange(of: scene) {
      pagePhase = $0
      if $0 == .active { resumePage() }
      else if authorizationPrompt && $0 == .inactive { clearSnapshots() }
      else { suspendPage(clearRoute: $0 == .background) }
    }
    .onChange(of: records.owner) { _ in suspendPage(clearRoute: true); resumePage() }
    .onChange(of: records.isolatedFile) { _ in suspendPage(clearRoute: true); resumePage() }
    .onChange(of: filter) { _ in limit = 30 }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in suspendPage(clearRoute: true) }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in suspendPage(clearRoute: true) }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in resumePage() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in reload() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged), perform: changed)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.syncIncidentsChanged), perform: changed)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecordingReminders.changed), perform: changed)
    .confirmationDialog(t("incident_confirm", "Acknowledge this sync failure?"),
                        isPresented: $confirmingIncident, titleVisibility: .visible, presenting: incidentToAcknowledge) { incident in
      Button(t("incident_acknowledge", "Acknowledge")) { acknowledge(incident) }
    }
  }

  private var connections: some View {
    Section(t("connections", "Data Connections")) {
      Toggle(t("sync_notifications", "System sync failure notifications"), isOn: Binding(
        get: { canAct && syncNotifications }, set: setSyncNotifications))
      if syncNotifications, let syncAuthorization, !GalaxySSIHealthSyncDelivery.permitted(syncAuthorization) {
        Button(t("sync_notification_permission", "Allow system notifications")) {
          if syncAuthorization == .notDetermined { refreshSyncAuthorization(request: true) }
          else if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
        }
      }
      let visible = incidents.filter { filter == .all || (filter == .handled ? $0.handled : !$0.handled) }
      if visible.isEmpty { Text(t("incidents_empty", "No sync incidents")).foregroundColor(.secondary) }
      ForEach(visible) { incident in
        Button { openSync(incident) } label: {
          HStack {
            VStack(alignment: .leading, spacing: 4) {
              Text(incident.scope.metric.title(language: language))
              Text(incidentReason(incident.status)).foregroundColor(.secondary)
              if let failedAt = incident.failedAt {
                incidentDate(t("incident_failed_at", "Last failure"), at: failedAt)
              }
              if let lastSuccess = incident.lastSuccess {
                incidentDate(t("incident_last_success", "Last successful sync before failure"), at: lastSuccess)
              }
              if let resolvedAt = incident.resolvedAt {
                incidentDate(t("incident_resolved", "Resolved"), at: resolvedAt)
              } else if let acknowledgedAt = incident.acknowledgedAt {
                incidentDate(t("incident_acknowledged", "Acknowledged"), at: acknowledgedAt)
              }
            }
            Spacer()
            Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundColor(.secondary).accessibilityHidden(true)
          }
        }.buttonStyle(.plain)
        if !incident.handled {
          Button {
            guard canAct else { return }
            incidentToAcknowledge = incident
            confirmingIncident = true
          } label: {
            Label(t("incident_acknowledge", "Acknowledge"), systemImage: "checkmark.circle")
          }
        }
      }
    }
  }

  private func incidentDate(_ title: String, at date: Date) -> some View {
    Text(title + ": " + date.formatted(date: .abbreviated, time: .shortened)).foregroundColor(.secondary)
  }

  private func incidentReason(_ status: GalaxySSIHealthKitSync.Status) -> String {
    let fallback: String
    switch status {
    case .permission: fallback = "System access required"
    case .unavailable: fallback = "Apple Health is unavailable"
    default: fallback = "Sync failed; local copies were kept"
    }
    return GalaxySSILocalization.string("galaxyssi.health.healthkit_sync." + status.rawValue,
                                        fallback: fallback, language: language)
  }

  @ViewBuilder private var destination: some View {
    if let route, route.owner == records.owner, route.dataset == records.isolatedFile {
      switch route.target {
      case .recording(let day):
        GalaxySSIHealthRecordingReminderDetailView(records: records, day: day, record: record)
      case .sync(let scope):
        GalaxySSIHealthKitSyncView(records: records, focusedScope: scope)
      }
    }
  }

  private func openRecording(_ item: GalaxySSIHealthRecordingReminders.Occurrence) {
    guard canAct else { return }
    do {
      let fresh = try ownCommit { try records.loadRecordingReminders(at: Date(), calendar: .autoupdatingCurrent) }
      guard canAct, fresh.history.contains(item) else { throw GalaxySSIHealthRecords.Failure.stale }
      route = .init(owner: records.owner, dataset: records.isolatedFile, target: .recording(item.day))
    } catch { reload(); failed = true }
  }

  private func openSync(_ incident: GalaxySSIHealthKitSync.Incident) {
    guard canAct else { return }
    do {
      let current = try records.load().syncIncident(incident.scope)
      guard canAct, current == incident else { throw GalaxySSIHealthRecords.Failure.stale }
      route = .init(owner: records.owner, dataset: records.isolatedFile, target: .sync(incident.scope))
    } catch { reload(); failed = true }
  }

  private func setSyncNotifications(_ enabled: Bool) {
    guard canAct else { return }
    do {
      try ownCommit { try records.setSyncNotificationsEnabled(enabled) }
      reload()
      if enabled { refreshSyncAuthorization(request: true) }
    } catch { reload(); failed = true }
  }

  private func cancelAuthorization() {
    authorizationRequest = nil; authorizationPrompt = false
    authorizationTask?.cancel(); authorizationTask = nil
  }

  private func refreshSyncAuthorization(request: Bool = false) {
    guard canAct, !authorizationPrompt else { return }
    cancelAuthorization()
    let owned = GalaxySSIHealthKitImportRequest(owner: records.owner, dataset: records.isolatedFile)
    authorizationRequest = owned
    authorizationTask = Task {
      defer {
        if authorizationRequest == owned { authorizationRequest = nil; authorizationTask = nil; authorizationPrompt = false }
      }
      do {
        let center = UNUserNotificationCenter.current()
        let status = await center.notificationSettings().authorizationStatus
        try requireAuthorization(owned)
        guard canAct else { throw CancellationError() }
        if request, status == .notDetermined {
          authorizationPrompt = true
          do { _ = try await center.requestAuthorization(options: [.alert]) }
          catch {
            try await waitForForeground(owned)
            try requireAuthorization(owned)
            if canAct { failed = true }
            return
          }
        }
        try requireAuthorization(owned, allowInactive: true)
        let fresh = await center.notificationSettings().authorizationStatus
        try await waitForForeground(owned)
        try requireAuthorization(owned)
        guard canAct else { throw CancellationError() }
        syncAuthorization = fresh
        if request {
          NotificationCenter.default.post(name: GalaxySSIHealthRecords.syncIncidentsChanged, object: owned.owner)
          NotificationCenter.default.post(name: GalaxySSIHealthRecordingReminders.changed, object: owned.owner)
        }
      } catch {
        if ownsAuthorization(owned), !Task.isCancelled, canAct { failed = true }
      }
    }
  }

  private func ownsAuthorization(_ owned: GalaxySSIHealthKitImportRequest, allowInactive: Bool = false) -> Bool {
    visible && (pagePhase == .active || (allowInactive && authorizationPrompt && pagePhase == .inactive)) &&
      UIApplication.shared.isProtectedDataAvailable &&
      owned.matches(authorizationRequest, owner: pageOwner ?? "", dataset: pageDataset) &&
      owned.owner == records.owner && owned.dataset == records.isolatedFile
  }

  private func requireAuthorization(_ owned: GalaxySSIHealthKitImportRequest, allowInactive: Bool = false) throws {
    try Task.checkCancellation()
    guard ownsAuthorization(owned, allowInactive: allowInactive) else { throw CancellationError() }
  }

  private func waitForForeground(_ owned: GalaxySSIHealthKitImportRequest) async throws {
    for _ in 0..<80 {
      try requireAuthorization(owned, allowInactive: true)
      if pagePhase == .active { return }
      try await Task.sleep(nanoseconds: 25_000_000)
    }
    throw CancellationError()
  }

  private func acknowledge(_ incident: GalaxySSIHealthKitSync.Incident) {
    guard canAct else { return }
    do { try ownCommit { try records.acknowledgeHealthKitIncident(incident) }; reload() }
    catch { reload(); failed = true }
    incidentToAcknowledge = nil; confirmingIncident = false
  }

  private func edit<Value>(_ key: WritableKeyPath<GalaxySSIHealthRecordingReminders.Settings, Value>) -> Binding<Value> {
    Binding(get: { canAct ? draft[keyPath: key] : GalaxySSIHealthRecordingReminders.Settings()[keyPath: key] },
      set: { if canAct { draft[keyPath: key] = $0 } })
  }

  private var timeBinding: Binding<Date> {
    Binding(get: {
      guard canAct else { return Date() }
      return Calendar.current.date(bySettingHour: draft.hour, minute: draft.minute, second: 0, of: Date()) ?? Date()
    }, set: {
      guard canAct else { return }
      let date = Calendar.current.dateComponents([.hour, .minute], from: $0)
      draft.hour = date.hour ?? 9
      draft.minute = date.minute ?? 0
    })
  }

  private func hourPicker(_ title: String, value: Binding<Int>) -> some View {
    Picker(title, selection: value) {
      ForEach(0..<24) { hour in Text(String(format: "%02d:00", hour)).tag(hour) }
    }
  }

  private func status(_ item: GalaxySSIHealthRecordingReminders.Occurrence) -> String {
    if item.completedAt != nil { return t("completed", "Completed") }
    if item.disabled { return t("disabled", "Disabled") }
    if expired(item) { return t("expired", "Expired") }
    if (item.snoozedUntil ?? .distantPast) > Date() { return t("snoozed", "Snoozed") }
    return t("pending", "Pending")
  }

  private func expired(_ item: GalaxySSIHealthRecordingReminders.Occurrence) -> Bool {
    item.day < GalaxySSIHealthRecordingReminders.Ledger.key(Date(), calendar: .autoupdatingCurrent)
  }

  private func clearSnapshots() {
    ledger = .init(); draft = .init(); incidents = []; loaded = false; failed = false; limit = 30
    confirmingIncident = false; incidentToAcknowledge = nil; syncNotifications = false; syncAuthorization = nil
  }

  private func suspendPage(clearRoute: Bool) {
    cancelAuthorization(); pageOwner = nil; pageDataset = nil; clearSnapshots()
    if clearRoute { route = nil }
  }

  private func resumePage() {
    guard visible, pagePhase == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    pageOwner = records.owner; pageDataset = records.isolatedFile
    reload(resetDraft: true)
    refreshSyncAuthorization()
  }

  private func changed(_ note: Notification) {
    if note.object as? String == records.owner, !committing, !loading { reload() }
  }

  private func ownCommit<T>(_ action: () throws -> T) rethrows -> T {
    committing = true
    defer { committing = false }
    return try action()
  }

  private func reload(resetDraft: Bool = false) {
    guard ready, !loading else { return }
    loading = true
    defer { loading = false }
    do {
      var fresh = try records.loadRecordingReminders(at: Date(), calendar: .autoupdatingCurrent)
      let archive = try records.load()
      guard ready else { clearSnapshots(); return }
      if archive.recordingReminders == nil, loaded { fresh.settings.version = ledger.settings.version }
      if resetDraft || !loaded { draft = fresh.settings }
      ledger = fresh
      incidents = archive.syncIncidents
      syncNotifications = archive.healthKitSyncDelivery?.enabled == true
      loaded = true; failed = false
    } catch { clearSnapshots(); failed = true }
  }

  private func save() {
    guard canAct, draft != ledger.settings else { return }
    do {
      try ownCommit { try records.saveRecordingReminderSettings(draft, at: Date()) }
      reload(resetDraft: true)
      if draft.notifications { refreshSyncAuthorization(request: true) }
    } catch { reload(resetDraft: true); failed = true }
  }

  private func t(_ key: String, _ fallback: String) -> String { Self.text(key, fallback, language: language) }
  static func text(_ key: String, _ fallback: String, language: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.recording_reminder." + key, fallback: fallback, language: language)
  }
}
