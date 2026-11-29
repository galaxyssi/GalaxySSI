// Exact source scope and mutations, not Swift/XCTest execution or native UI acceptance.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..');
const base = 'ef5f0285d67d685c35f31cc37863811e76caee2d';
const approved = 'a7b3b16aa28c3e727dab4bcf1752d658198d6ba9';
const file = 'apps/ios/GalaxySSI/GalaxySSIHealthTrendView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthTrendDeviceScopeTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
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
const ranges = [
  ['struct GalaxySSIHealthTrendDevice:', 'struct GalaxySSIHealthTrend {'],
  ['    .onChange(of: device)', '    .onChange(of: calendar)'],
  ['    .onChange(of: source)', '    .onDisappear'],
  ['  private func deviceTitle(', '  private func readingSource(']
];
function retained(target, source) {
  if (target === file && source.includes('  var token: String {')) {
    source = once(source, 'import CryptoKit\n');
    for (const [start, end] of ranges) {
      const block = between(source, start, end);
      assert.equal(block, between(show(approved, file), start, end), 'Exact reviewed Bluetooth scope block: ' + start);
      source = once(source, block, between(show(base, file), start, end));
    }
    const line = s => s.split('\n').find(l => l.includes('Text(aggregationTitle(aggregation) +'));
    source = once(source, line(show(approved, file)), line(show(base, file)));
    const old = '      devices = source == .healthKit ? [] : GalaxySSIHealthTrendDevice.options(in: current, metric: metric)';
    source = once(source, old.replace(/\)$/, ',\n        from: trendSpec.interval.start, through: snapshotTime)'), old);
  }
  if (target === project && source.includes('GalaxySSIHealthTrendDeviceScopeTests.swift')) {
    const entries = show(approved, project).split('\n').filter(l => l.includes('GalaxySSIHealthTrendDeviceScopeTests.swift'));
    assert.equal(entries.length, 4);
    for (const entry of entries) source = once(source, entry + '\n');
  }
  return source;
}
function normalizeCatch(source) {
  const tool = path.join(__dirname, 'check-health-assistant-catch-state.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function validate(source, tests, registration) {
  assert(source.includes('  var token: String {'));
  assert.equal(normalizeCatch(retained(file, source)), normalizeCatch(show(base, file)),
    'Unrelated chart/cohort/revision/permission/analysis behavior remains exact');
  assert.equal(tests, show(approved, fixture), 'Exact three authored device scope fixture methods');
  retained(project, registration);
  assert.equal(registration.split('GalaxySSIHealthTrendDeviceScopeTests.swift in Sources').length - 1, 2);
  for (const token of ['from: Date = .distantPast, through: Date = .distantFuture',
    '!$0.deleted && $0.metric == metric && $0.measuredAt >= from && $0.measuredAt <= through',
    'Dictionary(grouping: receipts, by: \\.device)', 'id.uuidString.lowercased()',
    'SHA256.hash(data: binding).prefix(4)', 'if value != nil { source = .bluetooth }',
    'if value != .bluetooth { device = nil }', 'from: trendSpec.interval.start, through: snapshotTime',
    'return readings.filter { $0.bluetoothReceipt?.device == device }',
    '.disabled(comparisonAnchor != nil)', 'return deviceTitle(option)',
    'private var selectedSourceTitle: String']) assert(source.includes(token), token);
  assert(!between(source, '  private func deviceTitle(', '  private func readingSource(').includes('firstIndex'));
  const device = between(source, 'struct GalaxySSIHealthTrendDevice:', 'struct GalaxySSIHealthTrend {');
  assert(!device.includes('CBCentralManager')); assert(!device.includes('UserDefaults'));
}
module.exports = {retained, validate};
if (require.main === module) {
  const source = read(file), tests = read(fixture), registration = read(project);
  validate(source, tests, registration);
  const mutations = [
    ['source', '$0.measuredAt >= from && ', ''],
    ['source', ' && $0.measuredAt <= through', ''],
    ['source', '!$0.deleted && $0.metric == metric &&', '$0.metric == metric &&'],
    ['source', '$0.metric == metric &&', 'true &&'],
    ['source', 'from: trendSpec.interval.start, through: snapshotTime', 'from: .distantPast, through: .distantFuture'],
    ['source', 'if value != nil { source = .bluetooth }', ''],
    ['source', 'if value != .bluetooth { device = nil }', ''],
    ['source', '"galaxyssi.health.trend.device.v1:"', '""'],
    ['source', 'id.uuidString.lowercased()', 'name ?? ""'],
    ['source', 'SHA256.hash(data: binding).prefix(4)', 'binding.prefix(4)'],
    ['source', ' + option.token', ' + option.id.uuidString'],
    ['source', 'return deviceTitle(option)', 'return sourceTitle(source)'],
    ['source', '$0.bluetoothReceipt?.device == device', '$0.bluetoothReceipt != nil'],
    ['source', '.disabled(comparisonAnchor != nil)', '.disabled(false)'],
    ['tests', 'XCTAssertEqual(first.token, "991803fa")', 'XCTAssertEqual(first.token, "991803fb")'],
    ['project', 'AC3850000000000000000001 /* GalaxySSIHealthTrendDeviceScopeTests.swift in Sources */,', '']
  ];
  for (const [kind, from, to] of mutations) {
    assert({source, tests, project: registration}[kind].includes(from), from);
    assert.throws(() => validate(kind === 'source' ? source.replace(from, to) : source,
      kind === 'tests' ? tests.replace(from, to) : tests,
      kind === 'project' ? registration.replace(from, to) : registration), assert.AssertionError, from);
  }
  console.log(`Bluetooth trend source contracts passed; ${mutations.length} negative mutations rejected. Three Swift methods authored, uncompiled/unexecuted.`);
}
