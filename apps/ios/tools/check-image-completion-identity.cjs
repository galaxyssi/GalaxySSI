// Source contracts only; no Swift execution, transport, ranking or UI acceptance.
const assert = require('node:assert/strict'), fs = require('node:fs'), cp = require('node:child_process'), path = require('node:path');
const root = path.resolve(__dirname, '../../..'), base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const policy = 'apps/ios/GalaxySSI/AgentIOSWebSearchCompletionPolicy.swift';
const fixture = 'apps/ios/GalaxySSITests/AgentIOSWebMediaNativeToolTests.swift';
const guard = 'apps/ios/tools/check-web-network-assurance-scope.cjs';
const norm = s => s.replace(/\r\n/g, '\n');
const read = f => norm(fs.readFileSync(path.join(root, f), 'utf8'));
const old = f => norm(cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16000000}));
const before = `        guard AgentIOSWebEvidencePack.mediaURL(candidate.url) != nil else { return nil }
        return AgentIOSWebEvidencePack.mediaURL(candidate.imageURL)`;
const after = `        guard !candidate.title.isBlank, AgentIOSWebEvidencePack.mediaURL(candidate.url) != nil,
          let image = AgentIOSWebEvidencePack.mediaURL(candidate.imageURL) else { return nil }
        return AgentIOSWebEvidencePack.canonicalURL(image)`;
const first = '  func testImageCompletionUsesFusionIdentityWithoutRewritingOriginalURLs()';
const last = '  func testSearchCompletionUsesCompatibilityNormalizedAndCJKQueryTokens()';
function once(s, a, b) { assert.equal(s.split(a).length, 2, a); return s.replace(a, b); }
function retained(file, source) {
  if (file === policy && source.includes(after)) return once(source, after, before);
  if (file === fixture && source.includes(first)) {
    const start = source.indexOf(first), end = source.indexOf(last, start);
    assert(end > start); assert.equal(source.split(first).length, 2);
    return source.slice(0, start) + source.slice(end);
  }
  return source;
}
function validateSource(source) {
  assert(source.includes(after));
  assert.equal(retained(policy, source), old(policy), 'Entire remaining completion policy retained');
}
function validate() {
  const source = read(policy); validateSource(source);
  assert.equal(retained(fixture, read(fixture)), old(fixture), 'All previous Swift fixtures retained');
  assert.equal(once(read(guard), "  source = require('./check-image-completion-identity.cjs').retained(file, source);\n", ''), old(guard));
  const tests = read(fixture);
  for (const token of ['?utm_source=other#preview', 'https://www.images.test:443/picture.jpg/', '?size=large',
    'testImageCompletionRejectsCandidatesFusionCannotDisplay', 'includeImages: true).count, 2)',
    'for title in ["", " \\n\\t"]', 'explicit: true', 'profile: "deep"']) assert(tests.includes(token), token);
  const fusion = read('apps/ios/GalaxySSI/AgentIOSWebSearchFusion.swift');
  for (const name of ['AgentIOSWebSearchFusion', 'AgentIOSWebEvidencePack', 'AgentIOSURLSessionWebMediaProvider']) {
    const file = 'apps/ios/GalaxySSI/' + name + '.swift';
    assert.equal(read(file), old(file), name + ' unchanged from main');
  }
  for (const token of ['!hit.title.isBlank', 'let key = media.map(AgentIOSWebEvidencePack.canonicalURL) ?? page']) assert(fusion.includes(token));
  const media = read('apps/ios/GalaxySSI/AgentIOSWebEvidencePack.swift');
  assert(media.includes('url.user == nil, url.password == nil'));
  const variants = [
    [after, before], ['!candidate.title.isBlank, ', ''],
    ['AgentIOSWebEvidencePack.canonicalURL(image)', 'image'],
    ['AgentIOSWebEvidencePack.mediaURL(candidate.url) != nil', 'true'],
    ['let image = AgentIOSWebEvidencePack.mediaURL(candidate.imageURL)', 'let image = Optional(candidate.imageURL)'],
    ['return images.count >= limit', 'return images.count > 0'],
    ['guard !explicitSources, normalizedProfile != "deep", limit > 0', 'guard limit > 0'],
    ['return images.count >= limit', 'return true']
  ];
  for (const [from, to] of variants) assert.throws(() => validateSource(once(source, from, to)));
  console.log('Image completion identity source contracts and 8 negative source mutations passed; two Swift methods authored only, no native acceptance.');
}
module.exports = {retained, validate};
if (require.main === module) validate();
