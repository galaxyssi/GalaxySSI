# Collaboration: allocation, handoff and paired evaluation

Android goal checkpoints distinguish availability, completion, independent
review and measured improvement. None of these implies the next. The group
limit is 1,024 identities, not 1,024 concurrent model calls. Existing provider
capacity, permissions, budgets and cancellation rules still apply.

## Reuse at a settled checkpoint

The coordinator can keep explicit person IDs or request vacancies as before.
The host reserves named work, in-flight identities, the coordinator and
existing vacancy bindings before matching the other vacancies. Only published,
idle identities with the same group, agent, model, capabilities and role can
substitute. Up to 1,024 reuse aliases are kept per person, not shared across
the whole roster. Filling one history leaves prior bindings and explicit work
available but removes that person from new alias selection. Independent
reviews exclude authors of the named review targets
and milestone subjects, not the suppliers of supporting test data. The work
graph and final contributor checks remain authoritative.

The host considers constrained vacancies first and uses alternating paths to
maximize existing identities assigned. It can move an uncommitted choice, not
a running task or bound identity. Comparable outcome/time/cost data inform
preferences; completed-work counts break ties before roster order. The result
does not guarantee optimal cost or quality. The coordinator's checkpoint
summary counts forced choices, flexible choices and new identities separately.
It samples identities, never their private outputs.

The last 128 observations inform dispatch statistics. Successful receipts also
store the work signature, so rotating that cache does not authorize an exact
repeat under another ID. Older receipts without signatures remain readable;
unrecorded signatures cannot be reconstructed. This is not semantic deduplication.
Intentional replication still needs an explicit reason and material difference.

## Review trail

A host acceptance receipt can contain a versioned `review_trail` JSON string.
Each bound criterion names the actual saved delivery and review revisions,
digests, author identities, review kind, selected verdict and host check result.
A positive verdict can still fail the checks. Evidence counts refer only to
distinct original observations with complete read coverage, not proof that
someone understood the content. Missing rows are unverified, not passed.
Only the enclosing receipt, bound to the assessment, criteria, goal and dispatch,
can certify acceptance. Old receipts have no reconstructed review trail.

## Comparing two versions

Numeric experiments report per-case `paired_changes`: improved, worsened,
unchanged and unknown counts, respecting metric direction. Missing pairs do not
count as losses or zero-valued observations. Existing numeric criteria keep
their own thresholds.

For binary pass/fail tests, register `paired_acceptance.test_suite_sha256` on the
case **before** the trial, with direction `maximize`. The tool report supplies:

- `case_key`: unique per variant within the registered case, identical across the
  two observations for one repetition.
- `value`: 1 for pass or 0 for failure.
- `test_suite_sha256`: same suite as registered.
- `acceptance_path`: `direct` or `fallback`. The `tested_sha256` is the exact tested
  revision, equal to `variant_sha256` only for direct evaluation.

In this mode report both ordinary and direct-only changes. A new loss, missing
pair or candidate fallback pass prevents promotion, even if the mean improved.
A fallback is not recoded as a failed test of the original candidate. Counts
describe the observed reports; no general superiority claim follows.
