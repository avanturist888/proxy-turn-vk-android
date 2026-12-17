package com.wdtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * DNS, который выдаёт текущая сеть: мобильный оператор или роутер Wi-Fi.
 *
 * Берём у реальной (не-VPN) сети: у сети с VPN-транспортом свой DNS туннеля.
 * В форке с full-tunnel Go-клиент ходит к этим адресам напрямую через
 * защищённые сокеты (WDTT_PROTECT_SOCKET / transportControl).
 */
object NetworkDns {

    fun current(context: Context): List<String> {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = underlyingNetwork(cm) ?: return emptyList()
        val servers = runCatching { cm.getLinkProperties(network)?.dnsServers }.getOrNull().orEmpty()
        return servers
            .filter { !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isLinkLocalAddress }
            // IPv4 вперёд: IPv6-маршрута до DNS оператора может не быть.
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .mapNotNull { addr ->
                when (addr) {
                    is Inet4Address -> addr.hostAddress
                    is Inet6Address -> addr.hostAddress?.substringBefore('%')
                    else -> null
                }
            }
            .distinct()
    }

    /** Возвращает активную реальную (не-VPN, не приостановленную) сеть для привязки DNS-проб. */
    fun underlyingNetwork(context: Context): Network? {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        return underlyingNetwork(cm)
    }

    /** Проверяет, активен ли сейчас системный VPN-транспорт. */
    fun isVpnActive(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = runCatching { cm.activeNetwork }.getOrNull() ?: return false
        val caps = runCatching { cm.getNetworkCapabilities(active) }.getOrNull() ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun isUsableUnderlying(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        ) return false
        return true
    }

    private fun transportRank(caps: NetworkCapabilities): Int = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
        else -> 0
    }

    private fun underlyingNetwork(cm: ConnectivityManager): Network? {
        runCatching { cm.activeNetwork }.getOrNull()?.let { active ->
            val caps = runCatching { cm.getNetworkCapabilities(active) }.getOrNull()
            if (isUsableUnderlying(caps)) return active
        }
        @Suppress("DEPRECATION")
        val networks = runCatching { cm.allNetworks }.getOrNull().orEmpty()
        val candidates = networks.mapNotNull { n ->
            val caps = runCatching { cm.getNetworkCapabilities(n) }.getOrNull()
            if (!isUsableUnderlying(caps)) return@mapNotNull null
            n to caps!!
        }
        return candidates.sortedWith(
            compareByDescending<Pair<Network, NetworkCapabilities>> {
                it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.thenByDescending { transportRank(it.second) }
        ).firstOrNull()?.first
    }
}
