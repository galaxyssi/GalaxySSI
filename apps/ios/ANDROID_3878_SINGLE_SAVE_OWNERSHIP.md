# Android #3878: Owned Single-Original Saves

Android #3878 (`3c826053b4f5b12bd3633caa5ac8cc7a918ec4a0`) binds a save
to the reviewed original, rejects a changed source and verifies destination
bytes before reporting success. iOS already checks source identity and the
destination digest, but its shared exporter callback selected the current
mutable attempt and its unstructured verification task could finish after
navigation or a new operation.

This follow-up adopts the existing measurement-export ownership pattern:

- Each single-original operation captures a unique request token, full original
  metadata, owner, dataset and storage directory.
- A request-keyed native file-export presenter captures the request in its
  completion. Its binding cannot dismiss a replacement operation. The existing
  ZIP modifier cannot consume single-save callbacks or change their binding.
  Its document remains alive if the picker dismisses before delivering completion;
  only an owned completion or explicit invalidation removes it.
- Destination verification uses a view-owned task and detached file read.
  Request, scope, visibility, active scene and protected data are checked again
  before recording a receipt or presenting success.
- Source preparation also uses an owned, cancellable background task. It reads,
  authenticates, decrypts and hashes the original off the main actor, and checks
  the current selection again before presenting Files. Progress and cancellation
  are available in English and Chinese; concurrent ZIP actions are blocked.
- A file-private-initialized proof binds authenticated source bytes to the owner,
  dataset, directory, file and full original metadata. The receipt path rechecks
  the current index, removal state and authenticated header, without decrypting
  the full original again on the main actor. Existing receipt format is unchanged.
- Backgrounding, navigation, owner/storage changes and privacy clearing revoke
  pending single-save work. User cancellation creates no failure receipt.
  The file provider may temporarily make the scene inactive; verification waits
  for an active, visible view rather than accepting an unowned callback.
- Confirmation shows the original name, MIME type and byte count. The original
  file name is offered to the system save UI. Existing source
  authentication, checksum verification and encrypted receipt storage are reused.

No export schema, retention policy or existing ZIP receipt implementation is
replaced. No externally managed destination is automatically deleted when its
ownership cannot be proved. The base verifier can finish its current bounded
read after cancellation; cancellation checks and ownership gates prevent that
late result from publishing or recording a receipt. This is not a claim of
interrupting a blocked file provider or guaranteed plaintext memory wiping.

Six new registered Swift test methods describe request/scope fencing,
destination corruption and cancellation, and receipt scope/reimport checks.
These assertions are authored, uncompiled and unexecuted. Focused Node source
contracts and `npm run check:ios` are source verification, not native acceptance.
No Swift build/typecheck, XCTest execution, simulator/device run, CI inspection
or IPA generation is included.

Key/index/restore preflight and the small receipt write retain the existing main-
actor store boundary. No latency measurements or guarantee of interrupting a
single in-flight AES operation or a blocked file provider are claimed. Historical
callers of the original receipt API keep its complete source re-read behavior.
