package com.wdtt.client

import android.content.Context
import android.net.VpnService
import android.util.Log
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

class WireGuardHelper(context: Context) {
    private val appContext = context.applicationContext
    private val backend = (appContext as WdttApplication).getBackend(context)

    companion object {
        private const val EMPTY_WHITELIST_MESSAGE = "В режиме БС выберите хотя бы одно приложение"
        private val wgMutex = Mutex()
        private var sharedTunnel: WgTunnel? = null
        private var disabledByEmptyWhitelist = false
        private var retiringOwner: VpnService? = null
        @Volatile
        private var lastAppliedPlan: WireGuardTunnelPlan? = null

        internal fun lastAppliedTunnelPlan(): WireGuardTunnelPlan? = lastAppliedPlan
    }

    class WgTunnel : Tunnel {
        override fun getName() = "wdtt"
        override fun onStateChange(newState: Tunnel.State) {}
    }

    enum class WatchdogState {
        UP,
        DOWN,
        DISABLED_BY_EMPTY_WHITELIST
    }

    suspend fun startTunnel(configString: String) = wgMutex.withLock {
        startTunnelLocked(configString)
    }

    private suspend fun startTunnelLocked(configString: String) = withContext(Dispatchers.IO) {
        try {
            if (VpnService.prepare(appContext) != null) {
                throw IllegalStateException("VPN-разрешение не выдано")
            }

            ensureGoBackendServiceStarted()

            val parsedConfig = Config.parse(ByteArrayInputStream(configString.toByteArray(Charsets.UTF_8)))
            val firstPeer = parsedConfig.peers.firstOrNull()
                ?: throw IllegalStateException("WireGuard config has no peer")

            // Only transport sockets bypass VPN; application UIDs are captured.
            val settingsStore = SettingsStore(appContext)
            settingsStore.migrateLegacyWhitelistMode()
            val allowDirect = settingsStore.allowDirectBypass.first()
            val appFilterIncluded: Set<String>
            val appFilterExcluded: Set<String>
            if (!allowDirect) {
                Log.w("WG", "FORCE_FULL_TUNNEL: игнорирую фильтр приложений — весь трафик через туннель")
                // Transport is protected per socket; no application UID bypass.
                appFilterIncluded = emptySet()
                appFilterExcluded = emptySet()
            } else {
                val savedExcluded = settingsStore.excludedApps.first()
                val isWhitelist = settingsStore.isWhitelist.first()
                val userSelected = savedExcluded.split(",").filter { it.isNotEmpty() }.toSet()

                if (isWhitelist) {
                    val installedIncluded = userSelected
                        .filter { it.isInstalledPackage() }
                        .toSet()
                    if (installedIncluded.isEmpty()) {
                        throw IllegalStateException(EMPTY_WHITELIST_MESSAGE)
                    }
                    appFilterIncluded = installedIncluded + appContext.packageName
                    appFilterExcluded = emptySet()
                } else {
                    appFilterIncluded = emptySet()
                    appFilterExcluded = userSelected.filter {
                        it != appContext.packageName && it.isInstalledPackage()
                    }.toSet()
                }
            }

            val baseAllowedIps: String
            val bypassExcludeCount: Int
            if (!allowDirect) {
                Log.w("WG", "FORCE_FULL_TUNNEL: игнорирую bypass routes — 0.0.0.0/0")
                baseAllowedIps = "0.0.0.0/0"
                BypassRoutes.noteAppliedAllowedIps(baseAllowedIps)
                bypassExcludeCount = 0
            } else {
                val bypassRaw = settingsStore.bypassRoutes.first()
                val bypass = BypassRoutes.buildAllowedIps(bypassRaw, appContext)
                if (bypass.unresolved.isNotEmpty()) {
                    Log.w("WG", "Bypass unresolved: ${bypass.unresolved.joinToString()}")
                }
                if (bypass.truncated) {
                    Log.w("WG", "Bypass AllowedIPs truncated (excludes=${bypass.excludeCount})")
                }
                baseAllowedIps = bypass.allowedIps
                BypassRoutes.noteAppliedAllowedIps(bypass.allowedIps)
                bypassExcludeCount = bypass.excludeCount
            }

            fun buildFinalConfig(allowedIpsInput: String): Pair<Config, WireGuardTunnelPlan> {
                val plan = buildWireGuardTunnelPlan(
                    serverAddresses = parsedConfig.`interface`.addresses.map {
                        it.toString() to (it.address is java.net.Inet6Address)
                    },
                    serverDnsServers = parsedConfig.`interface`.dnsServers.mapNotNull { addr ->
                        addr.hostAddress?.let { it to (addr is java.net.Inet6Address) }
                    },
                    serverMtu = if (parsedConfig.`interface`.mtu.isPresent) parsedConfig.`interface`.mtu.get() else null,
                    baseAllowedIps = allowedIpsInput,
                )
                val ifaceBuilder = Interface.Builder()
                    .parseAddresses(plan.addresses.joinToString(", "))
                    .parseDnsServers(plan.dnsServers.joinToString(", "))
                    .parseMtu(plan.mtu.toString())
                    .parsePrivateKey(parsedConfig.`interface`.keyPair.privateKey.toBase64())
                if (parsedConfig.`interface`.listenPort.isPresent) {
                    ifaceBuilder.parseListenPort(parsedConfig.`interface`.listenPort.get().toString())
                }
                if (appFilterIncluded.isNotEmpty()) {
                    ifaceBuilder.includeApplications(appFilterIncluded)
                } else if (appFilterExcluded.isNotEmpty()) {
                    ifaceBuilder.excludeApplications(appFilterExcluded)
                }
                val peerBuilder = Peer.Builder()
                    .parsePublicKey(firstPeer.publicKey.toBase64())
                    .parseAllowedIPs(plan.allowedIps)
                if (firstPeer.preSharedKey.isPresent) {
                    peerBuilder.parsePreSharedKey(firstPeer.preSharedKey.get().toBase64())
                }
                if (firstPeer.endpoint.isPresent) {
                    peerBuilder.parseEndpoint(firstPeer.endpoint.get().toString())
                }
                if (firstPeer.persistentKeepalive.isPresent) {
                    peerBuilder.parsePersistentKeepalive(firstPeer.persistentKeepalive.get().toString())
                }
                val cfg = Config.Builder()
                    .setInterface(ifaceBuilder.build())
                    .addPeer(peerBuilder.build())
                    .build()
                return cfg to plan
            }

            var (finalConfig, appliedPlan) = buildFinalConfig(baseAllowedIps)

            disabledByEmptyWhitelist = false
            stopSharedTunnel("previous tunnel before restart")
            // GoBackend stops its VpnService when a tunnel goes down.
            ensureGoBackendServiceStarted()
            val nextTunnel = WgTunnel()
            try {
                setTunnelUpWithRetry(nextTunnel, finalConfig)
            } catch (e: Exception) {
                // Binder ~1MB: слишком длинный AllowedIPs после вычитания → полный туннель.
                if (bypassExcludeCount > 0 && e.isTransactionTooLarge()) {
                    Log.w("WG", "Bypass AllowedIPs too large for Binder, falling back to 0.0.0.0/0")
                    BypassRoutes.noteAppliedAllowedIps("0.0.0.0/0")
                    val fallback = buildFinalConfig("0.0.0.0/0")
                    finalConfig = fallback.first
                    appliedPlan = fallback.second
                    setTunnelUpWithRetry(nextTunnel, finalConfig)
                } else {
                    throw e
                }
            }
            sharedTunnel = nextTunnel
            lastAppliedPlan = appliedPlan
            BypassRoutes.stopAutoRefresh()
            if (allowDirect) BypassRoutes.startAutoRefresh(TunnelManager.scope, appContext) {
                TunnelManager.addNetworkLog("[ОБХОД] IP доменов изменились — обновляю маршруты VPN")
                TunnelManager.reloadWireGuard()
            }
            Log.i(
                "WG",
                "WireGuard tunnel started successfully (mtu=${appliedPlan.mtu}, ipv6=${appliedPlan.usesIpv6InTunnel}, dns=${appliedPlan.dnsServers.size})"
            )
        } catch (e: Exception) {
            if (e.isEmptyWhitelistFailure()) {
                throw e
            }
            val detailed = "WireGuard start failed: ${e.readableMessage()}; ${configString.describeWireGuardConfig()}"
            Log.e("WG", detailed)
            e.printStackTrace()
            throw IllegalStateException(detailed, e)
        }
    }

    suspend fun reloadTunnel(configString: String) = wgMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                startTunnelLocked(configString)
                Log.d("WG", "WireGuard tunnel reloaded for new exceptions")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isEmptyWhitelistFailure()) {
                    stopSharedTunnel("empty whitelist")
                    disabledByEmptyWhitelist = true
                    Log.d("WG", "WireGuard tunnel disabled for empty whitelist")
                } else {
                    Log.e("WG", "Failed to reload WireGuard: ${e.readableMessage()}")
                }
            }
        }
    }

    suspend fun watchdogState(): WatchdogState = wgMutex.withLock {
        when {
            disabledByEmptyWhitelist -> WatchdogState.DISABLED_BY_EMPTY_WHITELIST
            isSharedTunnelUpLocked() -> WatchdogState.UP
            else -> WatchdogState.DOWN
        }
    }

    suspend fun stopTunnel() = wgMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                BypassRoutes.stopAutoRefresh()
                sharedTunnel?.let {
                    setTunnelDownAndAwaitOwner(it)
                    sharedTunnel = null
                    Log.d("WG", "WireGuard tunnel stopped")
                }
                lastAppliedPlan = null
                disabledByEmptyWhitelist = false
            } catch (e: Exception) {
                Log.e("WG", "Failed to stop WireGuard: ${e.readableMessage()}")
                throw e
            }
        }
    }

    private suspend fun ensureGoBackendServiceStarted() {
        awaitRetiringOwner()
        withContext(Dispatchers.Main) {
            runCatching {
                val intent = AlwaysOnVpnService.warmupIntent(appContext)
                appContext.startService(intent)
            }.onFailure {
                Log.w("WG", "GoBackend service warmup failed: ${it.readableMessage()}")
            }
        }
        repeat(40) {
            if (TransportSocketProtector.name() != null) return
            delay(50)
        }
        check(TransportSocketProtector.name() != null) { "Transport protector unavailable" }
    }

    private suspend fun stopSharedTunnel(reason: String) {
        sharedTunnel?.let { existingTunnel ->
            try {
                setTunnelDownAndAwaitOwner(existingTunnel)
            } catch (e: Exception) {
                Log.w("WG", "Failed to stop tunnel for $reason: ${e.readableMessage()}")
                throw e
            }
            sharedTunnel = null
            lastAppliedPlan = null
        }
    }

    private suspend fun awaitRetiringOwner() {
        val previous = retiringOwner ?: return
        TransportSocketProtector.awaitOwnerReleased(previous)
        retiringOwner = null
    }

    private suspend fun setTunnelDownAndAwaitOwner(tunnel: WgTunnel) {
        awaitRetiringOwner()
        val wasUp = backend.getState(tunnel) == Tunnel.State.UP
        if (wasUp) {
            retiringOwner = checkNotNull(TransportSocketProtector.ownerIdentity()) {
                "Cannot stop active VPN without its service owner"
            }
        }
        backend.setState(tunnel, Tunnel.State.DOWN, null)
        awaitRetiringOwner()
    }

    private suspend fun setTunnelUpWithRetry(nextTunnel: WgTunnel, finalConfig: Config) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                backend.setState(nextTunnel, Tunnel.State.UP, finalConfig)
                return
            } catch (e: Exception) {
                lastError = e
                Log.w("WG", "WireGuard UP attempt ${attempt + 1}/3 failed: ${e.readableMessage()}")
                setTunnelDownAndAwaitOwner(nextTunnel)
                ensureGoBackendServiceStarted()
                delay(250L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("WireGuard UP failed")
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }

    private fun Throwable.isEmptyWhitelistFailure(): Boolean {
        return message?.contains(EMPTY_WHITELIST_MESSAGE) == true
    }

    private fun Throwable.isTransactionTooLarge(): Boolean {
        var cur: Throwable? = this
        while (cur != null) {
            if (cur is android.os.TransactionTooLargeException) return true
            if (cur.message?.contains("TransactionTooLargeException", ignoreCase = true) == true) return true
            cur = cur.cause
        }
        return false
    }

    private fun isSharedTunnelUpLocked(): Boolean {
        val current = sharedTunnel ?: return false
        return try {
            backend.getState(current) == Tunnel.State.UP
        } catch (e: Exception) {
            false
        }
    }

    private fun String.isInstalledPackage(): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo(this, 0)
            true
        }.getOrDefault(false)
    }

    private fun String.describeWireGuardConfig(): String {
        val lines = lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val hasInterface = lines.any { it.equals("[Interface]", ignoreCase = true) }
        val hasPeer = lines.any { it.equals("[Peer]", ignoreCase = true) }
        val hasPrivateKey = lines.any { it.startsWith("PrivateKey", ignoreCase = true) }
        val hasPublicKey = lines.any { it.startsWith("PublicKey", ignoreCase = true) }
        val hasAddress = lines.any { it.startsWith("Address", ignoreCase = true) }
        val endpoint = lines.firstOrNull { it.startsWith("Endpoint", ignoreCase = true) }
            ?.substringAfter("=", "")
            ?.trim()
            ?.take(80)
            ?: "none"
        return "config lines=${lines.size}, interface=$hasInterface, peer=$hasPeer, privateKey=$hasPrivateKey, publicKey=$hasPublicKey, address=$hasAddress, endpoint=$endpoint"
    }
}
