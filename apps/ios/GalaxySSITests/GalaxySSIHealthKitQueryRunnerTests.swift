import HealthKit
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthKitQueryRunnerTests: XCTestCase {
  typealias Runner = GalaxySSIHealthKitQueryRunner

  @MainActor
  func testCancellationBeforeStartDoesNotExecuteAQuery() async throws {
    let h = Harness()
    let task = Task { try await h.run() }
    task.cancel()
    await cancelled(task)
    XCTAssertTrue(h.executed.isEmpty)
    XCTAssertTrue(h.stopped.isEmpty)
  }

  @MainActor
  func testCancellationStopsExactlyTheOwnedQueryBeforeLateCompletion() async throws {
    let h = Harness(), task = Task { try await h.run() }
    try await started(h, count: 1)
    h.onStop = { [weak h] in h?.completions.first?(.success(.total(99))) }
    task.cancel()
    await cancelled(task)
    XCTAssertEqual(h.stopped.count, 1)
    XCTAssertTrue(h.stopped.first === h.executed.first)
    h.completions[0](.success(.total(100)))
    for _ in 0..<5 { await Task.yield() }
    XCTAssertEqual(h.stopped.count, 1)
  }

  @MainActor
  func testDuplicateCompletionDoesNotResumeTwiceOrStopSuccessfulQuery() async throws {
    let h = Harness(), task = Task { try await h.run() }
    try await started(h, count: 1)
    h.completions[0](.success(.total(12)))
    h.completions[0](.success(.total(34)))
    guard case .total(let total) = try await task.value else { return XCTFail("Wrong result kind") }
    XCTAssertEqual(total, 12)
    XCTAssertTrue(h.stopped.isEmpty)
  }

  @MainActor
  func testConcurrentReadCannotReplaceTheCurrentContinuation() async throws {
    let h = Harness(), first = Task { try await h.run() }
    try await started(h, count: 1)
    do { _ = try await h.run(); XCTFail("Overlapping query was accepted") }
    catch { XCTAssertTrue(error is Runner.Failure) }
    XCTAssertEqual(h.executed.count, 1)
    h.completions[0](.success(.total(nil)))
    _ = try await first.value
    XCTAssertTrue(h.stopped.isEmpty)
  }

  @MainActor
  func testFailureReleasesTheSlotForAnotherQuery() async throws {
    let h = Harness(), first = Task { try await h.run() }
    try await started(h, count: 1)
    h.completions[0](.failure(FixtureFailure.failed))
    do { _ = try await first.value; XCTFail("Failure was lost") }
    catch { XCTAssertTrue(error is FixtureFailure) }
    let second = Task { try await h.run() }
    try await started(h, count: 2)
    h.completions[1](.success(.samples([])))
    guard case .samples(let rows) = try await second.value else { return XCTFail("Wrong result kind") }
    XCTAssertTrue(rows.isEmpty)
    XCTAssertTrue(h.stopped.isEmpty)
  }

  @MainActor
  func testOldCallbackCannotFinishAReplacementQuery() async throws {
    let h = Harness(), old = Task { try await h.run() }
    try await started(h, count: 1)
    old.cancel(); await cancelled(old)
    let current = Task { let result = try await h.run(); h.completed += 1; return result }
    try await started(h, count: 2)
    h.completions[0](.success(.total(99)))
    for _ in 0..<5 { await Task.yield() }
    XCTAssertEqual(h.completed, 0)
    h.completions[1](.success(.total(2)))
    guard case .total(let total) = try await current.value else { return XCTFail("Wrong result kind") }
    XCTAssertEqual(total, 2)
    XCTAssertEqual(h.completed, 1)
  }

  func testRequestRequiresTheExactAttemptOwnerAndDataset() {
    let file = URL(fileURLWithPath: "/synthetic/records")
    let request = GalaxySSIHealthKitImportRequest(owner: "fixture", dataset: file)
    XCTAssertTrue(request.matches(request, owner: "fixture", dataset: file))
    XCTAssertFalse(request.matches(nil, owner: "fixture", dataset: file))
    XCTAssertFalse(request.matches(request, owner: "other", dataset: file))
    XCTAssertFalse(request.matches(request, owner: "fixture", dataset: nil))
    XCTAssertFalse(request.matches(.init(owner: "fixture", dataset: file), owner: "fixture", dataset: file))
  }

  @MainActor
  private func started(_ h: Harness, count: Int) async throws {
    for _ in 0..<1_000 {
      if h.completions.count >= count { return }
      await Task.yield()
    }
    XCTFail("Synthetic query did not start")
    throw FixtureFailure.failed
  }

  @MainActor
  private func cancelled(_ task: Task<Runner.Value, Error>) async {
    do { _ = try await task.value; XCTFail("Cancelled query returned data") }
    catch { XCTAssertTrue(error is CancellationError) }
  }

  private enum FixtureFailure: Error { case failed }

  @MainActor
  private final class Harness {
    var executed: [HKQuery] = []
    var stopped: [HKQuery] = []
    var completions: [Runner.Completion] = []
    var completed = 0
    var onStop: (() -> Void)?
    lazy var runner = Runner(execute: { [weak self] in self?.executed.append($0) }, stop: { [weak self] query in
      self?.stopped.append(query); self?.onStop?()
    })
    func run() async throws -> Runner.Value {
      try await runner.run { completion in
        completions.append(completion)
        return HKStatisticsQuery(quantityType: HKObjectType.quantityType(forIdentifier: .bodyMass)!,
          quantitySamplePredicate: nil, options: .discreteAverage) { _, _, _ in }
      }
    }
  }
}
