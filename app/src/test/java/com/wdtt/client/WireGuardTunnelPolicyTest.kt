package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardTunnelPolicyTest {

    @Test
    fun ipv4MtuCapSatisfiesRfc9000Quic1200ByteUdpPayloadMinimum() {
        // IPv4 header (20 B) + UDP header (8 B) = 28 B.
        assertTrue(IPV4_WG_MTU_CAP - 28 >= 1200)
    }

    @Test
    fun ipv4OnlyFullTunnelOmitsSyntheticIpv6AndCapsMtuTo1228() {
        val plan = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("8.8.8.8" to false),
            serverMtu = 1280,
            baseAllowedIps = "0.0.0.0/0",
        )

        assertFalse(plan.usesIpv6InTunnel)
        assertEquals(listOf("10.66.0.2/32"), plan.addresses)
        assertEquals(listOf("8.8.8.8"), plan.dnsServers)
        assertEquals("0.0.0.0/0", plan.allowedIps)
        assertEquals(1228, plan.mtu)
    }

    @Test
    fun ipv4OnlyFullTunnelStripsIpv6DnsAndFallsBackToIpv4DnsWhenEmpty() {
        val mixed = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("2001:4860:4860::8888" to true, "8.8.8.8" to false),
            serverMtu = 1420,
            baseAllowedIps = "0.0.0.0/0",
        )
        assertEquals(listOf("8.8.8.8"), mixed.dnsServers)
        assertEquals(1228, mixed.mtu)

        val ipv6OnlyDns = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("2001:4860:4860::8888" to true),
            serverMtu = null,
            baseAllowedIps = "0.0.0.0/0",
        )
        assertEquals(listOf(DEFAULT_FALLBACK_DNS), ipv6OnlyDns.dnsServers)
        assertEquals(1228, ipv6OnlyDns.mtu)
    }

    @Test
    fun ipv4OnlyFullTunnelHonorsLowerServerMtuWithSafeFloor() {
        val lower = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = emptyList(),
            serverMtu = 1150,
            baseAllowedIps = "0.0.0.0/0",
        )
        assertEquals(1150, lower.mtu)
        assertEquals(listOf(DEFAULT_FALLBACK_DNS), lower.dnsServers)

        val tooLow = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("8.8.8.8" to false),
            serverMtu = 400,
            baseAllowedIps = "0.0.0.0/0",
        )
        assertEquals(MIN_IPV4_WG_MTU, tooLow.mtu)
    }

    @Test
    fun splitBypassRoutesKeepSyntheticIpv6CaptureAndMinimum1280Mtu() {
        val plan = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("8.8.8.8" to false),
            serverMtu = 1280,
            baseAllowedIps = "1.0.0.0/8, 2.0.0.0/7",
        )

        assertTrue(plan.usesIpv6InTunnel)
        assertEquals(listOf("10.66.0.2/32", SYNTHETIC_IPV6_CAPTURE_ADDRESS), plan.addresses)
        assertEquals("1.0.0.0/8, 2.0.0.0/7, ::/0", plan.allowedIps)
        assertEquals(1280, plan.mtu)
    }

    @Test
    fun dualStackServerConfigPreservesServerIpv6WithoutDuplicatingSyntheticAddress() {
        val plan = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false, "fd00:1::2/128" to true),
            serverDnsServers = listOf("8.8.8.8" to false, "2001:4860:4860::8888" to true),
            serverMtu = 1360,
            baseAllowedIps = "0.0.0.0/0",
        )

        assertTrue(plan.usesIpv6InTunnel)
        assertEquals(listOf("10.66.0.2/32", "fd00:1::2/128"), plan.addresses)
        assertEquals(listOf("8.8.8.8", "2001:4860:4860::8888"), plan.dnsServers)
        assertEquals("0.0.0.0/0, ::/0", plan.allowedIps)
        assertEquals(1360, plan.mtu)
    }

    @Test
    fun blankAllowedIpsDefaultsToIpv4FullTunnelAndDoesNotDuplicateIpv6Default() {
        val blank = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("8.8.8.8" to false),
            serverMtu = 1280,
            baseAllowedIps = "  ",
        )
        assertFalse(blank.usesIpv6InTunnel)
        assertEquals("0.0.0.0/0", blank.allowedIps)
        assertEquals(1228, blank.mtu)

        val alreadyHasV6 = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false, "fd00:1::2/128" to true),
            serverDnsServers = listOf("8.8.8.8" to false),
            serverMtu = 1200,
            baseAllowedIps = "0.0.0.0/0, ::/0",
        )
        assertEquals("0.0.0.0/0, ::/0", alreadyHasV6.allowedIps)
        assertEquals(1280, alreadyHasV6.mtu)
    }

    @Test
    fun connectionDiagnosticsSummaryIncludesUptimeAndWireGuardPlanWhenPresent() {
        val params = TunnelParams(
            peer = "198.51.100.10:3478",
            vkHashes = "",
            workersPerHash = 18,
            port = 9000,
            obfsMode = "unified",
            goDnsArg = "operator",
        )
        val plan = buildWireGuardTunnelPlan(
            serverAddresses = listOf("10.66.0.2/32" to false),
            serverDnsServers = listOf("8.8.8.8" to false),
            serverMtu = 1280,
            baseAllowedIps = "0.0.0.0/0",
        )
        val full = formatConnectionDiagnosticsSummary(
            params = params,
            liveWorkersCount = 18,
            teamsActive = true,
            uptime = "02:15:09",
            wgPlan = plan,
        )
        assertTrue(full.contains("Аптайм: 02:15:09"))
        assertTrue(full.contains("WireGuard: MTU=1228, IPv6=false, DNS=1"))

        val minimal = formatConnectionDiagnosticsSummary(
            params = params.copy(connectionMode = SettingsStore.CONNECTION_MODE_SOCKS),
            liveWorkersCount = 0,
            teamsActive = false,
            uptime = null,
            wgPlan = null,
        )
        assertFalse(minimal.contains("Аптайм:"))
        assertFalse(minimal.contains("WireGuard:"))
    }
}
