import Darwin
import Foundation

final class GalaxySSIHealthOriginalImportArtifact: Sendable {
  struct Stamp: Equatable, Sendable {
    let inode: UInt64
    let bytes: UInt64
    let modified: Date
  }

  let file: URL
  private let folder: URL
  private let descriptor: Int32

  private init(folder: URL, descriptor: Int32) {
    self.folder = folder; self.descriptor = descriptor
    file = folder.appendingPathComponent("payload")
  }

  deinit { discard(); _ = Darwin.close(descriptor) }

  func discard() { try? FileManager.default.removeItem(at: folder) }

  // Creation/cleanup run under the original store's restore lease; workers keep the artifact lock alive.
  static func make(in root: URL) throws -> GalaxySSIHealthOriginalImportArtifact {
    let folder = namespace(root).appendingPathComponent(UUID().uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.complete])
    do { return try .init(folder: folder, descriptor: locked(folder)) }
    catch { try? FileManager.default.removeItem(at: folder); throw error }
  }

  static func cleanup(in root: URL) {
    let base = namespace(root)
    guard let folders = try? FileManager.default.contentsOfDirectory(at: base,
      includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey]) else { return }
    for folder in folders {
      guard UUID(uuidString: folder.lastPathComponent) != nil,
            let values = try? folder.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey]),
            values.isDirectory == true, values.isSymbolicLink != true,
            let descriptor = try? locked(folder) else { continue }
      defer { _ = Darwin.close(descriptor) }
      try? FileManager.default.removeItem(at: folder)
    }
  }

  static func stamp(_ url: URL) throws -> Stamp {
    let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
    let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
    guard values.isRegularFile == true, values.isSymbolicLink != true,
          let inode = attributes[.systemFileNumber] as? NSNumber, let bytes = attributes[.size] as? NSNumber,
          let modified = attributes[.modificationDate] as? Date else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
    return .init(inode: inode.uint64Value, bytes: bytes.uint64Value, modified: modified)
  }

  static func optionalStamp(_ url: URL) throws -> Stamp? {
    FileManager.default.fileExists(atPath: url.path) ? try stamp(url) : nil
  }

  private static func namespace(_ root: URL) -> URL { root.appendingPathComponent("import-preparation", isDirectory: true) }

  private static func locked(_ folder: URL) throws -> Int32 {
    let url = folder.appendingPathComponent("operation.lock")
    let descriptor = try url.withUnsafeFileSystemRepresentation { path in
      guard let path else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
      let result = Darwin.open(path, O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, mode_t(0o600))
      guard result >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
      return result
    }
    guard Darwin.flock(descriptor, LOCK_EX | LOCK_NB) == 0 else {
      let code = errno; _ = Darwin.close(descriptor)
      throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
    }
    return descriptor
  }
}
