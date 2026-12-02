import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthRecordingReminderDetailView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  let records: GalaxySSIHealthRecords
  let day: String
  let record: (GalaxySSIHealthMetric) -> Void
  @State private var ledger: GalaxySSIHealthRecordingReminders.Ledger?
  @State private var owner: String?
  @State private var dataset: URL?
  @State private var phase = ScenePhase.inactive
  @State private var visible = false
  @State private var loading = false
  @State private var committing = false
  @State private var failed = false

  private var ready: Bool {
    visible && phase == .active && scene == .active && owner == records.owner &&
      dataset == records.isolatedFile && UIApplication.shared.isProtectedDataAvailable
  }

  private var canAct: Bool { ready && ledger != nil }

  var body: some View {
    List {
      if ready {
        if let ledger, let item = ledger.history.first(where: { $0.day == day }) {
          Text(item.category.metric.title(language: language))
          Text(item.scheduledAt, format: .dateTime)
          Text(item.zone).foregroundColor(.secondary)
          Text(status(item))
          if eligible(item, settings: ledger.settings) {
            Button(t("record", "Record measurement")) { startRecording(item) }
            Button(t("complete", "Mark complete")) { update(item, complete: true) }
            Button(t("snooze", "Snooze for one hour")) { update(item, complete: false) }
            Button(t("disable", "Disable daily plan"), role: .destructive) { disable(ledger.settings) }
          }
        } else {
          Text(t("empty", "No reminders")).foregroundColor(.secondary)
        }
        if failed {
          Text(t("failed", "The reminder changed or could not be saved.")).foregroundColor(.secondary)
          Button(GalaxySSILocalization.string("galaxyssi.health.retry", fallback: "Reload records", language: language), action: reload)
        }
      }
    }
    .navigationTitle(t("detail", "Recording Reminder"))
    .galaxySSIHealthTheme()
    .privacySensitive()
    .onAppear { visible = true; phase = scene; resume() }
    .onDisappear { visible = false; clear() }
    .onChange(of: scene) { phase = $0; if $0 == .active { resume() } else { clear() } }
    .onChange(of: records.owner) { _ in clear(); resume() }
    .onChange(of: records.isolatedFile) { _ in clear(); resume() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in clear() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in clear() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in resume() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in reload() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged), perform: changed)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecordingReminders.changed), perform: changed)
  }

  private func clear() {
    owner = nil; dataset = nil; ledger = nil; failed = false
  }

  private func resume() {
    guard visible, phase == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    owner = records.owner; dataset = records.isolatedFile
    reload()
  }

  private func changed(_ note: Notification) {
    if note.object as? String == records.owner, !loading, !committing { reload() }
  }

  private func reload() {
    guard ready, !loading else { return }
    loading = true
    defer { loading = false }
    do {
      let fresh = try records.loadRecordingReminders(at: Date(), calendar: .autoupdatingCurrent)
      guard ready else { ledger = nil; return }
      ledger = fresh
      failed = false
    } catch { ledger = nil; failed = true }
  }

  private func ownCommit<T>(_ action: () throws -> T) rethrows -> T {
    committing = true
    defer { committing = false }
    return try action()
  }

  private func eligible(_ item: GalaxySSIHealthRecordingReminders.Occurrence,
                        settings: GalaxySSIHealthRecordingReminders.Settings) -> Bool {
    settings.enabled && item.day == day && item.completedAt == nil && !item.disabled && !expired(item)
  }

  private func startRecording(_ item: GalaxySSIHealthRecordingReminders.Occurrence) {
    guard canAct else { return }
    do {
      let fresh = try ownCommit { try records.loadRecordingReminders(at: Date(), calendar: .autoupdatingCurrent) }
      guard canAct, fresh.history.contains(item), eligible(item, settings: fresh.settings) else { throw GalaxySSIHealthRecords.Failure.stale }
      record(item.category.metric)
    } catch { reload(); failed = true }
  }

  private func update(_ item: GalaxySSIHealthRecordingReminders.Occurrence, complete: Bool) {
    guard canAct else { return }
    do { try ownCommit { try records.updateRecordingReminder(item, complete: complete, at: Date()) }; reload() }
    catch { reload(); failed = true }
  }

  private func disable(_ expected: GalaxySSIHealthRecordingReminders.Settings) {
    guard canAct else { return }
    var disabled = expected
    disabled.enabled = false
    do { try ownCommit { try records.saveRecordingReminderSettings(disabled, at: Date()) }; reload() }
    catch { reload(); failed = true }
  }

  private func expired(_ item: GalaxySSIHealthRecordingReminders.Occurrence) -> Bool {
    item.day < GalaxySSIHealthRecordingReminders.Ledger.key(Date(), calendar: .autoupdatingCurrent)
  }

  private func status(_ item: GalaxySSIHealthRecordingReminders.Occurrence) -> String {
    if item.completedAt != nil { return t("completed", "Completed") }
    if item.disabled { return t("disabled", "Disabled") }
    if expired(item) { return t("expired", "Expired") }
    if (item.snoozedUntil ?? .distantPast) > Date() { return t("snoozed", "Snoozed") }
    return t("pending", "Pending")
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSIHealthRecordingReminderView.text(key, fallback, language: language)
  }
}
