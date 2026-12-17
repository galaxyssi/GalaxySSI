package com.galaxyssi.chat.voice.audio

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.media.MediaRouter2
import android.os.Build
import android.media.AudioDeviceCallback
import android.os.Handler
import android.os.Looper
import com.galaxyssi.chat.R

/** Realtime chat observes media routing. Only the separate duplex recorder owns a call route. */
internal class VoiceCommunicationAudioSession(private val activity: Activity) {
    private val manager = activity.getSystemService(AudioManager::class.java)
    var mediaOnly = false
        private set
    private val mediaRouter by lazy { activity.getSystemService(MediaRouter::class.java) }
    private val mediaCallback = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) {
            if (mediaOnly) onRouteChanged?.invoke()
        }
    }
    private var acquired = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousSpeaker = false
    private var previousVolumeStream = AudioManager.USE_DEFAULT_STREAM_TYPE
    private var previousDevice: AudioDeviceInfo? = null
    private var selectedDeviceId: Int? = null
    var onRouteChanged: (() -> Unit)? = null
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { onRouteChanged?.invoke() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { onRouteChanged?.invoke() }
    }
    private val routeListener = if (Build.VERSION.SDK_INT >= 31)
        AudioManager.OnCommunicationDeviceChangedListener { onRouteChanged?.invoke() } else null

    fun choices(): List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT >= 31)
        manager.availableCommunicationDevices else emptyList()

    fun select(device: AudioDeviceInfo): Boolean = Build.VERSION.SDK_INT >= 31 && active &&
        choices().any { it.id == device.id } && manager.setCommunicationDevice(device).also {
            if (it) selectedDeviceId = device.id
        }

    private fun output(): AudioDeviceInfo? {
        if (!mediaOnly) return if (Build.VERSION.SDK_INT >= 31) manager.communicationDevice else null
        if (Build.VERSION.SDK_INT >= 33) {
            val devices = manager.getAudioDevicesForAttributes(MEDIA)
            if (devices.isNotEmpty()) return devices.first()
        }
        return manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type in HEADSET_TYPES || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    fun label(device: AudioDeviceInfo? = output()): String {
        val resource = when (device?.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> R.string.voice_control_bluetooth
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> R.string.voice_control_wired
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> R.string.voice_control_usb
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.string.voice_control_earpiece
            else -> if (Build.VERSION.SDK_INT < 31 && manager.isBluetoothScoOn) R.string.voice_control_bluetooth
                else if (Build.VERSION.SDK_INT < 31 && manager.isWiredHeadsetOn) R.string.voice_control_wired
                else R.string.voice_control_speaker
        }
        return activity.getString(resource)
    }

    val active: Boolean get() = acquired && manager.mode == AudioManager.MODE_IN_COMMUNICATION

    val onSpeaker: Boolean get() = mediaOnly && (output()?.type ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) ==
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER

    fun showMediaOutputs(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 34) MediaRouter2.getInstance(activity).showSystemOutputSwitcher()
        else {
            activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_SOUND_SETTINGS))
            true
        }
    }.getOrDefault(false)

    fun acquireMedia(): Boolean {
        if (mediaOnly) return true
        if (acquired) release()
        if (manager.mode != AudioManager.MODE_NORMAL) return false
        mediaOnly = true
        return runCatching {
            manager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            mediaRouter.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, mediaCallback)
            true
        }.getOrElse { release(); false }
    }

    fun onMediaCaptureStarted() {
        // WebView acquires a speaker route through the application AudioManager. Android
        // associates the request with that manager's binder, not the Activity's manager.
        if (mediaOnly && Build.VERSION.SDK_INT >= 31 && manager.mode == AudioManager.MODE_NORMAL) {
            val captureManager = activity.applicationContext.getSystemService(AudioManager::class.java)
            runCatching { captureManager.clearCommunicationDevice() }
        }
    }

    fun acquire(): Boolean {
        if (mediaOnly) return false
        if (active) return true
        if (acquired) release()
        if (manager.mode != AudioManager.MODE_NORMAL) return false
        previousMode = manager.mode
        previousSpeaker = manager.isSpeakerphoneOn
        previousVolumeStream = activity.volumeControlStream
        if (Build.VERSION.SDK_INT >= 31) previousDevice = manager.communicationDevice
        acquired = true
        return runCatching {
            manager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            if (Build.VERSION.SDK_INT >= 31 && routeListener != null)
                manager.addOnCommunicationDeviceChangedListener(activity.mainExecutor, routeListener)
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = manager.availableCommunicationDevices
                val headset = devices.firstOrNull { it.type in HEADSET_TYPES }
                val selected = headset ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                check(selected != null && manager.setCommunicationDevice(selected))
                selectedDeviceId = selected.id
            } else {
                manager.isSpeakerphoneOn = !manager.isWiredHeadsetOn && !manager.isBluetoothScoOn
            }
            activity.volumeControlStream = AudioManager.STREAM_VOICE_CALL
            check(active)
            true
        }.getOrElse { release(); false }
    }

    fun release() {
        if (mediaOnly) {
            mediaOnly = false
            runCatching { mediaRouter.removeCallback(mediaCallback) }
            runCatching { manager.unregisterAudioDeviceCallback(deviceCallback) }
            return
        }
        if (!acquired) return
        acquired = false
        runCatching {
            manager.unregisterAudioDeviceCallback(deviceCallback)
            if (Build.VERSION.SDK_INT >= 31 && routeListener != null)
                manager.removeOnCommunicationDeviceChangedListener(routeListener)
            if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                if (Build.VERSION.SDK_INT >= 31) {
                    if (manager.communicationDevice?.id == selectedDeviceId) {
                        val old = previousDevice?.takeIf { previous ->
                            manager.availableCommunicationDevices.any { it.id == previous.id }
                        }
                        if (old != null) manager.setCommunicationDevice(old) else manager.clearCommunicationDevice()
                    }
                } else manager.isSpeakerphoneOn = previousSpeaker
                manager.mode = previousMode
            }
            activity.volumeControlStream = previousVolumeStream
        }
        selectedDeviceId = null
        previousDevice = null
    }

    companion object {
        private val MEDIA = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        private val HEADSET_TYPES = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET)

        fun playbackAttributes(communication: Boolean): AudioAttributes = AudioAttributes.Builder()
            .setUsage(if (communication) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
