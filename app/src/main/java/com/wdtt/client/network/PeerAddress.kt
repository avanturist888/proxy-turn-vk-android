package com.wdtt.client

object PeerAddress {
    /** Порт указан и пригоден: цифры в диапазоне 1..65535. */
    fun hasExplicitPort(peer: String): Boolean = port(peer) != null

    /** Адрес без порта и без скобок IPv6; негодный порт (`:abc`, `:0`) тоже отбрасывается. */
    fun host(peer: String): String = split(peer).first

    fun port(peer: String): Int? = split(peer).second
        ?.takeIf { part -> part.isNotEmpty() && part.all { it in '0'..'9' } }
        ?.toIntOrNull()
        ?.takeIf { it in 1..65535 }

    fun ensurePort(peer: String, defaultPort: Int): String =
        withPort(peer, port(peer) ?: defaultPort)

    /** В отличие от [ensurePort] — всегда заменяет порт на [newPort], даже если он уже был указан. */
    fun withPort(peer: String, newPort: Int): String {
        val host = host(peer)
        return if (host.isEmpty()) host else "${bracketed(host)}:$newPort"
    }

    fun httpEndpoint(peer: String, defaultPort: Int): String =
        "${bracketed(host(peer))}:${port(peer) ?: defaultPort}"

    /** Хост и непроверенный текст порта; null — порта в адресе нет. */
    private fun split(peer: String): Pair<String, String?> {
        val trimmed = peer.trim()
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close == -1) return trimmed to null
            val suffix = trimmed.substring(close + 1)
            return trimmed.substring(1, close) to
                (if (suffix.startsWith(":")) suffix.substring(1) else null)
        }
        val colon = trimmed.lastIndexOf(':')
        // Несколько двоеточий без скобок — IPv6: последняя группа — часть адреса, а не порт.
        if (colon <= 0 || isIpv6(trimmed)) return trimmed to null
        return trimmed.substring(0, colon) to trimmed.substring(colon + 1)
    }

    private fun isIpv6(host: String): Boolean = host.indexOf(':') != host.lastIndexOf(':')

    private fun bracketed(host: String): String =
        if (isIpv6(host) && !host.startsWith("[")) "[$host]" else host
}

/** Адрес без порта и порты активного подключения после применения профиля. */
internal data class ProfileConnectionPorts(
    val peer: String,
    val manualPortsEnabled: Boolean,
    val serverDtlsPort: Int,
)

/**
 * Явный порт в [peer] профиля главнее сохранённых настроек: он становится портом
 * DTLS, а ручные порты включаются, только если есть что-то нестандартное.
 * Без порта (или с невалидным) действуют прежние настройки; нестандартный [listenPort]
 * всё равно включает ручные порты, но не оживляет выключенный [serverDtlsPort].
 *
 * [customExtraPorts] — у пользователя свои порты raw/direct: при включённых
 * ручных портах выключать их нельзя, иначе эти порты молча перестанут действовать.
 */
internal fun resolveProfileConnectionPorts(
    peer: String,
    listenPort: Int,
    manualPortsEnabled: Boolean,
    serverDtlsPort: Int,
    serverWgPort: Int,
    customExtraPorts: Boolean = false,
): ProfileConnectionPorts {
    val host = PeerAddress.host(peer)
    val embeddedPort = PeerAddress.port(peer)
    if (embeddedPort == null) {
        val effectiveManual = manualPortsEnabled || listenPort != 9000
        return ProfileConnectionPorts(
            peer = host,
            manualPortsEnabled = effectiveManual,
            serverDtlsPort = if (effectiveManual && !manualPortsEnabled) 56000 else serverDtlsPort,
        )
    }
    return ProfileConnectionPorts(
        peer = host,
        manualPortsEnabled = embeddedPort != 56000 || serverWgPort != 56001 || listenPort != 9000 ||
            (manualPortsEnabled && customExtraPorts),
        serverDtlsPort = embeddedPort,
    )
}
