import Foundation

enum GalaxySSIHealthXLSXPreflight {
  static let maximumMetadataBytes = 4 * 1024 * 1024

  static func parts(_ data: Data) throws -> [String: Data] {
    guard !data.isEmpty, data.count <= GalaxySSIHealthXLSX.maximumPreviewBytes
    else { throw GalaxySSIHealthTableImport.Failure.limit }
    var selected: [String: Data] = [:]
    try AgentDesktopArtifactActions.verifyZip(data: data,
      requiredParts: ["xl/workbook.xml", "xl/_rels/workbook.xml.rels"], maximumEntries: 10_000,
      maximumExpandedBytes: Int64(GalaxySSIHealthXLSX.maximumPreviewBytes), packagePaths: true,
      checkCancellation: { try Task.checkCancellation() }) { path, content in
      let lower = path.lowercased()
      guard !lower.hasSuffix("vbaproject.bin") else { throw GalaxySSIHealthTableImport.Failure.malformed }
      if lower.hasSuffix(".xml") || lower.hasSuffix(".rels") {
        let part = PartXML(bytes: content.count)
        do { try AgentOfficeDocumentExtractor.parseXML(content, delegate: part) }
        catch {
          try Task.checkCancellation()
          if let failure = part.failure { throw failure }
          throw error
        }
        try Task.checkCancellation()
        if let failure = part.failure { throw failure }
        if !part.worksheet, content.count > maximumMetadataBytes { throw GalaxySSIHealthTableImport.Failure.limit }
      }
      if path == "xl/workbook.xml" || path == "xl/_rels/workbook.xml.rels" || path == "xl/sharedStrings.xml" ||
        (path.hasPrefix("xl/worksheets/") && path.hasSuffix(".xml") && !path.dropFirst("xl/worksheets/".count).contains("/")) {
        selected[path] = content
      }
    }
    return selected
  }

  private final class PartXML: NSObject, XMLParserDelegate {
    let bytes: Int
    private(set) var worksheet = false
    private(set) var failure: GalaxySSIHealthTableImport.Failure?
    private var first = true
    private var row = 0
    private var column = -1
    private var textUnits = 0

    init(bytes: Int) { self.bytes = bytes }

    func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
                qualifiedName: String?, attributes attrs: [String: String]) {
      guard active(parser) else { return }
      let tag = name.split(separator: ":").last ?? name[...]
      textUnits = 0
      if tag == "worksheet" { worksheet = true }
      if first {
        first = false
        if !worksheet, bytes > GalaxySSIHealthXLSXPreflight.maximumMetadataBytes { fail(parser, .limit); return }
      }
      if tag == "Override", attrs["ContentType", default: ""].range(of: "macroEnabled", options: .caseInsensitive) != nil {
        fail(parser, .malformed); return
      }
      guard worksheet else { return }
      if tag == "row" {
        let next = attrs["r"].flatMap(Int.init) ?? row + 1
        guard next > row, next <= 1_048_576 else { fail(parser, .malformed); return }
        row = next; column = -1
      } else if tag == "c" {
        let next = attrs["r"].flatMap { GalaxySSIHealthXLSX.column($0, row: row) } ?? (attrs["r"] == nil ? column + 1 : -1)
        guard next > column, next < 256 else { fail(parser, .limit); return }
        column = next
      }
    }

    func parser(_ parser: XMLParser, didEndElement name: String, namespaceURI: String?, qualifiedName: String?) {
      _ = active(parser); textUnits = 0
    }

    func parser(_ parser: XMLParser, foundCharacters text: String) { count(text.utf16.count, parser: parser) }
    func parser(_ parser: XMLParser, foundIgnorableWhitespace text: String) { count(text.utf16.count, parser: parser) }
    func parser(_ parser: XMLParser, foundCDATA data: Data) {
      guard let text = String(data: data, encoding: .utf8) else { fail(parser, .malformed); return }
      count(text.utf16.count, parser: parser)
    }

    private func count(_ units: Int, parser: XMLParser) {
      guard active(parser) else { return }
      guard units <= 65_536 - textUnits else { fail(parser, .limit); return }
      textUnits += units
    }
    private func active(_ parser: XMLParser) -> Bool {
      if Task.isCancelled || failure != nil { parser.abortParsing(); return false }
      return true
    }
    private func fail(_ parser: XMLParser, _ value: GalaxySSIHealthTableImport.Failure) {
      failure = value; parser.abortParsing()
    }
  }
}
