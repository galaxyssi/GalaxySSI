import SwiftUI
import UniformTypeIdentifiers

struct GalaxySSIHealthTableSourceSample: Sendable {
  enum Layout: Equatable, Sendable { case table, jsonObject, jsonValues }
  let headers: [String]
  let rows: [[String]]
  let rowNumbers: [Int]
  let limited: Bool
  let layout: Layout
  let moreRows: Bool
  let columnsClipped: Bool

  init(_ table: GalaxySSIHealthTableImport.Table, rowLimit: Int = 30, cellLimit: Int = 256, contentLimited: Bool = false,
       layout: Layout = .table, moreRows: Bool = false) {
    let rowLimit = min(30, max(1, rowLimit)), cellLimit = min(512, max(1, cellLimit))
    self.layout = layout
    let hasMoreRows = moreRows || table.rows.count > rowLimit
    self.moreRows = hasMoreRows
    columnsClipped = table.headers.count > 12
    let columns = table.headers.prefix(12).map { Self.clip($0, limit: cellLimit) }
    headers = columns
    rows = table.rows.prefix(rowLimit).map { row in
      columns.indices.map { row.indices.contains($0) ? Self.clip(row[$0], limit: cellLimit) : "" }
    }
    rowNumbers = (0..<min(table.rows.count, rowLimit)).map { $0 + 1 }
    limited = contentLimited || table.headers.count > 12 || hasMoreRows ||
      table.headers.prefix(12).contains(where: { Self.length($0, limit: cellLimit) > cellLimit }) ||
      table.rows.prefix(rowLimit).contains(where: { $0.prefix(12).contains { Self.length($0, limit: cellLimit) > cellLimit } })
  }

  init(sheetRows: [GalaxySSIHealthXLSX.SheetRow], rowLimit: Int = 30, cellLimit: Int = 256, formulaOnly: Bool = false) {
    let rowLimit = min(30, max(1, rowLimit)), cellLimit = min(512, max(1, cellLimit))
    let firstRows = sheetRows.prefix(rowLimit)
    layout = .table
    moreRows = sheetRows.count > rowLimit
    let lastColumn = firstRows.flatMap { Array($0.cells.keys) + Array($0.formulas) }.max() ?? (formulaOnly ? -1 : 0)
    columnsClipped = lastColumn > 11
    let columns = Array(0..<max(0, min(lastColumn + 1, 12)))
    headers = columns.map { _ in "" }
    rowNumbers = firstRows.map(\.number)
    rows = firstRows.map { row in
      columns.map { column in
        let cached = row.cells[column] ?? ""
        if let formula = row.formulaText[column], formulaOnly || !formula.isEmpty {
          return Self.clip("=" + formula + (formulaOnly || cached.isEmpty ? "" : "\n" + cached), limit: cellLimit)
        }
        return Self.clip(cached, limit: cellLimit)
      }
    }
    limited = sheetRows.count > rowLimit || lastColumn > 11 || firstRows.contains { row in
      columns.contains { column in
        if formulaOnly, let formula = row.formulaText[column] {
          return Self.length("=" + formula, limit: cellLimit) > cellLimit
        }
        let formula = row.formulaText[column] ?? ""
        return Self.length(row.cells[column] ?? "", limit: cellLimit) +
          (formula.isEmpty ? 0 : Self.length(formula, limit: cellLimit) + 2) > cellLimit
      }
    }
  }

  func columnWidth(_ column: Int) -> Int {
    switch layout {
    case .table: return 132
    case .jsonObject: return column == 0 ? 132 : 260
    case .jsonValues: return 260
    }
  }

  func columnTitle(_ column: Int) -> String {
    guard headers.indices.contains(column) else { return "" }
    if layout == .table { return String("ABCDEFGHIJKL".dropFirst(column).prefix(1)) }
    return headers[column]
  }

  private static func clip(_ text: String, limit: Int) -> String {
    // Legacy callers retain their existing 256-character contract.
    guard limit == 512 else { return String(text.prefix(limit)) }
    return GalaxySSIHealthStructuredText.clipped(text, limit: limit)
  }

  private static func length(_ text: String, limit: Int) -> Int {
    limit == 512 ? text.utf16.count : text.count
  }
}

@MainActor
struct GalaxySSIHealthTableSourceView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  let records: GalaxySSIHealthRecords
  let batchID: UUID
  var expectedDigest: String? = nil
  @State private var name: String?
  @State private var sample: GalaxySSIHealthTableSourceSample?
  @State private var error = false
  @State private var confirming = false
  @State private var exporting = false
  @State private var document: TableOriginalDocument?
  @State private var sheets: [Worksheet] = []
  @State private var sheetID = ""
  @State private var requestID = UUID()
  @State private var loading = false
  @State private var previewEnabled = true
  @State private var linked: [GalaxySSIHealthTableImport.LinkedReading] = []
  @State private var linkedLimit = 30
  @State private var confirmingLinked = false

  private struct Worksheet: Identifiable, Sendable {
    let id: String
    let name: String
  }

  private struct LoadedPreview: Sendable {
    let sheets: [Worksheet]
    let sheetID: String
    let sample: GalaxySSIHealthTableSourceSample
  }

  var body: some View {
    List {
      if scene == .active && !exporting {
        if let name {
          Section {
            Text(name).font(.headline)
            Button { confirming = true } label: {
              Label(t("save", "Save original file"), systemImage: "square.and.arrow.up")
            }
          }
        }
        if !sheets.isEmpty {
          Picker(t("sheet", "Worksheet"), selection: Binding(get: { sheetID }, set: selectSheet)) {
            ForEach(sheets) { sheet in Text(sheet.name).tag(sheet.id) }
          }
        }
        if let sample {
          GalaxySSIHealthTablePreviewStatus(sample: sample)
          GalaxySSIHealthTablePreviewGrid(sample: sample).id(requestID)
        }
        if loading {
          ProgressView(t("loading", "Loading preview"))
          Button(t("cancel_preview", "Cancel preview"), action: invalidate)
        }
        if !previewEnabled {
          Button(t("reload", "Reload original"), action: reload)
        }
        if !linked.isEmpty {
          Section(t("linked_records", "Linked measurements")) {
            ForEach(linked.prefix(linkedLimit)) { item in
              VStack(alignment: .leading, spacing: 4) {
                Text(item.reading.metric.title(language: language))
                Text(String(format: t("row", "Source row %lld"), Int64(item.source.row)) + " · " +
                  String(format: t("link_revision", "Revision %lld"), Int64(item.reading.revision)))
                  .foregroundColor(.secondary)
                Text(item.secondary ? t("secondary_link", "Additional source") : t("primary_link", "Primary source"))
                  .foregroundColor(.secondary)
                if let decision = item.source.dateOnlyDecision {
                  VStack(alignment: .leading, spacing: 3) {
                    Text(tableLabel("source_time", "Source time") + ": " + decision.sourceDate)
                    Text(String(format: tableLabel("date_only_applied", "Confirmed date-only time: %@"), decision.clock))
                    Text(tableLabel("resolved_time", "Resolved time") + ": " + decision.resolvedTime.formatted(.iso8601))
                  }
                  .font(.caption).foregroundColor(.secondary)
                }
              }
            }
            if linked.count > linkedLimit { Button(t("links_more", "Show more links")) { linkedLimit += 30 } }
            Button(t("export_linked", "Export linked measurements and original")) { confirmingLinked = true }
          }
        }
        if error {
          Text(t("unavailable", "The original or its preview is unavailable.")).foregroundColor(.secondary)
          Button(t("reload", "Reload original"), action: reload)
        }
      }
    }
    .navigationTitle(t("title", "Table Original"))
    .galaxySSIHealthTheme()
    .task(id: requestID) { await loadPreview() }
    .onAppear { if !previewEnabled { reload() } }
    .onDisappear(perform: invalidate)
    .onChange(of: records.owner) { _ in reload() }
    .onChange(of: records.isolatedFile) { _ in reload() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      invalidate()
    }
    .onChange(of: scene) { phase in
      if phase == .active { reload() }
      else { invalidate() }
    }
    .confirmationDialog(t("unencrypted", "Save the unencrypted original?"), isPresented: $confirming,
                        titleVisibility: .visible) {
      Button(t("save", "Save original file"), action: save)
    }
    .confirmationDialog(t("unencrypted_linked", "Save an unencrypted ZIP with measurements and the original?"),
                        isPresented: $confirmingLinked, titleVisibility: .visible) {
      Button(t("export_linked", "Export linked measurements and original"), action: saveLinked)
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.trendInputsChanged)) {
      if $0.object as? String == records.owner { confirmingLinked = false; reload() }
    }
    .onChange(of: expectedDigest) { _ in reload() }
    .fileExporter(isPresented: $exporting, document: document,
                  contentType: document?.type ?? .data, defaultFilename: document?.name) { result in
      document = nil
      if case .failure = result { error = true }
    }
    .onChange(of: exporting) {
      if !$0 {
        document = nil
        if sample == nil { reload() }
      }
    }
  }

  private func batch() throws -> GalaxySSIHealthTableImport.Batch {
    guard let batch = try GalaxySSIHealthTableImport.Batch.scopedOriginal(for: batchID, in: records.load().tableBatches ?? []) else {
      throw GalaxySSIHealthTableImport.Failure.stale
    }
    if let expectedDigest, GalaxySSIHealthTableImport.digest(batch.data) != expectedDigest {
      throw GalaxySSIHealthTableImport.Failure.stale
    }
    return batch
  }

  private func reload() {
    invalidate()
    previewEnabled = true
  }

  private func invalidate() {
    requestID = UUID()
    previewEnabled = false
    name = nil
    sample = nil
    linked = []
    sheets = []
    sheetID = ""
    loading = false
    confirming = false
    confirmingLinked = false
    error = false
    if !exporting { document = nil }
  }

  private func loadPreview() async {
    guard previewEnabled, scene == .active, !exporting, !Task.isCancelled else { return }
    let token = requestID, owner = records.owner, dataset = records.isolatedFile, selected = sheetID
    loading = true
    error = false
    do {
      let batch = try batch()
      let digest = GalaxySSIHealthTableImport.digest(batch.data)
      let ext = URL(fileURLWithPath: batch.name).pathExtension.lowercased()
      let headers = [t("json_key", "Key"), t("json_value", "Value")]
      let worker = Task.detached(priority: .userInitiated) { [data = batch.data] in
        try Task.checkCancellation()
        let loaded = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: ext, sheetID: selected, jsonHeaders: headers)
        let result = LoadedPreview(sheets: loaded.sheets.map { Worksheet(id: $0.id, name: $0.name) },
          sheetID: loaded.sheetID, sample: loaded.sample)
        try Task.checkCancellation()
        return result
      }
      let result = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                       onCancel: { worker.cancel() })
      guard requestID == token, !Task.isCancelled, scene == .active,
            records.owner == owner, records.isolatedFile == dataset else { return }
      let fresh = try self.batch()
      guard fresh.id == batch.id, fresh.name == batch.name,
            GalaxySSIHealthTableImport.digest(fresh.data) == digest else {
        throw GalaxySSIHealthTableImport.Failure.stale
      }
      linked = try linkedReadings(fresh)
      name = fresh.name
      sheets = result.sheets
      sheetID = result.sheetID
      sample = result.sample
    } catch {
      if requestID == token, !Task.isCancelled, scene == .active { self.error = true }
    }
    if requestID == token { loading = false }
  }

  private func linkedReadings(_ batch: GalaxySSIHealthTableImport.Batch) throws -> [GalaxySSIHealthTableImport.LinkedReading] {
    let archive = try records.load()
    return GalaxySSIHealthTableImport.linkedReadings(batch: batch, revisions: archive.revisions,
      current: archive.current, evidence: archive.tableEvidence ?? [])
  }

  private func saveLinked() {
    guard scene == .active else { return }
    do {
      let batch = try batch()
      let fresh = try linkedReadings(batch)
      guard !fresh.isEmpty, fresh == linked else { throw GalaxySSIHealthTableImport.Failure.stale }
      let data = try GalaxySSIHealthTableImport.exportLinkedReadings(fresh, batch: batch)
      document = TableOriginalDocument(data: data, type: .zip, name: "GalaxySSI-Health-Table.zip")
      exporting = true
    } catch { self.error = true }
  }

  private func selectSheet(_ id: String) {
    guard scene == .active, sheets.contains(where: { $0.id == id }), id != sheetID else { return }
    invalidate()
    sheetID = id
    previewEnabled = true
  }

  private func save() {
    guard scene == .active else { return }
    do {
      let batch = try batch()
      let ext = URL(fileURLWithPath: batch.name).pathExtension.lowercased()
      let type: UTType
      switch ext {
      case "xlsx": type = TableOriginalDocument.workbookType
      case "json": type = .json
      default: type = .commaSeparatedText
      }
      document = TableOriginalDocument(data: batch.data, type: type, name: batch.name)
      exporting = true
    } catch { self.error = true }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.table_source." + key, fallback: fallback, language: language)
  }

  private func tableLabel(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.table." + key, fallback: fallback, language: language)
  }
}

private struct TableOriginalDocument: FileDocument {
  static let workbookType = UTType(filenameExtension: "xlsx") ?? .spreadsheet
  static var readableContentTypes: [UTType] { [.commaSeparatedText, .json, workbookType, .zip] }
  let data: Data
  let type: UTType
  let name: String

  init(data: Data, type: UTType, name: String) { self.data = data; self.type = type; self.name = name }
  init(configuration: ReadConfiguration) throws {
    guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
    self.init(data: data, type: configuration.contentType, name: configuration.file.preferredFilename ?? "Health-Table")
  }
  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}
