# Android #3781: backup generation/save ownership

Reference: `d1f717577`. Merged iOS #3851 already has encrypted history, private copies,
recovery, repeat saving and coordinated destination verification. The Android
repository excludes active backup operations from interrupted-state reconciliation.
The missing iOS ownership and picker callback binding are corrected here.

## Implementation

- Add optional generation/save UUIDs to history entries. Legacy decoding does not
  invent tokens or verified timestamps. Keep existing history encryption/context,
  package format, 100-entry history and two-copy retention, bounded byte/hash
  verification and generation publish sequence outside exact producer checks.
- New generation/save requests bind owner/history-directory scope, operation kind,
  immutable entry snapshot and token. Weak process-local request tracking prevents
  recover() from interrupting another visible operation's live producer or picker.
  Lost/released requests recover as interrupted; generation still recovers a valid
  already-published private package through the existing hash check.
- Authenticate current private copy and immutable metadata before persisting a new
  save token. Finish only the exact owned pending token. Legacy ID-only APIs remain
  compatible with old entries/tests, but cannot bypass token-aware operations.
  Later failed/interrupted saves retain earlier lastVerifiedAt.
- The Files presenter carries an immutable request and is keyed by its token. Its
  callback passes that request explicitly instead of reading whichever request is
  now in parent state. Both pre-verification and post-await UI identity guards
  reject old callbacks. Verification targets a captured history owner, never a new
  profile's computed store. Owner changes/runtime clearing release current authority
  and clear presentation state; late results cannot repopulate cleared UI.
- Observe owner-filtered history changes and recover on foreground entry, show
  pending save status, and disable duplicate live saves. Release generation ownership
  on failure/reset before recovery; generation/verification reject duplicate starts.
  A current background result is reset rather than leaving a finished worker
  holding live generation authority. Older tokens still cannot clear newer work.

## Limits And Validation

This is MainActor serialization plus process-local weak ownership, not an OS
cross-process lease, fsync guarantee or native crash/provider-delivery acceptance.
Destination bytes matching do not prove that the provider will retain them. No
changes to restore records/files, model/network, permissions, Android/Desktop,
version, CI policy or IPA. No full Android asynchronous-backup parity claim.

Seven dedicated Swift cases authored, NOT executed: legacy decoding; live generation
and legacy-bypass refusal; old save callbacks and retained verified time; live/lost
save recovery; foreign/forged request isolation; unavailable-key receipt failure;
changed metadata/corrupt private copy refusal. Fixtures use synthetic package bytes,
not complete portable archive integration. Existing large fixture file unchanged.

Source guard checks exact new hooks, eight Xcode entries, one localization key and
23 negative mutations. Existing crypto/copy/verifier/prune tail and generation
write sequence are compared directly to main. Independent restore view inverses
compose separately; no restore application code is duplicated.

No Swift/Xcode build, XCTest execution, picker/callback/lifecycle/concurrency,
storage-fault/restart/performance/provider acceptance, CI inspection, IPA or
automatic approval/merge. Source checks do not establish native correctness.

## Owned Background Backup Input

The pinned Android HealthBackupActivity opens/verifies selected input through
its Dispatchers.IO worker and CancellationSignal. The iOS importer still opened
and read up to 96 MiB directly on MainActor, and its unbound callback could fill
a reset/new owner's view. This follow-up binds a separate immutable picker
request to owner, dataset and verify/restore intent, keys its presenter by token
and passes that exact request through the callback. Both before starting and
after awaiting work, require current identity/scope and a non-background scene.
Reset, owner/dataset changes, plaintext clear and departure invalidate the
request; an old completion cannot clear or populate newer work.
The presentation binding itself checks that same request identity, so a late
system dismissal cannot set a newer request's choosing state to false.

A detached utility task now performs security-scoped, coordinated file reads in
64-KiB chunks, with the unchanged 96-MiB package limit plus one rejection byte.
Cancellation is checked before/after coordination and between reads; every
opened handle/security scope is balanced. Empty/over-limit/non-file input fails
without publishing bytes. A visible Cancel command resets this input job and
propagates cancellation to its worker. System picker cancellation is not shown
as a backup failure; unrelated errors with a matching numeric code still are.
No password, decrypted archive or health store enters the input worker.

Four additional Swift methods are authored only, NOT executed (eleven total):
request/scope/stale identity; byte boundary/empty/over-limit/scheme checks;
cancellation at every observed read boundary; detached non-main reading.
The pinned portable codec, generation, restore application, history/copy and
destination-verification kernels are unchanged. Whole input remains resident;
this is not streaming decryption, generation/restore offloading, measured latency,
OS/provider cancellation or device acceptance. A blocking provider coordination
or individual read cannot be forcibly interrupted. No native build, XCTest,
CI inspection, IPA, remote approval/merge or full Android parity is claimed.

## Prepared Private-copy Saves And Cancellable Verification

Normal UI saves now capture a Sendable metadata/file plan on MainActor and read
the private encrypted backup copy in a utility task. Its 64-KiB incremental SHA
reader retains the same expected length/hash and 96-MiB bounds. No history store,
keychain object or password crosses into that worker. Only a validated immutable
prepared value can be adopted. Adoption reloads history and requires exact owner,
directory, file path and complete starting entry equality before persisting a
new pending save token. A competing save, changed metadata or replayed prepared
value is rejected. No pending save receipt is created merely by preparing/reading.
The old synchronous prepareSave API delegates to the same plan/read/adopt path.

UI adoption additionally requires its current job token, owner, dataset and
non-background scene after awaiting. Cancellation/reset/departure discards the
read and cannot open a Files presenter later. The destination verification task
is now retained and cancellation propagates to its worker and existing coordinated
byte/hash verifier. Current request identity is checked BEFORE receipt persistence,
not only before UI publication. Backgrounding, owner/dataset change and plaintext
clear cancel/invalidate verification. Explicit Cancel records unverified, retaining
any earlier verified timestamp; interruption releases authority for existing
history reconciliation. It never declares that an external file was deleted.

Six more Swift methods are authored only, NOT executed (seventeen total): detached
read and one-shot adoption, foreign scope/changed history rejection, cancelled
read without a pending receipt, changed private bytes, cancellation at every read
boundary, and destination cancellation without a verified receipt. The archive
codec, generation publish sequence, history cipher/key/AAD, copy pruning and
receipt finalization kernel remain unchanged. The external verifier adds only
optional cancellation hooks around its existing byte/hash/coordination kernel.
The touched backup view also explicitly qualifies its failure state as self.error
inside catch blocks, avoiding collision with Swift's implicit caught error value.
This source correction is not a compiler result; companion-only recovery methods
and the rest of the app still require their own audit.

The full encrypted archive still resides in memory. Small history I/O/adoption,
legacy synchronous calls, generation source preparation, preview and restore work
remain on MainActor. No cross-process CAS, forced interruption of OS/provider
reads, native build/typecheck, XCTest execution, memory/latency/device acceptance,
CI inspection, IPA, approval/merge or full Android #3781/backlog completion claim.

## Retiring A Pending Files Picker

Reset formerly released a save only after destination verification had started.
A pending Files callback could therefore still retain a live request after the
page left navigation, and later start verification while the app remained active.
Reset now always clears save presentation/authority and cancels its retained
verification task, including the not-yet-returned picker phase. Disappearance
marks the page invisible before reset and clears history display state. A later
appearance reloads/reconciles rather than reusing a stale pending display row.

An explicit scene-local visible flag gates backup actions, picker/worker results,
save receipt consumption and history refresh. Foreground/history notifications
cannot repopulate an offscreen page. Restore entry also requires no active worker.
This flag supplements existing owner/dataset/request checks; it is not a new
permission, durable process marker or substitute for authentication/privacy gates.

Two further Swift methods are authored only, NOT executed (nineteen total): an
explicitly released request remains retired even when an old callback strongly
retains it; and an unreconciled old picker cannot finish or alter a new save's
receipt. Existing interrupted-state reconciliation and verified-time retention
remain unchanged. Native SwiftUI/document-picker appearance/dismissal behavior,
navigation and external file effects remain unverified. An external write may
still finish after retirement; no automatic redispatch, deletion, verified result,
provider cancellation or full lifecycle/device acceptance is claimed.
