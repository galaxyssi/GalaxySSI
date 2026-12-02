// Source contracts only; no Swift, scene, notification center or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const source = app + 'GalaxySSIHealthRecordingReminderView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordingDeliveryTests.swift';
const base = 'db4c620b8cb39e15d07033c4d212d57e2bbb9d0a', approved = 'f68cc55ed818783bd62f6e3b0671bcdeb929e2d9';
const boundary = '@MainActor\nstruct GalaxySSIHealthRecordingReminderView: View {';
const clean = text => text.replace(/\r\n/g, '\n'), read = f => deferral(f, clean(fs.readFileSync(path.join(root, f), 'utf8'))), memo = new Map();
function deferral(file, text) {
  const tool = path.join(__dirname, 'check-recording-reminder-deferral.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, text) : text;
}
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
function prefix(text) {
  assert.equal(text.split(boundary).length, 2, 'One reminder page boundary');
  return text.slice(0, text.indexOf(boundary));
}
function retained(file, text) {
  if (file !== source || !prefix(text).includes('private func current(_ pass: UUID')) return text;
  assert.equal(prefix(text), prefix(show(approved, file)), 'Exact recording scheduler lifecycle extension');
  return prefix(show(base, file)) + text.slice(text.indexOf(boundary));
}
const requirements = [
  '.onAppear { visible = true; readable = true; refresh() }',
  '.onDisappear { visible = false; suspend() }',
  'else { suspend() }', 'readable = true; generation = UUID(); refresh()',
  'galaxySSIRuntimePlaintextWillClear', 'UIApplication.protectedDataWillBecomeUnavailableNotification',
  'UIApplication.protectedDataDidBecomeAvailableNotification', 'UIApplication.significantTimeChangeNotification',
  'publisher(for: GalaxySSIHealthRecords.recordsChanged)',
  'publisher(for: GalaxySSIHealthRecordingReminders.changed)',
  'store.profile.identityFingerprint && !committing',
  'guard visible, readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }',
  'if reconciling { rerun = true }', 'readable = false; rerun = false; generation = UUID()',
  'visible && readable && scene == .active && !Task.isCancelled && generation == pass',
  'owner == store.profile.identityFingerprint && UIApplication.shared.isProtectedDataAvailable',
  'guard !reconciling else { rerun = true; return }', 'reconciling = true', 'reconciling = false',
  'if visible && readable && scene == .active { generation = UUID() }',
  'defer { committing = false }', 'guard let ledger = try? ownCommit({ try records.loadRecordingReminders(',
  'guard current(pass, owner: owner) else { throw GalaxySSIHealthRecords.Failure.stale }',
  'guard current(pass, owner: owner), fresh?.settings.version == ledger.settings.version,',
  'fresh?.history == ledger.history else { throw GalaxySSIHealthRecords.Failure.stale }',
  'center.removePendingNotificationRequests(withIdentifiers: [id])',
  'center.removeDeliveredNotifications(withIdentifiers: [id])',
  '"notification_body", "Open GalaxySSI to review."', '"notification_title", "GalaxySSI reminder"'
];
function contracts(text) { for (const token of requirements) assert(prefix(text).includes(token), token); }
function validate(text) {
  contracts(text);
  assert.equal(prefix(text), prefix(show(approved, source)), 'Exact reviewed lifecycle source');
}
module.exports = {retained, contracts};
if (require.main === module) {
  const text = read(source), scheduler = prefix(text);
  validate(text);
  let normalized = retained(source, text);
  const page = path.join(__dirname, 'check-reminder-page-ownership.cjs');
  if (fs.existsSync(page)) normalized = require(page).retained(source, normalized);
  assert.equal(normalized, show(base, source), 'Only the scheduler extension and independently guarded page increment may differ');
  assert.equal(read(app + 'GalaxySSIHealthRecordingReminders.swift'), show(base, app + 'GalaxySSIHealthRecordingReminders.swift'),
    'Reminder schema, quiet/pause policy, seven-day horizon, snapshot and date-scoped IDs unchanged');
  const records = app + 'GalaxySSIHealthRecords.swift', oldFixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordsTests.swift';
  function slice(text, start, end) {
    assert(text.indexOf(start) >= 0 && text.indexOf(end) > text.indexOf(start));
    return text.slice(text.indexOf(start), text.indexOf(end));
  }
  assert.equal(slice(read(records), '  func loadRecordingReminders(', '  @discardableResult\n  func reconcileSleepReminders('),
    slice(show(base, records), '  func loadRecordingReminders(', '  @discardableResult\n  func reconcileSleepReminders('),
    'Encrypted persistence and optimistic action/settings versions unchanged');
  assert.equal(slice(read(oldFixture), '  func testDailyHealthReminderDoesNotBackfillAndRejectsStaleActions()', '  @MainActor\n  func testExactTableDuplicate'),
    slice(show(base, oldFixture), '  func testDailyHealthReminderDoesNotBackfillAndRejectsStaleActions()', '  @MainActor\n  func testExactTableDuplicate'),
    'Existing durable reminder fixture source retained');
  const queries = ['await center.notificationSettings()', 'await center.pendingNotificationRequests()', 'await center.deliveredNotifications()'];
  for (let i = 0; i < queries.length; i++) {
    const at = scheduler.indexOf(queries[i]), fence = scheduler.indexOf('guard current(pass, owner: owner)', at);
    assert(at >= 0 && fence > at);
    assert(fence < scheduler.indexOf(i < 2 ? queries[i + 1] : 'let now = Date()', at), 'Fence before the next OS query or private read');
  }
  const add = scheduler.indexOf('try await center.add('), firstFence = scheduler.indexOf('guard current(pass, owner: owner)', add);
  const load = scheduler.indexOf('let fresh = try records.load()', add);
  assert(add >= 0 && firstFence > add && firstFence < load, 'Reject retired work before decrypting after add');
  assert(scheduler.indexOf('guard current(pass, owner: owner), fresh?', load) > load, 'Fence again after reading');
  assert(/} catch \{\s+center.removePendingNotificationRequests\(withIdentifiers: \[id\]\)\s+center.removeDeliveredNotifications\(withIdentifiers: \[id\]\)\s+return/.test(scheduler),
    'Clean only this date-scoped submission, then stop the retired or failed pass');
  assert(!/requestAuthorization|HKHealthStore\(|URLSession|recordingReminders\s*=/.test(scheduler), 'No automatic permission prompt, health query, network or receipt/schema write');
  for (const token of requirements) assert.throws(() => validate(text.replaceAll(token, 'UNREVIEWED')), undefined, token);
  assert.throws(() => retained(source, text.replace('let calendar = Calendar.autoupdatingCurrent', 'UNREVIEWED')));
  const android = show('3e1f4a9a00167242ac6c8dd2d02bee48e3d0eeb1', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthReminderWork.kt');
  for (const token of ['ExistingWorkPolicy.APPEND_OR_REPLACE', '@Synchronized fun refresh', 'settings.enabled && settings.notifications && systemAllowed(context)',
    'HealthReminderDelivery.IN_APP_ONLY', '.setOnlyAlertOnce(true)', '.setPublicVersion(public)']) assert(android.includes(token), token);
  assert.equal(read(fixture), show(approved, fixture), 'Seven synthetic reminder policy methods are authored source only');
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  const pbx = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  assert.equal(pbx.split('GalaxySSIHealthRecordingDeliveryTests.swift in Sources').length - 1, 2);
  assert.equal(pbx.split('path = GalaxySSIHealthRecordingDeliveryTests.swift;').length - 1, 1);
  console.log('Recording notification lifetime source contracts and ' + (requirements.length + 1) + ' negative mutations passed; seven native methods authored only.');
}
