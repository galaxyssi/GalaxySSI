// Source contracts only; no Swift, encrypted archive, native UI or device execution.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..');
const base = '6ccc30e9fbabed3f6f1cfdfc5fbb708e69db1edf';
const approved = '49ce9046792b31c2b1d9d45e5c803fd487714faf';
const records = 'apps/ios/GalaxySSI/GalaxySSIHealthRecords.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordsTests.swift';
const clean = source => source.replace(/\r\n/g, '\n'), memo = new Map();
const read = file => clean(fs.readFileSync(path.join(root, file), 'utf8'));
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key],
    {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000})));
  return memo.get(key);
}
function between(source, first, last) {
  assert.equal(source.split(first).length, 2, first);
  const a = source.indexOf(first), b = source.indexOf(last, a + first.length);
  assert(b > a, last);
  return source.slice(a, b);
}
const methodStart = '  func undoMeasurementDeletion(', methodEnd = '  func previewMetricDeletion(';
const fixtureStart = '  @MainActor\n  func testUndoDeletionRejectsPrimaryAndSecondarySourceClaimsWithoutWriting() throws {';
const fixtureEnd = '  func testSavedBluetoothHistoryKeepsExactDeviceAndBothDates() throws {';
function retained(file, source) {
  if (file === records && source.includes('    let ownedRevisions = Set(')) {
    const block = between(source, methodStart, methodEnd);
    assert.equal(block, between(show(approved, file), methodStart, methodEnd), 'Only exact reviewed undo source-ownership scope normalizes');
    return source.replace(block, between(show(base, file), methodStart, methodEnd));
  }
  if (file === fixture && source.includes(fixtureStart)) {
    const block = between(source, fixtureStart, fixtureEnd);
    assert.equal(block, between(show(approved, file), fixtureStart, fixtureEnd), 'Exact eight-case authored fixture source');
    return source.replace(block, '');
  }
  return source;
}
function validate(source, tests) {
  const undo = between(source, methodStart, methodEnd);
  for (const token of ['tombstone.deleted, tombstone.revision == deletion.revision',
    'restored == previous, restored.isValid', 'archive.draft?.existing?.id != deletion.id',
    '$0.id == restored.tableSource?.batch && $0.undone != nil',
    'receipt.isReplay(of: other)', 'source.batch == other.batch && source.row == other.row',
    'let ownedRevisions = Set(archive.revisions.filter { $0.id == restored.id && !$0.deleted }.map(\\.revision))',
    '$0.target.record == restored.id && ownedRevisions.contains($0.target.revision)',
    'if let source = restored.reportSource { ownedReports.insert(source) }',
    'ownedTableRows[link.source.batch, default: []].insert(link.source.row)',
    'if let source = restored.tableSource { ownedTableRows[source.batch, default: []].insert(source.row) }',
    'return ownedTableRows[source.batch]?.contains(source.row) == true',
    'current.reportSource.map { ownedReports.contains($0) } == true || ownsTableRow(current.tableSource)',
    'liveIDs.contains($0.target.record) && ownedReports.contains($0.source)',
    'liveIDs.contains($0.target.record) && ownsTableRow($0.source)',
    'restored.revision = deletion.revision + 1', 'archive.revisions.append(restored)',
    'try persist(archive)', 'NotificationCenter.default.post(name: Self.trendInputsChanged, object: owner)']) {
    assert(undo.includes(token), token);
  }
  assert(undo.indexOf('let liveIDs = Set(live.map(\\.id))') < undo.indexOf('liveIDs.contains($0.target.record)'));
  assert(undo.indexOf('liveIDs.contains($0.target.record) && ownsTableRow($0.source)') < undo.indexOf('archive.revisions.append(restored)'));
  assert(undo.indexOf('archive.revisions.append(restored)') < undo.indexOf('try persist(archive)'));
  assert(undo.indexOf('try persist(archive)') < undo.indexOf('NotificationCenter.default.post('));
  assert.equal(undo.split('try persist(archive)').length - 1, 1);
  assert(!undo.includes('await '));
  retained(records, source);
  retained(fixture, tests);
  const added = between(tests, fixtureStart, fixtureEnd);
  for (const token of ['for report in [true, false]', 'for ownPrimary in [true, false]', 'for claimPrimary in [true, false]',
    'XCTAssertEqual(try Data(contentsOf: file), before)', 'XCTAssertEqual(try records.load().lastMeasurementDeletion, deletion)',
    'retired.deleted = true', 'XCTAssertEqual(restored.revision, 3)', '$0.target.revision == 1',
    'XCTAssertThrowsError(try records.undoMeasurementDeletion(deletion))']) assert(added.includes(token), token);
}
module.exports = {retained, validate};
if (require.main === module) {
  const source = read(records), tests = read(fixture);
  validate(source, tests);
  const mutations = [
    ['$0.id == restored.id && !$0.deleted', '$0.id == restored.id'],
    ['ownedRevisions.contains($0.target.revision)', 'true'],
    ['if let source = restored.reportSource { ownedReports.insert(source) }', ''],
    ['ownedTableRows[link.source.batch, default: []].insert(link.source.row)', ''],
    ['if let source = restored.tableSource { ownedTableRows[source.batch, default: []].insert(source.row) }', ''],
    ['return ownedTableRows[source.batch]?.contains(source.row) == true', 'return false'],
    ['current.reportSource.map { ownedReports.contains($0) } == true', 'false'],
    ['|| ownsTableRow(current.tableSource)', '|| false'],
    ['liveIDs.contains($0.target.record) && ownedReports.contains($0.source)', 'false'],
    ['liveIDs.contains($0.target.record) && ownsTableRow($0.source)', 'false'],
    ['tombstone.deleted, tombstone.revision == deletion.revision', 'tombstone.deleted'],
    ['archive.draft?.existing?.id != deletion.id', 'true'],
    ['    let live = archive.current', '    try persist(archive)\n    let live = archive.current']
  ];
  for (const [from, to] of mutations) {
    const block = between(source, methodStart, methodEnd);
    assert(block.includes(from), from);
    assert.throws(() => validate(source.replace(block, block.replace(from, to)), tests), assert.AssertionError, from);
  }
  assert.throws(() => validate(source, tests.replace('XCTAssertEqual(try Data(contentsOf: file), before)', '')), assert.AssertionError);
  console.log(`Measurement undo source-ownership contracts passed; ${mutations.length + 1} negative mutations rejected. Eight Swift scenarios authored, uncompiled/unexecuted.`);
}
