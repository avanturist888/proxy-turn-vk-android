package com.wdtt.client

/** Manual settings loading owns its command until it can start a new recovery loop. */
class RecoveryCommandGate {
    private var request = 0L
    private var loop = 0L
    private var manualPending = false
    private var startedRequest = 0L
    private var failedRequest = 0L

    @Synchronized fun get(): Long = request

    @Synchronized fun beginManual(): Long {
        loop++
        manualPending = true
        startedRequest = 0L
        failedRequest = 0L
        return ++request
    }

    @Synchronized fun finishManual(expected: Long): Boolean {
        if (!manualPending || request != expected) return false
        manualPending = false
        return true
    }

    @Synchronized fun beginLoop(): Long? = if (manualPending) null else ++loop

    @Synchronized fun nextAttempt(owner: Long): Long? {
        if (manualPending || loop != owner) return null
        startedRequest = 0L
        failedRequest = 0L
        return ++request
    }

    /** Асинхронная команда START_SAVED дошла до вызова startTunnel() для [expected]. */
    @Synchronized fun markAttemptStarted(expected: Long) {
        if (request == expected) startedRequest = expected
    }

    @Synchronized fun isAttemptStarted(expected: Long): Boolean =
        request == expected && startedRequest == expected

    /** Асинхронная команда START_SAVED сорвалась до вызова startTunnel() для [expected]. */
    @Synchronized fun markAttemptFailed(expected: Long) {
        if (request == expected) failedRequest = expected
    }

    @Synchronized fun isAttemptFailed(expected: Long): Boolean =
        request == expected && failedRequest == expected

    @Synchronized fun invalidate() {
        loop++
        manualPending = false
        startedRequest = 0L
        failedRequest = 0L
        request++
    }
}
