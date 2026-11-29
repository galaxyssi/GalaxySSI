# Android #3909 source-context disclosure follow-up

Android #3909 (merge e404c6ced960a28265d31b76ce21fd70c1660780)
already has an iOS parser/editor counterpart in merged #3911. This follow-up
addresses a remaining visible difference, not a second complete port.

- Always display the source-context section at its existing OCR review entry
  points, including when no labeled name or collection/measurement time exists.
- Disclose each missing field separately. An absent name asks the user to
  verify source ownership; a report date or physician name is not a substitute.
- Show at most three distinct values per field, with an overflow notice for
  the retained fourth value, matching Android's three-plus-notice presentation.
- Retain selectable detected text, explicit zone disclosure, ambiguity/future
  rejection and the existing optional user action to apply a source time.
- Preserve the parser, source context propagation, manual time confirmation and
  ownership confirmation. No automatic acceptance or identity inference is added.
- Add English fallback strings and Simplified Chinese resource entries.

Three additional synthetic Swift methods describe absent/partial labels and
bounded overflow inputs. They are authored only, not compiled or executed.
Focused Node contracts inspect source and reject deliberate source mutations;
they do not render SwiftUI or establish native behavior. No Swift build/typecheck,
XCTest execution, simulator/device, CI inspection or IPA generation is included.
