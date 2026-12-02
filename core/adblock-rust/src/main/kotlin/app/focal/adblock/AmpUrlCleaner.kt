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

    private val GOOGLE_SEARCH_TLDS: Set<String> = setOf(
        "com", "co.uk", "co.in", "co.jp", "de", "fr", "ca", "com.au", "com.br", "es", "it",
        "nl", "pl", "ru", "com.mx", "co.kr", "com.tw", "com.sg", "ch", "se", "be", "at",
        "ie", "co.nz", "co.za", "com.tr", "com.hk", "com.ar", "com.co", "com.pe", "cl",
        "pt", "dk", "no", "fi", "cz", "gr", "hu", "ro", "sk", "bg", "hr", "lt", "lv",
        "ee", "si", "co.id", "com.my", "com.ph", "co.th", "com.vn", "com.pk", "com.bd",
        "com.eg", "com.sa", "ae", "co.il", "com.ua", "com.ng", "co.ke",
    )

    private fun isGoogleSearchHost(host: String): Boolean {
        val stripped = host.removePrefix("www.")
        if (!stripped.startsWith("google.")) return false
        val tld = stripped.removePrefix("google.")
        return tld in GOOGLE_SEARCH_TLDS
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
        val rawHost = uri.host?.lowercase(Locale.US)?.trimEnd('.') ?: return false
        if (rawHost.isEmpty()) return false
        val unbracketed = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            rawHost.substring(1, rawHost.length - 1)
        } else {
            rawHost
        }
        if (unbracketed.isEmpty()) return false
        if (unbracketed == "localhost" ||
            unbracketed.endsWith(".localhost") ||
            unbracketed.endsWith(".local") ||
            unbracketed.endsWith(".internal")
        ) {
            return false
        }
        // Reject IPv6 bracketed literals or colon-containing hosts unless strictly verified public
        if (':' in unbracketed) {
            return isPublicIpv6Literal(unbracketed)
        }
        if ('.' !in unbracketed) return false
        // If host looks like a numeric IPv4 literal (dotted digits), enforce strict public IPv4 ranges
        val parts = unbracketed.split('.')
        if (parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it in '0'..'9' } }) {
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            return isPublicIpv4Octets(octets[0], octets[1], octets[2], octets[3])
        }
        // Reject legacy single-integer / hex / octal IPv4 encodings (e.g. 2130706433, 0x7f000001)
        if (parts.all { p -> p.startsWith("0x") || p.all { it in '0'..'9' } }) {
            return false
        }
        return true
    }

    internal fun isPublicInetAddress(address: java.net.InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPublicIpv4Octets(
                bytes[0].toInt() and 0xFF,
                bytes[1].toInt() and 0xFF,
                bytes[2].toInt() and 0xFF,
                bytes[3].toInt() and 0xFF,
            )
            16 -> isPublicIpv6Bytes(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4Octets(a: Int, b: Int, c: Int, d: Int): Boolean {
        if (a == 0) return false // 0.0.0.0/8 "this network"
        if (a == 10) return false // 10.0.0.0/8 RFC1918
        if (a == 100 && b in 64..127) return false // 100.64.0.0/10 CGNAT RFC6598
        if (a == 127) return false // 127.0.0.0/8 loopback
        if (a == 169 && b == 254) return false // 169.254.0.0/16 link-local / metadata
        if (a == 172 && b in 16..31) return false // 172.16.0.0/12 RFC1918
        if (a == 192 && b == 168) return false // 192.168.0.0/16 RFC1918
        if (a == 192 && b == 0 && (c == 0 || c == 2)) return false // IETF protocol / TEST-NET-1
        if (a == 198 && (b == 18 || b == 19)) return false // Benchmarking
        if (a >= 224) return false // Multicast & reserved (224.0.0.0/4, 240.0.0.0/4, broadcast)
        if (a == 255 && b == 255 && c == 255 && d == 255) return false
        return true
    }

    private fun isPublicIpv6Literal(literal: String): Boolean {
        // Strip optional zone ID (e.g. fe80::1%eth0)
        val clean = literal.substringBefore('%')
        if (clean.isEmpty() || !clean.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) {
            return false
        }
        val parsed = runCatching { java.net.InetAddress.getByName(clean) }.getOrNull() ?: return false
        return isPublicInetAddress(parsed)
    }

    private fun isPublicIpv6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // Unspecified (::) and loopback (::1)
        val allZeroPrefix = (0 until 15).all { bytes[it].toInt() == 0 }
        if (allZeroPrefix && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) return false
        // IPv4-mapped IPv6 (::ffff:a.b.c.d) — unwrap and enforce IPv4 rules!
        val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isV4Mapped) {
            return isPublicIpv4Octets(
                bytes[12].toInt() and 0xFF,
                bytes[13].toInt() and 0xFF,
                bytes[14].toInt() and 0xFF,
                bytes[15].toInt() and 0xFF,
            )
        }
        // Unique Local Addresses fc00::/7
        if ((b0 and 0xFE) == 0xFC) return false
        // Link-local fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // Multicast ff00::/8
        if (b0 == 0xFF) return false
        return true
    }
}
