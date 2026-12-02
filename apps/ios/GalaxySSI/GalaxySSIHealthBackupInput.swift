import Foundation

enum GalaxySSIHealthBackupInput: Sendable {
  case legacy(Data)
  case android(AndroidSource)

  func passwordAllowed(_ password: String) -> Bool {
    switch self {
    case .legacy: return password.count >= 8
    case .android: return GalaxySSIHealthAndroidBackup.passwordAllowed(password)
    }
  }

  static func select(_ url: URL) throws -> Self {
    try Task.checkCancellation()
    let source = try AndroidSource(url: url)
    let prefix = try source.withInput {
      try GalaxySSIHealthAndroidBackupStream.readRaw($0, maximum: 8, check: { try Task.checkCancellation() })
    }
    if prefix == GalaxySSIHealthAndroidBackup.magic { return .android(source) }
    return .legacy(try GalaxySSIHealthBackupOperation.readInput(url))
  }

  final class AndroidSource: Sendable {
    let url: URL
    private let scoped: Bool

    init(url: URL) throws {
      guard url.isFileURL else { throw GalaxySSIHealthAndroidBackup.Failure.format }
      self.url = url
      scoped = url.startAccessingSecurityScopedResource()
    }

    deinit { if scoped { url.stopAccessingSecurityScopedResource() } }

    func verify(password: String) throws -> GalaxySSIHealthAndroidBackup.Summary {
      try withInput { try GalaxySSIHealthAndroidBackup.verify($0, password: password) }
    }

    func withInput<T>(_ read: (FileHandle) throws -> T) throws -> T {
      try Task.checkCancellation()
      var coordinationError: NSError?
      var result: Result<T, Error>?
      NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { resolved in
        result = Result {
          try Task.checkCancellation()
          let input = try FileHandle(forReadingFrom: resolved)
          defer { try? input.close() }
          return try read(input)
        }
      }
      try Task.checkCancellation()
      if let coordinationError { throw coordinationError }
      guard let result else { throw GalaxySSIHealthAndroidBackup.Failure.format }
      return try result.get()
    }
  }
}
