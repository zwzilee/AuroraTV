package com.example.auroratv

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Detects an unrelated active VPN so app launch does not silently replace the user's tunnel. */
internal object VpnNetworkPolicy {
    fun hasCompetingVpn(context: Context, appVpnRunning: Boolean): Boolean {
        if (appVpnRunning) return false
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(active) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
}
