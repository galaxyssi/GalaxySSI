// Source contracts only, not Swift, notifications, model or native acceptance.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '3e4c8fb611670ec39b6cad63184b470858aa6740';
const coreFile = app + 'GalaxySSIHealthAgentLab.swift', recordsFile = app + 'GalaxySSIHealthRecords.swift';
const fixtureFile = 'apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift';
const read = f => fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n');
const old = f => cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000}).replace(/\r\n/g, '\n');
const matcher = `    func matches(_ concern: GalaxySSIHealthCare.Concern, archive: GalaxySSIHealthRecords.Archive, now: Date) -> Bool {
      guard let basis, basis.count == 64, concern.assessment.record == record else { return false }
      return GalaxySSIHealthAgentLab.recheckBasis(concern, archive: archive, now: now) == basis
    }
`;
const helper = `
  private struct RecheckBasis: Encodable {
    let concern: UUID
    let metric: GalaxySSIHealthMetric
    let assessment: GalaxySSIHealthCare.Assessment
    let context: GalaxySSIHealthCare.Context?
    let target: GalaxySSIHealthCare.Target?
    let targetRevision: Int?
    let profile: GalaxySSIHealthCareProfileScope.Link?
    let profileEpoch: UUID?
    let questions: UUID?
    let revisions: [GalaxySSIHealthCare.Record]
  }

  static func recheckBasis(_ concern: GalaxySSIHealthCare.Concern, archive: GalaxySSIHealthRecords.Archive, now: Date) -> String? {
    guard now.timeIntervalSince1970.isFinite, concern.metric.laboratory,
      let record = concern.assessment.record, record.revision > 0 else { return nil }
    let readings = archive.current.filter { $0.metric == concern.metric && $0.isValid && $0.measuredAt <= now }
    guard readings.first.map(GalaxySSIHealthCare.Record.init) == record,
      GalaxySSIHealthCare.assess(readings, context: concern.context) == concern.assessment else { return nil }
    // Retain revisions, including tombstones: deleting a later result must not revive an old basis.
    let revisions = archive.revisions.filter { $0.metric == concern.metric }.map(GalaxySSIHealthCare.Record.init)
    let digest = AgentModelLoopRecoveryIdentity.sha256(RecheckBasis(concern: concern.id, metric: concern.metric,
      assessment: concern.assessment, context: concern.context, target: concern.target, targetRevision: concern.targetRevision,
      profile: concern.profileScope, profileEpoch: concern.profileScopeEpoch, questions: concern.questionRevision, revisions: revisions))
    return digest.count == 64 ? digest : nil
  }
`;
const changes = [
  ['    var overviewConsent: UUID? = nil\n', '    var overviewConsent: UUID? = nil\n    var basis: String? = nil\n'],
  ['', matcher], ['', helper],
  ['      localCareProfileIsCurrent(concern.profileScope) else { throw Failure.stale }',
    '      concern.assessment.record == GalaxySSIHealthCare.Record(expected),\n      let basis = GalaxySSIHealthAgentLab.recheckBasis(concern, archive: archive, now: now),\n      localCareProfileIsCurrent(concern.profileScope) else { throw Failure.stale }'],
  ['through: through, overviewConsent: overviewConsent)', 'through: through, overviewConsent: overviewConsent, basis: basis)'],
  ['archive: Archive) -> Bool {\n    guard let ref = reminder.labReview', 'archive: Archive, now: Date = Date()) -> Bool {\n    guard let ref = reminder.labReview'],
  ['      let row = archive.current.first(where: { $0.id == ref.record.id }), row.metric == reminder.metric,',
    '      ref.matches(concern, archive: archive, now: now),\n      let row = archive.current.first(where: { $0.id == ref.record.id }), row.metric == reminder.metric,']
];
function retainedCore(source, required = false) {
  for (const [before, after] of [...changes].reverse()) {
    if (required) assert(source.includes(after), 'Required recheck basis hook: ' + after);
    if (source.includes(after)) { assert.equal(source.split(after).length, 2); source = source.replace(after, before); }
    else if (before) assert(source.includes(before), 'Unknown recheck basis hook');
  }
  return source;
}
const previousCall = 'if reminder.labReview != nil { return localLabRecheckIsCurrent(reminder, archive: archive) }';
const currentCall = previousCall.replace('archive: archive)', 'archive: archive, now: now)');
function retainedRecords(source, required = false) {
  if (required) assert(source.includes(currentCall));
  if (source.includes(currentCall)) { assert.equal(source.split(currentCall).length, 2); return source.replace(currentCall, previousCall); }
  assert(source.includes(previousCall), 'Unknown reminder validation clock'); return source;
}
function retainedFixture(source) {
  const marker = '\n  private func recheckFixture() throws ->';
  const start = source.indexOf(marker);
  if (start < 0) return source;
  assert.equal((source.match(/func test/g) || []).length, 23);
  const previous = source.slice(0, start) + '}\n';
  assert.equal(previous, old(fixtureFile), 'All seventeen prior fixture bodies unchanged');
  return previous;
}
module.exports = {retainedCore, retainedRecords, retainedFixture};
if (require.main === module) {
  const source = read(coreFile), records = read(recordsFile), tests = read(fixtureFile);
  assert.equal(retainedCore(source, true), old(coreFile), 'All other local note/read/consent/replacement policies retained');
  const recordScope = s => s.split('  private func careReminderIsCurrent(')[1].split('  func careFollowUpIsCurrent(')[0];
  assert.equal(recordScope(retainedRecords(records, true)), recordScope(old(recordsFile)));
  retainedFixture(tests);
  let negatives = 0;
  for (const [before, after] of changes) { assert.throws(() => assert.equal(retainedCore(source.replace(after, before), true), old(coreFile))); negatives++; }
  for (const [before, after] of [['archive.revisions.filter', 'archive.current.filter'],
    ['concern.assessment.record == record', 'true'], ['readings.first.map(GalaxySSIHealthCare.Record.init) == record', 'true'],
    ['concern.targetRevision', 'nil'], ['concern.profileScopeEpoch', 'nil'], ['concern.questionRevision', 'nil'],
    ['concern.context, target:', 'nil, target:']]) {
    assert(source.includes(before)); assert.throws(() => assert.equal(retainedCore(source.replace(before, after), true), old(coreFile))); negatives++;
  }
  assert.throws(() => retainedRecords(records.replace(currentCall, previousCall), true)); negatives++;
  for (const token of ['testRecheckBasisRejectsNewLatestResultBeforeAndAfterReconciliation',
    'testRecheckBasisRetainsMetricHistoryEvenAfterAnAddedRecordIsDeleted',
    'testRecheckBasisIgnoresUnrelatedMetricAndFeedbackOnlyChanges', 'testRecheckBasisChangesWithTargetProfileQuestionAndContext',
    'testLegacyAndMalformedRecheckBasisCannotBeInventedOnDecode', 'testSharedRecheckValidatorRejectsUnreconciledNewResults',
    'older.deleted = true', 'Date(timeIntervalSince1970: .nan)']) assert(tests.includes(token), token);
  const android = read('apps/android/app/src/main/java/com/galaxyssi/chat/HealthCareStore.kt');
  assert(android.includes('before.assessment.record != ref || before.inputVersion != version'));
  const followup = read('apps/android/app/src/main/java/com/galaxyssi/chat/HealthCareFollowUp.kt');
  for (const token of ['reminder.anchor == anchor(issue, action)', 'issue.inputVersion == sourceVersion',
    'targetBasis(issue) + profileBasis(issue) + questionBasis(issue)']) assert(followup.includes(token), token);
  console.log('Lab recheck original basis/metric revision/clock contracts and ' + negatives +
    ' negative source mutations passed; twenty-three Swift fixture methods authored, NOT executed.');
}
