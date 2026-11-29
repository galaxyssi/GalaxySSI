# Android #3873: Source Ownership During Measurement Undo

This follows the already merged iOS #3874 deletion/undo implementation. Android
#3873, merge `ba503c858c4e25911f167e82f8a975e7127fe8ae`, explicitly rejects undo
when another live measurement owns the same OCR source, including a secondary
source. iOS checked duplicate measurements, Bluetooth replay and primary table
rows, but did not check all primary/secondary report and table combinations.

The undo operation now gathers the deleted measurement's primary sources and
secondary evidence pinned to its actual non-deleted historical revisions. It
rejects conflicts against another live record's primary or secondary sources
before appending a revision or writing the encrypted archive. Table claims use
batch/row identity; report claims reuse the existing full Source identity.
Deleted competing records are not live owners. Existing stale-token, duplicate,
table-batch undo and draft checks remain in place, and the existing UI presents
its conflict notice without adding a second recovery action.

Historical evidence targets remain pinned to their original versions, as required
by the existing iOS source-link contract. Undo does not rewrite old evidence as
proof of a different revision or discard its original association. No schema,
export format, privacy permission, original-file retention or UI layout changes
are included.

The registered Swift fixture covers eight source combinations: report/table,
owned primary/secondary, and competing primary/secondary. It asserts rejection
without changing encrypted file bytes or the deletion token, then successful
undo after the competing record is deleted, retained source metadata and replay
rejection. These are authored assertions, not compiled or executed tests.

Source verification: `node apps/ios/tools/check-measurement-undo-source-ownership.cjs`
and `npm run check:ios`. Source checks do not prove native runtime behavior,
persistence fault handling, cross-process atomicity, UI rendering or device
acceptance. No Swift compilation/typecheck, XCTest execution, simulator/device,
CI inspection or IPA generation is part of this PR.
