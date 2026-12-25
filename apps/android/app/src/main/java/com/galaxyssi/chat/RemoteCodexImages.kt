package com.galaxyssi.chat

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONObject
import java.util.concurrent.Executor

/** Previews are held only while this thread is open. Requests are issued by visible rows. */
internal class RemoteCodexImages(
    private val ui: RemoteCodexViews,
    private val decoder: Executor,
    private val fetch: (String) -> String
) {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pending = mutableMapOf<String, String>()
    private val subscribers = mutableMapOf<String, (Bitmap?) -> Unit>()
    private val failed = mutableSetOf<String>()
    private val main = Handler(Looper.getMainLooper())

    fun clear() {
        cache.evictAll()
        pending.clear()
        subscribers.clear()
        failed.clear()
        main.removeCallbacksAndMessages(null)
    }

    private fun finish(id: String, bitmap: Bitmap?) {
        val key = pending.remove(id) ?: return
        if (bitmap == null) failed.add(key) else cache.put(key, bitmap)
        subscribers.remove(key)?.invoke(bitmap)
    }

    fun receive(event: JSONObject): Boolean {
        val id = event.optString("request_id")
        val key = pending[id] ?: return false
        if (event.optString("op") != "image" || event.optString("image") != key) {
            finish(id, null)
            return true
        }
        decoder.execute {
            val bitmap = runCatching {
                val data = Base64.decode(event.getString("data"), Base64.DEFAULT)
                val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, info)
                require(info.outWidth in 1..1600 && info.outHeight in 1..1600)
                BitmapFactory.decodeByteArray(data, 0, data.size)
            }.getOrNull()
            main.post { finish(id, bitmap) }
        }
        return true
    }

    fun row(key: String, user: Boolean): View = with(ui) {
        row(true).apply {
            gravity = if (user) Gravity.END else Gravity.START
            setPadding(dp(18), dp(6), dp(18), dp(6))
            val status = text(context.getString(R.string.remote_codex_image_loading), 13, muted = true)
            addView(status)
            val image = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = context.getString(R.string.remote_codex_image)
            }
            addView(image, LinearLayout.LayoutParams(dp(250), dp(178)))
            fun display(value: Bitmap?) {
                if (value != null) {
                    status.visibility = View.GONE
                    image.setImageBitmap(value)
                    image.setOnClickListener {
                        val dialog = Dialog(context, android.R.style.Theme_Material_NoActionBar_Fullscreen)
                        val viewport = GalaxySSIPinchZoomViewport(context)
                        viewport.setBackgroundColor(Color.BLACK)
                        viewport.attach(ImageView(context).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setImageBitmap(value)
                            setOnClickListener { dialog.dismiss() }
                        })
                        dialog.setContentView(viewport)
                        dialog.show()
                    }
                } else {
                    image.visibility = View.GONE
                    status.setText(R.string.remote_codex_image_retry)
                    status.minimumHeight = dp(44)
                }
            }
            fun load() {
                status.setText(R.string.remote_codex_image_loading)
                image.visibility = View.VISIBLE
                subscribers[key] = ::display
                if (key in pending.values) return
                val id = fetch(key)
                pending[id] = key
                main.postDelayed({ finish(id, null) }, 30000)
            }
            val saved = cache.get(key)
            if (saved != null || key in failed) display(saved) else load()
            status.setOnClickListener { if (failed.remove(key)) load() }
        }
    }
}
