import Foundation

struct GalaxySSIHealthStructuredInput {
  private let bytes: [UInt8]
  private let truncated: Bool
  private let littleEndian: Bool
  let width: Int
  private(set) var cursor: Int

  init(_ data: Data, budget: Int, allowsUTF16: Bool) throws {
    guard !data.isEmpty, budget > 0, budget <= GalaxySSIHealthStructuredText.maximumBytes
    else { throw GalaxySSIHealthTableImport.Failure.limit }
    bytes = Array(data.prefix(budget))
    truncated = data.count > bytes.count
    if allowsUTF16, bytes.starts(with: [0xff, 0xfe]) {
      width = 2; littleEndian = true; cursor = 2
    } else if allowsUTF16, bytes.starts(with: [0xfe, 0xff]) {
      width = 2; littleEndian = false; cursor = 2
    } else {
      width = 1; littleEndian = false
      cursor = bytes.starts(with: [0xef, 0xbb, 0xbf]) ? 3 : 0
    }
  }

  func peek() throws -> UInt16? {
    if cursor >= bytes.count {
      if truncated { throw GalaxySSIHealthTableImport.Failure.limit }
      return nil
    }
    guard cursor + width <= bytes.count else {
      if truncated { throw GalaxySSIHealthTableImport.Failure.limit }
      throw GalaxySSIHealthTableImport.Failure.malformed
    }
    if width == 1 { return UInt16(bytes[cursor]) }
    return word(bytes[cursor], bytes[cursor + 1])
  }

  mutating func next() throws -> UInt16? {
    guard let value = try peek() else { return nil }
    cursor += width
    return value
  }

  func append(_ unit: UInt16, to field: inout [UInt8]) {
    if width == 1 { field.append(UInt8(unit)); return }
    let low = UInt8(truncatingIfNeeded: unit), high = UInt8(unit >> 8)
    field.append(littleEndian ? low : high)
    field.append(littleEndian ? high : low)
  }

  func decoded(_ field: [UInt8]) throws -> String {
    if width == 1 {
      let value = String(decoding: field, as: UTF8.self)
      guard Array(value.utf8) == field else { throw GalaxySSIHealthTableImport.Failure.malformed }
      return value
    }
    guard field.count.isMultiple(of: 2) else { throw GalaxySSIHealthTableImport.Failure.malformed }
    let units = stride(from: 0, to: field.count, by: 2).map { word(field[$0], field[$0 + 1]) }
    let value = String(decoding: units, as: UTF16.self)
    guard Array(value.utf16) == units else { throw GalaxySSIHealthTableImport.Failure.malformed }
    return value
  }

  private func word(_ first: UInt8, _ second: UInt8) -> UInt16 {
    if littleEndian { return UInt16(first) | (UInt16(second) << 8) }
    return (UInt16(first) << 8) | UInt16(second)
  }
}
