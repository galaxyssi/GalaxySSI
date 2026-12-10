# Cryptography inventory and migration boundaries

Source inventory, 2026-12-06. A dependency bump, an identity-key rotation and
a wire protocol migration are three separate changes. Do not infer negotiated
TLS groups or the contents of an installed build from this table.

| Surface | Implementation and use | Upgrade boundary |
| --- | --- | --- |
| Watch and glasses phone setup | AndroidKeyStore EC key signs a local TLS certificate; the comparison code binds the certificate and both nonces | Generate P-384 for new aliases. Keep existing keys, fingerprints and the confirmation step. This changes the certificate, not the TLS key exchange group. |
| iOS identity, backup and skill signatures | CryptoKit P-384 for newly created identities and skill signers; existing P-256 keys retain their curve and identity | Separate keychain accounts, tagged backups and signature envelopes. Verify the public key, fingerprint and profile ID before restoring a backup key. |
| Android runtime payload verification | X.509 trust anchors, SHA-256 fingerprints, SHA256withRSA, SHA256withECDSA or Ed25519 selected from the certificate | Change signing keys and verifiers together; do not remove trust anchors on the strength of a library bump. |
| Android / Watch / Desktop / iOS messages | Signal sessions, identity and signed prekeys, Kyber prekeys; libsignal pinned to 0.109.1 across clients | Java/JNI from Signal's group-scoped repository; Desktop requires Java 21. iOS links the version-matched Swift package and checksum-pinned native XCFramework. Preserve existing store and wire formats. |
| Android health originals, private exports, backup streams, encrypted scratch | Tink Android 1.24.0; streaming AES-GCM with HKDF-SHA256; format parameters are part of the stored ciphertext contract | Keep key size, AAD, segment sizes and offsets unchanged. Test old-to-new and new-to-old streams with authentication failures. |
| Desktop attachment transfer and local state | PyCA cryptography 51.0.1; AES-GCM, AES-SIV for protected identifiers, HKDF-SHA256 | Preserve purpose-bound AAD, master keys and identifiers. The Python wheel's OpenSSL is not the OpenSSL used by the Python standard library's ssl module. |
| Native memory index, Android and iOS | AES-256-GCM; both lockfiles pin aes-gcm 0.11.1, aes 0.9.4, getrandom 0.4.3 and zeroize 1.9.2 | Preserve the 12-byte nonce, ciphertext, 16-byte tag and domain-specific AAD. Failure to obtain OS randomness aborts encryption. An independent ciphertext fixture covers the prior format and rejects a changed domain or tag. |
| Desktop Chromium and Node | Electron 45.6.1; bundled crypto implementation follows the runtime | Package the locked runtime, not a previous installation. Audit the npm lock including build-time utilities. |
| Platform and compatibility primitives | Android Keystore/JCA, platform TLS, Apple Security/CryptoKit, JVM JSSE and Python ssl; HMAC-SHA256, PBKDF2, SHA-256; MD5-derived UUIDs in iOS compatibility paths | Patch the OS, JRE and Python distribution separately. Deterministic identifiers are not authenticity proofs. Changing their hash breaks record identity and is not a signing-key upgrade. |

## Signal release gates

1. Map both ends of every session using their actual authenticated IDs, including legacy pc/android aliases, contacts and multiple Desktops. Do not manufacture a local ID from an untrusted envelope.
2. On synthetic persisted stores, test old/new and new/old initial prekeys, established ratchets, deferred messages, replay handling and restart recovery. Old data must not be cleared to make a test pass.
3. On macOS, link the new Swift and native FFI artifacts and test backup restoration and cross-platform exchange. On Android and Watch, verify packaged native ABIs; on Desktop, verify the installed sidecar rather than just its Java classpath.
4. Check platform-provided and bundled TLS stacks on the target builds. P-384 is classical cryptography; neither a certificate change nor a Kyber prekey proves the whole app is post-quantum.

Run `python tools/testing/signal_upgrade_probe.py OLD_DIST_LIB NEW_DIST_LIB` with Java 21 and
both versions' installed sidecar lib directories. The probe uses temporary, isolated stores;
it never opens the installed Desktop profile. A passed JVM probe is not an iOS or phone device test.
New-format iOS backups and signed skills require a reader that supports P-384. Preserve an
old-format backup before downgrading: a reader predating the curve tag validation must not
be used to restore a new-format identity.
A backup without its identity private key can only restore data for the same profile.

## Upstream references

- [Signal distribution and platform requirements](https://github.com/signalapp/libsignal/tree/v0.109.1)
- [Tink Java release](https://github.com/tink-crypto/tink-java/releases/tag/v1.24.0)
- [PyCA release history](https://cryptography.io/en/latest/changelog/)
- [Electron release](https://releases.electronjs.org/release/v45.6.1)
- [Android KeyMint features](https://source.android.com/docs/security/features/keystore/features)
