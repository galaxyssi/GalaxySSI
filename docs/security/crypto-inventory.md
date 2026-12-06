# Cryptography inventory and migration boundaries

Source inventory, 2026-12-06. A dependency bump, an identity-key rotation and
a wire protocol migration are three separate changes. Do not infer negotiated
TLS groups or the contents of an installed build from this table.

| Surface | Implementation and use | Upgrade boundary |
| --- | --- | --- |
| Watch and glasses phone setup | AndroidKeyStore EC key signs a local TLS certificate; the comparison code binds the certificate and both nonces | Generate P-384 for new aliases. Keep existing keys, fingerprints and the confirmation step. This changes the certificate, not the TLS key exchange group. |
| iOS identity, backup and trajectory signatures | CryptoKit P-256, including a profile identifier derived from the public key and persisted private keys | Retain verification and restore support. A successor needs a versioned key type, authenticated transition, old-backup fixtures and tests with old peers. Never reinterpret a P-256 secret as a new key type. |
| Android runtime payload verification | X.509 trust anchors, SHA-256 fingerprints, SHA256withRSA, SHA256withECDSA or Ed25519 selected from the certificate | Change signing keys and verifiers together; do not remove trust anchors on the strength of a library bump. |
| Android / Watch / Desktop messages | Signal session records, identity and signed prekeys, Kyber prekeys; Java/JNI 0.86.5. iOS Podfile separately declares 0.94.2 | Upstream 0.109.1 uses a different Maven repository and requires local as well as remote session addresses. iOS upstream uses SwiftPM, not the existing podspec. See migration gates below. |
| Android health originals, private exports, backup streams, encrypted scratch | Tink Android 1.24.0; streaming AES-GCM with HKDF-SHA256; format parameters are part of the stored ciphertext contract | Keep key size, AAD, segment sizes and offsets unchanged. Test old-to-new and new-to-old streams with authentication failures. |
| Desktop attachment transfer and local state | PyCA cryptography 51.0.1; AES-GCM, AES-SIV for protected identifiers, HKDF-SHA256 | Preserve purpose-bound AAD, master keys and identifiers. The Python wheel's OpenSSL is not the OpenSSL used by the Python standard library's ssl module. |
| Native memory index, Android and iOS | AES-256-GCM, aes-gcm 0.10.3 / aes 0.8.4, zeroize 1.9.2 | aes-gcm 0.11.1 / aes 0.9.4 remain migration targets. Adapt the random nonce generation API and verify both native lockfiles, old indexes, authenticated reads and device ABIs before adopting them. |
| Desktop Chromium and Node | Electron 45.6.1; bundled crypto implementation follows the runtime | Package the locked runtime, not a previous installation. Audit the npm lock including build-time utilities. |
| Platform and compatibility primitives | Android Keystore/JCA, platform TLS, Apple Security/CryptoKit, JVM JSSE and Python ssl; HMAC-SHA256, PBKDF2, SHA-256; MD5-derived UUIDs in iOS compatibility paths | Patch the OS, JRE and Python distribution separately. Deterministic identifiers are not authenticity proofs. Changing their hash breaks record identity and is not a signing-key upgrade. |

## Signal release gates

1. Map both ends of every session using their actual authenticated IDs, including legacy pc/android aliases, contacts and multiple Desktops. Do not manufacture a local ID from an untrusted envelope.
2. On synthetic persisted stores, test old/new and new/old initial prekeys, established ratchets, deferred messages, replay handling and restart recovery. Old data must not be cleared to make a test pass.
3. On macOS, link the new Swift and native FFI artifacts and test backup restoration and cross-platform exchange. On Android and Watch, verify packaged native ABIs; on Desktop, verify the installed sidecar rather than just its Java classpath.
4. Check platform-provided and bundled TLS stacks on the target builds. P-384 is classical cryptography; neither a certificate change nor a Kyber prekey proves the whole app is post-quantum.

## Upstream references

- [Signal distribution and platform requirements](https://github.com/signalapp/libsignal/tree/v0.109.1)
- [Tink Java release](https://github.com/tink-crypto/tink-java/releases/tag/v1.24.0)
- [PyCA release history](https://cryptography.io/en/latest/changelog/)
- [Electron release](https://releases.electronjs.org/release/v45.6.1)
- [Android KeyMint features](https://source.android.com/docs/security/features/keystore/features)
