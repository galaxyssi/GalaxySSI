import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthOCRBatchView: View {
  private typealias Batch = GalaxySSIHealthOCRBatch
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.timeZone) private var timeZone
  let records: GalaxySSIHealthRecords
  let originals: GalaxySSIHealthOriginalStore
  let jobID: UUID
  @State private var job: GalaxySSIHealthRecognitionJobs.Job?
  @State private var rows: [Batch.Row] = []
  @State private var offset = 0
  @State private var selected: Set<UUID> = []
  @State private var confirmation: Set<UUID> = []
  @State private var confirming = false
  @State private var consent = false
  @State private var failed = false
  @State private var readable = true
  @State private var loadedOwner: String?
  @State private var loadedDataset: URL?
  @State private var preview: Batch.Candidate?

  var body: some View {
    List {
      if scene == .active && readable, let job {
        let page = Batch.page(rows, offset: offset)
        Text(job.original.name).font(.headline)
        Text(String(format: t("selection", "%lld of 100 selected"), Int64(selected.count)))
        if page.rows.isEmpty { Text(t("empty", "No supported candidates on these recognized pages.")) }
        ForEach(page.rows) { row in
          let candidate = row.candidate
          Section {
            Text(candidate.prefill.metric.title(language: language)).font(.headline)
            Text(candidate.excerpt).textSelection(.enabled)
            Text(String(format: t("source_page", "Source page %lld"), Int64(candidate.source.captureSource?.order ?? (candidate.source.page + 1))))
              .font(.caption).foregroundColor(.secondary)
            Button { preview = candidate } label: { Label(t("source", "View original region"), systemImage: "viewfinder") }
            if row.saved {
              Label(t("saved", "Already saved"), systemImage: "checkmark.circle")
            } else {
              NavigationLink {
                GalaxySSIHealthReportItemEditor(records: records, source: candidate.source, excerpt: candidate.excerpt,
                  sourceContext: context(candidate, job: job), localPrefill: candidate.prefill, localJob: job)
              } label: { Label(t("edit", "Verify or edit fields"), systemImage: "pencil") }
              if row.selectable, let reviewed = row.reviewed {
                Toggle(t("select", "Select reviewed measurement"), isOn: Binding(
                  get: { selected.contains(reviewed.version) }, set: { enabled in
                    guard !enabled || selected.count < Batch.selectionLimit else { failed = true; return }
                    if enabled { selected.insert(reviewed.version) } else { selected.remove(reviewed.version) }
                    consent = false
                  }))
              } else { Text(t("verify", "Verify the unit, time and ownership before selecting.")).foregroundColor(.secondary) }
            }
          }
        }
        HStack {
          Button { move(-Batch.pageSize) } label: { Image(systemName: "chevron.left").frame(width: 44, height: 44) }
            .disabled(!page.previous).accessibilityLabel(t("previous", "Previous candidates"))
          Spacer()
          Text(String(format: t("page", "Page %lld of %lld"), Int64(page.offset / Batch.pageSize + 1),
            Int64(max(1, (page.total + Batch.pageSize - 1) / Batch.pageSize)))).font(.caption)
          Spacer()
          Button { move(Batch.pageSize) } label: { Image(systemName: "chevron.right").frame(width: 44, height: 44) }
            .disabled(!page.next).accessibilityLabel(t("next", "Next candidates"))
        }.buttonStyle(.borderless)
        Toggle(t("consent", "I checked the selected measurements against the original."), isOn: $consent)
        Button(t("save", "Save selected measurements")) {
          confirmation = selected; confirming = true
        }.disabled(selected.isEmpty || !consent)
      }
      if failed && scene == .active {
        Text(t("error", "Nothing was saved. Check changed drafts, duplicates or the 100-item limit.")).foregroundColor(.secondary)
        Button(t("retry", "Reload candidates"), action: resume)
      }
    }
    .navigationTitle(t("title", "Review OCR candidates"))
    .galaxySSIHealthTheme()
    .privacySensitive()
    .onAppear(perform: resume)
    .onDisappear { persistSelection(); suspend() }
    .onChange(of: scene) { if $0 == .active { resume() } else { persistSelection(); suspend() } }
    .onChange(of: records.owner) { _ in reset(); resume() }
    .onChange(of: records.isolatedFile) { _ in reset(); resume() }
    .onChange(of: jobID) { _ in reset(); resume() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in suspend() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in resume() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.reviewInputsChanged)) {
      if $0.object as? String == records.owner { load() }
    }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.trendInputsChanged)) {
      if $0.object as? String == records.owner { load() }
    }
    .confirmationDialog(t("confirm", "Save these reviewed measurements?"), isPresented: $confirming, titleVisibility: .visible) {
      Button(t("save", "Save selected measurements"), action: save)
    }
    .sheet(item: $preview) { candidate in
      if let job {
        GalaxySSIHealthOCRBatchSourceView(records: records, originals: originals, jobID: job.id,
          jobVersion: job.version, original: job.original, candidateID: candidate.id,
          sourcePage: candidate.source.page, bounds: candidate.bounds)
      }
    }
  }

  private func context(_ candidate: Batch.Candidate, job: GalaxySSIHealthRecognitionJobs.Job) -> GalaxySSIHealthOCRSourceContext {
    GalaxySSIHealthOCRSourceContext.inspect(job.reviewPages.first { $0.index == candidate.source.page }?.lines.map(\.text) ?? [], timeZone: timeZone)
  }
  private func move(_ amount: Int) { persistSelection(); offset += amount; load() }
  private func resume() { readable = true; load() }
  private func reset() { selected = []; offset = 0; loadedOwner = nil; loadedDataset = nil; suspend() }
  private func suspend() {
    readable = false; job = nil; rows = []; confirmation = []; confirming = false; consent = false; preview = nil
  }
  private func load() {
    guard readable, scene == .active, UIApplication.shared.isProtectedDataAvailable else { return }
    do {
      guard originals.owner == records.owner, originals.restoreRecordsFile == records.isolatedFile else { throw GalaxySSIHealthRecords.Failure.stale }
      let archive = try records.load()
      guard let current = archive.recognitionJobs?.first(where: { $0.id == jobID }), current.phase != .running,
            try originals.list().originals.contains(current.original) else { throw GalaxySSIHealthRecords.Failure.stale }
      let currentRows = Batch.rows(job: current, archive: archive)
      if loadedOwner != records.owner || loadedDataset != records.isolatedFile || job?.id != current.id {
        selected = Batch.restoredSelection(job: current, archive: archive, rows: currentRows)
      } else if job?.version != current.version { selected = [] }
      selected = Batch.validSelection(selected, rows: currentRows)
      loadedOwner = records.owner; loadedDataset = records.isolatedFile
      job = current; rows = currentRows; offset = Batch.page(rows, offset: offset).offset
      confirmation = []; confirming = false; consent = false; failed = false
    } catch { suspend(); job = nil; failed = true }
  }
  private func persistSelection() {
    guard let job, loadedOwner == records.owner, loadedDataset == records.isolatedFile, job.id == jobID else { return }
    do { try records.saveOCRBatchSelection(job: job, versions: selected) }
    catch { failed = true }
  }
  private func save() {
    guard readable, scene == .active, UIApplication.shared.isProtectedDataAvailable, consent,
          loadedOwner == records.owner, loadedDataset == records.isolatedFile,
          let job, job.id == jobID, !confirmation.isEmpty, confirmation == selected else { return }
    do {
      try records.confirmOCRBatch(job: job, versions: confirmation, originals: originals)
      selected = []; load()
    } catch { load(); failed = true }
  }
  private func t(_ key: String, _ fallback: String) -> String { Batch.text(key, fallback, language) }
}
