// Source contracts only; no Swift, crypto, HealthKit, Bluetooth or UI execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const approved = '3d6597721d8bc52aae33eb6b44e5fc241931fafb', base = 'c2cba63d4';
const clean = s => s.replace(/\r\n/g, '\n'), cache = new Map();
const read = f => sourceNavigation(f, clean(fs.readFileSync(path.join(root, f), 'utf8')));
function sourceNavigation(file, text) {
  const tool = path.join(__dirname, 'check-source-navigation-lifetime.cjs');
  return fs.existsSync(tool) ? require(tool).retained(file, text) : text;
}
function show(ref, file) {
  const key = ref + ':' + file;
  if (!cache.has(key)) cache.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return cache.get(key);
}
const methods = new Map([
  [app + 'GalaxySSIHealthRecords.swift', '  func sourceAttentionReader() throws -> GalaxySSIHealthSources.AttentionReader {\n' +
    '    .init(file: try storageFile(context: sourceAttentionContext, fixtureExtension: "source-attention"),\n' +
    '      context: sourceAttentionContext, key: try? key(create: false, account: sourceAttentionAccount))\n  }\n\n'],
  [app + 'GalaxySSIHealthDataFiles.swift', '    func sources(now: Date) throws -> GalaxySSIHealthSources.Projection {\n' +
    '      try GalaxySSIHealthSources.project(readAuthenticated(), now: now)\n    }\n\n']
]);
function retained(file, source) {
  source = require('./check-reminder-page-ownership.cjs').retained(file, source);
  if (file === app + 'GalaxySSIHealthCenterView.swift') {
    if (source === show(base, file)) return source;
    assert.equal(source, show(approved, file), 'Exact source-only page extraction; other overview/editor lines retained');
    return show(base, file);
  }
  const method = methods.get(file);
  if (!method) return source;
  if (!source.includes(method.split('\n')[0])) return source;
  assert.equal(source.split(method).length, 2, 'Exact authenticated read adapter');
  return source.replace(method, '');
}
module.exports = {retained};
if (require.main === module) {
  const reference = show('35883a74a95aafc0f27aca612961d085e1cfb3db',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthSourcesRepository.kt');
  for (const token of ['latestManualMeasurement(now)', 'confirmedImportCount()', 'originalCount()',
    'FEATURE_BLUETOOTH_LE', 'HealthLocalSources(records.first, records.second, originals)'])
    assert(reference.includes(token), 'Android #3700 reference: ' + token);
  for (const name of ['GalaxySSIHealthSources', 'GalaxySSIHealthSourcesView']) {
    const file = app + name + '.swift';
    assert.equal(read(file), show(approved, file), 'Reviewed metadata projection and lifecycle wiring');
  }
  const model = read(app + 'GalaxySSIHealthSources.swift'), view = read(app + 'GalaxySSIHealthSourcesView.swift');
  for (const token of ['latest[reading.id] = reading', '!$0.deleted && $0.revision > 0',
    'reading.reportSource != nil || reading.tableSource != nil', 'reading.measuredAt <= now',
    'reading.bluetoothReceipt == nil', 'reading.tableSource == nil', 'reading.healthKitSource == nil',
    'reading.reportSource == nil', 'archive.derivesOverview == true', 'subtracting(removed)',
    'authenticating: context', 'try Task.checkCancellation()', 'if value.local.originals == nil',
    'coverage = nil', 'local: projection?.local']) assert(model.includes(token), token);
  for (const token of ['Task.detached(priority: .userInitiated)', 'onCancel: { worker.cancel() }',
    'records.owner == captured, records.isolatedFile == file', 'UIApplication.shared.isProtectedDataAvailable',
    'token == id', '.onDisappear { visible = false; clear() }', 'galaxySSIRuntimePlaintextWillClear',
    'protectedDataWillBecomeUnavailableNotification', '.onChange(of: records.isolatedFile)',
    'UIApplication.openSettingsURLString', 'NavigationLink(destination: files)', 'Int64(local.imports)',
    'snapshot = nil', 'manual: () -> Void']) assert(view.includes(token), token);
  assert(!/CBCentralManager\(|requestAuthorization\(|URLSession|records.load\(/.test(view), 'Passive page must not scan, request access, network or decrypt on main');
  for (const file of [...methods.keys(), app + 'GalaxySSIHealthCenterView.swift']) {
    assert.equal(retained(file, read(file)), show(base, file), 'Unrelated source preserved: ' + file);
    assert.throws(() => retained(file, read(file).replace(file.includes('CenterView') ? 'manual: { startManual() }' : methods.get(file).split('\n')[1], 'UNREVIEWED')));
  }
  let mutations = 0;
  for (const [file, tokens] of [
    [app + 'GalaxySSIHealthSources.swift', ['reading.measuredAt <= now', '!$0.deleted', 'reading.tableSource == nil',
      'reading.healthKitSource == nil', 'authenticating: context', 'subtracting(removed)', 'Task.checkCancellation()']],
    [app + 'GalaxySSIHealthSourcesView.swift', ['Task.detached', 'worker.cancel()', 'token == id',
      'records.owner == captured', 'records.isolatedFile == file', 'snapshot = nil', 'UIApplication.openSettingsURLString']]
  ]) for (const token of tokens) {
    const source = read(file); assert(source.includes(token));
    assert.throws(() => assert.equal(source.replace(token, 'UNREVIEWED'), show(approved, file))); mutations++;
  }
  const project = read('apps/ios/GalaxySSI.xcodeproj/project.pbxproj');
  const fixtures = read('apps/ios/GalaxySSITests/GalaxySSIHealthSourcesTests.swift');
  for (const name of ['testMissingArchiveIsEmptyButCorruptionIsNotEmpty',
    'testLatestManualUsesMeasurementTimeAndIgnoresFutureDeletedAndUnconfirmedRows',
    'testImportedReadingsCountOnceAndDoNotBecomeLatestManual', 'testOriginalEntriesAreUniqueAndExcludePendingRemoval',
    'testAttentionRequiresAuthenticatedOwnerContext']) assert(fixtures.includes('func ' + name + '('), name);
  for (const name of ['GalaxySSIHealthSources', 'GalaxySSIHealthSourcesView', 'GalaxySSIHealthSourcesTests'])
    assert.equal(project.split(name + '.swift in Sources').length - 1, 2, name + ' target registration');
  const chinese = read(app + 'zh-Hans.lproj/Localizable.strings');
  for (const key of ['sources_summary', 'sources_settings', 'sources_external_failed', 'sources_files',
    'sources_file_counts', 'sources_unreadable', 'sources_manual_empty', 'sources_checking'])
    assert.equal(chinese.split('"galaxyssi.health.' + key + '" =').length - 1, 1, key);
  console.log('Health source overview source contracts and ' + mutations + ' negative mutations passed; no native execution.');
}
