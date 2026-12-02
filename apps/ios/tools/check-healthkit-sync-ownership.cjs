// Source contracts only; no Swift, HealthKit, storage faults or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const sync = app + 'GalaxySSIHealthKitSync.swift', runner = app + 'GalaxySSIHealthKitQueryRunner.swift';
const priorTests = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordsTests.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthKitSyncOwnershipTests.swift';
const approved = '5befbc032630e5ee6e37482975bd286c08210b3e', base = '40c6f3d7a3113ddb6a29b82f3697e41e0e2efda4';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), cache = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!cache.has(key)) cache.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return cache.get(key);
}
const oldValue = '  enum Value: @unchecked Sendable { case samples([HKSample]), total(Double?) }';
const newValue = oldValue.replace('total(Double?)', 'total(Double?), anchored([HKSample], Int, HKQueryAnchor?)');
const oldExpectation = '    let saved = try XCTUnwrap(records.load().healthKitSync?["weight"])\n    XCTAssertEqual(saved.status, .interrupted)\n    XCTAssertEqual(saved.anchor, Data([1]))';
const newExpectation = oldExpectation.replace('.interrupted', '.running');
function retained(file, source) {
  if (file === sync) {
    if (source === show(base, file)) return source;
    assert.equal(source, show(approved, file), 'Exact owned sync lifecycle, conversion and cursor behavior'); return show(base, file);
  }
  const pair = file === runner ? [newValue, oldValue] : file === priorTests ? [newExpectation, oldExpectation] : null;
  if (!pair || !source.includes(pair[0])) return source;
  assert.equal(source.split(pair[0]).length, 2); return source.replace(pair[0], pair[1]);
}
const tokens = [
  'let result = try await queries.run { completion in', 'completion(.success(.anchored([], 0, previous)))',
  'completion(.failure(GalaxySSIHealthKitSync.Failure.invalidAnchor))', 'samples ?? [], deleted?.count ?? 0, anchor',
  'guard case .anchored(let samples, let deleted, let anchor) = result',
  'if more && anchor == previous', 'try checkActive()\n      try records.finishHealthKitSync',
  'if !Task.isCancelled && isActive()', 'GalaxySSIHealthKitImportRequest(owner: records.owner, dataset: records.isolatedFile)',
  'pageOwner == records.owner, pageDataset == records.isolatedFile',
  '.onChange(of: records.owner)', '.onChange(of: records.isolatedFile)', '.onChange(of: focusedScope)',
  '.onDisappear { visible = false; revokePage() }', 'galaxySSIRuntimePlaintextWillClear',
  'UIApplication.protectedDataWillBecomeUnavailableNotification', 'UIApplication.protectedDataDidBecomeAvailableNotification',
  'else if $0 == .background || !authorizing { revokePage() }', 'allowInactive && authorizing && pagePhase == .inactive',
  'owned.matches(request, owner: pageOwner ?? "", dataset: pageDataset)',
  'owned.owner == records.owner && owned.dataset == records.isolatedFile',
  'UIApplication.shared.isProtectedDataAvailable', 'try await waitForForeground(owned)\n        try requireCurrent(owned)',
  'try requireCurrent(owned)\n          authorizing = false', 'isActive: { owns(owned) && !Task.isCancelled }',
  'onCheckpoint: { if owns(owned), !Task.isCancelled', 'try requireCurrent(owned)\n            checkpoints[scope.rawValue] = finished',
  'request = nil; authorizing = false', 'cancelRequest(); pageOwner = nil; pageDataset = nil; clearSnapshots()',
  'if request == owned', 'for _ in 0..<80', 'Task.sleep(nanoseconds: 25_000_000)', 'archive.derivesOverview == true'
];
function contracts(source) { for (const token of tokens) assert(source.includes(token), token); }
module.exports = {retained, contracts};
if (require.main === module) {
  const source = read(sync); contracts(source);
  assert(read(runner).includes(newValue), 'Anchored callback payload must be declared in the shared runner');
  assert(read(priorTests).includes(newExpectation), 'The existing revocation fixture must require no cancellation-time write');
  assert(!source.includes('store.stop(') && !source.includes('updateHandler ='), 'One-shot waits retire locally; no long-running stop');
  for (const file of [sync, runner, priorTests]) assert.equal(retained(file, read(file)), show(base, file), 'Exact extension inverse: ' + file);
  for (const token of tokens) {
    assert.throws(() => contracts(source.replaceAll(token, 'UNREVIEWED')), undefined, token);
    assert.throws(() => retained(sync, source.replaceAll(token, 'UNREVIEWED')), undefined, token);
  }
  const reference = show('7f1e69d52', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthSyncEngine.kt');
  for (const token of ['currentCoroutineContext().ensureActive()', 'catch (cancelled: CancellationException)', 'throw cancelled', 'CHUNK = 120'])
    assert(reference.includes(token), token);
  assert.equal(read(fixture), show(approved, fixture), 'Seven authored native fixture methods, not executed');
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  const pbx = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  assert.equal(pbx.split('GalaxySSIHealthKitSyncOwnershipTests.swift in Sources').length - 1, 2);
  assert.equal(pbx.split('path = GalaxySSIHealthKitSyncOwnershipTests.swift;').length - 1, 1);
  console.log('HealthKit sync ownership source contracts and ' + tokens.length + ' negative mutations passed; native fixtures authored only.');
}
