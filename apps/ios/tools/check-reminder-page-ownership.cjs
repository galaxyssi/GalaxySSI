// Source contracts only; no Swift, UI, OS authorization or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const parent = app + 'GalaxySSIHealthRecordingReminderView.swift', detail = app + 'GalaxySSIHealthRecordingReminderDetailView.swift';
const center = app + 'GalaxySSIHealthCenterView.swift', fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthReminderPageOwnershipTests.swift';
const base = '43a33aa39', approved = 'a84205e4efdb4824221ec54050a5d2a6e2786ecb';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => recordingLifetime(f, clean(fs.readFileSync(path.join(root, f), 'utf8'))), memo = new Map();
function recordingLifetime(file, text) {
  const tool = path.join(__dirname, 'check-recording-notification-ownership.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, text) : text;
}
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
const boundary = '@MainActor\nstruct GalaxySSIHealthRecordingReminderView: View {';
const oldNavigation = '        overviewDestination = nil\n        comparisonPeriod = nil';
const newNavigation = '        if phase == .background { overviewDestination = nil }\n        comparisonPeriod = nil';
function retained(file, text) {
  text = recordingLifetime(file, text);
  if (file === center && text.includes(newNavigation)) {
    assert.equal(text.split(newNavigation).length, 2); return text.replace(newNavigation, oldNavigation);
  }
  if (file === parent && text.includes('  @State private var authorizationRequest: GalaxySSIHealthKitImportRequest?')) {
    assert.equal(text.split(boundary).length, 2);
    const owned = text.slice(text.indexOf(boundary));
    assert.equal(owned, show(approved, file).slice(show(approved, file).indexOf(boundary)), 'Exact owned reminder page');
    return text.slice(0, text.indexOf(boundary)) + show(base, file).slice(show(base, file).indexOf(boundary));
  }
  return text;
}
const parentTokens = [
  'visible && pagePhase == .active && scene == .active && pageOwner == records.owner',
  'pageDataset == records.isolatedFile && UIApplication.shared.isProtectedDataAvailable',
  'private var canAct: Bool { ready && loaded }',
  '.onChange(of: records.owner)', '.onChange(of: records.isolatedFile)',
  '.onDisappear { visible = false; suspendPage(clearRoute: false) }',
  'authorizationPrompt && $0 == .inactive { clearSnapshots() }',
  'suspendPage(clearRoute: $0 == .background)', 'galaxySSIRuntimePlaintextWillClear',
  'UIApplication.protectedDataWillBecomeUnavailableNotification', 'UIApplication.protectedDataDidBecomeAvailableNotification',
  'route.owner == records.owner, route.dataset == records.isolatedFile',
  '.background(NavigationLink(isActive:', 'GalaxySSIHealthRecordingReminderDetailView(records: records, day: day, record: record)',
  'GalaxySSIHealthKitSyncView(records: records, focusedScope: scope)',
  'guard canAct, fresh.history.contains(item)', 'records.load().syncIncident(incident.scope)',
  'guard canAct, current == incident',
  'try ownCommit { try records.acknowledgeHealthKitIncident(incident) }',
  'guard canAct, !authorizationPrompt else { return }',
  'authorizationRequest = nil; authorizationPrompt = false',
  'owned.matches(authorizationRequest, owner: pageOwner ?? "", dataset: pageDataset)',
  'owned.owner == records.owner && owned.dataset == records.isolatedFile',
  'allowInactive && authorizationPrompt && pagePhase == .inactive',
  'try requireAuthorization(owned, allowInactive: true)',
  'try await waitForForeground(owned)\n        try requireAuthorization(owned)\n        guard canAct else',
  'object: owned.owner', 'if authorizationRequest == owned',
  'for _ in 0..<80', 'Task.sleep(nanoseconds: 25_000_000)',
  'if note.object as? String == records.owner, !committing, !loading',
  'guard ready, !loading else { return }',
  'guard ready else { clearSnapshots(); return }',
  'if archive.recordingReminders == nil, loaded { fresh.settings.version = ledger.settings.version }',
  'set: { if canAct { draft[keyPath: key] = $0 } }',
  'guard canAct, draft != ledger.settings else'
];
const detailTokens = [
  'visible && phase == .active && scene == .active && owner == records.owner',
  'dataset == records.isolatedFile && UIApplication.shared.isProtectedDataAvailable',
  '.onChange(of: records.owner)', '.onChange(of: records.isolatedFile)',
  '.onDisappear { visible = false; clear() }', 'galaxySSIRuntimePlaintextWillClear',
  'UIApplication.protectedDataWillBecomeUnavailableNotification',
  'owner = nil; dataset = nil; ledger = nil',
  'private var canAct: Bool { ready && ledger != nil }',
  'guard ready else { ledger = nil; return }',
  'guard canAct else { return }',
  'guard ready, !loading else', 'fresh.history.contains(item), eligible(item, settings: fresh.settings)',
  'records.updateRecordingReminder(item, complete: complete',
  'private func disable(_ expected:', 'var disabled = expected',
  'catch { ledger = nil; failed = true }'
];
function contracts(file, text) {
  for (const token of file === parent ? parentTokens : detailTokens) assert(text.includes(token), token);
}
module.exports = {retained, contracts};
if (require.main === module) {
  const source = read(parent), child = read(detail);
  contracts(parent, source); contracts(detail, child);
  assert.equal(source.split(boundary)[0], show(base, parent).split(boundary)[0], 'Recording notification scheduler not changed by this page increment');
  assert.equal(child, show(approved, detail));
  assert.equal(retained(parent, source), show(base, parent));
  assert(read(center).includes(newNavigation), 'Transient permission inactivity must retain the public navigation destination');
  assert.equal(retained(center, read(center)), show(base, center), 'Only the background-only navigation reset may change in the shared center');
  for (const file of [parent, detail]) {
    const text = read(file), tokens = file === parent ? parentTokens : detailTokens;
    for (const token of tokens) assert.throws(() => contracts(file, text.replaceAll(token, 'UNREVIEWED')), undefined, token);
  }
  const at = source.indexOf('syncAuthorization = fresh');
  const guardAt = source.lastIndexOf('try requireAuthorization(owned)', at);
  assert(guardAt >= 0 && !source.slice(guardAt, at).includes('await '), 'Synchronous ownership fence immediately before publication');
  assert(source.indexOf('guard canAct else { throw CancellationError() }', guardAt) < at);
  const recordSource = 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthRecordStore.kt';
  const android = show('4483873d0', recordSource);
  assert(android.includes('healthSyncIncident(expected.scope) != expected || expected.handled'));
  assert(android.includes('notifySyncIncidents()'));
  assert.equal(read(fixture), show(approved, fixture), 'Seven authored synthetic owner/dataset/version methods, not executed');
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  const pbx = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  for (const name of ['GalaxySSIHealthRecordingReminderDetailView', 'GalaxySSIHealthReminderPageOwnershipTests']) {
    assert.equal(pbx.split(name + '.swift in Sources').length - 1, 2);
    assert.equal(pbx.split('path = ' + name + '.swift;').length - 1, 1);
  }
  console.log('Reminder page ownership source contracts and ' + (parentTokens.length + detailTokens.length) + ' negative mutations passed; seven native methods authored only.');
}
