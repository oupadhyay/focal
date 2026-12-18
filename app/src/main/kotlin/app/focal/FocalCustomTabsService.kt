package app.focal

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSessionToken
import app.focal.engine.api.BrowserEngine
import java.net.URI

/**
 * Pure prefetch eligibility policy for [FocalCustomTabsService.mayLaunchUrl].
 */
internal object FocalCustomTabsPolicy {

    fun isPrefetchAllowed(
        url: String?,
        hasPrivateTabs: Boolean,
        isLowMemory: Boolean,
    ): Boolean {
        if (hasPrivateTabs || isLowMemory) return false
        val trimmed = url?.trim() ?: return false
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val host = runCatching { URI(trimmed).host }.getOrNull()
        return !host.isNullOrBlank()
    }
}

/**
 * Minimal Android Custom Tabs (`CustomTabsService`) host exposing engine warmup and guarded
 * `https://` URL prefetching to third-party apps.
 *
 * Prefetching is strictly disabled whenever any Private Aperture tab exists (including hibernated
 * private tabs) or Android reports low memory, and `otherLikelyBundles` is ignored in v1.
 */
open class FocalCustomTabsService : CustomTabsService() {

    internal open fun resolveBrowserEngine(): BrowserEngine? =
        (application as? FocalApplication)?.browserEngine

    internal open fun resolveHasPrivateTabs(): Boolean =
        (application as? FocalApplication)?.hasPrivateTabs == true

    internal open fun resolveIsLowMemory(): Boolean = isDeviceLowMemory(this)

    internal fun onWarmup(@Suppress("UNUSED_PARAMETER") flags: Long): Boolean {
        val engine = resolveBrowserEngine() ?: return false
        engine.warmup()
        return true
    }

    internal fun mayLaunchUrlForPolicy(url: Uri?): Boolean {
        val rawUrl = url?.toString()
        if (!FocalCustomTabsPolicy.isPrefetchAllowed(
                url = rawUrl,
                hasPrivateTabs = resolveHasPrivateTabs(),
                isLowMemory = resolveIsLowMemory(),
            )
        ) {
            return false
        }
        val engine = resolveBrowserEngine() ?: return false
        engine.prefetchUrl(rawUrl!!.trim())
        return true
    }

    override fun warmup(flags: Long): Boolean = onWarmup(flags)

    override fun newSession(sessionToken: CustomTabsSessionToken): Boolean = true

    override fun mayLaunchUrl(
        sessionToken: CustomTabsSessionToken,
        url: Uri?,
        extras: Bundle?,
        otherLikelyBundles: List<Bundle>?,
    ): Boolean = mayLaunchUrlForPolicy(url)

    override fun extraCommand(commandName: String, args: Bundle?): Bundle? = null

    override fun updateVisuals(sessionToken: CustomTabsSessionToken, bundle: Bundle?): Boolean = false

    override fun requestPostMessageChannel(
        sessionToken: CustomTabsSessionToken,
        postMessageOrigin: Uri,
    ): Boolean = false

    override fun postMessage(
        sessionToken: CustomTabsSessionToken,
        message: String,
        extras: Bundle?,
    ): Int = RESULT_FAILURE_DISALLOWED

    override fun validateRelationship(
        sessionToken: CustomTabsSessionToken,
        relation: Int,
        origin: Uri,
        extras: Bundle?,
    ): Boolean = false

    override fun receiveFile(
        sessionToken: CustomTabsSessionToken,
        uri: Uri,
        purpose: Int,
        extras: Bundle?,
    ): Boolean = false

    companion object {
        internal fun isDeviceLowMemory(context: Context): Boolean = runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return true
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            memInfo.lowMemory
        }.getOrDefault(true)
    }
}
