import UIKit

enum GalaxySSIHealthAgentLab {
  enum Mode: String { case results, abnormal, note, remind }
  struct Policy: Equatable {
    let allowed: Bool
    let event: UUID?
    init(_ archive: GalaxySSIHealthRecords.Archive) {
      allowed = archive.derivesOverview == true
      event = archive.privacyEvents?.last(where: { $0.scope == .overview })?.id
    }
  }
  struct Audit: Codable {
    let id: UUID
    let at: Date
    let through: Date
    let zone: String
    let once: Bool
    let allowed: Bool
    let consent: UUID?
  }
  struct Recheck: Codable, Equatable {
    let record: GalaxySSIHealthCare.Record
    let permission: UUID
    let conversation: String
    let through: Date
    var overviewConsent: UUID? = nil
    var basis: String? = nil
    var actionID: String { "local-lab-review:" + record.id.uuidString }
    func permits(_ policy: Policy) -> Bool {
      policy.allowed && overviewConsent != nil && overviewConsent == policy.event
    }
    func matches(_ concern: GalaxySSIHealthCare.Concern, archive: GalaxySSIHealthRecords.Archive, now: Date) -> Bool {
      guard let basis, basis.count == 64, concern.assessment.record == record else { return false }
      return GalaxySSIHealthAgentLab.recheckBasis(concern, archive: archive, now: now) == basis
    }
  }

  private struct RecheckBasis: Encodable {
    let concern: UUID
    let metric: GalaxySSIHealthMetric
    let assessment: GalaxySSIHealthCare.Assessment
    let context: GalaxySSIHealthCare.Context?
    let target: GalaxySSIHealthCare.Target?
    let targetRevision: Int?
    let profile: GalaxySSIHealthCareProfileScope.Link?
    let profileEpoch: UUID?
    let questions: UUID?
    let revisions: [GalaxySSIHealthCare.Record]
  }

  static func recheckBasis(_ concern: GalaxySSIHealthCare.Concern, archive: GalaxySSIHealthRecords.Archive, now: Date) -> String? {
    guard now.timeIntervalSince1970.isFinite, concern.metric.laboratory,
      let record = concern.assessment.record, record.revision > 0 else { return nil }
    let readings = archive.current.filter { $0.metric == concern.metric && $0.isValid && $0.measuredAt <= now }
    guard readings.first.map(GalaxySSIHealthCare.Record.init) == record,
      GalaxySSIHealthCare.assess(readings, context: concern.context) == concern.assessment else { return nil }
    // Retain revisions, including tombstones: deleting a later result must not revive an old basis.
    let revisions = archive.revisions.filter { $0.metric == concern.metric }.map(GalaxySSIHealthCare.Record.init)
    let digest = AgentModelLoopRecoveryIdentity.sha256(RecheckBasis(concern: concern.id, metric: concern.metric,
      assessment: concern.assessment, context: concern.context, target: concern.target, targetRevision: concern.targetRevision,
      profile: concern.profileScope, profileEpoch: concern.profileScopeEpoch, questions: concern.questionRevision, revisions: revisions))
    return digest.count == 64 ? digest : nil
  }
  struct Snapshot {
    let day: Date?
    let imported: Bool
    let rows: [GalaxySSIHealthReading]
    let olderUntil: Date?
    let policy: Policy
    var abnormal: [GalaxySSIHealthReading] { rows.filter { GalaxySSIHealthOverviewRange.report($0)?.outside == true } }
    var unknown: Int { rows.filter { row in
      guard let range = GalaxySSIHealthOverviewRange.report(row) else { return true }
      return range.position == .notComparable
    }.count }
  }

  // This capability is created only by an explicit local button, never by a model or transcript marker.
  @MainActor final class Once {
    let owner: String
    let policy: Policy
    let through: Date
    private let deadline: TimeInterval
    private var used = false
    init(owner: String, policy: Policy, through: Date, uptime: TimeInterval = ProcessInfo.processInfo.systemUptime) {
      self.owner = owner; self.policy = policy; self.through = through; deadline = uptime + 60
    }
    func claim(owner: String, policy: Policy, through: Date,
      uptime: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Bool {
      guard !used, self.owner == owner, self.policy == policy, self.through == through,
        uptime.isFinite, uptime >= deadline - 60, uptime <= deadline else { return false }
      used = true
      return true
    }
  }

  static let maximumSupplementUTF16 = 500
  static func appendingSelfReportedNote(_ note: String, to prior: String, language: String) throws -> String {
    let clean = note.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !clean.isEmpty, note.utf16.count <= maximumSupplementUTF16 else { throw GalaxySSIHealthRecords.Failure.invalid }
    let labelled = String(format: text("self_note", "Self-reported: %@", language), clean)
    let result = [prior, labelled].filter { !$0.isEmpty }.joined(separator: "\n")
    guard result.utf16.count <= 2_000, GalaxySSIHealthReading.notesFitStorage(result) else { throw GalaxySSIHealthRecords.Failure.invalid }
    return result
  }

  static func snapshot(_ readings: [GalaxySSIHealthReading], policy: Policy, through: Date,
    now: Date, calendar: Calendar) throws -> Snapshot {
    guard through.timeIntervalSince1970.isFinite, through.timeIntervalSince1970 > 0,
      now.timeIntervalSince1970.isFinite, through <= now else { throw GalaxySSIHealthRecords.Failure.invalid }
    var eligible: [GalaxySSIHealthReading] = []
    for reading in readings {
      try Task.checkCancellation()
      if reading.metric.laboratory, !reading.deleted, reading.isValid, reading.measuredAt <= through {
        eligible.append(reading)
      }
    }
    eligible.sort { ($0.measuredAt, $0.id.uuidString) > ($1.measuredAt, $1.id.uuidString) }
    let imported = eligible.contains { $0.reportSource != nil }
    let source = imported ? eligible.filter { $0.reportSource != nil } : eligible
    guard let latest = source.first else {
      return Snapshot(day: nil, imported: false, rows: [], olderUntil: nil, policy: policy)
    }
    let day = calendar.startOfDay(for: latest.measuredAt)
    return Snapshot(day: day, imported: imported,
      rows: source.filter { $0.measuredAt >= day },
      olderUntil: source.contains(where: { $0.measuredAt < day }) ? day.addingTimeInterval(-0.001) : nil, policy: policy)
  }
}

extension GalaxySSIHealthRecords {
  func scheduleLocalLabRecheck(_ expected: GalaxySSIHealthReading, policy: GalaxySSIHealthAgentLab.Policy,
    conversation: String, through: Date, replacing token: UUID?, at: Date, confirmed: Bool, now: Date = Date()) throws {
    guard confirmed, UIApplication.shared.applicationState == .active, UIApplication.shared.isProtectedDataAvailable,
      expected.metric.laboratory, expected.isValid, !expected.deleted, expected.measuredAt <= through,
      at.timeIntervalSince1970.isFinite, at > now, through.timeIntervalSince1970.isFinite,
      through.timeIntervalSince1970 > 0, through <= now, !conversation.isBlank, conversation.utf8.count <= 512 else { throw Failure.invalid }
    try reconcileLocalCare(now: now)
    var archive = try load()
    guard policy.allowed, let overviewConsent = policy.event,
      GalaxySSIHealthAgentLab.Policy(archive) == policy, archive.localCareAllowed == true,
      let permission = archive.localCarePermission, Self.careFollowUpPreferences(archive) != nil else { throw Failure.permission }
    guard archive.current.first(where: { $0.id == expected.id }) == expected,
      let concern = archive.localCare?.current[expected.metric.rawValue], ![.paused, .closed].contains(concern.stage),
      concern.assessment.record == GalaxySSIHealthCare.Record(expected),
      let basis = GalaxySSIHealthAgentLab.recheckBasis(concern, archive: archive, now: now),
      localCareProfileIsCurrent(concern.profileScope) else { throw Failure.stale }
    let ref = GalaxySSIHealthAgentLab.Recheck(record: .init(expected), permission: permission, conversation: conversation,
      through: through, overviewConsent: overviewConsent, basis: basis)
    guard archive.localCareFollowUps?[ref.actionID]?.id == token else { throw Failure.stale }
    archive.localCareFollowUps = archive.localCareFollowUps ?? [:]
    archive.localCareFollowUps?[ref.actionID] = .init(id: UUID(), actionID: ref.actionID, concernID: concern.id,
      metric: expected.metric, requestedAt: at, labReview: ref)
    try persistLocalLabAudit(archive)
    NotificationCenter.default.post(name: Self.recordsChanged, object: owner)
  }

  func localLabRecheckIsCurrent(_ reminder: GalaxySSIHealthCareFollowUp.Reminder, archive: Archive, now: Date = Date()) -> Bool {
    guard let ref = reminder.labReview, reminder.appointment == nil, reminder.journalReview == nil,
      ref.permits(GalaxySSIHealthAgentLab.Policy(archive)),
      ref.actionID == reminder.actionID, archive.derivesOverview == true, archive.localCareAllowed == true,
      ref.record.revision > 0, ref.through.timeIntervalSince1970.isFinite, ref.through.timeIntervalSince1970 > 0,
      archive.localCarePermission == ref.permission, let concern = archive.localCare?.current[reminder.metric.rawValue],
      concern.id == reminder.concernID, ![.paused, .closed].contains(concern.stage), localCareProfileIsCurrent(concern.profileScope),
      ref.matches(concern, archive: archive, now: now),
      let row = archive.current.first(where: { $0.id == ref.record.id }), row.metric == reminder.metric,
      row.metric.laboratory, row.isValid, row.measuredAt <= ref.through, GalaxySSIHealthCare.Record(row) == ref.record else { return false }
    return true
  }

  func localLabMeasurements(through: Date, once: GalaxySSIHealthAgentLab.Once? = nil,
    calendar: Calendar = .autoupdatingCurrent, now: Date = Date()) throws -> GalaxySSIHealthAgentLab.Snapshot {
    guard UIApplication.shared.applicationState == .active, UIApplication.shared.isProtectedDataAvailable,
      !owner.isBlank, through.timeIntervalSince1970.isFinite, through.timeIntervalSince1970 > 0, through <= now else {
      throw Failure.permission
    }
    var archive = try load()
    let policy = GalaxySSIHealthAgentLab.Policy(archive)
    let permitted = once.map { $0.claim(owner: owner, policy: policy, through: through) } ?? policy.allowed
    var audit = archive.localLabReadAudit ?? []
    audit.append(.init(id: UUID(), at: now, through: through, zone: calendar.timeZone.identifier,
      once: once != nil, allowed: permitted, consent: policy.event))
    archive.localLabReadAudit = Array(audit.suffix(100))
    try persistLocalLabAudit(archive)
    guard permitted else { throw Failure.permission }
    return try GalaxySSIHealthAgentLab.snapshot(archive.current, policy: policy, through: through, now: now, calendar: calendar)
  }

  func annotateLocalLab(_ expected: GalaxySSIHealthReading, policy: GalaxySSIHealthAgentLab.Policy,
    note: String, condition: String? = nil, language: String) throws {
    guard UIApplication.shared.applicationState == .active, UIApplication.shared.isProtectedDataAvailable,
      expected.metric.laboratory,
      condition.map({ ["fasting", "non_fasting", "after_meal", "after_meal_1h", "after_meal_2h"].contains($0) }) ?? true else {
      throw Failure.invalid
    }
    let annotated = try GalaxySSIHealthAgentLab.appendingSelfReportedNote(note, to: expected.notes, language: language)
    let archive = try load()
    guard policy.allowed, GalaxySSIHealthAgentLab.Policy(archive) == policy else { throw Failure.permission }
    guard archive.current.first(where: { $0.id == expected.id }) == expected else { throw Failure.stale }
    var updated = expected
    updated.notes = annotated
    if let condition { updated.conditions = condition }
    guard updated.isValid else { throw Failure.invalid }
    try write(updated)
  }
}
