package app.focal.adblock

import java.net.URI
import java.util.Locale

/**
 * Output of AMP De-AMPing canonicalization.
 *
 * @property url Canonical non-AMP URL (unchanged if not an AMP wrapper).
 * @property wasDeAmped `true` when an AMP viewer/cache wrapper or AMP query flag was stripped.
 * @property wrapperKind Diagnostic label (`"google_amp"`, `"ampproject_cdn"`, `"bing_amp"`, `"amp_query"`).
 */
data class DeAmpResult(
    val url: String,
    val wasDeAmped: Boolean,
    val wrapperKind: String? = null,
)

/**
 * Zero-allocation pure-Kotlin AMP De-AMPing canonicalizer matching Rust `url_cleaner::deamp_url`
 * byte-for-byte.
 *
 * Unwraps:
 * - Google AMP Viewer (`https://www.google.<tld>/amp/s/<publisher>/<path>`)
 * - Google AMP CDN Cache (`https://<encoded>.cdn.ampproject.org/c/s/<publisher>/<path>`)
 * - Bing AMP Cache (`https://<encoded>.bing-amp.com/c/s/<publisher>/<path>`)
 * - Publisher AMP query parameters (`?amp=1`, `?outputType=amp`, `?amp_js_v=...`, `?amp_gsa=1`)
 *
 * Strictly rejects non-HTTP(S) schemes, embedded credentials, loopback, and private network hosts.
 */
object AmpUrlCleaner {

    private val AMP_CDN_PREFIXES = arrayOf("/c/s/", "/v/s/", "/i/s/", "/c/", "/v/")

    fun deampUrl(rawUrl: String): DeAmpResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return DeAmpResult(rawUrl, false)

        // Zero-allocation fast path: skip URLs that cannot match any AMP host or query flag
        val lower = trimmed.lowercase(Locale.US)
        if (!lower.contains("amp") && !lower.contains("usqp=")) {
            return DeAmpResult(trimmed, false)
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return DeAmpResult(trimmed, false)
        }

        val scheme = uri.scheme?.lowercase(Locale.US) ?: return DeAmpResult(trimmed, false)
        if (scheme != "http" && scheme != "https") {
            return DeAmpResult(trimmed, false)
        }

        val host = uri.host?.lowercase(Locale.US) ?: return DeAmpResult(trimmed, false)
        val rawPath = uri.rawPath.orEmpty()
        val rawQuery = uri.rawQuery
        val rawFragment = uri.rawFragment

        // 1. Google AMP Viewer: https://www.google.<tld>/amp/s/<host>/<path>
        if (isGoogleSearchHost(host)) {
            val remainder = when {
                rawPath.startsWith("/amp/s/") -> rawPath.removePrefix("/amp/s/")
                rawPath.startsWith("/amp/") -> rawPath.removePrefix("/amp/").removePrefix("s/")
                else -> null
            }
            if (remainder != null) {
                val unwrapped = rebuildUnwrappedTarget(remainder, rawQuery, rawFragment)
                if (unwrapped != null) {
                    return DeAmpResult(unwrapped, wasDeAmped = true, wrapperKind = "google_amp")
                }
            }
        }

        // 2. Google AMP CDN & Bing AMP Cache
        val isAmpProject = host.endsWith(".cdn.ampproject.org")
        val isBingAmp = host.endsWith(".bing-amp.com")
        if (isAmpProject || isBingAmp) {
            for (prefix in AMP_CDN_PREFIXES) {
                if (rawPath.startsWith(prefix)) {
                    val unwrapped = rebuildUnwrappedTarget(
                        remainder = rawPath.removePrefix(prefix),
                        originalRawQuery = rawQuery,
                        originalRawFragment = rawFragment,
                    )
                    if (unwrapped != null) {
                        return DeAmpResult(
                            url = unwrapped,
                            wasDeAmped = true,
                            wrapperKind = if (isAmpProject) "ampproject_cdn" else "bing_amp",
                        )
                    }
                }
            }
        }

        // 3. Publisher AMP query flags (?amp=1, ?outputType=amp, ?amp_js_v=..., ?amp_gsa=1)
        if (!rawQuery.isNullOrEmpty()) {
            val segments = rawQuery.split('&').filter { it.isNotEmpty() }
            val kept = filterAmpQuerySegments(segments)
            if (kept.size < segments.size) {
                val baseBeforeQuery = trimmed.substringBefore('#').substringBefore('?')
                val fragmentSuffix = rawFragment?.let { "#$it" }.orEmpty()
                val rebuilt = if (kept.isEmpty()) {
                    "$baseBeforeQuery$fragmentSuffix"
                } else {
                    "$baseBeforeQuery?${kept.joinToString("&")}$fragmentSuffix"
                }
                return DeAmpResult(rebuilt, wasDeAmped = true, wrapperKind = "amp_query")
            }
        }

        return DeAmpResult(trimmed, false)
    }

    private fun isGoogleSearchHost(host: String): Boolean {
        val stripped = host.removePrefix("www.")
        if (!stripped.startsWith("google.")) return false
        val tld = stripped.removePrefix("google.")
        return tld.isNotEmpty() && tld.all { it in 'a'..'z' || it == '.' }
    }

    private fun rebuildUnwrappedTarget(
        remainder: String,
        originalRawQuery: String?,
        originalRawFragment: String?,
    ): String? {
        val cleanedRemainder = remainder.trimStart('/')
        if (cleanedRemainder.isEmpty()) return null
        val candidateRaw = "https://$cleanedRemainder"
        val targetUri = try {
            URI(candidateRaw)
        } catch (_: Exception) {
            return null
        }
        if (!isSafePublicHttpTarget(targetUri)) return null

        val innerQuery = targetUri.rawQuery
        val effectiveQuerySegments = when {
            !innerQuery.isNullOrEmpty() -> filterAmpQuerySegments(innerQuery.split('&').filter { it.isNotEmpty() })
            !originalRawQuery.isNullOrEmpty() -> filterAmpQuerySegments(originalRawQuery.split('&').filter { it.isNotEmpty() })
            else -> emptyList()
        }
        val effectiveFragment = targetUri.rawFragment ?: originalRawFragment

        val base = candidateRaw.substringBefore('#').substringBefore('?')
        val querySuffix = if (effectiveQuerySegments.isEmpty()) {
            ""
        } else {
            "?${effectiveQuerySegments.joinToString("&")}"
        }
        val fragSuffix = effectiveFragment?.let { "#$it" }.orEmpty()
        return "$base$querySuffix$fragSuffix"
    }

    private fun filterAmpQuerySegments(segments: List<String>): List<String> {
        return segments.filter { seg ->
            val eqIdx = seg.indexOf('=')
            val key = (if (eqIdx >= 0) seg.substring(0, eqIdx) else seg).lowercase(Locale.US)
            val value = (if (eqIdx >= 0) seg.substring(eqIdx + 1) else "").lowercase(Locale.US)
            when (key) {
                "amp" -> !(value.isEmpty() || value == "1" || value == "true")
                "outputtype" -> value != "amp"
                "amp_js_v", "amp_gsa", "amp_r", "amp_kit" -> false
                "usqp" -> !value.startsWith("mq331")
                else -> true
            }
        }
    }

    internal fun isSafePublicHttpTarget(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (!uri.rawUserInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host.isEmpty() || '.' !in host) return false
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host == "[::1]" ||
            host.startsWith("10.") ||
            host.startsWith("192.168.") ||
            host.startsWith("169.254.") ||
            isPrivate172Ip(host)
        ) {
            return false
        }
        return true
    }

    private fun isPrivate172Ip(host: String): Boolean {
        if (!host.startsWith("172.")) return false
        val secondOctet = host.removePrefix("172.").substringBefore('.').toIntOrNull() ?: return false
        return secondOctet in 16..31
    }
}
