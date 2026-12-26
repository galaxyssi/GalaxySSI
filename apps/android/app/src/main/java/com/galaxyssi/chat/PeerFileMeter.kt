package com.galaxyssi.chat

import android.content.Context
import android.view.View
import org.json.JSONObject

internal object PeerFileMeter {
    private class Download(val started: Long, val baseline: Long) {
        var progressed = started
        var highWater = baseline
        val paths = linkedSetOf<String>()
        var sample: AgentUploadMeter.Snapshot? = null
    }
    private val downloads = linkedMapOf<String, Download>()

    @Synchronized fun receive(desktop: String, payload: JSONObject, result: AgentDesktopArtifactIngestResult,
                              broker: String, now: Long = System.nanoTime() / 1_000_000): JSONObject? {
        if (!payload.optBoolean("peer_chat") || desktop.isBlank() ||
            payload.optString("contact_id") != desktop || result.taskId.isBlank()) return null
        val total = payload.optLong("size_bytes")
        if (total <= 0) return null
        val bytes = if (result.completed) total else result.receivedBytes
        val download = downloads.getOrPut(result.artifactId) { Download(now, bytes) }
        if (downloads.size > 128) downloads.remove(downloads.keys.first())
        if (download.sample?.done == true) return null
        if (bytes > download.highWater) {
            download.progressed = now
            download.highWater = bytes
        }
        if (broker.isNotBlank()) download.paths += if (broker == "tail") "Tailscale" else "MQTT"
        val percent = if (result.completed) 100 else PeerAttachmentTransferProgress.percent(download.highWater, total).coerceAtMost(99)
        download.sample = AgentUploadMeter.Snapshot(download.paths.joinToString(" + "), percent,
            (download.highWater - download.baseline) * 1000 / (now - download.started).coerceAtLeast(1),
            0, result.completed, false)
        return JSONObject().put("type", PeerAttachmentTransferProgress.TYPE).put("contact_id", desktop)
            .put("direction", "inbound").put("source_message_id", result.taskId)
            .put("transfer_id", result.artifactId).put("artifact_uri", result.artifactUri)
            .put("name", payload.optString("name")).put("mime_type", payload.optString("mime_type"))
            .put("size_bytes", total).put("sha256", result.sha256).put("progress", percent)
            .put("state", if (result.completed) PeerAttachmentTransferProgress.STATE_COMPLETE
                else PeerAttachmentTransferProgress.STATE_DOWNLOADING)
    }

    @Synchronized fun downloadSample(id: String, now: Long = System.nanoTime() / 1_000_000): AgentUploadMeter.Snapshot? {
        val download = downloads[id] ?: return null
        val sample = download.sample ?: return null
        return if (!sample.done && now - download.progressed >= AgentUploadMeter.STALE_MS)
            sample.copy(bytesPerSecond = 0, waiting = true) else sample
    }

    fun sample(file: PeerChatAttachment): AgentUploadMeter.Snapshot? =
        if (file.artifactUri.isNotBlank()) downloadSample(file.transferId)
        else AgentUploadMeter.byTransfer(file.transferId)

    fun label(context: Context, file: PeerChatAttachment, stats: AgentUploadMeter.Snapshot?, image: Boolean): String {
        val percent = maxOf(file.transferProgress, stats?.percent ?: 0).coerceIn(0, 100)
        val route = stats?.route.orEmpty()
        val speed = stats?.bytesPerSecond ?: 0L
        val headline = when {
            stats?.failed == true -> context.getString(R.string.agent_file_failed)
            stats?.retrying == true -> context.getString(R.string.agent_file_resuming)
            stats?.waiting == true -> context.getString(if (file.artifactUri.isNotBlank())
                R.string.peer_file_waiting_data else R.string.peer_file_waiting_ack)
            file.transferId.isBlank() -> context.getString(R.string.blob_artifact_verifying)
            route.isNotBlank() -> route
            else -> context.getString(R.string.agent_file_uploading)
        }
        val rate = if (speed > 0) " · ${AgentInputAttachment.humanSize(speed)}/s" else ""
        return if (image) "$headline$rate" else
            "${AgentInputAttachment.humanSize(file.sizeBytes)} · $percent%\n$headline$rate"
    }
}

/** Poll only attached, active bubbles. Transport callbacks never retain Activity views. */
internal class PeerProgressDisplay(private val view: View, private val image: Boolean,
                                   private val draw: (Int, String) -> Unit) : Runnable, View.OnAttachStateChangeListener {
    private var file: PeerChatAttachment? = null
    init { view.addOnAttachStateChangeListener(this) }

    fun show(value: PeerChatAttachment) {
        view.removeCallbacks(this)
        file = value
        run()
    }
    override fun run() {
        val item = file ?: return
        val stats = PeerFileMeter.sample(item)
        draw(maxOf(item.transferProgress, stats?.percent ?: 0).coerceIn(0, 100),
            PeerFileMeter.label(view.context, item, stats, image))
        if (view.isAttachedToWindow && (item.transferState == PeerAttachmentTransferProgress.STATE_UPLOADING ||
            item.transferState == PeerAttachmentTransferProgress.STATE_DOWNLOADING) &&
            stats?.done != true && stats?.failed != true) view.postDelayed(this, 300L)
    }
    override fun onViewAttachedToWindow(v: View) = run()
    override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(this) }
}
