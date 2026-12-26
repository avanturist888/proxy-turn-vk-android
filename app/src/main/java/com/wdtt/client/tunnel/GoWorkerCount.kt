package com.wdtt.client

/** Размер группы Go-клиента (go_client/main.go: workersPerGroup = 9). */
private const val WORKERS_PER_GO_GROUP = 9

/**
 * Общее число воркеров для флага -n Go-клиента.
 *
 * configuredWorkers — уже общее число потоков (ползунок «Мощность» и поле
 * «Потоки» в профиле задают суммарное число воркеров в диапазоне
 * 9..maxAnonymousWorkers(hashCount), а Go распределяет группы по 9 воркеров
 * по хешам round-robin).
 *
 * Аккаунт VK: у каждой ссылки своя квота TURN relay, поэтому общее число —
 * accountPerHash × число ссылок (SettingsStore.accountWorkers); ползунок
 * «Мощность» в этом режиме не участвует. Go (accountWorkerPlan) режет -n
 * ровно до этого же значения и запускает по группе на ссылку.
 *
 * Аноним: кламп maxAnonymousWorkers(hashCount) и зеркало go_client/main.go
 * (не меньше 9 и кратно 9), чтобы число в логе совпадало с реально
 * запускаемым Go-клиентом.
 */
internal fun resolveGoWorkerCount(
    configuredWorkers: Int,
    hashCount: Int,
    accountMode: Boolean,
    accountPerHash: Int = SettingsStore.VK_ACCOUNT_DEFAULT_WORKERS_PER_HASH,
    teamsMode: Boolean = false,
): Int {
    if (teamsMode) return SettingsStore.teamsWorkers(configuredWorkers)
    val hashes = hashCount.coerceIn(1, SettingsStore.MAX_VK_HASHES)
    if (accountMode) return SettingsStore.accountWorkers(hashes, accountPerHash)
    val total = configuredWorkers.coerceIn(1, SettingsStore.maxAnonymousWorkers(hashes))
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
 *  - старт:  "[ГРУППА #N] Креды OK, TURN: [...], M воркеров" (wdttcore/transport/group.go)
 *  - конец:  "[ГРУППА #N] Все воркеры группы завершились." (wdttcore/transport/group.go)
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
