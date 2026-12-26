package com.techgv.stash.core.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Online means the active network has internet that Android has validated (not a captive portal or a dead Wi-Fi). */
class AndroidConnectivity(context: Context) : Connectivity {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    override fun isOnline(): Boolean =
        activeNetworkHas(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    override fun isUnmetered(): Boolean = activeNetworkHas(
        NetworkCapabilities.NET_CAPABILITY_INTERNET,
        NetworkCapabilities.NET_CAPABILITY_VALIDATED,
        NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
    )

    private fun activeNetworkHas(vararg wanted: Int): Boolean = try {
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
        capabilities != null && wanted.all(capabilities::hasCapability)
    } catch (e: RuntimeException) {
        // Offline is the safe answer: a failed fetch then does not count toward the item's attempts (D20).
        false
    }
}
