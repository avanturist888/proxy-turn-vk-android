package com.wdtt.client

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class ChainDiagnosticsTest {
    private val healthy = ChainFacts(
        networkUp = true,
        dnsOk = true,
        selectedName = "Дом",
        selectedPeer = "entry.example.org",
        tunnel = ActiveTunnel("entry.example.org:56000", ready = true, socks = null),
        exitRttMs = 120,
    )

    private fun verdict(facts: ChainFacts) = ChainDiagnostics.evaluate(facts).verdict

    @Test
    fun fourVerdicts() {
        assertEquals(ChainVerdict.WORKING, verdict(healthy))
        assertEquals(ChainVerdict.ENTRY_DOWN, verdict(healthy.copy(exitRttMs = null)))
        assertEquals(ChainVerdict.NO_BASE_INTERNET, verdict(healthy.copy(networkUp = false, dnsOk = null, exitRttMs = null)))
        assertEquals(ChainVerdict.NO_BASE_INTERNET, verdict(healthy.copy(dnsOk = false, exitRttMs = null)))
        assertEquals(ChainVerdict.TUNNEL_STOPPED, verdict(healthy.copy(tunnel = null, exitRttMs = null)))
    }

    /** DNS базовой сети может быть закрыт — туннель для этого и нужен. */
    @Test
    fun workingExitOutweighsBaseNetworkSymptoms() {
        assertEquals(ChainVerdict.WORKING, verdict(healthy.copy(dnsOk = false)))
        assertEquals(ChainVerdict.WORKING, verdict(healthy.copy(networkUp = false, dnsOk = null)))
    }

    @Test
    fun stoppedTunnelWithoutNetworkBlamesNetwork() {
        assertEquals(
            ChainVerdict.NO_BASE_INTERNET,
            verdict(healthy.copy(networkUp = false, dnsOk = null, tunnel = null, exitRttMs = null)),
        )
    }

    @Test
    fun reportNamesProfileAndEntry() {
        val text = ChainDiagnostics.evaluate(healthy).asText()
        assertTrue(text, text.contains("«Дом» (entry.example.org)"))
        assertTrue(text, text.contains("Туннель и выход работают"))
        assertTrue(text, text.contains("120 мс"))
    }

    @Test
    fun switchedProfileWithOldTunnelIsVisible() {
        val report = ChainDiagnostics.evaluate(healthy.copy(selectedName = "Запасной", selectedPeer = "spare.example.org"))
        val step = report.steps[1]
        assertEquals(false, step.ok)
        assertTrue(step.detail, step.detail.contains("«Запасной» (spare.example.org)"))
        assertTrue(step.detail, step.detail.contains("работает через entry.example.org"))
    }

    @Test
    fun portAndCaseDifferencesAreNotAMismatch() {
        val report = ChainDiagnostics.evaluate(healthy.copy(selectedPeer = "Entry.Example.org:3478"))
        assertEquals(true, report.steps[1].ok)
    }

    @Test
    fun unfinishedConnectionIsNotReportedAsWorking() {
        val connecting = healthy.copy(tunnel = healthy.tunnel!!.copy(ready = false), exitRttMs = null)
        val report = ChainDiagnostics.evaluate(connecting)
        assertEquals(ChainVerdict.NOT_READY, report.verdict)
        assertEquals(listOf(null, null), report.steps.drop(1).map { it.ok })
        assertEquals("проверяется после завершения подключения", report.steps[2].detail)
        assertFalse(report.asText(), report.asText().contains("Вход недоступен"))
    }

    @Test
    fun unfinishedConnectionWithoutNetworkBlamesNetwork() {
        val connecting = healthy.copy(tunnel = healthy.tunnel!!.copy(ready = false), exitRttMs = null)
        assertEquals(ChainVerdict.NO_BASE_INTERNET, verdict(connecting.copy(networkUp = false, dnsOk = null)))
        assertEquals(ChainVerdict.NO_BASE_INTERNET, verdict(connecting.copy(dnsOk = false)))
    }

    @Test
    fun workingExitWithoutReadyConnectionIsNotWorking() {
        val facts = healthy.copy(tunnel = healthy.tunnel!!.copy(ready = false))
        assertEquals(ChainVerdict.NOT_READY, verdict(facts))
    }

    // ═══ Подключение сменилось во время проверки ═══

    private fun tunnel(generation: Long, ready: Boolean = true) =
        ActiveTunnel("entry$generation.example.org:56000", ready, socks = null, generation = generation)

    /** Проверяет цепочку, пока [states] сменяют друг друга при каждом обращении. */
    private fun collect(vararg states: ActiveTunnel?): Pair<ChainFacts, List<Long?>> = runBlocking {
        val queue = ArrayDeque(states.toList())
        val probed = mutableListOf<Long?>()
        val facts = ChainDiagnostics.collect(current = { queue.removeFirst() }) { active ->
            probed += active?.generation
            healthy.copy(selectedPeer = active?.peer.orEmpty(), tunnel = active, exitRttMs = active?.let { 50 })
        }
        assertTrue("лишние состояния", queue.isEmpty())
        facts to probed
    }

    @Test
    fun switchDuringProbeRestartsItOnNewConnection() {
        val (facts, probed) = collect(tunnel(1), tunnel(2), tunnel(2), tunnel(2))
        assertEquals(listOf<Long?>(1, 2), probed)
        assertEquals(2L, facts.tunnel?.generation)
        assertEquals(ChainVerdict.WORKING, verdict(facts))
    }

    @Test
    fun repeatedSwitchIsReportedInsteadOfSuccess() {
        val (facts, probed) = collect(tunnel(1), tunnel(2), tunnel(2), tunnel(3))
        assertEquals(listOf<Long?>(1, 2), probed)
        val report = ChainDiagnostics.evaluate(facts)
        assertEquals(ChainVerdict.CONNECTION_CHANGED, report.verdict)
        assertEquals(listOf(null, null), report.steps.drop(1).map { it.ok })
        assertFalse(report.asText(), report.asText().contains("50 мс"))
    }

    @Test
    fun stopDuringProbeIsNotSuccess() {
        val (facts, _) = collect(tunnel(1), null, null, null)
        assertEquals(ChainVerdict.TUNNEL_STOPPED, verdict(facts))
    }

    @Test
    fun readinessLostDuringProbeIsNotSuccess() {
        val (facts, _) = collect(tunnel(1), tunnel(1, ready = false))
        assertEquals(ChainVerdict.NOT_READY, verdict(facts))
    }

    // ═══ SOCKS5 ═══

    /** Мини-сервер SOCKS5; возвращает то, что прислал клиент после рукопожатия. */
    private fun withSocksServer(reply: Int, test: (Int, () -> String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            var seen = ""
            val worker = thread {
                runCatching {
                    server.accept().use { s ->
                        val input = DataInputStream(s.getInputStream())
                        val out = s.getOutputStream()
                        input.readUnsignedByte()
                        val method = ByteArray(input.readUnsignedByte()).also(input::readFully).last().toInt()
                        out.write(byteArrayOf(5, method.toByte()))
                        if (method == 2) {
                            input.readUnsignedByte()
                            val user = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                            val pass = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                            seen += "$user/$pass@"
                            out.write(byteArrayOf(1, 0))
                        }
                        input.readFully(ByteArray(4))
                        val host = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                        seen += "$host:${input.readUnsignedShort()}"
                        out.write(byteArrayOf(5, reply.toByte(), 0, 1, 127, 0, 0, 1, 0, 80, 'Z'.code.toByte()))
                    }
                }
            }
            test(server.localPort) { worker.join(5_000); seen }
        }
    }

    @Test
    fun socksConnectSendsNameAndLeavesStreamClean() = withSocksServer(reply = 0) { port, seen ->
        ChainDiagnostics.openViaSocks(SocksEndpoint(port, "user", "pass"), "exit.example.org", 443).use {
            assertEquals('Z'.code, it.getInputStream().read())
        }
        assertEquals("user/pass@exit.example.org:443", seen())
    }

    @Test
    fun socksRefusalIsAnError() = withSocksServer(reply = 5) { port, _ ->
        try {
            ChainDiagnostics.openViaSocks(SocksEndpoint(port), "exit.example.org", 443).close()
            fail("отказ SOCKS5 принят за соединение")
        } catch (_: IOException) {
        }
    }
}
