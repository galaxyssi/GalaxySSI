// Source contracts only; no Swift, notification center, scene or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const source = app + 'GalaxySSIHealthSyncDelivery.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthSyncNotificationOwnershipTests.swift';
const oldFixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordsTests.swift';
const base = '40c6f3d7a3113ddb6a29b82f3697e41e0e2efda4', approved = '230949f4a05935940a3b3883e2a20248fc8d897d';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
const boundary = '@MainActor\nstruct GalaxySSIHealthSyncNotificationLifecycle:';
const requirements = [
  '.onAppear { visible = true; readable = true; refresh() }',
  '.onDisappear { visible = false; suspend() }',
  'destination = nil; readable = true; generation = UUID(); refresh()',
  'else { suspend() }', 'galaxySSIRuntimePlaintextWillClear',
  'UIApplication.protectedDataWillBecomeUnavailableNotification',
  'UIApplication.protectedDataDidBecomeAvailableNotification',
  'publisher(for: GalaxySSIHealthRecords.recordsChanged)',
  'records.owner && !committing', 'if reconciling { rerun = true }',
  'readable = false; destination = nil; rerun = false; generation = UUID()',
  'visible && readable && scene == .active && !Task.isCancelled && generation == id',
  'owner == store.profile.identityFingerprint && UIApplication.shared.isProtectedDataAvailable',
  'guard !reconciling else { rerun = true; return }',
  'reconciling = true', 'reconciling = false',
  'if visible && readable && scene == .active { generation = UUID() }',
  'defer { committing = false }', 'guard let plan = try? ownCommit({ try records.reconcileSyncDelivery(',
  'guard current(id, owner: records.owner) else { throw GalaxySSIHealthRecords.Failure.stale }',
  'try ownCommit { try records.markSyncDeliverySubmitted(receipt, calendar: .current) }',
  'center.removePendingNotificationRequests(withIdentifiers: [receipt.identifier])',
  'center.removeDeliveredNotifications(withIdentifiers: [receipt.identifier])',
  'GalaxySSIHealthSyncDelivery.target(token: token, state: state',
  'guard visible, readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }',
  'GalaxySSIHealthKitSyncView(records: route.records, focusedScope: route.scope)',
  'pendingIDs.subtracting(keepPending)', 'deliveredIDs.subtracting(plan.keepDelivered)'
];
function contracts(text) { for (const token of requirements) assert(text.includes(token), token); }
function validate(text) {
  contracts(text);
  assert.equal(text, show(approved, source), 'Exact lifecycle extension and unchanged receipt policy');
}
module.exports = {contracts, validate};
if (require.main === module) {
  const text = read(source); validate(text);
  assert.equal(text.split(boundary)[0], show(base, source).split(boundary)[0],
    'Receipt schema, incident admission, quiet hours, pause, selected scopes, replay and generic request content unchanged');
  const post = text.indexOf('try await center.add(request)');
  assert(post >= 0);
  const fence = text.indexOf('guard current(id, owner: records.owner) else { throw', post);
  const commit = text.indexOf('try ownCommit { try records.markSyncDeliverySubmitted', post);
  assert(fence > post && commit > fence, 'Fresh owner/lifetime guard must precede the post-await receipt write');
  const open = text.indexOf('  private func openPending()');
  assert(text.indexOf('guard visible, readable', open) < text.indexOf('defaults.removeObject', open));
  const tail = text.split(boundary)[1];
  assert(!/requestAuthorization|HKHealthStore\(|URLSession|FileManager/.test(tail), 'No consent, health query, network or file read added to the notifier');
  for (const token of requirements) {
    assert.throws(() => contracts(text.replaceAll(token, 'UNREVIEWED')), undefined, token);
    assert.throws(() => validate(text.replaceAll(token, 'UNREVIEWED')), undefined, token);
  }
  const prior = read(oldFixture), old = show(base, oldFixture);
  const start = '  func testHealthSyncNotificationAdoptsVisibleAlertAndNeverReplaysSameIncident()';
  const end = '  func testHealthKitSyncIncidentLegacyFailureSurvivesBeginningARetry()';
  assert(prior.indexOf(start) >= 0 && prior.indexOf(end) > prior.indexOf(start));
  assert(old.indexOf(start) >= 0 && old.indexOf(end) > old.indexOf(start));
  assert.equal(prior.slice(prior.indexOf(start), prior.indexOf(end)), old.slice(old.indexOf(start), old.indexOf(end)),
    'Existing sync incident delivery/denial/deselection fixture methods preserved');
  const reference = show('29751b046', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthSyncNotificationDelivery.kt');
  for (const token of ['filterNot { it.handled }', 'incident.scope in selected',
    'settings.notifications && systemAllowed', 'settings.pauseUntil', 'HealthReminderPolicy.quietUntil',
    'records.finishSyncNotice', 'cancel(incident.id)']) assert(reference.includes(token), token);
  assert.equal(read(fixture), show(approved, fixture), 'Seven authored synthetic policy methods, NOT executed');
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  const pbx = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  assert.equal(pbx.split('GalaxySSIHealthSyncNotificationOwnershipTests.swift in Sources').length - 1, 2);
  assert.equal(pbx.split('path = GalaxySSIHealthSyncNotificationOwnershipTests.swift;').length - 1, 1);
  console.log('Sync notice ownership source contracts and ' + requirements.length + ' negative mutations passed; seven native methods authored only.');
}
