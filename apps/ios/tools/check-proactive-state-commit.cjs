// Source contracts only: no Swift/native storage, Keychain faults or recovery executed.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process'), crypto = require('node:crypto');
const root = path.resolve(__dirname, '../../..'), before = 'd9bfa4c37177ad0db1e3e658e76c4ddc74acb625';
const app = 'apps/ios/GalaxySSI/', store = app + 'GalaxySSIStore.swift', inbox = app + 'GalaxySSIStoreGlobalAgentInbox.swift';
const fixture = 'apps/ios/GalaxySSITests/GlobalProactiveDeliveryTests.swift';
const norm = s => s.replace(/\r\n/g, '\n'), read = f => retainedRoot(f, norm(fs.readFileSync(path.join(root, f), 'utf8')));
function retainedRoot(f, s) {
  const module = path.join(__dirname, 'check-encrypted-root-recovery.cjs');
  return fs.existsSync(module) ? require(module).retained(f, s) : s;
}
const old = f => norm(cp.execFileSync('git', ['show', before + ':' + f], {cwd: root, encoding: 'utf8', maxBuffer: 16000000}));
const digest = s => crypto.createHash('sha256').update(s).digest('hex');
function once(s, a, b) { assert.equal(s.split(a).length, 2, a); return s.replace(a, b); }
function section(s, a, b) { const x = s.indexOf(a), y = s.indexOf(b, x + a.length); assert(x >= 0 && y > x, a); return s.slice(x, y); }
const first = '  @Published internal(set) var globalProactiveMessages:', last = '  @Published internal(set) var agentConversations:';
function validateStore(s) {
  const block = section(s, first, last);
  assert.equal(digest(block), 'fad205d6eb6df0d74b8f84f548e77d579acf11fba675e115a25b728371f22de5', 'Exact reviewed same-store state commit fragment');
  assert.equal((block.match(/save\(\)/g) || []).length, 3);
  for (const t of ['guard !committingGlobalProactiveState', 'globalProactiveMessages == expectedMessages',
    'globalAgentFeedback == expectedFeedback', 'defer { committingGlobalProactiveState = false }',
    'globalProactiveMessages = expectedMessages', 'globalAgentFeedback = expectedFeedback']) assert(block.includes(t), t);
}
function validateInbox(s) {
  assert.equal(digest(s), '2b9c4b9147613ccf96adcb90893c2c5f8b798f44ba9814db71c2b598e5674ae4', 'Only reviewed state-transition wiring');
  const feedback = s.slice(s.indexOf('  func recordGlobalInsightFeedback('));
  assert(feedback.indexOf('guard commitGlobalProactiveState(') < feedback.indexOf('AgentCognitiveEvalBridge.recordFeedback('));
  const append = section(s, '  func appendGlobalProactiveMessages(', '  @discardableResult\n  func deliverPendingGlobalProactiveMessages(');
  assert(append.indexOf('guard commitGlobalProactiveMessages(') < append.indexOf('GlobalProactiveDeliveryBus.signalReady()'));
}
function retained(f, s) {
  s = retainedRoot(f, s);
  if (f === store && s.includes('  private var committingGlobalProactiveState = false')) {
    validateStore(s); return once(s, section(s, first, last), section(old(store), first, last));
  }
  if (f === inbox && s.includes('  func markPublicAttentionNotified(_ id: String) -> Bool')) {
    validateInbox(s); const previous = old(inbox);
    for (const [a, b, prior] of [
      ['  @discardableResult\n  func markPublicAttentionNotified(', '  func globalProactiveInboxItems(', '  func markPublicAttentionNotified('],
      ['  func appendGlobalProactiveMessage(', '  @discardableResult\n  func appendGlobalProactiveMessages('],
      ['  func appendGlobalProactiveMessages(', '  @discardableResult\n  func deliverPendingGlobalProactiveMessages('],
      ['  private func releaseGlobalProactiveDelivery(', '  @discardableResult\n  private func claimGlobalProactiveMessage('],
      ['  @discardableResult\n  private func claimGlobalProactiveMessage(', '  private func resolveGlobalProactiveRoute(']
    ]) s = once(s, section(s, a, b), section(previous, prior || a, b));
    const tail = '  @discardableResult\n  func markGlobalProactiveInboxViewed(';
    s = once(s, s.slice(s.indexOf(tail)), previous.slice(previous.indexOf(tail)));
    assert.equal(s, previous, 'All transcript/route/recovery/source/notification logic retained outside state hooks');
    return s;
  }
  if (f === fixture && s.includes('\n@MainActor\nfinal class GlobalProactiveStateCommitTests:')) {
    const marker = '\n@MainActor\nfinal class GlobalProactiveStateCommitTests:';
    s = s.slice(0, s.indexOf(marker));
    return once(s, 'store.appendGlobalProactiveMessage(original)?.status', 'store.appendGlobalProactiveMessage(original).status');
  }
  return s;
}
function validate() {
  const source = read(inbox), state = read(store); validateStore(state); validateInbox(source);
  assert.equal(retained(inbox, source), old(inbox));
  assert.equal(retained(fixture, read(fixture)), old(fixture), 'All old fixture methods and expectations retained after optional API inverse');
  for (const [a, b] of [
    ['  func save() -> Bool {', '  private func loadPersistedState()'],
    ['  func commitOwnedAgentTaskState(', '  @Published internal(set) var proactiveTasks:'],
    ['  func commitConversationScheduleState(', first]
  ]) assert.equal(section(state, a, b), section(old(store), a, b), 'Existing persistence kernel retained: ' + a);
  for (const name of ['GalaxySSIEncryptedStateStore', 'GalaxySSIChatHistoryDatabase']) {
    if (name === 'GalaxySSIChatHistoryDatabase') {
      const a = '  func persistTransportIncoming(', b = '  func page(';
      assert.equal(section(read(app + name + '.swift'), a, b), section(old(app + name + '.swift'), a, b));
    } else assert.equal(read(app + name + '.swift'), old(app + name + '.swift'));
  }
  const previousGuard = 'apps/ios/tools/check-proactive-transcript-commit.cjs';
  assert.equal(once(once(read(previousGuard),
    "require('./check-proactive-state-commit.cjs').retained(f, norm(fs.readFileSync(path.join(root, f), 'utf8')))",
    "norm(fs.readFileSync(path.join(root, f), 'utf8'))"),
    "  s = require('./check-proactive-state-commit.cjs').retained(f, s);\n", ''), old(previousGuard));
  const workspace = 'apps/ios/tools/check-workspace-index-scope.cjs';
  const normalizedWorkspace = once(read(workspace), "  source = require('./check-proactive-state-commit.cjs').retained('apps/ios/GalaxySSI/GalaxySSIStore.swift', source);\n", '')
    .replace("  source = require('./check-encrypted-root-recovery.cjs').retained('apps/ios/GalaxySSI/GalaxySSIStore.swift', source);\n", '');
  assert.equal(normalizedWorkspace, old(workspace));
  const tests = read(fixture).split('final class GlobalProactiveStateCommitTests:')[1];
  assert.equal((tests.match(/  func test/g) || []).length, 7);
  for (const t of ['XCTAssertGreaterThan(secrets.stateReads, reads)', 'testStaleMessageOrFeedbackExpectationStopsBeforeStorage',
    'testAppendFailuresReturnNoReceiptAndDoNotWakeDelivery', 'testFailedSingleAndDigestClaimsNeverWriteTranscriptOrAdvanceAttempts',
    'testFailedViewedNotificationAndFeedbackUpdatesStayRetryable', 'testCompletionSaveFailureRetainsCommittedTranscriptForLeaseRecovery',
    'defaults.data(forKey: GalaxySSIEncryptedStateStore.stateKey), encrypted', 'let reopened = GalaxySSIStore']) assert(tests.includes(t), t);
  const stateVariants = [
    ['guard !committingGlobalProactiveState, ', 'guard '],
    ['globalProactiveMessages == expectedMessages', 'true'], ['globalAgentFeedback == expectedFeedback', 'true'],
    ['globalProactiveMessages = expectedMessages', 'globalProactiveMessages = messages'],
    ['globalAgentFeedback = expectedFeedback', 'globalAgentFeedback = feedback'],
    ['globalAgentFeedback == feedback, save()', 'globalAgentFeedback == feedback, true']
  ];
  for (const [a, b] of stateVariants) assert.throws(() => validateStore(once(state, a, b)));
  const inboxVariants = [
    ['guard commitGlobalProactiveMessages(expected: before, updated: next) else { return [] }', 'globalProactiveMessages = next'],
    ['return commitGlobalProactiveMessages(expected: before, updated: updated)', 'return true'],
    ['guard commitGlobalProactiveState(expectedMessages: beforeMessages', 'guard true || commitGlobalProactiveState(expectedMessages: beforeMessages'],
    ['return appendGlobalProactiveMessages([message]).first', 'return message'],
    ['if updated != before { _ = commitGlobalProactiveMessages(expected: before, updated: updated) }', 'globalProactiveMessages = updated'],
    ['expectedFeedback: beforeFeedback, feedback: Array(updatedFeedback.suffix(500))) else { return false }', 'expectedFeedback: beforeFeedback, feedback: Array(updatedFeedback.suffix(500))) else { return true }']
  ];
  for (const [a, b] of inboxVariants) {
    assert(source.includes(a)); assert.throws(() => validateInbox(source.replace(a, b)));
  }
  console.log('Proactive state-commit source contracts and 12 negative mutations passed; seven additional Swift fixture methods authored only, no native acceptance.');
}
module.exports = {retained, validateStore, validateInbox};
if (require.main === module) validate();
