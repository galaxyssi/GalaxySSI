import SwiftUI
import UIKit
import UniformTypeIdentifiers

@MainActor
struct GalaxySSIHealthBackupView: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  let records: GalaxySSIHealthRecords
  let originals: GalaxySSIHealthOriginalStore
  enum Entry { case all, create, history, verify, restore }
  var entry: Entry = .all
  @State private var plan: GalaxySSIHealthPortableBackup.Plan?
  @State private var verificationInput: GalaxySSIHealthBackupInput?
  @State private var androidOutcome: AndroidResult?
  @State private var androidRestoreUnsupported = false
  @State private var password = ""
  @State private var repeated = ""
  @State private var generated: BackupFile?
  @State private var outcome: GalaxySSIHealthPortableBackup.Summary?
  @State private var task: Task<Void, Never>?
  @State private var token: UUID?
  @State private var choosing = false
  @State private var inputRequest: GalaxySSIHealthBackupOperation.InputRequest?
  @State private var exporting = false
  @State private var generationRequest: GalaxySSIHealthBackupOperation.Request?
  @State private var generationScope: GalaxySSIHealthPortableBackup.Generation?
  @State private var saveAttempt: GalaxySSIHealthBackupOperation.Request?
  @State private var exportDocument: BackupFile?
  @State private var verifyingSave = false
  @State private var savePreparing = false
  @State private var verificationTask: Task<Void, Never>?
  @State private var entries: [GalaxySSIHealthBackupHistory.Entry] = []
  @State private var historyLoaded = false
  @State private var historyLimit = 10
  @State private var saveUnverified = false
  @State private var visible = false

  private var generationID: UUID? { generationRequest?.entry.id }

  private var history: GalaxySSIHealthBackupHistory {
    GalaxySSIHealthBackupHistory(owner: records.owner, secrets: records.secrets)
  }
  @State private var error = false
  @State private var restoring = false
  @State private var restoreInput: GalaxySSIHealthPortableBackup.RestoreInput?
  @State private var restorePreview: GalaxySSIHealthPortableBackup.RestorePreview?
  @State private var acknowledged = false
  @State private var restored = false
  @State private var latestRestoreReceipt: GalaxySSIHealthRestoreReceipt?
  @State private var pendingRestore: GalaxySSIHealthPortableBackup.RestoreResult?
  @State private var shownConflicts = 30
  @State private var replacements: Set<UUID> = []

  private enum WorkResult: Sendable {
    case created(Data, GalaxySSIHealthPortableBackup.Summary)
    case verified(GalaxySSIHealthPortableBackup.Summary)
    case androidVerified(GalaxySSIHealthAndroidBackup.Summary)
    case unlocked(GalaxySSIHealthPortableBackup.RestoreInput)
  }

  private struct AndroidResult {
    let summary: GalaxySSIHealthAndroidBackup.Summary
    let owner: String
    let dataset: URL?
  }

  var body: some View {
    Form {
      if scene == .active && !exporting {
        if entry != .history {
          Section {
            if entry == .all || entry == .create {
              Button(t("preview", "Preview new backup"), action: preview).disabled(task != nil)
            }
            if entry == .all || entry == .verify {
              Button(t("choose", "Choose backup to verify")) {
                chooseBackup(restoring: false)
              }
              .disabled(task != nil)
            }
            if entry == .all || entry == .restore {
              Button(t("choose_restore", "Choose backup to restore")) {
                chooseBackup(restoring: true)
              }
              .disabled(task != nil)
            }
          }
        }
        if let plan {
          Section(t("scope", "Backup contents")) { stats(plan.summary) }
        }
        if plan != nil || verificationInput != nil {
          passwordForm
        }
        Group {
          if entry == .all || entry == .history { historySection }
          if saveUnverified { Text(t("save_unverified", "The external file could not be verified.")) }
          if verifyingSave {
            ProgressView(t("working", "Processing backup"))
            Button(GalaxySSILocalization.string("galaxyssi.common.cancel", fallback: "Cancel", language: language), action: cancelSaveVerification)
          }
          if saveAttempt != nil && !verifyingSave {
            Button(t("dismiss_save", "Dismiss unverified save")) {
              if let attempt = saveAttempt { finishSave(attempt, result: .failure(CancellationError())) }
            }
          }
          if let latestRestoreReceipt {
            Section {
              GalaxySSIHealthRestoreReceiptRows(receipt: latestRestoreReceipt)
            }
          }
          if entry == .all || entry == .restore || entry == .history {
            Section {
              NavigationLink(destination: GalaxySSIHealthRestoreHistoryView(records: records)) {
                Label(GalaxySSILocalization.string("galaxyssi.health.restore_receipt.title", fallback: "Restore history", language: language),
                      systemImage: "clock.arrow.circlepath")
              }
            }
          }
        }
        if let outcome {
          Section(generated != nil ? t("created", "Encrypted backup ready") : t("verified", "Backup verified")) {
            stats(outcome)
            if generated != nil {
              Button(t("save", "Save encrypted backup")) {
                if let entry = entries.first(where: { $0.id == generationID }) { save(entry) }
              }
              .disabled(task != nil || saveAttempt != nil)
            }
          }
        }
        if let result = androidOutcome, result.owner == records.owner, result.dataset == records.isolatedFile,
           UIApplication.shared.isProtectedDataAvailable {
          let androidOutcome = result.summary
          Section(t("android_verified", "Android backup integrity verified")) {
            Text(String(format: t("android_counts", "%1$lld measurements · %2$lld originals · %3$lld primary links · %4$lld secondary links"),
              androidOutcome.records, Int64(androidOutcome.originals), androidOutcome.linked, androidOutcome.secondary))
            Text(String(format: t("android_bytes", "Original data: %lld bytes"), androidOutcome.originalBytes))
            if androidOutcome.records > 0 {
              Text(Date(timeIntervalSince1970: Double(androidOutcome.first) / 1_000), format: .dateTime)
              Text(Date(timeIntervalSince1970: Double(androidOutcome.last) / 1_000), format: .dateTime)
            }
            if androidOutcome.missing > 0 {
              Text(String(format: t("android_missing", "Incomplete: %lld missing original files"), Int64(androidOutcome.missing)))
                .foregroundColor(.orange)
            }
            Text(t("android_no_import", "No records imported.")).foregroundColor(.secondary)
          }
        }
        if androidRestoreUnsupported {
          Text(t("android_restore_unavailable", "Restoring Android backups is not supported in this build."))
            .foregroundColor(.secondary)
        }
        if let restorePreview { restoreSection(restorePreview) }
        if restored { Text(t("restored", "Health backup restored")) }
        if pendingRestore != nil {
          Section(t("originals_pending", "Original file recovery pending")) {
            Text(t("originals_pending_note", "Measurements were committed. Some original files are not yet available."))
              .foregroundColor(.secondary)
            Button(t("originals_retry", "Retry original file recovery"), action: resumeRestore).disabled(task != nil)
          }
        }
        if task != nil {
          ProgressView(t("working", "Processing backup"))
          if inputRequest != nil || savePreparing || verificationInput != nil {
            Button(GalaxySSILocalization.string("galaxyssi.common.cancel", fallback: "Cancel", language: language), action: reset)
          }
        }
        if error {
          Text(pendingRestore != nil ? t("originals_retry_failed", "Original files are still unavailable. The committed measurements were not imported again.") :
            restoring ? t("restore_failed", "Could not restore this backup. Check its password, owner and contents, or reopen it if local data changed.") :
            t("failed", "Could not prepare or verify this backup. Check its size, password and contents."))
            .foregroundColor(.secondary)
        }
      }
    }
    .navigationTitle(t("title", "Health Backup"))
    .galaxySSIHealthTheme()
    .onAppear {
      visible = true
      if !historyLoaded { reloadHistory(recover: true) }
    }
    .onChange(of: scene) { phase in
      if phase == .active { reloadHistory(recover: true) }
      else if phase == .background && (!exporting || verifyingSave) { reset() }
    }
    .onChange(of: records.owner) { _ in
      clearSavePresentation(); reset(); entries = []; historyLoaded = false
      reloadHistory(recover: true)
    }
    .onChange(of: records.isolatedFile) { _ in clearSavePresentation(); reset() }
    .onReceive(NotificationCenter.default.publisher(for: GalaxySSIHealthBackupHistory.changed)) {
      if $0.object as? String == records.owner, historyLoaded { reloadHistory() }
    }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in
      clearSavePresentation(); reset(); entries = []; historyLoaded = false
    }
    .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
      clearSavePresentation(); reset(); entries = []; historyLoaded = false
    }
    .onDisappear {
      visible = false
      reset()
      entries = []; historyLoaded = false
    }
    .background {
      if let request = inputRequest {
        BackupImportPresenter(request: request, choosing: Binding(
          get: { inputRequest === request && choosing },
          set: { if inputRequest === request { choosing = $0 } }), completed: importSelected)
          .id(request.token)
      }
    }
    .background {
      if let attempt = saveAttempt, let document = exportDocument {
        BackupSavePresenter(attempt: attempt, document: document, exporting: Binding(
          get: { saveAttempt === attempt && exporting },
          set: { if saveAttempt === attempt { exporting = $0 } }), completed: finishSave)
          .id(attempt.token)
      }
    }
  }

  private var historySection: some View {
    Section(t("history", "Backup history")) {
      ForEach(entries.prefix(historyLimit)) { entry in
        VStack(alignment: .leading, spacing: 5) {
          Text(entry.at, style: .date)
          Text(entry.generation == .ready ? t("history_ready", "Generated") :
            (entry.generation == .pending ? t("working", "Processing backup") :
              t("history_interrupted", "Generation interrupted")))
          Text(history.hasCopy(entry) ? t("copy_available", "Private copy available") :
            t("copy_unavailable", "No private copy")).foregroundColor(.secondary)
          if let at = entry.lastVerifiedAt {
            Text(t("last_verified", "Last verified save") + ": " + at.formatted())
          }
          if entry.latestSave == .unverified || entry.latestSave == .interrupted {
            Text(t("save_unverified", "The external file could not be verified.")).foregroundColor(.secondary)
          }
          if entry.latestSave == .pending { Text(t("save_pending", "Saving backup")) }
          if history.hasCopy(entry) {
            Button(t("save", "Save encrypted backup")) { save(entry) }
              .disabled(task != nil || saveAttempt != nil || history.isSaving(entry))
          }
        }
      }
      if entries.count > historyLimit {
        Button(t("history_more", "Show older backups")) { historyLimit += 10 }
      }
    }
  }

  private func chooseBackup(restoring: Bool) {
    guard visible, scene == .active, task == nil else { return }
    reset()
    self.restoring = restoring
    inputRequest = .init(owner: records.owner, dataset: records.isolatedFile, restoring: restoring)
    choosing = true
  }

  private func importSelected(_ request: GalaxySSIHealthBackupOperation.InputRequest, result: Result<URL, Error>) {
    guard visible, request.matches(inputRequest, owner: records.owner, dataset: records.isolatedFile),
          scene != .background, task == nil else { return }
    choosing = false
    let url: URL
    do { url = try result.get() }
    catch {
      inputRequest = nil
      let failure = error as NSError
      self.error = !(failure.domain == NSCocoaErrorDomain && failure.code == NSUserCancelledError)
      return
    }
    let job = UUID()
    token = job
    task = Task {
      let worker = Task.detached(priority: .utility) { try GalaxySSIHealthBackupInput.select(url) }
      do {
        let data = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                         onCancel: { worker.cancel() })
        try Task.checkCancellation()
        guard token == job, inputRequest === request else { return }
        guard visible, request.matches(inputRequest, owner: records.owner, dataset: records.isolatedFile),
              scene != .background else { reset(); return }
        if case .android = data, request.restoring {
          androidRestoreUnsupported = true
          verificationInput = nil
        } else { verificationInput = data }
        restoring = request.restoring
        inputRequest = nil
      } catch {
        guard token == job, inputRequest === request else { return }
        guard visible, request.matches(inputRequest, owner: records.owner, dataset: records.isolatedFile),
              scene != .background else { reset(); return }
        inputRequest = nil
        self.error = !(error is CancellationError)
      }
      task = nil; token = nil
    }
  }

  private func save(_ entry: GalaxySSIHealthBackupHistory.Entry) {
    guard visible, scene == .active, task == nil, saveAttempt == nil else { return }
    do {
      let targetHistory = history, dataset = records.isolatedFile
      let plan = try targetHistory.savePlan(entry)
      let job = UUID()
      token = job; savePreparing = true; error = false
      task = Task {
        let worker = Task.detached(priority: .utility) { try plan.read() }
        do {
          let prepared = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                               onCancel: { worker.cancel() })
          try Task.checkCancellation()
          guard token == job else { return }
          guard visible, scene != .background, records.owner == targetHistory.owner, records.isolatedFile == dataset
          else { reset(); return }
          let (data, attempt) = try targetHistory.adoptSave(prepared)
          saveAttempt = attempt
          exportDocument = BackupFile(data: data)
          saveUnverified = false
          exporting = true
        } catch {
          guard token == job else { return }
          guard visible, scene != .background, records.owner == targetHistory.owner, records.isolatedFile == dataset
          else { reset(); return }
          self.error = !(error is CancellationError)
        }
        task = nil; token = nil; savePreparing = false
      }
    } catch { self.error = true }
  }

  private func finishSave(_ attempt: GalaxySSIHealthBackupOperation.Request, result: Result<URL, Error>) {
    guard visible, let current = saveAttempt, current === attempt, !verifyingSave else { return }
    guard attempt.scope.owner == records.owner else { clearSavePresentation(); return }
    guard scene != .background else { cancelSaveVerification(); return }
    let targetHistory = history
    verifyingSave = true
    verificationTask = Task {
      let verified: Bool
      if case .success(let url) = result {
        let worker = Task.detached(priority: .utility) {
          try GalaxySSIHealthBackupHistory.verifyDestination(url, entry: attempt.entry,
            checkCancellation: { try Task.checkCancellation() })
        }
        do {
          verified = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                            onCancel: { worker.cancel() })
        } catch { verified = false }
      } else { verified = false }
      guard visible, let current = saveAttempt, current === attempt else { return }
      guard attempt.scope.owner == records.owner else { clearSavePresentation(); return }
      guard scene != .background else { cancelSaveVerification(); return }
      let refreshed: [GalaxySSIHealthBackupHistory.Entry]?
      do {
        try targetHistory.finishSave(attempt, verified: verified)
        refreshed = try targetHistory.entries()
      } catch { refreshed = nil }
      guard visible, let current = saveAttempt, current === attempt else { return }
      if let refreshed { entries = refreshed; saveUnverified = !verified }
      else { error = true }
      saveAttempt = nil
      exportDocument = nil
      verifyingSave = false
      verificationTask = nil
    }
  }

  private func cancelSaveVerification() {
    verificationTask?.cancel()
    if let attempt = saveAttempt {
      do {
        try history.finishSave(attempt, verified: false)
        entries = try history.entries()
        saveUnverified = true
      } catch { self.error = true }
    }
    clearSavePresentation()
  }

  private func clearSavePresentation() {
    verificationTask?.cancel(); verificationTask = nil
    if let attempt = saveAttempt { GalaxySSIHealthBackupOperation.release(attempt) }
    saveAttempt = nil; exportDocument = nil; exporting = false; verifyingSave = false
  }

  private func reloadHistory(recover: Bool = false) {
    guard visible, scene == .active else { return }
    do {
      if recover { try history.recover() }
      entries = try history.entries()
      historyLoaded = true
    } catch { self.error = true }
  }

  private var passwordForm: some View {
    Section(t("password", "Backup password")) {
      SecureField(t("password", "Backup password"), text: $password)
      if plan != nil {
        SecureField(t("repeat", "Confirm password"), text: $repeated)
        Button(t("generate", "Generate encrypted backup"), action: generate)
          .disabled(password.count < 8 || password != repeated || task != nil)
      } else {
        Button(restoring ? t("restore_preview", "Unlock restore preview") : t("verify", "Verify without restoring"), action: verify)
          .disabled(verificationInput?.passwordAllowed(password) != true || task != nil)
      }
    }
  }

  private func restoreSection(_ preview: GalaxySSIHealthPortableBackup.RestorePreview) -> some View {
    Section(t("restore_preview", "Unlock restore preview")) {
      Text(t("restore_owner_review", "Restore to my current profile. Local versions are kept unless selected for replacement."))
      Text(String(format: t("restore_counts", "%lld new measurements · %lld duplicates · %lld conflicts"),
                  Int64(preview.readings), Int64(preview.duplicates), Int64(preview.conflicts.count)))
      Text(String(format: t("restore_files", "%lld original files · %lld tables · %lld missing sources"),
                  Int64(preview.originals), Int64(preview.tables), Int64(preview.missing)))
      if preview.newLinks + preview.reusedLinks + preview.skippedLinks > 0 {
        Text(String(format: t("restore_source_links", "Secondary links: %lld new, %lld already present, %lld skipped"),
                    Int64(preview.newLinks), Int64(preview.reusedLinks), Int64(preview.skippedLinks)))
      }
      ForEach(preview.conflicts.prefix(shownConflicts)) { conflict in
        DisclosureGroup(conflict.backup.metric.title(language: language)) {
          conflictVersion(t("restore_local", "Local version"), reading: conflict.local)
          conflictVersion(t("restore_backup_version", "Backup version"), reading: conflict.backup)
          if let restriction = conflict.restriction {
            Text(restrictionText(restriction)).foregroundColor(.secondary)
          } else {
            Toggle(t("restore_use_backup", "Use backup version"), isOn: Binding(
              get: { replacements.contains(conflict.id) }, set: { selected in
                acknowledged = false
                if selected { replacements.insert(conflict.id) } else { replacements.remove(conflict.id) }
              }))
          }
        }
      }
      if preview.conflicts.count > shownConflicts {
        Button(t("more_conflicts", "Show more conflicts")) { shownConflicts += 30 }
      }
      if preview.hasChanges || !replacements.isEmpty {
        if !replacements.isEmpty {
          Text(String(format: t("restore_replace_count", "%lld new revisions selected"), Int64(replacements.count)))
        }
        Toggle(t("restore_consent", "I reviewed the changes"), isOn: $acknowledged)
        Button(t("restore", "Restore to this device"), action: restore).disabled(!acknowledged || task != nil)
      }
    }
  }

  private func conflictVersion(_ title: String, reading: GalaxySSIHealthReading) -> some View {
    VStack(alignment: .leading, spacing: 4) {
      Text(title).font(.subheadline.weight(.semibold))
      if reading.deleted {
        Text(t("restore_deleted", "Deleted locally"))
      } else {
        let value = reading.reported?.raw ?? reading.value?.formatted() ?? ""
        let diastolic = reading.diastolic.map { "/" + $0.formatted() } ?? ""
        Text(value + diastolic + " " + reading.unit)
        if let pulse = reading.pulse { Text(pulse.formatted() + " bpm") }
        Text(reading.measuredAt, format: .dateTime)
        if !reading.conditions.isEmpty { Text(reading.conditions) }
        if !reading.notes.isEmpty { Text(reading.notes) }
        if let reference = reading.referenceInterval, !reference.isEmpty { Text(reference) }
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
  }

  private func restrictionText(_ restriction: GalaxySSIHealthPortableBackup.RestoreConflict.Restriction) -> String {
    switch restriction {
    case .deleted: return t("restore_deleted", "Deleted locally")
    case .source: return t("restore_source_mismatch", "Source differs or cannot be verified")
    case .draft: return t("restore_pending_edit", "An unfinished local edit exists")
    case .ambiguous: return t("restore_ambiguous", "Another local measurement matches this version")
    case .revisionLimit: return t("restore_revision_limit", "This record cannot accept another revision")
    }
  }

  private func stats(_ value: GalaxySSIHealthPortableBackup.Summary) -> some View {
    Group {
      Text(String(format: t("readings", "%lld confirmed measurements"), Int64(value.readings)))
      Text(String(format: t("originals", "%lld image or PDF originals"), Int64(value.originals)))
      Text(String(format: t("tables", "%lld table originals"), Int64(value.tables)))
      Text(String(format: t("links", "%lld measurement source links"), Int64(value.links)))
      if value.secondaryLinks > 0 {
        Text(String(format: t("secondary_links", "%lld secondary source links"), Int64(value.secondaryLinks)))
      }
      if let start = value.start, let end = value.end {
        Text(start.formatted(date: .abbreviated, time: .omitted) + " – " + end.formatted(date: .abbreviated, time: .omitted))
      }
      Text(ByteCountFormatter.string(fromByteCount: Int64(value.estimatedBytes), countStyle: .file))
        .foregroundColor(.secondary)
      if value.missing > 0 {
        Text(String(format: t("incomplete", "Incomplete: %lld missing originals or source links"), Int64(value.missing)))
          .foregroundColor(.orange)
      }
    }
  }

  private func preview() {
    guard visible, scene == .active else { return }
    reset()
    do { plan = try GalaxySSIHealthPortableBackup.plan(records: records, originals: originals) }
    catch { self.error = true }
  }

  private func generate() {
    guard visible, scene == .active, task == nil, let plan, password == repeated else { return }
    do {
      let scope = try GalaxySSIHealthPortableBackup.freezeGeneration(plan, records: records, originals: originals)
      let (bytes, summary) = try GalaxySSIHealthPortableBackup.prepare(plan, records: records, originals: originals)
      try GalaxySSIHealthPortableBackup.validateGeneration(scope, records: records, originals: originals)
      generationScope = scope
      generationRequest = try history.beginGeneration()
      entries = try history.entries()
      run { [secret = password] in
        .created(try GalaxySSIHealthPortableBackup.seal(bytes, password: secret), summary)
      }
    } catch {
      if let generationRequest { GalaxySSIHealthBackupOperation.release(generationRequest) }
      generationRequest = nil
      password = ""; repeated = ""; self.error = true
    }
  }

  private func verify() {
    guard visible, scene == .active, task == nil, let verificationInput else { return }
    run { [secret = password, restoring] in
      switch verificationInput {
      case .legacy(let data):
        if restoring { return .unlocked(try GalaxySSIHealthPortableBackup.unlock(data, password: secret)) }
        return .verified(try GalaxySSIHealthPortableBackup.verify(data, password: secret))
      case .android(let source):
        guard !restoring else { throw GalaxySSIHealthAndroidBackup.Failure.format }
        return .androidVerified(try source.verify(password: secret))
      }
    }
  }

  private func restore() {
    guard visible, scene == .active, task == nil, acknowledged, let restoreInput, let restorePreview else { return }
    do {
      let previousReceipts = try records.load().restoreReceipts ?? []
      let result = try GalaxySSIHealthPortableBackup.restore(restoreInput, expected: restorePreview, records: records,
                                                            originals: originals, replacing: replacements)
      let receipt = (try? records.load())?.restoreHistory?.first { !previousReceipts.contains($0.id) }
      reset()
      latestRestoreReceipt = receipt
      restored = result.originalsReady
      pendingRestore = result.originalsReady ? nil : result
    } catch {
      reset()
      restoring = true
      self.error = true
    }
  }

  private func resumeRestore() {
    guard scene == .active, task == nil, let pendingRestore else { return }
    do {
      try GalaxySSIHealthPortableBackup.resumeRestore(pendingRestore, records: records, originals: originals)
      self.pendingRestore = nil
      restored = true
      error = false
    } catch { self.error = true }
  }

  private func run(_ work: @escaping @Sendable () throws -> WorkResult) {
    password = ""; repeated = ""; error = false
    let request = UUID(), owner = records.owner, dataset = records.isolatedFile
    token = request
    task = Task {
      let worker = Task.detached(priority: .userInitiated, operation: work)
      do {
        let result = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                           onCancel: { worker.cancel() })
        guard token == request else { return }
        guard visible, scene != .background, records.owner == owner, records.isolatedFile == dataset,
              UIApplication.shared.isProtectedDataAvailable else { reset(); return }
        switch result {
        case .created(let data, let summary):
          guard let generationRequest else { throw GalaxySSIHealthPortableBackup.Failure.stale }
          guard let generationScope else { throw GalaxySSIHealthPortableBackup.Failure.stale }
          try GalaxySSIHealthPortableBackup.validateGeneration(generationScope, records: records, originals: originals)
          try history.publish(data, request: generationRequest)
          entries = try history.entries()
          generated = BackupFile(data: data)
          outcome = summary
        case .verified(let summary): outcome = summary
        case .androidVerified(let summary): androidOutcome = .init(summary: summary, owner: owner, dataset: dataset)
        case .unlocked(let input):
          restorePreview = try GalaxySSIHealthPortableBackup.previewRestore(input, records: records, originals: originals)
          restoreInput = input
        }
        plan = nil
        verificationInput = nil
      } catch {
        guard token == request else { return }
        guard visible, scene != .background, records.owner == owner, records.isolatedFile == dataset,
              UIApplication.shared.isProtectedDataAvailable else { reset(); return }
        if generationID != nil {
          if let generationRequest { GalaxySSIHealthBackupOperation.release(generationRequest) }
          try? history.recover()
          if let refreshed = try? history.entries() { entries = refreshed }
        }
        self.error = true
      }
      task = nil
    }
  }

  private func reset() {
    clearSavePresentation()
    savePreparing = false
    inputRequest = nil; choosing = false
    if let generationRequest { GalaxySSIHealthBackupOperation.release(generationRequest) }
    if generationID != nil, task != nil, saveAttempt == nil {
      try? history.recover()
      if let refreshed = try? history.entries() { entries = refreshed }
    }
    generationRequest = nil
    generationScope = nil
    task?.cancel(); task = nil; token = nil
    password = ""; repeated = ""
    plan = nil; verificationInput = nil; generated = nil; outcome = nil; error = false
    androidOutcome = nil; androidRestoreUnsupported = false
    restoring = false; restoreInput = nil; restorePreview = nil; acknowledged = false; restored = false; shownConflicts = 30
    pendingRestore = nil
    replacements = []
    latestRestoreReceipt = nil
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.backup." + key, fallback: fallback, language: language)
  }
}

@MainActor
private struct BackupImportPresenter: View {
  let request: GalaxySSIHealthBackupOperation.InputRequest
  @Binding var choosing: Bool
  let completed: @MainActor (GalaxySSIHealthBackupOperation.InputRequest, Result<URL, Error>) -> Void

  var body: some View {
    Color.clear.frame(width: 0, height: 0)
      .fileImporter(isPresented: $choosing, allowedContentTypes: [.data]) { result in
        completed(request, result)
      }
  }
}

@MainActor
private struct BackupSavePresenter: View {
  let attempt: GalaxySSIHealthBackupOperation.Request
  let document: BackupFile
  @Binding var exporting: Bool
  let completed: @MainActor (GalaxySSIHealthBackupOperation.Request, Result<URL, Error>) -> Void

  var body: some View {
    Color.clear.frame(width: 0, height: 0)
      .fileExporter(isPresented: $exporting, document: document, contentType: .data,
                    defaultFilename: "GalaxySSI-Health.galaxyhealth") { result in
        completed(attempt, result)
      }
  }
}

private struct BackupFile: FileDocument {
  static var readableContentTypes: [UTType] { [.data] }
  let data: Data

  init(data: Data) { self.data = data }
  init(configuration: ReadConfiguration) throws {
    guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
    self.data = data
  }
  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}
