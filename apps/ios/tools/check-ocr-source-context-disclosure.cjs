// Source verification only; no Swift compilation, XCTest or rendered UI acceptance.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'd3b4657cfd3636650d51f1679c0926c1e64a2e65';
const approved = '671ed7a66dc777590f1e79673a7ea7748659f596';
const file = app + 'GalaxySSIHealthOCRSourceContext.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthOCRSourceContextTests.swift';
const resource = app + 'zh-Hans.lproj/Localizable.strings';
const marker = '@MainActor\nstruct GalaxySSIHealthOCRSourceContextRows: View {';
const first = '  func testMissingReportLabelsRemainExplicitlyAbsent() throws {';
const last = '  func testOnlyExplicitNamesAndCollectionTimesAreUsed() throws {';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => {
  const source = clean(fs.readFileSync(path.join(root, f), 'utf8')), batch = path.join(__dirname, 'check-ocr-batch-review.cjs');
  return fs.existsSync(batch) ? require(batch).retained(f, source) : source;
};
function show(ref, f) {
  const key = ref + ':' + f;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key],
    {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000})));
  return memo.get(key);
}
function between(s, from, to) {
  assert.equal(s.split(from).length, 2, from);
  const a = s.indexOf(from), b = s.indexOf(to, a + from.length);
  assert(b > a, to); return s.slice(a, b);
}
function validate(source, tests, strings) {
  assert.equal(source.split(marker).length, 2);
  assert.equal(source.slice(0, source.indexOf(marker)), show(base, file).split(marker)[0],
    'Exact existing label parser, limits, disambiguation, zone and date rules');
  const ui = source.slice(source.indexOf(marker));
  assert.equal(ui, show(approved, file).slice(show(approved, file).indexOf(marker)), 'Exact reviewed disclosure view');
  assert(!ui.includes('if !context.isEmpty'), 'Do not hide absent source fields');
  for (const token of ['sourceValues(context.names', 'sourceValues(context.times',
    'source_name_unknown', 'source_time_unknown', 'if values.isEmpty {',
    'ForEach(Array(values.prefix(3)), id: \\.self)', 'if values.count > 3 {',
    'source_context_more', 'Text($0).textSelection(.enabled)', 'sample.date <= Date()',
    'if let apply {', '{ apply(sample) }', 'source_time_unavailable']) assert(ui.includes(token), token);
  const block = between(tests, first, last);
  assert.equal(block, between(show(approved, fixture), first, last), 'Three authored context fixture methods');
  assert.equal(tests.replace(block, ''), show(base, fixture), 'Retain all four prior context fixture methods');
  for (const suffix of ['source_name_unknown', 'source_time_unknown', 'source_context_more']) {
    const key = 'galaxyssi.health.report_review.' + suffix;
    const lines = strings.split('\n').filter(line => line.startsWith('"' + key + '" = '));
    assert.equal(lines.length, 1, 'Unique localized ' + key);
    assert.equal(lines[0], show(approved, resource).split('\n').find(line => line.startsWith('"' + key + '" = ')));
    assert(!lines[0].endsWith('= "";'));
  }
}
module.exports = {validate};
if (require.main === module) {
  const source = read(file), tests = read(fixture), strings = read(resource);
  validate(source, tests, strings);
  const mutations = [
    ['source', 'Section(t("source_context",', 'if !context.isEmpty { Section(t("source_context",'],
    ['source', 'source_name_unknown', 'source_name'],
    ['source', 'source_time_unknown', 'source_time'],
    ['source', 'if values.isEmpty {', 'if false {'],
    ['source', 'values.prefix(3)', 'values.prefix(4)'],
    ['source', 'values.count > 3', 'values.count > 4'],
    ['source', 'source_context_more', 'source_context'],
    ['source', '.textSelection(.enabled)', ''],
    ['source', 'sample.date <= Date()', 'true'],
    ['source', 'if let apply {', 'if let apply = apply ?? { _ in } {'],
    ['source', 'names.count <= 1 && times.count == 1', 'times.count == 1'],
    ['source', 'guard matches.count == 1', 'guard matches.count > 0'],
    ['tests', 'XCTAssertTrue(result.names.isEmpty)', 'XCTAssertFalse(result.names.isEmpty)'],
    ['strings', 'galaxyssi.health.report_review.source_name_unknown', 'galaxyssi.health.report_review.source_name_absent']
  ];
  for (const [kind, from, to] of mutations) {
    const input = {source, tests, strings}[kind]; assert(input.includes(from), from);
    assert.throws(() => validate(kind === 'source' ? source.replace(from, to) : source,
      kind === 'tests' ? tests.replace(from, to) : tests,
      kind === 'strings' ? strings.replace(from, to) : strings), assert.AssertionError, from);
  }
  const pdf = read(app + 'GalaxySSIHealthPDFText.swift');
  assert(pdf.includes('GalaxySSIHealthOCRSourceContextRows(context: sourceContext)'));
  assert(pdf.includes('sourceContext: sourceContext)'));
  const editor = read(app + 'GalaxySSIHealthReportReview.swift');
  assert(editor.includes('GalaxySSIHealthOCRSourceContextRows(context: sourceContext, apply: applySourceTime)'));
  assert.equal(between(editor, '  private func applySourceTime(', '  private func load()'),
    between(show(base, app + 'GalaxySSIHealthReportReview.swift'), '  private func applySourceTime(', '  private func load()'));
  for (const token of ['.onChange(of: date) { _ in dateConfirmed = false }',
    'Toggle(t("owner", "This measurement belongs to me"), isOn: $ownership)',
    'guard scene == .active, dateConfirmed, ownership, let metric, date <= Date()']) assert(editor.includes(token), token);
  const project = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  assert.equal(project.split('GalaxySSIHealthOCRSourceContextTests.swift in Sources').length - 1, 2);
  console.log(`OCR context disclosure source contracts passed; ${mutations.length} negative mutations rejected. Three additional Swift methods authored, uncompiled/unexecuted.`);
}
