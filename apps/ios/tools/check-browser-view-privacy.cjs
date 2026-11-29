// Source contracts and negative source mutations only, not native/WebKit acceptance.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = 'c90cc36e866463ce4a2b4d2c17f403ae57b894a1';
const read = f => fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n');
const old = f => cp.execFileSync('git', ['show', base + ':' + f], {
  cwd: root, encoding: 'utf8', maxBuffer: 16_000_000
}).replace(/\r\n/g, '\n');
const viewFile = app + 'GalaxySSIManagedBrowserHandoffView.swift';
const leaseFile = app + 'AgentBrowserViewLease.swift';
const policy = `
struct AgentBrowserViewAccess: Equatable {
  let owner: String
  let generation: UInt64

  func permits(owner: String, generation: UInt64, transcriptReadable: Bool,
               protectedDataAvailable: Bool, foreground: Bool) -> Bool {
    !self.owner.isBlank && self.owner == owner && self.generation == generation &&
      transcriptReadable && protectedDataAvailable && foreground
  }
}
`;
const changes = [
  ['import WebKit\n', 'import WebKit\nimport UIKit\n'],
  ['  @Environment(\\.galaxySSIInterfaceLanguage) private var language\n',
    '  @Environment(\\.galaxySSIInterfaceLanguage) private var language\n  @Environment(\\.scenePhase) private var scene\n'],
  ['  private var address: String { request?.handoff.address ?? supervised?.address ?? "" }\n',
    `  private var address: String { request?.handoff.address ?? supervised?.address ?? "" }

  private static func canUseBrowser(_ access: AgentBrowserViewAccess, coordinator: MessageCoordinator) -> Bool {
    access.permits(owner: coordinator.store.profile.identityFingerprint,
      generation: coordinator.store.runtimePlaintextGeneration, transcriptReadable: coordinator.store.canReadAgentTranscript,
      protectedDataAvailable: UIApplication.shared.isProtectedDataAvailable,
      foreground: UIApplication.shared.applicationState == .active)
  }
`],
  ['      ManagedBrowserWebView(session: browser)', '      if !browser.closed { ManagedBrowserWebView(session: browser) }'],
  ['      let plan = supervised\n', `      let plan = supervised
      let access = AgentBrowserViewAccess(owner: coordinator.store.profile.identityFingerprint,
        generation: coordinator.store.runtimePlaintextGeneration)
`],
  ['        guard let coordinator, let browser, let lease = browser.lease,',
    '        guard let coordinator, let browser, !browser.closed, Self.canUseBrowser(access, coordinator: coordinator),\n          let lease = browser.lease,'],
  ['          guard !browser.closed, isCurrent(coordinator) else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }',
    `          guard !browser.closed, Self.canUseBrowser(access, coordinator: coordinator), isCurrent(coordinator) else {
            throw AgentManagedBrowserContinuationStore.Failure.staleTicket
          }`],
  ['    .interactiveDismissDisabled()\n', `    .interactiveDismissDisabled()
    .onChange(of: scene) { if $0 == .background { retirePrivateBrowser() } }
    .onChange(of: coordinator.store.profile.identityFingerprint) { _ in retirePrivateBrowser() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
      retirePrivateBrowser()
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      retirePrivateBrowser()
    }
`],
  ['  private func closeBrowser() {', `  private func retirePrivateBrowser() {
    // Keep the durable lease marker: recovery must record loss, never silently reload this page.
    browser.close()
    presentation.wrappedValue.dismiss()
  }

  private func closeBrowser() {`],
  ['  private(set) var closed = false', '  @Published private(set) var closed = false'],
  ['    reportProcessExit = {}\n', '    reportProcessExit = {}\n    persistCookies = { _ in }\n    currentAddress = nil\n']
];
function retainedView(source) {
  for (const [before, after] of [...changes].reverse()) {
    assert.equal(source.split(after).length, 2, 'Exact reviewed lifecycle hook required: ' + after);
    source = source.replace(after, before);
  }
  return source;
}
function validate(view, lease) {
  assert.equal(retainedView(view), old(viewFile), 'Only declared privacy lifecycle hooks change');
  assert(lease.endsWith(policy));
  assert.equal(lease.slice(0, -policy.length), old(leaseFile), 'Original durable lease kernel unchanged');
}
module.exports = {retainedView, validate};
if (require.main === module) {
  const view = read(viewFile), lease = read(leaseFile);
  validate(view, lease);
  let negatives = 0;
  for (const [before, after] of changes) {
    assert.throws(() => validate(view.replace(after, before), lease)); negatives++;
  }
  for (const before of ['!self.owner.isBlank && ', 'self.owner == owner && ', 'self.generation == generation &&',
    'transcriptReadable && ', 'protectedDataAvailable && ', '&& foreground']) {
    assert(lease.includes(before));
    assert.throws(() => validate(view, lease.replace(before, ''))); negatives++;
  }
  for (const [before, after] of [
    ['foreground: UIApplication.shared.applicationState == .active', 'foreground: true'],
    ['if !browser.closed { ManagedBrowserWebView(session: browser) }', 'ManagedBrowserWebView(session: browser)'],
    ['    browser.close()\n    presentation.wrappedValue.dismiss()\n  }\n\n  private func closeBrowser()',
      '    presentation.wrappedValue.dismiss()\n  }\n\n  private func closeBrowser()'],
    ['guard authorize(), canReturn, webView.url == url', 'guard canReturn, webView.url == url'],
    ['guard authorize() else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }',
      'guard true else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }']
  ]) {
    assert(view.includes(before), before);
    assert.throws(() => validate(view.replace(before, after), lease)); negatives++;
  }
  for (const name of ['AgentManagedBrowserContinuationStore', 'AgentManagedBrowserContinuationModels',
    'AgentSupervisedBrowserWait', 'AgentPlanNodeJournal', 'AgentActionEffectExecutor']) {
    assert.equal(read(app + name + '.swift'), old(app + name + '.swift'), name + ' unchanged');
  }
  const fixtureFile = 'apps/ios/GalaxySSITests/AgentBrowserViewLeaseTests.swift';
  const fixture = read(fixtureFile), first = '  func testPrivacyAccessRequiresOriginalOwnerEpochAndAllLiveGates()',
    last = '  func testUnopenedRequestIsNotInventedAsViewLossAndCloseNeverMeansSuccess()';
  const start = fixture.indexOf(first), end = fixture.indexOf(last, start);
  assert(start > 0 && end > start);
  assert.equal(fixture.slice(0, start) + fixture.slice(end), old(fixtureFile), 'All eight existing fixture bodies retained');
  assert.equal((fixture.match(/func test/g) || []).length, 10);
  for (const token of ['for readable in [false, true]', 'for unlocked in [false, true]',
    'for foreground in [false, true]', 'generation: 8', 'owner: "other-owner"', 'AgentBrowserViewAccess(owner: ""',
    'testPrivacyRetirementCannotReviveReleasedLeaseAfterUnlock', 'XCTAssertNil(event.observation)']) assert(fixture.includes(token), token);
  console.log('Browser privacy: exact view/lease deltas, unchanged dispatch/storage/observation kernels, ' + negatives +
    ' negative source mutations passed. Ten Swift fixture methods authored, NOT compiled or executed.');
}
