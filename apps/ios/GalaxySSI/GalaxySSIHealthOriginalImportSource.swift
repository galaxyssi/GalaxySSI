import Foundation

enum GalaxySSIHealthOriginalImportSource {
  struct Scope: Equatable, Sendable {
    let id = UUID()
    let owner: String
    let dataset: URL?
    let root: URL?

    func matches(owner: String, dataset: URL?, root: URL?) -> Bool {
      self.owner == owner && self.dataset == dataset && self.root == root
    }
  }

  struct Request: Equatable, Sendable {
    let scope: Scope
    let url: URL
  }

  typealias Source = GalaxySSIHealthOriginalStore.ImportInput

  static func read(_ url: URL) throws -> Source {
    try Task.checkCancellation()
    guard url.isFileURL else { throw GalaxySSIHealthOriginalStore.Failure.invalid }
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    let input = try FileHandle(forReadingFrom: url)
    defer { try? input.close() }
    let budget = GalaxySSIHealthStructuredOriginal.extensions.contains(url.pathExtension.lowercased())
      ? GalaxySSIHealthOriginalStore.maximumStructuredFileBytes : GalaxySSIHealthOriginalStore.maximumFileBytes
    var data = Data()
    while data.count <= budget {
      try Task.checkCancellation()
      let chunk = try input.read(upToCount: min(64 * 1024, budget + 1 - data.count)) ?? Data()
      if chunk.isEmpty { break }
      data.append(chunk)
    }
    guard !data.isEmpty, data.count <= budget else { throw GalaxySSIHealthOriginalStore.Failure.limit }
    try Task.checkCancellation()
    return try GalaxySSIHealthOriginalStore.prepareImportInput(data, name: url.lastPathComponent)
  }
}
