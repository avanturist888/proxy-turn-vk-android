package com.wdtt.client

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RecoverySessionTest {
    @Test fun stopInvalidatesReconnectEvenWhenCleanupIgnoresCancellation() = runBlocking {
        val session = SessionGeneration()
        val old = session.incrementAndGet()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val reconnect = launch {
            try {
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                    session.requireCurrent(old)
                    events += "old-start"
                }
            } catch (_: CancellationException) { events += "old-retired" }
        }
        entered.await()
        session.incrementAndGet() // Stop revokes the old work before cancellation/join.
        reconnect.cancel()
        val replacement = launch {
            reconnect.join()
            val current = session.incrementAndGet()
            session.requireCurrent(current)
            events += "new-start"
        }
        yield()
        assertTrue(events.isEmpty()) // Replacement cannot overlap retiring work.
        release.complete(Unit)
        replacement.join()
        assertEquals(listOf("old-retired", "new-start"), events)
    }

    @Test fun bufferedOldConfigCannotBorrowNewSessionIdentity() = runBlocking {
        val session = SessionGeneration()
        val capturedAtReaderCreation = session.incrementAndGet()
        val queued = CompletableDeferred<Unit>()
        val apply = CompletableDeferred<Unit>()
        var applied = false
        val callback = launch {
            queued.complete(Unit)
            apply.await()
            session.requireCurrent(capturedAtReaderCreation)
            applied = true
        }
        queued.await()
        session.incrementAndGet() // Fallback accepts another server before callback runs.
        apply.complete(Unit)
        callback.join()
        assertFalse(applied)
    }

    @Test fun repeatedChallengesCannotExtendHardAttemptLimit() {
        val budget = RecoveryBudget(0)
        assertFalse(budget.expired(10_000, true))
        assertFalse(budget.expired(15_000, false))
        assertFalse(budget.expired(30_000, true))
        assertFalse(budget.expired(35_000, false))
        assertTrue(budget.expired(60_000, true))
        val connected = RecoveryBudget(1000)
        assertFalse(connected.expired(2000, true))
        assertTrue(connected.expired(22_000, true))
    }

    @Test fun teamsColdStartGetsExtendedBudgetInAutomaticAndSoftRecovery() {
        assertEquals(180_000L, recoveryAttemptBudgetMs(explicitFirstAttempt = true, teamsMode = false))
        assertEquals(180_000L, recoveryAttemptBudgetMs(explicitFirstAttempt = true, teamsMode = true))
        assertEquals(60_000L, recoveryAttemptBudgetMs(explicitFirstAttempt = false, teamsMode = false))
        assertEquals(150_000L, recoveryAttemptBudgetMs(explicitFirstAttempt = false, teamsMode = true))

        // Холодный вход VK Teams за 70с не обрывается автоматическим восстановлением, но ограничен 150с.
        val autoTeams = RecoveryBudget(0, recoveryAttemptBudgetMs(explicitFirstAttempt = false, teamsMode = true), 20_000L)
        assertFalse(autoTeams.expired(70_000L, false))
        assertFalse(autoTeams.expired(120_000L, false))
        assertTrue(autoTeams.expired(150_000L, false))

        assertEquals(150_000L, recoveryBusyBudgetMs(teamsMode = true))
        assertEquals(60_000L, recoveryBusyBudgetMs(teamsMode = false))

        assertEquals(150_000L, zeroWorkersWatchdogLimitMs(teamsMode = true, everActive = false))
        assertEquals(90_000L, zeroWorkersWatchdogLimitMs(teamsMode = true, everActive = true))
        assertEquals(90_000L, zeroWorkersWatchdogLimitMs(teamsMode = false, everActive = false))

        assertEquals(140_000L, awaitTransportReadyTimeoutMs(teamsMode = true))
        assertEquals(20_000L, awaitTransportReadyTimeoutMs(teamsMode = false))
    }

    @Test fun softReconnectWaitsForCurrentGenerationEvenWhileOldWireGuardStaysUp() = runBlocking {
        // Старый интерфейс WireGuard остаётся UP (preserveVpn = true),
        // а холодный вход VK Teams нового поколения отдаёт конфиг на 70-й секунде.
        val timeoutMs = awaitTransportReadyTimeoutMs(teamsMode = true)
        val busyBudget = RecoveryBudget(0L, attemptMs = recoveryBusyBudgetMs(teamsMode = true))
        val session = SessionGeneration()
        val oldGen = session.incrementAndGet()
        val newGen = session.incrementAndGet()
        var configuredGen = oldGen
        var nowMs = 0L

        awaitGenerationTransportReady(
            expectedGeneration = newGen,
            timeoutMs = timeoutMs,
            nowMs = { nowMs },
            sleepMs = { step ->
                nowMs += step
                assertFalse("busyBudget expired before 70s config delivery at ${nowMs}ms", busyBudget.expired(nowMs, false))
                if (nowMs >= 70_000L) {
                    configuredGen = newGen
                }
            },
            requireCurrent = { session.requireCurrent(newGen) },
            configuredGeneration = { configuredGen },
            interfaceReady = { true }, // Сохранённый старый WireGuard постоянно UP
            processAlive = { true },
            processDiedMessage = "died",
            timeoutMessage = "timeout",
        )
        assertEquals(70_000L, nowMs)
        assertEquals(newGen, configuredGen)

        // Если новое поколение так и не получило конфиг за 140с, ожидание завершается таймаутом,
        // даже если старый WireGuard остаётся UP.
        var stuckNowMs = 0L
        try {
            awaitGenerationTransportReady(
                expectedGeneration = newGen,
                timeoutMs = timeoutMs,
                nowMs = { stuckNowMs },
                sleepMs = { step -> stuckNowMs += step },
                requireCurrent = { session.requireCurrent(newGen) },
                configuredGeneration = { oldGen },
                interfaceReady = { true },
                processAlive = { true },
                processDiedMessage = "died",
                timeoutMessage = "timeout",
            )
            fail("stale UP WireGuard must not satisfy timeout wait for new generation")
        } catch (e: IllegalStateException) {
            assertEquals("timeout", e.message)
            assertEquals(140_000L, stuckNowMs)
        }

        // Если конфиг нового поколения пришёл уже после истечения дедлайна (в т.ч. во время
        // приостанавливаемой проверки watchdogState), ожидание строго завершается таймаутом.
        var lateNowMs = 139_950L
        var lateConfiguredGen = oldGen
        try {
            awaitGenerationTransportReady(
                expectedGeneration = newGen,
                timeoutMs = 100L,
                nowMs = { lateNowMs },
                sleepMs = { step -> lateNowMs += step },
                requireCurrent = { session.requireCurrent(newGen) },
                configuredGeneration = { lateConfiguredGen },
                interfaceReady = {
                    yield()
                    lateNowMs += 200L
                    lateConfiguredGen = newGen
                    true
                },
                processAlive = { true },
                processDiedMessage = "died",
                timeoutMessage = "timeout",
            )
            fail("completion after deadline must still time out")
        } catch (e: IllegalStateException) {
            assertEquals("timeout", e.message)
        }

        // Отмена поколения (Stop) немедленно прерывает ожидание.
        session.incrementAndGet()
        try {
            awaitGenerationTransportReady(
                expectedGeneration = newGen,
                timeoutMs = timeoutMs,
                nowMs = { 0L },
                sleepMs = { },
                requireCurrent = { session.requireCurrent(newGen) },
                configuredGeneration = { oldGen },
                interfaceReady = { true },
                processAlive = { true },
                processDiedMessage = "died",
                timeoutMessage = "timeout",
            )
            fail("superseded generation must cancel transport ready wait")
        } catch (_: CancellationException) {
        }
    }

    @Test fun explicitParametersStayFirstAndSavedProfilesContinueAfterSelection() {
        assertEquals(listOf("third", "first", "second"), recoveryProfileOrder(listOf("first", "second", "third"), "second"))
        assertEquals(listOf("first", "second"), recoveryProfileOrder(listOf("first", "second"), "custom"))
        assertEquals(listOf("only"), recoveryProfileOrder(listOf("only"), "only"))
    }

    @Test fun manualLoadingRevokesOldLoopAndCannotBeOvertakenBySystemStart() {
        val requests = RecoveryCommandGate()
        val oldLoop = requests.beginLoop()!!
        requests.nextAttempt(oldLoop)
        val manual = requests.beginManual()
        assertNull(requests.nextAttempt(oldLoop))
        assertNull(requests.beginLoop())
        assertEquals(manual, requests.get())
        assertTrue(requests.finishManual(manual))
        val newLoop = requests.beginLoop()!!
        assertNull(requests.nextAttempt(oldLoop))
        assertNotNull(requests.nextAttempt(newLoop))
    }

    @Test fun stopRejectsQueuedManualCommandAndLateProcessPublication() {
        val requests = RecoveryCommandGate()
        val manual = requests.beginManual()
        requests.invalidate()
        assertFalse(requests.finishManual(manual))
        val session = SessionGeneration()
        val startup = session.incrementAndGet()
        session.incrementAndGet()
        var published = false
        try {
            session.withCurrent(startup) { published = true }
            fail("stopped startup must not publish")
        } catch (_: CancellationException) { }
        assertFalse(published)
    }

    @Test fun internalWarmupNeverBecomesAnOsRequestBecauseAlwaysOnIsEnabled() {
        assertFalse(isSystemVpnStart(false, false, true))
        assertTrue(isSystemVpnStart(true, false, true))
        assertTrue(isSystemVpnStart(false, true, true))
        assertFalse(isSystemVpnStart(false, true, false))
    }

    @Test fun stickyServiceCannotUndoExplicitStopButSystemAlwaysOnCanStart() {
        assertFalse(shouldResumeConnection(false, true, false))
        assertTrue(shouldResumeConnection(false, true, true))
        assertTrue(shouldResumeConnection(true, false, false))
        assertFalse(shouldResumeConnection(false, false, true)) // Internal warmup is not a connect request.
    }

    @Test fun ownerRetirementWaitsForIdentityAndTimesOutWithoutWarmup() = runBlocking {
        val owners = OwnerLifetime<Any>()
        val old = Any()
        val next = Any()
        owners.replace(old)
        var warmed = false
        val waiting = launch { owners.awaitReleased(old); warmed = true }
        yield()
        assertFalse(warmed)
        owners.replace(next)
        waiting.join()
        assertTrue(warmed)
        assertSame(next, owners.current)
        try {
            owners.awaitReleased(next, 10)
            fail("live owner cannot be declared retired")
        } catch (_: TimeoutCancellationException) { }
        assertSame(next, owners.current)
    }

    @Test fun stopDuringControlFlowDoesNotRestoreOldVpn() = runBlocking {
        val session = SessionGeneration()
        val control = ControlPlaneBootstrap()
        val old = session.incrementAndGet()
        val entered = CompletableDeferred<Unit>()
        var restored = false
        val job = launch {
            control.run(release = {}, restore = { if (session.get() == old) restored = true }) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        session.incrementAndGet()
        job.cancelAndJoin()
        assertFalse(restored)
        assertFalse(control.active)
    }
}
