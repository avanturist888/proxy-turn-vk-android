package com.wdtt.client

/**
 * Tracks desired screen power state (`SCREEN_ON`/`SCREEN_OFF`) and coalesces
 * stdin commands per Go process so rapid screen toggles cannot reorder writes
 * and a process started while the screen is off receives `SCREEN_OFF` once.
 */
internal class ScreenStateStdinSync<P : Any> {
    private var desiredScreenOn: Boolean = true
    private var lastProcess: P? = null
    private var lastSentScreenOn: Boolean = true

    @Synchronized
    fun setDesired(screenOn: Boolean): Boolean {
        if (desiredScreenOn == screenOn) return false
        desiredScreenOn = screenOn
        return true
    }

    @Synchronized
    fun nextCommandFor(process: P): String? {
        if (lastProcess !== process) {
            // Fresh go_client processes start with lowPowerMode == false (screen on).
            if (desiredScreenOn) {
                lastProcess = process
                lastSentScreenOn = true
                return null
            }
            return "SCREEN_OFF"
        }
        if (lastSentScreenOn == desiredScreenOn) return null
        return if (desiredScreenOn) "SCREEN_ON" else "SCREEN_OFF"
    }

    @Synchronized
    fun markSent(process: P, command: String) {
        lastProcess = process
        lastSentScreenOn = (command == "SCREEN_ON")
    }
}

internal enum class ScreenOffNetworkResult {
    SCREEN_IS_ON,
    RECORDED_FOR_WAKE,
    IGNORED_WHILE_SCREEN_OFF,
}

internal data class PendingNetworkSwitch(
    val generation: Long,
    val seq: Long,
)

internal data class NetworkChangeRecord(
    val result: ScreenOffNetworkResult,
    val pending: PendingNetworkSwitch?,
)

/**
 * Tracks an undelivered primary network switch (`NETWORK_CHANGED`) across screen-off/on
 * transitions and the 350 ms coalesce window. Synchronized across ConnectivityThread and
 * Main thread:
 * - Every qualifying primary switch records a monotonic `(generation, seq)` token.
 * - `onScreenOff()` preserves any undelivered token so a switch cancelled mid-coalesce
 *   (or racing with `SCREEN_OFF`) is replayed when the screen turns back on.
 * - `onScreenOn(gen)` returns the pending token without clearing it; only `markDelivered`
 *   (for the exact `(generation, seq)`), `reset()`, or a generation mismatch clears it,
 *   so rapid `ON -> OFF -> ON` before coalesce completes never drops the switch.
 */
internal class ScreenWakeNetworkTracker {
    private var screenOn: Boolean = true
    private var nextSeq: Long = 0L
    private var pending: PendingNetworkSwitch? = null

    @Synchronized
    fun onScreenOff() {
        screenOn = false
    }

    @Synchronized
    fun onPrimaryNetworkChanged(
        generation: Long,
        shouldRecord: Boolean,
    ): NetworkChangeRecord {
        if (shouldRecord) {
            val recorded = PendingNetworkSwitch(generation = generation, seq = ++nextSeq)
            pending = recorded
            val result = if (screenOn) {
                ScreenOffNetworkResult.SCREEN_IS_ON
            } else {
                ScreenOffNetworkResult.RECORDED_FOR_WAKE
            }
            return NetworkChangeRecord(result, recorded)
        }
        val result = if (screenOn) {
            ScreenOffNetworkResult.SCREEN_IS_ON
        } else {
            ScreenOffNetworkResult.IGNORED_WHILE_SCREEN_OFF
        }
        return NetworkChangeRecord(result, null)
    }

    @Synchronized
    fun pendingFor(currentGeneration: Long): PendingNetworkSwitch? {
        val cur = pending ?: return null
        if (cur.generation != currentGeneration) {
            pending = null
            return null
        }
        return cur
    }

    @Synchronized
    fun markDelivered(generation: Long, seq: Long) {
        val cur = pending ?: return
        if (cur.generation == generation && cur.seq == seq) {
            pending = null
        }
    }

    @Synchronized
    fun reset() {
        pending = null
    }

    @Synchronized
    fun onScreenOn(currentGeneration: Long): PendingNetworkSwitch? {
        screenOn = true
        return pendingFor(currentGeneration)
    }
}
