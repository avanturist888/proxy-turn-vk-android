package com.wdtt.client

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow

import androidx.compose.runtime.Stable

@Stable
data class LogEntry(
    val key: String,
    val message: String,
    val count: Int = 1,
    val priority: Int = 99, // 0 - Creds, 1 - DTLS, 2 - Ready, 3 - Stats, 99 - Errors/Other
    val isError: Boolean = false
)

object TunnelManager {
    // Shared supervisor; connection jobs carry the generation that owns their effects.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var process: Process? = null
    private val readerJobs = OwnedJobs<Process>()
    private var watchdogJob: Job? = null
    private var detailedLogsJob: Job? = null
    private var wgHelper: WireGuardHelper? = null
    
    @Volatile
    private var isDetailedLogsEnabled = false
    @Volatile
    private var isConnectionPipelineEnabled = true

    // Error counters for circuit breaker
    private var floodCount = 0
    private var mismatchCount = 0
    private var refusedCount = 0
    private var currentHashErrorCount = 0
    private var wrapAuthTimeoutCount = 0
    private var processStartedAtMs = 0L
    @Volatile private var lastActiveAtMs = 0L
    @Volatile private var lastStatsReceivedAtMs = 0L
    @Volatile private var lastUplinkMb = 0.0
    @Volatile private var lastDownlinkMb = 0.0
    @Volatile private var lastRxBytes = 0L
    @Volatile private var lastTxBytes = 0L
    @Volatile private var lastUplinkChangedAtMs = 0L
    @Volatile private var lastDownlinkChangedAtMs = 0L
    private var lastReconnectAtMs = 0L
    private val reconnectMutex = Mutex()
    private val processStdinLock = Any()
    private val screenStateSync = ScreenStateStdinSync<Process>()
    private val controlPlane = ControlPlaneBootstrap()
    private val connectionGeneration = SessionGeneration()
    private val recoveryState = TransportRecoveryState()
    val controlPlaneBootstrapInProgress: Boolean get() = controlPlane.active
    private var keepWireGuardOnNextConfig: Boolean
        get() = recoveryState.keepWireGuardOnNextConfig
        set(value) { recoveryState.keepWireGuardOnNextConfig = value }
    private var preservedWireGuardConfig: String?
        get() = recoveryState.preservedWireGuardConfig
        set(value) { recoveryState.preservedWireGuardConfig = value }
    private var preserveVpnDuringReconnect: Boolean
        get() = recoveryState.preservingVpn
        set(value) { recoveryState.preservingVpn = value }

    private const val STALE_STATS_MS = 90_000L
    private const val HEALTH_CHECK_GRACE_MS = 120_000L
    private const val MIN_RECONNECT_INTERVAL_MS = 10_000L
    private var activeHashIndex = 0 // 0: primary, 1: secondary
    private var currentParams: TunnelParams? = null
    // Имя unix-сокета (без "@") для передачи TUN fd в go_client в режиме rawtun.
    // Генерируется заново на каждый запуск в start(), читается в startLogReader().
    @Volatile
    private var rawTunSockName: String = ""
    private var lastContext: java.lang.ref.WeakReference<Context>? = null
    private var forceRegenerateUA = false // принудительная перегенерация UA при ошибках
    private var currentCaptchaMode = "wv" // режим обхода капчи: "wv" или "rjs"
    private var currentCaptchaSolveMethod = "auto" // "manual" или "auto"
    private var restartAttempts = 0
    private val maxRestartBackoffSec = 30

    private var activeProfileId = ""
    private var lastSavedTrafficMb = 0.0
    private var lastSessionTrafficMb = 0.0

    val running = MutableStateFlow(false)
    /** true с момента нажатия «Подключить» до запуска Go-процесса или ошибки/отмены. */
    val isConnecting = MutableStateFlow(false)
    /** Epoch ms когда текущий Go-процесс стал running; 0 если не подключён. */
    val connectedSinceMs = MutableStateFlow(0L)
    val logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val unreadErrorCount = MutableStateFlow(0)
    /**
     * Последняя фатальная ошибка запуска, переживающая clearLogs(). Без этого
     * пользователь не успевал прочитать/скопировать текст ошибки вроде
     * "Ошибка запуска VPN: ..." — при повторном нажатии "Подключить" start()
     * вызывает clearLogs() и сообщение исчезает мгновенно вместе со всем логом.
     */
    val lastFatalError = MutableStateFlow<String?>(null)
    /**
     * VK ответил «anonymous calls are disabled» (Go: VK_ANON_DISABLED|).
     * MainActivity показывает окно с кнопкой «Войти в VK».
     */
    val vkAnonDisabledPrompt = MutableStateFlow(false)
    /** Звонки, про которые VK ответил «Call not found»: MainActivity предлагает заменить. */
    val endedVkHashes = MutableStateFlow<List<String>>(emptyList())
    /** Профиль, на котором найдены [endedVkHashes]: замена пишется в его ссылки. */
    @Volatile var endedVkProfileId: String = ""
        private set
    /** Текущий запуск идёт через VK Teams (без ссылок и аккаунта VK). */
    @Volatile
    private var teamsActive = false
    val config = MutableStateFlow<String?>(null)
    @Volatile private var configuredGeneration = -1L
    fun hasSessionVpn(): Boolean = configuredGeneration == connectionGeneration.get() && running.value
    val stats = MutableStateFlow("Ожидание данных...")
    val activeWorkers = MutableStateFlow(0)
    /** Живые воркеры Go по линиям старта/завершения групп; activeWorkers — это соединения, не воркеры. */
    val liveWorkers = MutableStateFlow(0)
    private val liveWorkersTracker = GoLiveWorkersTracker()
    val isReconnecting = recoveryState.reconnecting
    val connectionPipeline = MutableStateFlow(ConnectionPipelineState())
    /** Плановый рестарт транспорта (смена сети): log reader не должен сбрасывать running. */
    var transportRestartInProgress: Boolean
        get() = recoveryState.restarting
        private set(value) { recoveryState.restarting = value }

    fun formatUptime(elapsedMs: Long): String {
        val totalSec = (elapsedMs.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun markRunning(value: Boolean) {
        running.value = value
        connectedSinceMs.value = if (value) System.currentTimeMillis() else 0L
    }
    
    val cooldownSeconds = MutableStateFlow(0)
    private var cooldownJob: Job? = null
    private var startJob: Job? = null
    private var reconnectJob: Job? = null
    private val reloadJobs = OwnedJobs<Unit>()
    @Volatile private var interactiveAuth = true
    @Volatile private var retiringWarmOwner: android.net.VpnService? = null
    private var stopJob: Job? = null
    private var pipelineHideJob: Job? = null
    private var pipelineStepTimeoutJob: Job? = null
    @Volatile
    private var connectingStartedAtMs = 0L
    private val startGate = connectionGeneration
    private const val CONNECT_STOP_GRACE_MS = 2_500L
    /** После успешного подключения схема скрывается, чтобы не занимать логи. */
    private const val PIPELINE_HIDE_AFTER_SUCCESS_MS = 4_000L
    /** Лимит на один шаг схемы (кроме Потоков и Капчи). */
    private const val PIPELINE_STEP_TIMEOUT_MS = 10_000L
    private const val PIPELINE_RAW_STEP_TIMEOUT_MS = 25_000L
    /** Откат TCP→UDP и Allocate с повторами на медленной мобильной сети. */
    private const val PIPELINE_TURN_STEP_TIMEOUT_MS = 25_000L
    /** Больше dtlsHandshakeTimeout Go-клиента (20 с): сначала он сам берёт новую аллокацию. */
    private const val PIPELINE_DTLS_STEP_TIMEOUT_MS = 25_000L
    /** Вход в несколько звонков через аккаунт VK может занять дольше. */
    private const val PIPELINE_VK_STEP_TIMEOUT_MS = 30_000L
    /** Холодный VK Teams делает до 5 последовательных HTTP-запросов + повторы. */
    private const val PIPELINE_TEAMS_STEP_TIMEOUT_MS = TEAMS_CREDS_STAGE_TIMEOUT_MS
    /** Запас между бюджетом входа VK и таймаутом withControlPlaneNetwork. */
    private const val VK_AUTH_BUDGET_MARGIN_MS = 3_000L
    const val VK_ANON_DISABLED_MESSAGE =
        "VK отключил анонимный вход в звонки. Включите «Вход через аккаунт VK» и войдите в VK."
    /** Инкремент → MainActivity / SettingsTab открывают диалог ⚙️ настроек. */
    val openAppSettingsRequest = MutableStateFlow(0L)

    fun requestOpenAppSettings() {
        openAppSettingsRequest.value = System.currentTimeMillis()
    }

    /** Сразу показывает статус на вкладке «Логи», ещё до старта сервиса / VK auth. */
    fun beginConnecting(hint: String = "Подключение…") {
        if (running.value) return
        connectingStartedAtMs = System.currentTimeMillis()
        isConnecting.value = true
        stats.value = hint
        val ctx = lastContext?.get()
        if (ctx != null) {
            scope.launch {
                isConnectionPipelineEnabled = SettingsStore(ctx).connectionPipelineEnabled.first()
                if (!isConnectionPipelineEnabled) {
                    hideConnectionPipeline()
                } else if (isConnecting.value && !running.value) {
                    resetConnectionPipeline()
                }
            }
        }
        resetConnectionPipeline()
    }

    /** Вызывается из настроек при выключении схемы. */
    fun hideConnectionPipelineForSettings() {
        isConnectionPipelineEnabled = false
        hideConnectionPipeline()
    }

    fun cancelConnectingIfNeeded() {
        if (!isConnecting.value || running.value) return
        stop(force = true)
    }

    fun clearUnreadErrors() {
        unreadErrorCount.value = 0
    }

    // Добавляем лог с Деплоя
    fun addDeployErrorLog(message: String) {
        val hash = message.hashCode().toString()
        updateLog("deploy_err_$hash", "[ДЕПЛОЙ] $message", 99, true)
    }

    fun addDeploySuccessLog(message: String) {
        val hash = message.hashCode().toString() + System.currentTimeMillis()
        updateLog("deploy_ok_$hash", "[ДЕПЛОЙ] $message", 2, false)
    }

    fun addDeployLog(message: String) {
        val key = "deploy_info_${message.take(48).hashCode()}"
        updateLog(key, "[ДЕПЛОЙ] $message", 50, false)
    }

    fun addVkAuthLog(message: String, isError: Boolean = false, verbose: Boolean = false) {
        if (verbose && !isDetailedLogsEnabled && !isError) return
        val key = "vk_auth_dbg_${message.hashCode()}_${System.nanoTime()}"
        updateLog(key, "[VK Auth] $message", 5, isError)
    }

    /** Почему работает не выбранный вход. Переживает clearLogs() при старте следующего. */
    @Volatile private var failoverNotice: String? = null

    fun announceFailover(message: String) {
        runCatching { android.util.Log.i("WDTT", message) }
        failoverNotice = message
        updateLog("failover", message, 2, false)
    }

    fun addDiagnosticsLog(message: String, isError: Boolean) {
        runCatching { android.util.Log.i("WDTT", message) }
        updateLog("chain_diagnostics", message, 2, isError)
    }

    fun addNetworkLog(message: String) {
        runCatching { android.util.Log.i("WDTT", message) }
        updateLog("network_event", message, 2, false)
    }

    /**
     * Подробная диагностика подъёма Raw TUN (см. RawTunVpnService/RawTunEngine).
     * В отличие от addNetworkLog — каждый вызов отдельная строка, не схлопывается
     * с предыдущей: нужна полная последовательность шагов для разбора отказов
     * на конкретных устройствах/версиях Android, а не только последний шаг.
     *
     * В обычном (не подробном) режиме в UI-лог НЕ идёт вообще — иначе экран
     * логов забивается десятками уникальных строк на каждое подключение
     * (ключ включает System.nanoTime(), так что дедупликация updateLog их
     * никогда не схлопывает). Каждый вызывающий (RawTunEngine/RawTunVpnService/
     * TunFdBridge) уже пишет то же сообщение напрямую в android.util.Log
     * отдельно от этого метода — так что для logcat/кнопки "Поделиться" эти
     * строки всё равно доступны независимо от режима. isError всегда
     * показываем — реальная ошибка должна быть видна сразу, не только при
     * включённом подробном режиме.
     */
    fun addRawDiagLog(message: String, isError: Boolean = false) {
        if (!isDetailedLogsEnabled && !isError) return
        val key = "raw_diag_${message.hashCode()}_${System.nanoTime()}"
        updateLog(key, "[RAW-DIAG ${formatRawDiagTime()}] $message", 3, isError)
    }

    // HH:mm:ss.SSS — нужна именно миллисекундная точность, чтобы сопоставлять
    // моменты Android-стороны (TunFdBridge.sendOnce) с моментами go_client
    // (recvTunFD, свои [RAW-DIAG]-строки в stdout) при разборе таймлайна
    // подъёма Raw TUN на устройствах, где он подвисает. Новый Calendar на
    // каждый вызов — SimpleDateFormat не потокобезопасен, а этот лог зовут
    // и из RawTunEngine (Dispatchers.IO), и из RawTunVpnService.
    private fun formatRawDiagTime(): String {
        val c = java.util.Calendar.getInstance()
        return String.format(
            java.util.Locale.US, "%02d:%02d:%02d.%03d",
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE),
            c.get(java.util.Calendar.SECOND),
            c.get(java.util.Calendar.MILLISECOND)
        )
    }

    private fun updateLog(key: String, message: String, priority: Int, isError: Boolean = false) {
        if (isError) {
            val list = logs.value
            if (list.none { it.key == key }) {
                unreadErrorCount.value++
            }
        }
        logs.update { currentList ->
            val current = currentList.toMutableList()
            val index = current.indexOfFirst { it.key == key }

            if (index != -1) {
                // Обновляем текст и счётчик НА МЕСТЕ
                val entry = current[index]
                current[index] = entry.copy(count = entry.count + 1, message = message, priority = priority, isError = isError)
            } else {
                // Новая запись
                current.add(LogEntry(key, message, 1, priority, isError))
            }

            // Сортировка: по приоритету (наименьший сверху), затем ошибки
            // Приоритеты: Основной=1, Капча=5, Готов=10, Статы=100, Ошибки=200
            val sorted = current.sortedWith(compareBy({ it.priority }, { if (it.isError) 1 else 0 }, { it.key }))

            // Лимит 100 записей
            if (sorted.size > 100) sorted.take(100) else sorted
        }
    }

    fun start(context: Context, params: TunnelParams, isSwitching: Boolean = false, forceStart: Boolean = false, expectedGeneration: Long? = null, allowInteractiveAuth: Boolean = true): Long? {
        synchronized(startGate) {
        // Accepted starts and Stop are atomic; suspended work carries this epoch.
        if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return null
        android.util.Log.d("WDTT", "TunnelManager.start() called. isSwitching=$isSwitching, forceStart=$forceStart, running=${running.value}, connecting=${isConnecting.value}")
        if (running.value && !isSwitching) return null
        // Повторный START (сервис/UI) не должен убивать текущий вход в звонок.
        if (!isSwitching && startJob?.isActive == true) {
            android.util.Log.d("WDTT", "start() ignored: connect already in progress")
            return null
        }
        
        val reloadsToRetire = retireReloads()
        val readersToRetire = readerJobs.cancelSnapshot()
        val appContext = context.applicationContext // Защита от Memory Leak
        
        if (!isSwitching) {
            clearLogs()
            // Ручной запуск отменяет объяснение прошлого автопереключения.
            if (allowInteractiveAuth) failoverNotice = null
            failoverNotice?.let { updateLog("failover", it, 2, false) }
            lastFatalError.value = null
            // Флаг обновится в startJob через first()/collect; пока — кэш.
            currentParams = params
            resetConnectionPipeline()
            config.value = null
            connectingStartedAtMs = System.currentTimeMillis()
            isConnecting.value = true
            stats.value = "Подключение…"
            
            detailedLogsJob?.cancel()
            detailedLogsJob = scope.launch {
                launch {
                    SettingsStore(appContext).detailedLogs.collect {
                        isDetailedLogsEnabled = it
                    }
                }
                launch {
                    SettingsStore(appContext).connectionPipelineEnabled.collect { enabled ->
                        isConnectionPipelineEnabled = enabled
                        if (!enabled) hideConnectionPipeline()
                    }
                }
            }
            floodCount = 0
            mismatchCount = 0
            refusedCount = 0
            currentHashErrorCount = 0
            wrapAuthTimeoutCount = 0
            processStartedAtMs = 0L
            lastActiveAtMs = 0L
            lastStatsReceivedAtMs = 0L
            resetTransportTrafficHealth()
            keepWireGuardOnNextConfig = false
            preservedWireGuardConfig = null
            activeHashIndex = 0
            lastContext = java.lang.ref.WeakReference(appContext)
            forceRegenerateUA = false
            currentCaptchaMode = params.captchaMode
            currentCaptchaSolveMethod = params.captchaSolveMethod
            activeProfileId = ""
            lastSavedTrafficMb = 0.0
            lastSessionTrafficMb = 0.0
        }
        
        wgHelper = WireGuardHelper(appContext)

            val generation = connectionGeneration.incrementAndGet()
            val precedingStop = stopJob
            interactiveAuth = allowInteractiveAuth
            startJob = scope.launch {
            try {
                // Дожидаемся завершения фонового teardown от предыдущего stop()
                // (см. stop(): он больше не блокирует вызывающий поток через
                // runBlocking, а запускает teardown в stopJob асинхронно) —
                // иначе новый старт может поднять WireGuard/Raw поверх ещё не
                // до конца погашенного предыдущего интерфейса.
                precedingStop?.join()
                finishTransportStop(RetiredTransport(null, readersToRetire))
                reloadsToRetire.forEach { it.join() }
                connectionGeneration.requireCurrent(generation)
                // Режим VK Teams заменяет и ссылки, и аккаунт VK: дальше идём
                // по анонимной ветке, а клиенту передаём -vk-auth teams.
                val teamsMode = try {
                    SettingsStore(appContext).vkTeamsCreds.first()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                @Suppress("NAME_SHADOWING")
                val params = if (teamsMode) params.copy(vkAuthMode = "anonymous", secondaryVkHash = "") else params
                synchronized(startGate) {
                    connectionGeneration.requireCurrent(generation)
                    teamsActive = teamsMode
                    if (teamsMode && !isSwitching) currentParams = params
                }
                val detailedLogs = try {
                    SettingsStore(appContext).detailedLogs.first()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                val pipelineEnabled = if (!isSwitching) {
                    try {
                        SettingsStore(appContext).connectionPipelineEnabled.first()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        true
                    }
                } else {
                    isConnectionPipelineEnabled
                }
                synchronized(startGate) {
                    connectionGeneration.requireCurrent(generation)
                    isDetailedLogsEnabled = detailedLogs
                    if (!isSwitching) {
                        isConnectionPipelineEnabled = pipelineEnabled
                        if (!isConnectionPipelineEnabled) {
                            hideConnectionPipeline()
                        } else if (!connectionPipeline.value.visible) {
                            resetConnectionPipeline()
                        }
                    }
                }

                if (!isSwitching) {
                    try {
                        activeProfileId = SettingsStore(appContext).currentProfileId.first()
                    } catch (_: Exception) {
                        activeProfileId = ""
                    }
                }
                val targetHash = if (activeHashIndex == 0) params.vkHashes else params.secondaryVkHash
                
                // Robust hash parsing: split by comma, newline, or whitespace.
                // VK Teams создаёт звонок сам — ссылки пользователя не передаём.
                val hashList = if (teamsMode) {
                    listOf(SettingsStore.TEAMS_LINK_PLACEHOLDER)
                } else {
                    targetHash
                        .split(Regex("[,\\s\\n]+"))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .take(SettingsStore.MAX_VK_HASHES)
                }

                if (hashList.isEmpty()) {
                    updateLog("hash_error", "Ошибка: Хеш не указан", 99, true)
                    abortStart(isSwitching, "Хеш не указан", generation)
                    return@launch
                }
                if (params.connectionPassword.isBlank()) {
                    updateLog("password_error", "Ошибка: пароль подключения не указан", 99, true)
                    abortStart(isSwitching, "Пароль не указан", generation)
                    return@launch
                }
                if (
                    SettingsStore.normalizeConnectionMode(params.connectionMode) == SettingsStore.CONNECTION_MODE_SOCKS &&
                    params.socksAuthEnabled &&
                    (params.socksUsername.isBlank() || params.socksPassword.isBlank() ||
                        params.socksUsername.toByteArray().size > 255 || params.socksPassword.toByteArray().size > 255)
                ) {
                    updateLog("socks_auth_error", "Ошибка: заполните корректные логин и пароль SOCKS5", 99, true)
                    abortStart(isSwitching, "Не заполнены данные авторизации SOCKS5", generation)
                    return@launch
                }

                val hashCount = hashList.size.coerceIn(1, SettingsStore.MAX_VK_HASHES)
                val accountMode = !teamsMode && !params.vkAuthMode.equals("anonymous", ignoreCase = true)
                val accountPerHash = SettingsStore.clampAccountWorkersPerHash(params.vkAccountWorkersPerHash)
                val totalWorkers = resolveGoWorkerCount(params.workersPerHash, hashCount, accountMode, accountPerHash, teamsMode)

                val hashMode = if (activeHashIndex == 0) "Основной" else "Запасной"
                val configInfo = if (teamsMode) {
                    "VK Teams: потоков=$totalWorkers, звонков=${totalWorkers / SettingsStore.WORKERS_PER_VK_GROUP}"
                } else {
                    val note = if (accountMode) {
                        "аккаунт VK, $accountPerHash на ссылку"
                    } else {
                        "групп: ${totalWorkers / SettingsStore.WORKERS_PER_VK_GROUP}"
                    }
                    "[$hashMode] Хешей=$hashCount, Потоков=$totalWorkers ($note)"
                }
                updateLog("config_info", configInfo, 1)


                // CRITICAL FIX: Use nativeLibraryDir with extractNativeLibs="true"
                val binaryPath = context.applicationInfo.nativeLibraryDir + "/libclient.so"
                val binaryFile = File(binaryPath)
                
                if (!binaryFile.exists()) {
                    updateLog("binary_error", "Ошибка: Бинарный файл не найден", 99, true)
                    abortStart(isSwitching, "Бинарный файл не найден", generation)
                    return@launch
                }

                withContext(Dispatchers.IO) {
                    ensureTransportStopped(params.port, generation)
                    connectionGeneration.requireCurrent(generation)
                    VkCaptchaProfile.writeForGo(appContext)
                }

                val cmd = mutableListOf(
                    binaryPath,
                    "-peer", params.peer,
                    "-vk", hashList.joinToString(","),
                    "-n", totalWorkers.toString(),
                    "-listen", "127.0.0.1:${params.port}"
                )

                val androidId = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "unknown"
                cmd.add("-device-id")
                cmd.add(androidId)

                cmd.add("-password")
                cmd.add(params.connectionPassword)

                // Captcha mode: wv или rjs
                cmd.add("-captcha-mode")
                cmd.add(params.captchaMode)

                cmd.add("-vk-auth")
                cmd.add(
                    when {
                        teamsMode -> "teams"
                        params.vkAuthMode.equals("anonymous", ignoreCase = true) -> "anonymous"
                        else -> "account"
                    }
                )
                if (teamsMode) {
                    cmd.add("-teams-cache")
                    cmd.add(SettingsStore.teamsCacheFile(appContext).absolutePath)
                    updateLog("vk_teams", "[КЛИЕНТ] Креды через VK Teams, ссылки на звонок не нужны", 1, false)
                }
                if (accountMode) {
                    cmd.add("-account-per-hash")
                    cmd.add(accountPerHash.toString())
                }

                if (!teamsMode && params.vkAuthMode.equals("anonymous", ignoreCase = true)) {
                    cmd.add("-vk-anon-path")
                    cmd.add(params.vkAnonPath)
                    updateLog("vk_anon_path", "[КЛИЕНТ] Режим VK: ${params.vkAnonPath}", 1, false)
                }

                cmd.add("-go-dns")
                cmd.add(params.goDnsArg)
                // DNS текущей сети (оператора / роутера Wi-Fi): запасной, если
                // выбранный DNS не отвечает, и основной при -go-dns operator.
                val networkDns = NetworkDns.current(appContext)
                if (networkDns.isNotEmpty()) {
                    cmd.add("-dns-fallback")
                    cmd.add(networkDns.joinToString(","))
                }

                cmd.add("-obfs")
                cmd.add(SettingsStore.normalizeObfsMode(params.obfsMode))
                updateLog(
                    "obfs_mode",
                    "[СЕТЬ] Маскировка: ${SettingsStore.obfsModeDisplay(params.obfsMode)}",
                    1,
                    false
                )

                if (params.noDtls) {
                    cmd.add("-notls")
                    updateLog(
                        "no_dtls",
                        "[СЕТЬ] Транспорт: без DTLS (RTP-obfs напрямую, нужен сервер с -listen-direct)",
                        1,
                        false
                    )
                }

                if (params.turnTcp) {
                    cmd.add("-turn-tcp")
                }

                val mode = SettingsStore.normalizeConnectionMode(params.connectionMode)
                cmd.add("-mode")
                when {
                    // rawtun: go_client понимает "-mode rawtun", TUN-fd прилетит позже через unix-сокет.
                    mode == SettingsStore.CONNECTION_MODE_RAWTUN -> {
                        cmd.add("rawtun")
                        rawTunSockName = TunFdBridge.newSocketName()
                        cmd.add("-tun-fd-sock")
                        cmd.add(TunFdBridge.goSockPath(rawTunSockName))
                        updateLog("conn_mode", "[СЕТЬ] Режим: VPN (raw-IP, без WireGuard)", 1, false)
                    }
                    mode == SettingsStore.CONNECTION_MODE_VPN -> {
                        cmd.add("vpn")
                        updateLog("conn_mode", "[СЕТЬ] Режим: VPN (WireGuard)", 1, false)
                    }
                    else -> {
                        cmd.add("socks")
                        val socks = params.socksListenAddress
                        cmd.add("-socks")
                        cmd.add(socks)
                        if (params.socksAuthEnabled) {
                            cmd.add("-socks-auth")
                            cmd.add("-socks-user")
                            cmd.add(params.socksUsername)
                            cmd.add("-socks-pass")
                            cmd.add(params.socksPassword)
                        }
                        val authLabel = if (params.socksAuthEnabled) ", с авторизацией" else ""
                        updateLog("conn_mode", "[СЕТЬ] Режим: SOCKS5 ($socks$authLabel), без VPN", 1, false)
                    }
                }

                // Advisory Kotlin probes follow the application route. During a
                // preserved dead VPN they cannot determine underlay DNS health.
                // The protected Go resolver performs the actual bootstrap query.
                advanceConnectionPipeline(ConnectionStep.DNS, ConnectionStep.VK, generation)

                if (!params.vkAuthMode.equals("anonymous", ignoreCase = true)) {
                    try {
                        stats.value = "VK: вход в звонок…"
                        updateLog("vk_auth_start", "[VK Auth] Вход в звонок…", 5, false)
                        setConnectionPipelineCurrent(ConnectionStep.VK, generation)
                        endedVkHashes.value = emptyList()
                        // Бюджет входа — внутри таймаута withControlPlaneNetwork с запасом:
                        // кончилось время — стартуем на уже полученных ссылках, а не
                        // теряем их вместе с зависшей.
                        val vkAuthDeadline = System.currentTimeMillis() + controlPlaneTimeoutMs() - VK_AUTH_BUDGET_MARGIN_MS
                        val credsByHash = try {
                            withControlPlaneNetwork(appContext, generation) {
                                VkAuthWebViewManager.authenticateAll(
                                    appContext,
                                    hashList,
                                    allowInteractiveAuth,
                                    budgetMs = vkAuthDeadline - System.currentTimeMillis(),
                                )
                            }
                        } finally {
                            if (connectionGeneration.get() == generation) {
                                endedVkProfileId = activeProfileId
                                endedVkHashes.value = hashList.filter { VkCallLiveness.isConfirmedEnded(it) }
                            }
                        }
                        // Недоступные звонки пропущены — Go-клиент получает только
                        // живые ссылки, и потоки считаются по ним (по группе на ссылку).
                        val liveHashes = hashList.filter { stripVkUrlStatic(it.trim()) in credsByHash }
                        if (liveHashes.isNotEmpty() && liveHashes.size < hashList.size) {
                            val vkIdx = cmd.indexOf("-vk")
                            if (vkIdx >= 0) cmd[vkIdx + 1] = liveHashes.joinToString(",")
                            val nIdx = cmd.indexOf("-n")
                            if (nIdx >= 0) {
                                cmd[nIdx + 1] = resolveGoWorkerCount(
                                    params.workersPerHash, liveHashes.size, accountMode, accountPerHash
                                ).toString()
                            }
                            updateLog(
                                "vk_auth_skipped",
                                "[VK Auth] Звонков недоступно: ${hashList.size - liveHashes.size} из ${hashList.size} — подключаюсь на ${liveHashes.size}",
                                5,
                                true
                            )
                        }
                        val credsFile = VkAuthWebViewManager.writeCredsFile(appContext, credsByHash)
                        cmd.add("-vk-creds-file")
                        cmd.add(credsFile.absolutePath)
                        stats.value = "Запуск туннеля…"
                        updateLog("vk_auth_ok", "[VK Auth] TURN OK (${credsByHash.size})", 5, false)
                        advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP, generation)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = vkSafeReason(e)
                        synchronized(startGate) {
                            if (connectionGeneration.get() == generation) {
                                updateLog("vk_auth_fail", "Ошибка авторизации VK: $msg", 99, true)
                                failConnectionPipeline(ConnectionStep.VK, generation)
                                abortStart(isSwitching, msg, generation)
                            }
                        }
                        return@launch
                    }
                }

                if (!isActive) {
                    abortStart(isSwitching, "Подключение прервано", generation)
                    return@launch
                }

                val pb = ProcessBuilder(cmd)
                pb.directory(context.filesDir) // Устанавливаем рабочую директорию
                pb.redirectErrorStream(true)
                
                // Set LD_LIBRARY_PATH
                val env = pb.environment()
                env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                env["WDTT_PROTECT_SOCKET"] = warmTransportProtector(context)

                connectionGeneration.requireCurrent(generation)
                connectionGeneration.withCurrent(generation) {
                    val startedProcess = pb.start()
                    process = startedProcess
                    processStartedAtMs = System.currentTimeMillis()
                    wrapAuthTimeoutCount = 0
                    lastActiveAtMs = 0L
                    lastStatsReceivedAtMs = System.currentTimeMillis()
                    if (!isSwitching) transportRestartInProgress = false
                    isConnecting.value = false
                    markRunning(true)
                    stats.value = "Ожидание данных..."
                    startLogReader(startedProcess, generation)
                    startWatchdog(appContext, params, generation)
                    launchScreenStateSync(startedProcess, generation)
                }

            } catch (e: kotlinx.coroutines.CancellationException) {
                synchronized(startGate) {
                    if (connectionGeneration.get() == generation && !isSwitching) {
                        updateLog("start_cancelled", "Подключение отменено", 50, false)
                        finishConnectingFailed(generation)
                    }
                }
                throw e
            } catch (e: Exception) {
                synchronized(startGate) {
                    if (connectionGeneration.get() != generation) return@launch
                    if (isSwitching) {
                        handleSwitchingStartFailed("Критическая ошибка: ${e.message}", generation)
                    } else {
                        updateLog("critical_start_error", "Критическая ошибка запуска: ${e.message}", 99, true)
                        e.printStackTrace()
                        finishConnectingFailed(generation)
                    }
                }
            } finally {
                if (connectionGeneration.get() == generation && !running.value) {
                    withContext(kotlinx.coroutines.NonCancellable) { releaseWarmedService(generation) }
                }
            }
        }
        return generation
        }
    }

    private fun abortStart(isSwitching: Boolean, message: String, generation: Long) {
        synchronized(startGate) {
            if (connectionGeneration.get() != generation) return
            if (isSwitching) {
                handleSwitchingStartFailed(message, generation)
            } else {
                finishConnectingFailed(generation)
            }
        }
    }

    private fun finishConnectingFailed(generation: Long) {
        synchronized(startGate) {
            if (connectionGeneration.get() != generation) return
            cancelPipelineStepTimeout()
            val pipeline = connectionPipeline.value
            if (pipeline.visible && pipeline.failed == null) {
                failConnectionPipeline(pipeline.current ?: ConnectionStep.DNS)
            }
            transportRestartInProgress = false
            isConnecting.value = false
            markRunning(false)
            if (stats.value == "Подключение…" ||
                stats.value.startsWith("VK:") ||
                stats.value == "Запуск туннеля…"
            ) {
                stats.value = "Ожидание данных..."
            }
        }
    }

    /**
     * Останавливает raw-VPN, если текущая (ещё не сброшенная) сессия была в
     * этом режиме — синхронно (blocking), чтобы к моменту возврата из stop()
     * TUN/VpnService уже были закрыты. Раньше это запускалось fire-and-forget
     * в отдельной корутине и не дожидалось завершения — при быстром
     * переключении режима (Raw -> VPN) новый go_client мог начать
     * подниматься раньше, чем предыдущая Raw-сессия успевала освободить
     * ресурсы, что иногда приводило к "WireGuard start failed" на новом
     * старте. stopLocked() внутри RawTunEngine.stop() лёгкая (closeTun +
     * stopService), так что runBlocking здесь не создаёт заметной задержки.
     */
    private fun stopRawTunIfNeeded() {
        if (currentParams?.isRawTunMode != true) return
        val ctx = lastContext?.get() ?: return
        runBlocking { runCatching { RawTunEngine.stop(ctx) } }
    }

    /** Вызывается из RawTunVpnService.onRevoke() — система сама отозвала VPN-разрешение. */
    fun onRawTunRevoked() {
        RawTunEngine.onVpnRevoked()
    }

    private fun handleReconnectFailed(reason: String, generation: Long) {
        synchronized(startGate) {
            if (connectionGeneration.get() != generation) return
            updateLog("reconnect_fail", "Reconnect failed: $reason", 99, true)
            stop(force = true)
        }
    }

    private fun handleSwitchingStartFailed(reason: String, generation: Long) {
        synchronized(startGate) {
        if (connectionGeneration.get() != generation) return
        if (!preserveVpnDuringReconnect) {
            handleReconnectFailed(reason, generation)
            return
        }
        cancelPipelineStepTimeout()
        transportRestartInProgress = false
        isReconnecting.value = false
        isConnecting.value = false
        markRunning(true)
        updateLog("soft_reconnect_fail", "⚠ Мягкое восстановление не удалось: $reason", 99, true)
        }
    }

    @SuppressLint("StaticFieldLeak")
    private fun startLogReader(observedProcess: Process, generation: Long) {
        fun current() = connectionGeneration.get() == generation && process === observedProcess
        val readerJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (!current()) return@launch
            val reader = observedProcess.inputStream.bufferedReader()
            var collectingConfig = false
            val configBuilder = StringBuilder()
            var collectingRawConfig = false
            val rawConfigBuilder = StringBuilder()

            try {
                var lastResetTime = System.currentTimeMillis()

                reader.forEachLine { line -> synchronized(startGate) {
                    if (!current()) return@forEachLine
                    // Периодический сброс счетчиков ошибок (раз в 60 сек)
                    val now = System.currentTimeMillis()
                    if (now - lastResetTime > 60000) {
                        refusedCount = 0
                        floodCount = 0
                        mismatchCount = 0
                        currentHashErrorCount = 0
                        lastResetTime = now
                    }

                    // Чистим лог от даты из Go (например, "2023/10/24 12:34:56.123456 [ВОРКЕР...")
                    val msgPrefixReplaced = line.replace(Regex("^\\d{4}/\\d{2}/\\d{2}\\s\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\s"), "")
                    val lineTrim = msgPrefixReplaced.trim()

                    // SOCKS IPv6: туннель только IPv4 — клиент сам уйдёт на A-запись.
                    if (isBenignSocksIpv6Noise(lineTrim)) {
                        return@forEachLine
                    }

                    val isError = lineTrim.contains("Ошибка", true) || lineTrim.contains("error", true) || lineTrim.contains("FAIL", true) || lineTrim.contains("timeout", true) || lineTrim.contains("refused", true) || lineTrim.contains("FATAL_AUTH", true)

                    // 0. FATAL AUTH — мгновенная остановка (пароль / срок / устройство)
                    if (lineTrim.contains("FATAL_AUTH")) {
                        val reason = when {
                            lineTrim.contains("неверный пароль") -> "Неверный пароль подключения"
                            lineTrim.contains("истёк") -> "Срок действия пароля истёк"
                            lineTrim.contains("другому устройству") -> "Пароль привязан к другому устройству"
                            else -> "Ошибка авторизации"
                        }
                        handleCriticalError("\uD83D\uDD12 $reason. Воркеры остановлены.", generation)
                        return@forEachLine
                    }

                    // 0a. WRAP auth timeout — не фатально для отдельного воркера.
                    // Критичным считаем только ситуацию, когда за стартовое окно не поднялся ни один поток.
                    if (lineTrim.contains("WRAP_AUTH_TIMEOUT", true)) {
                        if (activeWorkers.value > 0) {
                            wrapAuthTimeoutCount = 0
                            updateLog(
                                "wrap_timeout_recovered",
                                "[WRAP] Один поток не прошёл handshake, активных=${activeWorkers.value}; повторяем",
                                50,
                                true
                            )
                        } else {
                            wrapAuthTimeoutCount++
                            updateLog(
                                "wrap_timeout_wait",
                                wrapHandshakeWaitMessage(wrapAuthTimeoutCount),
                                50,
                                true
                            )
                            updateLog(
                                "wrap_timeout_hint",
                                "[ПОДСКАЗКА] Проверьте пароль профиля, IP/порт сервера и что wdtt-server запущен. " +
                                    "Если VK режет UDP — попробуйте другую сеть или меньше потоков.",
                                50,
                                true
                            )
                            if (activeWorkers.value <= 0) {
                                failConnectionPipeline(ConnectionStep.DTLS)
                            }
                        }
                        return@forEachLine
                    }

                    // 0b. CAPTCHA_SOLVE — запрос от Go для WBV-режима.
                    // Формат: CAPTCHA_SOLVE|<reqId>|<mode>|<redirectUri>|<sessionToken>
                    // (поддерживаются также legacy-форматы без reqId).
                    if (lineTrim.startsWith("CAPTCHA_SOLVE|")) {
                        val payload = lineTrim.substringAfter("CAPTCHA_SOLVE|")
                        val parts = payload.split("|", limit = 4)
                        val hasReqId = parts.size == 4 && parts[0].isNotEmpty() && parts[0].all { it.isDigit() }
                        when {
                            hasReqId -> {
                                val requestId = parts[0]
                                val requestMode = parts[1]
                                val redirectUri = parts[2]
                                val sessionToken = parts[3]
                                launch {
                                    if (!current()) return@launch
                                    handleCaptchaSolve(requestId, requestMode, redirectUri, sessionToken, observedProcess, generation)
                                }
                            }
                            parts.size >= 3 -> {
                                val legacyParts = payload.split("|", limit = 3)
                                val requestMode = legacyParts[0]
                                val redirectUri = legacyParts[1]
                                val sessionToken = legacyParts[2]
                                launch {
                                    if (!current()) return@launch
                                    handleCaptchaSolve("", requestMode, redirectUri, sessionToken, observedProcess, generation)
                                }
                            }
                            parts.size == 2 -> {
                                val redirectUri = parts[0]
                                val sessionToken = parts[1]
                                launch {
                                    if (!current()) return@launch
                                    handleCaptchaSolve("", "selected", redirectUri, sessionToken, observedProcess, generation)
                                }
                            }
                            else -> {
                                writeCaptchaResult("error:invalid CAPTCHA_SOLVE format", observedProcess, generation)
                            }
                        }
                        return@forEachLine
                    }

                    // 0b. VK отключил анонимный вход: без аккаунта не подключиться,
                    // ретраи бесполезны — останавливаемся и предлагаем войти в VK.
                    if (lineTrim.startsWith("VK_ANON_DISABLED|")) {
                        lastFatalError.value = VK_ANON_DISABLED_MESSAGE
                        vkAnonDisabledPrompt.value = true
                        handleCriticalError(VK_ANON_DISABLED_MESSAGE, generation)
                        return@forEachLine
                    }

                    // 0c. VK_AUTH_REQUIRED — обновление TURN через аккаунт VK
                    if (lineTrim.startsWith("VK_AUTH_REQUIRED|")) {
                        val hash = lineTrim.substringAfter("VK_AUTH_REQUIRED|").trim()
                        if (hash.isNotEmpty()) {
                            launch {
                                    if (!current()) return@launch
                                handleVkAuthRequired(hash, observedProcess, generation)
                            }
                        }
                        return@forEachLine
                    }

                    // 1. ПРЕДОХРАНИТЕЛЬ (Circuit Breaker)
                    if (isError) {
                        when {
                            lineTrim.contains("Flood control", true) -> {
                                floodCount++
                                if (floodCount >= 5) {
                                    handleCriticalError("Flood Control (ВК ограничил ваш IP). Попробуйте позже.", generation)
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("ip mismatch", true) -> {
                                mismatchCount++
                                if (mismatchCount >= 5) {
                                    handleCriticalError("IP Mismatch (IP утерян). Попробуйте переподключиться.", generation)
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("connection refused", true) || lineTrim.contains("timeout", true) -> {
                                // Огромный лимит, потому что каждый воркер кидает эту ошибку при смене сети
                                refusedCount++
                                if (refusedCount >= 400) {
                                    handleCriticalError("Критическое отсутствие сети (400+ таймаутов). Отключение.", generation)
                                    return@forEachLine
                                }
                            }
                            !teamsActive && (lineTrim.contains("9000") || lineTrim.contains("Call not found", true)) -> {
                                currentHashErrorCount++
                                // Нужно больше попыток, так как 1 воркер может спамить
                                if (currentHashErrorCount >= 10) {
                                    handleHashError(generation)
                                    return@forEachLine
                                }
                            }
                        }
                    }

                    // Честный счётчик живых воркеров Go по линиям групп
                    // (строка никуда не «съедается» — остальные ветки её видят как раньше)
                    liveWorkersTracker.onLogLine(lineTrim)?.let { liveWorkers.value = it }

                    // 1. Статистика (Обновляемая строка)
                    if (lineTrim.contains("[СТАТИСТИКА]")) {
                        val rawMsg = lineTrim.substringAfter("[СТАТИСТИКА]").trim()
                        val msg = rawMsg.replace(Regex("\\s*\\|\\s*rx=\\d+\\s+tx=\\d+$"), "").trim()
                        stats.value = msg
                        lastStatsReceivedAtMs = now

                        val match = Regex("Активных:\\s*(\\d+)").find(msg)
                        if (match != null) {
                            val active = match.groupValues[1].toIntOrNull() ?: 0
                            activeWorkers.value = active
                            if (active > 0) {
                                lastActiveAtMs = now
                                wrapAuthTimeoutCount = 0
                                if (connectionPipeline.value.failed == null) {
                                    finishConnectionPipeline()
                                }
                            }
                        }

                        // Парсинг и инкрементальное сохранение трафика для активного профиля
                        val matchTraffic = Regex("Трафик:\\s*([\\d.,]+)").find(msg)
                        val currentTraffic = matchTraffic?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        if (currentTraffic != null) {
                            lastSessionTrafficMb = currentTraffic
                            val profId = activeProfileId
                            if (profId.isNotEmpty()) {
                                val diff = currentTraffic - lastSavedTrafficMb
                                if (diff >= 1.0) { // Каждые 1 МБ трафика
                                    val toSave = diff
                                    launch {
                                    if (!current()) return@launch
                                        try {
                                            val ctx = lastContext?.get() ?: return@launch
                                            ProfilesStore(ctx).incrementProfileTraffic(profId, toSave)
                                        } catch (_: Exception) {}
                                    }
                                    lastSavedTrafficMb = currentTraffic
                                }
                            }
                        }

                        val downlinkMb = Regex("↓\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        val uplinkMb = Regex("↑\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        val exactBytesMatch = Regex("rx=(\\d+)\\s+tx=(\\d+)").find(rawMsg)
                        val rxBytes = exactBytesMatch?.groupValues?.getOrNull(1)?.toLongOrNull()
                            ?: downlinkMb?.let { Math.round(it * 1024.0 * 1024.0) }
                        val txBytes = exactBytesMatch?.groupValues?.getOrNull(2)?.toLongOrNull()
                            ?: uplinkMb?.let { Math.round(it * 1024.0 * 1024.0) }
                        if (rxBytes != null && txBytes != null) {
                            if (rxBytes > lastRxBytes) lastDownlinkChangedAtMs = now
                            if (txBytes > lastTxBytes) lastUplinkChangedAtMs = now
                            lastRxBytes = rxBytes
                            lastTxBytes = txBytes
                        }
                        if (downlinkMb != null && uplinkMb != null) {
                            lastDownlinkMb = downlinkMb
                            lastUplinkMb = uplinkMb
                        }

                        updateLog("stats", "[СТАТИСТИКА] $msg", 3, false)
                        return@forEachLine
                    }

                    // 2. Этапы подключения и Ошибки
                    when {

                        // ═══ Авто-оркестратор капчи ═══
                        lineTrim.contains("[КАПЧА] AUTO:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] AUTO:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()

                            val isErr = text.contains("ошибка", true) ||
                                text.contains("timeout", true) ||
                                text.contains("не решил", true)
                            val stableKey = when {
                                text.contains("старт") -> "captcha_auto_1"
                                text.contains("Go v2") && text.contains("2 попыт") -> "captcha_auto_2"
                                text.contains("WBV Auto попытка") -> "captcha_auto_3"
                                text.contains("финальная") -> "captcha_auto_4"
                                text.contains("ручной WebView") -> "captcha_auto_5"
                                text.contains("решил") || text.contains("решила") -> "captcha_auto_done"
                                else -> "captcha_auto_${text.take(18).hashCode()}"
                            }
                            updateLog(stableKey, "[КАПЧА AUTO] $text", 5, isErr)
                        }

                        // ═══ RJS капча логи: [КАПЧА RJS] со стабильными ключами-шагами ═══
                        lineTrim.contains("[КАПЧА] RJS:") -> {
                            // Удаляем тайминги и лишние скобки: (123мс), (diff=2), (общее время...)
                            var text = lineTrim.substringAfter("[КАПЧА] RJS:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()
                            
                            val stableKey = when {
                                text.contains("Загрузка") || text.contains("fetch") -> "captcha_rjs_1"
                                text.contains("PoW") -> "captcha_rjs_2"
                                text.contains("осматривает") || text.contains("человек") -> "captcha_rjs_3"
                                text.contains("captchaNotRobot") || text.contains("Отправка") -> "captcha_rjs_4"
                                text.contains("endSession") -> "captcha_rjs_5"
                                text.contains("решена") -> "captcha_rjs_6"
                                else -> "captcha_rjs_${text.take(15).hashCode()}"
                            }
                            updateLog(stableKey, "[КАПЧА RJS] $text", 5, false)
                        }

                        // ═══ WV капча логи от Go: [КАПЧА WBV] со стабильными ключами ═══
                        lineTrim.contains("[КАПЧА] WBV:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] WBV:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()
                            
                            val isErr = text.contains("Ошибка")
                            val stableKey = when {
                                text.contains("Запрос") -> "captcha_wv_step_2" // Step 2 (после создания WV)
                                text.contains("Токен") -> "captcha_wv_step_5"  // Step 5 (перед уничтожением)
                                isErr -> "captcha_wv_err"
                                else -> "captcha_wv_go_other"
                            }
                            updateLog(stableKey, "[КАПЧА WBV] $text", 5, isErr)
                        }

                        lineTrim.contains("Старт") || lineTrim.contains("Ожидайте") -> {
                            updateLog("creds_start", "[ВК] Получение учетных данных...", 2, false)
                            setConnectionPipelineCurrent(ConnectionStep.VK)
                        }
                        lineTrim.contains("Креды получены") ->
                            updateLog("creds_lifetime", lineTrim, 2, false)
                        lineTrim.contains("Креды OK") || lineTrim.contains("Первые креды") -> {
                            updateLog("creds_ok", "[ВК] Учетные данные проверены ✓", 2, false)
                            advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP)
                        }
                        lineTrim.contains("Решаю VK Smart Captcha") -> {
                            updateLog("captcha_start", "[КАПЧА] Решение капчи...", 5, false)
                            markConnectionPipelineCaptchaRequired()
                        }
                        lineTrim.contains("Smart Captcha решена") -> {
                            updateLog("captcha_done", "[КАПЧА] Капча решена ✓", 5, false)
                            advanceConnectionPipeline(ConnectionStep.CAPTCHA, ConnectionStep.WRAP)
                        }
                        lineTrim.contains("капча не решена") || lineTrim.contains("ошибка решения капчи") -> {
                            updateLog("captcha_failed", "[КАПЧА] Ошибка решения капчи", 5, true)
                            failConnectionPipeline(ConnectionStep.CAPTCHA)
                        }
                        lineTrim.contains("DNS для VK:") -> {
                            // Не дублируем выбор DNS в ленте — достаточно precheck OK/fail.
                        }
                        lineTrim.contains("[WRAP]") -> {
                            val text = lineTrim.substringAfter("[WRAP]").trim()
                            updateLog("wrap_status", "[WRAP] $text", 1, false)
                            markConnectionPipelineCompleted(ConnectionStep.WRAP)
                            if (connectionPipeline.value.current?.order == ConnectionStep.WRAP.order) {
                                setConnectionPipelineCurrent(ConnectionStep.TURN)
                            }
                        }
                        lineTrim.contains("[TURN]") -> {
                            val turn = classifyGoTurnLine(lineTrim, activeWorkers.value)
                            updateLog(turn.logKey, turn.logMessage, 2, turn.isError)
                            turn.logcatLine?.let { android.util.Log.w("GoClient", it) }
                            // Go сам повторяет с backoff (квота — до десятков секунд). Пока потоков
                            // нет и схема не ушла дальше TURN, помечаем шаг ошибкой: это снимает
                            // таймер шага. Справочные строки ([TURN] Креды обновлены,
                            // откат TCP→UDP) схему и таймер не трогают — вперёд двигает только «Relay:».
                            if (turn.failTurnStep) {
                                failConnectionPipeline(ConnectionStep.TURN)
                            }
                            return@forEachLine
                        }
                        lineTrim.contains("Relay:") -> {
                            advanceConnectionPipeline(ConnectionStep.TURN, ConnectionStep.DTLS)
                        }
                        lineTrim.contains("[ПРЯМОЙ]") -> {
                            // Raw/no-DTLS: RTP-obfs AEAD напрямую поверх TURN, без DTLS вообще —
                            // шаг DTLS в пайплайне мгновенно завершается, а не показывает хендшейк,
                            // которого в этом режиме реально нет (см. session.go, ветка NoDTLS/RawMode).
                            advanceConnectionPipeline(ConnectionStep.DTLS, ConnectionStep.WORKERS)
                        }
                        lineTrim.contains("[DTLS] Рукопожатие") -> {
                            updateLog("dtls_start", "[DTLS] Рукопожатие (Handshake)...", 1, false)
                        }
                        isDtlsConnectedLogLine(lineTrim) -> {
                            updateLog("dtls_ok", "[DTLS] Соединение установлено ✓", 1, false)
                            advanceConnectionPipeline(ConnectionStep.DTLS, ConnectionStep.WORKERS)
                        }
                        lineTrim.contains("[READY]") -> {
                            advanceConnectionPipeline(ConnectionStep.WORKERS, transportPipelineStep())
                        }
                        lineTrim.contains("[СЕТЬ] NETWORK_CHANGED") ||
                            lineTrim.endsWith("[STDIN] SCREEN_OFF") ||
                            lineTrim.endsWith("[STDIN] SCREEN_ON") -> {
                            runCatching { android.util.Log.i("GoClient", sanitizeGoLogLine(lineTrim)) }
                        }
                        
                        // Ошибки (в конец). [RAW-DIAG] строки исключены: это диагностика
                        // локальной fd-передачи (recvTunFD и т.п.), не сеть до сервера — их
                        // текст ("connection refused" к unix-сокету go_client<->Android,
                        // "FAILED") ложно триггерил connectionErrorHint() с подсказкой
                        // "Сервер отклонил подключение", хотя сервер тут вообще не при чём.
                        isError && !lineTrim.contains("[RAW-DIAG") -> {
                            // Полный текст ошибки — в logcat (попадает в «Экспорт логов»):
                            // в UI ошибки воркеров группируются и сокращаются.
                            android.util.Log.w("GoClient", lineTrim.replace(LONG_SECRET, "<…>").take(400))
                            val pipeParts = lineTrim.split(" | ", limit = 2)
                            val mainLine = pipeParts[0]
                            val goHint = pipeParts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                            // Формируем уникальный ключ ошибки на основе её типа (группируем по типу ошибки)
                            val errorKey = when {
                                mainLine.contains("lookup login.vk.ru", true) -> "err_vk_dns"
                                mainLine.contains("connection refused", true) -> "err_conn_refused"
                                mainLine.contains("timeout", true) || mainLine.contains("context canceled", true) -> "err_timeout"
                                mainLine.contains("кредов", true) -> "err_creds"
                                mainLine.contains("DTLS", true) -> "err_dtls"
                                mainLine.contains("[TURN]", true) -> "err_turn"
                                mainLine.contains("[ВОРКЕР", true) -> "err_worker"
                                else -> "general_error_" + mainLine.take(15).hashCode()
                            }
                            val errorMessage = when (errorKey) {
                                "err_vk_dns" ->
                                    "[СЕТЬ] DNS до VK недоступен: login.vk.ru — смените DNS в ⚙️ → Сеть"
                                "err_dtls", "err_worker" -> shortenWorkerError(mainLine)
                                else -> mainLine
                            }
                            updateLog(errorKey, errorMessage, 99, true)
                            val hint = goHint ?: connectionErrorHint(mainLine)
                            if (hint != null) {
                                updateLog("${errorKey}_hint", "[ПОДСКАЗКА] $hint", 99, true)
                            }
                            if (errorKey == "err_vk_dns") {
                                failConnectionPipeline(ConnectionStep.DNS, maxCurrentStep = ConnectionStep.VK)
                                updateLog(
                                    "go_dns_tip",
                                    "[СЕТЬ] Откройте ⚙️ → Сеть и выберите другой DNS (Яндекс / Cloudflare / Google / Свой)",
                                    99,
                                    true
                                )
                            } else if (errorKey == "err_dtls" || errorKey == "err_worker" || errorKey == "err_timeout") {
                                failConnectionPipeline(ConnectionStep.DTLS)
                            }
                        }
                    }

                    // 3. Обработка конфига (Скрываем от пользователя)
                    if (line.contains("╔") && line.contains("WireGuard")) {
                        collectingConfig = true
                        configBuilder.clear()
                        setConnectionPipelineCurrent(transportPipelineStep())
                        return@forEachLine
                    } else if (line.contains("╔") && line.contains("RAW Конфиг")) {
                        collectingRawConfig = true
                        rawConfigBuilder.clear()
                        setConnectionPipelineCurrent(transportPipelineStep())
                        return@forEachLine
                    } else if (collectingRawConfig) {
                        if (line.contains("╚")) {
                            collectingRawConfig = false
                            val raw = rawConfigBuilder.toString().trim()
                            // Строки вида "IP = 10.70.x.y", "DNS = ...", "MTU = ..."
                            val fields = raw.lines().associate { l ->
                                val (k, v) = l.split("=", limit = 2).map { it.trim() }.let {
                                    (it.getOrElse(0) { "" }) to (it.getOrElse(1) { "" })
                                }
                                k to v
                            }
                            val ip = fields["IP"].orEmpty()
                            val dnsCsv = fields["DNS"].orEmpty()
                            val mtu = fields["MTU"]?.toIntOrNull() ?: 1280
                            val rawParams = currentParams
                            val rawCtx = lastContext?.get()
                            if (ip.isEmpty() || rawCtx == null) {
                                failConnectionPipeline(ConnectionStep.RAW)
                                updateLog("rawtun_conf_error", "[RAW] Некорректный конфиг от сервера или нет контекста", 99, true)
                            } else {
                                launch(Dispatchers.Main) {
                                    if (!current()) return@launch
                                    try {
                                        RawTunEngine.start(rawCtx, ip, dnsCsv, mtu, rawTunSockName)
                                        markConnectionPipelineCompleted(ConnectionStep.RAW)
                                        finishConnectionPipeline()
                                        stats.value = "RAW $ip"
                                    } catch (e: Exception) {
                                        failConnectionPipeline(ConnectionStep.RAW)
                                        val msg = "Ошибка запуска raw-VPN: ${e.readableMessage()}"
                                        updateLog("rawtun_start_error", msg, 99, true)
                                        lastFatalError.value = msg
                                    }
                                }
                            }
                        } else if (line.contains("║")) {
                            val content = line.replace("║", "").trim()
                            if (content.isNotEmpty()) {
                                rawConfigBuilder.appendLine(content)
                            }
                        }
                        return@forEachLine
                    } else if (lineTrim.contains("[SOCKS] listening")) {
                        val isRaw = currentParams?.isRawTunMode == true
                        updateLog(
                            "socks_ready",
                            "[SOCKS] listening ${currentParams?.socksListenAddress ?: lineTrim.substringAfter("listening").trim()}",
                            1,
                            false
                        )
                        // Raw использует тот же локальный Go-listener (userspace WG/
                        // SOCKS-обвязка), что и настоящий SOCKS5-режим, но это не
                        // финальный шаг для Raw — дальше идёт RAW-конфиг (см. блок
                        // collectingRawConfig выше), поэтому здесь его не завершаем.
                        if (!isRaw) {
                            markConnectionPipelineCompleted(ConnectionStep.SOCKS)
                            finishConnectionPipeline()
                        }
                        stats.value = if (isRaw) {
                            "Ожидание данных..."
                        } else {
                            currentParams?.socksListenAddress?.let { "SOCKS $it" } ?: "SOCKS активен"
                        }
                        return@forEachLine
                    } else if (lineTrim.contains("[SOCKS] Ошибка") || lineTrim.contains("[SOCKS] Сервер остановлен")) {
                        failConnectionPipeline(transportPipelineStep())
                        updateLog("socks_error", lineTrim, 99, true)
                        return@forEachLine
                    } else if (collectingConfig) {
                        if (line.contains("╚")) {
                            collectingConfig = false
                            val configStr = configBuilder.toString().trim()
                            synchronized(startGate) {
                                if (current()) config.value = configStr
                            }

                            if (currentParams?.isSocksMode == true) {
                                // Userspace WG + SOCKS поднимает Go; Android VPN не трогаем.
                                updateLog("socks_wg_conf", "[SOCKS] Конфиг получен, ждём локальный прокси…", 1, false)
                            } else {
                                launch(Dispatchers.Main) {
                                    if (!current()) return@launch
                                    try {
                                        while (controlPlaneBootstrapInProgress) delay(100)
                                        if (!current()) return@launch
                                        val keepExisting = keepWireGuardOnNextConfig &&
                                            preservedWireGuardConfig == configStr &&
                                            wgHelper?.watchdogState() == WireGuardHelper.WatchdogState.UP
                                        keepWireGuardOnNextConfig = false
                                        preservedWireGuardConfig = null
                                        if (!keepExisting) {
                                            wgHelper?.startTunnel(configStr)
                                        } else {
                                            updateLog("network_wg_kept", "[VPN] WireGuard-интерфейс сохранён при перезапуске транспорта", 1, false)
                                        }
                                        if (!current()) return@launch
                                        configuredGeneration = generation
                                        interactiveAuth = false
                                        markConnectionPipelineCompleted(ConnectionStep.VPN)
                                        finishConnectionPipeline()
                                    } catch (e: Exception) {
                                        if (!current()) return@launch
                                        failConnectionPipeline(ConnectionStep.VPN)
                                        val msg = "Ошибка запуска VPN: ${e.readableMessage()}"
                                        updateLog("vpn_start_error", msg, 99, true)
                                        lastFatalError.value = msg
                                    }
                                }
                            }
                        } else if (line.contains("║")) {
                            val content = line.replace("║", "").trim()
                            if (content.isNotEmpty()) {
                                configBuilder.appendLine(content)
                            }
                        }
                        return@forEachLine
                    } else if (lineTrim.isNotEmpty() && !lineTrim.contains("ВОРКЕР") && !lineTrim.contains("ПИНГ") && !lineTrim.contains("Байт/сек")) {
                        // Если строка вообще ни подо что не подошла (например, panic или linker error)
                        // [RAW-DIAG] из go_client (см. rawDiagf в go_client/raw_diag.go) — в обычном
                        // (не подробном) режиме в UI-лог НЕ идут, только в logcat (см. ниже), иначе
                        // экран логов забивается десятками технических строк на каждое подключение.
                        // Реальный "немой зависон" всё равно будет виден: recvTunFD/readLoop таймауты
                        // в итоге приводят к isError-строкам (FATAL_AUTH, таймауты пайплайна и т.п.),
                        // которые показываются всегда независимо от режима.
                        val isRawDiag = lineTrim.contains("[RAW-DIAG")
                        if (isRawDiag) {
                            // go_client's stdout не идёт через android.util.Log сам по
                            // себе — без явного вызова здесь эти строки были бы видны
                            // только в UI-логе приложения, но не в реальном logcat,
                            // который тянет кнопка "Поделиться" на экране логов.
                            if (isError) android.util.Log.w("Go", lineTrim) else android.util.Log.i("Go", lineTrim)
                        }
                        if (isDetailedLogsEnabled || isError) {
                            updateLog("go_unhandled_${lineTrim.hashCode()}", "[Go] $lineTrim", 3, isError)
                        }
                    }
                } }
            } catch (e: Exception) {
                if (current() && !transportRestartInProgress) {
                    updateLog("sys_error", "Процесс остановлен: ${e.message}", -1, true)
                }
            } finally {
                synchronized(startGate) {
                    // Если процесс умер сам, ловим код выхода
                    try {
                        val exitCode = observedProcess.exitValue()
                        if (current() && exitCode != 0 && !transportRestartInProgress) {
                            updateLog("sys_exit", "Процесс крашнулся с кодом $exitCode", 99, true)
                        }
                    } catch (_: IllegalThreadStateException) {
                        if (current() && !transportRestartInProgress) {
                            observedProcess.destroy()
                        }
                    }
                    if (current()) {
                        process = null
                        if (!transportRestartInProgress) {
                            markRunning(false)
                        }
                    }
                }
            }
        }
        readerJobs.track(readerJob, observedProcess)
        readerJob.start()
    }

    private fun handleCriticalError(message: String, generation: Long = connectionGeneration.get()) {
        synchronized(startGate) {
        if (connectionGeneration.get() != generation) return
        updateLog("circuit_breaker", "[СТОП] $message", -1, true)
        stop()
        }
    }

    private fun handleHashError(generation: Long) {
        synchronized(startGate) {
        if (connectionGeneration.get() != generation) return
        val params = currentParams ?: return
        val context = lastContext?.get() ?: return

        currentHashErrorCount = 0
        forceRegenerateUA = true // Перегенерируем UA при следующих ошибках

        if (params.secondaryVkHash.isNotEmpty() && activeHashIndex == 0) {
            updateLog("hash_switch", "Основной хеш мертв. Переключение на запасной...", 50, true)
            activeHashIndex = 1
            stopOnlyProcess()
            start(context, params, isSwitching = true, expectedGeneration = generation, allowInteractiveAuth = false)
        } else {
            val msg = if (activeHashIndex == 1) "Запасной хеш тоже мертв. Отключение." else "Хеш умер, запасного нет. Отключение."
            handleCriticalError(msg, generation)
        }
    }
    }

    // ==================== WATCHDOG ====================
    // Проверяет, жив ли Go-процесс. Если умер — перезапускает.
    // Если процесс жив, но 0 воркеров уже 30 сек — тоже перезапуск (зомби).
    private fun startWatchdog(context: Context, params: TunnelParams, generation: Long) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var zeroWorkersSince = 0L
            delay(10_000) // Даём 10 сек на старт
            while (isActive && running.value && connectionGeneration.get() == generation) {
                if (controlPlaneBootstrapInProgress) { zeroWorkersSince = 0L; delay(1000); continue }
                val proc = process
                if (proc == null || !proc.isAlive) {
                    // Go-процесс мёртв! применяем экспоненциальный бэкофф перед перезапуском
                    val backoffMs = min(maxRestartBackoffSec * 1000L, (1000.0 * 2.0.pow(restartAttempts.toDouble())).toLong())
                    updateLog("watchdog", "⚠ Процесс упал. Перезапуск... (попытка ${restartAttempts + 1}, задержка ${backoffMs / 1000}s)", 50, true)
                    activeWorkers.value = 0
                    liveWorkers.value = 0
                    liveWorkersTracker.reset()
                    forceRegenerateUA = true
                    delay(backoffMs)
                    if (running.value && connectionGeneration.get() == generation) {
                        restartAttempts = (restartAttempts + 1).coerceAtMost(6)
                        reconnectAll("процесс упал", expectedGeneration = generation)
                    }
                    return@launch // startWatchdog будет перезапущен из start()
                }

                // Детекция зомби: процесс жив, но 0 воркеров
                val workers = activeWorkers.value
                if (workers <= 0) {
                    if (zeroWorkersSince == 0L) {
                        zeroWorkersSince = System.currentTimeMillis()
                    } else if (
                        wrapAuthTimeoutCount >= 3 &&
                        processStartedAtMs > 0L &&
                        System.currentTimeMillis() - processStartedAtMs > 60_000 &&
                        lastActiveAtMs == 0L &&
                        !ManlCaptchaWebViewManager.isCaptchaPending
                    ) {
                        handleCriticalError("\uD83D\uDD12 Неверный пароль подключения или несовместимый WRAP. Воркеры остановлены.", generation)
                        return@launch
                    } else {
                        val zeroLimitMs = zeroWorkersWatchdogLimitMs(teamsActive, lastActiveAtMs > 0L)
                        if (System.currentTimeMillis() - zeroWorkersSince > zeroLimitMs && !ManlCaptchaWebViewManager.isCaptchaPending) {
                            updateLog("watchdog", "⚠ Зомби-процесс (0 воркеров ${zeroLimitMs / 1000}с). Перезапуск...", 50, true)
                            forceRegenerateUA = true
                            restartTransport("зомби-процесс")
                            return@launch
                        }
                    }
                } else {
                    zeroWorkersSince = 0L
                    // Успешная активность — сбрасываем счётчик попыток рестарта
                    restartAttempts = 0

                    val now = System.currentTimeMillis()
                    if (
                        processStartedAtMs > 0L &&
                        now - processStartedAtMs > HEALTH_CHECK_GRACE_MS &&
                        lastStatsReceivedAtMs > 0L &&
                        now - lastStatsReceivedAtMs > STALE_STATS_MS &&
                        !ManlCaptchaWebViewManager.isCaptchaPending
                    ) {
                        updateLog(
                            "health_stale",
                            "⚠ Нет статистики от воркеров ${STALE_STATS_MS / 1000}с — переподключение...",
                            50,
                            true
                        )
                        restartTransport("зависшее соединение")
                        return@launch
                    }
                }

                delay(5_000)
            }
        }
    }

    fun currentGeneration(): Long = connectionGeneration.get()

    /**
     * Экран выключился/включился. При выключенном экране Go шлёт keepalive
     * реже, чтобы радио спало; при включении сразу проверяет все потоки
     * (go_client/liveness.go). Запись в stdin всегда уходит на Dispatchers.IO,
     * чтобы не блокировать Main thread из BroadcastReceiver.
     */
    fun setScreenOn(on: Boolean) {
        if (!screenStateSync.setDesired(on)) return
        launchScreenStateSync(targetProcess = null, expectedGeneration = null)
    }

    private fun launchScreenStateSync(targetProcess: Process?, expectedGeneration: Long?) {
        scope.launch(Dispatchers.IO) {
            val proc = targetProcess ?: synchronized(startGate) {
                process?.takeIf { it.isAlive }
            } ?: return@launch
            try {
                synchronized(processStdinLock) {
                    while (true) {
                        if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return@launch
                        if (process !== proc || !proc.isAlive) return@launch
                        val cmd = screenStateSync.nextCommandFor(proc) ?: return@launch
                        proc.outputStream.write("$cmd\n".toByteArray(Charsets.UTF_8))
                        proc.outputStream.flush()
                        screenStateSync.markSent(proc, cmd)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("WDTT", "Failed to sync screen state to Go stdin: ${e.message}")
            }
        }
    }

    fun notifyNetworkChanged(expectedGeneration: Long? = null): Boolean {
        val proc = synchronized(startGate) {
            if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return false
            if (!running.value || transportRestartInProgress || controlPlaneBootstrapInProgress) return false
            process?.takeIf { it.isAlive } ?: return false
        }
        return try {
            synchronized(processStdinLock) {
                if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return false
                if (process !== proc || !proc.isAlive) return false
                proc.outputStream.write("NETWORK_CHANGED\n".toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("WDTT", "Failed to send NETWORK_CHANGED: ${e.message}")
            false
        }
    }

    fun restartTransport(reason: String = "смена сети", force: Boolean = false, expectedGeneration: Long? = null) {
        reconnectAll(reason, force = force, preserveVpn = true, expectedGeneration = expectedGeneration)
    }

    fun isRawTunModeActive(): Boolean = currentParams?.isRawTunMode == true

    fun hasRecentTransportActivity(maxAgeMs: Long = 25_000L): Boolean {
        val now = System.currentTimeMillis()
        return running.value &&
            activeWorkers.value > 0 &&
            lastDownlinkChangedAtMs > 0L &&
            now - lastDownlinkChangedAtMs <= maxAgeMs
    }

    fun hasDownlinkTrafficSince(sinceMs: Long): Boolean = lastDownlinkChangedAtMs >= sinceMs

    fun captureTrafficBaseline(kickedAtMs: Long = System.currentTimeMillis()): TunnelTrafficBaseline =
        TunnelTrafficBaseline(
            kickedAtMs = kickedAtMs,
            rxBytes = lastRxBytes,
            txBytes = lastTxBytes,
        )

    fun isRecoveredSince(baseline: TunnelTrafficBaseline, statsFreshAfterMs: Long = 2_000L): Boolean =
        isTunnelRecoveredAfterNetworkSwitch(
            baseline = baseline,
            current = TunnelTrafficSnapshot(
                running = running.value,
                activeWorkers = activeWorkers.value,
                lastActiveAtMs = lastActiveAtMs,
                lastStatsReceivedAtMs = lastStatsReceivedAtMs,
                rxBytes = lastRxBytes,
                txBytes = lastTxBytes,
            ),
            statsFreshAfterMs = statsFreshAfterMs,
        )

    fun reconnectAll(
        reason: String,
        force: Boolean = false,
        preserveVpn: Boolean = false,
        expectedGeneration: Long? = null,
    ) {
        synchronized(startGate) {
            if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return
            if (controlPlaneBootstrapInProgress || reconnectJob?.isActive == true) return
            val params = currentParams ?: return
            val context = lastContext?.get() ?: return
            val expected = expectedGeneration ?: connectionGeneration.get()
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                var generation = expected
                reconnectMutex.withLock {
                    connectionGeneration.requireCurrent(generation)
                    if (controlPlaneBootstrapInProgress) return@withLock
                    val now = System.currentTimeMillis()
                    if (!force && now - lastReconnectAtMs < MIN_RECONNECT_INTERVAL_MS) return@withLock
                    lastReconnectAtMs = now
                    connectionGeneration.withCurrent(generation) {
                        isReconnecting.value = true
                        transportRestartInProgress = true
                        preserveVpnDuringReconnect = preserveVpn
                    }
                    updateLog("reconnect", "Reconnecting ($reason)", 50, false)
                    try {
                        val previousConfig = connectionGeneration.withCurrent(generation) { config.value?.trim() }
                        ensureTransportStopped(params.port, generation)
                        connectionGeneration.requireCurrent(generation)
                        if (!preserveVpn) wgHelper?.stopTunnel()
                        val acceptedStart = synchronized(startGate) {
                            connectionGeneration.requireCurrent(generation)
                            keepWireGuardOnNextConfig = preserveVpn
                            preservedWireGuardConfig = if (preserveVpn) previousConfig else null
                            activeWorkers.value = 0
                            liveWorkers.value = 0
                            liveWorkersTracker.reset()
                            processStartedAtMs = 0L
                            lastActiveAtMs = 0L
                            lastStatsReceivedAtMs = 0L
                            resetTransportTrafficHealth()
                            markRunning(false)
                            config.value = null
                            val nextGeneration = start(context, params, isSwitching = true,
                                expectedGeneration = generation, allowInteractiveAuth = false)
                                ?: return@withLock
                            nextGeneration to startJob
                        }
                        generation = acceptedStart.first
                        connectionGeneration.requireCurrent(generation)
                        acceptedStart.second?.join()
                        connectionGeneration.requireCurrent(generation)
                        if (currentParams == null || process == null) return@withLock
                        awaitWireGuardReady(generation, awaitTransportReadyTimeoutMs(teamsActive))
                        connectionGeneration.requireCurrent(generation)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (connectionGeneration.get() == generation) {
                            handleSwitchingStartFailed(e.message ?: e::class.java.simpleName, generation)
                        }
                    } finally {
                        synchronized(startGate) {
                            if (connectionGeneration.get() == generation) {
                                preserveVpnDuringReconnect = false
                                transportRestartInProgress = false
                                isReconnecting.value = false
                            }
                        }
                    }
                }
            }
            reconnectJob = job
            job.start()
        }
    }

    fun pause() {
        if (!running.value) return
        killProcess() // Не ставим running=false, чтоб сервис не умер
        activeWorkers.value = 0
        liveWorkers.value = 0
        liveWorkersTracker.reset()
    }

    fun resume() {
        restartTransport("сеть появилась", force = true)
    }

    private fun resetTransportTrafficHealth() {
        lastUplinkMb = 0.0
        lastDownlinkMb = 0.0
        lastRxBytes = 0L
        lastTxBytes = 0L
        lastUplinkChangedAtMs = 0L
        lastDownlinkChangedAtMs = 0L
    }

    private suspend fun awaitRawTunReady(timeoutMs: Long = 20_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (RawTunEngine.running) return
            val proc = process
            if (proc == null || !proc.isAlive) {
                error("RAW: go_client завершился до подъёма TUN")
            }
            delay(100)
        }
        error("RAW TUN не поднялся за ${timeoutMs / 1000} с")
    }

    private suspend fun awaitWireGuardReady(expectedGeneration: Long, timeoutMs: Long = 20_000L) {
        awaitGenerationTransportReady(
            expectedGeneration = expectedGeneration,
            timeoutMs = timeoutMs,
            nowMs = android.os.SystemClock::elapsedRealtime,
            sleepMs = { delay(it) },
            requireCurrent = { connectionGeneration.requireCurrent(expectedGeneration) },
            configuredGeneration = { configuredGeneration },
            interfaceReady = {
                when (wgHelper?.watchdogState()) {
                    WireGuardHelper.WatchdogState.UP,
                    WireGuardHelper.WatchdogState.DISABLED_BY_EMPTY_WHITELIST -> true
                    else -> false
                }
            },
            processAlive = { process?.isAlive == true },
            processDiedMessage = "WireGuard: go_client завершился до подъёма VPN",
            timeoutMessage = "WireGuard VPN не поднялся за ${timeoutMs / 1000} с",
        )
    }

    // Убивает процесс без изменения running
    private fun killProcess() {
        val retired = synchronized(startGate) { detachTransport() }
        stopCapturedProcesses(retired)
    }

    private fun stopGoProcessGracefully(proc: Process?) {
        synchronized(startGate) { if (process === proc) process = null }
        if (proc == null) return
        try {
            synchronized(processStdinLock) {
                proc.outputStream.write("STOP\n".toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }
        } catch (_: Exception) {
        }
        try {
            proc.waitFor(400, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        if (proc.isAlive) {
            try {
                proc.destroy()
            } catch (_: Exception) {
            }
            try {
                proc.waitFor(800, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
        if (proc.isAlive) {
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
            try {
                proc.waitFor(1500, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
    }

    private fun canBindUdpPort(port: Int): Boolean {
        return try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun waitForUdpPortFree(port: Int, timeoutMs: Long = 6000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (canBindUdpPort(port)) return
            delay(100)
        }
        updateLog(
            "port_wait_warn",
            "Порт $port занят дольше обычного, пробуем запуск…",
            50,
            true
        )
    }

    private data class RetiredTransport(val process: Process?, val readers: List<Pair<Job, Process>>)

    /** Must hold startGate; captured processes can be stopped without touching replacements. */
    private fun detachTransport(): RetiredTransport {
        watchdogJob?.cancel()
        val readers = readerJobs.cancelSnapshot()
        val captured = process
        process = null
        return RetiredTransport(captured, readers)
    }

    private fun stopCapturedProcesses(retired: RetiredTransport) {
        (listOfNotNull(retired.process) + retired.readers.map { it.second }).distinct()
            .forEach { stopGoProcessGracefully(it) }
    }

    private suspend fun finishTransportStop(retired: RetiredTransport) {
        stopCapturedProcesses(retired)
        retired.readers.forEach { it.first.join() }
    }

    private suspend fun ensureTransportStopped(port: Int, generation: Long) {
        val retired = synchronized(startGate) {
            connectionGeneration.requireCurrent(generation)
            detachTransport()
        }
        finishTransportStop(retired)
        connectionGeneration.requireCurrent(generation)
        waitForUdpPortFree(port)
    }

    private fun saveRemainingTraffic() {
        val id = activeProfileId
        val total = lastSessionTrafficMb
        val saved = lastSavedTrafficMb
        val diff = total - saved
        val context = lastContext?.get()
        if (id.isNotEmpty() && diff > 0.0 && context != null) {
            val appContext = context.applicationContext
            scope.launch {
                try {
                    ProfilesStore(appContext).incrementProfileTraffic(id, diff)
                } catch (_: Exception) {}
            }
        }
        activeProfileId = ""
        lastSavedTrafficMb = 0.0
        lastSessionTrafficMb = 0.0
    }

    private fun stopOnlyProcess() {
        saveRemainingTraffic()
        killProcess()
        markRunning(false)
        isConnecting.value = false
    }

    private fun log(message: String) {
        updateLog("internal_${message.hashCode()}", message, 50, false)
    }

    fun stop(force: Boolean = false) {
        synchronized(startGate) {
        if (!force && isConnecting.value && !running.value) {
            val age = System.currentTimeMillis() - connectingStartedAtMs
            if (age in 0 until CONNECT_STOP_GRACE_MS) {
                android.util.Log.w("WDTT", "Ignoring STOP during connect grace (${age}ms)")
                return
            }
        }
        val stoppedGeneration = connectionGeneration.incrementAndGet()
        val reloadsToRetire = retireReloads()
        val readersToRetire = readerJobs.cancelSnapshot()
        val previousStop = stopJob
        val reconnectSnapshot = reconnectJob
        reconnectJob = null
        reconnectSnapshot?.cancel()
        val startSnapshot = startJob
        startSnapshot?.cancel()
        startJob = null
        val processSnapshot = process
        process = null
        saveRemainingTraffic()
        try {
            VkAuthWebViewManager.notifyCancelled()
        } catch (_: Exception) {
        }
        // Мгновенно отражаем "выключено" в UI — кнопка не должна казаться
        // зависшей, пока где-то внутри backend.setState()/RawTunEngine.stop()
        // или stopGoProcessGracefully() (до 2.7с синхронных waitFor на
        // SIGTERM/SIGKILL, если Go-процесс не отвечает на STOP) идёт
        // медленный (или подвисший) системный вызов. Реальный teardown уходит
        // в фоновую корутину (stopJob); следующий start() дожидается именно
        // stopJob, а не блокирует вызывающий (обычно главный) поток.
        watchdogJob?.cancel()
        recoveryState.reset()
        markRunning(false)
        isConnecting.value = false
        activeWorkers.value = 0
        liveWorkers.value = 0
        liveWorkersTracker.reset()
        config.value = null
        configuredGeneration = -1L
        // При ошибке шага оставляем схему с крестиком; иначе прячем.
        if (connectionPipeline.value.failed == null) {
            hideConnectionPipeline()
        } else {
            cancelPipelineStepTimeout()
        }
        ManlCaptchaWebViewManager.cancelCaptcha()

        val paramsSnapshot = currentParams
        val wgHelperSnapshot = wgHelper
        currentParams = null
        teamsActive = false
        stopJob = scope.launch(Dispatchers.IO) {
            previousStop?.join()
            reconnectSnapshot?.join()
            startSnapshot?.join()
            finishTransportStop(RetiredTransport(processSnapshot, readersToRetire))
            reloadsToRetire.forEach { it.join() }
            if (paramsSnapshot?.isRawTunMode == true) {
                val ctx = lastContext?.get()
                if (ctx != null) {
                    runCatching { RawTunEngine.stop(ctx) }
                }
            }
            runCatching { wgHelperSnapshot?.stopTunnel() }
            releaseWarmedService(stoppedGeneration)
        }
        }
    }

    fun reloadWireGuard() {
        synchronized(startGate) {
            if (controlPlaneBootstrapInProgress || !running.value || currentParams?.isSocksMode == true) return
            val generation = connectionGeneration.get()
            val helper = wgHelper ?: return
            val savedConfig = config.value ?: return
            lateinit var job: Job
            job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                connectionGeneration.requireCurrent(generation)
                helper.reloadTunnel(savedConfig)
                connectionGeneration.requireCurrent(generation)
            }
            reloadJobs.track(job, Unit)
            job.start()
        }
    }

    /** Called under startGate; teardown joins these before shutting down WireGuard. */
    private fun retireReloads(): List<Job> = reloadJobs.cancelSnapshot().map { it.first }

    // ==================== CAPTCHA SOLVER (WebView Mode) ====================

    private fun controlPlaneTimeoutMs(): Long = if (interactiveAuth) 120_000L else 20_000L

    private suspend fun <T> withControlPlaneNetwork(ctx: Context, expectedGeneration: Long? = null, action: suspend () -> T): T {
        var savedConfig: String? = null
        val generation = expectedGeneration ?: connectionGeneration.get()
        val helper = wgHelper
        return kotlinx.coroutines.withTimeout(controlPlaneTimeoutMs()) {
        controlPlane.run(
            release = {
                if (connectionGeneration.get() != generation || currentParams == null) {
                    throw CancellationException("Stale control bootstrap")
                }
                if (helper?.watchdogState() == WireGuardHelper.WatchdogState.UP) {
                    savedConfig = config.value ?: preservedWireGuardConfig
                    check(savedConfig != null) { "Cannot release VPN without its restore configuration" }
                    helper.stopTunnel()
                }
                if (connectionGeneration.get() != generation || currentParams == null) {
                    throw CancellationException("Stopped before control bootstrap")
                }
                warmTransportProtector(ctx)
            },
            restore = {
                if (connectionGeneration.get() == generation && currentParams != null) {
                    savedConfig?.let { helper?.startTunnel(it) }
                }
            },
            action = {
                if (connectionGeneration.get() != generation || currentParams == null) {
                    throw CancellationException("Connection stopped during control bootstrap")
                }
                val result = action()
                if (connectionGeneration.get() != generation || currentParams == null) {
                    throw CancellationException("Connection changed during control bootstrap")
                }
                result
            },
        )
        }
    }

    fun releaseUnrequestedWarmService(context: Context) {
        synchronized(startGate) {
            val generation = connectionGeneration.get()
            scope.launch {
                if (!RecoveryIntentStore.requested(context)) releaseWarmedService(generation, context)
            }
        }
    }

    private suspend fun releaseWarmedService(generation: Long, context: Context? = null) {
        if (connectionGeneration.get() != generation) return
        val ctx = context ?: lastContext?.get() ?: return
        if (wgHelper?.watchdogState() == WireGuardHelper.WatchdogState.UP) return
        withContext(Dispatchers.Main) {
            synchronized(startGate) {
                if (connectionGeneration.get() == generation) {
                    retiringWarmOwner = TransportSocketProtector.ownerIdentity()
                    ctx.stopService(android.content.Intent(ctx, AlwaysOnVpnService::class.java))
                }
            }
        }
        awaitRetiringWarmOwner()
    }

    private suspend fun awaitRetiringWarmOwner() {
        val owner = retiringWarmOwner ?: return
        TransportSocketProtector.awaitOwnerReleased(owner)
        if (retiringWarmOwner === owner) retiringWarmOwner = null
    }

    private suspend fun warmTransportProtector(ctx: Context): String {
        awaitRetiringWarmOwner()
        withContext(Dispatchers.Main) {
            ctx.startService(AlwaysOnVpnService.warmupIntent(ctx))
        }
        repeat(50) {
            TransportSocketProtector.name()?.let { return it }
            delay(100)
        }
        error("VPN socket protector did not start")
    }

    private fun formatCaptchaErrorResult(code: String, allowManualFallback: Boolean): String =
        if (allowManualFallback) "error:$code" else "error:$code;non_interactive"

    /**
     * Вызывается при получении CAPTCHA_SOLVE от Go-процесса.
     * auto: одна короткая скрытая попытка для Go-оркестратора.
     * manual: сразу видимый WebView.
     * selected: старое поведение из UI, когда пользователь сам выбрал режим.
     * Результат ВСЕГДА отправляется обратно в Go через writeCaptchaResult.
     */
    private suspend fun handleCaptchaSolve(
        requestId: String,
        requestMode: String,
        redirectUri: String,
        sessionToken: String,
        observedProcess: Process,
        generation: Long,
    ) {
        connectionGeneration.requireCurrent(generation)
        val allowManualFallback = interactiveAuth
        val ctx = lastContext?.get() ?: run {
            writeCaptchaResult(formatCaptchaErrorResult("context is null", allowManualFallback), observedProcess, generation, requestId)
            return
        }
        val mode = requestMode.lowercase()

        try {
            if (!interactiveAuth && (mode == "manual" || (mode == "selected" && currentCaptchaSolveMethod != "auto"))) {
                error("CAPTCHA needs an explicit connection attempt")
            }
            if (mode == "manual") {
                VkWebViewCookies.clearCaptchaCookies()
            }
            val token = withControlPlaneNetwork(ctx, generation) {
                when (mode) {
                    "auto" -> solveSingleAutoWebViewCaptcha(redirectUri, sessionToken)
                    "manual" -> {
                        updateLog("captcha_wv_step_1", "[КАПЧА WBV] Создание ручного WebView...", 5, false)
                        ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                    }
                    else -> {
                        if (currentCaptchaSolveMethod == "auto") {
                            solveAutoWebViewCaptcha(ctx, redirectUri, sessionToken)
                        } else {
                            updateLog("captcha_wv_step_1", "[КАПЧА WBV] Создание ручного WebView...", 5, false)
                            ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                        }
                    }
                }
            }
            updateLog("captcha_wv_step_4", "[КАПЧА WBV] Капча решена ✓", 5, false)
            writeCaptchaResult(token, observedProcess, generation, requestId)
        } catch (e: IllegalStateException) {
            val errorMsg = e.message ?: "WV state error"
            updateLog("captcha_wv_err", "[КАПЧА WBV] $errorMsg", 5, true)
            writeCaptchaResult(formatCaptchaErrorResult(errorMsg, allowManualFallback && interactiveAuth), observedProcess, generation, requestId)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            updateLog("captcha_wv_err", "[КАПЧА WBV] Таймаут WebView", 5, true)
            writeCaptchaResult(formatCaptchaErrorResult("timeout", allowManualFallback && interactiveAuth), observedProcess, generation, requestId)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            updateLog("captcha_wv_err", "[КАПЧА WBV] Отменено", 5, true)
            writeCaptchaResult(formatCaptchaErrorResult("cancelled", allowManualFallback && interactiveAuth), observedProcess, generation, requestId)
        } catch (e: Exception) {
            val errorMsg = e.message ?: "${e::class.simpleName}"
            if (errorMsg != "tunnel stopped") {
                updateLog("captcha_wv_err", "[КАПЧА WBV] Ошибка — $errorMsg", 5, true)
            }
            writeCaptchaResult(formatCaptchaErrorResult(errorMsg, allowManualFallback && interactiveAuth), observedProcess, generation, requestId)
        }

        // WebView уничтожен в finally блоке соответствующего менеджера.
        updateLog("captcha_wv_step_6", "[КАПЧА WBV] WebView уничтожен", 5, false)
    }

    private suspend fun solveSingleAutoWebViewCaptcha(
        redirectUri: String,
        sessionToken: String
    ): String {
        val timeoutSec = CaptchaWebViewManager.AUTO_CAPTCHA_TIMEOUT_MS / 1000
        updateLog("captcha_wv_step_1", "[КАПЧА WBV] Авто WebView попытка ${timeoutSec}с...", 5, false)
        return CaptchaWebViewManager.solveCaptchaAsync(
            redirectUri,
            sessionToken,
            timeoutMs = CaptchaWebViewManager.AUTO_CAPTCHA_TIMEOUT_MS,
        ) { step ->
            updateLog("captcha_wv_auto_step", "[КАПЧА WBV] $step", 5, false)
        }
    }

    private suspend fun solveAutoWebViewCaptcha(
        ctx: Context,
        redirectUri: String,
        sessionToken: String
    ): String {
        val maxAttempts = if (interactiveAuth) 2 else 1
        for (attempt in 1..maxAttempts) {
            updateLog("captcha_wv_step_1", "[КАПЧА WBV] Авто WebView попытка $attempt/$maxAttempts...", 5, false)
            try {
                return CaptchaWebViewManager.solveCaptchaAsync(redirectUri, sessionToken) { step ->
                    updateLog("captcha_wv_auto_step", "[КАПЧА WBV] $step", 5, false)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                updateLog("captcha_wv_timeout_$attempt", "[КАПЧА WBV] Авто таймаут (${attempt}/$maxAttempts)", 5, attempt == maxAttempts)
                if (attempt == maxAttempts) {
                    check(interactiveAuth) { "CAPTCHA requires user action" }
                    updateLog("captcha_wv_fallback", "[КАПЧА WBV] $maxAttempts таймаута авто, открыт ручной WebView", 5, false)
                    return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
            } catch (e: IllegalStateException) {
                if (e.message == CaptchaWebViewManager.ERROR_SLIDER_DETECTED ||
                    e.message == CaptchaWebViewManager.ERROR_ELEMENT_NOT_FOUND
                ) {
                    val reason = if (e.message == CaptchaWebViewManager.ERROR_SLIDER_DETECTED) {
                        "Обнаружен слайдер"
                    } else {
                        "Элемент капчи не найден"
                    }
                    check(interactiveAuth) { "CAPTCHA requires user action" }
                    updateLog("captcha_wv_fallback", "[КАПЧА WBV] $reason, открыт ручной WebView", 5, false)
                    return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
                throw e
            }
        }
        check(interactiveAuth) { "CAPTCHA requires user action" }
        return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
    }

    /**
     * Записывает результат решения капчи в stdin Go-процесса.
     */
    private fun writeCaptchaResult(
        result: String,
        proc: Process? = process,
        generation: Long = connectionGeneration.get(),
        requestId: String = "",
    ) {
        if (connectionGeneration.get() != generation || proc !== process || proc == null || !proc.isAlive) return
        try {
            val line = if (requestId.isNotEmpty()) {
                "CAPTCHA_RESULT|$requestId|$result\n"
            } else {
                "CAPTCHA_RESULT|$result\n"
            }
            synchronized(processStdinLock) {
                if (connectionGeneration.get() != generation || proc !== process || !proc.isAlive) return
                proc.outputStream.write(line.toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }
        } catch (e: Exception) {
            updateLog("captcha_write_err", "[КАПЧА] Ошибка записи: ${e.message}", 200, true)
        }
    }

    private suspend fun handleVkAuthRequired(hash: String, observedProcess: Process, generation: Long) {
        connectionGeneration.requireCurrent(generation)
        val ctx = lastContext?.get()
        if (ctx == null) {
            writeTurnCredsError(observedProcess, generation)
            return
        }
        updateLog("vk_auth_refresh", "[VK Auth] Обновление TURN для ${vkLinkTag(hash)}", 5, false)
        try {
            val result = withControlPlaneNetwork(ctx, generation) { VkAuthWebViewManager.authenticate(ctx, hash, false) }
            val creds = result.getOrElse {
                writeTurnCredsError(observedProcess, generation)
                updateLog("vk_auth_refresh_fail", "[VK Auth] Ошибка: ${vkSafeReason(it)}", 99, true)
                return
            }
            writeTurnCreds(hash, creds, observedProcess, generation)
            updateLog("vk_auth_refresh_ok", "[VK Auth] TURN обновлены", 5, false)
        } catch (e: Exception) {
            writeTurnCredsError(observedProcess, generation)
            updateLog("vk_auth_refresh_fail", "VK auth: ${vkSafeReason(e)}", 99, true)
        }
    }

    private fun writeTurnCreds(hash: String, creds: VkTurnCreds, proc: Process, generation: Long) {
        if (connectionGeneration.get() != generation || proc !== process || !proc.isAlive) return
        try {
            val line = VkAuthWebViewManager.encodeTurnCredsPayload(hash, creds)
            synchronized(processStdinLock) {
                proc.outputStream.write(line.toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }
        } catch (e: Exception) {
            updateLog("vk_auth_write_err", "Ошибка записи TURN: ${e.message}", 200, true)
        }
    }

    private fun writeTurnCredsError(proc: Process, generation: Long) {
        if (connectionGeneration.get() != generation || proc !== process || !proc.isAlive) return
        try {
            synchronized(processStdinLock) {
                proc.outputStream.write("TURN_CREDS|error:cancelled\n".toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }
        } catch (_: Exception) {
        }
    }

    fun clearLogs() {
        logs.value = emptyList()
        activeWorkers.value = 0
        liveWorkers.value = 0
        liveWorkersTracker.reset()
    }

    fun startCooldown(seconds: Int) {
        cooldownJob?.cancel()
        cooldownSeconds.value = seconds
        cooldownJob = scope.launch(Dispatchers.Main) {
            while (cooldownSeconds.value > 0) {
                delay(1000)
                cooldownSeconds.update { it - 1 }
            }
        }
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }

    private fun resetConnectionPipeline() {
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        cancelPipelineStepTimeout()
        if (!isConnectionPipelineEnabled) {
            connectionPipeline.value = ConnectionPipelineState()
            return
        }
        connectionPipeline.value = ConnectionPipelineState(
            current = ConnectionStep.DNS,
            completed = emptySet(),
            visible = true,
            transportKind = when {
                currentParams?.isRawTunMode == true -> ConnectionTransportKind.RAW
                currentParams?.isSocksMode == true -> ConnectionTransportKind.SOCKS
                else -> ConnectionTransportKind.VPN
            },
            // Raw и Direct(noDtls) идут напрямую RTP-obfs AEAD, без DTLS —
            // шаг DTLS в схеме имеет смысл показывать только для
            // классического VPN-режима.
            dtlsUsed = currentParams?.let { !it.noDtls && !it.isRawTunMode } ?: true,
        )
        armPipelineStepTimeout(ConnectionStep.DNS)
    }

    private fun transportPipelineStep(): ConnectionStep = when {
        currentParams?.isRawTunMode == true -> ConnectionStep.RAW
        currentParams?.isSocksMode == true -> ConnectionStep.SOCKS
        else -> ConnectionStep.VPN
    }

    fun isSocksModeActive(): Boolean = currentParams?.isSocksMode == true

    fun activeSocksListenAddress(): String? =
        currentParams?.takeIf { it.isSocksMode && !it.isRawTunMode }?.socksListenAddress

    /** Подключение, которое работает или устанавливается прямо сейчас; null — туннель не запущен. */
    internal fun activeTunnel(): ActiveTunnel? = synchronized(startGate) {
        val p = currentParams ?: return null
        if (!running.value && !isConnecting.value && !isReconnecting.value) return null
        val socks = if (p.isSocksMode && !p.isRawTunMode) {
            if (p.socksAuthEnabled) SocksEndpoint(p.socksPort, p.socksUsername, p.socksPassword)
            else SocksEndpoint(p.socksPort)
        } else {
            null
        }
        ActiveTunnel(
            peer = p.peer,
            ready = running.value && activeWorkers.value > 0,
            socks = socks,
            generation = connectionGeneration.get(),
        )
    }

    /**
     * Сводка текущего режима/настроек подключения без секретов (пароли, VK-
     * хеши, adminPassword и т.п. намеренно не включены) — для кнопки
     * "Поделиться" на экране логов. peer — это адрес сервера, не секрет.
     */
    fun connectionDiagnosticsSummary(): String {
        val p = currentParams ?: return "Нет активного/последнего подключения"
        val uptime = if (running.value && connectedSinceMs.value > 0L) {
            formatUptime((System.currentTimeMillis() - connectedSinceMs.value).coerceAtLeast(0L))
        } else {
            null
        }
        val wgPlan = if (!p.isSocksMode) WireGuardHelper.lastAppliedTunnelPlan() else null
        return formatConnectionDiagnosticsSummary(
            params = p,
            liveWorkersCount = liveWorkers.value,
            teamsActive = teamsActive,
            uptime = uptime,
            wgPlan = wgPlan,
        )
    }

    private fun hideConnectionPipeline() {
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        cancelPipelineStepTimeout()
        connectionPipeline.value = ConnectionPipelineState()
    }

    private fun scheduleHideConnectionPipeline() {
        pipelineHideJob?.cancel()
        pipelineHideJob = scope.launch {
            delay(PIPELINE_HIDE_AFTER_SUCCESS_MS)
            val state = connectionPipeline.value
            if (state.visible && state.failed == null && state.current == ConnectionStep.DONE) {
                connectionPipeline.value = ConnectionPipelineState()
            }
        }
    }

    private fun cancelPipelineStepTimeout() {
        pipelineStepTimeoutJob?.cancel()
        pipelineStepTimeoutJob = null
    }

    private fun isAccountVkAuthActive(): Boolean =
        !teamsActive && currentParams?.vkAuthMode?.equals("anonymous", ignoreCase = true) == false

    internal fun pipelineTimeoutFor(step: ConnectionStep): Long = when (step) {
        ConnectionStep.VK -> if (teamsActive) PIPELINE_TEAMS_STEP_TIMEOUT_MS else PIPELINE_VK_STEP_TIMEOUT_MS
        ConnectionStep.RAW -> PIPELINE_RAW_STEP_TIMEOUT_MS
        ConnectionStep.TURN -> PIPELINE_TURN_STEP_TIMEOUT_MS
        ConnectionStep.DTLS -> PIPELINE_DTLS_STEP_TIMEOUT_MS
        else -> PIPELINE_STEP_TIMEOUT_MS
    }

    private fun armPipelineStepTimeout(step: ConnectionStep?, expectedGeneration: Long? = null) {
        synchronized(startGate) {
            if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return
            cancelPipelineStepTimeout()
            if (step == null || step == ConnectionStep.DONE) return
            // Много потоков поднимаются постепенно; капча / вход по аккаунту VK ждут пользователя.
            if (step == ConnectionStep.WORKERS || step == ConnectionStep.CAPTCHA) return
            if (step == ConnectionStep.VK && isAccountVkAuthActive()) return

            val timeoutMs = pipelineTimeoutFor(step)
            val generation = expectedGeneration ?: connectionGeneration.get()
            pipelineStepTimeoutJob = scope.launch {
                delay(timeoutMs)
                synchronized(startGate) {
                    if (connectionGeneration.get() != generation) return@launch
                    val state = connectionPipeline.value
                    if (!state.visible || state.failed != null || state.current != step) return@launch
                    onPipelineStepTimeout(step, timeoutMs)
                }
            }
        }
    }

    private fun onPipelineStepTimeout(step: ConnectionStep, timeoutMs: Long = pipelineTimeoutFor(step)) {
        cancelPipelineStepTimeout()
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(failed = step, timedOut = true, current = step, timeoutSec = (timeoutMs / 1000L).toInt())
            }
        }
        updateLog(
            "pipeline_timeout",
            "[СХЕМА] Шаг «${step.label}» не завершился за ${timeoutMs / 1000} с — подключение остановлено",
            99,
            true
        )
        stop(force = true)
    }

    private fun setConnectionPipelineCurrent(step: ConnectionStep, expectedGeneration: Long? = null) {
        synchronized(startGate) {
            if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return
            connectionPipeline.update { state ->
                if (!state.visible) state else state.copy(current = step, failed = null, timedOut = false)
            }
            armPipelineStepTimeout(step, expectedGeneration)
        }
    }

    private fun markConnectionPipelineCompleted(step: ConnectionStep) {
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(completed = state.completed + step, failed = null, timedOut = false)
            }
        }
    }

    private fun markConnectionPipelineCaptchaRequired() {
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(
                    captchaRequired = true,
                    current = ConnectionStep.CAPTCHA,
                    failed = null,
                    timedOut = false,
                )
            }
        }
        armPipelineStepTimeout(ConnectionStep.CAPTCHA)
    }

    private fun advanceConnectionPipeline(completed: ConnectionStep, next: ConnectionStep, expectedGeneration: Long? = null) {
        synchronized(startGate) {
            if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return
            var timerAction = PipelineTimerAction.KEEP
            var current: ConnectionStep? = null
            connectionPipeline.update { state ->
                val transition = applyPipelineAdvance(state, completed, next)
                timerAction = transition.timerAction
                current = transition.state.current
                transition.state
            }
            if (timerAction == PipelineTimerAction.ARM) {
                armPipelineStepTimeout(current, expectedGeneration)
            }
        }
    }

    private fun failConnectionPipeline(
        step: ConnectionStep,
        expectedGeneration: Long? = null,
        maxCurrentStep: ConnectionStep = step,
    ) {
        synchronized(startGate) {
            if (expectedGeneration != null && connectionGeneration.get() != expectedGeneration) return
            var timerAction = PipelineTimerAction.KEEP
            connectionPipeline.update { state ->
                val transition = applyPipelineFailure(state, step, maxCurrentStep)
                timerAction = transition.timerAction
                transition.state
            }
            if (timerAction == PipelineTimerAction.CANCEL) {
                pipelineHideJob?.cancel()
                pipelineHideJob = null
                cancelPipelineStepTimeout()
            }
        }
    }

    private fun finishConnectionPipeline() {
        var shouldScheduleHide = false
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else if (state.current == ConnectionStep.DONE && state.failed == null) {
                state
            } else {
                shouldScheduleHide = true
                val doneSteps = state.stepsToShow().toSet() + ConnectionStep.DONE
                state.copy(
                    current = ConnectionStep.DONE,
                    completed = doneSteps,
                    failed = null,
                    timedOut = false,
                )
            }
        }
        cancelPipelineStepTimeout()
        if (shouldScheduleHide) {
            scheduleHideConnectionPipeline()
        }
    }

    private fun wrapHandshakeWaitMessage(count: Int): String =
        "[WRAP] Handshake не подтвердился ($count). " +
            "Возможно: неверный пароль, сервер недоступен, UDP режет оператор или wdtt-server не запущен"

    /** Длинные токены/креды в тексте ошибок Go не пишем в logcat. */
    private val LONG_SECRET = GO_LOG_LONG_SECRET

    private val IP_PORT = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}:\d{1,5}\b""")

    private fun shortenWorkerError(line: String): String {
        val attempt = Regex("попытка\\s+(\\d+)", RegexOption.IGNORE_CASE)
            .find(line)?.groupValues?.getOrNull(1)
        val worker = Regex("#(\\d+)").find(line)?.groupValues?.getOrNull(1)
        val prefix = buildString {
            append("[ВОРКЕР")
            if (worker != null) append(" #$worker")
            append("] ")
        }
        val lower = line.lowercase()
        val core = when {
            lower.contains("wrap_auth_timeout") || lower.contains("dtls timeout") ->
                "WRAP/DTLS не подтверждён"
            lower.contains("context canceled") ->
                "соединение прервано"
            lower.contains("connection refused") ->
                "сервер отклонил подключение"
            lower.contains("connection reset") ->
                "сервер сбросил соединение"
            lower.contains("timeout") || lower.contains("deadline") ->
                "таймаут"
            lower.contains("turn квота") || lower.contains("quota") ->
                "исчерпана квота TURN"
            lower.contains("turn allocate") ->
                "ошибка TURN Allocate"
            lower.contains("[turn]") ->
                line.substringAfter("[TURN]", line).trim().take(96)
            else ->
                line.substringAfter(": ", line).take(96)
        }
        val address = IP_PORT.find(line)?.value
        return buildString {
            append(prefix)
            append(core)
            if (address != null && !core.contains(address)) append(" — $address")
            if (attempt != null) append(" (попытка $attempt)")
        }
    }

    private fun isBenignSocksIpv6Noise(line: String): Boolean {
        val lower = line.lowercase()
        if (!lower.contains("socks")) return false
        if (lower.contains("blocked by rules")) return true
        if (lower.contains("ipv6 skipped") || lower.contains("ipv6")) return true
        // Connect to [2001:…] / :: … no route
        val looksIpv6 = line.contains("::") || (line.contains('[') && line.contains(']') && line.contains(':'))
        return looksIpv6 && (
            lower.contains("no route") ||
                lower.contains("failed to handle") ||
                lower.contains("connect to")
            )
    }

    private fun connectionErrorHint(line: String): String? {
        val lower = line.lowercase()
        if (isBenignSocksIpv6Noise(line)) return null
        return when {
            lower.contains("wrap_auth_timeout") || lower.contains("dtls timeout") ->
                "Сервер не ответил на WRAP/DTLS — проверьте пароль профиля, IP/порт VPS и что wdtt-server запущен"
            lower.contains("context canceled") ->
                "Соединение прервано до handshake — часто сервер недоступен, UDP режет оператор или сменилась сеть"
            lower.contains("connection refused") ->
                "Сервер отклонил подключение — проверьте IP, порт DTLS и что wdtt-server запущен на VPS"
            lower.contains("connection reset") ->
                "Сервер сбросил соединение — возможен неверный пароль WRAP или перезапуск wdtt-server"
            lower.contains("no route") || lower.contains("network is unreachable") || lower.contains("network is down") ->
                "Нет маршрута до сервера — проверьте интернет; отключите другие VPN/прокси"
            lower.contains("lookup") || lower.contains("no such host") ->
                "DNS не резолвит адрес — смените DNS в ⚙️ → Сеть"
            lower.contains("turn квота") || lower.contains("quota") || lower.contains("error 486") ->
                if (teamsActive) "VK исчерпал TURN-слоты — уменьшите число потоков"
                else "VK исчерпал TURN-слоты — уменьшите число потоков или смените VK-хеш"
            lower.contains("turn allocate") ->
                if (teamsActive) "Ошибка TURN relay — VK может резать UDP; попробуйте TURN по TCP"
                else "Ошибка TURN relay — VK может резать UDP; попробуйте другой хеш или режим капчи"
            lower.contains("rate limit") || lower.contains("flood") || lower.contains("error 29") ->
                if (teamsActive) "VK временно ограничил запросы — подождите или смените IP"
                else "VK временно ограничил запросы — подождите или смените IP/хеш"
            lower.contains("rtp aead") || lower.contains("auth failed") ->
                "Ошибка WRAP/RTP — неверный пароль или несовместимая версия сервера"
            lower.contains("timeout") || lower.contains("deadline") ->
                "Таймаут — сервер не отвечает, проверьте доступность VPS и пароль"
            else -> null
        }
    }
}

data class TunnelParams(
    val peer: String,
    val vkHashes: String,
    val secondaryVkHash: String = "",
    val workersPerHash: Int,
    val port: Int,
    val sni: String = "",
    val connectionPassword: String = "",
    val protocol: String = "udp",
    val captchaMode: String = "auto", // "auto", "wv" или "rjs"
    val captchaSolveMethod: String = "auto", // "manual" или "auto"
    val vkAuthMode: String = "anonymous", // "account" или "anonymous"
    val vkAnonPath: String = "vkcalls", // "vkcalls" или "legacy" (только anonymous)
    /** Потоков на ссылку в режиме аккаунта VK (1..10), см. SettingsStore.accountWorkers. */
    val vkAccountWorkersPerHash: Int = SettingsStore.VK_ACCOUNT_DEFAULT_WORKERS_PER_HASH,
    val goDnsArg: String = "yandex", // yandex/cloudflare/google, doh-*, custom:IP, doh:URL
    val obfsMode: String = "audio", // "audio" or "video"
    val connectionMode: String = SettingsStore.CONNECTION_MODE_VPN, // vpn | socks | box
    val socksPort: Int = SettingsStore.DEFAULT_SOCKS_PORT,
    val socksAuthEnabled: Boolean = false,
    val socksUsername: String = "",
    val socksPassword: String = "",
    /** Экспериментально: RTP-obfs AEAD без DTLS. Нужен сервер с -listen-direct, peer уже должен указывать на direct-порт. */
    val noDtls: Boolean = false,
    /** TURN-relay по TCP вместо UDP — обход UDP-душения на некоторых сетях (напр. Ростелеком). */
    val turnTcp: Boolean = false,
    val detailedLogs: Boolean = false
) {
    /** Go поднимает локальный SOCKS5 (userspace WG) вместо Android GoBackend — верно и для socks, и для rawtun. */
    val isSocksMode: Boolean
        get() = SettingsStore.normalizeConnectionMode(connectionMode) != SettingsStore.CONNECTION_MODE_VPN

    /** rawtun: сырые IP-пакеты напрямую в go_client через TUN-fd, без WireGuard вообще (ни Android, ни userspace). */
    val isRawTunMode: Boolean
        get() = SettingsStore.normalizeConnectionMode(connectionMode) == SettingsStore.CONNECTION_MODE_RAWTUN

    val socksListenAddress: String
        get() = SettingsStore.socksListenAddress(socksPort)
}

private val GO_LOG_LONG_SECRET = Regex("""[A-Za-z0-9_$+/=-]{32,}""")

/** Общая очистка строк Go перед записью в UI-лог и logcat (маскирует длинные токены). */
internal fun sanitizeGoLogLine(line: String): String =
    line.replace(GO_LOG_LONG_SECRET, "<…>").take(400)

/**
 * Строка Go с [TURN] — ошибка (а не прогресс шага): явная ошибка, неудача,
 * неполный ответ Allocate или исчерпанная квота relay (TURN error 486).
 * «Креды обновлены после TURN quota» — успех, а не ошибка.
 */
internal fun isTurnLogError(text: String): Boolean {
    val t = text.lowercase()
    return "ошибка" in t ||
        "не удалось" in t ||
        "неполный ответ" in t ||
        "квота" in t ||
        "allocation quota" in t ||
        "error 486" in t
}

internal data class TurnLogDecision(
    val logKey: String,
    val logMessage: String,
    val isError: Boolean,
    val logcatLine: String?,
    val failTurnStep: Boolean,
)

/** Единая обработка целой строки Go с [TURN] для UI-лога, logcat и схемы подключения. */
internal fun classifyGoTurnLine(lineTrim: String, activeWorkers: Int): TurnLogDecision {
    val sanitizedLine = sanitizeGoLogLine(lineTrim)
    val text = sanitizedLine.substringAfter("[TURN]").trim()
    val turnError = isTurnLogError(text)
    return TurnLogDecision(
        logKey = "turn_${text.take(32).hashCode()}",
        logMessage = "[TURN] $text",
        isError = turnError,
        logcatLine = if (turnError) sanitizedLine else null,
        failTurnStep = turnError && activeWorkers <= 0,
    )
}

/** Совместимость с форматом Go («[DTLS] Соединение установлено ✓») и прежним «DTLS ОК». */
internal fun isDtlsConnectedLogLine(lineTrim: String): Boolean =
    lineTrim.contains("DTLS ОК") || lineTrim.contains("[DTLS] Соединение установлено")

internal enum class PipelineTimerAction { KEEP, ARM, CANCEL }

internal data class PipelineTransition(
    val state: ConnectionPipelineState,
    val timerAction: PipelineTimerAction = PipelineTimerAction.KEEP,
)

/** Схема шагов движется только вперёд: события других групп/воркеров не откатывают её. */
internal fun pipelineAdvancesTo(current: ConnectionStep?, next: ConnectionStep): Boolean =
    (current?.order ?: -1) < next.order

/** Ошибка шага влияет на схему только пока текущий шаг не ушёл дальше [maxCurrentStep]. */
internal fun pipelineCanFailStep(
    current: ConnectionStep?,
    step: ConnectionStep,
    maxCurrentStep: ConnectionStep = step,
): Boolean = (current?.order ?: -1) <= maxCurrentStep.order

/**
 * Шаги, завершённые заранее, пропускаются: их событие больше не придёт, и таймер
 * такого шага оборвал бы живое подключение.
 */
internal fun applyPipelineAdvance(
    state: ConnectionPipelineState,
    completed: ConnectionStep,
    next: ConnectionStep,
): PipelineTransition {
    if (!state.visible) return PipelineTransition(state)
    val newCompleted = state.completed + completed
    val effectiveNext = if (next !in newCompleted) {
        next
    } else {
        state.stepsToShow().firstOrNull { it.order >= next.order && it !in newCompleted } ?: next
    }
    if (!pipelineAdvancesTo(state.current, effectiveNext)) {
        return PipelineTransition(state.copy(completed = newCompleted))
    }
    return PipelineTransition(
        state = state.copy(
            completed = newCompleted,
            current = effectiveNext,
            failed = null,
            timedOut = false,
        ),
        timerAction = PipelineTimerAction.ARM,
    )
}

internal fun applyPipelineFailure(
    state: ConnectionPipelineState,
    step: ConnectionStep,
    maxCurrentStep: ConnectionStep = step,
): PipelineTransition {
    if (!state.visible || !pipelineCanFailStep(state.current, step, maxCurrentStep)) {
        return PipelineTransition(state)
    }
    return PipelineTransition(
        state = state.copy(failed = step, timedOut = false),
        timerAction = PipelineTimerAction.CANCEL,
    )
}

internal fun formatConnectionDiagnosticsSummary(
    params: TunnelParams,
    liveWorkersCount: Int,
    teamsActive: Boolean,
    uptime: String? = null,
    wgPlan: WireGuardTunnelPlan? = null,
): String {
    val mode = when {
        params.isRawTunMode -> "Raw"
        params.isSocksMode -> "SOCKS5"
        else -> "VPN (WireGuard)"
    }
    return buildString {
        appendLine("Режим: $mode")
        appendLine("Сервер (peer): ${params.peer}")
        appendLine("Протокол: ${params.protocol}")
        appendLine("Мощность (конфиг): ${params.workersPerHash}")
        appendLine("Воркеров живых (по логу Go): $liveWorkersCount")
        if (!uptime.isNullOrBlank()) {
            appendLine("Аптайм: $uptime")
        }
        if (wgPlan != null) {
            appendLine("WireGuard: MTU=${wgPlan.mtu}, IPv6=${wgPlan.usesIpv6InTunnel}, DNS=${wgPlan.dnsServers.size}")
        }
        appendLine("Маскировка: ${params.obfsMode}")
        appendLine("VK auth: " + if (teamsActive) "VK Teams" else "${params.vkAuthMode} (${params.vkAnonPath})")
        appendLine("Captcha: ${params.captchaMode}/${params.captchaSolveMethod}")
        appendLine("DNS: ${params.goDnsArg}")
        appendLine("Без DTLS: ${params.noDtls}")
        appendLine("TURN по TCP: ${params.turnTcp}")
        append("Подробные логи: ${params.detailedLogs}")
    }
}
