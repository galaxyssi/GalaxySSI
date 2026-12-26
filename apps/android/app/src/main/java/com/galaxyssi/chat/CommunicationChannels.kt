package com.galaxyssi.chat

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText

internal class CommunicationChannels(private val context: Context) {
    private val prefs = context.getSharedPreferences("communication_channels", Context.MODE_PRIVATE)
    var automatic: Boolean
        get() = prefs.getBoolean("auto", true)
        set(value) { prefs.edit().putBoolean("auto", value).apply() }

    fun manual(scope: String) = prefs.getString("manual:$scope", "").orEmpty()
    fun setManual(scope: String, address: String) {
        require(address.isEmpty() || TailscaleLink.valid(address))
        prefs.edit().putString("manual:$scope", address).apply()
    }
    fun learn(scope: String, address: String) {
        if (TailscaleLink.valid(address) && prefs.getString("learned:$scope", "") != address) {
            prefs.edit().putString("learned:$scope", address).apply()
            GalaxySSIMqttClient.retryDirect()
        }
    }
    fun address(scope: String) = manual(scope).ifEmpty { prefs.getString("learned:$scope", "").orEmpty() }
    fun endpoint(scope: String) = if (automatic) address(scope) else null

    fun localVpnAddress(): String? {
        if (!automatic) return null
        val networks = context.getSystemService(android.net.ConnectivityManager::class.java)
        val active = networks.activeNetwork ?: return null
        if (networks.getNetworkCapabilities(active)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) != true)
            return null
        return networks.getLinkProperties(active)?.linkAddresses?.mapNotNull { it.address.hostAddress }
            ?.firstOrNull { TailscaleLink.valid(it) }
    }
}

internal fun MainActivity.channelSummary(): String {
    val links = GalaxySSILinkProtocol.allServerLinks(this).filter { it.paired }
    val active = links.mapNotNull { GalaxySSIMqttClient.desktopChannel(it) }.distinct()
    return active.joinToString(" / ").ifEmpty { getString(R.string.status_disconnected) }
}

internal fun MainActivity.showCommunicationChannelsPage() {
    val settings = CommunicationChannels(this)
    showFeaturePage(getString(R.string.communication_channels))
    addSectionTitle(getString(R.string.my_agent_connection))
    val proxy = runCatching {
        getSystemService(android.net.ConnectivityManager::class.java).defaultProxy != null
    }.getOrNull()
    val proxyLabel = when (proxy) {
        true -> R.string.link_http_configured
        false -> R.string.link_http_absent
        null -> R.string.link_http_unknown
    }
    featureContent.addView(featureRow(getString(R.string.link_no_app_proxy), getString(proxyLabel),
        R.drawable.ic_protocol_link, "").apply {
        (this as android.widget.LinearLayout).getChildAt(childCount - 1).visibility = android.view.View.GONE
    })
    featureContent.addView(featureSwitchRow(getString(R.string.channel_auto),
        getString(R.string.channel_fallback), R.drawable.ic_protocol_link, settings.automatic).apply {
        setOnClickListener {
            settings.automatic = !settings.automatic
            GalaxySSIMqttClient.retryDirect()
            showCommunicationChannelsPage()
        }
    })
    addSectionTitle("Tailscale")
    val links = GalaxySSILinkProtocol.allServerLinks(this).filter { it.paired }
    links.forEach { link ->
        val scope = GalaxySSILinkDeliveryStore.peerScope(link.routes)
        val address = settings.address(scope)
        val stats = GalaxySSIMqttClient.tailDiagnostics(scope)
        val detail = buildString {
            append(address.ifEmpty { getString(R.string.channel_detect) })
            if (stats != null) {
                append("\n").append(linkRouteLabel(stats.adapter, stats.rate))
                stats.ackMs?.let { append(" · ACK ").append(it).append(" ms") }
            }
        }
        val row = featureValueRow(link.desktopName.ifEmpty { link.desktopId }, detail, R.drawable.ic_device_node,
            GalaxySSIMqttClient.desktopChannel(link) ?: getString(R.string.status_disconnected))
        row.setOnClickListener {
            val field = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_PHONE
                hint = address.ifEmpty { "100.x.x.x" }
                setText(settings.manual(scope))
            }
            val dialog = AlertDialog.Builder(this).setTitle(R.string.channel_address)
                .setView(field).setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.channel_detect) { _, _ ->
                    settings.setManual(scope, "")
                    GalaxySSIMqttClient.retryDirect()
                    showCommunicationChannelsPage()
                }.setPositiveButton(android.R.string.ok, null).show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = field.text.toString().trim()
                if (value.isNotEmpty() && !TailscaleLink.valid(value)) {
                    field.error = getString(R.string.channel_invalid)
                } else {
                    settings.setManual(scope, value)
                    GalaxySSIMqttClient.retryDirect()
                    dialog.dismiss()
                    showCommunicationChannelsPage()
                }
            }
        }
        featureContent.addView(row)
    }
    featureContent.addView(featureRow(getString(R.string.channel_check), channelSummary(),
        R.drawable.ic_protocol_link, "").apply {
        isFocusable = true
        setOnClickListener {
            GalaxySSIMqttClient.retryDirect()
            isEnabled = false
            postDelayed({ if (isAttachedToWindow && isShown) showCommunicationChannelsPage() }, 1200)
        }
    })
    addMqttDeliveryDiagnostics()
}
