package com.galaxyssi.chat

import android.graphics.Bitmap
import com.galaxyssi.chat.SkydiveGesture.Area
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only the focused application window is read. Keep the patch for this one dispatch, never on disk. */
internal object SkydiveVisualReader {
    suspend fun read(bitmap: Bitmap, window: Area): List<SkydiveVisualTap.Line>? {
        if (!aligned(bitmap, window)) return null
        return withContext(Dispatchers.Default) {
            val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            try {
                val task = client.process(InputImage.fromBitmap(bitmap, 0))
                val result = withTimeoutOrNull(3000) { task.await() } ?: return@withContext null
                result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                    val r = line.boundingBox ?: return@mapNotNull null
                    SkydiveVisualTap.Line(line.text, Area(window.left + r.left, window.top + r.top,
                        window.left + r.right, window.top + r.bottom))
                }
            } finally {
                client.close()
            }
        }
    }

    suspend fun readRegion(bitmap: Bitmap, window: Area, region: Area): List<SkydiveVisualTap.Line>? {
        if (!aligned(bitmap, window)) return null
        val crop = Bitmap.createBitmap(bitmap, region.left - window.left, region.top - window.top,
            region.width, region.height)
        return try { read(crop, region) } finally { if (crop !== bitmap) crop.recycle() }
    }

    private fun aligned(bitmap: Bitmap, window: Area) =
        bitmap.width == window.width && bitmap.height == window.height

    fun patch(bitmap: Bitmap, window: Area, box: Area): IntArray? {
        if (!aligned(bitmap, window)) return null
        return IntArray(box.width * box.height).also {
            bitmap.getPixels(it, 0, box.width, box.left - window.left, box.top - window.top, box.width, box.height)
        }
    }
}
