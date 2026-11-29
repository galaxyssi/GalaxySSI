// Source scope/mutations only, not Swift execution or native permission/navigation acceptance.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '3b3991202e830764239b9ad161226fa5db58da31';
const approved = '024fa6b1d5e2b2bb45f8d58ba4ce3a4326ce1cf1';
const trend = app + 'GalaxySSIHealthTrendView.swift', table = app + 'GalaxySSIHealthTableSourceView.swift';
const model = app + 'GalaxySSIHealthTrendRecord.swift', view = app + 'GalaxySSIHealthTrendRecordView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthTrendRecordTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', resource = app + 'zh-Hans.lproj/Localizable.strings';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => clean(fs.readFileSync(path.join(root, f), 'utf8'));
function show(ref, f) {
  const key = ref + ':' + f;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key],
    {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000})));
  return memo.get(key);
}
function once(s, from, to = '') { assert.equal(s.split(from).length, 2, from); return s.replace(from, to); }
function between(s, from, to) {
  assert.equal(s.split(from).length, 2, from);
  const a = s.indexOf(from), b = s.indexOf(to, a + from.length);
  assert(b > a, to); return s.slice(a, b);
}
const sheetStart = '    .sheet(item: $selected) { point in', sheetEnd = '  private var canRevealAtlasTrend:';
const helperStart = '  private func revisionDestination(', helperEnd = '  private func revealAtlasChart(';
const oldSource = '(selectedOriginTitle ?? sourceTitle(source))', deviceSource = 'selectedSourceTitle';
const digestGuard = '    if let expectedDigest, GalaxySSIHealthTableImport.digest(batch.data) != expectedDigest {\n' +
  '      throw GalaxySSIHealthTableImport.Failure.stale\n    }\n';
function retained(file, source) {
  if (file === trend && source.includes(helperStart)) {
    const block = between(source, sheetStart, sheetEnd), bluetooth = block.includes('+ selectedSourceTitle)');
    assert.equal(bluetooth ? once(block, '+ selectedSourceTitle)', '+ ' + oldSource + ')') : block,
      between(show(approved, trend), sheetStart, sheetEnd), 'Exact pinned revision entry points');
    let previous = between(show(base, trend), sheetStart, sheetEnd);
    if (bluetooth) previous = once(previous, oldSource, deviceSource);
    source = once(source, block, previous);
    const helper = between(source, helperStart, helperEnd);
    assert.equal(helper, between(show(approved, trend), helperStart, helperEnd));
    source = once(source, helper);
  }
  if (file === table && source.includes('  var expectedDigest: String? = nil')) {
    source = once(source, '  var expectedDigest: String? = nil\n');
    source = once(source, '    .onChange(of: expectedDigest) { _ in reload() }\n');
    source = once(source, digestGuard);
  }
  if (file === project && source.includes('GalaxySSIHealthTrendRecord.swift')) {
    const entries = show(approved, project).split('\n').filter(l => /GalaxySSIHealthTrendRecord(?:View|Tests)?\.swift/.test(l));
    assert.equal(entries.length, 12); for (const entry of entries) source = once(source, entry + '\n');
  }
  return source;
}
function previousTrend(source) {
  source = retained(trend, source);
  for (const name of ['check-health-assistant-catch-state', 'check-bluetooth-trend-scope']) {
    const tool = path.join(__dirname, name + '.cjs');
    if (fs.existsSync(tool)) source = require(tool).retained(trend, source);
  }
  return source;
}
function validate(input) {
  for (const file of [model, view, fixture]) assert.equal(input[file], show(approved, file), 'Exact reviewed revision source: ' + file);
  assert.equal(previousTrend(input[trend]), previousTrend(show(base, trend)), 'Unrelated chart/spec/Agent behavior retained');
  const batchScope = path.join(__dirname, 'check-table-source-batch-scope.cjs');
  const scopedTable = fs.existsSync(batchScope) ? require(batchScope).retained(table, input[table]) : input[table];
  const normalizedTable = retained(table, scopedTable);
  const batchStart = '  private func batch() throws -> GalaxySSIHealthTableImport.Batch {';
  assert.equal(between(normalizedTable, batchStart, '  private func reload()'),
    between(show(base, table), batchStart, '  private func reload()'), 'Only optional digest check changes the batch lookup');
  assert(input[table].includes(digestGuard));
  retained(project, input[project]);
  const policy = input[model];
  for (const token of ['owner == request.owner, dataset == request.dataset', 'archive.derivesOverview == true',
    'archive.revisions.contains(request.record)', 'request.point.readings.contains(request.record)',
    'request.spec.versions(current) == request.versions', 'fresh.matches(.init(point: request.point, value: expected))',
    'fresh.point.readings.contains(request.record)', 'link.target.revision == reading.revision',
    'archive.revisions.filter { $0.id == request.record.id }']) assert(policy.includes(token), token);
  const ui = input[view];
  for (const token of ['app.profile.identityFingerprint == request.owner', 'records.isolatedFile == request.dataset',
    'UIApplication.shared.isProtectedDataAvailable', 'protectedDataWillBecomeUnavailableNotification',
    '.galaxySSIRuntimePlaintextWillClear', 'private func revoke() { revoked = true; clear() }',
    '.privacySensitive()', 'snapshot.pinned.reading', 'snapshot.history.prefix(historyLimit)',
    'exact: .init(id: report.source.original, sha256: report.source.sha256)',
    'expectedDigest: source.sha256', 'formatter.timeZone = request.spec.calendar.timeZone']) assert(ui.includes(token), token);
  assert(!ui.includes('records.write(')); assert(!ui.includes('edit:'));
  const keys = ['open_revision', 'snapshot_record', 'current_record', 'revision_history', 'revision_unavailable',
    'deleted_revision', 'recorded_reference', 'report_page', 'table_row', 'more_sources'];
  for (const key of keys) {
    const prefix = '"galaxyssi.health.trend.' + key + '" = ';
    const lines = input[resource].split('\n').filter(l => l.startsWith(prefix));
    assert.equal(lines.length, 1, key); assert.equal(lines[0], show(approved, resource).split('\n').find(l => l.startsWith(prefix)));
  }
  assert.equal((input[fixture].match(/^  func test/gm) || []).length, 6);
}
module.exports = {retained, validate};
if (require.main === module) {
  const files = [model, view, fixture, trend, table, project, resource];
  const input = Object.fromEntries(files.map(f => [f, read(f)])); validate(input);
  const mutations = [
    [model, 'owner == request.owner, dataset == request.dataset', 'true'],
    [model, 'archive.derivesOverview == true', 'true'],
    [model, 'archive.revisions.contains(request.record)', 'true'],
    [model, 'request.point.readings.contains(request.record)', 'true'],
    [model, 'request.spec.versions(current) == request.versions', 'true'],
    [model, 'fresh.matches(.init(point: request.point, value: expected))', 'true'],
    [model, 'fresh.point.readings.contains(request.record)', 'true'],
    [model, ' && link.target.revision == reading.revision', ''],
    [model, 'archive.revisions.filter { $0.id == request.record.id }', 'archive.revisions'],
    [view, 'app.profile.identityFingerprint == request.owner', 'true'],
    [view, 'UIApplication.shared.isProtectedDataAvailable', 'true'],
    [view, 'revoked = true; clear()', 'clear()'],
    [view, 'snapshot.pinned.reading', 'snapshot.current!.reading'],
    [view, 'sha256: report.source.sha256', 'sha256: ""'],
    [view, 'expectedDigest: source.sha256', 'expectedDigest: nil'],
    [view, 'formatter.timeZone = request.spec.calendar.timeZone', 'formatter.timeZone = .current'],
    [table, 'GalaxySSIHealthTableImport.digest(batch.data) != expectedDigest', 'false'],
    [table, '.onChange(of: expectedDigest) { _ in reload() }', '.onChange(of: expectedDigest) { _ in }'],
    [trend, 'revisionDestination(exact, point: point)', 'EmptyView()'],
    [trend, 'revisionDestination(reading, point: point)', 'EmptyView()'],
    [fixture, 'XCTAssertEqual(snapshot.pinned.reading, request.record)', 'XCTAssertNotEqual(snapshot.pinned.reading, request.record)'],
    [project, 'AC3845000000000000000005 /* GalaxySSIHealthTrendRecordTests.swift in Sources */,', '']
  ];
  for (const [file, from, to] of mutations) {
    assert(input[file].includes(from), from);
    assert.throws(() => validate({...input, [file]: input[file].replace(from, to)}), assert.AssertionError, from);
  }
  console.log(`Pinned trend revision source contracts passed; ${mutations.length} negative mutations rejected. Six Swift methods authored, uncompiled/unexecuted.`);
}
