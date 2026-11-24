package com.wdtt.client

import org.junit.Assert.*
import org.junit.Test

class CaptchaAutoAttemptStateTest {
    @Test fun deduplicatesBurstOfOnPageFinishedCallbacks() {
        val state = CaptchaAutoAttemptState(
            pageThrottleMs = 1_500L,
            elementSearchTimeoutMs = 4_000L,
            maxElementChecks = 8,
        )
        assertTrue(state.onPageFinished(1_000L))
        // Rapid burst within the same page load must be ignored.
        assertFalse(state.onPageFinished(1_050L))
        assertFalse(state.onPageFinished(1_100L))
        assertFalse(state.onPageFinished(2_600L))
    }

    @Test fun failsWithElementNotFoundAfterFourSecondSearchWindow() {
        val state = CaptchaAutoAttemptState(
            pageThrottleMs = 1_500L,
            elementSearchTimeoutMs = 4_000L,
            maxElementChecks = 8,
        )
        assertTrue(state.onPageFinished(10_000L))
        assertEquals(CaptchaElementPollDecision.RETRY, state.onElementNotFound(10_500L))
        assertEquals(CaptchaElementPollDecision.RETRY, state.onElementNotFound(11_000L))
        assertEquals(CaptchaElementPollDecision.RETRY, state.onElementNotFound(13_500L))
        assertEquals(CaptchaElementPollDecision.FAIL_NOT_FOUND, state.onElementNotFound(14_000L))
    }

    @Test fun failsWhenMaxElementChecksReached() {
        val state = CaptchaAutoAttemptState(
            pageThrottleMs = 1_500L,
            elementSearchTimeoutMs = 10_000L,
            maxElementChecks = 3,
        )
        assertTrue(state.onPageFinished(1_000L))
        assertEquals(CaptchaElementPollDecision.RETRY, state.onElementNotFound(1_200L))
        assertEquals(CaptchaElementPollDecision.RETRY, state.onElementNotFound(1_400L))
        assertEquals(CaptchaElementPollDecision.FAIL_NOT_FOUND, state.onElementNotFound(1_600L))
    }

    @Test fun elementFoundStopsFurtherPageFinishedTriggers() {
        val state = CaptchaAutoAttemptState()
        assertTrue(state.onPageFinished(1_000L))
        state.onElementFound()
        assertFalse(state.onPageFinished(5_000L))
    }

    @Test fun selectorScriptCoversExpandedCheckboxAndTextFallbacks() {
        val js = CaptchaAutoAttemptState.buildFindCaptchaElementJs("slider_detected")
        assertTrue(js.contains("label.vkc__Checkbox-module__Checkbox"))
        assertTrue(js.contains("label[for=\"not-robot-captcha-checkbox\"]"))
        assertTrue(js.contains("#not-robot-captcha-checkbox"))
        assertTrue(js.contains("input[type=\"checkbox\"]"))
        assertTrue(js.contains("[role=\"checkbox\"]"))
        assertTrue(js.contains("[data-testid*=\"checkbox\"]"))
        assertTrue(js.contains("не робот"))
        assertTrue(js.contains("not a robot"))
    }

    @Test fun autoCaptchaTimeoutIsTwelveSeconds() {
        assertEquals(12_000L, CaptchaWebViewManager.AUTO_CAPTCHA_TIMEOUT_MS)
    }
}
