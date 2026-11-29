# Proactive Transcript Commit Follow-up

Independent iOS follow-up to Android #3537 delivery behavior, based on main
c6bad3465c673dfb2dcecb23b095185c129c7447. The current Android runtime checks
transcript persistence and releases delivery on failure. This is not a claim
that #3537 introduced that older persistence requirement.

The iOS ordinary and digest paths previously ignored appendIncoming's persistence
outcome and accepted any matching turn or remote key as existing delivery. They
could mark an absent or conflicting transcript delivered and consume budget.

Both now use the existing encrypted chat database transaction/disk deduplication
API before publishing a cache row or completing delivery. Exact replay retains
the committed row. Mismatched content, owner, conversation, turn, remote key,
rich output and ambiguous existing rows fail closed; tombstone, schedule and
agent-turn write gates remain in the shared database implementation. Blank,
missing, private, paused or archived destinations cannot be used. Local delivery
traces remain local; no fabricated Signal transport/decryption trace is added.

Failure releases only the matching delivering message/group back to pending,
clears its lease and records a bounded static error. It does not count delivery,
feedback or intervention budget. Ordinary retry and expired-lease recovery use
the same committed transcript identity. Digest retry retains the original group
and destination rather than mixing new arrivals into the same dedupe key. Invalid
retry destinations are skipped without starving independent fresh digests. New
groups retain existing count/age/budget gates; retry groups still require current
budget, complete retained membership and recoverability. Invalid legacy groups
are not silently reassigned or treated as delivered.

The topic-created ancillary notice path is unchanged. Settings, routing outside
claimed digest recovery, source privacy policy, notification selection, message
schemas, crypto/SQL implementations, Android/Desktop and iOS version are unchanged.

Eight Swift fixture methods are authored source only, NOT compiled or executed:
single and digest forced SQLite abort/retry, original digest membership/target,
exact replay and collisions, transcript-before-completion recovery, replay write
failure, missing targets, private/paused/archived targets and non-starvation by an
invalid retry destination. The Node guard
pins the reviewed production source, reconstructs the entire main inbox outside
the declared hooks and rejects thirteen negative source mutations. It retains all
previous fixture source and the old dashboard guard's assertions.

Focused source contracts (including thirteen negative source mutations), checker
JavaScript syntax, npm run check:ios and whitespace checks pass. The older full
dashboard guard still fails on its unrelated ControlCenterView snapshot. A
read-only in-memory unchanged-main comparison reproduces the same assertion
message SHA256: 7004aba59c6099bba5b5d28c4eb3eaf4aeb7255c18ccc425e25ea920f88f7a26.
That historical check is not counted as passing or repinned.

Transcript and global proactive state are separate stores/commits. This does not
add a cross-store/process transaction, repair global-state save error reporting,
guarantee power-loss behavior or retract previously delivered content. A failed
global-state save can still recover through its existing lease and disk replay;
native fault/restart/concurrency behavior remains unverified. Ancillary notices,
source provenance/revocation and notification acceptance are not certified.

No Swift/native build/typecheck, XCTest execution, live SQLite faults, simulator,
device, CI inspection/dispatch, IPA, self-approval or merge. Source checks do not
prove compilation or native durability. The overall iOS backlog remains open.
