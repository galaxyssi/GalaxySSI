import Foundation

// Displays decimal tokens using the BigDecimal(String)/toString specification, without coefficient arithmetic or rounding.
enum GalaxySSIHealthXLSXPreviewNumber {
  private static let syntax = try? NSRegularExpression(pattern: #"\A([+-]?)([0-9]*)(?:\.([0-9]*))?(?:[eE]([+-]?[0-9]+))?\z"#)

  static func render(_ raw: String) throws -> String? {
    try Task.checkCancellation()
    var ascii: [UInt8] = []
    ascii.reserveCapacity(raw.utf16.count)
    for (index, unit) in raw.utf16.enumerated() {
      if index.isMultiple(of: 4096) { try Task.checkCancellation() }
      if unit < 128 { ascii.append(UInt8(unit)); continue }
      guard let scalar = Unicode.Scalar(unit), scalar.properties.numericType == .decimal,
            let digit = scalar.properties.numericValue, (0...9).contains(digit), digit.rounded(.towardZero) == digit
      else { return nil }
      ascii.append(UInt8(digit) + 48)
    }
    let text = String(decoding: ascii, as: UTF8.self)
    guard let syntax, let match = syntax.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) else { return nil }
    func field(_ index: Int) -> String {
      guard let range = Range(match.range(at: index), in: text) else { return "" }
      return String(text[range])
    }
    let whole = field(2), fraction = field(3)
    guard !whole.isEmpty || !fraction.isEmpty else { return nil }
    let exponentText = field(4)
    let exponent: Int64
    if exponentText.isEmpty { exponent = 0 }
    else {
      let negative = exponentText.first == "-"
      let unsigned = exponentText.first == "-" || exponentText.first == "+" ? exponentText.dropFirst() : exponentText[...]
      let significant = unsigned.drop(while: { $0 == "0" })
      guard significant.count <= 10,
            let parsed = Int32((negative ? "-" : "") + (significant.isEmpty ? "0" : String(significant))) else { return nil }
      exponent = Int64(parsed)
    }
    let scale = Int64(fraction.count) - exponent
    guard Int32(exactly: scale) != nil else { return nil }
    let digits = (whole + fraction).drop(while: { $0 == "0" })
    let coefficient = digits.isEmpty ? "0" : String(digits)
    let prefix = field(1) == "-" && coefficient != "0" ? "-" : ""
    let adjusted = Int64(coefficient.count) - 1 - scale
    try Task.checkCancellation()
    let rendered: String
    if scale >= 0, adjusted >= -6 {
      if scale == 0 { rendered = prefix + coefficient }
      else {
        let point = Int64(coefficient.count) - scale
        if point > 0 {
          let index = coefficient.index(coefficient.startIndex, offsetBy: Int(point))
          rendered = prefix + String(coefficient[..<index]) + "." + String(coefficient[index...])
        } else {
          // This branch pads at most five zeros, regardless of exponent size.
          rendered = prefix + "0." + String(repeating: "0", count: Int(-point)) + coefficient
        }
      }
    } else {
      let mantissa = coefficient.count == 1 ? coefficient : String(coefficient.prefix(1)) + "." + String(coefficient.dropFirst())
      rendered = prefix + mantissa + "E" + (adjusted >= 0 ? "+" : "") + String(adjusted)
    }
    try Task.checkCancellation()
    return rendered
  }
}
