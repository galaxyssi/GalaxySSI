// Source contracts only; no Swift, notifications, UI, storage or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const view = app + 'GalaxySSIHealthReviewReminders.swift';
const delivery = app + 'GalaxySSIHealthReviewDelivery.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecognitionReminderTests.swift';
const approved = '2804e2890317b014b6ba5b9e83564b2ba6d6a61e', base = '40c6f3d7a3113ddb6a29b82f3697e41e0e2efda4';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
const requirements = [
  'Dictionary(grouping: pendingRecognition(in: archive)) { $0.original.id }',
  'Set(reports.keys).union(recognized.keys)',
  'reportVersions: jobs.isEmpty ? nil : items.map(\\.version)',
  'jobs.isEmpty ? items.map(\\.version) : jobs.map(\\.version)',
  'jobs.isEmpty ? items.map { $0.stagedAt ?? $0.reading.measuredAt } : jobs.map(\\.addedAt)',
  '($0.addedAt, $0.id.uuidString) < ($1.addedAt, $1.id.uuidString)',
  'job.phase == .completed', 'job.original.kind.isReport', '!removed.contains(job.original.id)',
  'job.reportImportOutcome?.releaseOriginal != true',
  'job.reviewPages.contains { !$0.lines.isEmpty } || job.reportVision?.rows.isEmpty == false',
  '$0.id == id && $0.original.id == job.target && job.versions.contains($0.version)',
  'try originals.list().originals.contains(recognition.original)',
  'GalaxySSIHealthRecognitionJobsView(records: records, store: originals, initialLocalReview: id)',
  'publisher(for: GalaxySSIHealthRecords.recordsChanged)',
  'if $0.object as? String == records.owner { reload() }'
];
function contracts(source) { for (const token of requirements) assert(source.includes(token), token); }
function retained(file, source) {
  const companion = path.join(__dirname, 'check-recognition-review-notifications.cjs');
  if (fs.existsSync(companion)) source = require(companion).retained(file, source);
  if (file === delivery) {
    if (source === show(base, delivery)) return source;
    assert.equal(source, show(approved, delivery), 'Only the exact staged-review version selector may extend notification admission');
    return show(base, delivery);
  }
  if (file !== view || !source.includes('    var recognition: UUID? = nil')) return source;
  contracts(source);
  assert.equal(source, show(approved, view), 'Exact recognition extension and existing review authority');
  return show(base, view);
}
module.exports = {retained, contracts};
if (require.main === module) {
  const source = read(view); contracts(source);
  assert.equal(retained(view, source), show(base, view), 'All existing jobs/actions/routes retained outside the reviewed extension');
  const reference = show('f57058e9836ae88c16bebee22e9bd7b07e8a8e1b',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthReportReviewRepository.kt');
  for (const token of ['HealthImportState.REVIEW -> if (job.nextPage > 0)', 'HealthReminderState.SNOOZED',
    'current != expected', 'originalForJob(job.id)', 'finished || disposition.handledAt > 0']) assert(reference.includes(token), token);
  for (const token of requirements) {
    assert.throws(() => contracts(source.replaceAll(token, 'UNREVIEWED')), undefined, token);
    assert.throws(() => retained(view, source.replaceAll(token, 'UNREVIEWED')), undefined, token);
  }
  assert.equal(retained(delivery, read(delivery)), show(base, delivery), 'All original notification policy, identity, digest and replay guards retained');
  for (const token of ['(job.reportVersions ?? job.versions).contains($0.version)', '$0.source.sha256 == item.sha256']) {
    assert.throws(() => retained(delivery, read(delivery).replace(token, 'true')), undefined, token);
  }
  assert.equal(read(fixture), show(approved, fixture), 'Six authored synthetic fixtures, not executed');
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 6);
  const project = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  assert.equal(project.split('GalaxySSIHealthRecognitionReminderTests.swift in Sources').length - 1, 2);
  assert.equal(project.split('path = GalaxySSIHealthRecognitionReminderTests.swift;').length - 1, 1);
  console.log('Recognition review source contracts and ' + (requirements.length + 2) + ' negative mutations passed; six native fixtures authored only.');
}
