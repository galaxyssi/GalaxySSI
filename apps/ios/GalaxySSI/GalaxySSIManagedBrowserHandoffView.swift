import SwiftUI
import WebKit
import UIKit

@MainActor
struct GalaxySSIManagedBrowserHandoffView: View {
  @Environment(\.presentationMode) private var presentation
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  @EnvironmentObject private var coordinator: MessageCoordinator
  @StateObject private var browser = ManagedBrowserViewSession()
  @State private var failed = false
  private let request: AgentManagedBrowserPresentation?
  private let supervised: AgentSupervisedBrowserWait?

  init(request: AgentManagedBrowserPresentation) {
    self.request = request
    supervised = nil
  }

  init(supervised: AgentSupervisedBrowserWait) {
    request = nil
    self.supervised = supervised
  }

  private var address: String { request?.handoff.address ?? supervised?.address ?? "" }

  private static func canUseBrowser(_ access: AgentBrowserViewAccess, coordinator: MessageCoordinator) -> Bool {
    access.permits(owner: coordinator.store.profile.identityFingerprint,
      generation: coordinator.store.runtimePlaintextGeneration, transcriptReadable: coordinator.store.canReadAgentTranscript,
      protectedDataAvailable: UIApplication.shared.isProtectedDataAvailable,
      foreground: UIApplication.shared.applicationState == .active)
  }

  private func isCurrent(_ coordinator: MessageCoordinator) -> Bool {
    if let request { return coordinator.managedBrowserPresentationIsCurrent(request) }
    if let supervised { return coordinator.supervisedBrowserRequest(taskID: supervised.taskID) == supervised }
    return false
  }

  var body: some View {
    VStack(spacing: 0) {
      HStack(spacing: 12) {
        Button { closeBrowser() } label: {
          Image(systemName: "xmark").frame(width: 44, height: 44)
        }
        .accessibilityLabel(t("galaxyssi.common.close", "Close"))
        Spacer(minLength: 0)
        Text(browser.currentAddress?.host ?? t("galaxyssi.managed_browser.title", "Browser control"))
          .font(.headline).lineLimit(1)
        Spacer(minLength: 0)
        Button { returnControl() } label: {
          Label(t("galaxyssi.managed_browser.return", "Return control"), systemImage: "arrow.uturn.backward")
            .lineLimit(2)
        }
        .disabled(!browser.canReturn)
        .padding(.trailing, 12)
      }
      if failed || browser.processExitUncommitted {
        Text(t("galaxyssi.managed_browser.failed", "Browser control could not be returned."))
          .font(.footnote).foregroundColor(.secondary).padding(8)
      }
      if browser.processExitUncommitted {
        Button(t("galaxyssi.common.retry", "Retry")) { browser.commitObservedProcessExit() }
      }
      if !browser.closed { ManagedBrowserWebView(session: browser) }
    }
    .onAppear {
      let managed = request
      let plan = supervised
      let access = AgentBrowserViewAccess(owner: coordinator.store.profile.identityFingerprint,
        generation: coordinator.store.runtimePlaintextGeneration)
      browser.authorize = { [weak coordinator, weak browser] in
        guard let coordinator, let browser, !browser.closed, Self.canUseBrowser(access, coordinator: coordinator),
          let lease = browser.lease,
          AgentBrowserViewLease.isLive(lease, scope: lease.scope, processID: AgentOwnedOperationContext.processId) else { return false }
        if let managed { return coordinator.managedBrowserPresentationIsCurrent(managed) }
        if let plan { return coordinator.supervisedBrowserRequest(taskID: plan.taskID) == plan }
        return false
      }
      browser.persistCookies = { [weak coordinator] cookies in
        guard let coordinator else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }
        if let managed { try coordinator.saveManagedBrowserCookies(cookies, for: managed) }
      }
      browser.reportProcessExit = { [weak coordinator] in
        guard let coordinator else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }
        if let managed { try coordinator.recordManagedBrowserContentExit(managed) }
        if let plan { try coordinator.resolveSupervisedBrowser(plan, resolution: .interrupted(.webContentProcessExited)) }
      }
      Task { @MainActor in
        do {
          guard !browser.closed, Self.canUseBrowser(access, coordinator: coordinator), isCurrent(coordinator) else {
            throw AgentManagedBrowserContinuationStore.Failure.staleTicket
          }
          if let managed { browser.lease = try coordinator.beginManagedBrowserView(managed, id: browser.id) }
          if let plan { browser.lease = try coordinator.beginSupervisedBrowserView(plan, id: browser.id) }
          let cookies = try managed.map { try coordinator.managedBrowserCookies($0) } ?? []
          await browser.load(address, restoring: cookies)
        } catch { failed = true }
      }
    }
    .onReceive(NotificationCenter.default.publisher(for: AgentManagedBrowserContinuationStore.changed)) { _ in
      closeIfRetired()
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIAgentTeamExecutionHistoryDidUpdate)) { _ in
      closeIfRetired()
    }
    .onReceive(coordinator.store.$profile) { _ in
      closeIfRetired()
    }
    .onReceive(coordinator.store.$agentTaskRecords) { _ in
      if supervised != nil { Task { @MainActor in closeIfRetired() } }
    }
    .onReceive(coordinator.store.$agentSafetySettings) { _ in
      if supervised != nil { Task { @MainActor in closeIfRetired() } }
    }
    .interactiveDismissDisabled()
    .onChange(of: scene) { if $0 == .background { retirePrivateBrowser() } }
    .onChange(of: coordinator.store.profile.identityFingerprint) { _ in retirePrivateBrowser() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
      retirePrivateBrowser()
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      retirePrivateBrowser()
    }
    .onDisappear {
      if browser.authorize() { try? recordViewClosure() }
      browser.close()
    }
  }

  private func recordViewClosure() throws {
    guard browser.authorize() else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }
    if let request { try coordinator.recordManagedBrowserContentExit(request, cause: .browserViewClosed) }
    if let supervised { try coordinator.resolveSupervisedBrowser(supervised, resolution: .interrupted(.browserViewClosed)) }
  }

  private func retirePrivateBrowser() {
    // Keep the durable lease marker: recovery must record loss, never silently reload this page.
    browser.close()
    presentation.wrappedValue.dismiss()
  }

  private func closeBrowser() {
    do {
      if browser.authorize() { try recordViewClosure() }
      browser.close()
      presentation.wrappedValue.dismiss()
    } catch { failed = true }
  }

  private func closeIfRetired() {
    if !isCurrent(coordinator) { browser.close(); presentation.wrappedValue.dismiss() }
  }

  private func returnControl() {
    Task { @MainActor in
      do {
        let observation = try await browser.observation()
        if let request {
          try await browser.flushCookies()
          try coordinator.returnManagedBrowserControl(request, observation: observation)
        }
        if let supervised { try coordinator.resolveSupervisedBrowser(supervised, resolution: .returned(observation)) }
        presentation.wrappedValue.dismiss()
      } catch { failed = true }
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string(key, fallback: fallback, language: language)
  }
}

@MainActor
private struct ManagedBrowserWebView: UIViewRepresentable {
  let session: ManagedBrowserViewSession

  func makeUIView(context: Context) -> WKWebView { session.view }
  func updateUIView(_ uiView: WKWebView, context: Context) {}
}

@MainActor
private final class ManagedBrowserViewSession: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate,
  WKHTTPCookieStoreObserver {
  @Published private(set) var currentAddress: URL?
  @Published private(set) var canReturn = false
  @Published private(set) var processExitUncommitted = false
  var authorize: () -> Bool = { false }
  var persistCookies: ([HTTPCookie]) throws -> Void = { _ in }
  var reportProcessExit: () throws -> Void = {}
  let id = UUID()
  var lease: AgentBrowserViewLease?
  @Published private(set) var closed = false
  private var loaded = false
  private var cookieObserverInstalled = false
  private lazy var webView: WKWebView = {
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = .nonPersistent()
    configuration.processPool = WKProcessPool()
    configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
    let view = WKWebView(frame: .zero, configuration: configuration)
    view.navigationDelegate = self
    view.uiDelegate = self
    return view
  }()

  var view: WKWebView { webView }

  deinit {
    if let lease { AgentBrowserViewLease.release(lease) }
  }

  func load(_ address: String, restoring cookies: [HTTPCookie]) async {
    guard !loaded, authorize(), let url = AgentManagedBrowserHandoff.url(address) else { return }
    loaded = true
    let jar = webView.configuration.websiteDataStore.httpCookieStore
    for cookie in cookies {
      guard authorize() else { return }
      await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
        jar.setCookie(cookie) { continuation.resume() }
      }
    }
    guard authorize() else { return }
    jar.add(self)
    cookieObserverInstalled = true
    webView.load(URLRequest(url: url))
  }

  func close() {
    closed = true
    if let lease { AgentBrowserViewLease.release(lease); self.lease = nil }
    authorize = { false }
    reportProcessExit = {}
    persistCookies = { _ in }
    currentAddress = nil
    canReturn = false
    if cookieObserverInstalled {
      webView.configuration.websiteDataStore.httpCookieStore.remove(self)
      cookieObserverInstalled = false
    }
    if loaded { webView.stopLoading() }
  }

  func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
               decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
    guard authorize(), let url = action.request.url, action.targetFrame?.isMainFrame == true,
          AgentIOSWebRenderURLPolicy.allows(url.absoluteString) else { decisionHandler(.cancel); return }
    canReturn = false
    Task { @MainActor [weak self] in
      let allowed = await Task.detached(priority: .utility) {
        AgentIOSWebRenderURLPolicy.resolvesToPublicAddress(url.absoluteString)
      }.value
      decisionHandler(allowed && self?.authorize() == true ? .allow : .cancel)
    }
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    guard authorize(), let url = webView.url, AgentIOSWebRenderURLPolicy.allows(url.absoluteString) else { return }
    currentAddress = url
    canReturn = true
  }

  func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
               decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
    guard authorize(), let url = response.response.url, response.canShowMIMEType,
          AgentIOSWebRenderURLPolicy.allows(url.absoluteString) else { decisionHandler(.cancel); return }
    decisionHandler(.allow)
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
    canReturn = false
    commitObservedProcessExit()
  }

  func commitObservedProcessExit() {
    guard authorize() else { return }
    do {
      try reportProcessExit()
      processExitUncommitted = false
    } catch { processExitUncommitted = true }
  }

  func cookiesDidChange(in cookieStore: WKHTTPCookieStore) {
    Task { @MainActor [weak self] in try? await self?.flushCookies() }
  }

  func flushCookies() async throws {
    guard authorize(), cookieObserverInstalled else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }
    let jar = webView.configuration.websiteDataStore.httpCookieStore
    let cookies: [HTTPCookie] = await withCheckedContinuation { continuation in
      jar.getAllCookies { continuation.resume(returning: $0) }
    }
    guard authorize() else { throw AgentManagedBrowserContinuationStore.Failure.staleTicket }
    try persistCookies(cookies)
  }

  func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
               for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? { nil }

  func observation() async throws -> AgentManagedBrowserHandoff.Observation {
    guard canReturn, authorize(), let url = currentAddress, webView.url == url else {
      throw AgentManagedBrowserContinuationStore.Failure.notReady
    }
    let page = try await webView.evaluateJavaScript(
      "({ title: (document.title || '').slice(0, 256), text: (document.body?.innerText || '').slice(0, 4000) })")
    guard authorize(), canReturn, webView.url == url, let fields = page as? [String: String] else {
      throw AgentManagedBrowserContinuationStore.Failure.scopeChanged
    }
    return .init(address: url.absoluteString, title: fields["title"] ?? "", text: fields["text"] ?? "")
  }
}
