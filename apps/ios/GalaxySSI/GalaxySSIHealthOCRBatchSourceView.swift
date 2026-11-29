import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthOCRBatchSourceView: View {
  @Environment(\.scenePhase) private var scene
  @Environment(\.dismiss) private var dismiss
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  let records: GalaxySSIHealthRecords
  let originals: GalaxySSIHealthOriginalStore
  let jobID: UUID
  let jobVersion: UUID
  let original: GalaxySSIHealthOriginalStore.Original
  let candidateID: String
  let sourcePage: Int
  let bounds: CGRect?
  @State private var image: CGImage?
  @State private var password = ""
  @State private var request = UUID()
  @State private var readable = true
  @State private var status = Status.loading
  private enum Status: Equatable { case loading, locked, incorrect, unavailable }
  private struct Rendered: @unchecked Sendable { let image: CGImage }

  var body: some View {
    ZStack {
      if scene == .active && readable, let image {
        GalaxySSIHealthPDFSourceViewport(image: image, highlight: bounds)
      } else {
        NavigationView {
          Group {
            if readable && (status == .locked || status == .incorrect) {
              GalaxySSIHealthPDFPasswordForm(failed: status == .incorrect) {
                guard readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
                password = $0; status = .loading; request = UUID()
              }
            } else if readable && status == .loading { ProgressView() }
            else { Text(t("source_unavailable", "The original region is unavailable.")) }
          }
          .toolbar { ToolbarItem(placement: .cancellationAction) { Button(t("close", "Close")) { dismiss() } } }
        }.navigationViewStyle(.stack)
      }
    }
    .privacySensitive()
    .task(id: request) { await load() }
    .onDisappear(perform: suspend)
    .onChange(of: scene) { if $0 == .active { resume() } else { suspend() } }
    .onChange(of: records.owner) { _ in suspend() }
    .onChange(of: records.isolatedFile) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in resume() }
  }

  private func suspend() { readable = false; request = UUID(); image = nil; password = ""; status = .unavailable }
  private func resume() { readable = true; status = .loading; request = UUID() }

  private func verify() throws {
    guard originals.owner == records.owner, originals.restoreRecordsFile == records.isolatedFile,
          let job = try records.load().recognitionJobs?.first(where: { $0.id == jobID && $0.version == jobVersion }),
          job.original == original, original.kind.isReport,
          GalaxySSIHealthOCRBatch.candidates(job: job).contains(where: {
            $0.id == candidateID && $0.source.page == sourcePage && $0.bounds == bounds
          }), try originals.list().originals.contains(original) else { throw GalaxySSIHealthRecords.Failure.stale }
  }

  private func load() async {
    guard readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    let token = request, owner = records.owner, dataset = records.isolatedFile
    do {
      try verify()
      let data = try originals.read(original), secret = password, page = sourcePage, kind = original.kind
      let worker = Task.detached(priority: .userInitiated) { () throws -> Rendered in
        try Task.checkCancellation()
        if kind == .pdf { return Rendered(image: try GalaxySSIHealthPDFText.previewPage(data, page: page, password: secret).image) }
        guard let image = GalaxySSIHealthPhotoDraft.thumbnail(data, maximum: 2_000) else { throw GalaxySSIHealthPDFText.Failure.unavailable }
        try Task.checkCancellation()
        return Rendered(image: image)
      }
      let rendered = try await withTaskCancellationHandler(operation: { try await worker.value }, onCancel: { worker.cancel() })
      guard readable, scene == .active, token == request, !Task.isCancelled,
            owner == records.owner, dataset == records.isolatedFile, UIApplication.shared.isProtectedDataAvailable else { return }
      try verify()
      image = rendered.image; password = ""
    } catch {
      guard readable, scene == .active, token == request, !Task.isCancelled else { return }
      image = nil; password = ""
      switch error {
      case GalaxySSIHealthPDFText.Failure.locked: status = .locked
      case GalaxySSIHealthPDFText.Failure.incorrectPassword: status = .incorrect
      default: status = .unavailable
      }
    }
  }
  private func t(_ key: String, _ fallback: String) -> String { GalaxySSIHealthOCRBatch.text(key, fallback, language) }
}
