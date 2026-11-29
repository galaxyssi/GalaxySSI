// Source contracts, not Swift execution or native picker/storage acceptance.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447', approved = '0664c735a';
const view = app + 'GalaxySSIHealthMeasurementExport.swift', model = app + 'GalaxySSIHealthMeasurementSave.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthMeasurementSaveTests.swift';
const store = app + 'GalaxySSIHealthOriginalStore.swift';
const linked = app + 'GalaxySSIHealthLinkedExport.swift';
const artifactModule = app + 'GalaxySSIHealthScopedExportPreparation.swift';
const sourceModule = app + 'GalaxySSIHealthLinkedSourcePreparation.swift';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => singleSaveOwnership(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function singleSaveOwnership(file, source) {
  const tool = path.join(__dirname, 'check-single-original-save-ownership.cjs');
  return file === store && fs.existsSync(tool) ? require(tool).retainedStore(source) : source;
}
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16000000})));
  return memo.get(key);
}
function between(source, start, end) {
  assert.equal(source.split(start).length, 2, start);
  const a = source.indexOf(start), b = source.indexOf(end, a + start.length);
  assert(b > a, end); return source.slice(a, b);
}
const verifier = source => between(source, '  nonisolated static func verifyDestination(_ url: URL, bytes:', '  func singleSaveHistory()');
const staging = source => between(source, '  func stageScopedExport(_ data:', '  func hasShareArtifact(');
function retainedStore(source) {
  source = singleSaveOwnership(store, source);
  for (const extract of [verifier, staging]) {
    const current = extract(source), previous = extract(show(base, store));
    if (current !== previous) {
      assert.equal(current, extract(show(approved, store)), 'Exact optional measurement storage integration');
      source = source.replace(current, previous);
    }
  }
  const start = '  func linkedExportReadSnapshot(';
  if (source.includes(start)) {
    const block = between(show(approved, store), start, '  func stageScopedExport(');
    assert.equal(between(source, start, '  func stageScopedExport('), block, 'Exact bounded read capability');
    source = source.replace(block, '');
  }
  return source;
}
const packageBlock = source => between(source, '  struct Package {', '  @MainActor\n  static func prepare(');
function retainedLinked(source) {
  const current = packageBlock(source), previous = packageBlock(show(base, linked));
  if (current !== previous) {
    assert.equal(current, packageBlock(show(approved, linked)), 'Exact immutable linked encoding input');
    source = source.replace(current, previous);
  }
  const from = '  @MainActor\n  static func prepare(', to = '  static func digest(';
  const old = between(show(base, linked), from, to), revised = between(show(approved, linked), from, to);
  const kind = '      else if original.sha256 != report.sha256 ||';
  const guarded = '      else if !original.kind.isReport || original.sha256 != report.sha256 ||';
  const variants = [old, old.replace(kind, guarded)];
  const found = between(source, from, to);
  if (!variants.includes(found)) {
    const index = [revised, revised.replace(kind, guarded)].indexOf(found);
    assert(index >= 0, 'Exact cached manifest pipeline with optional structured-report guard');
    source = source.replace(found, variants[index]);
  }
  return source;
}
function validate(file, source) {
  source = singleSaveOwnership(file, source);
  if (file === store) {
    assert.equal(verifier(source), verifier(show(approved, store)));
    assert.equal(staging(source), staging(show(approved, store)));
    assert.equal(between(source, '  func linkedExportReadSnapshot(', '  func stageScopedExport('),
      between(show(approved, store), '  func linkedExportReadSnapshot(', '  func stageScopedExport(')); return;
  }
  if (file === linked) { retainedLinked(source); return; }
  assert.equal(source, show(approved, file), 'Exact owned measurement-save source: ' + file);
}
module.exports = {validate, retainedStore, retainedLinked};
if (require.main === module) {
  for (const file of [view, model, fixture, artifactModule, sourceModule]) validate(file, read(file));
  validate(linked, read(linked));
  validate(store, read(store));
  const revised = verifier(read(store));
  assert.equal((revised.match(/try checkCancellation\(\)/g) || []).length, 5);
  const restored = revised.replace(
    'sha256: String,\n                                          checkCancellation: @escaping () throws -> Void = {}) throws -> Bool {',
    'sha256: String) throws -> Bool {').split('\n').filter(line => line.trim() !== 'try checkCancellation()').join('\n');
  assert.equal(restored, verifier(show(base, store)),
    'Default hook preserves exact prior coordination, scoped access, handles, bounded read loop, byte count and SHA comparison');
  const reader = source => between(source, '  struct ScopedExport: Sendable {', '  enum Failure: Error');
  assert.equal(reader(read(store)), reader(show(base, store)), 'Final scoped reader retains exact prior AEAD/size/digest verification');
  const legacyStage = staging(show(base, store)), revisedStage = staging(read(store));
  for (const needle of ['let binding = Data(', 'guard let sealed = try AES.GCM.seal(']) {
    const line = legacyStage.split('\n').find(value => value.includes(needle)).trim();
    assert(revisedStage.split('\n').some(value => value.trim() === line), 'Exact legacy encrypted format: ' + needle);
  }
  assert(revisedStage.includes('options: [.atomic, .completeFileProtection]'));
  const rootStart = '    let root = try directory().appendingPathComponent("scoped-exports-v1"';
  assert.equal(between(revisedStage, rootStart, '    return (root, occupied)'),
    between(legacyStage, rootStart, '    guard occupied + data.count + 28'), 'Existing protected directory and final artifact expiry/accounting retained');
  let payload = between(read(store), '  private nonisolated static func verifiedPayload(', '  func previewRemoval(');
  payload = payload.replace('  private nonisolated static func verifiedPayload(_ file: FileHandle, original: Original,\n                                                 key: SymmetricKey, owner: String) throws -> Data {',
    '  private func verifiedPayload(_ file: FileHandle, original: Original, key: SymmetricKey) throws -> Data {');
  payload = payload.replace('binding(owner: owner, original.id, original.sha256)', 'binding(original.id, original.sha256)');
  assert.equal(payload, between(show(base, store), '  private func verifiedPayload(', '  func previewRemoval('),
    'Shared payload verifier retains exact prior AEAD/length/digest behavior');
  const current = read(view), previous = show(base, view);
  assert(!/\bverifying\b/.test(current), 'Removed verifying state has no dangling UI references');
  const marker = 'struct GalaxySSIHealthMeasurementExportView: View {';
  let encoder = current.slice(0, current.indexOf(marker)).replace('import UIKit\n', '').replace('Codable, Sendable {', 'Codable {');
  encoder = encoder.replace(between(encoder, '  struct EncodingInput: Sendable {', '  static func encode(_ readings:'), '');
  encoder = encoder.replace(between(encoder, '  static func encode(_ readings:', '  static func encodingInput('), '');
  encoder = encoder.replace('  static func encodingInput(_ readings: [GalaxySSIHealthReading], includeNotes: Bool) throws -> EncodingInput {',
    '  static func encode(_ readings: [GalaxySSIHealthReading], as format: Format, includeNotes: Bool) throws -> Data {');
  encoder = encoder.replace('    return .init(columns: columns, rows: rows)\n  }\n\n  static func encode(_ input: EncodingInput, as format: Format) throws -> Data {\n    let columns = input.columns, rows = input.rows\n', '');
  assert.equal(encoder, previous.slice(0, previous.indexOf(marker)),
    'Measurement selection, encoders and receipt schema remain unchanged');
  const document = 'private struct HealthMeasurementDocument: FileDocument {';
  assert.equal(current.slice(current.indexOf(document)), previous.slice(previous.indexOf(document)), 'Encrypted FileDocument behavior remains unchanged');
  let helpers = between(current, '  private func stamps(', '  private var saveScope:');
  helpers = helpers.replace(between(helpers, '  private func readLinkedSources(', '  private var originalStore:'), '');
  helpers = helpers.replace('choices: GalaxySSIHealthLinkedExport.Choices,\n                      sources: GalaxySSIHealthLinkedSourcePreparation.Cache? = nil)', 'choices: GalaxySSIHealthLinkedExport.Choices)');
  helpers = helpers.replace('tableEvidence: archive.tableEvidence ?? [], sources: sources)', 'tableEvidence: archive.tableEvidence ?? [])');
  assert.equal(helpers,
    between(previous, '  private func stamps(', '  private func discardPendingExport('), 'Record revision, linked manifest and original-store helpers remain unchanged');
  assert.equal(between(current, '  private func confirmationText(', 'private struct MeasurementSavePresenter:')
    .replace('.disabled(saveRequest != nil || preparation != nil || previewRequest != nil)', '.disabled(verifying)'),
    between(previous, '  private func confirmationText(', document), 'Confirmation, manifest disclosures and existing localization remain unchanged');
  const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
  const entries = show(approved, project).split('\n').filter(line => /GalaxySSIHealth(?:MeasurementSave(?:Tests)?|ScopedExportPreparation|LinkedSourcePreparation)\.swift/.test(line));
  assert.equal(entries.length, 16);
  for (const line of entries) assert.equal(read(project).split(line).length, 2, 'Owned Xcode registration retained');
  assert.equal((read(fixture).match(/  func test/g) || []).length, 30);
  let archive = packageBlock(read(linked));
  archive = archive.replace(between(archive, '    func zip(measurements: Data, format:', '    func encodingInput('), '');
  archive = archive.replace('    func encodingInput(format: GalaxySSIHealthMeasurementExport.Format) throws -> EncodingInput {',
    '    func zip(measurements: Data, format: GalaxySSIHealthMeasurementExport.Format) throws -> Data {');
  archive = archive.replace(between(archive, '      return .init(path: path, manifest: manifest,', '      let entries = '), '');
  archive = archive.replace(' + files.map { AgentRuntimeProjectArchiveEntry(path: $0.path, data: $0.data) }', ' + files');
  assert.equal(archive, packageBlock(show(base, linked)), 'ZIP manifest schema, entry order/content, size bound and builder remain unchanged');
  let pipeline = between(read(linked), '  @MainActor\n  static func prepare(', '  static func digest(');
  pipeline = pipeline.replace(between(read(linked), '  @MainActor\n  static func sourceReadPlan(', '  static func digest('), '');
  pipeline = pipeline.replace('tableEvidence: [GalaxySSIHealthTableImport.Evidence] = [],\n                      sources: GalaxySSIHealthLinkedSourcePreparation.Cache? = nil)',
    'tableEvidence: [GalaxySSIHealthTableImport.Evidence] = [])');
  pipeline = pipeline.replace(between(pipeline, '      if let sources {\n        let current = try sourceReadPlan(', '      return try prepare('), '');
  pipeline = pipeline.replace('lease: lease, sources: sources)', 'lease: lease)');
  pipeline = pipeline.replace('tableEvidence: [GalaxySSIHealthTableImport.Evidence], lease: GalaxySSIHealthOriginalStore.RestoreLease,\n    sources: GalaxySSIHealthLinkedSourcePreparation.Cache?)',
    'tableEvidence: [GalaxySSIHealthTableImport.Evidence], lease: GalaxySSIHealthOriginalStore.RestoreLease)');
  let legacyPipeline = between(show(base, linked), '  @MainActor\n  static func prepare(', '  static func digest(');
  const metadataEnd = '    let reports = Dictionary(grouping:';
  pipeline = pipeline.replace(between(pipeline, '    let originals: [UUID:', metadataEnd),
    between(legacyPipeline, '    let listing = try store.list(', metadataEnd));
  pipeline = pipeline.replace('func verified(_ path: String, expected: String, cachedDigest: String? = nil, read:',
    'func verified(_ path: String, expected: String, read:');
  pipeline = pipeline.replace('(cachedDigest ?? digest(data)) != expected', 'digest(data) != expected');
  pipeline = pipeline.replace('        let exists = try !removed.contains(report.original) &&\n          (sources?.plan.reader.present.contains(report.original) ?? store.containsOriginalFile(report.original))',
    '        let exists = try !removed.contains(report.original) && store.containsOriginalFile(report.original)');
  pipeline = pipeline.replace(`      else {
        status = try verified(path, expected: report.sha256, cachedDigest: sources?.reportDigest(original)) {
          if let sources { return try sources.report(original) }
          return try store.read(original, lease: lease)
        }
      }`, '      else { status = try verified(path, expected: report.sha256) { try store.read(original, lease: lease) } }');
  pipeline = pipeline.replace(`      else if let batch, !batch.data.isEmpty {
        status = try verified(path, expected: table.sha256, cachedDigest: sources?.tableDigest(batch.id)) {
          if let sources { return try sources.table(batch) }
          return batch.data
        }
      }`, '      else if let batch, !batch.data.isEmpty { status = try verified(path, expected: table.sha256) { batch.data } }');
  if (pipeline.includes('!original.kind.isReport'))
    legacyPipeline = legacyPipeline.replace('else if original.sha256 != report.sha256 ||', 'else if !original.kind.isReport || original.sha256 != report.sha256 ||');
  assert.equal(pipeline, legacyPipeline, 'Exact no-cache legacy selection/status/dedup/budget/path/ordering kernel after explicit cache hooks are reversed');
  const resources = app + 'zh-Hans.lproj/Localizable.strings';
  for (const key of ['preparing', 'cancel_preparation']) {
    const lines = s => s.split('\n').filter(line => line.startsWith('"galaxyssi.health.export.' + key + '" = '));
    assert.equal(lines(read(resources)).length, 1); assert.deepEqual(lines(read(resources)), lines(show(approved, resources)));
  }
  const mutations = [
    [store, 'for id in selected {', 'for id in originals.keys {'],
    [store, 'guard selected.contains(id), let original', 'guard let original'],
    [store, 'originals.allSatisfy({ index.originals[$0.key] == $0.value })', 'true'],
    [store, 'selected.isDisjoint(with: removed)', 'true'],
    [store, 'owner == other.owner && dataset == other.dataset && directory == other.directory && key == other.key', 'true'],
    [store, 'guard try GalaxySSIHealthScopedExportPreparation.stamp(file) == expected', 'guard true'],
    [sourceModule, 'reader.matches(other.reader) && selected == other.selected && tables == other.tables', 'true'],
    [sourceModule, 'if table.expected.contains(hash)', 'if true'],
    [sourceModule, 'bytes <= 48 * 1024 * 1024', 'true'],
    [sourceModule, 'if cancellation.isCancelled', 'if false'],
    [sourceModule, 'plan.reader.originals[original.id] == original', 'true'],
    [sourceModule, 'table.name == batch.name, table.data == batch.data', 'true'],
    [linked, 'guard sources.plan.matches(current)', 'guard true'],
    [linked, 'guard reports.count + tables.count <= 20_000', 'guard true'],
    [view, '.task(id: previewRequest)', '.task(id: 1)'],
    [view, 'guard ownsPreview(request) else', 'guard true else'],
    [view, 'previewScope != nil && request.mayPublish(previewRequest', 'request.mayPublish(previewRequest'],
    [view, 'Task.detached(priority: .userInitiated) { try plan.prepare(cancellation: cancellation) }', 'Task(priority: .userInitiated) { try plan.prepare(cancellation: cancellation) }'],
    [store, 'guard prepared.owner == owner, prepared.dataset == restoreRecordsFile, prepared.directory == (try directory())', 'guard true'],
    [store, 'prepared.key == key', 'true'],
    [store, 'try GalaxySSIHealthScopedExportPreparation.stamp(prepared.reservation.file) == prepared.stamp', 'true'],
    [store, 'prepared.stamp.bytes == UInt64(prepared.bytes + 28)', 'true'],
    [store, 'guard occupied + pending + bytes + 28 <= 160 * 1024 * 1024', 'guard true'],
    [store, 'guard occupied + pending <= 160 * 1024 * 1024', 'guard true'],
    [store, 'let key = try key(create: false)\n      guard prepared.key', 'let key = try key(create: true)\n      guard prepared.key'],
    [store, 'guard Darwin.rename(from, to) == 0', 'guard true'],
    [store, 'guard data.count == bytes', 'guard true'],
    [artifactModule, 'LOCK_EX | LOCK_NB', 'LOCK_EX'],
    [artifactModule, 'O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW', 'O_CREAT | O_RDWR'],
    [artifactModule, 'values.isDirectory == true, values.isSymbolicLink != true', 'true'],
    [artifactModule, 'budget <= 160 * 1024 * 1024 - total', 'true'],
    [artifactModule, 'data.count <= 128', 'true'],
    [view, 'let sealing = Task.detached', 'let sealing = Task'],
    [view, 'onCancel: { cancellation.cancel(); sealing.cancel() }', 'onCancel: {}'],
    [view, 'defer { staged.discard() }', '// preparation cleanup removed'],
    [model, '1...GalaxySSIHealthOriginalStore.maximumScopedExportBytes', '1...64 * 1024 * 1024'],
    [view, '.disabled(saveRequest != nil || preparation != nil || previewRequest != nil)', '.disabled(verifying)'],
    [model, 'current == self && self.scope == scope && active && unlocked', 'true'],
    [model, 'let result = try bundle?.zip(measurements: data) ?? data', 'let result = data'],
    [view, '.task(id: preparation)', '.task(id: 1)'],
    [view, 'guard ownsPreparation(request) else', 'guard true else'],
    [view, 'guard ownsPreparation(request), !Task.isCancelled, let snapshot else', 'guard let snapshot else'],
    [view, 'guard ownsPreparation(request), !Task.isCancelled else', 'guard !Task.isCancelled else'],
    [view, 'guard stamps(current) == snapshot.revisions', 'guard true'],
    [view, 'try linked(current, archive: currentArchive, choices: snapshot.originals, sources: sources).links == snapshot.manifest', 'true'],
    [view, 'guard ownsPreparation(request) else { artifact.discard(); return }', 'guard true else { return }'],
    [view, 'snapshot?.context == request.scope && request.mayPublish', 'request.mayPublish'],
    [view, '.onChange(of: notes) { _ in invalidatePreparation() }', '.onChange(of: notes) { _ in }'],
    [linked, 'guard entries.reduce(0, { $0 + $1.data.count }) <= 64 * 1024 * 1024', 'guard true'],
    [model, 'let token = UUID()', 'let token = UUID(uuidString: "00000000-0000-0000-0000-000000000000")!'],
    [model, 'current == self && self.scope == scope', 'self.scope == scope'],
    [model, 'current == self && self.scope == scope', 'current == self'],
    [model, '&& active && unlocked', '&& unlocked'],
    [model, '&& active && unlocked', '&& active'],
    [model, 'entry.format.rawValue == format && entry.rows == rows && entry.includesOriginals == includesOriginals', 'true'],
    [model, 'input.destination.isFileURL', 'true'],
    [model, 'try Task.checkCancellation()', '// cancellation removed'],
    [model, 'before.status == .prepared', 'true'],
    [model, 'request.matches(before)', 'true'],
    [model, 'request.matches(after) && after.status == (verified ? .verified : .unverified)', 'true'],
    [model, 'request.scope == Scope(owner: records.owner, dataset: records.isolatedFile)', 'true'],
    [view, '.id(request.token)', '.id(request.receipt)'],
    [view, '{ completed(request, $0) }', '{ _ in }'],
    [view, '.task(id: activeVerification)', '.task'],
    [view, 'snapshot.context == saveScope', 'true'],
    [view, 'request.matches(saveRequest, scope: saveScope), scene != .background', 'scene != .background'],
    [view, 'verification == nil else', 'true else'],
    [view, 'Task.detached(priority: .utility) { try GalaxySSIHealthMeasurementSave.verify(input, cancellation: cancellation) }', 'Task(priority: .utility) { try GalaxySSIHealthMeasurementSave.verify(input, cancellation: cancellation) }'],
    [view, 'onCancel: { cancellation.cancel(); worker.cancel() }', 'onCancel: {}'],
    [view, 'cancellation.cancel(); worker.cancel()', 'worker.cancel()'],
    [model, 'if cancellation?.isCancelled == true', 'if false'],
    [model, 'checkCancellation: check', 'checkCancellation: {}'],
    [store, '    try checkCancellation()\n    let scoped', '    let scoped'],
    [store, '        try checkCancellation()\n        let file', '        let file'],
    [store, '          try checkCancellation()\n          count', '          count'],
    [store, '        try checkCancellation()\n        return count', '        return count'],
    [store, '    try checkCancellation()\n    return try verification.get()', '    return try verification.get()'],
    [view, 'try Task.checkCancellation()', '// cancellation removed'],
    [view, 'guard ownsVerification(input) else', 'guard true else'],
    [view, 'guard ownsVerification(input), !Task.isCancelled else', 'guard !Task.isCancelled else'],
    [view, 'verification == input && input.request.mayPublish', 'input.request.mayPublish'],
    [view, 'active: visible && scene == .active', 'active: true'],
    [view, 'saved = match && recorded', 'saved = match'],
    [view, 'if phase == .background { discardPendingExport() }', '// background cancellation removed'],
    [view, '.onChange(of: records.isolatedFile)', '.onChange(of: language)'],
    [view, '.galaxySSIRuntimePlaintextWillClear', 'UIApplication.didBecomeActiveNotification'],
    [view, 'UIApplication.protectedDataWillBecomeUnavailableNotification', 'UIApplication.didBecomeActiveNotification'],
    [view, 'recordFailure: false', 'recordFailure: true'],
    [view, '.onDisappear { visible = false; if !exporting { discardPendingExport() } }', '.onDisappear {}']
  ];
  for (const [file, from, to] of mutations) {
    const source = read(file);
    const readScope = file === store ? between(source, '  func linkedExportReadSnapshot(', '  func stageScopedExport(') : '';
    const target = file === store ? (staging(source).includes(from) ? staging(source) : readScope.includes(from) ? readScope : verifier(source)) : source;
    assert(target.includes(from), from);
    assert.throws(() => validate(file, source.replace(target, target.replace(from, to))), undefined, from);
  }
  console.log('Measurement save ownership source contracts passed; ' + mutations.length + ' negative mutations. Thirty authored Swift fixtures unexecuted.');
}
