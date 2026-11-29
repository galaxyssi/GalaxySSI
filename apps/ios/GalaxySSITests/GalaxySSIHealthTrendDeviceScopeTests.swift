import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthTrendDeviceScopeTests: XCTestCase {
  private func reading(_ device: UUID, at date: Date, name: String) throws -> GalaxySSIHealthReading {
    let packet = try XCTUnwrap(GalaxySSIHealthBluetoothPacket.decode(Data([0, 120, 0, 80, 0, 90, 0])))
    return GalaxySSIHealthBluetoothReceipt(device: device, receivedAt: date, packet: packet,
      deviceName: name).reading(conditions: "")
  }

  func testDeviceOptionsUseTheDisplayedMeasurementWindow() throws {
    let start = Date(timeIntervalSince1970: 1_800_000_000)
    let end = start.addingTimeInterval(60)
    let a = UUID(), b = UUID()
    let active = try reading(a, at: start.addingTimeInterval(30), name: "Current name")
    let old = try reading(a, at: start.addingTimeInterval(-1), name: "Old name")
    let future = try reading(a, at: end.addingTimeInterval(1), name: "Future name")
    let outside = try reading(b, at: start.addingTimeInterval(-1), name: "Outside window")
    var deleted = try reading(b, at: start, name: "Deleted")
    deleted.deleted = true
    var otherMetric = try reading(b, at: start, name: "Other metric")
    otherMetric.metric = .weight
    let values = [future, outside, active, old, deleted, otherMetric]
    let options = GalaxySSIHealthTrendDevice.options(in: values, metric: .bloodPressure,
      from: start, through: end)
    XCTAssertEqual(options.map(\.id), [a])
    XCTAssertEqual(options.first?.name, "Current name")
    XCTAssertEqual(GalaxySSIHealthTrendDevice.options(in: values, metric: .bloodPressure).count, 2)
  }

  func testDeviceWindowIncludesBothDisplayedBoundsAndDoesNotBroadenAnEmptyWindow() throws {
    let start = Date(timeIntervalSince1970: 1_800_000_000)
    let end = start.addingTimeInterval(60)
    let a = UUID(), b = UUID()
    let readings = [try reading(a, at: start, name: "First"), try reading(b, at: end, name: "Last")]
    let options = GalaxySSIHealthTrendDevice.options(in: readings, metric: .bloodPressure,
      from: start, through: end)
    XCTAssertEqual(Set(options.map(\.id)), Set([a, b]))
    XCTAssertTrue(GalaxySSIHealthTrendDevice.options(in: readings, metric: .bloodPressure,
      from: start.addingTimeInterval(1), through: end.addingTimeInterval(-1)).isEmpty)
    XCTAssertTrue(GalaxySSIHealthTrendDevice.options(in: readings, metric: .bloodPressure,
      from: end, through: start).isEmpty)
    XCTAssertEqual(GalaxySSIHealthTrendDevice.matching(readings, device: b).map(\.id), [readings[1].id])
  }

  func testShortDeviceTokenIsStableAcrossNamesAndListMembership() throws {
    let a = try XCTUnwrap(UUID(uuidString: "00000000-0000-0000-0000-000000000001"))
    let b = try XCTUnwrap(UUID(uuidString: "00000000-0000-0000-0000-000000000002"))
    let first = GalaxySSIHealthTrendDevice(id: a, name: "Monitor")
    let renamed = GalaxySSIHealthTrendDevice(id: a, name: "Renamed monitor")
    let second = GalaxySSIHealthTrendDevice(id: b, name: "Monitor")
    XCTAssertEqual(first.token, "991803fa")
    XCTAssertEqual(second.token, "d5879b34")
    XCTAssertEqual(first.token, renamed.token)
    XCTAssertNotEqual(first.token, second.token)
    XCTAssertFalse(first.token.contains(a.uuidString))
  }
}
