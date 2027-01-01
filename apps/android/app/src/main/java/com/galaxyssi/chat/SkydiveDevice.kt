package com.galaxyssi.chat

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Explicit read operations only. The model cannot select arbitrary registry entries or supply grants. */
internal class SkydiveDevice(private val context: Context, private val prompt: SkydivePrompt) {
    private val tools by lazy {
        AgentHardwareNativeTools.createRegistry(AgentHardwareNativeTools.androidFacade(context))
            .registerAll(AgentAndroidSystemNativeTools.definitions(context))
    }

    private val queries = mapOf(
        "battery" to AgentHardwareNativeTools.BATTERY_STATUS,
        "memory" to AgentHardwareNativeTools.MEMORY_STATUS,
        "power" to AgentHardwareNativeTools.POWER_STATUS,
        "storage" to AgentHardwareNativeTools.STORAGE_STATUS,
        "network" to AgentHardwareNativeTools.NETWORK_STATUS,
        "bluetooth" to AgentHardwareNativeTools.BLUETOOTH_STATUS,
        "nfc" to AgentHardwareNativeTools.NFC_STATUS,
        "sensors" to AgentHardwareNativeTools.SENSORS_LIST,
        "sample" to AgentHardwareNativeTools.SENSOR_SAMPLE,
        "telephony" to AgentAndroidSystemNativeTools.TELEPHONY_STATUS,
        "call_state" to AgentAndroidSystemNativeTools.TELEPHONY_CALL_STATE,
        "contacts" to AgentAndroidSystemNativeTools.CONTACTS_SEARCH,
        "sms" to AgentAndroidSystemNativeTools.SMS_LIST
    )

    suspend fun query(key: String, value: String, active: () -> Boolean): JSONObject {
        if (!active()) return failure("inactive")
        if (key == "system") return JSONObject().put("model", Build.MODEL)
            .put("manufacturer", Build.MANUFACTURER).put("android", Build.VERSION.RELEASE)
            .put("cpu_count", Runtime.getRuntime().availableProcessors()).put("abi", Build.SUPPORTED_ABIS.firstOrNull())
            .put("soc", if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null)
            .put("thermal_status", if (Build.VERSION.SDK_INT >= 29)
                context.getSystemService(PowerManager::class.java)?.currentThermalStatus else null)
            .put("uptime_ms", SystemClock.elapsedRealtime()).put("ok", true)
        val id = queries[key] ?: return failure("unknown_device_query")
        val input: Map<String, Any> = when (key) {
            "contacts" -> {
                if (value.isBlank() || value.length > 160) return failure("contact_name_required")
                mapOf("query" to value, "limit" to 10)
            }
            "sms" -> {
                if (value.length > 128) return failure("invalid_address")
                if (value.isEmpty()) mapOf("limit" to 5) else mapOf("address" to value, "limit" to 5)
            }
            "sample" -> mapOf("type" to value, "timeout_ms" to 2500)
            else -> emptyMap()
        }
        val details = when (key) {
            "contacts" -> R.string.skydive_contacts
            "sms" -> R.string.skydive_sms
            "sample" -> R.string.skydive_sample
            else -> null
        }
        val descriptor = withContext(Dispatchers.IO) { tools.lookup(id)?.descriptor } ?: return failure("unavailable")
        val permissions = descriptor.requiredPermissions.filter {
            context.checkSelfPermission(it.id) == PackageManager.PERMISSION_GRANTED
        }.map { it.id }.toSet()
        descriptor.requiredPermissions.firstOrNull { it.required && it.id !in permissions }?.let {
            return failure("android_permission_required").put("permission", it.id)
        }
        if (details != null && !prompt.confirm(context, context.getString(R.string.skydive_read_once,
                context.getString(details) + " " + value))) return failure("cancelled")
        val invocation = AgentNativeToolInvocationContext(callerId = "galaxyssi.skydive", grantedPermissions = permissions,
            grantedConsents = if (key == "sample") setOf(AgentHardwareNativeTools.SENSOR_SAMPLE_CONSENT) else emptySet())
        return withContext(Dispatchers.IO) {
            if (!active()) return@withContext failure("inactive")
            val result = tools.invoke(id, input, invocation)
            if (!result.isSuccess) return@withContext failure(result.error?.code ?: result.status.wireValue)
            val body = JSONObject(result.output)
            if (key == "sms") {
                val messages = body.optJSONArray("messages") ?: JSONArray()
                for (i in 0 until messages.length()) {
                    val sms = messages.getJSONObject(i)
                    if (SkydivePhonePolicy.protectedText(sms.optString("body"))) sms.put("body", "[redacted]")
                }
            }
            body.put("ok", true).put("source", key)
        }
    }

    private fun failure(code: String) = JSONObject().put("ok", false).put("error", code)
}
