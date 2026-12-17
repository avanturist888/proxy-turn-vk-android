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
