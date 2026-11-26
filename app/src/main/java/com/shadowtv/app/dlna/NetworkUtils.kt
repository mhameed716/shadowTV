package com.shadowtv.app.dlna

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    fun getLocalWifiIpAddress(context: Context): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            // Prefer wlan0 / wifi interface first
            val sorted = interfaces.sortedBy { iface ->
                when {
                    iface.name.startsWith("wlan", ignoreCase = true) -> 0
                    iface.name.startsWith("ap", ignoreCase = true) -> 1
                    else -> 2
                }
            }
            for (iface in sorted) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {
        }

        // Fallback via WifiManager
        return try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wifiManager?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xff,
                    ipInt shr 8 and 0xff,
                    ipInt shr 16 and 0xff,
                    ipInt shr 24 and 0xff
                )
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getWifiStatusDisplay(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val caps = if (activeNetwork != null) cm.getNetworkCapabilities(activeNetwork) else null
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val localIp = getLocalWifiIpAddress(context)
        if (!isWifi && localIp == null) {
            return "غير متصل بشبكة Wi-Fi (يرجى تشغيل Wi-Fi)"
        }

        val ssid = try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val rawSsid = wifiManager?.connectionInfo?.ssid
            if (!rawSsid.isNullOrBlank() && rawSsid != "<unknown ssid>" && rawSsid != "0x") {
                rawSsid
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }

        return when {
            ssid != null && localIp != null -> "الاتصال بشبكة Wi-Fi: $ssid ($localIp)"
            ssid != null -> "الاتصال بشبكة Wi-Fi: $ssid"
            localIp != null -> "متصل بشبكة Wi-Fi المحلية ($localIp)"
            else -> "متصل بشبكة Wi-Fi"
        }
    }
}
