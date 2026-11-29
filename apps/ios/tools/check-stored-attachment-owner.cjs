// Exact source/ordering contracts, not executed Swift, actor, network or storage tests.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const cp = require('node:child_process');
const path = require('node:path');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const approved = '33d21ca1ed4959e6adbfb2a63b9738b486371540';
const clean = s => s.replace(/\r\n/g, '\n');
const read = file => clean(fs.readFileSync(path.join(root, file), 'utf8'));
const memo = new Map();
function show(ref, file) {
  const key = ref + ':' + file;
  if (!memo.has(key)) memo.set(key, clean(cp.execFileSync('git', ['show', key],
    {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000})));
  return memo.get(key);
}
function section(s, first, last) {
  assert.equal(s.split(first).length, 2, first);
  const a = s.indexOf(first), b = s.indexOf(last, a + first.length);
  assert(b > a, last);
  return s.slice(a, b);
}
const blocks = {
  AgentBlobTransfer: [
    ['  func generation(', '  func holdRecoverable('],
    ['  func acceptStored(', '  func wake()']
  ],
  GalaxySSIAttachmentReceiptHandling: [
    ['    if payload.string("status") == "stored" {', '    if payload.string("status") == "failed" {'],
    ['  private func storedAttachmentReceiptIsCurrent(', '  private func resendMissingAttachmentChunks(', true]
  ],
  MqttBusinessTransportRuntime: [
    ['    var attempt = preparedTransfer', '    guard !stopped else { throw CancellationError() }'],
    ['    guard owner.maySend else { try complete(); return }', '    let indices = try AgentAttachmentTransferProtocol.expandMissingRanges(']
  ]
};
function retained(file, source) {
  const name = Object.keys(blocks).find(name => file === app + name + '.swift');
  if (!name) return source;
  for (const [first, last, inserted] of blocks[name]) {
    const before = inserted ? '' : section(show(base, file), first, last);
    if (inserted && !source.includes(first)) continue;
    const current = section(source, first, last);
    if (current === before) continue;
    assert.equal(current, section(show(approved, file), first, last), 'Exact reviewed ' + name + ' receipt fragment only');
    source = source.replace(current, before);
  }
  return source;
}
function validate(sources) {
  for (const name of Object.keys(blocks)) retained(app + name + '.swift', sources[name]);
  const actor = sources.AgentBlobTransfer;
  const accept = section(actor, '  func acceptStored(', '  func wake()');
  for (const token of ['guard link.paired,', 'jobs[index].retryReserved != true',
    'attachment.fileRetryGeneration == (jobs[index].fileRetryGeneration ?? 0)',
    'AgentFileRetryPolicy.generation(payload) == (jobs[index].fileRetryGeneration ?? 0)',
    'AgentBlobProtocol.receiptMatches(attachment: attachment, receipt: payload)',
    'jobs = try loadJobs()\n    guard let current = jobs.firstIndex(of: job) else { return false }\n    _ = jobs.remove(at: current)']) {
    assert(accept.includes(token), token);
  }
  assert(accept.indexOf('try await AgentBlobHTTPClient(') < accept.lastIndexOf('jobs = try loadJobs()'));
  assert(accept.lastIndexOf('jobs = try loadJobs()') < accept.indexOf('try saveJobs(jobs)'));
  const coordinator = sources.GalaxySSIAttachmentReceiptHandling;
  const stored = section(coordinator, '    if payload.string("status") == "stored" {', '    if payload.string("status") == "failed" {');
  assert(stored.includes('generation = try await blobOutgoingCoordinator.storedReceiptGeneration(transfer.transferId)'));
  assert(stored.includes('catch { return }'));
  assert(stored.indexOf('attempt.fileRetryGeneration = generation ?? 0') < stored.indexOf('storedAttachmentReceiptIsCurrent('));
  assert.equal(stored.split('guard storedAttachmentReceiptIsCurrent(').length - 1, 2);
  assert(stored.indexOf('storedAttachmentReceiptIsCurrent(') < stored.indexOf('await blobOutgoingCoordinator.acceptStored('));
  assert(stored.lastIndexOf('storedAttachmentReceiptIsCurrent(') > stored.indexOf('await blobOutgoingCoordinator.acceptStored('));
  assert(stored.lastIndexOf('storedAttachmentReceiptIsCurrent(') < stored.indexOf('completeStoredAttachment('));
  const owner = section(coordinator, '  private func storedAttachmentReceiptIsCurrent(', '  private func resendMissingAttachmentChunks(');
  for (const token of ['store.profile.identityFingerprint == owner, link.paired', '$0.routes == link.routes',
    'attachmentTransferStore.find(transfer.transferId) == transfer', 'transfer.matchesStoredReceipt(payload)',
    'payload.string("attachment_id") == transfer.attachmentId', 'receipt.generation == transfer.fileRetryGeneration',
    'receipt.peer == GalaxySSITransportReceiptJournal.binding(peerId: link.desktopId, routes: link.routes)',
    'receipt.wire != .closed']) assert(owner.includes(token), token);
  const modern = sources.MqttBusinessTransportRuntime;
  assert(modern.includes('guard let outgoingBlobs, let currentGeneration = try await outgoingBlobs.storedReceiptGeneration(transferID)'));
  assert(modern.includes('if incomingGeneration < currentGeneration { try complete(); return }'));
  const commit = section(modern, '    guard owner.maySend else { try complete(); return }', '    let indices = try AgentAttachmentTransferProtocol.expandMissingRanges(');
  assert(commit.indexOf('$0.peer == GalaxySSITransportReceiptJournal.binding(') < commit.indexOf('return $0.fold('));
  assert(commit.indexOf('return $0.fold(') < commit.indexOf('try journal.consumeStoredAttachment('));
}
module.exports = {retained, validate};
if (require.main === module) {
  const sources = Object.fromEntries(Object.keys(blocks).map(name => [name, read(app + name + '.swift')]));
  validate(sources);
  const mutations = [
    ['AgentBlobTransfer', 'jobs = try loadJobs()\n    guard let current = jobs.firstIndex(of: job)', 'guard let current = jobs.firstIndex(of: job)'],
    ['AgentBlobTransfer', 'jobs.firstIndex(of: job) else { return false }', 'jobs.firstIndex(where: { $0.transferId == job.transferId }) else { return false }'],
    ['AgentBlobTransfer', 'jobs[index].retryReserved != true,', 'true,'],
    ['AgentBlobTransfer', 'attachment.fileRetryGeneration == (jobs[index].fileRetryGeneration ?? 0),', 'true,'],
    ['AgentBlobTransfer', 'guard link.paired,', 'guard true,'],
    ['GalaxySSIAttachmentReceiptHandling', 'catch { return }', 'catch { generation = nil }'],
    ['GalaxySSIAttachmentReceiptHandling', 'attempt.fileRetryGeneration = generation ?? 0', 'attempt.fileRetryGeneration = 0'],
    ['GalaxySSIAttachmentReceiptHandling', 'store.profile.identityFingerprint == owner', 'true'],
    ['GalaxySSIAttachmentReceiptHandling', '$0.routes == link.routes', '$0.routes.clientRouteId == link.routes.clientRouteId'],
    ['GalaxySSIAttachmentReceiptHandling', 'attachmentTransferStore.find(transfer.transferId) == transfer', 'true'],
    ['GalaxySSIAttachmentReceiptHandling', 'receipt.generation == transfer.fileRetryGeneration', 'true'],
    ['GalaxySSIAttachmentReceiptHandling', 'receipt.peer == GalaxySSITransportReceiptJournal.binding(peerId: link.desktopId, routes: link.routes)', 'true'],
    ['GalaxySSIAttachmentReceiptHandling', 'payload.string("attachment_id") == transfer.attachmentId', 'true'],
    ['MqttBusinessTransportRuntime', 'try await outgoingBlobs.storedReceiptGeneration(transferID)', 'await outgoingBlobs.generation(transferID)'],
    ['MqttBusinessTransportRuntime', '$0.peer == GalaxySSITransportReceiptJournal.binding(peerId: transfer.scope.desktopId, routes: target.routes)', 'true']
  ];
  for (const [file, before, after] of mutations) {
    const target = blocks[file].map(([first, last]) => section(sources[file], first, last)).find(block => block.includes(before));
    assert(target, before);
    assert.throws(() => validate({...sources, [file]: sources[file].replace(target, target.replace(before, after))}),
      assert.AssertionError, 'Reject ' + before);
  }
  const gate = '        guard storedAttachmentReceiptIsCurrent(payload, transfer: attempt, link: link, owner: owner) else { return }\n';
  const original = sources.GalaxySSIAttachmentReceiptHandling;
  assert.equal(original.split(gate).length - 1, 2);
  const lastGate = original.lastIndexOf(gate);
  assert.throws(() => validate({...sources, GalaxySSIAttachmentReceiptHandling: original.slice(0, lastGate) + original.slice(lastGate + gate.length)}));
  const fixture = read('apps/ios/GalaxySSITests/GalaxySSIAttachmentTests.swift');
  for (const token of ['func testRetriedStoredReceiptUsesExplicitCurrentGeneration()', 'for generation in 1...3',
    'for stale in 0..<generation', 'XCTAssertNil(store.acknowledgeStored(payload: receipt, deliveryStore: delivery))',
    'XCTAssertNotNil(store.acknowledgeStored(payload: receipt, deliveryStore: delivery, generation: 3))']) assert(fixture.includes(token), token);
  console.log(`Stored receipt owner/generation source contracts passed; ${mutations.length + 1} negative mutations rejected. Swift fixtures uncompiled/unexecuted.`);
}
