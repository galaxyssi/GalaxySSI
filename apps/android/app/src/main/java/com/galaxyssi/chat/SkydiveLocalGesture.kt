package com.galaxyssi.chat

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.delay

/** Deliver a complete touch sequence only to the registered, still-visible app view. */
internal suspend fun SkydiveGesture.dispatchInView(view: View, active: () -> Boolean): Boolean {
    val down = SystemClock.uptimeMillis()
    val offset = IntArray(2).also(view::getLocationOnScreen)
    val properties = Array(paths.size) { i -> MotionEvent.PointerProperties().apply {
        id = i
        toolType = MotionEvent.TOOL_TYPE_FINGER
    } }
    val coordinates = Array(paths.size) { MotionEvent.PointerCoords().apply { pressure = 1f; size = 1f } }
    var count = 1
    var fraction = 0f
    fun send(action: Int): Boolean {
        paths.forEachIndexed { i, path ->
            val p = path.at(fraction)
            coordinates[i].x = p.x - offset[0]
            coordinates[i].y = p.y - offset[1]
        }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    if (!active() || !send(MotionEvent.ACTION_DOWN)) return false
    var finished = false
    try {
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        if (paths.size == 2) {
            count = 2
            send(MotionEvent.ACTION_POINTER_DOWN or second)
        }
        if (hold > 0) delay(hold)
        do {
            delay(16)
            if (!active()) return false
            fraction = ((SystemClock.uptimeMillis() - down - hold).toFloat() / duration).coerceIn(0f, 1f)
            send(MotionEvent.ACTION_MOVE)
        } while (fraction < 1f)
        if (count == 2) {
            send(MotionEvent.ACTION_POINTER_UP or second)
            count = 1
        }
        finished = true
        return send(MotionEvent.ACTION_UP)
    } finally {
        if (!finished) send(MotionEvent.ACTION_CANCEL)
    }
}
