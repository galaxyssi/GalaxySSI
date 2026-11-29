// Source contracts and negative source mutations only; never Swift/native execution.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..');
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const app = 'apps/ios/GalaxySSI/';
const handoff = app + 'GalaxySSIHealthAtlasAgentHandoff.swift';
const state = app + 'GalaxySSIHealthAtlasState.swift';
const read = f => fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n');
const old = f => cp.execFileSync('git', ['show', base + ':' + f], {
  cwd: root, encoding: 'utf8', maxBuffer: 32_000_000
}).replace(/\r\n/g, '\n');
const changes = new Map([
  [state, [
    ['GalaxySSIHealthAtlasAsk(atlas: atlas, entry: nil, selection: .init(),',
      'GalaxySSIHealthAtlasAsk(atlas: atlas, entry: kind == "whole" ? state.wholeEntry(in: atlas) : nil, selection: .init(),'],
    ['          structurePosition: { state.questionStructurePosition(atlas: atlas, entry: nil) },\n',
      '          structurePosition: { state.questionStructurePosition(atlas: atlas, entry: nil) },\n          wholeBodyOverview: kind == "whole",\n']
  ]],
  [handoff, [
    ['enum GalaxySSIHealthAtlasQuestion {\n', `enum GalaxySSIHealthAtlasQuestion {
  static func wholeBody(atlas: GalaxySSIHealthAtlas, entry: GalaxySSIHealthAtlas.Entry?,
                        language: String, structurePosition: Int?) -> String {
    // The focused organ owns the discussion; the visible step belongs to the whole-body plate.
    let selection = GalaxySSIHealthAtlasState.Selection()
    let prompt = base(atlas: atlas, entry: entry, selection: selection, research: false, language: language)
    guard !prompt.isEmpty else { return "" }
    let structure = GalaxySSIHealthAtlasDiscussion.structureContext(atlas: atlas, entry: nil,
      selection: selection, position: structurePosition, language: language)
    return structure.isEmpty ? prompt : prompt + "\\n" + structure
  }
`],
    ['  var structurePosition: (() -> Int)? = nil\n',
      '  var structurePosition: (() -> Int)? = nil\n  var wholeBodyOverview = false\n'],
    ['  @State private var previewGeneration: UInt64 = 0\n',
      '  @State private var previewGeneration: UInt64 = 0\n  @State private var previewItemID = ""\n  @State private var previewTitle = ""\n'],
    [`      let question = GalaxySSIHealthAtlasQuestion.build(atlas: atlas, entry: entry, selection: selectionSnapshot?() ?? selection,
        research: includesResearch, language: language, structurePosition: structurePosition?())`,
    `      let question = wholeBodyOverview
        ? GalaxySSIHealthAtlasQuestion.wholeBody(atlas: atlas, entry: entry, language: language,
            structurePosition: structurePosition?())
        : GalaxySSIHealthAtlasQuestion.build(atlas: atlas, entry: entry, selection: selectionSnapshot?() ?? selection,
            research: includesResearch, language: language, structurePosition: structurePosition?())`],
    ['      previewGeneration = store.runtimePlaintextGeneration\n',
      '      previewGeneration = store.runtimePlaintextGeneration\n      previewItemID = entry?.id ?? "whole"\n      previewTitle = entry.map { GalaxySSIHealthAtlasText.get($0.name, language) } ?? t("whole")\n'],
    ['    .onChange(of: scene) { value in if value != .active { clearPreview() } }\n',
      '    .onChange(of: scene) { value in if value != .active { clearPreview() } }\n    .onChange(of: entry?.id) { _ in clearPreview() }\n    .onChange(of: wholeBodyOverview) { _ in clearPreview() }\n'],
    [`      let session = GalaxySSIHealthAtlasDiscussion.conversation(store: store, itemID: entry?.id ?? "whole",
        title: entry.map { GalaxySSIHealthAtlasText.get($0.name, language) } ?? t("whole")),`,
    `      previewItemID == (entry?.id ?? "whole"), !previewTitle.isBlank,
      let session = GalaxySSIHealthAtlasDiscussion.conversation(store: store, itemID: previewItemID,
        title: previewTitle),`],
    ['    prepared = nil; preview = nil; userQuestion = ""; previewOwner = ""\n',
      '    prepared = nil; preview = nil; userQuestion = ""; previewOwner = ""\n    previewItemID = ""; previewTitle = ""\n']
  ]]
]);

function retained(file, source) {
  for (const [before, after] of [...changes.get(file)].reverse()) {
    assert.equal(source.split(after).length, 2, file + ': exact reviewed change required');
    source = source.replace(after, before);
  }
  return source;
}
function validate(sources) {
  for (const [file, source] of sources) assert.equal(retained(file, source), old(file),
    file + ': generic educational/Values exclusion, capability and navigation behavior retained');
}
module.exports = {retained, validate};

if (require.main === module) {
  const sources = new Map([...changes.keys()].map(f => [f, read(f)]));
  validate(sources);
  let negatives = 0;
  for (const [file, pairs] of changes) for (const [before, after] of pairs) {
    const mutated = new Map(sources);
    mutated.set(file, sources.get(file).replace(after, before));
    assert.throws(() => validate(mutated)); negatives++;
  }
  // Reject semantic mutations, not only an exact revert of an entire reviewed block.
  for (const [file, before, after] of [
    [handoff, 'entry: nil,\n      selection: selection, position: structurePosition',
      'entry: entry,\n      selection: selection, position: structurePosition'],
    [handoff, 'research: false, language: language)', 'research: true, language: language)'],
    [handoff, 'previewItemID == (entry?.id ?? "whole")', 'true'],
    [handoff, 'onPreviewStateChange?(true)', 'onPreviewStateChange?(false)'],
    [handoff, 'attachments: []', 'attachments: attachments']
  ]) {
    assert(sources.get(file).includes(before));
    const mutated = new Map(sources);
    mutated.set(file, sources.get(file).replace(before, after));
    assert.throws(() => validate(mutated)); negatives++;
  }
  const android = read('apps/android/app/src/main/java/com/galaxyssi/chat/HealthBodyAtlasActivity.kt');
  for (const token of ['else ask(item ?: if (section == 0) wholeItem(data) else null)',
    'data[wholeFocus] ?: requireNotNull(data["heart"])', 'item?.id ?: "whole"']) assert(android.includes(token), token);
  // These exact peers are deliberately not rewritten to make old broad guards pass.
  for (const name of ['GalaxySSIHealthAtlasDiscussion', 'GalaxySSIHealthAtlasReadings',
    'GalaxySSIHealthAtlasDetail', 'GalaxySSIHealthAtlasArtwork', 'GalaxySSIHealthAtlasChapterClock',
    'GalaxySSIHealthAtlasAgentContext', 'GalaxySSIHealthCareDiscussion']) {
    assert.equal(read(app + name + '.swift'), old(app + name + '.swift'), name + ' unchanged');
  }
  const fixture = read('apps/ios/GalaxySSITests/GalaxySSIHealthAtlasDiscussionTests.swift');
  assert.equal((fixture.match(/func test/g) || []).length, 12);
  for (const token of ['testWholeBodyFocusUsesFreshEducationalSelectionAndVisibleWholePlate',
    'testWholeBodyFallbackAndClampedStepKeepWholePlateContext', 'for language in ["en", "zh-Hans"]',
    'for id in ["heart", "lungs"]', 'wrappedValue.tab = .values', 'for position in [-1, 0, 1, Int.max]']) {
    assert(fixture.includes(token), token);
  }
  console.log('Atlas root focus: Android caller, two exact main-relative app deltas and ' + negatives +
    ' negative source mutations passed; twelve Swift fixture methods authored, NOT executed.');
}
