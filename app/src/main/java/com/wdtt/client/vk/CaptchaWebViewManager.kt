package com.wdtt.client

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * Управляет «невидимым» WebView для автоматического прохождения VK Smart Captcha.
 *
 * Один запрос = один свежий WebView:
 * 1. Создаёт WebView с рандомизированным fingerprint (UA, viewport)
 * 2. Загружает redirect_uri, ждёт короткую паузу загрузки
 * 3. Находит чекбокс "Я не робот" (label.vkc__Checkbox-module__Checkbox)
 * 4. Кликает в рандомную точку внутри label с коротким human-like таймингом
 * 5. JS-interceptor перехватывает captchaNotRobot.check → success_token
 * 6. Уничтожает WebView
 */
object CaptchaWebViewManager {

    private const val TAG = "CaptchaWV"
    const val AUTO_CAPTCHA_TIMEOUT_MS = 12_000L
    private const val CAPTCHA_TIMEOUT_MS = AUTO_CAPTCHA_TIMEOUT_MS
    private const val WV_CREATE_TIMEOUT_MS = 3000L
    const val ERROR_SLIDER_DETECTED = "slider_detected"
    const val ERROR_ELEMENT_NOT_FOUND = CaptchaAutoAttemptState.ERROR_ELEMENT_NOT_FOUND

    // Рандомизируемые параметры viewport (чтобы VK не видел одинаковый size)
    private val VIEWPORT_WIDTHS = intArrayOf(356, 358, 360, 362, 364, 366, 368)
    private val VIEWPORT_HEIGHTS = intArrayOf(376, 378, 380, 382, 384, 386, 388)

    // Пул Chrome-версий (minor builds) для варьирования
    private val CHROME_BUILDS = arrayOf(
        "146.0.0.0", "145.0.6422.60", "145.0.6422.53",
        "144.0.6367.78", "144.0.6367.61", "143.0.6312.99"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captchaMutex = Mutex()
    private val activeAttemptId = AtomicLong(0L)

    @Volatile
    private var isTunnelActive = false

    @Volatile
    private var appContext: Context? = null

    private data class PendingCaptcha(
        val attemptId: Long,
        val deferred: CompletableDeferred<Result<String>>,
    )

    private val pendingResult = AtomicReference<PendingCaptcha?>(null)
    private val pendingSolveRunnable = AtomicReference<Runnable?>(null)
    private val postClickSliderWatcher = AtomicReference<Runnable?>(null)

    @Volatile
    private var currentWebView: WebView? = null

    // Interceptor: перехватывает ответ captchaNotRobot.check → достаёт success_token
    private val interceptorJSCode = """
        (function() {
            if (window.__wdtt_interceptor_installed) return;
            window.__wdtt_interceptor_installed = true;

            const origFetch = window.fetch;
            window.fetch = async function() {
                const args = arguments;
                const url = args[0] || '';
                if (typeof url === 'string' && url.includes('captchaNotRobot.check')) {
                    const response = await origFetch.apply(this, args);
                    const clone = response.clone();
                    try {
                        const data = await clone.json();
                        if (data.response && data.response.success_token) {
                            window.WdttCaptcha.onSuccess(data.response.success_token);
                        } else if (
                            data.response &&
                            data.response.show_captcha_type === 'slider'
                        ) {
                            window.WdttCaptcha.onSliderDetected('check_response');
                        } else if (data.error) {
                            window.WdttCaptcha.onError(JSON.stringify(data.error));
                        }
                    } catch(e) {}
                    return response;
                }
                return origFetch.apply(this, args);
            };

            const origXHROpen = XMLHttpRequest.prototype.open;
            const origXHRSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
                this._wdtt_url = url;
                return origXHROpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
                const xhr = this;
                if (xhr._wdtt_url && xhr._wdtt_url.includes('captchaNotRobot.check')) {
                    xhr.addEventListener('load', function() {
                        try {
                            const data = JSON.parse(xhr.responseText);
                            if (data.response && data.response.success_token) {
                                window.WdttCaptcha.onSuccess(data.response.success_token);
                            } else if (
                                data.response &&
                                data.response.show_captcha_type === 'slider'
                            ) {
                                window.WdttCaptcha.onSliderDetected('check_response');
                            } else if (data.error) {
                                window.WdttCaptcha.onError(JSON.stringify(data.error));
                            }
                        } catch(e) {}
                    });
                }
                return origXHRSend.apply(this, arguments);
            };
        })();
    """.trimIndent()

    // ═══════════════════════════════════════════════════════════════
    // Lifecycle
    // ═══════════════════════════════════════════════════════════════

    fun onTunnelStart(context: Context) {
        appContext = context.applicationContext
        isTunnelActive = true
        Log.d(TAG, "Туннель активен")
    }

    fun onTunnelStop() {
        isTunnelActive = false
        cancelPendingResult("tunnel stopped")
        destroyCurrentWebView()
        appContext = null
        Log.d(TAG, "Туннель остановлен")
    }

    // ═══════════════════════════════════════════════════════════════
    // Публичный API
    // ═══════════════════════════════════════════════════════════════

    suspend fun solveCaptchaAsync(
        redirectUri: String,
        sessionToken: String,
        timeoutMs: Long = CAPTCHA_TIMEOUT_MS,
        onStep: (String) -> Unit = {},
    ): String {
        if (!isTunnelActive) throw IllegalStateException("WV не готов — туннель не активен")
        val ctx = appContext ?: throw IllegalStateException("WV не готов — контекст null")

        // Используем Mutex вместо AtomicBoolean: если запрашивается вторая капча до закрытия первой,
        // она просто подождет в очереди (несколько секунд), вместо того чтобы вылетать с ошибкой.
        return captchaMutex.withLock {
            try {
                withTimeout(timeoutMs) {
                    doSolveCaptcha(ctx, redirectUri, onStep)
                }
            } finally {
                activeAttemptId.incrementAndGet()
                pendingResult.set(null)
                destroyCurrentWebView()
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Внутренняя логика
    // ═══════════════════════════════════════════════════════════════

    private suspend fun doSolveCaptcha(context: Context, redirectUri: String, onStep: (String) -> Unit): String {
        val attemptId = activeAttemptId.incrementAndGet()
        val deferred = CompletableDeferred<Result<String>>()
        pendingResult.set(PendingCaptcha(attemptId, deferred))

        val webView = createWebViewSync(context, onStep, attemptId)
            ?: throw IllegalStateException("Не удалось создать WebView")

        Log.d(TAG, "WebView создан ✓")

        // Загружаем страницу капчи
        withContext(Dispatchers.Main) {
            webView.evaluateJavascript(interceptorJSCode, null)
            kotlinx.coroutines.delay(80)
            webView.loadUrl(redirectUri)
        }

        // Ждём success_token от JS-bridge
        try {
            val token = deferred.await().getOrThrow()
            Log.d(TAG, "Капча решена ✓")
            return token
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка: ${e::class.simpleName} — ${e.message}")
            throw e
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Создание WebView с рандомизированным fingerprint
    // ═══════════════════════════════════════════════════════════════

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebViewSync(context: Context, onStep: (String) -> Unit, attemptId: Long): WebView? {
        // Рандомизируем параметры для КАЖДОГО запроса
        val vw = VIEWPORT_WIDTHS[Random.nextInt(VIEWPORT_WIDTHS.size)]
        val vh = VIEWPORT_HEIGHTS[Random.nextInt(VIEWPORT_HEIGHTS.size)]
        val chromeBuild = CHROME_BUILDS[Random.nextInt(CHROME_BUILDS.size)]
        val ua = VkCaptchaWebViewUa.randomDesktop()

        Log.d(TAG, "Fingerprint: ${vw}x${vh}, Chrome/$chromeBuild")

        val latch = CountDownLatch(1)
        var webView: WebView? = null
        val timedOut = AtomicBoolean(false)
        val publishLock = Any()

        val createAction = Runnable {
            var created: WebView? = null
            try {
                if (timedOut.get() || !isTunnelActive) {
                    return@Runnable
                }
                val attemptState = CaptchaAutoAttemptState()
                val wv = WebView(context.applicationContext)
                created = wv
                if (timedOut.get() || !isTunnelActive) {
                    destroyWebViewOnMainThread(wv)
                    return@Runnable
                }
                wv.apply {
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        blockNetworkLoads = false
                        cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                        userAgentString = ua
                    }

                    addJavascriptInterface(CaptchaJSBridge(attemptId), "WdttCaptcha")

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(
                            view: WebView, url: String?, favicon: android.graphics.Bitmap?
                        ) {
                            super.onPageStarted(view, url, favicon)
                            view.evaluateJavascript(interceptorJSCode, null)
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)

                            val isCaptchaPage = url?.let {
                                it.contains("not_robot_captcha") ||
                                it.contains("id.vk.ru/captcha") ||
                                it.contains("not_robot")
                            } ?: false

                            if (isCaptchaPage) {
                                view.evaluateJavascript(interceptorJSCode, null)

                                if (currentWebView === view && isTunnelActive) {
                                    val nowMs = SystemClock.elapsedRealtime()
                                    if (!attemptState.onPageFinished(nowMs)) {
                                        return
                                    }
                                    Log.d(TAG, "Страница капчи загружена")
                                    // Быстрый auto-pass: WebView получает короткую паузу перед первым опросом DOM.
                                    val pageLoadDelay = 450L + Random.nextLong(0, 250)
                                    scheduleSolveRunnable(pageLoadDelay) {
                                        if (currentWebView === view && isTunnelActive) {
                                            solveCaptchaAutomatedSync(view, attemptState, attemptId)
                                        }
                                    }
                                }
                            }
                        }

                    }

                    webChromeClient = WebChromeClient()

                    measure(
                        View.MeasureSpec.makeMeasureSpec(vw, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(vh, View.MeasureSpec.EXACTLY)
                    )
                    layout(0, 0, vw, vh)
                    onResume()
                }
                val published = synchronized(publishLock) {
                    if (timedOut.get() || !isTunnelActive) {
                        false
                    } else {
                        webView = wv
                        currentWebView = wv
                        true
                    }
                }
                if (!published) {
                    destroyWebViewOnMainThread(wv)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка создания WebView: ${e.message}")
                created?.let { destroyWebViewOnMainThread(it) }
                synchronized(publishLock) {
                    webView = null
                }
            } finally {
                latch.countDown()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            createAction.run()
        } else {
            mainHandler.post(createAction)
        }

        val ok = latch.await(WV_CREATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!ok) {
            val orphaned = synchronized(publishLock) {
                timedOut.set(true)
                val wv = webView
                if (wv != null && currentWebView === wv) {
                    currentWebView = null
                }
                webView = null
                wv
            }
            mainHandler.removeCallbacks(createAction)
            if (orphaned != null) {
                mainHandler.post { destroyWebViewOnMainThread(orphaned) }
            }
            Log.e(TAG, "Таймаут создания WebView")
            return null
        }
        return synchronized(publishLock) { webView }
    }

    private fun scheduleSolveRunnable(delayMs: Long, block: () -> Unit) {
        val task = Runnable { block() }
        pendingSolveRunnable.getAndSet(task)?.let { mainHandler.removeCallbacks(it) }
        mainHandler.postDelayed(task, delayMs)
    }

    private fun destroyWebViewOnMainThread(wv: WebView) {
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            try { wv.removeJavascriptInterface("WdttCaptcha") } catch (_: Exception) {}
            wv.webViewClient = WebViewClient()
            wv.webChromeClient = null
            wv.onPause()
            wv.removeAllViews()
            wv.destroy()
            Log.d(TAG, "WebView уничтожен ✓")
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка уничтожения: ${e.message}")
        }
    }

    private fun destroyCurrentWebView() {
        val wv = currentWebView ?: return
        currentWebView = null
        pendingSolveRunnable.getAndSet(null)?.let { mainHandler.removeCallbacks(it) }
        postClickSliderWatcher.getAndSet(null)?.let { mainHandler.removeCallbacks(it) }

        val destroyAction = Runnable { destroyWebViewOnMainThread(wv) }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyAction.run()
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try { destroyAction.run() } finally { latch.countDown() }
            }
            latch.await(2000, TimeUnit.MILLISECONDS)
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Авто-решение: клик по чекбоксу «Я не робот»
    //
    // Структура VK капчи (из HTML):
    //   label.vkc__Checkbox-module__Checkbox          ← КЛИКАБЕЛЬНЫЙ label (~200x32px)
    //     input#not-robot-captcha-checkbox             ← скрытый checkbox
    //     div.vkc__Checkbox-module__Checkbox__iconBlock ← иконка чекбокса
    //     div.vkc__Checkbox-module__Checkbox__title     ← текст "Я не робот"
    //
    // Стратегия: находим ВЕСЬ label, получаем его размеры,
    // кликаем в РАНДОМНУЮ точку внутри него (не в центр).
    // ═══════════════════════════════════════════════════════════════

    private fun solveCaptchaAutomatedSync(
        webView: WebView,
        attemptState: CaptchaAutoAttemptState,
        attemptId: Long,
    ) {
        if (currentWebView !== webView || !isTunnelActive || activeAttemptId.get() != attemptId) return

        // Ищем кликабельный элемент чекбокса (label / input / role / data-testid / текст).
        // Если открыт slider/kaleidoscope — сразу fallback на ручной WV; если элемент так и не
        // появился за ~4с (несколько проверок), завершаем auto-попытку с captcha_element_not_found.
        val findLabelJS = CaptchaAutoAttemptState.buildFindCaptchaElementJs(ERROR_SLIDER_DETECTED)

        webView.evaluateJavascript(findLabelJS) { rawValue ->
            val result = rawValue?.replace("\"", "") ?: ""
            Log.d(TAG, "Label чекбокса: $result")

            if (currentWebView !== webView || !isTunnelActive || activeAttemptId.get() != attemptId) return@evaluateJavascript

            if (result == ERROR_SLIDER_DETECTED) {
                attemptState.onElementFound()
                Log.i(TAG, "Обнаружен слайдер — fallback на ручной WebView")
                notifyResult(attemptId, Result.failure(IllegalStateException(ERROR_SLIDER_DETECTED)))
                return@evaluateJavascript
            }

            val parts = result.split(",")
            val left = parts.getOrNull(0)?.toFloatOrNull()
            val top = parts.getOrNull(1)?.toFloatOrNull()
            val width = parts.getOrNull(2)?.toFloatOrNull()
            val height = parts.getOrNull(3)?.toFloatOrNull()

            if (result == "not_found" || left == null || top == null || width == null || height == null) {
                when (attemptState.onElementNotFound(SystemClock.elapsedRealtime())) {
                    CaptchaElementPollDecision.RETRY -> {
                        scheduleSolveRunnable(CaptchaAutoAttemptState.DEFAULT_ELEMENT_POLL_INTERVAL_MS) {
                            if (currentWebView === webView && isTunnelActive && activeAttemptId.get() == attemptId) {
                                solveCaptchaAutomatedSync(webView, attemptState, attemptId)
                            }
                        }
                    }
                    CaptchaElementPollDecision.FAIL_NOT_FOUND -> {
                        Log.w(TAG, "Элемент капчи не найден за ~4с — завершаем auto попытку")
                        notifyResult(attemptId, Result.failure(IllegalStateException(ERROR_ELEMENT_NOT_FOUND)))
                    }
                }
                return@evaluateJavascript
            }

            attemptState.onElementFound()

            // Рандомная точка внутри элемента (15-85% ширины, 25-75% высоты)
            val randX = left + width * (0.15f + Random.nextFloat() * 0.7f)
            val randY = top + height * (0.25f + Random.nextFloat() * 0.5f)

            Log.d(TAG, "Клик: (${randX.toInt()}, ${randY.toInt()}) в зоне ${width.toInt()}x${height.toInt()}")

            val thinkDelay = 320L + Random.nextLong(0, 220)

            scheduleSolveRunnable(thinkDelay) {
                if (currentWebView === webView && isTunnelActive && activeAttemptId.get() == attemptId) {
                    simulateHumanTouch(webView, randX, randY)
                    startPostClickSliderWatcher(webView, attemptId)
                }
            }
        }
    }

    private fun startPostClickSliderWatcher(webView: WebView, attemptId: Long) {
        postClickSliderWatcher.getAndSet(null)?.let { mainHandler.removeCallbacks(it) }

        var attemptsLeft = 14
        val watcher = object : Runnable {
            override fun run() {
                if (currentWebView !== webView || !isTunnelActive || activeAttemptId.get() != attemptId) return

                val detectSliderJS = """
                    (function() {
                        var slider = document.querySelector(
                            '[class*="SliderCaptcha"], [class*="Kaleidoscope"], ' +
                            '.vkc__SliderCaptcha-module__description, ' +
                            '.vkc__KaleidoscopeScreen-module__captchaId, ' +
                            '.vkc__SwipeButton-module__track'
                        );
                        if (slider) return 'slider';

                        var success = document.querySelector(
                            '[class*="success"], [class*="Success"], [class*="passed"], [class*="Passed"]'
                        );
                        if (success) return 'success_ui';

                        return 'none';
                    })();
                """.trimIndent()

                webView.evaluateJavascript(detectSliderJS) { rawValue ->
                    if (currentWebView !== webView || !isTunnelActive || activeAttemptId.get() != attemptId) return@evaluateJavascript

                    val result = rawValue?.replace("\"", "") ?: "none"
                    when (result) {
                        "slider" -> {
                            Log.i(TAG, "После checkbox появился слайдер — fallback на ручной WebView")
                            notifyResult(attemptId, Result.failure(IllegalStateException(ERROR_SLIDER_DETECTED)))
                        }
                        "success_ui" -> {
                            postClickSliderWatcher.set(null)
                        }
                        else -> {
                            attemptsLeft--
                            if (attemptsLeft > 0) {
                                mainHandler.postDelayed(this, 350L)
                            } else {
                                postClickSliderWatcher.set(null)
                            }
                        }
                    }
                }
            }
        }

        postClickSliderWatcher.set(watcher)
        mainHandler.postDelayed(watcher, 450L)
    }

    /**
     * Имитирует нативный тач как от пальца:
     * - ACTION_DOWN с рандомным pressure (0.5-0.9)
     * - Удержание 80-180мс (как палец на экране)
     * - ACTION_UP с лёгким смещением (палец дрожит)
     */
    private fun simulateHumanTouch(webView: WebView, cssX: Float, cssY: Float) {
        if (currentWebView !== webView) return

        val density = webView.resources.displayMetrics.density
        val physX = cssX * density
        val physY = cssY * density
        val downTime = SystemClock.uptimeMillis()

        // Рандомный pressure — палец нажимает с разной силой
        val pressure = 0.5f + Random.nextFloat() * 0.4f

        val downEvent = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, physX, physY, pressure, 1f, 0, 1f, 1f, 0, 0
        )
        downEvent.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(downEvent)
        downEvent.recycle()

        // Удержание пальца: 80-180мс
        val holdTime = 80L + Random.nextLong(0, 100)

        mainHandler.postDelayed({
            if (currentWebView === webView) {
                // Лёгкое смещение при отпускании (палец не стоит идеально на месте)
                val jitterX = physX + (-1f + Random.nextFloat() * 2f) * density
                val jitterY = physY + (-0.5f + Random.nextFloat() * 1f) * density

                val upEvent = MotionEvent.obtain(
                    downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                    jitterX, jitterY, 0f, 1f, 0, 1f, 1f, 0, 0
                )
                upEvent.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                webView.dispatchTouchEvent(upEvent)
                upEvent.recycle()
            }
        }, holdTime)
    }

    // ═══════════════════════════════════════════════════════════════
    // JS Bridge — вызывается из JavaScript background thread
    // ═══════════════════════════════════════════════════════════════

    private class CaptchaJSBridge(private val attemptId: Long) {
        @JavascriptInterface
        fun onSuccess(token: String) {
            Log.d(TAG, "JS: success_token получен (${token.length} символов)")
            notifyResult(attemptId, Result.success(token))
        }

        @JavascriptInterface
        fun onSliderDetected(source: String) {
            Log.i(TAG, "JS: обнаружен slider после auto-step ($source)")
            notifyResult(attemptId, Result.failure(IllegalStateException(ERROR_SLIDER_DETECTED)))
        }

        @JavascriptInterface
        fun onError(error: String) {
            Log.e(TAG, "JS: ошибка — $error")
            notifyResult(attemptId, Result.failure(Exception("VK: $error")))
        }
    }

    private fun notifyResult(attemptId: Long, result: Result<String>) {
        val current = pendingResult.get() ?: return
        if (current.attemptId != attemptId) return
        if (pendingResult.compareAndSet(current, null) && !current.deferred.isCompleted) {
            current.deferred.complete(result)
        }
    }

    private fun cancelPendingResult(reason: String) {
        val current = pendingResult.getAndSet(null) ?: return
        if (!current.deferred.isCompleted) {
            current.deferred.complete(Result.failure(CancellationException(reason)))
        }
    }
}
