package com.galaxyssi.chat

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit online acceptance only. No microphone, conversation history, public downloads or arbitrary tools. */
class VoicePairedPdfDeviceTest {
    @Test fun codexPlansExportOfReviewedSelection(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("live_voice_pdf") == "true")
        check(args.getString("expected_model") == Build.MODEL)
        val expectedRoute = requireNotNull(args.getString("route_sha256"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val chat = "voice-proof-" + UUID.randomUUID()
        val task = "$chat-task"
        val source = System.currentTimeMillis()
        val started = SystemClock.elapsedRealtime()
        fun report(phase: String) = inst.sendStatus(2, Bundle().apply {
            putString("phase", phase)
            putString("proofTask", task)
            putLong("elapsedMs", SystemClock.elapsedRealtime() - started)
        })
        GalaxySSIMqttClient.connect(app)
        withTimeout(45_000L) { while (!GalaxySSIMqttClient.isRequestReplyReady()) delay(100) }
        val link = CodexVoiceLink.candidates(app, chat) {}.singleOrNull {
            AgentAttachmentTransferProtocol.sha256(it.route.toByteArray()) == expectedRoute
        } ?: error("No unique approved paired Codex route")
        val route = VoiceTaskRoute(link.desktop, link.route, "phone", link.contact)
        val turn = route.newTurn()
        AgentTurnReceipt.begin(app, chat, turn, AgentModelSelection(), voice = true, voiceRoute = route)
        check(VoiceTaskRoute.allowsPlanner(app, chat, turn, link.contact))
        report("paired")
        if (args.getString("require_inline") == "true") {
            GalaxySSIMqttClient.refreshPinnedTeamPresence(app, link.desktop)
            withTimeout(45_000L) { while (!VoiceInlineInput.supported(link.route)) delay(100) }
            report("inline_negotiated")
        }

        val codes = List(150) { UUID.randomUUID().toString().take(8) }
        val urls = codes.mapIndexed { i, code -> "https://example.invalid/${i + 1}/$code" }
        val written = MeetingTranscript()
        codes.mapIndexed { i, code -> "${i + 1}. 合成会议 | 编号=$code | ${urls[i]}" }
            .chunked(25).forEachIndexed { i, rows -> written.addWritten(rows.joinToString("\n"), i * 1000L, "GalaxySSI") }
        val selected = written.writtenChoices()
        written.addWritten("151. 未选会议 | 编号=deadbeef", 7000, "GalaxySSI")
        val input = VoiceWrittenInput(requireNotNull(written.reviewedText(selected)))
        val files = listOf(input.file)
        val scope = AgentWorkspaceScope.id(chat)
        val root = File(app.filesDir, "agent-native-workspaces")
        val directory = File(root, scope)
        check(directory.mkdirs())
        val pending = AgentPendingDelivery(source, chat, turn, task, link.contact)
        val final = CompletableDeferred<AgentConnectorResponse>()
        val listener = object : GalaxySSIMqttClient.Listener {
            override fun onMessage(payload: String) {
                val value = runCatching { JSONObject(payload) }.getOrNull() ?: return
                if (value.optLong("source_message_id") != source || value.optString("contact_id") != link.contact ||
                    value.optString("conversation_id") != chat || value.optString("turn_id") != turn ||
                    value.optString("task_id") != task || value.optString("type") != "text") return
                val reply = AgentRemoteOutcomeCodec.decode(value, AgentRemoteOutcomeCodec.content(app, value)) ?: return
                GalaxySSIMqttClient.completeIncomingDelivery(app, payload)
                final.complete(reply)
            }
        }
        GalaxySSIMqttClient.addListener(listener)
        try {
            val manifest = VoiceTaskFiles.stage(app, chat, turn, files, input)
            val goal = AgentVisualTurnPolicy.goalWithAttachmentEvidence(
                "请在手机上把已选的合成会议清单原样导出为一份 PDF。文件名用首条编号-末条编号.pdf（只用两个编号值和连字符）。" +
                    "用一次 galaxyssi.workspace.file.export，path 为原文路径，pdf_name 为上述文件名。不要搜索、访问链接或执行其他操作。",
                files, manifest)
            val export = AgentPhoneNativeToolCatalog.WORKSPACE_EXPORT
            val tools = AgentWorkspaceFileTools(root.toPath(), artifactInspector = AgentArtifactOpenability(app)::inspect)
            val definitions = AgentPhoneNativeToolCatalog.definitions(tools, object : AgentActionExecutor {
                override fun execute(action: AgentAction, screen: ScreenContext): AgentActionResult = error("Unexpected device action")
            }, { error("No screen access") }).filter { it.descriptor.id == export }
            val registry = AgentNativeToolRegistry().registerAll(definitions)
            val screen = ScreenContext("Test", pageTitle = "Synthetic list")
            val request = AgentRequest(goal, screen, emptyList(), memories = emptyList(),
                runtimeContext = AgentRuntimeContextBuilder.build(sessionId = chat, goal = goal, screen = screen,
                    permissionMode = PermissionMode.AUTO_LOW_RISK, highRiskGuard = true, memoryCapture = false,
                    callableTargets = emptyList(), memories = emptyList(), nativeTools = registry.availableCatalog().descriptors),
                conversationContext = AgentConversationContext(chat, "", emptyList(), false), executionTurnId = turn)
            val prompt = AgentSupervisedProjectLoop.planningPrompt(request)
            check(codes.none { it in prompt } && prompt.contains("Phone input: inputs/$turn/voice-display.txt"))
            AgentPendingDeliveryStore.put(app, pending)
            report("publishing")
            check(GalaxySSIMqttClient.publishUserMessage(prompt, contactId = link.contact, clientMessageId = source,
                conversationId = chat, turnId = turn, taskId = task, connectorTaskMode = PHONE_SUPERVISED_PROJECT_CONNECTOR_MODE))
            report("queued")
            val reply = withTimeout(240_000L) { final.await() }
            report("received")
            AgentPendingDeliveryStore.completeResponse(app, pending)
            check(reply.success && reply.taskStatus == "completed") { "Planner status: ${reply.taskStatus}" }
            val normalized = AgentSupervisedProjectControlPayload.normalize(reply.content)
            val parsed = AgentModelPlanParser.parseWithDiagnostics(request, normalized,
                AgentSupervisedProjectLoop.plannerSettings(AgentModelPlannerSettings()))
            val plan = parsed.plan ?: error("Invalid phone plan: ${parsed.rejection?.code}")
            val action = plan.actions.single()
            check(action.kind == AgentActionKind.CALL_NATIVE_TOOL && action.parameters["tool_id"] == export)
            val data = JSONObject(requireNotNull(action.parameters["input_json"]))
            val name = "${codes.first()}-${codes.last()}.pdf"
            check(data.getString("pdf_name") == name) { "Codex did not identify the reviewed first and last entries" }
            check(data.getString("path") == "inputs/$turn/voice-display.txt")
            check(route.allowsTool(export) && VoiceTaskRoute.allowsPlanner(app, chat, turn, link.contact))
            report("attachment_proven")
            val verifiedInput = AgentWorkspaceScope.bindToolInput(export,
                mapOf("path" to data.getString("path"), "pdf_name" to name), scope)
            val result = registry.invoke(export, verifiedInput,
                AgentNativeToolInvocationContext(conversationId = chat, turnId = turn,
                    grantedPermissions = setOf(AgentPhoneNativeToolCatalog.WORKSPACE_PRIVATE_PERMISSION),
                    grantedConsents = setOf(AgentPhoneNativeToolCatalog.WORKSPACE_WRITE_CONSENT)))
            check(result.isSuccess)
            val card = AgentRichContentCodec.decode(AgentRuntimeArtifactUi.artifactOutput(result.output, zh = true)).single()
            val payload = requireNotNull(AgentRuntimeArtifactActionPayload.decode(
                card.actions.single { it.verb == "open_runtime_artifact" }.value))
            check(card.title == name && payload.displayName == name)
            val file = AgentRuntimeArtifactUi.resolve(app, payload).getOrThrow()
            PDDocument.load(file).use { pdf ->
                check(pdf.numberOfPages > 1)
                check(pdf.pages.flatMap { page -> page.annotations.filterIsInstance<PDAnnotationLink>().map {
                    (it.action as PDActionURI).uri
                } }.distinct() == urls)
            }
            report("verified_150")
        } finally {
            GalaxySSIMqttClient.removeListener(listener)
            AgentTurnAttachmentRegistry.remove(turn)
            if (final.isCompleted || AgentPendingDeliveryStore.find(app, source) == null) directory.deleteRecursively()
        }
    }
}
