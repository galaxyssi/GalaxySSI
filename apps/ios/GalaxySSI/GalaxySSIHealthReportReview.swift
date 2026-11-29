import CryptoKit
import SwiftUI
import UniformTypeIdentifiers
import UIKit

enum GalaxySSIHealthReportReview {
  struct Source: Codable, Hashable {
    enum Recognition: String, Codable { case model }
    var original: UUID
    let sha256: String
    let page: Int
    let region: Int
    let fromOCR: Bool
    var evidenceKey: String?
    var captureSource: GalaxySSIHealthPhotoDraft.Source?
    var recognition: Recognition?

    var regionIdentity: String { evidenceKey ?? "legacy:\(region)" }

    static func == (lhs: Self, rhs: Self) -> Bool {
      guard lhs.original == rhs.original, lhs.sha256 == rhs.sha256, lhs.page == rhs.page,
            lhs.fromOCR == rhs.fromOCR else { return false }
      if lhs.evidenceKey != nil || rhs.evidenceKey != nil { return lhs.evidenceKey == rhs.evidenceKey }
      return lhs.region == rhs.region
    }

    func hash(into hasher: inout Hasher) {
      hasher.combine(original)
      hasher.combine(sha256)
      hasher.combine(page)
      hasher.combine(fromOCR)
      hasher.combine(regionIdentity)
    }
  }

  struct Item: Codable, Identifiable, Equatable {
    var id: UUID { version }
    let version: UUID
    let source: Source
    let excerpt: String
    let reading: GalaxySSIHealthReading
    var stagedAt: Date?

    var requiresUnitReview: Bool { reading.metric.form == .laboratory && reading.unitOverride == "" }

    var validDraftValue: Bool {
      guard requiresUnitReview else { return reading.isValid }
      var draft = reading
      draft.unitOverride = draft.metric.unit
      return draft.isValid
    }
  }

  struct Target: Codable, Hashable {
    let record: UUID
    let revision: Int
  }

  struct Evidence: Codable, Equatable {
    let target: Target
    let source: Source
    let excerpt: String
  }

  static func exactTarget(for item: Item, current: [GalaxySSIHealthReading]) -> Target? {
    guard !item.requiresUnitReview, item.reading.isValid else { return nil }
    let matches = current.filter { !$0.deleted && $0.revision > 0 &&
      $0.measuredAt == item.reading.measuredAt && $0.sameMeasurement(as: item.reading) }
    guard matches.count == 1, let match = matches.first else { return nil }
    return Target(record: match.id, revision: match.revision)
  }

  struct Linked: Equatable, Identifiable {
    let reading: GalaxySSIHealthReading
    let source: Source
    let secondary: Bool
    var id: String { "\(reading.id):\(reading.revision):\(source.page):\(source.regionIdentity):\(source.fromOCR):\(secondary)" }
  }

  static func linked(original: GalaxySSIHealthOriginalStore.Original, revisions: [GalaxySSIHealthReading],
                     current: [GalaxySSIHealthReading], evidence: [Evidence]) -> [Linked] {
    let live = Set(current.map(\.id))
    func belongs(_ source: Source) -> Bool {
      source.original == original.id && source.sha256 == original.sha256
    }
    var seen = Set<UUID>()
    let primary = revisions.compactMap { reading -> Linked? in
      guard live.contains(reading.id), !reading.deleted, let source = reading.reportSource, belongs(source),
            seen.insert(reading.id).inserted else { return nil }
      return .init(reading: reading, source: source, secondary: false)
    }
    let scoped = evidence.filter { belongs($0.source) && live.contains($0.target.record) }
    let targets = Set(scoped.map(\.target))
    var byRevision: [Target: GalaxySSIHealthReading] = [:]
    for reading in revisions where !reading.deleted {
      let target = Target(record: reading.id, revision: reading.revision)
      if targets.contains(target) { byRevision[target] = reading }
    }
    let secondary = scoped.compactMap { link -> Linked? in
      guard let reading = byRevision[link.target] else { return nil }
      return .init(reading: reading, source: link.source, secondary: true)
    }
    return (primary + secondary).sorted { ($0.source.page, $0.source.region, $0.id) < ($1.source.page, $1.source.region, $1.id) }
  }

  static func export(_ linked: [Linked], pdf: Data) throws -> Data {
    try buildExport(linked, originalBytes: pdf, path: "original.pdf")
  }

  static func export(_ linked: [Linked], original: GalaxySSIHealthOriginalStore.Original, bytes: Data) throws -> Data {
    let ext = original.fileExtension
    guard let type = UTType(filenameExtension: ext),
          (original.kind == .pdf && type.conforms(to: .pdf)) || (original.kind == .image && type.conforms(to: .image)),
          !ext.isEmpty, ext.utf8.count <= 16, ext.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) }),
          bytes.count == original.bytes,
          SHA256.hash(data: bytes).map({ String(format: "%02x", $0) }).joined() == original.sha256,
          !linked.isEmpty, linked.allSatisfy({
            $0.source.original == original.id && $0.source.sha256 == original.sha256 &&
              (original.kind != .image || $0.source.page == 0)
          }) else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
    return try buildExport(linked, originalBytes: bytes, path: "original." + ext)
  }

  private static func buildExport(_ linked: [Linked], originalBytes: Data, path: String) throws -> Data {
    struct Entry: Encodable { let target: Target; let source: Source; let secondary: Bool }
    struct Manifest: Encodable { let version = 1; let links: [Entry] }
    var seen = Set<String>()
    let readings = linked.map(\.reading).filter { seen.insert("\($0.id):\($0.revision)").inserted }
    guard !readings.isEmpty else { throw GalaxySSIHealthRecords.Failure.invalid }
    let csv = try GalaxySSIHealthMeasurementExport.encode(readings, as: .csv, includeNotes: false)
    let links = linked.map { Entry(target: .init(record: $0.reading.id, revision: $0.reading.revision),
                                  source: $0.source, secondary: $0.secondary) }
    return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: [
      .init(path: "measurements.csv", data: csv), .init(path: path, data: originalBytes),
      .init(path: "manifest.json", data: try JSONEncoder().encode(Manifest(links: links)))
    ])
  }

  static func text(_ key: String, _ fallback: String, language: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.report_review." + key, fallback: fallback, language: language)
  }
}

@MainActor
struct GalaxySSIHealthReportEvidenceView: View {
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  let records: GalaxySSIHealthRecords
  let store: GalaxySSIHealthOriginalStore
  let original: GalaxySSIHealthOriginalStore.Original
  @State private var rows: [GalaxySSIHealthReportReview.Linked] = []
  @State private var limit = 30
  @State private var confirming = false
  @State private var exporting = false
  @State private var failed = false
  @State private var document: ArchiveDocument?

  var body: some View {
    List {
      if scene == .active {
        ForEach(rows.prefix(limit)) { item in
          VStack(alignment: .leading, spacing: 4) {
            Text(item.reading.metric.title(language: language))
            Text(item.reading.measuredAt, format: .dateTime).foregroundColor(.secondary)
            Text(String(format: t("source_revision", "Page %lld · revision %lld"),
                        Int64(min(item.source.page, Int.max - 1) + 1), Int64(item.reading.revision)))
            Text(item.secondary ? t("secondary", "Additional source") : t("primary", "Primary source"))
              .foregroundColor(.secondary)
          }
        }
        if rows.count > limit { Button(t("more_links", "Show more links")) { limit += 30 } }
        if !rows.isEmpty { Button(t("export_links", "Export linked measurements and original")) { confirming = true } }
        else if !failed { Text(t("no_links", "No linked measurements")) }
        if failed { Text(t("batch_error", "Nothing was saved. Check for duplicate or changed measurements.")) }
      }
    }
    .navigationTitle(t("evidence", "Linked report evidence"))
    .galaxySSIHealthTheme()
    .onAppear(perform: reload)
    .onChange(of: scene) {
      if $0 == .active { reload() } else { rows = []; confirming = false; if !exporting { document = nil } }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.trendInputsChanged)) {
      if $0.object as? String == records.owner { confirming = false; reload() }
    }
    .confirmationDialog(t("plain_export", "Save an unencrypted ZIP?"), isPresented: $confirming, titleVisibility: .visible) {
      Button(t("export_links", "Export linked measurements and original"), action: export)
    }
    .fileExporter(isPresented: $exporting, document: document, contentType: .zip,
                  defaultFilename: "GalaxySSI-Health-Report.zip") { result in
      document = nil
      if case .failure = result { failed = true }
    }
    .onChange(of: exporting) { if !$0 { document = nil } }
  }

  private func linked() throws -> [GalaxySSIHealthReportReview.Linked] {
    let archive = try records.load()
    return GalaxySSIHealthReportReview.linked(original: original, revisions: archive.revisions,
      current: archive.current, evidence: archive.reportEvidence ?? [])
  }

  private func reload() {
    guard scene == .active else { return }
    do { rows = try linked(); failed = false }
    catch { rows = []; failed = true }
  }

  private func export() {
    guard scene == .active else { return }
    do {
      let fresh = try linked()
      guard !fresh.isEmpty, fresh == rows else { throw GalaxySSIHealthRecords.Failure.stale }
      document = ArchiveDocument(data: try GalaxySSIHealthReportReview.export(fresh, original: original, bytes: store.read(original)))
      exporting = true
    } catch { reload(); failed = true }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSIHealthReportReview.text(key, fallback, language: language)
  }

  private struct ArchiveDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.zip] }
    let data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
      guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
      self.data = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
  }
}

@MainActor
struct GalaxySSIHealthReportItemEditor: View {
  @Environment(\.dismiss) private var dismiss
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  @Environment(\.locale) private var locale
  let records: GalaxySSIHealthRecords
  let source: GalaxySSIHealthReportReview.Source
  let excerpt: String
  let sourceContext: GalaxySSIHealthOCRSourceContext
  var modelPrefill: GalaxySSIHealthReportVision.Row? = nil
  var localPrefill: GalaxySSIHealthReportVision.Row? = nil
  var localJob: GalaxySSIHealthRecognitionJobs.Job? = nil
  var modelFasting: String? = nil
  var modelSourceIsAvailable: (() -> Bool)? = nil
  @State private var existing: GalaxySSIHealthReportReview.Item?
  @State private var metric: GalaxySSIHealthMetric?
  @State private var unit = ""
  @State private var value = ""
  @State private var lower = ""
  @State private var pulse = ""
  @State private var reference = ""
  @State private var date = Date()
  @State private var dateChosen = false
  @State private var dateConfirmed = false
  @State private var ownership = false
  @State private var editorReadable = true
  @State private var editorOwner: String?
  @State private var editorDataset: URL?
  @State private var partialVersion: UUID?
  @State private var lastFields: GalaxySSIHealthOCRBatch.Fields?
  @State private var failed = false

  var body: some View {
    Form {
      if scene == .active && editorReadable {
        Text(excerpt)
        if source.recognition == .model {
          Text(GalaxySSIHealthReportVision.text("unverified", "Model transcription is unverified. Check every field against the original.", language))
            .foregroundColor(.secondary)
        }
        GalaxySSIHealthOCRSourceContextRows(context: sourceContext, apply: applySourceTime)
        Picker(t("metric", "Measurement"), selection: Binding(get: { metric }, set: { selected in
          guard metric != selected else { return }
          metric = selected
          unit = ""; value = ""; lower = ""; pulse = ""; reference = ""
        })) {
          Text(t("choose", "Choose")).tag(nil as GalaxySSIHealthMetric?)
          ForEach(GalaxySSIHealthMetric.allCases.filter { !$0.units.isEmpty }) { item in
            Text(item.title(language: language)).tag(Optional(item))
          }
        }
        if let metric {
          if metric.form != .qualitative {
            Picker(t("unit", "Unit"), selection: $unit) {
              Text(t("choose", "Choose")).tag("")
              ForEach(metric.units, id: \.self) { Text($0).tag($0) }
            }
          }
          TextField(t("value", "Verified value"), text: $value)
            .keyboardType(metric.laboratory ? .default : .numbersAndPunctuation)
          if metric.laboratory {
            TextField(t("reference", "Reference interval (optional)"), text: $reference)
            if metric.form == .laboratory && unit.isEmpty {
              Text(t("unit_required", "Choose a verified unit before confirming this measurement."))
                .foregroundColor(.secondary)
            }
          }
          if metric == .bloodPressure {
            TextField(t("diastolic", "Verified diastolic value"), text: $lower).keyboardType(.decimalPad)
            TextField(t("pulse", "Verified pulse (optional)"), text: $pulse).keyboardType(.decimalPad)
          }
        }
        DatePicker(t("time", "Measurement time"), selection: Binding(get: { date }, set: {
          date = $0; dateChosen = true; dateConfirmed = false
        }), in: ...Date().addingTimeInterval(localPrefill == nil ? 0 : 60))
        if localPrefill != nil && dateChosen && date.timeIntervalSince1970 <= 0 {
          Text(t("invalid_time", "Measurement time must be after 1970-01-01.")).foregroundColor(.secondary)
        }
        if localPrefill != nil && !dateChosen {
          Button { date = Date(); dateChosen = true; dateConfirmed = false } label: {
            Label(t("use_current_time", "Use current measurement time"), systemImage: "clock")
          }
        }
        Toggle(t("time_confirm", "I verified the measurement time"), isOn: $dateConfirmed)
          .disabled(localPrefill != nil && !dateChosen)
        Toggle(t("owner", "This measurement belongs to me"), isOn: $ownership)
        Button(t("stage", "Save reviewed item to draft"), action: stage)
          .disabled(!dateConfirmed || !ownership || metric == nil || value.isEmpty ||
                    (localPrefill != nil && (!dateChosen || date.timeIntervalSince1970 <= 0)) ||
                    (metric?.laboratory != true && unit.isEmpty))
        if failed { Text(t("error", "Could not save. Check values or reopen the review.")).foregroundColor(.secondary) }
      }
    }
    .navigationTitle(t("item", "Review measurement"))
    .galaxySSIHealthTheme()
    .privacySensitive()
    .onAppear(perform: load)
    .onChange(of: partialFields) { _ in savePartial() }
    .onDisappear { savePartial() }
    .onChange(of: scene) { if $0 != .active { revoke() } }
    .onChange(of: records.owner) { _ in revoke() }
    .onChange(of: records.isolatedFile) { _ in revoke() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in revoke() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in revoke() }
  }

  private func applySourceTime(_ sample: GalaxySSIHealthOCRSourceContext.Sample) {
    guard editorReadable, editorOwner == records.owner, editorDataset == records.isolatedFile,
          scene == .active, sample.date <= Date() else { return }
    date = sample.date
    dateChosen = true
    dateConfirmed = false
  }

  private func load() {
    do {
      guard editorReadable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
      editorOwner = records.owner; editorDataset = records.isolatedFile
      let archive = try records.load()
      existing = archive.reportReview?.first { $0.source == source }
      if let localJob {
        guard archive.recognitionJobs?.contains(localJob) == true else { throw GalaxySSIHealthRecords.Failure.stale }
        if let draft = archive.ocrPartialDrafts?.first(where: {
          $0.source == source && $0.job == localJob.id && $0.jobVersion == localJob.version
        }) {
          partialVersion = draft.version
          let fields = draft.fields
          metric = fields.metric; unit = fields.unit; value = fields.value; lower = fields.lower
          pulse = fields.pulse; reference = fields.reference
          date = fields.date ?? Date(); dateChosen = fields.date != nil
          dateConfirmed = false; ownership = false
          lastFields = partialFields
          return
        }
      }
      if let reading = existing?.reading {
        metric = reading.metric
        unit = reading.unit
        value = reading.reported?.raw ?? reading.reportedNotation ??
          reading.value?.formatted(.number.locale(locale).grouping(.never)) ?? ""
        lower = reading.diastolic?.formatted(.number.locale(locale).grouping(.never)) ?? ""
        pulse = reading.pulse?.formatted(.number.locale(locale).grouping(.never)) ?? ""
        reference = reading.referenceInterval ?? ""
        date = reading.measuredAt
        dateChosen = true
      } else if let row = modelPrefill {
        metric = row.metric; unit = row.unit; value = row.values["value"] ?? ""
        lower = row.values["diastolic"] ?? ""; reference = row.reference
        if let sample = sourceContext.sample, sample.date <= Date() { date = sample.date }
        dateConfirmed = false; ownership = false
      } else if let row = localPrefill {
        metric = row.metric; unit = row.unit; value = row.values["value"] ?? ""
        lower = row.values["diastolic"] ?? ""; pulse = row.values["pulse"] ?? ""; reference = row.reference
        dateChosen = false; dateConfirmed = false; ownership = false
      } else if let row = GalaxySSIHealthOCRLabRow.parse(excerpt) {
        metric = row.metric
        unit = row.unit ?? ""
        value = row.notation
        reference = row.reference ?? ""
      }
      lastFields = partialFields
    } catch { failed = true; editorReadable = false }
  }

  private var partialFields: GalaxySSIHealthOCRBatch.Fields {
    .init(metric: metric, unit: unit, value: value, lower: lower, pulse: pulse, reference: reference,
      date: dateChosen ? date : nil, dateConfirmed: dateConfirmed, ownership: ownership)
  }

  private func savePartial() {
    guard let localJob, editorReadable, let lastFields, lastFields != partialFields,
          editorOwner == records.owner, editorDataset == records.isolatedFile,
          UIApplication.shared.isProtectedDataAvailable else { return }
    do {
      partialVersion = try records.saveOCRPartialDraft(job: localJob, source: source, fields: partialFields,
        replacing: partialVersion, reviewed: existing?.version)
      existing = nil
      self.lastFields = partialFields
    } catch { failed = true }
  }

  private func stage() {
    savePartial()
    guard localJob == nil || lastFields == partialFields else { failed = true; return }
    guard editorReadable, editorOwner == records.owner, editorDataset == records.isolatedFile,
          UIApplication.shared.isProtectedDataAvailable,
          localPrefill == nil || (dateChosen && date.timeIntervalSince1970 > 0) else { return }
    guard source.recognition != .model || modelSourceIsAvailable?() == true else { failed = true; return }
    guard scene == .active, dateConfirmed, ownership, let metric, date <= Date().addingTimeInterval(localPrefill == nil ? 0 : 60),
          metric.units.contains(unit) || (metric.form == .laboratory && unit.isEmpty) else { failed = true; return }
    let raw = value.trimmingCharacters(in: .whitespacesAndNewlines)
    let typed = metric.laboratory ? GalaxySSIHealthReportedResult.parse(raw, metric: metric) : nil
    if let typed, (typed.kind == .qualitative) != (metric.form == .qualitative) { failed = true; return }
    let parsed = typed == nil ? (metric.laboratory ? GalaxySSIHealthReportedResult.number(raw) : decimal(raw)) : nil
    guard typed != nil || parsed != nil else { failed = true; return }
    let interval = reference.trimmingCharacters(in: .whitespacesAndNewlines)
    guard metric != .bloodPressure || pulse.isBlank || decimal(pulse) != nil else { failed = true; return }
    let reading = GalaxySSIHealthReading(id: existing?.reading.id ?? UUID(), metric: metric, measuredAt: date,
      value: parsed, diastolic: metric == .bloodPressure ? decimal(lower) : nil,
      pulse: metric == .bloodPressure && !pulse.isBlank ? decimal(pulse) : nil,
      conditions: existing?.reading.metric == metric ? existing?.reading.conditions ?? "" :
        (modelPrefill?.metric == metric && metric == .glucose ? modelFasting ?? "" : ""),
      reported: typed, reportedNotation: metric.laboratory ? raw : nil, unitOverride: unit,
      referenceInterval: metric.laboratory && !interval.isEmpty ? interval : nil, reportSource: source)
    do {
      if let localJob {
        let archive = try records.load()
        guard archive.recognitionJobs?.contains(localJob) == true,
              archive.ocrPartialDrafts?.first(where: { $0.source == source })?.version == partialVersion
        else { throw GalaxySSIHealthRecords.Failure.stale }
      }
      try records.stageReportItem(.init(version: UUID(), source: source, excerpt: excerpt, reading: reading),
                                  replacing: existing?.version)
      editorReadable = false
      dismiss()
    } catch { failed = true }
  }

  private func revoke() {
    savePartial()
    editorReadable = false; existing = nil; metric = nil
    lastFields = nil; partialVersion = nil
    value = ""; lower = ""; pulse = ""; reference = ""; unit = ""
    date = Date(); dateChosen = false; dateConfirmed = false; ownership = false; dismiss()
  }

  private func decimal(_ input: String) -> Decimal? {
    let normalized = input.trimmingCharacters(in: .whitespacesAndNewlines)
      .replacingOccurrences(of: locale.decimalSeparator ?? ".", with: ".")
    guard normalized.count <= 40,
          normalized.range(of: #"^[+-]?[0-9]+(\.[0-9]+)?$"#, options: .regularExpression) != nil
    else { return nil }
    return Decimal(string: normalized, locale: Locale(identifier: "en_US_POSIX"))
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSIHealthReportReview.text(key, fallback, language: language)
  }
}

@MainActor
struct GalaxySSIHealthReportBatchView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  let records: GalaxySSIHealthRecords
  let store: GalaxySSIHealthOriginalStore
  let original: GalaxySSIHealthOriginalStore.Original
  @State private var items: [GalaxySSIHealthReportReview.Item] = []
  @State private var selected: Set<UUID> = []
  @State private var confirmation: Set<UUID> = []
  @State private var duplicateTargets: [UUID: GalaxySSIHealthReportReview.Target] = [:]
  @State private var linkedSelection: Set<UUID> = []
  @State private var linkConfirmation: [UUID: GalaxySSIHealthReportReview.Target] = [:]
  @State private var confirming = false
  @State private var failed = false

  @State private var reviewLimit = GalaxySSIHealthOCRBatch.pageSize

  var body: some View {
    List {
      if scene == .active {
        if items.isEmpty { Text(t("empty", "No reviewed measurements to save.")) }
        ForEach(items.prefix(reviewLimit)) { item in
          let duplicate = duplicateTargets[item.version] != nil
          Group {
            if item.requiresUnitReview {
              NavigationLink {
                GalaxySSIHealthReportItemEditor(records: records, source: item.source, excerpt: item.excerpt,
                                               sourceContext: .init())
              } label: {
                itemSummary(item, duplicate: false)
              }
            } else {
              Toggle(isOn: Binding(
                get: { duplicate ? linkedSelection.contains(item.version) : selected.contains(item.version) },
                set: { enabled in
                  if enabled, selected.count + linkedSelection.count >= GalaxySSIHealthOCRBatch.selectionLimit {
                    failed = true; return
                  }
                  if duplicate {
                    if enabled { linkedSelection.insert(item.version) } else { linkedSelection.remove(item.version) }
                  } else {
                    if enabled { selected.insert(item.version) } else { selected.remove(item.version) }
                  }
                })) { itemSummary(item, duplicate: duplicate) }
            }
          }
          .swipeActions {
            Button(role: .destructive) {
              do { try records.discardReportItem(source: item.source, version: item.version); reload() }
              catch { failed = true }
            } label: { Label(t("discard", "Discard"), systemImage: "trash") }
          }
        }
        if items.count > reviewLimit {
          Button(t("batch_more", "Show more reviewed items")) { reviewLimit += GalaxySSIHealthOCRBatch.pageSize }
        }
        Button(t("save", "Save selected measurements")) {
          linkConfirmation = [:]
          confirmation = selected
          confirming = true
        }.disabled(selected.isEmpty)
        if !duplicateTargets.isEmpty {
          Button(t("link_selected", "Link selected report items")) {
            linkConfirmation = duplicateTargets.filter { linkedSelection.contains($0.key) }
            confirmation = []
            confirming = !linkConfirmation.isEmpty
          }.disabled(linkedSelection.isEmpty)
        }
        if failed { Text(t("batch_error", "Nothing was saved. Check for duplicate or changed measurements.")).foregroundColor(.secondary) }
      }
    }
    .navigationTitle(t("batch", "Reviewed measurements"))
    .galaxySSIHealthTheme()
    .onAppear(perform: reload)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.reviewInputsChanged)) {
      if $0.object as? String == records.owner { reload() }
    }
    .onChange(of: scene) {
      if $0 == .active { reload() }
      else {
        items = []; confirmation = []; confirming = false
        duplicateTargets = [:]; linkedSelection = []; linkConfirmation = [:]
      }
    }
    .confirmationDialog(linkConfirmation.isEmpty ? t("confirm", "Confirm these measurements?") :
      t("confirm_links", "Add report evidence without adding measurements?"),
      isPresented: $confirming, titleVisibility: .visible) {
      if linkConfirmation.isEmpty {
        Button(t("save", "Save selected measurements"), action: save)
      } else {
        Button(t("link_selected", "Link selected report items"), action: saveLinks)
      }
    }
  }

  private func itemSummary(_ item: GalaxySSIHealthReportReview.Item, duplicate: Bool) -> some View {
    VStack(alignment: .leading, spacing: 4) {
      let reading = item.reading
      Text(reading.metric.title(language: language))
      let notation = reading.reported?.raw ?? reading.reportedNotation ?? reading.value?.formatted() ?? ""
      Text(reading.unit.isEmpty ? notation : notation + " " + reading.unit)
      if let reference = reading.referenceInterval, !reference.isEmpty {
        Text(t("reference_label", "Reference interval") + ": " + reference).foregroundColor(.secondary)
      }
      Text(reading.measuredAt, format: .dateTime).foregroundColor(.secondary)
      Text(item.excerpt).lineLimit(2).foregroundColor(.secondary)
      if item.requiresUnitReview { Text(t("unit_required", "Choose a verified unit before confirming this measurement."))
        .foregroundColor(.secondary) }
      if duplicate { Text(t("duplicate_link", "Link to existing measurement")).foregroundColor(.secondary) }
    }
  }

  private func reload() {
    guard scene == .active else { return }
    do {
      let archive = try records.load()
      items = archive.reportReview?.filter {
        $0.source.original == original.id && $0.source.sha256 == original.sha256
      } ?? []
      let current = archive.current
      let fresh: [UUID: GalaxySSIHealthReportReview.Target] = Dictionary(uniqueKeysWithValues: items.compactMap { item in
        GalaxySSIHealthReportReview.exactTarget(for: item, current: current).map { (item.version, $0) }
      })
      linkedSelection = linkedSelection.filter { fresh[$0] != nil && fresh[$0] == duplicateTargets[$0] }
      duplicateTargets = fresh
      selected.formIntersection(items.filter { !$0.requiresUnitReview && fresh[$0.version] == nil }.map(\.version))
    } catch { items = []; selected = []; duplicateTargets = [:]; linkedSelection = []; failed = true }
  }

  private func saveLinks() {
    guard scene == .active, !linkConfirmation.isEmpty else { return }
    defer { linkConfirmation = [] }
    do {
      try records.linkReportDuplicates(linkConfirmation, original: original, store: store)
      failed = false
      reload()
    } catch { failed = true; reload() }
  }

  private func save() {
    guard scene == .active, !confirmation.isEmpty else { return }
    defer { confirmation = [] }
    do {
      _ = try store.read(original)
      try records.confirmReportItems(confirmation, original: original)
      failed = false
      reload()
    } catch { failed = true; reload() }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSIHealthReportReview.text(key, fallback, language: language)
  }
}
