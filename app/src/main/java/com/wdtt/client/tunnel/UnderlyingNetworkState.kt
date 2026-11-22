package com.wdtt.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Candidate non-VPN underlying network used to pick the active primary path. */
data class UnderlyingNetworkCandidate(
    val id: String,
    val transportRank: Int,
    val validated: Boolean,
    val isSystemActive: Boolean,
    val fingerprint: String,
)

/**
 * Selects the primary underlying network: prefers the OS active non-VPN network
 * when known; otherwise sticks to [preferredId] while it remains present and
 * validated (so a secondary/backup network appearing does not disrupt the live
 * path); otherwise ranks validated networks first, then higher transport
 * priority (Ethernet > Wi-Fi > Cellular > Other), then deterministic id order.
 */
fun selectPrimaryUnderlyingNetwork(
    candidates: Collection<UnderlyingNetworkCandidate>,
    preferredId: String? = null,
): UnderlyingNetworkCandidate? {
    if (candidates.isEmpty()) return null
    candidates.firstOrNull { it.isSystemActive }?.let { return it }
    if (!preferredId.isNullOrEmpty()) {
        candidates.firstOrNull { it.id == preferredId && it.validated }?.let { return it }
    }
    return candidates.sortedWith(
        compareByDescending<UnderlyingNetworkCandidate> { it.validated }
            .thenByDescending { it.transportRank }
            .thenBy { it.id },
    ).firstOrNull()
}

/** Network changes wake recovery even while no subprocess or VPN is running. */
class UnderlyingNetworkState {
    data class Snapshot(
        val fingerprint: String = "",
        val revision: Long = 0,
        val primaryFingerprint: String = fingerprint,
    ) {
        val available: Boolean get() = fingerprint.isNotEmpty()
    }

    data class Transition(val previous: Snapshot, val current: Snapshot) {
        val changed: Boolean get() = previous.revision != current.revision
        val primaryChanged: Boolean get() = previous.primaryFingerprint != current.primaryFingerprint
        val switchedOnline: Boolean
            get() = primaryChanged &&
                previous.available && current.available &&
                previous.primaryFingerprint.isNotEmpty() && current.primaryFingerprint.isNotEmpty()
        val lostAll: Boolean get() = changed && !current.available
    }

    private val changes = MutableStateFlow(Snapshot())
    val current: Snapshot get() = changes.value

    @Synchronized fun updateTransition(
        fingerprint: String,
        primaryFingerprint: String = fingerprint,
    ): Transition {
        val previous = changes.value
        val current = if (
            previous.fingerprint != fingerprint ||
            previous.primaryFingerprint != primaryFingerprint
        ) {
            Snapshot(
                fingerprint = fingerprint,
                revision = previous.revision + 1,
                primaryFingerprint = primaryFingerprint,
            ).also { changes.value = it }
        } else {
            previous
        }
        return Transition(previous, current)
    }

    fun update(fingerprint: String, primaryFingerprint: String = fingerprint) {
        updateTransition(fingerprint, primaryFingerprint)
    }

    suspend fun awaitAvailable(): Snapshot = changes.first { it.available }

    /** An unused network changing must not retire a working transport. */
    suspend fun awaitUnavailable(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { changes.first { !it.available } } != null

    suspend fun awaitChange(revision: Long, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { changes.first { it.revision != revision } } != null
}
