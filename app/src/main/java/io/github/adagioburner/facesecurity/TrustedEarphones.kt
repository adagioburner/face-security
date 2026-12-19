package io.github.adagioburner.facesecurity

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Bluetooth earphones that pause face checks while connected. Identified through the audio
 * device list (name and address), which needs no Bluetooth permission. On newer Android the
 * address may be partly masked, but it stays the same for the same earphones.
 */
object TrustedEarphones {
    private const val KEY = "trusted_earphones"

    data class Earphones(val name: String, val address: String) {
        fun encode() = "$name\t$address"
    }

    private fun decode(s: String) = s.split("\t").takeIf { it.size == 2 }?.let { Earphones(it[0], it[1]) }

    private val BT_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID,
        26, // TYPE_BLE_HEADSET (API 31)
        27, // TYPE_BLE_SPEAKER (API 31)
    )

    /** Bluetooth audio outputs connected right now, one entry per pair of earphones. */
    fun connected(context: Context): List<Earphones> =
        context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink && it.type in BT_TYPES && it.address.isNotEmpty() }
            .map { Earphones(it.productName?.toString()?.ifBlank { null } ?: "Bluetooth earphones", it.address) }
            .distinctBy { it.address }

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun list(context: Context): List<Earphones> =
        prefs(context).getStringSet(KEY, emptySet())!!.mapNotNull(::decode).sortedBy { it.name }

    private fun save(context: Context, items: List<Earphones>) {
        prefs(context).edit().putStringSet(KEY, items.map { it.encode() }.toSet()).apply()
        GuardService.settingsChanged()
    }

    fun add(context: Context, e: Earphones) = save(context, list(context).filter { it.address != e.address } + e)
    fun remove(context: Context, e: Earphones) = save(context, list(context).filter { it.address != e.address })

    /** The trusted earphones connected right now, if any. */
    fun connectedTrusted(context: Context): Earphones? {
        val trusted = list(context).map { it.address }.toSet()
        if (trusted.isEmpty()) return null
        return connected(context).firstOrNull { it.address in trusted }
    }
}
