// Source contracts only; no Core Graphics/PDFKit/Vision or authored Swift fixtures are executed.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '022b735e38ac9d3ba60485f4f26edcd65f244b3d', approved = '2be222f5c';
const pdf = app + 'GalaxySSIHealthPDFText.swift', probe = app + 'GalaxySSIHealthPDFNativeProbe.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthPDFNativeProbeTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', memo = new Map();
const clean = s => s.replace(/\r\n/g, '\n');
const read = f => clean(fs.readFileSync(path.join(root, f), 'utf8'));
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16000000})));
  return memo.get(key);
}
function between(s, start, end) {
  assert.equal(s.split(start).length, 2, start); const a = s.indexOf(start), b = s.indexOf(end, a + start.length);
  assert(b > a, end); return s.slice(a, b);
}
const start = '  static func read(_ data: Data, page index: Int,', end = '  static func readImage(';
function retained(file, source) {
  if (file === pdf && source.includes('try GalaxySSIHealthPDFNativeProbe.allowsNative(reference)')) {
    const block = between(source, start, end);
    assert.equal(block, between(show(approved, pdf), start, end), 'Exact source extraction admission before companion inverse');
    return source.replace(block, between(show(base, pdf), start, end));
  }
  return source;
}
function validate(file, source) {
  assert([pdf, probe, fixture].includes(file));
  const batch = path.join(__dirname, 'check-ocr-batch-review.cjs');
  if (file === pdf && fs.existsSync(batch)) source = require(batch).retained(file, source);
  assert.equal(source, show(approved, file), 'Exact visible/native admission and source fixtures: ' + file);
  if (file === pdf) assert.equal(retained(file, source), show(base, pdf), 'Password, copy permission, render/OCR and source UI unchanged');
}
module.exports = {retained, validate};
if (require.main === module) {
  for (const file of [pdf, probe, fixture]) validate(file, read(file));
  const pbx = read(project), owned = show(approved, project).split('\n').filter(l => /GalaxySSIHealthPDFNativeProbe(?:Tests)?\.swift/.test(l));
  assert.equal(owned.length, 8);
  for (const line of owned) assert.equal(pbx.split(line).length, 2, 'Unique app/test target entry');
  const cases = [
    [probe, 'probe.rasterArea < area * 0.30', 'true'],
    [probe, 'if rasterArea >= pageArea * 0.30', 'if false'],
    [probe, 'abs(m.a * m.d - m.b * m.c)', '1'],
    [probe, 'p.frame.saved.append(p.frame.graphics)', ''],
    [probe, 'p.frame.graphics = saved', ''],
    [probe, 'if !p.frame.graphics.textVisible', 'if false'],
    [probe, '&& fill > 0', ''],
    [probe, '&& stroke > 0', ''],
    [probe, 'probe.operations > 250_000', 'false'],
    [probe, 'Task.isCancelled || ', ''],
    [probe, 'frames.count < 8', 'true'],
    [probe, 'p.frame.saved.count < 64', 'true'],
    [probe, 'activeForms.insert(stream).inserted', 'true'],
    [probe, 'graphics.matrix = Self.transform(values).concatenating(graphics.matrix)', 'graphics.matrix = .identity'],
    [probe, 'resources = frame.resources', 'resources = nil'],
    [probe, 'scan(child, resources: resources, graphics: graphics)', ''],
    [probe, 'case "Image": image()', 'case "Image": break'],
    [probe, 'p.image()', ''],
    [probe, 'String(cString: subtype) == "Type3"', 'false'],
    [probe, '$0.properties.generalCategory == .privateUse', 'false'],
    [pdf, 'if !forceOCR, nativeComplete,', 'if !forceOCR,'],
    [pdf, 'try GalaxySSIHealthPDFNativeProbe.allowsNative(reference)', 'true'],
    [pdf, 'characters > 50_000', 'false'],
    [pdf, 'lines.count <= 1_000', 'true'],
    [pdf, 'if highlight == nil { nativeComplete = false }', ''],
    [pdf, 'let document = try open(data, password: password, extracting: true)', 'let document = try open(data, password: password)'],
    [pdf, 'if extracting && !document.allowsCopying { throw Failure.extractionRestricted }', ''],
    [pdf, 'let regions = try recognize(image)', 'let regions: [Region] = []']
  ];
  for (const [file, from, to] of cases) {
    const source = read(file); assert(source.includes(from), from);
    assert.throws(() => validate(file, source.replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 8);
  assert.throws(() => validate(fixture, read(fixture).replace('XCTAssertFalse(try probe(scanned))', 'XCTAssertTrue(try probe(scanned))')));
  console.log('PDF native fallback source contracts: PASS; 29 negative mutations; eight Swift methods authored only.');
}
