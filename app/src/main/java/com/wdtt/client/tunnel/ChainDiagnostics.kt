package com.wdtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Работающее подключение глазами диагностики. [socks] — null в режимах VPN,
 * [generation] меняется с каждым запуском и остановкой.
 */
data class ActiveTunnel(val peer: String, val ready: Boolean, val socks: SocksEndpoint?, val generation: Long = 0)

data class SocksEndpoint(val port: Int, val username: String = "", val password: String = "")

/** Итог проверки цепочки: что именно не работает и что с этим делать. */
enum class ChainVerdict(val title: String, val advice: String) {
    WORKING(
        "Туннель и выход работают",
        "Проблема на стороне конкретного приложения или сайта — перезапустите его или проверьте исключения.",
    ),
    ENTRY_DOWN(
        "Вход недоступен",
        "Сеть есть, но через этот вход интернет не открывается — попробуйте запасной профиль.",
    ),
    NO_BASE_INTERNET(
        "Нет интернета в базовой сети",
        "Проверьте Wi-Fi или мобильный интернет; в гостевой сети может понадобиться вход через браузер.",
    ),
    NOT_READY(
        "Подключение ещё не завершено",
        "Дождитесь подключения и повторите проверку.",
    ),
    CONNECTION_CHANGED(
        "Подключение изменилось во время проверки",
        "Повторите проверку: собранные данные относятся к прежнему подключению.",
    ),
    TUNNEL_STOPPED(
        "Туннель не запущен",
        "Нажмите «Подключить» и повторите проверку.",
    ),
}

/** Собранные факты; null — звено не проверялось. */
data class ChainFacts(
    val networkUp: Boolean,
    val dnsOk: Boolean?,
    val selectedName: String,
    val selectedPeer: String,
    val tunnel: ActiveTunnel?,
    val exitRttMs: Long?,
    /** Подключение сменилось, пока шли проверки: выводов о нём сделать нельзя. */
    val connectionChanged: Boolean = false,
)

data class ChainStep(val title: String, val ok: Boolean?, val detail: String)

data class ChainReport(val verdict: ChainVerdict, val steps: List<ChainStep>) {
    fun asText(): String = buildString {
        append("[ДИАГНОСТИКА] ${verdict.title}. ${verdict.advice}")
        steps.forEach { step ->
            val mark = when (step.ok) {
                true -> "✓"
                false -> "✗"
                null -> "–"
            }
            append("\n$mark ${step.title}: ${step.detail}")
        }
    }
}

object ChainDiagnostics {
    /** Имена, а не адреса: заодно проверяется DNS внутри туннеля. */
    private val EXIT_HOSTS = listOf("one.one.one.one", "dns.google")
    /** Без этого имени туннель не получит TURN-креды. */
    private const val BASE_DNS_HOST = "login.vk.ru"
    private const val STEP_TIMEOUT_MS = 8_000L
    private const val SOCKET_TIMEOUT_MS = 4_000

    /**
     * Работающий выход доказывает всю цепочку, поэтому он важнее остальных признаков, —
     * но только если подключение готово и осталось тем же.
     */
    internal fun evaluate(facts: ChainFacts): ChainReport {
        val tunnel = facts.tunnel
        val verdict = when {
            facts.connectionChanged -> ChainVerdict.CONNECTION_CHANGED
            tunnel != null && facts.exitRttMs != null ->
                if (tunnel.ready) ChainVerdict.WORKING else ChainVerdict.NOT_READY
            !facts.networkUp || facts.dnsOk == false -> ChainVerdict.NO_BASE_INTERNET
            tunnel == null -> ChainVerdict.TUNNEL_STOPPED
            !tunnel.ready -> ChainVerdict.NOT_READY
            else -> ChainVerdict.ENTRY_DOWN
        }
        return ChainReport(verdict, listOf(networkStep(facts), entryStep(facts), exitStep(facts)))
    }

    private fun networkStep(facts: ChainFacts) = ChainStep(
        "Сеть устройства",
        facts.networkUp && facts.dnsOk != false,
        when {
            !facts.networkUp -> "нет подключения"
            facts.dnsOk == false -> "подключена, но DNS не отвечает"
            facts.dnsOk == true -> "подключена, DNS отвечает"
            else -> "подключена"
        },
    )

    private fun entryStep(facts: ChainFacts): ChainStep {
        val selected = failoverEntryLabel(facts.selectedName, facts.selectedPeer)
        if (facts.connectionChanged) return ChainStep("Профиль и вход", null, "выбран $selected, подключение сменилось")
        val tunnel = facts.tunnel
            ?: return ChainStep("Профиль и вход", null, "выбран $selected, туннель не запущен")
        val runningHost = PeerAddress.host(tunnel.peer)
        // Выбранный профиль мог смениться, а туннель — остаться на прежнем входе.
        if (!runningHost.equals(PeerAddress.host(facts.selectedPeer), ignoreCase = true)) {
            return ChainStep(
                "Профиль и вход",
                false,
                "выбран $selected, но туннель работает через $runningHost — переподключитесь",
            )
        }
        return if (tunnel.ready) ChainStep("Профиль и вход", true, "работает $selected")
        else ChainStep("Профиль и вход", null, "$selected — подключение ещё не завершено")
    }

    private fun exitStep(facts: ChainFacts) = when {
        facts.connectionChanged -> ChainStep("Выход в интернет", null, "проверялся через прежнее подключение")
        facts.tunnel == null -> ChainStep("Выход в интернет", null, "проверяется при работающем туннеле")
        facts.exitRttMs != null -> ChainStep("Выход в интернет", true, "защищённое соединение за ${facts.exitRttMs} мс")
        !facts.tunnel.ready -> ChainStep("Выход в интернет", null, "проверяется после завершения подключения")
        else -> ChainStep("Выход в интернет", false, "за входом интернет не отвечает")
    }

    suspend fun run(context: Context): ChainReport {
        val appContext = context.applicationContext
        val settings = SettingsStore(appContext)
        val facts = collect(TunnelManager::activeTunnel) { tunnel ->
            val base = NetworkDns.underlyingNetwork(appContext)
            val dnsOk = base?.let { network ->
                bounded { network.getAllByName(BASE_DNS_HOST).isNotEmpty() } ?: false
            }
            val exitRttMs = tunnel?.let { probeExit(appContext, it) }
            ChainFacts(
                networkUp = base != null,
                dnsOk = dnsOk,
                // Выбор читается после проверок: к выводу он должен быть свежим.
                selectedName = settings.currentProfileName.first(),
                selectedPeer = settings.peer.first(),
                tunnel = tunnel,
                exitRttMs = exitRttMs,
            )
        }
        return evaluate(facts).also { TunnelManager.addDiagnosticsLog(it.asText(), it.verdict != ChainVerdict.WORKING) }
    }

    /**
     * Проверки занимают секунды, за это время подключение могло смениться. Тогда они
     * повторяются один раз, а если не помогло — результат честно помечается.
     */
    internal suspend fun collect(
        current: () -> ActiveTunnel?,
        probe: suspend (ActiveTunnel?) -> ChainFacts,
    ): ChainFacts {
        lateinit var facts: ChainFacts
        repeat(2) {
            val before = current()
            facts = probe(before)
            val after = current()
            // Готовность берётся последняя: в начале проверки подключение могло быть живо.
            if (before?.generation == after?.generation) return facts.copy(tunnel = after)
        }
        return facts.copy(connectionChanged = true)
    }

    private suspend fun probeExit(context: Context, tunnel: ActiveTunnel): Long? {
        val open: (String) -> Socket = tunnel.socks?.let { socks -> { host: String -> openViaSocks(socks, host, 443) } }
            ?: vpnNetwork(context)?.let { vpn -> { host: String -> openViaNetwork(vpn, host) } }
            ?: return null
        return EXIT_HOSTS.firstNotNullOfOrNull { host ->
            bounded {
                val started = System.nanoTime()
                open(host).use { tlsHandshake(it, host) }
                (System.nanoTime() - started) / 1_000_000
            }
        }
    }

    /** Привязка к сети VPN обязательна: сокеты самого приложения иначе идут мимо туннеля. */
    private fun vpnNetwork(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun openViaNetwork(network: Network, host: String): Socket {
        val addresses = network.getAllByName(host)
        val address = addresses.firstOrNull { it is Inet4Address } ?: addresses.first()
        return connected(network.socketFactory.createSocket()) {
            it.connect(InetSocketAddress(address, 443), SOCKET_TIMEOUT_MS)
        }
    }

    /** SOCKS5 CONNECT по имени: разрешает его туннель. */
    internal fun openViaSocks(socks: SocksEndpoint, host: String, port: Int): Socket = connected(Socket()) { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", socks.port), SOCKET_TIMEOUT_MS)
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val withAuth = socks.username.isNotEmpty()
        output.write(byteArrayOf(5, 1, if (withAuth) 2 else 0))
        if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != (if (withAuth) 2 else 0)) {
            throw IOException("SOCKS5: способ входа не принят")
        }
        if (withAuth) {
            val user = socks.username.toByteArray()
            val password = socks.password.toByteArray()
            output.write(byteArrayOf(1, user.size.toByte()) + user + password.size.toByte() + password)
            input.readUnsignedByte()
            if (input.readUnsignedByte() != 0) throw IOException("SOCKS5: вход отклонён")
        }
        val name = host.toByteArray()
        output.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf((port shr 8).toByte(), port.toByte()))
        input.readUnsignedByte()
        if (input.readUnsignedByte() != 0) throw IOException("SOCKS5: соединение не установлено")
        input.readUnsignedByte()
        val boundAddressSize = when (input.readUnsignedByte()) {
            1 -> 4
            4 -> 16
            else -> input.readUnsignedByte()
        }
        input.readFully(ByteArray(boundAddressSize + 2))
    }

    private inline fun connected(socket: Socket, connect: (Socket) -> Unit): Socket = try {
        connect(socket)
        socket
    } catch (e: Exception) {
        socket.close()
        throw e
    }

    /** Рукопожатие с проверкой сертификата: открытый порт сам по себе выход не доказывает. */
    private fun tlsHandshake(plain: Socket, host: String) {
        plain.soTimeout = SOCKET_TIMEOUT_MS
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        (factory.createSocket(plain, host, 443, true) as SSLSocket).use { tls ->
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
        }
    }

    /** DNS-запрос прервать нельзя, поэтому по истечении срока его просто не ждём. */
    private suspend fun <T : Any> bounded(block: () -> T): T? {
        val job = CoroutineScope(Dispatchers.IO).async { runCatching(block).getOrNull() }
        return withTimeoutOrNull(STEP_TIMEOUT_MS) { job.await() }
    }
}
