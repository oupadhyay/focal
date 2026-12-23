package app.focal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocalReleaseUpdaterTest {

    @Test
    fun isNewerVersion_comparesSemanticAndCommitCountTagsAccurately() {
        assertTrue(FocalReleaseVersionMath.isNewerVersion("v0.1.71", "0.1.70"))
        assertTrue(FocalReleaseVersionMath.isNewerVersion("0.2.0", "0.1.99"))
        assertTrue(FocalReleaseVersionMath.isNewerVersion("v1.0.0", "0.9.99"))

        assertFalse(FocalReleaseVersionMath.isNewerVersion("v0.1.70", "0.1.70"))
        assertFalse(FocalReleaseVersionMath.isNewerVersion("0.1.69", "0.1.70"))
        assertFalse(FocalReleaseVersionMath.isNewerVersion("", "0.1.70"))
    }

    @Test
    fun selectBestApkAsset_matchesPrimaryAbiThenFallsBackCleanly() {
        val assets = listOf(
            ReleaseAssetInfo("focal-bridge-extension.zip", "https://github.com/oupadhyay/focal/releases/download/v0.2.0/ext.zip"),
            ReleaseAssetInfo("focal-x86_64.apk", "https://github.com/oupadhyay/focal/releases/download/v0.2.0/focal-x86_64.apk"),
            ReleaseAssetInfo("focal-arm64-v8a.apk", "https://github.com/oupadhyay/focal/releases/download/v0.2.0/focal-arm64-v8a.apk"),
            ReleaseAssetInfo("SHA256SUMS.txt", "https://github.com/oupadhyay/focal/releases/download/v0.2.0/SHA256SUMS.txt"),
        )

        val armPick = FocalReleaseVersionMath.selectBestApkAsset(assets, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("focal-arm64-v8a.apk", armPick?.name)

        val x86Pick = FocalReleaseVersionMath.selectBestApkAsset(assets, listOf("x86_64"))
        assertEquals("focal-x86_64.apk", x86Pick?.name)

        val checksumPick = FocalReleaseVersionMath.selectChecksumAsset(assets)
        assertEquals("SHA256SUMS.txt", checksumPick?.name)

        // Rejects non-HTTPS APK URLs
        val insecure = listOf(ReleaseAssetInfo("focal-arm64-v8a.apk", "http://example.com/app.apk"))
        assertNull(FocalReleaseVersionMath.selectBestApkAsset(insecure, listOf("arm64-v8a")))
    }

    @Test
    fun parseExpectedSha256_extractsMatchingDigestAndRejectsMalformedEntries() {
        val validArmHash = "39ee877ef5404c990d3419145f95b3c31284a19cdc9930a58fb912b16f413245"
        val validX86Hash = "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789"
        val sumsText = """
            # Focal release checksums
            $validArmHash  focal-arm64-v8a.apk
            $validX86Hash *./dist/focal-x86_64.apk
            not-a-valid-hash  focal-bad.apk
        """.trimIndent()

        assertEquals(
            validArmHash,
            FocalReleaseVersionMath.parseExpectedSha256(sumsText, "focal-arm64-v8a.apk"),
        )
        assertEquals(
            validX86Hash.lowercase(),
            FocalReleaseVersionMath.parseExpectedSha256(sumsText, "focal-x86_64.apk"),
        )
        assertNull(FocalReleaseVersionMath.parseExpectedSha256(sumsText, "focal-bad.apk"))
        assertNull(FocalReleaseVersionMath.parseExpectedSha256(sumsText, "missing.apk"))
    }

    @Test
    fun shouldAutoCheck_respectsTogglePrivateApertureAnd24HourCadence() {
        val dayMs = FocalReleaseVersionMath.DEFAULT_AUTO_CHECK_INTERVAL_MS
        val now = 1_800_000_000_000L

        // First-ever check runs when enabled and non-private
        assertTrue(
            FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = true,
                isPrivateAperture = false,
                lastCheckedEpochMs = 0L,
                nowEpochMs = now,
            ),
        )

        // Never runs inside Private Aperture ◎
        assertFalse(
            FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = true,
                isPrivateAperture = true,
                lastCheckedEpochMs = 0L,
                nowEpochMs = now,
            ),
        )

        // Never runs when toggle is OFF
        assertFalse(
            FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = false,
                isPrivateAperture = false,
                lastCheckedEpochMs = 0L,
                nowEpochMs = now,
            ),
        )

        // Throttled within 24 hours
        assertFalse(
            FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = true,
                isPrivateAperture = false,
                lastCheckedEpochMs = now - (dayMs - 1_000L),
                nowEpochMs = now,
            ),
        )

        // Fires again once 24 hours have elapsed
        assertTrue(
            FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = true,
                isPrivateAperture = false,
                lastCheckedEpochMs = now - dayMs,
                nowEpochMs = now,
            ),
        )
    }

    @Test
    fun isAllowedReleaseUrl_enforcesStrictGitHubHttpsAllowlist() {
        for (allowed in listOf(
            "https://api.github.com/repos/oupadhyay/focal/releases/latest",
            "https://github.com/oupadhyay/focal/releases/download/v1.0.0/focal-arm64-v8a.apk",
            "https://objects.githubusercontent.com/github-production-release-asset-123/asset.apk",
            "https://release-assets.githubusercontent.com/github-production-release-asset-123/asset.apk",
            "https://github-releases.githubusercontent.com/12345/asset.apk",
        )) {
            assertTrue("Expected allowed URL: $allowed", FocalReleaseVersionMath.isAllowedReleaseUrl(allowed))
        }

        for (blocked in listOf(
            "http://github.com/oupadhyay/focal/releases/download/v1.0.0/focal.apk",
            "https://evil.example.com/focal-arm64-v8a.apk",
            "https://github.com.evil.com/focal-arm64-v8a.apk",
            "https://raw.githubusercontent.com/attacker/repo/main/focal.apk",
            "https://user:pass@github.com/oupadhyay/focal/releases/download/v1.0.0/focal.apk",
            "file:///data/local/tmp/focal.apk",
            "",
        )) {
            assertFalse("Expected blocked URL: $blocked", FocalReleaseVersionMath.isAllowedReleaseUrl(blocked))
        }

        val evilHostedAssets = listOf(
            ReleaseAssetInfo("focal-arm64-v8a.apk", "https://evil.example.com/focal-arm64-v8a.apk"),
            ReleaseAssetInfo("SHA256SUMS.txt", "https://evil.example.com/SHA256SUMS.txt"),
        )
        assertNull(FocalReleaseVersionMath.selectBestApkAsset(evilHostedAssets, listOf("arm64-v8a")))
        assertNull(FocalReleaseVersionMath.selectChecksumAsset(evilHostedAssets))
    }

    @Test
    fun selectBestApkAsset_matchesExactAbiBoundariesAndRefusesIncompatibleAbiFallback() {
        val baseUrl = "https://github.com/oupadhyay/focal/releases/download/v1.0.0"
        val abiAssets = listOf(
            ReleaseAssetInfo("focal-x86_64.apk", "$baseUrl/focal-x86_64.apk"),
            ReleaseAssetInfo("focal-arm64-v8a.apk", "$baseUrl/focal-arm64-v8a.apk"),
        )

        // x86 device MUST NOT falsely match focal-x86_64.apk and must NOT fall back to arm64-v8a
        assertFalse(FocalReleaseVersionMath.matchesAbiToken("focal-x86_64.apk", "x86"))
        assertTrue(FocalReleaseVersionMath.matchesAbiToken("focal-x86_64.apk", "x86_64"))
        assertTrue(FocalReleaseVersionMath.matchesAbiToken("focal-x86.apk", "x86"))
        assertNull(FocalReleaseVersionMath.selectBestApkAsset(abiAssets, listOf("x86")))
        assertNull(FocalReleaseVersionMath.selectBestApkAsset(abiAssets, listOf("armeabi-v7a")))

        // When both x86 and x86_64 are supported, x86_64 is preferred even if listed second
        val x86BothAssets = abiAssets + ReleaseAssetInfo("focal-x86.apk", "$baseUrl/focal-x86.apk")
        assertEquals(
            "focal-x86_64.apk",
            FocalReleaseVersionMath.selectBestApkAsset(x86BothAssets, listOf("x86", "x86_64"))?.name,
        )
        assertEquals(
            "focal-x86.apk",
            FocalReleaseVersionMath.selectBestApkAsset(x86BothAssets, listOf("x86"))?.name,
        )

        // When an ABI-neutral universal APK exists, incompatible-ABI devices fall back cleanly to it
        val withUniversal = abiAssets + ReleaseAssetInfo("focal-universal.apk", "$baseUrl/focal-universal.apk")
        assertEquals(
            "focal-universal.apk",
            FocalReleaseVersionMath.selectBestApkAsset(withUniversal, listOf("armeabi-v7a"))?.name,
        )
    }

    @Test
    fun areSignerDigestSetsMatching_failsClosedOnEmptyOrPartialOverlap() {
        val certA = "a".repeat(64)
        val certB = "b".repeat(64)

        assertTrue(FocalReleaseVersionMath.areSignerDigestSetsMatching(setOf(certA), setOf(certA)))
        assertTrue(FocalReleaseVersionMath.areSignerDigestSetsMatching(setOf(certA, certB), setOf(certB, certA)))

        // Empty signer sets must ALWAYS fail closed
        assertFalse(FocalReleaseVersionMath.areSignerDigestSetsMatching(emptySet(), setOf(certA)))
        assertFalse(FocalReleaseVersionMath.areSignerDigestSetsMatching(setOf(certA), emptySet()))
        assertFalse(FocalReleaseVersionMath.areSignerDigestSetsMatching(emptySet(), emptySet()))

        // Partial overlap (subset/superset) must fail — exact current signer set equality required
        assertFalse(FocalReleaseVersionMath.areSignerDigestSetsMatching(setOf(certA), setOf(certA, certB)))
        assertFalse(FocalReleaseVersionMath.areSignerDigestSetsMatching(setOf(certA, certB), setOf(certA)))
        assertFalse(FocalReleaseVersionMath.areSignerDigestSetsMatching(setOf(certA), setOf(certB)))
    }

    @Test
    fun isUpdateSignerAccepted_trustsOnlyTheInstalledKeyOrOurReleaseKeyWithTheInstalledKeyInItsHistory() {
        val devKey = "d".repeat(64)
        val attackerKey = "e".repeat(64)
        val releaseKey = FocalReleaseVersionMath.RELEASE_SIGNER_SHA256
        fun accepted(installed: Set<String>, signers: Set<String>, history: Set<String>) =
            FocalReleaseVersionMath.isUpdateSignerAccepted(installed, signers, history)

        assertTrue("Same key", accepted(setOf(devKey), setOf(devKey), setOf(devKey)))
        assertTrue("Move to the release key", accepted(setOf(devKey), setOf(releaseKey), setOf(devKey, releaseKey)))
        assertTrue("After the move", accepted(setOf(releaseKey), setOf(releaseKey), setOf(devKey, releaseKey)))

        // The dev key is public, so an attacker can build a valid history from it to their own key.
        assertFalse(accepted(setOf(devKey), setOf(attackerKey), setOf(devKey, attackerKey)))
        assertFalse("Back to the public key", accepted(setOf(releaseKey), setOf(devKey), setOf(devKey)))
        assertFalse("No history", accepted(setOf(devKey), setOf(releaseKey), setOf(releaseKey)))
        assertFalse("Unknown installed key", accepted(setOf(attackerKey), setOf(releaseKey), setOf(devKey, releaseKey)))
        assertFalse("Nothing installed", accepted(emptySet(), setOf(releaseKey), setOf(devKey, releaseKey)))
        assertFalse("Unsigned", accepted(setOf(devKey), emptySet(), setOf(devKey)))
    }
}
