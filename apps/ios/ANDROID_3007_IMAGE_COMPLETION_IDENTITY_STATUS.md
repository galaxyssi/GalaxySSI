# Image Completion Identity Follow-up

Independent iOS-only correction to the Android #3007 image-search port, based on
main c6bad3465c673dfb2dcecb23b095185c129c7447. No other pending PR implementation.

Image completion previously counted raw media URLs, while the final mixed-media
fusion deduplicates canonical media identities. Tracking parameters, fragments,
default ports and www aliases could prematurely satisfy the requested count,
cancel other sources and then collapse into fewer displayed results. Empty titles
also counted even though fusion rejects them.

Completion now uses the existing fusion canonical identity after validating both
page and image URLs, and rejects blank titles. Original fetch/display URLs are
not rewritten. Meaningful media query parameters remain distinct. Explicit-source
and deep searches, text completion, thresholds, fusion/ranking, network requests,
permissions, cancellation and cache behavior are unchanged.

Two Swift fixture methods are authored source only, not compiled or executed.
The focused Node guard checks the exact production delta, retains the entire old
policy and fixture file, and rejects eight negative source mutations. The older
network-assurance guard applies only the exact inverse before its original
assertions; none are removed or repinned.

Seven older search/network snapshot checks fail independently on current main.
A read-only comparison replaces only the three changed existing files in memory
with main versions and reproduces identical assertion-message SHA256 digests for
each check. These failures are not counted as passing or hidden by this change.

No Swift/native build/typecheck, XCTest execution, simulator/device, live search,
CI inspection/dispatch, IPA, self-approval or merge. Source checks cannot certify
native compilation, timing, networking, ranking quality or rendered UI behavior.
