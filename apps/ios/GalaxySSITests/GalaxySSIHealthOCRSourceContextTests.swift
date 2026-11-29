import Foundation
import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthOCRSourceContextTests: XCTestCase {
  func testMissingReportLabelsRemainExplicitlyAbsent() throws {
    let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    let result = GalaxySSIHealthOCRSourceContext.inspect([
      "Physician name: Casey", "Report date: 2026-08-01 09:15", "No patient details on this page"
    ], timeZone: zone)
    XCTAssertTrue(result.names.isEmpty)
    XCTAssertTrue(result.times.isEmpty)
    XCTAssertNil(result.sample)
  }

  func testPartialLabelsDoNotInventTheMissingSourceField() throws {
    let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    let name = GalaxySSIHealthOCRSourceContext.inspect(["Patient name: Casey"], timeZone: zone)
    XCTAssertEqual(name.names, ["Casey"])
    XCTAssertTrue(name.times.isEmpty)
    XCTAssertNil(name.sample)
    let time = GalaxySSIHealthOCRSourceContext.inspect(["Collected: 2026-08-01T09:15Z"], timeZone: zone)
    XCTAssertTrue(time.names.isEmpty)
    XCTAssertEqual(time.times, ["2026-08-01T09:15Z"])
    XCTAssertNotNil(time.sample)
  }

  func testFourthDistinctContextValueRemainsAvailableForOverflowDisclosure() throws {
    let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    let names = ["Casey", "Morgan", "Taylor", "Alex", "Jordan"]
    let times = (1...5).map { "2026-08-0\($0)T09:15Z" }
    let result = GalaxySSIHealthOCRSourceContext.inspect(
      names.map { "Patient name: " + $0 } + times.map { "Collected: " + $0 }, timeZone: zone)
    XCTAssertEqual(result.names, Array(names.prefix(4)))
    XCTAssertEqual(result.times, Array(times.prefix(4)))
    XCTAssertEqual(Array(result.names.prefix(3)), ["Casey", "Morgan", "Taylor"])
    XCTAssertEqual(Array(result.times.prefix(3)), Array(times.prefix(3)))
    XCTAssertNil(result.sample)
  }

  func testOnlyExplicitNamesAndCollectionTimesAreUsed() throws {
    let zone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
    let result = GalaxySSIHealthOCRSourceContext.inspect([
      "Physician name: Not the patient",
      "Report date: 2026-08-02 09:10",
      "Patient's name: Casey\nSample collection date/time: 2026-08-01 09:15:03+05:30",
      "Patient's name: Casey"
    ], timeZone: zone)
    XCTAssertEqual(result.names, ["Casey"])
    XCTAssertEqual(result.times, ["2026-08-01 09:15:03+05:30"])
    XCTAssertEqual(result.sample?.zone, "UTC+05:30")
    XCTAssertEqual(result.sample?.date, ISO8601DateFormatter().date(from: "2026-08-01T03:45:03Z"))
  }

  func testChineseLabelsAndDuplicateLinesUseLocalZone() throws {
    let zone = try XCTUnwrap(TimeZone(identifier: "Asia/Shanghai"))
    let name = "\u{53D7}\u{68C0}\u{8005}\u{59D3}\u{540D}\u{FF1A} Casey"
    let time = "\u{91C7}\u{6837}\u{65F6}\u{95F4}\u{FF1A} 2026\u{5E74}8\u{6708}1\u{65E5} 9:15"
    let result = GalaxySSIHealthOCRSourceContext.inspect([name, time, name, time], timeZone: zone)
    XCTAssertEqual(result.names, ["Casey"])
    XCTAssertEqual(result.times.count, 1)
    XCTAssertEqual(result.sample?.zone, zone.identifier)
    XCTAssertEqual(result.sample?.date, ISO8601DateFormatter().date(from: "2026-08-01T01:15:00Z"))
  }

  func testAmbiguousOrInvalidTimesRemainVisibleButCannotBeApplied() throws {
    let zone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
    for time in ["2026-08-01", "2026-02-30 09:15", "2026-08-01 09:15 EST",
                 "2026-08-01 09:15+18:01", "2026-03-08 02:30", "2026-11-01 01:30"] {
      let result = GalaxySSIHealthOCRSourceContext.inspect(["Collected at: " + time], timeZone: zone)
      XCTAssertEqual(result.times, [time])
      XCTAssertNil(result.sample, time)
    }
    let explicit = GalaxySSIHealthOCRSourceContext.inspect(["Collected at: 2026-11-01 01:30-05:00"], timeZone: zone)
    XCTAssertEqual(explicit.sample?.date, ISO8601DateFormatter().date(from: "2026-11-01T06:30:00Z"))
  }

  func testConflictingNamesOrTimesPreventPrefill() throws {
    let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    let time = "Measured at: 2026-08-01T09:15Z"
    let names = GalaxySSIHealthOCRSourceContext.inspect(["Patient name: Casey", "Patient name: Morgan", time],
                                                       timeZone: zone)
    XCTAssertEqual(names.names, ["Casey", "Morgan"])
    XCTAssertNil(names.sample)
    let times = GalaxySSIHealthOCRSourceContext.inspect([time, "Collected: 2026-08-01T09:16Z"], timeZone: zone)
    XCTAssertEqual(times.times.count, 2)
    XCTAssertNil(times.sample)
  }
}
