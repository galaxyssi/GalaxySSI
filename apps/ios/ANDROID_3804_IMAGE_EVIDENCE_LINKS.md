# Android #3804 image evidence follow-up

Android #3804 (merge ee99d38e13d0811e04eeec899845401885db2c72) already
has an iOS review/link counterpart in merged #3925. Local image OCR jobs also
open that batch review, but its source-link mutation accepted PDF originals only.

- Accept authenticated PDF and image originals for explicit duplicate-evidence
  linking. Image regions must belong to page zero. Keep owner/dataset matching,
  full encrypted original readback, source ID/digest matching, fresh exact target
  revision checks, source uniqueness and all-or-nothing archive persistence.
- Preserve existing measurements, consume only selected reviewed drafts, and
  retain source links after archive reopen. No recognition/model/network request,
  implicit measurement confirmation or extra measurement is introduced.
- Export the linked original under its recorded safe extension, not always as
  original.pdf. Require matching type, byte count, digest and link source before
  building the ZIP. Keep the CSV/manifest/ZIP kernel and the legacy PDF API.
- Use source-neutral English/Chinese export labels. Existing confirmation,
  readback and no-notes CSV behavior remain unchanged.

Six registered synthetic Swift methods describe image linking/reopen, atomic
stale/page rejection, scope/tamper/reimport rejection, exact PNG ZIP bytes and
legacy/typed PDF entries using the existing archive reader. They are authored,
uncompiled and unexecuted. Node source contracts and mutations do not execute
Swift or establish native behavior. No build/typecheck, XCTest, simulator/device,
CI inspection or IPA is included; complete Android parity remains unproven.
