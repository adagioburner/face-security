package io.github.adagioburner.facesecurity

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Calls [onLost] when Bluetooth earphones disconnect. Uses the audio device list, which needs
 * no permission (unlike Bluetooth broadcasts, which need "Nearby devices" on Android 12+).
 */
class EarphoneWatch(context: Context, private val onLost: (name: String) -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val gone = removed.filter { it.isBluetoothOutput() }
            if (gone.isEmpty()) return
            // A headset briefly switches profiles (e.g. music to call audio). Only count it as
            // lost if the same headset is still missing a moment later.
            main.postDelayed({
                val stillThere = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .filter { it.isBluetoothOutput() }
                    .map { it.address }
                    .toSet()
                gone.firstOrNull { it.address !in stillThere }?.let { onLost(it.productName?.toString() ?: "earphones") }
            }, CONFIRM_MS)
        }
    }

    fun start() = audio.registerAudioDeviceCallback(callback, main)

    fun stop() {
        audio.unregisterAudioDeviceCallback(callback)
        main.removeCallbacksAndMessages(null)
    }

    private fun AudioDeviceInfo.isBluetoothOutput() = isSink && type in BT_TYPES

    companion object {
        private const val CONFIRM_MS = 2000L
        private val BT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
            26, // TYPE_BLE_HEADSET (API 31)
            27, // TYPE_BLE_SPEAKER (API 31)
        )
    }
}
