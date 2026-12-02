import XCTest
@testable import GalaxySSI

@MainActor
final class GalaxySSIHealthSyncNotificationOwnershipTests: XCTestCase {
  private typealias Delivery = GalaxySSIHealthSyncDelivery
  private typealias Incident = GalaxySSIHealthKitSync.Incident
  private let now = Date(timeIntervalSince1970: 1_735_732_800)
  private var settings: GalaxySSIHealthRecordingReminders.Settings { .init(quietStart: 0, quietEnd: 0) }

  private func fixture() -> (Incident, Delivery.Receipt, Delivery.State) {
    let incident = Incident(scope: .weight, status: .failed, failedAt: now, lastSuccess: nil)
    let receipt = Delivery.Receipt(incident: incident.id, due: now.addingTimeInterval(5))
    let state = Delivery.State(enabled: true, receipts: [.weight: receipt])
    return (incident, receipt, state)
  }

  func testScheduledReceiptKeepsIdentityAndVisibleReceiptIsNotReplayed() {
    let (incident, receipt, state) = fixture()
    let scheduled = Delivery.plan(state: state, selected: [.weight], incidents: [incident], settings: settings,
      now: now, calendar: .current, permitted: true, scheduled: [receipt.token], delivered: [])
    XCTAssertEqual(scheduled.pending.first?.token, receipt.token)
    XCTAssertEqual(scheduled.receipts[.weight]?.submitted, true)
    let after = receipt.due!.addingTimeInterval(1)
    let visible = Delivery.plan(state: state, selected: [.weight], incidents: [incident], settings: settings,
      now: after, calendar: .current, permitted: true, scheduled: [], delivered: [receipt.token])
    XCTAssertTrue(visible.pending.isEmpty)
    XCTAssertEqual(visible.keepDelivered, [receipt.token])
  }

  func testConsumedSubmissionIsNotAutomaticallyResubmitted() {
    let (incident, receipt, original) = fixture()
    var state = original
    state.receipts[.weight]?.submitted = true
    let plan = Delivery.plan(state: state, selected: [.weight], incidents: [incident], settings: settings,
      now: receipt.due!.addingTimeInterval(1), calendar: .current, permitted: true, scheduled: [], delivered: [])
    XCTAssertTrue(plan.pending.isEmpty)
    XCTAssertTrue(plan.keepDelivered.isEmpty)
    XCTAssertEqual(plan.receipts[.weight]?.token, receipt.token)
  }

  func testDeniedOrDeselectedIncidentDoesNotReplayAfterReenable() {
    let (incident, _, original) = fixture()
    for permitted in [true, false] {
      var state = original
      let selected: Set<GalaxySSIHealthKitImport.Scope> = permitted ? [] : [.weight]
      let removed = Delivery.plan(state: state, selected: selected, incidents: [incident], settings: settings,
        now: now, calendar: .current, permitted: permitted, scheduled: [], delivered: [])
      XCTAssertTrue(removed.pending.isEmpty)
      XCTAssertTrue(removed.keepDelivered.isEmpty)
      state.receipts = removed.receipts
      let restored = Delivery.plan(state: state, selected: [.weight], incidents: [incident], settings: settings,
        now: now, calendar: .current, permitted: true, scheduled: [], delivered: [])
      XCTAssertTrue(restored.pending.isEmpty)
    }
  }

  func testHandledOrReplacementIncidentCannotUseOldToken() {
    let (incident, receipt, state) = fixture()
    let at = receipt.due!
    XCTAssertEqual(Delivery.target(token: receipt.token, state: state, selected: [.weight],
      incidents: [incident], settings: settings, now: at), .weight)
    var handled = incident
    handled.acknowledgedAt = now
    var replacement = incident
    replacement.id = UUID()
    for item in [handled, replacement] {
      XCTAssertNil(Delivery.target(token: receipt.token, state: state, selected: [.weight],
        incidents: [item], settings: settings, now: at))
      let plan = Delivery.plan(state: state, selected: [.weight], incidents: [item], settings: settings,
        now: at, calendar: .current, permitted: true, scheduled: [], delivered: [receipt.token])
      XCTAssertTrue(plan.pending.isEmpty)
      XCTAssertTrue(plan.keepDelivered.isEmpty)
    }
  }

  func testRetryVersionDoesNotChangeTheIncidentNotificationIdentity() {
    let (incident, receipt, state) = fixture()
    var retried = incident
    retried.version = UUID()
    retried.status = .permission
    retried.failedAt = now.addingTimeInterval(1)
    let plan = Delivery.plan(state: state, selected: [.weight], incidents: [retried], settings: settings,
      now: now, calendar: .current, permitted: true, scheduled: [receipt.token], delivered: [])
    XCTAssertEqual(plan.pending.first?.token, receipt.token)
    XCTAssertEqual(plan.pending.first?.incident, incident.id)
  }

  func testPauseAndQuietWindowDelayDeliveryAndRejectEarlyRoute() throws {
    let (incident, receipt, state) = fixture()
    var paused = settings
    paused.pausedUntil = now.addingTimeInterval(3_600)
    let plan = Delivery.plan(state: state, selected: [.weight], incidents: [incident], settings: paused,
      now: now, calendar: .current, permitted: true, scheduled: [], delivered: [])
    XCTAssertGreaterThanOrEqual(try XCTUnwrap(plan.pending.first?.due), try XCTUnwrap(paused.pausedUntil))
    XCTAssertNil(Delivery.target(token: receipt.token, state: state, selected: [.weight],
      incidents: [incident], settings: paused, now: receipt.due!))
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
    let late = try XCTUnwrap(calendar.date(from: .init(year: 2026, month: 11, day: 5, hour: 23)))
    let expected = try XCTUnwrap(calendar.date(from: .init(year: 2026, month: 11, day: 6, hour: 8)))
    let quiet = GalaxySSIHealthRecordingReminders.Settings(quietStart: 22, quietEnd: 8)
    XCTAssertEqual(Delivery.dueAfter(late, settings: quiet, calendar: calendar), expected)
  }

  func testNoticeContainsOnlyGenericContentAndToken() throws {
    let (incident, receipt, _) = fixture()
    let request = try XCTUnwrap(Delivery.request(receipt, title: "GalaxySSI reminder",
      body: "Open GalaxySSI to review.", now: now))
    XCTAssertFalse(request.identifier.contains(incident.id.uuidString))
    XCTAssertFalse(request.identifier.contains(incident.scope.rawValue))
    XCTAssertTrue(request.content.userInfo.isEmpty)
    XCTAssertTrue(request.content.attachments.isEmpty)
    XCTAssertNil(request.content.sound)
    XCTAssertEqual(Delivery.token(request.identifier), receipt.token)
    XCTAssertNil(Delivery.request(.init(incident: incident.id), title: "Generic", body: "Open app", now: now))
  }
}
