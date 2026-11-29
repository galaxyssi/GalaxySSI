// Exact source contracts only; no Swift, encrypted storage, UI or authored fixtures are executed.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '3f07b9947de452fd6ba6920eb9980bdddae2eb59', approved = 'e523a73f40502b1f38bf4028b04b65cc072f79af';
const reviewedEditor = 'd1e637337';
const reviewedTime = '6ba919d52';
const reviewedStorage = '96477ea1d';
const reviewedPartial = '96477ea1d';
const records = app + 'GalaxySSIHealthRecords.swift', review = app + 'GalaxySSIHealthReportReview.swift';
const jobs = app + 'GalaxySSIHealthRecognitionJobs.swift', pdf = app + 'GalaxySSIHealthPDFText.swift';
const model = app + 'GalaxySSIHealthOCRBatch.swift', view = app + 'GalaxySSIHealthOCRBatchView.swift';
const sourceView = app + 'GalaxySSIHealthOCRBatchSourceView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthOCRBatchTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', resource = app + 'zh-Hans.lproj/Localizable.strings';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => require('./check-health-source-overview.cjs').retained(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16000000})));
  return memo.get(key);
}
function once(s, from, to = '') { assert.equal(s.split(from).length, 2, from); return s.replace(from, to); }
function between(s, start, end) {
  assert.equal(s.split(start).length, 2, start); const a = s.indexOf(start), b = s.indexOf(end, a + start.length);
  assert(b > a, end); return s.slice(a, b);
}
const helperStart = '  func saveOCRBatchSelection(', confirmStart = '  func confirmReportItems(', linkStart = '  func linkReportDuplicates(';
const entry = '        NavigationLink {\n          GalaxySSIHealthOCRBatchView(records: records, originals: store, jobID: job.id)\n' +
  '        } label: {\n          Text(GalaxySSIHealthOCRBatch.text("title", "Review OCR candidates", language))\n        }\n';
function retained(file, text) {
  text = require('./check-health-source-overview.cjs').retained(file, text);
  if (file === records && text.includes(helperStart)) {
    const helpers = between(text, helperStart, confirmStart);
    assert.equal(helpers, between(show(reviewedStorage, records), helperStart, confirmStart), 'Exact source/job/owner selection API');
    text = once(text, helpers);
    text = once(text, '    var ocrBatchSelections: [UUID: GalaxySSIHealthOCRBatch.Selection]?\n');
    text = once(text, '    var ocrPartialDrafts: [GalaxySSIHealthOCRBatch.Draft]?\n');
    text = once(text, '    archive.ocrPartialDrafts?.removeAll { $0.source == input.source }\n');
    text = once(text, '      archive.ocrPartialDrafts?.removeAll { $0.fields.metric == metric }\n');
    const pruning = between(text, '    if archive.ocrPartialDrafts != nil {', '    if let reminders = archive.localCareFollowUps,');
    assert.equal(pruning, between(show(reviewedStorage, records), '    if archive.ocrPartialDrafts != nil {',
      '    if let reminders = archive.localCareFollowUps,'), 'Exact partial-draft deletion lifecycle');
    text = once(text, pruning);
    const confirm = between(text, confirmStart, linkStart);
    assert.equal(confirm, between(show(reviewedTime, records), confirmStart, linkStart), 'Reviewed atomic batch save plus cap/time guard');
    text = once(text, confirm, between(show(base, records), confirmStart, linkStart));
    text = once(text, '    guard selected.count <= GalaxySSIHealthOCRBatch.selectionLimit,\n          store.owner == owner', '    guard store.owner == owner');
  }
  if (file === review && text.includes('  var localPrefill: GalaxySSIHealthReportVision.Row? = nil')) {
    assert.equal(text, show(reviewedEditor, review), 'Exact editor/pulse/privacy and bounded legacy selection changes');
    text = show(base, review);
  }
  if (file === jobs && text.includes('GalaxySSIHealthOCRBatchView(')) text = once(text, entry);
  if (file === pdf && text.includes('\nstruct GalaxySSIHealthPDFSourceViewport: View {'))
    text = once(text, '\nstruct GalaxySSIHealthPDFSourceViewport: View {', '\nprivate struct GalaxySSIHealthPDFSourceViewport: View {');
  return text;
}
function validate(file, text) {
  if ([model, view, sourceView, fixture].includes(file)) return assert.equal(text,
    show([model, fixture, view].includes(file) ? reviewedPartial : approved, file), 'Exact reviewed OCR batch source: ' + file);
  assert([records, review, jobs, pdf].includes(file));
  const expected = file === pdf ? text : show(file === review ? reviewedEditor : file === records ? reviewedStorage : approved, file);
  if (file !== pdf) assert.equal(text, expected);
  let old = retained(file, text);
  if (file === pdf) {
    assert(text.includes('\nstruct GalaxySSIHealthPDFSourceViewport: View {'));
    const tool = path.join(__dirname, 'check-pdf-native-fallback.cjs');
    if (fs.existsSync(tool)) old = require(tool).retained(file, old);
  }
  assert.equal(old, show(base, file), 'No unrelated source changes after exact inverses: ' + file);
}
module.exports = {retained, validate};
if (require.main === module) {
  const files = [model, view, sourceView, fixture, records, review, jobs, pdf];
  for (const file of files) validate(file, read(file));
  const owned = show(approved, project).split('\n').filter(l => /GalaxySSIHealthOCRBatch(?:SourceView|View|Tests)?\.swift/.test(l));
  assert.equal(owned.length, 16);
  for (const line of owned) assert.equal(read(project).split(line).length, 2, 'Unique app/test target registration');
  const keys = show(reviewedEditor, resource).split('\n').filter(l => l.startsWith('"galaxyssi.health.ocr_batch.') ||
    l.startsWith('"galaxyssi.health.report_review.pulse"') || l.startsWith('"galaxyssi.health.report_review.batch_more"') ||
    l.startsWith('"galaxyssi.health.report_review.use_current_time"') || l.startsWith('"galaxyssi.health.report_review.invalid_time"'));
  assert.equal(keys.length, 23);
  for (const line of keys) assert.equal(read(resource).split(line).length, 2, 'Exact localized batch key');
  const mutations = [
    [model, 'static let pageSize = 20', 'static let pageSize = 300'],
    [model, 'static let selectionLimit = 100', 'static let selectionLimit = 300'],
    [model, 'stored.jobVersion == job.version', 'true'],
    [model, 'versions.count <= selectionLimit', 'true'],
    [model, 'archive.recognitionJobs?.contains(expected) == true', 'true'],
    [model, 'validSelection(versions, rows: rows(job: expected, archive: archive)) == versions', 'true'],
    [model, 'let saved = Set(archive.revisions.compactMap(\\.reportSource)', 'let saved = Set([Review.Source]()'],
    [model, 'reviewed.reading.measuredAt <= Date().addingTimeInterval(60)', 'true'],
    [model, 'reviewed.reading.measuredAt.timeIntervalSince1970 > 0', 'true'],
    [model, 'job.id.uuidString + ":"', '"" + ":"'],
    [model, 'let jobVersion: UUID', 'let jobVersion: String'],
    [model, 'GalaxySSIHealthOCRLabRow.parse(line.text)', 'nil as GalaxySSIHealthOCRLabRow?'],
    [model, 'safe(line.text, value: NSUnionRange(pair.range(at: 1), pair.range(at: 2)))', 'true'],
    [records, 'originals.owner == owner', 'true'],
    [records, 'originals.restoreRecordsFile == isolatedFile', 'true'],
    [records, '_ = try originals.read(job.original)', ''],
    [records, 'try GalaxySSIHealthOCRBatch.validate(versions, expected: job, archive: archive)', ''],
    [records, 'try confirmReportItems(versions, original: job.original)', ''],
    [records, 'fields.bounded, archive.recognitionJobs?.contains(job) == true', 'true'],
    [records, 'index.map({ drafts[$0].version }) == expected', 'true'],
    [records, 'archive.reportReview?.first(where: { $0.source == source })?.version == reviewed', 'true'],
    [records, 'archive.reportReview?.removeAll { $0.source == source }', ''],
    [records, 'archive.ocrPartialDrafts?.removeAll { $0.source == input.source }', ''],
    [records, '!removed.contains(draft.source.original)', 'true'],
    [records, 'archive.ocrPartialDrafts?.removeAll { $0.fields.metric == metric }', ''],
    [review, 'dateConfirmed = false; ownership = false\n          lastFields = partialFields', 'lastFields = partialFields'],
    [review, 'lastFields = nil; partialVersion = nil', ''],
    [view, 'localPrefill: candidate.prefill, localJob: job', 'localPrefill: candidate.prefill'],
    [view, 'if row.selectable, let reviewed = row.reviewed', 'if let reviewed = row.reviewed'],
    [view, '!confirmation.isEmpty, confirmation == selected', '!confirmation.isEmpty'],
    [view, 'loadedOwner == records.owner, loadedDataset == records.isolatedFile', 'true'],
    [view, 'consent = false; preview = nil', 'preview = nil'],
    [view, 'job = nil; rows = []', 'rows = []'],
    [sourceView, 'token == request, !Task.isCancelled', 'true'],
    [sourceView, 'owner == records.owner, dataset == records.isolatedFile', 'true'],
    [sourceView, 'job.original == original, original.kind.isReport', 'true'],
    [sourceView, 'try verify()\n      image = rendered.image', 'image = rendered.image'],
    [review, 'editorOwner == records.owner', 'true'],
    [review, 'editorDataset == records.isolatedFile', 'true'],
    [review, 'dateConfirmed, ownership, let metric', 'dateConfirmed, let metric'],
    [review, 'localPrefill == nil || (dateChosen && date.timeIntervalSince1970 > 0)', 'true'],
    [review, '.disabled(localPrefill != nil && !dateChosen)', ''],
    [review, 'pulse: metric == .bloodPressure && !pulse.isBlank ? decimal(pulse) : nil', 'pulse: nil']
  ];
  for (const [file, from, to] of mutations) {
    const text = read(file); assert(text.includes(from), from);
    assert.throws(() => validate(file, text.replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 6);
  assert.throws(() => validate(fixture, read(fixture).replace('XCTAssertEqual(rows.count, 3)', 'XCTAssertEqual(rows.count, 1)')));
  console.log('OCR batch review source contracts: PASS; 44 negative mutations; six Swift methods authored only.');
}
