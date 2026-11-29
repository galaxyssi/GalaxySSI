// Source contracts only; no Swift compilation, fixture execution or native runtime evidence.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'eafb69ca5b4e123c118c43ce7d5b72768a8ece21', approved = '32484b9f7';
const model = app + 'GalaxySSIHealthTableImport.swift', view = app + 'GalaxySSIHealthTableSourceView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthTableBatchScopeTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', memo = new Map();
const clean = s => s.replace(/\r\n/g, '\n');
const read = f => clean(fs.readFileSync(path.join(root, f), 'utf8'));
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
const start = '    static func scopedOriginal(', end = '    static func original(';
const call = 'GalaxySSIHealthTableImport.Batch.scopedOriginal(for: batchID, in: records.load().tableBatches ?? [])';
const oldCall = call.replace('.scopedOriginal(', '.original(');
function retained(file, source) {
  if (file === model && source.includes(start)) {
    const block = between(source, start, end);
    assert.equal(block, between(show(approved, model), start, end), 'Exact logical metadata and verified byte resolution');
    source = source.replace(block, '');
  }
  if (file === view && source.includes('Batch.scopedOriginal(')) {
    assert.equal(source.split(call).length, 2, 'Single scoped source authority');
    source = source.replace(call, oldCall);
  }
  return source;
}
function pinned(file, source) {
  const tool = path.join(__dirname, 'check-trend-pinned-revision.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function validate(file, source) {
  assert([model, view, fixture].includes(file));
  if (file === model) {
    assert(source.includes(start));
    assert.equal(retained(file, source), show(base, file), 'Existing physical resolver, links, export and parser unchanged');
  } else if (file === view) {
    assert(source.includes(call));
    const normalized = pinned(file, retained(file, source));
    assert.equal(normalized, show(base, file), 'Only central batch resolver changes; lifecycle and save revalidation retained');
  } else assert.equal(source, show(approved, fixture), 'Six authored native fixtures (not executed by this tool)');
}
module.exports = {retained, validate};
if (require.main === module) {
  for (const file of [model, view, fixture]) validate(file, read(file));
  assert.equal(retained(model, show(base, model)), show(base, model));
  assert.equal(retained(view, show(base, view)), show(base, view));
  const pbx = read(project);
  for (const line of show(approved, project).split('\n').filter(s => s.includes('GalaxySSIHealthTableBatchScopeTests.swift'))) {
    assert.equal(pbx.split(line).length, 2, 'Unique test target registration');
  }
  const mutations = [
    [model, 'let entry = batches.first(where: { $0.id == id })', 'let entry = batches.first'],
    [model, 'original(for: id, in: batches)', 'batches.first'],
    [model, 'if let expected = entry.sourceDigest,', 'if let expected = retained.sourceDigest,'],
    [model, 'GalaxySSIHealthTableImport.digest(retained.data) != expected', 'false'],
    [model, 'Self(id: entry.id,', 'Self(id: retained.id,'],
    [model, 'name: entry.name,', 'name: retained.name,'],
    [model, 'at: entry.at,', 'at: retained.at,'],
    [model, 'data: retained.data,', 'data: entry.data,'],
    [model, 'inserted: entry.inserted,', 'inserted: retained.inserted,'],
    [model, 'undone: entry.undone,', 'undone: retained.undone,'],
    [model, 'linked: entry.linked,', 'linked: retained.linked,'],
    [model, 'sourceDigest: entry.sourceDigest)', 'sourceDigest: retained.sourceDigest)'],
    [model, 'source.batch == batch.id', 'true'],
    [model, 'guard batch.undone == nil else', 'guard true else'],
    [view, call, oldCall],
    [fixture, 'XCTAssertEqual(resolved.id, selected.id)', 'XCTAssertEqual(resolved.id, donor.id)']
  ];
  for (const [file, from, to] of mutations) {
    const source = read(file); assert(source.includes(from), from);
    assert.throws(() => validate(file, source.replace(from, to)), undefined, 'Must reject: ' + from);
  }
  console.log('Table batch scope source contracts: PASS; 16 negative mutations; six Swift fixtures authored only.');
}
