// Exact source/mutation contracts only; no Swift, images, storage or picker execution.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '627fe2d405b328e5505b639f3009a57a248fed81';
const approved = '7108cd38df292971d1a35c98b8016a41f0181083';
const records = app + 'GalaxySSIHealthRecords.swift', review = app + 'GalaxySSIHealthReportReview.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthImageEvidenceTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
const resource = app + 'zh-Hans.lproj/Localizable.strings';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => batch(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function batch(file, source) {
  const tool = path.join(__dirname, 'check-ocr-batch-review.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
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
const linkStart = '  func linkReportDuplicates(', linkEnd = '  func importTable(';
const exportStart = '  static func export(_ linked: [Linked], pdf: Data)', exportEnd = '  static func text(';
const imagePage = '            original.kind != .image || item.source.page == 0,\n';
const typeGuard = '    guard store.owner == owner, store.restoreRecordsFile == isolatedFile,\n' +
  '          original.kind == .pdf || original.kind == .image else { throw Failure.invalid }';
function retained(file, source) {
  source = batch(file, source);
  if (file === records && source.includes(typeGuard)) {
    const block = between(source, linkStart, linkEnd);
    assert.equal(block, between(show(approved, file), linkStart, linkEnd), 'Exact image link extension with retained atomic kernel');
    source = once(source, block, between(show(base, file), linkStart, linkEnd));
  }
  if (file === review && source.includes('  private static func buildExport(')) {
    source = once(source, 'import CryptoKit\n');
    const block = between(source, exportStart, exportEnd);
    assert.equal(block, between(show(approved, file), exportStart, exportEnd), 'Exact typed export wrappers and common ZIP kernel');
    source = once(source, block, between(show(base, file), exportStart, exportEnd));
    assert.equal(source.split('Export linked measurements and original').length - 1, 2);
    source = source.replaceAll('Export linked measurements and original', 'Export linked measurements and PDF');
    source = once(source, 'GalaxySSIHealthReportReview.export(fresh, original: original, bytes: store.read(original))',
      'GalaxySSIHealthReportReview.export(fresh, pdf: store.read(original))');
  }
  if (file === project && source.includes('GalaxySSIHealthImageEvidenceTests.swift')) {
    const entries = show(approved, file).split('\n').filter(l => l.includes('GalaxySSIHealthImageEvidenceTests.swift'));
    assert.equal(entries.length, 4); for (const entry of entries) source = once(source, entry + '\n');
  }
  return source;
}
function validate(input) {
  const storage = batch(records, input[records]), ui = batch(review, input[review]);
  assert(storage.includes(typeGuard)); assert(storage.includes(imagePage));
  retained(records, storage);
  assert.equal(retained(review, ui), show(base, review), 'Only reviewed export/source label changes in report review');
  assert.equal(input[fixture], show(approved, fixture), 'Six exact authored image/PDF fixture methods');
  const shared = between(ui, '  private static func buildExport(', exportEnd);
  const restored = once(once(shared,
    '  private static func buildExport(_ linked: [Linked], originalBytes: Data, path: String) throws -> Data {',
    '  static func export(_ linked: [Linked], pdf: Data) throws -> Data {'),
    '.init(path: path, data: originalBytes)', '.init(path: "original.pdf", data: pdf)');
  assert.equal(restored, between(show(base, review), exportStart, exportEnd), 'Exact prior CSV/manifest/ZIP kernel');
  const link = between(storage, linkStart, linkEnd);
  assert(link.indexOf('try store.read(original)') < link.indexOf('var archive = try load()'));
  for (const token of ['chosen.count == selected.count', 'item.source.sha256 == original.sha256',
    'GalaxySSIHealthReportReview.exactTarget(for: item, current: current) == target',
    'guard linked.target == target', 'evidence.count < 5_000', 'try persist(archive)']) assert(link.includes(token), token);
  assert.equal(link.split('try persist(archive)').length - 1, 1);
  assert(link.indexOf('try persist(archive)') > link.indexOf('for item in chosen'));
  const typed = between(ui, '  static func export(_ linked: [Linked], original:', '  private static func buildExport(');
  for (const token of ['type.conforms(to: .pdf)', 'type.conforms(to: .image)', 'ext.utf8.allSatisfy',
    'bytes.count == original.bytes', 'SHA256.hash(data: bytes)', '== original.sha256',
    '$0.source.original == original.id', '$0.source.sha256 == original.sha256',
    'original.kind != .image || $0.source.page == 0', 'path: "original." + ext']) assert(typed.includes(token), token);
  retained(project, input[project]);
  const prefix = '"galaxyssi.health.report_review.export_links" = ';
  const lines = s => s.split('\n').filter(l => l.startsWith(prefix));
  assert.equal(lines(input[resource]).length, 1); assert.deepEqual(lines(input[resource]), lines(show(approved, resource)));
  assert.equal((input[fixture].match(/^  func test/gm) || []).length, 6);
}
module.exports = {retained, validate};
if (require.main === module) {
  const files = [records, review, fixture, project, resource];
  const input = Object.fromEntries(files.map(f => [f, read(f)])); validate(input);
  const mutations = [
    [records, 'store.owner == owner, store.restoreRecordsFile == isolatedFile', 'true'],
    [records, 'original.kind == .pdf || original.kind == .image', 'true'],
    [records, imagePage, ''],
    [records, '    _ = try store.read(original)\n    var archive = try load()', '    var archive = try load()'],
    [records, 'chosen.count == selected.count', 'true'],
    [records, 'item.source.sha256 == original.sha256', 'true'],
    [records, 'GalaxySSIHealthReportReview.exactTarget(for: item, current: current) == target', 'true'],
    [records, 'guard linked.target == target', 'guard true'],
    [review, 'bytes.count == original.bytes', 'true'],
    [review, 'SHA256.hash(data: bytes)', 'SHA256.hash(data: Data())'],
    [review, '$0.source.original == original.id', 'true'],
    [review, '$0.source.sha256 == original.sha256', 'true'],
    [review, 'ext.utf8.allSatisfy', 'ext.utf8.contains'],
    [review, 'path: "original." + ext', 'path: "original.pdf"'],
    [review, 'original: original, bytes: store.read(original)', 'original: original, bytes: Data()'],
    [review, 'includeNotes: false', 'includeNotes: true'],
    [fixture, 'XCTAssertEqual(archive.current.count, 1)', 'XCTAssertEqual(archive.current.count, 2)'],
    [project, 'AC3804000000000000000001 /* GalaxySSIHealthImageEvidenceTests.swift in Sources */,', '']
  ];
  for (const [file, from, to] of mutations) {
    assert(input[file].includes(from), from);
    assert.throws(() => validate({...input, [file]: input[file].replace(from, to)}), assert.AssertionError, from);
  }
  const jobs = read(app + 'GalaxySSIHealthRecognitionJobs.swift');
  assert(jobs.includes('GalaxySSIHealthReportBatchView(records: records, store: store, original: job.original)'));
  assert(jobs.includes('captureSource: job.captureSource'));
  console.log(`Image evidence source contracts passed; ${mutations.length} negative mutations rejected. Six Swift methods authored, uncompiled/unexecuted.`);
}
