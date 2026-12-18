package com.wdtt.client

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider

const val UPDATE_CHECK_NEVER = -1
const val DEFAULT_UPDATE_CHECK_INTERVAL_HOURS = 12

private const val UPDATE_LOG_TAG = "qWDTT"
private const val GITHUB_RELEASES_URL = "https://api.github.com/repos/avanturist888/proxy-turn-vk-android/releases?per_page=30"
private const val GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/avanturist888/proxy-turn-vk-android/releases/latest"
private const val GITHUB_LATEST_RELEASE_WEB_URL = "https://github.com/avanturist888/proxy-turn-vk-android/releases/latest"
private const val GITHUB_RELEASE_TAG_URL_PREFIX = "https://github.com/avanturist888/proxy-turn-vk-android/releases/tag/"
private const val GITHUB_RELEASE_DOWNLOAD_URL_PREFIX = "https://github.com/avanturist888/proxy-turn-vk-android/releases/download/"
private const val GITHUB_RELEASE_BY_TAG_URL_PREFIX = "https://api.github.com/repos/avanturist888/proxy-turn-vk-android/releases/tags/"
private const val GITHUB_API_RATE_LIMIT_FALLBACK_MS = 30L * 60L * 1000L
private const val MAX_CHECKSUMS_BYTES = 64 * 1024
private const val MAX_APK_BYTES = 150L * 1024L * 1024L
private val VERSION_NUMBER_REGEX = Regex("\\d+(?:\\.\\d+)*")
private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
private val SAFE_RELEASE_TAG_REGEX = Regex("^[A-Za-z0-9._-]+$")
private val SAFE_APK_ASSET_NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.apk$", RegexOption.IGNORE_CASE)

@Volatile
private var githubApiCooldownUntilMs = 0L

fun updateIntervalHoursToMillis(hours: Int): Long? = when {
    hours <= 0 -> null
    else -> hours * 60L * 60L * 1000L
}

data class AppReleaseInfo(
    val versionTag: String,
    val releaseUrl: String,
    val source: RemoteVersionSource,
    val downloadUrl: String? = null,
    val releaseNotes: String = "",
    val isPrerelease: Boolean = false,
    val apkAssetName: String? = null,
    val checksumsUrl: String? = null,
)

enum class RemoteVersionSource {
    Release,
    Tag
}

internal fun resolveLatestRelease(
    includePrerelease: Boolean,
    fetchLatestEndpoint: (Boolean) -> AppReleaseInfo?,
    fetchReleaseList: (Boolean) -> AppReleaseInfo?,
    fetchWebRedirect: (Boolean) -> AppReleaseInfo?,
    enrichAssets: (AppReleaseInfo) -> AppReleaseInfo?,
): AppReleaseInfo? {
    // Stable channel checks /releases/latest first (never exposes bare git tags or pre-releases).
    // Beta/pre-release channel checks /releases list first so pre-releases newer than latest are discovered,
    // and still falls back to web /releases/latest (stable only) if GitHub API is down or rate-limited.
    var latestRelease = if (includePrerelease) {
        fetchReleaseList(true)
            ?: fetchLatestEndpoint(true)
            ?: fetchWebRedirect(true)
    } else {
        fetchLatestEndpoint(false)
            ?: fetchReleaseList(false)
            ?: fetchWebRedirect(false)
    }

    if (latestRelease != null &&
        latestRelease.source == RemoteVersionSource.Release &&
        (latestRelease.downloadUrl.isNullOrBlank() || latestRelease.checksumsUrl.isNullOrBlank())
    ) {
        latestRelease = enrichAssets(latestRelease) ?: latestRelease
    }

    return latestRelease
}

suspend fun fetchLatestReleaseInfo(
    localVersion: String? = null,
    includePrerelease: Boolean = false,
): AppReleaseInfo? = withContext(Dispatchers.IO) {
    resolveLatestRelease(
        includePrerelease = includePrerelease,
        fetchLatestEndpoint = ::fetchReleaseFromLatestEndpoint,
        fetchReleaseList = ::fetchLatestReleaseFromList,
        fetchWebRedirect = ::fetchReleaseFromLatestWebRedirect,
        enrichAssets = ::enrichReleaseWithAssets,
    )
}

fun isNewerVersion(local: String, remote: String, includePrerelease: Boolean = false): Boolean {
    val localParsed = parseVersionTag(local)
    val remoteParsed = parseVersionTag(remote)
    if (remoteParsed.core.isEmpty()) return false
    if (localParsed.core.isEmpty()) return true

    val maxLen = maxOf(localParsed.core.size, remoteParsed.core.size)
    for (i in 0 until maxLen) {
        val localPart = localParsed.core.getOrElse(i) { 0 }
        val remotePart = remoteParsed.core.getOrElse(i) { 0 }
        if (remotePart > localPart) return true
        if (remotePart < localPart) return false
    }

    val localPre = localParsed.prerelease
    val remotePre = remoteParsed.prerelease
    if (localPre == null && remotePre == null) return false
    if (localPre == null && remotePre != null) return includePrerelease
    if (localPre != null && remotePre == null) return true
    return comparePrerelease(remotePre!!, localPre!!) > 0
}

/**
 * Returns [cachedRelease] if it is still valid for an immediate manual update trigger
 * (matching the selected release channel, newer than [currentVersion], matching any saved
 * [latestVersion], and having both direct APK and checksum URLs). Otherwise returns null so
 * the caller fetches fresh release metadata.
 */
fun reusableReleaseForManualUpdate(
    currentVersion: String,
    latestVersion: String,
    includePrerelease: Boolean,
    cachedRelease: AppReleaseInfo?,
): AppReleaseInfo? {
    if (cachedRelease == null) return null
    if (cachedRelease.source != RemoteVersionSource.Release) return null
    if (cachedRelease.isPrerelease && !includePrerelease) return null
    if (latestVersion.isNotBlank() && cachedRelease.versionTag != latestVersion) return null
    if (!isNewerVersion(currentVersion, cachedRelease.versionTag, includePrerelease)) return null
    if (cachedRelease.downloadUrl.isNullOrBlank() || cachedRelease.checksumsUrl.isNullOrBlank()) return null
    return cachedRelease
}

private data class ParsedVersionTag(
    val core: List<Int>,
    val prerelease: String?,
)

private fun parseVersionTag(version: String): ParsedVersionTag {
    val normalized = normalizeVersionTag(version).removePrefix("v").removePrefix("V")
    val coreMatch = VERSION_NUMBER_REGEX.find(normalized)?.value ?: return ParsedVersionTag(emptyList(), null)
    val core = coreMatch.split('.').mapNotNull { it.toIntOrNull() }
    val suffix = normalized
        .removePrefix(coreMatch)
        .trim()
        .trimStart('-')
        .takeIf { it.isNotEmpty() }
    return ParsedVersionTag(core, suffix)
}

private fun comparePrerelease(remote: String, local: String): Int {
    val remoteNums = Regex("\\d+").findAll(remote).map { it.value.toInt() }.toList()
    val localNums = Regex("\\d+").findAll(local).map { it.value.toInt() }.toList()
    val max = maxOf(remoteNums.size, localNums.size)
    for (i in 0 until max) {
        val r = remoteNums.getOrElse(i) { 0 }
        val l = localNums.getOrElse(i) { 0 }
        if (r != l) return r.compareTo(l)
    }
    return remote.compareTo(local, ignoreCase = true)
}

internal fun selectBestReleaseFromList(releases: JSONArray, includePrerelease: Boolean): AppReleaseInfo? {
    var bestRelease: AppReleaseInfo? = null
    for (i in 0 until releases.length()) {
        val json = releases.optJSONObject(i) ?: continue
        if (json.optBoolean("draft")) continue
        if (!includePrerelease && json.optBoolean("prerelease")) continue
        val release = json.toAppReleaseInfo() ?: continue
        if (bestRelease == null || isNewerVersion(bestRelease.versionTag, release.versionTag, includePrerelease)) {
            bestRelease = release
        }
    }
    return bestRelease
}

private fun fetchLatestReleaseFromList(includePrerelease: Boolean): AppReleaseInfo? {
    val response = fetchGitHubApi(GITHUB_RELEASES_URL) ?: return null
    val releases = try {
        JSONArray(response)
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to parse releases list", e)
        return null
    }
    return selectBestReleaseFromList(releases, includePrerelease)
}

private fun fetchReleaseFromLatestEndpoint(includePrerelease: Boolean): AppReleaseInfo? {
    val response = fetchGitHubApi(GITHUB_LATEST_RELEASE_URL) ?: return null
    val json = try {
        JSONObject(response)
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to parse latest release", e)
        return null
    }
    if (!includePrerelease && json.optBoolean("prerelease")) return null
    return json.toAppReleaseInfo()
}

private fun fetchReleaseFromLatestWebRedirect(includePrerelease: Boolean): AppReleaseInfo? {
    var conn: HttpURLConnection? = null
    return try {
        conn = URL(GITHUB_LATEST_RELEASE_WEB_URL).openConnection() as HttpURLConnection
        applyNoCacheHeaders(conn)
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "text/html,*/*")
        conn.setRequestProperty("User-Agent", "qWDTTAndroid/${BuildConfig.VERSION_NAME}")
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000

        val responseCode = conn.responseCode
        val location = conn.getHeaderField("Location")
        if (!location.isNullOrBlank()) {
            val releaseUrl = URL(URL(GITHUB_LATEST_RELEASE_WEB_URL), location).toString()
            val versionTag = extractTagFromReleaseUrl(releaseUrl)
            if (!versionTag.isNullOrBlank() && isSafeUpdateUrl(releaseUrl)) {
                return AppReleaseInfo(versionTag, releaseUrl, RemoteVersionSource.Release, null)
            }
        }

        if (responseCode in 200..299) {
            val response = conn.inputStream.bufferedReader().use { it.readText() }
            val versionTag = Regex("/releases/tag/([^\"?#<]+)").find(response)?.groupValues?.getOrNull(1)
            if (!versionTag.isNullOrBlank()) {
                return AppReleaseInfo(versionTag, "$GITHUB_RELEASE_TAG_URL_PREFIX$versionTag", RemoteVersionSource.Release, null)
            }
        }

        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub web fallback returned $responseCode")
        null
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub web fallback failed", e)
        null
    } finally {
        conn?.disconnect()
    }
}

private fun fetchGitHubApi(url: String): String? {
    val now = System.currentTimeMillis()
    if (now < githubApiCooldownUntilMs) return null
    return fetchHttpText(
        url = url,
        sourceLabel = "GitHub API",
        accept = "application/vnd.github+json",
        isGitHubApi = true
    )
}

private fun fetchHttpText(
    url: String,
    sourceLabel: String,
    accept: String,
    isGitHubApi: Boolean = false,
    maxBytes: Int? = null,
): String? {
    var conn: HttpURLConnection? = null
    return try {
        conn = URL(url).openConnection() as HttpURLConnection
        applyNoCacheHeaders(conn)
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", accept)
        if (isGitHubApi) {
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        conn.setRequestProperty("User-Agent", "qWDTTAndroid/${BuildConfig.VERSION_NAME}")
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000

        val responseCode = conn.responseCode
        if (!isSafeUpdateUrl(conn.url.toString())) {
            Log.w(UPDATE_LOG_TAG, "[WARN] Update check: $sourceLabel redirected to unsafe URL")
            return null
        }
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val response = if (responseCode in 200..299 && maxBytes != null) {
            readStreamBoundedText(stream, maxBytes, truncateOnLimit = false) ?: run {
                Log.w(UPDATE_LOG_TAG, "[WARN] Update check: $sourceLabel exceeded ${maxBytes}B limit")
                return null
            }
        } else {
            readStreamBoundedText(
                stream,
                maxBytes = if (responseCode in 200..299) null else 4096,
                truncateOnLimit = responseCode !in 200..299,
            ).orEmpty()
        }

        if (responseCode in 200..299) {
            if (isGitHubApi) githubApiCooldownUntilMs = 0L
            response
        } else {
            if (isGitHubApi) noteGitHubApiCooldown(conn, responseCode, response)
            Log.w(
                UPDATE_LOG_TAG,
                "[WARN] Update check: $sourceLabel returned $responseCode ${response.take(300)}"
            )
            null
        }
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: $sourceLabel request failed", e)
        null
    } finally {
        conn?.disconnect()
    }
}

internal fun readStreamBoundedText(
    stream: java.io.InputStream?,
    maxBytes: Int?,
    truncateOnLimit: Boolean = false,
): String? {
    if (stream == null) return ""
    if (maxBytes == null) {
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(4096)
    var total = 0
    stream.use { input ->
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            if (total + read > maxBytes) {
                if (!truncateOnLimit) return null
                val remaining = maxBytes - total
                if (remaining > 0) out.write(buf, 0, remaining)
                break
            }
            out.write(buf, 0, read)
            total += read
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

private fun applyNoCacheHeaders(conn: HttpURLConnection) {
    conn.useCaches = false
    conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
    conn.setRequestProperty("Pragma", "no-cache")
    conn.setRequestProperty("Expires", "0")
}

private fun noteGitHubApiCooldown(conn: HttpURLConnection, responseCode: Int, response: String) {
    if (responseCode != HttpURLConnection.HTTP_FORBIDDEN && responseCode != 429) return
    val now = System.currentTimeMillis()
    val retryAfterUntil = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { now + it * 1000L }
    val rateLimitResetUntil = conn.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { it * 1000L }
    val fallbackUntil = now + if (response.contains("rate limit", ignoreCase = true)) GITHUB_API_RATE_LIMIT_FALLBACK_MS else 5L * 60L * 1000L
    val cooldownUntil = listOfNotNull(retryAfterUntil, rateLimitResetUntil).filter { it > now }.minOrNull() ?: fallbackUntil
    if (cooldownUntil > githubApiCooldownUntilMs) {
        githubApiCooldownUntilMs = cooldownUntil
        Log.w(
            UPDATE_LOG_TAG,
            "[WARN] Update check: GitHub API cooldown ${(cooldownUntil - now) / 1000}s after HTTP $responseCode"
        )
    }
}

private fun enrichReleaseWithAssets(info: AppReleaseInfo): AppReleaseInfo? =
    enrichReleaseAssets(
        info = info,
        fetchApiByTag = ::fetchReleaseByTagFromApi,
        fetchWebChecksums = ::fetchReleaseChecksumsFromWeb,
    )

private fun fetchReleaseByTagFromApi(tag: String): AppReleaseInfo? {
    val response = fetchGitHubApi("$GITHUB_RELEASE_BY_TAG_URL_PREFIX$tag") ?: return null
    val json = try {
        JSONObject(response)
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to enrich release assets for $tag", e)
        return null
    }
    return json.toAppReleaseInfo()
}

private fun fetchReleaseChecksumsFromWeb(tag: String): String? {
    if (!isSafeReleaseTag(tag)) return null
    return fetchHttpText(
        url = "$GITHUB_RELEASE_DOWNLOAD_URL_PREFIX$tag/SHA256SUMS.txt",
        sourceLabel = "SHA256SUMS.txt",
        accept = "text/plain,*/*",
        isGitHubApi = false,
        maxBytes = MAX_CHECKSUMS_BYTES,
    )
}

internal fun isSafeReleaseTag(tag: String): Boolean =
    tag.isNotBlank() &&
        tag != "." &&
        tag != ".." &&
        !tag.contains("..") &&
        SAFE_RELEASE_TAG_REGEX.matches(tag)

internal fun candidateReleaseTags(info: AppReleaseInfo): List<String> {
    val rawFromUrl = if (info.releaseUrl.startsWith(GITHUB_RELEASE_TAG_URL_PREFIX)) {
        extractRawTagFromReleaseUrl(info.releaseUrl)
    } else {
        null
    }
    val normalized = normalizeVersionTag(info.versionTag).ifBlank { null }
    val stripped = normalized?.removePrefix("v")?.removePrefix("V")?.ifBlank { null }
    return listOfNotNull(rawFromUrl, normalized, stripped)
        .distinct()
        .filter(::isSafeReleaseTag)
}

/**
 * Picks the best `.apk` asset filename listed in `SHA256SUMS.txt` (universal -> arm64 -> first),
 * validating both the SHA-256 digest and a flat safe filename (no path traversal or URL chars).
 * Mirrors `parseSha256Sums` first-occurrence semantics per filename so subsequent verification agrees.
 */
internal fun pickApkAssetNameFromSha256Sums(content: String): String? {
    val seenNames = HashSet<String>()
    val apks = mutableListOf<String>()
    for (rawLine in content.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val parts = line.split(Regex("\\s+"), limit = 2)
        if (parts.size < 2) continue
        val digest = parts[0].trim()
        var file = parts[1].trim().removePrefix("*").replace('\\', '/')
        if (file.startsWith("./")) file = file.removePrefix("./")
        val baseName = file.substringAfterLast('/').lowercase()
        if (!seenNames.add(baseName)) continue
        if (!SHA256_HEX_REGEX.matches(digest)) continue
        if (file.contains('/') || file.contains("..") || !SAFE_APK_ASSET_NAME_REGEX.matches(file)) continue
        apks += file
    }
    if (apks.isEmpty()) return null
    return apks.firstOrNull { it.contains("universal", ignoreCase = true) }
        ?: apks.firstOrNull { it.contains("arm64", ignoreCase = true) }
        ?: apks.first()
}

internal fun enrichReleaseFromChecksumsText(
    info: AppReleaseInfo,
    tag: String,
    sumsText: String,
): AppReleaseInfo? {
    if (!isSafeReleaseTag(tag) || sumsText.isBlank() || sumsText.length > MAX_CHECKSUMS_BYTES) {
        return null
    }
    val apkName = pickApkAssetNameFromSha256Sums(sumsText) ?: return null
    val downloadUrl = "$GITHUB_RELEASE_DOWNLOAD_URL_PREFIX$tag/$apkName"
    val checksumsUrl = "$GITHUB_RELEASE_DOWNLOAD_URL_PREFIX$tag/SHA256SUMS.txt"
    if (!isSafeUpdateUrl(downloadUrl) || !isSafeUpdateUrl(checksumsUrl)) return null
    return info.copy(
        downloadUrl = downloadUrl,
        apkAssetName = apkName,
        checksumsUrl = checksumsUrl,
    )
}

internal fun enrichReleaseAssets(
    info: AppReleaseInfo,
    fetchApiByTag: (String) -> AppReleaseInfo?,
    fetchWebChecksums: (String) -> String?,
): AppReleaseInfo? {
    val tags = candidateReleaseTags(info)
    if (tags.isEmpty()) return null

    var apiPartial: AppReleaseInfo? = null
    for (tag in tags) {
        val apiInfo = fetchApiByTag(tag) ?: continue
        if (!info.isPrerelease && apiInfo.isPrerelease) continue
        val merged = apiInfo.copy(
            releaseUrl = info.releaseUrl.ifBlank { apiInfo.releaseUrl },
        )
        if (!merged.downloadUrl.isNullOrBlank() && !merged.checksumsUrl.isNullOrBlank()) {
            return merged
        }
        if (apiPartial == null) apiPartial = merged
    }

    val base = apiPartial ?: info
    for (tag in tags) {
        val sumsText = fetchWebChecksums(tag) ?: continue
        val enriched = enrichReleaseFromChecksumsText(base, tag, sumsText)
        if (enriched != null) return enriched
    }
    return apiPartial
}

internal data class ApkAsset(val name: String, val url: String)

internal fun pickApkAsset(assets: JSONArray): ApkAsset? {
    val apks = mutableListOf<ApkAsset>()
    for (i in 0 until assets.length()) {
        val asset = assets.optJSONObject(i) ?: continue
        val name = asset.optString("name").trim()
        val url = asset.optString("browser_download_url").trim()
        if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank()) continue
        apks += ApkAsset(name, url)
    }
    if (apks.isEmpty()) return null
    return apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }
        ?: apks.firstOrNull { it.name.contains("arm64", ignoreCase = true) }
        ?: apks.first()
}

internal fun pickChecksumsAssetUrl(assets: JSONArray): String? {
    for (i in 0 until assets.length()) {
        val asset = assets.optJSONObject(i) ?: continue
        val name = asset.optString("name").trim()
        val url = asset.optString("browser_download_url").trim()
        if (name.equals("SHA256SUMS.txt", ignoreCase = true) && url.isNotBlank()) {
            return url
        }
    }
    return null
}

internal fun parseSha256Sums(content: String, assetName: String): String? {
    val target = assetName.trim().lowercase()
    if (target.isBlank()) return null
    for (rawLine in content.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val parts = line.split(Regex("\\s+"), limit = 2)
        if (parts.size < 2) continue
        val digest = parts[0].trim()
        var file = parts[1].trim().removePrefix("*").replace('\\', '/')
        if (file.startsWith("./")) file = file.removePrefix("./")
        val baseName = file.substringAfterLast('/').lowercase()
        if (baseName != target) continue
        return if (SHA256_HEX_REGEX.matches(digest)) digest.lowercase() else null
    }
    return null
}

internal fun verifyFileSha256(file: File, expectedHex: String): Boolean {
    if (!SHA256_HEX_REGEX.matches(expectedHex) || !file.isFile) return false
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(8192)
    FileInputStream(file).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
    }
    val actual = digest.digest().toHexLower()
    return MessageDigest.isEqual(
        actual.toByteArray(Charsets.US_ASCII),
        expectedHex.lowercase().toByteArray(Charsets.US_ASCII)
    )
}

internal fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }

internal fun isSafeUpdateUrl(rawUrl: String): Boolean {
    return try {
        val u = URL(rawUrl.trim())
        if (u.userInfo != null) return false
        when (u.protocol.lowercase()) {
            "https" -> u.host.isNotBlank()
            else -> false
        }
    } catch (_: Exception) {
        false
    }
}

internal fun JSONObject.toAppReleaseInfo(): AppReleaseInfo? {
    val versionTag = normalizeVersionTag(optString("tag_name"))
    val releaseUrl = optString("html_url").trim()
    if (versionTag.isBlank() || releaseUrl.isBlank()) return null

    val assets = optJSONArray("assets")
    val apkAsset = if (assets != null) pickApkAsset(assets) else null
    val checksumsUrl = if (assets != null) pickChecksumsAssetUrl(assets) else null

    return AppReleaseInfo(
        versionTag = versionTag,
        releaseUrl = releaseUrl,
        source = RemoteVersionSource.Release,
        downloadUrl = apkAsset?.url,
        releaseNotes = optString("body").trim(),
        isPrerelease = optBoolean("prerelease"),
        apkAssetName = apkAsset?.name,
        checksumsUrl = checksumsUrl,
    )
}

private fun normalizeVersionTag(version: String): String {
    val trimmed = version.trim()
    if (trimmed.isBlank()) return ""
    return if (trimmed.startsWith("v", ignoreCase = true)) trimmed else "v$trimmed"
}

private fun extractRawTagFromReleaseUrl(releaseUrl: String): String? {
    val marker = "/releases/tag/"
    val index = releaseUrl.indexOf(marker)
    if (index < 0) return null
    return releaseUrl.substring(index + marker.length)
        .substringBefore("?")
        .substringBefore("#")
        .substringBefore("/")
        .trim()
        .takeIf { it.isNotBlank() }
}

private fun extractTagFromReleaseUrl(releaseUrl: String): String? =
    extractRawTagFromReleaseUrl(releaseUrl)?.let(::normalizeVersionTag)

sealed class DownloadState {
    object Idle : DownloadState()
    data class Downloading(val progress: Float) : DownloadState()
    data class Finished(val file: File) : DownloadState()
    data class Error(val message: String) : DownloadState()
}

fun downloadUpdate(
    context: Context,
    downloadUrl: String,
    versionTag: String,
    apkAssetName: String? = null,
    checksumsUrl: String? = null,
): Flow<DownloadState> = flow {
    emit(DownloadState.Downloading(0f))
    if (!isSafeUpdateUrl(downloadUrl)) {
        emit(DownloadState.Error("Небезопасный URL обновления"))
        return@flow
    }
    if (checksumsUrl.isNullOrBlank() || !isSafeUpdateUrl(checksumsUrl)) {
        emit(DownloadState.Error("В релизе отсутствует SHA256SUMS.txt — установка отменена"))
        return@flow
    }

    val sumsText = fetchHttpText(
        url = checksumsUrl,
        sourceLabel = "SHA256SUMS.txt",
        accept = "text/plain,*/*",
        maxBytes = MAX_CHECKSUMS_BYTES,
    )
    if (sumsText.isNullOrBlank() || sumsText.length > MAX_CHECKSUMS_BYTES) {
        emit(DownloadState.Error("Не удалось загрузить SHA256SUMS.txt"))
        return@flow
    }
    val targetName = apkAssetName?.takeIf { it.isNotBlank() }
        ?: URL(downloadUrl).path.substringAfterLast('/')
    val expectedSha256 = parseSha256Sums(sumsText, targetName)
    if (expectedSha256 == null) {
        emit(DownloadState.Error("Контрольная сумма для $targetName не найдена в SHA256SUMS.txt"))
        return@flow
    }

    var conn: HttpURLConnection? = null
    var partFile: File? = null
    try {
        val updatesDir = File(context.cacheDir, "updates")
        if (!updatesDir.exists()) updatesDir.mkdirs()

        // Clean up old updates
        updatesDir.listFiles()?.forEach { it.delete() }

        val safeTag = versionTag.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val apkFile = File(updatesDir, "qWDTT_$safeTag.apk")
        partFile = File(updatesDir, "qWDTT_$safeTag.apk.part")

        conn = URL(downloadUrl).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "qWDTTAndroid/${BuildConfig.VERSION_NAME}")
        conn.instanceFollowRedirects = true

        val responseCode = conn.responseCode
        if (responseCode !in 200..299) {
            emit(DownloadState.Error("HTTP $responseCode"))
            return@flow
        }
        if (!isSafeUpdateUrl(conn.url.toString())) {
            emit(DownloadState.Error("Небезопасный редирект при скачивании"))
            return@flow
        }

        val totalBytes = conn.contentLengthLong
        if (totalBytes > MAX_APK_BYTES) {
            emit(DownloadState.Error("Файл обновления превышает допустимый размер"))
            return@flow
        }
        val inputStream = conn.inputStream
        val outputStream = FileOutputStream(partFile)
        val digest = MessageDigest.getInstance("SHA-256")

        val buffer = ByteArray(8192)
        var bytesRead: Int
        var downloadedBytes = 0L
        var lastEmitTime = 0L

        inputStream.use { input ->
            outputStream.use { output ->
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    if (!currentCoroutineContext().isActive) {
                        partFile.delete()
                        emit(DownloadState.Error("Cancelled"))
                        return@flow
                    }
                    downloadedBytes += bytesRead
                    if (downloadedBytes > MAX_APK_BYTES) {
                        partFile.delete()
                        emit(DownloadState.Error("Файл обновления превышает допустимый размер"))
                        return@flow
                    }
                    output.write(buffer, 0, bytesRead)
                    digest.update(buffer, 0, bytesRead)

                    val now = System.currentTimeMillis()
                    if (totalBytes > 0 && now - lastEmitTime > 100) {
                        lastEmitTime = now
                        emit(DownloadState.Downloading((downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)))
                    }
                }
            }
        }

        val actualSha256 = digest.digest().toHexLower()
        if (!MessageDigest.isEqual(
                actualSha256.toByteArray(Charsets.US_ASCII),
                expectedSha256.toByteArray(Charsets.US_ASCII)
            )
        ) {
            partFile.delete()
            Log.e(UPDATE_LOG_TAG, "[ERR] APK SHA-256 mismatch: expected=$expectedSha256 actual=$actualSha256")
            emit(DownloadState.Error("Контрольная сумма SHA-256 не совпала — файл удалён"))
            return@flow
        }

        if (apkFile.exists()) apkFile.delete()
        if (!partFile.renameTo(apkFile)) {
            partFile.delete()
            emit(DownloadState.Error("Не удалось сохранить проверенный файл обновления"))
            return@flow
        }
        partFile = null

        emit(DownloadState.Finished(apkFile))
    } catch (e: Exception) {
        partFile?.delete()
        emit(DownloadState.Error(e.message ?: "Unknown error"))
    } finally {
        conn?.disconnect()
    }
}

fun installApk(context: Context, apkFile: File) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Log.e(UPDATE_LOG_TAG, "Failed to install APK", e)
    }
}
