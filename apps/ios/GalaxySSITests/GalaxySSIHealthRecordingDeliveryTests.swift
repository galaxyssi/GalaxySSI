import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthRecordingDeliveryTests: XCTestCase {
  private typealias Reminders = GalaxySSIHealthRecordingReminders

  private var calendar: Calendar {
    var value = Calendar(identifier: .gregorian)
    value.timeZone = TimeZone(secondsFromGMT: 0)!
    return value
  }

  private func instant(hour: Int) -> Date {
    calendar.date(from: DateComponents(year: 2026, month: 11, day: 5, hour: hour))!
  }

  private func ledger() -> Reminders.Ledger {
    var settings = Reminders.Settings()
    settings.enabled = true
    settings.notifications = true
    settings.effectiveAt = instant(hour: 0)
    return .init(settings: settings)
  }

  private func occurrence() -> Reminders.Occurrence {
    .init(day: "2026-11-05", scheduledAt: instant(hour: 9), zone: "GMT", category: .weight)
  }

  func testDateScopedNotificationIDsAreStableAndOwnerIsolated() {
    let first = Reminders.notificationID(owner: "synthetic-owner-a", day: "2026-11-05")
    XCTAssertEqual(first, Reminders.notificationID(owner: "synthetic-owner-a", day: "2026-11-05"))
    XCTAssertNotEqual(first, Reminders.notificationID(owner: "synthetic-owner-b", day: "2026-11-05"))
    XCTAssertNotEqual(first, Reminders.notificationID(owner: "synthetic-owner-a", day: "2026-11-06"))
    XCTAssertTrue(first.hasPrefix(Reminders.prefix))
    XCTAssertFalse(first.contains("synthetic-owner-a"))
    XCTAssertFalse(first.contains("2026-11-05"))
  }

  func testDisabledSystemDeliveryDoesNotAlterInAppHistory() {
    var value = ledger()
    value.history = [occurrence()]
    let history = value.history
    value.settings.notifications = false
    XCTAssertTrue(value.upcoming(at: instant(hour: 8), calendar: calendar).isEmpty)
    XCTAssertTrue(value.keepsDelivered(at: instant(hour: 12), calendar: calendar).isEmpty)
    XCTAssertEqual(value.history, history)
    value.settings.notifications = true
    value.settings.enabled = false
    XCTAssertTrue(value.upcoming(at: instant(hour: 8), calendar: calendar).isEmpty)
    XCTAssertEqual(value.history, history)
  }

  func testQuietHoursAndPauseDeferWithoutHandlingTheOccurrence() {
    var value = ledger()
    value.history = [occurrence()]
    let history = value.history
    value.settings.quietStart = 8
    value.settings.quietEnd = 10
    XCTAssertEqual(value.upcoming(at: instant(hour: 8), calendar: calendar).first?.1, instant(hour: 10))
    value.settings.pausedUntil = instant(hour: 12)
    XCTAssertEqual(value.upcoming(at: instant(hour: 8), calendar: calendar).first?.1, instant(hour: 12))
    XCTAssertTrue(value.keepsDelivered(at: instant(hour: 11), calendar: calendar).isEmpty)
    XCTAssertNil(value.history.first?.completedAt)
    XCTAssertEqual(value.history, history)
  }

  func testCompletedAndDisabledOccurrencesAreNotRetainedOrRescheduled() {
    var value = ledger()
    var item = occurrence()
    item.completedAt = instant(hour: 10)
    value.history = [item]
    XCTAssertFalse(value.upcoming(at: instant(hour: 8), calendar: calendar).contains { $0.0 == item.day })
    XCTAssertTrue(value.keepsDelivered(at: instant(hour: 12), calendar: calendar).isEmpty)
    item.completedAt = nil
    item.disabled = true
    value.history = [item]
    XCTAssertFalse(value.upcoming(at: instant(hour: 8), calendar: calendar).contains { $0.0 == item.day })
    XCTAssertTrue(value.keepsDelivered(at: instant(hour: 12), calendar: calendar).isEmpty)
  }

  func testSnoozeRetainsTheDayButReplacesItsDeliveryTime() {
    var value = ledger()
    var item = occurrence()
    item.snoozedUntil = instant(hour: 11)
    value.history = [item]
    let first = value.upcoming(at: instant(hour: 10), calendar: calendar).first
    XCTAssertEqual(first?.0, item.day)
    XCTAssertEqual(first?.1, item.snoozedUntil)
    XCTAssertTrue(value.keepsDelivered(at: instant(hour: 10), calendar: calendar).isEmpty)
    XCTAssertEqual(value.keepsDelivered(at: instant(hour: 11), calendar: calendar), [item.day])
  }

  func testRecoveryAndZoneChangeKeepOneSnapshotWithoutBackfillingDowntime() {
    var value = ledger()
    let now = instant(hour: 12)
    value.reconcile(at: now, calendar: calendar)
    let original = value.history
    var east = calendar
    east.timeZone = TimeZone(secondsFromGMT: 8 * 3_600)!
    value.reconcile(at: now, calendar: east)
    value.reconcile(at: now, calendar: calendar)
    XCTAssertEqual(value.history, original)
    let later = now.addingTimeInterval(6 * 86_400)
    value.reconcile(at: later, calendar: calendar)
    XCTAssertEqual(value.history.count, 2)
    XCTAssertEqual(value.history.last, original.first)
  }

  func testCalendarTriggerKeepsAbsoluteTimeAndRoundsForward() throws {
    let due = instant(hour: 9).addingTimeInterval(0.4)
    let components = Reminders.calendarTriggerDate(due)
    let restored = try XCTUnwrap(components.calendar?.date(from: components))
    XCTAssertEqual(components.timeZone?.secondsFromGMT(for: due), 0)
    XCTAssertGreaterThanOrEqual(restored, due)
    XCTAssertLessThan(restored.timeIntervalSince(due), 1)
  }

  func testExistingPendingReminderDefersToPauseEndWithoutChangingItsSnapshot() {
    var value = ledger()
    let item = occurrence()
    value.history = [item]
    value.settings.pausedUntil = instant(hour: 12)
    let pending = value.upcoming(at: instant(hour: 10), calendar: calendar)
    XCTAssertEqual(pending.first?.0, item.day)
    XCTAssertEqual(pending.first?.1, instant(hour: 12))
    XCTAssertEqual(value.history, [item])
  }

  func testPauseDoesNotAdmitANewOccurrenceBeforePauseEnd() {
    var value = ledger()
    value.settings.pausedUntil = instant(hour: 12)
    XCTAssertFalse(value.upcoming(at: instant(hour: 10), calendar: calendar).contains { $0.0 == "2026-11-05" })
    value.reconcile(at: instant(hour: 13), calendar: calendar)
    XCTAssertTrue(value.history.isEmpty)
  }

  func testResavingPlanDoesNotReapplyAdmissionToAnExistingOccurrence() {
    var value = ledger()
    let item = occurrence()
    value.history = [item]
    value.settings.version = UUID()
    value.settings.effectiveAt = instant(hour: 10)
    value.settings.hour = 15
    value.settings.category = .glucose
    value.settings.pausedUntil = instant(hour: 12)
    let pending = value.upcoming(at: instant(hour: 10), calendar: calendar)
    XCTAssertEqual(pending.first?.0, item.day)
    XCTAssertEqual(pending.first?.1, instant(hour: 12))
    XCTAssertEqual(value.history, [item])
  }

  func testNewPlanStillRejectsScheduleBeforeItsEffectiveTime() {
    var value = ledger()
    value.settings.effectiveAt = instant(hour: 10)
    XCTAssertFalse(value.upcoming(at: instant(hour: 10), calendar: calendar).contains { $0.0 == "2026-11-05" })
    value.reconcile(at: instant(hour: 12), calendar: calendar)
    XCTAssertTrue(value.history.isEmpty)
  }

  func testSnoozeBeforePauseEndDefersTheSameDayToPauseEnd() {
    var value = ledger()
    var item = occurrence()
    item.snoozedUntil = instant(hour: 11)
    value.history = [item]
    value.settings.pausedUntil = instant(hour: 12)
    let pending = value.upcoming(at: instant(hour: 10), calendar: calendar)
    XCTAssertEqual(pending.first?.0, item.day)
    XCTAssertEqual(pending.first?.1, instant(hour: 12))
    XCTAssertEqual(value.history, [item])
  }

  func testSnoozeAfterPauseEndKeepsTheLaterUserSelectedTime() {
    var value = ledger()
    var item = occurrence()
    item.snoozedUntil = instant(hour: 13)
    value.history = [item]
    value.settings.pausedUntil = instant(hour: 12)
    let pending = value.upcoming(at: instant(hour: 10), calendar: calendar)
    XCTAssertEqual(pending.first?.1, item.snoozedUntil)
    XCTAssertEqual(value.history, [item])
  }

  func testPauseAcrossMidnightDoesNotRelabelOrNotifyAnExpiredOccurrence() {
    var value = ledger()
    let item = occurrence()
    value.history = [item]
    value.settings.pausedUntil = instant(hour: 12).addingTimeInterval(86_400)
    let pending = value.upcoming(at: instant(hour: 10), calendar: calendar)
    XCTAssertFalse(pending.contains { $0.0 == item.day })
    XCTAssertEqual(value.history, [item])
  }

  func testQuietWindowAfterPauseDefersTheOriginalOccurrenceAgain() {
    var value = ledger()
    let item = occurrence()
    value.history = [item]
    value.settings.pausedUntil = instant(hour: 12)
    value.settings.quietStart = 11
    value.settings.quietEnd = 14
    let pending = value.upcoming(at: instant(hour: 10), calendar: calendar)
    XCTAssertEqual(pending.first?.0, item.day)
    XCTAssertEqual(pending.first?.1, instant(hour: 14))
    XCTAssertEqual(value.history, [item])
  }
}
