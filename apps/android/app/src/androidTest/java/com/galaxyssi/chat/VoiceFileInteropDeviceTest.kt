package com.galaxyssi.chat

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Test

/** Exercises the actual Link file codecs with a synthetic task. No network or live message store. */
class VoiceFileInteropDeviceTest {
    @Test fun exchange() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val temp = File(runner.targetContext.cacheDir, "voice-interop-" + UUID.randomUUID())
        check(temp.mkdir())
        val context = object : ContextWrapper(runner.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = temp
        }
        val turn = "rtvoice-interop"
        val scope = AgentAttachmentTransferScope("fixture:codex", "fixture", "a".repeat(22),
            "synthetic-voice-chat", "synthetic-voice-task", turn, 61L)
        try {
            val reply = InstrumentationRegistry.getArguments().getString("voiceFixture")
            if (reply != null) {
                val packet = JSONObject(String(Base64.decode(reply, Base64.URL_SAFE), Charsets.UTF_8))
                check(packet.getString("turn_id") == turn && packet.getString("conversation_id") == scope.conversationId)
                check(packet.getString("task_id") == scope.taskId && packet.getString("name") == "reply.txt")
                check(packet.getLong("size_bytes") == 3L && packet.getInt("chunk_count") == 1)
                val result = AgentDesktopArtifactReception.accept(context, packet) {
                    it.sha256 == AgentAttachmentTransferProtocol.sha256("ABC".toByteArray())
                }
                check(result.completed)
                return
            }
            val source = File(temp, "demo.txt").apply { writeText("abc") }
            VoiceTaskFiles.stage(context, scope.conversationId, turn,
                listOf(AgentInputAttachment("test-input", Uri.fromFile(source), source.name, "text/plain", 3)))
            val prepared = AgentOutboundAttachmentTransferStore.prepare(context, scope,
                AgentTurnAttachmentRegistry.get(turn),
                AgentMediaDeliveryProfile(AgentMediaNetworkState.NORMAL, "normal", 100000, 16000, 64000, false)).single()
            val fixture = JSONObject().put("manifest", prepared.manifestPayload(false))
                .put("chunk", prepared.chunkPayload(0)).put("descriptor", prepared.descriptor())
            runner.sendStatus(2, Bundle().apply {
                putString("voiceFixture", Base64.encodeToString(fixture.toString().toByteArray(), Base64.NO_WRAP))
            })
        } finally {
            AgentTurnAttachmentRegistry.remove(turn)
            temp.deleteRecursively()
        }
    }
}
