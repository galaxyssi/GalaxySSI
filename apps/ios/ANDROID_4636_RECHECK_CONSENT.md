# Local lab recheck consent binding

Independent iOS follow-up from main c6bad3465c673dfb2dcecb23b095185c129c7447.
Android #4636 HealthAgentLab.schedule checks the current privacy policy and
binds the recheck to its policy/input version. The iOS reminder retained only
the care permission, so disabling and re-enabling overview could revive a
reminder created under a previous overview authorization.

New reminders capture the current nonmissing overview event ID. Every existing
localLabRecheckIsCurrent caller now requires that exact event and an enabled
overview policy, in addition to the original care, concern, profile and record
revision checks. Privacy history pruning can make an old reminder ineligible;
it never substitutes a newer grant. Legacy reminders remain decodable but do
not gain inferred consent. They remain stored and require explicit user
rescheduling. This change does not delete reminders or grant notifications.

The UI retains only UUID replacement tokens from stored lab reminders separately
from the filtered valid-reminder display. Explicit confirmation can replace an
ineligible legacy reminder using the existing expected-token comparison; a changed
token still rejects the save. Titles, dates and reminder content are not displayed
from this replacement map, and clearing the view destroys it with the other state.

Existing notification delivery and agenda paths already call the shared
validator. Notes, one-time reads, public Agent routing, cloud payloads, records
storage and privacy setters are unchanged. Two additional Swift fixture methods
cover revocation/regrant and missing legacy consent; all ten methods are source
only, not executed. Source checks and negative source mutations do not prove
native scheduling, storage faults, lock/unlock or notification acceptance.

No native build, XCTest, CI inspection, IPA, self-approval or merge. Android and
Desktop sources, versions and the iOS 15 minimum remain unchanged.

## Self-reported Note Follow-up

Android labels each supplement with health_agent_self_note and checks a 500
UTF-16 input limit and 2000-unit combined-note limit. The prior iOS backend
appended unlabelled raw text and the editor counted graphemes. It now stores
the existing-language self-reported label with trimmed text, preserves prior
content exactly, and rejects rather than truncates either overflow. The input
counter and save gate share the UTF-16 limit. The original iOS 4096-byte record
limit remains stricter for some multilingual notes; it is not widened.

The interface language is passed explicitly to the backend, with English fallback
and Chinese resource text matching Android. This is a stored provenance label,
not a claim that models enforce clinical trust or that historical unlabelled
notes can be retroactively attributed. Existing notes are not rewritten.
Selected condition edits, identity/permission/revision checks and the final
record write remain unchanged. Exports include the labelled text only through
their existing user-selected include-notes option; no new disclosure is added.

Three additional Swift methods cover bilingual append and literal format tokens,
UTF-16 emoji/whitespace bounds, combined bounds and the existing byte ceiling.
All thirteen fixture methods are source only, not compiled or executed.

Integration checks freeze the complete local-lab resource namespace rather than
unrelated keys in the shared language table. Duplicate/missing/changed labels
still fail. The unchanged main export encoder is accepted exactly; if the
independent #4720 worker encoder is present, its existing exact full-source
validator must pass before composition is accepted. No exporter application
code is copied here. Removing the include-notes gate fails in either variant.

## Complete Multilingual Note Storage

The earlier byte-ceiling limitation above is now resolved, not silently ignored.
Reading validation and editable drafts share a bounded union: every legacy note
up to 4096 UTF-8 bytes remains valid; additionally, notes up to 2000 UTF-16 units
and 6000 UTF-8 bytes are valid. New lab supplements still have the stricter 500
input / 2000 combined UTF-16 limits. This admits the full Chinese limit without
opening 6000-character ASCII notes or invalidating existing longer ASCII notes.

The format and crypto envelope do not change; no stored note is rewritten.
Backup restore and table import reuse reading.isValid. Existing opt-in export
encoders and file/row/source limits remain unchanged. The editor's draft uses the
same policy so newly admitted notes can be reopened and edited. Shared source
guards invert only these exact three model changes before retaining their own
complete transaction/privacy/source comparisons.

Four further Swift methods cover legacy bounds and maximum Chinese admission,
draft/Codable reuse, encrypted write/reopen/stale-revision rejection, and optional
export plus CSV reimport. The previous byte-mismatch fixture now expects admission.
All seventeen methods remain uncompiled/unexecuted; these are not native storage,
backup migration, encryption, export/import or UI acceptance results.

## Original Recheck Basis

Android checks the selected measurement against the current concern and binds
the reminder to inputVersion plus context, target, profile and question basis.
The prior iOS validator could keep an old reminder eligible after another result
arrived, or after those review inputs changed.

New confirmations require the selected record to be the concern's current
assessment record. The saved optional basis is a digest of the concern ID,
metric, assessment, context, target/revision, profile scope/epoch, question
revision and every stored revision of that metric, including tombstones.
No extra clinical snapshot is stored or sent to a model. The live assessment is
re-derived before accepting the basis, including when a newer record has not
yet been reconciled into the saved concern. Add-then-delete cannot restore the
original digest; unrelated metrics and feedback-only changes do not alter it.

The shared validator checks this original basis on listing, delivery and open;
its caller's clock is propagated rather than replaced with a second Date().
Missing legacy proof remains decodable but ineligible until explicit rescheduling
through the existing exact-token replacement flow. No automatic reconfirmation,
replay, reminder deletion, new permission or profile-analysis grant is added.
The existing separate iOS selected-profile permission model is not replaced by
an inferred mapping from Android field names.

Six more fixture methods cover new results before/after reconciliation,
add/delete metric history, unrelated metric and feedback stability, changed
review inputs, missing/malformed decoded proof and the shared validator. All twenty-three Swift methods
remain uncompiled/unexecuted. Hashing/revalidation is synchronous, not a new
database transaction or cross-process CAS; native performance, notification
queue cancellation and storage/restore acceptance remain unverified.
