// Source contracts only; no Swift, UI, encrypted storage or native fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '022b735e38ac9d3ba60485f4f26edcd65f244b3d', approved = 'b4efb7c6b';
const approvedView = '7866bccab';
const model = app + 'GalaxySSIHealthReviewCenter.swift', view = app + 'GalaxySSIHealthReviewReminders.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthReviewCenterTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', resource = app + 'zh-Hans.lproj/Localizable.strings';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => require('./check-recognition-review-reminders.cjs').retained(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16000000})));
  return memo.get(key);
}
function retained(file, source) {
  source = require('./check-recognition-review-reminders.cjs').retained(file, source);
  if (file === view && source.includes('private typealias Center = GalaxySSIHealthReviewCenter')) {
    assert.equal(source, show(approvedView, view), 'Exact reviewed center source before compatibility projection');
    return show(base, view);
  }
  return source;
}
function validate(file, source) {
  source = require('./check-recognition-review-reminders.cjs').retained(file, source);
  assert([model, view, fixture].includes(file));
  assert.equal(source, show(file === view ? approvedView : approved, file), 'Exact center filtering, snapshot authority, history route and fixture source');
}
module.exports = {retained, validate};
if (require.main === module) {
  for (const file of [model, view, fixture]) validate(file, read(file));
  const boundary = '@MainActor\nstruct GalaxySSIHealthReviewReminderView: View {';
  assert.equal(read(view).split(boundary)[0].replace('import UIKit\n', ''), show(base, view).split(boundary)[0],
    'Existing jobs, visibility, actions, state schema and notification-facing page kernel unchanged');
  const delivery = app + 'GalaxySSIHealthReviewDelivery.swift';
  assert.equal(require('./check-recognition-review-notifications.cjs').retained(delivery, read(delivery)),
    show(base, delivery), 'Notification policy retained outside exact recognition admission/lifecycle extension');
  const pbx = read(project);
  const owned = show(approved, project).split('\n').filter(l => /GalaxySSIHealthReviewCenter(?:Tests)?\.swift/.test(l));
  assert.equal(owned.length, 8);
  for (const line of owned) assert.equal(pbx.split(line).length, 2, 'Unique app/test target registration');
  for (const key of ['filter', 'filter_pending', 'filter_handled', 'filter_all', 'empty_filter',
    'snoozed_until', 'status_handled', 'status_saved', 'status_undone']) {
    const prefix = '"galaxyssi.health.review_reminder.' + key + '" = ';
    const actual = read(resource).split('\n').filter(l => l.startsWith(prefix));
    assert.equal(actual.length, 1, key);
    assert.equal(actual[0], show(approved, resource).split('\n').find(l => l.startsWith(prefix)));
  }
  const mutations = [
    [model, 'guard state.enabled else', 'guard true else'],
    [model, 'entry.versions == job.versions', 'true'],
    [model, 'until > now ? .snoozed(until) : .pending', '.handled'],
    [model, 'case .pending, .snoozed: return false', 'case .pending, .snoozed: return true'],
    [model, 'case .pending: return !$0.status.complete', 'case .pending: return true'],
    [model, 'case .handled: return $0.status.complete', 'case .handled: return true'],
    [model, 'archive.tableBatches ?? []', '[]'],
    [model, 'batch.undone == nil ? .saved : .undone', '.saved'],
    [model, 'guard status == other.status else', 'guard true else'],
    [model, 'return a == b', 'return true'],
    [model, 'a.sourceDigest == b.sourceDigest', 'true'],
    [model, 'a.data == b.data', 'true'],
    [model, '($0.at, $0.id) > ($1.at, $1.id)', '$0.at > $1.at'],
    [model, '(entry.at, entry.id) < (cursor.at, cursor.id)', 'entry.at < cursor.at'],
    [model, 'min(Reminders.pageSize, max(1, limit))', 'limit'],
    [view, '.pickerStyle(.segmented)', '.pickerStyle(.menu)'],
    [view, '.onChange(of: filter) { _ in reload() }', ''],
    [view, '.onChange(of: records.owner) { _ in clear(); resume() }', ''],
    [view, '.onChange(of: records.isolatedFile) { _ in clear(); resume() }', ''],
    [view, 'UIApplication.shared.isProtectedDataAvailable', 'true'],
    [view, 'else { suspend() }', 'else {}'],
    [view, 'readable = false; clear()', 'readable = true; clear()'],
    [view, 'if scene == .active && readable {', 'if scene == .active {'],
    [view, 'guard scene == .active, readable, UIApplication.shared.isProtectedDataAvailable else { clear(); return }',
      'guard scene == .active, UIApplication.shared.isProtectedDataAvailable else { clear(); return }'],
    [view, 'Center.entries(in: archive, filter: .all, now: Date()).contains(where: { $0.matches(entry) })', 'true'],
    [view, 'GalaxySSIHealthTableImport.Batch.scopedOriginal(for: batch.id, in: archive.tableBatches ?? [])', 'archive.tableBatches?.first'],
    [view, 'expectedDigest: digest', 'expectedDigest: nil'],
    [view, 'if !entry.status.complete {', 'if true {'],
    [view, 'Center.entries(in: try records.load(), filter: .pending, now: Date()).contains(where: { $0.matches(entry) })', 'true'],
    [view, 'GalaxySSIHealthReviewDelivery.reportOriginal(for: job,', 'GalaxySSIHealthReviewDelivery.reportOriginal(for: .init(target: UUID(), kind: .report, versions: [], at: Date()),']
  ];
  for (const [file, from, to] of mutations) {
    const source = read(file); assert(source.includes(from), from);
    assert.throws(() => validate(file, source.replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 6);
  assert.throws(() => validate(fixture, read(fixture).replace('XCTAssertEqual(pending.count, 3)', 'XCTAssertEqual(pending.count, 1)')));
  console.log('Review center history source contracts: PASS; 31 negative mutations; six Swift methods authored only.');
}
