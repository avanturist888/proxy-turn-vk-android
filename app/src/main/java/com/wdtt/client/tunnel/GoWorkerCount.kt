package com.wdtt.client

/** Размер группы Go-клиента (go_client/group.go: workersPerGroup = 9). */
private const val WORKERS_PER_GO_GROUP = 9

/**
 * Общее число воркеров для флага -n Go-клиента.
 *
 * configuredWorkers — уже общее число потоков (ползунок «Мощность» и поле
 * «Потоки» в профиле задают суммарное число воркеров в диапазоне
 * 9..maxAnonymousWorkers(hashCount), а Go распределяет группы по 9 воркеров
 * по хешам round-robin).
 *
 * Кламп общий: аккаунт VK — VK_ACCOUNT_MAX_WORKERS (квота TURN relay на
 * сессию), аноним — maxAnonymousWorkers(hashCount). В анонимном режиме
 * дополнительно зеркалируем кламп go_client/main.go (не меньше 9 и кратно 9),
 * чтобы число в логе совпадало с реально запускаемым Go-клиентом.
 */
internal fun resolveGoWorkerCount(configuredWorkers: Int, hashCount: Int, accountMode: Boolean): Int {
    val hashes = hashCount.coerceIn(1, SettingsStore.MAX_VK_HASHES)
    val maxWorkers = if (accountMode) {
        SettingsStore.VK_ACCOUNT_MAX_WORKERS
    } else {
        SettingsStore.maxAnonymousWorkers(hashes)
    }
    val total = configuredWorkers.coerceIn(1, maxWorkers)
    if (accountMode) return total
    // Зеркало Go-клампа анонимного режима (main.go: numW < 9 → 9, затем кратно 9)
    val raised = if (total < WORKERS_PER_GO_GROUP) WORKERS_PER_GO_GROUP else total
    return (raised / WORKERS_PER_GO_GROUP) * WORKERS_PER_GO_GROUP
}

/**
 * Выбирает число потоков при применении профиля: при preserveUserWorkers=true
 * сохраняет уже настроенную пользователем мощность (> 0) только при повторном
 * применении того же активного профиля, чтобы авто-перебор не переносил число
 * потоков одного профиля на другой.
 */
internal fun resolveProfileWorkers(
    profileWorkers: Int,
    existingUserWorkers: Int?,
    preserveUserWorkers: Boolean,
    sameActiveProfile: Boolean,
): Int {
    if (preserveUserWorkers && sameActiveProfile && existingUserWorkers != null && existingUserWorkers > 0) {
        return existingUserWorkers
    }
    return profileWorkers
}

/**
 * Честный счётчик живых воркеров Go по линиям старта/завершения групп.
 *
 * activeWorkers в TunnelManager — это число соединений через туннель
 * (ActiveConnections из [СТАТИСТИКА]), а не запущенные воркеры, поэтому
 * живых воркеров по нему не видно. Go пишет в stdout:
 *  - старт:  "[ГРУППА #N] Креды OK, TURN: [...], M воркеров" (group.go)
 *  - конец:  "[ГРУППА #N] Все воркеры группы завершились." (group.go)
 *  - конец:  "[КЛИЕНТ] Все воркеры завершены" (main.go)
 */
internal class GoLiveWorkersTracker {
    // Ридер живёт в IO-пуле, а сбросы зовутся из других потоков (watchdog,
    // pause, clearLogs) вне startGate — вся карта под внутренним локом.
    private val lock = Any()
    private val groupWorkers = mutableMapOf<Int, Int>()

    val live: Int
        get() = synchronized(lock) { groupWorkers.values.sum() }

    /**
     * Учитывает строку лога Go (уже без префикса-даты). Возвращает новое
     * число живых воркеров, если строка про группы, иначе null.
     */
    fun onLogLine(lineTrim: String): Int? = synchronized(lock) {
        groupStartRe.find(lineTrim)?.let { m ->
            val group = m.groupValues[1].toInt()
            val count = m.groupValues[2].toInt()
            // set, а не add: повторная строка старта группы не должна удваивать счёт
            groupWorkers[group] = count
            return live
        }
        groupEndRe.find(lineTrim)?.let { m ->
            groupWorkers.remove(m.groupValues[1].toInt())
            return live
        }
        if (lineTrim.contains(ALL_DONE_MARKER)) {
            groupWorkers.clear()
            return 0
        }
        null
    }

    fun reset() = synchronized(lock) { groupWorkers.clear() }

    private companion object {
        val groupStartRe = Regex("""\[ГРУППА #(\d+)\] Креды OK,.* (\d+) воркеров\s*$""")
        val groupEndRe = Regex("""\[ГРУППА #(\d+)\] Все воркеры группы завершились""")
        const val ALL_DONE_MARKER = "[КЛИЕНТ] Все воркеры завершены"
    }
}
