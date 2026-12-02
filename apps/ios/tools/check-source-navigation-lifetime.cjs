// Source contracts only; no Swift, system authorization, native UI or fixture execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const source = app + 'GalaxySSIHealthSourcesView.swift';
const base = 'db4c620b8cb39e15d07033c4d212d57e2bbb9d0a', approved = 'e11dafd3902870f84922aedb7366b0b376dc7bc2';
const clean = text => text.replace(/\r\n/g, '\n'), read = f => clean(fs.readFileSync(path.join(root, f), 'utf8')), memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return memo.get(key);
}
function retained(file, text) {
  if (file !== source || text === show(base, file)) return text;
  assert.equal(text, show(approved, file), 'Exact source-page navigation lifetime extension');
  return show(base, file);
}
const requirements = [
  '@State private var recovery: Route?', '@State private var route: Route?', '@State private var settingsAttempt: UUID?',
  'visible && phase == .active && scene == .active && owner == records.owner',
  'dataset == records.isolatedFile && UIApplication.shared.isProtectedDataAvailable',
  '.background(NavigationLink(isActive: Binding(get: { route != nil }',
  '.onDisappear { visible = false; clear() }',
  'else { if $0 == .background { clearNavigation() }; clear() }',
  '.onChange(of: records.owner) { _ in clearNavigation(); owner = nil; dataset = nil; clear(); reload() }',
  '.onChange(of: records.isolatedFile) { _ in clearNavigation(); owner = nil; dataset = nil; clear(); reload() }',
  '.galaxySSIRuntimePlaintextWillClear)) { _ in clearNavigation(); clear() }',
  'UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in clearNavigation(); clear() }',
  'UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in reload() }',
  'route = .init(records: records, target: target)',
  'recovery = .init(records: records, target: .recovery(scope))',
  'if route.records.owner == records.owner, route.records.isolatedFile == records.isolatedFile,',
  'NavigationView { destination(target) }', 'private func clearNavigation() { route = nil; recovery = nil }',
  'ready && !Task.isCancelled && token == id && owner == captured && dataset == file',
  'records.owner == captured && records.isolatedFile == file',
  'guard current(id, owner: captured, dataset: file) else { return }',
  'Task.detached(priority: .userInitiated)', 'onCancel: { worker.cancel() }',
  'guard ready, let url = URL(string: UIApplication.openSettingsURLString)',
  'settingsAttempt = attempt', 'guard ready, settingsAttempt == attempt, captured == owner, file == dataset,',
  'externalFailed = false; settingsAttempt = nil',
  'guard ready else { return }\n            manual()',
  'snapshot = .init(local: nil, coverage: nil, importHistory: nil)',
  'Image(systemName: "chevron.right")'
];
function contracts(text) { for (const token of requirements) assert(text.includes(token), token); }
function validate(text) { contracts(text); assert.equal(text, show(approved, source)); }
module.exports = {retained, contracts};
if (require.main === module) {
  const text = read(source);
  validate(text);
  assert.equal(retained(source, text), show(base, source));
  for (const token of requirements) assert.throws(() => validate(text.replaceAll(token, 'UNREVIEWED')), undefined, token);
  const list = text.slice(text.indexOf('    List {'), text.indexOf('    .navigationTitle('));
  assert(!list.includes('NavigationLink'), 'Private rows cannot own the navigation anchor');
  assert.equal((text.match(/\bNavigationLink\(/g) || []).length, 1, 'One persistent navigation anchor');
  assert.equal((list.match(/navigationRow\(/g) || []).length, 7, 'Preserve all seven source navigation entry types');
  assert.equal((text.match(/guard current\(id, owner: captured, dataset: file\)/g) || []).length, 3,
    'Same guard at task entry, successful read and failed read');
  const task = text.indexOf('    task = Task {'), first = text.indexOf('guard current(id, owner: captured, dataset: file)', task);
  assert(first > task && first < text.indexOf('let directory = try originals.dataFilesDirectory()', task), 'Fence before accessing file or key descriptors');
  const completion = text.indexOf('let value = try await withTaskCancellationHandler(', task);
  assert(text.indexOf('guard current(id, owner: captured, dataset: file)', completion) < text.indexOf('snapshot = value', completion));
  const destination = text.slice(text.indexOf('  @ViewBuilder private func destination('), text.indexOf('  private func clearNavigation('));
  assert(!/phase ==|scene ==|visible/.test(destination), 'Transient inactivity cannot remove an owned destination');
  for (const token of ['GalaxySSIHealthMotionView(records: route.records)', 'GalaxySSIHealthKitSyncView(records: route.records)',
    'GalaxySSIHealthKitImportView(records: route.records, focusedScope: scope)',
    'GalaxySSIHealthKitImportView(records: route.records, recoveryScope: scope)',
    'GalaxySSIHealthMetricDeletionView(records: route.records, filter: .appleHealth)',
    'GalaxySSIHealthBluetoothView(records: route.records)', 'case .files: files()']) assert(destination.includes(token), token);
  assert(!/CBCentralManager\(|requestAuthorization\(|URLSession|records.load\(/.test(text), 'Source page remains passive');
  for (const file of [app + 'GalaxySSIHealthSources.swift', 'apps/ios/GalaxySSITests/GalaxySSIHealthSourcesTests.swift'])
    assert.equal(read(file), show(base, file), 'Authenticated metadata reader and existing synthetic fixture source retained');
  const android = show('35883a74a95aafc0f27aca612961d085e1cfb3db', 'apps/android/app/src/main/java/com/galaxyssi/chat/HealthSourcesActivity.kt');
  for (const token of ['override fun onPause()', 'work?.cancel(true)', 'body.removeAllViews()',
    'request == generation', 'openLocal(Intent(', 'openExternal(Intent(']) assert(android.includes(token), token);
  console.log('Source navigation lifetime contracts and ' + requirements.length + ' negative mutations passed; no native execution.');
}
