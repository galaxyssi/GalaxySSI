// Source contracts only; no Swift, HealthKit query, XCTest, authorization or device execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c52aa599f', approved = '727203a9edf0d48a5a7bc588a11445ceed39f8ab';
const core = app + 'GalaxySSIHealthKitImport.swift', view = app + 'GalaxySSIHealthKitImportView.swift';
const runner = app + 'GalaxySSIHealthKitQueryRunner.swift', tests = 'apps/ios/GalaxySSITests/GalaxySSIHealthKitQueryRunnerTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', cache = new Map();
const clean = text => text.replace(/\r\n/g, '\n'), read = f => require('./check-healthkit-sync-ownership.cjs').retained(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function show(ref, file) {
  const key = ref + ':' + file;
  if (!cache.has(key)) cache.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return cache.get(key);
}
function once(text, from, to = '') { assert.equal(text.split(from).length, 2, from); return text.replace(from, to); }
function between(text, from, to) {
  assert.equal(text.split(from).length, 2, from);
  const a = text.indexOf(from), b = text.indexOf(to, a + from.length);
  assert(b > a, to); return text.slice(a, b);
}
function restoreBlock(text, file, from, to, oldFrom = from) {
  const block = between(text, from, to);
  assert.equal(block, between(show(approved, file), from, to), 'Exact owned query or lifecycle hook');
  return once(text, block, between(show(base, file), oldFrom, to));
}
function retained(file, text) {
  text = require('./check-healthkit-sync-ownership.cjs').retained(file, text);
  if (file === core && text.includes('  private let queries: GalaxySSIHealthKitQueryRunner')) {
    text = restoreBlock(text, file, '  private let store: HKHealthStore', '  static let limit', '  private let store = HKHealthStore()');
    text = restoreBlock(text, file, '  private func readSamples(', '  static func convert(');
  }
  if (file === view && text.includes('  @State private var request: GalaxySSIHealthKitImportRequest?')) {
    text = once(text, 'import UIKit\n');
    text = restoreBlock(text, file, '  @State private var request:', '  @State private var imported:', '  @State private var token = UUID()');
    text = once(text, '    let request: GalaxySSIHealthKitImportRequest\n');
    text = once(text, '      if scene == .active && pageOwner == records.owner && pageDataset == records.isolatedFile {', '      if scene == .active {');
    const progress = '        if task != nil {\n          ProgressView()\n' +
      '          Button(GalaxySSILocalization.string("galaxyssi.common.cancel", fallback: "Cancel", language: language), action: clear)\n        }';
    text = once(text, progress, '        if task != nil { ProgressView() }');
    text = once(text, '    .privacySensitive()\n');
    text = restoreBlock(text, file, '    .onAppear { visible = true; pagePhase = scene; bindPage() }', '  private func prepare()',
      '    .onAppear { loadSourceState(); loadImportHistory() }');
    text = restoreBlock(text, file, '  private func prepare()', '  private func t(');
  }
  return text;
}
function validate(file, text) {
  text = require('./check-healthkit-sync-ownership.cjs').retained(file, text);
  assert([core, view, runner, tests].includes(file));
  assert.equal(text, show(approved, file), 'Exact reviewed HealthKit ownership source or authored fixture');
  if ([core, view].includes(file)) assert.equal(retained(file, text), show(base, file),
    'All scopes, conversion, provenance, saved-source selection and coverage outside owned hooks retained');
}
module.exports = {retained, validate};
if (require.main === module) {
  for (const file of [core, view, runner, tests]) validate(file, read(file));
  const bridge = read(runner), provider = read(core);
  assert(!bridge.includes('store.stop') && !provider.includes('store.stop'), 'Do not use the long-running stop API for one-shot reads');
  assert.equal((provider.match(/queries.run/g) || []).length, 2, 'Sample and statistics reads both retire their awaiter');
  assert(bridge.indexOf('self.pending = nil') < bridge.indexOf('pending.continuation.resume(with: result)'));
  const save = between(read(view), '  private func save(_ expected:', '  private func recordRead(');
  const waited = save.indexOf('try await waitForForeground(owned)'), fence = save.indexOf('try requireCurrent(owned)');
  assert(waited >= 0 && fence > waited && fence < save.indexOf('records.importHealthKit(fresh)'));
  const owned = show(approved, project).split('\n').filter(line => /GalaxySSIHealthKitQueryRunner(?:Tests)?\.swift/.test(line));
  assert.equal(owned.length, 8);
  for (const line of owned) assert.equal(read(project).split(line).length, 2, 'Unique app/test target registration');
  const mutations = [
    [runner, 'pending.id == id', 'true'],
    [runner, 'self.pending = nil', ''],
    [runner, 'guard pending == nil', 'guard true'],
    [runner, 'try Task.checkCancellation()', ''],
    [runner, '.failure(CancellationError())', '.success(.total(nil))'],
    [runner, 'current == self && self.owner == owner && self.dataset == dataset', 'true'],
    [core, 'queries.run { complete in', 'withCheckedThrowingContinuation { complete in'],
    [core, 'if samples.count > Self.limit', 'if false'],
    [core, 'complete(.success(.total(nil)))', 'complete(.success(.total(0)))'],
    [view, 'guard current(request), !Task.isCancelled', 'guard !Task.isCancelled'],
    [view, 'owned.owner == records.owner && owned.dataset == records.isolatedFile', 'true'],
    [view, 'owned.matches(request, owner: pageOwner ?? "", dataset: pageDataset)', 'true'],
    [view, 'expected.request.owner == records.owner, expected.request.dataset == records.isolatedFile', 'true'],
    [view, 'try requireCurrent(owned)', ''],
    [view, 'pagePhase = phase', ''],
    [view, 'allowInactive && pagePhase == .inactive', 'allowInactive'],
    [view, 'if pagePhase == .active { return }', 'return'],
    [view, 'try await waitForForeground(owned)', 'try requireCurrent(owned)'],
    [view, 'UIApplication.shared.isProtectedDataAvailable', 'true'],
    [view, '.onChange(of: records.owner) { _ in bindPage() }', ''],
    [view, '.onChange(of: records.isolatedFile) { _ in bindPage() }', ''],
    [view, 'if phase == .background { revokePage() }', ''],
    [view, 'visible = false; revokePage()', 'visible = false'],
    [view, 'request = nil\n    task?.cancel()', 'task?.cancel()'],
    [tests, 'XCTAssertFalse(request.matches(nil, owner: "fixture", dataset: file))', ''],
    [tests, 'XCTAssertEqual(h.completed, 0)', '']
  ];
  for (const [file, from, to] of mutations) {
    assert(read(file).includes(from), from); assert.throws(() => validate(file, read(file).replace(from, to)), undefined, from);
  }
  assert.equal((read(tests).match(/^  func test/gm) || []).length, 7);
  console.log('HealthKit import ownership source contracts passed: 26 rejected mutations; seven synthetic Swift methods authored only.');
}
