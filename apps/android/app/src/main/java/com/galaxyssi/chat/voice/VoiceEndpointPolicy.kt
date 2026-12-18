package com.galaxyssi.chat.voice

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Parse with the transport's URL parser. Only local services may omit TLS. */
internal object VoiceEndpointPolicy {
    fun allows(endpoint: String, websocket: Boolean = false): Boolean {
        val scheme = endpoint.substringBefore("://")
        val http = if (websocket) {
            when (scheme) {
                "ws" -> "http" + endpoint.substring(2)
                "wss" -> "https" + endpoint.substring(3)
                else -> return false
            }
        } else {
            if (scheme != "https" && scheme != "http") return false
            endpoint
        }
        if ('\\' in http || http.any { it.isWhitespace() || it.isISOControl() }) return false
        val url = http.toHttpUrlOrNull() ?: return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return false
        return url.isHttps || url.host == "localhost" || url.host == "127.0.0.1" || url.host == "::1"
    }
}
