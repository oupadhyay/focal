package app.focal

import android.graphics.Bitmap
import app.focal.design.AdaptiveGlassController
import app.focal.design.GlassLuminanceState
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.SiteThemeMode

/**
 * Bounded LRU cache for sampled bottom-bar adaptive glass luminance states.
 *
 * Isolates:
 * - Per-tab samples by `(tabId, normalizedOrigin, siteThemeMode)` so cross-origin navigations and
 *   live `AUTO` / `LIGHT` / `DARK` toggles never bleed stale luminance polarity.
 * - Private Aperture samples in a separate RAM-only map wiped via [clearPrivate] whenever all
 *   private tabs close (zero leakage into [domainCache]).
 * - Preview-bitmap fallback strictly to [SiteThemeMode.AUTO] so switching `AUTO -> LIGHT` or
 *   `AUTO -> DARK` never reuses a stale preview snapshot from a different polarity.
 */
class GlassLuminanceCache(
    private val maxTabEntries: Int = DEFAULT_MAX_TAB_ENTRIES,
    private val maxDomainEntries: Int = DEFAULT_MAX_DOMAIN_ENTRIES,
) {
    private data class TabCacheKey(
        val tabId: String,
        val normalizedOrigin: String,
        val siteThemeMode: SiteThemeMode,
    )

    private data class DomainCacheKey(
        val normalizedOrigin: String,
        val siteThemeMode: SiteThemeMode,
    )

    private val regularTabCache = LinkedHashMap<TabCacheKey, GlassLuminanceState>(16, 0.75f, true)
    private val privateTabCache = LinkedHashMap<TabCacheKey, GlassLuminanceState>(16, 0.75f, true)
    private val domainCache = LinkedHashMap<DomainCacheKey, GlassLuminanceState>(24, 0.75f, true)

    val regularTabEntryCount: Int
        get() = regularTabCache.size

    val privateTabEntryCount: Int
        get() = privateTabCache.size

    val domainEntryCount: Int
        get() = domainCache.size

    fun record(
        tabId: String,
        rawOrigin: String,
        isPrivate: Boolean,
        siteThemeMode: SiteThemeMode,
        state: GlassLuminanceState,
    ) {
        if (tabId.isBlank() || state.sampledSurfaceArgb == null) return
        val normalizedOrigin = OriginKeyNormalizer.normalize(rawOrigin)
        val tabMap = if (isPrivate) privateTabCache else regularTabCache
        tabMap[TabCacheKey(tabId, normalizedOrigin, siteThemeMode)] = state
        evictIfNeeded(tabMap, maxTabEntries)
        if (!isPrivate && normalizedOrigin.isNotEmpty()) {
            domainCache[DomainCacheKey(normalizedOrigin, siteThemeMode)] = state
            evictIfNeeded(domainCache, maxDomainEntries)
        }
    }

    fun resolve(
        tabId: String?,
        rawOrigin: String,
        isPrivate: Boolean,
        siteThemeMode: SiteThemeMode,
        previewBitmap: Bitmap? = null,
        samplePreview: (Bitmap) -> GlassLuminanceState? = { AdaptiveGlassController.sampleFromPreviewBitmap(it) },
    ): GlassLuminanceState? {
        val normalizedOrigin = OriginKeyNormalizer.normalize(rawOrigin)
        val tabMap = if (isPrivate) privateTabCache else regularTabCache
        if (!tabId.isNullOrBlank()) {
            tabMap[TabCacheKey(tabId, normalizedOrigin, siteThemeMode)]?.let { return it }
        }
        if (siteThemeMode == SiteThemeMode.AUTO && previewBitmap != null) {
            samplePreview(previewBitmap)?.let { return it }
        }
        if (!isPrivate && normalizedOrigin.isNotEmpty()) {
            domainCache[DomainCacheKey(normalizedOrigin, siteThemeMode)]?.let { return it }
        }
        return null
    }

    fun clearPrivate() {
        privateTabCache.clear()
    }

    private fun <K, V> evictIfNeeded(map: LinkedHashMap<K, V>, maxEntries: Int) {
        while (map.size > maxEntries) {
            val eldest = map.entries.firstOrNull()?.key ?: break
            map.remove(eldest)
        }
    }

    companion object {
        const val DEFAULT_MAX_TAB_ENTRIES: Int = 24
        const val DEFAULT_MAX_DOMAIN_ENTRIES: Int = 32

        /**
         * Returns the immediate pending glass polarity while waiting for a fresh PixelCopy readback
         * so explicit [SiteThemeMode.LIGHT] never flashes dark chrome and explicit
         * [SiteThemeMode.DARK] never flashes light chrome.
         */
        fun defaultPendingDarkGlass(
            siteThemeMode: SiteThemeMode,
            appDarkUi: Boolean,
            activeSessionIsPrivate: Boolean,
        ): Boolean = when (siteThemeMode) {
            SiteThemeMode.LIGHT -> false
            SiteThemeMode.DARK -> true
            SiteThemeMode.AUTO -> appDarkUi || activeSessionIsPrivate
        }
    }
}
