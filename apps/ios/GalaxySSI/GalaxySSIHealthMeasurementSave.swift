import Foundation

enum GalaxySSIHealthMeasurementSave {
  struct Scope: Equatable, Sendable {
    let owner: String
    let dataset: URL?
  }

  struct Request: Equatable, Sendable {
    let token = UUID()
    let scope: Scope
    let receipt: UUID
    let format: String
    let rows: Int
    let includesOriginals: Bool
    let bytes: Int
    let sha256: String

    func matches(_ current: Request?, scope: Scope) -> Bool {
      current == self && self.scope == scope
    }

    func mayPublish(_ current: Request?, scope: Scope, active: Bool, unlocked: Bool) -> Bool {
      matches(current, scope: scope) && active && unlocked
    }

    func matches(_ entry: GalaxySSIHealthMeasurementExport.Receipt) -> Bool {
      entry.id == receipt && entry.format.rawValue == format && entry.rows == rows && entry.includesOriginals == includesOriginals
    }
  }

  struct Verification: Equatable, Sendable {
    let request: Request
    let destination: URL
  }

  struct Preparation: Equatable, Sendable {
    let token = UUID()
    let scope: Scope

    func mayPublish(_ current: Preparation?, scope: Scope, active: Bool, unlocked: Bool) -> Bool {
      current == self && self.scope == scope && active && unlocked
    }
  }

  static func encode(_ records: GalaxySSIHealthMeasurementExport.EncodingInput,
                     format: GalaxySSIHealthMeasurementExport.Format,
                     bundle: GalaxySSIHealthLinkedExport.EncodingInput?, cancellation: Progress) throws -> Data {
    try checkCancellation(cancellation)
    let data = try GalaxySSIHealthMeasurementExport.encode(records, as: format)
    try checkCancellation(cancellation)
    let result = try bundle?.zip(measurements: data) ?? data
    try checkCancellation(cancellation)
    return result
  }

  private static func checkCancellation(_ cancellation: Progress?) throws {
    if cancellation?.isCancelled == true { throw CancellationError() }
    try Task.checkCancellation()
  }

  static func verify(_ input: Verification, cancellation: Progress? = nil) throws -> Bool {
    let check = { try checkCancellation(cancellation) }
    try check()
    guard input.destination.isFileURL, (1...GalaxySSIHealthOriginalStore.maximumScopedExportBytes).contains(input.request.bytes) else { return false }
    let matched = try GalaxySSIHealthOriginalStore.verifyDestination(input.destination,
      bytes: input.request.bytes, sha256: input.request.sha256, checkCancellation: check)
    try check()
    return matched
  }

  @MainActor
  static func finish(_ request: Request, records: GalaxySSIHealthRecords, verified: Bool) throws -> Bool {
    guard request.scope == Scope(owner: records.owner, dataset: records.isolatedFile),
          let before = try records.load().measurementExports?.first(where: { $0.id == request.receipt }),
          request.matches(before), before.status == .prepared else { return false }
    try records.finishMeasurementExport(request.receipt, verified: verified)
    guard let after = try records.load().measurementExports?.first(where: { $0.id == request.receipt }) else { return false }
    return request.matches(after) && after.status == (verified ? .verified : .unverified)
  }
}
