package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnLogClassifyTest {
    @Test
    fun quotaAndFailuresAreErrors() {
        assertTrue(isTurnLogError("Квота relay исчерпана, повтор через 16s: TURN allocate: error 486: Allocation Quota Reached"))
        assertTrue(isTurnLogError("allocate failed (error 486: Allocation Quota Reached)"))
        assertTrue(isTurnLogError("Ошибка allocation/кредов, обновляем TURN-креды и повторяем (попытка 2): x"))
        assertTrue(isTurnLogError("Не удалось обновить креды после TURN quota: timeout"))
        assertTrue(isTurnLogError("Allocate вернул неполный ответ, обновляем TURN-креды и повторяем (попытка 1): x"))
    }

    @Test
    fun informationalTurnLinesAreNotErrorsAndDoNotTouchPipelineOrLogcat() {
        val samples = listOf(
            "[TURN] Креды обновлены после TURN quota, TURN urls=2",
            "[TURN] Креды обновлены после TURN allocation error, TURN urls=1",
            "[ВОРКЕР #2] [TURN] Креды уже обновлены, повторяю на новых",
            "[TURN] TCP недоступен (dial tcp 192.0.2.1:443: connection refused), откат на UDP",
        )
        for (line in samples) {
            val d = classifyGoTurnLine(line, activeWorkers = 0)
            assertFalse("must not be error: $line", d.isError)
            assertFalse("must not fail TURN step: $line", d.failTurnStep)
            assertNull("informational line must not log warning: $line", d.logcatLine)
            assertTrue(d.logMessage.startsWith("[TURN] "))
        }
    }

    @Test
    fun turnLineRedactsLongSecretsForBothUiAndLogcat() {
        val secret = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcd"
        val errLine = "[ВОРКЕР #1] [TURN] Квота relay исчерпана token=$secret: error 486: Allocation Quota Reached"
        val errDecision = classifyGoTurnLine(errLine, activeWorkers = 0)
        assertTrue(errDecision.isError)
        assertTrue(errDecision.failTurnStep)
        assertNotNull(errDecision.logcatLine)
        assertFalse(errDecision.logMessage.contains(secret))
        assertFalse(errDecision.logcatLine!!.contains(secret))
        assertTrue(errDecision.logMessage.contains("<…>"))
        assertTrue(errDecision.logcatLine!!.contains("<…>"))

        // При живых воркерах ошибка TURN пишется в оба лога, но не ломает схему.
        val activeDecision = classifyGoTurnLine(errLine, activeWorkers = 2)
        assertTrue(activeDecision.isError)
        assertFalse(activeDecision.failTurnStep)
        assertNotNull(activeDecision.logcatLine)

        // Справочная строка тоже очищается от длинных токенов.
        val infoLine = "[TURN] TCP недоступен (token=$secret connection refused), откат на UDP"
        val infoDecision = classifyGoTurnLine(infoLine, activeWorkers = 0)
        assertFalse(infoDecision.isError)
        assertFalse(infoDecision.logMessage.contains(secret))
        assertTrue(infoDecision.logMessage.contains("<…>"))
    }

    @Test
    fun dtlsConnectedMatchesRealGoFormatAndLegacyFormat() {
        assertTrue(isDtlsConnectedLogLine("[ВОРКЕР #1] [DTLS] Соединение установлено ✓"))
        assertTrue(isDtlsConnectedLogLine("DTLS ОК"))
        assertFalse(isDtlsConnectedLogLine("[ВОРКЕР #1] [DTLS] Рукопожатие (Handshake)..."))
    }

    @Test
    fun relayAThen486BThenRelayBKeepsDtlsAndTimerClean() {
        // Старт на шаге TURN.
        var state = ConnectionPipelineState(
            visible = true,
            current = ConnectionStep.TURN,
            completed = setOf(ConnectionStep.DNS, ConnectionStep.VK, ConnectionStep.WRAP),
        )

        // Группа A получила Relay → схема идёт в DTLS, взводится таймер DTLS.
        val afterRelayA = applyPipelineAdvance(state, ConnectionStep.TURN, ConnectionStep.DTLS)
        assertEquals(ConnectionStep.DTLS, afterRelayA.state.current)
        assertNull(afterRelayA.state.failed)
        assertEquals(PipelineTimerAction.ARM, afterRelayA.timerAction)
        state = afterRelayA.state

        // До первого активного воркера группа B получила 486 → шаг TURN уже пройден,
        // ошибка TURN не должна портить DTLS и отменять таймер DTLS.
        val after486B = applyPipelineFailure(state, ConnectionStep.TURN)
        assertEquals(ConnectionStep.DTLS, after486B.state.current)
        assertNull(after486B.state.failed)
        assertEquals(PipelineTimerAction.KEEP, after486B.timerAction)
        state = after486B.state

        // Позже группа B успешно получает Relay → остаётся DTLS, failed == null, таймер не трогается.
        val afterRelayB = applyPipelineAdvance(state, ConnectionStep.TURN, ConnectionStep.DTLS)
        assertEquals(ConnectionStep.DTLS, afterRelayB.state.current)
        assertNull(afterRelayB.state.failed)
        assertEquals(PipelineTimerAction.KEEP, afterRelayB.timerAction)
        state = afterRelayB.state

        // Реальная строка Go о готовом DTLS переводит схему на WORKERS.
        assertTrue(isDtlsConnectedLogLine("[ВОРКЕР #1] [DTLS] Соединение установлено ✓"))
        val afterDtlsOk = applyPipelineAdvance(state, ConnectionStep.DTLS, ConnectionStep.WORKERS)
        assertEquals(ConnectionStep.WORKERS, afterDtlsOk.state.current)
        assertNull(afterDtlsOk.state.failed)
        assertEquals(PipelineTimerAction.ARM, afterDtlsOk.timerAction)
    }

    @Test
    fun quotaFailOnTurnCancelsTimerAndSurvivesGroup2CredsUntilRelayRecovers() {
        var state = ConnectionPipelineState(
            visible = true,
            current = ConnectionStep.TURN,
            completed = setOf(ConnectionStep.DNS, ConnectionStep.VK, ConnectionStep.WRAP),
        )

        // 486 на шаге TURN ставит failed=TURN и снимает таймер шага на время backoff.
        val after486 = applyPipelineFailure(state, ConnectionStep.TURN)
        assertEquals(ConnectionStep.TURN, after486.state.current)
        assertEquals(ConnectionStep.TURN, after486.state.failed)
        assertEquals(PipelineTimerAction.CANCEL, after486.timerAction)
        state = after486.state

        // «Креды OK» второй группы (VK → WRAP) не откатывает схему и не взводит таймер.
        val afterCreds2 = applyPipelineAdvance(state, ConnectionStep.VK, ConnectionStep.WRAP)
        assertEquals(ConnectionStep.TURN, afterCreds2.state.current)
        assertEquals(ConnectionStep.TURN, afterCreds2.state.failed)
        assertEquals(PipelineTimerAction.KEEP, afterCreds2.timerAction)
        state = afterCreds2.state

        // Справочная строка «Креды обновлены» схему не трогает (classifyGoTurnLine -> failTurnStep=false).
        val infoTurn = classifyGoTurnLine("[TURN] Креды обновлены после TURN quota, TURN urls=2", activeWorkers = 0)
        assertFalse(infoTurn.isError)
        assertFalse(infoTurn.failTurnStep)

        // Успешный «Relay:» снимает ошибку TURN и переводит схему на DTLS с новым таймером.
        val afterRelay = applyPipelineAdvance(state, ConnectionStep.TURN, ConnectionStep.DTLS)
        assertEquals(ConnectionStep.DTLS, afterRelay.state.current)
        assertNull(afterRelay.state.failed)
        assertEquals(PipelineTimerAction.ARM, afterRelay.timerAction)
    }

    /** «[WRAP] Ключ выведен…» приходит при запуске, до получения кредов, и больше не повторяется. */
    @Test
    fun advanceSkipsStepsCompletedInAdvance() {
        val atVk = ConnectionPipelineState(
            visible = true,
            current = ConnectionStep.VK,
            completed = setOf(ConnectionStep.DNS, ConnectionStep.WRAP),
        )
        fun assertAdvance(expected: ConnectionStep, state: ConnectionPipelineState) {
            val adv = applyPipelineAdvance(state, ConnectionStep.VK, ConnectionStep.WRAP)
            assertEquals(expected, adv.state.current)
            assertEquals(state.completed + ConnectionStep.VK, adv.state.completed)
            assertEquals(PipelineTimerAction.ARM, adv.timerAction)
        }

        assertAdvance(ConnectionStep.TURN, atVk)
        // WRAP ещё не завершён — обычный порядок.
        assertAdvance(ConnectionStep.WRAP, atVk.copy(completed = setOf(ConnectionStep.DNS)))

        val turnDone = atVk.copy(completed = atVk.completed + ConnectionStep.TURN)
        assertAdvance(ConnectionStep.DTLS, turnDone)
        assertAdvance(ConnectionStep.WORKERS, turnDone.copy(dtlsUsed = false))
    }

    @Test
    fun turnAndDtlsStepsOutlastGoClientRetries() {
        assertEquals(25_000L, TunnelManager.pipelineTimeoutFor(ConnectionStep.TURN))
        assertEquals(25_000L, TunnelManager.pipelineTimeoutFor(ConnectionStep.DTLS))
        assertEquals(25_000L, TunnelManager.pipelineTimeoutFor(ConnectionStep.RAW))
        assertEquals(30_000L, TunnelManager.pipelineTimeoutFor(ConnectionStep.VK))
        for (step in listOf(ConnectionStep.DNS, ConnectionStep.WRAP, ConnectionStep.VPN, ConnectionStep.SOCKS)) {
            assertEquals(10_000L, TunnelManager.pipelineTimeoutFor(step))
        }
    }

    @Test
    fun pipelineAdvancesStrictlyForwardAndLateFailuresDoNotRegressDone() {
        assertTrue(pipelineAdvancesTo(null, ConnectionStep.DNS))
        assertTrue(pipelineAdvancesTo(null, ConnectionStep.WRAP))
        assertTrue(pipelineAdvancesTo(ConnectionStep.DNS, ConnectionStep.WRAP))
        assertTrue(pipelineAdvancesTo(ConnectionStep.VK, ConnectionStep.WRAP))
        assertTrue(pipelineAdvancesTo(ConnectionStep.CAPTCHA, ConnectionStep.WRAP))
        assertTrue(pipelineAdvancesTo(ConnectionStep.TURN, ConnectionStep.DTLS))
        assertTrue(pipelineAdvancesTo(ConnectionStep.DTLS, ConnectionStep.WORKERS))
        assertTrue(pipelineAdvancesTo(ConnectionStep.WORKERS, ConnectionStep.VPN))

        val doneState = ConnectionPipelineState(
            visible = true,
            current = ConnectionStep.DONE,
            completed = setOf(
                ConnectionStep.DNS, ConnectionStep.VK, ConnectionStep.WRAP,
                ConnectionStep.TURN, ConnectionStep.DTLS, ConnectionStep.WORKERS,
                ConnectionStep.VPN, ConnectionStep.DONE,
            ),
        )
        for (pair in listOf(
            ConnectionStep.VK to ConnectionStep.WRAP,
            ConnectionStep.TURN to ConnectionStep.DTLS,
            ConnectionStep.DTLS to ConnectionStep.WORKERS,
            ConnectionStep.WORKERS to ConnectionStep.VPN,
        )) {
            val adv = applyPipelineAdvance(doneState, pair.first, pair.second)
            assertEquals(ConnectionStep.DONE, adv.state.current)
            assertNull(adv.state.failed)
            assertEquals(PipelineTimerAction.KEEP, adv.timerAction)
        }
        for (step in listOf(ConnectionStep.DNS, ConnectionStep.VK, ConnectionStep.TURN, ConnectionStep.DTLS, ConnectionStep.VPN)) {
            val fail = applyPipelineFailure(doneState, step)
            assertEquals(ConnectionStep.DONE, fail.state.current)
            assertNull(fail.state.failed)
            assertEquals(PipelineTimerAction.KEEP, fail.timerAction)
        }

        // Ошибка DNS из Go во время шага VK допустима (maxCurrentStep = VK), но не после WRAP.
        val vkState = ConnectionPipelineState(visible = true, current = ConnectionStep.VK)
        val dnsAtVk = applyPipelineFailure(vkState, ConnectionStep.DNS, maxCurrentStep = ConnectionStep.VK)
        assertEquals(ConnectionStep.DNS, dnsAtVk.state.failed)
        assertEquals(PipelineTimerAction.CANCEL, dnsAtVk.timerAction)

        val wrapState = ConnectionPipelineState(visible = true, current = ConnectionStep.WRAP)
        val dnsAtWrap = applyPipelineFailure(wrapState, ConnectionStep.DNS, maxCurrentStep = ConnectionStep.VK)
        assertNull(dnsAtWrap.state.failed)
        assertEquals(PipelineTimerAction.KEEP, dnsAtWrap.timerAction)
    }
}
