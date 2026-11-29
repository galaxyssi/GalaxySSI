# Android #4628: stored attachment receipt validation

## Source and Scope

Follow-up to the merged iOS foundation #4645. Android #4628 commit
`3fa5c7e3b4339106c2c38ecb2aa2a23b16caa681` rejects mismatched attachment
identifiers and validates storage receipts before reporting transfer completion.
This PR is independent, based on main, and changes only iOS files.

## Changes

- The shared outbound matcher rejects a present attachment ID unless it is the
  exact expected String. Missing IDs remain compatible with legacy receipts,
  matching Android's optional-field handling. Existing hash, scope, generation,
  source-message and recovery-request validation remains in place.
- The phone-to-phone stored-receipt handler now acknowledges the receipt before
  publishing completed progress or scheduling the parent outbox. Rejected or
  unmatched receipts cannot paint a successful completion through this path.
- Existing unknown per-file delivery labels and strict Blob receipt validation
  already cover those parts of Android's change and are not reimplemented.
- Both receipt pipelines read the current persisted Blob retry generation before
  checking the payload. Journal read failure is not treated as generation zero;
  the modern Blob path also requires an existing outgoing job.
- The legacy stored-receipt path rechecks the profile, full current paired route,
  original transfer and tracked per-file peer/ID/generation before and after
  asynchronous Blob processing. The modern tracked-file commit likewise checks
  the persisted peer binding and exact attachment ID before recording storage.
- Blob acknowledgement reloads its job journal after relay cleanup and removes
  only the exact job it originally observed. Added jobs are retained; a cancelled,
  retried or otherwise changed job is not overwritten or acknowledged. Reserved
  retries cannot be accepted as completed transfers.

## Verification and Limits

Run `node apps/ios/tools/check-stored-attachment-receipt.cjs` for focused source
contracts and eight rejected negative mutations. The existing registered Swift
fixture is extended with exact, absent, wrong, empty, null, numeric, Boolean and
object attachment-ID coverage, plus an explicit current-generation fixture with
stale generations rejected. These Swift assertions are uncompiled and
unexecuted, not native acceptance evidence.

`node apps/ios/tools/check-stored-attachment-owner.cjs` checks the reviewed retry,
owner and post-await commit fragments and rejects 16 negative source mutations.

This is not a claim that every Android #4628 retry path has been audited. It
does not replace all Blob actor operations or audit every failed/missing receipt
path. The stored-receipt actor fix does not establish cross-process journal CAS,
HTTP deletion behavior, or end-to-end delivery. The existing dependency-release
operation still does not propagate its persistence result; a verified receipt
here is not a new guarantee of durable outbox storage. No Swift build, device,
simulator, CI run or IPA generation is included.
