// Source contracts only; no Swift, document picker, native storage, races or restart execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447', approved = 'b00d6cbd3763146ec11cc29817aeda33f1c20e82';
const history = app + 'GalaxySSIHealthBackupHistory.swift', view = app + 'GalaxySSIHealthBackupView.swift';
const model = app + 'GalaxySSIHealthBackupOperation.swift', fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthBackupOperationTests.swift';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => androidVerification(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function androidVerification(file, source) {
  const tool = path.join(__dirname, 'check-android-health-backup-stream.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function show(ref, f) {
  const key = ref + ':' + f;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000})));
  return memo.get(key);
}
function once(s, from, to) { assert.equal(s.split(from).length, 2, from); return s.replace(from, to); }
function between(s, start, end) {
  assert.equal(s.split(start).length, 2, start); const a = s.indexOf(start), b = s.indexOf(end, a + start.length);
  assert(b > a, end); return s.slice(a, b);
}
function ordered(s, before, after) {
  const a = s.indexOf(before), b = s.indexOf(after);
  assert(a >= 0 && b >= 0 && a < b, before + ' must precede ' + after);
}
function retainedView(source) {
  const generation = path.join(__dirname, 'check-backup-generation-scope.cjs');
  if (fs.existsSync(generation)) source = require(generation).retained(view, source);
  if (!source.includes('@State private var generationRequest:')) { assert(!source.includes('GalaxySSIHealthBackupOperation')); return source; }
  const expected = show(approved, view), previous = show(base, view);
  const inputMethods = between(expected, '  private func chooseBackup(', '  private func save(_ entry:');
  assert.equal(between(source, '  private func chooseBackup(', '  private func save(_ entry:'), inputMethods);
  source = once(source, inputMethods, '');
  const inputPresenter = between(expected, '@MainActor\nprivate struct BackupImportPresenter:', '@MainActor\nprivate struct BackupSavePresenter:');
  assert.equal(between(source, '@MainActor\nprivate struct BackupImportPresenter:', '@MainActor\nprivate struct BackupSavePresenter:'), inputPresenter);
  source = once(source, inputPresenter, '');
  const inputPicker = between(expected, '    .background {\n      if let request = inputRequest {', '    .background {\n      if let attempt = saveAttempt,');
  assert.equal(between(source, '    .background {\n      if let request = inputRequest {', '    .background {\n      if let attempt = saveAttempt,'), inputPicker);
  source = once(source, inputPicker, between(previous, '    .fileImporter(isPresented: $choosing,', '    .fileExporter(isPresented: $exporting,'));
  for (const start of ['              Button(t("choose",', '              Button(t("choose_restore",']) {
    const block = between(expected, start, '              .disabled(task != nil)');
    assert.equal(between(source, start, '              .disabled(task != nil)'), block);
    source = once(source, block, between(previous, start, '              .disabled(task != nil)'));
  }
  const progress = between(expected, '        if task != nil {\n', '        if error {');
  assert.equal(between(source, '        if task != nil {\n', '        if error {'), progress);
  source = once(source, progress, '        if task != nil { ProgressView(t("working", "Processing backup")) }\n');
  source = once(source, '  @State private var inputRequest: GalaxySSIHealthBackupOperation.InputRequest?\n', '');
  source = once(source, '  @State private var savePreparing = false\n', '');
  source = once(source, '  @State private var verificationTask: Task<Void, Never>?\n', '');
  source = once(source, '  @State private var visible = false\n', '');
  const verificationProgress = between(expected, '          if verifyingSave {\n', '          if saveAttempt != nil && !verifyingSave');
  assert.equal(between(source, '          if verifyingSave {\n', '          if saveAttempt != nil && !verifyingSave'), verificationProgress);
  source = once(source, verificationProgress, '          if verifyingSave { ProgressView(t("working", "Processing backup")) }\n');
  source = once(source, '              .disabled(task != nil || saveAttempt != nil)\n', '              .disabled(saveAttempt != nil)\n');
  for (const [start, end] of [
    ['    .onAppear {\n', '    .onDisappear {'],
    ['  private func save(_ entry:', '  private var passwordForm:'],
    ['  private func generate() {', '  private func restore() {'],
    ['  private func reset() {', '    task?.cancel(); task = nil; token = nil']
  ]) {
    const block = between(expected, start, end);
    assert.equal(between(source, start, end), block, 'Exact backup operation hook: ' + start);
    source = once(source, block, between(previous, start, end));
  }
  const pairs = [
    ['@State private var generationRequest: GalaxySSIHealthBackupOperation.Request?', '@State private var generationID: UUID?'],
    ['@State private var saveAttempt: GalaxySSIHealthBackupOperation.Request?', '@State private var saveAttempt: GalaxySSIHealthBackupHistory.Entry?'],
    ['  private var generationID: UUID? { generationRequest?.entry.id }\n\n', ''],
    ['            Button(t("dismiss_save", "Dismiss unverified save")) {\n              if let attempt = saveAttempt { finishSave(attempt, result: .failure(CancellationError())) }\n            }',
      '            Button(t("dismiss_save", "Dismiss unverified save")) { finishSave(.failure(CancellationError())) }'],
    ['          if entry.latestSave == .pending { Text(t("save_pending", "Saving backup")) }\n', ''],
    ['.disabled(task != nil || saveAttempt != nil || history.isSaving(entry))', '.disabled(task != nil || saveAttempt != nil)'],
    ['guard let generationRequest else { throw GalaxySSIHealthPortableBackup.Failure.stale }', 'guard let generationID else { throw GalaxySSIHealthPortableBackup.Failure.stale }'],
    ['try history.publish(data, request: generationRequest)', 'try history.publish(data, id: generationID)'],
    ['        if generationID != nil {\n          if let generationRequest { GalaxySSIHealthBackupOperation.release(generationRequest) }\n', '        if generationID != nil {\n'],
    ['        guard token == request else { return }\n        guard visible, scene != .background else { reset(); return }\n        switch result {', '        guard token == request, scene != .background else { return }\n        switch result {'],
    ['      } catch {\n        guard token == request else { return }\n        guard visible, scene != .background else { reset(); return }', '      } catch {\n        guard token == request, scene != .background else { return }']
  ];
  for (const [from, to] of pairs) source = once(source, from, to);
  source = once(source, '    .onDisappear {\n      visible = false\n      reset()\n      entries = []; historyLoaded = false\n    }',
    '    .onDisappear { reset() }');
  source = once(source, '  private func preview() {\n    guard visible, scene == .active',
    '  private func preview() {\n    guard scene == .active');
  source = once(source, 'guard visible, scene == .active, task == nil, acknowledged, let restoreInput, let restorePreview',
    'guard scene == .active, acknowledged, let restoreInput, let restorePreview');
  const presenter = between(expected, '@MainActor\nprivate struct BackupSavePresenter:', 'private struct BackupFile:');
  assert.equal(between(source, '@MainActor\nprivate struct BackupSavePresenter:', 'private struct BackupFile:'), presenter);
  source = once(source, presenter, '');
  const newExport = between(expected, '    .background {\n      if let attempt = saveAttempt, let document = exportDocument {', '\n  }\n\n  private var historySection:');
  const oldExport = between(previous, '    .fileExporter(isPresented: $exporting, document: exportDocument,', '\n  }\n\n  private var historySection:');
  for (const [from, to] of [
    ['    catch { self.error = true }\n', '    catch { error = true }\n'],
    ['      restoring = true\n      self.error = true', '      restoring = true\n      error = true'],
    ['        self.error = true\n      }\n      task = nil', '        error = true\n      }\n      task = nil']
  ]) source = once(source, from, to);
  return once(source, newExport, oldExport);
}
function validate(file, source) {
  if (file === view) {
    source = retainedView(source);
    const receipts = path.join(__dirname, 'check-restore-receipts.cjs');
    if (fs.existsSync(receipts)) source = require(receipts).retainedView(source);
    const recovery = path.join(__dirname, 'check-restore-file-finalization.cjs');
    if (fs.existsSync(recovery)) source = require(recovery).retained(file, source);
    assert.equal(source, show(base, file), 'All unrelated generation/restore/verification presentation retained');
  } else assert.equal(source, show(approved, file), 'Exact owned backup operation source: ' + file);
}
module.exports = {retainedView};
if (require.main === module) {
  for (const file of [history, view, model, fixture]) validate(file, read(file));
  const current = read(history), previous = show(base, history), tail = '  func entries() throws -> [Entry]';
  const earlier = show('ccd3c540968cdd8de877fafb630feec50e61ffcf', history);
  let retainedHistory = once(current, 'struct Entry: Codable, Identifiable, Sendable, Equatable', 'struct Entry: Codable, Identifiable, Sendable');
  retainedHistory = once(retainedHistory, between(current, '  struct SavePlan:', '  let owner: String'), '');
  for (const [a,b] of [['  func prepareSave(_ entry:', '  func finishSave(_ request:'],
    ['  nonisolated static func verifyDestination(', '  private func prune(']])
    retainedHistory = once(retainedHistory, between(current,a,b), between(earlier,a,b));
  assert.equal(retainedHistory, earlier, 'Whole history outside declared prepared-read and cancellation hooks retained');
  assert.equal(retainedHistory.slice(retainedHistory.indexOf(tail)), previous.slice(previous.indexOf(tail)), 'Historical copy/verification and cipher/key/context/storage/prune kernel retained after declared read hooks');
  const prune = '  private func prune(';
  assert.equal(current.slice(current.indexOf(prune)), previous.slice(previous.indexOf(prune)), 'Physical pruning, encryption/AAD/key and persistence untouched');
  let verifier = between(current, '  nonisolated static func verifyDestination(', '  private func checkedPackage(');
  verifier = once(verifier, '  nonisolated static func verifyDestination(_ url: URL, entry: Entry,\n    checkCancellation: @escaping () throws -> Void = {}) throws -> Bool {',
    '  nonisolated static func verifyDestination(_ url: URL, entry: Entry) throws -> Bool {');
  verifier = once(verifier, '  private nonisolated static func matches(_ url: URL, entry: Entry,\n    checkCancellation: () throws -> Void) throws -> Bool {',
    '  private nonisolated static func matches(_ url: URL, entry: Entry) throws -> Bool {');
  verifier = once(verifier, 'try matches(resolved, entry: entry, checkCancellation: checkCancellation)', 'try matches(resolved, entry: entry)');
  assert.equal((verifier.match(/^ +try checkCancellation\(\)\n/gm) || []).length, 5);
  verifier = verifier.replace(/^ +try checkCancellation\(\)\n/gm, '');
  assert.equal(verifier, between(previous, '  nonisolated static func verifyDestination(', '  private func checkedPackage('), 'External byte/hash/handle/coordinator kernel unchanged except five cancellation hooks');
  const adoptTail = between(current, '    let token = UUID()\n    entries[index].saveToken', '  func finishSave(_ request:');
  assert.equal(once(adoptTail, 'return (prepared.data, request)', 'return (data, request)'),
    between(earlier, '    let token = UUID()\n    entries[index].saveToken', '  func finishSave(_ request:'), 'Save receipt persist/register/notify sequence retained');
  for (const token of ['plan.scope == scope, plan.file == (try package(plan.entry.id))',
    'entries.firstIndex(where: { $0 == plan.entry })', 'try adoptSave(try savePlan(entry).read())',
    'min(64 * 1024, length + 1 - data.count)', 'guard data.count == length, hash.finalize()',
    'maximumFileBytes).contains(length)', 'fileprivate let data: Data']) assert(current.includes(token), token);
  const savePlan = between(current, '  struct SavePlan:', '  let owner: String');
  assert(!/secrets|load\(|persist\(|key\(/.test(savePlan), 'Worker plan does not capture history/keychain state');
  let publish = between(current, '  private func publishData(', '  func recover() throws {');
  publish = once(publish, '  private func publishData(_ data: Data, id: UUID, generationToken: UUID?) throws {', '  func publish(_ data: Data, id: UUID) throws {');
  publish = once(publish, ' && $0.generationToken == generationToken', '');
  publish = once(publish, '    notify()\n', '');
  assert.equal(publish, between(previous, '  func publish(', '  func recover() throws {'), 'Generation publish write sequence retained outside exact producer guard/notification');
  const ui = read(view);
  for (const [a,b] of [['  private func save(_ entry:', '  private func finishSave('],
    ['  private func cancelSaveVerification(', '  private func clearSavePresentation('],
    ['  private func reloadHistory(', '  private var passwordForm:'], ['  private func preview()', '  private func generate()'],
    ['  private func generate()', '  private func verify()'],
    ['  private func restore()', ui.includes('  private func resumeRestore()') ? '  private func resumeRestore()' : '  private func run('],
    ['  private func run(', '  private func reset()']]) {
    const body = between(ui,a,b);
    assert.equal(body.split('self.error = true').length - 1, 1, a + ': explicitly qualified owned catch state');
    assert(!/catch\s*\{\s*error\s*=/.test(body), a + ': no assignment to implicit caught error');
  }
  const operation = read(model), allTests = read(fixture);
  const lifecycleTests = between(allTests, '  @MainActor\n  func testRetiredPickerStillRetainedByOldCallbackCannotFinishSave()',
    '  @MainActor\n  func testPreparedSaveReadsOffMainAndAdoptsOnlyOnce()');
  const oldTests = allTests.replace(lifecycleTests, '');
  assert.equal(oldTests, show('daf7931e66b757147626462a4ca8199293a074c2', fixture), 'All seventeen previous fixture methods retained');
  const saveTests = between(oldTests, '  @MainActor\n  func testPreparedSaveReadsOffMainAndAdoptsOnlyOnce()', '  func testBackupInputRequestRejectsStalePickerAndForeignScope()');
  const tests = oldTests.replace(saveTests, '');
  assert.equal(tests, show('ccd3c540968cdd8de877fafb630feec50e61ffcf', fixture), 'All eleven previous fixture methods retained');
  const newModel = between(operation, '  final class InputRequest:', '  enum Kind:');
  assert.equal(operation.replace(newModel, ''), show('85ee31c9c', model), 'Existing generation/save request authority retained');
  const newTests = between(tests, '  func testBackupInputRequestRejectsStalePickerAndForeignScope()', '  @MainActor\n  func testLegacyEntryHasNoInventedOperationTokens()');
  assert.equal(tests.replace(newTests, ''), show('85ee31c9c', fixture), 'All seven previous fixture methods retained');
  assert.equal((allTests.match(/  func test/g) || []).length, 19);
  for (const token of ['current === self && self.owner == owner && self.dataset == dataset',
    'NSFileCoordinator().coordinate(readingItemAt: url', 'defer { if scoped { url.stopAccessingSecurityScopedResource() } }',
    'defer { try? input.close() }', 'min(64 * 1024, maximumBytes + 1 - data.count)',
    'guard !data.isEmpty, data.count <= maximumBytes']) assert(operation.includes(token), token);
  for (const token of ['Task.detached(priority: .utility) { try GalaxySSIHealthBackupOperation.readInput(url) }',
    'onCancel: { worker.cancel() }', 'guard token == job, inputRequest === request',
    'completed(request, result)', '.id(request.token)', 'inputRequest = nil; choosing = false',
    'failure.domain == NSCocoaErrorDomain && failure.code == NSUserCancelledError']) assert(ui.includes(token), token);
  assert(!ui.includes('FileHandle(forReadingFrom:'), 'Input read does not run in view callback');
  const saving = between(ui, '  private func save(_ entry:', '  private func reloadHistory(');
  for (const token of ['Task.detached(priority: .utility) { try plan.read() }', 'targetHistory.adoptSave(prepared)',
    'records.owner == targetHistory.owner, records.isolatedFile == dataset', 'verificationTask = Task {',
    'verificationTask?.cancel()', 'checkCancellation: { try Task.checkCancellation() }',
    'guard attempt.scope.owner == records.owner']) assert(saving.includes(token), token);
  const finish = between(saving, '  private func finishSave(', '  private func cancelSaveVerification(');
  ordered(finish, 'guard visible, let current = saveAttempt, current === attempt else', 'try targetHistory.finishSave(');
  ordered(saving, 'guard token == job', 'targetHistory.adoptSave(prepared)');
  const appearance = between(ui, '    .onAppear {\n', '    .onChange(of: scene)');
  ordered(appearance, 'visible = true', 'reloadHistory(recover: true)');
  const departure = between(ui, '    .onDisappear {\n', '    .background {\n      if let request = inputRequest');
  ordered(departure, 'visible = false', 'reset()');
  ordered(departure, 'reset()', 'entries = []; historyLoaded = false');
  const reset = between(ui, '  private func reset() {', '  private func t(');
  ordered(reset, 'clearSavePresentation()', 'task?.cancel()');
  assert(!reset.includes('if verifyingSave'), 'Pending picker authority must be retired before verification starts');
  for (const [a,b] of [['  private func chooseBackup(', '  private func importSelected('],
    ['  private func importSelected(', '  private func save(_ entry:'], ['  private func save(_ entry:', '  private func finishSave('],
    ['  private func finishSave(', '  private func cancelSaveVerification('], ['  private func reloadHistory(', '  private var passwordForm:'],
    ['  private func preview()', '  private func generate()'], ['  private func generate()', '  private func verify()'],
    ['  private func verify()', '  private func restore()'],
    ['  private func restore()', ui.includes('  private func resumeRestore()') ? '  private func resumeRestore()' : '  private func run(']])
    assert(between(ui,a,b).includes('guard visible,'), a + ': active page gate');
  assert(!saving.includes('history.prepareSave(entry)'), 'Normal UI does not invoke the legacy synchronous reader');
  assert(!ui.includes('history.beginSave(') && !ui.includes('history.finishSave(attempt.id') && !ui.includes('history.publish(data, id:'));
  const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
  const lines = show(approved, project).split('\n').filter(line => [model, fixture].some(file => line.includes(path.basename(file))));
  assert.equal(lines.length, 8); for (const line of lines) assert.equal(read(project).split(line).length, 2, line);
  const resource = app + 'zh-Hans.lproj/Localizable.strings';
  const owned = s => s.split('\n').filter(line => line.startsWith('"galaxyssi.health.backup.save_pending" = '));
  assert.equal(owned(read(resource)).length, 1); assert.deepEqual(owned(read(resource)), owned(show(approved, resource)));
  const android = show('d1f717577', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBackupRepository.kt');
  for (const token of ['private fun <T> exclusive(', 'if (!active.add(observed.id)) return observed', 'save = HealthBackupSave.INTERRUPTED']) assert(android.includes(token), token);
  const activity = show('d1f717577', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBackupActivity.kt');
  for (const token of ['withContext(Dispatchers.IO) { operation(signal) }', 'contentResolver.openInputStream(uri)',
    'busy?.cancel()', 'signal.throwIfCanceled()']) assert(activity.includes(token), token);
  const mutations = [
    [model, 'weak var value: Request?', 'var value: Request?'],
    [model, 'guard owns(request) else { return }', ''],
    [model, 'left.bytes == right.bytes && left.sha256 == right.sha256', 'true'],
    [model, 'return request.entry.id == entry', 'return true'],
    [history, 'request.scope == scope, request.kind == .save,', 'request.kind == .save,'],
    [history, 'request.kind == .generation, GalaxySSIHealthBackupOperation.owns(request)', 'request.kind == .generation'],
    [history, '$0.saveToken == request.token', 'true'],
    [history, ' && $0.generationToken == generationToken', ''],
    [history, 'entries[index].generationToken == nil, entries[index].saveToken == nil,', ''],
    [history, 'if entries[index].latestSave == .pending && !isSaving(entries[index])', 'if entries[index].latestSave == .pending'],
    [history, '!GalaxySSIHealthBackupOperation.isActive(entries[index].generationToken,\n        kind: .generation, entry: entries[index].id, scope: scope)', 'true'],
    [history, 'let data = try GalaxySSIHealthBackupHistory.readPackage(entry, file: file,\n        checkCancellation: checkCancellation)', 'let data = Data()'],
    [history, 'if verified { entries[index].lastVerifiedAt = Date() }', 'entries[index].lastVerifiedAt = Date()'],
    [view, 'current === attempt, !verifyingSave', '!verifyingSave'],
    [view, 'guard visible, let current = saveAttempt, current === attempt else { return }', 'guard saveAttempt != nil else { return }'],
    [view, '.id(attempt.token)', '.id(UUID())'],
    [view, 'completed: finishSave', 'completed: { _, result in if let latest = saveAttempt { finishSave(latest, result: result) } }'],
    [view, 'try targetHistory.finishSave(attempt, verified: verified)', 'try history.finishSave(attempt, verified: verified)'],
    [view, 'private func reset() {\n    clearSavePresentation()\n    savePreparing = false\n    inputRequest = nil; choosing = false\n    if let generationRequest { GalaxySSIHealthBackupOperation.release(generationRequest) }', 'private func reset() {'],
    [view, 'guard visible, scene == .active, task == nil, let plan', 'guard visible, scene == .active, let plan'],
    [view, 'clearSavePresentation(); reset(); entries = []; historyLoaded = false', 'reset(); entries = []; historyLoaded = false'],
    [view, 'guard visible, scene != .background else { reset(); return }', 'guard visible, scene != .background else { return }'],
    [fixture, 'XCTAssertEqual(recovered.latestSave, .interrupted)', 'XCTAssertEqual(recovered.latestSave, .verified)'],
    [view, '.id(request.token)', '.id(UUID())'],
    [view, 'get: { inputRequest === request && choosing }', 'get: { choosing }'],
    [view, 'set: { if inputRequest === request { choosing = $0 } }', 'set: { choosing = $0 }'],
    [view, 'completed(request, result)', 'completed(request, .failure(CancellationError()))'],
    [view, 'guard token == job, inputRequest === request', 'guard token == job'],
    [view, 'onCancel: { worker.cancel() }', 'onCancel: {}'],
    [view, '.onChange(of: records.isolatedFile) { _ in clearSavePresentation(); reset() }', ''],
    [view, 'failure.domain == NSCocoaErrorDomain && failure.code == NSUserCancelledError', 'failure.code == NSUserCancelledError'],
    [model, 'current === self && self.owner == owner && self.dataset == dataset', 'self.owner == owner'],
    [model, 'maximumBytes + 1 - data.count', 'maximumBytes - data.count'],
    [model, '    try checkCancellation()\n', ''],
    [fixture, 'XCTAssertFalse(request.matches(next, owner: "owner", dataset: root))', 'XCTAssertTrue(request.matches(next, owner: "owner", dataset: root))'],
    [history, 'entries.firstIndex(where: { $0 == plan.entry })', 'entries.firstIndex(where: { $0.id == plan.entry.id })'],
    [history, 'plan.scope == scope, plan.file == (try package(plan.entry.id))', 'true'],
    [history, 'length + 1 - data.count', 'length - data.count'],
    [history, 'guard data.count == length, hash.finalize()', 'guard data.count <= length, hash.finalize()'],
    [history, 'try adoptSave(try savePlan(entry).read())', 'throw GalaxySSIHealthPortableBackup.Failure.invalid'],
    [view, 'records.owner == targetHistory.owner, records.isolatedFile == dataset', 'true'],
    [view, 'verificationTask = Task {', 'Task {'],
    [view, 'verificationTask?.cancel(); verificationTask = nil', 'verificationTask = nil'],
    [view, 'get: { saveAttempt === attempt && exporting }', 'get: { exporting }'],
    [view, 'set: { if saveAttempt === attempt { exporting = $0 } }', 'set: { exporting = $0 }'],
    [view, 'guard attempt.scope.owner == records.owner else { clearSavePresentation(); return }', ''],
    [view, '(!exporting || verifyingSave)', '!exporting'],
    [fixture, 'XCTAssertThrowsError(try fixture.history.adoptSave(prepared))', 'XCTAssertNoThrow(try fixture.history.adoptSave(prepared))'],
    [view, '    catch { self.error = true }', '    catch { error = true }'],
    [view, '      restoring = true\n      self.error = true', '      restoring = true\n      error = true'],
    [view, '        self.error = true\n      }\n      task = nil', '        error = true\n      }\n      task = nil'],
    [view, '    .onAppear {\n      visible = true', '    .onAppear {'],
    [view, '      visible = false\n      reset()', '      reset()'],
    [view, '      reset()\n      entries = []; historyLoaded = false', '      reset()'],
    [view, 'private func reset() {\n    clearSavePresentation()', 'private func reset() {\n    if verifyingSave { clearSavePresentation() }'],
    [view, 'private func reloadHistory(recover: Bool = false) {\n    guard visible,', 'private func reloadHistory(recover: Bool = false) {\n    guard'],
    [view, 'guard visible, scene == .active, task == nil, acknowledged', 'guard scene == .active, task == nil, acknowledged'],
    [fixture, 'XCTAssertFalse(GalaxySSIHealthBackupOperation.owns(oldCallback))', 'XCTAssertTrue(GalaxySSIHealthBackupOperation.owns(oldCallback))']
  ];
  for (const [file, from, to] of mutations) {
    assert(read(file).includes(from), from); assert.throws(() => validate(file, read(file).replace(from, to)), undefined, from);
  }
  console.log(`Backup picker retirement, prepared-save/input ownership and cancellable verification source, nineteen authored Swift fixtures, registrations, localization and ${mutations.length} negative mutations passed; native NOT executed.`);
}
