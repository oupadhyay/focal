package app.focal.engine.webview

import android.annotation.SuppressLint
import android.webkit.WebSettings
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * How Focal presents itself to websites: as a Chromium browser, in the same short form that
 * Chromium browsers use.
 *
 * WebView's own default describes a page embedded inside an app. Google sign-in and other sites
 * refuse such pages. It also tells every site the phone model and the Android build.
 *
 * WebView still sends `X-Requested-With: app.focal`. `setRequestedWithHeaderOriginAllowList` has no
 * effect in current versions (checked with WebView 149).
 */
internal object BrowserIdentity {
    private const val WEBVIEW_BRAND = "Android WebView"
    private val CHROME_MAJOR_VERSION = Regex("""Chrome/(\d+)""")

    /** Returns [webViewDefault] unchanged if it does not look like a Chromium user agent. */
    fun mobileUserAgent(webViewDefault: String): String {
        val major = chromeMajorVersion(webViewDefault) ?: return webViewDefault
        val mobile = if (" Mobile " in webViewDefault) "Mobile " else ""
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$major.0.0.0 ${mobile}Safari/537.36"
    }

    /** Follows the installed engine version, so sites do not ask for a browser update. */
    fun desktopUserAgent(mobileUserAgent: String): String {
        val major = chromeMajorVersion(mobileUserAgent) ?: FALLBACK_CHROME_MAJOR
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"
    }

    private fun chromeMajorVersion(userAgent: String): String? =
        CHROME_MAJOR_VERSION.find(userAgent)?.groupValues?.get(1)

    /** Sets the user agent and the matching `Sec-CH-UA` client hints for one WebView. */
    @SuppressLint("RequiresFeature")
    fun apply(settings: WebSettings, userAgent: String, desktop: Boolean, isSupported: (String) -> Boolean) {
        settings.userAgentString = userAgent
        if (!isSupported(WebViewFeature.USER_AGENT_METADATA)) return
        runCatching {
            val current = WebSettingsCompat.getUserAgentMetadata(settings)
            WebSettingsCompat.setUserAgentMetadata(
                settings,
                UserAgentMetadata.Builder(current)
                    .setBrandVersionList(current.brandVersionList.filter { it.brand != WEBVIEW_BRAND })
                    .setModel("")
                    .setPlatform(if (desktop) "Linux" else "Android")
                    .setMobile(!desktop && " Mobile " in userAgent)
                    .build(),
            )
        }
    }

    private const val FALLBACK_CHROME_MAJOR = "143"
}
