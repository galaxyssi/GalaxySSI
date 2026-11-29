import Foundation

enum GalaxySSIHealthSingleOriginalSave {
  struct Scope: Equatable, Sendable {
    let owner: String
    let dataset: URL?
    let directory: URL?
  }

  struct Request: Equatable, Sendable {
    let token = UUID()
    let scope: Scope
    let original: GalaxySSIHealthOriginalStore.Original

    func matches(_ current: Request?, scope: Scope) -> Bool {
      current == self && self.scope == scope
    }

    func mayPublish(_ current: Request?, scope: Scope, active: Bool, unlocked: Bool) -> Bool {
      matches(current, scope: scope) && active && unlocked
    }
  }

  struct Verification: Equatable, Sendable {
    let request: Request
    let destination: URL
  }

  static func verify(_ input: Verification, cancellation: Progress) throws -> Bool {
    func checkpoint() throws {
      if cancellation.isCancelled { throw CancellationError() }
      try Task.checkCancellation()
    }
    try checkpoint()
    guard input.destination.isFileURL, input.request.original.bytes > 0 else { return false }
    let result = try GalaxySSIHealthOriginalStore.verifyDestination(input.destination,
      bytes: input.request.original.bytes, sha256: input.request.original.sha256)
    try checkpoint()
    return result
  }

  @MainActor
  static func finish(_ request: Request, store: GalaxySSIHealthOriginalStore, verified: Bool,
                     proof: GalaxySSIHealthOriginalStore.SingleSaveProof? = nil) throws -> Bool {
    guard request.scope == Scope(owner: store.owner, dataset: store.restoreRecordsFile, directory: store.fixtureDirectory)
    else { throw GalaxySSIHealthOriginalStore.Failure.stale }
    if let proof {
      guard proof.original == request.original else { throw GalaxySSIHealthOriginalStore.Failure.stale }
      return try store.finishSingleSave(proof, destinationVerified: verified)
    }
    return try store.finishSingleSave(request.original, destinationVerified: verified)
  }
}
