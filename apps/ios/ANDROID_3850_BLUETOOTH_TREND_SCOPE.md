# Android #3850 Bluetooth trend scope follow-up

Android #3850 (merge aadddcafdff64b5e43e91518e75c799e7e729b80) already
has an iOS device-receipt/backup counterpart in merged #3852. This follow-up
addresses remaining picker scope and provenance-label differences.

- Device options use the displayed metric and measurement-time window, ending
  at the fixed trend snapshot. Out-of-period, future and deleted readings do not
  supply options or override an in-period device name. The legacy unbounded
  options API retains its default behavior for other callers.
- Selecting a device selects the Bluetooth source. Switching to any non-Bluetooth
  source clears the device filter, preventing impossible manual/device cohorts.
  Existing comparison-anchor picker locks and Health-origin resets remain.
- A domain-separated SHA-256 short token replaces the list ordinal in device
  labels. Same-name devices remain distinguishable when the options list changes.
  Raw CoreBluetooth UUIDs are not displayed. The eight-hex-character token is a
  display aid, not authentication or a collision-free identity; filtering still
  uses the complete existing device UUID.
- The point-audit source label includes that selected device, including a stable
  unnamed fallback if its current option is unavailable. Existing sample,
  revision, source and consent checks for charts/Agent analysis remain unchanged.

Three registered synthetic Swift fixture methods describe window boundaries,
excluded rows, scoped names, unchanged device matching and stable tokens. They
are authored, uncompiled and unexecuted. Focused Node contracts check exact
source scope and deliberate mutations, not native behavior. No Swift build or
typecheck, XCTest execution, device/simulator, CI inspection or IPA is included.
