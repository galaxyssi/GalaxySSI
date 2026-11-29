# Android #3845 pinned trend revision follow-up

Android #3845 (merge 9af20da7e4f3f22efc1a122e9776230ff82b42a2) already
has chart-point selection and audit scaffolding in merged iOS #3847. This
follow-up supplies the missing complete read-only contributor detail.

- Display the contributor count inside point audit. Each contributor and the
  exact min/max/latest contributor can open its captured revision. Preserve the
  existing jump-to-row command and chart selection/calculation behavior.
- Bind the detail to owner, dataset, captured trend spec/cohort versions and
  point identity/day/value/contributor revisions. Rebuild the fresh chart and
  require the complete pinned reading, never substitute a later current value.
- Require local summary permission and the current application identity. Clear
  display state on inactivity, protection loss, scope/account changes and runtime
  plaintext revocation. A changed scope requires returning to refresh the trend.
- Show numeric/reported value, unit, diastolic, pulse, date in the captured zone,
  revision, provenance, condition, side, reference, notes and Bluetooth receipt
  metadata. Current record and paged revision history are explicitly expandable,
  bounded to that same record ID. The pinned section never changes selection.
- Retain primary sources and only secondary links targeting each exact historical
  record/revision. Report-original links bind both original ID and SHA-256. Table
  links pass the recorded digest; the existing table-source component gains a
  no-op-by-default digest guard before any preview/save use of its batch.
- Keep navigation links present when pushing a source child; observers still
  clear/revoke sensitive state. This is not a plaintext memory-wiping guarantee.
- English fallback strings and Simplified Chinese resources cover new controls.
  No edit callback, write/export action, network request or model invocation is
  added to the revision detail itself. Explicit source navigation reuses the
  existing source pages and their separate actions.

Six synthetic Swift methods are authored and registered, not compiled/executed.
Focused Node source assertions and mutations are not native acceptance. No Swift
build/typecheck, XCTest run, simulator/device, CI inspection or IPA is included.
No entire Android parity or native navigation/access correctness claim is made.
