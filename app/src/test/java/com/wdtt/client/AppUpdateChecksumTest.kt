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
}
