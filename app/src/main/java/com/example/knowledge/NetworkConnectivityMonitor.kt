package com.example.knowledge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

/**
 * Checks real device internet connectivity via Android [ConnectivityManager].
 * Supports deterministic unit-test overrides via [testOverrideConnected].
 */
object NetworkConnectivityMonitor {

    @Volatile
    var testOverrideConnected: Boolean? = null

    fun isConnected(context: Context?): Boolean {
        testOverrideConnected?.let { return it }
        if (context == null) return false
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                hasInternet && (
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    )
            } else {
                hasInternet
            }
        } catch (_: Exception) {
            false
        }
    }
}
