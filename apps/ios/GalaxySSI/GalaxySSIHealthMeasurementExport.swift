import SwiftUI
import UIKit
import UniformTypeIdentifiers

enum GalaxySSIHealthMeasurementExport {
  enum Format: String, CaseIterable, Identifiable, Codable, Sendable {
    case csv, json, xlsx
    var id: String { rawValue }
    var contentType: UTType {
      switch self {
      case .csv: return .commaSeparatedText
      case .json: return .json
      case .xlsx: return UTType(filenameExtension: "xlsx") ?? .spreadsheet
      }
    }
  }

  struct Receipt: Codable, Identifiable {
    enum Status: String, Codable { case prepared, verified, unverified }
    let id: UUID
    let at: Date
    let format: Format
    let rows: Int
    let includesOriginals: Bool
    var status: Status
  }

  struct Scope: Equatable {
    var interval: DateInterval
    var metrics: Set<GalaxySSIHealthMetric>
    var includeNotes: Bool

    func select(_ current: [GalaxySSIHealthReading]) -> [GalaxySSIHealthReading] {
      current.filter {
        !$0.deleted && metrics.contains($0.metric) &&
          $0.measuredAt >= interval.start && $0.measuredAt < interval.end
      }
    }
  }

  static let maximumRows = 5_000

  struct EncodingInput: Sendable {
    fileprivate let columns: [String]
    fileprivate let rows: [[String]]
  }

  static func encode(_ readings: [GalaxySSIHealthReading], as format: Format, includeNotes: Bool) throws -> Data {
    try encode(encodingInput(readings, includeNotes: includeNotes), as: format)
  }

  static func encodingInput(_ readings: [GalaxySSIHealthReading], includeNotes: Bool) throws -> EncodingInput {
    guard !readings.isEmpty, readings.count <= maximumRows else {
      throw CocoaError(.fileWriteUnknown)
    }
    let clock = ISO8601DateFormatter()
    clock.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    var columns = ["id", "revision", "metric", "measured_at", "value", "unit", "diastolic", "pulse_bpm"]
    if includeNotes { columns += ["conditions", "notes"] }
    columns += ["result_kind", "reported_notation", "reference_interval"]
    let rows: [[String]] = readings.map { reading in
      var row = [reading.id.uuidString, String(reading.revision), reading.metric.rawValue,
                 clock.string(from: reading.measuredAt), reading.value.map(decimal) ?? reading.reported?.raw ?? "", reading.unit,
                 reading.diastolic.map(decimal) ?? "", reading.pulse.map(decimal) ?? ""]
      if includeNotes { row += [reading.conditions, reading.notes] }
      row += [reading.resultKind, reading.reportedNotation ?? reading.reported?.raw ?? "", reading.referenceInterval ?? ""]
      return row
    }
    return .init(columns: columns, rows: rows)
  }

  static func encode(_ input: EncodingInput, as format: Format) throws -> Data {
    let columns = input.columns, rows = input.rows
    switch format {
    case .csv:
      let body = rows.map { $0.map(csvCell).joined(separator: ",") }.joined(separator: "\r\n")
      return Data((columns.joined(separator: ",") + "\r\n" + body + "\r\n").utf8)
    case .json:
      let objects = rows.map { Dictionary(uniqueKeysWithValues: zip(columns, $0)) }
      return try JSONSerialization.data(withJSONObject: ["format": "galaxyssi.ios.health.measurements.v1",
                                                        "measurements": objects], options: [.sortedKeys])
    case .xlsx:
      return try GalaxySSIHealthXLSXExport.encode(headers: columns, rows: rows)
    }
  }

  private static func decimal(_ value: Decimal) -> String {
    NSDecimalNumber(decimal: value).description(withLocale: Locale(identifier: "en_US_POSIX"))
  }

  private static func csvCell(_ value: String) -> String {
    let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines.union(.controlCharacters))
    let dangerous = trimmed.first.map { "=+-@".contains($0) } == true ||
      value.first == "\t" || value.first == "\r" || value.first == "\n"
    return "\"" + (dangerous ? "'" : "") + value.replacingOccurrences(of: "\"", with: "\"\"") + "\""
  }
}

@MainActor
struct GalaxySSIHealthMeasurementExportView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  @Environment(\.calendar) private var calendar
  @Environment(\.timeZone) private var timeZone
  let records: GalaxySSIHealthRecords
  @State private var metrics = Set(GalaxySSIHealthMetric.allCases)
  @State private var from = Date()
  @State private var to = Date()
  @State private var notes = false
  @State private var format = GalaxySSIHealthMeasurementExport.Format.csv
  @State private var snapshot: Snapshot?
  @State private var confirming = false
  @State private var exporting = false
  @State private var document: HealthMeasurementDocument?
  @State private var failure = false
  @State private var originals = GalaxySSIHealthLinkedExport.Choices()
  @State private var pendingExport: GalaxySSIHealthOriginalStore.ScopedExport?
  @State private var saveRequest: GalaxySSIHealthMeasurementSave.Request?
  @State private var verification: GalaxySSIHealthMeasurementSave.Verification?
  @State private var preparation: GalaxySSIHealthMeasurementSave.Preparation?
  @State private var previewRequest: GalaxySSIHealthMeasurementSave.Preparation?
  @State private var previewScope: GalaxySSIHealthMeasurementExport.Scope?
  @State private var saved = false
  @State private var manifestLimit = 30
  @State private var visible = false

  private struct Snapshot {
    var context: GalaxySSIHealthMeasurementSave.Scope
    var scope: GalaxySSIHealthMeasurementExport.Scope
    var format: GalaxySSIHealthMeasurementExport.Format
    var revisions: [String]
    var originals: GalaxySSIHealthLinkedExport.Choices
    var manifest: [GalaxySSIHealthLinkedExport.Link]
  }

  var body: some View {
    Form {
      if scene == .active && !exporting {
        Picker(t("format", "Format"), selection: $format) {
          ForEach(GalaxySSIHealthMeasurementExport.Format.allCases) { item in
            Text(item.rawValue.uppercased()).tag(item)
          }
        }
        DatePicker(t("from", "From"), selection: $from, in: ...Date(), displayedComponents: .date)
        DatePicker(t("to", "Through"), selection: $to, in: ...Date(), displayedComponents: .date)
        Section(t("metrics", "Measurements")) {
          ForEach(GalaxySSIHealthMetric.allCases) { metric in
            Toggle(metricTitle(metric), isOn: Binding(get: { metrics.contains(metric) }, set: { enabled in
              if enabled { metrics.insert(metric) } else { metrics.remove(metric) }
            }))
          }
        }
        Toggle(t("notes", "Include conditions and notes"), isOn: $notes)
        Section(t("linked_originals", "Linked originals")) {
          Toggle(t("include_camera", "Include camera originals"), isOn: $originals.camera)
          Toggle(t("include_uploaded", "Include uploaded originals and tables"), isOn: $originals.uploaded)
          Toggle(t("include_unknown", "Include older originals with unknown origin"), isOn: $originals.unknown)
        }
        Button(t("prepare", "Prepare export"), action: prepare).disabled(metrics.isEmpty || saveRequest != nil || preparation != nil || previewRequest != nil)
        if let snapshot, snapshot.originals.enabled {
          manifestSection(snapshot)
        }
        Group {
          if preparation != nil || previewRequest != nil {
            HStack {
              ProgressView(t("preparing", "Preparing export"))
              Spacer()
              Button(action: invalidatePreparation) { Image(systemName: "xmark").frame(width: 44, height: 44) }
                .accessibilityLabel(t("cancel_preparation", "Cancel export preparation"))
                .help(t("cancel_preparation", "Cancel export preparation"))
            }
          }
          if verification != nil { ProgressView(t("verify", "Verifying saved file")) }
          if saved { Text(t("verified", "Saved file verified")) }
          if failure {
            Text(t("failed", "Unable to export. Check the dates, narrow the range, or prepare again."))
              .foregroundColor(.secondary)
          }
        }
      }
    }
    .navigationTitle(t("title", "Export Measurements"))
    .galaxySSIHealthTheme()
    .onAppear { visible = true }
    .onChange(of: originals) { _ in invalidatePreparation() }
    .onChange(of: format) { _ in invalidatePreparation() }
    .onChange(of: metrics) { _ in invalidatePreparation() }
    .onChange(of: from) { _ in invalidatePreparation() }
    .onChange(of: to) { _ in invalidatePreparation() }
    .onChange(of: notes) { _ in invalidatePreparation() }
    .confirmationDialog(t("confirm", "Save an unencrypted file?"), isPresented: $confirming, titleVisibility: .visible) {
      Button(t("save", "Choose save location"), action: save)
    } message: {
      if let snapshot {
        Text(confirmationText(snapshot))
      }
    }
    .background {
      if let request = saveRequest, let document {
        MeasurementSavePresenter(request: request, document: document, exporting: $exporting, completed: finishSave)
          .id(request.token)
      }
    }
    .task(id: activeVerification) { [input = activeVerification] in
      if let input { await verifySave(input) }
    }
    .task(id: preparation) { [request = preparation] in
      if let request { await encodeSave(request) }
    }
    .task(id: previewRequest) { [request = previewRequest] in
      if let request { await preparePreview(request) }
    }
    .onChange(of: records.owner) { _ in discardPendingExport(recordFailure: false) }
    .onChange(of: records.isolatedFile) { _ in discardPendingExport(recordFailure: false) }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      discardPendingExport(recordFailure: false)
    }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
      discardPendingExport(recordFailure: false)
    }
    .onDisappear { visible = false; if !exporting { discardPendingExport() } }
    .onChange(of: scene) { phase in
      if phase != .active {
        invalidatePreparation()
        confirming = false
        saved = false
        failure = false
        if phase == .background { discardPendingExport() }
      }
    }
  }

  private func prepare() {
    guard visible, scene == .active, UIApplication.shared.isProtectedDataAvailable,
          saveRequest == nil, preparation == nil, previewRequest == nil else { return }
    snapshot = nil
    failure = false
    saved = false
    discardPendingExport()
    manifestLimit = 30
    var local = calendar
    local.timeZone = timeZone
    let start = local.startOfDay(for: from)
    let last = local.startOfDay(for: to)
    guard start <= last, let end = local.date(byAdding: .day, value: 1, to: last) else { failure = true; return }
    previewScope = GalaxySSIHealthMeasurementExport.Scope(interval: DateInterval(start: start, end: end),
                                                        metrics: metrics, includeNotes: notes)
    previewRequest = .init(scope: saveScope)
  }

  private func preparePreview(_ request: GalaxySSIHealthMeasurementSave.Preparation) async {
    guard ownsPreview(request), !Task.isCancelled, let scope = previewScope else { return }
    do {
      let archive = try records.load()
      let readings = scope.select(archive.current)
      guard !readings.isEmpty, readings.count <= GalaxySSIHealthMeasurementExport.maximumRows
      else { throw GalaxySSIHealthOriginalStore.Failure.limit }
      let revisions = stamps(readings), selectedFormat = format, choices = originals
      let sources: GalaxySSIHealthLinkedSourcePreparation.Cache?
      if choices.enabled { sources = try await readLinkedSources(readings, archive: archive, choices: choices) }
      else { sources = nil }
      try Task.checkCancellation()
      guard ownsPreview(request) else { return }
      let currentArchive = try records.load(), current = scope.select(currentArchive.current)
      guard stamps(current) == revisions else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      let manifest = choices.enabled ? try linked(current, archive: currentArchive, choices: choices, sources: sources).links : []
      snapshot = Snapshot(context: request.scope, scope: scope, format: selectedFormat, revisions: revisions, originals: choices,
                          manifest: manifest)
      previewRequest = nil
      previewScope = nil
      confirming = !choices.enabled
    } catch {
      guard ownsPreview(request), !Task.isCancelled else { return }
      invalidatePreparation()
      failure = true
    }
  }

  private func ownsPreview(_ request: GalaxySSIHealthMeasurementSave.Preparation) -> Bool {
    previewScope != nil && request.mayPublish(previewRequest, scope: saveScope,
      active: visible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable)
  }

  private func save() {
    guard visible, scene == .active, UIApplication.shared.isProtectedDataAvailable, saveRequest == nil,
          preparation == nil, previewRequest == nil, let snapshot, snapshot.context == saveScope else { return }
    preparation = .init(scope: saveScope)
  }

  private func encodeSave(_ request: GalaxySSIHealthMeasurementSave.Preparation) async {
    guard ownsPreparation(request), !Task.isCancelled, let snapshot else { return }
    do {
      let archive = try records.load()
      let live = snapshot.scope.select(archive.current)
      guard stamps(live) == snapshot.revisions else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      let sources: GalaxySSIHealthLinkedSourcePreparation.Cache?
      if snapshot.originals.enabled { sources = try await readLinkedSources(live, archive: archive, choices: snapshot.originals) }
      else { sources = nil }
      try Task.checkCancellation()
      guard ownsPreparation(request) else { return }
      let inputArchive = try records.load(), inputReadings = snapshot.scope.select(inputArchive.current)
      guard stamps(inputReadings) == snapshot.revisions else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      let input = try GalaxySSIHealthMeasurementExport.encodingInput(inputReadings, includeNotes: snapshot.scope.includeNotes)
      let bundle: GalaxySSIHealthLinkedExport.EncodingInput?
      if snapshot.originals.enabled {
        let package = try linked(inputReadings, archive: inputArchive, choices: snapshot.originals, sources: sources)
        guard package.links == snapshot.manifest else { throw GalaxySSIHealthOriginalStore.Failure.stale }
        bundle = try package.encodingInput(format: snapshot.format)
      } else { bundle = nil }
      let cancellation = Progress.discreteProgress(totalUnitCount: 1), selectedFormat = snapshot.format
      let worker = Task.detached(priority: .userInitiated) {
        try GalaxySSIHealthMeasurementSave.encode(input, format: selectedFormat, bundle: bundle, cancellation: cancellation)
      }
      let data = try await withTaskCancellationHandler(operation: { try await worker.value },
        onCancel: { cancellation.cancel(); worker.cancel() })
      try Task.checkCancellation()
      guard ownsPreparation(request) else { return }
      let plan = try originalStore.planScopedExport(bytes: data.count)
      let sealing = Task.detached(priority: .userInitiated) {
        try plan.prepare(data) {
          if cancellation.isCancelled { throw CancellationError() }
          try Task.checkCancellation()
        }
      }
      let staged = try await withTaskCancellationHandler(operation: { try await sealing.value },
        onCancel: { cancellation.cancel(); sealing.cancel() })
      defer { staged.discard() }
      try Task.checkCancellation()
      guard ownsPreparation(request) else { return }
      let currentArchive = try records.load(), current = snapshot.scope.select(currentArchive.current)
      guard stamps(current) == snapshot.revisions else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      if snapshot.originals.enabled {
        guard try linked(current, archive: currentArchive, choices: snapshot.originals, sources: sources).links == snapshot.manifest
        else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      }
      try Task.checkCancellation()
      let artifact = try originalStore.adoptScopedExport(staged)
      do {
        try Task.checkCancellation()
        guard ownsPreparation(request) else { artifact.discard(); return }
        let receipt = try records.beginMeasurementExport(format: snapshot.format, rows: live.count,
                                                        includesOriginals: snapshot.originals.enabled)
        saveRequest = .init(scope: saveScope, receipt: receipt, format: snapshot.format.rawValue, rows: live.count,
          includesOriginals: snapshot.originals.enabled, bytes: artifact.bytes, sha256: artifact.sha256)
      } catch {
        artifact.discard()
        throw error
      }
      pendingExport = artifact
      document = HealthMeasurementDocument(artifact: artifact, type: snapshot.originals.enabled ? .zip : snapshot.format.contentType)
      invalidatePreparation()
      exporting = true
    } catch {
      guard ownsPreparation(request), !Task.isCancelled else { return }
      invalidatePreparation()
      failure = true
    }
  }

  private func ownsPreparation(_ request: GalaxySSIHealthMeasurementSave.Preparation) -> Bool {
    snapshot?.context == request.scope && request.mayPublish(preparation, scope: saveScope,
      active: visible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable)
  }

  private func invalidatePreparation() {
    preparation = nil
    previewRequest = nil
    previewScope = nil
    snapshot = nil
    confirming = false
  }

  private func stamps(_ readings: [GalaxySSIHealthReading]) -> [String] {
    readings.map { "\($0.id.uuidString):\($0.revision)" }
  }

  private func linked(_ readings: [GalaxySSIHealthReading], archive: GalaxySSIHealthRecords.Archive,
                      choices: GalaxySSIHealthLinkedExport.Choices,
                      sources: GalaxySSIHealthLinkedSourcePreparation.Cache? = nil) throws -> GalaxySSIHealthLinkedExport.Package {
    try GalaxySSIHealthLinkedExport.prepare(readings, batches: archive.tableBatches ?? [], store: originalStore,
      choices: choices, reportEvidence: archive.reportEvidence ?? [], tableEvidence: archive.tableEvidence ?? [], sources: sources)
  }

  private func readLinkedSources(_ readings: [GalaxySSIHealthReading], archive: GalaxySSIHealthRecords.Archive,
                                 choices: GalaxySSIHealthLinkedExport.Choices) async throws -> GalaxySSIHealthLinkedSourcePreparation.Cache {
    let plan = try GalaxySSIHealthLinkedExport.sourceReadPlan(readings, batches: archive.tableBatches ?? [], store: originalStore,
      choices: choices, reportEvidence: archive.reportEvidence ?? [], tableEvidence: archive.tableEvidence ?? [])
    let cancellation = Progress.discreteProgress(totalUnitCount: 1)
    let worker = Task.detached(priority: .userInitiated) { try plan.prepare(cancellation: cancellation) }
    let sources = try await withTaskCancellationHandler(operation: { try await worker.value },
      onCancel: { cancellation.cancel(); worker.cancel() })
    try Task.checkCancellation()
    return sources
  }

  private var originalStore: GalaxySSIHealthOriginalStore {
    .init(owner: records.owner, secrets: records.secrets, restoreRecordsFile: records.isolatedFile)
  }

  private var saveScope: GalaxySSIHealthMeasurementSave.Scope {
    .init(owner: records.owner, dataset: records.isolatedFile)
  }

  private var activeVerification: GalaxySSIHealthMeasurementSave.Verification? {
    guard visible, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return nil }
    return verification
  }

  private func finishSave(_ request: GalaxySSIHealthMeasurementSave.Request, result: Result<URL, Error>) {
    guard request.matches(saveRequest, scope: saveScope), scene != .background,
          UIApplication.shared.isProtectedDataAvailable, verification == nil else { return }
    document = nil
    exporting = false
    pendingExport?.discard()
    pendingExport = nil
    if case .success(let url) = result {
      verification = .init(request: request, destination: url)
    } else {
      if visible, scene == .active {
        _ = try? GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: false)
      }
      saveRequest = nil
      saved = false
      failure = true
    }
  }

  private func verifySave(_ input: GalaxySSIHealthMeasurementSave.Verification) async {
    guard ownsVerification(input), !Task.isCancelled else { return }
    do {
      let cancellation = Progress.discreteProgress(totalUnitCount: 1)
      let worker = Task.detached(priority: .utility) { try GalaxySSIHealthMeasurementSave.verify(input, cancellation: cancellation) }
      let match = try await withTaskCancellationHandler(operation: { try await worker.value }, onCancel: { cancellation.cancel(); worker.cancel() })
      try Task.checkCancellation()
      guard ownsVerification(input) else { return }
      let recorded = try GalaxySSIHealthMeasurementSave.finish(input.request, records: records, verified: match)
      verification = nil
      saveRequest = nil
      saved = match && recorded
      failure = !saved
    } catch {
      guard ownsVerification(input), !Task.isCancelled else { return }
      _ = try? GalaxySSIHealthMeasurementSave.finish(input.request, records: records, verified: false)
      verification = nil
      saveRequest = nil
      saved = false
      failure = true
    }
  }

  private func ownsVerification(_ input: GalaxySSIHealthMeasurementSave.Verification) -> Bool {
    verification == input && input.request.mayPublish(saveRequest, scope: saveScope,
      active: visible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable)
  }

  private func discardPendingExport(recordFailure: Bool = true) {
    if recordFailure, let request = saveRequest, request.matches(saveRequest, scope: saveScope),
       UIApplication.shared.isProtectedDataAvailable {
      _ = try? GalaxySSIHealthMeasurementSave.finish(request, records: records, verified: false)
    }
    saveRequest = nil
    verification = nil
    pendingExport?.discard()
    pendingExport = nil
    document = nil
    exporting = false
    invalidatePreparation()
    saved = false
    failure = false
  }

  private func confirmationText(_ snapshot: Snapshot) -> String {
    let count = String(format: t("count", "%lld confirmed measurements"), Int64(snapshot.revisions.count))
    guard snapshot.originals.enabled else { return count }
    let counts = Dictionary(grouping: snapshot.manifest, by: \.status).mapValues(\.count)
    return count + "\n" + String(format: t("linked_counts",
      "%lld included links, %lld unselected, %lld missing, %lld unreadable, %lld mismatched"),
      Int64(counts[.included] ?? 0), Int64(counts[.unselected] ?? 0), Int64(counts[.missing] ?? 0),
      Int64(counts[.unreadable] ?? 0), Int64(counts[.mismatched] ?? 0))
  }

  private func manifestSection(_ snapshot: Snapshot) -> some View {
    Section(t("manifest", "Source manifest")) {
      Text(confirmationText(snapshot))
      ForEach(Array(snapshot.manifest.prefix(manifestLimit).enumerated()), id: \.offset) { _, link in
        VStack(alignment: .leading, spacing: 4) {
          Text(link.path ?? String(link.original.uuidString.prefix(8)))
          Text(statusTitle(link.status)).foregroundColor(.secondary)
        }
      }
      if snapshot.manifest.count > manifestLimit {
        Button(t("manifest_more", "Show more source links")) { manifestLimit += 30 }
      }
      Button(t("save", "Choose save location")) { confirming = true }.disabled(saveRequest != nil || preparation != nil || previewRequest != nil)
    }
  }

  private func statusTitle(_ status: GalaxySSIHealthLinkedExport.Status) -> String {
    switch status {
    case .included: return t("link_included", "Included")
    case .unselected: return t("link_unselected", "Unselected")
    case .missing: return t("link_missing", "Missing")
    case .unreadable: return t("link_unreadable", "Unreadable")
    case .mismatched: return t("link_mismatched", "Mismatched")
    }
  }

  private func metricTitle(_ metric: GalaxySSIHealthMetric) -> String {
    metric.title(language: language)
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.export." + key, fallback: fallback, language: language)
  }
}

private struct MeasurementSavePresenter: View {
  let request: GalaxySSIHealthMeasurementSave.Request
  let document: HealthMeasurementDocument
  @Binding var exporting: Bool
  let completed: (GalaxySSIHealthMeasurementSave.Request, Result<URL, Error>) -> Void

  var body: some View {
    Color.clear.frame(width: 0, height: 0)
      .fileExporter(isPresented: $exporting, document: document, contentType: document.type,
                    defaultFilename: "GalaxySSI-Health-Measurements") { completed(request, $0) }
  }
}

private struct HealthMeasurementDocument: FileDocument {
  static var readableContentTypes: [UTType] { GalaxySSIHealthMeasurementExport.Format.allCases.map(\.contentType) + [.zip] }
  private enum Content {
    case bytes(Data)
    case encrypted(GalaxySSIHealthOriginalStore.ScopedExport)
  }
  private let content: Content
  let type: UTType

  init(artifact: GalaxySSIHealthOriginalStore.ScopedExport, type: UTType) {
    self.content = .encrypted(artifact)
    self.type = type
  }
  init(configuration: ReadConfiguration) throws {
    guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
    self.content = .bytes(data)
    self.type = configuration.contentType
  }
  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
    switch content {
    case .bytes(let data): return FileWrapper(regularFileWithContents: data)
    case .encrypted(let artifact): return FileWrapper(regularFileWithContents: try artifact.read())
    }
  }
}
