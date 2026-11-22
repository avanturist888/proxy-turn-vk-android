package com.wdtt.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates fast network-switch recovery without recreating the VPN interface.
 * First notifies the active Go transport via NETWORK_CHANGED, then escalates to
 * a transport reconnect only if workers/traffic do not recover within the window
 * (or if the notification itself failed). Any new network event or stop cancels
 * the pending escalation timer.
 */
class NetworkSwitchRecovery(
    private val scope: CoroutineScope,
    private val coalesceDelayMs: Long = DEFAULT_COALESCE_DELAY_MS,
    private val escalationDelayMs: Long = DEFAULT_ESCALATION_DELAY_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val DEFAULT_COALESCE_DELAY_MS = 350L
        const val DEFAULT_ESCALATION_DELAY_MS = 11_000L
    }

    private val lock = Any()
    private var pendingJob: Job? = null

    fun cancel() {
        synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = null
        }
    }

    fun onNetworkSwitched(
        isEligible: () -> Boolean,
        notifyNetworkChanged: () -> Boolean,
        isRecovered: (switchedAtMs: Long) -> Boolean,
        onNotified: () -> Unit = {},
        onNotifyFailed: () -> Unit = {},
        onEscalating: () -> Unit = {},
        escalate: () -> Unit,
    ) {
        val job = synchronized(lock) {
            pendingJob?.cancel()
            lateinit var created: Job
            created = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (coalesceDelayMs > 0L) delay(coalesceDelayMs)
                    if (!isEligible()) return@launch

                    val switchedAtMs = nowMs()
                    val notified = notifyNetworkChanged()
                    if (!notified) {
                        if (!isEligible()) return@launch
                        onNotifyFailed()
                        escalate()
                        return@launch
                    }

                    onNotified()
                    if (escalationDelayMs > 0L) delay(escalationDelayMs)
                    if (!isEligible()) return@launch
                    if (isRecovered(switchedAtMs)) return@launch

                    onEscalating()
                    escalate()
                } finally {
                    synchronized(lock) {
                        if (pendingJob === created) {
                            pendingJob = null
                        }
                    }
                }
            }
            pendingJob = created
            created
        }
        job.start()
    }
}
