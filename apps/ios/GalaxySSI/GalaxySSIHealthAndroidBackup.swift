import CryptoKit
import Foundation

enum GalaxySSIHealthAndroidBackup {
  enum Failure: Error { case format, version, password, damaged, profile }
  static let magic = Data("GSSIHBAK".utf8)

  static func passwordAllowed(_ password: String) -> Bool {
    (12...256).contains(password.utf16.count) && password.unicodeScalars.contains {
      let category = $0.properties.generalCategory
      return !(9...13).contains($0.value) && !(28...31).contains($0.value) &&
        category != .spaceSeparator && category != .lineSeparator && category != .paragraphSeparator
    }
  }

  struct Summary: Sendable, Equatable {
    let version: Int
    let records: Int64
    let originals: Int
    let missing: Int
    let linked: Int64
    let secondary: Int64
    let originalBytes: Int64
    let first: Int64
    let last: Int64
  }

  // Integrity verification only. Android clinical value validation and restore are not implied.
  static func verify(_ input: FileHandle, password: String,
                     check: @escaping () throws -> Void = { try Task.checkCancellation() }) throws -> Summary {
    do { return try verifyStream(input, password: password, check: check) }
    catch is CancellationError { throw CancellationError() }
    catch let failure as Failure { throw failure }
    catch { throw Failure.damaged }
  }

  private static func verifyStream(_ input: FileHandle, password: String,
                                   check: @escaping () throws -> Void) throws -> Summary {
    try check()
    let outer = try GalaxySSIHealthAndroidBackupStream.readRaw(input, maximum: 60, check: check)
    guard outer.count == 60, outer.starts(with: magic) else { throw Failure.format }
    let version = outer[8..<12].reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
    guard (1...2).contains(version) else { throw Failure.version }
    guard passwordAllowed(password) else { throw Failure.password }
    let header = Data(outer.prefix(28))
    var master = try GalaxySSIBackupManager.pbkdf2SHA256(password: password, salt: Data(header.suffix(16)),
      iterations: 600_000, keyByteCount: 32)
    defer { master.resetBytes(in: master.startIndex..<master.endIndex) }
    try check()
    let root = SymmetricKey(data: master)
    let proof = SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(
      for: Data("GalaxySSI health backup proof v1".utf8), using: root)))
    guard HMAC<SHA256>.isValidAuthenticationCode(Data(outer.suffix(32)), authenticating: header, using: proof)
    else { throw Failure.password }
    let key = SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(
      for: Data("GalaxySSI health backup stream v1".utf8), using: root)))
    let stream = try GalaxySSIHealthAndroidBackupStream(input: input, key: key, associatedData: header, check: check)
    let decoder = JSONDecoder()
    let manifest = try decoder.decode(Manifest.self, from: frame(stream))
    try manifest.validate(version: Int(version))
    var counter = Counter(manifest: manifest)
    for _ in 0..<manifest.originals {
      try check()
      let original = try decoder.decode(Original.self, from: frame(stream))
      try counter.original(original)
      if original.present {
        var hash = SHA256(), remaining = original.bytes
        while remaining > 0 {
          try check()
          let bytes = try stream.read(Int(min(remaining, 65_536)))
          hash.update(data: bytes)
          remaining -= Int64(bytes.count)
        }
        guard hash.finalize().map({ String(format: "%02x", $0) }).joined() == original.sha256 else { throw Failure.damaged }
      }
    }
    for _ in 0..<manifest.records {
      try check()
      let record = try decoder.decode(Record.self, from: frame(stream))
      try counter.record(record)
      if version >= 2 {
        while true {
          try check()
          let count = try stream.integer()
          if count == 0 { break }
          let evidence = try decoder.decode(Evidence.self, from: frame(stream, count: count))
          try counter.secondary(evidence, source: record.source)
        }
      }
    }
    try counter.finish()
    guard try stream.integer() == 0x47484245 else { throw Failure.damaged }
    try stream.requireAuthenticatedEnd()
    try check()
    return Summary(version: Int(version), records: manifest.records, originals: manifest.originals,
      missing: manifest.missing, linked: manifest.linked, secondary: manifest.secondary ?? 0,
      originalBytes: manifest.originalBytes, first: manifest.first, last: manifest.last)
  }

  private static func frame(_ stream: GalaxySSIHealthAndroidBackupStream, count: UInt32? = nil) throws -> Data {
    let size: UInt32
    if let count { size = count } else { size = try stream.integer() }
    guard (1...262_144).contains(size) else { throw Failure.damaged }
    let bytes = try stream.read(Int(size))
    // Bound nesting before JSONDecoder allocates nested containers; decoding still owns JSON syntax.
    var depth = 0, quoted = false, escaped = false
    for byte in bytes {
      if quoted {
        if escaped { escaped = false }
        else if byte == 92 { escaped = true }
        else if byte == 34 { quoted = false }
      } else if byte == 34 { quoted = true }
      else if byte == 123 || byte == 91 { depth += 1 }
      else if byte == 125 || byte == 93 { depth -= 1 }
      guard (0...64).contains(depth) else { throw Failure.damaged }
    }
    guard !quoted, depth == 0 else { throw Failure.damaged }
    return bytes
  }

  private static func uuid(_ value: String) -> Bool { UUID(uuidString: value)?.uuidString.lowercased() == value }
  private static func digest(_ value: String) -> Bool {
    value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
  }

  private struct Manifest: Decodable {
    let id: String, profile: String, owner: String
    let createdAt: Int64, records: Int64, linked: Int64, originalBytes: Int64, first: Int64, last: Int64
    let originals: Int, missing: Int
    let secondary: Int64?
    enum CodingKeys: String, CodingKey {
      case id, profile, owner, records, originals, missing, linked, first, last, secondary
      case createdAt = "created_at", originalBytes = "original_bytes"
    }
    func validate(version: Int) throws {
      guard profile == "self" else { throw Failure.profile }
      guard GalaxySSIHealthAndroidBackup.uuid(id), createdAt > 0, owner.utf16.count <= 120,
            !owner.unicodeScalars.contains(where: { $0.value < 32 || (127...159).contains($0.value) }),
            records >= 0, (0...100_000).contains(originals), (0...originals).contains(missing),
            (0...records).contains(linked), originalBytes >= 0, first >= 0, last >= first,
            (secondary ?? 0) >= 0, version >= 2 || (secondary ?? 0) == 0,
            (records > 0 ? first > 0 : first == 0 && last == 0 && (secondary ?? 0) == 0)
      else { throw Failure.damaged }
      guard version < 2 || secondary != nil else { throw Failure.damaged }
    }
  }

  private struct Original: Decodable {
    let id: String, name: String, mime: String, sha256: String, source: String
    let bytes: Int64, importedAt: Int64
    let present: Bool
    enum CodingKeys: String, CodingKey { case id, name, mime, sha256, source, bytes, present; case importedAt = "imported_at" }
    var valid: Bool {
      GalaxySSIHealthAndroidBackup.uuid(id) && !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && name.utf16.count <= 240 &&
        mime.utf16.count <= 120 && bytes > 0 && GalaxySSIHealthAndroidBackup.digest(sha256) && importedAt > 0 && source.utf16.count <= 120
    }
  }

  private struct Record: Decodable {
    let format: Int, id: String, revision: Int64, receivedAt: Int64, source: String, profile: String, draft: Draft
    enum CodingKeys: String, CodingKey { case format, id, revision, source, draft; case receivedAt = "received_at", profile = "profile_id" }
  }
  private struct Draft: Decodable {
    let measuredAt: Int64, recordID: String, revision: Int64
    let evidence: Evidence?
    enum CodingKeys: String, CodingKey { case revision, evidence; case measuredAt = "measured_at", recordID = "record_id" }
  }

  private struct Evidence: Decodable {
    let original: String, job: String, candidate: String, sha256: String, page: Int64, text: String, confirmed: Bool
    let boxes: [[Int]]
    let documentPage: Int64?, kind: String?, tableRow: Int64?, tableSheet: String?, recognition: String?
    enum CodingKeys: String, CodingKey {
      case original, job, candidate, sha256, page, text, confirmed, boxes, kind, recognition
      case documentPage = "document_page", tableRow = "table_row", tableSheet = "table_sheet"
    }
    var resolvedKind: String { kind ?? "ocr" }
    var valid: Bool {
      let row = tableRow ?? 0, sheet = tableSheet ?? "", document = documentPage ?? 0, engine = recognition ?? "OCR"
      return GalaxySSIHealthAndroidBackup.uuid(original) && GalaxySSIHealthAndroidBackup.uuid(job) && (1...80).contains(candidate.utf8.count) &&
        candidate.utf8.allSatisfy { (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95 } &&
        GalaxySSIHealthAndroidBackup.digest(sha256) && page > 0 && document >= 0 && text.utf16.count <= 8_000 && sheet.utf16.count <= 200 &&
        ["OCR", "PDF_TEXT", "MODEL"].contains(engine) &&
        ((resolvedKind == "ocr" && row == 0 && sheet.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) ||
         (resolvedKind == "table" && row > 0 && document == 0 && boxes.isEmpty && engine == "OCR")) &&
        boxes.allSatisfy { $0.count == 4 && $0.allSatisfy { (0...1_000).contains($0) } && $0[0] <= $0[2] && $0[1] <= $0[3] }
    }
  }

  private struct Counter {
    let manifest: Manifest
    private var byID: [String: String] = [:]
    private var previousOriginal = "", previousRecord = ""
    private var missing = 0
    private var linked: Int64 = 0, secondaryCount: Int64 = 0, count: Int64 = 0, bytes: Int64 = 0
    private var first = Int64.max, last: Int64 = 0
    private let maximumMeasurementTime = GalaxySSIBackupManager.currentTimestampMilliseconds() + 60_000

    init(manifest: Manifest) { self.manifest = manifest }

    mutating func original(_ value: Original) throws {
      guard byID.count < manifest.originals, value.valid, value.id > previousOriginal else { throw Failure.damaged }
      previousOriginal = value.id
      byID[value.id] = value.sha256
      if value.present {
        let (next, overflow) = bytes.addingReportingOverflow(value.bytes)
        guard !overflow else { throw Failure.damaged }
        bytes = next
      } else { missing += 1 }
    }

    mutating func record(_ value: Record) throws {
      guard value.profile == "self" else { throw Failure.profile }
      guard count < manifest.records, value.format == 1, GalaxySSIHealthAndroidBackup.uuid(value.id), value.id > previousRecord,
            value.revision > 0, value.receivedAt > 0, value.draft.measuredAt > 0, value.draft.measuredAt <= maximumMeasurementTime,
            value.draft.recordID.isEmpty, value.draft.revision == 0, (1...120).contains(value.source.utf16.count)
      else { throw Failure.damaged }
      if let evidence = value.draft.evidence {
        guard evidence.valid, evidence.confirmed, byID[evidence.original] == evidence.sha256 else { throw Failure.damaged }
        linked += 1
      }
      previousRecord = value.id
      first = min(first, value.draft.measuredAt)
      last = max(last, value.draft.measuredAt)
      count += 1
    }

    mutating func secondary(_ evidence: Evidence, source: String) throws {
      guard secondaryCount < (manifest.secondary ?? 0) else { throw Failure.damaged }
      try link(evidence, source: source)
      secondaryCount += 1
    }

    private func link(_ value: Evidence, source: String) throws {
      guard value.valid, value.confirmed, value.resolvedKind == source, byID[value.original] == value.sha256
      else { throw Failure.damaged }
    }

    func finish() throws {
      guard byID.count == manifest.originals, missing == manifest.missing, count == manifest.records,
            bytes == manifest.originalBytes, linked == manifest.linked, secondaryCount == (manifest.secondary ?? 0),
            (count == 0 ? 0 : first) == manifest.first, last == manifest.last else { throw Failure.damaged }
    }
  }
}
