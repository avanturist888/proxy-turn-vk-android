package com.wdtt.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Capability bits of an underlying network that decide whether it can carry the tunnel.
 * [notSuspended] mirrors NET_CAPABILITY_NOT_SUSPENDED (API 28+, `true` on older APIs):
 * cellular data suspended during a circuit-switched voice call keeps INTERNET and
 * NOT_VPN, so suspension must be checked explicitly.
 */
data class UnderlyingCapabilities(
    val transports: String,
    val hasInternet: Boolean,
    val notVpn: Boolean,
    val validated: Boolean,
    val notSuspended: Boolean,
) {
    val usable: Boolean get() = hasInternet && notVpn && notSuspended

    /** Changes whenever a recovery-relevant capability flips, including suspension. */
    val fingerprint: String
        get() = "$transports|validated=$validated|internet=$hasInternet|notSuspended=$notSuspended"
}

/** Observed non-VPN network snapshot fed into underlying fingerprint computation. */
data class ObservedUnderlyingNetwork(
    val id: String,
    val capabilities: UnderlyingCapabilities,
    val transportRank: Int,
    val isSystemActive: Boolean,
    val routingFingerprint: String = "",
)

/**
 * Computes the `(allFingerprint, primaryFingerprint)` pair from observed networks.
 * Unusable networks (missing INTERNET, VPN, or suspended) are excluded so a
 * call-suspended cellular network cannot keep recovery thinking data is online.
 */
fun computeUnderlyingFingerprints(
    networks: Collection<ObservedUnderlyingNetwork>,
    preferredPrimaryId: String? = null,
): Pair<String, String> {
    val entries = networks.mapNotNull { net ->
        if (!net.capabilities.usable) return@mapNotNull null
        val allEntry = "${net.id}:${net.capabilities.fingerprint}:${net.routingFingerprint}"
        val primaryEntry = "${net.id}:${net.capabilities.transports}:${net.routingFingerprint}"
        allEntry to UnderlyingNetworkCandidate(
            id = net.id,
            transportRank = net.transportRank,
            validated = net.capabilities.validated,
            isSystemActive = net.isSystemActive,
            fingerprint = primaryEntry,
        )
    }
    val allFp = entries.map { it.first }.sorted().joinToString("|")
    val primaryFp = selectPrimaryUnderlyingNetwork(
        candidates = entries.map { it.second },
        preferredId = preferredPrimaryId,
    )?.fingerprint.orEmpty()
    return allFp to primaryFp
}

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
