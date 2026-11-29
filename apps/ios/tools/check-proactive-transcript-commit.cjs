// Source contracts only. No Swift, SQLite fault injection, native delivery or UI execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), cp = require('node:child_process'), path = require('node:path'), crypto = require('node:crypto');
const root = path.resolve(__dirname, '../../..'), base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const app = 'apps/ios/GalaxySSI/', file = app + 'GalaxySSIStoreGlobalAgentInbox.swift';
const fixture = 'apps/ios/GalaxySSITests/GlobalProactiveDeliveryTests.swift';
const guard = 'apps/ios/tools/check-dashboard-refresh-scope.cjs';
const norm = s => s.replace(/\r\n/g, '\n');
const read = f => require('./check-proactive-state-commit.cjs').retained(f, norm(fs.readFileSync(path.join(root, f), 'utf8')));
const old = f => norm(cp.execFileSync('git', ['show', base + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16000000}));
function once(s, a, b) { assert.equal(s.split(a).length, 2, a); return s.replace(a, b); }
function section(s, a, b) { const start = s.indexOf(a), end = s.indexOf(b, start + a.length); assert(start >= 0 && end > start, a); return s.slice(start, end); }
function validateSource(s) {
  assert.equal(crypto.createHash('sha256').update(s).digest('hex'), '31be46fac41226558becedd0033631379430278aadde4f8426bc1d5858618e1a', 'Only the reviewed delivery delta; not a runtime assertion');
  const helper = section(s, '  func persistGlobalProactiveTranscript(', '  private func releaseGlobalProactiveDelivery(');
  assert(helper.indexOf('try chatHistoryDatabase.persistTransportIncoming(proposed)') < helper.indexOf('messagesByContact["hermes", default: []].append(saved)'));
  for (const t of ['guard canReadAgentTranscript', 'GlobalProactiveConversationRouter.isEligible(conversation)',
    'existing.count <= 1', '$0.turnId == turnId && $0.remoteMessageId == remoteMessageId && $0.content == content',
    'saved.richOutputJson.isEmpty', '} catch {\n      return false']) assert(helper.includes(t), t);
  const release = section(s, '  private func releaseGlobalProactiveDelivery(', '  @discardableResult\n  private func claimGlobalProactiveMessage(');
  for (const t of ['updated[index].status == .delivering', 'updated[index].deliveryConversationId == conversationId',
    'updated[index].deliveryGroupId == deliveryGroupId', 'updated[index].status = .pending',
    'updated[index].deliveryLeaseExpiresAtMillis = 0', '"Transcript persistence failed"']) assert(release.includes(t), t);
  assert(!release.includes('deliveryBudgetCounted ='));
}
function retained(f, s) {
  s = require('./check-proactive-state-commit.cjs').retained(f, s);
  if (f !== file || !s.includes('  func persistGlobalProactiveTranscript(')) return s;
  validateSource(s);
  const before = old(file);
  const ranges = [
    ['      let dedupeKey = "global-agent:\\(message.id)"', '      guard completeGlobalProactiveMessage('],
    ['    let digestHistory = globalProactiveInterventionHistory()', '    if !digestMessages.isEmpty {', '    let digestMessages = GlobalProactiveDeliveryPolicy.digestBatch('],
    ['    if let claimedConversation = messages.first?.deliveryConversationId', '    } else if settings.autoCreateConversationsEnabled {', '    if let existing {'],
    ['    let dedupeKey = "global-agent-digest:\\(groupId)"', '    return completeGlobalProactiveMessages(']
  ];
  for (const [a, b, prior] of ranges) s = once(s, section(s, a, b), section(before, prior || a, b));
  s = once(s, section(s, '  func persistGlobalProactiveTranscript(', '  @discardableResult\n  private func claimGlobalProactiveMessage('), '');
  s = once(s, '          message.deliveryConversationId == conversationId,\n          message.deliveryGroupId == deliveryGroupId else { return false }', '          message.deliveryConversationId == conversationId else { return false }');
  s = once(s, '            return message.status == .delivering && message.deliveryConversationId == conversationId &&\n              message.deliveryGroupId == deliveryGroupId', '            return message.status == .delivering && message.deliveryConversationId == conversationId');
  assert.equal(s, before, 'All other inbox routing/budget/feedback/notice/read code retained');
  return s;
}
function validate() {
  const s = read(file); assert.equal(retained(file, s), old(file));
  const tests = read(fixture), start = tests.indexOf('\n@MainActor\nfinal class GlobalProactiveTranscriptCommitTests:');
  assert(start > 0); assert.equal(tests.slice(0, start).replace('import SQLite3\n', ''), old(fixture));
  assert.equal((tests.slice(start).match(/  func test/g) || []).length, 8);
  for (const t of ['CREATE TRIGGER fail_proactive_commit', 'DROP TRIGGER fail_proactive_commit',
    'testFailedDigestRetriesItsOriginalMembershipBeforeNewArrivals', 'testPersistedTranscriptBeforeCompletionIsRecoveredWithoutDuplicate',
    'testExactReplayAndIdentityCollisionsNeverRewriteTheCommittedRow', 'testExistingTranscriptDoesNotBypassACommitFailure',
    'testPrivatePausedAndArchivedTargetsCannotReceiveNewTranscripts', 'testInvalidRetryDestinationDoesNotStarveANewIndependentDigest',
    'store.agentSessionMessages(newerTarget.id).isEmpty']) assert(tests.includes(t), t);
  const hook = "require('./check-proactive-transcript-commit.cjs').retained(f, clean(fs.readFileSync(path.join(root, f), 'utf8')))";
  assert.equal(once(read(guard), hook, "clean(fs.readFileSync(path.join(root, f), 'utf8'))"), old(guard));
  for (const name of ['GlobalProactiveDelivery', 'GlobalProactiveDeliveryPolicy', 'GlobalAgentEvidenceLifecycle']) assert.equal(read(app + name + '.swift'), old(app + name + '.swift'), name);
  for (const [name, first, last] of [
    ['GalaxySSIChatHistoryDatabase', '  func persistTransportIncoming(', '  func page('],
    ['GalaxySSIStoreSessions', '  func agentSession(id ', '  func agentSessionDestination('],
    ['GalaxySSIStoreSessions', '  func agentSessionMessages(', '  var researchCheckpointStore:'],
    ['GalaxySSIStore', '  private func synchronizeMessageCache(', '  private static func makeProfile(']
  ]) assert.equal(section(read(app + name + '.swift'), first, last), section(old(app + name + '.swift'), first, last), name + ' delivery kernel retained');
  const android = old('apps/android/app/src/main/java/com/galaxyssi/chat/GlobalSuperAgentRuntime.kt');
  for (const t of ['val persisted = runCatching {', 'if (!persisted) {', '"Transcript persistence failed"', 'releaseProactiveDelivery']) assert(android.includes(t), t);
  const variants = [
    ['guard persistGlobalProactiveTranscript(globalProactiveTranscriptText(message),', 'guard true || persistGlobalProactiveTranscript(globalProactiveTranscriptText(message),'],
    ['guard persistGlobalProactiveTranscript(\n', 'guard true || persistGlobalProactiveTranscript(\n'],
    ['let saved = try chatHistoryDatabase.persistTransportIncoming(proposed)', 'let saved = proposed'],
    ['guard canReadAgentTranscript, ', 'guard '], ['existing.count <= 1', 'existing.count <= 100'],
    ['$0.content == content', 'true'], ['$0.remoteMessageId == remoteMessageId && $0.content', 'true && $0.content'],
    ['updated[index].deliveryGroupId == deliveryGroupId else', 'true else'],
    ['updated[index].status = .pending', 'updated[index].status = .delivered'],
    ['messages: eligible.filter { $0.deliveryGroupId.isBlank }', 'messages: eligible'],
    ['messages.allSatisfy({ $0.deliveryConversationId == claimedConversation })', 'true'],
    ['group.count <= GlobalProactiveDigestDelivery.maximumItems', 'true'],
    ['GlobalProactiveConversationRouter.isEligible(destination)', 'true']
  ];
  for (const [a, b] of variants) assert.throws(() => validateSource(once(s, a, b)));
  console.log('Proactive transcript commit source contracts, retained inbox kernels and 13 negative mutations passed; eight Swift fixture methods authored only, no native acceptance.');
}
module.exports = {retained, validate};
if (require.main === module) validate();
