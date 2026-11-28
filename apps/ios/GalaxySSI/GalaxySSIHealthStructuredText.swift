import Foundation

enum GalaxySSIHealthStructuredText {
  static let maximumBytes = 2 * 1024 * 1024
  static let maximumCellUnits = 16_384

  static func decode(_ data: Data) throws -> String {
    guard !data.isEmpty, data.count <= maximumBytes else { throw GalaxySSIHealthTableImport.Failure.limit }
    let encoding: String.Encoding, skip: Int
    if data.starts(with: [0xff, 0xfe]) { encoding = .utf16LittleEndian; skip = 2 }
    else if data.starts(with: [0xfe, 0xff]) { encoding = .utf16BigEndian; skip = 2 }
    else { encoding = .utf8; skip = data.starts(with: [0xef, 0xbb, 0xbf]) ? 3 : 0 }
    let payload = data.dropFirst(skip)
    guard let text = String(data: payload, encoding: encoding), text.data(using: encoding) == payload
    else { throw GalaxySSIHealthTableImport.Failure.malformed }
    return text
  }

  static func clipped(_ text: String, limit: Int = 512) -> String {
    guard limit > 0 else { return "" }
    guard text.utf16.count > limit else { return text }
    return String(decoding: text.utf16.prefix(limit - 1), as: UTF16.self) + "\u{2026}"
  }
}
