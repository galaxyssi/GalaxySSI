import CryptoKit
import Foundation

final class GalaxySSIHealthBackupFileSnapshot: Sendable {
  private typealias Failure = GalaxySSIHealthPortableBackup.Failure
  private static let process = UUID().uuidString
  let file: URL
  private let folder: URL
  private let root: URL
  private let source: URL
  private let entry: GalaxySSIHealthBackupHistory.Entry

  private init(file: URL, folder: URL, root: URL, source: URL, entry: GalaxySSIHealthBackupHistory.Entry) {
    self.file = file; self.folder = folder; self.root = root; self.source = source; self.entry = entry
  }

  deinit { try? FileManager.default.removeItem(at: folder) }

  static func prepare(source: URL, entry: GalaxySSIHealthBackupHistory.Entry,
                      checkCancellation: @escaping () throws -> Void = { try Task.checkCancellation() }) throws -> GalaxySSIHealthBackupFileSnapshot {
    try checkCancellation()
    guard source.isFileURL, source.lastPathComponent == entry.id.uuidString, entry.generation == .ready,
          let length = entry.bytes, length > 0, let expected = entry.sha256, expected.utf8.count == 64,
          expected.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else { throw Failure.invalid }
    let (root, processRoot) = try directories()
    let fm = FileManager.default
    let folder = processRoot.appendingPathComponent(UUID().uuidString, isDirectory: true)
    try fm.createDirectory(at: folder, withIntermediateDirectories: false,
                           attributes: [.protectionKey: FileProtectionType.complete])
    var accepted = false
    defer { if !accepted { try? fm.removeItem(at: folder) } }
    let destination = folder.appendingPathComponent("GalaxySSI-Health.galaxyhealth")
    guard fm.createFile(atPath: destination.path, contents: nil,
                        attributes: [.protectionKey: FileProtectionType.complete]) else { throw Failure.invalid }
    let input = try FileHandle(forReadingFrom: source)
    defer { try? input.close() }
    let output = try FileHandle(forWritingTo: destination)
    defer { try? output.close() }
    var hash = SHA256(), count = 0
    while true {
      try checkCancellation()
      let bytes = try input.read(upToCount: 64 * 1024) ?? Data()
      if bytes.isEmpty { break }
      guard count <= length - bytes.count else { throw Failure.invalid }
      try output.write(contentsOf: bytes)
      hash.update(data: bytes)
      count += bytes.count
    }
    try checkCancellation()
    guard count == length, hash.finalize().map({ String(format: "%02x", $0) }).joined() == expected else { throw Failure.invalid }
    try output.synchronize()
    try checkCancellation()
    let snapshot = GalaxySSIHealthBackupFileSnapshot(file: destination, folder: folder, root: root, source: source, entry: entry)
    accepted = true
    return snapshot
  }

  func isExternalDestination(_ url: URL) -> Bool {
    guard url.isFileURL else { return false }
    let library = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true).appendingPathComponent("Library", isDirectory: true)
    return ![root, source.deletingLastPathComponent(), library, FileManager.default.temporaryDirectory].contains {
      Self.contains(url, in: $0)
    }
  }

  func verifyDestination(_ url: URL,
                         checkCancellation: @escaping () throws -> Void = { try Task.checkCancellation() }) throws -> Bool {
    try checkCancellation()
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    guard isExternalDestination(url) else { return false }
    return try GalaxySSIHealthBackupHistory.verifyDestination(url, entry: entry, checkCancellation: checkCancellation)
  }

  private static func contains(_ file: URL, in directory: URL) -> Bool {
    file.standardizedFileURL.resolvingSymlinksInPath().pathComponents.starts(with:
      directory.standardizedFileURL.resolvingSymlinksInPath().pathComponents)
  }

  private static func directories() throws -> (URL, URL) {
    let fm = FileManager.default
    let root = fm.temporaryDirectory.appendingPathComponent("HealthBackupExports", isDirectory: true)
    try fm.createDirectory(at: root, withIntermediateDirectories: true,
                           attributes: [.protectionKey: FileProtectionType.complete])
    let values = try root.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
    guard values.isDirectory == true, values.isSymbolicLink != true else { throw Failure.invalid }
    var excluded = URLResourceValues()
    excluded.isExcludedFromBackup = true
    var writable = root
    try writable.setResourceValues(excluded)
    // Only retired process directories expire; this process's active snapshots remain pinned by ARC.
    let cutoff = Date().addingTimeInterval(-7 * 86_400)
    for old in try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey, .creationDateKey]) {
      guard old.lastPathComponent != process, UUID(uuidString: old.lastPathComponent)?.uuidString == old.lastPathComponent,
            old.deletingLastPathComponent().standardizedFileURL == root.standardizedFileURL else { continue }
      guard let info = try? old.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey, .creationDateKey]) else { continue }
      if info.isDirectory == true, info.isSymbolicLink != true, let created = info.creationDate, created < cutoff {
        try? fm.removeItem(at: old)
      }
    }
    let current = root.appendingPathComponent(process, isDirectory: true)
    try fm.createDirectory(at: current, withIntermediateDirectories: false,
                           attributes: [.protectionKey: FileProtectionType.complete])
    return (root, current)
  }
}
