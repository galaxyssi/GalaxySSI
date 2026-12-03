// Source contracts only; no Swift compilation, XCTest or native document-provider execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'e86011ad0', approved = '2ce4f751ce3334aaad4b901574423d681c24d956';
const snapshot = app + 'GalaxySSIHealthBackupFileSnapshot.swift', picker = app + 'GalaxySSIHealthBackupFileSavePresenter.swift';
const history = app + 'GalaxySSIHealthBackupHistory.swift', view = app + 'GalaxySSIHealthBackupView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthBackupFileSaveTests.swift';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
function between(text, start, end) {
  assert.equal(text.split(start).length, 2, start);
  const a = text.indexOf(start), b = text.indexOf(end, a + start.length);
  assert(b > a, end); return text.slice(a, b);
}
function retained(file, source) {
  const marker = file === view ? 'private var exportContext: FileSaveContext?' :
    file === history ? 'struct PreparedFileSave: Sendable' : null;
  if (!marker || !source.includes(marker)) return source;
  validate(file, source);
  return show(base, file);
}
const requirements = new Map([
  [snapshot, [
    'final class GalaxySSIHealthBackupFileSnapshot: Sendable', 'private static let process = UUID().uuidString',
    'deinit { try? FileManager.default.removeItem(at: folder) }',
    'source.lastPathComponent == entry.id.uuidString, entry.generation == .ready',
    'let length = entry.bytes, length > 0', 'expected.utf8.count == 64',
    '(48...57).contains($0) || (97...102).contains($0)',
    'defer { if !accepted { try? fm.removeItem(at: folder) } }',
    'let input = try FileHandle(forReadingFrom: source)', 'defer { try? input.close() }',
    'let output = try FileHandle(forWritingTo: destination)', 'defer { try? output.close() }',
    'try input.read(upToCount: 64 * 1024)', 'guard count <= length - bytes.count',
    'try output.write(contentsOf: bytes)', 'hash.update(data: bytes)', 'count += bytes.count',
    'guard count == length, hash.finalize().map({ String(format: "%02x", $0) }).joined() == expected',
    'try output.synchronize()', 'try checkCancellation()\n    let snapshot =', 'accepted = true\n    return snapshot',
    'guard url.isFileURL else { return false }', 'source.deletingLastPathComponent(), library, FileManager.default.temporaryDirectory',
    'file.standardizedFileURL.resolvingSymlinksInPath().pathComponents.starts(with:',
    'url.startAccessingSecurityScopedResource()', 'defer { if scoped { url.stopAccessingSecurityScopedResource() } }',
    'guard isExternalDestination(url) else { return false }', 'GalaxySSIHealthBackupHistory.verifyDestination(url, entry: entry,',
    'attributes: [.protectionKey: FileProtectionType.complete]', 'excluded.isExcludedFromBackup = true',
    'guard values.isDirectory == true, values.isSymbolicLink != true',
    'old.lastPathComponent != process, UUID(uuidString: old.lastPathComponent)?.uuidString == old.lastPathComponent',
    'old.deletingLastPathComponent().standardizedFileURL == root.standardizedFileURL',
    'info.isDirectory == true, info.isSymbolicLink != true, let created = info.creationDate, created < cutoff'
  ]],
  [picker, [
    'let attempt: GalaxySSIHealthBackupOperation.Request', 'let snapshot: GalaxySSIHealthBackupFileSnapshot',
    '.sheet(isPresented: $exporting, onDismiss: { finish(.failure(CancellationError())) })',
    'completed(attempt, result)', 'guard !resolved else { return }', 'resolved = true; exporting = false',
    'UIDocumentPickerViewController(forExporting: [snapshot.file], asCopy: true)',
    'private let snapshot: GalaxySSIHealthBackupFileSnapshot', 'guard urls.count == 1, let url = urls.first',
    'func documentPickerWasCancelled', 'withExtendedLifetime(snapshot) { completed(result) }'
  ]],
  [history, [
    'func prepareFile(checkCancellation:', 'GalaxySSIHealthBackupFileSnapshot.prepare(source: file, entry: entry,',
    'struct PreparedFileSave: Sendable', '(prepared.data, try adoptSavePlan(prepared.plan))',
    '(prepared.file, try adoptSavePlan(prepared.plan))',
    'guard plan.scope == scope, plan.file == (try package(plan.entry.id))',
    'entries.firstIndex(where: { $0 == plan.entry })', 'entries[index].generation == .ready,',
    '!isSaving(entries[index]), entries[index].latestSave != .pending || entries[index].saveToken != nil',
    'GalaxySSIHealthBackupOperation.register(request)'
  ]],
  [view, [
    '@State private var generationReady = false', '@State private var exportContext: FileSaveContext?',
    'let snapshot: GalaxySSIHealthBackupFileSnapshot', 'let owner: String\n    let dataset: URL?',
    'GalaxySSIHealthBackupFileSavePresenter(attempt: attempt, snapshot: context.snapshot,', '.id(attempt.token)',
    'Task.detached(priority: .utility) { try plan.prepareFile() }', 'try Task.checkCancellation()',
    'guard token == job else { return }', 'records.owner == targetHistory.owner, records.isolatedFile == dataset,',
    'let (snapshot, attempt) = try targetHistory.adoptFileSave(prepared)',
    'exportContext = .init(snapshot: snapshot, owner: targetHistory.owner, dataset: dataset)',
    'current === attempt, !verifyingSave, let context = exportContext',
    'context.owner == records.owner, context.dataset == records.isolatedFile,',
    'UIApplication.shared.isProtectedDataAvailable else { clearSavePresentation(); return }',
    'try context.snapshot.verifyDestination(url,', '!Task.isCancelled,\n            exportContext?.snapshot === context.snapshot',
    'try targetHistory.finishSave(attempt, verified: verified)',
    'saveAttempt = nil; exportContext = nil; exporting = false; verifyingSave = false', 'generationReady = true'
  ]]
]);
function validate(file, source) {
  for (const token of requirements.get(file) || []) assert(source.includes(token), token);
  assert.equal(source, show(approved, file), 'Exact reviewed file-save source: ' + file);
}
module.exports = {retained, validate};
if (require.main === module) {
  let mutations = 0;
  for (const [file, tokens] of requirements) {
    const text = read(file); validate(file, text);
    for (const token of tokens) {
      assert.throws(() => validate(file, text.replaceAll(token, 'UNREVIEWED')), undefined, token); mutations++;
    }
  }
  for (const f of [view, history]) {
    assert.equal(retained(f, read(f)), show(base, f));
    assert.equal(retained(f, show(base, f)), show(base, f));
    assert.throws(() => retained(f, read(f) + '\n// unexpected change\n'));
  }
  const oldHistory = show(base, history), newHistory = read(history);
  const oldAdoption = between(oldHistory, '    guard plan.scope == scope,', '\n  func finishSave(_ request:');
  const newAdoption = between(newHistory, '    guard plan.scope == scope,', '\n  func finishSave(_ request:');
  assert.equal(newAdoption, oldAdoption.replace('return (prepared.data, request)', 'return request'), 'Exact same save authority, token and persistence checks');
  for (const block of [['  func finishSave(_ request:', '  private func prune('], ['  private func prune(', '  private func persist(']]) {
    assert.equal(between(newHistory, ...block), between(oldHistory, ...block), 'Existing verification/history/cache behavior retained');
  }
  for (const name of ['GalaxySSIHealthPortableBackup', 'GalaxySSIHealthBackupOperation']) {
    const file = app + name + '.swift'; assert.equal(read(file), show(base, file), 'Codec and operation authority unchanged');
  }
  const copy = read(snapshot), ui = read(view), native = read(picker);
  assert(!/Data\(contentsOf:|append\(bytes|URLSession|JSONEncoder|JSONDecoder|AES\.GCM/.test(copy), 'No whole-file accumulation, plaintext codec or network in snapshot copier');
  assert(!/\bBackupFile\b|FileDocument|exportDocument|generated:|plan\.read\(/.test(ui), 'No retained archive Data or Data exporter in UI');
  assert(copy.indexOf('guard count <= length - bytes.count') < copy.indexOf('count += bytes.count'));
  assert(copy.indexOf('try output.synchronize()') < copy.indexOf('accepted = true'));
  assert.equal((native.match(/guard !resolved else/g) || []).length, 2, 'Host and coordinator callbacks each resolve once');
  assert(ui.includes('case created(Data,') && ui.includes('GalaxySSIHealthPortableBackup.prepare(plan,'), 'Generation still uses legacy Data codec; not full streaming parity');
  const finish = between(ui, '  private func finishSave(', '  private func cancelSaveVerification()');
  assert.equal((finish.match(/context\.dataset == records\.isolatedFile/g) || []).length, 2, 'Owner and dataset fenced before and after await');
  assert(finish.indexOf('exportContext?.snapshot === context.snapshot') < finish.indexOf('try targetHistory.finishSave('));
  const test = read(fixture); validate(fixture, test);
  assert.equal((test.match(/^  func test/gm) || []).length, 12, 'Twelve authored native methods, not executed');
  for (const name of ['testPreparedFileIsASeparateExactSnapshot', 'testPruningPrivateCopyDoesNotInvalidateAlreadyPreparedBytes',
    'testChangedDigestCannotStartASaveAttempt', 'testShortAndExtendedFilesCannotStartASaveAttempt',
    'testCancellationDoesNotPublishAPendingSave', 'testStaleFileAdoptionCannotReplaceAnActiveAttempt',
    'testAnotherOwnerCannotAdoptThePreparedFile', 'testLaterUnverifiedAttemptPreservesPreviousVerifiedTime',
    'testPrivateCopiesCannotCertifyAnExternalSave', 'testLegacyDataSaveStillUsesTheSameAttemptAuthority',
    'testSnapshotFolderIsRemovedWhenReleased', 'testSyntheticDocumentReadbackChecksExactBytesNotPickerSuccess']) assert(test.includes('func ' + name + '('), name);
  const project = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  for (const name of ['GalaxySSIHealthBackupFileSnapshot', 'GalaxySSIHealthBackupFileSavePresenter', 'GalaxySSIHealthBackupFileSaveTests']) {
    assert.equal(project.split(name + '.swift in Sources').length - 1, 2, name);
    assert.equal(project.split('path = ' + name + '.swift;').length - 1, 1, name);
    assert.equal(project.split(name + '.swift */').length - 1, 3, name);
  }
  const android = show('d1f717577516c96e50e0a4b1603d493ea8069b54', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBackupRepository.kt');
  for (const token of ['fun saveVerified(', 'HealthBackupSave.SAVING', 'HealthPrivateExportFile.copyVerified(readBack(), discard,',
    'entry.copy(save = HealthBackupSave.VERIFIED, savedAt = System.currentTimeMillis())',
    'entry.copy(save = HealthBackupSave.INTERRUPTED)']) assert(android.includes(token), token);
  console.log('File-backed backup save source contracts and ' + mutations + ' negative source mutations passed; twelve native methods authored only, not executed. Full streaming generation/restore and native provider acceptance remain unverified.');
}
