package com.musicsync.app

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 局域网网络工具：获取非回环 IPv4 地址。
 */
object NetworkUtils {

    fun getLocalIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        // 优先将 wlan 接口排在前面
                        if (intf.name.startsWith("wlan", ignoreCase = true)) {
                            result.add(0, ip)
                        } else {
                            result.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.distinct()
    }
}
