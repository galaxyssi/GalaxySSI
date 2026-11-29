// Source contracts only: no Swift, notifications or native privacy acceptance.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447', file = app + 'GalaxySSIHealthAgentLab.swift';
const read = f => {
  const source = fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n');
  const noteScope = path.join(__dirname, 'check-local-lab-self-note.cjs');
  if (!fs.existsSync(noteScope)) return source;
  const note = require(noteScope);
  if (f === file) return note.retainedCore(source);
  if (f === app + 'GalaxySSIHealthAgentLabView.swift') return note.retainedView(source);
  if (f === 'apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift') return note.retainedFixture(source);
  return source;
};
const old = f => cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000}).replace(/\r\n/g, '\n');
const changes = [
  ['    let through: Date\n    var actionID:', '    let through: Date\n    var overviewConsent: UUID? = nil\n    var actionID:'],
  ['    var actionID: String { "local-lab-review:" + record.id.uuidString }\n',
    '    var actionID: String { "local-lab-review:" + record.id.uuidString }\n    func permits(_ policy: Policy) -> Bool {\n      policy.allowed && overviewConsent != nil && overviewConsent == policy.event\n    }\n'],
  ['    guard policy.allowed, GalaxySSIHealthAgentLab.Policy(archive) == policy, archive.localCareAllowed == true,',
    '    guard policy.allowed, let overviewConsent = policy.event,\n      GalaxySSIHealthAgentLab.Policy(archive) == policy, archive.localCareAllowed == true,'],
  ['    let ref = GalaxySSIHealthAgentLab.Recheck(record: .init(expected), permission: permission, conversation: conversation, through: through)',
    '    let ref = GalaxySSIHealthAgentLab.Recheck(record: .init(expected), permission: permission, conversation: conversation,\n      through: through, overviewConsent: overviewConsent)'],
  ['    guard let ref = reminder.labReview, reminder.appointment == nil, reminder.journalReview == nil,\n',
    '    guard let ref = reminder.labReview, reminder.appointment == nil, reminder.journalReview == nil,\n      ref.permits(GalaxySSIHealthAgentLab.Policy(archive)),\n']
];
function retained(source) {
  for (const [before, after] of [...changes].reverse()) {
    assert.equal(source.split(after).length, 2, after); source = source.replace(after, before);
  }
  return source;
}
function validate(source) { assert.equal(retained(source), old(file), 'All other local read/write/reminder policies retained'); }
const viewChanges = [
  ['  @State private var reminders: [String: GalaxySSIHealthCareFollowUp.Reminder] = [:]\n',
    '  @State private var reminders: [String: GalaxySSIHealthCareFollowUp.Reminder] = [:]\n  @State private var reminderReplacements: [String: UUID] = [:]\n'],
  ['    replacing = reminders["local-lab-review:" + row.id.uuidString]?.id',
    '    replacing = reminderReplacements["local-lab-review:" + row.id.uuidString]'],
  ['      let archive = try records.load()\n',
    '      let archive = try records.load()\n      reminderReplacements = (archive.localCareFollowUps ?? [:]).filter { $0.value.labReview != nil }.mapValues(\\.id)\n'],
  ['    reminders = [:]; replacing = nil; confirming = false; limit = 30',
    '    reminders = [:]; reminderReplacements = [:]; replacing = nil; confirming = false; limit = 30']
];
function validateView(source) {
  for (const [before, after] of [...viewChanges].reverse()) {
    assert.equal(source.split(after).length, 2, after); source = source.replace(after, before);
  }
  assert.equal(source, old(app + 'GalaxySSIHealthAgentLabView.swift'), 'UI retains exact confirmed replacement CAS and filtered display');
}
module.exports = {retained, validate, validateView};
if (require.main === module) {
  const source = read(file); validate(source);
  let negatives = 0;
  const view = read(app + 'GalaxySSIHealthAgentLabView.swift'); validateView(view);
  for (const [before, after] of viewChanges) { assert.throws(() => validateView(view.replace(after, before))); negatives++; }
  for (const [before, after] of changes) { assert.throws(() => validate(source.replace(after, before))); negatives++; }
  for (const [before, after] of [
    ['policy.allowed && overviewConsent != nil && overviewConsent == policy.event', 'policy.allowed'],
    ['overviewConsent == policy.event', 'overviewConsent != policy.event'],
    ['overviewConsent: overviewConsent)', 'overviewConsent: UUID())'],
    ['ref.permits(GalaxySSIHealthAgentLab.Policy(archive)),', 'true,']
  ]) { assert(source.includes(before)); assert.throws(() => validate(source.replace(before, after))); negatives++; }
  const android = read('apps/android/app/src/main/java/com/galaxyssi/chat/HealthAgentLab.kt');
  for (const token of ['privacy.withCurrentPolicy(permission)', 'permission.version', 'care.scheduleLocalRecheck(']) assert(android.includes(token), token);
  const fixtures = read('apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift');
  assert.equal((fixtures.match(/func test/g) || []).length, 10);
  const start = fixtures.indexOf('\n  func testRecheckCannotReviveAfterOverviewConsentIsReplaced()');
  assert(start > 0);
  assert.equal(fixtures.slice(0, start) + '}\n', old('apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift'), 'Original eight fixtures unchanged');
  for (const token of ['testLegacyRecheckRemainsDecodableWithoutInventingConsent', 'XCTAssertNil(decoded.overviewConsent)',
    'XCTAssertTrue(replacement.permits(.init(archive)))', 'XCTAssertFalse(ref.permits(.init(archive)))']) assert(fixtures.includes(token));
  for (const [name, token] of [
    ['GalaxySSIHealthAgentLabView', 'records.localLabRecheckIsCurrent('],
    ['GalaxySSIHealthCareFollowUpDelivery', 'records.localCareFollowUpTarget(token: token, now: now)'],
    ['GalaxySSIHealthRecords', 'if reminder.labReview != nil { return localLabRecheckIsCurrent(']
  ]) assert(read(app + name + '.swift').includes(token), name + ': existing validator path');
  const records = read(app + 'GalaxySSIHealthRecords.swift');
  const target = records.split('  func localCareFollowUpTarget(')[1].split('  private func careReminderIsCurrent(')[0];
  assert(target.includes('careReminderIsCurrent(reminder, archive: archive, now: now)'));
  console.log('Local lab recheck: exact consent event at creation and reuse, unchanged original kernel, ' + negatives +
    ' negative source mutations passed; ten retained consent fixture methods, with any self-note fixtures checked separately; Swift NOT executed.');
}
