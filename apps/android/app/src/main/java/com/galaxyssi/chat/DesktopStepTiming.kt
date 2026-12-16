package com.galaxyssi.chat

import org.json.JSONObject

/** Local offsets only. The ACK overlaps execution, so it must never be subtracted from the round trip. */
internal data class DesktopStepTiming(
    val firstPublishMs: Long?,
    val brokerMs: Long?,
    val serviceMs: Long?,
    val admissionMs: Long?,
    val ingressMs: Long?
) {
    fun encode() = JSONObject().put("publish_ms", firstPublishMs).put("broker_ms", brokerMs)
        .put("service_ms", serviceMs).put("admission_ms", admissionMs).put("ingress_ms", ingressMs)

    fun otherMs(roundTrip: Long): Long? {
        if (firstPublishMs == null || serviceMs == null) return null
        return (roundTrip - firstPublishMs - serviceMs - (ingressMs ?: 0)).takeIf { it >= 0 }
    }

    companion object {
        fun read(data: JSONObject?, roundTrip: Long): DesktopStepTiming? {
            if (data == null || roundTrip < 0) return null
            fun duration(key: String): Long? {
                val value = data.opt(key)
                if (value !is Int && value !is Long) return null
                return (value as Number).toLong().takeIf { it in 0..roundTrip }
            }
            val publish = duration("publish_ms")
            val ack = duration("broker_ms")?.takeIf { publish != null && it >= publish }
            val service = duration("service_ms")?.takeIf { it <= roundTrip - (publish ?: 0) }
            val admission = duration("admission_ms")?.takeIf { service != null && it <= service }
            val ingress = duration("ingress_ms")?.takeIf { service != null && it <= roundTrip - service - (publish ?: 0) }
            return if (publish == null && service == null) null else DesktopStepTiming(publish, ack, service, admission, ingress)
        }
    }
}

internal class DesktopStepClock(private val start: Long) {
    private var publish: Long? = null
    private var ack: Long? = null

    @Synchronized fun publishing(now: Long) {
        if (publish == null) publish = now - start
    }

    @Synchronized fun acknowledged(now: Long) {
        if (ack == null) ack = now - start
    }

    @Synchronized fun finish(roundTrip: Long, remote: JSONObject?): DesktopStepTiming? {
        // Phone milestones are never populated by the peer.
        val data = JSONObject().put("publish_ms", publish).put("broker_ms", ack)
            .put("service_ms", remote?.opt("service_ms")).put("admission_ms", remote?.opt("admission_ms"))
            .put("ingress_ms", remote?.opt("ingress_ms"))
        return DesktopStepTiming.read(data, roundTrip)
    }
}
