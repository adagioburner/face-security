package io.github.adagioburner.facesecurity

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Calls [onLost] when Bluetooth earphones disconnect, with the address and the name of each pair
 * that went and the time they went. Uses the audio device list, which needs no permission (unlike
 * Bluetooth broadcasts, which need "Nearby devices" on Android 12+).
 *
 * @param now the clock that the time is read from. It must be the one the caller compares it with.
 */
class EarphoneWatch(
    context: Context,
    private val now: () -> Long,
    private val onLost: (lost: Map<String, String>, lostAtMs: Long) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val gone = removed.filter { it.isBluetoothOutput() }
            if (gone.isEmpty()) return
            val goneAt = now()
            // A headset briefly switches profiles (e.g. music to call audio). Only count it as
            // lost if the same headset is still missing a moment later.
            main.postDelayed({
                val stillThere = connectedAddresses()
                val lost = gone.filter { it.address !in stillThere }
                if (lost.isNotEmpty()) onLost(lost.associate { it.address to (it.productName?.toString() ?: "earphones") }, goneAt)
            }, CONFIRM_MS)
        }
    }

    fun start() = audio.registerAudioDeviceCallback(callback, main)

    /** The addresses of the Bluetooth earphones connected now, as [onLost] reports them. */
    fun connectedAddresses(): Set<String> =
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isBluetoothOutput() }
            .map { it.address }
            .toSet()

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
