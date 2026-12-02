// Source contracts only; no Swift, UserNotifications, native fixtures or UI execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const source = app + 'GalaxySSIHealthReviewDelivery.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecognitionNotificationTests.swift';
const base = '40c6f3d7a3113ddb6a29b82f3697e41e0e2efda4', approved = '18b6b84a1a6474cad84b24186b011914dd373eb7';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
const helperStart = '  @MainActor\n  static func recognition(', helperEnd = '  static func request(';
const lifecycleStart = '@MainActor\nstruct GalaxySSIHealthReviewNotificationLifecycle:';
function helper(text) {
  assert.equal(text.split(helperStart).length, 2);
  const start = text.indexOf(helperStart), end = text.indexOf(helperEnd, start);
  assert(end > start); return text.slice(start, end);
}
function lifecycle(text) { assert.equal(text.split(lifecycleStart).length, 2); return text.slice(text.indexOf(lifecycleStart)); }
function retained(file, text) {
  if (file !== source || (!text.includes(helperStart) && !text.includes('@State private var reconciling = false'))) return text;
  const ownedHelper = helper(text), ownedLifecycle = lifecycle(text);
  assert.equal(ownedHelper, helper(show(approved, file)), 'Exact recognition target/version/original gate');
  assert.equal(ownedLifecycle, lifecycle(show(approved, file)), 'Exact serial, privacy-bound notification lifetime');
  return text.replace(ownedHelper, '').replace(ownedLifecycle, lifecycle(show(base, file)));
}
const requirements = [
  'guard reminder.kind == .report else', 'job.original.id == reminder.target',
  'reminder.versions.contains(job.version)', 'job.phase == .completed', 'job.original.kind.isReport',
  'job.reportImportOutcome?.releaseOriginal != true', '!removed.contains(job.original.id)',
  'originals.contains(job.original)', 'job.reviewPages.contains { !$0.lines.isEmpty } || job.reportVision?.rows.isEmpty == false',
  '($0.addedAt, $0.id.uuidString) < ($1.addedAt, $1.id.uuidString)',
  '.onDisappear { visible = false; suspend() }', 'galaxySSIRuntimePlaintextWillClear',
  'destination = nil; readable = true; generation = UUID(); refresh()',
  'UIApplication.protectedDataWillBecomeUnavailableNotification', 'UIApplication.protectedDataDidBecomeAvailableNotification',
  'generation == id', 'owner == store.profile.identityFingerprint && UIApplication.shared.isProtectedDataAvailable',
  'visible && readable && scene == .active && !Task.isCancelled',
  'guard !reconciling else { rerun = true; return }', 'reconciling = true',
  'if visible && readable && scene == .active { generation = UUID() }',
  'if reconciling { rerun = true }', 'defer { committing = false }',
  'records.owner && !committing', 'publisher(for: GalaxySSIHealthRecords.recordsChanged)',
  'guard current(id, owner: records.owner) else { throw',
  'try ownCommit { try records.markReviewDeliverySubmitted(ticket, calendar: Calendar.current) }',
  'center.removePendingNotificationRequests(withIdentifiers: [ticket.identifier])',
  'center.removeDeliveredNotifications(withIdentifiers: [ticket.identifier])',
  'let reports = GalaxySSIHealthReviewReminders.jobs(in: archive).filter { $0.kind == .report }',
  'recognition(for: $0, in: archive, originals: listing.originals)?.original.id',
  'reportOriginal(for: $0, in: listing.originals, reviews: reviews)?.id',
  'initialLocalReview: recognition', 'recognition(for: job, in: archive, originals: listing.originals)',
  'GalaxySSIHealthReviewDelivery.target(for: token, jobs: GalaxySSIHealthReviewReminders.jobs(in: archive)',
  'guard visible, readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }'
];
function contracts(text) { for (const token of requirements) assert(text.includes(token), token); }
module.exports = {retained, contracts};
if (require.main === module) {
  const text = read(source); contracts(text);
  let prior = retained(source, text);
  const companion = path.join(__dirname, 'check-recognition-review-reminders.cjs');
  if (fs.existsSync(companion)) prior = require(companion).retained(source, prior);
  assert.equal(prior, show(base, source), 'All existing delivery policy, quiet hours, opt-in, privacy and staged gates retained');
  assert(!/requestAuthorization|URLSession|CBCentralManager|Data\(contentsOf:/.test(helper(text) + lifecycle(text)));
  for (const token of requirements) {
    assert.throws(() => contracts(text.replaceAll(token, 'UNREVIEWED')), undefined, token);
    assert.throws(() => retained(source, text.replaceAll(token, 'UNREVIEWED')), undefined, token);
  }
  const reference = show('b705e3c6ca0e99fc9dee1534f9c43cafa8774993',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthReportNotificationDelivery.kt');
  for (const token of ['settings.reportReviews && settings.notifications && systemAllowed', 'settings.pauseUntil',
    'HealthReminderPolicy.quietUntil', 'HealthReminderState.PENDING', 'store.finishReportNotice', 'cancel(notice.id)'])
    assert(reference.includes(token), token);
  assert.equal(read(fixture), show(approved, fixture), 'Seven authored synthetic fixtures, not executed');
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  const project = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  assert.equal(project.split('GalaxySSIHealthRecognitionNotificationTests.swift in Sources').length - 1, 2);
  assert.equal(project.split('path = GalaxySSIHealthRecognitionNotificationTests.swift;').length - 1, 1);
  console.log('Recognition notification source contracts and ' + requirements.length + ' negative mutations passed; seven native methods authored only.');
}
