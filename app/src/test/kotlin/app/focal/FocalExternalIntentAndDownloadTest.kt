package app.focal

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FocalExternalIntentAndDownloadTest {

    @Test
    fun manifest_resolvesFocalForGithubAssetDownloadsAndBrowserSelectors() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager

        fun resolvesActivity(
            intent: Intent,
            activityClassName: String,
            flags: Int = PackageManager.MATCH_DEFAULT_ONLY,
        ): Boolean {
            return pm.queryIntentActivities(intent, flags).any {
                it.activityInfo?.packageName == app.packageName &&
                    it.activityInfo?.name == activityClassName
            }
        }

        val browserName = BrowserActivity::class.java.name
        val launcherAliasName = "app.focal.MainActivity"
        val routerName = FocalIntentRouterActivity::class.java.name
        fun resolvesRouter(intent: Intent): Boolean = resolvesActivity(intent, routerName)
        fun resolvesBrowser(intent: Intent, flags: Int = PackageManager.MATCH_DEFAULT_ONLY): Boolean =
            resolvesActivity(intent, browserName, flags)
        fun resolvesLauncherAlias(intent: Intent, flags: Int = PackageManager.MATCH_DEFAULT_ONLY): Boolean =
            resolvesActivity(intent, launcherAliasName, flags)

        val apkUrl = Uri.parse("https://github.com/oupadhyay/focal/releases/download/v0.1.72/focal-arm64-v8a.apk")
        val zipUrl = Uri.parse("https://github.com/oupadhyay/focal/releases/download/v0.1.72/focal-bridge-extension.zip")
        val txtUrl = Uri.parse("https://github.com/oupadhyay/focal/releases/download/v0.1.72/SHA256SUMS.txt")

        // GitHub Android app sends ACTION_VIEW with https URI + explicit asset MIME type
        assertTrue(
            "Focal router must appear for HTTPS APK download intents",
            resolvesRouter(Intent(Intent.ACTION_VIEW).setDataAndType(apkUrl, "application/vnd.android.package-archive")),
        )
        assertTrue(
            "Focal router must appear for HTTPS octet-stream download intents",
            resolvesRouter(Intent(Intent.ACTION_VIEW).setDataAndType(apkUrl, "application/octet-stream")),
        )
        assertTrue(
            "Focal router must appear for HTTPS ZIP download intents",
            resolvesRouter(Intent(Intent.ACTION_VIEW).setDataAndType(zipUrl, "application/zip")),
        )
        assertTrue(
            "Focal router must appear for HTTPS text/plain intents",
            resolvesRouter(Intent(Intent.ACTION_VIEW).setDataAndType(txtUrl, "text/plain")),
        )
        // Standard web links with null MIME type route through FocalIntentRouterActivity (not singleTask BrowserActivity)
        assertTrue(
            "Focal router must match standard HTTPS links",
            resolvesRouter(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))),
        )
        assertFalse(
            "BrowserActivity must not claim standard HTTPS ACTION_VIEW filters directly",
            resolvesBrowser(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))),
        )
        // System CATEGORY_APP_BROWSER discovery with MATCH_DEFAULT_ONLY (startActivity / chooser path)
        assertTrue(
            "BrowserActivity must advertise CATEGORY_APP_BROWSER with CATEGORY_DEFAULT",
            resolvesBrowser(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)),
        )
        val browserSelectorIntent = Intent.makeMainSelectorActivity(
            Intent.ACTION_MAIN,
            Intent.CATEGORY_APP_BROWSER,
        ).apply {
            data = apkUrl
        }
        assertTrue(
            "BrowserActivity must match Intent.makeMainSelectorActivity(ACTION_MAIN, CATEGORY_APP_BROWSER)",
            resolvesBrowser(requireNotNull(browserSelectorIntent.selector)),
        )
        // Upgrade-safe launcher icon resolution stays on .MainActivity alias targeting .BrowserActivity
        assertTrue(
            ".MainActivity launcher alias must keep its standard LAUNCHER entry",
            resolvesLauncherAlias(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), flags = 0),
        )
        // Share link to Focal stays on BrowserActivity
        assertTrue(
            "BrowserActivity must accept ACTION_SEND text/plain links",
            resolvesBrowser(Intent(Intent.ACTION_SEND).setType("text/plain")),
        )
        // Must NOT hijack local file:// or content:// media intents
        val fileIntent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sdcard/photo.jpg"), "image/jpeg")
        val contentIntent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/images/1"), "image/png")
        assertFalse(
            "Focal must not hijack local file:// intents",
            resolvesBrowser(fileIntent) || resolvesRouter(fileIntent),
        )
        assertFalse(
            "Focal must not hijack local content:// intents",
            resolvesBrowser(contentIntent) || resolvesRouter(contentIntent),
        )
    }

    @Test
    fun manifest_permitsCleartextTrafficForHttpNavigationAndRedirects() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val hasCleartextFlag =
            (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0
        assertTrue(
            "Focal's manifest must set android:usesCleartextTraffic=\"true\" so http:// links, " +
                "http->https redirects (e.g. non-HSTS-preloaded sites like openrouter.ai), " +
                "localhost, LAN pages, and captive portals do not fail with net::ERR_CLEARTEXT_NOT_PERMITTED",
            hasCleartextFlag,
        )
        assertTrue(
            "Focal must match standard HTTP links",
            app.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_VIEW, Uri.parse("http://openrouter.ai/universe")),
                PackageManager.MATCH_DEFAULT_ONLY,
            ).any { it.activityInfo?.packageName == app.packageName },
        )
    }

    @Test
    fun extractLaunchUrl_handlesActionViewAndSharedActionSendText() {
        assertEquals(
            "https://github.com/oupadhyay/focal/releases/download/v0.1.72/focal-arm64-v8a.apk",
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = Intent.ACTION_VIEW,
                dataString = "https://github.com/oupadhyay/focal/releases/download/v0.1.72/focal-arm64-v8a.apk",
                sharedText = null,
            ),
        )
        assertEquals(
            "focal-pair://v1?secret=abc",
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = Intent.ACTION_VIEW,
                dataString = "focal-pair://v1?secret=abc",
                sharedText = null,
            ),
        )
        assertEquals(
            "https://github.com/oupadhyay/focal",
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = Intent.ACTION_SEND,
                dataString = null,
                sharedText = "Check out Focal Browser (https://github.com/oupadhyay/focal).",
            ),
        )
        assertNull(
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = Intent.ACTION_SEND,
                dataString = null,
                sharedText = "plain text without any link",
            ),
        )
    }

    @Test
    fun extractLaunchUrl_ignoresLaunchedFromHistoryAndScrubsConsumedIntent() {
        assertTrue(
            FocalExternalIntentAndDownloadMath.isLaunchedFromHistory(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            ),
        )
        assertFalse(FocalExternalIntentAndDownloadMath.isLaunchedFromHistory(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertNull(
            "Stale ACTION_VIEW replayed from Recents must be ignored",
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = Intent.ACTION_VIEW,
                dataString = "https://time.is/",
                sharedText = null,
                intentFlags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            ),
        )
        assertNull(
            "Stale ACTION_SEND replayed from Recents must be ignored",
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = Intent.ACTION_SEND,
                dataString = null,
                sharedText = "https://time.is/",
                intentFlags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            ),
        )

        val consumedView = Intent(Intent.ACTION_VIEW, Uri.parse("https://time.is/")).apply {
            putExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE, FocalQuickLaunchWidget.LAUNCH_MODE_SEARCH)
            putExtra(Intent.EXTRA_TEXT, "https://time.is/")
        }
        val scrubbed = FocalExternalIntentAndDownloadMath.scrubConsumedLaunchIntent(
            source = consumedView,
            extraLaunchModeKey = FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE,
        )
        assertEquals(Intent.ACTION_MAIN, scrubbed.action)
        assertNull(scrubbed.data)
        assertNull(scrubbed.dataString)
        assertFalse(scrubbed.hasExtra(Intent.EXTRA_TEXT))
        assertFalse(scrubbed.hasExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE))
        assertNull(
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = scrubbed.action,
                dataString = scrubbed.dataString,
                sharedText = scrubbed.getStringExtra(Intent.EXTRA_TEXT),
            ),
        )
    }

    @Test
    fun externalUrlDedup_normalizesSameDestination() {
        assertTrue(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://time.is", "https://time.is/"))
        assertTrue(FocalExternalIntentAndDownloadMath.isSameExternalDestination("HTTPS://WWW.TIME.IS/", "https://time.is"))
        assertTrue(FocalExternalIntentAndDownloadMath.isSameExternalDestination("http://time.is/", "https://time.is/"))
        assertTrue(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://example.com:443/a/", "https://example.com/a"))
        assertTrue(FocalExternalIntentAndDownloadMath.isSameExternalDestination("http://example.com:80/a", "http://example.com/a"))
        assertTrue(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://example.com/a?x=1&y=2", "https://example.com/a?x=1&y=2"))

        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://time.is/Tokyo", "https://time.is/Paris"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://example.com/Foo", "https://example.com/foo"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://example.com/a?x=1", "https://example.com/a?x=2"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://example.com/docs#intro", "https://example.com/docs#api"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://example.com:8443/", "https://example.com/"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("https://user@example.com/", "https://example.com/"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("about:blank", "about:blank"))
        assertFalse(FocalExternalIntentAndDownloadMath.isSameExternalDestination("focal-pair://v1?secret=a", "focal-pair://v1?secret=a"))
    }

    @Test
    fun resolveDownloadMimeType_andPreserveExtension_fixGithubOctetStreamApkBug() {
        val apkUrl = "https://github.com/oupadhyay/focal/releases/download/v0.1.72/focal-arm64-v8a.apk"
        assertEquals(
            "application/vnd.android.package-archive",
            FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
                url = apkUrl,
                fileNameHint = "focal-arm64-v8a.apk",
                serverMimeType = "application/octet-stream",
            ),
        )
        assertEquals(
            "focal-arm64-v8a.apk",
            FocalExternalIntentAndDownloadMath.preserveKnownFileExtension(
                url = apkUrl,
                guessedFileName = "focal-arm64-v8a.bin",
            ),
        )
        assertEquals(
            "application/zip",
            FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
                url = "https://github.com/oupadhyay/focal/releases/download/v0.1.72/focal-bridge-extension.zip",
                fileNameHint = null,
                serverMimeType = "application/octet-stream",
            ),
        )

        // Real GitHub S3 redirect: opaque UUID path, filename only in Content-Disposition, octet-stream MIME
        val s3Url =
            "https://objects.githubusercontent.com/github-production-release-asset-2e65be/12345/00000000-0000-0000-0000-000000000000?X-Amz-Algorithm=AWS4-HMAC-SHA256"
        val disposition = "attachment; filename=focal-arm64-v8a.apk"
        val extracted = FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(disposition)
        assertEquals("focal-arm64-v8a.apk", extracted)
        assertEquals(
            "application/vnd.android.package-archive",
            FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
                url = s3Url,
                fileNameHint = extracted,
                serverMimeType = "application/octet-stream",
            ),
        )
        assertEquals(
            "focal-arm64-v8a.apk",
            FocalExternalIntentAndDownloadMath.preserveKnownFileExtension(
                url = s3Url,
                guessedFileName = "focal-arm64-v8a.apk.bin",
                contentDispositionFileName = extracted,
            ),
        )
        assertEquals(
            "focal release 2.zip",
            FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(
                "attachment; filename*=UTF-8''focal%20release%202.zip",
            ),
        )
    }
}
