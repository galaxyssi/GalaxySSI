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

## Background Encrypted Staging

After encoding, the main actor reserves the exact encrypted byte budget under a
short restore lease and captures an immutable key/context capability. A separate
worker hashes, AES-GCM seals, writes with complete file protection and reopens the
encrypted candidate through the unchanged scoped reader. Cancellation checks
bracket those phases. Neither a store/secret provider nor a restore lease crosses
await; an independent per-preparation file lock only protects its private lifetime.

Active preparations count toward the existing 160 MiB encrypted staging ceiling,
alongside final artifacts. Locked UUID directories contain bounded JSON reservations;
orphan/unlocked directories are cleaned under the lease, while active workers are
not deleted by another operation. The synchronous legacy staging API delegates to
the same reservation/preparation/adoption path, so concurrent callers share the
budget. The existing 24-hour final-artifact pruning policy is retained.

After the worker returns, the UI again validates its request and consented records/
manifest. Adoption checks owner, dataset, directory, the current key using
[CryptoKit key equality](https://developer.apple.com/documentation/cryptokit/symmetrickey),
file stamp/size and fresh capacity under a new short lease.
It atomically renames the encrypted file into the final directory. Cleanup never
deletes the adopted artifact. File stamps are freshness checks, not authentication
against hostile filesystem mutation; the worker and unchanged final scoped reader
perform full AEAD/digest verification. No receipt is created before adoption.

The serialized AES-GCM/AAD format and reader are unchanged. The verifier now uses
the same 65 MiB scoped-artifact ceiling as staging (including ZIP overhead), rather
than rejecting otherwise valid artifacts above 64 MiB.

## Background Linked Sources

Preview creation is now an owned asynchronous request as well. Metadata planning
captures the exact referenced/eligible originals, per-choice read allow-list,
current key/directory/dataset, removal/presence state and file stamps under a short
lease. It filters secondary evidence to selected current revisions. Table DTOs
freeze names, bytes and expected hashes without sending mutable readings or stores
to a worker. Referenced links remain bounded at 20,000.

The detached worker opens independent handles, authenticates headers/payloads and
verifies original digests using the existing shared payload kernel. It verifies
file stamps before/after reads, hashes selected table bytes, deduplicates originals
and keeps the existing 48 MiB included-source budget. Mismatched table data does
not consume that budget. Stable unreadable sources remain disclosed as unreadable;
cancellation and stale files are not silently published as successful reads.

The existing synchronous manifest builder is still authoritative for ordering,
source locations, choices, missing/unselected/mismatched statuses and file paths.
It optionally consumes authenticated cached bytes/digests instead of re-reading or
rehashing payloads. Before using a cache, it rebuilds the metadata plan under a new
short lease and requires exact context/key, source metadata, file stamp, presence,
removal and table-input equality. The UI reloads selected record revisions after
each await and checks the consented manifest again before adoption. Source changes
invalidate the operation and require a fresh preview, including an atomic rewrite
of an otherwise equal included source. Unselected content is neither opened nor
stamped; its referenced metadata/presence still participates in the manifest.
Stamps provide freshness, not hostile filesystem
authentication. Unselected originals cannot be opened through the read capability.

The legacy no-cache API retains its synchronous behavior; no new source parser or
encryption format is introduced. File headers, index migration and pending restore
reconciliation still use existing main-actor metadata/recovery paths.

## Evidence And Limits

Thirty authored Swift fixtures cover request identity/scope/lifecycle predicates,
same-receipt generation separation, exact/truncated/extra/corrupt destination bytes,
pre-cancellation, durable completion/replay rejection, wrong context/missing receipt,
changed/terminal receipt metadata and unreadable archive failure. Three additional
cases describe mid-read cancellation/retry, pre-coordination cancellation, and an
explicit signal without any current Swift task. They are not run.
Five more describe all-format shared-kernel output, frozen row values/precision,
exact bundle content/manifest, pre-encoding cancellation and preparation ownership.
Seven further cases describe scoped-reader interoperability and one-time adoption,
owner/dataset/directory rejection, key rotation, live reservations/orphan cleanup,
candidate mutation, sealing cancellation and matching size ceilings. None were run.
Seven more describe cached-versus-legacy manifests/exact bytes, unselected read
denial, stable unreadable payloads, source replacement after read, mismatched table
budget handling, historical secondary-source exclusion and source cancellation.
Source checks compare owned files and retained encoder/document/manifest helpers,
reject negative mutations, and verify Xcode registration. These are source evidence,
not execution of Swift or native UI/storage paths.

No Swift build, XCTest execution, simulator/device, picker/provider acceptance,
CI inspection, IPA or live acceptance is claimed. Native presentation ordering,
file protection, cancellation, memory pressure and receipt write/read fault behavior
remain unverified. Retained source payload reads/authentication and hashes now run
on the worker in this UI; row/manifest construction, headers, metadata/recovery
remain synchronous. Fresh manifest checking revalidates the metadata snapshot and
uses authenticated cached payloads rather than repeating their decryption. Encoders/ZIP and scoped encryption/write
work now run on workers, while planning/adoption still use short main-actor leases;
but all byte buffers remain resident; this is not a streaming or completely
background export rewrite, nor native memory/responsiveness acceptance.
