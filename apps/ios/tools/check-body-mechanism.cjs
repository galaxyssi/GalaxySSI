// Source contracts only. Does not compile Swift, run XCTest, or verify rendered UI.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const approved = '0c6bba11e', base = '0feb6b14469310a8119b9217e6ef4aeedc991917';
const view = app + 'GalaxySSIHealthBodyView.swift', model = app + 'GalaxySSIHealthBodyMechanism.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthBodyMechanismTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
const clean = value => value.replace(/\r\n/g, '\n');
const read = file => clean(fs.readFileSync(path.join(root, file), 'utf8'));
const cache = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!cache.has(key)) cache.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return cache.get(key);
}
function validate(file, source) {
  assert([view, model, fixture].includes(file));
  assert.equal(source, show(approved, file), 'Exact reviewed graph, playback, or authored fixtures: ' + file);
}
module.exports = {validate};
if (require.main === module) {
  for (const file of [view, model, fixture]) validate(file, read(file));
  // Compare actual lesson data against the original Android PR, not an inventory label.
  const android = show('9afcc4302f40146ddaecccf25b8717994b14fa15',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBodyLesson.kt');
  const sections = ['circulation', 'breathing', 'metabolism', 'nerves', 'digestion', 'kidneys', 'oxygen'];
  const keys = ['circ', 'breath', 'metabolic', 'nerve', 'digest', 'kidney', 'oxygen'];
  const lessons = [...read(view).matchAll(/Self\(topic: "([^"]+)", key: "([^"]+)", nodes: \[([^\]]+)\],\s*path: \[([^\]]+)\]/g)];
  assert.equal(lessons.length, 7);
  for (let index = 0; index < sections.length; index++) {
    const start = android.indexOf('private val ' + sections[index] + ' = ');
    assert(start >= 0);
    const next = android.indexOf('\n    private val ', start + 1);
    const section = android.slice(start, next < 0 ? android.indexOf('\n    fun info(', start) : next);
    const expected = [...section.matchAll(/step\((\d+), (\d+),[^\n]+HealthBodyTone\.(\w+)\)/g)]
      .map(m => [Number(m[1]), Number(m[2]), m[3].toLowerCase()]);
    const lesson = lessons.find(m => m[2] === keys[index]);
    assert(lesson);
    const path = lesson[4].split(',').map(Number);
    let tones;
    if (keys[index] === 'oxygen') tones = ['oxygen', 'oxygen'];
    else {
      const match = read(model).match(new RegExp('case "' + keys[index] + '": tones = \\[([^\\]]+)\\]'));
      assert(match); tones = [...match[1].matchAll(/"([^"]+)"/g)].map(m => m[1]);
    }
    const edges = path.slice(1).map((to, i) => [path[i], to]);
    if (keys[index] === 'kidney') edges.push([2, 3]);
    assert.deepEqual(edges.map((edge, i) => [...edge, tones[i]]), expected, 'Android directed topology and colors: ' + keys[index]);
  }
  const owned = show(approved, project).split('\n').filter(line => /GalaxySSIHealthBodyMechanism(?:Tests)?\.swift/.test(line));
  assert.equal(owned.length, 8);
  for (const line of owned) assert.equal(read(project).split(line).length, 2, 'Unique app/test registration');
  assert.equal(read(app + 'GalaxySSIHealthBodyText.swift'), show(base, app + 'GalaxySSIHealthBodyText.swift'));
  const mutations = [
    [model, 'min(steps - 1, Int(progress))', 'Int(progress)'],
    [model, 'position.isFinite', 'true'],
    [model, 'slow ? 4.7 : 2.35', 'slow ? 2.35 : 2.35'],
    [model, '$0.from == edge.to && $0.to == edge.from', 'false'],
    [model, 'tracks.enumerated()', 'tracks.prefix(1).enumerated()'],
    [model, 'points.enumerated()', 'points.prefix(2).enumerated()'],
    [model, '0.80 * frame.fraction', '0.0 * frame.fraction'],
    [model, '.lineLimit(2).minimumScaleFactor(0.65)', '.lineLimit(1)'],
    [view, '!Task.isCancelled, playing, !reduceMotion, scene == .active', 'playing'],
    [view, 'let initial = position', 'let initial = 0.0'],
    [view, '.onDisappear { playing = false }', ''],
    [view, 'if $0 != .active { playing = false }', ''],
    [view, 'if $0 { playing = false }', ''],
    [view, '.disabled(reduceMotion)', ''],
    [fixture, 'XCTAssertNotEqual(tracks[1].start.x, tracks[2].end.x)', '']
  ];
  for (const [file, from, to] of mutations) {
    assert(read(file).includes(from), from);
    assert.throws(() => validate(file, read(file).replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 4);
  console.log('Body mechanism source contracts passed: seven Android lesson topologies, 15 rejected mutations; four Swift methods authored only.');
}
