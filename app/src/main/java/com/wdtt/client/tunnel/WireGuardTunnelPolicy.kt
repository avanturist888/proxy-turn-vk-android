package com.wdtt.client

internal data class WireGuardTunnelPlan(
    val addresses: List<String>,
    val dnsServers: List<String>,
    val allowedIps: String,
    val mtu: Int,
    val usesIpv6InTunnel: Boolean,
)

internal const val SYNTHETIC_IPV6_CAPTURE_ADDRESS = "fd00:7764:7474::2/128"
internal const val DEFAULT_FALLBACK_DNS = "1.1.1.1"
internal const val MIN_IPV4_WG_MTU = 576
// 1228 B IPv4 MTU = 1200 B UDP payload (exact RFC 9000 §14 QUIC minimum) + 28 B IPv4/UDP.
// Outer frame with WG (32) + DTLS CID (46) + RTP unified (40) + TURN (4) + IPv4/UDP (28)
// stays <= 1378 B over IPv4 (<= 1398 B over 464XLAT). Clients using larger QUIC Initial
// datagrams (e.g. Chromium 1250 B payload / 1278 B IP) fall back cleanly to TCP/HTTP2.
internal const val IPV4_WG_MTU_CAP = 1228
internal const val MIN_IPV6_WG_MTU = 1280

internal fun hasDefaultIpv4Route(allowedIps: String): Boolean =
    allowedIps.split(',').any { it.trim() == "0.0.0.0/0" }

internal fun hasDefaultIpv6Route(allowedIps: String): Boolean =
    allowedIps.split(',').any { it.trim() == "::/0" }

/**
 * Resolves interface addresses, DNS servers, AllowedIPs, and MTU for WireGuard GoBackend.
 *
 * In full-tunnel mode (`0.0.0.0/0` present with a single peer), wireguard-android's GoBackend
 * skips `VpnService.Builder.allowFamily(AF_INET6)` (kill-switch semantics), so Android blocks
 * IPv6 natively with instant ENETUNREACH and zero IPv6 leak. Adding a synthetic
 * `fd00:7764:7474::2/128` + `::/0` route on an IPv4-only server instead creates a silent IPv6
 * blackhole where apps hang waiting for TCP SYN timeouts.
 *
 * When IPv4 bypass exclusions split `0.0.0.0/0` into narrower prefixes (no `/0` route),
 * GoBackend would call `allowFamily(AF_INET6)` unless `::/0` is added; in that split-route
 * case synthetic IPv6 capture is retained and MTU stays >= 1280.
 *
 * For IPv4-only tunnels (no IPv6 address, route, or DNS), MTU is capped at 1228 bytes
 * (1200 B UDP payload — the RFC 9000 §14 QUIC minimum) so full frames stay <= 1378 B over
 * IPv4 (<= 1398 B over 464XLAT) after WireGuard + DTLS CID + RTP-obfs + TURN overhead.
 * Note: Chromium/Cronet uses 1250 B QUIC Initial payloads (1278 B IP) and falls back to TCP.
 */
internal fun buildWireGuardTunnelPlan(
    serverAddresses: List<Pair<String, Boolean>>,
    serverDnsServers: List<Pair<String, Boolean>>,
    serverMtu: Int?,
    baseAllowedIps: String,
): WireGuardTunnelPlan {
    val normalizedAllowedIps = baseAllowedIps.trim().ifEmpty { "0.0.0.0/0" }
    val serverHasIpv6 = serverAddresses.any { it.second }
    val hasV4Default = hasDefaultIpv4Route(normalizedAllowedIps)
    val needSyntheticIpv6 = !serverHasIpv6 && !hasV4Default
    val usesIpv6InTunnel = serverHasIpv6 || needSyntheticIpv6

    val addresses = buildList {
        addAll(serverAddresses.map { it.first })
        if (needSyntheticIpv6) {
            add(SYNTHETIC_IPV6_CAPTURE_ADDRESS)
        }
    }

    // Android VpnService.Builder implicitly enables AF_INET6 if any IPv6 DNS server is added.
    val filteredDns = if (usesIpv6InTunnel) {
        serverDnsServers.map { it.first }
    } else {
        serverDnsServers.filterNot { it.second }.map { it.first }
    }.filter { it.isNotBlank() }
    val dnsServers = filteredDns.ifEmpty { listOf(DEFAULT_FALLBACK_DNS) }

    val allowedIps = if (usesIpv6InTunnel && !hasDefaultIpv6Route(normalizedAllowedIps)) {
        "$normalizedAllowedIps, ::/0"
    } else {
        normalizedAllowedIps
    }

    val mtu = if (usesIpv6InTunnel) {
        (serverMtu ?: MIN_IPV6_WG_MTU).coerceAtLeast(MIN_IPV6_WG_MTU)
    } else {
        (serverMtu ?: IPV4_WG_MTU_CAP).coerceIn(MIN_IPV4_WG_MTU, IPV4_WG_MTU_CAP)
    }

    return WireGuardTunnelPlan(
        addresses = addresses,
        dnsServers = dnsServers,
        allowedIps = allowedIps,
        mtu = mtu,
        usesIpv6InTunnel = usesIpv6InTunnel,
    )
}
