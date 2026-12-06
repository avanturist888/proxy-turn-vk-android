package com.wdtt.client

/** Бюджет холодного получения кредов VK Teams (до 5 последовательных HTTP-запросов + повторы). */
const val TEAMS_CREDS_STAGE_TIMEOUT_MS = 120_000L

/** Общий бюджет одной попытки подключения в automatic recovery. */
fun recoveryAttemptBudgetMs(explicitFirstAttempt: Boolean, teamsMode: Boolean): Long = when {
    explicitFirstAttempt -> 180_000L
    teamsMode -> TEAMS_CREDS_STAGE_TIMEOUT_MS + 30_000L
    else -> 60_000L
}

/** Бюджет «занятой» пересборки транспорта (soft reconnect) в automatic supervision. */
fun recoveryBusyBudgetMs(teamsMode: Boolean): Long =
    if (teamsMode) TEAMS_CREDS_STAGE_TIMEOUT_MS + 30_000L else 60_000L

/** Лимит watchdog на 0 воркеров: на холодном старте Teams даём запас на 5 HTTP-запросов + DTLS. */
fun zeroWorkersWatchdogLimitMs(teamsMode: Boolean, everActive: Boolean): Long =
    if (teamsMode && !everActive) TEAMS_CREDS_STAGE_TIMEOUT_MS + 30_000L else 90_000L

/** Ожидание подъёма WireGuard/RAW при мягком перезапуске транспорта. */
fun awaitTransportReadyTimeoutMs(teamsMode: Boolean): Long =
    if (teamsMode) TEAMS_CREDS_STAGE_TIMEOUT_MS + 20_000L else 20_000L

/**
 * При мягком переподключении (`preserveVpn = true`) старый интерфейс WireGuard
 * остаётся UP, поэтому готовность наступает только после конфигурации
 * ожидаемого поколения транспорта.
 */
fun isCurrentGenerationTransportReady(
    configuredGeneration: Long,
    expectedGeneration: Long,
    interfaceReady: Boolean,
): Boolean = configuredGeneration == expectedGeneration && interfaceReady

/**
 * Удерживает мягкое восстановление до готовности конкретного поколения
 * [expectedGeneration], сохраняя верхний предел ожидания [timeoutMs].
 */
suspend fun awaitGenerationTransportReady(
    expectedGeneration: Long,
    timeoutMs: Long,
    nowMs: () -> Long,
    sleepMs: suspend (Long) -> Unit,
    requireCurrent: () -> Unit,
    configuredGeneration: () -> Long,
    interfaceReady: suspend () -> Boolean,
    processAlive: () -> Boolean,
    processDiedMessage: String,
    timeoutMessage: String,
) {
    val deadline = nowMs() + timeoutMs
    while (nowMs() < deadline) {
        requireCurrent()
        val ready = interfaceReady()
        requireCurrent()
        if (nowMs() >= deadline) break
        if (isCurrentGenerationTransportReady(configuredGeneration(), expectedGeneration, ready)) {
            return
        }
        if (!processAlive()) {
            error(processDiedMessage)
        }
        sleepMs(100L)
    }
    requireCurrent()
    error(timeoutMessage)
}

/** Monotonic hard limits; control activity never extends an attempt. */
class RecoveryBudget(private val startedAt: Long, private val attemptMs: Long = 60_000L,
                     private val controlMs: Long = 20_000L) {
    private var controlStartedAt: Long? = null
    fun expired(now: Long, controlActive: Boolean): Boolean {
        if (controlActive && controlStartedAt == null) controlStartedAt = now
        if (!controlActive) controlStartedAt = null
        return now - startedAt >= attemptMs ||
            (controlStartedAt?.let { now - it >= controlMs } == true)
    }
}

/** Keep every saved candidate: a manual override need not equal its selected profile. */
fun recoveryProfileOrder(ids: List<String>, selected: String): List<String> {
    val index = ids.indexOf(selected)
    return if (index < 0) ids else ids.drop(index + 1) + ids.take(index + 1)
}

fun isSystemVpnStart(serviceIntent: Boolean, stickyRestart: Boolean, alwaysOn: Boolean): Boolean =
    serviceIntent || (stickyRestart && alwaysOn)

fun shouldResumeConnection(systemStart: Boolean, stickyRestart: Boolean, requested: Boolean): Boolean =
    systemStart || (stickyRestart && requested)
