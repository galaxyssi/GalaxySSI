// Source contracts only; no Swift, calendar runtime, OS notification or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const model = app + 'GalaxySSIHealthRecordingReminders.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordingDeliveryTests.swift';
const base = 'afb19e466', approved = '15fef696a553edc8b7f114ebeb89daad24655684';
const clean = text => text.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
function retained(file, text) {
  if (![model, fixture].includes(file) || text === show(base, file)) return text;
  assert.equal(text, show(approved, file), 'Exact recording deferral extension: ' + file);
  return show(base, file);
}
const oldBlock = [
  '        if let item, item.completedAt != nil || item.disabled { return nil }',
  '        let target = item?.snoozedUntil ?? item?.scheduledAt ?? due',
  '        guard target >= effectiveAt, target >= (settings.pausedUntil ?? .distantPast) else { return nil }'
].join('\n');
const newBlock = [
  '        if let item {',
  '          if item.completedAt != nil || item.disabled { return nil }',
  '        } else {',
  '          // Admission gates new occurrences; existing snapshots may wait through a pause.',
  '          guard due >= effectiveAt, due >= (settings.pausedUntil ?? .distantPast) else { return nil }',
  '        }',
  '        let target = item?.snoozedUntil ?? item?.scheduledAt ?? due'
].join('\n');
const requirements = [
  newBlock, 'guard settings.enabled, settings.notifications, let effectiveAt = settings.effectiveAt',
  'let item = history.first { $0.day == key }',
  'let allowed = settings.nextDelivery(target, calendar: calendar)',
  'guard allowed > now, allowed < end else { return nil }', 'return (key, allowed)',
  'return (0..<7).compactMap { offset in', 'let end = calendar.date(byAdding: .day, value: 1, to: day)'
];
const names = [
  'testExistingPendingReminderDefersToPauseEndWithoutChangingItsSnapshot',
  'testPauseDoesNotAdmitANewOccurrenceBeforePauseEnd',
  'testResavingPlanDoesNotReapplyAdmissionToAnExistingOccurrence',
  'testNewPlanStillRejectsScheduleBeforeItsEffectiveTime',
  'testSnoozeBeforePauseEndDefersTheSameDayToPauseEnd',
  'testSnoozeAfterPauseEndKeepsTheLaterUserSelectedTime',
  'testPauseAcrossMidnightDoesNotRelabelOrNotifyAnExpiredOccurrence',
  'testQuietWindowAfterPauseDefersTheOriginalOccurrenceAgain'
];
function validate(text, tests) {
  for (const token of requirements) assert(text.includes(token), token);
  for (const name of names) assert(tests.includes('func ' + name + '('), name);
  assert.equal(text, show(approved, model));
  assert.equal(tests, show(approved, fixture));
}
module.exports = {retained, validate};
if (require.main === module) {
  const text = read(model), tests = read(fixture);
  validate(text, tests);
  assert.equal(text.split(newBlock).length, 2);
  assert.equal(text.replace(newBlock, oldBlock), show(base, model), 'Only admission versus delivery may change; schema and shared quiet/pause kernel retained');
  const added = tests.indexOf('\n  func ' + names[0] + '(');
  assert(added > 0 && tests.endsWith('}\n'));
  const currentAssertion = '    XCTAssertEqual(value.upcoming(at: instant(hour: 8), calendar: calendar).first?.1, instant(hour: 12))';
  const priorAssertion = '    XCTAssertFalse(value.upcoming(at: instant(hour: 8), calendar: calendar).contains { $0.0 == "2026-11-05" })';
  const prior = (tests.slice(0, added) + '}\n').replace('testQuietHoursAndPauseDeferWithoutHandlingTheOccurrence',
    'testQuietHoursDeferAndPauseSuppressesWithoutHandlingTheOccurrence').replace(currentAssertion, priorAssertion);
  assert.equal(prior, show(base, fixture), 'Seven original methods retained except the intentional existing-pause expectation update');
  assert.equal((tests.match(/^  func test/gm) || []).length, 15, 'Eight additional authored native methods; none executed');
  const upcoming = text.slice(text.indexOf('    func upcoming('), text.indexOf('    func keepsDelivered('));
  assert(!/history\s*=|history\.(insert|append|remove)|settings\s*=|completedAt\s*=|version\s*=/.test(upcoming), 'Scheduling cannot rewrite history, handling or revisions');
  for (const token of requirements) assert.throws(() => validate(text.replaceAll(token, 'UNREVIEWED'), tests), undefined, token);
  for (const name of names) assert.throws(() => validate(text, tests.replace('func ' + name + '(', 'func UNREVIEWED(')), undefined, name);
  assert.throws(() => retained(model, text.replace('var notifications = false', 'var notifications = true')));
  assert.equal(read(app + 'GalaxySSIHealthRecordingReminderView.swift'), show(base, app + 'GalaxySSIHealthRecordingReminderView.swift'),
    'Owned scheduler, authorization and reminder page unchanged');
  const reference = '3e1f4a9a00167242ac6c8dd2d02bee48e3d0eeb1', android = 'apps/android/app/src/main/java/com/galaxyssi/chat/';
  const policy = show(reference, android + 'HealthReminderPolicy.kt'), work = show(reference, android + 'HealthReminderWork.kt');
  assert(policy.includes('due in maxOf(settings.effectiveAt, settings.pauseUntil)..now'), 'Android admits a new occurrence only after effective/pause time');
  for (const token of ['val pending = store.pendingDelivery(now)', 'maxOf(quietUntil ?: 0, settings.pauseUntil)',
    'pending.forEach { event ->', 'now >= settings.pauseUntil && quietUntil == null']) assert(work.includes(token), token);
  console.log('Existing reminder deferral source contracts and ' + (requirements.length + names.length + 1) + ' negative source mutations passed; native fixtures not executed.');
}
