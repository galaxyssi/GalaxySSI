// Source contracts only; no Swift, native encryption, storage races or XCTest execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '0feb6b14469310a8119b9217e6ef4aeedc991917', approved = '01901e682';
const backup = app + 'GalaxySSIHealthPortableBackup.swift', view = app + 'GalaxySSIHealthBackupView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthBackupGenerationTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => androidVerification(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function androidVerification(file, source) {
  const tool = path.join(__dirname, 'check-android-health-backup-stream.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function show(ref, f) {
  const key = ref + ':' + f;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
function once(text, from, to = '') { assert.equal(text.split(from).length, 2, from); return text.replace(from, to); }
function between(text, from, to) {
  assert.equal(text.split(from).length, 2, from);
  const a = text.indexOf(from), b = text.indexOf(to, a + from.length);
  assert(b > a, to); return text.slice(a, b);
}
function retained(file, source) {
  source = androidVerification(file, source);
  if (file === backup && source.includes('  struct Generation: Equatable {')) {
    for (const [from, to] of [['  struct Generation: Equatable {', '  private struct OriginalFile: Codable {'],
      ['  private static func originalStamps(', '  private static func sourceFrames(']]) {
      const block = between(source, from, to);
      assert.equal(block, between(show(approved, file), from, to), 'Exact frozen scope or complete original stamp');
      source = once(source, block);
    }
    const owners = '    guard records.owner == originals.owner else { throw Failure.owner }\n';
    assert.equal(source.split(owners).length, 3); source = source.replaceAll(owners, '');
    source = once(source, '    guard summary == expected.summary, try plan(records: records, originals: originals) == expected\n' +
      '    else { throw Failure.stale }\n');
    source = once(source, '      originalDigests: try originalStamps(listing),',
      '      originalDigests: listing.originals.map { "\\($0.id):\\($0.sha256)" },');
  }
  if (file === view && source.includes('  @State private var generationScope:')) {
    for (const block of [
      '  @State private var generationScope: GalaxySSIHealthPortableBackup.Generation?\n',
      '      let scope = try GalaxySSIHealthPortableBackup.freezeGeneration(plan, records: records, originals: originals)\n',
      '      try GalaxySSIHealthPortableBackup.validateGeneration(scope, records: records, originals: originals)\n      generationScope = scope\n',
      '          guard let generationScope else { throw GalaxySSIHealthPortableBackup.Failure.stale }\n' +
        '          try GalaxySSIHealthPortableBackup.validateGeneration(generationScope, records: records, originals: originals)\n',
      '    generationScope = nil\n'
    ]) source = once(source, block);
  }
  return source;
}
function validate(file, source) {
  assert.equal(source, show(approved, file), 'Exact reviewed generation hooks or authored regression fixtures');
  if (file !== fixture) assert.equal(retained(file, source), show(base, file), 'All unrelated codec, restore, history and picker code retained');
}
module.exports = {retained, validate};
if (require.main === module) {
  for (const f of [backup, view, fixture]) validate(f, read(f));
  const current = read(view), created = between(current, '        case .created(let data, let summary):', '        case .verified(');
  assert(created.indexOf('validateGeneration(') < created.indexOf('try history.publish('), 'Revalidate after background encryption and before publication');
  const android = show('d5906a850bf3fef6f755432e4401a42e656edcff',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBackupRepository.kt');
  const generation = between(android, '    fun generate(', '    fun file(');
  assert.equal((generation.match(/ensureCurrent\(records, originals,/g) || []).length, 2);
  assert(generation.indexOf('raw.fd.sync()') < generation.lastIndexOf('ensureCurrent('));
  assert(generation.lastIndexOf('ensureCurrent(') < generation.indexOf('Files.move('));
  const lines = show(approved, project).split('\n').filter(line => line.includes('GalaxySSIHealthBackupGenerationTests.swift'));
  assert.equal(lines.length, 4);
  for (const line of lines) assert.equal(read(project).split(line).length, 2, 'Unique test-target registration');
  const mutations = [
    [backup, 'records.owner == generation.owner', 'true'],
    [backup, 'originals.owner == generation.owner', 'true'],
    [backup, 'records.isolatedFile == generation.recordsFile', 'true'],
    [backup, 'originals.fixtureDirectory == generation.originalsDirectory', 'true'],
    [backup, 'originals.restoreRecordsFile == generation.originalsRecordsFile', 'true'],
    [backup, 'try plan(records: records, originals: originals) == generation.plan', 'true'],
    [backup, 'summary == expected.summary', 'true'],
    [backup, 'originalDigests: try originalStamps(listing)', 'originalDigests: []'],
    [backup, 'listing.unavailableOriginals.map', '[GalaxySSIHealthOriginalStore.Original]().map'],
    [backup, 'let present: Bool', 'let present: String'],
    [view, 'let scope = try GalaxySSIHealthPortableBackup.freezeGeneration', 'let scope = try GalaxySSIHealthPortableBackup.validateGeneration'],
    [view, 'try GalaxySSIHealthPortableBackup.validateGeneration(generationScope, records: records, originals: originals)', ''],
    [view, 'generationScope = nil', ''],
    [fixture, 'XCTAssertEqual(changed.summary, plan.summary)', ''],
    [fixture, 'XCTAssertEqual(try history.entries().first?.generation, .interrupted)', '']
  ];
  for (const [file, from, to] of mutations) {
    assert(read(file).includes(from), from);
    assert.throws(() => validate(file, read(file).replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  console.log('Backup generation source contracts passed: Android before/after-publication reference, 15 rejected mutations; seven Swift methods authored only.');
}
