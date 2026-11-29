// Source contracts only; no Swift, Files picker, file-provider, receipt or UI execution.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '0e122620ff03ea09c1aa8dd72abffbdf94087d86';
const approved = 'eb916bbf935dc335d22ae78af4972da049f6de35';
const view = app + 'GalaxySSIHealthOriginalsView.swift';
const model = app + 'GalaxySSIHealthSingleOriginalSave.swift';
const store = app + 'GalaxySSIHealthOriginalStore.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj';
const fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthRecordsTests.swift';
const clean = s => s.replace(/\r\n/g, '\n'), memo = new Map();
const read = f => clean(fs.readFileSync(path.join(root, f), 'utf8'));
function show(ref, f) {
  const key = ref + ':' + f;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key],
    {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000})));
  return memo.get(key);
}
function once(s, from, to = '') { assert.equal(s.split(from).length, 2, from); return s.replace(from, to); }
function between(s, first, last) {
  assert.equal(s.split(first).length, 2, first);
  const a = s.indexOf(first), b = s.indexOf(last, a + first.length); assert(b > a, last);
  return s.slice(a, b);
}
const fixtureStart = '  func testSingleOriginalSaveRequestRequiresExactTokenSourceAndStorageScope() {';
const fixtureEnd = '  @MainActor\n  func testOriginalRemovalRequiresFreshLinkedRevisionsAndRetainsMetadataAndCopies() throws {';
const nativePrefix = '    .fileExporter(isPresented: Binding(get: { exporting && singleAttempt == nil },';
const oldPrefix = '    .fileExporter(isPresented: $exporting, document: exportDocument, contentType: exportType,';
const callbackEnd = '      guard let attempt = exportAttempt else { return }\n';
const lifecycleStart = '    .background {\n      if let request = singleAttempt, let document = exportDocument {';
const lifecycleEnd = '    .onChange(of: exporting)';
const methodStart = '  private var singleSaveScope:', methodEnd = '  private func export(_ selected:';
const presenterStart = 'private struct SingleOriginalSavePresenter:', presenterEnd = 'private struct OriginalExportDocument:';
const preparationStart = '          if singlePreparation != nil {', preparationEnd = '          if verifying {';
const exportStart = '  private func exportSingle(', saveButtonStart = '  private func singleSaveButton(';
const reviewStart = '  private func reviewSingle(';
const originalType = '            (item.kind == .pdf ? type.conforms(to: .pdf) : type.conforms(to: .image))';
const structuredType = '            (item.kind == .structured ? GalaxySSIHealthStructuredOriginal.extensions.contains(item.fileExtension) :\n' +
  '              (item.kind == .pdf ? type.conforms(to: .pdf) : type.conforms(to: .image)))';
const proofStart = '  struct SingleSaveProof:', historyStart = '  func singleSaveHistory()';
const receiptStart = '  func finishSingleSave(_ original: Original', receiptEnd = '  private var singleSaveBinding';
const payloadStart = '  private func verifiedPayload(', payloadEnd = '  func previewRemoval(';
function reviewedBlock(source, first, last) {
  const block = between(source, first, last);
  assert.equal(block, between(show(approved, view), first, last), 'Exact single-save owned block: ' + first);
  return block;
}
function retainedStore(source) {
  if (!source.includes(proofStart)) return source;
  for (const [first, last] of [[proofStart, historyStart], [receiptStart, receiptEnd]]) {
    const current = between(source, first, last);
    assert.equal(current, between(show(approved, store), first, last), 'Exact authenticated reader/proof/receipt block');
    source = once(source, current, first === proofStart ? '' : between(show(base, store), first, last));
  }
  return source;
}
function retained(file, source) {
  if (file === view && source.includes('GalaxySSIHealthSingleOriginalSave.Request?')) {
    const states = '  @State private var singleAttempt: GalaxySSIHealthSingleOriginalSave.Request?\n' +
      '  @State private var singlePreparation: GalaxySSIHealthSingleOriginalSave.Request?\n' +
      '  @State private var singleProof: GalaxySSIHealthOriginalStore.SingleSaveProof?\n' +
      '  @State private var singleVerification: GalaxySSIHealthSingleOriginalSave.Verification?\n' +
      '  @State private var singleSaveVisible = false\n';
    source = once(source, states, '  @State private var singleAttempt: GalaxySSIHealthOriginalStore.Original?\n');
    source = once(source, '        if !exporting && singleAttempt == nil { exportDocument = nil }',
      '        if !exporting { exportDocument = nil }');
    source = once(source, '    .onChange(of: exporting) { if !$0 && singleAttempt == nil { exportDocument = nil } }',
      '    .onChange(of: exporting) { if !$0 { exportDocument = nil } }');
    source = once(source, '        Text(item.name + "\\n" + (UTType(filenameExtension: item.fileExtension)?.preferredMIMEType ?? "application/octet-stream") +\n' +
      '          "\\n" + ByteCountFormatter.string(fromByteCount: Int64(item.bytes), countStyle: .file))',
      '        Text(item.name + "\\n" + ByteCountFormatter.string(fromByteCount: Int64(item.bytes), countStyle: .file))');
    source = once(source, reviewedBlock(source, nativePrefix, callbackEnd), between(show(base, view), oldPrefix, callbackEnd));
    source = once(source, reviewedBlock(source, lifecycleStart, lifecycleEnd));
    source = once(source, reviewedBlock(source, preparationStart, preparationEnd));
    source = once(source, reviewedBlock(source, saveButtonStart, reviewStart), between(show(base, view), saveButtonStart, reviewStart));
    source = once(source, '    guard scene == .active, !exporting, !verifying, singleAttempt == nil else { return }',
      '    guard scene == .active, !exporting, !verifying else { return }');
    const exporting = between(source, exportStart, methodStart), structured = exporting.includes(structuredType);
    assert.equal(structured ? once(exporting, structuredType, originalType) : exporting,
      between(show(approved, view), exportStart, methodStart), 'Exact asynchronous single-save preparation entry');
    let oldExport = between(show(base, view), exportStart, '  private func verifySingle(');
    if (structured) oldExport = once(oldExport, originalType, structuredType);
    source = once(source, exporting, oldExport);
    source = once(source, reviewedBlock(source, methodStart, methodEnd),
      between(show(base, view), '  private func verifySingle(', methodEnd));
    for (const [current, old] of [
      ['    guard scene == .active, !verifying, singleAttempt == nil, let listing else { return }',
        '    guard scene == .active, !verifying, let listing else { return }'],
      ['    guard scene == .active, !verifying, singleAttempt == nil, zipReview?.id == review.id else { return }',
        '    guard scene == .active, !verifying, zipReview?.id == review.id else { return }'],
      ['    guard scene == .active, !verifying, singleAttempt == nil else { return }',
        '    guard scene == .active, !verifying else { return }']
    ]) source = once(source, current, old);
    const zipStart = '            Button { reviewZIP(saveToFiles: false) } label: {';
    const zipEnd = '          }\n          if verifying {';
    const zip = between(source, zipStart, zipEnd);
    assert.equal(zip, between(show(approved, view).replace(between(show(approved, view), preparationStart, preparationEnd), ''), zipStart, zipEnd));
    assert.equal(zip.split('.disabled(verifying || singleAttempt != nil)').length - 1, 2);
    source = once(source, zip, zip.replaceAll('.disabled(verifying || singleAttempt != nil)', '.disabled(verifying)'));
    source = once(source, '  private func export(_ selected: [GalaxySSIHealthOriginalStore.Original]) {\n' +
      '    guard scene == .active, !exporting, !verifying, singleAttempt == nil, singleVerification == nil else { return }',
      '  private func export(_ selected: [GalaxySSIHealthOriginalStore.Original]) {\n    guard scene == .active, !verifying else { return }');
    return once(source, reviewedBlock(source, presenterStart, presenterEnd));
  }
  if (file === fixture && source.includes(fixtureStart)) {
    const block = between(source, fixtureStart, fixtureEnd);
    assert.equal(block, between(show(approved, file), fixtureStart, fixtureEnd), 'Exact six authored single-save fixture methods');
    return once(source, block);
  }
  if (file === store && source.includes(proofStart)) {
    source = retainedStore(source);
    const payload = between(source, payloadStart, payloadEnd), old = between(show(base, store), payloadStart, payloadEnd);
    if (payload !== old) {
      assert.equal(payload, between(show(approved, store), payloadStart, payloadEnd), 'Exact shared authenticated payload reader');
      source = once(source, payload, old);
    }
  }
  if (file === project && source.includes('GalaxySSIHealthSingleOriginalSave.swift')) {
    const entries = show(approved, file).split('\n').filter(line => line.includes('GalaxySSIHealthSingleOriginalSave.swift'));
    assert.equal(entries.length, 4);
    for (const entry of entries) source = once(source, entry + '\n');
  }
  return source;
}
function validate(source, policy, tests, storage = read(store)) {
  retained(view, source); retained(fixture, tests); retained(store, storage);
  assert(storage.includes(proofStart), 'Required authenticated single-save reader');
  assert.equal(policy, show(approved, model), 'Exact token/scope/source policy and checked verifier/receipt gate');
  for (const token of ['let token = UUID()', 'current == self && self.scope == scope',
    'matches(current, scope: scope) && active && unlocked', 'input.destination.isFileURL',
    'bytes: input.request.original.bytes, sha256: input.request.original.sha256',
    'if cancellation.isCancelled { throw CancellationError() }',
    'request.scope == Scope(owner: store.owner, dataset: store.restoreRecordsFile, directory: store.fixtureDirectory)',
    'store.finishSingleSave(request.original, destinationVerified: verified)',
    'proof.original == request.original', 'store.finishSingleSave(proof, destinationVerified: verified)']) assert(policy.includes(token), token);
  assert.equal(policy.split('try checkpoint()').length - 1, 2);
  const methods = between(source, methodStart, methodEnd);
  for (const token of ['request.matches(singleAttempt, scope: singleSaveScope)', 'singleVerification == nil',
    'singleVerification = .init(request: request, destination: url)', '.userCancelled',
    'guard ownsSingleVerification(input), !Task.isCancelled else { return }',
    'withTaskCancellationHandler', 'cancellation.cancel(); worker.cancel()', 'try Task.checkCancellation()',
    'guard ownsSingleVerification(input) else { return }',
    'singleVerified = matched && recorded', 'singleVerification == input && input.request.mayPublish(',
    'active: singleSaveVisible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable)',
    'store.singleSaveReader(request.original)', 'Task.detached(priority: .utility) { try reader.read(cancellation: cancellation) }',
    'guard ownsSinglePreparation(request), prepared.proof.original == request.original else { return }',
    'try store.validateOriginalSelection([request.original])', 'singleProof = prepared.proof',
    'OriginalExportDocument(data: prepared.data)', 'verified: matched, proof: singleProof',
    'singlePreparation == nil && singleProof?.original == input.request.original',
    'singlePreparation = nil\n    singleProof = nil']) assert(methods.includes(token), token);
  const prepare = between(methods, '  private func prepareSingle(', '  private var activeSingleVerification:');
  assert(prepare.indexOf('try await worker.value') < prepare.indexOf('guard ownsSinglePreparation(request), prepared.proof.original'));
  assert(prepare.indexOf('try store.validateOriginalSelection(') < prepare.indexOf('exportDocument ='));
  assert(!between(source, exportStart, methodStart).includes('store.read('));
  for (const token of ['fileprivate let owner: String', 'fileprivate let file: URL',
    'try GalaxySSIHealthOriginalStore.readHeader(handle, id: proof.original.id, key: key, owner: proof.owner) == proof.original',
    'GalaxySSIHealthOriginalStore.verifiedPayload(handle, original: proof.original, key: key, owner: proof.owner)',
    'proof.owner == owner, proof.dataset == restoreRecordsFile, proof.directory == fixtureDirectory',
    '!index.removals.pending.contains(proof.original.id)', 'destinationVerified && available']) assert(storage.includes(token), token);
  assert.equal(between(storage, '  struct SingleSaveReader:', '  func singleSaveReader(').split('try checkpoint()').length - 1, 3);
  assert(methods.indexOf('guard ownsSingleVerification(input) else { return }') < methods.indexOf('let recorded = try GalaxySSIHealthSingleOriginalSave.finish('));
  assert(!methods.includes('    Task {'));
  const presenter = between(source, presenterStart, presenterEnd);
  assert(presenter.includes('defaultFilename: request.original.name) { completed(request, $0) }'));
  const lifecycle = between(source, lifecycleStart, lifecycleEnd);
  for (const token of ['.id(request.token)', '.task(id: activeSingleVerification)', '.task(id: activeSinglePreparation)', 'request.matches(singleAttempt, scope: singleSaveScope)',
    '.onDisappear', 'store.owner', 'store.restoreRecordsFile', 'store.fixtureDirectory', '.background',
    '.galaxySSIRuntimePlaintextWillClear', 'UIApplication.protectedDataWillBecomeUnavailableNotification']) assert(lifecycle.includes(token), token);
  for (const token of ['testSingleOriginalSaveRequestRequiresExactTokenSourceAndStorageScope',
    'testSingleOriginalSaveVerificationRejectsChangedBytesRemoteURLsAndCancellation',
    'testSingleOriginalSaveFinishRejectsChangedScopeAndReimportedSource',
    'testSingleOriginalSaveReaderProducesAuthenticatedBytesAndScopedProof',
    'testSingleOriginalSaveReaderRejectsCancellationAndCiphertextTampering',
    'testSingleOriginalSaveProofCannotVerifyAReimportedSourceOrChangedDataset',
    'XCTAssertTrue(try store.singleSaveHistory().isEmpty)',
    'XCTAssertEqual(try store.singleSaveHistory().map(\\.verified), [false, true])']) assert(tests.includes(token), token);
}
module.exports = {retained, retainedStore, validate};
if (require.main === module) {
  const source = read(view), policy = read(model), tests = read(fixture), storage = read(store);
  validate(source, policy, tests, storage);
  const mutations = [
    ['model', 'let token = UUID()', 'let token = UUID(uuidString: "00000000-0000-0000-0000-000000000000")!'],
    ['model', 'current == self && self.scope == scope', 'self.scope == scope'],
    ['model', '&& active && unlocked', '&& active'],
    ['model', 'input.destination.isFileURL,', ''],
    ['model', 'if cancellation.isCancelled { throw CancellationError() }', ''],
    ['model', 'request.scope == Scope(owner: store.owner, dataset: store.restoreRecordsFile, directory: store.fixtureDirectory)', 'true'],
    ['model', 'proof.original == request.original', 'true'],
    ['model', 'store.finishSingleSave(proof, destinationVerified: verified)', 'store.finishSingleSave(request.original, destinationVerified: verified)'],
    ['view', 'guard ownsSingleVerification(input) else { return }', '// stale result accepted'],
    ['view', 'singleVerification == input && input.request.mayPublish(', 'input.request.mayPublish('],
    ['view', 'active: singleSaveVisible && scene == .active', 'active: true'],
    ['view', '.id(request.token)', '.id("shared")'],
    ['view', 'cancellation.cancel(); worker.cancel()', ''],
    ['view', 'singleVerified = matched && recorded', 'singleVerified = matched'],
    ['view', 'if !exporting && singleAttempt == nil { exportDocument = nil }', 'if !exporting { exportDocument = nil }'],
    ['view', 'if !$0 && singleAttempt == nil { exportDocument = nil }', 'if !$0 { exportDocument = nil }'],
    ['view', '?.preferredMIMEType ?? "application/octet-stream"', '?.identifier ?? "application/octet-stream"'],
    ['view', 'singleVerification == nil else { return }', 'true else { return }'],
    ['view', 'defaultFilename: request.original.name) { completed(request, $0) }', 'defaultFilename: "Original") { completed(request, $0) }'],
    ['view', 'guard ownsSinglePreparation(request), prepared.proof.original == request.original else { return }', 'guard true else { return }'],
    ['view', 'try store.validateOriginalSelection([request.original])', '// stale source accepted'],
    ['view', 'singlePreparation = nil\n    singleProof = nil', 'singleProof = nil'],
    ['view', 'singlePreparation == nil && singleProof?.original == input.request.original &&', 'true &&'],
    ['view', 'guard scene == .active, !verifying, singleAttempt == nil, let listing', 'guard scene == .active, !verifying, let listing'],
    ['store', 'proof.owner == owner, proof.dataset == restoreRecordsFile, proof.directory == fixtureDirectory', 'true'],
    ['store', '!index.removals.pending.contains(proof.original.id)', 'true'],
    ['store', 'destinationVerified && available', 'destinationVerified'],
    ['store', 'try checkpoint()\n      return PreparedSingleSave', 'return PreparedSingleSave'],
    ['store', 'try GalaxySSIHealthOriginalStore.readHeader(handle, id: proof.original.id, key: key, owner: proof.owner) == proof.original', 'true']
  ];
  for (const [file, from, to] of mutations) {
    const input = file === 'model' ? policy : file === 'store' ? storage : source; assert(input.includes(from), from);
    assert.throws(() => validate(file === 'view' ? source.replace(from, to) : source,
      file === 'model' ? policy.replace(from, to) : policy, tests, file === 'store' ? storage.replace(from, to) : storage), assert.AssertionError, from);
  }
  const authored = between(tests, fixtureStart, fixtureEnd);
  assert(authored.includes('XCTAssertTrue(try store.singleSaveHistory().isEmpty)'));
  assert.throws(() => validate(source, policy, tests.replace(authored,
    authored.replace('XCTAssertTrue(try store.singleSaveHistory().isEmpty)', ''))), assert.AssertionError);
  const registration = read(project);
  assert.equal(registration.split('GalaxySSIHealthSingleOriginalSave.swift in Sources').length - 1, 2);
  retained(project, registration);
  console.log(`Single-original save source contracts passed; ${mutations.length + 1} negative mutations rejected. Six Swift methods authored, uncompiled/unexecuted.`);
}
