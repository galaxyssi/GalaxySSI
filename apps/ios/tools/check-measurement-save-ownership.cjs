// Source contracts, not Swift execution or native picker/storage acceptance.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447', approved = '655f9d37a';
const view = app + 'GalaxySSIHealthMeasurementExport.swift', model = app + 'GalaxySSIHealthMeasurementSave.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthMeasurementSaveTests.swift';
const store = app + 'GalaxySSIHealthOriginalStore.swift';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => clean(fs.readFileSync(path.join(root, f), 'utf8'));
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
function retainedStore(source) {
  const current = verifier(source), previous = verifier(show(base, store));
  if (current === previous) return source;
  assert.equal(current, verifier(show(approved, store)), 'Exact optional destination cancellation hook');
  return source.replace(current, previous);
}
function validate(file, source) {
  if (file === store) { assert.equal(verifier(source), verifier(show(approved, store))); return; }
  assert.equal(source, show(approved, file), 'Exact owned measurement-save source: ' + file);
}
module.exports = {validate, retainedStore};
if (require.main === module) {
  for (const file of [view, model, fixture]) validate(file, read(file));
  validate(store, read(store));
  const revised = verifier(read(store));
  assert.equal((revised.match(/try checkCancellation\(\)/g) || []).length, 5);
  const restored = revised.replace(
    'sha256: String,\n                                          checkCancellation: @escaping () throws -> Void = {}) throws -> Bool {',
    'sha256: String) throws -> Bool {').split('\n').filter(line => line.trim() !== 'try checkCancellation()').join('\n');
  assert.equal(restored, verifier(show(base, store)),
    'Default hook preserves exact prior coordination, scoped access, handles, bounded read loop, byte count and SHA comparison');
  const current = read(view), previous = show(base, view);
  const marker = 'struct GalaxySSIHealthMeasurementExportView: View {';
  assert.equal(current.slice(0, current.indexOf(marker)).replace('import UIKit\n', ''), previous.slice(0, previous.indexOf(marker)),
    'Measurement selection, encoders and receipt schema remain unchanged');
  const document = 'private struct HealthMeasurementDocument: FileDocument {';
  assert.equal(current.slice(current.indexOf(document)), previous.slice(previous.indexOf(document)), 'Encrypted FileDocument behavior remains unchanged');
  assert.equal(between(current, '  private func stamps(', '  private var saveScope:'),
    between(previous, '  private func stamps(', '  private func discardPendingExport('), 'Record revision, linked manifest and original-store helpers remain unchanged');
  assert.equal(between(current, '  private func confirmationText(', 'private struct MeasurementSavePresenter:'),
    between(previous, '  private func confirmationText(', document), 'Confirmation, manifest disclosures and existing localization remain unchanged');
  const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
  const entries = show(approved, project).split('\n').filter(line => /GalaxySSIHealthMeasurementSave(?:Tests)?\.swift/.test(line));
  assert.equal(entries.length, 8);
  for (const line of entries) assert.equal(read(project).split(line).length, 2, 'Owned Xcode registration retained');
  assert.equal((read(fixture).match(/  func test/g) || []).length, 11);
  const mutations = [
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
    const source = read(file); assert(source.includes(from), from);
    assert.throws(() => validate(file, source.replace(from, to)), undefined, from);
  }
  console.log('Measurement save ownership source contracts passed; ' + mutations.length + ' negative mutations. Eleven authored Swift fixtures unexecuted.');
}
