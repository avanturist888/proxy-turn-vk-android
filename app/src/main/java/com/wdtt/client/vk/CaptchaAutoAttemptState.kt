package com.wdtt.client

enum class CaptchaElementPollDecision {
    RETRY,
    FAIL_NOT_FOUND,
}

/**
 * Per-WebView state for automated VK captcha solving:
 * - Deduplicates rapid bursts of onPageFinished callbacks.
 * - Bounds element-lookup polling to ~4 seconds so missing captcha elements
 *   fail fast with captcha_element_not_found instead of burning the full timeout.
 */
class CaptchaAutoAttemptState(
    private val pageThrottleMs: Long = DEFAULT_PAGE_THROTTLE_MS,
    private val elementSearchTimeoutMs: Long = DEFAULT_ELEMENT_SEARCH_TIMEOUT_MS,
    private val maxElementChecks: Int = DEFAULT_MAX_ELEMENT_CHECKS,
) {
    companion object {
        const val ERROR_ELEMENT_NOT_FOUND = "captcha_element_not_found"
        const val DEFAULT_PAGE_THROTTLE_MS = 1_500L
        const val DEFAULT_ELEMENT_SEARCH_TIMEOUT_MS = 4_000L
        const val DEFAULT_ELEMENT_POLL_INTERVAL_MS = 500L
        const val DEFAULT_MAX_ELEMENT_CHECKS = 8

        fun buildFindCaptchaElementJs(sliderError: String): String = """
            (function() {
                var slider = document.querySelector(
                    '[class*="SliderCaptcha"], [class*="Kaleidoscope"], ' +
                    '.vkc__SliderCaptcha-module__description, ' +
                    '.vkc__KaleidoscopeScreen-module__captchaId, ' +
                    '.vkc__SwipeButton-module__track'
                );
                if (slider) return '$sliderError';

                function isVisible(node) {
                    if (!node) return false;
                    var rect = node.getBoundingClientRect();
                    var style = window.getComputedStyle(node);
                    return rect.width >= 5 && rect.height >= 5 &&
                        style.display !== 'none' &&
                        style.visibility !== 'hidden' &&
                        style.opacity !== '0';
                }

                function resolveClickable(node) {
                    if (!node) return null;
                    if (isVisible(node)) return node;
                    if (node.closest) {
                        var parentLabel = node.closest('label');
                        if (isVisible(parentLabel)) return parentLabel;
                    }
                    if (node.id) {
                        var explicitLabel = document.querySelector('label[for="' + node.id + '"]');
                        if (isVisible(explicitLabel)) return explicitLabel;
                    }
                    return null;
                }

                function findByText() {
                    var nodes = document.querySelectorAll('label, button, [role="button"], [role="checkbox"]');
                    for (var i = 0; i < nodes.length; i++) {
                        var n = nodes[i];
                        var txt = (n.innerText || n.textContent || '').trim().toLowerCase();
                        if ((txt.indexOf('не робот') !== -1 || txt.indexOf('not a robot') !== -1) && isVisible(n)) {
                            return n;
                        }
                    }
                    return null;
                }

                var selectors = [
                    'label.vkc__Checkbox-module__Checkbox',
                    'label[for="not-robot-captcha-checkbox"]',
                    '#not-robot-captcha-checkbox',
                    'input[type="checkbox"]',
                    '[role="checkbox"]',
                    '[data-testid*="checkbox"]'
                ];

                var el = null;
                for (var s = 0; s < selectors.length; s++) {
                    var found = document.querySelector(selectors[s]);
                    if (!found) continue;
                    var clickable = resolveClickable(found);
                    if (clickable) {
                        el = clickable;
                        break;
                    }
                }
                if (!el) el = findByText();
                if (!el) return 'not_found';

                var rect = el.getBoundingClientRect();
                return rect.left + ',' + rect.top + ',' + rect.width + ',' + rect.height;
            })();
        """.trimIndent()
    }

    private var lastPageFinishedAtMs = -1L
    private var searchStartedAtMs = -1L
    private var solveActive = false
    private var completed = false
    private var notFoundChecks = 0

    @Synchronized
    fun onPageFinished(nowMs: Long): Boolean {
        if (completed || solveActive) return false
        if (lastPageFinishedAtMs >= 0L && nowMs - lastPageFinishedAtMs < pageThrottleMs) {
            return false
        }
        lastPageFinishedAtMs = nowMs
        searchStartedAtMs = nowMs
        notFoundChecks = 0
        solveActive = true
        return true
    }

    @Synchronized
    fun onElementFound() {
        completed = true
        solveActive = false
    }

    @Synchronized
    fun onElementNotFound(nowMs: Long): CaptchaElementPollDecision {
        if (completed) return CaptchaElementPollDecision.RETRY
        if (searchStartedAtMs < 0L) searchStartedAtMs = nowMs
        notFoundChecks++
        val elapsedMs = nowMs - searchStartedAtMs
        if (elapsedMs >= elementSearchTimeoutMs || notFoundChecks >= maxElementChecks) {
            completed = true
            solveActive = false
            return CaptchaElementPollDecision.FAIL_NOT_FOUND
        }
        return CaptchaElementPollDecision.RETRY
    }
}
