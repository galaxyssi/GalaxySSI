// Source contracts only; no Swift, crypto, filesystem, import or migration execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'f8257051b41112e9971cfbdf5132a46c393537a2';
const records = app + 'GalaxySSIHealthRecords.swift', core = app + 'GalaxySSIHealthAgentLab.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift';
const read = f => fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n');
const old = f => cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000}).replace(/\r\n/g, '\n');
const helper = `  static func notesFitStorage(_ notes: String) -> Bool {
    let bytes = notes.utf8.count
    return bytes <= 4_096 || (bytes <= 6_000 && notes.utf16.count <= 2_000)
  }

`;
const changes = [
  ['          conditions.utf8.count <= 512, notes.utf8.count <= 4096,', '          conditions.utf8.count <= 512, Self.notesFitStorage(notes),'],
  ['      conditions.utf8.count <= 512 && notes.utf8.count <= 4096 && (referenceInterval?.utf8.count ?? 0) <= 512',
    '      conditions.utf8.count <= 512 && GalaxySSIHealthReading.notesFitStorage(notes) && (referenceInterval?.utf8.count ?? 0) <= 512']
];
function retainedRecords(source, required = false) {
  source = require('./check-health-source-overview.cjs').retained(records, source);
  const basis = path.join(__dirname, 'check-local-lab-recheck-basis.cjs');
  if (fs.existsSync(basis)) source = require(basis).retainedRecords(source);
  if (required) assert(source.includes(helper), 'Bounded legacy-preserving storage policy required');
  if (source.includes(helper)) {
    assert.equal(source.split(helper).length, 2); source = source.replace(helper, '');
  } else assert(!source.includes('  static func notesFitStorage('), 'Unknown note storage policy');
  for (const [before, after] of changes) {
    if (required) assert(source.includes(after), 'Both reading and editable draft must share the new policy');
    if (source.includes(after)) { assert.equal(source.split(after).length, 2); source = source.replace(after, before); }
    else assert.equal(source.split(before).length, 2, 'Unknown note validation variant');
  }
  return source;
}
function retainedCore(source) {
  const basis = path.join(__dirname, 'check-local-lab-recheck-basis.cjs');
  if (fs.existsSync(basis)) source = require(basis).retainedCore(source);
  const before = 'result.utf16.count <= 2_000, result.utf8.count <= 4_096';
  const after = 'result.utf16.count <= 2_000, GalaxySSIHealthReading.notesFitStorage(result)';
  assert.equal(source.split(after).length, 2); return source.replace(after, before);
}
function retainedFixture(source) {
  const basis = path.join(__dirname, 'check-local-lab-recheck-basis.cjs');
  if (fs.existsSync(basis)) source = require(basis).retainedFixture(source);
  const begin = source.indexOf('\n  func testHealthNoteStorageKeepsLegacyByteEnvelopeAndBoundsUnicodeExtension()');
  assert(begin > 0); assert.equal((source.match(/func test/g) || []).length, 17);
  const before = 'XCTAssertThrowsError(try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: String(repeating: "\\u{754C}", count: 1_370), language: "en"))';
  const after = before.replace('XCTAssertThrowsError', 'XCTAssertNoThrow');
  let previous = source.slice(0, begin) + '}\n';
  assert.equal(previous.split(after).length, 2); previous = previous.replace(after, before);
  assert.equal(previous, old(fixture), 'All thirteen earlier fixture bodies retained except the deliberately removed byte mismatch');
  return previous;
}
module.exports = {retainedRecords, retainedCore, retainedFixture};
if (require.main === module) {
  const source = read(records), body = read(core), tests = read(fixture);
  let retained = retainedRecords(source, true);
  const photo = path.join(__dirname, 'check-photo-original-retention.cjs');
  if (fs.existsSync(photo)) retained = require(photo).retained(records, retained);
  assert.equal(retained, old(records), 'Full record transaction, crypto, backup and clinical policy kernels retained');
  assert.equal(retainedCore(body), old(core), 'Only the lab cumulative storage admission changes');
  retainedFixture(tests);
  let negatives = 0;
  for (const [before, after] of changes) { assert.throws(() => retainedRecords(source.replace(after, before), true)); negatives++; }
  for (const [before, after] of [['bytes <= 4_096', 'bytes <= 6_000'], ['bytes <= 6_000 &&', 'true &&'],
    ['notes.utf16.count <= 2_000', 'true'], [' || ', ' && '], ['Self.notesFitStorage(notes)', 'true']]) {
    assert(source.includes(before)); assert.throws(() => retainedRecords(source.replace(before, after), true)); negatives++;
  }
  assert.throws(() => retainedCore(body.replace('GalaxySSIHealthReading.notesFitStorage(result)', 'true'))); negatives++;
  for (const token of ['testFullUTF16LabNoteFitsRecordDraftAndCodableRoundTrip',
    'testUnicodeLabNotesPersistReopenAndRetainRevisionChecks', 'testUnicodeNotesRemainOptionalInExportsAndReimportWithoutTruncation',
    'XCTAssertFalse(draft.fitsStorageLimits)', 'XCTAssertThrowsError(try reopened.write(row))', 'mapping.notes =',
    'XCTAssertEqual(restored.first?.reading?.notes, row.notes)', 'XCTAssertNil(rows.first?["notes"])']) assert(tests.includes(token), token);
  const backup = read(app + 'GalaxySSIHealthPortableBackup.swift');
  assert(backup.includes('payload.readings.allSatisfy({ $0.revision > 0 && !$0.deleted && $0.isValid })'));
  const table = read(app + 'GalaxySSIHealthTableImport.swift');
  assert(table.includes('notes: cell(mapping.notes)')); assert(table.includes('guard reading.isValid else { return row(.invalid) }'));
  const editor = read(app + 'GalaxySSIHealthCenterView.swift');
  assert(editor.includes('reading.notes = draft.notes')); assert(editor.includes('records.write(reading,'));
  console.log('Lab note storage: shared bounded 4096-byte legacy OR 2000-UTF16/6000-byte policy, exact source inverses and ' + negatives +
    ' negative source mutations passed. Earlier storage fixture contracts retained, Swift NOT executed.');
}
