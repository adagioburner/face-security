package io.github.adagioburner.facesecurity

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet6Address

/**
 * Wi-Fi networks where checks pause.
 *
 * Android hides the Wi-Fi name from apps without location permission, so instead we recognize a
 * network by what it hands out: router (gateway) address, DNS servers, search domain and, when
 * the network has IPv6, its public address prefix. None of this needs a permission prompt.
 * The IPv6 prefix is unique to your internet connection; without IPv6 the match is looser
 * (another network with the same router settings could look the same).
 */
object TrustedWifi {
    private const val KEY = "trusted_networks"

    data class Fingerprint(
        val gateways: Set<String>,
        val dns: Set<String>,
        val v6Prefixes: Set<String>,
        val domain: String,
    ) {
        fun matches(other: Fingerprint): Boolean =
            gateways.isNotEmpty() && gateways.any { it in other.gateways } &&
                (dns.isEmpty() || dns.any { it in other.dns }) &&
                (v6Prefixes.isEmpty() || v6Prefixes.any { it in other.v6Prefixes }) &&
                domain == other.domain

        val description: String
            get() = buildString {
                append("router ").append(gateways.filter { !it.contains(':') }.ifEmpty { gateways }.joinToString())
                if (v6Prefixes.isNotEmpty()) append(", IPv6 ").append(v6Prefixes.first()).append("::/64")
                else append(" (no IPv6, looser match)")
            }
    }

    data class Trusted(val name: String, val fp: Fingerprint)

    /** Fingerprint of the Wi-Fi network the phone is on now, or null if not on Wi-Fi. */
    @Suppress("DEPRECATION") // allNetworks: we need the Wi-Fi network even when a VPN is the active one.
    fun current(context: Context): Fingerprint? {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        val wifi = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null
        val lp = cm.getLinkProperties(wifi) ?: return null
        val gateways = lp.routes
            .filter { it.isDefaultRoute && it.gateway != null && !it.gateway!!.isAnyLocalAddress }
            .mapNotNull { it.gateway?.hostAddress }
            .toSet()
        val dns = lp.dnsServers.mapNotNull { it.hostAddress }.toSet()
        val prefixes = lp.linkAddresses.mapNotNull { la ->
            val a = la.address as? Inet6Address ?: return@mapNotNull null
            val b = a.address
            val ula = (b[0].toInt() and 0xFE) == 0xFC
            if (a.isLinkLocalAddress || a.isSiteLocalAddress || a.isLoopbackAddress || ula) return@mapNotNull null
            (0 until 8 step 2).joinToString(":") { i -> "%x".format(((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)) }
        }.toSet()
        if (gateways.isEmpty()) return null
        return Fingerprint(gateways, dns, prefixes, lp.domains ?: "")
    }

    fun list(context: Context): List<Trusted> =
        prefs(context).getStringSet(KEY, emptySet())!!.mapNotNull(::decode).sortedBy { it.name }

    fun add(context: Context, fp: Fingerprint): Trusted {
        val existing = list(context)
        val t = Trusted("Network ${existing.size + 1}", fp)
        save(context, existing + t)
        return t
    }

    fun remove(context: Context, name: String) = save(context, list(context).filter { it.name != name })

    /** The trusted network we're connected to, if any. */
    fun connectedTrusted(context: Context): Trusted? {
        val trusted = list(context)
        if (trusted.isEmpty()) return null
        val cur = current(context) ?: return null
        return trusted.firstOrNull { it.fp.matches(cur) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun save(context: Context, items: List<Trusted>) =
        prefs(context).edit().putStringSet(KEY, items.map(::encode).toSet()).apply()

    // name \t gateways \t dns \t prefixes \t domain  (lists comma-separated)
    private fun encode(t: Trusted) = listOf(
        t.name, t.fp.gateways.joinToString(","), t.fp.dns.joinToString(","),
        t.fp.v6Prefixes.joinToString(","), t.fp.domain,
    ).joinToString("\t")

    private fun decode(s: String): Trusted? {
        val p = s.split("\t")
        if (p.size != 5) return null
        fun set(x: String) = x.split(",").filter { it.isNotEmpty() }.toSet()
        return Trusted(p[0], Fingerprint(set(p[1]), set(p[2]), set(p[3]), p[4]))
    }
}
