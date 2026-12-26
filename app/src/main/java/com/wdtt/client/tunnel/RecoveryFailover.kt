package com.wdtt.client

/** Почему автовосстановление ушло с входа. Потеря сети устройства сюда не входит: вход не виноват. */
enum class FailoverReason(val text: String) {
    NOT_CONNECTED_IN_TIME("не подключился за отведённое время"),
    ATTEMPT_FAILED("подключение завершилось ошибкой"),
    RECONNECT_STUCK("переподключение затянулось"),
    EXIT_LOST("пропал выход в интернет"),
}

/** Вход для журнала: имя профиля и хост, чтобы было видно, куда на самом деле идёт подключение. */
fun failoverEntryLabel(profileName: String, peer: String): String {
    val host = PeerAddress.host(peer).ifBlank { "адрес не задан" }
    return if (profileName.isBlank()) host else "«${profileName.trim()}» ($host)"
}

/** Профиль, на который есть смысл переключаться: без адреса или пароля подключение невозможно. */
fun isRecoveryCandidate(profile: ConnectionProfile): Boolean =
    profile.peer.isNotBlank() && profile.password.isNotBlank()

/** Запоминает отказ входа и объясняет им следующее переключение. */
class FailoverTrace {
    private var failed: Pair<String, FailoverReason>? = null

    fun onFailed(entry: String, reason: FailoverReason) {
        failed = entry to reason
    }

    /** Попытка на [entry]; строка журнала, если это переключение с другого входа. */
    fun onAttempt(entry: String): String? {
        val (from, reason) = failed ?: return null
        failed = null
        if (from == entry) return null
        return "[РЕЗЕРВ] $from: ${reason.text} → переключаюсь на $entry"
    }

    fun reset() {
        failed = null
    }
}
