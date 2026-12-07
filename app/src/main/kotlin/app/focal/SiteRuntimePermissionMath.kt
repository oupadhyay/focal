package app.focal

import android.Manifest

/**
 * Pure mapping and grant-evaluation logic bridging WebView site permission prompts
 * (`Camera`, `Microphone`, `Location`, `Protected Media`, `MIDI`) to Android OS runtime
 * dangerous permissions (`ActivityResultContracts.RequestMultiplePermissions`).
 */
internal object SiteRuntimePermissionMath {
    const val RESOURCE_CAMERA = "Camera"
    const val RESOURCE_MICROPHONE = "Microphone"
    const val RESOURCE_LOCATION = "Location"

    /**
     * Returns the deduplicated list of Android dangerous permissions needed before granting
     * WebView access to [resources], excluding permissions that are already granted.
     */
    fun missingAndroidPermissions(
        resources: List<String>,
        isGranted: (String) -> Boolean,
    ): List<String> {
        val missing = LinkedHashSet<String>()
        for (resource in resources) {
            when {
                resource.equals(RESOURCE_CAMERA, ignoreCase = true) -> {
                    if (!isGranted(Manifest.permission.CAMERA)) {
                        missing += Manifest.permission.CAMERA
                    }
                }
                resource.equals(RESOURCE_MICROPHONE, ignoreCase = true) -> {
                    if (!isGranted(Manifest.permission.RECORD_AUDIO)) {
                        missing += Manifest.permission.RECORD_AUDIO
                    }
                }
                resource.equals(RESOURCE_LOCATION, ignoreCase = true) -> {
                    val hasFine = isGranted(Manifest.permission.ACCESS_FINE_LOCATION)
                    val hasCoarse = isGranted(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (!hasFine && !hasCoarse) {
                        // Android 12+ requires requesting COARSE alongside FINE so the OS chooser
                        // lets the user pick Approximate or Precise location.
                        missing += Manifest.permission.ACCESS_FINE_LOCATION
                        missing += Manifest.permission.ACCESS_COARSE_LOCATION
                    }
                }
            }
        }
        return missing.toList()
    }

    /**
     * Evaluates whether Android OS permissions satisfy every dangerous resource in [resources].
     * Non-dangerous WebView capabilities (`Protected Media`, `MIDI`) require no OS permission.
     */
    fun areSiteResourcesSatisfied(
        resources: List<String>,
        isGranted: (String) -> Boolean,
    ): Boolean {
        for (resource in resources) {
            when {
                resource.equals(RESOURCE_CAMERA, ignoreCase = true) -> {
                    if (!isGranted(Manifest.permission.CAMERA)) return false
                }
                resource.equals(RESOURCE_MICROPHONE, ignoreCase = true) -> {
                    if (!isGranted(Manifest.permission.RECORD_AUDIO)) return false
                }
                resource.equals(RESOURCE_LOCATION, ignoreCase = true) -> {
                    if (
                        !isGranted(Manifest.permission.ACCESS_FINE_LOCATION) &&
                        !isGranted(Manifest.permission.ACCESS_COARSE_LOCATION)
                    ) {
                        return false
                    }
                }
            }
        }
        return true
    }
}
