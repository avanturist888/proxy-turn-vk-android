package com.wdtt.client

/** Размер группы Go-клиента (go_client/group.go: workersPerGroup = 9). */
private const val WORKERS_PER_GO_GROUP = 9

/**
 * Общее число воркеров для флага -n Go-клиента.
 *
 * workersPerHash — настройка «потоков на хеш», а -n ждёт ОБЩЕЕ число:
 * Go делит воркеров на группы по workersPerGroup (9) и каждая группа
 * работает со своим хешом (main.go: startHashIndex = g). Если передать
 * просто workersPerHash, при 2+ хешах используется только первый хеш
 * и реальная «мощность» падает вдвое.
 *
 * Кламп общий: аккаунт VK — VK_ACCOUNT_MAX_WORKERS (квота TURN relay на
 * сессию), аноним — maxAnonymousWorkers(hashCount). Go дополнительно сам
 * клампит -n (аноним: не меньше 9 и кратно 9, общий потолок 108), поэтому
 * в анонимном режиме мы заранее приводим число к тому же виду — иначе
 * строка конфига в логе обещает воркеров больше, чем Go реально поднимет
 * (например 10×2=20 в логе, реально 18). Поведение старых вызовов Go не
 * меняется.
 */
internal fun resolveGoWorkerCount(workersPerHash: Int, hashCount: Int, accountMode: Boolean): Int {
    val hashes = hashCount.coerceIn(1, SettingsStore.MAX_VK_HASHES)
    val maxWorkers = if (accountMode) {
        SettingsStore.VK_ACCOUNT_MAX_WORKERS
    } else {
        SettingsStore.maxAnonymousWorkers(hashes)
    }
    val perHash = workersPerHash.coerceIn(1, maxWorkers)
    val total = (perHash * hashes).coerceIn(1, maxWorkers)
    if (accountMode) return total
    // Зеркало Go-клампа анонимного режима (main.go: numW < 9 → 9, затем кратно 9)
    val raised = if (total < WORKERS_PER_GO_GROUP) WORKERS_PER_GO_GROUP else total
    return (raised / WORKERS_PER_GO_GROUP) * WORKERS_PER_GO_GROUP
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
