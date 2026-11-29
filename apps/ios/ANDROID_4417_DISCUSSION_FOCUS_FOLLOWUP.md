# Whole-body discussion focus follow-up (Android #4417 / #4614)

Independent iOS-only change from main c6bad3465c673dfb2dcecb23b095185c129c7447.

Android's whole-body Ask action still resolves wholeItem(data), including its
heart fallback. The #4614 Android chapter-context change did not remove this
caller behavior. The previous iOS port changed the root to entry:nil and its
documentation incorrectly described that difference as parity.

The root now resolves the same focus used by its quick actions. It passes a
fresh educational structure selection, never the organ's retained Values,
metric, simulation or function selection. The question contains the focused
organ's existing educational context plus the actually visible whole-body
plate's bounded landmark/overview step. Existing organ educational illustration
references remain supplemental context; they are not used to resolve the
visible whole-body step. Generic non-whole catalogues retain entry:nil.

The preview freezes the topic ID and translated title alongside the prompt,
identity and plaintext generation. Confirmation checks the frozen ID against
the current entry before creating a discussion. Entry/mode changes clear pending
previews and prepared capabilities. Existing encrypted topic reuse, permission
checks, sheet-dismiss navigation, expiry, single-use consumption, previous
conversation restoration and empty-attachment dispatch remain unchanged.

The source checker verifies Android's retained caller and exact item-ID handoff,
main-relative app deltas, unchanged generic prompt body, broker, scoped reader,
personal Values, encrypted topic index and native playback. Negative source
mutations are not Swift execution. Two additional Swift methods cover heart and
lung focus, stale retained Values/artwork selection, whole-plate context, fallback
and bounded steps; all twelve discussion fixture methods remain unexecuted.

The whole-actions source guard now passes after restoring focused routing. The
discussion guard inverts only this follow-up's exact app changes before applying
all its original privacy assertions, and accounts for the two added fixture
methods. Its unrelated historical snapshot failure and the related-readings
guard's historical failure remain; neither is claimed as passing. This PR does
not delete their privacy assertions or repin unrelated snapshots.
No Swift/native compilation, XCTest, UI/device/lifecycle acceptance, CI
inspection, IPA, self-approval or merge is performed. The iOS 15 minimum and
Android/Desktop sources are unchanged.
