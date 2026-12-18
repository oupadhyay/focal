package app.focal.engine.webview

import android.webkit.WebViewClient
import app.focal.engine.api.PageLoadErrorKind
import java.util.Locale

/**
 * Pure-JVM URL upgrade, host exclusion, and silent-fallback policy for Focal's HTTPS-First Mode.
 *
 * Intentionally avoids `android.net.Uri` and `java.net.InetAddress` so host classification runs
 * synchronously without triggering DNS resolution and stays unit-testable on the host JVM.
 */
object HttpsFirstPolicy {

    const val FALLBACK_TIMEOUT_MS: Long = 3_000L
    const val HTTP_ONLY_HOST_TTL_MS: Long = 3_600_000L
    const val HTTP_ONLY_CACHE_MAX_ENTRIES: Int = 256

    private const val HTTP_PREFIX = "http://"
    private const val HTTPS_PREFIX = "https://"

    private val NO_FALLBACK_TOKENS: Set<String> = setOf(
        "ERR_ABORTED",
        "ERR_NETWORK_CHANGED",
        "ERR_INTERNET_DISCONNECTED",
        "ERR_ADDRESS_UNREACHABLE",
        "ERR_NAME_NOT_RESOLVED",
        "ERR_DNS_TIMED_OUT",
        "ERR_NAME_RESOLUTION_FAILED",
        "ERR_BLOCKED_BY_CLIENT",
        "ERR_BLOCKED_BY_RESPONSE",
        "ERR_BLOCKED_BY_ORB",
        "ERR_INVALID_URL",
        "ERR_UNKNOWN_URL_SCHEME",
        "ERR_UNSAFE_PORT",
        "ERR_UNSAFE_REDIRECT",
        "ERR_CACHE_MISS",
        "ERR_FILE_NOT_FOUND",
        "ERR_CLEARTEXT_NOT_PERMITTED",
    )

    private val FALLBACK_TOKENS: Set<String> = setOf(
        "ERR_CONNECTION_REFUSED",
        "ERR_CONNECTION_TIMED_OUT",
        "ERR_TIMED_OUT",
        "ERR_CONNECTION_RESET",
        "ERR_CONNECTION_CLOSED",
        "ERR_CONNECTION_ABORTED",
        "ERR_EMPTY_RESPONSE",
        "ERR_TOO_MANY_REDIRECTS",
        "ERR_INSECURE_RESPONSE",
        "ERR_QUIC_PROTOCOL_ERROR",
        "ERR_HTTP2_PROTOCOL_ERROR",
        "ERR_SOCKET_NOT_CONNECTED",
        "ERR_TUNNEL_CONNECTION_FAILED",
    )

    data class PendingUpgrade(
        val originalHttpUrl: String,
        val upgradedHttpsUrl: String,
        val hostKey: String,
        val headers: Map<String, String> = emptyMap(),
    )

    /**
     * Builds a [PendingUpgrade] when [rawUrl] is an eligible `http://` navigation on default port
     * 80 (dropping explicit `:80` and preserving original host casing, userinfo, and raw
     * path/query/fragment). Returns `null` for non-HTTP URLs, already-HTTPS URLs, explicit non-80
     * ports, malformed URLs, and excluded local/single-label/private-IP hosts.
     */
    fun tryBuildUpgrade(rawUrl: String): PendingUpgrade? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith(HTTP_PREFIX, ignoreCase = true) || trimmed.length <= HTTP_PREFIX.length) {
            return null
        }
        val afterScheme = trimmed.substring(HTTP_PREFIX.length)
        val authorityEnd = findAuthorityEnd(afterScheme)
        val authority = afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty()) return null
        val suffix = afterScheme.substring(authorityEnd)

        val atIdx = authority.lastIndexOf('@')
        val userInfoPrefix = if (atIdx >= 0) authority.substring(0, atIdx + 1) else ""
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        val (rawHost, portStr) = splitHostAndPort(hostPort) ?: return null
        if (rawHost.isEmpty() || rawHost.any { it.isWhitespace() || it.code < 0x20 }) return null

        if (portStr != null) {
            val port = portStr.toIntOrNull() ?: return null
            if (port != 80) return null
        }

        if (isExcludedHost(rawHost)) return null
        val hostKey = normalizeHostKey(rawHost)
        if (hostKey.isEmpty()) return null

        return PendingUpgrade(
            originalHttpUrl = trimmed,
            upgradedHttpsUrl = "$HTTPS_PREFIX$userInfoPrefix$rawHost$suffix",
            hostKey = hostKey,
        )
    }

    /**
     * Normalizes a hostname or bracketed IPv6 literal (stripping trailing dots, brackets, and
     * optional IPv6 zone IDs) to a lowercase cache/comparison key.
     */
    fun normalizeHostKey(rawHost: String): String {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return ""
        val unwrapped = if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        val noZone = unwrapped.substringBefore('%')
        return noZone.lowercase(Locale.ROOT).trimEnd('.')
    }

    /** Extracts a normalized host key from an `http://` or `https://` URL, or `""` if invalid. */
    fun normalizeHostKeyFromUrl(rawUrl: String?): String =
        extractSchemeAndHostKey(rawUrl)?.second.orEmpty()

    /**
     * Returns `true` when [rawHost] must never be opportunistically upgraded to HTTPS
     * (`localhost`, `.localhost`, `.local`, single-label hosts, loopback/unspecified/RFC1918/
     * link-local/CGNAT IPv4, loopback/unspecified/link-local/ULA/IPv4-mapped-private IPv6, and
     * empty or malformed hostnames).
     */
    fun isExcludedHost(rawHost: String): Boolean {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) return true

        val startsBracket = trimmed.startsWith('[')
        val endsBracket = trimmed.endsWith(']')
        if (startsBracket != endsBracket) return true
        val unwrapped = if (startsBracket) trimmed.substring(1, trimmed.length - 1) else trimmed
        if (unwrapped.isEmpty()) return true

        if (unwrapped.contains(':') || startsBracket) {
            val addr = unwrapped.substringBefore('%')
            val bytes = parseIpv6Bytes(addr) ?: return true
            return isPrivateOrSpecialIpv6(bytes)
        }

        val host = unwrapped.lowercase(Locale.ROOT).trimEnd('.')
        if (host.isEmpty()) return true
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) {
            return true
        }

        val ipv4 = parseIpv4Bytes(host)
        if (ipv4 != null) {
            return isPrivateOrSpecialIpv4(ipv4[0], ipv4[1], ipv4[2], ipv4[3])
        }

        return !host.contains('.')
    }

    /**
     * Returns `true` when [url] is an `https://` URL matching [pending]'s host (or its `www.`
     * alias) so callbacks/errors on unrelated origins never downgrade the pending request.
     */
    fun matchesPendingUpgrade(url: String?, pending: PendingUpgrade): Boolean {
        val (scheme, host) = extractSchemeAndHostKey(url) ?: return false
        return scheme == "https" && isSameHostOrWwwAlias(host, pending.hostKey)
    }

    /**
     * Returns `true` when [url] redirects an active [pending] upgrade back to `http://` on the
     * same host (or its `www.` alias).
     */
    fun isRedirectBackToHttp(url: String?, pending: PendingUpgrade): Boolean {
        val (scheme, host) = extractSchemeAndHostKey(url) ?: return false
        return scheme == "http" && isSameHostOrWwwAlias(host, pending.hostKey)
    }

    /**
     * Returns `true` when an error on a *pending opportunistic upgrade* warrants silent fallback
     * to the original `http://` URL and temporary caching as HTTP-only.
     *
     * Never falls back on `OFFLINE`, `DNS_FAILURE`, `ERR_NETWORK_CHANGED`, `ERR_ABORTED`, blocked
     * requests, or invalid URLs, so transient connectivity loss does not poison the cache.
     */
    fun shouldFallbackOnError(
        errorCode: Int,
        description: String?,
        kind: PageLoadErrorKind,
    ): Boolean {
        if (
            kind == PageLoadErrorKind.OFFLINE ||
            kind == PageLoadErrorKind.DNS_FAILURE ||
            kind == PageLoadErrorKind.HTTP_ERROR ||
            kind == PageLoadErrorKind.RENDERER_CRASHED
        ) {
            return false
        }
        val token = WebViewErrorClassifier.extractChromiumErrorToken(description)
        if (token in NO_FALLBACK_TOKENS) return false

        @Suppress("DEPRECATION")
        when (errorCode) {
            WebViewClient.ERROR_HOST_LOOKUP,
            WebViewClient.ERROR_BAD_URL,
            WebViewClient.ERROR_UNSUPPORTED_SCHEME,
            WebViewClient.ERROR_FILE,
            WebViewClient.ERROR_FILE_NOT_FOUND,
            WebViewClient.ERROR_TOO_MANY_REQUESTS,
            -> return false
        }

        if (kind == PageLoadErrorKind.SSL_ERROR || token.startsWith("ERR_SSL_") || token.startsWith("ERR_CERT_")) {
            return true
        }
        if (token in FALLBACK_TOKENS) return true

        @Suppress("DEPRECATION")
        return when (errorCode) {
            WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_TIMEOUT,
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
            WebViewClient.ERROR_REDIRECT_LOOP,
            WebViewClient.ERROR_IO,
            -> true
            else -> false
        }
    }

    private fun isSameHostOrWwwAlias(hostA: String, hostB: String): Boolean {
        if (hostA.isEmpty() || hostB.isEmpty()) return false
        return hostA == hostB || hostA == "www.$hostB" || hostB == "www.$hostA"
    }

    private fun extractSchemeAndHostKey(rawUrl: String?): Pair<String, String>? {
        val trimmed = rawUrl?.trim() ?: return null
        val (scheme, prefixLen) = when {
            trimmed.startsWith(HTTPS_PREFIX, ignoreCase = true) -> "https" to HTTPS_PREFIX.length
            trimmed.startsWith(HTTP_PREFIX, ignoreCase = true) -> "http" to HTTP_PREFIX.length
            else -> return null
        }
        if (trimmed.length <= prefixLen) return null
        val afterScheme = trimmed.substring(prefixLen)
        val authority = afterScheme.substring(0, findAuthorityEnd(afterScheme))
        if (authority.isEmpty()) return null
        val atIdx = authority.lastIndexOf('@')
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        val (rawHost, _) = splitHostAndPort(hostPort) ?: return null
        val hostKey = normalizeHostKey(rawHost)
        if (hostKey.isEmpty()) return null
        return scheme to hostKey
    }

    private fun findAuthorityEnd(afterScheme: String): Int {
        for (i in afterScheme.indices) {
            val c = afterScheme[i]
            if (c == '/' || c == '?' || c == '#') return i
        }
        return afterScheme.length
    }

    private fun splitHostAndPort(hostPort: String): Pair<String, String?>? {
        if (hostPort.isEmpty()) return null
        if (hostPort.startsWith('[')) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx <= 1) return null
            val host = hostPort.substring(0, closeIdx + 1)
            val rest = hostPort.substring(closeIdx + 1)
            return when {
                rest.isEmpty() -> host to null
                rest.startsWith(':') -> host to rest.substring(1)
                else -> null
            }
        }
        val colonIdx = hostPort.indexOf(':')
        if (colonIdx < 0) return hostPort to null
        if (hostPort.indexOf(':', colonIdx + 1) >= 0) return null
        return hostPort.substring(0, colonIdx) to hostPort.substring(colonIdx + 1)
    }

    private fun parseIpv4Bytes(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val value = part.toInt()
            if (value !in 0..255) return null
            out[i] = value
        }
        return out
    }

    private fun isPrivateOrSpecialIpv4(a: Int, b: Int, c: Int, d: Int): Boolean {
        if ((c or d) < 0) return true
        return a == 127 ||
            a == 0 ||
            a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }

    private fun parseIpv6Bytes(rawAddr: String): ByteArray? {
        if (rawAddr.isEmpty()) return null
        val normalized = if (rawAddr.contains('.')) {
            val lastColon = rawAddr.lastIndexOf(':')
            if (lastColon < 0) return null
            val ipv4 = parseIpv4Bytes(rawAddr.substring(lastColon + 1)) ?: return null
            val hi = ((ipv4[0] shl 8) or ipv4[1]).toString(16)
            val lo = ((ipv4[2] shl 8) or ipv4[3]).toString(16)
            "${rawAddr.substring(0, lastColon + 1)}$hi:$lo"
        } else {
            rawAddr
        }

        val groups: List<String> = if (normalized.contains("::")) {
            val halves = normalized.split("::")
            if (halves.size != 2) return null
            val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
            val right = if (halves[1].isEmpty()) emptyList() else halves[1].split(':')
            val missing = 8 - left.size - right.size
            if (missing <= 0) return null
            buildList(8) {
                addAll(left)
                repeat(missing) { add("0") }
                addAll(right)
            }
        } else {
            val parts = normalized.split(':')
            if (parts.size != 8) return null
            parts
        }

        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            val group = groups[i]
            if (group.isEmpty() || group.length > 4) return null
            var value = 0
            for (ch in group) {
                val digit = when (ch) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> return null
                }
                value = (value shl 4) or digit
            }
            bytes[i * 2] = (value ushr 8).toByte()
            bytes[i * 2 + 1] = (value and 0xFF).toByte()
        }
        return bytes
    }

    private fun isPrivateOrSpecialIpv6(bytes: ByteArray): Boolean {
        var allZero = true
        for (b in bytes) {
            if (b.toInt() != 0) {
                allZero = false
                break
            }
        }
        if (allZero) return true

        var loopback = bytes[15].toInt() == 1
        if (loopback) {
            for (i in 0 until 15) {
                if (bytes[i].toInt() != 0) {
                    loopback = false
                    break
                }
            }
        }
        if (loopback) return true

        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // fe80::/10 link-local
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        // fc00::/7 unique local (fc00::/8 & fd00::/8)
        if ((b0 and 0xFE) == 0xFC) return true

        // ::ffff:0:0/96 IPv4-mapped
        var isIpv4Mapped = (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            for (i in 0 until 10) {
                if (bytes[i].toInt() != 0) {
                    isIpv4Mapped = false
                    break
                }
            }
        }
        if (isIpv4Mapped) {
            return isPrivateOrSpecialIpv4(
                bytes[12].toInt() and 0xFF,
                bytes[13].toInt() and 0xFF,
                bytes[14].toInt() and 0xFF,
                bytes[15].toInt() and 0xFF,
            )
        }
        return false
    }
}

/**
 * Bounded, strictly in-memory LRU cache of hosts that fell back from an opportunistic HTTPS-First
 * upgrade to plain `http://`. Separate instances isolate regular tabs from Private Aperture (`◎`),
 * and nothing is ever persisted to disk.
 */
class HttpOnlyHostCache(
    private val maxEntries: Int = HttpsFirstPolicy.HTTP_ONLY_CACHE_MAX_ENTRIES,
    private val ttlMs: Long = HttpsFirstPolicy.HTTP_ONLY_HOST_TTL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Long>(16, 0.75f, true)

    fun isHttpOnly(rawHost: String): Boolean {
        val key = HttpsFirstPolicy.normalizeHostKey(rawHost)
        if (key.isEmpty()) return false
        synchronized(lock) {
            val recordedAtMs = entries[key] ?: return false
            if (clockMs() - recordedAtMs >= ttlMs) {
                entries.remove(key)
                return false
            }
            return true
        }
    }

    fun markHttpOnly(rawHost: String) {
        val key = HttpsFirstPolicy.normalizeHostKey(rawHost)
        if (key.isEmpty() || maxEntries <= 0 || ttlMs <= 0L) return
        synchronized(lock) {
            entries[key] = clockMs()
            while (entries.size > maxEntries) {
                val it = entries.entries.iterator()
                if (!it.hasNext()) break
                it.next()
                it.remove()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }
}
