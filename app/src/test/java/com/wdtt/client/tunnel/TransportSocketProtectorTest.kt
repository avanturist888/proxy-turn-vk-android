package com.wdtt.client

import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransportSocketProtectorTest {

    private class FakeOwner(val id: String)

    private class FakeSocket(val endpoint: String) {
        var closed = false
    }

    private fun newCoordinator(
        bindOverride: ((String, Int) -> FakeSocket)? = null,
        launchOverride: ((FakeSocket, (FakeSocket) -> Unit, Int) -> Job?)? = null,
    ): Harness {
        val harness = Harness()
        harness.coordinator = ProtectorCoordinator(
            newEndpointName = { "ep-${++harness.endpointSeq}" },
            bindSocket = { name ->
                val call = ++harness.bindCalls
                harness.boundNames.add(name)
                val socket = bindOverride?.invoke(name, call) ?: FakeSocket(name)
                harness.boundSockets.add(socket)
                socket
            },
            closeSocket = { socket ->
                socket.closed = true
                harness.closedSockets.add(socket)
            },
            launchListener = { socket, onExit ->
                val call = ++harness.launchCalls
                harness.exitCallbacks.add { onExit(socket) }
                launchOverride?.invoke(socket, onExit, call) ?: Job()
            },
        )
        return harness
    }

    private class Harness {
        lateinit var coordinator: ProtectorCoordinator<FakeOwner, FakeSocket>
        var endpointSeq = 0
        var bindCalls = 0
        var launchCalls = 0
        val boundNames = mutableListOf<String>()
        val boundSockets = mutableListOf<FakeSocket>()
        val closedSockets = mutableListOf<FakeSocket>()
        val exitCallbacks = mutableListOf<() -> Unit>()
    }

    @Test
    fun reusesBoundSocketAcrossOwnerStopAndRestart() {
        val h = newCoordinator()
        val owner1 = FakeOwner("v1")
        val owner2 = FakeOwner("v2")
        val owner3 = FakeOwner("v3")

        h.coordinator.start(owner1)
        assertEquals(1, h.bindCalls)
        assertEquals(1, h.launchCalls)
        assertEquals("ep-1", h.coordinator.name())
        assertSame(owner1, h.coordinator.ownerIdentity())
        assertTrue(h.coordinator.isActiveServer(h.boundSockets[0]))

        h.coordinator.stop(owner1)
        assertNull(h.coordinator.name())
        assertNull(h.coordinator.ownerIdentity())
        assertFalse(h.boundSockets[0].closed)
        assertTrue(h.coordinator.isActiveServer(h.boundSockets[0]))

        h.coordinator.start(owner2)
        assertEquals(1, h.bindCalls)
        assertEquals(1, h.launchCalls)
        assertEquals("ep-1", h.coordinator.name())
        assertSame(owner2, h.coordinator.ownerIdentity())

        h.coordinator.stop(owner2)
        h.coordinator.start(owner3)
        assertEquals(1, h.bindCalls)
        assertEquals(1, h.launchCalls)
        assertEquals("ep-1", h.coordinator.name())
        assertSame(owner3, h.coordinator.ownerIdentity())
        assertTrue(h.closedSockets.isEmpty())
    }

    @Test
    fun stopWithStaleOwnerDoesNotAffectCurrentOwner() {
        val h = newCoordinator()
        val owner1 = FakeOwner("v1")
        val owner2 = FakeOwner("v2")
        val outsider = FakeOwner("other")

        h.coordinator.start(owner1)
        h.coordinator.start(owner2)
        assertEquals(1, h.bindCalls)
        assertSame(owner2, h.coordinator.ownerIdentity())
        assertEquals("ep-1", h.coordinator.name())

        h.coordinator.stop(owner1)
        assertSame(owner2, h.coordinator.ownerIdentity())
        assertEquals("ep-1", h.coordinator.name())

        h.coordinator.stop(outsider)
        assertSame(owner2, h.coordinator.ownerIdentity())
        assertEquals("ep-1", h.coordinator.name())
    }

    @Test
    fun nameIsNonNullWhileOwnerActiveAndNullAfterStop() {
        val h = newCoordinator()
        val owner = FakeOwner("v1")

        assertNull(h.coordinator.name())
        h.coordinator.start(owner)
        assertNotNull(h.coordinator.name())
        h.coordinator.stop(owner)
        assertNull(h.coordinator.name())
    }

    @Test
    fun awaitOwnerReleasedCompletesOnStop() = runBlocking {
        val h = newCoordinator()
        val owner = FakeOwner("v1")

        h.coordinator.start(owner)
        val waiting = async { h.coordinator.awaitOwnerReleased(owner) }
        yield()
        assertFalse(waiting.isCompleted)

        h.coordinator.stop(owner)
        withTimeout(1_000) { waiting.await() }
        assertNull(h.coordinator.ownerIdentity())
    }

    @Test
    fun awaitOwnerReleasedCompletesOnOwnerReplacement() = runBlocking {
        val h = newCoordinator()
        val owner1 = FakeOwner("v1")
        val owner2 = FakeOwner("v2")

        h.coordinator.start(owner1)
        val waiting = async { h.coordinator.awaitOwnerReleased(owner1) }
        yield()
        assertFalse(waiting.isCompleted)

        h.coordinator.start(owner2)
        withTimeout(1_000) { waiting.await() }
        assertEquals(1, h.bindCalls)
        assertSame(owner2, h.coordinator.ownerIdentity())
        assertEquals("ep-1", h.coordinator.name())
    }

    @Test
    fun listenerFailureResetsServerStateSoNextStartBindsFreshSocket() {
        val h = newCoordinator()
        val owner1 = FakeOwner("v1")
        val owner2 = FakeOwner("v2")

        h.coordinator.start(owner1)
        val firstSocket = h.boundSockets[0]
        assertEquals("ep-1", h.coordinator.name())

        // Simulate unexpected accept() exit.
        h.exitCallbacks[0].invoke()
        assertFalse(h.coordinator.isActiveServer(firstSocket))
        assertNull(h.coordinator.name())
        // Existing owner identity stays tracked until its onDestroy calls stop().
        assertSame(owner1, h.coordinator.ownerIdentity())

        h.coordinator.stop(owner1)
        assertNull(h.coordinator.ownerIdentity())

        h.coordinator.start(owner2)
        assertEquals(2, h.bindCalls)
        assertEquals(2, h.launchCalls)
        assertEquals(listOf("ep-1", "ep-2"), h.boundNames)
        assertEquals("ep-2", h.coordinator.name())
        assertSame(owner2, h.coordinator.ownerIdentity())
        assertTrue(h.coordinator.isActiveServer(h.boundSockets[1]))

        // Stale exit callback from the first socket must not clear the fresh socket.
        h.exitCallbacks[0].invoke()
        assertTrue(h.coordinator.isActiveServer(h.boundSockets[1]))
        assertEquals("ep-2", h.coordinator.name())

        // Recovery with the same owner instance if the listener dies mid-service.
        h.exitCallbacks[1].invoke()
        assertNull(h.coordinator.name())
        h.coordinator.start(owner2)
        assertEquals(3, h.bindCalls)
        assertEquals("ep-3", h.coordinator.name())
        assertSame(owner2, h.coordinator.ownerIdentity())
    }

    @Test
    fun bindFailureLeavesCoordinatorCleanForNextAttempt() {
        val h = newCoordinator(
            bindOverride = { name, call ->
                if (call == 1) throw IOException("Address already in use")
                FakeSocket(name)
            },
        )
        val owner = FakeOwner("v1")

        try {
            h.coordinator.start(owner)
            fail("expected IOException on first bind")
        } catch (e: IOException) {
            assertEquals("Address already in use", e.message)
        }
        assertNull(h.coordinator.name())
        assertNull(h.coordinator.ownerIdentity())
        assertEquals(0, h.launchCalls)

        h.coordinator.start(owner)
        assertEquals(2, h.bindCalls)
        assertEquals(1, h.launchCalls)
        assertEquals("ep-2", h.coordinator.name())
        assertSame(owner, h.coordinator.ownerIdentity())
    }

    @Test
    fun launchFailureClosesSocketAndAllowsRecovery() {
        val h = newCoordinator(
            launchOverride = { _, _, call ->
                if (call == 1) throw IllegalStateException("dispatcher failed")
                Job()
            },
        )
        val owner = FakeOwner("v1")

        try {
            h.coordinator.start(owner)
            fail("expected IllegalStateException on first launch")
        } catch (e: IllegalStateException) {
            assertEquals("dispatcher failed", e.message)
        }
        assertTrue(h.boundSockets[0].closed)
        assertNull(h.coordinator.name())
        assertNull(h.coordinator.ownerIdentity())

        h.coordinator.start(owner)
        assertEquals(2, h.bindCalls)
        assertEquals(2, h.launchCalls)
        assertEquals("ep-2", h.coordinator.name())
        assertSame(owner, h.coordinator.ownerIdentity())
    }
}
