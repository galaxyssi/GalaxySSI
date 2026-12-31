package com.galaxyssi.chat

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The global phone session uses only the hardware and Android registries, never desktop,
 * workspace or shell tools. Authorization and permission checks stay on the phone. */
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

    private fun exposed(tool: AgentNativeToolDescriptor): Boolean =
        tool.risk.weight < AgentNativeToolRisk.HIGH.weight && tool.id !in queries.values &&
            tool.id != AgentHardwareNativeTools.FLASHLIGHT_SET &&
            tool.id != AgentAndroidSystemNativeTools.QUICK_SETTINGS_OPEN

    suspend fun control(target: String, value: String, request: String, active: () -> Boolean): JSONObject {
        val job = currentCoroutineContext()
        fun live() = job.isActive && active()
        if (!live()) return failure("inactive")
        when (target) {
            "flashlight" -> return torch(value, ::live)
            "quick_settings" -> {
                if (value != "open") return failure("invalid_action")
                if (!live() || PhoneAssistantTaskControl.hasActiveTask()) return failure("busy")
                if (!GalaxySSIAccessibilityService.openQuickSettings()) return failure("quick_settings_unavailable")
                return JSONObject().put("ok", true).put("status", "panel_requested")
                    .put("dispatched", true).put("state_verified", false)
            }
            "tools" -> return withContext(Dispatchers.IO) {
                val list = tools.descriptors().filter(::exposed).filter {
                    value.isBlank() || it.id.contains(value, true) || it.title.contains(value, true)
                }.map { tool ->
                    JSONObject().put("id", tool.id).put("title", tool.title)
                        .put("input", JSONObject(tool.inputSchema.document))
                        .put("risk", tool.risk.wireValue)
                }
                JSONObject().put("ok", true).put("tools", JSONArray(list))
                    .put("device_queries", JSONArray(queries.keys.toList() + "system"))
            }
        }
        val id = if (target == "apps") AgentHardwareNativeTools.INSTALLED_APPS_LIST else target
        val descriptor = withContext(Dispatchers.IO) { tools.lookup(id)?.descriptor }
            ?.takeIf(::exposed) ?: return failure("unknown_device_query")
        val args = runCatching {
            val json = JSONObject(value.ifBlank { "{}" })
            json.keys().asSequence().associateWith { key ->
                json.get(key).also { require(it is String || it is Boolean || it is Number) }
            }
        }.getOrNull() ?: return failure("invalid_input")
        val permissions = descriptor.requiredPermissions.filter {
            context.checkSelfPermission(it.id) == PackageManager.PERMISSION_GRANTED
        }.map { it.id }.toSet()
        descriptor.requiredPermissions.firstOrNull { it.required && it.id !in permissions }?.let {
            return failure("android_permission_required").put("permission", it.id)
        }
        if (!live()) return failure("inactive")
        if (SkydiveApproval.requiresReview(descriptor)) {
            val input = AgentNativeJsonCodec.stringify(args)
            val confirmed = if (descriptor.effect == AgentNativeToolEffect.READ_ONLY) {
                prompt.confirm(context, context.getString(R.string.skydive_read_once, descriptor.title + "\n" + input))
            } else {
                prompt.confirm(context, context.getString(R.string.skydive_confirm_action, "Android",
                    descriptor.title, input), SkydiveNotice.IMPORTANT)
            }
            if (!confirmed) return failure("cancelled")
        }
        val invocation = AgentNativeToolInvocationContext(callerId = "galaxyssi.skydive",
            idempotencyKey = request, grantedPermissions = permissions,
            grantedConsents = descriptor.requiredConsents.map { it.id }.toSet())
        return withContext(Dispatchers.IO) {
            if (!live()) return@withContext failure("inactive")
            val result = tools.invoke(id, args, invocation)
            if (!result.isSuccess) return@withContext failure(result.error?.code ?: result.status.wireValue)
            val body = JSONObject(result.output)
            if (body.toString().length > 60_000) return@withContext failure("narrow_query")
            JSONObject().put("ok", true).put("source", id).put("output", body)
        }
    }

    private suspend fun torch(value: String, active: () -> Boolean): JSONObject = withContext(Dispatchers.IO) {
        val desired = when (value) {
            "on" -> true
            "off" -> false
            "status" -> null
            else -> return@withContext failure("invalid_action")
        }
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            return@withContext failure("android_permission_required").put("permission", android.Manifest.permission.CAMERA)
        val receipt = try {
            PhoneTorch.request(context, desired, active)
        } catch (_: SecurityException) {
            return@withContext failure("camera_access_denied")
        } catch (_: android.hardware.camera2.CameraAccessException) {
            return@withContext failure("flashlight_unavailable")
        }
        if (!receipt.sent && receipt.enabled == null) return@withContext failure("flashlight_unavailable")
        val verified = receipt.enabled != null && (desired == null || desired == receipt.enabled)
        JSONObject().put("ok", verified).put("source", "flashlight").put("dispatched", receipt.sent)
            .put("state_verified", verified).put("observed_enabled", receipt.enabled)
            .put("observed_at_epoch_millis", receipt.observedAt)
            .put(if (verified) "status" else "error", if (verified) "torch_verified" else "operation_unverified")
    }

    private fun failure(code: String) = JSONObject().put("ok", false).put("error", code)
}
