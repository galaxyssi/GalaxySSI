import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthAgentLabTests: XCTestCase {
  private let now = Date(timeIntervalSince1970: 1_800_000_000)
  private var calendar: Calendar {
    var result = Calendar(identifier: .gregorian)
    result.timeZone = TimeZone(secondsFromGMT: 0)!
    return result
  }
  private func reading(_ offset: TimeInterval, imported: Bool = false) -> GalaxySSIHealthReading {
    var row = GalaxySSIHealthReading(metric: .glucose, measuredAt: now.addingTimeInterval(offset), value: 8)
    row.referenceInterval = "3-6"
    if imported { row.reportSource = .init(original: UUID(), sha256: String(repeating: "a", count: 64), page: 1, region: 1, fromOCR: true) }
    return row
  }
  func testLatestImportedReportDayPrecedesMoreRecentManualRows() throws {
    let imported = reading(-172_800, imported: true)
    let old = reading(-345_600, imported: true)
    let result = try GalaxySSIHealthAgentLab.snapshot([reading(-60), imported, old], policy: .init(.init()),
      through: now, now: now, calendar: calendar)
    XCTAssertTrue(result.imported)
    XCTAssertEqual(result.rows, [imported])
    XCTAssertEqual(result.olderUntil, calendar.startOfDay(for: imported.measuredAt).addingTimeInterval(-0.001))
  }
  func testManualFallbackExcludesDailyDeletedFutureAndInvalidMeasurements() throws {
    let valid = reading(-60)
    var deleted = reading(-30); deleted.deleted = true
    var invalid = reading(-20); invalid.value = -1
    let daily = GalaxySSIHealthReading(metric: .steps, measuredAt: now, value: 500)
    let result = try GalaxySSIHealthAgentLab.snapshot([valid, deleted, invalid, reading(60), daily],
      policy: .init(.init()), through: now, now: now, calendar: calendar)
    XCTAssertFalse(result.imported)
    XCTAssertEqual(result.rows, [valid])
  }
  func testUnknownReferenceIsNotAWithinRangeOrAbnormalResult() throws {
    var unknown = reading(-60); unknown.referenceInterval = nil
    let high = reading(-30)
    let result = try GalaxySSIHealthAgentLab.snapshot([unknown, high], policy: .init(.init()),
      through: now, now: now, calendar: calendar)
    XCTAssertEqual(result.unknown, 1)
    XCTAssertEqual(result.abnormal, [high])
  }
  func testHistoricalCutoffDoesNotIncludeLaterReportOrLaterSameDayRow() throws {
    let prior = reading(-172_800, imported: true)
    let result = try GalaxySSIHealthAgentLab.snapshot([prior, reading(-60, imported: true)],
      policy: .init(.init()), through: prior.measuredAt, now: now, calendar: calendar)
    XCTAssertEqual(result.rows, [prior])
  }
  func testInvalidOrFutureCutoffFailsClosed() {
    for cutoff in [Date(timeIntervalSince1970: 0), now.addingTimeInterval(1)] {
      XCTAssertThrowsError(try GalaxySSIHealthAgentLab.snapshot([], policy: .init(.init()), through: cutoff, now: now, calendar: calendar))
    }
  }
  @MainActor func testOneTimeReadIsBoundToOwnerPolicyCutoffAndMonotonicExpiry() {
    let policy = GalaxySSIHealthAgentLab.Policy(.init())
    let once = GalaxySSIHealthAgentLab.Once(owner: "synthetic-owner", policy: policy, through: now, uptime: 100)
    XCTAssertFalse(once.claim(owner: "other", policy: policy, through: now, uptime: 100))
    XCTAssertFalse(once.claim(owner: "synthetic-owner", policy: policy, through: now.addingTimeInterval(-1), uptime: 100))
    XCTAssertFalse(once.claim(owner: "synthetic-owner", policy: policy, through: now, uptime: 99))
    XCTAssertFalse(once.claim(owner: "synthetic-owner", policy: policy, through: now, uptime: 161))
    XCTAssertTrue(once.claim(owner: "synthetic-owner", policy: policy, through: now, uptime: 101))
    XCTAssertFalse(once.claim(owner: "synthetic-owner", policy: policy, through: now, uptime: 102))
  }
  @MainActor func testConsentRevocationCannotReuseAOneTimeRead() {
    var archive = GalaxySSIHealthRecords.Archive()
    archive.derivesOverview = false
    let policy = GalaxySSIHealthAgentLab.Policy(archive)
    let once = GalaxySSIHealthAgentLab.Once(owner: "synthetic-owner", policy: policy, through: now, uptime: 100)
    archive.privacyEvents = [.init(at: now, scope: .overview, enabled: false)]
    XCTAssertFalse(once.claim(owner: "synthetic-owner", policy: .init(archive), through: now, uptime: 101))
  }
  func testOldArchiveDoesNotInventAuditOrGrant() throws {
    let archive = try JSONDecoder().decode(GalaxySSIHealthRecords.Archive.self,
      from: JSONEncoder().encode(GalaxySSIHealthRecords.Archive()))
    XCTAssertNil(archive.localLabReadAudit)
    XCTAssertFalse(GalaxySSIHealthAgentLab.Policy(archive).allowed)
  }

  func testRecheckCannotReviveAfterOverviewConsentIsReplaced() throws {
    var archive = GalaxySSIHealthRecords.Archive()
    archive.derivesOverview = true
    archive.privacyEvents = [.init(at: now, scope: .overview, enabled: true)]
    let original = GalaxySSIHealthAgentLab.Policy(archive)
    let ref = GalaxySSIHealthAgentLab.Recheck(record: .init(reading(-60)), permission: UUID(),
      conversation: "fixture", through: now, overviewConsent: try XCTUnwrap(original.event))
    XCTAssertTrue(ref.permits(original))
    archive.derivesOverview = false
    XCTAssertFalse(ref.permits(.init(archive)))
    archive.privacyEvents?.append(.init(at: now, scope: .overview, enabled: false))
    archive.derivesOverview = true
    archive.privacyEvents?.append(.init(at: now, scope: .overview, enabled: true))
    XCTAssertFalse(ref.permits(.init(archive)))
    let replacement = GalaxySSIHealthAgentLab.Recheck(record: ref.record, permission: ref.permission,
      conversation: ref.conversation, through: ref.through, overviewConsent: GalaxySSIHealthAgentLab.Policy(archive).event)
    XCTAssertTrue(replacement.permits(.init(archive)))
    XCTAssertEqual(try JSONDecoder().decode(GalaxySSIHealthAgentLab.Recheck.self,
      from: JSONEncoder().encode(replacement)), replacement)
  }

  func testLegacyRecheckRemainsDecodableWithoutInventingConsent() throws {
    let ref = GalaxySSIHealthAgentLab.Recheck(record: .init(reading(-60)), permission: UUID(),
      conversation: "fixture", through: now)
    let decoded = try JSONDecoder().decode(GalaxySSIHealthAgentLab.Recheck.self, from: JSONEncoder().encode(ref))
    XCTAssertNil(decoded.overviewConsent)
    var archive = GalaxySSIHealthRecords.Archive()
    archive.derivesOverview = true
    XCTAssertFalse(decoded.permits(.init(archive)))
    archive.privacyEvents = [.init(at: now, scope: .overview, enabled: true)]
    XCTAssertFalse(decoded.permits(.init(archive)))
  }

  func testSelfReportedNoteKeepsPriorContentAndUsesReviewedLanguage() throws {
    let english = try GalaxySSIHealthAgentLab.appendingSelfReportedNote("  sample %@ \n", to: "Original report", language: "en")
    XCTAssertEqual(english, "Original report\nSelf-reported: sample %@")
    let chinese = try GalaxySSIHealthAgentLab.appendingSelfReportedNote("sample %@", to: "Original report", language: "zh-Hans")
    XCTAssertTrue(chinese.hasPrefix("Original report\n"))
    XCTAssertTrue(chinese.hasSuffix("sample %@"))
    XCTAssertNotEqual(chinese, english)
  }

  func testSelfReportedSupplementUsesUTF16RatherThanGraphemeLength() throws {
    for text in [String(repeating: "x", count: 500), String(repeating: "\u{1F680}", count: 250)] {
      XCTAssertNoThrow(try GalaxySSIHealthAgentLab.appendingSelfReportedNote(text, to: "", language: "en"))
    }
    for text in [" \n ", String(repeating: "x", count: 501), String(repeating: "\u{1F680}", count: 251),
      String(repeating: " ", count: 500) + "x"] {
      XCTAssertThrowsError(try GalaxySSIHealthAgentLab.appendingSelfReportedNote(text, to: "", language: "en"))
    }
  }

  func testSelfReportedNoteRejectsCumulativeOverflowWithoutTruncatingPriorNotes() throws {
    let labelled = try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: "", language: "en")
    let prior = String(repeating: "p", count: 2_000 - labelled.utf16.count - 1)
    let result = try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: prior, language: "en")
    XCTAssertEqual(result.utf16.count, 2_000)
    XCTAssertTrue(result.hasPrefix(prior + "\n"))
    XCTAssertThrowsError(try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: prior + "p", language: "en"))
    XCTAssertNoThrow(try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: String(repeating: "\u{754C}", count: 1_370), language: "en"))
  }

  func testHealthNoteStorageKeepsLegacyByteEnvelopeAndBoundsUnicodeExtension() {
    XCTAssertTrue(GalaxySSIHealthReading.notesFitStorage(String(repeating: "x", count: 4_096)))
    XCTAssertFalse(GalaxySSIHealthReading.notesFitStorage(String(repeating: "x", count: 4_097)))
    XCTAssertTrue(GalaxySSIHealthReading.notesFitStorage(String(repeating: "\u{754C}", count: 2_000)))
    XCTAssertFalse(GalaxySSIHealthReading.notesFitStorage(String(repeating: "\u{754C}", count: 2_001)))
    XCTAssertFalse(GalaxySSIHealthReading.notesFitStorage(String(repeating: "\u{754C}", count: 2_000) + "x"))
    XCTAssertFalse(GalaxySSIHealthReading.notesFitStorage(String(repeating: "x", count: 6_001)))
  }

  func testFullUTF16LabNoteFitsRecordDraftAndCodableRoundTrip() throws {
    let labelled = try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: "", language: "zh-Hans")
    let prior = String(repeating: "\u{754C}", count: 2_000 - labelled.utf16.count - 1)
    var row = reading(-60)
    row.notes = try GalaxySSIHealthAgentLab.appendingSelfReportedNote("x", to: prior, language: "zh-Hans")
    XCTAssertEqual(row.notes.utf16.count, 2_000)
    XCTAssertGreaterThan(row.notes.utf8.count, 4_096)
    XCTAssertTrue(row.isValid)
    var draft = GalaxySSIHealthDraft()
    draft.existing = row; draft.notes = row.notes
    XCTAssertTrue(draft.fitsStorageLimits)
    XCTAssertEqual(try JSONDecoder().decode(GalaxySSIHealthReading.self, from: JSONEncoder().encode(row)), row)
    draft.notes.append("x")
    XCTAssertFalse(draft.fitsStorageLimits)
  }

  @MainActor func testUnicodeLabNotesPersistReopenAndRetainRevisionChecks() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let secrets = InMemorySecretStore(), file = root.appendingPathComponent("records")
    let records = GalaxySSIHealthRecords(owner: "unicode-note-fixture", secrets: secrets, isolatedFile: file)
    var row = reading(-60); row.notes = String(repeating: "\u{754C}", count: 2_000)
    try records.write(row)
    let reopened = GalaxySSIHealthRecords(owner: "unicode-note-fixture", secrets: secrets, isolatedFile: file)
    var saved = try XCTUnwrap(reopened.load().current.first)
    XCTAssertEqual(saved.notes, row.notes)
    XCTAssertThrowsError(try reopened.write(row))
    saved.conditions = "fasting"
    try reopened.write(saved)
    XCTAssertEqual(try records.load().current.first?.notes, row.notes)
  }

  func testUnicodeNotesRemainOptionalInExportsAndReimportWithoutTruncation() throws {
    var row = reading(-60); row.notes = String(repeating: "\u{754C}", count: 2_000)
    row.measuredAt = Date().addingTimeInterval(-60)
    let csv = try GalaxySSIHealthMeasurementExport.encode([row], as: .csv, includeNotes: true)
    let table = try GalaxySSIHealthTableImport.parse(csv, json: false)
    var mapping = GalaxySSIHealthTableImport.Mapping()
    mapping.metric = row.metric; mapping.value = try XCTUnwrap(table.headers.firstIndex(of: "value"))
    mapping.date = try XCTUnwrap(table.headers.firstIndex(of: "measured_at"))
    mapping.notes = try XCTUnwrap(table.headers.firstIndex(of: "notes")); mapping.confirmedUnit = true
    let restored = try GalaxySSIHealthTableImport.preview(table, mapping: mapping, current: [])
    XCTAssertEqual(restored.first?.reading?.notes, row.notes)
    let excluded = try GalaxySSIHealthMeasurementExport.encode([row], as: .json, includeNotes: false)
    let root = try XCTUnwrap(JSONSerialization.jsonObject(with: excluded) as? [String: Any])
    let rows = try XCTUnwrap(root["measurements"] as? [[String: String]])
    XCTAssertNil(rows.first?["notes"])
  }

  private func recheckFixture() throws -> (GalaxySSIHealthRecords.Archive, GalaxySSIHealthCare.Concern, GalaxySSIHealthAgentLab.Recheck) {
    var row = reading(-60); row.revision = 1
    var archive = GalaxySSIHealthRecords.Archive(); archive.revisions = [row]
    let assessment = try XCTUnwrap(GalaxySSIHealthCare.assess([row], context: nil))
    let concern = GalaxySSIHealthCare.Concern(id: UUID(), metric: row.metric, revision: 1,
      updatedAt: now, assessment: assessment, stage: .verify)
    let basis = try XCTUnwrap(GalaxySSIHealthAgentLab.recheckBasis(concern, archive: archive, now: now))
    let ref = GalaxySSIHealthAgentLab.Recheck(record: .init(row), permission: UUID(), conversation: "fixture",
      through: now, overviewConsent: UUID(), basis: basis)
    return (archive, concern, ref)
  }

  func testRecheckBasisRejectsNewLatestResultBeforeAndAfterReconciliation() throws {
    let (initial, initialConcern, ref) = try recheckFixture()
    var archive = initial, concern = initialConcern
    XCTAssertTrue(ref.matches(concern, archive: archive, now: now))
    var newer = reading(-10); newer.revision = 1; newer.value = 9
    archive.revisions.append(newer)
    XCTAssertFalse(ref.matches(concern, archive: archive, now: now))
    concern.assessment = try XCTUnwrap(GalaxySSIHealthCare.assess(archive.current, context: nil))
    XCTAssertFalse(ref.matches(concern, archive: archive, now: now))
    let fresh = try XCTUnwrap(GalaxySSIHealthAgentLab.recheckBasis(concern, archive: archive, now: now))
    XCTAssertNotEqual(fresh, ref.basis)
  }

  func testRecheckBasisRetainsMetricHistoryEvenAfterAnAddedRecordIsDeleted() throws {
    let (initial, concern, ref) = try recheckFixture()
    var archive = initial
    var older = reading(-60 * 86_400); older.revision = 1
    archive.revisions.append(older)
    XCTAssertEqual(GalaxySSIHealthCare.assess(archive.current, context: nil), concern.assessment)
    XCTAssertFalse(ref.matches(concern, archive: archive, now: now))
    older.revision = 2; older.deleted = true; archive.revisions.append(older)
    XCTAssertEqual(archive.current.map(\.id), [ref.record.id])
    XCTAssertFalse(ref.matches(concern, archive: archive, now: now))
  }

  func testRecheckBasisIgnoresUnrelatedMetricAndFeedbackOnlyChanges() throws {
    let (initial, initialConcern, ref) = try recheckFixture()
    var archive = initial, concern = initialConcern
    var steps = GalaxySSIHealthReading(metric: .steps, measuredAt: now, value: 500)
    steps.revision = 1; archive.revisions.append(steps)
    concern.revision += 1; concern.updatedAt = now.addingTimeInterval(1); concern.reviewNote = "Feedback only"
    XCTAssertTrue(ref.matches(concern, archive: archive, now: now))
  }

  func testRecheckBasisChangesWithTargetProfileQuestionAndContext() throws {
    let (archive, concern, ref) = try recheckFixture()
    var changed = concern; changed.targetRevision = 1
    XCTAssertFalse(ref.matches(changed, archive: archive, now: now))
    changed = concern; changed.target = .init(value: "fixture target", source: "fixture", rationale: "fixture",
      confirmedBy: "user", confirmedAt: now)
    XCTAssertFalse(ref.matches(changed, archive: archive, now: now))
    changed = concern; changed.profileScopeEpoch = UUID()
    XCTAssertFalse(ref.matches(changed, archive: archive, now: now))
    changed = concern; changed.questionRevision = UUID()
    XCTAssertFalse(ref.matches(changed, archive: archive, now: now))
    changed = concern; changed.context = .init(record: ref.record, applicability: .excluded)
    XCTAssertFalse(ref.matches(changed, archive: archive, now: now))
    XCTAssertFalse(ref.matches(concern, archive: archive, now: Date(timeIntervalSince1970: .nan)))
  }

  func testLegacyAndMalformedRecheckBasisCannotBeInventedOnDecode() throws {
    let (archive, concern, original) = try recheckFixture()
    let restored = try JSONDecoder().decode(GalaxySSIHealthAgentLab.Recheck.self, from: JSONEncoder().encode(original))
    XCTAssertTrue(restored.matches(concern, archive: archive, now: now))
    var legacy = restored; legacy.basis = nil
    let decoded = try JSONDecoder().decode(GalaxySSIHealthAgentLab.Recheck.self, from: JSONEncoder().encode(legacy))
    XCTAssertNil(decoded.basis)
    XCTAssertFalse(decoded.matches(concern, archive: archive, now: now))
    legacy.basis = "unbound"
    XCTAssertFalse(legacy.matches(concern, archive: archive, now: now))
  }

  @MainActor func testSharedRecheckValidatorRejectsUnreconciledNewResults() throws {
    let (initial, concern, ref) = try recheckFixture()
    var archive = initial
    archive.derivesOverview = true; archive.localCareAllowed = true; archive.localCarePermission = ref.permission
    archive.privacyEvents = [.init(id: try XCTUnwrap(ref.overviewConsent), at: now, scope: .overview, enabled: true)]
    var ledger = GalaxySSIHealthCare.Ledger(); ledger.current[concern.metric.rawValue] = concern
    archive.localCare = ledger
    let reminder = GalaxySSIHealthCareFollowUp.Reminder(id: UUID(), actionID: ref.actionID,
      concernID: concern.id, metric: concern.metric, requestedAt: now.addingTimeInterval(86_400), labReview: ref)
    let records = GalaxySSIHealthRecords(owner: "basis-fixture", secrets: InMemorySecretStore())
    XCTAssertTrue(records.localLabRecheckIsCurrent(reminder, archive: archive, now: now))
    var newer = reading(-10); newer.revision = 1; archive.revisions.append(newer)
    XCTAssertFalse(records.localLabRecheckIsCurrent(reminder, archive: archive, now: now))
  }
}
