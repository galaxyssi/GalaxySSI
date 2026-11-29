// Source contracts only; no Swift, UI, notification or clinical/model acceptance.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'd5fdc1c3a2f55f95f6c79e083cb986a996174566';
const read = f => fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n');
const old = f => cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000}).replace(/\r\n/g, '\n');
const coreFile = app + 'GalaxySSIHealthAgentLab.swift', viewFile = app + 'GalaxySSIHealthAgentLabView.swift';
const addition = `  static let maximumSupplementUTF16 = 500
  static func appendingSelfReportedNote(_ note: String, to prior: String, language: String) throws -> String {
    let clean = note.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !clean.isEmpty, note.utf16.count <= maximumSupplementUTF16 else { throw GalaxySSIHealthRecords.Failure.invalid }
    let labelled = String(format: text("self_note", "Self-reported: %@", language), clean)
    let result = [prior, labelled].filter { !$0.isEmpty }.joined(separator: "\\n")
    guard result.utf16.count <= 2_000, GalaxySSIHealthReading.notesFitStorage(result) else { throw GalaxySSIHealthRecords.Failure.invalid }
    return result
  }

`;
const coreChanges = [
  ['', addition],
  ['    note: String, condition: String? = nil) throws {\n    let text = note.trimmingCharacters(in: .whitespacesAndNewlines)',
    '    note: String, condition: String? = nil, language: String) throws {'],
  ['      expected.metric.laboratory, !text.isEmpty, text.count <= 500,\n      condition.map', '      expected.metric.laboratory,\n      condition.map'],
  ['    let archive = try load()\n    guard policy.allowed, GalaxySSIHealthAgentLab.Policy(archive) == policy else',
    '    let annotated = try GalaxySSIHealthAgentLab.appendingSelfReportedNote(note, to: expected.notes, language: language)\n    let archive = try load()\n    guard policy.allowed, GalaxySSIHealthAgentLab.Policy(archive) == policy else'],
  ['    updated.notes = [expected.notes, text].filter { !$0.isEmpty }.joined(separator: "\\n")', '    updated.notes = annotated']
];
const viewChanges = [
  ['Text("\\(note.count)/500")', 'Text("\\(note.utf16.count)/\\(GalaxySSIHealthAgentLab.maximumSupplementUTF16)")'],
  ['|| note.count > 500)', '|| note.utf16.count > GalaxySSIHealthAgentLab.maximumSupplementUTF16)'],
  ['note: supplement, condition: condition.isEmpty ? nil : condition); reload()', 'note: supplement, condition: condition.isEmpty ? nil : condition, language: language); reload()'],
  ['    let supplement = text.isEmpty && !condition.isEmpty ? t(condition, condition.replacingOccurrences(of: "_", with: " ")) : text',
    '    let supplement = text.isEmpty && !condition.isEmpty ? t(condition, condition.replacingOccurrences(of: "_", with: " ")) : note']
];
function invert(source, changes, file) {
  for (const [before, after] of [...changes].reverse()) {
    assert.equal(source.split(after).length, 2, file + ': exact reviewed self-note delta'); source = source.replace(after, before);
  }
  assert.equal(source, old(file), file + ': all original permissions, revision, consent and record policies unchanged');
  return source;
}
function basisScope(source, method) {
  const scope = path.join(__dirname, 'check-local-lab-recheck-basis.cjs');
  return fs.existsSync(scope) ? require(scope)[method](source) : source;
}
const retainedCore = s => invert(basisScope(s, 'retainedCore'), coreChanges, coreFile);
const retainedView = s => invert(s, viewChanges, viewFile);
function retainedFixture(source) {
  source = basisScope(source, 'retainedFixture');
  const marker = '\n  func testSelfReportedNoteKeepsPriorContentAndUsesReviewedLanguage()';
  const begin = source.indexOf(marker); assert(begin > 0);
  assert.equal((source.match(/func test/g) || []).length, 17);
  const previous = source.slice(0, begin) + '}\n';
  assert.equal(previous, old('apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift'), 'All ten previous fixture bodies unchanged');
  return previous;
}
const strings = app + 'zh-Hans.lproj/Localizable.strings';
const line = '"galaxyssi.health.local_lab.self_note" = "\u672c\u4eba\u8865\u5145\uff1a%@";\n';
function labStrings(source) {
  const values = new Map();
  for (const m of source.matchAll(/^"galaxyssi\.health\.local_lab\.([^"\n]+)" = ("(?:[^"\\]|\\.)*");$/gm)) {
    assert(!values.has(m[1]), 'Duplicate lab resource: ' + m[1]); values.set(m[1], JSON.parse(m[2]));
  }
  return values;
}
function validateResources(source) {
  const expected = labStrings(old(strings)); assert(!expected.has('self_note'));
  expected.set('self_note', '\u672c\u4eba\u8865\u5145\uff1a%@');
  const entries = m => [...m.entries()].sort(([a], [b]) => a.localeCompare(b));
  assert.deepEqual(entries(labStrings(source)), entries(expected), 'All original lab copy retained; only the self-note label added');
}
const exportFile = app + 'GalaxySSIHealthMeasurementExport.swift';
function validateExport(source) {
  const kernel = s => s.split('\n@MainActor\n')[0];
  if (kernel(source) === kernel(old(exportFile))) return;
  // #4720 splits encoding into immutable worker input; accept only its whole pinned implementation.
  const scope = path.join(__dirname, 'check-measurement-save-ownership.cjs');
  assert(fs.existsSync(scope), 'A changed exporter needs its independent exact-source validator');
  require(scope).validate(exportFile, source);
}
module.exports = {retainedCore, retainedView, retainedFixture, validateResources, validateExport};
if (require.main === module) {
  const core = read(coreFile), view = read(viewFile); retainedCore(core); retainedView(view);
  let negatives = 0;
  for (const [source, changes, validate] of [[core, coreChanges, retainedCore], [view, viewChanges, retainedView]]) {
    for (const [before, after] of changes) { assert.throws(() => validate(source.replace(after, before))); negatives++; }
  }
  for (const [before, after] of [['note.utf16.count <= maximumSupplementUTF16', 'note.count <= maximumSupplementUTF16'],
    ['result.utf16.count <= 2_000', 'true'], ['GalaxySSIHealthReading.notesFitStorage(result)', 'true'],
    ['[prior, labelled]', '[prior, clean]'], ['language), clean)', '"en"), clean)']]) {
    assert(core.includes(before)); assert.throws(() => retainedCore(core.replace(before, after))); negatives++;
  }
  const fixture = read('apps/ios/GalaxySSITests/GalaxySSIHealthAgentLabTests.swift'); retainedFixture(fixture);
  for (const token of ['testSelfReportedSupplementUsesUTF16RatherThanGraphemeLength',
    'testSelfReportedNoteRejectsCumulativeOverflowWithoutTruncatingPriorNotes', 'count: 250', 'count: 251',
    'count: 501', 'result.utf16.count, 2_000', 'count: 1_370', 'language: "zh-Hans"']) assert(fixture.includes(token), token);
  const resources = read(strings); validateResources(resources);
  assert.doesNotThrow(() => validateResources(resources + '\n"fixture.unrelated" = "Other PR";\n'));
  for (const altered of [resources.replace(line, ''), resources + line,
    resources.replace(line, '"galaxyssi.health.local_lab.self_note" = "%@";\n'),
    resources.replace('"galaxyssi.health.local_lab.note" =', '"fixture.removed_note" =')]) {
    assert.throws(() => validateResources(altered)); negatives++;
  }
  for (const [locale, label] of [['values', 'Self-reported: %1$s'], ['values-zh', '\u672c\u4eba\u8865\u5145\uff1a%1$s']]) {
    assert(read('apps/android/app/src/main/res/' + locale + '/health_agent_lab.xml').includes('<string name="health_agent_self_note">' + label + '</string>'));
  }
  assert.equal(read(app + 'GalaxySSIHealthAgentLabIntent.swift'), old(app + 'GalaxySSIHealthAgentLabIntent.swift'), 'No new routing or model disclosure');
  const exporter = read(exportFile); validateExport(exporter);
  for (const before of ['if includeNotes { columns +=', 'if includeNotes { row +=']) {
    assert(exporter.includes(before));
    assert.throws(() => validateExport(exporter.replace(before, before.replace('includeNotes', 'true')))); negatives++;
  }
  const storage = require('./check-local-lab-note-storage.cjs');
  assert(storage.retainedRecords(read(app + 'GalaxySSIHealthRecords.swift')).includes('conditions.utf8.count <= 512, notes.utf8.count <= 4096,'), 'Original row policies retained outside bounded note extension');
  console.log('Self-reported lab notes: exact append/language/UTF16/byte/UI deltas and ' + negatives +
    ' negative source mutations passed; earlier self-note fixture contracts retained, Swift NOT executed.');
}
