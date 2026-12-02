// Exact source contracts and mutations only; no Swift, notification center or native fixtures executed.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '3046b8cacacc36f665daf96d7a0015f6a2b587d8', approved = 'ad51e7876';
const source = app + 'GalaxySSIHealthReviewDelivery.swift';
const reminders = app + 'GalaxySSIHealthReviewReminders.swift', routing = 'f021495dc';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthImageReviewNotificationTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', memo = new Map();
const clean = s => s.replace(/\r\n/g, '\n');
const read = f => reviewCenter(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function reviewCenter(file, source) {
  source = require('./check-recognition-review-notifications.cjs').retained(file, source);
  const tool = path.join(__dirname, 'check-review-center-history.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16000000})));
  return memo.get(key);
}
function between(s, start, end) {
  assert.equal(s.split(start).length, 2, start);
  const a = s.indexOf(start), b = s.indexOf(end, a + start.length);
  assert(b > a, end); return s.slice(a, b);
}
function validate(file, text) {
  assert([source, reminders, fixture].includes(file));
  text = reviewCenter(file, text);
  assert.equal(text, show(file === reminders ? routing : approved, file), 'Exact image/PDF source authority, existing delivery/privacy and authored fixtures');
}
module.exports = {validate};
if (require.main === module) {
  validate(source, read(source)); validate(reminders, read(reminders)); validate(fixture, read(fixture));
  const route = 'GalaxySSIHealthReviewDelivery.reportOriginal(for: job, in: try originals.list().originals,\n' +
    '          reviews: archive.reportReview ?? [])';
  const oldRoute = 'try originals.list().originals.first(where: { $0.id == job.target && $0.kind == .pdf })';
  assert.equal(read(reminders).split(route).length, 2);
  assert.equal(read(reminders).replace(route, oldRoute), show(base, reminders), 'Only exact report route changes in reminder center');
  // Unchanged ticket, permission, quiet-hour, cancellation and deep-link admission kernels.
  for (const [start, end] of [
    ['  struct Preferences:', '  static func token('],
    ['  static func request(', '@MainActor\nstruct GalaxySSIHealthReviewNotificationSettings:'],
    ['@MainActor\nstruct GalaxySSIHealthReviewNotificationSettings:', '    let permitted = GalaxySSIHealthReviewDelivery.permitted(settings.authorizationStatus)'],
    ['    guard let plan = try? records.reconcileReviewDelivery(', '    let original: GalaxySSIHealthOriginalStore.Original?']
  ]) assert.equal(between(read(source), start, end), between(show(base, source), start, end));
  const pbx = read(project);
  for (const line of show(approved, project).split('\n').filter(l => l.includes('GalaxySSIHealthImageReviewNotificationTests.swift')))
    assert.equal(pbx.split(line).length, 2, 'Unique native fixture target registration');
  const mutations = [
    ['guard job.kind == .report,', 'guard true,'],
    ['$0.id == job.target && $0.kind.isReport', '$0.kind.isReport'],
    ['$0.kind.isReport', '$0.kind == .pdf'],
    ['$0.kind.isReport', 'true'],
    ['$0.source.original == item.id && ', ''],
    ['$0.source.sha256 == item.sha256 && ', ''],
    ['job.versions.contains($0.version)', 'true'],
    ['reportOriginal(for: $0, in: listing.originals, reviews: reviews)?.id', 'listing.originals.first?.id'],
    ['reportOriginal(for: job, in: listing.originals,', 'reportOriginal(for: job, in: [],'],
    ['guard scene == .active, !Task.isCancelled, records.owner == store.profile.identityFingerprint else', 'guard true else'],
    ['center.removePendingNotificationRequests(withIdentifiers: [ticket.identifier])', '// removed'],
    ['try records.markReviewDeliverySubmitted(ticket, calendar: Calendar.current)', '// removed'],
    ['let job = GalaxySSIHealthReviewDelivery.target(for: token,', 'let job = GalaxySSIHealthReviewDelivery.target(for: UUID(),']
  ];
  for (const [from, to] of mutations) {
    assert(read(source).includes(from), from);
    assert.throws(() => validate(source, read(source).replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 4);
  assert.throws(() => validate(reminders, read(reminders).replace(route, oldRoute)));
  assert.throws(() => validate(reminders, read(reminders).replace('reviews: archive.reportReview ?? []', 'reviews: []')));
  assert.throws(() => validate(fixture, read(fixture).replace('XCTAssertTrue(delivered.pending.isEmpty)', 'XCTAssertFalse(delivered.pending.isEmpty)')));
  console.log('Image review notification source contracts: PASS; 16 negative mutations; four Swift methods authored only.');
}
