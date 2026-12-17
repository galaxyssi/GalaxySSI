package com.galaxyssi.chat

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit real Link test. No model, microphone, personal files, shell or UI automation. */
class VoiceDesktopDispatchDeviceTest {
    @Test fun restrictedPairRefreshesWithoutGrantingTools(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("live_restricted_dispatch") == "true")
        check(args.getString("expected_model") == Build.MODEL)
        val routeHash = requireNotNull(args.getString("route_sha256"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val link = GalaxySSILinkProtocol.allServerLinks(app).single {
            it.paired && AgentAttachmentTransferProtocol.sha256(it.routes.clientRouteId.toByteArray()) == routeHash
        }
        val started = SystemClock.elapsedRealtime()
        GalaxySSIMqttClient.connect(app)
        withTimeout(45_000L) { while (!GalaxySSIMqttClient.isRequestReplyReady()) delay(150) }
        check(GalaxySSILinkProtocol.isCryptographicallyReady(app, link))
        val before = System.currentTimeMillis()
        GalaxySSIMqttClient.requestCapabilityManifestRefresh(force = true)
        val entry = withTimeout(60_000L) {
            val prefs = app.getSharedPreferences("galaxyssi_desktop_native_tools_v1", 0)
            var result: org.json.JSONObject? = null
            while (result == null) {
                delay(150)
                result = org.json.JSONObject(prefs.getString("manifests", "{}") ?: "{}")
                    .optJSONObject(link.desktopId)?.takeIf { it.optLong("updated_at") >= before }
            }
            requireNotNull(result)
        }
        check(entry.getJSONArray("tools").length() == 0)
        check(AgentDesktopRemoteNativeTools.toolIds.all { tool ->
            runCatching { DesktopToolCapabilityStore.selectDesktop(app, link.desktopId, tool) }.isFailure
        })
        inst.sendStatus(2, Bundle().apply {
            putString("phase", "restricted-no-tools")
            putLong("elapsedMs", SystemClock.elapsedRealtime() - started)
        })
    }

    @Test fun pairedTaskWritesAndVerifiesOneIsolatedFile(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("live_desktop_dispatch") == "true")
        check(args.getString("expected_model") == Build.MODEL)
        val routeHash = requireNotNull(args.getString("route_sha256"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val chat = "dispatch-proof-" + UUID.randomUUID()
        val started = SystemClock.elapsedRealtime()
        val startWall = System.currentTimeMillis()
        val source = app.getSharedPreferences("galaxyssi_desktop_native_tools_v1", 0)
        fun report(phase: String) = inst.sendStatus(2, Bundle().apply {
            putString("phase", phase)
            putString("proofTask", chat)
            putLong("elapsedMs", SystemClock.elapsedRealtime() - started)
        })
        GalaxySSIMqttClient.connect(app)
        withTimeout(45_000L) { while (!GalaxySSIMqttClient.isRequestReplyReady()) delay(150) }
        val link = CodexVoiceLink.candidates(app, chat) {}.singleOrNull {
            AgentAttachmentTransferProtocol.sha256(it.route.toByteArray()) == routeHash
        } ?: error("No unique approved Desktop route")
        val route = VoiceTaskRoute(link.desktop, link.route, "desktop", link.contact)
        // Exercise the independent native tool protocol, not a Codex voice delegation.
        val turn = "rtvoice-legacy-" + UUID.randomUUID()
        val tools = AgentDesktopRemoteNativeTools
        val ids = setOf(tools.FILE_READ_TEXT, tools.FILE_WRITE_TEXT, tools.FILE_SHA256)
        val registry = AgentNativeToolRegistry().registerAll(tools.definitions(app).filter { it.descriptor.id in ids })
        AgentTurnReceipt.begin(app, chat, turn, AgentModelSelection(), voice = true, voiceRoute = route)
        try {
            check(VoiceTaskRoute.allowsPlanner(app, chat, turn, link.contact))
            report("paired")
            GalaxySSIMqttClient.requestCapabilityManifestRefresh(force = true)
            val requireIndex = args.getString("require_native_index") == "true"
            withTimeout(60_000L) {
                while (true) {
                    val record = org.json.JSONObject(source.getString("manifests", "{}") ?: "{}").optJSONObject(link.desktop)
                    val fresh = record != null && record.optLong("updated_at") >= startWall &&
                        record.optString("client_route_id") == link.route
                    if ((!requireIndex || fresh && record?.optString("source") == "status") &&
                        ids.all { id -> runCatching {
                            DesktopToolCapabilityStore.selectDesktop(app, link.desktop, id)
                        }.isSuccess }) {
                        report(if (!fresh) "cached" else if (record?.optString("source") == "status") "index" else "manifest")
                        break
                    }
                    delay(100)
                }
            }
            check(DesktopToolCapabilityStore.forVoicePlan(app, route).none { it in ids })
            fun execute(tool: String, input: AgentNativeJsonObject): AgentNativeToolResult {
                check(tool in ids && !route.allowsTool(tool))
                val id = UUID.randomUUID().toString()
                val result = registry.invoke(tool, input, AgentNativeToolInvocationContext(
                    invocationId = id, sessionId = chat, conversationId = chat, turnId = turn,
                    idempotencyKey = id, attributes = mapOf("task_id" to turn, "workspace_id" to chat)))
                check(result.isSuccess) { "$tool failed: ${result.error?.code}" }
                check(result.verification?.status?.wireValue == "passed")
                return result
            }
            val path = mapOf("path" to "dispatch-proof.txt")
            val digest = AgentAttachmentTransferProtocol.sha256(chat.toByteArray())
            val written = execute(tools.FILE_WRITE_TEXT, path + mapOf("content" to chat, "mode" to "create"))
            check(written.output["sha256"] == digest)
            report("written")
            val read = execute(tools.FILE_READ_TEXT, path)
            check(read.output["text"] == chat && read.output["sha256"] == digest)
            report("read")
            check(execute(tools.FILE_SHA256, path).output["sha256"] == digest)
            report("verified")
            val journal = AgentTurnReceipt.fileRow(app, chat, turn)
            val steps = DesktopStepReceipt.read(journal)
            check(steps.map { it.tool } == listOf(tools.FILE_WRITE_TEXT, tools.FILE_READ_TEXT, tools.FILE_SHA256))
            check(!journal.getJSONArray("desktop_steps").toString().contains("dispatch-proof"))
            steps.forEachIndexed { index, step ->
                val events = step.times.map { it.first }
                check(events.first() == DesktopStepReceipt.Event.DISPATCH)
                check(events.count { it == DesktopStepReceipt.Event.RETURNED } == 1)
                check(DesktopStepReceipt.Event.STORED !in events) // A workspace write is not a phone download.
                val total = requireNotNull(step.replyMs)
                val parts = step.timing
                if (args.getString("require_desktop_timings") == "true") {
                    val timing = requireNotNull(parts)
                    val first = requireNotNull(timing.firstPublishMs)
                    val service = requireNotNull(timing.serviceMs)
                    check(requireNotNull(timing.admissionMs) in 0..service)
                    check(first + (timing.ingressMs ?: 0L) + service + requireNotNull(timing.otherMs(total)) == total)
                }
                inst.sendStatus(2, Bundle().apply {
                    putString("phase", "step-" + (index + 1))
                    putString("observed", events.joinToString(",") { it.name })
                    putLong("replyMs", total)
                    parts?.firstPublishMs?.let { putLong("firstPublishMs", it) }
                    parts?.brokerMs?.let { putLong("brokerObservedMs", it) }
                    parts?.ingressMs?.let { putLong("ingressMs", it) }
                    parts?.admissionMs?.let { putLong("admissionMs", it) }
                    parts?.serviceMs?.let { putLong("serviceMs", it) }
                    parts?.otherMs(total)?.let { putLong("unattributedMs", it) }
                })
            }
            report("journal-verified")
        } finally { AgentTurnReceipt.delete(app, chat) }
    }
}
