package com.wdtt.client

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class AppUpdateChecksumTest {

    @Test
    fun parseSha256SumsHandlesStandardBinaryAndRelativePaths() {
        val digestA = "a1".repeat(32)
        val digestB = "B2".repeat(32)
        val text = """
            # Release checksums
            $digestA  qWDTT-Fork-1.5.1.4-arm64-v8a.apk
            $digestB *./qWDTT-Fork-1.5.1.4-universal.apk
        """.trimIndent()

        assertEquals(digestA, parseSha256Sums(text, "qWDTT-Fork-1.5.1.4-arm64-v8a.apk"))
        assertEquals(digestB.lowercase(), parseSha256Sums(text, "qWDTT-Fork-1.5.1.4-universal.apk"))
        assertNull(parseSha256Sums(text, "missing.apk"))
    }

    @Test
    fun parseSha256SumsRejectsMalformedDigests() {
        val badShort = "abcd1234  qWDTT-Fork-1.5.1.4-arm64-v8a.apk"
        val badChars = "zz".repeat(32) + "  qWDTT-Fork-1.5.1.4-arm64-v8a.apk"

        assertNull(parseSha256Sums(badShort, "qWDTT-Fork-1.5.1.4-arm64-v8a.apk"))
        assertNull(parseSha256Sums(badChars, "qWDTT-Fork-1.5.1.4-arm64-v8a.apk"))
    }

    @Test
    fun verifyFileSha256MatchesValidAndRejectsTampered() {
        val tmp = File.createTempFile("wdtt-upd-", ".apk")
        try {
            val payload = "verified-apk-content".toByteArray()
            tmp.writeBytes(payload)
            val expected = MessageDigest.getInstance("SHA-256").digest(payload).toHexLower()

            assertTrue(verifyFileSha256(tmp, expected))
            assertTrue(verifyFileSha256(tmp, expected.uppercase()))

            // Tamper single byte
            tmp.writeBytes("verified-apk-contenX".toByteArray())
            assertFalse(verifyFileSha256(tmp, expected))
            assertFalse(verifyFileSha256(tmp, "not-a-sha256"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun releaseJsonExtractsApkNameAndChecksumsUrl() {
        val release = JSONObject().apply {
            put("tag_name", "v1.5.1.4")
            put("html_url", "https://github.com/avanturist888/proxy-turn-vk-android/releases/tag/v1.5.1.4")
            put("body", "Security update")
            put("prerelease", true)
            put("assets", JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "qWDTT-Fork-1.5.1.4-arm64-v8a.apk")
                    put("browser_download_url", "https://github.com/example/releases/download/v1.5.1.4/qWDTT-Fork-1.5.1.4-arm64-v8a.apk")
                })
                put(JSONObject().apply {
                    put("name", "SHA256SUMS.txt")
                    put("browser_download_url", "https://github.com/example/releases/download/v1.5.1.4/SHA256SUMS.txt")
                })
            })
        }

        val info = release.toAppReleaseInfo()
        assertNotNull(info)
        assertEquals("v1.5.1.4", info!!.versionTag)
        assertEquals("qWDTT-Fork-1.5.1.4-arm64-v8a.apk", info.apkAssetName)
        assertEquals(
            "https://github.com/example/releases/download/v1.5.1.4/SHA256SUMS.txt",
            info.checksumsUrl
        )
        assertTrue(info.isPrerelease)
    }

    @Test
    fun isSafeUpdateUrlEnforcesHttps() {
        assertTrue(isSafeUpdateUrl("https://github.com/avanturist888/proxy-turn-vk-android/releases/download/v1.5.1.4/app.apk"))
        assertFalse(isSafeUpdateUrl("http://github.com/avanturist888/proxy-turn-vk-android/releases/download/v1.5.1.4/app.apk"))
        assertFalse(isSafeUpdateUrl("https://user:pass@github.com/app.apk"))
        assertFalse(isSafeUpdateUrl("file:///sdcard/evil.apk"))
    }

    @Test
    fun prereleaseDoesNotLeakToStableChannelAndIsDiscoveredByBetaChannel() {
        fun releaseObj(tag: String, pre: Boolean, draft: Boolean = false): JSONObject =
            JSONObject().apply {
                put("tag_name", tag)
                put("html_url", "https://github.com/example/releases/tag/$tag")
                put("prerelease", pre)
                put("draft", draft)
                put("assets", JSONArray().apply {
                    put(JSONObject().apply {
                        put("name", "qWDTT-Fork-${tag.removePrefix("v")}-arm64-v8a.apk")
                        put("browser_download_url", "https://github.com/example/releases/download/$tag/app.apk")
                    })
                    put(JSONObject().apply {
                        put("name", "SHA256SUMS.txt")
                        put("browser_download_url", "https://github.com/example/releases/download/$tag/SHA256SUMS.txt")
                    })
                })
            }

        val listJson = JSONArray().apply {
            put(releaseObj("v1.5.1.5", pre = true, draft = true))
            put(releaseObj("v1.5.1.4", pre = true))
            put(releaseObj("v1.5.1.3", pre = false))
        }
        val stableLatest = releaseObj("v1.5.1.3", pre = false).toAppReleaseInfo()

        // Stable channel: must stay on v1.5.1.3 (never leak v1.5.1.4 prerelease or tag).
        val stableResult = resolveLatestRelease(
            includePrerelease = false,
            fetchLatestEndpoint = { stableLatest },
            fetchReleaseList = { pre -> selectBestReleaseFromList(listJson, pre) },
            fetchWebRedirect = { null },
            enrichAssets = { it },
        )
        assertNotNull(stableResult)
        assertEquals("v1.5.1.3", stableResult!!.versionTag)
        assertEquals(RemoteVersionSource.Release, stableResult.source)
        assertFalse(isNewerVersion("1.5.1.3", stableResult.versionTag, includePrerelease = false))

        // Beta channel: must check releases list first and discover v1.5.1.4 prerelease over v1.5.1.3 latest.
        val betaResult = resolveLatestRelease(
            includePrerelease = true,
            fetchLatestEndpoint = { stableLatest },
            fetchReleaseList = { pre -> selectBestReleaseFromList(listJson, pre) },
            fetchWebRedirect = { null },
            enrichAssets = { it },
        )
        assertNotNull(betaResult)
        assertEquals("v1.5.1.4", betaResult!!.versionTag)
        assertTrue(betaResult.isPrerelease)
        assertTrue(isNewerVersion("1.5.1.3", betaResult.versionTag, includePrerelease = true))
    }

    @Test
    fun reusableReleaseForManualUpdateValidatesChannelVersionAndAssets() {
        val stable = AppReleaseInfo(
            versionTag = "v1.5.1.5",
            releaseUrl = "https://github.com/example/releases/tag/v1.5.1.5",
            source = RemoteVersionSource.Release,
            downloadUrl = "https://github.com/example/releases/download/v1.5.1.5/app.apk",
            apkAssetName = "app.apk",
            checksumsUrl = "https://github.com/example/releases/download/v1.5.1.5/SHA256SUMS.txt",
            isPrerelease = false,
        )
        val beta = stable.copy(versionTag = "v1.5.1.6", isPrerelease = true)

        // Matching newer stable release can open update dialog immediately even after postpone.
        assertEquals(
            stable,
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.5", includePrerelease = false, cachedRelease = stable)
        )
        // Same or older version is rejected so button performs fresh check.
        assertNull(
            reusableReleaseForManualUpdate("v1.5.1.5", "v1.5.1.5", includePrerelease = false, cachedRelease = stable)
        )
        // Prerelease is rejected when beta channel is disabled, accepted when enabled.
        assertNull(
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.6", includePrerelease = false, cachedRelease = beta)
        )
        assertEquals(
            beta,
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.6", includePrerelease = true, cachedRelease = beta)
        )
        // Mismatched version tag, empty downloadUrl, Tag source, or missing checksums forces fresh fetch.
        assertNull(
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.6", includePrerelease = false, cachedRelease = stable)
        )
        assertNull(
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.5", includePrerelease = false, cachedRelease = stable.copy(checksumsUrl = null))
        )
        assertNull(
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.5", includePrerelease = false, cachedRelease = stable.copy(downloadUrl = ""))
        )
        assertNull(
            reusableReleaseForManualUpdate("v1.5.1.4", "v1.5.1.5", includePrerelease = false, cachedRelease = stable.copy(source = RemoteVersionSource.Tag))
        )
        // Blank saved latestVersion still allows reusing a valid newer cached release.
        assertEquals(
            stable,
            reusableReleaseForManualUpdate("v1.5.1.4", "", includePrerelease = false, cachedRelease = stable)
        )
    }

    @Test
    fun pickApkAssetNameFromSha256SumsPrefersUniversalThenArm64AndRejectsUnsafeEntries() {
        val d1 = "11".repeat(32)
        val d2 = "22".repeat(32)
        val d3 = "33".repeat(32)

        // Prefers universal over arm64 over other ABI, ignores non-apk and unsafe paths.
        val multi = """
            # Checksums
            $d1  notes.txt
            $d1  ../evil-universal.apk
            $d1  sub/dir-arm64.apk
            $d1  qWDTT-Fork-1.5.1.8-armeabi-v7a.apk
            $d2 *./qWDTT-Fork-1.5.1.8-arm64-v8a.apk
            $d3  qWDTT-Fork-1.5.1.8-universal.apk
        """.trimIndent()
        assertEquals("qWDTT-Fork-1.5.1.8-universal.apk", pickApkAssetNameFromSha256Sums(multi))

        // Arm64 preferred over armeabi-v7a when no universal exists.
        val arm64Only = """
            $d1  qWDTT-Fork-1.5.1.8-armeabi-v7a.apk
            $d2  qWDTT-Fork-1.5.1.8-arm64-v8a.apk
        """.trimIndent()
        assertEquals("qWDTT-Fork-1.5.1.8-arm64-v8a.apk", pickApkAssetNameFromSha256Sums(arm64Only))

        // Rejects HTML / malformed digests / basename collision where first entry has malformed digest.
        assertNull(pickApkAssetNameFromSha256Sums("<html><body>Not Found</body></html>"))
        val collidedBadFirst = """
            not-a-digest  dir/qWDTT-Fork-1.5.1.8-arm64-v8a.apk
            $d2  qWDTT-Fork-1.5.1.8-arm64-v8a.apk
        """.trimIndent()
        assertNull(pickApkAssetNameFromSha256Sums(collidedBadFirst))
        assertNull(pickApkAssetNameFromSha256Sums("$d1  evil.apk?foo=bar"))
        assertNull(pickApkAssetNameFromSha256Sums("$d1  ..evil.apk"))
    }

    @Test
    fun enrichReleaseAssetsFallsBackToWebSha256SumsWhenApiIsUnavailableOrPartial() {
        val digest = "69".repeat(32)
        val webOnly = AppReleaseInfo(
            versionTag = "v1.5.1.8",
            releaseUrl = "https://github.com/avanturist888/proxy-turn-vk-android/releases/tag/v1.5.1.8",
            source = RemoteVersionSource.Release,
            downloadUrl = null,
            checksumsUrl = null,
        )

        // 1. GitHub API completely down/rate-limited -> web SHA256SUMS.txt populates direct install links.
        val fromWeb = enrichReleaseAssets(
            info = webOnly,
            fetchApiByTag = { null },
            fetchWebChecksums = { tag ->
                assertEquals("v1.5.1.8", tag)
                "$digest  qWDTT-Fork-1.5.1.8-arm64-v8a.apk\n"
            },
        )
        assertNotNull(fromWeb)
        assertEquals("qWDTT-Fork-1.5.1.8-arm64-v8a.apk", fromWeb!!.apkAssetName)
        assertEquals(
            "https://github.com/avanturist888/proxy-turn-vk-android/releases/download/v1.5.1.8/qWDTT-Fork-1.5.1.8-arm64-v8a.apk",
            fromWeb.downloadUrl,
        )
        assertEquals(
            "https://github.com/avanturist888/proxy-turn-vk-android/releases/download/v1.5.1.8/SHA256SUMS.txt",
            fromWeb.checksumsUrl,
        )
        assertEquals(digest, parseSha256Sums("$digest  qWDTT-Fork-1.5.1.8-arm64-v8a.apk\n", fromWeb.apkAssetName!!))

        // 2. API returns full release -> web fallback is not called.
        var webCalled = false
        val apiFull = webOnly.copy(
            downloadUrl = "https://github.com/avanturist888/proxy-turn-vk-android/releases/download/v1.5.1.8/qWDTT-Fork-1.5.1.8-arm64-v8a.apk",
            apkAssetName = "qWDTT-Fork-1.5.1.8-arm64-v8a.apk",
            checksumsUrl = "https://github.com/avanturist888/proxy-turn-vk-android/releases/download/v1.5.1.8/SHA256SUMS.txt",
            releaseNotes = "Changelog from API",
        )
        val fromApi = enrichReleaseAssets(
            info = webOnly,
            fetchApiByTag = { apiFull },
            fetchWebChecksums = { webCalled = true; null },
        )
        assertFalse(webCalled)
        assertEquals("Changelog from API", fromApi?.releaseNotes)
        assertEquals(apiFull.downloadUrl, fromApi?.downloadUrl)

        // 3. API returns partial release (e.g. missing checksumsUrl) -> web fallback fills assets while keeping API notes.
        val apiPartial = webOnly.copy(releaseNotes = "Partial API notes", downloadUrl = null, checksumsUrl = null)
        val merged = enrichReleaseAssets(
            info = webOnly,
            fetchApiByTag = { apiPartial },
            fetchWebChecksums = { "$digest  qWDTT-Fork-1.5.1.8-arm64-v8a.apk" },
        )
        assertEquals("Partial API notes", merged?.releaseNotes)
        assertEquals(apiFull.downloadUrl, merged?.downloadUrl)
        assertEquals(apiFull.checksumsUrl, merged?.checksumsUrl)

        // 4. Both API and web SHA256SUMS.txt fail -> fail-closed (null -> caller keeps browser fallback).
        val failed = enrichReleaseAssets(
            info = webOnly,
            fetchApiByTag = { null },
            fetchWebChecksums = { null },
        )
        assertNull(failed)
    }

    @Test
    fun candidateReleaseTagsPreservesRawTagOrderAndRejectsUnsafeTags() {
        val rawNoV = AppReleaseInfo(
            versionTag = "v1.5.1.8",
            releaseUrl = "https://github.com/avanturist888/proxy-turn-vk-android/releases/tag/1.5.1.8",
            source = RemoteVersionSource.Release,
        )
        assertEquals(listOf("1.5.1.8", "v1.5.1.8"), candidateReleaseTags(rawNoV))

        val hostileTag = AppReleaseInfo(
            versionTag = "../evil",
            releaseUrl = "https://evil.example/releases/tag/v1.5.1.8",
            source = RemoteVersionSource.Release,
        )
        assertTrue(candidateReleaseTags(hostileTag).isEmpty())
        assertFalse(isSafeReleaseTag("v1.0/../../x"))
        assertFalse(isSafeReleaseTag(".."))
    }

    @Test
    fun resolveLatestReleaseUsesWebFallbackAndEnrichmentForBothChannelsWhenApiIsDown() {
        val digest = "ab".repeat(32)
        val redirectRelease = AppReleaseInfo(
            versionTag = "v1.5.1.8",
            releaseUrl = "https://github.com/avanturist888/proxy-turn-vk-android/releases/tag/v1.5.1.8",
            source = RemoteVersionSource.Release,
            downloadUrl = null,
            checksumsUrl = null,
        )
        for (beta in listOf(false, true)) {
            val resolved = resolveLatestRelease(
                includePrerelease = beta,
                fetchLatestEndpoint = { null },
                fetchReleaseList = { null },
                fetchWebRedirect = { redirectRelease },
                enrichAssets = { info ->
                    enrichReleaseAssets(
                        info = info,
                        fetchApiByTag = { null },
                        fetchWebChecksums = { "$digest  qWDTT-Fork-1.5.1.8-arm64-v8a.apk" },
                    )
                },
            )
            assertNotNull(resolved)
            assertEquals("v1.5.1.8", resolved!!.versionTag)
            assertFalse(resolved.isPrerelease)
            assertEquals("qWDTT-Fork-1.5.1.8-arm64-v8a.apk", resolved.apkAssetName)
            assertNotNull(resolved.downloadUrl)
            assertNotNull(resolved.checksumsUrl)
        }
    }

    @Test
    fun readStreamBoundedTextEnforcesStrictLimitAndErrorTruncation() {
        val payload = "0123456789".toByteArray(Charsets.UTF_8)
        assertEquals("0123456789", readStreamBoundedText(payload.inputStream(), maxBytes = 10, truncateOnLimit = false))
        assertNull(readStreamBoundedText(payload.inputStream(), maxBytes = 9, truncateOnLimit = false))
        assertEquals("01234", readStreamBoundedText(payload.inputStream(), maxBytes = 5, truncateOnLimit = true))
    }
}
