@preconcurrency import HealthKit
import Foundation

@MainActor
final class GalaxySSIHealthKitQueryRunner {
  // HealthKit samples are immutable snapshots; callbacks transfer them to the main actor.
  enum Value: @unchecked Sendable { case samples([HKSample]), total(Double?) }
  enum Failure: Error { case busy }
  typealias Completion = @Sendable (Result<Value, Error>) -> Void
  private let execute: (HKQuery) -> Void
  private let stop: (HKQuery) -> Void
  private var pending: (id: UUID, query: HKQuery, continuation: CheckedContinuation<Value, Error>)?

  init(execute: @escaping (HKQuery) -> Void, stop: @escaping (HKQuery) -> Void) {
    self.execute = execute; self.stop = stop
  }

  func run(_ make: (@escaping Completion) -> HKQuery) async throws -> Value {
    let id = UUID()
    let value = try await withTaskCancellationHandler(operation: {
      try Task.checkCancellation()
      return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Value, Error>) in
        guard pending == nil else { continuation.resume(throwing: Failure.busy); return }
        let query = make { [weak self] result in
          Task { @MainActor [weak self] in self?.finish(id, result: result) }
        }
        pending = (id, query, continuation)
        execute(query)
      }
    }, onCancel: { [weak self] in
      Task { @MainActor [weak self] in self?.finish(id, result: .failure(CancellationError()), cancel: true) }
    })
    try Task.checkCancellation()
    return value
  }

  private func finish(_ id: UUID, result: Result<Value, Error>, cancel: Bool = false) {
    guard let pending, pending.id == id else { return }
    self.pending = nil
    if cancel { stop(pending.query) }
    pending.continuation.resume(with: result)
  }
}

struct GalaxySSIHealthKitImportRequest: Equatable {
  let id = UUID()
  let owner: String
  let dataset: URL?

  func matches(_ current: Self?, owner: String, dataset: URL?) -> Bool {
    current == self && self.owner == owner && self.dataset == dataset
  }
}
