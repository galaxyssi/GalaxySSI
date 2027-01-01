package com.galaxyssi.chat

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Only the selected rear flash is observed. No camera device, image or preview is opened. */
internal object PhoneTorch {
    enum class State { ON, OFF, UNAVAILABLE }
    data class Receipt(val sent: Boolean, val enabled: Boolean?, val observedAt: Long?)

    fun control(desired: Boolean?, active: () -> Boolean, sample: () -> State?,
                set: (Boolean) -> Unit): Receipt {
        fun observation(sent: Boolean, state: State?): Receipt {
            val value = when (state) { State.ON -> true; State.OFF -> false; else -> null }
            return Receipt(sent, value, value?.let { System.currentTimeMillis() })
        }
        val before = observation(false, sample())
        if (desired == null || before.enabled == desired || before.enabled == null) return before
        check(active()) { "Phone operation ended" }
        set(desired)
        return observation(true, sample())
    }

    fun request(context: Context, desired: Boolean?, active: () -> Boolean): Receipt {
        check(Looper.myLooper() != Looper.getMainLooper())
        val manager = context.getSystemService(CameraManager::class.java) ?: return Receipt(false, null, null)
        val id = manager.cameraIdList.firstOrNull {
            val info = manager.getCameraCharacteristics(it)
            info[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true &&
                info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
        } ?: return Receipt(false, null, null)
        val states = ArrayBlockingQueue<State>(1)
        val callback = object : CameraManager.TorchCallback() {
            private fun publish(cameraId: String, state: State) {
                if (cameraId != id) return
                states.poll()
                states.offer(state)
            }
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) =
                publish(cameraId, if (enabled) State.ON else State.OFF)
            override fun onTorchModeUnavailable(cameraId: String) = publish(cameraId, State.UNAVAILABLE)
        }
        manager.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        try {
            return control(desired, active, { states.poll(1200L, TimeUnit.MILLISECONDS) }) {
                states.clear()
                manager.setTorchMode(id, it)
            }
        } finally {
            manager.unregisterTorchCallback(callback)
        }
    }
}
