package app.focal

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.Immutable
import java.net.URI
import java.util.Locale

@Immutable
data class ExternalAppCandidate(
    val packageName: String,
    val appLabel: String,
)

@Immutable
data class ExternalAppResolution(
    val url: String,
    val isCustomScheme: Boolean,
    val launchIntent: Intent?,
    val candidates: List<ExternalAppCandidate>,
    val fallbackHttpUrl: String? = null,
) {
    val hasMatchingApp: Boolean
        get() = launchIntent != null && candidates.isNotEmpty()

    val primaryAppLabel: String?
        get() = candidates.firstOrNull()?.appLabel

    /** Full human-readable action label for Page Menu rows and Link Peek. */
    val actionLabel: String
        get() = when {
            candidates.size == 1 -> "Open in ${candidates[0].appLabel}"
            else -> "Open in App"
        }

    /** Compact label for the floating Smart Contextual Pill above the bottom bar. */
    val pillLabel: String
        get() = when {
            candidates.size == 1 -> {
                val label = candidates[0].appLabel
                val compact = if (label.equals("Google Play Store", ignoreCase = true)) {
                    "Play Store"
                } else {
                    label
                }
                "Open in $compact"
            }
            else -> "Open in App"
        }

    /** Title shown inside [ExternalAppPromptSheet]. */
    val promptAppName: String
        get() = when {
            candidates.size == 1 -> candidates[0].appLabel
            else -> "App"
        }
}

internal data class SanitizedExternalIntent(
    val intent: Intent?,
    val fallbackHttpUrl: String?,
    val isHttpLikeData: Boolean,
    val isStandardSystemScheme: Boolean,
)

/**
 * Resolves and safely launches native Android apps for both HTTPS App Links
 * (e.g., `https://play.google.com/store/apps/details?id=org.cris.aikyam`, YouTube, Spotify, Maps)
 * and safe external URI schemes (`market://`, `intent://`, `mailto:`, `tel:`, `sms:`, `geo:`, `upi://`).
 *
 * Security invariants:
 * - Blocks dangerous schemes (`javascript:`, `file:`, `content:`, `data:`, `blob:`, `about:`, `chrome:`, `view-source:`, `focal-pair:`).
 * - Sanitizes `intent://` URIs by stripping `component`, `selector`, `clipData`, and URI grant flags,
 *   enforcing `CATEGORY_BROWSABLE` and safe actions, and preventing loops back into Focal or other browsers.
 */
object ExternalAppLinkResolver {

    private const val BROWSER_CACHE_TTL_MS = 60_000L
    private const val RESOLVE_CACHE_TTL_MS = 60_000L
    private const val RESOLVE_CACHE_MAX_ENTRIES = 128

    private data class CachedResolveResult(
        val resolution: ExternalAppResolution?,
        val cachedAtMs: Long,
    )

    private val BLOCKED_EXTERNAL_SCHEMES: Set<String> = setOf(
        "javascript",
        "file",
        "content",
        "data",
        "blob",
        "about",
        "chrome",
        "view-source",
        "focal-pair",
        "android-app",
    )

    private val STANDARD_SYSTEM_SCHEMES: Set<String> = setOf(
        "mailto",
        "tel",
        "sms",
        "smsto",
        "geo",
    )

    private val ALLOWED_INTENT_ACTIONS: Set<String> = setOf(
        Intent.ACTION_VIEW,
        Intent.ACTION_DIAL,
        Intent.ACTION_SENDTO,
    )

    private val SCHEME_SYNTAX_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]{0,31}$")
    private val ANDROID_PACKAGE_ID_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+$")

    @Volatile
    private var cachedBrowserPackages: Set<String> = emptySet()

    @Volatile
    private var cachedBrowserPackagesAtMs: Long = 0L

    private val resolveCache = LruCache<String, CachedResolveResult>(RESOLVE_CACHE_MAX_ENTRIES)

    fun extractScheme(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return null
        val scheme = trimmed.substring(0, colonIdx).lowercase(Locale.ROOT)
        return scheme.takeIf { SCHEME_SYNTAX_REGEX.matches(it) }
    }

    fun isBlockedExternalScheme(rawUrl: String): Boolean {
        val scheme = extractScheme(rawUrl) ?: return true
        return scheme in BLOCKED_EXTERNAL_SCHEMES
    }

    /**
     * Normalizes an HTTP(S) URL's host for same-site comparison, stripping only generic mobile/web
     * aliases (`www.`, `m.`, `mobile.`) while preserving meaningful subdomains (`play.google.com`
     * remains distinct from `google.com`, `maps.google.com`, etc.).
     */
    fun normalizeHostForComparison(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) &&
            !trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return null
        }
        val host = runCatching { URI(trimmed).host }.getOrNull()
            ?: runCatching { Uri.parse(trimmed).host }.getOrNull()
            ?: return null
        val lower = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        return lower
            .removePrefix("www.")
            .removePrefix("mobile.")
            .removePrefix("m.")
            .takeIf { it.isNotEmpty() }
    }

    fun isSameSiteHost(currentUrl: String, targetUrl: String): Boolean {
        val currentHost = normalizeHostForComparison(currentUrl) ?: return false
        val targetHost = normalizeHostForComparison(targetUrl) ?: return false
        return currentHost == targetHost
    }

    /**
     * Extracts a clean `market://details?id=<pkg>` fallback URI for Google Play Store web listings
     * (`https://play.google.com/store/apps/details?id=...`) so Play Store / Aurora Store still
     * open cleanly even on ROMs where `https://play.google.com` isn't registered as an App Link.
     */
    fun extractPlayStoreMarketFallbackUri(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) &&
            !trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return null
        }
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host != "play.google.com") return null
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (!path.startsWith("/store/apps/details")) return null
        val packageId = uri.getQueryParameter("id")?.trim().orEmpty()
        if (!ANDROID_PACKAGE_ID_REGEX.matches(packageId)) return null
        return "market://details?id=$packageId"
    }

    fun formatDisplayUrl(rawUrl: String, fallbackIntent: Intent? = null): String {
        val trimmed = rawUrl.trim()
        val effective = if (trimmed.startsWith("intent://", ignoreCase = true)) {
            fallbackIntent?.dataString?.takeIf { it.isNotBlank() } ?: trimmed
        } else {
            trimmed
        }
        val cleaned = effective
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .trimEnd('/')
        return if (cleaned.length > 110) "${cleaned.take(107)}…" else cleaned
    }

    internal fun buildSafeExternalIntent(
        rawUrl: String,
        ownPackageName: String,
        excludedBrowserPackages: Set<String> = emptySet(),
    ): SanitizedExternalIntent? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val scheme = extractScheme(trimmed) ?: return null
        if (scheme in BLOCKED_EXTERNAL_SCHEMES) return null

        if (scheme == "intent") {
            return parseAndSanitizeIntentUri(
                rawUrl = trimmed,
                ownPackageName = ownPackageName,
                excludedBrowserPackages = excludedBrowserPackages,
            )
        }

        val parsedUri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val isHttpLike = scheme == "http" || scheme == "https"
        val isStandardSystem = scheme in STANDARD_SYSTEM_SCHEMES
        val action = when (scheme) {
            "tel" -> Intent.ACTION_DIAL
            "mailto", "smsto" -> Intent.ACTION_SENDTO
            else -> Intent.ACTION_VIEW
        }
        val intent = Intent(action, parsedUri).apply {
            if (!isStandardSystem) {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return SanitizedExternalIntent(
            intent = intent,
            fallbackHttpUrl = null,
            isHttpLikeData = isHttpLike,
            isStandardSystemScheme = isStandardSystem,
        )
    }

    internal fun parseAndSanitizeIntentUri(
        rawUrl: String,
        ownPackageName: String,
        excludedBrowserPackages: Set<String> = emptySet(),
    ): SanitizedExternalIntent? {
        val parsed = runCatching {
            Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME)
        }.getOrNull() ?: return null

        val fallbackHttpUrl = parsed.getStringExtra("browser_fallback_url")
            ?.trim()
            ?.takeIf {
                it.startsWith("https://", ignoreCase = true) ||
                    it.startsWith("http://", ignoreCase = true)
            }

        val rawAction = parsed.action
        if (!rawAction.isNullOrBlank() && rawAction !in ALLOWED_INTENT_ACTIONS) {
            return fallbackHttpUrl?.let { fallback ->
                SanitizedExternalIntent(
                    intent = null,
                    fallbackHttpUrl = fallback,
                    isHttpLikeData = false,
                    isStandardSystemScheme = false,
                )
            }
        }

        val targetPkg = parsed.`package`?.trim()?.takeIf { it.isNotEmpty() }
        if (targetPkg != null && targetPkg.equals(ownPackageName, ignoreCase = true)) {
            return null
        }

        val dataUri = parsed.data
        if (dataUri == null) {
            return fallbackHttpUrl?.let { fallback ->
                SanitizedExternalIntent(
                    intent = null,
                    fallbackHttpUrl = fallback,
                    isHttpLikeData = false,
                    isStandardSystemScheme = false,
                )
            }
        }

        val dataScheme = dataUri.scheme?.trim()?.lowercase(Locale.ROOT)
        if (
            dataScheme.isNullOrEmpty() ||
            !SCHEME_SYNTAX_REGEX.matches(dataScheme) ||
            dataScheme in BLOCKED_EXTERNAL_SCHEMES ||
            dataScheme == "intent"
        ) {
            return null
        }

        // Security hardening: reconstruct a strictly clean Intent from scratch so arbitrary extras,
        // flags, MIME types, component, selector, clipData, and URI permission grants are dropped.
        val isExcludedBrowser = targetPkg != null &&
            excludedBrowserPackages.any { it.equals(targetPkg, ignoreCase = true) }
        val cleanIntent = Intent(Intent.ACTION_VIEW, dataUri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (targetPkg != null && !isExcludedBrowser) {
                setPackage(targetPkg)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return SanitizedExternalIntent(
            intent = cleanIntent,
            fallbackHttpUrl = fallbackHttpUrl,
            isHttpLikeData = dataScheme == "http" || dataScheme == "https",
            isStandardSystemScheme = dataScheme in STANDARD_SYSTEM_SCHEMES,
        )
    }

    fun resolveForUrl(
        context: Context,
        rawUrl: String,
    ): ExternalAppResolution? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val ownPackage = context.packageName
        val cacheKey = buildResolveCacheKey(ownPackage, trimmed)
        val nowMs = SystemClock.uptimeMillis()
        val cached = resolveCache.get(cacheKey)
        if (cached != null && (nowMs - cached.cachedAtMs) in 0L until RESOLVE_CACHE_TTL_MS) {
            return cached.resolution
        }
        val resolved = resolveForUrlUncached(
            context = context,
            ownPackage = ownPackage,
            rawUrl = trimmed,
        )
        resolveCache.put(
            cacheKey,
            CachedResolveResult(
                resolution = resolved,
                cachedAtMs = nowMs,
            ),
        )
        return resolved
    }

    private fun buildResolveCacheKey(ownPackage: String, trimmedUrl: String): String {
        val scheme = extractScheme(trimmedUrl)
        if (scheme == "http" || scheme == "https") {
            val schemeEnd = trimmedUrl.indexOf("://")
            if (schemeEnd > 0) {
                val afterScheme = trimmedUrl.substring(schemeEnd + 3)
                val pathStart = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
                val normalized = if (pathStart < 0) {
                    "$scheme://${afterScheme.lowercase(Locale.ROOT)}"
                } else {
                    val authority = afterScheme.substring(0, pathStart).lowercase(Locale.ROOT)
                    val tail = afterScheme.substring(pathStart)
                    "$scheme://$authority$tail"
                }
                return "$ownPackage|$normalized"
            }
        }
        return "$ownPackage|$trimmedUrl"
    }

    private fun resolveForUrlUncached(
        context: Context,
        ownPackage: String,
        rawUrl: String,
    ): ExternalAppResolution? {
        val scheme = extractScheme(rawUrl) ?: return null
        val browserPackagesForIntent = if (scheme == "intent") {
            getBrowserPackages(context)
        } else {
            emptySet()
        }
        val sanitized = buildSafeExternalIntent(
            rawUrl = rawUrl,
            ownPackageName = ownPackage,
            excludedBrowserPackages = browserPackagesForIntent,
        ) ?: return null
        val isCustomScheme = scheme != "http" && scheme != "https"

        val baseIntent = sanitized.intent
        if (baseIntent == null) {
            return sanitized.fallbackHttpUrl?.let { fallback ->
                ExternalAppResolution(
                    url = rawUrl,
                    isCustomScheme = isCustomScheme,
                    launchIntent = null,
                    candidates = emptyList(),
                    fallbackHttpUrl = fallback,
                )
            }
        }

        val pm = context.packageManager
        val browserPackages = if (sanitized.isHttpLikeData) {
            browserPackagesForIntent.ifEmpty { getBrowserPackages(context) }
        } else {
            emptySet()
        }

        var effectiveIntent = baseIntent
        var candidates = resolveNonBrowserCandidates(
            pm = pm,
            intent = effectiveIntent,
            ownPackage = ownPackage,
            excludedPackages = browserPackages,
        )

        // For mailto:/tel:/sms:/geo:, retry with ACTION_VIEW if specialized action found none
        if (candidates.isEmpty() && sanitized.isStandardSystemScheme && effectiveIntent.action != Intent.ACTION_VIEW) {
            val viewFallback = Intent(Intent.ACTION_VIEW, effectiveIntent.data).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val viewCandidates = resolveNonBrowserCandidates(
                pm = pm,
                intent = viewFallback,
                ownPackage = ownPackage,
                excludedPackages = emptySet(),
            )
            if (viewCandidates.isNotEmpty()) {
                effectiveIntent = viewFallback
                candidates = viewCandidates
            }
        }

        // Fallback for Play Store web listings on ROMs where Play Store / Aurora registers market:// only
        if (candidates.isEmpty() && sanitized.isHttpLikeData) {
            val marketFallback = extractPlayStoreMarketFallbackUri(rawUrl)
            if (marketFallback != null) {
                val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse(marketFallback)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val marketCandidates = resolveNonBrowserCandidates(
                    pm = pm,
                    intent = marketIntent,
                    ownPackage = ownPackage,
                    excludedPackages = browserPackages,
                )
                if (marketCandidates.isNotEmpty()) {
                    effectiveIntent = marketIntent
                    candidates = marketCandidates
                }
            }
        }

        if (candidates.isEmpty()) {
            return sanitized.fallbackHttpUrl?.let { fallback ->
                ExternalAppResolution(
                    url = rawUrl,
                    isCustomScheme = isCustomScheme,
                    launchIntent = null,
                    candidates = emptyList(),
                    fallbackHttpUrl = fallback,
                )
            }
        }

        return ExternalAppResolution(
            url = rawUrl,
            isCustomScheme = isCustomScheme,
            launchIntent = effectiveIntent,
            candidates = candidates,
            fallbackHttpUrl = sanitized.fallbackHttpUrl,
        )
    }

    fun launch(
        context: Context,
        resolution: ExternalAppResolution,
    ): Boolean {
        val baseIntent = resolution.launchIntent ?: return false
        val candidates = resolution.candidates
        if (candidates.isEmpty()) return false

        // Single concrete non-browser app: target its package directly so Android never loops back to Focal
        if (candidates.size == 1) {
            val direct = Intent(baseIntent).apply {
                setPackage(candidates[0].packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                context.startActivity(direct)
                true
            }.getOrDefault(false)
        }

        // Multiple native non-browser apps: prefer API 30+ FLAG_ACTIVITY_REQUIRE_NON_BROWSER first
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val nonBrowserIntent = Intent(baseIntent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
            }
            try {
                context.startActivity(nonBrowserIntent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Fall through to explicit non-browser chooser (handles unverified Android 12+ third-party apps)
            } catch (_: SecurityException) {
                // Fall through
            }
        }

        val targetedIntents = candidates.map { candidate ->
            Intent(baseIntent).apply {
                setPackage(candidate.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val chooser = Intent.createChooser(targetedIntents.first(), "Open with").apply {
            if (targetedIntents.size > 1) {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, targetedIntents.drop(1).toTypedArray())
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    internal fun invalidateBrowserCacheForTests() {
        cachedBrowserPackages = emptySet()
        cachedBrowserPackagesAtMs = 0L
        resolveCache.evictAll()
    }

    private fun getBrowserPackages(context: Context): Set<String> {
        val nowMs = SystemClock.uptimeMillis()
        val cached = cachedBrowserPackages
        if (cached.isNotEmpty() && (nowMs - cachedBrowserPackagesAtMs) < BROWSER_CACHE_TTL_MS) {
            return cached
        }
        val pm = context.packageManager
        val genericWebIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val genericHttpIntent = Intent(Intent.ACTION_VIEW, Uri.parse("http://example.invalid/")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val discovered = LinkedHashSet<String>()
        discovered += context.packageName
        for (info in queryActivitiesCompat(pm, genericWebIntent, PackageManager.MATCH_ALL)) {
            info.activityInfo?.packageName?.let { discovered += it }
        }
        for (info in queryActivitiesCompat(pm, genericHttpIntent, PackageManager.MATCH_ALL)) {
            info.activityInfo?.packageName?.let { discovered += it }
        }
        cachedBrowserPackages = discovered
        cachedBrowserPackagesAtMs = nowMs
        return discovered
    }

    private fun resolveNonBrowserCandidates(
        pm: PackageManager,
        intent: Intent,
        ownPackage: String,
        excludedPackages: Set<String>,
    ): List<ExternalAppCandidate> {
        val rawMatches = queryActivitiesCompat(pm, intent, PackageManager.MATCH_DEFAULT_ONLY)
        if (rawMatches.isEmpty()) return emptyList()

        // Filter excluded browsers and non-exported activities first so regular web links
        // and single-app deep links avoid redundant resolveActivity() Binder IPCs.
        val byPackage = LinkedHashMap<String, ExternalAppCandidate>()
        for (info in rawMatches) {
            val activityInfo = info.activityInfo ?: continue
            if (!activityInfo.exported) continue
            val pkg = activityInfo.packageName ?: continue
            if (pkg == ownPackage || pkg in excludedPackages || pkg == "android") continue
            if (byPackage.containsKey(pkg)) continue

            val label = resolveDisplayAppLabel(pm, info, pkg)
            byPackage[pkg] = ExternalAppCandidate(
                packageName = pkg,
                appLabel = label,
            )
        }

        if (byPackage.isEmpty()) return emptyList()
        if (byPackage.size == 1) return byPackage.values.toList()

        val defaultPackage = resolveActivityCompat(pm, intent)
            ?.activityInfo
            ?.takeIf { it.exported }
            ?.packageName
            ?.takeUnless { it == ownPackage || it in excludedPackages || it == "android" }

        if (defaultPackage != null && byPackage.containsKey(defaultPackage)) {
            val preferred = byPackage.remove(defaultPackage)!!
            return listOf(preferred) + byPackage.values
        }
        return byPackage.values.toList()
    }

    private fun resolveDisplayAppLabel(
        pm: PackageManager,
        info: ResolveInfo,
        fallbackPackage: String,
    ): String {
        val appLabel = runCatching {
            info.activityInfo?.applicationInfo?.loadLabel(pm)?.toString()?.trim()
        }.getOrNull()
        if (!appLabel.isNullOrBlank()) return appLabel

        val activityLabel = runCatching {
            info.loadLabel(pm)?.toString()?.trim()
        }.getOrNull()
        if (!activityLabel.isNullOrBlank()) return activityLabel

        return fallbackPackage.substringAfterLast('.')
            .replaceFirstChar { it.titlecase(Locale.getDefault()) }
    }

    private fun queryActivitiesCompat(
        pm: PackageManager,
        intent: Intent,
        flags: Int,
    ): List<ResolveInfo> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, flags)
        }
    }.getOrDefault(emptyList())

    private fun resolveActivityCompat(
        pm: PackageManager,
        intent: Intent,
    ): ResolveInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }.getOrNull()
}
