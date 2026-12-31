package com.galaxyssi.chat

/** Applied after cross-app access and Android's permission checks, never instead of them. */
internal object SkydiveApproval {
    private val nativeHandoffs = setOf(
        AgentAndroidSystemNativeTools.SMS_COMPOSE_HANDOFF,
        AgentAndroidSystemNativeTools.TELEPHONY_DIAL_HANDOFF,
        AgentAndroidSystemNativeTools.WIFI_PANEL_OPEN,
        AgentAndroidSystemNativeTools.WIFI_HOTSPOT_PANEL_OPEN,
        AgentAndroidSystemNativeTools.QUICK_SETTINGS_OPEN
    )

    fun requiresReview(tool: AgentNativeToolDescriptor): Boolean {
        if (tool.requiredConsents.isNotEmpty() || tool.risk.weight >= AgentNativeToolRisk.HIGH.weight)
            return true
        if (tool.id in nativeHandoffs && tool.requiredPermissions.isEmpty()) return false
        if (tool.effect != AgentNativeToolEffect.READ_ONLY || tool.risk != AgentNativeToolRisk.LOW)
            return true
        // Calendar, location and other personal data aren't covered by basic device access.
        return tool.requiredPermissions.any { it.id !in setOf(
            android.Manifest.permission.ACCESS_WIFI_STATE,
            android.Manifest.permission.ACCESS_NETWORK_STATE
        ) }
    }
}
