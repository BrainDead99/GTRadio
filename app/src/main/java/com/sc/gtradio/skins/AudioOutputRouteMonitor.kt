package com.sc.gtradio.skins

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.DrawableRes
import com.sc.gtradio.R

enum class AudioRouteType {
    BLUETOOTH,
    USB,
    WIRED_AUX,
    SPEAKER
}

data class AudioRouteState(
    val type: AudioRouteType,
    val label: String
) {
    @DrawableRes
    fun iconRes(): Int = when (type) {
        AudioRouteType.BLUETOOTH -> R.drawable.ic_route_bluetooth_24
        AudioRouteType.USB -> R.drawable.ic_route_usb_24
        AudioRouteType.WIRED_AUX -> R.drawable.ic_route_aux_24
        AudioRouteType.SPEAKER -> R.drawable.ic_route_speaker_24
    }
}

/**
 * Zero-permission OEM audio output route monitor backed by [AudioManager.registerAudioDeviceCallback].
 * Never requests BLUETOOTH_CONNECT or RECORD_AUDIO runtime permissions.
 */
class AudioOutputRouteMonitor(
    context: Context,
    private val onRouteChanged: (AudioRouteState) -> Unit
) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isStarted = false
    private var lastEmitted: AudioRouteState? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            dispatchCurrentRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            dispatchCurrentRoute()
        }
    }

    fun start() {
        if (isStarted) return
        isStarted = true
        lastEmitted = null
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        dispatchCurrentRoute()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        lastEmitted = null
    }

    fun currentRoute(): AudioRouteState {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return resolveRoute(devices)
    }

    private fun dispatchCurrentRoute() {
        if (!isStarted) return
        val next = currentRoute()
        if (next != lastEmitted) {
            lastEmitted = next
            onRouteChanged(next)
        }
    }

    private fun resolveRoute(devices: Array<AudioDeviceInfo>): AudioRouteState {
        val btDevice = devices.firstOrNull { isBluetoothOutput(it.type) }
        if (btDevice != null) {
            val name = meaningfulProductName(btDevice)
            return AudioRouteState(
                type = AudioRouteType.BLUETOOTH,
                label = if (name != null) "Playing via $name" else "Playing via Bluetooth"
            )
        }

        val usbDevice = devices.firstOrNull { isUsbOutput(it.type) }
        if (usbDevice != null) {
            val name = meaningfulProductName(usbDevice)
            return AudioRouteState(
                type = AudioRouteType.USB,
                label = if (name != null) "Playing via $name" else "Playing via USB Audio"
            )
        }

        val auxDevice = devices.firstOrNull { isWiredAuxOutput(it.type) }
        if (auxDevice != null) {
            val name = meaningfulProductName(auxDevice)
            return AudioRouteState(
                type = AudioRouteType.WIRED_AUX,
                label = if (name != null) "Playing via $name" else "Playing via Wired AUX"
            )
        }

        return AudioRouteState(
            type = AudioRouteType.SPEAKER,
            label = "Phone Speaker"
        )
    }

    private fun isBluetoothOutput(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_HEARING_AID) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            type == AudioDeviceInfo.TYPE_BLE_BROADCAST
        ) {
            return true
        }
        return false
    }

    private fun isUsbOutput(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    private fun isWiredAuxOutput(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_AUX_LINE ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG
    }

    private fun meaningfulProductName(device: AudioDeviceInfo): String? {
        val raw = device.productName?.toString()?.trim() ?: return null
        if (raw.isBlank()) return null
        if (raw.equals(Build.MODEL, ignoreCase = true)) return null
        if (raw.equals(Build.DEVICE, ignoreCase = true)) return null
        return raw
    }
}
