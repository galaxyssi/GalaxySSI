# Android #3792: owned measurement export completion

Reference: Android merge `80c47fdd769f9f1a252b6dfc28d4ad8d852131af`;
the linked-original feature was already ported in merged iOS #3929. This follow-up
does not duplicate that feature or claim full Android/iOS runtime parity.

## Fix

The measurement export callback previously launched an unstructured verification
task and updated state/receipts after its await without a current request check.
It also displayed saved success when destination verification passed but receipt
persistence failed. The existing record-only defaults, camera/upload/unknown-origin
opt-ins, frozen manifest, fresh selection/revision checks, encrypted staging,
destination byte/digest verification and password-backup separation are retained.

- An immutable request binds a fresh token, owner, isolated dataset, receipt,
  receipt metadata and expected artifact byte count/digest. Confirmation snapshots
  also bind their owner/dataset. A keyed child presenter captures that exact request
  rather than reading a later pending receipt from the current view.
- The owned SwiftUI task passes immutable request/URL data into a detached
  worker. A separate Foundation Progress cancellation signal also reaches the
  coordinated accessor, without relying on its thread's current Swift task.
  The shared destination verifier adds an optional no-op-by-default cancellation
  hook before coordination/open, after each bounded read, after EOF and before
  returning the result. Existing coordination, size/hash checks and scope/handle
  cleanup are retained exactly. A blocked provider/coordinator call is not forcibly
  interrupted. This follows Apple's [cooperative Progress cancellation](https://developer.apple.com/documentation/foundation/progress/iscancellable)
  pattern; no progress UI or application storage object is captured by the worker.
- Before and after await, publication requires the current request and destination,
  visible foreground view, matching owner/dataset and available protected data.
  Success requires both matching external bytes and a prepared, matching receipt
  successfully persisted and read back in the expected terminal status.
- Owner/dataset changes, backgrounding, runtime plaintext clearing and protected-data
  loss invalidate pending state and encrypted presentation. Navigation departure
  cancels verification. Temporary inactive presentation suspends publication; the
  same request can verify again on visible foreground return. The system picker
  may hide its presenting view, so an in-flight picker is not discarded solely
  because that view disappears. Its callback cannot verify or publish while hidden.
- Cancellation may record unverified only in the matching, unlocked current context.
  Context loss does not write into another profile. Unfinishable receipts remain
  prepared/unknown rather than claiming success. A callback failure clears only its
  own request; late or duplicate callbacks cannot replace a newer request.

## Background Encoding

Confirmed saves now create an owned preparation generation. The main actor builds
immutable string columns/rows directly from the existing formatter, without a
Codable/decimal round trip. Linked exports freeze their existing versioned manifest
and exact file data into Sendable DTOs. A detached worker runs the shared CSV/JSON/
XLSX encoder and ZIP builder; synchronous callers delegate to those same kernels.
No records store, mutable health reading or restore lease crosses to the worker.
The worker result is never stored as plaintext Data in view state.
The manifest save button also uses current request/preparation state; its stale
reference to the removed verifying variable was found in source review and removed.
The source contract explicitly rejects that dangling identifier.

Before adoption, current owner/dataset, visible foreground/protected state and
preparation generation must still match. Records are loaded again and both selected
revision stamps and the full linked manifest are checked afresh. Cancel, changes to
format/options/dates/notes, departure or scene/context/privacy changes invalidate
preparation. Task cancellation and an explicit signal bracket encoding and ZIP work;
individual encoders/builders are not forcibly interrupted. No receipt is created
for a cancelled/stale worker. Encrypted artifacts are discarded if cancellation is
observed before receipt creation.

## Evidence And Limits

Sixteen authored Swift fixtures cover request identity/scope/lifecycle predicates,
same-receipt generation separation, exact/truncated/extra/corrupt destination bytes,
pre-cancellation, durable completion/replay rejection, wrong context/missing receipt,
changed/terminal receipt metadata and unreadable archive failure. Three additional
cases describe mid-read cancellation/retry, pre-coordination cancellation, and an
explicit signal without any current Swift task. They are not run.
Five more describe all-format shared-kernel output, frozen row values/precision,
exact bundle content/manifest, pre-encoding cancellation and preparation ownership.
Source checks compare owned files and retained encoder/document/manifest helpers,
reject negative mutations, and verify Xcode registration. These are source evidence,
not execution of Swift or native UI/storage paths.

No Swift build, XCTest execution, simulator/device, picker/provider acceptance,
CI inspection, IPA or live acceptance is claimed. Native presentation ordering,
file protection, cancellation, memory pressure and receipt write/read fault behavior
remain unverified. Linked-source loading/authentication, row/manifest construction,
metadata/recovery and encrypted staging remain synchronous. Fresh manifest checking
after await can read/decrypt sources again. Encoders/ZIP work now run on the worker,
but all byte buffers remain resident; this is not a streaming or completely
background export rewrite, nor native memory/responsiveness acceptance.
