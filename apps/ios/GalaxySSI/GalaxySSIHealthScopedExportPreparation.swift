import Darwin
import Foundation

final class GalaxySSIHealthScopedExportPreparation: Sendable {
  struct Stamp: Equatable, Sendable {
    let inode: UInt64
    let bytes: UInt64
    let modified: Date
  }
  private struct Budget: Codable { let bytes: Int }
  let id: UUID
  let file: URL
  private let folder: URL
  private let descriptor: Int32

  private init(id: UUID, folder: URL, descriptor: Int32) {
    self.id = id; self.folder = folder; self.descriptor = descriptor
    file = folder.appendingPathComponent("payload")
  }
  deinit { discard(); _ = Darwin.close(descriptor) }
  func discard() { try? FileManager.default.removeItem(at: folder) }

  // Call creation/accounting only under the store's restore lease, never held by a worker.
  static func make(in root: URL, bytes: Int) throws -> GalaxySSIHealthScopedExportPreparation {
    guard (1...GalaxySSIHealthOriginalStore.maximumScopedExportBytes + 28).contains(bytes)
    else { throw GalaxySSIHealthOriginalStore.Failure.limit }
    let id = UUID(), folder = namespace(root).appendingPathComponent(id.uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.complete])
    let descriptor: Int32
    do { descriptor = try lock(folder) }
    catch { try? FileManager.default.removeItem(at: folder); throw error }
    do {
      try JSONEncoder().encode(Budget(bytes: bytes)).write(to: folder.appendingPathComponent("budget"),
        options: [.atomic, .completeFileProtection])
      return .init(id: id, folder: folder, descriptor: descriptor)
    } catch {
      _ = Darwin.close(descriptor); try? FileManager.default.removeItem(at: folder); throw error
    }
  }

  static func occupied(in root: URL, maximumReservation: Int) throws -> Int {
    let base = namespace(root), manager = FileManager.default
    guard manager.fileExists(atPath: base.path) else { return 0 }
    var total = 0
    for folder in try manager.contentsOfDirectory(at: base, includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey]) {
      guard UUID(uuidString: folder.lastPathComponent) != nil else { continue }
      let values: URLResourceValues
      do { values = try folder.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey]) }
      catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { continue }
      guard values.isDirectory == true, values.isSymbolicLink != true else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
      do {
        let descriptor = try lock(folder)
        defer { _ = Darwin.close(descriptor) }
        try manager.removeItem(at: folder)
      } catch let error as POSIXError where error.code.rawValue == EWOULDBLOCK || error.code.rawValue == EAGAIN {
        do {
          let handle = try FileHandle(forReadingFrom: folder.appendingPathComponent("budget"))
          defer { try? handle.close() }
          let data = try handle.read(upToCount: 129) ?? Data()
          guard data.count <= 128 else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
          let budget = try JSONDecoder().decode(Budget.self, from: data).bytes
          guard (1...maximumReservation).contains(budget), budget <= 160 * 1024 * 1024 - total
          else { throw GalaxySSIHealthOriginalStore.Failure.limit }
          total += budget
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
          guard !manager.fileExists(atPath: folder.path) else { throw error }
        }
      } catch let error as POSIXError where error.code == .ENOENT { continue }
    }
    return total
  }

  static func stamp(_ file: URL) throws -> Stamp {
    let values = try file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
    let attributes = try FileManager.default.attributesOfItem(atPath: file.path)
    guard values.isRegularFile == true, values.isSymbolicLink != true,
          let inode = attributes[.systemFileNumber] as? NSNumber, let bytes = attributes[.size] as? NSNumber,
          let modified = attributes[.modificationDate] as? Date else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
    return .init(inode: inode.uint64Value, bytes: bytes.uint64Value, modified: modified)
  }

  private static func namespace(_ root: URL) -> URL { root.appendingPathComponent("preparation", isDirectory: true) }
  private static func lock(_ folder: URL) throws -> Int32 {
    let descriptor = try folder.appendingPathComponent("operation.lock").withUnsafeFileSystemRepresentation { path in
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
