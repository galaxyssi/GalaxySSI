# Android #3777: existing table-original preview follow-up

This independently based iOS follow-up addresses the grid and stale-preview gaps
in the previously merged iOS #3839. It does not claim completion of Android #3777.
Android reference: `69c58da3a`, especially `HealthStructuredOriginalPreview.kt`.

## Implemented

- Replace per-row disclosure groups with a vertically and horizontally scrollable
  grid, column letters or JSON headers, alternating rows and fixed column widths.
- Show at most 20 data rows, 12 columns and 512 UTF-16 code units per cell. Raw CSV
  includes its first record; JSON uses key/value or single-value columns. The
  existing batch route uses this same reader, with linked measurement provenance
  retained below the grid. XLSX keeps physical worksheet row numbers, including
  empty physical rows, and displays formulas instead of their cached results like
  Android. Error cells retain their source text. Legacy sample callers keep the
  existing formula/cache display; nothing evaluates formulas. A bounded cell detail sheet avoids losing multiline
  values to three-line grid clipping. Clipped values end with an ellipsis.
- Preserve the default legacy sample contract (30/12/256) for existing callers.
- Parse the existing table bytes on a detached task. Propagate cancellation to
  that worker and check cancellation before/after parsing. Match the request,
  foreground scene, owner, dataset URL and freshly resolved batch identity/name/
  digest before publishing. Worksheet changes invalidate older requests.
- Cancel disables automatic restart until explicit reload. Navigation departure,
  backgrounding and runtime plaintext clearing drop the sample, sheet names,
  linked-record presentation, confirmations and selected cell. Encrypted records
  reads, linked export preparation and document export stay on their existing path.
- Keep original and linked ZIP save confirmation, fresh linked-reading scope,
  date-only provenance and clinical mapping. Raw-library kind changes are listed below.

## Raw original-library extension

CSV, JSON and XLSX can now be selected in the original library without clinical
mapping. They use the existing authenticated/encrypted original index and files,
removal, exact-byte single-save, ZIP export and portable backup paths. A new
`structured` kind records a supported declared document extension, not a guarantee
of parseable content. Storage and restore retain nonempty structured originals up
to 64 MiB independently of preview success; images/PDFs retain their existing
16 MiB ceiling. The file picker grants the larger read budget only to supported
document extensions, then actual native image/PDF classification still enforces
the smaller native limit. Encrypted headers, restore staging/promotion and backup
manifests use the same kind-specific limit. The existing 512 MiB library aggregate
and 64 MiB selected-ZIP source limits remain. Portable backups now allow 64 MiB
of source payloads and a 96 MiB encoded/encrypted archive, accommodating base64
JSON overhead without silently omitting larger originals. AEAD and backup wire
formats are unchanged. Older readers with smaller archive limits need upgrading.
Canonical extension,
kind classification, byte count and SHA-256 are still checked; authenticated
owner-bound storage and restore transactions are unchanged. Native image/PDF
classification still takes precedence. Truncated display names are not used to recover the
format. Existing `image` and `pdf` raw values stay unchanged; older clients that
do not know `structured` cannot read these newer archives and must be upgraded.

The Files tab includes both PDFs and structured originals. A new foreground-only,
request/owner/dataset-scoped worker previews the authenticated original, rechecks
its exact indexed selection before publishing, and clears on removal/index events.
The existing parent owns explicit raw-save/removal confirmation. A failed preview
does not prevent original save, ZIP export or encrypted backup/restore. Its error
text reports preview unavailability rather than implying original loss. Empty JSON roots
and worksheets show an empty state. JSON root objects, arrays and scalars are
supported, preserving raw numeric lexemes, duplicate key rows and source order.
JSON number lexemes are checked against the
[RFC 8259 number grammar](https://www.rfc-editor.org/rfc/rfc8259#section-6), without
conversion to machine numeric types. Valid numbers are replaced by `null` only
in transient validation data, then Foundation validates container/string/document
structure. This avoids numeric range/rounding failures while retaining original
lexemes for preview and exact-byte export. Null substitution cannot turn an
invalid numeric object key into a valid string key. Integer validation has a
conversion-free fast path; decimals/exponents use Foundation's regular-expression
engine. A delimiter-aware scan extracts the original fragments after validation.
The lexical preflight rejects non-JSON whitespace/literals, raw string controls
and trailing commas, including the latter even on Foundation implementations
[that permit them](https://github.com/swiftlang/swift-corelibs-foundation/blob/main/Sources/Foundation/JSONSerialization%2BParser.swift).
Whitespace-only/BOM-only documents produce an empty sample like Android; the
original library's existing nonempty-file policy is unchanged. Validation data
is bounded to four times the text-input budget and is not used as source content.
JSON cells now use Android's six-field object summaries, nested object/array
placeholders and bounded decoded/quoted strings. Summary clipping propagates to
the limited-preview state instead of disappearing when a long value becomes short.
The encoder retains forward-slash escaping, matching the platform
[Android SDK JSONStringer implementation](https://android.googlesource.com/platform/prebuilts/fullsdk/sources/+/88c7ff1cd72d6305ec59f97aadc2198cc2dc3592/android-34/org/json/JSONStringer.java).
CSV reuses the existing parser in a separately bounded sample mode, including its
first source record. Comma, semicolon and Tab candidates use that same parser;
scoring prefers multi-column records, then width consistency and width, with
comma winning exact ties.
The chosen dialect is limited to 256 columns and 16,384 UTF-16 units per cell.
An over-limit probe cannot silently fall back to a single-column interpretation.
Text input accepts strict UTF-8 or BOM-selected UTF-16LE/BE, with lossless
round-trip validation. CSV uses a physical-byte read window of at most 2 MiB
from an authenticated resident structured original (up to the 64 MiB storage cap),
not a whole-file size cutoff. The shared CSV state machine reads byte/code units
from a BOM-aware bounded input and decodes each completed selected/lookahead
field; unselected invalid tails do not poison the sample. It requires a complete
21st record to determine more rows. Exhausting the window or an incomplete UTF-16
unit in a truncated window throws a limit error, not synthetic EOF. Literal BOMs
inside fields remain content. Clinical CSV retains full-input UTF-8 validation
and its original import limits. JSON uses the bounded sampled window described below.
XLSX uses the existing ZIP/XML readers with a preview-only 64 MiB archive input
ceiling, up to 256 selectable worksheets, 21-physical-row lookahead and 256-column
bound. These match Android's archive/sheet/column limits and the structured
original-library file limit. Preview includes physical empty
rows, displays formula text without the cache, and retains error-cell text.
Only displayed formula text contributes to preview clipping; an unshown long
cache cannot set the limited flag. Clinical import still has its 1 MiB archive,
64-sheet and 500-row/64-column policies, header requirements and formula consent.
Clinical CSV retains its UTF-8/comma/8,192-byte-field/1 MiB policy. Raw-preview
worksheet names are nonblank and at most 200 UTF-16 units, matching Android's
metadata policy; clinical worksheet-name behavior is unchanged. CSV/JSON linked
measurement ordinals remain import ordinals, not raw-grid coordinates that now
include the CSV header record.

Both the recognition enqueue API and worker reject structured originals; the
recognition/visit-document pickers exclude them. Report-linked exports classify a
structured original as mismatched instead of treating it as a PDF. Backup restore
uses the stored canonical extension/classification plus exact size/digest
validation, not the bounded preview parser. Invalid syntax, unsupported worksheet
content or preview-size limits do not discard the original. Unsupported file
extensions, empty/oversized payloads and mismatched manifests remain rejected.

## Bounded JSON preview window

JSON now consumes at most a 2 MiB physical-byte window from a structured original
up to 64 MiB, rather than rejecting the whole file above 2 MiB. CSV and JSON share
the existing BOM-aware code-unit input; the legacy CSV input name is an alias.
A framing scanner selects complete root array elements/object members, respecting
quoted escapes and nesting. Foundation plus the existing strict lexical preflight
still validate JSON grammar; the scanner is not a replacement JSON parser.

After 20 items, a comma triggers a bounded next-token lookahead: object names and
array strings/literals are read/validated, while a next array/object needs only its
opening delimiter. This matches the reference's `hasNext`/peek granularity in the
[platform reader](https://github.com/aosp-mirror/platform_frameworks_base/blob/main/core/java/android/util/JsonReader.java),
not a full 21st value traversal. A transient closing delimiter lets Foundation
validate the selected prefix; it is never saved/exported as the original. The
`more` flag propagates separately. Without more items, closing syntax and trailing
JSON whitespace must reach real EOF. Scalars also require document completion.
Budget exhaustion throws instead of manufacturing EOF; malformed selected syntax
cannot be repaired by closing the preview window. UTF-16 window text may expand
to at most 4 MiB UTF-8 for validation, with the existing 8 MiB masked-data cap.

Preview is not full-document validation. Unselected container contents or values
after a lookahead name may be incomplete/malformed and are deliberately not read.
Foundation structural/string/depth rules, strict literal policy and physical
buffering differ from the platform reader; full runtime parity is not claimed.
Original decryption still materializes the whole authenticated payload.

## Whole-package XLSX preflight

Original XLSX previews now use the existing ZIP verifier before building any
worksheet/string models. Read-only verification options allow 10,000 package
entries and 64 MiB total expanded content. Declared aggregate expansion is bounded
before extraction; every non-directory entry then passes the existing exact
size/CRC checks. Package paths retain exact names while rejecting absolute Unix
paths, parent traversal and backslashes. Exact duplicate names, including unused
entries, fail rather than being hidden by selected-part filtering. No extraction
to a filesystem destination is introduced. Other ZIP callers retain the prior
500-entry/128 MiB defaults and extraction path sanitization.

All XML/relationship parts, including unused worksheets and rows after the sample,
are parsed with the existing safe XML helper. Macro binaries and macro-enabled
content types are rejected. Metadata parts have a 4 MiB byte bound; physical row
and cell addresses must remain increasing/in range (1,048,576 rows/256 columns),
using the shared existing coordinate parser. Contiguous XML character/CDATA text
is capped at 65,536 UTF-16 units across delegate callbacks. Only needed workbook,
relationship, string and worksheet parts are retained after validation. Default
clinical imports still use the prior Office reader and its limits.

Cancellation is checked around per-entry extraction and by XML delegate events.
The existing ZIP inflater and CRC loops are not forcibly preemptible. XML encoding
and DOCTYPE policy remain those of the existing UTF-8 XML helper; no new ZIP64,
compression-method or spreadsheet-cell engine is claimed. The whole-package read
is in memory, not Android's authenticated seekable decryption channel.

## Preview-only XLSX text decoding

Original preview no longer inherits the clinical 8,192-byte cell/formula/shared
string cap or the 32,000 shared-string entry count. These preview values remain
bounded by the preceding 64 MiB package, 4 MiB metadata and 65,536-unit XML text-node
preflight budgets. Rich text can span multiple individually bounded text nodes;
the 512-unit display cap is applied after decoding rather than rejecting the source.
Default clinical callers retain their existing byte/count limits and raw values.

CDATA is routed through the same character collectors for preview inline/shared
strings, cached values and formulas. Shared-string phonetic `rPh` subtrees are
excluded from preview text, following the pinned reader's
[SST policy](https://github.com/dhatim/fastexcel/blob/0.20.2/fastexcel-reader/src/main/java/org/dhatim/fastexcel/reader/SST.java).
Preview boolean cells show `true`/`false` for `1`/`0` and blank for empty/invalid
values. This follows the boolean parser plus parse-error-as-empty-value behavior
of Android's `ReadingOptions(false, true)` and
[cell text conversion](https://github.com/dhatim/fastexcel/blob/0.20.2/fastexcel-reader/src/main/java/org/dhatim/fastexcel/reader/RowSpliterator.java).
The legacy clinical path keeps prior CDATA/phonetic/raw-boolean behavior; this is
not a change to measurement interpretation or formula consent.

This does not implement all fastexcel behavior: Unicode-version-dependent digit admission,
malformed/out-of-bounds shared-formula references, overlapping-array precedence, Unicode-digit shared-string indices, style/format
admission and malformed cell-container handling still have compatibility differences. Missing
tables, exhausted tables and ordinary signed-32-bit string references now follow
the reference display policy, without its reference-sized padding allocation. Eager
in-memory shared-string loading is not the reference's lazy table reader. Native
parsing, scheduling and memory behavior are unverified.

## Background authenticated preview read

The raw preview now prepares an immutable `Sendable` read capability from the
current structured selection on the main actor, then opens/reads/authenticates
and decrypts the payload on the same detached worker that parses the preview.
It does not capture the Store, secret-provider object, mutable index or a restore
lease in that worker. Each call owns and closes its own file handle. The shared
existing payload verifier retains exact byte count, owner/ID/digest AEAD binding
and SHA-256 checks; the encrypted header must equal the entire expected Original.
Cancellation is checked before open, after header verification and after payload
verification. This follows the repo's immutable-reader pattern and
[Swift's global-actor boundaries](https://github.com/swiftlang/swift-evolution/blob/main/proposals/0316-global-actors.md).

The capability is not permission to publish stale data. Completion and failure
must still match the request, foreground scene, owner, dataset and entire expected
Original; completion freshly validates current indexed selection. Removal/index
events and plaintext/lifecycle invalidation keep clearing the preview. No restore
lock is held across an await. A read already in flight can finish after removal,
but stale results cannot be published through this route. Metadata/index reads
and restore reconciliation remain on their existing main-actor path. There is
no promise of instant AES cancellation, memory erasure or streaming decryption.

## Remaining differences and verification limits

CSV and JSON preview parsing consume bounded 2 MiB physical-byte windows,
but authenticated original reads still materialize the whole stored payload;
this is not streaming decryption or streaming disk I/O. Structured retention has a
64 MiB per-file ceiling, while native reports remain at 16 MiB. Retention/export
still use whole-payload encryption and portable backups still encode whole JSON,
unlike Android's streaming encrypted import. The higher bounds increase potential
heap usage; native memory-pressure, responsiveness and fault acceptance remain
unverified. Library aggregate, selected ZIP and backup aggregate/encoded budgets
still apply, so an entire populated library is not guaranteed to fit one backup.
The XLSX reader accepts up to 64 MiB archives for original previews and 256 sheets.
Original preview now applies whole-package ZIP/XML preflight with 64 MiB expanded
content and 10,000 entries. The legacy clinical Office reader retains its 24 MiB
selected XML/96 MiB declared aggregate/2,000-entry bounds. Default clinical
shared-string/cell limits remain; original previews use the preflight-derived text
budgets described above. The existing iOS ZIP/XML and
cell-type/date formatting behavior is not a complete fastexcel implementation;
ZIP64, non-stored/non-deflate methods and non-UTF-8 XML are still unsupported.
Clinical XLSX remains limited to 1 MiB/64 sheets.
CSV dialect detection reuses
the local parser with deterministic candidate scoring, not Univocity's exact
detector implementation. CSV tails after lookahead are not fully validated or
described as imported. XLSX preflight validates all package CRC/XML/addresses, not
full clinical cell semantics after preview lookahead; original
bytes are kept intact. Foundation validates selected JSON prefix/values and
lookahead tokens rather than the entire original after the sample is complete.
Its structural/string/depth compatibility boundaries and buffering differences
remain, and no cross-platform runtime parity is claimed.
Current preview cells use Android's UTF-16 bound,
including long combining sequences (legacy default callers remain unchanged).
Native parsing is not forcibly preemptible: cancellation
prevents publishing after it returns; it is not instant interruption or heap erasure.

## Verification boundary

Only JavaScript source contracts, negative source mutations, the existing iOS
project-structure check and whitespace checks are permitted for this work.
Four grid Swift fixtures cover limits, exact-boundary values, sparse source
rows/formula caches and configuration bounds. They are authored and registered,
not executed. One hundred twenty-seven authored raw-original fixtures cover JSON lexemes/roots,
CSV quoted records, large sparse worksheet sampling, input rejection and encrypted
storage/reopen/type/recognition exclusion, combining-sequence bounds, 2 MiB
text/clinical separation, delimiter/column/cell limits, BOM/malformed encoding,
six-field summaries and worksheet-name metadata policy. Additional cases cover
out-of-range numeric lexemes, masking/source separation, invalid numeric object
keys/numbers/structure, strict/empty JSON whitespace and dense integer arrays.
Four more cases cover retention above preview limits, opaque encrypted backup
restore, manifest/size tampering and existing storage/type bounds. They are also
not executed. Five CSV-window cases cover larger originals, UTF-16/field BOM and
surrogate retention, actual budget-vs-EOF behavior, selected/lookahead encoding
errors, clinical quoted-EOF compatibility and stored-source byte preservation.
Six XLSX cases cover archive/clinical budget separation, 256-sheet selection and
257-sheet rejection, physical empty-row lookahead, formula/error presentation,
cache-independent clipping and preview/clinical column bounds.
Four typed-size cases cover distinct native/document budgets, larger file-picker
import/reopen/exact exports, a 37 MiB original through backup/restore beyond the
former source/encoded limits, and rejection of native kinds using a larger
document budget. Fixture setup now creates temporary storage directories before
opening leases. These large-data cases are authored only, not memory acceptance.
Five async reader fixtures cover detached exact-byte reads, stale/native/removal
rejection, pre-cancelled reads, authenticated header/payload tampering and concurrent
independent handles. They are authored, not executed; no actor scheduling or native
storage/race acceptance is claimed.
Eight JSON-window cases cover larger arrays/objects, duplicate keys and numeric
lexemes, UTF-16/BOM/selected Unicode, malformed selected syntax, token lookahead,
exact-row document completion, budget exhaustion and stored-source preservation.
Nine whole-package cases cover unused/late worksheet errors, unused-part CRC,
macro rejection, duplicate/unsafe paths, metadata/CDATA limits, all addresses,
more than legacy entry limits, pre-extraction expansion bounds and cancellation.
Eight cell-text cases cover long inline/formula/shared strings, shared references
beyond 32,000 entries, mixed CDATA, phonetic exclusion, boolean conversion, the
retained clinical byte boundary and multi-node rich text. Clinical expectations
are authored as well, not demonstrated by source checks.
The grid now uses Android's 132-point table/key columns, 260-point JSON value
columns, 62-point row numbers, 14-point text and a 44-point minimum row height.
Rows grow with wrapped text; measured scrolling remains bounded to 480 points.
Table headers use letters, JSON headers use localized Key/Value, blank cells stay
blank and whitespace-only cells do not open details. Status separates lookahead
rows from clipped columns and clipped cell text. A CSV lookahead-only wide row
does not widen the displayed sample; empty raw XLSX rows keep row numbers only.
These are source-level layout changes, not measured native visual acceptance.
Empty shared-string cells (missing or empty `v`) now display blank in the raw
preview without requiring a shared-string table or resolving index zero, matching
fastexcel 0.20.2 `RowSpliterator.parseString`. References use signed 32-bit integer
parsing. Missing tables resolve valid references to blank; present-table positive
indices past the end resolve blank without allocating reference-sized padding.
Malformed/overflow indices and negative indices into present tables still fail;
clinical parsing keeps its previous behavior. Six new fixtures cover these
distinctions. JSON numeric lexemes already match Android's
`JsonReader.nextString()`; the separate XLSX decimal display adapter is described below.
Raw previews now admit the pinned reader's six cell types (`n`, `b`, `e`, `str`,
`s`, `inlineStr`), rejecting unknown/date types only in the sampled preview path.
Raw shared/inline/cached strings preserve `_xNNNN_` text instead of applying the
clinical export escape decoder. XML entity and CDATA decoding still applies.
Inline-string previews collect the entire `is` container, including inter-run and
phonetic text, and ignore `v`/`t` text outside it, matching `parseInlineStr` and
`SimpleXmlReader.getValueUntilEndElement`. Shared-string phonetic exclusion is
unchanged. The clinical reader retains its former type admission, escape decoding
and `t`-only inline collector. Six further fixtures cover these distinctions.
Empty ordinary formula nodes now fall back to cached text rather than rendering
`=` when no array formula has been resolved. Inline-string empty formulas remain
present and render `=`; shared-string formulas are ignored by the preview path.
Repeated ordinary/inline formula nodes use the final expression, not concatenation.
The clinical formula flags/accumulation and formula-consent path are unchanged.
Four added fixtures cover these rules, and the former empty-formula expectation
now follows the pinned reader. Shared-formula conversion and bounded array-range
support are described below; overlapping-array precedence remains incomplete.
Repeated well-typed ordinary cached values now replace prior text; repeated inline
`is` containers likewise use the final container, including an empty final one.
Shared-string cells use only the first `v`, even when empty, and reset that state
between cells. A later shared value cannot repair a malformed first reference.
Superseded text does not drive displayed-cell clipping. Clinical concatenation
remains unchanged. Six further fixtures cover these rules; numeric parsing and
retained prior values after repeated parse errors are handled by the adapter below.
Array declarations now register normalized rectangular ranges in the sampled
worksheet reader. Existing later ordinary cells with absent/empty formulas inherit
the declared expression; explicit nonempty formulas win and shared/inline strings
do not inherit. Empty declared array expressions remain present (`=`). A repeated
identical range replaces its expression for subsequent cells without rewriting
earlier rows. Reader state is recreated per worksheet read. There is no evaluation,
relative-reference translation or expansion into missing cells.
Range metadata uses the shared column decoder after anchored canonical A1 parsing:
optional absolute markers, ASCII upper/lower letters, one cell or a rectangle,
positive rows up to 1,048,576 and up to three column letters. Inverted/malformed
ranges fail preview; splitting stops after the first colon to avoid allocating an
unbounded number of intermediate pieces. This is stricter than fastexcel's permissive malformed-address
handling. At most 21*256 distinct sampled array declarations are retained; replacing
an existing range does not consume another slot. Overlapping-range precedence is
not claimed equivalent to Java HashMap iteration. Clinical parsing remains unchanged.
Nine new fixtures cover range propagation, priorities/exclusions, empty expressions,
large sparse/absolute/lowercase bounds, redefinition, worksheet isolation, invalid
ranges, missing/single-cell ranges and cache-independent clipping/source bytes.
Shared declarations now save their index, expression and base cell in the sampled
worksheet reader. Followers translate the base expression using their row/column
offset, not cached text or follower text. Reusing an index updates subsequent
followers, missing-index declarations/followers share a distinct key, and orphan
or malformed/overflow index references fail preview. As in the pinned reader, the
declared shared range is validated but does not restrict follower lookup. The map
is worksheet-local and retains at most 21*256 distinct indices. Shared-string and
inline-string cell types bypass shared metadata. Empty translated expressions may
fall back to an existing array formula or cached value. Clinical parsing is unchanged.
`GalaxySSIHealthXLSXSharedFormula` is a separate non-evaluating Swift adapter of the
fastexcel 0.20.2 scanner, with Apache-2.0 provenance. It preserves quoted text and
absolute dimensions while converting uppercase A1 references, including ranges.
Pre/periodic/post cancellation checks remain in the worker. Canonical rows and
three-letter columns are bounds checked before/after shifting rather than generating
invalid references. This is stricter than the reference for malformed/out-of-bounds
addresses. The pinned scanner is not a complete Excel parser: lowercase references,
names/digit-bearing function identifiers, quoted sheet names and structured-table
references retain its limitations. Decimal rendering uses the separate adapter below.
Eleven new fixtures cover dimension shifts, quoted/Unicode text, real shared-node
reads, orphan/invalid/missing/signed indices, redefinition/outside-range lookup,
cache-independent clipping/source preservation, array/cache fallback, bounds,
worksheet isolation and pre-cancellation. They have not been executed.
`GalaxySSIHealthXLSXPreviewNumber` independently implements the documented
[decimal string representation](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/math/BigDecimal.html#toString())
for display, not arithmetic. Foundation regex validates normalized tokens;
coefficients stay digit strings, with no floating-point/Decimal conversion or
rounding. Signed 32-bit exponent/scale bounds, trailing scale, unsigned zero and
plain/scientific layout are preserved. Large exponents do not allocate expanded
zero runs. BMP decimal digits normalize using Swift Unicode properties; runtime
Unicode-table version differences remain unverified. No JVM source is vendored.
Only numeric original-preview cells use this adapter. Invalid initial numeric or
boolean values stay blank; invalid repeated values retain the prior parsed text,
and empty values clear it. String/error cells, clinical raw caches and JSON number
lexemes retain their policies. Cancellation checks bracket conversion/layout.
Eleven new fixtures cover scale/notation, large coefficients, exponent/scale limits,
invalid grammar, BMP digit mapping, typed/clinical separation, initial/repeated
errors, clipping/source bytes, JSON isolation and pre-cancellation. Unexecuted.
Original-library source selection now captures a picker generation, owner, record
dataset and isolated original directory. A detached source reader owns the selected
URL's security-scoped access and handle, accumulates bounded 64 KiB reads to EOF,
checks cancellation between reads and keeps exact bytes/name. The existing separate
16/64 MiB source budgets apply. Progress/cancel controls retain no plaintext in
view state. Navigation/scene/owner/dataset/directory/plaintext-clear/protected-data events cancel
the owned request; captured picker context and fresh post-await ownership gate the
import transaction, requiring protected data availability. Late errors/results cannot commit
into another context, and document-picker user cancellation is not shown as failure.
The source worker now classifies and hashes the bytes. A fresh main-actor plan
captures immutable metadata, key and a private encrypted preparation capability;
a second detached worker verifies any duplicate payload or validates, seals and
reopens a new encrypted artifact using the existing wire format and shared verifier.
No store/secret-store object or restore lease crosses an await. Locked UUID-only
preparation directories keep live workers separate from orphan cleanup. The final
main-actor transaction rechecks owner/dataset/directory, index/aggregate limits,
destination identity and artifact stamp, then authenticates the header with the
current key. A valid duplicate keeps its ID and creates no receipt; an unavailable
duplicate is repaired under its exact indexed identity. New bytes move into the
existing receipt protocol under the lease and use a same-directory-filesystem
atomic rename rather than another whole-payload read/copy on that path. A failed
post-registration promotion reports pending files, not successful readiness, with
explicit retry. The old recovery protocol can reconcile the staged encrypted file.
This is NOT a complete background/streaming import: legacy restore reconciliation,
metadata/index I/O, key access and subsequent library reload remain synchronous.
Source bytes remain resident, AES and provider reads are not forcibly preemptible,
and file stamps are freshness checks, not authentication against a hostile filesystem.
Picker presentation/disappearance, file protection, atomic rename failures and
storage crash recovery still require native validation.
Six new fixtures cover exact multi-chunk bytes, separate kind budgets, oversized
source preservation, empty/non-file rejection, context/picker identity and pre-
cancellation. Security-scoped provider/UI/storage runtime acceptance is unverified.
Eight further fixtures describe prepared import interoperability, duplicate receipts,
identity-preserving repair, destination/preparation changes, owner/directory changes,
worker cancellation and active/orphan artifact cleanup. None have been executed.
Recovery promotion now reuses the same protected atomic-rename helper as prepared
imports. The existing locked reconciliation still authenticates the complete staged
payload and checks its size before any promotion. It no longer seeks back, allocates
another whole encrypted buffer or rewrites that buffer to the final path. Protection
is explicitly set to complete before rename; a failed protection/rename operation
throws, leaving the committed receipt and encrypted staging available for retry.
Uncommitted receipts still get discarded, never promoted. Reconciliation and its
authentication/decryption remain synchronous; this only removes the redundant
second read/write. Four new unexecuted fixtures describe ciphertext/inode retention,
authentication failure, promotion failure/retry and uncommitted receipt cleanup.
Together with eight grid fixtures, 147 Swift fixtures are authored, not executed.
No Swift compilation, XCTest execution, device, simulator, UI,
storage fault, parser execution, picker, CI, IPA or live acceptance evidence is
claimed. Source checks cannot establish Swift typing or visual/runtime correctness.
