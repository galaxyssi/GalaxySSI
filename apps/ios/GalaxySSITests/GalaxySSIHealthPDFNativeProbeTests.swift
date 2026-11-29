import CoreGraphics
import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthPDFNativeProbeTests: XCTestCase {
  private typealias Probe = GalaxySSIHealthPDFNativeProbe
  private let text = "BT /F1 10 Tf 10 80 Td (abc) Tj ET\n"

  func testShortVisibleNativeTextAndUnusedImageRemainNative() throws {
    let data = pdf(text)
    XCTAssertTrue(try probe(data))
    XCTAssertEqual(try GalaxySSIHealthPDFText.read(data, page: 0).method, .native)
    XCTAssertEqual(try GalaxySSIHealthPDFText.read(data, page: 0).regions.first?.text, "abc")
  }

  func testLargePaintedImageForcesOCRButSmallLogoDoesNot() throws {
    XCTAssertTrue(try probe(pdf(text + "q 10 0 0 10 0 0 cm /Im Do Q")))
    XCTAssertTrue(try probe(pdf(text + "q 100 0 0 29 0 0 cm /Im Do Q")))
    let scanned = pdf(text + "q 100 0 0 30 0 0 cm /Im Do Q")
    XCTAssertFalse(try probe(scanned))
    XCTAssertEqual(try GalaxySSIHealthPDFText.read(scanned, page: 0).method, .ocr)
  }

  func testHiddenTextAndZeroOpacityCannotSupplyNativeEvidence() throws {
    XCTAssertFalse(try probe(pdf("BT /F1 10 Tf 3 Tr 10 80 Td (hidden OCR text) Tj ET")))
    XCTAssertFalse(try probe(pdf("q /Zero gs " + text + " Q")))
    XCTAssertTrue(try probe(pdf("q /Zero gs Q " + text)))
    XCTAssertTrue(try probe(pdf("q /Stroke gs BT /F1 10 Tf 1 Tr 10 80 Td (abc) Tj ET Q")))
  }

  func testNestedFormUsesItsMatrixAndInheritedResources() throws {
    XCTAssertFalse(try probe(pdf(text + "/Fm Do", form: "/Im Do", matrix: "100 0 0 30 0 0")))
    XCTAssertTrue(try probe(pdf(text + "/Fm Do", form: "/Im Do", matrix: "10 0 0 10 0 0")))
    XCTAssertFalse(try probe(pdf(text + "/Fm Do", form: "/Fm Do", matrix: "1 0 0 1 0 0")))
  }

  func testInlineImageAndRepeatedPaintsCountActualDrawnArea() throws {
    let inline = "q 100 0 0 30 0 0 cm BI /W 1 /H 1 /BPC 8 /CS /G /F /AHx ID 00> EI Q"
    XCTAssertFalse(try probe(pdf(text + inline)))
    XCTAssertFalse(try probe(pdf(text + String(repeating: "q 100 0 0 15 0 0 cm /Im Do Q\n", count: 2))))
  }

  func testMalformedStateMissingResourceAndAdmissionBudgetsFailClosed() throws {
    XCTAssertFalse(try probe(pdf(text + "Q")))
    XCTAssertFalse(try probe(pdf(text + "/Missing Do")))
    XCTAssertFalse(try probe(pdf("BT /F1 10 Tf 8 Tr (abc) Tj ET")))
    XCTAssertFalse(try probe(pdf(String(repeating: "q ", count: 65) + text)))
    XCTAssertFalse(try probe(pdf(text + String(repeating: "0 0 m\n", count: 250_001))))
  }

  func testReplacementAndPrivateUseGlyphsAreNotMappable() {
    XCTAssertTrue(Probe.textIsMappable("weight 60 kg"))
    XCTAssertFalse(Probe.textIsMappable("weight \u{FFFD} 60"))
    XCTAssertFalse(Probe.textIsMappable("weight \u{E000} 60"))
    XCTAssertFalse(Probe.textIsMappable("weight \u{F0000} 60"))
  }

  func testCancellationNeverFallsThroughToANativeAdmission() async throws {
    let bytes = pdf(text)
    let gate = PDFProbeGate()
    let worker = Task.detached {
      await gate.wait()
      let provider = try XCTUnwrap(CGDataProvider(data: bytes as CFData))
      let document = try XCTUnwrap(CGPDFDocument(provider))
      let page = try XCTUnwrap(document.page(at: 1))
      return try withExtendedLifetime(document) { try Probe.allowsNative(page) }
    }
    worker.cancel()
    await gate.release()
    do { _ = try await worker.value; XCTFail("Cancelled probe must not publish a decision") }
    catch is CancellationError {}
  }

  private func probe(_ bytes: Data) throws -> Bool {
    let provider = try XCTUnwrap(CGDataProvider(data: bytes as CFData))
    let document = try XCTUnwrap(CGPDFDocument(provider))
    let page = try XCTUnwrap(document.page(at: 1))
    return try withExtendedLifetime(document) { try Probe.allowsNative(page) }
  }

  private func pdf(_ content: String, form: String = "", matrix: String = "1 0 0 1 0 0") -> Data {
    func stream(_ dictionary: String, _ body: String) -> String {
      "<< \(dictionary) /Length \(body.utf8.count) >>\nstream\n\(body)\nendstream"
    }
    let objects = [
      "<< /Type /Catalog /Pages 2 0 R >>",
      "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
      "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Resources << /Font << /F1 4 0 R >> /XObject << /Im 6 0 R /Fm 7 0 R >> /ExtGState << /Zero 8 0 R /Stroke 9 0 R >> >> /Contents 5 0 R >>",
      "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
      stream("", content),
      stream("/Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceGray /BitsPerComponent 8 /Filter /ASCIIHexDecode", "00>"),
      stream("/Type /XObject /Subtype /Form /BBox [0 0 1 1] /Matrix [\(matrix)]", form),
      "<< /Type /ExtGState /ca 0 /CA 0 >>", "<< /Type /ExtGState /ca 0 /CA 1 >>"
    ]
    var result = "%PDF-1.4\n", offsets = [0]
    for (index, object) in objects.enumerated() {
      offsets.append(result.utf8.count)
      result += "\(index + 1) 0 obj\n\(object)\nendobj\n"
    }
    let xref = result.utf8.count
    result += "xref\n0 \(objects.count + 1)\n0000000000 65535 f \n"
    for offset in offsets.dropFirst() { result += String(format: "%010lld 00000 n \n", Int64(offset)) }
    result += "trailer\n<< /Size \(objects.count + 1) /Root 1 0 R >>\nstartxref\n\(xref)\n%%EOF\n"
    return Data(result.utf8)
  }
}

private actor PDFProbeGate {
  private var released = false
  private var continuation: CheckedContinuation<Void, Never>?
  func wait() async {
    if released { return }
    await withCheckedContinuation { continuation = $0 }
  }
  func release() { released = true; continuation?.resume(); continuation = nil }
}
