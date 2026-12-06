package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoWorkerCountTest {

    // ═══ resolveGoWorkerCount: -n = общее число воркеров (без умножения на hashCount) ═══

    @Test
    fun anonymousUsesConfiguredTotalWithoutMultiplyingByHashCount() {
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 9, hashCount = 1, accountMode = false))
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 9, hashCount = 2, accountMode = false))
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 9, hashCount = 3, accountMode = false))
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 9, hashCount = 4, accountMode = false))
        assertEquals(18, resolveGoWorkerCount(configuredWorkers = 18, hashCount = 2, accountMode = false))
        assertEquals(27, resolveGoWorkerCount(configuredWorkers = 27, hashCount = 2, accountMode = false))
        assertEquals(36, resolveGoWorkerCount(configuredWorkers = 36, hashCount = 2, accountMode = false))
    }

    @Test
    fun anonymousMirrorsGoClampMinNineAndMultipleOfNine() {
        // Go поднимает -n до 9 и срезает до кратности 9 (main.go) — резолвер
        // делает то же заранее, чтобы строка конфига совпадала с реальностью.
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 1, hashCount = 2, accountMode = false))
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 3, hashCount = 1, accountMode = false))
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 10, hashCount = 2, accountMode = false))
        assertEquals(18, resolveGoWorkerCount(configuredWorkers = 20, hashCount = 2, accountMode = false))
        assertEquals(18, resolveGoWorkerCount(configuredWorkers = 26, hashCount = 2, accountMode = false))
    }

    @Test
    fun anonymousClampsToModeLimit() {
        // ровно лимит maxAnonymousWorkers(hashCount)
        assertEquals(27, resolveGoWorkerCount(configuredWorkers = 27, hashCount = 1, accountMode = false))
        assertEquals(54, resolveGoWorkerCount(configuredWorkers = 54, hashCount = 2, accountMode = false))
        assertEquals(81, resolveGoWorkerCount(configuredWorkers = 81, hashCount = 3, accountMode = false))
        assertEquals(108, resolveGoWorkerCount(configuredWorkers = 108, hashCount = 4, accountMode = false))
        // выше лимита — режется по maxAnonymousWorkers(hashCount)
        assertEquals(27, resolveGoWorkerCount(configuredWorkers = 54, hashCount = 1, accountMode = false))
        assertEquals(54, resolveGoWorkerCount(configuredWorkers = 81, hashCount = 2, accountMode = false))
        assertEquals(108, resolveGoWorkerCount(configuredWorkers = 500, hashCount = 4, accountMode = false))
    }

    @Test
    fun accountModeIsPerLinkTimesLinksAndIgnoresAnonymousPower() {
        // Квота VK — на каждую ссылку: -n = accountPerHash × ссылки (как accountWorkerPlan в Go).
        assertEquals(16, resolveGoWorkerCount(configuredWorkers = 9, hashCount = 2, accountMode = true))
        assertEquals(32, resolveGoWorkerCount(configuredWorkers = 108, hashCount = 4, accountMode = true))
        assertEquals(3, resolveGoWorkerCount(configuredWorkers = 27, hashCount = 1, accountMode = true, accountPerHash = 3))
        assertEquals(100, resolveGoWorkerCount(configuredWorkers = 1, hashCount = 10, accountMode = true, accountPerHash = 10))
        // Больше 10 на ссылку и больше 10 ссылок не бывает.
        assertEquals(100, resolveGoWorkerCount(configuredWorkers = 1, hashCount = 12, accountMode = true, accountPerHash = 15))
    }

    @Test
    fun anonymousStaysWithinGoCeilingWithTenLinks() {
        // go_client/main.go: maxWorkers = 108 — больше 4 ссылок анонимно не добавляют потоков.
        assertEquals(108, resolveGoWorkerCount(configuredWorkers = 500, hashCount = 10, accountMode = false))
        assertEquals(108, SettingsStore.maxAnonymousWorkers(10))
    }

    @Test
    fun degenerateInputsAreCoerced() {
        // аноним: деградация поднимается до минимума группы Go (9)
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 0, hashCount = 0, accountMode = false))
        // аккаунт: одна ссылка по умолчанию 8 потоков, ползунок «Мощность» не участвует
        assertEquals(8, resolveGoWorkerCount(configuredWorkers = 0, hashCount = 0, accountMode = true))
        assertEquals(8, resolveGoWorkerCount(configuredWorkers = 0, hashCount = 0, accountMode = true, accountPerHash = -1))
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = -5, hashCount = -1, accountMode = false))
    }

    @Test
    fun teamsModeIgnoresHashCountAndClampsTo54MultipleOfNine() {
        assertEquals(9, resolveGoWorkerCount(configuredWorkers = 1, hashCount = 1, accountMode = false, teamsMode = true))
        assertEquals(18, resolveGoWorkerCount(configuredWorkers = 18, hashCount = 1, accountMode = false, teamsMode = true))
        assertEquals(36, resolveGoWorkerCount(configuredWorkers = 36, hashCount = 1, accountMode = false, teamsMode = true))
        assertEquals(54, resolveGoWorkerCount(configuredWorkers = 54, hashCount = 1, accountMode = false, teamsMode = true))
        assertEquals(54, resolveGoWorkerCount(configuredWorkers = 108, hashCount = 1, accountMode = false, teamsMode = true))
        // Teams overrides accountMode if both flags are passed.
        assertEquals(36, resolveGoWorkerCount(configuredWorkers = 36, hashCount = 1, accountMode = true, accountPerHash = 8, teamsMode = true))
    }

    // ═══ resolveProfileWorkers: сохранение пользовательской мощности ═══

    @Test
    fun preserveUserWorkersKeepsPositiveExistingSettingForSameProfile() {
        assertEquals(
            27,
            resolveProfileWorkers(
                profileWorkers = 9,
                existingUserWorkers = 27,
                preserveUserWorkers = true,
                sameActiveProfile = true,
            ),
        )
    }

    @Test
    fun preserveUserWorkersUsesTargetProfileWorkersOnFailoverToDifferentProfile() {
        assertEquals(
            54,
            resolveProfileWorkers(
                profileWorkers = 54,
                existingUserWorkers = 9,
                preserveUserWorkers = true,
                sameActiveProfile = false,
            ),
        )
    }

    @Test
    fun preserveUserWorkersFallsBackToProfileWhenUnsetOrNonPositive() {
        assertEquals(
            18,
            resolveProfileWorkers(
                profileWorkers = 18,
                existingUserWorkers = null,
                preserveUserWorkers = true,
                sameActiveProfile = true,
            ),
        )
        assertEquals(
            18,
            resolveProfileWorkers(
                profileWorkers = 18,
                existingUserWorkers = 0,
                preserveUserWorkers = true,
                sameActiveProfile = true,
            ),
        )
        assertEquals(
            18,
            resolveProfileWorkers(
                profileWorkers = 18,
                existingUserWorkers = -9,
                preserveUserWorkers = true,
                sameActiveProfile = true,
            ),
        )
    }

    @Test
    fun explicitProfileApplyUsesProfileWorkers() {
        assertEquals(
            9,
            resolveProfileWorkers(
                profileWorkers = 9,
                existingUserWorkers = 27,
                preserveUserWorkers = false,
                sameActiveProfile = true,
            ),
        )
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
