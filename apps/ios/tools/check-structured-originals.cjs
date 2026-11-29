// Source contracts only. No Swift, JSON/CSV/XML execution, persistence, picker or runtime evidence.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const prior = '33af3d3ff', approved = '3e6a73be5de64bb5e41ebac74db617e869ba3fb3', base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const read = f => tableBatch(f, imageEvidence(f, pinnedRevision(f, fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n')))), memo = new Map();
function tableBatch(file, source) {
  const tool = path.join(__dirname, 'check-table-source-batch-scope.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function imageEvidence(file, source) {
  const tool = path.join(__dirname, 'check-image-evidence-links.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function pinnedRevision(file, source) {
  const tool = path.join(__dirname, 'check-trend-pinned-revision.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function show(ref, f) {
  const key = ref + ':' + f;
  if (!memo.has(key)) memo.set(key, cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16000000}).replace(/\r\n/g, '\n'));
  return memo.get(key);
}
function once(s, from, to) { assert.equal(s.split(from).length, 2, from); return s.replace(from, to); }
function between(s, start, end) {
  assert.equal(s.split(start).length, 2, start); const a = s.indexOf(start), b = s.indexOf(end, a + start.length);
  assert(b > a, end); return s.slice(a, b);
}
const catchRanges = {
  GalaxySSIHealthOriginalsView: [
    ['  private func readImport(', '  private var searchField:', 1, true],
    ['  private func reviewRemoval(', '  private func remove(', 1],
    ['  private func remove(', '  private func removalSourceInUse()', 1],
    ['  private func reload() {\n    guard scene == .active else { return }\n    if let exact', '  private func loadExact(', 1],
    ['  private func loadExact(', '  private func open(', 1],
    ['  private func open(', '  private func singleSaveButton(', 1],
    ['  private func export(_ selected:', '  private func reviewZIP(', 1],
    ['  private func generateConfirmedZIP()', '  private func verify(', 2]
  ],
  GalaxySSIHealthTableSourceView: [
    ['  private func loadPreview() async {', '  private func linkedReadings(', 1, true],
    ['  private func saveLinked()', '  private func selectSheet(', 1],
    ['  private func save()', '  private func t(', 1]
  ]
};
function catchLines(file, start, end, count) {
  const lines = between(show(approved, file), start, end).split('\n').filter(line => line.includes('self.error = true'));
  assert.equal(lines.length, count, 'Exact owned catch assignment count: ' + start);
  return lines;
}
const pairs = {
  GalaxySSIHealthTableSourceView: [
    ['          if sample.limited {\n            Text(t("grid_limited", "Preview limited to 20 rows, 12 columns and 512 characters per cell."))\n              .font(.footnote).foregroundColor(.secondary)\n          }', '          GalaxySSIHealthTablePreviewStatus(sample: sample)']
  ],
  AgentDesktopArtifactActionModels: [
    ['  static func verifyZip(data: Data, requiredParts: Set<String> = [],\n                        validateEntry:', '  static func verifyZip(data: Data, requiredParts: Set<String> = [],\n                        maximumEntries: Int = maximumArchiveEntries,\n                        maximumExpandedBytes: Int64 = maximumExtractedBytes,\n                        packagePaths: Bool = false, checkCancellation: () throws -> Void = {},\n                        validateEntry:'],
    ['    let entries = try inspectZip(data: data, maximumEntries: maximumArchiveEntries)\n    guard !entries.isEmpty, entries.reduce(Int64(0), { $0 + $1.sizeBytes }) <= maximumExtractedBytes,', '    guard (1...10_000).contains(maximumEntries), (1...maximumExtractedBytes).contains(maximumExpandedBytes)\n    else { throw AgentDesktopArtifactActionError.unsafeArchive("Invalid ZIP verification budget") }\n    try checkCancellation()\n    let entries = try inspectZip(data: data, maximumEntries: maximumEntries, packagePaths: packagePaths)\n    guard !entries.isEmpty, entries.reduce(Int64(0), { $0 + $1.sizeBytes }) <= maximumExpandedBytes,'],
    ['    for entry in entries {\n      let bytes = try extract(entry, from: data)\n      try validateEntry(entry.path, bytes)', '    for entry in entries {\n      try checkCancellation()\n      let bytes = try extract(entry, from: data)\n      try checkCancellation()\n      try validateEntry(entry.path, bytes)'],
    ['  private static func inspectZip(data: Data, maximumEntries: Int) throws -> [StoredZipEntry]', '  private static func inspectZip(data: Data, maximumEntries: Int, packagePaths: Bool = false) throws -> [StoredZipEntry]'],
    ['      let cleanPath = try safeArchiveParts(rawPath).joined(separator: "/")', '      let cleanPath: String\n      if packagePaths {\n        guard !rawPath.isEmpty, !rawPath.hasPrefix("/"), !rawPath.contains("\\\\"),\n              !rawPath.split(separator: "/", omittingEmptySubsequences: false).contains("..") else {\n          throw AgentDesktopArtifactActionError.unsafeArchive("Office package entry uses an unsafe path")\n        }\n        cleanPath = rawPath\n      } else { cleanPath = try safeArchiveParts(rawPath).joined(separator: "/") }']
  ],
  GalaxySSIHealthOriginalStore: [
    ['  enum Kind: String, Codable, CaseIterable, Sendable { case image, pdf }', '  enum Kind: String, Codable, CaseIterable, Sendable {\n    case image, pdf, structured\n    var isReport: Bool { self == .image || self == .pdf }\n  }'],
    ['  nonisolated static let maximumFileBytes = 16 * 1024 * 1024\n', '  nonisolated static let maximumFileBytes = 16 * 1024 * 1024\n  nonisolated static let maximumStructuredFileBytes = 64 * 1024 * 1024\n  nonisolated static func maximumBytes(for kind: Kind) -> Int {\n    kind == .structured ? maximumStructuredFileBytes : maximumFileBytes\n  }\n'],
    ['try store(readImport(url), name: url.lastPathComponent)', 'try store(readImport(url, allowsStructured: true), name: url.lastPathComponent)'],
    ['guard !data.isEmpty, data.count <= Self.maximumFileBytes else', 'guard !data.isEmpty, data.count <= Self.maximumStructuredFileBytes else'],
    ['    let (kind, fileExtension) = try Self.format(of: data)', '    let (kind, fileExtension) = try Self.format(of: data, fileExtension: URL(fileURLWithPath: name).pathExtension.lowercased())\n    guard data.count <= Self.maximumBytes(for: kind) else { throw Failure.limit }'],
    ['  private static func format(of data: Data) throws -> (Kind, String)', '  private nonisolated static func format(of data: Data, fileExtension: String = "") throws -> (Kind, String)'],
    ['      return (.image, ext)\n    } else { throw Failure.invalid }', '      return (.image, ext)\n    } else if GalaxySSIHealthStructuredOriginal.extensions.contains(fileExtension) {\n      // A declared document type is not a promise that its preview can parse it.\n      return (.structured, fileExtension)\n    } else { throw Failure.invalid }'],
    ['  static func validateRestoreOriginal(_ item: Original, data: Data) throws {\n', '  nonisolated static func validateRestoreOriginal(_ item: Original, data: Data) throws {\n    guard (1...Self.maximumBytes(for: item.kind)).contains(data.count) else { throw Failure.limit }\n'],
    ['    let (kind, ext) = try format(of: data)', '    let (kind, ext) = try format(of: data, fileExtension: item.fileExtension)'],
    ['item.id == id, (1...Self.maximumFileBytes).contains(item.bytes)', 'item.id == id, (1...Self.maximumBytes(for: item.kind)).contains(item.bytes)'],
    ['      !removed.contains(item.id) && (cursor.map {', '      item.kind.isReport && !removed.contains(item.id) && (cursor.map {']
  ],
  GalaxySSIHealthOriginalsView: [
    ['', '  @State private var importScope: GalaxySSIHealthOriginalImportSource.Scope?\n  @State private var importRequest: GalaxySSIHealthOriginalImportSource.Request?\n  @State private var importFinalizationPending = false\n'],
    ['        importing = true\n', '        presentImport()\n'],
    ['', '    .task(id: importRequest) { [request = importRequest] in\n      if let request { await readImport(request) }\n    }\n'],
    ['', '    .onDisappear(perform: cancelImport)\n'],
    ['', '    .onChange(of: store.owner) { _ in cancelImport() }\n'],
    ['', '    .onChange(of: store.restoreRecordsFile) { _ in cancelImport() }\n'],
    ['', '    .onChange(of: store.fixtureDirectory) { _ in cancelImport() }\n'],
    ['', '    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in cancelImport() }\n'],
    ['', '    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in cancelImport() }\n'],
    ['', '        cancelImport()\n'],
    ['          Button { importing = true } label: { Label(t("import", "Import original"), systemImage: "plus") }', '          Button(action: presentImport) { Label(t("import", "Import original"), systemImage: "plus") }\n            .disabled(importRequest != nil)\n          if importRequest != nil {\n            HStack {\n              ProgressView(t("reading_import", "Reading original"))\n              Spacer()\n              Button(action: cancelImport) { Image(systemName: "xmark").frame(width: 44, height: 44) }\n                .buttonStyle(.borderless).accessibilityLabel(t("cancel_import", "Cancel import"))\n                .help(t("cancel_import", "Cancel import"))\n            }\n          }'],
    ['  private func destinationActions<Content: View>(_ content: Content) -> some View {\n    content', '  private func destinationActions<Content: View>(_ content: Content) -> some View {\n    let capturedImportScope = importScope\n    return content'],
    ['      guard scene == .active else { return }\n      do { try store.importFile(result.get()); reload() }\n      catch { error = true }', '      guard let capturedImportScope, capturedImportScope == importScope, scene == .active, UIApplication.shared.isProtectedDataAvailable,\n            capturedImportScope.matches(owner: store.owner, dataset: store.restoreRecordsFile, root: store.fixtureDirectory) else { return }\n      importScope = nil\n      do { importRequest = .init(scope: capturedImportScope, url: try result.get()) }\n      catch {\n        let failure = error as NSError\n        if failure.domain != NSCocoaErrorDomain || failure.code != NSUserCancelledError { self.error = true }\n      }'],
    ['Label(item.name, systemImage: item.kind == .pdf ? "doc.text" : "photo")', 'Label(item.name, systemImage: item.kind == .image ? "photo" : "doc.text")'],
    ['count: available.count - photos).tag("pdf")', 'count: available.count - photos).tag("file")'],
    ['allowedContentTypes: [.image, .pdf]) { result in', 'allowedContentTypes: [.image, .pdf] + GalaxySSIHealthStructuredOriginal.contentTypes) { result in'],
    ['          Image(uiImage: image).resizable().scaledToFit().accessibilityLabel(Text(item.name))\n        }', '          Image(uiImage: image).resizable().scaledToFit().accessibilityLabel(Text(item.name))\n        } else if item.original.kind == .structured {\n          GalaxySSIHealthStructuredOriginalView(store: store, original: item.original)\n        }'],
    ['dateFiltered(originals).filter { filter == "all" || $0.kind.rawValue == filter }', 'dateFiltered(originals).filter { filter == "all" || (filter == "file" ? $0.kind != .image : $0.kind.rawValue == filter) }'],
    ['    guard scene == .active else { return }\n    do {\n      let data = try store.read(item)\n      if item.kind == .pdf {\n', '    guard scene == .active else { return }\n    if item.kind == .structured {\n      preview = Preview(original: item)\n      return\n    }\n    do {\n      let data = try store.read(item)\n      if item.kind == .pdf {\n'],
    ['            (item.kind == .pdf ? type.conforms(to: .pdf) : type.conforms(to: .image))', '            (item.kind == .structured ? GalaxySSIHealthStructuredOriginal.extensions.contains(item.fileExtension) :\n              (item.kind == .pdf ? type.conforms(to: .pdf) : type.conforms(to: .image)))'],
    ['Image(systemName: item.kind == .pdf ? "doc.richtext" : "photo")', 'Image(systemName: item.kind == .image ? "photo" : "doc.richtext")'],
    ['guard scene == .active, !Task.isCancelled, let data = try? store.read(item)', 'guard scene == .active, !Task.isCancelled, item.kind.isReport, let data = try? store.read(item)'],
    ['static var readableContentTypes: [UTType] { [.zip, .pdf, .image] }', 'static var readableContentTypes: [UTType] { [.zip, .pdf, .image] + GalaxySSIHealthStructuredOriginal.contentTypes }']
  ],
  GalaxySSIHealthRecords: [['guard (1...GalaxySSIHealthRecognitionJobs.maximumPages).contains(pageCount),', 'guard original.kind.isReport, (1...GalaxySSIHealthRecognitionJobs.maximumPages).contains(pageCount),']],
  GalaxySSIHealthRecognitionJobs: [
    ['throws -> Page {\n    let result:', 'throws -> Page {\n    guard kind.isReport else { throw GalaxySSIHealthRecords.Failure.invalid }\n    let result:'],
    ['      originals = listing.originals\n', '      originals = listing.originals.filter { $0.kind.isReport }\n']
  ],
  GalaxySSIHealthEncounterDocument: [['    switch kind {\n', '    switch kind {\n    case .structured: throw GalaxySSIHealthRecords.Failure.stale\n']],
  GalaxySSIHealthLinkedExport: [['else if original.sha256 != report.sha256 ||', 'else if !original.kind.isReport || original.sha256 != report.sha256 ||']],
  GalaxySSIHealthPortableBackup: [
    ['  static let maximumFileBytes = 48 * 1024 * 1024\n  private static let maximumSourceBytes = 32 * 1024 * 1024', '  // Leave room for base64 JSON and metadata around the bounded source payloads.\n  static let maximumFileBytes = 96 * 1024 * 1024\n  private static let maximumSourceBytes = 64 * 1024 * 1024'],
    ['(1...GalaxySSIHealthOriginalStore.maximumFileBytes).contains(entry.manifest.bytes)', '(1...GalaxySSIHealthOriginalStore.maximumBytes(for: entry.manifest.kind)).contains(entry.manifest.bytes)'],
    ['            entry.manifest.kind != .pdf || entry.manifest.fileExtension == "pdf" else { throw Failure.invalid }', '            entry.manifest.kind != .pdf || entry.manifest.fileExtension == "pdf",\n            entry.manifest.kind != .structured || GalaxySSIHealthStructuredOriginal.extensions.contains(entry.manifest.fileExtension)\n      else { throw Failure.invalid }']
  ],
  GalaxySSIHealthXLSX: [
    ['', '  private var previewValue = ""\n'],
    ['', '      if sampleOnly { previewValue = "" }\n'],
    ['    case "v", "t": collecting = false', '    case "v":\n      collecting = false\n      if sampleOnly, type == "n" {\n        if text.isEmpty { previewValue = "" }\n        else {\n          do { if let rendered = try GalaxySSIHealthXLSXPreviewNumber.render(text) { previewValue = rendered } }\n          catch { parser.abortParsing(); return }\n        }\n      } else if sampleOnly, type == "b" {\n        if text.isEmpty { previewValue = "" }\n        else if text == "0" || text == "1" { previewValue = text == "1" ? "true" : "false" }\n      }\n    case "t": collecting = false'],
    ['', '  private var pendingShared: (index: SharedIndex, definition: Bool)?\n  private var sharedFormulas: [SharedIndex: GalaxySSIHealthXLSXSharedFormula.Base] = [:]\n'],
    ['', '      if sampleOnly { pendingShared = nil }\n'],
    ['', '          pendingShared = nil\n          if type != "inlineStr", attrs["t"] == "shared" {\n            let index: SharedIndex\n            if let raw = attrs["si"] {\n              guard let value = Int32(raw) else { parser.abortParsing(); return }\n              index = .value(value)\n            } else { index = .missing }\n            if let reference = attrs["ref"], ArrayRange(reference) == nil { parser.abortParsing(); return }\n            pendingShared = (index, attrs["ref"] != nil)\n          }\n'],
    ['', '      if sampleOnly, let shared = pendingShared {\n        if shared.definition {\n          guard sharedFormulas[shared.index] != nil || sharedFormulas.count < 21 * 256 else { parser.abortParsing(); return }\n          sharedFormulas[shared.index] = .init(expression: expression, row: row, column: column)\n        } else {\n          guard let base = sharedFormulas[shared.index] else { parser.abortParsing(); return }\n          do { expression = try GalaxySSIHealthXLSXSharedFormula.translated(base, row: row, column: column) }\n          catch { parser.abortParsing(); return }\n        }\n        pendingShared = nil\n      }\n'],
    ['', '  private enum SharedIndex: Hashable { case missing, value(Int32) }\n\n'],
    ['', '  private var pendingArrayRange: ArrayRange?\n  private var arrayFormulas: [ArrayRange: String] = [:]\n'],
    ['', '      if sampleOnly { pendingArrayRange = nil }\n'],
    ['', '        if sampleOnly {\n          pendingArrayRange = nil\n          if type != "inlineStr", attrs["t"] == "array", let reference = attrs["ref"] {\n            guard let range = ArrayRange(reference) else { parser.abortParsing(); return }\n            pendingArrayRange = range\n          }\n        }\n'],
    ['    case "f": collectingFormula = false', '    case "f":\n      collectingFormula = false\n      if sampleOnly, let range = pendingArrayRange {\n        guard arrayFormulas[range] != nil || arrayFormulas.count < 21 * 256 else { parser.abortParsing(); return }\n        arrayFormulas[range] = expression\n        pendingArrayRange = nil\n      }'],
    ['', '      var inheritedArray = false\n      if sampleOnly, type != "s", type != "inlineStr", !formula || expression.isEmpty,\n         let inherited = arrayFormulas.first(where: { $0.key.contains(row: row, column: column) })?.value {\n        expression = inherited; formula = true; inheritedArray = true\n      }\n'],
    ['', '  private var sharedValueSeen = false\n'],
    ['', '      if sampleOnly { sharedValueSeen = false }\n'],
    ['    case "f": formula = true; collectingFormula = true', '    case "f":\n      if !sampleOnly || type != "s" {\n        formula = true; collectingFormula = true\n        if sampleOnly { expression = "" }\n      }'],
    ['      if formula {', '      if formula, !sampleOnly || type == "inlineStr" || !expression.isEmpty || inheritedArray {'],
    ['', '  private var inlineDepth = 0\n'],
    ['', '    if sampleOnly, inlineDepth > 0 { inlineDepth += 1; return }\n'],
    ['', '    if sampleOnly, inlineDepth > 0 {\n      inlineDepth -= 1\n      if inlineDepth == 0 { collecting = false }\n      return\n    }\n'],
    ['', '      if sampleOnly, !["n", "b", "e", "str", "s", "inlineStr"].contains(type) { parser.abortParsing(); return }\n'],
    ['    case "v": collecting = true\n    case "t" where type == "inlineStr": collecting = true', '    case "is" where sampleOnly && type == "inlineStr":\n      text = ""; inlineDepth = 1; collecting = true\n    case "v":\n      if !sampleOnly || type != "inlineStr" {\n        if sampleOnly {\n          if type == "s", sharedValueSeen { collecting = false; return }\n          if type == "s" { sharedValueSeen = true }\n          text = ""\n        }\n        collecting = true\n      }\n    case "t" where type == "inlineStr" && !sampleOnly: collecting = true'],
    ['        cells[column] = GalaxySSIHealthXLSXExport.decodeCellEscapes(text)', '        cells[column] = sampleOnly ? text : GalaxySSIHealthXLSXExport.decodeCellEscapes(text)'],
    ['      if type == "s" {', '      if sampleOnly, type == "s", text.isEmpty {\n        cells[column] = ""\n      } else if sampleOnly, type == "s" {\n        guard let reference = Int32(text), missingSharedStrings || reference >= 0 else { parser.abortParsing(); return }\n        let index = Int(reference)\n        cells[column] = missingSharedStrings || !strings.indices.contains(index) ? "" : strings[index]\n      } else if type == "s" {'],
    ['      let parser = StringsXML()', '      let parser = StringsXML(originalPreview: originalPreview)'],
    ['', '    if sampleOnly, Task.isCancelled { parser.abortParsing(); return }\n'],
    ['if expression.utf8.count > 8_192', 'if !sampleOnly, expression.utf8.count > 8_192'],
    ['if text.utf8.count > 8_192', 'if !sampleOnly, text.utf8.count > 8_192'],
    ['', '  func parser(_ parser: XMLParser, foundCDATA data: Data) {\n    guard sampleOnly else { return }\n    guard let value = String(data: data, encoding: .utf8) else { parser.abortParsing(); return }\n    self.parser(parser, foundCharacters: value)\n  }\n\n'],
    ['      } else if type != "e" || sampleOnly { cells[column] = text }', '      } else if sampleOnly, type == "b" || type == "n" {\n        cells[column] = previewValue\n      } else if type != "e" || sampleOnly { cells[column] = text }'],
    ['    parts = try AgentOfficeDocumentExtractor.readXlsxParts(data)', '    if originalPreview { parts = try GalaxySSIHealthXLSXPreflight.parts(data) }\n    else { parts = try AgentOfficeDocumentExtractor.readXlsxParts(data) }'],
    ['  private static func column(_ reference: String, row: Int) -> Int? {\n    let letters = reference.utf8.prefix { (65...90).contains($0) }\n    guard (1...3).contains(letters.count), Int(reference.dropFirst(letters.count)) == row else { return nil }\n    return letters.reduce(0) { $0 * 26 + Int($1 - 64) } - 1\n  }', '  private static func column(_ reference: String, row: Int) -> Int? {\n    GalaxySSIHealthXLSX.column(reference, row: row)\n  }'],
    ['  init(_ data: Data) throws {', '  static let maximumPreviewBytes = 64 * 1024 * 1024\n\n  init(_ data: Data, originalPreview: Bool = false) throws {'],
    ['    guard data.count <= GalaxySSIHealthTableImport.maximumBytes else', '    let budget = originalPreview ? Self.maximumPreviewBytes : GalaxySSIHealthTableImport.maximumBytes\n    guard data.count <= budget else'],
    ['sheets.count <= 64, Set(sheets.map(\\.id))', 'sheets.count <= (originalPreview ? 256 : 64), Set(sheets.map(\\.id))'],
    ['    let manifest = WorkbookXML()', '    let manifest = WorkbookXML(originalPreview: originalPreview)'],
    ['  var rows: [GalaxySSIHealthXLSX.SheetRow] = []\n', '  var rows: [GalaxySSIHealthXLSX.SheetRow] = []\n  let sampleOnly: Bool\n  private let missingSharedStrings: Bool\n  private(set) var sampleComplete = false\n'],
    ['  init(strings: [String]) { self.strings = strings }', '  init(strings: [String], sampleOnly: Bool = false, missingSharedStrings: Bool = false) {\n    self.strings = strings; self.sampleOnly = sampleOnly; self.missingSharedStrings = missingSharedStrings\n  }'],
    ['    case "row":\n      let next', '    case "row":\n      if sampleOnly, rows.count == 21 { sampleComplete = true; parser.abortParsing(); return }\n      if Task.isCancelled { parser.abortParsing(); return }\n      let next'],
    ['guard next > column, next < 64 else', 'guard next > column, next < (sampleOnly ? 256 : 64) else'],
    ['else if type != "e" { cells[column] = text }', 'else if type != "e" || sampleOnly { cells[column] = text }'],
    ['if !cells.isEmpty || !formulas.isEmpty {', 'if sampleOnly || !cells.isEmpty || !formulas.isEmpty {']
  ]
};
const importButton = pairs.GalaxySSIHealthOriginalsView.find(pair => pair[1].includes('ProgressView(t("reading_import"'));
importButton[1] = importButton[1].replace('Reading original', 'Preparing original');
pairs.GalaxySSIHealthOriginalsView.push(['', `          if importFinalizationPending {
            Text(t("import_pending", "Original registered; local file setup is still pending."))
              .font(.footnote).foregroundColor(.secondary)
            Button { reload(); if !error { importFinalizationPending = false } } label: {
              Label(t("retry_import", "Retry local file setup"), systemImage: "arrow.clockwise")
            }
          }
`]);
function retained(file, source, required = false) {
  const generation = path.join(__dirname, 'check-backup-generation-scope.cjs');
  if (fs.existsSync(generation)) source = require(generation).retained(file, source);
  source = tableBatch(file, imageEvidence(file, pinnedRevision(file, source)));
  const name = path.basename(file, '.swift');
  const measurement = path.join(__dirname, 'check-measurement-save-ownership.cjs');
  if (['GalaxySSIHealthOriginalStore', 'GalaxySSIHealthLinkedExport'].includes(name) && fs.existsSync(measurement)) {
    const scope = require(measurement);
    const method = name === 'GalaxySSIHealthOriginalStore' ? 'retainedStore' : 'retainedLinked';
    if (typeof scope[method] === 'function') source = scope[method](source);
  }
  for (const [old, current] of pairs[name] || []) {
    if (required) assert(source.includes(current), 'Required structured-original hook: ' + current);
    if (source.includes(current)) source = once(source, current, old);
    else assert(source.includes(old), 'Unknown hook variant: ' + file);
  }
  const ranges = {
    GalaxySSIHealthOriginalStore: [
      ['  private func readImport(', '  func repairRecognitionOriginal('],
      ['  private func verifiedPayload(', '  func previewRemoval('],
      ['  private func writeOriginal(', '  func stageRestore('],
      ['  private func promoteRestoreFile(', '  func containsOriginalFile(']
    ],
    GalaxySSIHealthTableImport: [['  private static func parseCSV(', '  private struct JSONRow:']],
    GalaxySSIHealthXLSX: [
      ['private final class WorkbookXML:', 'private final class RelationshipXML:'],
      ['private final class StringsXML:', 'private final class SheetXML:']
    ],
    GalaxySSIHealthTableSourceView: [
      ['struct GalaxySSIHealthTableSourceSample: Sendable {', '@MainActor\nstruct GalaxySSIHealthTableSourceView: View {'],
      ['  private func loadPreview() async {', '  private func linkedReadings(']
    ]
  };
  if (ranges[name]) {
    for (const [start, end] of ranges[name]) {
      const old = between(show(prior, file), start, end), current = between(show(approved, file), start, end);
      const found = between(source, start, end);
      if (required || found !== old) {
        const historicalPreview = !required && name === 'GalaxySSIHealthTableSourceView' && start === '  private func loadPreview() async {'
          && found === between(show('7624c7974', file), start, end);
        if (!historicalPreview) assert.equal(found, current);
        source = once(source, found, old);
      }
    }
  }
  if (name === 'GalaxySSIHealthOriginalStore') {
    const start = '  struct ImportInput: Sendable {';
    if (required) assert(source.includes(start), 'Required owned import preparation pipeline');
    if (source.includes(start)) source = once(source, between(show(approved, file), start, '  func storeReportImage('), '');
    const current = between(show(approved, file), '  func structuredPreviewReader(', '  func read(_ original: Original) throws');
    if (required) assert(source.includes(current), 'Required immutable background read capability');
    if (source.includes('  func structuredPreviewReader(')) source = once(source, current, '');
  }
  if (name === 'GalaxySSIHealthOriginalsView') {
    const start = '  private func presentImport() {';
    if (required) assert(source.includes(start), 'Required owned import source lifecycle');
    if (source.includes(start)) source = once(source, between(show(approved, file), start, '  private var searchField:'), '');
  }
  if (name === 'GalaxySSIHealthXLSX') {
    const helperStart = '  private struct ArrayRange: Hashable {';
    if (required) assert(source.includes(helperStart), 'Required bounded array range metadata reader');
    if (source.includes(helperStart)) {
      const helper = between(show(approved, file), helperStart, '  private static func column(');
      source = once(source, helper, '');
    }
    const current = between(show(approved, file), '  func previewRows(', '  enum Timestamp {');
    if (required) assert(source.includes(current));
    if (source.includes('  func previewRows(')) source = once(source, current, '');
  }
  for (const [start, end, count, owned] of catchRanges[name] || []) {
    if (owned) continue; // Owned import/preview bodies are already compared and removed above.
    const block = between(source, start, end);
    let normalized = block;
    for (const line of catchLines(file, start, end, count)) {
      const old = line.replace('self.error = true', 'error = true');
      if (required) assert(normalized.includes(line), 'Required qualified catch: ' + start);
      if (normalized.includes(line)) normalized = once(normalized, line, old);
      else assert(normalized.includes(old), 'Known legacy catch assignment: ' + start);
    }
    source = once(source, block, normalized);
  }
  return source;
}
function optional(tool, method, ...args) {
  const file = path.join(__dirname, tool + '.cjs');
  return fs.existsSync(file) ? require(file)[method](...args) : args.at(-1);
}
function validate(file, source) {
  const name = path.basename(file, '.swift');
  if (name === 'GalaxySSIHealthOriginalImportArtifact') { assert.equal(source, show(approved, file)); return; }
  if (['GalaxySSIHealthStructuredOriginal', 'GalaxySSIHealthStructuredOriginalView', 'GalaxySSIHealthStructuredText', 'GalaxySSIHealthStructuredJSON', 'GalaxySSIHealthCSVInput', 'GalaxySSIHealthStructuredInput', 'GalaxySSIHealthJSONPreviewWindow', 'GalaxySSIHealthXLSXPreflight', 'GalaxySSIHealthXLSXSharedFormula', 'GalaxySSIHealthXLSXPreviewNumber', 'GalaxySSIHealthOriginalImportSource', 'GalaxySSIHealthStructuredOriginalTests'].includes(name)) {
    assert.equal(source, show(approved, file)); return;
  }
  source = retained(file, source, true);
  if (['GalaxySSIHealthOriginalStore', 'GalaxySSIHealthRecords'].includes(name))
    source = optional('check-photo-original-retention', 'retained', file, source);
  if (name === 'GalaxySSIHealthOriginalsView') source = optional('check-original-export-resave', 'retained', file, source);
  if (name === 'GalaxySSIHealthPortableBackup') source = optional('check-restore-file-finalization', 'retained', file, source);
  if (name === 'GalaxySSIHealthRecognitionJobs' && source.includes('preparationID')) {
    assert.equal(source, show('9b8cd24a9', file)); source = show(base, file);
  }
  assert.equal(source, show(prior, file), 'No unrelated source changes after explicit companion inverses: ' + file);
}
module.exports = {retained, validate};
if (require.main === module) {
  for (const [name, ranges] of Object.entries(catchRanges)) {
    const file = app + name + '.swift';
    let expected = show('7624c7974', file);
    for (const [start, end, count] of ranges) {
      const block = between(expected, start, end);
      let corrected = block;
      for (const line of catchLines(file, start, end, count))
        corrected = once(corrected, line.replace('self.error = true', 'error = true'), line);
      expected = once(expected, block, corrected);
    }
    assert.equal(expected, show(approved, file), 'Only twelve catch qualifiers change the approved original/table views');
  }
  const own = ['GalaxySSIHealthStructuredOriginal', 'GalaxySSIHealthStructuredOriginalView', 'GalaxySSIHealthStructuredText', 'GalaxySSIHealthStructuredJSON', 'GalaxySSIHealthCSVInput', 'GalaxySSIHealthStructuredInput', 'GalaxySSIHealthJSONPreviewWindow', 'GalaxySSIHealthXLSXPreflight', 'GalaxySSIHealthXLSXSharedFormula', 'GalaxySSIHealthXLSXPreviewNumber', 'GalaxySSIHealthOriginalImportSource', 'GalaxySSIHealthTableSourceView', 'GalaxySSIHealthTableImport', ...Object.keys(pairs)];
  own.push('GalaxySSIHealthOriginalImportArtifact');
  for (const name of own) validate(app + name + '.swift', read(app + name + '.swift'));
  const xlsxFile = app + 'GalaxySSIHealthXLSX.swift';
  const columnBody = (s, declaration) => between(s, declaration, '\n  }\n').slice(declaration.length);
  assert.equal(columnBody(read(xlsxFile), '  static func column(_ reference: String, row: Int) -> Int? {'),
    columnBody(show(prior, xlsxFile), '  private static func column(_ reference: String, row: Int) -> Int? {'),
    'Shared coordinate parser retains prior clinical address behavior');
  assert.equal(once(read(app + 'GalaxySSIHealthStructuredInput.swift'), 'struct GalaxySSIHealthStructuredInput {', 'struct GalaxySSIHealthCSVInput {'),
    show('264f71d08', app + 'GalaxySSIHealthCSVInput.swift'), 'Shared BOM input retains prior CSV input byte/encoding behavior');
  assert.equal(read(app + 'GalaxySSIHealthCSVInput.swift'), 'typealias GalaxySSIHealthCSVInput = GalaxySSIHealthStructuredInput\n');
  const numericKernel = s => s.slice(s.indexOf('  private static func structuralInput('));
  assert.equal(numericKernel(read(app + 'GalaxySSIHealthStructuredJSON.swift')), numericKernel(show('264f71d08', app + 'GalaxySSIHealthStructuredJSON.swift')),
    'Existing lexical/numeric validation kernel is unchanged');
  const storeFile = app + 'GalaxySSIHealthOriginalStore.swift';
  const promotionChecks = source => between(source, '  private func promoteRestoreFile(', '    let length = try handle.offset()');
  assert.equal(promotionChecks(read(storeFile)), promotionChecks(show(prior, storeFile)),
    'Recovery retains all existing regular-file, header identity, AEAD and digest checks before promotion');
  let writer = between(read(storeFile), '  private nonisolated static func writeOriginal(', '  func stageRestore(');
  writer = once(writer, '  private nonisolated static func writeOriginal(_ item: Original, data: Data, to destination: URL,\n                                               key: SymmetricKey, owner: String) throws {',
    '  private func writeOriginal(_ item: Original, data: Data, to destination: URL) throws {\n    let key = try key(create: true)');
  writer = once(writer, 'binding(owner: owner, item.id, "header")', 'binding(item.id, "header")');
  writer = once(writer, 'binding(owner: owner, item.id, item.sha256)', 'binding(item.id, item.sha256)');
  assert.equal(writer, between(show(prior, storeFile), '  private func writeOriginal(', '  func stageRestore('),
    'Detached sealing preserves the exact existing encrypted original wire format');
  let sharedVerifier = between(read(storeFile), '  private nonisolated static func verifiedPayload(', '  func previewRemoval(');
  sharedVerifier = once(sharedVerifier,
    '  private nonisolated static func verifiedPayload(_ file: FileHandle, original: Original,\n                                                 key: SymmetricKey, owner: String) throws -> Data {',
    '  private func verifiedPayload(_ file: FileHandle, original: Original, key: SymmetricKey) throws -> Data {');
  sharedVerifier = once(sharedVerifier, 'binding(owner: owner, original.id, original.sha256)', 'binding(original.id, original.sha256)');
  assert.equal(sharedVerifier, between(show(prior, storeFile), '  private func verifiedPayload(', '  func previewRemoval('),
    'Shared payload verifier preserves exact prior count, AEAD and digest behavior');
  const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthStructuredOriginalTests.swift'; validate(fixture, read(fixture));
  const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
  const filenames = ['GalaxySSIHealthStructuredOriginal.swift', 'GalaxySSIHealthStructuredOriginalView.swift', 'GalaxySSIHealthStructuredText.swift', 'GalaxySSIHealthStructuredJSON.swift', 'GalaxySSIHealthCSVInput.swift', 'GalaxySSIHealthStructuredInput.swift', 'GalaxySSIHealthJSONPreviewWindow.swift', 'GalaxySSIHealthXLSXPreflight.swift', 'GalaxySSIHealthXLSXSharedFormula.swift', 'GalaxySSIHealthXLSXPreviewNumber.swift', 'GalaxySSIHealthOriginalImportSource.swift', 'GalaxySSIHealthStructuredOriginalTests.swift'];
  filenames.push('GalaxySSIHealthOriginalImportArtifact.swift');
  const entries = show(approved, project).split('\n').filter(line => filenames.some(name => line.includes(name)));
  assert.equal(entries.length, 52); for (const line of entries) assert.equal(read(project).split(line).length, 2);
  const resources = app + 'zh-Hans.lproj/Localizable.strings';
  for (const key of ['empty_source', 'json_key', 'json_value', 'preview_unavailable', 'preview_first_rows', 'preview_rows', 'preview_columns']) {
    const lines = s => s.split('\n').filter(l => l.startsWith('"galaxyssi.health.table_source.' + key + '" = '));
    assert.equal(lines(read(resources)).length, 1); assert.deepEqual(lines(read(resources)), lines(show(approved, resources)));
  }
  for (const key of ['reading_import', 'cancel_import', 'import_pending', 'retry_import']) {
    const lines = s => s.split('\n').filter(l => l.startsWith('"galaxyssi.health.originals.' + key + '" = '));
    assert.equal(lines(read(resources)).length, 1); assert.deepEqual(lines(read(resources)), lines(show(approved, resources)));
  }
  const mutations = [
    ['GalaxySSIHealthOriginalStore', 'guard existing != nil || before == nil', 'guard true'],
    ['GalaxySSIHealthOriginalStore', 'guard before == after', 'guard true'],
    ['GalaxySSIHealthOriginalStore', 'guard prepared.owner == owner, prepared.dataset == restoreRecordsFile, prepared.root == (try directory())', 'guard true'],
    ['GalaxySSIHealthOriginalStore', 'indexed.contains(existing)', 'true'],
    ['GalaxySSIHealthOriginalStore', 'try GalaxySSIHealthOriginalImportArtifact.optionalStamp(destination) == prepared.previous', 'true'],
    ['GalaxySSIHealthOriginalStore', 'try GalaxySSIHealthOriginalImportArtifact.stamp(candidate) == prepared.sealed', 'true'],
    ['GalaxySSIHealthOriginalStore', 'guard try readHeader(handle, id: item.id, key: key(create: false)) == item', 'guard true'],
    ['GalaxySSIHealthOriginalStore', 'catch { return .pendingFiles }', 'catch { return .stored }'],
    ['GalaxySSIHealthOriginalStore', 'try Self.promoteVerifiedFile(entry, to: url(id))', '// promotion removed'],
    ['GalaxySSIHealthOriginalStore', 'try Self.promoteVerifiedFile(staged, to: destination)', '// promotion removed'],
    ['GalaxySSIHealthOriginalStore', 'Darwin.rename(from, to) == 0', 'true'],
    ['GalaxySSIHealthOriginalStore', 'setAttributes([.protectionKey: FileProtectionType.complete]', 'setAttributes([.protectionKey: FileProtectionType.none]'],
    ['GalaxySSIHealthOriginalStore', 'guard expected == nil || original == expected', 'guard true'],
    ['GalaxySSIHealthOriginalStore', 'try Self.promoteVerifiedFile(entry, to: url(id))', 'try FileManager.default.copyItem(at: entry, to: url(id))'],
    ['GalaxySSIHealthOriginalImportArtifact', 'LOCK_EX | LOCK_NB', 'LOCK_EX'],
    ['GalaxySSIHealthOriginalImportArtifact', 'values.isSymbolicLink != true', 'true'],
    ['GalaxySSIHealthOriginalImportArtifact', 'O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW', 'O_CREAT | O_RDWR'],
    ['GalaxySSIHealthOriginalImportSource', 'return try GalaxySSIHealthOriginalStore.prepareImportInput(data, name: url.lastPathComponent)', 'fatalError("Missing background classification")'],
    ['GalaxySSIHealthOriginalsView', 'Task.detached(priority: .userInitiated) { try plan.prepare() }', 'Task(priority: .userInitiated) { try plan.prepare() }'],
    ['GalaxySSIHealthOriginalsView', 'onCancel: { preparation.cancel() }', 'onCancel: {}'],
    ['GalaxySSIHealthOriginalsView', 'defer { prepared.discard() }', '// artifact cleanup removed'],
    ['GalaxySSIHealthOriginalsView', 'case .pendingFiles: importFinalizationPending = true', 'case .pendingFiles: reload()'],
    ['GalaxySSIHealthOriginalsView', 'UIApplication.shared.isProtectedDataAvailable &&', 'true &&'],
    ['GalaxySSIHealthOriginalsView', 'UIApplication.protectedDataWillBecomeUnavailableNotification', 'UIApplication.didBecomeActiveNotification'],
    ['GalaxySSIHealthOriginalImportSource', 'self.owner == owner && self.dataset == dataset && self.root == root', 'true'],
    ['GalaxySSIHealthOriginalImportSource', 'guard url.isFileURL', 'guard true'],
    ['GalaxySSIHealthOriginalImportSource', 'min(64 * 1024, budget + 1 - data.count)', '64 * 1024'],
    ['GalaxySSIHealthOriginalImportSource', '!data.isEmpty, data.count <= budget', '!data.isEmpty'],
    ['GalaxySSIHealthOriginalImportSource', 'while data.count <= budget', 'if data.count <= budget'],
    ['GalaxySSIHealthOriginalImportSource', 'try Task.checkCancellation()', '// cancellation removed'],
    ['GalaxySSIHealthOriginalImportSource', 'defer { if scoped { url.stopAccessingSecurityScopedResource() } }', '// scope release removed'],
    ['GalaxySSIHealthOriginalsView', 'capturedImportScope == importScope', 'true'],
    ['GalaxySSIHealthOriginalsView', 'guard ownsImport(request) else', 'guard true else'],
    ['GalaxySSIHealthOriginalsView', 'onCancel: { worker.cancel() }', 'onCancel: {}'],
    ['GalaxySSIHealthOriginalsView', '.onDisappear(perform: cancelImport)', '.onDisappear {}'],
    ['GalaxySSIHealthOriginalsView', 'importRequest == request && scene == .active', 'scene == .active'],
    ['GalaxySSIHealthOriginalsView', 'if importRequest == request { importRequest = nil }', 'importRequest = nil'],
    ['GalaxySSIHealthOriginalsView', 'Task.detached(priority: .userInitiated) { try GalaxySSIHealthOriginalImportSource.read(url) }', 'Task(priority: .userInitiated) { try GalaxySSIHealthOriginalImportSource.read(url) }'],
    ['GalaxySSIHealthOriginalsView', 'if ownsImport(request), !Task.isCancelled { self.error = true }', 'self.error = true'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly { previewValue = "" }', 'previewValue = ""'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, type == "n"', 'if type == "n"'],
    ['GalaxySSIHealthXLSX', 'previewValue = rendered', 'previewValue = text'],
    ['GalaxySSIHealthXLSX', 'if let rendered = try GalaxySSIHealthXLSXPreviewNumber.render(text) { previewValue = rendered }', 'if let rendered = try GalaxySSIHealthXLSXPreviewNumber.render(text) { previewValue = rendered } else { previewValue = "" }'],
    ['GalaxySSIHealthXLSX', 'type == "b" || type == "n"', 'type == "b"'],
    ['GalaxySSIHealthXLSXPreviewNumber', 'Int32(exactly: scale)', 'Int64(exactly: scale)'],
    ['GalaxySSIHealthXLSXPreviewNumber', 'let parsed = Int32(', 'let parsed = Int64('],
    ['GalaxySSIHealthXLSXPreviewNumber', 'adjusted >= -6', 'adjusted >= -7'],
    ['GalaxySSIHealthXLSXPreviewNumber', ' && coefficient != "0"', ''],
    ['GalaxySSIHealthXLSXPreviewNumber', 'scalar.properties.numericType == .decimal', 'scalar.properties.numericType != nil'],
    ['GalaxySSIHealthXLSXPreviewNumber', 'mantissa + "E"', 'mantissa + "e"'],
    ['GalaxySSIHealthXLSXPreviewNumber', 'try Task.checkCancellation()', '// cancellation removed'],
    ['GalaxySSIHealthXLSXPreviewNumber', 'let coefficient = digits.isEmpty ? "0" : String(digits)', 'let coefficient = "0"'],
    ['GalaxySSIHealthXLSX', 'sharedFormulas.count < 21 * 256', 'true'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, let shared = pendingShared', 'if let shared = pendingShared'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly { pendingShared = nil }', '// reset removed'],
    ['GalaxySSIHealthXLSX', 'attrs["t"] == "shared"', 'attrs["t"] != "shared"'],
    ['GalaxySSIHealthXLSX', 'pendingShared = (index, attrs["ref"] != nil)', 'pendingShared = (index, true)'],
    ['GalaxySSIHealthXLSX', 'let base = sharedFormulas[shared.index]', 'let base = sharedFormulas[.missing]'],
    ['GalaxySSIHealthXLSX', 'expression: expression, row: row, column: column', 'expression: expression, row: 1, column: 0'],
    ['GalaxySSIHealthXLSXSharedFormula', 'if unit == 34 { quoted.toggle() }', 'if false { quoted.toggle() }'],
    ['GalaxySSIHealthXLSXSharedFormula', 'row - base.row, columns: column - base.column', 'row, columns: column'],
    ['GalaxySSIHealthXLSXSharedFormula', 'fixedRow ? 0 : rows', 'rows'],
    ['GalaxySSIHealthXLSXSharedFormula', 'fixedColumn ? 0 : columns', 'columns'],
    ['GalaxySSIHealthXLSXSharedFormula', 'try Task.checkCancellation()', '// cancellation removed'],
    ['GalaxySSIHealthXLSXSharedFormula', '(1...1_048_576).contains(row), (0..<18_278).contains(column)', 'true'],
    ['GalaxySSIHealthXLSX', 'maxSplits: 1, omittingEmptySubsequences: false', 'maxSplits: Int.max, omittingEmptySubsequences: false'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, type != "s", type != "inlineStr", !formula || expression.isEmpty', 'if true, !formula || expression.isEmpty'],
    ['GalaxySSIHealthXLSX', 'type != "inlineStr", !formula || expression.isEmpty', 'type != "inlineStr", true'],
    ['GalaxySSIHealthXLSX', 'expression = inherited; formula = true; inheritedArray = true', 'expression = inherited; formula = true; inheritedArray = false'],
    ['GalaxySSIHealthXLSX', 'arrayFormulas.count < 21 * 256', 'true'],
    ['GalaxySSIHealthXLSX', 'arrayFormulas[range] = expression', 'arrayFormulas[range] = ""'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly { pendingArrayRange = nil }', '// reset removed'],
    ['GalaxySSIHealthXLSX', 'attrs["t"] == "array", let reference', 'let reference'],
    ['GalaxySSIHealthXLSX', 'first.row <= last.row, first.column <= last.column', 'true'],
    ['GalaxySSIHealthXLSX', '(firstRow...lastRow).contains(row)', '(firstRow..<lastRow).contains(row)'],
    ['GalaxySSIHealthXLSX', '(firstColumn...lastColumn).contains(column)', '(firstColumn..<lastColumn).contains(column)'],
    ['GalaxySSIHealthXLSX', '(1...1_048_576).contains(row)', '(1...Int.max).contains(row)'],
    ['GalaxySSIHealthXLSX', 'raw[letters].uppercased()', 'String(raw[letters])'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly { sharedValueSeen = false }', 'if sampleOnly { sharedValueSeen = true }'],
    ['GalaxySSIHealthXLSX', 'if type == "s", sharedValueSeen { collecting = false; return }', 'if false { collecting = false; return }'],
    ['GalaxySSIHealthXLSX', 'if type == "s" { sharedValueSeen = true }', 'if type == "s" { sharedValueSeen = false }'],
    ['GalaxySSIHealthXLSX', '          text = ""\n', '          // value reset removed\n'],
    ['GalaxySSIHealthXLSX', 'text = ""; inlineDepth = 1', 'inlineDepth = 1'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly {\n          if type == "s", sharedValueSeen', 'if true {\n          if type == "s", sharedValueSeen'],
    ['GalaxySSIHealthXLSX', 'if !sampleOnly || type != "s"', 'if true'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly { expression = "" }', 'if false { expression = "" }'],
    ['GalaxySSIHealthXLSX', 'if formula, !sampleOnly || type == "inlineStr" || !expression.isEmpty || inheritedArray', 'if formula'],
    ['GalaxySSIHealthXLSX', 'if formula, !sampleOnly || type == "inlineStr" || !expression.isEmpty || inheritedArray', 'if formula, type == "inlineStr" || !expression.isEmpty || inheritedArray'],
    ['GalaxySSIHealthXLSX', 'if formula, !sampleOnly || type == "inlineStr" || !expression.isEmpty || inheritedArray', 'if formula, !sampleOnly || !expression.isEmpty || inheritedArray'],
    ['GalaxySSIHealthXLSX', 'formula = true; collectingFormula = true', 'formula = true; collectingFormula = false'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, !["n", "b", "e", "str", "s", "inlineStr"].contains(type)', 'if !["n", "b", "e", "str", "s", "inlineStr"].contains(type)'],
    ['GalaxySSIHealthXLSX', '"e", "str", "s", "inlineStr"].contains(type)', '"e", "str", "s", "inlineStr", "d"].contains(type)'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, inlineDepth > 0 { inlineDepth += 1; return }', 'if false { inlineDepth += 1; return }'],
    ['GalaxySSIHealthXLSX', 'inlineDepth -= 1', 'inlineDepth = 0'],
    ['GalaxySSIHealthXLSX', 'if inlineDepth == 0 { collecting = false }', 'collecting = false'],
    ['GalaxySSIHealthXLSX', 'case "is" where sampleOnly && type == "inlineStr"', 'case "is" where type == "inlineStr"'],
    ['GalaxySSIHealthXLSX', 'if !sampleOnly || type != "inlineStr"', 'if true'],
    ['GalaxySSIHealthXLSX', 'case "t" where type == "inlineStr" && !sampleOnly', 'case "t" where type == "inlineStr"'],
    ['GalaxySSIHealthXLSX', 'sampleOnly ? text : GalaxySSIHealthXLSXExport.decodeCellEscapes(text)', 'GalaxySSIHealthXLSXExport.decodeCellEscapes(text)'],
    ['GalaxySSIHealthXLSX', '? "" : strings[index]', '? "" : GalaxySSIHealthXLSXExport.decodeCellEscapes(strings[index])'],
    ['GalaxySSIHealthXLSX', 'missingSharedStrings: parts["xl/sharedStrings.xml"] == nil', 'missingSharedStrings: true'],
    ['GalaxySSIHealthXLSX', 'let reference = Int32(text)', 'let reference = Int64(text)'],
    ['GalaxySSIHealthXLSX', 'missingSharedStrings || reference >= 0', 'true'],
    ['GalaxySSIHealthXLSX', 'missingSharedStrings || !strings.indices.contains(index) ? ""', 'false ? ""'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, type == "s", text.isEmpty', 'if type == "s", text.isEmpty'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, type == "s", text.isEmpty', 'if sampleOnly, type == "s", text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty'],
    ['GalaxySSIHealthXLSX', 'strings.indices.contains(index)', 'index >= 0'],
    ['GalaxySSIHealthXLSX', 'guard let index = Int(text)', 'guard let index = Int(text.isEmpty ? "0" : text)'],
    ['GalaxySSIHealthStructuredOriginal', 'data.count <= budget', 'true'],
    ['GalaxySSIHealthStructuredJSON', 'JSONSerialization.jsonObject(with: masked, options: [.fragmentsAllowed])', 'String(data: masked, encoding: .utf8)'],
    ['GalaxySSIHealthStructuredOriginal', 'limit: 21', 'limit: 1000'],
    ['GalaxySSIHealthStructuredOriginal', 'rowLimit: 20, cellLimit: 512', 'rowLimit: 30, cellLimit: 8192'],
    ['GalaxySSIHealthStructuredOriginalView', 'request == token, !Task.isCancelled', 'true'],
    ['GalaxySSIHealthStructuredOriginalView', 'store.owner == owner, store.restoreRecordsFile == dataset', 'true'],
    ['GalaxySSIHealthStructuredOriginalView', 'try store.validateOriginalSelection([original])', '// removed'],
    ['GalaxySSIHealthStructuredOriginalView', 'onCancel: { worker.cancel() }', 'onCancel: {}'],
    ['GalaxySSIHealthStructuredOriginalView', 'enabled = false', 'enabled = true'],
    ['GalaxySSIHealthStructuredOriginalView', '.onDisappear(perform: invalidate)', '.onDisappear {}'],
    ['GalaxySSIHealthStructuredText', 'guard text.utf16.count > limit', 'guard text.count > limit'],
    ['GalaxySSIHealthOriginalStore', 'format(of: data, fileExtension: item.fileExtension)', 'format(of: data)'],
    ['GalaxySSIHealthOriginalStore', 'item.kind.isReport && !removed.contains(item.id)', '!removed.contains(item.id)'],
    ['GalaxySSIHealthOriginalsView', ' + GalaxySSIHealthStructuredOriginal.contentTypes', ''],
    ['GalaxySSIHealthRecords', 'guard original.kind.isReport,', 'guard'],
    ['GalaxySSIHealthRecognitionJobs', 'guard kind.isReport else { throw GalaxySSIHealthRecords.Failure.invalid }', '// removed'],
    ['GalaxySSIHealthPortableBackup', 'GalaxySSIHealthStructuredOriginal.extensions.contains(entry.manifest.fileExtension)', 'true'],
    ['GalaxySSIHealthTableImport', 'if sampleOnly, rows.count == 21', 'if rows.count == 21'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly, rows.count == 21', 'if rows.count == 21'],
    ['GalaxySSIHealthXLSX', 'if !parser.sampleComplete { throw error }', '/* swallow every error */'],
    ['GalaxySSIHealthLinkedExport', '!original.kind.isReport || ', ''],
    ['GalaxySSIHealthStructuredText', '2 * 1024 * 1024', '64 * 1024 * 1024'],
    ['GalaxySSIHealthStructuredText', 'text.data(using: encoding) == payload', 'true'],
    ['GalaxySSIHealthStructuredText', 'encoding = .utf16BigEndian', 'encoding = .utf8'],
    ['GalaxySSIHealthStructuredOriginal', '[UInt8(44), 59, 9]', '[UInt8(44)]'],
    ['GalaxySSIHealthStructuredOriginal', 'selected.allSatisfy({ $0.count <= 256 })', 'true'],
    ['GalaxySSIHealthStructuredOriginal', '!exceededProbeLimit || selected.contains(where: { $0.count > 1 })', 'true'],
    ['GalaxySSIHealthStructuredOriginal', 'fields.prefix(6)', 'fields.prefix(60)'],
    ['GalaxySSIHealthStructuredOriginal', 'if nested { limited = true;', 'if false { limited = true;'],
    ['GalaxySSIHealthStructuredOriginal', 'contentLimited: contentLimited', 'contentLimited: false'],
    ['GalaxySSIHealthStructuredOriginal', 'let encoder = JSONEncoder()', 'let encoder = JSONEncoder(); encoder.outputFormatting = [.withoutEscapingSlashes]'],
    ['GalaxySSIHealthTableImport', '!sampleOnly || value.utf16.count <= GalaxySSIHealthStructuredText.maximumCellUnits', 'true'],
    ['GalaxySSIHealthTableImport', 'input.cursor - lastCancellationCheck >= 4096', 'input.cursor.isMultiple(of: 4096)'],
    ['GalaxySSIHealthXLSX', 'name.utf16.count > 200', 'name.count > 200'],
    ['GalaxySSIHealthStructuredOriginal', 'GalaxySSIHealthJSONPreviewWindow.read(data)', 'GalaxySSIHealthJSONPreviewWindow.Sample(text: "[]", more: false)'],
    ['GalaxySSIHealthStructuredOriginal', 'if text.isEmpty { rows = []', 'if false { rows = []'],
    ['GalaxySSIHealthStructuredJSON', 'trimmingCharacters(in: whitespace)', 'trimmingCharacters(in: .whitespacesAndNewlines)'],
    ['GalaxySSIHealthStructuredJSON', 'if text.isEmpty { return text }', 'if false { return text }'],
    ['GalaxySSIHealthStructuredJSON', 'maximumBytes * 4', 'maximumBytes * 64'],
    ['GalaxySSIHealthStructuredJSON', 'validNumber(token)', 'true'],
    ['GalaxySSIHealthStructuredJSON', 'digits.count == 1 || digits.first != 48', 'true'],
    ['GalaxySSIHealthStructuredJSON', '[1-9]', '[0-9]'],
    ['GalaxySSIHealthStructuredJSON', 'result.append(contentsOf: "null".utf8)', 'result.append(contentsOf: String(reflecting: "key").utf8)'],
    ['GalaxySSIHealthStructuredJSON', 'previous == 44', 'false'],
    ['GalaxySSIHealthStructuredJSON', 'guard byte >= 32', 'guard true'],
    ['GalaxySSIHealthStructuredJSON', '    return text\n  }', '    return String(decoding: masked, as: UTF8.self)\n  }'],
    ['GalaxySSIHealthStructuredJSON', 'try Task.checkCancellation()', '// cancellation removed'],
    ['GalaxySSIHealthOriginalStore', '      return (.structured, fileExtension)', '      _ = try GalaxySSIHealthStructuredOriginal.read(data, fileExtension: fileExtension)\n      return (.structured, fileExtension)'],
    ['GalaxySSIHealthOriginalStore', '    guard (1...Self.maximumBytes(for: item.kind)).contains(data.count) else { throw Failure.limit }\n', ''],
    ['GalaxySSIHealthOriginalStore', 'item.sha256 == digest(data)', 'true'],
    ['GalaxySSIHealthOriginalStore', 'item.bytes == data.count', 'true'],
    ['GalaxySSIHealthOriginalStore', 'item.kind == kind', 'true'],
    ['GalaxySSIHealthOriginalStore', 'item.fileExtension == ext', 'true'],
    ['GalaxySSIHealthOriginalStore', 'GalaxySSIHealthStructuredOriginal.extensions.contains(fileExtension)', 'true'],
    ['GalaxySSIHealthStructuredOriginalView', 't("preview_unavailable", "Preview unavailable.")', 't("unavailable", "The original or its preview is unavailable.")'],
    ['GalaxySSIHealthStructuredInput', 'Array(data.prefix(budget))', 'Array(data)'],
    ['GalaxySSIHealthStructuredInput', 'truncated = data.count > bytes.count', 'truncated = false'],
    ['GalaxySSIHealthStructuredInput', 'if truncated { throw GalaxySSIHealthTableImport.Failure.limit }', 'if truncated { return nil }'],
    ['GalaxySSIHealthStructuredInput', 'cursor + width <= bytes.count', 'true'],
    ['GalaxySSIHealthStructuredInput', 'Array(value.utf8) == field', 'true'],
    ['GalaxySSIHealthStructuredInput', 'Array(value.utf16) == units', 'true'],
    ['GalaxySSIHealthStructuredInput', 'width = 2; littleEndian = true', 'width = 2; littleEndian = false'],
    ['GalaxySSIHealthStructuredInput', 'budget <= GalaxySSIHealthStructuredText.maximumBytes', 'true'],
    ['GalaxySSIHealthTableImport', 'if sampleOnly, rows.count == 21 { return rows }', 'if sampleOnly, rows.count == 20 { return rows }'],
    ['GalaxySSIHealthTableImport', 'let sourceLimit = sampleOnly ? GalaxySSIHealthOriginalStore.maximumStructuredFileBytes : maximumBytes', 'let sourceLimit = budget'],
    ['GalaxySSIHealthTableImport', 'guard String(data: data, encoding: .utf8) != nil', 'guard true'],
    ['GalaxySSIHealthStructuredOriginal', 'case "csv": budget = GalaxySSIHealthOriginalStore.maximumStructuredFileBytes', 'case "csv": budget = GalaxySSIHealthStructuredText.maximumBytes'],
    ['GalaxySSIHealthXLSX', 'maximumPreviewBytes = 64 * 1024 * 1024', 'maximumPreviewBytes = 512 * 1024 * 1024'],
    ['GalaxySSIHealthXLSX', 'originalPreview ? Self.maximumPreviewBytes : GalaxySSIHealthTableImport.maximumBytes', 'Self.maximumPreviewBytes'],
    ['GalaxySSIHealthXLSX', 'sheets.count <= (originalPreview ? 256 : 64)', 'sheets.count <= 1024'],
    ['GalaxySSIHealthXLSX', 'sheets.count < (originalPreview ? 256 : 64)', 'sheets.count < 256'],
    ['GalaxySSIHealthXLSX', 'if sampleOnly || !cells.isEmpty || !formulas.isEmpty', 'if !cells.isEmpty || !formulas.isEmpty'],
    ['GalaxySSIHealthXLSX', 'type != "e" || sampleOnly', 'type != "e"'],
    ['GalaxySSIHealthXLSX', 'next < (sampleOnly ? 256 : 64)', 'next < (sampleOnly ? 16_384 : 64)'],
    ['GalaxySSIHealthStructuredOriginal', 'cellLimit: 512, formulaOnly: true', 'cellLimit: 512, formulaOnly: false'],
    ['GalaxySSIHealthStructuredOriginal', 'case "xlsx": budget = GalaxySSIHealthXLSX.maximumPreviewBytes', 'case "xlsx": budget = GalaxySSIHealthTableImport.maximumBytes'],
    ['GalaxySSIHealthTableSourceView', 'formulaOnly: Bool = false', 'formulaOnly: Bool = true'],
    ['GalaxySSIHealthTableSourceView', 'formulaOnly || !formula.isEmpty', '!formula.isEmpty'],
    ['GalaxySSIHealthTableSourceView', 'formulaOnly || cached.isEmpty', 'cached.isEmpty'],
    ['GalaxySSIHealthTableSourceView', 'if formulaOnly, let formula = row.formulaText[column]', 'if false, let formula = row.formulaText[column]'],
    ['GalaxySSIHealthOriginalStore', 'maximumFileBytes = 16 * 1024 * 1024', 'maximumFileBytes = 64 * 1024 * 1024'],
    ['GalaxySSIHealthOriginalStore', 'maximumStructuredFileBytes = 64 * 1024 * 1024', 'maximumStructuredFileBytes = 128 * 1024 * 1024'],
    ['GalaxySSIHealthOriginalStore', 'kind == .structured ? maximumStructuredFileBytes : maximumFileBytes', 'maximumStructuredFileBytes'],
    ['GalaxySSIHealthOriginalStore', '    guard data.count <= Self.maximumBytes(for: kind) else { throw Failure.limit }\n', ''],
    ['GalaxySSIHealthOriginalStore', 'allowsStructured: Bool = false', 'allowsStructured: Bool = true'],
    ['GalaxySSIHealthOriginalStore', 'allowsStructured && GalaxySSIHealthStructuredOriginal.extensions.contains(url.pathExtension.lowercased())', 'allowsStructured'],
    ['GalaxySSIHealthOriginalStore', 'try store(readImport(url, allowsStructured: true)', 'try store(readImport(url, allowsStructured: false)'],
    ['GalaxySSIHealthOriginalStore', 'item.id == id, (1...Self.maximumBytes(for: item.kind)).contains(item.bytes)', 'item.id == id, (1...Self.maximumFileBytes).contains(item.bytes)'],
    ['GalaxySSIHealthOriginalStore', 'Self.maximumBytes(for: original.kind) + Self.maximumHeaderBytes + 32', 'Self.maximumFileBytes + Self.maximumHeaderBytes + 32'],
    ['GalaxySSIHealthOriginalStore', 'guard !data.isEmpty, data.count <= Self.maximumStructuredFileBytes', 'guard !data.isEmpty'],
    ['GalaxySSIHealthPortableBackup', 'maximumFileBytes = 96 * 1024 * 1024', 'maximumFileBytes = 48 * 1024 * 1024'],
    ['GalaxySSIHealthPortableBackup', 'maximumSourceBytes = 64 * 1024 * 1024', 'maximumSourceBytes = 32 * 1024 * 1024'],
    ['GalaxySSIHealthPortableBackup', 'maximumBytes(for: entry.manifest.kind)', 'maximumFileBytes'],
    ['GalaxySSIHealthPortableBackup', 'maximumBytes(for: entry.manifest.kind)', 'maximumStructuredFileBytes'],
    ['GalaxySSIHealthOriginalStore', 'guard original.kind == .structured else { throw Failure.invalid }', 'guard true else { throw Failure.invalid }'],
    ['GalaxySSIHealthOriginalStore', '    try validateOriginalSelection([original])\n', ''],
    ['GalaxySSIHealthOriginalStore', 'readHeader(handle, id: original.id, key: key, owner: owner) == original', 'readHeader(handle, id: original.id, key: key, owner: owner).id == original.id'],
    ['GalaxySSIHealthOriginalStore', '      try Task.checkCancellation()\n      let handle = try FileHandle(forReadingFrom: file)', '      let handle = try FileHandle(forReadingFrom: file)'],
    ['GalaxySSIHealthOriginalStore', 'verifiedPayload(handle, original: original, key: key, owner: owner)\n      try Task.checkCancellation()', 'verifiedPayload(handle, original: original, key: key, owner: owner)'],
    ['GalaxySSIHealthOriginalStore', 'binding(owner: owner, original.id, original.sha256)', 'binding(owner: owner, original.id, "header")'],
    ['GalaxySSIHealthOriginalStore', 'Self.digest(data) == original.sha256', 'true'],
    ['GalaxySSIHealthOriginalStore', '    try Self.verifiedPayload(file, original: original, key: key, owner: owner)', '    Data()'],
    ['GalaxySSIHealthStructuredOriginalView', 'let reader = try store.structuredPreviewReader(expected)', 'let data = try store.read(expected); let reader = try store.structuredPreviewReader(expected)'],
    ['GalaxySSIHealthStructuredOriginalView', 'let data = try reader.read()', 'let data = Data()'],
    ['GalaxySSIHealthStructuredOriginalView', 'original == expected, store.owner == owner', 'store.owner == owner'],
    ['GalaxySSIHealthStructuredOriginalView', 'scene == .active,\n         original == expected, store.owner == owner, store.restoreRecordsFile == dataset { failed = true }', 'scene == .active { failed = true }'],
    ['GalaxySSIHealthStructuredOriginal', 'case "json": budget = GalaxySSIHealthOriginalStore.maximumStructuredFileBytes', 'case "json": budget = GalaxySSIHealthStructuredText.maximumBytes'],
    ['GalaxySSIHealthStructuredOriginal', 'moreRows = window.more', 'moreRows = false'],
    ['GalaxySSIHealthStructuredOriginal', 'rows.prefix(20).map(\\.count)', 'rows.map(\\.count)'],
    ['GalaxySSIHealthStructuredOriginal', 'layout = text.first == "{" ? .jsonObject : .jsonValues', 'layout = .table'],
    ['GalaxySSIHealthTableSourceView', 'self.moreRows = hasMoreRows', 'self.moreRows = false'],
    ['GalaxySSIHealthTableSourceView', 'columnsClipped = table.headers.count > 12', 'columnsClipped = false'],
    ['GalaxySSIHealthTableSourceView', 'case .jsonValues: return 260', 'case .jsonValues: return 132'],
    ['GalaxySSIHealthStructuredJSON', 'maximumBytes * 2', 'maximumBytes * 64'],
    ['GalaxySSIHealthJSONPreviewWindow', 'items == 20', 'items == 30'],
    ['GalaxySSIHealthJSONPreviewWindow', 'try lookahead(keys: root == 123)', '// lookahead removed'],
    ['GalaxySSIHealthJSONPreviewWindow', 'Sample(text: try GalaxySSIHealthStructuredJSON.validatedText(text), more: more)', 'Sample(text: text, more: more)'],
    ['GalaxySSIHealthJSONPreviewWindow', 'guard Self.whitespace(tail)', 'guard true'],
    ['GalaxySSIHealthJSONPreviewWindow', 'guard first == 34', 'guard true'],
    ['GalaxySSIHealthJSONPreviewWindow', 'if first == 123 || first == 91', 'if true'],
    ['GalaxySSIHealthJSONPreviewWindow', '_ = try GalaxySSIHealthStructuredJSON.validatedText(input.decoded(bytes))', '// token validation removed'],
    ['GalaxySSIHealthJSONPreviewWindow', 'budget: GalaxySSIHealthStructuredText.maximumBytes', 'budget: GalaxySSIHealthOriginalStore.maximumStructuredFileBytes'],
    ['GalaxySSIHealthJSONPreviewWindow', 'data.count <= GalaxySSIHealthOriginalStore.maximumStructuredFileBytes', 'true'],
    ['GalaxySSIHealthJSONPreviewWindow', 'try Task.checkCancellation()', '// cancellation removed'],
    ['GalaxySSIHealthJSONPreviewWindow', 'root != 123 && root != 91', 'false'],
    ['GalaxySSIHealthXLSX', 'if originalPreview { parts = try GalaxySSIHealthXLSXPreflight.parts(data) }', 'if originalPreview { parts = try AgentOfficeDocumentExtractor.readXlsxParts(data) }'],
    ['GalaxySSIHealthXLSXPreflight', 'maximumMetadataBytes = 4 * 1024 * 1024', 'maximumMetadataBytes = 64 * 1024 * 1024'],
    ['GalaxySSIHealthXLSXPreflight', 'maximumEntries: 10_000', 'maximumEntries: 500'],
    ['GalaxySSIHealthXLSXPreflight', 'maximumExpandedBytes: Int64(GalaxySSIHealthXLSX.maximumPreviewBytes)', 'maximumExpandedBytes: 128 * 1024 * 1024'],
    ['GalaxySSIHealthXLSXPreflight', 'packagePaths: true', 'packagePaths: false'],
    ['GalaxySSIHealthXLSXPreflight', 'checkCancellation: { try Task.checkCancellation() }', 'checkCancellation: {}'],
    ['GalaxySSIHealthXLSXPreflight', '!lower.hasSuffix("vbaproject.bin")', 'true'],
    ['GalaxySSIHealthXLSXPreflight', 'try AgentOfficeDocumentExtractor.parseXML(content, delegate: part)', '/* XML skipped */'],
    ['GalaxySSIHealthXLSXPreflight', 'range(of: "macroEnabled", options: .caseInsensitive) != nil', 'range(of: "macroEnabled", options: .caseInsensitive) == nil'],
    ['GalaxySSIHealthXLSXPreflight', 'bytes > GalaxySSIHealthXLSXPreflight.maximumMetadataBytes', 'false'],
    ['GalaxySSIHealthXLSXPreflight', 'next <= 1_048_576', 'true'],
    ['GalaxySSIHealthXLSXPreflight', 'next < 256', 'next < 16_384'],
    ['GalaxySSIHealthXLSXPreflight', 'units <= 65_536 - textUnits', 'true'],
    ['GalaxySSIHealthXLSXPreflight', 'Task.isCancelled || failure != nil', 'false'],
    ['GalaxySSIHealthXLSXPreflight', 'if let failure = part.failure { throw failure }', '/* failure ignored */'],
    ['AgentDesktopArtifactActionModels', 'maximumEntries: Int = maximumArchiveEntries', 'maximumEntries: Int = 10_000'],
    ['AgentDesktopArtifactActionModels', 'maximumExpandedBytes: Int64 = maximumExtractedBytes', 'maximumExpandedBytes: Int64 = 64 * 1024 * 1024'],
    ['AgentDesktopArtifactActionModels', 'packagePaths: Bool = false', 'packagePaths: Bool = true'],
    ['AgentDesktopArtifactActionModels', 'entries.reduce(Int64(0), { $0 + $1.sizeBytes }) <= maximumExpandedBytes', 'true'],
    ['AgentDesktopArtifactActionModels', 'crc32(content) == entry.crc32', 'true'],
    ['AgentDesktopArtifactActionModels', 'seen.insert(cleanPath).inserted', 'true'],
    ['AgentDesktopArtifactActionModels', 'Int64(content.count) == entry.sizeBytes', 'true'],
    ['AgentDesktopArtifactActionModels', '!rawPath.contains("\\\\")', 'true'],
    ['AgentDesktopArtifactActionModels', 'try checkCancellation()\n      let bytes', 'let bytes'],
    ['GalaxySSIHealthXLSX', 'StringsXML(originalPreview: originalPreview)', 'StringsXML(originalPreview: true)'],
    ['GalaxySSIHealthXLSX', 'if !sampleOnly, expression.utf8.count > 8_192', 'if expression.utf8.count > 8_192'],
    ['GalaxySSIHealthXLSX', 'if !sampleOnly, text.utf8.count > 8_192', 'if text.utf8.count > 8_192'],
    ['GalaxySSIHealthXLSX', 'if !originalPreview, current.utf8.count > 8_192', 'if current.utf8.count > 8_192'],
    ['GalaxySSIHealthXLSX', 'guard originalPreview || values.count < 32_000', 'guard values.count < 32_000'],
    ['GalaxySSIHealthXLSX', 'private var phoneticDepth = 0\n  init(originalPreview: Bool = false)', 'private var phoneticDepth = 0\n  init(originalPreview: Bool = true)'],
    ['GalaxySSIHealthXLSX', 'if tag(name) == "rPh"', 'if false'],
    ['GalaxySSIHealthXLSX', 'guard collecting, !originalPreview || phoneticDepth == 0', 'guard collecting'],
    ['GalaxySSIHealthXLSX', 'guard originalPreview else { return }', 'guard true else { return }'],
    ['GalaxySSIHealthXLSX', 'guard sampleOnly else { return }', 'guard true else { return }'],
    ['GalaxySSIHealthXLSX', 'self.parser(parser, foundCharacters: value)', '/* CDATA dropped */'],
    ['GalaxySSIHealthXLSX', 'text == "1" ? "true"', 'text == "1" ? "1"'],
    ['GalaxySSIHealthXLSX', 'else if text == "0" || text == "1"', 'else if true'],
    ['GalaxySSIHealthXLSX', 'if originalPreview, Task.isCancelled', 'if false']
  ];
  for (const [name, ranges] of Object.entries(catchRanges)) {
    const file = app + name + '.swift', source = read(file);
    for (const [start, end, count] of ranges) {
      const block = between(source, start, end);
      for (const line of catchLines(file, start, end, count)) {
        const changed = once(block, line, line.replace('self.error = true', 'error = true'));
        mutations.push([name, block, changed]);
      }
    }
  }
  for (const [name, from, to] of mutations) {
    const file = app + name + '.swift', s = read(file); assert(s.includes(from), from);
    assert.throws(() => validate(file, s.replace(from, to)), undefined, from);
  }
  const android = show('69c58da3a', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthStructuredPreview.kt');
  const parser = show('69c58da3a', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthTableParser.kt');
  assert(android.includes('TEXT_BUDGET = 2 * 1024 * 1024') && android.includes('sample.size < 6'));
  assert(parser.includes("setDelimiterDetectionEnabled(true, ',', ';', '\\t')") && parser.includes('Charsets.UTF_16LE'));
  const importer = between(show('69c58da3a', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthOriginalStore.kt'),
    '    @Synchronized fun importOriginal(', '    private fun mapImport(');
  assert(importer.includes('newEncryptingStream') && importer.includes('require(total > 0)'));
  assert(!importer.includes('HealthTableParser') && !importer.includes('HealthStructuredPreview'));
  console.log('Structured original source contracts passed; ' + mutations.length + ' negative mutations. One hundred thirty-nine authored native fixtures unexecuted.');
}
