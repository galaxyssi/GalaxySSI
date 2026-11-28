import Foundation

enum GalaxySSIHealthStructuredJSON {
  static let whitespace = CharacterSet(charactersIn: " \t\r\n")
  private static let number = try? NSRegularExpression(pattern: #"\A-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?\z"#)

  static func validatedText(_ data: Data) throws -> String {
    try validatedText(GalaxySSIHealthStructuredText.decode(data))
  }

  static func validatedText(_ text: String) throws -> String {
    guard text.utf8.count <= GalaxySSIHealthStructuredText.maximumBytes * 2
    else { throw GalaxySSIHealthTableImport.Failure.limit }
    let text = text.trimmingCharacters(in: whitespace)
    if text.isEmpty { return text }
    let masked = try structuralInput(text)
    _ = try JSONSerialization.jsonObject(with: masked, options: [.fragmentsAllowed])
    try Task.checkCancellation()
    return text
  }

  private static func structuralInput(_ text: String) throws -> Data {
    let bytes = Array(text.utf8)
    let budget = GalaxySSIHealthStructuredText.maximumBytes * 4
    var result = Data()
    result.reserveCapacity(min(bytes.count * 2, budget))
    var cursor = 0, checkpoint = 0
    var quoted = false, escaped = false
    var previous: UInt8? = nil
    try Task.checkCancellation()
    while cursor < bytes.count {
      if cursor - checkpoint >= 4096 { try Task.checkCancellation(); checkpoint = cursor }
      let byte = bytes[cursor]
      if quoted {
        guard byte >= 32 else { throw GalaxySSIHealthTableImport.Failure.malformed }
        result.append(byte)
        if escaped { escaped = false }
        else if byte == 92 { escaped = true }
        else if byte == 34 { quoted = false; previous = 34 }
        cursor += 1
      } else {
        switch byte {
        case 34:
          quoted = true; result.append(byte); cursor += 1
        case 45, 48...57, 102, 110, 116:
          let start = cursor
          cursor += 1
          while cursor < bytes.count, !separator(bytes[cursor]) {
            cursor += 1
            if cursor - checkpoint >= 4096 { try Task.checkCancellation(); checkpoint = cursor }
          }
          let token = bytes[start..<cursor]
          if byte == 45 || (48...57).contains(byte) {
            guard validNumber(token) else { throw GalaxySSIHealthTableImport.Failure.malformed }
            // Mask numbers only for structural validation. Null cannot repair an
            // invalid numeric object key into a valid string key. Display/export
            // always use the original text, never this transient validation data.
            result.append(contentsOf: "null".utf8)
          } else {
            let literal = String(decoding: token, as: UTF8.self)
            guard ["true", "false", "null"].contains(literal) else { throw GalaxySSIHealthTableImport.Failure.malformed }
            result.append(contentsOf: token)
          }
          previous = 110
        case 9, 10, 13, 32:
          result.append(byte); cursor += 1
        case 44, 58, 91, 93, 123, 125:
          if (byte == 93 || byte == 125), previous == 44 { throw GalaxySSIHealthTableImport.Failure.malformed }
          result.append(byte); previous = byte; cursor += 1
        default:
          throw GalaxySSIHealthTableImport.Failure.malformed
        }
      }
      guard result.count <= budget else { throw GalaxySSIHealthTableImport.Failure.limit }
    }
    try Task.checkCancellation()
    return result
  }

  private static func validNumber(_ token: ArraySlice<UInt8>) -> Bool {
    let digits = token.first == 45 ? token.dropFirst() : token
    if !digits.isEmpty, digits.allSatisfy({ $0 >= 48 && $0 <= 57 }) {
      return digits.count == 1 || digits.first != 48
    }
    guard let number else { return false }
    let text = String(decoding: token, as: UTF8.self)
    let range = NSRange(location: 0, length: text.utf16.count)
    return number.firstMatch(in: text, range: range)?.range == range
  }

  private static func separator(_ byte: UInt8) -> Bool {
    switch byte {
    case 9, 10, 13, 32, 34, 44, 58, 91, 93, 123, 125: return true
    default: return false
    }
  }
}
