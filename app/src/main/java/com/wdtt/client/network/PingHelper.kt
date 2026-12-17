package com.wdtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedReader
import java.io.InputStreamReader

object PingHelper {
    val pingResults = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    val pingingState = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()

    // Сериализует ping в режиме VK Teams, чтобы два одновременных процесса ping
    // не перезаписывали общий teams_ping_creds.json и переиспользовали кэш.
    private val teamsPingMutex = Mutex()

    /** Бюджет времени одного ping: в Teams учитывает холодный вход (5 HTTP-запросов) + DTLS. */
    internal fun pingTimeoutMs(teams: Boolean): Long =
        if (teams) TEAMS_CREDS_STAGE_TIMEOUT_MS + 20_000L else 20_000L

    /**
     * Executes a ping command via the proxy-turn-vk Go binary in -ping-only mode.
     * Returns the latency in milliseconds, or -1 if it fails or times out.
     */
    suspend fun measurePing(context: android.content.Context, profile: ConnectionProfile): Long = withContext(Dispatchers.IO) {
        val teams = runCatching { SettingsStore(context).vkTeamsCreds.first() }.getOrDefault(false)
        if (teams) {
            teamsPingMutex.withLock {
                measurePingLocked(context, profile, teams = true)
            }
        } else {
            measurePingLocked(context, profile, teams = false)
        }
    }

    private suspend fun measurePingLocked(
        context: android.content.Context,
        profile: ConnectionProfile,
        teams: Boolean,
    ): Long = withContext(Dispatchers.IO) {
        android.util.Log.d("PingHelper", "=== Starting ping for profile: ${profile.id} peer=${profile.peer} ===")
        var process: Process? = null
        try {
            val binaryPath = context.applicationInfo.nativeLibraryDir + "/libclient.so"
            val binaryFile = java.io.File(binaryPath)
            if (!binaryFile.exists()) {
                android.util.Log.e("PingHelper", "Binary not found at $binaryPath")
                return@withContext -1L
            }
            android.util.Log.d("PingHelper", "Binary exists: ${binaryFile.canExecute()}")

            val store = SettingsStore(context)

            // We use the first hash if there are multiple
            val parts = profile.vkHashes.split(Regex("[,\\s\\n]+")).filter { it.isNotBlank() }
            android.util.Log.d("PingHelper", "Parsed ${parts.size} VK link(s)")
            val firstHash = if (teams) SettingsStore.TEAMS_LINK_PLACEHOLDER
                else parts.firstOrNull() ?: ""
            if (firstHash.isBlank()) {
                android.util.Log.e("PingHelper", "No valid VK link found in profile ${profile.id}")
                return@withContext -1L
            }
            android.util.Log.d("PingHelper", "Link: ${vkLinkTag(firstHash)} Peer: ${profile.peer}")

            val manualPorts = store.manualPortsEnabled.first()
            val defaultPort = if (manualPorts) store.serverDtlsPort.first() else 56000
            val peerWithPort = PeerAddress.ensurePort(profile.peer, defaultPort)

            val goDnsArg = store.resolveGoDnsArg()
            val cmd = mutableListOf(
                binaryPath,
                "-ping-only",
                "-peer", peerWithPort,
                "-vk", firstHash,
                "-password", profile.password,
                "-go-dns", goDnsArg,
            )
            NetworkDns.current(context).takeIf { it.isNotEmpty() }?.let {
                cmd += listOf("-dns-fallback", it.joinToString(","))
            }
            if (teams) {
                cmd += listOf("-vk-auth", "teams", "-teams-cache", SettingsStore.teamsPingCacheFile(context).absolutePath)
            }
            android.util.Log.d("PingHelper", "Command: ${redactPingCommandForLog(cmd)}")

            val processBuilder = ProcessBuilder(cmd)
            processBuilder.directory(context.filesDir)
            processBuilder.redirectErrorStream(true) // Merge stderr into stdout
            val env = processBuilder.environment()
            env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
            TransportSocketProtector.name()?.let { protector ->
                env["WDTT_PROTECT_SOCKET"] = protector
            }

            val pingProcess = processBuilder.start()
            process = pingProcess
            android.util.Log.d("PingHelper", "Process started, reading output...")

            var timeMs = -1L

            // Read merged stdout+stderr synchronously (since redirectErrorStream=true)
            val reader = BufferedReader(InputStreamReader(pingProcess.inputStream))
            launch(Dispatchers.IO) {
                try {
                    reader.forEachLine { line ->
                        if (line.startsWith("PING_RESULT|")) {
                            val timeStr = line.substringAfter("PING_RESULT|").trim()
                            timeMs = timeStr.toLongOrNull() ?: -1L
                            android.util.Log.d("PingHelper", "PING_RESULT: ${timeMs}ms")
                        } else if (line.startsWith("PING_ERROR|")) {
                            android.util.Log.e("PingHelper", "PING_ERROR received")
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("PingHelper", "Error reading output: ${e.javaClass.simpleName}")
                }
            }

            // Wait for process with timeout
            val timeoutMs = pingTimeoutMs(teams)
            var exitVal = -1
            try {
                withTimeout(timeoutMs) {
                    while (pingProcess.isAlive) {
                        delay(100)
                    }
                }
                exitVal = pingProcess.exitValue()
                // Give output reader a moment to finish
                delay(200)
            } catch (e: TimeoutCancellationException) {
                pingProcess.destroyForcibly()
                android.util.Log.e("PingHelper", "Ping process timed out after ${timeoutMs / 1000}s")
            }

            android.util.Log.d("PingHelper", "Process finished: exitVal=$exitVal timeMs=$timeMs")

            if (timeMs != -1L) {
                return@withContext timeMs
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("PingHelper", "Exception during ping: ${e.javaClass.simpleName}")
        } finally {
            process?.takeIf { it.isAlive }?.destroyForcibly()
        }
        return@withContext -1L
    }

    /** Скрывает значения -vk (SHA-256 метка) и -password (***) перед записью команды в logcat. */
    internal fun redactPingCommandForLog(cmd: List<String>): String {
        val out = ArrayList<String>(cmd.size)
        var redactNext: String? = null
        for (arg in cmd) {
            when (redactNext) {
                "-password" -> {
                    out.add("***")
                    redactNext = null
                }
                "-vk" -> {
                    out.add(vkLinkTag(arg))
                    redactNext = null
                }
                else -> {
                    out.add(arg)
                    if (arg == "-password" || arg == "-vk") redactNext = arg
                }
            }
        }
        return out.joinToString(" ")
    }
}
