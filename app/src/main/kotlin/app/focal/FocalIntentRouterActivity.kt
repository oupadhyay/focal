package app.focal

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import app.focal.design.FocalSettingsStore

/**
 * Pure intent-routing helper separating Custom Tabs (`EXTRA_SESSION`) from standard `ACTION_VIEW`
 * web links. Copies strictly the allowlisted `action` and `http`/`https` `data` URI, dropping all
 * untrusted caller extras, and guards `hasExtra` against malformed caller `Parcelable`s.
 */
internal object FocalIntentRouting {

    fun extractHttpUri(intent: Intent?): Uri? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val raw = intent.dataString?.trim().orEmpty()
        if (!raw.startsWith("https://", ignoreCase = true) &&
            !raw.startsWith("http://", ignoreCase = true)
        ) {
            return null
        }
        val uri = intent.data ?: runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme
        if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
            return null
        }
        return uri
    }

    fun hasCustomTabSessionExtra(intent: Intent): Boolean {
        // Sessionless CustomTabsIntent.Builder().build() sets EXTRA_SESSION with a null binder, so
        // we MUST check hasExtra() rather than getBinderExtra() != null. Guard against callers that
        // inject unknown Parcelables into the extras bundle (BadParcelableException).
        return try {
            intent.hasExtra(CustomTabsIntent.EXTRA_SESSION)
        } catch (_: RuntimeException) {
            false
        }
    }

    fun buildTargetIntent(
        context: Context,
        incoming: Intent?,
        useQuickWindow: Boolean = false,
    ): Intent? {
        if (incoming == null) return null
        if (FocalExternalIntentAndDownloadMath.isLaunchedFromHistory(incoming.flags)) return null
        val uri = extractHttpUri(incoming) ?: return null
        return if (hasCustomTabSessionExtra(incoming)) {
            // Omit FLAG_ACTIVITY_NEW_TASK so FocalCustomTabActivity stays inside the caller's task
            // for natural Back navigation, OAuth return callbacks, and Recents grouping.
            Intent(context, FocalCustomTabActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
            }
        } else if (useQuickWindow && incoming.type == null) {
            // Its own task, so Back returns to the calling app and never to Focal's tabs. Links with
            // a MIME type are file downloads, which need the full browser.
            Intent(context, FocalCustomTabActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            }
        } else {
            Intent(context, BrowserActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}

/**
 * Lightweight, non-Compose `Theme.NoDisplay` router for external `ACTION_VIEW` `http`/`https` links.
 *
 * Kept separate from `singleTask` [BrowserActivity] so Android Custom Tabs launch inside the calling
 * app's task while launcher (`ACTION_MAIN`/`CATEGORY_LAUNCHER`) cold starts still hit [BrowserActivity]
 * directly via the enabled `<activity-alias>` with zero extra hop.
 */
class FocalIntentRouterActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState == null) {
                val target = FocalIntentRouting.buildTargetIntent(
                    context = this,
                    incoming = intent,
                    useQuickWindow = FocalSettingsStore(this).read().quickWindowForExternalLinks,
                )
                if (target != null) {
                    startActivity(target)
                }
            }
        } catch (_: RuntimeException) {
            // Ignore malformed or unlaunchable external intents safely.
        } finally {
            // Theme.NoDisplay requires finishing before onResume completes on Android 10–16.
            finish()
        }
    }
}
