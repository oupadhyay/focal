package app.focal

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteRuntimePermissionMathTest {

    @Test
    fun cameraAndMic_requestExactMissingAndroidPermissions() {
        val missingBoth = SiteRuntimePermissionMath.missingAndroidPermissions(
            resources = listOf("Camera", "Microphone"),
            isGranted = { false },
        )
        assertEquals(
            listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
            missingBoth,
        )

        val missingOnlyMic = SiteRuntimePermissionMath.missingAndroidPermissions(
            resources = listOf("Camera", "Microphone"),
            isGranted = { it == Manifest.permission.CAMERA },
        )
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), missingOnlyMic)

        assertFalse(
            SiteRuntimePermissionMath.areSiteResourcesSatisfied(
                resources = listOf("Camera", "Microphone"),
                isGranted = { it == Manifest.permission.CAMERA },
            ),
        )
        assertTrue(
            SiteRuntimePermissionMath.areSiteResourcesSatisfied(
                resources = listOf("Camera", "Microphone"),
                isGranted = {
                    it == Manifest.permission.CAMERA || it == Manifest.permission.RECORD_AUDIO
                },
            ),
        )
    }

    @Test
    fun location_requestsFineAndCoarseTogether_andAcceptsApproximateGrant() {
        val missing = SiteRuntimePermissionMath.missingAndroidPermissions(
            resources = listOf("Location"),
            isGranted = { false },
        )
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            missing,
        )

        // Android 12+ Approximate Location grants COARSE only — must satisfy geolocation
        assertTrue(
            SiteRuntimePermissionMath.missingAndroidPermissions(
                resources = listOf("Location"),
                isGranted = { it == Manifest.permission.ACCESS_COARSE_LOCATION },
            ).isEmpty(),
        )
        assertTrue(
            SiteRuntimePermissionMath.areSiteResourcesSatisfied(
                resources = listOf("Location"),
                isGranted = { it == Manifest.permission.ACCESS_COARSE_LOCATION },
            ),
        )
        assertFalse(
            SiteRuntimePermissionMath.areSiteResourcesSatisfied(
                resources = listOf("Location"),
                isGranted = { false },
            ),
        )
    }

    @Test
    fun nonDangerousWebViewResources_requireZeroOsPermissions() {
        val missing = SiteRuntimePermissionMath.missingAndroidPermissions(
            resources = listOf("Protected Media", "MIDI"),
            isGranted = { false },
        )
        assertTrue(missing.isEmpty())
        assertTrue(
            SiteRuntimePermissionMath.areSiteResourcesSatisfied(
                resources = listOf("Protected Media", "MIDI"),
                isGranted = { false },
            ),
        )
    }
}
