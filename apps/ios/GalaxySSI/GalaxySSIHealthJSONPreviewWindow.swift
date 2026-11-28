import Foundation

enum GalaxySSIHealthJSONPreviewWindow {
  struct Sample {
    let text: String
    let more: Bool
  }

  static func read(_ data: Data) throws -> Sample {
    var scanner = try Scanner(data)
    return try scanner.read()
  }

  // Select a complete preview prefix; Foundation still validates JSON grammar.
  private struct Scanner {
    var input: GalaxySSIHealthStructuredInput
    var checkpoint = 0

    init(_ data: Data) throws {
      guard !data.isEmpty, data.count <= GalaxySSIHealthOriginalStore.maximumStructuredFileBytes
      else { throw GalaxySSIHealthTableImport.Failure.limit }
      input = try GalaxySSIHealthStructuredInput(data, budget: GalaxySSIHealthStructuredText.maximumBytes, allowsUTF16: true)
    }

    mutating func read() throws -> Sample {
      guard let root = try nonWhitespace() else { return Sample(text: "", more: false) }
      var bytes: [UInt8] = []
      input.append(root, to: &bytes)
      if root != 123 && root != 91 {
        while let unit = try next() { input.append(unit, to: &bytes) }
        return try sample(bytes, more: false)
      }
      var depth = 1, items = 0
      var quoted = false, escaped = false
      while let unit = try next() {
        if !quoted, depth == 1, unit == 44 {
          items += 1
          if items == 20 {
            try lookahead(keys: root == 123)
            input.append(root == 123 ? 125 : 93, to: &bytes)
            return try sample(bytes, more: true)
          }
        }
        input.append(unit, to: &bytes)
        if quoted {
          if escaped { escaped = false }
          else if unit == 92 { escaped = true }
          else if unit == 34 { quoted = false }
        } else {
          switch unit {
          case 34: quoted = true
          case 123, 91: depth += 1
          case 125, 93:
            depth -= 1
            if depth == 0 {
              while let tail = try next() {
                guard Self.whitespace(tail) else { throw GalaxySSIHealthTableImport.Failure.malformed }
              }
              return try sample(bytes, more: false)
            }
          default: break
          }
        }
      }
      throw GalaxySSIHealthTableImport.Failure.malformed
    }

    private func sample(_ bytes: [UInt8], more: Bool) throws -> Sample {
      let text = try input.decoded(bytes)
      return Sample(text: try GalaxySSIHealthStructuredJSON.validatedText(text), more: more)
    }

    private mutating func lookahead(keys: Bool) throws {
      guard let first = try nonWhitespace() else { throw GalaxySSIHealthTableImport.Failure.malformed }
      var bytes: [UInt8] = []
      input.append(first, to: &bytes)
      if keys || first == 34 {
        guard first == 34 else { throw GalaxySSIHealthTableImport.Failure.malformed }
        var escaped = false
        while let unit = try next() {
          input.append(unit, to: &bytes)
          if escaped { escaped = false }
          else if unit == 92 { escaped = true }
          else if unit == 34 {
            _ = try GalaxySSIHealthStructuredJSON.validatedText(input.decoded(bytes))
            return
          }
        }
        throw GalaxySSIHealthTableImport.Failure.malformed
      }
      // Android peek opens containers but does not traverse their contents.
      if first == 123 || first == 91 { return }
      guard !Self.separator(first) else { throw GalaxySSIHealthTableImport.Failure.malformed }
      while let unit = try input.peek(), !Self.separator(unit) {
        _ = try next()
        input.append(unit, to: &bytes)
      }
      _ = try GalaxySSIHealthStructuredJSON.validatedText(input.decoded(bytes))
    }

    private mutating func nonWhitespace() throws -> UInt16? {
      while let unit = try next() { if !Self.whitespace(unit) { return unit } }
      return nil
    }

    private mutating func next() throws -> UInt16? {
      if checkpoint == 0 || input.cursor - checkpoint >= 4096 {
        try Task.checkCancellation(); checkpoint = input.cursor
      }
      return try input.next()
    }

    private static func whitespace(_ unit: UInt16) -> Bool { [9, 10, 13, 32].contains(unit) }
    private static func separator(_ unit: UInt16) -> Bool {
      whitespace(unit) || [34, 44, 58, 91, 93, 123, 125].contains(unit)
    }
  }
}
