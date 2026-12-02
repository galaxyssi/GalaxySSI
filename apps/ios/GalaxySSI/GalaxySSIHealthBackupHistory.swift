import CryptoKit
import Foundation

@MainActor
struct GalaxySSIHealthBackupHistory {
  static let changed = Notification.Name("galaxyssi.health.backup.history.changed")
  struct Entry: Codable, Identifiable, Sendable, Equatable {
    enum Generation: String, Codable, Sendable { case pending, ready, interrupted }
    enum Save: String, Codable, Sendable { case pending, verified, unverified, interrupted }
    let id: UUID
    let at: Date
    var generation: Generation = .pending
    var bytes: Int?
    var sha256: String?
    var latestSave: Save?
    var lastVerifiedAt: Date?
    var generationToken: UUID?
    var saveToken: UUID?
  }

  struct SavePlan: Sendable {
    fileprivate let scope: GalaxySSIHealthBackupOperation.Scope
    fileprivate let entry: Entry
    fileprivate let file: URL

    func read(checkCancellation: @escaping () throws -> Void = { try Task.checkCancellation() }) throws -> PreparedSave {
      try Task.checkCancellation()
      let data = try GalaxySSIHealthBackupHistory.readPackage(entry, file: file,
        checkCancellation: checkCancellation)
      return PreparedSave(plan: self, data: data)
    }

    func prepareFile(checkCancellation: @escaping () throws -> Void = { try Task.checkCancellation() }) throws -> PreparedFileSave {
      let snapshot = try GalaxySSIHealthBackupFileSnapshot.prepare(source: file, entry: entry, checkCancellation: checkCancellation)
      return PreparedFileSave(plan: self, file: snapshot)
    }
  }

  struct PreparedSave: Sendable {
    fileprivate let plan: SavePlan
    fileprivate let data: Data
  }

  struct PreparedFileSave: Sendable {
    fileprivate let plan: SavePlan
    fileprivate let file: GalaxySSIHealthBackupFileSnapshot
  }

  let owner: String
  let secrets: GalaxySSISecretStore
  var fixtureDirectory: URL? = nil
  private var context: Data { Data(("galaxyssi.health.backup.history.v1:" + owner).utf8) }
  private var account: String { "health.backup.history.v1." + owner }
  private var scope: GalaxySSIHealthBackupOperation.Scope { .init(owner: owner, directory: fixtureDirectory) }

  private func notify() { NotificationCenter.default.post(name: Self.changed, object: owner) }

  func begin() throws -> UUID {
    var entries = try load()
    let id = UUID()
    entries.insert(Entry(id: id, at: Date()), at: 0)
    try persist(Array(entries.prefix(100)))
    return id
  }

  func publish(_ data: Data, id: UUID) throws {
    try publishData(data, id: id, generationToken: nil)
  }

  private func publishData(_ data: Data, id: UUID, generationToken: UUID?) throws {
    guard (1...GalaxySSIHealthPortableBackup.maximumFileBytes).contains(data.count) else {
      throw GalaxySSIHealthPortableBackup.Failure.limit
    }
    var entries = try load()
    guard let index = entries.firstIndex(where: { $0.id == id && $0.generation == .pending && $0.generationToken == generationToken }) else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    entries[index].bytes = data.count
    entries[index].sha256 = Self.digest(data)
    try persist(entries)
    try data.write(to: package(id), options: [.atomic, .completeFileProtection])
    entries[index].generation = .ready
    try persist(entries)
    try? prune(entries)
    notify()
  }

  func recover() throws {
    var entries = try load()
    var changed = false
    for index in entries.indices {
      if entries[index].generation == .pending && !GalaxySSIHealthBackupOperation.isActive(entries[index].generationToken,
        kind: .generation, entry: entries[index].id, scope: scope) {
        entries[index].generation = (try? checkedPackage(entries[index])) != nil ? .ready : .interrupted
        changed = true
      }
      if entries[index].latestSave == .pending && !isSaving(entries[index]) {
        entries[index].latestSave = .interrupted
        changed = true
      }
    }
    if changed { try persist(entries); notify() }
    try prune(entries)
  }

  func beginSave(_ id: UUID) throws -> Entry {
    var entries = try load()
    guard let index = entries.firstIndex(where: { $0.id == id && $0.generation == .ready }),
          entries[index].generationToken == nil, entries[index].saveToken == nil,
          entries[index].latestSave != .pending else { throw GalaxySSIHealthPortableBackup.Failure.stale }
    entries[index].latestSave = .pending
    try persist(entries)
    return entries[index]
  }

  func finishSave(_ id: UUID, verified: Bool) throws {
    var entries = try load()
    guard let index = entries.firstIndex(where: { $0.id == id && $0.latestSave == .pending && $0.generationToken == nil && $0.saveToken == nil }) else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    entries[index].latestSave = verified ? .verified : .unverified
    if verified { entries[index].lastVerifiedAt = Date() }
    try persist(entries)
  }

  func beginGeneration() throws -> GalaxySSIHealthBackupOperation.Request {
    var entries = try load()
    let token = UUID()
    var entry = Entry(id: UUID(), at: Date())
    entry.generationToken = token
    entries.insert(entry, at: 0)
    try persist(Array(entries.prefix(100)))
    let request = GalaxySSIHealthBackupOperation.Request(scope: scope, kind: .generation, entry: entry, token: token)
    GalaxySSIHealthBackupOperation.register(request)
    notify()
    return request
  }

  func publish(_ data: Data, request: GalaxySSIHealthBackupOperation.Request) throws {
    guard request.scope == scope, request.kind == .generation, GalaxySSIHealthBackupOperation.owns(request) else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    defer { GalaxySSIHealthBackupOperation.release(request) }
    try publishData(data, id: request.entry.id, generationToken: request.token)
  }

  func prepareSave(_ entry: Entry) throws -> (Data, GalaxySSIHealthBackupOperation.Request) {
    try adoptSave(try savePlan(entry).read())
  }

  func savePlan(_ entry: Entry) throws -> SavePlan {
    let entries = try load()
    guard let current = entries.first(where: { GalaxySSIHealthBackupOperation.sameBackup($0, entry) }),
          !isSaving(current), current.latestSave != .pending || current.saveToken != nil else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    return SavePlan(scope: scope, entry: current, file: try package(current.id))
  }

  func adoptSave(_ prepared: PreparedSave) throws -> (Data, GalaxySSIHealthBackupOperation.Request) {
    (prepared.data, try adoptSavePlan(prepared.plan))
  }

  func adoptFileSave(_ prepared: PreparedFileSave) throws -> (GalaxySSIHealthBackupFileSnapshot, GalaxySSIHealthBackupOperation.Request) {
    (prepared.file, try adoptSavePlan(prepared.plan))
  }

  private func adoptSavePlan(_ plan: SavePlan) throws -> GalaxySSIHealthBackupOperation.Request {
    guard plan.scope == scope, plan.file == (try package(plan.entry.id)) else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    var entries = try load()
    guard let index = entries.firstIndex(where: { $0 == plan.entry }),
          entries[index].generation == .ready,
          !isSaving(entries[index]), entries[index].latestSave != .pending || entries[index].saveToken != nil else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    let token = UUID()
    entries[index].saveToken = token
    entries[index].latestSave = .pending
    try persist(entries)
    let request = GalaxySSIHealthBackupOperation.Request(scope: scope, kind: .save, entry: entries[index], token: token)
    GalaxySSIHealthBackupOperation.register(request)
    notify()
    return request
  }

  func finishSave(_ request: GalaxySSIHealthBackupOperation.Request, verified: Bool) throws {
    guard request.scope == scope, request.kind == .save, GalaxySSIHealthBackupOperation.owns(request) else {
      throw GalaxySSIHealthPortableBackup.Failure.stale
    }
    defer { GalaxySSIHealthBackupOperation.release(request) }
    var entries = try load()
    guard let index = entries.firstIndex(where: {
      GalaxySSIHealthBackupOperation.sameBackup($0, request.entry) && $0.latestSave == .pending && $0.saveToken == request.token
    }) else { throw GalaxySSIHealthPortableBackup.Failure.stale }
    entries[index].latestSave = verified ? .verified : .unverified
    if verified { entries[index].lastVerifiedAt = Date() }
    try persist(entries)
    notify()
  }

  func isSaving(_ entry: Entry) -> Bool {
    entry.latestSave == .pending && GalaxySSIHealthBackupOperation.isActive(entry.saveToken, kind: .save, entry: entry.id, scope: scope)
  }

  func entries() throws -> [Entry] { try load() }

  func hasCopy(_ entry: Entry) -> Bool {
    guard entry.generation == .ready, let url = try? package(entry.id) else { return false }
    return FileManager.default.fileExists(atPath: url.path)
  }

  func readCopy(_ entry: Entry) throws -> Data {
    guard entry.generation == .ready else { throw GalaxySSIHealthPortableBackup.Failure.stale }
    return try checkedPackage(entry)
  }

  nonisolated static func verifyDestination(_ url: URL, entry: Entry,
    checkCancellation: @escaping () throws -> Void = {}) throws -> Bool {
    try checkCancellation()
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    var error: NSError?
    var result: Result<Bool, Error>?
    NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &error) { resolved in
      result = Result { try matches(resolved, entry: entry, checkCancellation: checkCancellation) }
    }
    try checkCancellation()
    if let error { throw error }
    guard let result else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
    return try result.get()
  }

  private nonisolated static func matches(_ url: URL, entry: Entry,
    checkCancellation: () throws -> Void) throws -> Bool {
    try checkCancellation()
    guard let length = entry.bytes, let expected = entry.sha256 else { return false }
    let handle = try FileHandle(forReadingFrom: url)
    defer { try? handle.close() }
    var count = 0
    var hash = SHA256()
    while let bytes = try handle.read(upToCount: 128 * 1024), !bytes.isEmpty {
      try checkCancellation()
      count += bytes.count
      guard count <= length else { return false }
      hash.update(data: bytes)
    }
    try checkCancellation()
    return count == length && hash.finalize().map { String(format: "%02x", $0) }.joined() == expected
  }

  private func checkedPackage(_ entry: Entry) throws -> Data {
    try Self.readPackage(entry, file: package(entry.id))
  }

  private nonisolated static func readPackage(_ entry: Entry, file: URL,
    checkCancellation: () throws -> Void = {}) throws -> Data {
    try checkCancellation()
    guard let length = entry.bytes, (1...GalaxySSIHealthPortableBackup.maximumFileBytes).contains(length),
          let expected = entry.sha256 else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
    let input = try FileHandle(forReadingFrom: file)
    defer { try? input.close() }
    var data = Data(), hash = SHA256()
    while data.count <= length {
      try checkCancellation()
      let chunk = try input.read(upToCount: min(64 * 1024, length + 1 - data.count)) ?? Data()
      if chunk.isEmpty { break }
      data.append(chunk)
      hash.update(data: chunk)
    }
    try checkCancellation()
    guard data.count == length, hash.finalize().map({ String(format: "%02x", $0) }).joined() == expected
    else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
    return data
  }

  private func prune(_ entries: [Entry]) throws {
    let root = try directory()
    let fm = FileManager.default
    let kept = Set(entries.filter { $0.generation == .ready && hasCopy($0) }.prefix(2).map(\.id))
    for file in try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil) {
      guard let id = UUID(uuidString: file.lastPathComponent), !kept.contains(id) else { continue }
      try fm.removeItem(at: file)
    }
  }

  private func load() throws -> [Entry] {
    let url = try directory().appendingPathComponent("history")
    let data: Data
    do { data = try Data(contentsOf: url) }
    catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return [] }
    let plain = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key(create: false), authenticating: context)
    return try JSONDecoder().decode([Entry].self, from: plain)
  }

  private func persist(_ entries: [Entry]) throws {
    let bytes = try JSONEncoder().encode(entries)
    guard let sealed = try AES.GCM.seal(bytes, using: key(create: true), authenticating: context).combined
    else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
    try sealed.write(to: directory().appendingPathComponent("history"), options: [.atomic, .completeFileProtection])
  }

  private func key(create: Bool) throws -> SymmetricKey {
    if let encoded = secrets.string(account: account) {
      guard let data = Data(base64Encoded: encoded), data.count == 32 else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
      return SymmetricKey(data: data)
    }
    guard create else { throw GalaxySSIHealthPortableBackup.Failure.invalid }
    let key = SymmetricKey(size: .bits256)
    try secrets.setString(key.withUnsafeBytes { Data($0).base64EncodedString() }, account: account)
    return key
  }

  private func package(_ id: UUID) throws -> URL { try directory().appendingPathComponent(id.uuidString) }

  private func directory() throws -> URL {
    if let fixtureDirectory { return fixtureDirectory }
    let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                           appropriateFor: nil, create: true)
    var root = base.appendingPathComponent("HealthBackupHistory", isDirectory: true)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true,
                                            attributes: [.protectionKey: FileProtectionType.complete])
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    try root.setResourceValues(values)
    let scoped = root.appendingPathComponent(Self.digest(Data(owner.utf8)), isDirectory: true)
    try FileManager.default.createDirectory(at: scoped, withIntermediateDirectories: true,
                                            attributes: [.protectionKey: FileProtectionType.complete])
    return scoped
  }

  private nonisolated static func digest(_ bytes: Data) -> String {
    SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
  }
}
