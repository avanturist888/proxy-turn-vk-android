package com.wdtt.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class TunnelTrafficBaseline(
    val kickedAtMs: Long,
    val rxBytes: Long,
    val txBytes: Long,
)

data class TunnelTrafficSnapshot(
    val running: Boolean,
    val activeWorkers: Int,
    val lastActiveAtMs: Long,
    val lastStatsReceivedAtMs: Long,
    val rxBytes: Long,
    val txBytes: Long,
)

/**
 * Evaluates whether the transport recovered after a NETWORK_CHANGED kick:
 * requires live workers with fresh stats since [baseline.kickedAtMs] + [statsFreshAfterMs],
 * AND either incoming traffic grew (`rxBytes > baseline.rxBytes`) or no new outgoing
 * traffic occurred (`txBytes <= baseline.txBytes`, idle tunnel). Growing uplink without
 * downlink growth indicates a one-way dead path and must escalate.
 */
fun isTunnelRecoveredAfterNetworkSwitch(
    baseline: TunnelTrafficBaseline,
    current: TunnelTrafficSnapshot,
    statsFreshAfterMs: Long = 2_000L,
): Boolean {
    val sinceMs = baseline.kickedAtMs + statsFreshAfterMs
    val transportReady = current.running &&
        current.activeWorkers > 0 &&
        current.lastActiveAtMs >= sinceMs &&
        current.lastStatsReceivedAtMs >= sinceMs
    if (!transportReady) return false
    if (current.rxBytes > baseline.rxBytes) return true
    return current.txBytes <= baseline.txBytes
}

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
    private val baselineSettleDelayMs: Long = DEFAULT_BASELINE_SETTLE_DELAY_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val DEFAULT_COALESCE_DELAY_MS = 350L
        const val DEFAULT_BASELINE_SETTLE_DELAY_MS = 3_500L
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
        onBeforeNotify: (switchedAtMs: Long) -> Unit = {},
        onBaselineSettled: (switchedAtMs: Long) -> Unit = {},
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
                    onBeforeNotify(switchedAtMs)
                    val notified = notifyNetworkChanged()
                    if (!notified) {
                        if (!isEligible()) return@launch
                        onNotifyFailed()
                        if (!isEligible()) return@launch
                        escalate()
                        return@launch
                    }

                    onNotified()
                    if (escalationDelayMs > 0L) {
                        if (baselineSettleDelayMs in 1L until escalationDelayMs) {
                            delay(baselineSettleDelayMs)
                            if (!isEligible()) return@launch
                            onBaselineSettled(switchedAtMs)
                            delay(escalationDelayMs - baselineSettleDelayMs)
                        } else {
                            delay(escalationDelayMs)
                        }
                    }
                    if (!isEligible()) return@launch
                    if (isRecovered(switchedAtMs)) return@launch

                    onEscalating()
                    if (!isEligible()) return@launch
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
