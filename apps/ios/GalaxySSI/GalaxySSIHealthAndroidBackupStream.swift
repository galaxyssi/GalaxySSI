import CryptoKit
import Foundation

// Android HealthPrivateExportFile uses Tink AES256-GCM-HKDF, 64 KiB, offset zero.
// https://developers.google.com/tink/streaming-aead/aes_gcm_hkdf_streaming
final class GalaxySSIHealthAndroidBackupStream {
  private typealias Failure = GalaxySSIHealthAndroidBackup.Failure
  private let input: FileHandle
  private let check: () throws -> Void
  private let key: SymmetricKey
  private let noncePrefix: Data
  private var plaintext = Data()
  private var offset = 0
  private var lookahead = Data()
  private var segment: UInt64 = 0
  private var finalSegment = false

  init(input: FileHandle, key: SymmetricKey, associatedData: Data,
       check: @escaping () throws -> Void = { try Task.checkCancellation() }) throws {
    self.input = input
    self.check = check
    let header = try Self.readRaw(input, maximum: 40, check: check)
    guard header.count == 40, header.first == 40 else { throw Failure.damaged }
    self.noncePrefix = Data(header.suffix(7))
    self.key = HKDF<SHA256>.deriveKey(inputKeyMaterial: key, salt: Data(header[1..<33]),
                                    info: associatedData, outputByteCount: 32)
  }

  deinit { plaintext.resetBytes(in: plaintext.startIndex..<plaintext.endIndex) }

  static func readRaw(_ input: FileHandle, maximum: Int, check: () throws -> Void) throws -> Data {
    guard (0...262_144).contains(maximum) else { throw Failure.damaged }
    var bytes = Data()
    while bytes.count < maximum {
      try check()
      let next = try input.read(upToCount: maximum - bytes.count) ?? Data()
      if next.isEmpty { break }
      bytes.append(next)
    }
    return bytes
  }

  func read(_ count: Int) throws -> Data {
    guard (0...262_144).contains(count) else { throw Failure.damaged }
    var bytes = Data()
    while bytes.count < count {
      try check()
      if offset == plaintext.count {
        guard try nextSegment(), !plaintext.isEmpty else { throw Failure.damaged }
      }
      let end = min(plaintext.count, offset + count - bytes.count)
      bytes.append(plaintext[offset..<end])
      offset = end
    }
    return bytes
  }

  func integer() throws -> UInt32 {
    try read(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
  }

  func requireAuthenticatedEnd() throws {
    try check()
    if offset == plaintext.count, !finalSegment { _ = try nextSegment() }
    guard finalSegment, offset == plaintext.count, lookahead.isEmpty else { throw Failure.damaged }
  }

  private func nextSegment() throws -> Bool {
    try check()
    guard !finalSegment else { return false }
    guard segment <= UInt64(UInt32.max) else { throw Failure.damaged }
    let maximum = segment == 0 ? 65_536 - 40 : 65_536
    var ciphertext = lookahead
    lookahead = Data()
    ciphertext.append(try Self.readRaw(input, maximum: maximum + 1 - ciphertext.count, check: check))
    let last = ciphertext.count <= maximum
    if !last {
      lookahead = Data(ciphertext.suffix(1))
      ciphertext.removeLast()
    }
    guard ciphertext.count >= 16, segment == 0 || ciphertext.count > 16 else { throw Failure.damaged }
    let index = UInt32(segment)
    var nonce = noncePrefix
    nonce.append(contentsOf: [UInt8((index >> 24) & 255), UInt8((index >> 16) & 255),
                              UInt8((index >> 8) & 255), UInt8(index & 255), last ? 1 : 0])
    let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce),
      ciphertext: Data(ciphertext.dropLast(16)), tag: Data(ciphertext.suffix(16)))
    let decoded = try AES.GCM.open(box, using: key)
    try check()
    plaintext.resetBytes(in: plaintext.startIndex..<plaintext.endIndex)
    plaintext = decoded
    offset = 0
    segment += 1
    finalSegment = last
    return true
  }
}
