package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoWorkerCountTest {

    // ═══ resolveGoWorkerCount: -n = общее число воркеров ═══

    @Test
    fun anonymousMultipliesPerHashByHashCount() {
        assertEquals(9, resolveGoWorkerCount(workersPerHash = 9, hashCount = 1, accountMode = false))
        assertEquals(18, resolveGoWorkerCount(workersPerHash = 9, hashCount = 2, accountMode = false))
        assertEquals(27, resolveGoWorkerCount(workersPerHash = 9, hashCount = 3, accountMode = false))
        assertEquals(36, resolveGoWorkerCount(workersPerHash = 9, hashCount = 4, accountMode = false))
    }

    @Test
    fun anonymousMirrorsGoClampMinNineAndMultipleOfNine() {
        // Go поднимает -n до 9 и срезает до кратности 9 (main.go) — резолвер
        // делает то же заранее, чтобы строка конфига совпадала с реальностью.
        assertEquals(9, resolveGoWorkerCount(workersPerHash = 1, hashCount = 2, accountMode = false))
        assertEquals(9, resolveGoWorkerCount(workersPerHash = 3, hashCount = 1, accountMode = false))
        assertEquals(18, resolveGoWorkerCount(workersPerHash = 10, hashCount = 2, accountMode = false))
    }

    @Test
    fun anonymousClampsToModeLimit() {
        // ровно лимит maxAnonymousWorkers(hashCount)
        assertEquals(27, resolveGoWorkerCount(workersPerHash = 27, hashCount = 1, accountMode = false))
        assertEquals(54, resolveGoWorkerCount(workersPerHash = 27, hashCount = 2, accountMode = false))
        assertEquals(81, resolveGoWorkerCount(workersPerHash = 27, hashCount = 3, accountMode = false))
        assertEquals(108, resolveGoWorkerCount(workersPerHash = 27, hashCount = 4, accountMode = false))
        // выше лимита — режется
        assertEquals(54, resolveGoWorkerCount(workersPerHash = 54, hashCount = 2, accountMode = false))
        assertEquals(108, resolveGoWorkerCount(workersPerHash = 500, hashCount = 4, accountMode = false))
        // пер-потоковый кламп: workersPerHash больше лимита одного хеша, но сумма влезает
        assertEquals(36, resolveGoWorkerCount(workersPerHash = 18, hashCount = 2, accountMode = false))
    }

    @Test
    fun accountModeUsesSessionLimitRegardlessOfHashes() {
        // VK_ACCOUNT_MAX_WORKERS — общий лимит на сессию, не на хеш
        assertEquals(4, resolveGoWorkerCount(workersPerHash = 9, hashCount = 2, accountMode = true))
        assertEquals(4, resolveGoWorkerCount(workersPerHash = 4, hashCount = 4, accountMode = true))
        assertEquals(3, resolveGoWorkerCount(workersPerHash = 3, hashCount = 1, accountMode = true))
        assertEquals(2, resolveGoWorkerCount(workersPerHash = 1, hashCount = 2, accountMode = true))
    }

    @Test
    fun degenerateInputsAreCoerced() {
        // аноним: деградация поднимается до минимума группы Go (9)
        assertEquals(9, resolveGoWorkerCount(workersPerHash = 0, hashCount = 0, accountMode = false))
        // аккаунт: общий лимит на сессию, минимум группы не применяется
        assertEquals(1, resolveGoWorkerCount(workersPerHash = 0, hashCount = 0, accountMode = true))
        assertEquals(9, resolveGoWorkerCount(workersPerHash = -5, hashCount = -1, accountMode = false))
    }

    // ═══ GoLiveWorkersTracker: честный счётчик живых воркеров ═══

    @Test
    fun groupStartAddsWorkers() {
        val t = GoLiveWorkersTracker()
        assertEquals(9, t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a turn:b], 9 воркеров"))
        assertEquals(18, t.onLogLine("[ГРУППА #2] Креды OK, TURN: [turn:c], 9 воркеров"))
    }

    @Test
    fun groupEndSubtractsOnlyThatGroup() {
        val t = GoLiveWorkersTracker()
        t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a], 9 воркеров")
        t.onLogLine("[ГРУППА #2] Креды OK, TURN: [turn:b], 9 воркеров")
        assertEquals(9, t.onLogLine("[ГРУППА #1] Все воркеры группы завершились."))
        assertEquals(0, t.onLogLine("[ГРУППА #2] Все воркеры группы завершились."))
    }

    @Test
    fun allWorkersDoneClearsEverything() {
        val t = GoLiveWorkersTracker()
        t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a], 9 воркеров")
        t.onLogLine("[ГРУППА #2] Креды OK, TURN: [turn:b], 9 воркеров")
        assertEquals(0, t.onLogLine("[КЛИЕНТ] Все воркеры завершены"))
    }

    @Test
    fun unrelatedLinesAreIgnored() {
        val t = GoLiveWorkersTracker()
        assertNull(t.onLogLine("[СТАТИСТИКА] Активных: 3, Трафик: 1.0 МБ"))
        assertNull(t.onLogLine("[ГРУППА #1] Запрос кредов (хеш: abc123...)"))
        assertNull(t.onLogLine("[ВОРКЕР #3] Ошибка (попытка 1): timeout"))
        assertNull(t.onLogLine("[КЛИЕНТ] Воркеров: 9 (групп: 1, по 9)"))
        assertEquals(0, t.live)
    }

    @Test
    fun repeatedStartDoesNotDoubleCount() {
        val t = GoLiveWorkersTracker()
        t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a], 9 воркеров")
        assertEquals(9, t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a], 9 воркеров"))
    }

    @Test
    fun endWithoutStartNeverGoesNegative() {
        val t = GoLiveWorkersTracker()
        assertEquals(0, t.onLogLine("[ГРУППА #7] Все воркеры группы завершились."))
    }

    @Test
    fun resetClearsState() {
        val t = GoLiveWorkersTracker()
        t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a], 9 воркеров")
        t.reset()
        assertEquals(0, t.live)
        // тот же groupID после reset считается заново
        assertEquals(9, t.onLogLine("[ГРУППА #1] Креды OK, TURN: [turn:a], 9 воркеров"))
    }
}
