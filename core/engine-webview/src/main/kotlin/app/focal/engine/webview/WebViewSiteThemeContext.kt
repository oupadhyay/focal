package app.focal.engine.webview

import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import app.focal.engine.api.SiteThemeMode

/**
 * Pure-Kotlin resolution output mapping a per-site [SiteThemeMode] and system `uiMode` to the
 * night-mode mask and Material theme resource applied to a WebView's [FocalSiteThemeContextWrapper].
 */
internal data class ResolvedSiteThemeContext(
    val targetMode: SiteThemeMode,
    val effectiveNightMode: Int,
    val themeResId: Int,
    val isDark: Boolean,
)

/**
 * Dedicated [ContextThemeWrapper] subclass owned exclusively by [WebViewSiteThemeContext].
 *
 * Using a marker subclass allows [WebViewSiteThemeContext.unwrapHostContext] to peel ONLY
 * Focal's site-theme wrapper and [MutableContextWrapper] — NEVER generic [ContextThemeWrapper],
 * because `android.app.Activity` subclasses [ContextThemeWrapper] and must remain intact in the
 * wrapper chain for `<select>` dialogs, Autofill, and CredentialManager passkeys.
 */
internal class FocalSiteThemeContextWrapper(
    base: Context,
    themeResId: Int,
) : ContextThemeWrapper(base, themeResId)

/**
 * Single source of truth for per-site `AUTO` / `LIGHT` / `DARK` WebView context theming.
 *
 * Pure-Kotlin helpers ([normalizeSystemNightMode], [resolve], [sanitizeIncomingUiMode],
 * [shouldReapply]) rely strictly on compile-time inlined integer constants and execute in pure JVM
 * unit tests without Robolectric.
 */
internal object WebViewSiteThemeContext {

    const val THEME_LIGHT_RES_ID: Int = android.R.style.Theme_Material_Light_NoActionBar
    const val THEME_DARK_RES_ID: Int = android.R.style.Theme_Material_NoActionBar
    private const val MAX_UNWRAP_HOPS: Int = 8

    fun normalizeSystemNightMode(uiMode: Int): Int {
        val nightBits = uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (nightBits == Configuration.UI_MODE_NIGHT_YES) {
            Configuration.UI_MODE_NIGHT_YES
        } else {
            Configuration.UI_MODE_NIGHT_NO
        }
    }

    fun resolve(
        siteThemeMode: SiteThemeMode,
        systemUiMode: Int,
    ): ResolvedSiteThemeContext {
        val effectiveNightMode = when (siteThemeMode) {
            SiteThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
            SiteThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
            SiteThemeMode.AUTO -> normalizeSystemNightMode(systemUiMode)
        }
        val isDark = effectiveNightMode == Configuration.UI_MODE_NIGHT_YES
        return ResolvedSiteThemeContext(
            targetMode = siteThemeMode,
            effectiveNightMode = effectiveNightMode,
            themeResId = if (isDark) THEME_DARK_RES_ID else THEME_LIGHT_RES_ID,
            isDark = isDark,
        )
    }

    /**
     * Locks the night-mode bits of an incoming host [Configuration.uiMode] to match the WebView's
     * active themed context while preserving `UI_MODE_TYPE_MASK` and all non-night bits.
     */
    fun sanitizeIncomingUiMode(
        incomingUiMode: Int,
        contextUiMode: Int,
    ): Int {
        val contextNight = contextUiMode and Configuration.UI_MODE_NIGHT_MASK
        if (contextNight == Configuration.UI_MODE_NIGHT_UNDEFINED) {
            return incomingUiMode
        }
        return (incomingUiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or contextNight
    }

    /**
     * Zero-allocation memoization check guarding 120Hz Compose recompositions.
     * Uses strict reference identity (`!==`) for [previousBaseHost] vs [nextBaseHost].
     */
    fun shouldReapply(
        previousBaseHost: Any?,
        nextBaseHost: Any,
        previousMode: SiteThemeMode?,
        nextMode: SiteThemeMode,
        previousSystemNightMode: Int,
        nextSystemNightMode: Int,
        hasActiveWrapper: Boolean,
    ): Boolean {
        if (!hasActiveWrapper) return true
        if (previousBaseHost !== nextBaseHost) return true
        if (previousMode != nextMode) return true
        if (previousSystemNightMode != nextSystemNightMode) return true
        return false
    }

    /**
     * Peels ONLY [MutableContextWrapper] and [FocalSiteThemeContextWrapper] (max 8 hops), keeping
     * any underlying `Activity` intact while bounding wrapper depth strictly to 2.
     */
    fun unwrapHostContext(context: Context): Context {
        var current = context
        var hops = 0
        while (hops < MAX_UNWRAP_HOPS) {
            val next = when (current) {
                is MutableContextWrapper -> current.baseContext
                is FocalSiteThemeContextWrapper -> current.baseContext
                else -> null
            } ?: break
            if (next === current) break
            current = next
            hops++
        }
        return current
    }

    /**
     * Wraps [baseHost] in a bounded-depth [FocalSiteThemeContextWrapper] applying a sparse
     * night-mode-only [Configuration] override so orientation, screenWidthDp, densityDpi,
     * fontScale, and `UI_MODE_TYPE_MASK` continue propagating live from the host.
     */
    fun buildWrappedContext(
        baseHost: Context,
        resolved: ResolvedSiteThemeContext,
    ): FocalSiteThemeContextWrapper {
        val unwrappedHost = unwrapHostContext(baseHost)
        return FocalSiteThemeContextWrapper(unwrappedHost, resolved.themeResId).apply {
            val overrideConfig = Configuration().apply {
                uiMode = resolved.effectiveNightMode
            }
            applyOverrideConfiguration(overrideConfig)
        }
    }

    fun wrap(
        baseHost: Context,
        siteThemeMode: SiteThemeMode,
        systemUiMode: Int,
    ): FocalSiteThemeContextWrapper = buildWrappedContext(
        baseHost = baseHost,
        resolved = resolve(siteThemeMode = siteThemeMode, systemUiMode = systemUiMode),
    )

    /**
     * Returns the full merged [Configuration] from [wrappedContext] (never the sparse delta) for
     * `WebView.dispatchConfigurationChanged(...)`.
     */
    fun buildEffectiveConfiguration(wrappedContext: Context): Configuration =
        Configuration(wrappedContext.resources.configuration)
}
