package com.galaxyssi.chat

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.PreKeyBundle
import java.security.MessageDigest

object GalaxySSICrypto {
    private const val TAG = "GalaxySSICrypto"
    private const val LOCAL_NAME = "android"
    private const val REMOTE_NAME = "pc"
    private const val REMOTE_DEVICE_ID = 1
    private const val DEFAULT_DEVICE_ID = 1
    private const val PREFS = "galaxyssi_signal_trust"
    private const val KEY_VERIFIED_PC_SHA256 = "verified_pc_identity_sha256"

    private fun localAddress(peer: SignalProtocolAddress) = SignalProtocolAddress(
        if (peer.name == REMOTE_NAME) LOCAL_NAME else localGalaxySSIId(), DEFAULT_DEVICE_ID
    )

    private val remoteAddress = SignalProtocolAddress(REMOTE_NAME, REMOTE_DEVICE_ID)
    private lateinit var appContext: Context
    private lateinit var store: AndroidPersistentSignalStore

    @Volatile private var hasPcBundle = false
    @Volatile private var pendingPcBundle: JSONObject? = null

    fun initialize(context: Context) {
        if (::store.isInitialized) return
        appContext = context.applicationContext
        store = AndroidPersistentSignalStore(appContext)
        Log.i(TAG, "Persistent Signal store initialized")
    }

    fun isReady(): Boolean = hasPcBundle

    fun verifiedPcFingerprint(): String =
        trustStore().readString(KEY_VERIFIED_PC_SHA256, "")

    fun verifiedDesktopFingerprint(desktopId: String): String =
        trustStore().readString("verified_desktop_identity_sha256_$desktopId", "")

    @Synchronized
    fun hasDesktopSession(context: Context, desktopId: String): Boolean {
        if (desktopId.isBlank()) return false
        initialize(context.applicationContext)
        return store.containsSession(SignalProtocolAddress(desktopId, REMOTE_DEVICE_ID))
    }

    @Synchronized
    fun hasPeerSession(context: Context, contactId: String): Boolean {
        if (contactId.isBlank()) return false
        initialize(context.applicationContext)
        return store.containsSession(SignalProtocolAddress(contactId, DEFAULT_DEVICE_ID))
    }

    fun debugSetVerifiedPcFingerprint(context: Context, fingerprint: String) {
        initialize(context.applicationContext)
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            Log.w(TAG, "Debug PC identity seed ignored in non-debuggable build")
            return
        }
        trustStore().writeString(KEY_VERIFIED_PC_SHA256, fingerprint)
        Log.i(TAG, "Debug PC identity seeded. sha256=${fingerprint.take(16)}")
    }

    @Synchronized
    fun clearPcTrust(context: Context) {
        PhoneRelationshipRouteCache.shared.clearSensitive()
        AgentInvocationMetadataCache.shared.invalidate()
        initialize(context.applicationContext)
        trustStore().remove(KEY_VERIFIED_PC_SHA256)
        store.deleteSession(remoteAddress)
        store.deleteAllSessions(REMOTE_NAME)
        store.deleteIdentity(remoteAddress)
        hasPcBundle = false
        pendingPcBundle = null
        Log.i(TAG, "PC Signal trust and sessions cleared")
    }

    @Synchronized
    fun clearDesktopTrust(context: Context, desktopId: String) {
        PhoneRelationshipRouteCache.shared.clearSensitive()
        AgentInvocationMetadataCache.shared.invalidate()
        if (desktopId.isBlank()) return
        initialize(context.applicationContext)
        val address = SignalProtocolAddress(desktopId, REMOTE_DEVICE_ID)
        store.deleteSession(address)
        store.deleteAllSessions(desktopId)
        store.deleteIdentity(address)
        trustStore().remove("verified_desktop_identity_sha256_$desktopId")
        Log.i(TAG, "Desktop Signal trust removed desktop=$desktopId")
    }

    @Synchronized
    fun clearPeerTrust(context: Context, contactId: String) {
        PhoneRelationshipRouteCache.shared.clearSensitive()
        AgentInvocationMetadataCache.shared.invalidate()
        if (contactId.isBlank() || contactId == "hermes") return
        initialize(context.applicationContext)
        val address = SignalProtocolAddress(contactId, DEFAULT_DEVICE_ID)
        store.deleteSession(address)
        store.deleteAllSessions(contactId)
        store.deleteIdentity(address)
        store.deleteSenderKeys(contactId)
        Log.i(TAG, "Peer Signal trust and sessions cleared contact=$contactId")
    }

    @Synchronized
    fun resetLocalIdentity(context: Context) {
        PhoneRelationshipRouteCache.shared.clearSensitive()
        AgentInvocationMetadataCache.shared.invalidate()
        appContext = context.applicationContext
        trustStore().clear()
        AndroidPersistentSignalStore.clear(appContext)
        store = AndroidPersistentSignalStore(appContext)
        hasPcBundle = false
        pendingPcBundle = null
        Log.i(TAG, "Local Signal identity reset")
    }

    fun localIdentityPublicKey(): String {
        ensureInitialized()
        return b64e(store.identityKeyPair.publicKey.serialize())
    }

    fun localIdentitySha256(): String {
        ensureInitialized()
        return sha256Hex(store.identityKeyPair.publicKey.serialize())
    }

    fun localGalaxySSIId(): String = "galaxyssi:${localIdentitySha256().take(16)}"

    fun localHermesId(): String = localGalaxySSIId()

    @Synchronized
    fun signLocalIdentity(payload: ByteArray): String {
        ensureInitialized()
        return b64e(store.identityKeyPair.privateKey.calculateSignature(payload))
    }

    @Synchronized
    fun verifyIdentitySignature(
        identityName: String,
        expectedFingerprint: String,
        payload: ByteArray,
        signature: String,
        deviceId: Int = DEFAULT_DEVICE_ID
    ): Boolean {
        ensureInitialized()
        if (identityName.isBlank() || signature.isBlank()) return false
        val identityKey = if (identityName == localGalaxySSIId()) {
            store.identityKeyPair.publicKey
        } else {
            store.getIdentity(SignalProtocolAddress(identityName, deviceId))
                ?: return false
        }
        val fingerprint = sha256Hex(identityKey.serialize())
        if (!fingerprint.equals(expectedFingerprint, ignoreCase = true)) return false
        return runCatching {
            identityKey.publicKey.verifySignature(payload, b64d(signature))
        }.getOrDefault(false)
    }

    fun verifyPublicIdentitySignature(
        identityPublicKey: String,
        expectedFingerprint: String,
        payload: ByteArray,
        signature: String
    ): Boolean {
        if (identityPublicKey.isBlank() || signature.isBlank()) return false
        return runCatching {
            val identityKey = IdentityKey(b64d(identityPublicKey))
            val fingerprint = sha256Hex(identityKey.serialize())
            fingerprint.equals(expectedFingerprint, ignoreCase = true) &&
                identityKey.publicKey.verifySignature(payload, b64d(signature))
        }.getOrDefault(false)
    }

    @Synchronized
    fun derivePhoneRelationshipRoutes(
        remoteIdentityPublicKey: String,
        expectedRemoteFingerprint: String
    ): GalaxySSILinkProtocol.Routes? {
        ensureInitialized()
        if (remoteIdentityPublicKey.isBlank() || expectedRemoteFingerprint.isBlank()) return null
        val localFingerprint = localIdentitySha256()
        return PhoneRelationshipRouteCache.shared.getOrDerive(localFingerprint, remoteIdentityPublicKey,
            expectedRemoteFingerprint) { runCatching {
            val remoteIdentity = IdentityKey(b64d(remoteIdentityPublicKey))
            val actualRemoteFingerprint = sha256Hex(remoteIdentity.serialize())
            require(actualRemoteFingerprint.equals(expectedRemoteFingerprint, ignoreCase = true)) {
                "Remote Signal identity fingerprint mismatch"
            }
            require(!localFingerprint.equals(actualRemoteFingerprint, ignoreCase = true)) {
                "Phone relationship cannot target the local identity"
            }
            val sharedSecret = store.identityKeyPair.privateKey
                .calculateAgreement(remoteIdentity.publicKey)
            val linkSecret = try {
                PhoneRelationshipIdentityBinding.deriveLinkSecret(sharedSecret, localFingerprint, actualRemoteFingerprint)
            } finally { sharedSecret.fill(0) }
            GalaxySSILinkProtocol.Routes(
                clientRouteId = PhoneRelationshipIdentityBinding.deriveRouteId(
                    linkSecret,
                    localFingerprint,
                    actualRemoteFingerprint
                ),
                linkSecret = linkSecret,
                localFingerprint = localFingerprint,
                remoteFingerprint = actualRemoteFingerprint
            )
        }.onFailure {
            Log.w(TAG, "Could not derive identity-bound phone relationship", it)
        }.getOrNull() }
    }

    fun localSignalBundleJson(): JSONObject {
        ensureInitialized()
        return store.currentBundleJson(localGalaxySSIId(), DEFAULT_DEVICE_ID)
            .put("identityKeySha256", localIdentitySha256())
    }

    fun signalBundleFingerprint(bundleJson: JSONObject): String = runCatching {
        sha256Hex(b64d(bundleJson.getString("identityKey")))
    }.getOrDefault("")

    fun exportSignalStoreJson(context: Context): JSONObject {
        initialize(context.applicationContext)
        return store.exportJson()
            .put("exported_at", System.currentTimeMillis())
            .put("local_galaxyssi_id", localGalaxySSIId())
            .put("local_identity_sha256", localIdentitySha256())
    }

    fun importSignalStoreJson(context: Context, json: JSONObject) {
        PhoneRelationshipRouteCache.shared.clearSensitive()
        AndroidPersistentSignalStore.importJson(context.applicationContext, json)
        appContext = context.applicationContext
        store = AndroidPersistentSignalStore(appContext)
        hasPcBundle = false
    }

    fun verifyPcIdentityFromQr(contents: String): Boolean {
        ensureInitialized()
        val json = runCatching { JSONObject(contents) }.getOrNull() ?: return false
        if (!GalaxySSILinkProtocol.validatePairingQr(json)) return false
        val identityKey = json.optString("identity_key")
        val declaredHash = json.optString("identity_key_sha256")
        if (identityKey.isBlank() || declaredHash.isBlank()) return false
        val computed = runCatching { sha256Hex(b64d(identityKey)) }.getOrNull() ?: return false
        if (!computed.equals(declaredHash, ignoreCase = true)) return false
        trustStore().writeString(KEY_VERIFIED_PC_SHA256, computed)
        trustStore().writeString(
            "verified_desktop_identity_sha256_${desktopIdFromQr(json)}",
            computed
        )
        json.optJSONObject("signal_bundle")?.let { bundle ->
            processPcBundleForDesktop(
                desktopIdFromQr(json),
                bundle,
                computed,
                replaceExisting = true
            )
        }
        Log.i(TAG, "PC identity verified by QR. sha256=${computed.take(16)}")
        return true
    }

    fun desktopIdFromQr(json: JSONObject): String {
        val declared = json.optString("desktop_id")
        if (declared.isNotBlank()) return declared
        val fingerprint = json.optString("identity_key_sha256")
            .ifBlank { json.optString("identity_fingerprint") }
        return "desktop_${fingerprint.take(16)}"
    }

    @Synchronized
    fun processPeerBundle(
        bundleJson: JSONObject,
        expectedHermesId: String,
        expectedFingerprint: String,
        replaceExisting: Boolean = false
    ): Boolean {
        ensureInitialized()
        return try {
            val remoteName = bundleJson.optString("name", expectedHermesId)
            val deviceId = bundleJson.optInt("deviceId", DEFAULT_DEVICE_ID)
            val bundleHash = pcBundleHash(bundleJson)
            if (remoteName != expectedHermesId) {
                Log.e(TAG, "Peer Signal name mismatch. expected=$expectedHermesId got=$remoteName")
                return false
            }
            if (expectedFingerprint.isNotBlank() && !bundleHash.equals(expectedFingerprint, ignoreCase = true)) {
                Log.e(TAG, "Peer Signal identity mismatch. expected=${expectedFingerprint.take(16)} got=${bundleHash.take(16)}")
                return false
            }
            val bundle = PreKeyBundle(
                bundleJson.getInt("registrationId"),
                deviceId,
                bundleJson.getInt("preKeyId"),
                ECPublicKey(b64d(bundleJson.getString("preKey"))),
                bundleJson.getInt("signedPreKeyId"),
                ECPublicKey(b64d(bundleJson.getString("signedPreKey"))),
                b64d(bundleJson.getString("signedPreKeySignature")),
                IdentityKey(b64d(bundleJson.getString("identityKey"))),
                bundleJson.getInt("kyberPreKeyId"),
                KEMPublicKey(b64d(bundleJson.getString("kyberPreKey"))),
                b64d(bundleJson.getString("kyberPreKeySignature"))
            )
            val address = SignalProtocolAddress(remoteName, deviceId)
            if (!replaceExisting && store.containsSession(address)) return true
            if (replaceExisting) store.deleteSession(address)
            SessionBuilder(store, address, localAddress(address)).process(bundle)
            Log.i(
                TAG,
                "Peer Signal bundle processed. name=$remoteName sha256=${bundleHash.take(16)} " +
                    "replaced=$replaceExisting"
            )
            true
        } catch (exc: Exception) {
            Log.e(TAG, "Failed to process peer Signal bundle", exc)
            false
        }
    }

    @Synchronized
    fun processPcBundle(bundleJson: JSONObject): Boolean {
        ensureInitialized()
        try {
            val bundleHash = pcBundleHash(bundleJson)
            val verifiedHash = verifiedPcFingerprint()
            if (verifiedHash.isBlank()) {
                pendingPcBundle = JSONObject(bundleJson.toString())
                hasPcBundle = false
                Log.w(TAG, "PC Signal bundle received but identity is not verified yet")
                return false
            }
            if (!bundleHash.equals(verifiedHash, ignoreCase = true)) {
                pendingPcBundle = JSONObject(bundleJson.toString())
                hasPcBundle = false
                Log.e(TAG, "PC Signal identity mismatch. expected=${verifiedHash.take(16)} got=${bundleHash.take(16)}")
                return false
            }
            if (store.containsSession(remoteAddress)) {
                hasPcBundle = true
                pendingPcBundle = null
                Log.i(TAG, "Existing persistent Signal session loaded. sha256=${bundleHash.take(16)}")
                return true
            }
            val bundle = PreKeyBundle(
                bundleJson.getInt("registrationId"),
                bundleJson.optInt("deviceId", REMOTE_DEVICE_ID),
                bundleJson.getInt("preKeyId"),
                ECPublicKey(b64d(bundleJson.getString("preKey"))),
                bundleJson.getInt("signedPreKeyId"),
                ECPublicKey(b64d(bundleJson.getString("signedPreKey"))),
                b64d(bundleJson.getString("signedPreKeySignature")),
                IdentityKey(b64d(bundleJson.getString("identityKey"))),
                bundleJson.getInt("kyberPreKeyId"),
                KEMPublicKey(b64d(bundleJson.getString("kyberPreKey"))),
                b64d(bundleJson.getString("kyberPreKeySignature"))
            )
            SessionBuilder(store, remoteAddress, localAddress(remoteAddress)).process(bundle)
            hasPcBundle = true
            pendingPcBundle = null
            Log.i(TAG, "PC Signal bundle processed. sha256=${bundleHash.take(16)}")
            return true
        } catch (exc: Exception) {
            hasPcBundle = false
            Log.e(TAG, "Failed to process PC Signal bundle", exc)
            return false
        }
    }

    @Synchronized
    fun processPcBundleForDesktop(
        desktopId: String,
        bundleJson: JSONObject,
        expectedFingerprint: String,
        replaceExisting: Boolean = false
    ): Boolean {
        ensureInitialized()
        if (desktopId.isBlank()) return false
        return try {
            val bundleHash = pcBundleHash(bundleJson)
            if (expectedFingerprint.isNotBlank() && !bundleHash.equals(expectedFingerprint, ignoreCase = true)) {
                Log.e(TAG, "Desktop Signal identity mismatch. desktop=$desktopId expected=${expectedFingerprint.take(16)} got=${bundleHash.take(16)}")
                return false
            }
            val deviceId = bundleJson.optInt("deviceId", REMOTE_DEVICE_ID)
            val address = SignalProtocolAddress(desktopId, deviceId)
            if (replaceExisting && store.containsSession(address)) {
                store.deleteSession(address)
            }
            if (!store.containsSession(address)) {
                val bundle = PreKeyBundle(
                    bundleJson.getInt("registrationId"),
                    deviceId,
                    bundleJson.getInt("preKeyId"),
                    ECPublicKey(b64d(bundleJson.getString("preKey"))),
                    bundleJson.getInt("signedPreKeyId"),
                    ECPublicKey(b64d(bundleJson.getString("signedPreKey"))),
                    b64d(bundleJson.getString("signedPreKeySignature")),
                    IdentityKey(b64d(bundleJson.getString("identityKey"))),
                    bundleJson.getInt("kyberPreKeyId"),
                    KEMPublicKey(b64d(bundleJson.getString("kyberPreKey"))),
                    b64d(bundleJson.getString("kyberPreKeySignature"))
                )
                SessionBuilder(store, address, localAddress(address)).process(bundle)
            }
            trustStore().writeString(
                "verified_desktop_identity_sha256_$desktopId",
                bundleHash
            )
            Log.i(TAG, "Desktop Signal bundle processed. desktop=$desktopId sha256=${bundleHash.take(16)}")
            true
        } catch (exc: Exception) {
            Log.e(TAG, "Failed to process Desktop Signal bundle desktop=$desktopId", exc)
            false
        }
    }

    @Synchronized
    fun encryptPayload(payload: JSONObject): JSONObject? {
        if (!hasPcBundle) {
            Log.w(TAG, "Refusing plaintext publish: Signal session is not ready")
            return null
        }
        return try {
            val message = SessionCipher(store, localAddress(remoteAddress), remoteAddress).encrypt(payload.toString().toByteArray(Charsets.UTF_8))
            JSONObject()
                .put("version", 1)
                .put("scheme", "signal")
                .put("from", LOCAL_NAME)
                .put("to", REMOTE_NAME)
                .put("signal_type", if (message.type == CiphertextMessage.PREKEY_TYPE) "prekey" else "signal")
                .put("message_type", message.type)
                .put("body", b64e(message.serialize()))
                .put("time", System.currentTimeMillis())
                .also { Log.i(TAG, "Encrypted outgoing payload type=${message.type}") }
        } catch (exc: Exception) {
            Log.e(TAG, "Failed to encrypt outgoing payload", exc)
            null
        }
    }

    @Synchronized
    fun encryptPayloadForDesktop(desktopId: String, payload: JSONObject): JSONObject? {
        ensureInitialized()
        if (desktopId.isBlank()) return encryptPayload(payload)
        val address = SignalProtocolAddress(desktopId, REMOTE_DEVICE_ID)
        if (!store.containsSession(address)) {
            Log.w(TAG, "Refusing desktop publish: no Signal session for $desktopId")
            return null
        }
        return try {
            val message = SessionCipher(store, localAddress(address), address).encrypt(payload.toString().toByteArray(Charsets.UTF_8))
            JSONObject()
                .put("version", 1)
                .put("protocol", GalaxySSILinkProtocol.NAME)
                .put("scheme", "signal")
                .put("from", localGalaxySSIId())
                .put("to", desktopId)
                .put("signal_type", if (message.type == CiphertextMessage.PREKEY_TYPE) "prekey" else "signal")
                .put("message_type", message.type)
                .put("body", b64e(message.serialize()))
                .put("time", System.currentTimeMillis())
                .also { Log.i(TAG, "Encrypted desktop payload to=$desktopId type=${message.type}") }
        } catch (exc: Exception) {
            Log.e(TAG, "Failed to encrypt desktop payload to=$desktopId", exc)
            null
        }
    }

    @Synchronized
    fun encryptPayloadForContact(contactId: String, payload: JSONObject): JSONObject? {
        ensureInitialized()
        val address = SignalProtocolAddress(contactId, DEFAULT_DEVICE_ID)
        if (!store.containsSession(address)) {
            Log.w(TAG, "Refusing contact publish: no Signal session for $contactId")
            return null
        }
        return try {
            val message = SessionCipher(store, localAddress(address), address).encrypt(payload.toString().toByteArray(Charsets.UTF_8))
            JSONObject()
                .put("version", 1)
                .put("scheme", "signal")
                .put("from", localGalaxySSIId())
                .put("to", contactId)
                .put("device_id", DEFAULT_DEVICE_ID)
                .put("signal_type", if (message.type == CiphertextMessage.PREKEY_TYPE) "prekey" else "signal")
                .put("message_type", message.type)
                .put("body", b64e(message.serialize()))
                .put("time", System.currentTimeMillis())
                .also { Log.i(TAG, "Encrypted contact payload to=$contactId type=${message.type}") }
        } catch (exc: Exception) {
            Log.e(TAG, "Failed to encrypt contact payload", exc)
            null
        }
    }

    internal sealed interface EnvelopeDecryptionResult {
        data class Success(val payload: JSONObject) : EnvelopeDecryptionResult
        data class Failure(val error: Exception) : EnvelopeDecryptionResult
        data object Rejected : EnvelopeDecryptionResult
    }

    @Synchronized
    internal fun decryptEnvelopeDetailed(
        envelope: JSONObject,
        acceptPlaintext: ((JSONObject) -> Unit)? = null
    ): EnvelopeDecryptionResult {
        if (envelope.optString("scheme") != "signal") return EnvelopeDecryptionResult.Rejected
        return try { store.transaction {
            val body = b64d(envelope.getString("body"))
            val type = envelope.optString("signal_type", envelope.optString("type", "signal"))
            val from = envelope.optString("from", REMOTE_NAME)
            val address = if (from == REMOTE_NAME) {
                remoteAddress
            } else {
                SignalProtocolAddress(from, envelope.optInt("device_id", DEFAULT_DEVICE_ID))
            }
            val plaintext = if (type == "prekey" || envelope.optInt("message_type", -1) == CiphertextMessage.PREKEY_TYPE) {
                SessionCipher(store, localAddress(address), address).decrypt(PreKeySignalMessage(body))
            } else {
                SessionCipher(store, localAddress(address), address).decrypt(SignalMessage(body))
            }
            val decoded = JSONObject(String(plaintext, Charsets.UTF_8))
            try { acceptPlaintext?.invoke(decoded) }
            catch (error: Exception) { throw InboundCommitRejected(error) }
            EnvelopeDecryptionResult.Success(decoded).also {
                Log.i(TAG, "Decrypted incoming Signal envelope")
            }
        }
        } catch (exc: Exception) {
            if (exc is InboundCommitRejected) {
                val capacity = (exc.cause as? GalaxySSILinkInbox.CapacityExceeded)?.reason.orEmpty()
                Log.w(TAG, "Signal receive transaction rolled back: ${exc.cause?.javaClass?.simpleName} reason=$capacity")
                return EnvelopeDecryptionResult.Rejected
            }
            Log.e(TAG, "Failed to decrypt incoming Signal envelope", exc)
            EnvelopeDecryptionResult.Failure(exc)
        }
    }

    private class InboundCommitRejected(cause: Exception) : RuntimeException(cause)

    @Synchronized
    fun decryptEnvelope(envelope: JSONObject): JSONObject? =
        when (val result = decryptEnvelopeDetailed(envelope)) {
            is EnvelopeDecryptionResult.Success -> result.payload
            is EnvelopeDecryptionResult.Failure,
            EnvelopeDecryptionResult.Rejected -> null
        }

    private fun b64e(value: ByteArray): String =
        Base64.encodeToString(value, Base64.NO_WRAP)

    private fun b64d(value: String): ByteArray =
        Base64.decode(value, Base64.DEFAULT)

    private fun trustStore(): AgentEncryptedPreferences =
        AgentEncryptedPreferences(appContext, PREFS)

    private fun ensureInitialized() {
        check(::store.isInitialized) { "GalaxySSICrypto.initialize(context) must be called first" }
    }

    private fun pcBundleHash(bundleJson: JSONObject): String {
        val declared = bundleJson.optString("identityKeySha256")
        if (declared.isNotBlank()) return declared
        return sha256Hex(b64d(bundleJson.getString("identityKey")))
    }

    private fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value)
            .joinToString("") { "%02x".format(it) }
}
