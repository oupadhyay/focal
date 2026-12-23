package app.focal.engine.webview

import android.webkit.CookieManager
import android.webkit.WebStorage

/** Per-site cookie and storage removal for WebViews without `DELETE_BROWSING_DATA`. */
internal object SiteDataCleaner {
    fun clearWithLegacyApis(host: String, storage: WebStorage, cookies: CookieManager) {
        val hosts = relatedHosts(host)
        for (candidate in hosts) {
            runCatching { storage.deleteOrigin("https://$candidate") }
            runCatching { storage.deleteOrigin("http://$candidate") }
            val url = "https://$candidate/"
            val names = cookieNames(runCatching { cookies.getCookie(url) }.getOrNull())
            for (name in names) {
                expiredCookies(name, candidate).forEach { value ->
                    runCatching { cookies.setCookie(url, value) }
                }
            }
        }
        runCatching { cookies.flush() }
    }

    /** The host itself and its `www.` variant. */
    internal fun relatedHosts(host: String): List<String> {
        val bare = host.removePrefix("www.")
        return listOf(host, bare, "www.$bare").distinct()
    }

    internal fun cookieNames(header: String?): List<String> = header.orEmpty()
        .split(';')
        .map { it.substringBefore('=').trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    /** Expires the host-only cookie and the same name on every parent domain that can own it. */
    internal fun expiredCookies(name: String, host: String): List<String> {
        val expiry = "$name=; Max-Age=0; Path=/; Secure"
        val labels = host.split('.')
        val parents = (0..labels.size - 2).map { labels.drop(it).joinToString(".") }
        return listOf(expiry) + parents.map { "$expiry; Domain=$it" }
    }
}
