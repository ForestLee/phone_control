package com.websocketpcm.control

import java.net.Inet4Address
import java.net.NetworkInterface

/** Detects this device's reachable IPv4 address (the recorder phone connects here). */
object NetUtil {

    /** Prefer tun0, then any other non-wlan0 interface, then wlan0. */
    fun getLocalIpAddress(): String {
        var tun0Ip = ""
        var otherIp = ""
        var wlan0Ip = ""
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        when (intf.name) {
                            "tun0" -> if (tun0Ip.isEmpty()) tun0Ip = ip
                            "wlan0" -> if (wlan0Ip.isEmpty()) wlan0Ip = ip
                            else -> if (otherIp.isEmpty()) otherIp = ip
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return tun0Ip.ifEmpty { otherIp.ifEmpty { wlan0Ip } }
    }
}
