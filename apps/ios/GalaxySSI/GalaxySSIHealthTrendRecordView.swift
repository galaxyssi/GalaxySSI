import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthTrendRecordView: View {
  @EnvironmentObject private var app: GalaxySSIStore
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.locale) private var locale
  let records: GalaxySSIHealthRecords
  let request: GalaxySSIHealthTrendRecord.Request
  @State private var snapshot: GalaxySSIHealthTrendRecord.Snapshot?
  @State private var historyLimit = 30
  @State private var sourceLimit = 30
  @State private var revoked = false
  @State private var protectedDataBlocked = false

  private var accessible: Bool {
    !revoked && !protectedDataBlocked && scene == .active && UIApplication.shared.isProtectedDataAvailable &&
      app.profile.identityFingerprint == request.owner && records.owner == request.owner &&
      records.isolatedFile == request.dataset
  }

  var body: some View {
    List {
      if accessible, let snapshot {
        Section(t("snapshot_record", "Snapshot revision")) {
          fields(snapshot.pinned.reading)
        }
        sources(snapshot.pinned)
        if let current = snapshot.current {
          DisclosureGroup(t("current_record", "Current record")) {
            fields(current.reading)
          }
        }
        Section(t("revision_history", "Revision history")) {
          ForEach(snapshot.history.prefix(historyLimit)) { entry in
            DisclosureGroup(revision(entry.reading)) {
              fields(entry.reading)
              sources(entry)
            }
          }
          if snapshot.history.count > historyLimit {
            Button(t("more", "Show more")) { historyLimit += 30 }
          }
        }
      } else {
        Text(t("revision_unavailable", "This trend revision or its access changed. Return to the trend and review it again."))
          .foregroundColor(.secondary)
      }
    }
    .navigationTitle(t("snapshot_record", "Snapshot revision"))
    .galaxySSIHealthTheme()
    .privacySensitive()
    .onAppear(perform: reload)
    .onChange(of: scene) { if $0 == .active { reload() } else { clear() } }
    .onChange(of: records.owner) { _ in revoke() }
    .onChange(of: records.isolatedFile) { _ in revoke() }
    .onChange(of: app.profile.identityFingerprint) { _ in revoke() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged)) {
      if $0.object as? String == request.owner { reload() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.trendInputsChanged)) {
      if $0.object as? String == request.owner { reload() }
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in revoke() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
      protectedDataBlocked = true; clear()
    }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
      protectedDataBlocked = false; reload()
    }
  }

  @ViewBuilder private func fields(_ reading: GalaxySSIHealthReading) -> some View {
    Text(reading.metric.title(language: language)).font(.headline)
    Text(reading.reported?.raw ?? reading.reportedNotation.flatMap { $0.isBlank ? nil : $0 } ??
      reading.value.map(number) ?? "").textSelection(.enabled)
    if !reading.unit.isEmpty { Text(reading.unit) }
    if let lower = reading.diastolic { Text(t("diastolic", "Diastolic") + ": " + number(lower)) }
    if let pulse = reading.pulse { Text(t("pulse", "Pulse") + ": " + number(pulse) + " bpm") }
    Text(date(reading.measuredAt))
    Text(request.spec.calendar.timeZone.identifier).font(.caption).foregroundColor(.secondary)
    Text(revision(reading))
    Text(GalaxySSIHealthOverviewMetricRow.origin(reading, language: language)).foregroundColor(.secondary)
    if reading.deleted { Label(t("deleted_revision", "Deleted revision"), systemImage: "trash") }
    if !reading.conditions.isBlank { Text(reading.conditions) }
    if let side = reading.measurementSide {
      Text(GalaxySSILocalization.string("galaxyssi.health.measurement_comparison.side_" + side,
        fallback: side == "left" ? "Left" : side == "right" ? "Right" : "Not specified", language: language))
    }
    if let reference = reading.referenceInterval, !reference.isBlank {
      Text(t("recorded_reference", "Recorded reference") + ": " + reference).textSelection(.enabled)
    }
    if !reading.notes.isBlank { Text(reading.notes).textSelection(.enabled) }
    if let receipt = reading.bluetoothReceipt {
      if let name = receipt.deviceName, !name.isBlank { Text(name) }
      Text(date(receipt.receivedAt))
      if let clock = receipt.packet.deviceClock { Text(clock).font(.caption) }
    }
  }

  @ViewBuilder private func sources(_ entry: GalaxySSIHealthTrendRecord.Entry) -> some View {
    ForEach(entry.reports.prefix(sourceLimit)) { report in
      NavigationLink {
        GalaxySSIHealthOriginalsView(store: originals,
          exact: .init(id: report.source.original, sha256: report.source.sha256))
      } label: {
        Label(String(format: t("report_page", "Open original · page %lld"),
          Int64(min(report.source.page, Int.max - 1) + 1)), systemImage: "doc.text.magnifyingglass")
      }
      if let excerpt = report.excerpt, !excerpt.isBlank { Text(excerpt).textSelection(.enabled) }
    }
    ForEach(Array(entry.tables.prefix(sourceLimit).enumerated()), id: \.offset) { _, source in
      NavigationLink {
        GalaxySSIHealthTableSourceView(records: records, batchID: source.batch, expectedDigest: source.sha256)
      } label: {
        Label(String(format: t("table_row", "Source table row %lld"), Int64(source.row)), systemImage: "tablecells")
      }
      VStack(alignment: .leading, spacing: 4) {
        if let sheet = source.sheet { Text(sheet) }
        Text(source.sha256).font(.caption.monospaced()).textSelection(.enabled)
        if let decision = source.dateOnlyDecision {
          Text(decision.sourceDate + " · " + decision.clock)
        }
      }
    }
    if max(entry.reports.count, entry.tables.count) > sourceLimit {
      Button(t("more_sources", "Show more sources")) { sourceLimit += 30 }
    }
  }

  private var originals: GalaxySSIHealthOriginalStore {
    .init(owner: records.owner, secrets: records.secrets, restoreRecordsFile: records.isolatedFile)
  }

  private func reload() {
    guard accessible else { clear(); return }
    do {
      let value = try GalaxySSIHealthTrendRecord.resolve(request, in: records.load(),
        owner: records.owner, dataset: records.isolatedFile)
      guard accessible else { clear(); return }
      snapshot = value
    } catch { clear() }
  }

  private func clear() { snapshot = nil; historyLimit = 30; sourceLimit = 30 }
  private func revoke() { revoked = true; clear() }
  private func number(_ value: Decimal) -> String { value.formatted(.number.locale(locale)) }
  private func date(_ value: Date) -> String {
    let formatter = DateFormatter()
    formatter.locale = locale
    formatter.calendar = request.spec.calendar
    formatter.timeZone = request.spec.calendar.timeZone
    formatter.dateStyle = .medium
    formatter.timeStyle = .short
    return formatter.string(from: value)
  }
  private func revision(_ reading: GalaxySSIHealthReading) -> String {
    String(format: t("revision", "Revision %lld"), Int64(reading.revision))
  }
  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.trend." + key, fallback: fallback, language: language)
  }
}
