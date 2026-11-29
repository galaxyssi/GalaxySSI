import ImageIO
import PDFKit
import SwiftUI
import UIKit
import UniformTypeIdentifiers

@MainActor
struct GalaxySSIHealthOriginalRemovalHistoryView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  let store: GalaxySSIHealthOriginalStore
  @State private var history: [GalaxySSIHealthOriginalStore.RemovalAudit]?

  var body: some View {
    List {
      if scene == .active {
        if let history {
          if history.isEmpty { Text(t("no_removals", "No original removals.")).foregroundColor(.secondary) }
          ForEach(history) { entry in
            VStack(alignment: .leading, spacing: 4) {
              Text(t("removal_confirmed", "Local original removal confirmed"))
              Text(String(format: t("removal_audit_count", "Linked measurements retained: %lld"),
                          Int64(entry.linkedMeasurements))).foregroundColor(.secondary)
              Text(entry.at, format: .dateTime).foregroundColor(.secondary)
            }
          }
        } else {
          Button(t("removal_history_retry", "Reload removal history"), action: reload)
        }
      }
    }
    .navigationTitle(t("removal_history", "Original removal history"))
    .galaxySSIHealthTheme()
    .onAppear(perform: reload)
    .onChange(of: scene) { _ in reload() }
  }

  private func reload() {
    guard scene == .active else { history = nil; return }
    history = try? store.removalHistory()
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.originals." + key, fallback: fallback, language: language)
  }
}

@MainActor
struct GalaxySSIHealthOriginalsView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  @Environment(\.calendar) private var calendar
  @Environment(\.timeZone) private var timeZone
  @Environment(\.galaxySSIHealthFunctions) private var functions
  let store: GalaxySSIHealthOriginalStore
  var exact: GalaxySSIHealthDataFiles.Reference? = nil
  var pickOnAppear = false
  @State private var didAutoPick = false
  @State private var exactOriginal: GalaxySSIHealthOriginalStore.Original?
  @State private var exactOpened = false
  @State private var listing: GalaxySSIHealthOriginalStore.Listing?
  @State private var filter = "all"
  @State private var recentDays = 0
  @State private var query = ""
  @State private var searchGeneration = UUID()
  @State private var searchResult: SearchResult?
  @State private var failedSearch: SearchRequest?
  @State private var zipReview: ZIPReview?
  @State private var confirmedZIP: ZIPReview?
  @State private var shown = 30
  @State private var selection: Set<UUID> = []
  @State private var preview: Preview?
  @State private var importing = false
  @State private var importScope: GalaxySSIHealthOriginalImportSource.Scope?
  @State private var importRequest: GalaxySSIHealthOriginalImportSource.Request?
  @State private var importFinalizationPending = false
  @State private var confirming = false
  @State private var exporting = false
  @State private var exportDocument: OriginalExportDocument?
  @State private var exportType: UTType = .zip
  @State private var singleAttempt: GalaxySSIHealthSingleOriginalSave.Request?
  @State private var singlePreparation: GalaxySSIHealthSingleOriginalSave.Request?
  @State private var singleProof: GalaxySSIHealthOriginalStore.SingleSaveProof?
  @State private var singleVerification: GalaxySSIHealthSingleOriginalSave.Verification?
  @State private var singleSaveVisible = false
  @State private var pendingSingle: GalaxySSIHealthOriginalStore.Original?
  @State private var reviewAfterPreview = false
  @State private var singleVerified = false
  @State private var exportAttempt: GalaxySSIHealthOriginalExportSave.Request?
  @State private var verifying = false
  @State private var receiptFailed = false
  @State private var preparedForShare = false
  @State private var removal: GalaxySSIHealthOriginalStore.RemovalPreview?
  @State private var removalAfterPreview: GalaxySSIHealthOriginalStore.Original?
  @State private var evidenceAfterPreview: GalaxySSIHealthOriginalStore.Original?
  @State private var reportEvidenceOriginal: GalaxySSIHealthOriginalStore.Original?
  @State private var removalNotice: String?
  @State private var error = false

  private struct SearchRequest: Equatable, Sendable {
    let query: String
    let timeZone: TimeZone
    let generation: UUID
  }

  private struct SearchResult {
    let request: SearchRequest
    let ids: Set<UUID>
  }

  private struct ZIPReview: Identifiable {
    let id = UUID()
    let originals: [GalaxySSIHealthOriginalStore.Original]
    let saveToFiles: Bool
  }

  private var searchRequest: SearchRequest? {
    let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard exact == nil, scene == .active, listing != nil, !text.isEmpty else { return nil }
    return .init(query: text, timeZone: timeZone, generation: searchGeneration)
  }

  private struct Preview: Identifiable {
    let original: GalaxySSIHealthOriginalStore.Original
    var id: UUID { original.id }
    var name: String { original.name }
    var image: UIImage?
    var pdf: Data?
  }

  var body: some View {
    destinationActions(List {
      if let exact {
        if scene == .active {
          if let item = exactOriginal {
            Button { open(item) } label: {
              Label(item.name, systemImage: item.kind == .image ? "photo" : "doc.text")
            }
          }
          if error {
            Text(GalaxySSILocalization.string("galaxyssi.health.data_files.unavailable",
              fallback: "Original unavailable", language: language)).foregroundColor(.secondary)
            Button(t("retry", "Try again")) { exactOpened = false; loadExact(exact) }
          }
        }
      } else {
        libraryRows
      }
    }
    .navigationTitle(t("title", "Health Originals"))
    .galaxySSIHealthTheme()
    .toolbar {
      ToolbarItem(placement: .navigationBarTrailing) {
        Menu {
          NavigationLink {
            GalaxySSIHealthPDFTextView(store: store, reviewRecords: GalaxySSIHealthRecords(
              owner: store.owner, secrets: store.secrets, isolatedFile: store.restoreRecordsFile))
          } label: { Label(healthText("pdf_text.title", "Report PDF Text"), systemImage: "doc.text.magnifyingglass") }
          NavigationLink { GalaxySSIHealthReportCropView(store: store) } label: {
            Label(healthText("report_crop.title", "Report Crop Preview"), systemImage: "crop")
          }
          if let functions {
            NavigationLink(destination: functions) { Label(healthText("functions", "Health functions"), systemImage: "ellipsis") }
          }
        } label: {
          Image(systemName: "ellipsis").frame(minWidth: 44, minHeight: 44)
            .accessibilityLabel(healthText("more_menu", "More"))
        }.help(healthText("more_menu", "More"))
      }
    }
    .onAppear {
      reload()
      if scene == .active, pickOnAppear, !didAutoPick {
        didAutoPick = true
        presentImport()
      }
    }
    .onChange(of: filter) { _ in shown = 30 }
    .onChange(of: recentDays) { _ in shown = 30 }
    .onChange(of: query) { _ in shown = 30; searchResult = nil; failedSearch = nil }
    .task(id: searchRequest) { [request = searchRequest] in
      if let request { await runSearch(request) }
    }
    .task(id: importRequest) { [request = importRequest] in
      if let request { await readImport(request) }
    }
    .onDisappear(perform: cancelImport)
    .onChange(of: store.owner) { _ in cancelImport() }
    .onChange(of: store.restoreRecordsFile) { _ in cancelImport() }
    .onChange(of: store.fixtureDirectory) { _ in cancelImport() }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in cancelImport() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in cancelImport() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthRecords.recordsChanged)) { event in
      if event.object as? String == store.owner { searchGeneration = UUID() }
    }
    .onChange(of: scene) { phase in
      if phase == .background { query = "" }
      if phase == .active { reload() }
      else {
        cancelImport()
        searchResult = nil
        failedSearch = nil
        zipReview = nil
        confirmedZIP = nil
        exactOriginal = nil
        listing = nil
        preview = nil
        removal = nil
        removalAfterPreview = nil
        evidenceAfterPreview = nil
        reportEvidenceOriginal = nil
        removalNotice = nil
        pendingSingle = nil
        reviewAfterPreview = false
        confirming = false
        singleVerified = false
        if !exporting && singleAttempt == nil { exportDocument = nil }
      }
    }
    )
  }

  @ViewBuilder private var libraryRows: some View {
      if scene == .active && !exporting {
        Section {
          Button(action: presentImport) { Label(t("import", "Import original"), systemImage: "plus") }
            .disabled(importRequest != nil)
          if importRequest != nil {
            HStack {
              ProgressView(t("reading_import", "Preparing original"))
              Spacer()
              Button(action: cancelImport) { Image(systemName: "xmark").frame(width: 44, height: 44) }
                .buttonStyle(.borderless).accessibilityLabel(t("cancel_import", "Cancel import"))
                .help(t("cancel_import", "Cancel import"))
            }
          }
          if importFinalizationPending {
            Text(t("import_pending", "Original registered; local file setup is still pending."))
              .font(.footnote).foregroundColor(.secondary)
            Button { reload(); if !error { importFinalizationPending = false } } label: {
              Label(t("retry_import", "Retry local file setup"), systemImage: "arrow.clockwise")
            }
          }
          searchField
          let available = listing.map { dateFiltered($0.originals) } ?? []
          let photos = available.filter { $0.kind == .image }.count
          Picker(t("type", "File type"), selection: $filter) {
            tabTitle(t("tab_all", "All"), count: available.count).tag("all")
            tabTitle(t("tab_photos", "Photos"), count: photos).tag("image")
            tabTitle(t("tab_files", "Files"), count: available.count - photos).tag("file")
          }
          .pickerStyle(.segmented)
          Picker(t("date_filter", "Import date"), selection: $recentDays) {
            Text(t("any_date", "Any date")).tag(0)
            Text(t("last_week", "Last 7 days")).tag(7)
            Text(t("last_month", "Last 30 days")).tag(30)
          }
          if !selection.isEmpty {
            Text(String(format: t("selected_count", "%lld selected originals"), Int64(selection.count)))
              .font(.footnote).foregroundColor(.secondary)
            Button { reviewZIP(saveToFiles: false) } label: {
              Label(t("prepare_zip", "Prepare selected ZIP"), systemImage: "archivebox")
            }
            .disabled(verifying || singleAttempt != nil)
            Button { reviewZIP(saveToFiles: true) } label: {
              Label(t("export", "Export selected ZIP"), systemImage: "square.and.arrow.up")
            }
            .disabled(verifying || singleAttempt != nil)
          }
          if singlePreparation != nil {
            HStack {
              ProgressView(t("preparing_single", "Preparing original"))
              Spacer()
              Button(action: cancelSingleSave) { Image(systemName: "xmark").frame(width: 44, height: 44) }
                .buttonStyle(.borderless)
                .accessibilityLabel(t("cancel_single_preparation", "Cancel preparation"))
                .help(t("cancel_single_preparation", "Cancel preparation"))
            }
          }
          if verifying { ProgressView(t("verifying_destination", "Verifying saved file")) }
          if singleVerified { Text(t("verified", "Save verified")).foregroundColor(.secondary) }
          if preparedForShare { Text(t("ready_to_share", "ZIP ready in export history.")).foregroundColor(.secondary) }
          if receiptFailed { Text(t("verify_failed", "The destination could not be verified.")).foregroundColor(.secondary) }
        }
        if let listing {
          let request = searchRequest
          let found = searchResult.flatMap { $0.request == request ? $0.ids : nil }
          let rows = filtered(listing.originals).filter { request == nil || found?.contains($0.id) == true }
          if let request, failedSearch == request {
            Text(t("search_error", "Could not search the original library.")).foregroundColor(.secondary)
            Button(t("retry", "Reload originals"), action: reload)
          } else if request != nil && found == nil {
            ProgressView()
          } else if rows.isEmpty {
            Text(t("empty", "No originals found")).foregroundColor(.secondary)
          }
          if listing.unavailable > 0 {
            Text(t("unreadable", "Some encrypted originals could not be opened.")).foregroundColor(.secondary)
          }
          let visible = rows.prefix(shown)
          let photos = visible.filter { $0.kind == .image }
          if !photos.isEmpty {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 132), spacing: 12)], spacing: 16) {
              ForEach(photos) { item in thumbnailTile(item) }
            }
          }
          ForEach(visible.filter { $0.kind != .image }) { item in fileRow(item) }
          if rows.count > shown { Button(t("more", "Show more")) { shown += 30 } }
          let removed = request == nil ? filtered(listing.removed) : []
          if !removed.isEmpty {
            Section(t("removed_originals", "Removed originals")) {
              ForEach(removed.prefix(shown)) { item in
                VStack(alignment: .leading, spacing: 4) {
                  Text(item.name)
                  Text(ByteCountFormatter.string(fromByteCount: Int64(item.bytes), countStyle: .file))
                    .foregroundColor(.secondary)
                  if listing.pendingRemovals.contains(item.id) {
                    Text(t("removal_pending", "Local file cleanup is pending.")).foregroundColor(.secondary)
                  }
                }
              }
              if removed.count > shown { Button(t("more", "Show more")) { shown += 30 } }
            }
          }
        }
        if let removalNotice { Text(removalNotice).foregroundColor(.secondary) }
        if error {
          Text(t("error", "Could not complete the operation. Check the file or select fewer originals."))
            .foregroundColor(.secondary)
          Button(t("retry", "Reload originals"), action: reload)
        }
      }
      NavigationLink {
        OriginalExportHistory(store: store)
      } label: {
        Label(t("file_save_history", "File save history"), systemImage: "clock.arrow.circlepath")
      }
  }
  private func healthText(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health." + key, fallback: fallback, language: language)
  }

  private func destinationActions<Content: View>(_ content: Content) -> some View {
    let capturedImportScope = importScope
    return content
    .sheet(item: $zipReview, onDismiss: generateConfirmedZIP) { review in
      NavigationView {
        List {
          Section(t("zip_boundary", "The ZIP is not encrypted.")) {
            ForEach(review.originals) { item in
              VStack(alignment: .leading) {
                Text(item.name)
                Text(ByteCountFormatter.string(fromByteCount: Int64(item.bytes), countStyle: .file))
                  .font(.caption).foregroundColor(.secondary)
              }
            }
          }
        }
        .navigationTitle(t("zip_preview", "Export preview"))
        .galaxySSIHealthTheme()
        .toolbar {
          ToolbarItem(placement: .cancellationAction) {
            Button(t("close", "Close")) { zipReview = nil }
          }
          ToolbarItem(placement: .confirmationAction) {
            Button(t("generate_zip", "Generate ZIP")) { confirmZIP(review) }
          }
        }
      }
      .navigationViewStyle(.stack)
    }
    .fileImporter(isPresented: $importing, allowedContentTypes: [.image, .pdf] + GalaxySSIHealthStructuredOriginal.contentTypes) { result in
      guard let capturedImportScope, capturedImportScope == importScope, scene == .active, UIApplication.shared.isProtectedDataAvailable,
            capturedImportScope.matches(owner: store.owner, dataset: store.restoreRecordsFile, root: store.fixtureDirectory) else { return }
      importScope = nil
      do { importRequest = .init(scope: capturedImportScope, url: try result.get()) }
      catch {
        let failure = error as NSError
        if failure.domain != NSCocoaErrorDomain || failure.code != NSUserCancelledError { self.error = true }
      }
    }
    .confirmationDialog(t("plain_original", "Save an unencrypted copy of this original?"),
                        isPresented: $confirming, titleVisibility: .visible) {
      Button(t("save", "Choose save location")) {
        if let item = pendingSingle { exportSingle(item) }
      }
    } message: {
      if let item = pendingSingle {
        Text(item.name + "\n" + (UTType(filenameExtension: item.fileExtension)?.preferredMIMEType ?? "application/octet-stream") +
          "\n" + ByteCountFormatter.string(fromByteCount: Int64(item.bytes), countStyle: .file))
      }
    }
    .alert(item: $removal) { review in
      Alert(title: Text(t("remove_confirm", "Remove this original?")), message: Text(removalMessage(review)),
            primaryButton: .destructive(Text(t("remove", "Remove"))) { remove(review) }, secondaryButton: .cancel())
    }
    .fileExporter(isPresented: Binding(get: { exporting && singleAttempt == nil },
                  set: { if singleAttempt == nil { exporting = $0 } }), document: exportDocument, contentType: exportType,
                  defaultFilename: exportType == .zip ? "GalaxySSI-Health-Originals" : "GalaxySSI-Health-Original") { result in
      guard singleAttempt == nil else { return }
      exportDocument = nil
      guard let attempt = exportAttempt else { return }
      exportAttempt = nil
      switch result {
      case .success(let url): verify(url, attempt: attempt)
      case .failure:
        do { try store.finishExportSave(attempt, verified: false) } catch {}
        receiptFailed = true
      }
    }
    .background {
      if let request = singleAttempt, let document = exportDocument {
        SingleOriginalSavePresenter(request: request, document: document, type: exportType,
          exporting: Binding(get: { exporting && request.matches(singleAttempt, scope: singleSaveScope) },
            set: { if request.matches(singleAttempt, scope: singleSaveScope) { exporting = $0 } }),
          completed: finishSingle)
          .id(request.token)
      }
    }
    .task(id: activeSingleVerification) { [input = activeSingleVerification] in
      if let input { await verifySingle(input) }
    }
    .task(id: activeSinglePreparation) { [request = activeSinglePreparation] in
      if let request { await prepareSingle(request) }
    }
    .onAppear { singleSaveVisible = true }
    .onDisappear { singleSaveVisible = false; if !exporting { cancelSingleSave() } }
    .onChange(of: store.owner) { _ in cancelSingleSave() }
    .onChange(of: store.restoreRecordsFile) { _ in cancelSingleSave() }
    .onChange(of: store.fixtureDirectory) { _ in cancelSingleSave() }
    .onChange(of: scene) { if $0 == .background { cancelSingleSave() } }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in cancelSingleSave() }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in cancelSingleSave() }
    .onChange(of: exporting) { if !$0 && singleAttempt == nil { exportDocument = nil } }
    .sheet(item: $preview, onDismiss: {
      if scene == .active, let item = evidenceAfterPreview { reportEvidenceOriginal = item }
      evidenceAfterPreview = nil
      if let item = removalAfterPreview {
        removalAfterPreview = nil
        reviewRemoval(item)
      }
      if reviewAfterPreview {
        reviewAfterPreview = false
        confirming = scene == .active && pendingSingle != nil
      }
    }) { item in
      if scene == .active {
        VStack {
        HStack {
          Text(item.name).font(.headline).lineLimit(2).truncationMode(.middle)
          Spacer()
          Button { reviewSingle(item.original, fromPreview: true) } label: {
            Image(systemName: "square.and.arrow.down").frame(width: 44, height: 44)
          }
          .disabled(verifying)
          .accessibilityLabel(Text(t("save_original", "Save original")))
          Button(role: .destructive) {
            removalAfterPreview = item.original
            preview = nil
          } label: { Image(systemName: "trash").frame(width: 44, height: 44) }
          .disabled(verifying)
          .accessibilityLabel(Text(t("remove", "Remove")))
          Button { preview = nil } label: { Image(systemName: "xmark.circle").font(.title2) }
            .accessibilityLabel(Text(t("close", "Close")))
        }
        if let pdf = item.pdf {
          Button {
            evidenceAfterPreview = item.original
            preview = nil
          } label: {
            Label(GalaxySSIHealthReportReview.text("evidence", "Linked report evidence", language: language),
                  systemImage: "link")
          }
          GalaxySSIHealthOriginalPDFPreview(data: pdf, name: item.name)
        } else if let image = item.image {
          Image(uiImage: image).resizable().scaledToFit().accessibilityLabel(Text(item.name))
        } else if item.original.kind == .structured {
          GalaxySSIHealthStructuredOriginalView(store: store, original: item.original)
        }
        }.padding()
      }
    }
    .sheet(item: $reportEvidenceOriginal) { original in
      NavigationView {
        GalaxySSIHealthReportEvidenceView(
          records: GalaxySSIHealthRecords(owner: store.owner, secrets: store.secrets, isolatedFile: store.restoreRecordsFile),
          store: store, original: original)
          .toolbar { ToolbarItem(placement: .cancellationAction) {
            Button(t("close", "Close")) { reportEvidenceOriginal = nil }
          } }
      }
      .navigationViewStyle(.stack)
    }
  }

  private func presentImport() {
    guard scene == .active, UIApplication.shared.isProtectedDataAvailable, importRequest == nil, !importing else { return }
    importScope = .init(owner: store.owner, dataset: store.restoreRecordsFile, root: store.fixtureDirectory)
    importFinalizationPending = false
    importing = true
  }

  private func cancelImport() {
    importRequest = nil; importScope = nil; importing = false
    importFinalizationPending = false
  }

  private func readImport(_ request: GalaxySSIHealthOriginalImportSource.Request) async {
    defer { if importRequest == request { importRequest = nil } }
    guard ownsImport(request), !Task.isCancelled else { return }
    do {
      let url = request.url
      let worker = Task.detached(priority: .userInitiated) { try GalaxySSIHealthOriginalImportSource.read(url) }
      let source = try await withTaskCancellationHandler(operation: { try await worker.value }, onCancel: { worker.cancel() })
      try Task.checkCancellation()
      guard ownsImport(request) else { return }
      let plan = try store.planImport(source)
      let preparation = Task.detached(priority: .userInitiated) { try plan.prepare() }
      let prepared = try await withTaskCancellationHandler(operation: { try await preparation.value }, onCancel: { preparation.cancel() })
      defer { prepared.discard() }
      try Task.checkCancellation()
      guard ownsImport(request) else { return }
      switch try store.commitImport(prepared) {
      case .stored, .reused: reload()
      case .pendingFiles: importFinalizationPending = true
      }
    } catch {
      if ownsImport(request), !Task.isCancelled { self.error = true }
    }
  }

  private func ownsImport(_ request: GalaxySSIHealthOriginalImportSource.Request) -> Bool {
    importRequest == request && scene == .active && UIApplication.shared.isProtectedDataAvailable &&
      request.scope.matches(owner: store.owner, dataset: store.restoreRecordsFile, root: store.fixtureDirectory)
  }

  private var searchField: some View {
    HStack {
      Image(systemName: "magnifyingglass").foregroundColor(.secondary).accessibilityHidden(true)
      TextField(t("search", "Search name, date or measurement"), text: $query)
        .textInputAutocapitalization(.never).disableAutocorrection(true)
        .onChange(of: query) { if $0.count > 160 { query = String($0.prefix(160)) } }
      if !query.isEmpty {
        Button { query = "" } label: {
          Image(systemName: "xmark.circle.fill").frame(width: 44, height: 44)
        }
        .buttonStyle(.borderless)
        .accessibilityLabel(Text(t("clear_search", "Clear search")))
      }
    }
  }

  private func runSearch(_ request: SearchRequest) async {
    guard request == searchRequest, let originals = listing?.originals else { return }
    do {
      try await Task.sleep(nanoseconds: 180_000_000)
      let reader = try store.originalSearchReader()
      let worker = Task.detached(priority: .userInitiated) {
        let query = GalaxySSIHealthDataFiles.OriginalQuery(request.query, timeZone: request.timeZone)
        return try reader.search(query, in: originals)
      }
      let ids = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                      onCancel: { worker.cancel() })
      try Task.checkCancellation()
      guard request == searchRequest else { return }
      searchResult = .init(request: request, ids: ids)
    } catch {
      guard !Task.isCancelled, request == searchRequest else { return }
      failedSearch = request
    }
  }

  private func tabTitle(_ title: String, count: Int) -> Text {
    Text("\(title) (\(count))")
  }

  private func dateFiltered(_ originals: [GalaxySSIHealthOriginalStore.Original]) -> [GalaxySSIHealthOriginalStore.Original] {
    var local = calendar
    local.timeZone = timeZone
    let cutoff = recentDays == 0 ? Date.distantPast :
      (local.date(byAdding: .day, value: 1 - recentDays, to: local.startOfDay(for: Date())) ?? .distantPast)
    return originals.filter { $0.importedAt >= cutoff }
  }

  private func filtered(_ originals: [GalaxySSIHealthOriginalStore.Original]) -> [GalaxySSIHealthOriginalStore.Original] {
    dateFiltered(originals).filter { filter == "all" || (filter == "file" ? $0.kind != .image : $0.kind.rawValue == filter) }
  }

  private func fileRow(_ item: GalaxySSIHealthOriginalStore.Original) -> some View {
    HStack(spacing: 10) {
      selectButton(item)
      Button { open(item) } label: {
        HStack(spacing: 8) {
          Image(systemName: "doc.text").foregroundColor(.secondary).accessibilityHidden(true)
          VStack(alignment: .leading, spacing: 4) {
            Text(item.name).foregroundColor(.primary).lineLimit(2).truncationMode(.middle)
            Text(item.importedAt, style: .date).font(.caption).foregroundColor(.secondary)
          }
          .frame(maxWidth: .infinity, alignment: .leading)
        }
      }
    }
    .buttonStyle(.borderless)
    .contextMenu { singleSaveButton(item) }
    .swipeActions(allowsFullSwipe: false) {
      Button(role: .destructive) { reviewRemoval(item) } label: {
        Label(t("remove", "Remove"), systemImage: "trash")
      }
    }
  }

  private func selectButton(_ item: GalaxySSIHealthOriginalStore.Original) -> some View {
    Button {
      if selection.contains(item.id) { selection.remove(item.id) } else { selection.insert(item.id) }
    } label: {
      Image(systemName: selection.contains(item.id) ? "checkmark.circle.fill" : "circle")
        .frame(minWidth: 44, minHeight: 44)
    }
    .buttonStyle(.borderless)
    .accessibilityLabel(Text(selection.contains(item.id) ? t("unselect", "Deselect file") : t("select", "Select file")))
  }

  private func thumbnailTile(_ item: GalaxySSIHealthOriginalStore.Original) -> some View {
    VStack(alignment: .leading, spacing: 4) {
      Button { open(item) } label: {
        OriginalThumbnail(store: store, item: item)
          .frame(height: 92).frame(maxWidth: .infinity)
      }
      .buttonStyle(.plain)
      .accessibilityLabel(Text(item.name))
      HStack(spacing: 0) {
        Text(item.name).font(.caption).lineLimit(2).truncationMode(.middle)
        Spacer(minLength: 0)
        selectButton(item)
      }
    }
    .contextMenu {
      singleSaveButton(item)
      Button(role: .destructive) { reviewRemoval(item) } label: { Label(t("remove", "Remove"), systemImage: "trash") }
    }
  }

  private func removalMessage(_ review: GalaxySSIHealthOriginalStore.RemovalPreview) -> String {
    let size = ByteCountFormatter.string(fromByteCount: Int64(review.original.bytes), countStyle: .file)
    let count = String(format: t("retained_count", "%lld linked measurements will remain."), Int64(review.links.count))
    return [review.original.name, size, count,
            t("remove_boundary", "Measurement links, drafts, and existing exports and backups are unchanged.")]
      .joined(separator: "\n")
  }

  private func reviewRemoval(_ item: GalaxySSIHealthOriginalStore.Original) {
    guard scene == .active, !exporting, !verifying else { return }
    removalNotice = nil
    do { removal = try store.previewRemoval(item) }
    catch GalaxySSIHealthOriginalStore.Failure.stale { removalChanged() }
    catch GalaxySSIHealthInstruction.Failure.sourceInUse { removalSourceInUse() }
    catch { self.error = true }
  }

  private func remove(_ review: GalaxySSIHealthOriginalStore.RemovalPreview) {
    guard scene == .active else { return }
    do {
      let outcome = try store.remove(review)
      reload()
      if case .pendingCleanup = outcome, listing?.pendingRemovals.contains(review.id) != false {
        removalNotice = t("removal_pending", "Local file cleanup is pending.")
      } else {
        removalNotice = t("removal_done", "Original removed. Measurements were kept.")
      }
    } catch GalaxySSIHealthOriginalStore.Failure.stale { removalChanged() }
    catch GalaxySSIHealthInstruction.Failure.sourceInUse { removalSourceInUse() }
    catch { self.error = true }
  }

  private func removalSourceInUse() {
    reload()
    removalNotice = t("removal_instruction_source", "An instruction draft still uses this original.")
  }

  private func removalChanged() {
    reload()
    removalNotice = t("removal_changed", "The file or linked measurements changed. Review the removal again.")
  }

  private func reload() {
    guard scene == .active else { return }
    if let exact { loadExact(exact); return }
    do {
      let current = try store.list()
      listing = current
      searchGeneration = UUID()
      selection.formIntersection(current.originals.map(\.id))
      error = false
    } catch { listing = nil; self.error = true }
  }

  private func loadExact(_ reference: GalaxySSIHealthDataFiles.Reference) {
    do {
      let item = try store.indexedOriginal(id: reference.id, sha256: reference.sha256)
      exactOriginal = item
      error = false
      if !exactOpened {
        exactOpened = true
        open(item)
      }
    } catch {
      exactOriginal = nil
      self.error = true
    }
  }

  private func open(_ item: GalaxySSIHealthOriginalStore.Original) {
    guard scene == .active else { return }
    if item.kind == .structured {
      preview = Preview(original: item)
      return
    }
    do {
      let data = try store.read(item)
      if item.kind == .pdf {
        preview = Preview(original: item, pdf: data)
      } else {
        guard let image = Self.thumbnail(data, maximum: 1_200) else { error = true; return }
        preview = Preview(original: item, image: image)
      }
    } catch { self.error = true }
  }

  private func singleSaveButton(_ item: GalaxySSIHealthOriginalStore.Original) -> some View {
    Button { reviewSingle(item) } label: {
      Label(t("save_original", "Save original"), systemImage: "square.and.arrow.down")
    }
    .disabled(verifying || singleAttempt != nil)
  }

  private func reviewSingle(_ item: GalaxySSIHealthOriginalStore.Original, fromPreview: Bool = false) {
    guard scene == .active, !exporting, !verifying, singleAttempt == nil else { return }
    pending = []
    pendingSingle = item
    singleVerified = false
    receiptFailed = false
    if fromPreview {
      reviewAfterPreview = true
      preview = nil
    } else {
      confirming = true
    }
  }

  private func exportSingle(_ item: GalaxySSIHealthOriginalStore.Original) {
    pendingSingle = nil
    guard singleSaveVisible, scene == .active, UIApplication.shared.isProtectedDataAvailable,
          !exporting, !verifying, singleAttempt == nil, singleVerification == nil else { return }
    do {
      guard let type = UTType(filenameExtension: item.fileExtension),
            (item.kind == .structured ? GalaxySSIHealthStructuredOriginal.extensions.contains(item.fileExtension) :
              (item.kind == .pdf ? type.conforms(to: .pdf) : type.conforms(to: .image)))
      else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
      exportAttempt = nil
      let request = GalaxySSIHealthSingleOriginalSave.Request(scope: singleSaveScope, original: item)
      singleAttempt = request
      singlePreparation = request
      singleProof = nil
      singleVerified = false
      receiptFailed = false
      exportType = type
    } catch { receiptFailed = true }
  }

  private var singleSaveScope: GalaxySSIHealthSingleOriginalSave.Scope {
    .init(owner: store.owner, dataset: store.restoreRecordsFile, directory: store.fixtureDirectory)
  }

  private var activeSinglePreparation: GalaxySSIHealthSingleOriginalSave.Request? {
    guard let request = singlePreparation, ownsSinglePreparation(request) else { return nil }
    return request
  }

  private func ownsSinglePreparation(_ request: GalaxySSIHealthSingleOriginalSave.Request) -> Bool {
    singlePreparation == request && request.mayPublish(singleAttempt, scope: singleSaveScope,
      active: singleSaveVisible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable)
  }

  private func prepareSingle(_ request: GalaxySSIHealthSingleOriginalSave.Request) async {
    guard ownsSinglePreparation(request), !Task.isCancelled else { return }
    do {
      let reader = try store.singleSaveReader(request.original)
      let cancellation = Progress.discreteProgress(totalUnitCount: 1)
      let worker = Task.detached(priority: .utility) { try reader.read(cancellation: cancellation) }
      let prepared = try await withTaskCancellationHandler(operation: { try await worker.value },
        onCancel: { cancellation.cancel(); worker.cancel() })
      try Task.checkCancellation()
      guard ownsSinglePreparation(request), prepared.proof.original == request.original else { return }
      try store.validateOriginalSelection([request.original])
      singleProof = prepared.proof
      exportDocument = OriginalExportDocument(data: prepared.data)
      singlePreparation = nil
      exporting = true
    } catch {
      guard ownsSinglePreparation(request), !Task.isCancelled else { return }
      cancelSingleSave()
      receiptFailed = true
    }
  }

  private var activeSingleVerification: GalaxySSIHealthSingleOriginalSave.Verification? {
    guard let input = singleVerification, ownsSingleVerification(input) else { return nil }
    return input
  }

  private func finishSingle(_ request: GalaxySSIHealthSingleOriginalSave.Request, result: Result<URL, Error>) {
    guard request.matches(singleAttempt, scope: singleSaveScope), scene != .background,
          UIApplication.shared.isProtectedDataAvailable, singleVerification == nil,
          singlePreparation == nil, singleProof?.original == request.original else { return }
    exportDocument = nil
    exporting = false
    singleVerified = false
    if case .success(let url) = result {
      singleVerification = .init(request: request, destination: url)
      verifying = true
    } else {
      let cancelled: Bool
      if case .failure(let error) = result { cancelled = (error as? CocoaError)?.code == .userCancelled }
      else { cancelled = false }
      if !cancelled, request.mayPublish(singleAttempt, scope: singleSaveScope,
        active: singleSaveVisible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable) {
        _ = try? GalaxySSIHealthSingleOriginalSave.finish(request, store: store, verified: false)
      }
      singleAttempt = nil
      singleProof = nil
      receiptFailed = !cancelled
    }
  }

  private func verifySingle(_ input: GalaxySSIHealthSingleOriginalSave.Verification) async {
    guard ownsSingleVerification(input), !Task.isCancelled else { return }
    do {
      let cancellation = Progress.discreteProgress(totalUnitCount: 1)
      let worker = Task.detached(priority: .utility) { try GalaxySSIHealthSingleOriginalSave.verify(input, cancellation: cancellation) }
      let matched = try await withTaskCancellationHandler(operation: { try await worker.value },
        onCancel: { cancellation.cancel(); worker.cancel() })
      try Task.checkCancellation()
      guard ownsSingleVerification(input) else { return }
      let recorded = try GalaxySSIHealthSingleOriginalSave.finish(input.request, store: store, verified: matched, proof: singleProof)
      singleVerification = nil
      singleAttempt = nil
      singleProof = nil
      verifying = false
      singleVerified = matched && recorded
      receiptFailed = !singleVerified
    } catch {
      guard ownsSingleVerification(input), !Task.isCancelled else { return }
      _ = try? GalaxySSIHealthSingleOriginalSave.finish(input.request, store: store, verified: false)
      singleVerification = nil
      singleAttempt = nil
      singleProof = nil
      verifying = false
      singleVerified = false
      receiptFailed = true
    }
  }

  private func ownsSingleVerification(_ input: GalaxySSIHealthSingleOriginalSave.Verification) -> Bool {
    singlePreparation == nil && singleProof?.original == input.request.original &&
      singleVerification == input && input.request.mayPublish(singleAttempt, scope: singleSaveScope,
      active: singleSaveVisible && scene == .active, unlocked: UIApplication.shared.isProtectedDataAvailable)
  }

  private func cancelSingleSave() {
    guard singleAttempt != nil || singleVerification != nil else { return }
    singleAttempt = nil
    singlePreparation = nil
    singleProof = nil
    singleVerification = nil
    exportDocument = nil
    exporting = false
    verifying = false
    singleVerified = false
    receiptFailed = false
  }

  private func export(_ selected: [GalaxySSIHealthOriginalStore.Original]) {
    guard scene == .active, !exporting, !verifying, singleAttempt == nil, singleVerification == nil else { return }
    receiptFailed = false
    do {
      let (_, prepared) = try store.prepareExport(selected)
      let (data, attempt) = try store.beginExportSave(prepared)
      singleAttempt = nil
      exportAttempt = attempt
      exportType = .zip
      exportDocument = OriginalExportDocument(data: data)
      exporting = true
    }
    catch { self.error = true }
  }

  private func reviewZIP(saveToFiles: Bool) {
    guard scene == .active, !verifying, singleAttempt == nil, let listing else { return }
    let originals = listing.originals.filter { selection.contains($0.id) }
    guard !originals.isEmpty else { return }
    zipReview = .init(originals: originals, saveToFiles: saveToFiles)
  }

  private func confirmZIP(_ review: ZIPReview) {
    guard scene == .active, !verifying, singleAttempt == nil, zipReview?.id == review.id else { return }
    confirmedZIP = review
    zipReview = nil
  }

  private func generateConfirmedZIP() {
    guard let review = confirmedZIP else { return }
    confirmedZIP = nil
    guard scene == .active, !verifying, singleAttempt == nil else { return }
    do { try store.validateOriginalSelection(review.originals) }
    catch { reload(); self.error = true; return }
    if review.saveToFiles {
      export(review.originals)
      return
    }
    preparedForShare = false
    do {
      _ = try store.prepareExport(review.originals)
      preparedForShare = true
      error = false
    } catch { self.error = true }
  }

  private func verify(_ url: URL, attempt: GalaxySSIHealthOriginalExportSave.Request) {
    verifying = true
    Task {
      let verified = await Task.detached(priority: .utility) {
        (try? GalaxySSIHealthOriginalStore.verifyDestination(url, for: attempt.export)) == true
      }.value
      do {
        try store.finishExportSave(attempt, verified: verified)
        receiptFailed = !verified
      } catch { receiptFailed = true }
      verifying = false
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.originals." + key, fallback: fallback, language: language)
  }

  private static func thumbnail(_ data: Data, maximum: Int) -> UIImage? {
    guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
    let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                   kCGImageSourceCreateThumbnailWithTransform: true,
                                   kCGImageSourceThumbnailMaxPixelSize: maximum]
    return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary).map { UIImage(cgImage: $0) }
  }

  private struct OriginalThumbnail: View {
    @Environment(\.scenePhase) private var scene
    let store: GalaxySSIHealthOriginalStore
    let item: GalaxySSIHealthOriginalStore.Original
    @State private var image: UIImage?

    var body: some View {
      ZStack {
        Color.secondary.opacity(0.08)
        if let image {
          Image(uiImage: image).resizable().scaledToFit()
        } else {
          Image(systemName: item.kind == .image ? "photo" : "doc.richtext")
        }
      }
      .clipped()
      .accessibilityHidden(true)
      .task(id: item.id) { @MainActor in
        guard scene == .active, !Task.isCancelled, item.kind.isReport, let data = try? store.read(item) else { return }
        if item.kind == .pdf {
          image = PDFDocument(data: data)?.page(at: 0)?.thumbnail(of: CGSize(width: 240, height: 240), for: .cropBox)
        } else {
          image = GalaxySSIHealthOriginalsView.thumbnail(data, maximum: 240)
        }
      }
      .onChange(of: scene) { if $0 != .active { image = nil } }
      .onDisappear { image = nil }
    }
  }

}

@MainActor
struct OriginalExportHistory: View {
  @Environment(\.scenePhase) private var scene
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  let store: GalaxySSIHealthOriginalStore
  @State private var history: [GalaxySSIHealthOriginalStore.ExportAttempt] = []
  @State private var singleHistory: [GalaxySSIHealthOriginalStore.SingleSaveReceipt] = []
  @State private var singleHistoryUnavailable = false
  @State private var selected: GalaxySSIHealthOriginalStore.ExportAttempt?
  @State private var limit = 20
  @State private var scopeLimit = 30
  @State private var unavailable = false
  @State private var confirmShare = false
  @State private var shareFailure = false
  @State private var sharing: SharePayload?
  @State private var savingExport = false

  private struct SharePayload: Identifiable {
    let id: UUID
    let data: Data
  }

  var body: some View {
    List {
      if scene == .active {
        if unavailable {
          Text(t("history_unavailable", "Export history unavailable"))
          Button(t("retry_history", "Reload history"), action: reload)
        } else if history.isEmpty && singleHistory.isEmpty && !singleHistoryUnavailable {
          Text(t("history_empty", "No ZIP export attempts")).foregroundColor(.secondary)
        } else {
          ForEach(history.prefix(limit)) { entry in
            Button { scopeLimit = 30; shareFailure = false; selected = entry } label: {
              VStack(alignment: .leading, spacing: 4) {
                Text(outcome(entry)).foregroundColor(.primary)
                Text(entry.at.formatted(date: .abbreviated, time: .shortened)).foregroundColor(.secondary)
                Text(String(format: t("selected_count", "%lld selected originals"), Int64(entry.originals.count)))
                  .foregroundColor(.secondary)
              }
            }
          }
          if history.count > limit { Button(t("more", "Show more")) { limit += 20 } }
        }
        if singleHistoryUnavailable || !singleHistory.isEmpty {
          Section(t("single_save_history", "Single original saves")) {
            if singleHistoryUnavailable {
              Text(t("history_unavailable", "Export history unavailable"))
              Button(t("retry_history", "Reload history"), action: reload)
            } else {
              ForEach(singleHistory.prefix(limit).indices, id: \.self) { index in
                let receipt = singleHistory[index]
                VStack(alignment: .leading, spacing: 4) {
                  Text(receipt.verified ? t("verified", "Save verified") : t("not_verified", "Save could not be verified"))
                  Text(receipt.at.formatted(date: .abbreviated, time: .shortened)).foregroundColor(.secondary)
                  Text(ByteCountFormatter.string(fromByteCount: Int64(receipt.bytes), countStyle: .file))
                    .foregroundColor(.secondary)
                }
              }
              if singleHistory.count > limit { Button(t("more", "Show more")) { limit += 20 } }
            }
          }
        }
      }
    }
    .navigationTitle(t("file_save_history", "File save history"))
    .galaxySSIHealthTheme()
    .onAppear(perform: reload)
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthOriginalStore.indexChanged)) {
      if $0.object as? String == store.owner { reload() }
    }
    .onChange(of: scene) {
      if $0 == .active { reload() }
      else {
        if !savingExport { selected = nil }
        history = []; singleHistory = []; confirmShare = false; sharing = nil
      }
    }
    .sheet(item: $selected) { entry in
      NavigationView {
        List {
          if scene == .active {
            Section(outcome(entry)) {
              Text(entry.sha256).font(.footnote.monospaced())
              Text(ByteCountFormatter.string(fromByteCount: Int64(entry.bytes), countStyle: .file))
            }
            Section(t("export_scope", "Originals in this export")) {
              ForEach(entry.originals.prefix(scopeLimit)) { item in Text(item.name) }
              if entry.originals.count > scopeLimit { Button(t("more", "Show more")) { scopeLimit += 30 } }
            }
            GalaxySSIHealthOriginalExportSaveControl(store: store, attempt: entry) { savingExport = $0 }
            if store.hasShareArtifact(entry) {
              Button { confirmShare = true } label: {
                Label(t("share_zip", "Share ZIP"), systemImage: "square.and.arrow.up")
              }
              .disabled(savingExport)
            } else {
              Text(t("artifact_unavailable", "The private ZIP is no longer available.")).foregroundColor(.secondary)
            }
            if shareFailure { Text(t("share_failed", "Could not open the verified ZIP bytes.")).foregroundColor(.secondary) }
          }
        }
        .navigationTitle(t("export_history", "ZIP export history"))
        .galaxySSIHealthTheme()
        .toolbar { ToolbarItem(placement: .confirmationAction) {
          Button(t("close", "Close")) { selected = nil }.disabled(savingExport)
        } }
        .confirmationDialog(t("share_plain_zip", "Share this unencrypted ZIP?"), isPresented: $confirmShare,
                            titleVisibility: .visible) {
          Button(t("share_zip", "Share ZIP")) { share(entry) }
        }
        .sheet(item: $sharing) { payload in
          if scene == .active {
            OriginalZIPShareSheet(data: payload.data)
          }
        }
      }
      .navigationViewStyle(.stack)
    }
  }

  private func share(_ attempt: GalaxySSIHealthOriginalStore.ExportAttempt) {
    guard scene == .active, selected?.id == attempt.id else { return }
    do {
      sharing = SharePayload(id: attempt.id, data: try store.readShareArtifact(attempt))
      shareFailure = false
    } catch { shareFailure = true }
  }

  private func reload() {
    guard scene == .active else { return }
    do {
      try store.recoverExportSaves()
      history = try store.exportHistory()
      if let selected { self.selected = history.first(where: { $0.id == selected.id }) }
      unavailable = false
    }
    catch { history = []; unavailable = true }
    do { singleHistory = try store.singleSaveHistory(); singleHistoryUnavailable = false }
    catch { singleHistory = []; singleHistoryUnavailable = true }
  }

  private func outcome(_ entry: GalaxySSIHealthOriginalStore.ExportAttempt) -> String {
    switch entry.outcome {
    case .prepared: return t("prepared", "Prepared, save not verified")
    case .verified: return t("verified", "Save verified")
    case .unverified: return t("not_verified", "Save could not be verified")
    }
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.originals." + key, fallback: fallback, language: language)
  }
}

private struct OriginalZIPShareSheet: UIViewControllerRepresentable {
  let data: Data

  func makeUIViewController(context: Context) -> UIActivityViewController {
    let provider = NSItemProvider()
    provider.suggestedName = "GalaxySSI-Health-Originals.zip"
    provider.registerDataRepresentation(forTypeIdentifier: UTType.zip.identifier, visibility: .all) { completion in
      completion(data, nil)
      return nil
    }
    let configuration = UIActivityItemsConfiguration(itemProviders: [provider])
    return UIActivityViewController(activityItemsConfiguration: configuration)
  }

  func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

private struct SingleOriginalSavePresenter: View {
  let request: GalaxySSIHealthSingleOriginalSave.Request
  let document: OriginalExportDocument
  let type: UTType
  @Binding var exporting: Bool
  let completed: (GalaxySSIHealthSingleOriginalSave.Request, Result<URL, Error>) -> Void

  var body: some View {
    Color.clear.frame(width: 0, height: 0)
      .fileExporter(isPresented: $exporting, document: document, contentType: type,
        defaultFilename: request.original.name) { completed(request, $0) }
  }
}

private struct OriginalExportDocument: FileDocument {
  static var readableContentTypes: [UTType] { [.zip, .pdf, .image] + GalaxySSIHealthStructuredOriginal.contentTypes }
  let data: Data

  init(data: Data) { self.data = data }
  init(configuration: ReadConfiguration) throws {
    guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
    self.data = data
  }
  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}
