package com.wdtt.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Network changes wake recovery even while no subprocess or VPN is running. */
class UnderlyingNetworkState {
    data class Snapshot(val fingerprint: String = "", val revision: Long = 0) {
        val available: Boolean get() = fingerprint.isNotEmpty()
    }

    data class Transition(val previous: Snapshot, val current: Snapshot) {
        val changed: Boolean get() = previous.revision != current.revision
        val switchedOnline: Boolean get() = changed && previous.available && current.available
        val lostAll: Boolean get() = changed && !current.available
    }

    private val changes = MutableStateFlow(Snapshot())
    val current: Snapshot get() = changes.value

    @Synchronized fun updateTransition(fingerprint: String): Transition {
        val previous = changes.value
        val current = if (previous.fingerprint != fingerprint) {
            Snapshot(fingerprint, previous.revision + 1).also { changes.value = it }
        } else {
            previous
        }
        return Transition(previous, current)
    }

    fun update(fingerprint: String) {
        updateTransition(fingerprint)
    }

    suspend fun awaitAvailable(): Snapshot = changes.first { it.available }

    /** An unused network changing must not retire a working transport. */
    suspend fun awaitUnavailable(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { changes.first { !it.available } } != null

    suspend fun awaitChange(revision: Long, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { changes.first { it.revision != revision } } != null
}
