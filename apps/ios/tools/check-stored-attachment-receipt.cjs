// Source-only ordering/identity checks; this does not compile or execute Swift.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..');
const read = file => fs.readFileSync(path.join(root, 'apps/ios', file), 'utf8').replace(/\r\n/g, '\n');
function section(source, start, end) {
  const a = source.indexOf(start);
  assert(a >= 0, start);
  const b = source.indexOf(end, a + start.length);
  assert(b > a, end);
  return source.slice(a, b);
}
function check(transfer, services) {
  const matcher = section(transfer, '  func matchesStoredReceipt(', '  func descriptor()');
  for (const token of [
    'AgentFileRetryPolicy.generation(payload) == fileRetryGeneration',
    'payload.string("status") == "stored"',
    'payload.string("transfer_id").lowercased() == transferId',
    'payload.string("sha256").lowercased() == sha256',
    'payload.string("client_route_id") == scope.clientRouteId',
    'payload.string("conversation_id") == scope.conversationId',
    'payload.string("task_id") == scope.taskId',
    'payload.string("turn_id") == scope.turnId',
    'payload.string("contact_id") == scope.contactId',
    'if let receiptAttachmentId = payload["attachment_id"],\n       (receiptAttachmentId as? String) != attachmentId { return false }',
    'payload.string("attachment_request_id") != request { return false }',
    'payload.string("source_message_id") == $0'
  ]) assert(matcher.includes(token), token);
  const phone = section(services, '  private func handlePhoneInputAttachmentReceipt(', '  private func publishPhoneContactPayload(');
  for (const token of [
    'let routes = contact.opaquePhoneRoutes',
    'let transfer = attachmentTransferStore.find(transferId)',
    'transfer.scope.desktopId == contact.galaxySSIId',
    'transfer.scope.clientRouteId == routes.clientRouteId',
    'payload.string("client_route_id") == routes.clientRouteId else { return }'
  ]) assert(phone.includes(token), token);
  const stored = section(phone, '    if payload.string("status") == "stored" {', '    guard payload.string("status") == "missing",');
  assert(stored.startsWith('    if payload.string("status") == "stored" {\n      guard attachmentTransferStore.acknowledgeStored(\n        payload: payload,\n        deliveryStore: deliveryStore\n      ) != nil else { return }\n'));
  assert(stored.indexOf(') != nil else { return }') < stored.indexOf('applyPeerAttachmentTransferProgress('));
  assert(stored.indexOf('applyPeerAttachmentTransferProgress(') < stored.indexOf('scheduleOutboxFlush(after: 0)'));
  assert.equal(stored.split('acknowledgeStored(').length - 1, 1);
  assert.equal(stored.split('applyPeerAttachmentTransferProgress(').length - 1, 1);
  for (const token of ['transfer.scope.clientMessageId', 'transfer.ordinal', 'transfer.originalName',
    'transfer.mimeType', 'transfer.originalSizeBytes', 'GalaxySSIPeerAttachmentTransferProgress.complete']) {
    assert(stored.includes(token), token);
  }
  const ack = section(transfer, '  func acknowledgeStored(', '  func prune()');
  assert(ack.includes('guard transfer.matchesStoredReceipt(payload) else {\n      return nil\n    }'));
  assert(ack.indexOf('guard transfer.matchesStoredReceipt(payload)') < ack.indexOf('releaseAttachmentDependencyResult('));
  assert(ack.includes('guard release.matchedMessages > 0 else { return nil }'));
}
function retainedServices(source) {
  const file = 'apps/ios/GalaxySSI/GalaxySSIServices.swift';
  const show = ref => cp.execFileSync('git', ['show', ref + ':' + file],
    {cwd: root, encoding: 'utf8', maxBuffer: 16_000_000}).replace(/\r\n/g, '\n');
  const start = '  private func handlePhoneInputAttachmentReceipt(', end = '  private func publishPhoneContactPayload(';
  const original = section(show('c6bad3465c673dfb2dcecb23b095185c129c7447'), start, end);
  const current = section(source, start, end);
  if (current === original) return source;
  assert.equal(current, section(show('06f08784586836a311e84da3e6aedfad018f4616'), start, end),
    'Only the exact reviewed stored-receipt ordering normalizes');
  return source.replace(current, original);
}
module.exports = {retainedServices, check};
if (require.main === module) {
const transfer = read('GalaxySSI/AgentOutboundAttachmentTransfer.swift');
const services = read('GalaxySSI/GalaxySSIServices.swift');
check(transfer, services);
let rejected = 0;
function mutation(file, before, after) {
  const original = file === 'transfer' ? transfer : services;
  const offset = file === 'services' ? original.indexOf('  private func handlePhoneInputAttachmentReceipt(') : 0;
  const tail = original.slice(offset);
  assert(tail.includes(before), 'Mutation target missing');
  const changed = original.slice(0, offset) + tail.replace(before, after);
  assert.throws(() => check(file === 'transfer' ? changed : transfer, file === 'services' ? changed : services));
  rejected++;
}
mutation('transfer', '(receiptAttachmentId as? String) != attachmentId', '(receiptAttachmentId as? String) == attachmentId');
mutation('transfer', 'if let receiptAttachmentId = payload["attachment_id"],\n       (receiptAttachmentId as? String) != attachmentId { return false }\n', '');
mutation('transfer', 'AgentFileRetryPolicy.generation(payload) == fileRetryGeneration', 'true');
mutation('transfer', 'payload.string("sha256").lowercased() == sha256', 'true');
mutation('transfer', 'guard transfer.matchesStoredReceipt(payload) else {\n      return nil\n    }', '// unchecked receipt');
mutation('services', '      var completion = payload', '      applyPeerAttachmentTransferProgress(payload, contact: contact)\n      var completion = payload');
const ackBlock = '      guard attachmentTransferStore.acknowledgeStored(\n        payload: payload,\n        deliveryStore: deliveryStore\n      ) != nil else { return }\n';
const phoneStart = services.indexOf('  private func handlePhoneInputAttachmentReceipt(');
const phonePrefix = services.slice(0, phoneStart), phoneTail = services.slice(phoneStart);
assert(phoneTail.includes(ackBlock));
assert.throws(() => check(transfer, phonePrefix + phoneTail.replace(ackBlock, '').replace(
  '      scheduleOutboxFlush(after: 0)', ackBlock + '      scheduleOutboxFlush(after: 0)')));
rejected++;
mutation('services', 'transfer.scope.desktopId == contact.galaxySSIId', 'true');
const fixture = read('GalaxySSITests/GalaxySSIAttachmentTests.swift');
for (const token of ['identifiedReceipt["attachment_id"] = prepared.attachmentId',
  'let invalidIDs: [Any] = ["wrong", "", NSNull(), 42, true, ["id": prepared.attachmentId]]',
  'XCTAssertFalse(prepared.matchesStoredReceipt(invalid))',
  'XCTAssertNil(store.acknowledgeStored(payload: invalid, deliveryStore: delivery))']) assert(fixture.includes(token), token);
console.log(`Stored attachment receipt source contracts passed; ${rejected} negative mutations rejected. No native execution.`);
retainedServices(services);
assert.throws(() => retainedServices(phonePrefix + phoneTail.replace(
  '      var completion = payload', '      applyPeerAttachmentTransferProgress(payload, contact: contact)\n      var completion = payload')));
}
