// Source contracts only. No Swift, CryptoKit, Keychain, database, startup or UI execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process'), crypto = require('node:crypto');
const root = path.resolve(__dirname, '../../..'), base = 'c6bad3465c673dfb2dcecb23b095185c129c7447', app = 'apps/ios/GalaxySSI/';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8'));
const memo = new Map();
function old(f) { if (!memo.has(f)) memo.set(f, clean(cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16000000}))); return memo.get(f); }
function once(s, a, b = '') { assert.equal(s.split(a).length, 2, a); return s.replace(a, b); }
function section(s, a, b) { const x = s.indexOf(a), y = s.indexOf(b, x + a.length); assert(x >= 0 && y > x, a); return s.slice(x, y); }
const hashes = {
  storeInit: 'e5d74fb11ca7c3a0d622691db1fa38b0b3814e8b04be74b0c71b64c45fc57ae3',
  load: 'd5949c494da3873059e7c47bffb7a881761f8907a1e54ad1093c40a71b7ffba1',
  crypto: '2f23a5ca1b1a7dfc6ecfc7da1bd966ab159bf48d4674957b687e2d9a733ee509',
  startup: '456e265c07f2765091f3f360946c19afd2c40cdc96785da353f66ce47f592d45',
  scene: '71d766aada9f0db5a331438f1ef1beb925bc88d46d303c259658e68f46462f10',
  errorUI: '71d9a459cae101c7c1659f0cc7dcdf635197cf8b439fb84f29ea019b15cdf8c4'
};
function checked(s, a, b, name) { const part = section(s, a, b); assert.equal(crypto.createHash('sha256').update(part).digest('hex'), hashes[name], 'Exact reviewed ' + name); return part; }
function retained(f, s) {
  const prior = () => old(f);
  if (f === app + 'GalaxySSIEncryptedStateStore.swift' && s.includes('    let existing = defaults.object(forKey: stateKey)')) {
    const a = '  @discardableResult\n  static func write(', b = '  static func destroy(';
    return once(s, checked(s, a, b, 'crypto'), section(prior(), a, b));
  }
  if (f === app + 'GalaxySSIStore.swift' && s.includes('  private(set) var savedStateUnavailable = false')) {
    s = once(s, '  private(set) var savedStateUnavailable = false\n');
    assert.equal(s.split(' && !savedStateUnavailable').length, 4);
    s = s.split(' && !savedStateUnavailable').join('');
    const a = '  init(defaults:', b = '  var visibleContacts:';
    s = once(s, checked(s, a, b, 'storeInit'), section(prior(), a, b));
    s = once(s, '    guard !savedStateUnavailable else { return false }\n    if defaults.object(forKey: GalaxySSIEncryptedStateStore.stateKey) != nil,\n       loadPersistedState() == nil { return false }\n');
    s = once(s, '    guard !savedStateUnavailable else { return false }\n');
    s = once(s, '  private func resetToFreshState() {\n    savedStateUnavailable = false\n', '  private func resetToFreshState() {\n');
    const c = '  private func loadPersistedState()', d = '  private func runtimeMessageSnapshot(';
    return once(s, checked(s, c, d, 'load'), section(prior(), c, d));
  }
  if (f === app + 'GalaxySSIViews.swift' && s.includes('  @Published private(set) var restorationUnavailable = false')) {
    for (const [a, b, key] of [
      ['@MainActor\nfinal class GalaxySSIStartupRuntime', '@main\nstruct GalaxySSIApp', 'startup'],
      ['private struct GalaxySSIAppScene:', 'private struct GalaxySSIRuntimeRoot:', 'scene']
    ]) s = once(s, checked(s, a, b, key), section(prior(), a, b));
    return once(s, checked(s, 'private struct GalaxySSISavedStateRecoveryView:', 'private struct GalaxySSIStartupHandoffView:', 'errorUI'));
  }
  if (f === 'apps/ios/GalaxySSITests/GalaxySSIConversationRenameTests.swift' && s.includes('\n@MainActor\nfinal class GalaxySSIEncryptedRootRecoveryTests:')) {
    return s.slice(0, s.indexOf('\n@MainActor\nfinal class GalaxySSIEncryptedRootRecoveryTests:'));
  }
  return s;
}
function normalized(f, s) {
  s = retained(f, s);
  for (const [name, method] of f === app + 'GalaxySSIStore.swift' ? [['check-pairing-history.cjs', 'retainedPairingStore']] :
    f === app + 'GalaxySSIViews.swift' ? [['check-startup-local-recovery-order.cjs', 'retained']] : []) {
    const module = path.join(__dirname, name);
    if (fs.existsSync(module)) s = method === 'retained' ? require(module)[method](f, s) : require(module)[method](s);
  }
  return s;
}
function validateProduction(f, s) { assert.equal(normalized(f, s), old(f), 'Entire source retained outside reviewed recovery/pending hooks: ' + f); }
function validate() {
  for (const name of ['GalaxySSIStore', 'GalaxySSIEncryptedStateStore', 'GalaxySSIViews']) validateProduction(app + name + '.swift', read(app + name + '.swift'));
  const fixture = 'apps/ios/GalaxySSITests/GalaxySSIConversationRenameTests.swift', tests = read(fixture);
  assert.equal(retained(fixture, tests), old(fixture));
  const added = tests.split('final class GalaxySSIEncryptedRootRecoveryTests:')[1];
  assert.equal((added.match(/  func test/g) || []).length, 10);
  for (const t of ['testEncryptedPresencePreventsFallbackToStaleLegacyPlaintext', 'testAuthenticatedButUndecodableStateIsNotTreatedAsAnEmptyAccount',
    'testMissingRootNeverClearsAnExistingSeparateChatDatabase', 'testUnwritableFreshRootDoesNotConstructStartupRuntime',
    'testMalformedStoredKeyCannotBeSilentlyReplaced', 'blocked.chatHistoryDatabase.message(id: message.id), message',
    'secrets.rootKeyWrites, writes', 'XCTAssertFalse(blocked.save(),']) assert(added.includes(t), t);
  const views = read(app + 'GalaxySSIViews.swift'), runtime = section(views, '  init?(defaults:', '@MainActor\nfinal class GalaxySSIStartupHandoff');
  assert(runtime.indexOf('guard UIApplication.shared.isProtectedDataAvailable') < runtime.indexOf('let store = GalaxySSIStore('));
  assert(runtime.indexOf('guard !store.savedStateUnavailable') < runtime.indexOf('let coordinator = MessageCoordinator('));
  const strings = app + 'zh-Hans.lproj/Localizable.strings';
  let localized = read(strings);
  for (const line of ['"galaxyssi.startup.storage_unavailable" = "\u6682\u65f6\u65e0\u6cd5\u8bfb\u53d6\u5df2\u4fdd\u5b58\u7684\u6570\u636e";\n',
    '"galaxyssi.startup.storage_recovery" = "GalaxySSI \u65e0\u6cd5\u6253\u5f00\u5df2\u4fdd\u5b58\u7684\u6570\u636e\u3002\u8bf7\u89e3\u9501 iPhone \u540e\u91cd\u8bd5\u3002\u5982\u679c\u95ee\u9898\u4ecd\u7136\u5b58\u5728\uff0c\u8bf7\u4fdd\u7559\u5e94\u7528\uff0c\u4ee5\u514d\u4e22\u5931\u6570\u636e\u3002";\n',
    '"galaxyssi.startup.storage_retry" = "\u91cd\u8bd5";\n']) localized = once(localized, line);
  const resourceLines = new Set(localized.split('\n'));
  const approvedResources = {
    'galaxyssi.security_center.revoke_this_pc_subtitle': 'c1a85545b107b89f353fe73c7003008cbf5629ed',
    'galaxyssi.security_center.revoke_device_subtitle': 'c1a85545b107b89f353fe73c7003008cbf5629ed',
    'galaxyssi.security_center.revoke_all_pc_hero_subtitle': 'c1a85545b107b89f353fe73c7003008cbf5629ed',
    'galaxyssi.health.photo_capture.take': 'ca3d2e0cf328a257eaf5769b3156f7aa148def85',
    'galaxyssi.health.photo_capture.album': 'ca3d2e0cf328a257eaf5769b3156f7aa148def85',
    'galaxyssi.health.report_review.export_links': '7108cd38df292971d1a35c98b8016a41f0181083'
  };
  for (const line of old(strings).split('\n').filter(line => line.startsWith('"'))) {
    if (resourceLines.has(line)) continue;
    const key = /^"([^"]+)"/.exec(line)?.[1], ref = approvedResources[key];
    assert(ref, 'Existing localized entry retained: ' + key);
    const approved = clean(cp.execFileSync('git', ['show', ref + ':' + strings], {cwd: root, encoding: 'utf8', maxBuffer: 16000000}))
      .split('\n').find(entry => entry.startsWith('"' + key + '" ='));
    assert(approved && resourceLines.has(approved), 'Only exact separately approved pairing/photo/evidence translation: ' + key);
  }
  const workspace = 'apps/ios/tools/check-workspace-index-scope.cjs';
  let parent = once(read(workspace), "  source = require('./check-encrypted-root-recovery.cjs').retained('apps/ios/GalaxySSI/GalaxySSIStore.swift', source);\n");
  parent = parent.replace("  source = require('./check-proactive-state-commit.cjs').retained('apps/ios/GalaxySSI/GalaxySSIStore.swift', source);\n", '');
  assert.equal(parent, old(workspace));
  const approval = 'apps/ios/tools/check-contact-approval-durability-scope.cjs';
  assert.equal(once(read(approval), "require('./check-encrypted-root-recovery.cjs').retained(file,fs.readFileSync(path.join(root,file),'utf8').replace(/\\r\\n/g,'\\n'))", "fs.readFileSync(path.join(root,file),'utf8').replace(/\\r\\n/g,'\\n')"), old(approval));
  const cases = [
    ['GalaxySSIEncryptedStateStore', 'createIfMissing: existing == nil', 'createIfMissing: true'],
    ['GalaxySSIEncryptedStateStore', 'authenticating: associatedData) else { return false }', 'authenticating: Data()) else { return false }'],
    ['GalaxySSIEncryptedStateStore', 'existing == nil || original != nil', 'true'],
    ['GalaxySSIEncryptedStateStore', 'defaults.data(forKey: stateKey) == original', 'true'],
    ['GalaxySSIStore', 'let unavailable = (encryptedPresent || legacyPresent) && restoredState == nil', 'let unavailable = false'],
    ['GalaxySSIStore', 'let shouldMigrateLegacyState = !encryptedPresent && legacyPresent', 'let shouldMigrateLegacyState = legacyPresent'],
    ['GalaxySSIStore', 'contacts = unavailable ? [] :', 'contacts ='],
    ['GalaxySSIStore', '    guard !savedStateUnavailable else { return false }\n', ''],
    ['GalaxySSIStore', 'loadPersistedState() == nil { return false }', 'loadPersistedState() == nil { return true }'],
    ['GalaxySSIStore', 'if !unavailable, !save() { savedStateUnavailable = true }', 'save()'],
    ['GalaxySSIStore', '      messagesByContact = defaultMessages', '      messagesByContact = defaultMessages\n      _ = chatHistoryDatabase.replaceAll(defaultMessages)'],
    ['GalaxySSIViews', 'guard !store.savedStateUnavailable else {', 'guard true else {'],
    ['GalaxySSIViews', 'guard UIApplication.shared.isProtectedDataAvailable else { return nil }', ''],
    ['GalaxySSIViews', 'self.started = false', 'self.started = true'],
    ['GalaxySSIViews', 'GalaxySSISavedStateRecoveryView(retry: startup.start)', 'GalaxySSIStartupHandoffView()'],
    ['GalaxySSIViews', 'UIApplication.protectedDataDidBecomeAvailableNotification', 'UIApplication.didEnterBackgroundNotification']
  ];
  for (const [name, a, b] of cases) { const f = app + name + '.swift', s = read(f); assert(s.includes(a), a); assert.throws(() => validateProduction(f, s.replace(a, b))); }
  console.log('Encrypted-root recovery source contracts, ten authored-only Swift fixtures and 16 negative source mutations passed; no native or UI acceptance.');
}
module.exports = {retained, normalized, validateProduction};
if (require.main === module) validate();
