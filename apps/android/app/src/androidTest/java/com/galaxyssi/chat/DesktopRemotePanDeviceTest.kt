package com.galaxyssi.chat

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesktopRemotePanDeviceTest {
    @Test fun zoomedVideoPansInsteadOfSendingWheelEvents() = exercise(video = true)
    @Test fun zoomedScreenshotPansInsteadOfSendingWheelEvents() = exercise(video = false)

    private fun exercise(video: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val screen = DesktopRemoteScreenView(instrumentation.targetContext)
            val wheel = mutableListOf<Int>()
            screen.onRemoteScroll = { _, _, delta -> wheel.add(delta) }
            val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
            val target = if (video) {
                View(screen.context).also {
                    screen.attachVideo(it)
                    screen.showVideo(1600 to 900)
                }
            } else {
                screen.setScreenshot(bitmap)
                screen.getChildAt(0)
            }
            screen.layout(0, 0, 1400, 1800)
            val fingers = Array(2) { i -> MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            var time = SystemClock.uptimeMillis()
            var down = time
            fun touch(action: Int, x: Float, y: Float, secondX: Float? = null) {
                if (action == MotionEvent.ACTION_DOWN) down = time
                val points = Array(if (secondX == null) 1 else 2) { index ->
                    MotionEvent.PointerCoords().apply {
                        this.x = if (index == 0) x else checkNotNull(secondX)
                        this.y = y
                        pressure = 1f
                        size = 1f
                    }
                }
                val event = MotionEvent.obtain(down, time, action, points.size, fingers, points,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { screen.dispatchTouchEvent(event) } finally { event.recycle() }
                time += 16
            }
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            touch(MotionEvent.ACTION_DOWN, 580f, 900f)
            touch(MotionEvent.ACTION_POINTER_DOWN or second, 580f, 900f, 820f)
            touch(MotionEvent.ACTION_MOVE, 400f, 900f, 1000f)
            touch(MotionEvent.ACTION_MOVE, 200f, 900f, 1200f)
            assertTrue(target.scaleX > 1f)
            // Lift the first finger and keep moving the second without a new down.
            touch(MotionEvent.ACTION_POINTER_UP, 200f, 900f, 1200f)
            touch(MotionEvent.ACTION_MOVE, 1140f, 960f)
            touch(MotionEvent.ACTION_UP, 1140f, 960f)
            assertEquals(-60f, target.translationX, 1f)
            assertEquals(60f, target.translationY, 1f)

            touch(MotionEvent.ACTION_DOWN, 700f, 900f)
            touch(MotionEvent.ACTION_MOVE, 701f, 901f)
            assertEquals(-60f, target.translationX, 1f)
            touch(MotionEvent.ACTION_MOVE, 900f, 700f)
            assertEquals(140f, target.translationX, 1f)
            assertEquals(-140f, target.translationY, 1f)
            touch(MotionEvent.ACTION_MOVE, 600f, 1000f)
            touch(MotionEvent.ACTION_UP, 600f, 1000f)
            if (video) screen.showVideo(1600 to 900) else screen.setScreenshot(bitmap, preserveTransform = true)
            assertEquals(-160f, target.translationX, 1f)
            assertEquals(160f, target.translationY, 1f)
            touch(MotionEvent.ACTION_DOWN, 700f, 900f)
            touch(MotionEvent.ACTION_MOVE, 700f, 1600f)
            touch(MotionEvent.ACTION_UP, 700f, 1600f)
            assertEquals((1800f - 787.5f * target.scaleY) / 2f, target.translationY, 1f)
            assertTrue(wheel.isEmpty())

            screen.resetTransform()
            assertEquals(0f, target.translationX, 0f)
            assertEquals(0f, target.translationY, 0f)
            touch(MotionEvent.ACTION_DOWN, 700f, 900f)
            touch(MotionEvent.ACTION_MOVE, 700f, 600f)
            touch(MotionEvent.ACTION_UP, 700f, 600f)
            assertTrue(wheel.single() < 0)
            screen.clearScreenshot()
            bitmap.recycle()
        }
    }
}
