package com.galaxyssi.chat

import android.content.Context
import org.json.JSONObject

internal object DesktopPairingClaimStore {
    private fun storage(context: Context) =
        AgentEncryptedPreferences(context.applicationContext, "desktop_pairing_claim_v1")

    fun create(
        context: Context,
        link: GalaxySSILinkProtocol.ServerLink,
        pairingQr: JSONObject
    ): PendingPairingClaim {
        val profile = AppStore.profile(context)
        val device = GalaxySSIDeviceIdentity.current(
            context,
            profile,
            GalaxySSICrypto.localIdentitySha256()
        )
        DesktopRemoteControl.markPairingOffer(context, pairingQr)
        val controlAuthorizationToken = pairingQr
            .optJSONObject("desktop_control_authorization")
            ?.optString("token").orEmpty()
        val payload = JSONObject()
            .put("protocol", GalaxySSILinkProtocol.NAME)
            .put("version", GalaxySSILinkProtocol.VERSION)
            .put("type", "galaxyssi_pairing_claim")
            .put("pairing_token", pairingQr.optString("pairing_token"))
            .put("from", GalaxySSICrypto.localGalaxySSIId())
            .put("signal_name", GalaxySSICrypto.localGalaxySSIId())
            .put("signal_device_id", 1)
            .put("client_route_id", link.routes.clientRouteId)
            .put("client_name", device.displayName)
            .put("platform", "android")
            .put("client_device_id", device.deviceId)
            .put("device_name", device.deviceName)
            .put("device_manufacturer", device.manufacturer)
            .put("device_model", device.model)
            .put("platform_version", device.platformVersion)
            .put("profile_name", device.profileName)
            .put("galaxyssi_id", profile.optString("galaxyssi_id"))
            .put("identity_fingerprint", GalaxySSICrypto.localIdentitySha256())
            .put("identity_public_key", GalaxySSICrypto.localIdentityPublicKey())
            .put("signal_bundle", GalaxySSICrypto.localSignalBundleJson())
            .put("desktop_control_authorization_token", controlAuthorizationToken)
            .put(
                "requested_access_profile",
                pairingQr.optJSONObject("pairing_access")?.optString("profile").orEmpty()
            )
            .put("time", System.currentTimeMillis())
        return PendingPairingClaim(
            desktopId = link.desktopId,
            clientRouteId = link.routes.clientRouteId,
            localFingerprint = link.routes.localFingerprint,
            remoteFingerprint = link.routes.remoteFingerprint,
            topic = pairingQr.getString("pairing_topic"),
            wirePayload = GalaxySSILinkProtocol.encryptPairingClaim(payload, pairingQr),
            queuedAtMillis = System.currentTimeMillis()
        )
    }

    @Synchronized
    fun save(context: Context, claim: PendingPairingClaim) {
        storage(context).writeString("pending", JSONObject()
            .put("desktop_id", claim.desktopId).put("topic", claim.topic).put("wire", claim.wirePayload)
            .put("created_at", claim.queuedAtMillis).put("local_identity", claim.localFingerprint)
            .put("client_route_id", claim.clientRouteId).put("remote_identity", claim.remoteFingerprint).toString())
    }

    @Synchronized
    fun restore(context: Context): PendingPairingClaim? {
        val value = JSONObject(storage(context).readString("pending", "{}"))
        if (value.optString("desktop_id").isBlank()) return null
        val claim = PendingPairingClaim(
            value.optString("desktop_id"), value.optString("client_route_id"),
            value.optString("local_identity"), value.optString("remote_identity"),
            value.optString("topic"), value.optString("wire"), value.optLong("created_at")
        )
        if (!claim.matches(GalaxySSILinkProtocol.serverLink(context, claim.desktopId), GalaxySSICrypto.localIdentitySha256()) ||
            !GalaxySSILinkProtocol.validTopic(claim.topic) || claim.wirePayload.isBlank()) {
            storage(context).removeDurably("pending")
            return null
        }
        return claim
    }

    @Synchronized
    fun clear(context: Context, desktopId: String, clientRouteId: String? = null) {
        val value = JSONObject(storage(context).readString("pending", "{}"))
        if (clientRouteId != null && value.optString("client_route_id") != clientRouteId) return
        if (value.optString("desktop_id") == desktopId) storage(context).removeDurably("pending")
    }
}
