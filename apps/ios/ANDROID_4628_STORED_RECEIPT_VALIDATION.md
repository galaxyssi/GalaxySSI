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

## Verification and Limits

Run `node apps/ios/tools/check-stored-attachment-receipt.cjs` for focused source
contracts and eight rejected negative mutations. The existing registered Swift
fixture is extended with exact, absent, wrong, empty, null, numeric, Boolean and
object attachment-ID coverage. These Swift assertions are uncompiled and
unexecuted, not native acceptance evidence.

This is not a claim that every Android #4628 retry path has been audited. It
does not redesign Blob actor concurrency, retry-generation propagation, route
ownership, or delivery-store persistence. The existing dependency-release
operation still does not propagate its persistence result; a verified receipt
here is not a new guarantee of durable outbox storage. No Swift build, device,
simulator, CI run or IPA generation is included.
