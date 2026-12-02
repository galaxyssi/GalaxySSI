import CryptoKit
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthAndroidBackupTests: XCTestCase {
  private let password = "synthetic passphrase"
  private let originalID = "11111111-1111-4111-8111-111111111111"
  private let recordID = "22222222-2222-4222-8222-222222222222"

  func testVersionOneEmptyBackupHasAuthenticatedEnd() throws {
    let value = try verify(package(version: 1, record: false))
    XCTAssertEqual(value.version, 1)
    XCTAssertEqual(value.records, 0)
    XCTAssertEqual(value.originals, 0)
  }

  func testVersionTwoOriginalSpansManySegments() throws {
    let data = Data(repeating: 0x63, count: 2 * 1024 * 1024)
    let value = try verify(package(original: data))
    XCTAssertEqual(value.originalBytes, Int64(data.count))
    XCTAssertEqual(value.records, 1)
    XCTAssertEqual(value.linked, 1)
    XCTAssertEqual(value.originals, 1)
  }

  func testMissingOriginalIsExplicitlyIncomplete() throws {
    let value = try verify(package(original: Data("synthetic missing original".utf8), missing: true))
    XCTAssertEqual(value.missing, 1)
    XCTAssertEqual(value.originalBytes, 0)
    XCTAssertEqual(value.linked, 1)
  }

  func testVersionTwoSecondaryLinksAreCountedWithoutRestoring() throws {
    let value = try verify(package(original: Data("synthetic source".utf8), secondary: true))
    XCTAssertEqual(value.records, 1)
    XCTAssertEqual(value.linked, 1)
    XCTAssertEqual(value.secondary, 1)
  }

  func testPrimaryEvidenceMayKeepItsKindAfterRecordSourceChanges() throws {
    let value = try verify(package(original: Data("synthetic retained source".utf8), sourceOverride: "manual"))
    XCTAssertEqual(value.records, 1)
    XCTAssertEqual(value.linked, 1)
    XCTAssertEqual(value.secondary, 0)
  }

  func testWrongPasswordCannotReturnASummary() throws {
    let data = try package(record: false)
    XCTAssertThrowsError(try verify(data, password: "another synthetic password"))
  }

  func testHeaderChangeCannotReturnASummary() throws {
    var data = try package(record: false)
    data[15] ^= 1
    XCTAssertThrowsError(try verify(data))
  }

  func testTruncatedOrAppendedCiphertextCannotReturnASummary() throws {
    let data = try package(record: false)
    XCTAssertThrowsError(try verify(Data(data.dropLast())))
    XCTAssertThrowsError(try verify(data + Data([0])))
  }

  func testOriginalDigestAndManifestCountAreEnforced() throws {
    XCTAssertThrowsError(try verify(package(original: Data("synthetic original".utf8), badDigest: true)))
    XCTAssertThrowsError(try verify(package(record: true, badCount: true)))
  }

  func testUnsupportedVersionCannotReturnASummary() throws {
    var data = try package(record: false)
    data.replaceSubrange(8..<12, with: integer(3))
    XCTAssertThrowsError(try verify(data))
  }

  func testCancellationIsNotReportedAsSuccessfulVerification() throws {
    let data = try package(original: Data(repeating: 3, count: 2 * 1024 * 1024))
    var checks = 0
    XCTAssertThrowsError(try verify(data, check: {
      checks += 1
      if checks > 20 { throw CancellationError() }
    })) { XCTAssertTrue($0 is CancellationError) }
  }

  func testAndroidPasswordUsesUtf16AndKotlinWhitespaceRules() {
    XCTAssertFalse(GalaxySSIHealthAndroidBackup.passwordAllowed(String(repeating: " ", count: 12)))
    XCTAssertFalse(GalaxySSIHealthAndroidBackup.passwordAllowed("short"))
    XCTAssertFalse(GalaxySSIHealthAndroidBackup.passwordAllowed(String(repeating: "a", count: 257)))
    XCTAssertTrue(GalaxySSIHealthAndroidBackup.passwordAllowed(String(repeating: "\u{1f600}", count: 6)))
    XCTAssertFalse(GalaxySSIHealthAndroidBackup.passwordAllowed(String(repeating: "\u{001c}", count: 12)))
    XCTAssertTrue(GalaxySSIHealthAndroidBackup.passwordAllowed(String(repeating: "\u{0085}", count: 12)))
    XCTAssertFalse(GalaxySSIHealthBackupInput.legacy(Data()).passwordAllowed(String(repeating: "\u{1f600}", count: 4)))
  }

  private func verify(_ data: Data, password: String? = nil,
                      check: @escaping () throws -> Void = { try Task.checkCancellation() }) throws -> GalaxySSIHealthAndroidBackup.Summary {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: url) }
    try data.write(to: url, options: .completeFileProtection)
    let input = try FileHandle(forReadingFrom: url)
    defer { try? input.close() }
    return try GalaxySSIHealthAndroidBackup.verify(input, password: password ?? self.password, check: check)
  }

  private func integer(_ value: UInt32) -> Data {
    Data([UInt8((value >> 24) & 255), UInt8((value >> 16) & 255), UInt8((value >> 8) & 255), UInt8(value & 255)])
  }

  private func frame(_ value: [String: Any]) throws -> Data {
    let data = try JSONSerialization.data(withJSONObject: value, options: .sortedKeys)
    return integer(UInt32(data.count)) + data
  }

  // Deterministic synthetic wire fixture. It is not evidence of an executed Android/iOS round trip.
  private func package(version: UInt32 = 2, original: Data? = nil, missing: Bool = false,
                       record: Bool = true, secondary: Bool = false, badDigest: Bool = false, badCount: Bool = false,
                       sourceOverride: String? = nil) throws -> Data {
    let digest = original.map { SHA256.hash(data: $0).map { String(format: "%02x", $0) }.joined() } ?? ""
    let time: Int64 = 1_735_732_800_000
    var manifest: [String: Any] = ["id": "33333333-3333-4333-8333-333333333333", "created_at": time,
      "profile": "self", "owner": "synthetic-owner", "records": record && !badCount ? 1 : 0,
      "originals": original == nil ? 0 : 1, "missing": missing && original != nil ? 1 : 0,
      "linked": record && original != nil ? 1 : 0, "original_bytes": missing ? 0 : original?.count ?? 0,
      "first": record ? time : 0, "last": record ? time : 0]
    if version >= 2 { manifest["secondary"] = secondary ? 1 : 0 }
    var plaintext = try frame(manifest)
    if let original {
      plaintext.append(try frame(["id": originalID, "name": "synthetic.txt", "mime": "text/plain", "bytes": original.count,
        "sha256": badDigest ? String(repeating: "0", count: 64) : digest, "imported_at": time, "source": "file", "present": !missing]))
      if !missing { plaintext.append(original) }
    }
    if record {
      var draft: [String: Any] = ["metric": "WEIGHT", "values": ["weight": "60"], "unit": "kg", "component_units": ["weight": "kg"],
        "measured_at": time, "condition": "unspecified", "side": "unspecified", "note": "", "record_id": "", "revision": 0]
      let evidence: [String: Any] = ["original": originalID, "job": "44444444-4444-4444-8444-444444444444", "candidate": "synthetic",
        "sha256": digest, "page": 1, "text": "synthetic source", "boxes": [], "confirmed": true,
        "document_page": 0, "kind": "ocr", "table_row": 0, "table_sheet": ""]
      if original != nil { draft["evidence"] = evidence }
      plaintext.append(try frame(["format": 1, "id": recordID, "revision": 1, "received_at": time,
        "source": sourceOverride ?? (original == nil ? "manual" : "ocr"), "profile_id": "self", "draft": draft]))
      if version >= 2 {
        if secondary { plaintext.append(try frame(evidence)) }
        plaintext.append(integer(0))
      }
    }
    plaintext.append(integer(0x47484245))
    let header = Data("GSSIHBAK".utf8) + integer(version) + Data(repeating: 1, count: 16)
    let master = SymmetricKey(data: try GalaxySSIBackupManager.pbkdf2SHA256(password: password,
      salt: Data(repeating: 1, count: 16), iterations: 600_000, keyByteCount: 32))
    let proof = SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(for: Data("GalaxySSI health backup proof v1".utf8), using: master)))
    let streamKey = SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(for: Data("GalaxySSI health backup stream v1".utf8), using: master)))
    let salt = Data(repeating: 2, count: 32), prefix = Data(repeating: 3, count: 7)
    let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: streamKey, salt: salt, info: header, outputByteCount: 32)
    var output = header + Data(HMAC<SHA256>.authenticationCode(for: header, using: proof)) + Data([40]) + salt + prefix
    var offset = 0, index: UInt32 = 0
    repeat {
      let size = min(index == 0 ? 65_480 : 65_520, plaintext.count - offset)
      let end = offset + size, last = end == plaintext.count
      let nonce = try AES.GCM.Nonce(data: prefix + integer(index) + Data([last ? 1 : 0]))
      let sealed = try AES.GCM.seal(Data(plaintext[offset..<end]), using: key, nonce: nonce)
      output.append(sealed.ciphertext); output.append(sealed.tag)
      offset = end; index += 1
      if last { break }
    } while true
    return output
  }
}
