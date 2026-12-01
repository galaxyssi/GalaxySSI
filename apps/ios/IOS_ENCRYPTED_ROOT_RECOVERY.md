# Encrypted Root Recovery

Independent iOS-only data-preservation correction from main
c6bad3465c673dfb2dcecb23b095185c129c7447. This is not a new Android feature
or a claim that an Android PR introduced this Swift-specific failure path.

## Source-level defect

Root read/authentication/typed-decode failure previously looked identical to a
new installation. Initialization could replace the separate chat table with an
empty array and save defaults. write() could generate a new key despite existing
ciphertext, or replace corrupted ciphertext with newly encrypted defaults. A
stale plaintext legacy state could also bypass an unreadable encrypted root.

## Correction

- Check object presence, not just Data conversion. Existing encrypted state takes
  precedence over legacy state even when unreadable. Only absent encrypted state
  permits legacy migration. Decrypted input buffers are wiped after decoding.
- Preserve a failed Store instance as unavailable: no replacement identity,
  contacts or root save, preference/route migration or knowledge-controller start.
  Do not clear a separate chat database even when no root object exists. Failed
  initial root persistence also withholds startup. Existing explicit full reset
  remains the only path that clears this flag; no reset control is added here.
- Before later saves, reject an existing root that cannot decrypt/decode. At the
  primitive writer, require the old key and authenticate existing ciphertext;
  never generate a replacement key for it. Reject non-Data root storage and check
  original bytes/presence again before replacing. Keep the current cipher/AAD,
  key account, encoded schema, contact-rename capability and explicit destroy.
- Withhold runtime before Store construction while protected data is unavailable,
  and before coordinator/scheduler construction when restoration failed. Show a
  localized recoverable error instead of endless loading/default conversations.
  Retry constructs a fresh Store, coalesces repeated starts and also responds to
  active foreground/protected-data availability. No networking or recovery task
  is started by the failed runtime. Healthy startup recovery order is unchanged.
- Error UI uses existing branding, a scrollable layout and the existing automatic
  language/time-zone resolver. It never displays private errors, content or keys.
  It does not suggest that retry can repair corrupt data or recover a lost key.

## Verification Limits

Ten Swift fixture methods are authored source only: unreadable/malformed keys
without rotation; unchanged history/ciphertext; fresh-instance recovery; stale
legacy isolation; corrupt ciphertext; authenticated but undecodable roots;
non-Data root storage; legitimate legacy migration; invalid legacy preservation;
missing root with retained separate history; and fresh write failure withholding
runtime. They are NOT compiled/executed.

The focused Node guard checks exact reviewed recovery fragments, restores entire
production files to main after only those changes and separately submitted
pairing/startup hooks, retains every older rename fixture/resource, and rejects
sixteen negative source mutations. Existing guard assertions are retained through
explicit inverses; unrelated snapshots are not repinned.

This is not a cross-process UserDefaults CAS, filesystem/power-loss guarantee,
automatic repair, backup restoration, general Keychain error taxonomy or complete
storage migration policy. Separate database handles may still be initialized by
direct Store construction; root failure no longer authorizes their deletion.
Other existing background entry points and independent stores are not all proven
by this correction. Extra typed root validation adds read/decode work before save;
no device latency, UI, protected-data timing or retry-race acceptance is claimed.

No Swift/native build/typecheck, XCTest execution, simulator/device, UI screenshot,
live fault injection, CI inspection/dispatch, IPA, self-approval or merge. Android
and Desktop, versions, normal home UI and unrelated runtime policy are unchanged.
The overall iOS parity backlog remains open.
