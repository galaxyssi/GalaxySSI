// Source contracts only; no Swift, native encryption, file-provider or fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c316dc992', approved = '0feca3cc507b13c8b7a21b70089a6c18e9b78e16';
const stream = app + 'GalaxySSIHealthAndroidBackupStream.swift', codec = app + 'GalaxySSIHealthAndroidBackup.swift';
const input = app + 'GalaxySSIHealthBackupInput.swift', view = app + 'GalaxySSIHealthBackupView.swift';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthAndroidBackupTests.swift';
const clean = s => s.replace(/\r\n/g, '\n'), read = f => fileSave(f, clean(fs.readFileSync(path.join(root, f), 'utf8'))), memo = new Map();
function fileSave(file, source) {
  const tool = path.join(__dirname, 'check-backup-file-save.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, source) : source;
}
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
function retained(file, source) {
  source = fileSave(file, source);
  if (file !== view || !source.includes('verificationInput: GalaxySSIHealthBackupInput?')) return source;
  assert.equal(source, show(approved, file), 'Exact Android verification UI extension; prior generation/save/restore retained');
  return show(base, file);
}
const requirements = new Map([
  [stream, [
    'guard header.count == 40, header.first == 40', 'salt: Data(header[1..<33])',
    'info: associatedData, outputByteCount: 32', 'guard (0...262_144).contains(maximum)',
    'try check()', 'guard segment <= UInt64(UInt32.max)', 'segment == 0 ? 65_536 - 40 : 65_536',
    'maximum: maximum + 1 - ciphertext.count', 'lookahead = Data(ciphertext.suffix(1))',
    'UInt8(index & 255), last ? 1 : 0', 'let decoded = try AES.GCM.open(box, using: key)',
    'guard finalSegment, offset == plaintext.count, lookahead.isEmpty',
    'plaintext.resetBytes(in: plaintext.startIndex..<plaintext.endIndex)'
  ]],
  [codec, [
    'static let magic = Data("GSSIHBAK".utf8)', 'guard (1...2).contains(version)',
    'guard passwordAllowed(password)', 'iterations: 600_000, keyByteCount: 32',
    'HMAC<SHA256>.isValidAuthenticationCode(Data(outer.suffix(32)), authenticating: header, using: proof)',
    'associatedData: header, check: check', 'guard (1...262_144).contains(size)',
    'guard (0...64).contains(depth)', 'if version >= 2', 'if count == 0 { break }',
    'try counter.finish()', 'guard try stream.integer() == 0x47484245', 'try stream.requireAuthenticatedEnd()',
    'hash.finalize().map({ String(format: "%02x", $0) }).joined() == original.sha256',
    'value.id > previousOriginal', 'value.id > previousRecord', 'bytes.addingReportingOverflow(value.bytes)',
    'guard evidence.valid, evidence.confirmed, byID[evidence.original] == evidence.sha256',
    'value.confirmed, value.resolvedKind == source, byID[value.original] == value.sha256',
    'secondaryCount == (manifest.secondary ?? 0)', '(12...256).contains(password.utf16.count)',
    'Integrity verification only. Android clinical value validation and restore are not implied.'
  ]],
  [input, [
    'if prefix == GalaxySSIHealthAndroidBackup.magic { return .android(source) }',
    'return .legacy(try GalaxySSIHealthBackupOperation.readInput(url))',
    'case .legacy: return password.count >= 8', 'case .android: return GalaxySSIHealthAndroidBackup.passwordAllowed(password)',
    'guard url.isFileURL', 'url.startAccessingSecurityScopedResource()', 'url.stopAccessingSecurityScopedResource()',
    'NSFileCoordinator().coordinate(readingItemAt: url', 'let input = try FileHandle(forReadingFrom: resolved)',
    'defer { try? input.close() }', 'try Task.checkCancellation()'
  ]],
  [view, [
    'verificationInput: GalaxySSIHealthBackupInput?', 'case androidVerified(GalaxySSIHealthAndroidBackup.Summary)',
    'try GalaxySSIHealthBackupInput.select(url)', 'if case .android = data, request.restoring',
    'androidRestoreUnsupported = true', 'guard !restoring else',
    'return .androidVerified(try source.verify(password: secret))',
    'if let result = androidOutcome, result.owner == records.owner, result.dataset == records.isolatedFile,',
    'let request = UUID(), owner = records.owner, dataset = records.isolatedFile',
    'guard visible, scene != .background, records.owner == owner, records.isolatedFile == dataset,',
    'UIApplication.shared.isProtectedDataAvailable else { reset(); return }',
    'androidOutcome = .init(summary: summary, owner: owner, dataset: dataset)',
    'androidOutcome = nil; androidRestoreUnsupported = false',
    'UIApplication.protectedDataWillBecomeUnavailableNotification',
    'if inputRequest != nil || savePreparing || verificationInput != nil',
    'verificationInput?.passwordAllowed(password) != true'
  ]]
]);
function validate(file, text) {
  for (const token of requirements.get(file) || []) assert(text.includes(token), token);
  assert.equal(text, show(approved, file), 'Exact reviewed Android backup source: ' + file);
}
module.exports = {retained, validate};
if (require.main === module) {
  let mutations = 0;
  for (const [file, tokens] of requirements) {
    const text = read(file); validate(file, text);
    for (const token of tokens) {
      assert.throws(() => validate(file, text.replaceAll(token, 'UNREVIEWED')), undefined, token); mutations++;
    }
  }
  const code = read(codec), ui = read(view);
  const primary = code.slice(code.indexOf('if let evidence = value.draft.evidence'), code.indexOf('previousRecord = value.id'));
  assert(!primary.includes('source:'), 'Primary evidence must not acquire the secondary-only source-kind restriction');
  assert(code.indexOf('try stream.requireAuthenticatedEnd()') < code.indexOf('return Summary('), 'Never publish a provisional manifest summary');
  assert(code.includes('private var byID: [String: String]') && code.includes('(0...100_000).contains(originals)'));
  for (const f of [stream, codec, input]) assert(!/Data\(contentsOf:|FileManager|URLSession|GalaxySSIHealthRecords|\.write\(|persist\(/.test(read(f)), 'No whole-file read, plaintext staging, network or record mutation: ' + f);
  assert.equal(retained(view, ui), show(base, view));
  for (const name of ['GalaxySSIHealthPortableBackup', 'GalaxySSIHealthBackupHistory', 'GalaxySSIHealthBackupOperation'])
    assert.equal(read(app + name + '.swift'), show(base, app + name + '.swift'), 'Legacy codec/storage/restore boundary unchanged');
  const test = read(fixture); validate(fixture, test);
  assert.equal((test.match(/^  func test/gm) || []).length, 12, 'Twelve authored methods, not executed');
  const project = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  for (const name of ['GalaxySSIHealthAndroidBackupStream', 'GalaxySSIHealthAndroidBackup', 'GalaxySSIHealthBackupInput', 'GalaxySSIHealthAndroidBackupTests']) {
    assert.equal(project.split(name + '.swift in Sources').length - 1, 2, name);
    assert.equal(project.split('path = ' + name + '.swift;').length - 1, 1, name);
  }
  const zh = app + 'zh-Hans.lproj/Localizable.strings';
  for (const key of ['android_verified', 'android_counts', 'android_bytes', 'android_missing', 'android_no_import', 'android_restore_unavailable']) {
    const marker = '"galaxyssi.health.backup.' + key + '" = ';
    const lines = text => text.split('\n').filter(line => line.startsWith(marker));
    assert.equal(lines(read(zh)).length, 1, key);
    assert.deepEqual(lines(read(zh)), lines(show(approved, zh)), key);
    assert(ui.includes('t("' + key + '",'), key);
  }
  const android = 'apps/android/app/src/main/java/com/galaxyssi/chat/';
  const reference = show(base, android + 'HealthBackupCodec.kt'), primitive = show(base, android + 'HealthPrivateExportFile.kt');
  for (const token of ['const val VERSION = 2', '"GSSIHBAK"', '600_000', '"GalaxySSI health backup proof v1"',
    '"GalaxySSI health backup stream v1"', 'stream.readInt() == END && stream.read() == -1']) assert(reference.includes(token), token);
  assert(primitive.includes('AesGcmHkdfStreaming(key, "HmacSha256", 32, 64 * 1024, 0)'));
  console.log('Android backup streaming source contracts and ' + mutations + ' negative source mutations passed; twelve native methods authored only, not executed.');
}
