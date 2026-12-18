package io.github.adagioburner.facesecurity

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat

/**
 * Wi-Fi networks where checks pause. Android only reveals the connected network's name to
 * apps with precise location permission (and location turned on), so that's what it needs.
 */
object TrustedWifi {
    private const val KEY = "trusted_ssids"

    fun hasPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun list(context: Context): Set<String> =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).getStringSet(KEY, emptySet())!!.toSet()

    private fun save(context: Context, set: Set<String>) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putStringSet(KEY, set).apply()
        GuardService.settingsChanged()
    }

    fun add(context: Context, ssid: String) = save(context, list(context) + ssid)
    fun remove(context: Context, ssid: String) = save(context, list(context) - ssid)

    /** Name of the connected Wi-Fi network, or null if not on Wi-Fi or Android won't say. */
    @Suppress("DEPRECATION") // connectionInfo is still the simplest way to read the current SSID.
    fun currentSsid(context: Context): String? {
        if (!hasPermission(context)) return null
        val info = context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo ?: return null
        val ssid = info.ssid?.removeSurrounding("\"") ?: return null
        return ssid.takeUnless { it.isBlank() || it == WifiManager.UNKNOWN_SSID.removeSurrounding("<", ">") || it == "<unknown ssid>" }
    }

    /** True when connected to one of the trusted networks. */
    fun onTrusted(context: Context): Boolean {
        val trusted = list(context)
        if (trusted.isEmpty()) return false
        return currentSsid(context)?.let { it in trusted } ?: false
    }
}
