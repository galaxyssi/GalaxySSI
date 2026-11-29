import CoreGraphics
import CryptoKit
import Darwin
import Foundation
import ImageIO
import UniformTypeIdentifiers

@MainActor
struct GalaxySSIHealthOriginalStore {
  enum Kind: String, Codable, CaseIterable, Sendable {
    case image, pdf, structured
    var isReport: Bool { self == .image || self == .pdf }
  }
  enum Acquisition: String, Codable, Sendable { case camera, uploaded }
  struct Original: Codable, Equatable, Identifiable, Sendable {
    let id: UUID
    let name: String
    let kind: Kind
    let fileExtension: String
    let importedAt: Date
    let bytes: Int
    let sha256: String
    var acquisition: Acquisition?

    var entryPath: String { "originals/" + id.uuidString.lowercased() + "." + fileExtension }
  }

  struct Listing {
    let originals: [Original]
    let unavailable: Int
    var removed: [Original] = []
    var pendingRemovals: Set<UUID> = []
    var unavailableOriginals: [Original] = []
  }

  struct Index: Codable, Equatable {
    var originals: [UUID: Original] = [:]
    var unreadableLegacy: Set<UUID> = []
    var removals = RemovalLedger()

    mutating func include(_ original: Original) throws {
      guard !removals.pending.contains(original.id) else { throw Failure.stale }
      if let previous = originals[original.id], previous != original { throw Failure.stale }
      originals[original.id] = original
      unreadableLegacy.remove(original.id)
      removals.metadata.removeAll { $0.id == original.id }
    }

    mutating func remove(_ ids: Set<UUID>) {
      for id in ids { originals.removeValue(forKey: id); unreadableLegacy.remove(id) }
    }
  }

  struct RemovalPreview: Identifiable, Equatable {
    struct Link: Equatable { let record: UUID; let revision: Int }
    let original: Original
    let links: [Link]
    let secondary: [GalaxySSIHealthReportReview.Evidence]
    var id: UUID { original.id }
  }

  struct RemovalAudit: Codable, Identifiable, Equatable {
    var id = UUID()
    let at: Date
    let linkedMeasurements: Int
  }

  enum RemovalOutcome { case removed, pendingCleanup }

  struct RemovalLedger: Codable, Equatable {
    var metadata: [Original] = []
    var pending: Set<UUID> = []
    var audit: [RemovalAudit] = []
  }

  struct ExportAttempt: Codable, Identifiable, Sendable {
    enum Outcome: String, Codable, Sendable { case prepared, verified, unverified }
    let id: UUID
    let at: Date
    let originals: [Original]
    let bytes: Int
    let sha256: String
    var outcome: Outcome
    var latestSave: GalaxySSIHealthOriginalExportSave.Receipt?
    var lastVerifiedAt: Date?
  }

  struct ScopedExport: Sendable {
    let file: URL
    let bytes: Int
    let sha256: String
    fileprivate let key: SymmetricKey
    fileprivate let binding: Data

    func read() throws -> Data {
      let handle = try FileHandle(forReadingFrom: file)
      defer { try? handle.close() }
      guard let sealed = try handle.read(upToCount: bytes + 29), sealed.count == bytes + 28 else {
        throw Failure.invalid
      }
      let data = try AES.GCM.open(AES.GCM.SealedBox(combined: sealed), using: key, authenticating: binding)
      guard data.count == bytes, GalaxySSIHealthOriginalStore.digest(data) == sha256 else { throw Failure.invalid }
      return data
    }

    func discard() { try? FileManager.default.removeItem(at: file) }
  }

  enum Failure: Error { case invalid, limit, stale, restoreBusy }

  final class RestoreLease {
    fileprivate let directory: URL
    fileprivate var held = true
    fileprivate var originalIndex: Index?

    fileprivate init(directory: URL) { self.directory = directory }
  }

  struct SingleSaveReceipt: Codable {
    let at: Date
    let kind: Kind
    let bytes: Int
    let verified: Bool
  }

  nonisolated static let maximumFileBytes = 16 * 1024 * 1024
  nonisolated static let maximumStructuredFileBytes = 64 * 1024 * 1024
  nonisolated static func maximumBytes(for kind: Kind) -> Int {
    kind == .structured ? maximumStructuredFileBytes : maximumFileBytes
  }
  private static let maximumZIPBytes = 64 * 1024 * 1024
  private nonisolated static let maximumHeaderBytes = 4_096
  static let indexChanged = Notification.Name("galaxyssi.health.originals.index.changed")
  let owner: String
  let secrets: GalaxySSISecretStore
  var fixtureDirectory: URL? = nil
  var restoreRecordsFile: URL? = nil

  private var indexRecords: GalaxySSIHealthRecords {
    .init(owner: owner, secrets: secrets,
          isolatedFile: restoreRecordsFile ?? fixtureDirectory?.appendingPathComponent("original-record-index"))
  }

  func originalSearchReader() throws -> GalaxySSIHealthDataFiles.Reader {
    try indexRecords.dataFilesReader()
  }

  func importFile(_ url: URL) throws {
    try store(readImport(url, allowsStructured: true), name: url.lastPathComponent)
  }

  struct ImportInput: Sendable {
    let data: Data
    let name: String
    fileprivate let kind: Kind
    fileprivate let fileExtension: String
    fileprivate let sha256: String
    fileprivate init(data: Data, name: String, kind: Kind, fileExtension: String, sha256: String) {
      self.data = data; self.name = name; self.kind = kind; self.fileExtension = fileExtension; self.sha256 = sha256
    }
  }

  nonisolated static func prepareImportInput(_ data: Data, name: String) throws -> ImportInput {
    try Task.checkCancellation()
    guard !data.isEmpty, data.count <= maximumStructuredFileBytes else { throw Failure.limit }
    let (kind, ext) = try format(of: data, fileExtension: URL(fileURLWithPath: name).pathExtension.lowercased())
    guard data.count <= maximumBytes(for: kind) else { throw Failure.limit }
    let hash = digest(data)
    try Task.checkCancellation()
    return .init(data: data, name: name, kind: kind, fileExtension: ext, sha256: hash)
  }

  struct ImportPlan: Sendable {
    fileprivate let input: ImportInput
    fileprivate let original: Original
    fileprivate let existing: Original?
    fileprivate let owner: String
    fileprivate let dataset: URL?
    fileprivate let root: URL
    fileprivate let key: SymmetricKey
    fileprivate let artifact: GalaxySSIHealthOriginalImportArtifact

    func prepare() throws -> PreparedImport {
      try Task.checkCancellation()
      let current = root.appendingPathComponent(original.id.uuidString)
      let before = try GalaxySSIHealthOriginalImportArtifact.optionalStamp(current)
      guard existing != nil || before == nil else { throw Failure.stale }
      var reused = false
      if existing != nil {
        do {
          let handle = try FileHandle(forReadingFrom: current)
          defer { try? handle.close() }
          guard try GalaxySSIHealthOriginalStore.readHeader(handle, id: original.id, key: key, owner: owner) == original
          else { throw Failure.stale }
          _ = try GalaxySSIHealthOriginalStore.verifiedPayload(handle, original: original, key: key, owner: owner)
          reused = true
        } catch is CancellationError { throw CancellationError() }
        catch { /* An unchanged unavailable duplicate is repaired using the selected source bytes. */ }
      }
      try Task.checkCancellation()
      let after = try GalaxySSIHealthOriginalImportArtifact.optionalStamp(current)
      guard before == after else { throw Failure.stale }
      if reused {
        guard after != nil else { throw Failure.stale }
        return result(reused: true, previous: after, sealed: nil)
      }
      try GalaxySSIHealthOriginalStore.validateRestoreOriginal(original, data: input.data)
      try Task.checkCancellation()
      try GalaxySSIHealthOriginalStore.writeOriginal(original, data: input.data, to: artifact.file, key: key, owner: owner)
      let handle = try FileHandle(forReadingFrom: artifact.file)
      defer { try? handle.close() }
      guard try GalaxySSIHealthOriginalStore.readHeader(handle, id: original.id, key: key, owner: owner) == original
      else { throw Failure.invalid }
      _ = try GalaxySSIHealthOriginalStore.verifiedPayload(handle, original: original, key: key, owner: owner)
      let sealed = try GalaxySSIHealthOriginalImportArtifact.stamp(artifact.file)
      try Task.checkCancellation()
      return result(reused: false, previous: after, sealed: sealed)
    }

    private func result(reused: Bool, previous: GalaxySSIHealthOriginalImportArtifact.Stamp?,
                        sealed: GalaxySSIHealthOriginalImportArtifact.Stamp?) -> PreparedImport {
      .init(original: original, existing: existing, owner: owner, dataset: dataset, root: root,
            artifact: artifact, reused: reused, previous: previous, sealed: sealed)
    }
  }

  struct PreparedImport: Sendable {
    fileprivate let original: Original
    fileprivate let existing: Original?
    fileprivate let owner: String
    fileprivate let dataset: URL?
    fileprivate let root: URL
    fileprivate let artifact: GalaxySSIHealthOriginalImportArtifact
    fileprivate let reused: Bool
    fileprivate let previous: GalaxySSIHealthOriginalImportArtifact.Stamp?
    fileprivate let sealed: GalaxySSIHealthOriginalImportArtifact.Stamp?
    func discard() { artifact.discard() }
  }

  enum ImportOutcome { case stored, reused, pendingFiles }

  func planImport(_ input: ImportInput) throws -> ImportPlan {
    try Task.checkCancellation()
    return try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      let root = try directory()
      GalaxySSIHealthOriginalImportArtifact.cleanup(in: root)
      let listing = try list(lease: lease)
      let indexed = listing.originals + listing.unavailableOriginals
      let existing = indexed.first { $0.sha256 == input.sha256 }
      if existing == nil {
        guard listing.originals.count + listing.unavailable < 500,
              indexed.reduce(input.data.count, { $0 + $1.bytes }) <= 512 * 1024 * 1024 else { throw Failure.limit }
      }
      let original = existing ?? Original(id: UUID(), name: String(input.name.prefix(180)), kind: input.kind,
        fileExtension: input.fileExtension, importedAt: Date(), bytes: input.data.count, sha256: input.sha256, acquisition: .uploaded)
      return .init(input: input, original: original, existing: existing, owner: owner, dataset: restoreRecordsFile,
                   root: root, key: try key(create: true), artifact: try .make(in: root))
    }
  }

  func commitImport(_ prepared: PreparedImport) throws -> ImportOutcome {
    try Task.checkCancellation()
    let outcome = try withRestoreLease { lease -> ImportOutcome in
      guard prepared.owner == owner, prepared.dataset == restoreRecordsFile, prepared.root == (try directory())
      else { throw Failure.stale }
      try reconcileRestores(lease: lease)
      let listing = try list(lease: lease), item = prepared.original
      let indexed = listing.originals + listing.unavailableOriginals
      if let existing = prepared.existing {
        guard item == existing, indexed.contains(existing) else { throw Failure.stale }
      } else {
        guard !indexed.contains(where: { $0.id == item.id || $0.sha256 == item.sha256 }),
              listing.originals.count + listing.unavailable < 500,
              indexed.reduce(item.bytes, { $0 + $1.bytes }) <= 512 * 1024 * 1024 else { throw Failure.stale }
      }
      let destination = try url(item.id)
      guard try GalaxySSIHealthOriginalImportArtifact.optionalStamp(destination) == prepared.previous
      else { throw Failure.stale }
      let candidate = prepared.reused ? destination : prepared.artifact.file
      if !prepared.reused {
        guard prepared.sealed != nil, try GalaxySSIHealthOriginalImportArtifact.stamp(candidate) == prepared.sealed
        else { throw Failure.stale }
      }
      let handle = try FileHandle(forReadingFrom: candidate)
      defer { try? handle.close() }
      guard try readHeader(handle, id: item.id, key: key(create: false)) == item else { throw Failure.stale }
      let records = indexRecords
      var archive = try records.load()
      let promoted = archive.reviewOnlyReportOriginals?.remove(item.id) != nil
      if prepared.reused {
        if promoted { try records.persistQuickReport(archive) }
        return .reused
      }
      let receipt = UUID(), folder = try restoreRoot().appendingPathComponent(receipt.uuidString, isDirectory: true)
      try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
        attributes: [.protectionKey: FileProtectionType.complete])
      let staged = folder.appendingPathComponent(item.id.uuidString)
      try FileManager.default.moveItem(at: candidate, to: staged)
      do { try records.commitRestore(archive, receipt: receipt, originals: [item], notify: false) }
      catch {
        if (try? records.load().restoreReceipts?.contains(receipt)) == true { return .pendingFiles }
        throw error
      }
      do { try Self.promoteVerifiedFile(staged, to: destination) }
      catch { return .pendingFiles }
      try? FileManager.default.removeItem(at: folder)
      return .stored
    }
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    return outcome
  }

  func storeReportImage(_ data: Data, name: String, retainOriginal: Bool, batchID: UUID? = nil,
      modelFirst: Bool = false) throws -> GalaxySSIHealthRecognitionJobs.Job {
    guard try Self.format(of: data).0 == .image else { throw Failure.invalid }
    var chosen: GalaxySSIHealthRecognitionJobs.Job?
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      try store(data, name: name, acquisition: .uploaded, lease: lease, reportUpdate: true, updateDraft: { archive, original in
        var temporary = archive.reviewOnlyReportOriginals ?? []
        if retainOriginal { temporary.remove(original.id) }
        else if archive.originalIndex?.originals[original.id] == nil { temporary.insert(original.id) }
        archive.reviewOnlyReportOriginals = temporary
        var jobs = archive.recognitionJobs ?? []
        if let job = jobs.first(where: { $0.original == original && [.queued, .running, .interrupted].contains($0.phase) &&
          $0.captureSource?.mode != .device && $0.reportVision == nil && $0.reportBatchID == batchID &&
          ($0.reportModelFirst == true) == modelFirst }) {
          chosen = job; return
        }
        guard jobs.count < GalaxySSIHealthRecognitionJobs.maximumJobs else { throw Failure.limit }
        var job = GalaxySSIHealthRecognitionJobs.Job(original: original, addedAt: Date(), pageCount: 1)
        job.reportBatchID = batchID; job.reportModelFirst = modelFirst
        jobs.insert(job, at: 0); archive.recognitionJobs = jobs; chosen = job
      })
    }
    guard let chosen else { throw Failure.invalid }
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    NotificationCenter.default.post(name: GalaxySSIHealthRecords.recordsChanged, object: owner)
    return chosen
  }

  func storeSelectedPDF(_ data: Data, name: String, retainOriginal: Bool) throws -> Original {
    guard try Self.format(of: data).0 == .pdf else { throw Failure.invalid }
    var selected: Original?
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      try store(data, name: name, acquisition: .uploaded, lease: lease, reportUpdate: true, updateDraft: { archive, original in
        selected = original
        var temporary = archive.reviewOnlyReportOriginals ?? []
        if retainOriginal { temporary.remove(original.id) }
        else if archive.originalIndex?.originals[original.id] == nil { temporary.insert(original.id) }
        archive.reviewOnlyReportOriginals = temporary
      })
    }
    guard let selected else { throw Failure.invalid }
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    return selected
  }

  func releaseCompletedQuickReportOriginals() {
    let records = indexRecords
    guard let archive = try? records.load(), let jobs = archive.recognitionJobs else { return }
    for job in jobs where archive.reviewOnlyReportOriginals?.contains(job.original.id) == true {
      do {
        let ledger = try reconcileRemovals()
        if ledger.metadata.contains(job.original), !ledger.pending.contains(job.original.id) {
          try records.forgetReleasedQuickReportOriginal(job.original.id)
          continue
        }
        guard try records.markQuickReportRelease(job: job.id, original: job.original.id) else { continue }
        let preview = try previewRemoval(job.original)
        _ = try remove(preview)
        let final = try loadRemovals()
        if !final.pending.contains(job.original.id) { try records.forgetReleasedQuickReportOriginal(job.original.id) }
      } catch { /* Keep incomplete or still-in-use originals available for the next review. */ }
    }
  }

  private func readImport(_ url: URL, allowsStructured: Bool = false) throws -> Data {
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    let input = try FileHandle(forReadingFrom: url)
    defer { try? input.close() }
    let budget = allowsStructured && GalaxySSIHealthStructuredOriginal.extensions.contains(url.pathExtension.lowercased())
      ? Self.maximumStructuredFileBytes : Self.maximumFileBytes
    let data = try input.read(upToCount: budget + 1) ?? Data()
    guard data.count <= budget else { throw Failure.limit }
    return data
  }

  func repairRecognitionOriginal(_ original: Original, from url: URL) throws {
    try repairRecognitionOriginal(original, data: readImport(url))
  }

  func repairRecognitionOriginal(_ original: Original, data: Data) throws {
    try Self.validateRestoreOriginal(original, data: data)
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      let ledger = try loadRemovals()
      guard !ledger.pending.contains(original.id), !ledger.metadata.contains(where: { $0.id == original.id })
      else { throw Failure.stale }
      let destination = try url(original.id)
      if let existing = try list(lease: lease).originals.first(where: { $0.id == original.id }) {
        guard existing == original else { throw Failure.stale }
        if (try? read(existing, lease: lease)) != nil { return }
      }
      try writeOriginal(original, data: data, to: destination)
    }
  }

  func store(_ data: Data, name: String, acquisition: Acquisition = .uploaded) throws {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      try store(data, name: name, acquisition: acquisition, lease: lease)
    }
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
  }

  func storePhotoCapturePage(_ data: Data, name: String, acquisition: Acquisition,
                             mode: GalaxySSIHealthPhotoDraft.Mode, expected: UUID?, replacing page: UUID?,
                             paper: GalaxySSIHealthPhotoDraft.PaperHint? = nil,
                             hints: [GalaxySSIHealthPhotoDraft.Hint], retainOriginal: Bool? = nil) throws {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      try store(data, name: name, acquisition: acquisition, lease: lease, draftVersion: expected,
        preserveReviewOnly: true,
        updateDraft: { archive, original in
          guard archive.photoCaptureDraft?.version == expected else { throw GalaxySSIHealthRecords.Failure.stale }
          var batch = archive.photoCaptureDraft ?? .init(mode: mode,
            retainOriginal: retainOriginal ?? archive.keepsNewImportOriginals)
          guard batch.mode == mode, retainOriginal.map({ $0 == batch.keepsOriginals }) != false
          else { throw GalaxySSIHealthRecords.Failure.stale }
          try batch.install(original, hints: hints, replacing: page, paper: paper)
          var temporary = archive.reviewOnlyReportOriginals ?? []
          if batch.keepsOriginals {
            temporary.remove(original.id)
            archive.photoReviewOriginals?.removeValue(forKey: original.id)
          } else if temporary.contains(original.id) || archive.originalIndex?.originals[original.id] == nil {
            temporary.insert(original.id)
            var photos = archive.photoReviewOriginals ?? [:]
            photos[original.id] = original
            archive.photoReviewOriginals = photos
          }
          archive.reviewOnlyReportOriginals = temporary
          archive.photoCaptureDraft = batch
        })
    }
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    NotificationCenter.default.post(name: GalaxySSIHealthRecords.recordsChanged, object: owner)
  }

  func releaseUnusedPhotoOriginals() {
    let records = indexRecords
    let candidates = (try? records.load())?.photoReviewOriginals ?? [:]
    var changed = false
    for (id, original) in candidates {
      do {
        try withRestoreLease { lease in
          try reconcileRestores(lease: lease)
          var archive = try records.load()
          guard id == original.id, original.kind == .image,
                archive.photoReviewOriginals?[id] == original else { return }
          if archive.reviewOnlyReportOriginals?.contains(id) != true {
            archive.photoReviewOriginals?.removeValue(forKey: id)
            try records.persistPhotoCaptureDraft(archive, expected: archive.photoCaptureDraft?.version)
            changed = true
            return
          }
          let ledger = try reconcileRemovals()
          if ledger.metadata.contains(original), !ledger.pending.contains(id) {
            try records.forgetReleasedQuickReportOriginal(id)
            changed = true
            return
          }
          guard try records.canReleaseReviewOriginal(id, in: archive) else { return }
          let preview = try previewRemoval(original, lease: lease)
          _ = try remove(preview, lease: lease)
          changed = true
          let final = try loadRemovals()
          if !final.pending.contains(id) {
            try records.forgetReleasedQuickReportOriginal(id)
          }
        }
      } catch { /* Keep exact temporary sources for a later cleanup attempt. */ }
    }
    if changed {
      NotificationCenter.default.post(name: Self.indexChanged, object: owner)
      NotificationCenter.default.post(name: GalaxySSIHealthRecords.reviewInputsChanged, object: owner)
    }
  }

  private func store(_ data: Data, name: String, acquisition: Acquisition, lease: RestoreLease,
                     draftVersion: UUID? = nil,
                     reportUpdate: Bool = false,
                     preserveReviewOnly: Bool = false,
                     updateDraft: ((inout GalaxySSIHealthRecords.Archive, Original) throws -> Void)? = nil) throws {
    guard !data.isEmpty, data.count <= Self.maximumStructuredFileBytes else { throw Failure.limit }
    let (kind, fileExtension) = try Self.format(of: data, fileExtension: URL(fileURLWithPath: name).pathExtension.lowercased())
    guard data.count <= Self.maximumBytes(for: kind) else { throw Failure.limit }
    let listing = try list(lease: lease)
    let digest = Self.digest(data)
    let indexed = listing.originals + listing.unavailableOriginals
    let item: Original
    if let existing = indexed.first(where: { $0.sha256 == digest }) {
      if (try? read(existing, lease: lease)) != nil {
        if updateDraft != nil || !reportUpdate {
          let records = indexRecords
          var archive = try records.load()
          let promoted = !reportUpdate && !preserveReviewOnly && archive.reviewOnlyReportOriginals?.remove(existing.id) != nil
          try updateDraft?(&archive, existing)
          if reportUpdate || (updateDraft == nil && promoted) { try records.persistQuickReport(archive) }
          else if updateDraft != nil { try records.persistPhotoCaptureDraft(archive, expected: draftVersion) }
        }
        return
      }
      item = existing
    } else {
      guard listing.originals.count + listing.unavailable < 500,
            indexed.reduce(data.count, { $0 + $1.bytes }) <= 512 * 1024 * 1024
      else { throw Failure.limit }
      item = Original(id: UUID(), name: String(name.prefix(180)), kind: kind, fileExtension: fileExtension,
                      importedAt: Date(), bytes: data.count, sha256: digest, acquisition: acquisition)
    }
    let records = indexRecords
    var archive = try records.load()
    if !reportUpdate && !preserveReviewOnly { archive.reviewOnlyReportOriginals?.remove(item.id) }
    try updateDraft?(&archive, item)
    let receipt = UUID()
    do {
      try stageRestore([(item, data)], receipt: receipt, lease: lease)
      try records.commitRestore(archive, receipt: receipt, originals: [item], notify: false)
    } catch {
      try? reconcileRestores(lease: lease)
      throw error
    }
    try? reconcileRestores(lease: lease)
  }

  private nonisolated static func format(of data: Data, fileExtension: String = "") throws -> (Kind, String) {
    if data.starts(with: Data("%PDF-".utf8)),
       let provider = CGDataProvider(data: data as CFData),
       let pdf = CGPDFDocument(provider), pdf.numberOfPages > 0 || (pdf.isEncrypted && !pdf.isUnlocked) {
      return (.pdf, "pdf")
    } else if let image = CGImageSourceCreateWithData(data as CFData, nil), CGImageSourceGetCount(image) > 0,
              let type = CGImageSourceGetType(image), let ext = UTType(type as String)?.preferredFilenameExtension,
              !ext.isEmpty, ext.utf8.count <= 8,
              ext.utf8.allSatisfy({ (48...57).contains($0) || (97...122).contains($0) }) {
      return (.image, ext)
    } else if GalaxySSIHealthStructuredOriginal.extensions.contains(fileExtension) {
      // A declared document type is not a promise that its preview can parse it.
      return (.structured, fileExtension)
    } else { throw Failure.invalid }
  }

  nonisolated static func validateRestoreOriginal(_ item: Original, data: Data) throws {
    guard (1...Self.maximumBytes(for: item.kind)).contains(data.count) else { throw Failure.limit }
    let (kind, ext) = try format(of: data, fileExtension: item.fileExtension)
    guard item.kind == kind, item.fileExtension == ext, item.bytes == data.count,
          item.sha256 == digest(data) else { throw Failure.invalid }
  }

  private func writeOriginal(_ item: Original, data: Data, to destination: URL) throws {
    try Self.writeOriginal(item, data: data, to: destination, key: key(create: true), owner: owner)
  }

  private nonisolated static func writeOriginal(_ item: Original, data: Data, to destination: URL,
                                               key: SymmetricKey, owner: String) throws {
    guard let header = try AES.GCM.seal(JSONEncoder().encode(item), using: key,
                                       authenticating: binding(owner: owner, item.id, "header")).combined,
          header.count <= Self.maximumHeaderBytes,
          let payload = try AES.GCM.seal(data, using: key, authenticating: binding(owner: owner, item.id, item.sha256)).combined
    else { throw Failure.invalid }
    var length = UInt32(header.count).bigEndian
    var file = withUnsafeBytes(of: &length) { Data($0) }
    file.append(header)
    file.append(payload)
    try file.write(to: destination, options: [.atomic, .completeFileProtection])
  }

  func stageRestore(_ files: [(Original, Data)], receipt: UUID, lease: RestoreLease) throws {
    try check(lease)
    guard !files.isEmpty else { return }
    guard Set(files.map { $0.0.id }).count == files.count else { throw Failure.invalid }
    for (item, bytes) in files { try Self.validateRestoreOriginal(item, data: bytes) }
    let folder = try restoreRoot().appendingPathComponent(receipt.uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.complete])
    for (item, bytes) in files {
      try writeOriginal(item, data: bytes, to: folder.appendingPathComponent(item.id.uuidString))
    }
  }

  private func restoreRoot() throws -> URL {
    try directory().appendingPathComponent("restore-staging", isDirectory: true)
  }

  func withRestoreLease<T>(_ operation: (RestoreLease) throws -> T) throws -> T {
    let directory = try directory()
    let lock = directory.appendingPathComponent("restore.lock")
    let descriptor = try lock.withUnsafeFileSystemRepresentation { path in
      guard let path else { throw Failure.invalid }
      let fd = Darwin.open(path, O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, mode_t(0o600))
      guard fd >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
      return fd
    }
    defer { _ = Darwin.close(descriptor) }
    while Darwin.flock(descriptor, LOCK_EX | LOCK_NB) != 0 {
      let code = errno
      if code == EINTR { continue }
      if code == EWOULDBLOCK || code == EAGAIN { throw Failure.restoreBusy }
      throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
    }
    let lease = RestoreLease(directory: directory)
    defer { lease.held = false }
    return try operation(lease)
  }

  private func check(_ lease: RestoreLease) throws {
    guard lease.held, lease.directory == (try directory()) else { throw Failure.stale }
  }

  func containsRestoreID(_ id: UUID, lease: RestoreLease) throws -> Bool {
    let index = try ensureIndex(lease: lease)
    if index.removals.pending.contains(id) || index.originals[id] != nil || index.unreadableLegacy.contains(id) { return true }
    return FileManager.default.fileExists(atPath: try url(id).path)
  }

  func reconcileRestores(lease: RestoreLease) throws {
    try check(lease)
    lease.originalIndex = nil
    let ledger = try reconcileRemovals()
    let removed = Set(ledger.metadata.map(\.id)).union(ledger.pending)
    let fm = FileManager.default
    let root = try restoreRoot()
    guard fm.fileExists(atPath: root.path) else { return }
    let folders = try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey])
    guard !folders.isEmpty else { return }
    let archive = try indexRecords.load()
    let receipts = archive.restoreReceipts ?? []
    for folder in folders {
      guard let receipt = UUID(uuidString: folder.lastPathComponent) else { continue }
      let attributes = try folder.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
      guard attributes.isDirectory == true, attributes.isSymbolicLink != true else { continue }
      if receipts.contains(receipt) {
        let entries = try fm.contentsOfDirectory(at: folder,
          includingPropertiesForKeys: [.isRegularFileKey, .isSymbolicLinkKey])
        for entry in entries {
          guard let id = UUID(uuidString: entry.lastPathComponent), !ledger.pending.contains(id),
                archive.originalIndex == nil || !removed.contains(id) else { continue }
          let expected = archive.originalIndex?.originals[id]
          guard archive.originalIndex == nil || expected != nil else { continue }
          try promoteRestoreFile(entry, id: id, expected: expected)
        }
      }
      try fm.removeItem(at: folder)
    }
  }

  private func promoteRestoreFile(_ entry: URL, id: UUID, expected: Original?) throws {
    let attributes = try entry.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
    guard attributes.isRegularFile == true, attributes.isSymbolicLink != true else { throw Failure.invalid }
    let handle = try FileHandle(forReadingFrom: entry)
    defer { try? handle.close() }
    let key = try key(create: false)
    let original = try readHeader(handle, id: id, key: key)
    guard expected == nil || original == expected else { throw Failure.stale }
    _ = try verifiedPayload(handle, original: original, key: key)
    let length = try handle.offset()
    guard length <= UInt64(Self.maximumBytes(for: original.kind) + Self.maximumHeaderBytes + 32) else { throw Failure.invalid }
    try Self.promoteVerifiedFile(entry, to: url(id))
  }

  // Both paths are in the same protected original directory and the caller holds its restore lease.
  private nonisolated static func promoteVerifiedFile(_ source: URL, to destination: URL) throws {
    try FileManager.default.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: source.path)
    try source.withUnsafeFileSystemRepresentation { from in
      try destination.withUnsafeFileSystemRepresentation { to in
        guard let from, let to else { throw Failure.invalid }
        guard Darwin.rename(from, to) == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
      }
    }
  }

  func containsOriginalFile(_ id: UUID) throws -> Bool {
    FileManager.default.fileExists(atPath: try url(id).path)
  }

  func dataFilesDirectory() throws -> URL { try directory() }

  func legacyDataFilesReader(directory: URL) -> LegacyIndexReader {
    .init(directory: directory, owner: owner, key: try? key(create: false))
  }

  struct LegacyIndexReader: Sendable {
    let directory: URL
    let owner: String
    let key: SymmetricKey?

    func read() throws -> Index {
      try Task.checkCancellation()
      let ledger = try GalaxySSIHealthOriginalStore.readLegacyRemovals(
        at: directory.appendingPathComponent("removals-v1"),
        binding: Data("galaxyssi.health.originals.removal.v1:\(owner)".utf8), key: { key })
      let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
      let ids = Set(files.compactMap { UUID(uuidString: $0.lastPathComponent) }).subtracting(ledger.pending)
      var index = Index(removals: ledger)
      if !ids.isEmpty {
        guard let key else { throw Failure.invalid }
        for id in ids {
          try Task.checkCancellation()
          let item: Original?
          do {
            let handle = try FileHandle(forReadingFrom: directory.appendingPathComponent(id.uuidString))
            defer { try? handle.close() }
            item = try GalaxySSIHealthOriginalStore.readHeader(handle, id: id, key: key, owner: owner)
          } catch { item = nil }
          if let item { try index.include(item) } else { index.unreadableLegacy.insert(id) }
        }
      }
      return index
    }
  }

  func indexedOriginal(id: UUID, sha256: String) throws -> Original {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      let index = try ensureIndex(lease: lease)
      guard !index.removals.pending.contains(id), !index.removals.metadata.contains(where: { $0.id == id }),
            let original = index.originals[id], original.sha256 == sha256
      else { throw Failure.stale }
      return original
    }
  }

  func list() throws -> Listing {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      return try list(lease: lease)
    }
  }

  func validateOriginalSelection(_ originals: [Original]) throws {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      let index = try ensureIndex(lease: lease)
      let removed = index.removals.pending.union(index.removals.metadata.map(\.id))
      guard !originals.isEmpty, originals.allSatisfy({
        !removed.contains($0.id) && index.originals[$0.id] == $0
      }) else { throw Failure.stale }
    }
  }

  func list(lease: RestoreLease) throws -> Listing {
    let index = try ensureIndex(lease: lease)
    let ledger = index.removals
    let removed = Set(ledger.metadata.map(\.id)).union(ledger.pending)
    let active = index.originals.values.filter { !removed.contains($0.id) }
      .sorted { ($0.importedAt, $0.id.uuidString) > ($1.importedAt, $1.id.uuidString) }
    var items: [Original] = []
    var unavailable: [Original] = []
    if !active.isEmpty {
      let key = try key(create: false)
      for item in active {
        if (try? withFile(item.id, { try readHeader($0, id: item.id, key: key) })) == item { items.append(item) }
        else { unavailable.append(item) }
      }
    }
    return Listing(originals: items, unavailable: unavailable.count + index.unreadableLegacy.subtracting(removed).count,
                   removed: ledger.metadata, pendingRemovals: ledger.pending, unavailableOriginals: unavailable)
  }

  private func ensureIndex(lease: RestoreLease) throws -> Index {
    try check(lease)
    if let cached = lease.originalIndex { return cached }
    let records = indexRecords
    if let previous = try records.load().originalIndex {
      lease.originalIndex = previous
      return previous
    }
    let index = try legacyDataFilesReader(directory: directory()).read()
    try records.setOriginalIndex(index, expected: nil)
    lease.originalIndex = index
    return index
  }

  func visitOriginals(after cursor: Original?, limit: Int, lease: RestoreLease) throws -> [Original] {
    let index = try ensureIndex(lease: lease)
    let removed = index.removals.pending.union(index.removals.metadata.map(\.id))
    let candidates = index.originals.values.filter { item in
      item.kind.isReport && !removed.contains(item.id) && (cursor.map {
        (item.importedAt, item.id.uuidString) < ($0.importedAt, $0.id.uuidString)
      } ?? true)
    }.sorted { ($0.importedAt, $0.id.uuidString) > ($1.importedAt, $1.id.uuidString) }
    var result: [Original] = []
    for candidate in candidates {
      if let available = try visitOriginal(id: candidate.id, lease: lease) { result.append(available) }
      if result.count == limit { break }
    }
    return result
  }

  func visitOriginal(id: UUID, lease: RestoreLease) throws -> Original? {
    let index = try ensureIndex(lease: lease)
    guard let item = index.originals[id], !index.removals.pending.contains(id),
          !index.removals.metadata.contains(where: { $0.id == id }) else { return nil }
    let key = try key(create: false)
    return (try? withFile(id, { try readHeader($0, id: id, key: key) })) == item ? item : nil
  }

  func structuredPreviewReader(_ original: Original) throws -> StructuredPreviewReader {
    guard original.kind == .structured else { throw Failure.invalid }
    try validateOriginalSelection([original])
    return StructuredPreviewReader(file: try url(original.id), owner: owner,
      key: try key(create: false), original: original)
  }

  struct StructuredPreviewReader: Sendable {
    fileprivate let file: URL
    fileprivate let owner: String
    fileprivate let key: SymmetricKey
    fileprivate let original: Original

    func read() throws -> Data {
      try Task.checkCancellation()
      let handle = try FileHandle(forReadingFrom: file)
      defer { try? handle.close() }
      guard try GalaxySSIHealthOriginalStore.readHeader(handle, id: original.id, key: key, owner: owner) == original
      else { throw Failure.stale }
      try Task.checkCancellation()
      let data = try GalaxySSIHealthOriginalStore.verifiedPayload(handle, original: original, key: key, owner: owner)
      try Task.checkCancellation()
      return data
    }
  }

  func read(_ original: Original) throws -> Data {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      return try read(original, lease: lease)
    }
  }

  func read(_ original: Original, lease: RestoreLease) throws -> Data {
    try check(lease)
    guard try ensureIndex(lease: lease).originals[original.id] == original else { throw Failure.stale }
    let key = try key(create: false)
    return try withFile(original.id) { file in
      guard try readHeader(file, id: original.id, key: key) == original else { throw Failure.stale }
      return try verifiedPayload(file, original: original, key: key)
    }
  }

  private func verifiedPayload(_ file: FileHandle, original: Original, key: SymmetricKey) throws -> Data {
    try Self.verifiedPayload(file, original: original, key: key, owner: owner)
  }

  private nonisolated static func verifiedPayload(_ file: FileHandle, original: Original,
                                                 key: SymmetricKey, owner: String) throws -> Data {
    guard let payload = try file.read(upToCount: original.bytes + 29), payload.count == original.bytes + 28
    else { throw Failure.invalid }
    let data = try AES.GCM.open(AES.GCM.SealedBox(combined: payload), using: key,
                                authenticating: binding(owner: owner, original.id, original.sha256))
    guard data.count == original.bytes, Self.digest(data) == original.sha256 else { throw Failure.invalid }
    return data
  }

  func previewRemoval(_ original: Original) throws -> RemovalPreview {
    try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      return try previewRemoval(original, lease: lease)
    }
  }

  private func previewRemoval(_ original: Original, lease: RestoreLease) throws -> RemovalPreview {
    try check(lease)
    guard try ensureIndex(lease: lease).originals[original.id] == original else { throw Failure.stale }
    let key = try key(create: false)
    do {
      guard try withFile(original.id, { try readHeader($0, id: original.id, key: key) }) == original
      else { throw Failure.stale }
    } catch let error as CocoaError where Self.missingFile(error) { throw Failure.stale }
    let records = GalaxySSIHealthRecords(owner: owner, secrets: secrets, isolatedFile: restoreRecordsFile)
    let archive = try records.load()
    guard archive.localCareInstructions?.uses(originalID: original.id) != true else {
      throw GalaxySSIHealthInstruction.Failure.sourceInUse
    }
    let current = archive.current
    let live = Set(current.map(\.id))
    let secondary = (archive.reportEvidence ?? []).filter {
      $0.source.original == original.id && $0.source.sha256 == original.sha256 && live.contains($0.target.record)
    }
    let targets = Set(secondary.map(\.target.record))
    let links = current.compactMap { reading -> RemovalPreview.Link? in
      let primary = reading.reportSource.map { $0.original == original.id && $0.sha256 == original.sha256 } == true
      guard primary || targets.contains(reading.id) else { return nil }
      return .init(record: reading.id, revision: reading.revision)
    }.sorted { $0.record.uuidString < $1.record.uuidString }
    return RemovalPreview(original: original, links: links, secondary: secondary)
  }

  @discardableResult
  func remove(_ preview: RemovalPreview) throws -> RemovalOutcome {
    let outcome = try withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      return try remove(preview, lease: lease)
    }
    NotificationCenter.default.post(name: GalaxySSIHealthRecords.reviewInputsChanged, object: owner)
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    return outcome
  }

  private func remove(_ preview: RemovalPreview, lease: RestoreLease) throws -> RemovalOutcome {
    guard try previewRemoval(preview.original, lease: lease) == preview else { throw Failure.stale }
    var ledger = try loadRemovals()
    guard ledger.pending.insert(preview.id).inserted else { throw Failure.stale }
    ledger.metadata.removeAll { $0.id == preview.id }
    ledger.metadata.insert(preview.original, at: 0)
    ledger.audit.insert(.init(at: Date(), linkedMeasurements: preview.links.count), at: 0)
    ledger.audit = Array(ledger.audit.prefix(100))
    // Commit the logical removal and audit before touching original bytes.
    try persistRemovals(ledger)
    guard let cleaned = try? reconcileRemovals(), !cleaned.pending.contains(preview.id) else { return .pendingCleanup }
    return .removed
  }

  func removalHistory() throws -> [RemovalAudit] { try loadRemovals().audit }

  private nonisolated static func missingFile(_ error: CocoaError) -> Bool {
    error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile
  }

  private var removalBinding: Data { Data("galaxyssi.health.originals.removal.v1:\(owner)".utf8) }
  private func removalURL() throws -> URL { try directory().appendingPathComponent("removals-v1") }

  private func loadRemovals() throws -> RemovalLedger {
    if let index = try indexRecords.load().originalIndex { return index.removals }
    return try loadLegacyRemovals()
  }

  private func loadLegacyRemovals() throws -> RemovalLedger {
    try Self.readLegacyRemovals(at: removalURL(), binding: removalBinding, key: { try key(create: false) })
  }

  private nonisolated static func readLegacyRemovals(at url: URL, binding: Data,
                                                    key: () throws -> SymmetricKey?) throws -> RemovalLedger {
    let data: Data
    do { data = try Data(contentsOf: url) }
    catch let error as CocoaError where Self.missingFile(error) { return RemovalLedger() }
    guard let key = try key() else { throw Failure.invalid }
    let payload = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key, authenticating: binding)
    return try JSONDecoder().decode(RemovalLedger.self, from: payload)
  }

  private func persistRemovals(_ ledger: RemovalLedger) throws {
    let records = indexRecords
    if let previous = try records.load().originalIndex {
      var index = previous
      index.removals = ledger
      index.remove(ledger.pending)
      try records.setOriginalIndex(index, expected: previous)
      return
    }
    let payload = try JSONEncoder().encode(ledger)
    guard let sealed = try AES.GCM.seal(payload, using: key(create: false),
                                        authenticating: removalBinding).combined else { throw Failure.invalid }
    try sealed.write(to: removalURL(), options: [.atomic, .completeFileProtection])
  }

  private func reconcileRemovals() throws -> RemovalLedger {
    var ledger = try loadRemovals()
    guard !ledger.pending.isEmpty else { return ledger }
    let previous = ledger.pending
    let key = try key(create: false)
    for item in ledger.metadata where previous.contains(item.id) {
      do {
        if try withFile(item.id, { try readHeader($0, id: item.id, key: key) }) == item {
          try FileManager.default.removeItem(at: url(item.id))
        }
        ledger.pending.remove(item.id)
      } catch let error as CocoaError where Self.missingFile(error) {
        ledger.pending.remove(item.id)
      } catch {
        continue
      }
    }
    if previous != ledger.pending { try persistRemovals(ledger) }
    return ledger
  }

  func makeZIP(_ originals: [Original]) throws -> Data {
    guard !originals.isEmpty, originals.reduce(0, { $0 + $1.bytes }) <= Self.maximumZIPBytes else { throw Failure.limit }
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .iso8601
    let manifest = originals.map { ManifestEntry(original: $0, path: $0.entryPath) }
    var entries = [AgentRuntimeProjectArchiveEntry(path: "manifest.json", data: try encoder.encode(manifest))]
    for item in originals {
      entries.append(.init(path: item.entryPath, data: try read(item)))
    }
    return AgentRuntimeProjectArchiveBuilder.buildStoredZip(entries: entries)
  }

  func prepareExport(_ originals: [Original]) throws -> (Data, ExportAttempt) {
    let zip = try makeZIP(originals)
    var history = try exportHistory()
    let attempt = ExportAttempt(id: UUID(), at: Date(), originals: originals, bytes: zip.count,
                                sha256: Self.digest(zip), outcome: .prepared)
    let artifact = try artifactURL(attempt.id)
    guard let sealed = try AES.GCM.seal(zip, using: key(create: true),
                                        authenticating: artifactBinding(attempt)).combined else { throw Failure.invalid }
    try sealed.write(to: artifact, options: [.atomic, .completeFileProtection])
    do {
      history.insert(attempt, at: 0)
      try persistExportHistory(Array(history.prefix(50)))
    } catch {
      try? FileManager.default.removeItem(at: artifact)
      throw error
    }
    pruneArtifacts(history)
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    return (zip, attempt)
  }

  func linkedExportReadSnapshot(originals: [UUID: Original], referenced: Set<UUID>, selected: Set<UUID>,
                                removed: Set<UUID>, lease: RestoreLease) throws -> LinkedExportReadSnapshot {
    try check(lease)
    let index = try ensureIndex(lease: lease)
    guard Set(originals.keys).isSubset(of: referenced), selected.isSubset(of: Set(originals.keys)),
          selected.isDisjoint(with: removed),
          originals.allSatisfy({ index.originals[$0.key] == $0.value })
    else { throw Failure.stale }
    let root = try directory()
    var stamps: [UUID: GalaxySSIHealthScopedExportPreparation.Stamp] = [:]
    for id in selected {
      stamps[id] = try? GalaxySSIHealthScopedExportPreparation.stamp(root.appendingPathComponent(id.uuidString))
    }
    let relevantRemoved = removed.intersection(referenced)
    let present = Set(referenced.filter { !relevantRemoved.contains($0) &&
      FileManager.default.fileExists(atPath: root.appendingPathComponent($0.uuidString).path) })
    return .init(originals: originals, removed: relevantRemoved, present: present, selected: selected, stamps: stamps,
      owner: owner, dataset: restoreRecordsFile, directory: root, key: selected.isEmpty ? nil : try key(create: false))
  }

  struct LinkedExportReadSnapshot: Sendable {
    let originals: [UUID: Original]
    let removed: Set<UUID>
    let present: Set<UUID>
    fileprivate let selected: Set<UUID>
    fileprivate let stamps: [UUID: GalaxySSIHealthScopedExportPreparation.Stamp]
    fileprivate let owner: String
    fileprivate let dataset: URL?
    fileprivate let directory: URL
    fileprivate let key: SymmetricKey?

    func matches(_ other: LinkedExportReadSnapshot) -> Bool {
      originals == other.originals && removed == other.removed && present == other.present && selected == other.selected && stamps == other.stamps &&
        owner == other.owner && dataset == other.dataset && directory == other.directory && key == other.key
    }

    func read(_ id: UUID) throws -> Data {
      try Task.checkCancellation()
      guard selected.contains(id), let original = originals[id], let expected = stamps[id], let key else { throw Failure.invalid }
      let file = directory.appendingPathComponent(id.uuidString)
      guard try GalaxySSIHealthScopedExportPreparation.stamp(file) == expected else { throw Failure.stale }
      let handle = try FileHandle(forReadingFrom: file)
      defer { try? handle.close() }
      guard try GalaxySSIHealthOriginalStore.readHeader(handle, id: id, key: key, owner: owner) == original
      else { throw Failure.stale }
      try Task.checkCancellation()
      let data = try GalaxySSIHealthOriginalStore.verifiedPayload(handle, original: original, key: key, owner: owner)
      try Task.checkCancellation()
      guard try GalaxySSIHealthScopedExportPreparation.stamp(file) == expected else { throw Failure.stale }
      return data
    }
  }

  func stageScopedExport(_ data: Data) throws -> ScopedExport {
    let plan = try planScopedExport(bytes: data.count)
    let prepared = try plan.prepare(data)
    defer { prepared.discard() }
    return try adoptScopedExport(prepared)
  }

  nonisolated static let maximumScopedExportBytes = 65 * 1024 * 1024

  struct ScopedExportPlan: Sendable {
    fileprivate let owner: String
    fileprivate let dataset: URL?
    fileprivate let directory: URL
    fileprivate let bytes: Int
    fileprivate let key: SymmetricKey
    fileprivate let reservation: GalaxySSIHealthScopedExportPreparation

    func prepare(_ data: Data, checkCancellation: () throws -> Void = {}) throws -> PreparedScopedExport {
      try Task.checkCancellation(); try checkCancellation()
      guard data.count == bytes else { throw Failure.invalid }
      let id = reservation.id, hash = GalaxySSIHealthOriginalStore.digest(data)
      let binding = Data("galaxyssi.health.scoped-export.v1:\(owner):\(id):\(hash)".utf8)
      try Task.checkCancellation(); try checkCancellation()
      do {
        guard let sealed = try AES.GCM.seal(data, using: key, authenticating: binding).combined else { throw Failure.invalid }
        try Task.checkCancellation(); try checkCancellation()
        try sealed.write(to: reservation.file, options: [.atomic, .completeFileProtection])
      }
      try Task.checkCancellation(); try checkCancellation()
      let artifact = ScopedExport(file: reservation.file, bytes: bytes, sha256: hash, key: key, binding: binding)
      _ = try artifact.read()
      let stamp = try GalaxySSIHealthScopedExportPreparation.stamp(reservation.file)
      try Task.checkCancellation(); try checkCancellation()
      return .init(owner: owner, dataset: dataset, directory: directory, bytes: bytes, sha256: hash,
        binding: binding, key: key, stamp: stamp, reservation: reservation)
    }
  }

  struct PreparedScopedExport: Sendable {
    fileprivate let owner: String
    fileprivate let dataset: URL?
    fileprivate let directory: URL
    fileprivate let bytes: Int
    fileprivate let sha256: String
    fileprivate let binding: Data
    fileprivate let key: SymmetricKey
    fileprivate let stamp: GalaxySSIHealthScopedExportPreparation.Stamp
    fileprivate let reservation: GalaxySSIHealthScopedExportPreparation
    func discard() { reservation.discard() }
  }

  func planScopedExport(bytes: Int) throws -> ScopedExportPlan {
    try Task.checkCancellation()
    guard (1...Self.maximumScopedExportBytes).contains(bytes) else { throw Failure.limit }
    return try withRestoreLease { _ in
      let (root, occupied) = try scopedExportStorage()
      let pending = try GalaxySSIHealthScopedExportPreparation.occupied(in: root, maximumReservation: Self.maximumScopedExportBytes + 28)
      guard occupied + pending + bytes + 28 <= 160 * 1024 * 1024 else { throw Failure.limit }
      let key = try key(create: true)
      return .init(owner: owner, dataset: restoreRecordsFile, directory: try directory(), bytes: bytes,
        key: key, reservation: try .make(in: root, bytes: bytes + 28))
    }
  }

  func adoptScopedExport(_ prepared: PreparedScopedExport) throws -> ScopedExport {
    try Task.checkCancellation()
    return try withRestoreLease { _ in
      guard prepared.owner == owner, prepared.dataset == restoreRecordsFile, prepared.directory == (try directory())
      else { throw Failure.stale }
      let key = try key(create: false)
      guard prepared.key == key,
            try GalaxySSIHealthScopedExportPreparation.stamp(prepared.reservation.file) == prepared.stamp,
            prepared.stamp.bytes == UInt64(prepared.bytes + 28) else { throw Failure.stale }
      let (root, occupied) = try scopedExportStorage()
      let pending = try GalaxySSIHealthScopedExportPreparation.occupied(in: root, maximumReservation: Self.maximumScopedExportBytes + 28)
      guard occupied + pending <= 160 * 1024 * 1024 else { throw Failure.limit }
      let destination = root.appendingPathComponent(prepared.reservation.id.uuidString)
      guard !FileManager.default.fileExists(atPath: destination.path) else { throw Failure.stale }
      try Task.checkCancellation()
      try prepared.reservation.file.withUnsafeFileSystemRepresentation { from in
        try destination.withUnsafeFileSystemRepresentation { to in
          guard let from, let to else { throw Failure.invalid }
          guard Darwin.rename(from, to) == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        }
      }
      prepared.discard()
      return .init(file: destination, bytes: prepared.bytes, sha256: prepared.sha256, key: key, binding: prepared.binding)
    }
  }

  private func scopedExportStorage() throws -> (URL, Int) {
    let root = try directory().appendingPathComponent("scoped-exports-v1", isDirectory: true)
    let manager = FileManager.default
    try manager.createDirectory(at: root, withIntermediateDirectories: true,
                                attributes: [.protectionKey: FileProtectionType.complete])
    let keys: Set<URLResourceKey> = [.contentModificationDateKey, .fileSizeKey]
    var occupied = 0
    for file in try manager.contentsOfDirectory(at: root, includingPropertiesForKeys: Array(keys)) {
      guard UUID(uuidString: file.lastPathComponent) != nil else { continue }
      let values = try file.resourceValues(forKeys: keys)
      if let date = values.contentModificationDate, Date().timeIntervalSince(date) > 86_400 {
        try manager.removeItem(at: file)
      } else { occupied += values.fileSize ?? 0 }
    }
    return (root, occupied)
  }

  func hasShareArtifact(_ attempt: ExportAttempt) -> Bool {
    guard let url = try? artifactURL(attempt.id) else { return false }
    return FileManager.default.fileExists(atPath: url.path)
  }

  func readShareArtifact(_ attempt: ExportAttempt) throws -> Data {
    guard try exportHistory().contains(where: {
      $0.id == attempt.id && $0.bytes == attempt.bytes && $0.sha256 == attempt.sha256
    }), (1...(Self.maximumZIPBytes + 2 * 1024 * 1024)).contains(attempt.bytes) else { throw Failure.stale }
    let file = try FileHandle(forReadingFrom: artifactURL(attempt.id))
    defer { try? file.close() }
    guard let sealed = try file.read(upToCount: attempt.bytes + 29), sealed.count == attempt.bytes + 28
    else { throw Failure.invalid }
    let zip = try AES.GCM.open(AES.GCM.SealedBox(combined: sealed), using: key(create: false),
                                 authenticating: artifactBinding(attempt))
    guard zip.count == attempt.bytes, Self.digest(zip) == attempt.sha256 else { throw Failure.invalid }
    return zip
  }

  private func artifactBinding(_ attempt: ExportAttempt) -> Data {
    Data("galaxyssi.health.originals.export-artifact.v1:\(owner):\(attempt.id):\(attempt.sha256)".utf8)
  }

  private func artifactDirectory() throws -> URL {
    let root = try directory().appendingPathComponent("export-artifacts-v1", isDirectory: true)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true,
                                            attributes: [.protectionKey: FileProtectionType.complete])
    return root
  }

  private func artifactURL(_ id: UUID) throws -> URL { try artifactDirectory().appendingPathComponent(id.uuidString) }

  private func pruneArtifacts(_ history: [ExportAttempt]) {
    guard let root = try? artifactDirectory(),
          let files = try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
    else { return }
    let available = Set(files.compactMap { UUID(uuidString: $0.lastPathComponent) })
    var keep = Set<UUID>()
    var bytes = 0
    for entry in history where available.contains(entry.id) {
      if keep.count < 3, bytes + entry.bytes <= 128 * 1024 * 1024 {
        keep.insert(entry.id)
        bytes += entry.bytes
      }
    }
    for file in files {
      guard let id = UUID(uuidString: file.lastPathComponent), !keep.contains(id) else { continue }
      try? FileManager.default.removeItem(at: file)
    }
  }

  func exportHistory() throws -> [ExportAttempt] {
    let data: Data
    do { data = try Data(contentsOf: historyURL()) }
    catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return [] }
    let plaintext = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key(create: false),
                                       authenticating: historyBinding)
    return try JSONDecoder().decode([ExportAttempt].self, from: plaintext)
  }

  func finishExport(id: UUID, verified: Bool) throws {
    var history = try exportHistory()
    guard let index = history.firstIndex(where: { $0.id == id }), history[index].outcome == .prepared else { return }
    guard history[index].latestSave == nil else { throw Failure.stale }
    history[index].outcome = verified ? .verified : .unverified
    try persistExportHistory(history)
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
  }

  private var exportSaveScope: GalaxySSIHealthOriginalExportSave.Scope {
    .init(owner: owner, directory: fixtureDirectory, recordsFile: restoreRecordsFile)
  }

  func beginExportSave(_ attempt: ExportAttempt) throws -> (Data, GalaxySSIHealthOriginalExportSave.Request) {
    let data = try readShareArtifact(attempt)
    var history = try exportHistory()
    guard let index = history.firstIndex(where: { GalaxySSIHealthOriginalExportSave.sameExport($0, attempt) }) else { throw Failure.stale }
    if let pending = history[index].latestSave, pending.outcome == .pending,
       GalaxySSIHealthOriginalExportSave.isActive(pending.id, scope: exportSaveScope) { throw Failure.stale }
    let receipt = GalaxySSIHealthOriginalExportSave.Receipt(id: UUID(), at: Date(), outcome: .pending)
    history[index].latestSave = receipt
    try persistExportHistory(history)
    let request = GalaxySSIHealthOriginalExportSave.Request(scope: exportSaveScope, export: history[index], token: receipt.id)
    GalaxySSIHealthOriginalExportSave.register(request)
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    return (data, request)
  }

  func finishExportSave(_ request: GalaxySSIHealthOriginalExportSave.Request, verified: Bool) throws {
    try completeExportSave(request, outcome: verified ? .verified : .unverified)
  }

  func interruptExportSave(_ request: GalaxySSIHealthOriginalExportSave.Request) throws {
    try completeExportSave(request, outcome: .interrupted)
  }

  private func completeExportSave(_ request: GalaxySSIHealthOriginalExportSave.Request,
                                  outcome: GalaxySSIHealthOriginalExportSave.Receipt.Outcome) throws {
    guard request.scope == exportSaveScope, outcome != .pending else { throw Failure.stale }
    defer { GalaxySSIHealthOriginalExportSave.release(request) }
    var history = try exportHistory()
    guard let index = history.firstIndex(where: { GalaxySSIHealthOriginalExportSave.sameExport($0, request.export) }),
          var receipt = history[index].latestSave, receipt.id == request.token, receipt.outcome == .pending
    else { throw Failure.stale }
    receipt.outcome = outcome
    history[index].latestSave = receipt
    if outcome == .verified {
      history[index].outcome = .verified
      history[index].lastVerifiedAt = Date()
    } else if outcome == .unverified && history[index].outcome != .verified {
      history[index].outcome = .unverified
    }
    try persistExportHistory(history)
    NotificationCenter.default.post(name: Self.indexChanged, object: owner)
  }

  func recoverExportSaves() throws {
    var history = try exportHistory()
    var changed = false
    for index in history.indices {
      if var receipt = history[index].latestSave, receipt.outcome == .pending,
         !GalaxySSIHealthOriginalExportSave.isActive(receipt.id, scope: exportSaveScope) {
        receipt.outcome = .interrupted
        history[index].latestSave = receipt
        changed = true
      }
    }
    if changed {
      try persistExportHistory(history)
      NotificationCenter.default.post(name: Self.indexChanged, object: owner)
    }
  }

  nonisolated static func verifyDestination(_ url: URL, for attempt: ExportAttempt) throws -> Bool {
    try verifyDestination(url, bytes: attempt.bytes, sha256: attempt.sha256)
  }

  nonisolated static func verifyDestination(_ url: URL, bytes: Int, sha256: String,
                                          checkCancellation: @escaping () throws -> Void = {}) throws -> Bool {
    try checkCancellation()
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    var coordinationError: NSError?
    var verification: Result<Bool, Error>?
    NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { resolved in
      verification = Result {
        try checkCancellation()
        let file = try FileHandle(forReadingFrom: resolved)
        defer { try? file.close() }
        var count = 0
        var hash = SHA256()
        while let block = try file.read(upToCount: 128 * 1024), !block.isEmpty {
          try checkCancellation()
          count += block.count
          guard count <= bytes else { return false }
          hash.update(data: block)
        }
        try checkCancellation()
        return count == bytes &&
          hash.finalize().map { String(format: "%02x", $0) }.joined() == sha256
      }
    }
    if let coordinationError { throw coordinationError }
    guard let verification else { throw Failure.invalid }
    try checkCancellation()
    return try verification.get()
  }

  struct SingleSaveProof: Equatable, Sendable {
    let original: Original
    fileprivate let owner: String
    fileprivate let dataset: URL?
    fileprivate let directory: URL?
    fileprivate let file: URL
  }

  struct PreparedSingleSave: Sendable {
    let data: Data
    let proof: SingleSaveProof
  }

  struct SingleSaveReader: Sendable {
    fileprivate let proof: SingleSaveProof
    fileprivate let key: SymmetricKey

    func read(cancellation: Progress) throws -> PreparedSingleSave {
      func checkpoint() throws {
        if cancellation.isCancelled { throw CancellationError() }
        try Task.checkCancellation()
      }
      try checkpoint()
      let handle = try FileHandle(forReadingFrom: proof.file)
      defer { try? handle.close() }
      guard try GalaxySSIHealthOriginalStore.readHeader(handle, id: proof.original.id, key: key, owner: proof.owner) == proof.original
      else { throw Failure.stale }
      try checkpoint()
      let data = try GalaxySSIHealthOriginalStore.verifiedPayload(handle, original: proof.original, key: key, owner: proof.owner)
      try checkpoint()
      return PreparedSingleSave(data: data, proof: proof)
    }
  }

  func singleSaveReader(_ original: Original) throws -> SingleSaveReader {
    try validateOriginalSelection([original])
    let proof = SingleSaveProof(original: original, owner: owner, dataset: restoreRecordsFile,
      directory: fixtureDirectory, file: try url(original.id))
    return SingleSaveReader(proof: proof, key: try key(create: false))
  }

  func finishSingleSave(_ proof: SingleSaveProof, destinationVerified: Bool) throws -> Bool {
    guard proof.owner == owner, proof.dataset == restoreRecordsFile, proof.directory == fixtureDirectory,
          proof.file == (try url(proof.original.id)) else { throw Failure.stale }
    let available = (try? withRestoreLease { lease in
      try reconcileRestores(lease: lease)
      let index = try ensureIndex(lease: lease)
      guard index.originals[proof.original.id] == proof.original,
        !index.removals.pending.contains(proof.original.id),
        !index.removals.metadata.contains(where: { $0.id == proof.original.id }) else { return false }
      let currentKey = try key(create: false)
      return try withFile(proof.original.id) {
        try readHeader($0, id: proof.original.id, key: currentKey) == proof.original
      }
    }) == true
    return try persistSingleSaveReceipt(proof.original, verified: destinationVerified && available)
  }

  func singleSaveHistory() throws -> [SingleSaveReceipt] {
    let data: Data
    do { data = try Data(contentsOf: singleSaveURL()) }
    catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return [] }
    let plaintext = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key(create: false),
                                     authenticating: singleSaveBinding)
    return try JSONDecoder().decode([SingleSaveReceipt].self, from: plaintext)
  }

  func finishSingleSave(_ original: Original, destinationVerified: Bool) throws -> Bool {
    // A reimport is a different source even when it has the same bytes.
    let verified = destinationVerified && (try? read(original)) != nil
    return try persistSingleSaveReceipt(original, verified: verified)
  }

  private func persistSingleSaveReceipt(_ original: Original, verified: Bool) throws -> Bool {
    let receipt = SingleSaveReceipt(at: Date(), kind: original.kind, bytes: original.bytes, verified: verified)
    let history = [receipt] + (try singleSaveHistory())
    let data = try JSONEncoder().encode(Array(history.prefix(50)))
    guard let sealed = try AES.GCM.seal(data, using: key(create: false),
                                        authenticating: singleSaveBinding).combined else { throw Failure.invalid }
    try sealed.write(to: singleSaveURL(), options: [.atomic, .completeFileProtection])
    return verified
  }

  private var singleSaveBinding: Data { Data("galaxyssi.health.originals.single-save.v1:\(owner)".utf8) }
  private func singleSaveURL() throws -> URL { try directory().appendingPathComponent("single-save-v1") }

  private var historyBinding: Data { Data("galaxyssi.health.originals.export-history.v1:\(owner)".utf8) }
  private func historyURL() throws -> URL { try directory().appendingPathComponent("export-history-v1") }

  private func persistExportHistory(_ history: [ExportAttempt]) throws {
    let data = try JSONEncoder().encode(history)
    guard let sealed = try AES.GCM.seal(data, using: key(create: true), authenticating: historyBinding).combined
    else { throw Failure.invalid }
    try sealed.write(to: historyURL(), options: [.atomic, .completeFileProtection])
  }

  private struct ManifestEntry: Encodable { let original: Original; let path: String }

  private func withFile<T>(_ id: UUID, _ body: (FileHandle) throws -> T) throws -> T {
    let file = try FileHandle(forReadingFrom: url(id))
    defer { try? file.close() }
    return try body(file)
  }

  private func readHeader(_ file: FileHandle, id: UUID, key: SymmetricKey) throws -> Original {
    try Self.readHeader(file, id: id, key: key, owner: owner)
  }

  private nonisolated static func readHeader(_ file: FileHandle, id: UUID, key: SymmetricKey,
                                             owner: String) throws -> Original {
    guard let prefix = try file.read(upToCount: 4), prefix.count == 4 else { throw Failure.invalid }
    let size = prefix.reduce(0) { ($0 << 8) | Int($1) }
    guard (28...maximumHeaderBytes).contains(size), let header = try file.read(upToCount: size),
          header.count == size else { throw Failure.invalid }
    let decoded = try AES.GCM.open(AES.GCM.SealedBox(combined: header), using: key,
                                   authenticating: binding(owner: owner, id, "header"))
    let item = try JSONDecoder().decode(Original.self, from: decoded)
    guard item.id == id, (1...Self.maximumBytes(for: item.kind)).contains(item.bytes) else { throw Failure.invalid }
    return item
  }

  private func binding(_ id: UUID, _ purpose: String) -> Data {
    Self.binding(owner: owner, id, purpose)
  }

  private nonisolated static func binding(owner: String, _ id: UUID, _ purpose: String) -> Data {
    Data("galaxyssi.health.originals.v1:\(owner):\(id.uuidString):\(purpose)".utf8)
  }

  private func url(_ id: UUID) throws -> URL { try directory().appendingPathComponent(id.uuidString) }

  private func directory() throws -> URL {
    if let fixtureDirectory { return fixtureDirectory }
    let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                           appropriateFor: nil, create: true)
    var root = base.appendingPathComponent("HealthOriginals", isDirectory: true)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true,
                                            attributes: [.protectionKey: FileProtectionType.complete])
    var resources = URLResourceValues()
    resources.isExcludedFromBackup = true
    try root.setResourceValues(resources)
    let result = root.appendingPathComponent(Self.digest(Data(owner.utf8)), isDirectory: true)
    try FileManager.default.createDirectory(at: result, withIntermediateDirectories: true,
                                            attributes: [.protectionKey: FileProtectionType.complete])
    return result
  }

  private func key(create: Bool) throws -> SymmetricKey {
    let account = "health.originals.v1." + owner
    if let encoded = secrets.string(account: account) {
      guard let data = Data(base64Encoded: encoded), data.count == 32 else { throw Failure.invalid }
      return SymmetricKey(data: data)
    }
    guard create else { throw Failure.invalid }
    let key = SymmetricKey(size: .bits256)
    try secrets.setString(key.withUnsafeBytes { Data($0).base64EncodedString() }, account: account)
    return key
  }

  private nonisolated static func digest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }
}

extension GalaxySSIHealthOriginalStore {
  struct CropMetadata: Codable, Equatable {
    let revision: UUID
    let originalID: UUID
    let originalSHA256: String
    let bounds: CGRect
    let width: Int
    let height: Int
    let sha256: String
  }

  struct Crop: Codable {
    let metadata: CropMetadata
    let png: Data
  }

  func readCrop(for original: Original) throws -> Crop? {
    try decodeCrop(at: cropURL(original.id), for: original)
  }

  private func decodeCrop(at file: URL, for original: Original) throws -> Crop? {
    let data: Data
    do {
      let handle = try FileHandle(forReadingFrom: file)
      defer { try? handle.close() }
      data = try handle.read(upToCount: Self.maximumFileBytes + 4_097) ?? Data()
      guard data.count <= Self.maximumFileBytes + 4_096 else { throw Failure.limit }
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
      return nil
    }
    let decoded = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key(create: false),
                                   authenticating: cropBinding(original))
    let crop = try PropertyListDecoder().decode(Crop.self, from: decoded)
    guard crop.metadata.originalID == original.id, crop.metadata.originalSHA256 == original.sha256,
          GalaxySSIHealthCropEncoder.valid(crop.metadata.bounds),
          crop.png.count <= Self.maximumFileBytes, Self.digest(crop.png) == crop.metadata.sha256
    else { throw Failure.invalid }
    return crop
  }

  func saveCrop(_ output: GalaxySSIHealthCropEncoder.Output, for original: Original,
                replacing expected: UUID?) throws -> CropMetadata {
    guard original.kind == .image, GalaxySSIHealthCropEncoder.valid(output.bounds),
          (1...Self.maximumFileBytes).contains(output.png.count),
          let source = CGImageSourceCreateWithData(output.png as CFData, nil),
          let imageType = CGImageSourceGetType(source), imageType as String == UTType.png.identifier,
          CGImageSourceGetStatus(source) == .statusComplete,
          let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
          image.width == output.width, image.height == output.height
    else { throw Failure.invalid }
    try recoverInterruptedCrops()
    _ = try read(original)
    guard try readCrop(for: original)?.metadata.revision == expected else { throw Failure.stale }
    let metadata = CropMetadata(revision: UUID(), originalID: original.id, originalSHA256: original.sha256,
                                bounds: output.bounds, width: output.width, height: output.height,
                                sha256: Self.digest(output.png))
    let encoder = PropertyListEncoder()
    encoder.outputFormat = .binary
    let payload = try encoder.encode(Crop(metadata: metadata, png: output.png))
    guard let sealed = try AES.GCM.seal(payload, using: key(create: false),
                                        authenticating: cropBinding(original)).combined else { throw Failure.invalid }
    let target = try cropURL(original.id)
    let files = try FileManager.default.contentsOfDirectory(at: target.deletingLastPathComponent(),
                                                             includingPropertiesForKeys: [.fileSizeKey])
    let otherBytes = try files.filter { $0.lastPathComponent != target.lastPathComponent }.reduce(0) {
      $0 + (try $1.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
    }
    guard otherBytes + sealed.count <= 256 * 1024 * 1024 else { throw Failure.limit }
    let staging = target.deletingLastPathComponent().appendingPathComponent(UUID().uuidString).appendingPathExtension("pending")
    defer { try? FileManager.default.removeItem(at: staging) }
    try sealed.write(to: staging, options: [.completeFileProtection, .withoutOverwriting])
    let handle = try FileHandle(forWritingTo: staging)
    do {
      try handle.synchronize()
      try handle.close()
    } catch {
      try? handle.close()
      throw error
    }
    guard try decodeCrop(at: staging, for: original)?.metadata == metadata else { throw Failure.invalid }
    // A single same-directory rename commits the authenticated crop and metadata together.
    try staging.withUnsafeFileSystemRepresentation { source in
      try target.withUnsafeFileSystemRepresentation { destination in
        guard let source, let destination else { throw Failure.invalid }
        if Darwin.rename(source, destination) != 0 {
          throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
      }
    }
    return metadata
  }

  func recoverInterruptedCrops() throws {
    let root = try cropDirectory()
    let files = try FileManager.default.contentsOfDirectory(at: root,
      includingPropertiesForKeys: [.isRegularFileKey, .isSymbolicLinkKey])
    for file in files where file.pathExtension == "pending" &&
      UUID(uuidString: file.deletingPathExtension().lastPathComponent) != nil {
      let attributes = try file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
      guard attributes.isRegularFile == true, attributes.isSymbolicLink != true else { continue }
      try FileManager.default.removeItem(at: file)
    }
  }

  private func cropBinding(_ original: Original) -> Data {
    Data("galaxyssi.health.originals.crop.v1:\(owner):\(original.id):\(original.sha256)".utf8)
  }

  private func cropURL(_ id: UUID) throws -> URL {
    try cropDirectory().appendingPathComponent(id.uuidString)
  }

  private func cropDirectory() throws -> URL {
    let root = try directory().appendingPathComponent("report-crops-v1", isDirectory: true)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true,
                                            attributes: [.protectionKey: FileProtectionType.complete])
    return root
  }
}
