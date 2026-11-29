import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthBluetoothCaptureTests: XCTestCase {
  typealias Receipt = GalaxySSIHealthBluetoothReceipt
  typealias Capture = GalaxySSIHealthBluetoothCapture
  private let received = ISO8601DateFormatter().date(from: "2026-11-05T13:00:00Z")!
  private let bytes = Data([0, 120, 0, 80, 0, 90, 0])

  func testCapturedZoneChoosesDeviceTimeWithoutChangingReceiptTime() throws {
    let receipt = receipt(clock: "2026-11-05 12:30:00", zone: "Asia/Shanghai")
    let expected = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-11-05T04:30:00Z"))
    XCTAssertEqual(receipt.usableDeviceTime, expected)
    XCTAssertEqual(receipt.reading(conditions: "resting").measuredAt, expected)
    XCTAssertEqual(receipt.receivedAt, received)
    XCTAssertEqual(receipt.packet.deviceClock, "2026-11-05 12:30:00")
    XCTAssertEqual(receipt.clockZone, "Asia/Shanghai")
  }

  func testAmbiguousMissingAndFutureWallTimesUseReceiptTime() {
    for clock in ["2026-11-01 01:30:00", "2026-03-08 02:30:00", "2026-11-06 12:30:00", "1970-01-01 00:00:00", nil] {
      let value = receipt(clock: clock, zone: clock == "1970-01-01 00:00:00" ? "Etc/UTC" : "America/New_York")
      XCTAssertNil(value.usableDeviceTime)
      XCTAssertEqual(value.measuredAt, received)
    }
    XCTAssertNil(receipt(clock: "2026-11-05 12:30:00", zone: "invalid-zone").usableDeviceTime)
  }

  func testPauseAndNextKeepExplicitOneReadingCaptures() throws {
    var capture = Capture()
    let first = try XCTUnwrap(capture.accept(bytes, device: UUID(), name: nil, receivedAt: received, zone: .current))
    XCTAssertEqual(capture.phase, .received)
    XCTAssertNil(capture.accept(bytes, device: UUID(), name: nil, receivedAt: received, zone: .current))
    capture.pause()
    XCTAssertEqual(capture.phase, .paused)
    XCTAssertNil(capture.accept(bytes, device: UUID(), name: nil, receivedAt: received, zone: .current))
    capture.next()
    XCTAssertEqual(capture.phase, .waiting)
    XCTAssertNotEqual(capture.id, first.capture)
    let next = try XCTUnwrap(capture.accept(bytes, device: first.device, name: nil, receivedAt: received, zone: .current))
    XCTAssertEqual(next.capture, capture.id)
    XCTAssertNotNil(next.clockZone)
  }

  func testInvalidPacketDoesNotConsumeTheCapture() {
    var capture = Capture()
    XCTAssertNil(capture.accept(Data([0]), device: UUID(), name: nil, receivedAt: received, zone: .current))
    XCTAssertEqual(capture.phase, .waiting)
    XCTAssertNotNil(capture.accept(bytes, device: UUID(), name: nil, receivedAt: received, zone: .current))
  }

  func testUntimedReplayIsBoundToExplicitCaptureRatherThanSixtySeconds() {
    let first = receipt(clock: nil, zone: "Etc/UTC")
    var repeatValue = Receipt(device: first.device, receivedAt: received.addingTimeInterval(600), packet: first.packet,
      capture: first.capture, clockZone: first.clockZone)
    XCTAssertTrue(repeatValue.isReplay(of: first))
    repeatValue.capture = UUID()
    XCTAssertFalse(repeatValue.isReplay(of: first))
  }

  func testTimedReplaySurvivesNewCaptureAndProtectsLegacyReceipts() throws {
    let first = receipt(clock: "2026-11-05 12:30:00", zone: "Etc/UTC")
    let later = Receipt(device: first.device, receivedAt: received.addingTimeInterval(600), packet: first.packet,
      capture: UUID(), clockZone: "Etc/UTC")
    XCTAssertTrue(later.isReplay(of: first))
    let legacy = Receipt(device: first.device, receivedAt: received, packet: first.packet)
    let encoded = try JSONEncoder().encode(legacy)
    let restored = try JSONDecoder().decode(Receipt.self, from: encoded)
    XCTAssertNil(restored.capture); XCTAssertNil(restored.clockZone)
    XCTAssertEqual(restored.measuredAt, received)
    XCTAssertTrue(later.isReplay(of: restored))
    let foreign = Receipt(device: UUID(), receivedAt: received, packet: first.packet, capture: first.capture, clockZone: "Etc/UTC")
    XCTAssertFalse(foreign.isReplay(of: first))
  }

  @MainActor
  func testTimedAndSameCaptureUntimedReplaysCannotResurrectDeletedReadings() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let clocks: [String?] = [nil, "2026-11-05 12:30:00"]
    for clock in clocks {
      let records = GalaxySSIHealthRecords(owner: "fixture", secrets: BluetoothCaptureSecrets(),
        isolatedFile: root.appendingPathComponent(UUID().uuidString))
      let first = receipt(clock: clock, zone: "Etc/UTC")
      try records.write(first.reading(conditions: ""))
      var saved = try XCTUnwrap(records.load().current.first)
      saved.deleted = true; try records.write(saved)
      let later = Receipt(device: first.device, receivedAt: received.addingTimeInterval(600), packet: first.packet,
        capture: first.capture, clockZone: first.clockZone)
      XCTAssertThrowsError(try records.write(later.reading(conditions: ""), allowDuplicate: true))
      XCTAssertTrue(try records.load().current.isEmpty)
    }
  }

  private func receipt(clock: String?, zone: String) -> Receipt {
    let packet = GalaxySSIHealthBluetoothPacket(systolic: 120, diastolic: 80, pulse: 64, kilopascals: false,
      deviceClock: clock, slot: 2, status: 0, fingerprint: String(repeating: "a", count: 64))
    return Receipt(device: UUID(), receivedAt: received, packet: packet, capture: UUID(), clockZone: zone)
  }
}

private final class BluetoothCaptureSecrets: GalaxySSISecretStore {
  private var values: [String: String] = [:]
  func string(account: String) -> String? { values[account] }
  func setString(_ value: String, account: String) throws { values[account] = value }
  func delete(account: String) { values.removeValue(forKey: account) }
}
