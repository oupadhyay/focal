package app.focal

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import app.focal.design.FaviconCache
import app.focal.engine.api.EngineSession
import app.focal.engine.api.WebAppLinks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URL
import java.util.Locale

/** A site on the Home Screen that opens in its own window. [scope] is the part of the web that belongs to it. */
internal data class WebApp(val name: String, val startUrl: String, val scope: String) {

    /** A site that moves from `http` to `https` is still the same app. */
    fun contains(url: String): Boolean {
        val target = Uri.parse(url)
        val home = Uri.parse(scope)
        return target.host.equals(home.host, ignoreCase = true) &&
            (target.scheme.equals(home.scheme, ignoreCase = true) || target.scheme.equals("https", ignoreCase = true)) &&
            target.port == home.port &&
            target.path.orEmpty().ifEmpty { "/" }.startsWith(home.path.orEmpty().ifEmpty { "/" })
    }

    /** The address makes the task unique: Android brings back an open window of the same app. */
    fun toIntent(context: Context): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(startUrl), context, FocalWebAppActivity::class.java)
            .putExtra(EXTRA_NAME, name)
            .putExtra(EXTRA_SCOPE, scope)

    companion object {
        private const val EXTRA_NAME = "app.focal.web_app.NAME"
        const val EXTRA_SCOPE = "app.focal.web_app.SCOPE"

        /**
         * Android drops the extras when it starts a window again after an update of Focal.
         * [FocalHomeScreenShortcut.pinnedApp] still has them. Without either, the whole site is the app.
         */
        fun fromIntent(intent: Intent?): WebApp? {
            val startUrl = intent?.dataString?.takeIf(::isWebUrl) ?: return null
            val scope = intent.getStringExtra(EXTRA_SCOPE)?.takeIf(::isWebUrl) ?: siteOf(startUrl)
            val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
                ?: Uri.parse(startUrl).host.orEmpty().removePrefix("www.")
            return WebApp(name, startUrl, scope)
        }

        /** The whole site, for pages that do not name a smaller part. */
        fun siteOf(url: String): String = runCatching { URL(URL(url), "/").toString() }.getOrDefault(url)

        fun isWebUrl(url: String): Boolean =
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
    }
}

/** The parts of a web app manifest that Focal uses. */
internal class WebAppManifest(val name: String?, val startUrl: String, val scope: String, val icons: List<Icon>) {

    data class Icon(val url: String, val size: Int, val isMaskable: Boolean)

    companion object {
        /** Follows the W3C rules: anything that does not belong to the site of [pageUrl] is ignored. */
        fun parse(json: String, manifestUrl: String, pageUrl: String): WebAppManifest? {
            val root = runCatching { JSONObject(json.removePrefix("\uFEFF")) }.getOrNull() ?: return null
            fun text(key: String) = (root.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            fun resolve(value: String?) = value
                ?.let { runCatching { URL(URL(manifestUrl), it).toString() }.getOrNull() }
                ?.takeIf(WebApp::isWebUrl)

            val site = WebApp.siteOf(pageUrl)
            val startUrl = resolve(text("start_url"))?.takeIf { WebApp.siteOf(it).equals(site, ignoreCase = true) } ?: pageUrl
            val scope = resolve(text("scope"))
                ?.substringBefore('#')
                ?.substringBefore('?')
                ?.takeIf { WebApp("", startUrl, it).contains(startUrl) }
                ?: runCatching { URL(URL(startUrl), ".").toString() }.getOrDefault(site)
            val icons = root.optJSONArray("icons")?.let { list ->
                (0 until minOf(list.length(), MAX_ICONS)).mapNotNull { index ->
                    val item = list.optJSONObject(index) ?: return@mapNotNull null
                    val url = resolve(item.optString("src").trim().takeIf { it.isNotEmpty() }) ?: return@mapNotNull null
                    val isSvg = item.optString("type").contains("svg", ignoreCase = true) ||
                        url.substringBefore('?').endsWith(".svg", ignoreCase = true)
                    val purposes = item.optString("purpose", "any").lowercase(Locale.ROOT).split(' ')
                    // Android cannot draw SVG files, and a monochrome icon is only a silhouette.
                    if (isSvg || purposes.none { it.isEmpty() || it == "any" || it == "maskable" }) return@mapNotNull null
                    Icon(
                        url = url,
                        size = item.optString("sizes").lowercase(Locale.ROOT).split(' ')
                            .mapNotNull { it.substringBefore('x').toIntOrNull() }
                            .maxOrNull() ?: 0,
                        isMaskable = "maskable" in purposes,
                    )
                }
            }.orEmpty()
            return WebAppManifest(text("short_name") ?: text("name"), startUrl, scope, icons.sortedWith(BEST_FIRST))
        }

        private const val MAX_ICONS = 40
        private const val GOOD_SIZE = 192

        /** Maskable icons fill the whole launcher shape. Then the smallest one that is still sharp. */
        private val BEST_FIRST = compareByDescending<Icon> { it.isMaskable }
            .thenByDescending { it.size >= GOOD_SIZE }
            .thenBy { if (it.size >= GOOD_SIZE) it.size else -it.size }
    }
}

/** What the user is about to put on the Home Screen. */
internal class WebAppDetails(val app: WebApp, val icon: Bitmap?, val isMaskable: Boolean)

/** Reads the manifest and icon of the current page. Always gives a usable answer within a few seconds. */
internal object WebAppLoader {

    suspend fun load(session: EngineSession?, pageUrl: String, title: String, favicon: Bitmap?): WebAppDetails {
        val links = session?.let {
            withTimeoutOrNull(PAGE_TIMEOUT_MS) {
                CompletableDeferred<WebAppLinks>().also { result -> it.readWebAppLinks(result::complete) }.await()
            }
        } ?: WebAppLinks()
        val fallbackName = links.name ?: title.trim().ifBlank { Uri.parse(pageUrl).host.orEmpty().removePrefix("www.") }
        val host = Uri.parse(pageUrl).host
        // Its own scope: these calls block, so a timeout must be able to leave them behind.
        val network = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manifestJob = network.async {
                links.manifestUrl
                    ?.let { FaviconCache.download(it, MANIFEST_ACCEPT, MAX_MANIFEST_BYTES, trustedHost = host) }
                    ?.let { WebAppManifest.parse(String(it.bytes), it.url, pageUrl) }
            }
            val manifest = withTimeoutOrNull(NETWORK_TIMEOUT_MS) { manifestJob.await() }
            val candidates = manifest?.icons.orEmpty().take(MAX_ICON_TRIES).map { it.url to it.isMaskable } +
                listOfNotNull(links.iconUrl?.let { it to false })
            val iconJob = network.async {
                candidates.firstNotNullOfOrNull { (url, isMaskable) ->
                    FaviconCache.download(url, FaviconCache.IMAGE_ACCEPT, MAX_ICON_BYTES, trustedHost = host)
                        ?.let { FaviconCache.decodeImage(it.bytes, minPx = ICON_PX) }
                        ?.let { it to isMaskable }
                }
            }
            val icon = withTimeoutOrNull(NETWORK_TIMEOUT_MS) { iconJob.await() }
                ?.takeIf { favicon == null || it.first.width >= favicon.width }
            return WebAppDetails(
                app = WebApp(
                    name = manifest?.name ?: fallbackName,
                    startUrl = manifest?.startUrl ?: pageUrl,
                    scope = manifest?.scope ?: WebApp.siteOf(pageUrl),
                ),
                icon = icon?.first ?: favicon,
                isMaskable = icon?.second == true,
            )
        } finally {
            network.cancel()
        }
    }

    private const val MANIFEST_ACCEPT = "application/manifest+json,application/json,*/*;q=0.8"
    private const val PAGE_TIMEOUT_MS = 1_500L
    private const val NETWORK_TIMEOUT_MS = 4_000L
    private const val MAX_MANIFEST_BYTES = 512 * 1024
    private const val MAX_ICON_BYTES = 2 * 1024 * 1024
    private const val MAX_ICON_TRIES = 3
    private const val ICON_PX = 192
}
