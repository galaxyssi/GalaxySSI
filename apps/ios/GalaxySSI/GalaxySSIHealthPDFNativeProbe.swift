import CoreGraphics
import Foundation

enum GalaxySSIHealthPDFNativeProbe {
  static func textIsMappable(_ text: String) -> Bool {
    !text.unicodeScalars.contains { $0.value == 0xFFFD || $0.properties.generalCategory == .privateUse }
  }

  static func allowsNative(_ page: CGPDFPage) throws -> Bool {
    try Task.checkCancellation()
    let crop = page.getBoxRect(.cropBox)
    let area = crop.width * crop.height
    guard area.isFinite, area > 0, let table = CGPDFOperatorTableCreate() else { return false }
    defer { CGPDFOperatorTableRelease(table) }
    let probe = Probe(table: table, pageArea: area)
    probe.register()
    let content = CGPDFContentStreamCreateWithPage(page)
    defer { CGPDFContentStreamRelease(content) }
    withExtendedLifetime(probe) {
      probe.scan(content, resources: inheritedResources(page.dictionary), graphics: Graphics())
    }
    try Task.checkCancellation()
    return !probe.refused && probe.rasterArea < area * 0.30
  }

  private static func inheritedResources(_ dictionary: CGPDFDictionaryRef?) -> CGPDFDictionaryRef? {
    var current = dictionary
    for _ in 0..<32 {
      guard let item = current else { return nil }
      var resources: CGPDFDictionaryRef?
      if CGPDFDictionaryGetDictionary(item, "Resources", &resources) { return resources }
      var parent: CGPDFDictionaryRef?
      guard CGPDFDictionaryGetDictionary(item, "Parent", &parent) else { return nil }
      current = parent
    }
    return nil
  }

  private struct Graphics {
    var matrix = CGAffineTransform.identity
    var mode = 0
    var fill: CGPDFReal = 1
    var stroke: CGPDFReal = 1

    var textVisible: Bool {
      let fills = [0, 2, 4, 6].contains(mode) && fill > 0
      let strokes = [1, 2, 5, 6].contains(mode) && stroke > 0
      return fills || strokes
    }
  }

  private final class Frame {
    let resources: CGPDFDictionaryRef?
    var graphics: Graphics
    var saved: [Graphics] = []
    init(resources: CGPDFDictionaryRef?, graphics: Graphics) {
      self.resources = resources; self.graphics = graphics
    }
  }

  private final class Probe {
    let table: CGPDFOperatorTableRef
    let pageArea: CGFloat
    var rasterArea: CGFloat = 0
    var refused = false
    private var operations = 0
    private var frames: [Frame] = []
    private var activeForms = Set<CGPDFStreamRef>()

    init(table: CGPDFOperatorTableRef, pageArea: CGFloat) { self.table = table; self.pageArea = pageArea }
    private var frame: Frame { frames[frames.count - 1] }

    private static func context(_ info: UnsafeMutableRawPointer?) -> Probe? {
      guard let info else { return nil }
      let probe = Unmanaged<Probe>.fromOpaque(info).takeUnretainedValue()
      probe.operations += 1
      if Task.isCancelled || probe.operations > 250_000 { probe.refused = true }
      return probe.refused ? nil : probe
    }

    func register() {
      // Core Graphics parses operands and streams; callbacks only track extraction admission.
      let operators = "b B b* B* BDC BI BMC BT BX c cm CS cs d d0 d1 Do DP EI EMC ET EX f F f* G g gs h i ID j J K k l m M MP n q Q re RG rg ri s S SC sc SCN scn sh T* Tc Td TD Tf Tj TJ TL Tm Tr Ts Tw Tz v w W W* y ' \""
      for name in operators.split(separator: " ") {
        name.withCString { CGPDFOperatorTableSetCallback(table, $0) { _, info in _ = Probe.context(info) } }
      }
      CGPDFOperatorTableSetCallback(table, "q") { _, info in
        guard let p = Probe.context(info) else { return }
        guard p.frame.saved.count < 64 else { p.refused = true; return }
        p.frame.saved.append(p.frame.graphics)
      }
      CGPDFOperatorTableSetCallback(table, "Q") { _, info in
        guard let p = Probe.context(info) else { return }
        guard let saved = p.frame.saved.popLast() else { p.refused = true; return }
        p.frame.graphics = saved
      }
      CGPDFOperatorTableSetCallback(table, "cm") { scanner, info in
        guard let p = Probe.context(info) else { return }
        var values = [CGPDFReal](repeating: 0, count: 6)
        for index in (0..<6).reversed() {
          guard CGPDFScannerPopNumber(scanner, &values[index]), values[index].isFinite else { p.refused = true; return }
        }
        p.frame.graphics.matrix = Probe.transform(values).concatenating(p.frame.graphics.matrix)
        if !Probe.valid(p.frame.graphics.matrix) { p.refused = true }
      }
      CGPDFOperatorTableSetCallback(table, "Tr") { scanner, info in
        guard let p = Probe.context(info) else { return }
        var mode: CGPDFInteger = 0
        guard CGPDFScannerPopInteger(scanner, &mode), (0...7).contains(mode) else { p.refused = true; return }
        p.frame.graphics.mode = mode
      }
      for name in ["Tj", "TJ", "'", "\""] {
        name.withCString { CGPDFOperatorTableSetCallback(table, $0) { _, info in
          guard let p = Probe.context(info) else { return }
          if !p.frame.graphics.textVisible { p.refused = true }
        } }
      }
      CGPDFOperatorTableSetCallback(table, "EI") { _, info in
        guard let p = Probe.context(info) else { return }; p.image()
      }
      CGPDFOperatorTableSetCallback(table, "Do") { scanner, info in
        guard let p = Probe.context(info) else { return }; p.draw(scanner)
      }
      CGPDFOperatorTableSetCallback(table, "gs") { scanner, info in
        guard let p = Probe.context(info) else { return }; p.alpha(scanner)
      }
      CGPDFOperatorTableSetCallback(table, "Tf") { scanner, info in
        guard let p = Probe.context(info) else { return }
        var size: CGPDFReal = 0
        var name: UnsafePointer<CChar>?
        guard CGPDFScannerPopNumber(scanner, &size), size.isFinite, CGPDFScannerPopName(scanner, &name), let name,
              let object = CGPDFContentStreamGetResource(CGPDFScannerGetContentStream(scanner), "Font", name)
        else { p.refused = true; return }
        var dictionary: CGPDFDictionaryRef?
        var subtype: UnsafePointer<CChar>?
        guard CGPDFObjectGetValue(object, .dictionary, &dictionary), let dictionary,
              CGPDFDictionaryGetName(dictionary, "Subtype", &subtype), let subtype else { p.refused = true; return }
        // Type 3 glyph programs can paint images not visible in the page's text operators.
        if String(cString: subtype) == "Type3" { p.refused = true }
      }
    }

    func scan(_ content: CGPDFContentStreamRef, resources: CGPDFDictionaryRef?, graphics: Graphics) {
      guard !refused, frames.count < 8 else { refused = true; return }
      let frame = Frame(resources: resources, graphics: graphics)
      frames.append(frame)
      defer { frames.removeLast() }
      let scanner = CGPDFScannerCreate(content, table, Unmanaged.passUnretained(self).toOpaque())
      defer { CGPDFScannerRelease(scanner) }
      if !CGPDFScannerScan(scanner) || !frame.saved.isEmpty { refused = true }
    }

    private func image() {
      let m = frame.graphics.matrix
      let area = abs(m.a * m.d - m.b * m.c)
      guard area.isFinite, (rasterArea + area).isFinite else { refused = true; return }
      rasterArea += area
      if rasterArea >= pageArea * 0.30 { refused = true }
    }

    private func draw(_ scanner: CGPDFScannerRef) {
      var name: UnsafePointer<CChar>?
      let parent = CGPDFScannerGetContentStream(scanner)
      guard CGPDFScannerPopName(scanner, &name), let name,
            let object = CGPDFContentStreamGetResource(parent, "XObject", name) else { refused = true; return }
      var stream: CGPDFStreamRef?
      guard CGPDFObjectGetValue(object, .stream, &stream), let stream,
            let dictionary = CGPDFStreamGetDictionary(stream) else { refused = true; return }
      var subtype: UnsafePointer<CChar>?
      guard CGPDFDictionaryGetName(dictionary, "Subtype", &subtype), let subtype else { refused = true; return }
      switch String(cString: subtype) {
      case "Image": image()
      case "Form":
        guard activeForms.insert(stream).inserted else { refused = true; return }
        defer { activeForms.remove(stream) }
        var resources: CGPDFDictionaryRef?
        var resourceObject: CGPDFObjectRef?
        if CGPDFDictionaryGetObject(dictionary, "Resources", &resourceObject) {
          guard let resourceObject, CGPDFObjectGetValue(resourceObject, .dictionary, &resources)
          else { refused = true; return }
        } else { resources = frame.resources }
        guard let resources else { refused = true; return }
        var graphics = frame.graphics
        var object: CGPDFObjectRef?
        if CGPDFDictionaryGetObject(dictionary, "Matrix", &object) {
          var matrix: CGPDFArrayRef?
          guard let object, CGPDFObjectGetValue(object, .array, &matrix), let matrix, CGPDFArrayGetCount(matrix) == 6
          else { refused = true; return }
          var values = [CGPDFReal](repeating: 0, count: 6)
          for index in 0..<6 {
            guard CGPDFArrayGetNumber(matrix, index, &values[index]), values[index].isFinite else { refused = true; return }
          }
          graphics.matrix = Self.transform(values).concatenating(graphics.matrix)
          guard Self.valid(graphics.matrix) else { refused = true; return }
        }
        let child = CGPDFContentStreamCreateWithStream(stream, resources, parent)
        defer { CGPDFContentStreamRelease(child) }
        scan(child, resources: resources, graphics: graphics)
      default: refused = true
      }
    }

    private func alpha(_ scanner: CGPDFScannerRef) {
      var name: UnsafePointer<CChar>?
      guard CGPDFScannerPopName(scanner, &name), let name,
            let object = CGPDFContentStreamGetResource(CGPDFScannerGetContentStream(scanner), "ExtGState", name)
      else { refused = true; return }
      var dictionary: CGPDFDictionaryRef?
      guard CGPDFObjectGetValue(object, .dictionary, &dictionary), let dictionary else { refused = true; return }
      for key in ["ca", "CA"] {
        var object: CGPDFObjectRef?
        guard CGPDFDictionaryGetObject(dictionary, key, &object) else { continue }
        var value: CGPDFReal = 0
        guard let object, CGPDFObjectGetValue(object, .real, &value), value.isFinite, (0...1).contains(value)
        else { refused = true; return }
        if key == "ca" { frame.graphics.fill = value } else { frame.graphics.stroke = value }
      }
      var mask: CGPDFObjectRef?
      if CGPDFDictionaryGetObject(dictionary, "SMask", &mask), let mask {
        var name: UnsafePointer<CChar>?
        if !CGPDFObjectGetValue(mask, .name, &name) || name.map({ String(cString: $0) }) != "None" { refused = true }
      }
    }

    private static func transform(_ values: [CGPDFReal]) -> CGAffineTransform {
      CGAffineTransform(a: values[0], b: values[1], c: values[2], d: values[3], tx: values[4], ty: values[5])
    }
    private static func valid(_ matrix: CGAffineTransform) -> Bool {
      [matrix.a, matrix.b, matrix.c, matrix.d, matrix.tx, matrix.ty].allSatisfy(\.isFinite)
    }
  }
}
