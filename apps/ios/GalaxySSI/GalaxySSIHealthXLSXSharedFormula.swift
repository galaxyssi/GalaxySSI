// SPDX-License-Identifier: Apache-2.0
// Reference: fastexcel 0.20.2 RowSpliterator, Copyright 2016 Dhatim.
// Adapts its quoted-text scanning and absolute/relative A1 translation; never evaluates formulas.
import Foundation

enum GalaxySSIHealthXLSXSharedFormula {
  struct Base {
    let expression: String
    let row: Int
    let column: Int
  }

  private static let address = try? NSRegularExpression(pattern: #"\A(\$?)([A-Z]{1,3})(\$?)([0-9]+)\z"#)

  static func translated(_ base: Base, row: Int, column: Int) throws -> String {
    try Task.checkCancellation()
    guard (1...1_048_576).contains(base.row), (1...1_048_576).contains(row),
          (0..<18_278).contains(base.column), (0..<18_278).contains(column)
    else { throw GalaxySSIHealthTableImport.Failure.malformed }
    let input = Array(base.expression.utf16)
    var output: [UInt16] = [], start = 0, cursor = 0, quoted = false
    output.reserveCapacity(input.count)
    while cursor < input.count {
      if cursor.isMultiple(of: 4096) { try Task.checkCancellation() }
      let unit = input[cursor]
      if unit == 34 { quoted.toggle() }
      if !quoted, (65...90).contains(unit) || unit == 36 {
        output.append(contentsOf: input[start..<cursor])
        start = cursor; cursor += 1
        var hasNumber = false
        while cursor < input.count {
          if cursor.isMultiple(of: 4096) { try Task.checkCancellation() }
          let next = input[cursor]
          if (48...57).contains(next) || next == 36 { hasNumber = true }
          else if (65...90).contains(next) { if hasNumber { break } }
          else { break }
          cursor += 1
        }
        if hasNumber {
          let token = String(decoding: input[start..<cursor], as: UTF16.self)
          output.append(contentsOf: try shifted(token, rows: row - base.row, columns: column - base.column).utf16)
          start = cursor
        }
      }
      cursor += 1
    }
    if start < input.count { output.append(contentsOf: input[start...]) }
    try Task.checkCancellation()
    return String(decoding: output, as: UTF16.self)
  }

  private static func shifted(_ token: String, rows: Int, columns: Int) throws -> String {
    guard let address, let match = address.firstMatch(in: token, range: NSRange(token.startIndex..., in: token)),
          let colMarker = Range(match.range(at: 1), in: token), let letters = Range(match.range(at: 2), in: token),
          let rowMarker = Range(match.range(at: 3), in: token), let digits = Range(match.range(at: 4), in: token),
          let originalRow = Int(token[digits]), (1...1_048_576).contains(originalRow),
          let originalColumn = GalaxySSIHealthXLSX.column(String(token[letters]) + String(originalRow), row: originalRow)
    else { throw GalaxySSIHealthTableImport.Failure.malformed }
    let fixedColumn = !token[colMarker].isEmpty, fixedRow = !token[rowMarker].isEmpty
    let row = originalRow + (fixedRow ? 0 : rows), column = originalColumn + (fixedColumn ? 0 : columns)
    guard (1...1_048_576).contains(row), (0..<18_278).contains(column)
    else { throw GalaxySSIHealthTableImport.Failure.malformed }
    var value = column + 1, units: [UInt8] = []
    repeat {
      value -= 1; units.append(UInt8(65 + value % 26)); value /= 26
    } while value > 0
    return (fixedColumn ? "$" : "") + String(decoding: units.reversed(), as: UTF8.self) +
      (fixedRow ? "$" : "") + String(row)
  }
}
