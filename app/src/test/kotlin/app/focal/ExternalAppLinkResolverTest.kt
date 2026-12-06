package app.focal

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class ExternalAppLinkResolverTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ExternalAppLinkResolver.invalidateBrowserCacheForTests()
    }

    private fun registerBrowserHandler(packageName: String, label: String) {
        val shadowPm = shadowOf(app.packageManager)
        val pkgInfo = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                nonLocalizedLabel = label
            }
        }
        shadowPm.installPackage(pkgInfo)
        val activityInfo = ActivityInfo().apply {
            this.packageName = packageName
            name = "$packageName.BrowserActivity"
            exported = true
            applicationInfo = pkgInfo.applicationInfo
            nonLocalizedLabel = label
        }
        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("https")
            addDataScheme("http")
        }
        shadowPm.addActivityIfNotPresent(android.content.ComponentName(packageName, activityInfo.name))
        shadowPm.addOrUpdateActivity(activityInfo)
        shadowPm.addIntentFilterForActivity(
            android.content.ComponentName(packageName, activityInfo.name),
            filter,
        )
    }

    private fun registerAppLinkHandler(
        packageName: String,
        label: String,
        scheme: String,
        host: String? = null,
        pathPrefix: String? = null,
        browsable: Boolean = true,
        action: String = Intent.ACTION_VIEW,
    ) {
        val shadowPm = shadowOf(app.packageManager)
        val pkgInfo = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                nonLocalizedLabel = label
            }
        }
        shadowPm.installPackage(pkgInfo)
        val component = android.content.ComponentName(packageName, "$packageName.DeepLinkActivity")
        val activityInfo = ActivityInfo().apply {
            this.packageName = packageName
            name = component.className
            exported = true
            applicationInfo = pkgInfo.applicationInfo
            nonLocalizedLabel = label
        }
        val filter = IntentFilter(action).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            if (browsable) addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme(scheme)
            if (host != null) addDataAuthority(host, null)
            if (pathPrefix != null) addDataPath(pathPrefix, android.os.PatternMatcher.PATTERN_PREFIX)
        }
        shadowPm.addActivityIfNotPresent(component)
        shadowPm.addOrUpdateActivity(activityInfo)
        shadowPm.addIntentFilterForActivity(component, filter)
    }

    @Test
    fun playStoreAppLink_resolvesGooglePlayStoreExcludesBrowsersAndLaunchesDirect() {
        registerBrowserHandler("com.android.chrome", "Chrome")
        registerAppLinkHandler(
            packageName = "com.android.vending",
            label = "Google Play Store",
            scheme = "https",
            host = "play.google.com",
            pathPrefix = "/store",
        )

        val playUrl = "https://play.google.com/store/apps/details?id=org.cris.aikyam"
        val resolution = ExternalAppLinkResolver.resolveForUrl(app, playUrl)

        assertNotNull("Play Store link should resolve to com.android.vending", resolution)
        assertTrue(resolution!!.hasMatchingApp)
        assertEquals(1, resolution.candidates.size)
        assertEquals("com.android.vending", resolution.candidates[0].packageName)
        assertEquals("Google Play Store", resolution.candidates[0].appLabel)
        assertEquals("Open in Google Play Store", resolution.actionLabel)
        assertEquals("Open in Play Store", resolution.pillLabel)

        assertTrue(ExternalAppLinkResolver.launch(app, resolution))
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(playUrl, launched.dataString)
        assertEquals("com.android.vending", launched.`package`)
        assertTrue((launched.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
    }

    @Test
    fun playStoreWebLink_fallsBackToMarketSchemeWhenOnlyMarketHandlerInstalled() {
        registerBrowserHandler("com.android.chrome", "Chrome")
        registerAppLinkHandler(
            packageName = "com.aurora.store",
            label = "Aurora Store",
            scheme = "market",
            host = "details",
        )

        val playUrl = "https://play.google.com/store/apps/details?id=org.cris.aikyam"
        val resolution = ExternalAppLinkResolver.resolveForUrl(app, playUrl)

        assertNotNull("Should fall back to market://details?id=org.cris.aikyam", resolution)
        assertTrue(resolution!!.hasMatchingApp)
        assertEquals("com.aurora.store", resolution.candidates[0].packageName)
        assertEquals("market://details?id=org.cris.aikyam", resolution.launchIntent?.dataString)
    }

    @Test
    fun regularWebPageWithOnlyBrowsers_neverResolvesAsExternalApp() {
        registerBrowserHandler("com.android.chrome", "Chrome")
        val resolution = ExternalAppLinkResolver.resolveForUrl(app, "https://example.com/articles/1")
        assertNull("Regular websites handled only by browsers must stay in Focal", resolution)
    }

    @Test
    fun intentUri_sanitizesDangerousFieldsAndExtractsValidHttpFallback() {
        val intentUriWithFallback =
            "intent://details?id=org.cris.aikyam#Intent;scheme=market;package=com.missing.store;" +
                "component=com.missing.store/.InternalSecretActivity;" +
                "S.browser_fallback_url=https%3A%2F%2Fplay.google.com%2Fstore%2Fapps%2Fdetails%3Fid%3Dorg.cris.aikyam;end"

        val parsed = ExternalAppLinkResolver.parseAndSanitizeIntentUri(
            rawUrl = intentUriWithFallback,
            ownPackageName = app.packageName,
        )
        assertNotNull(parsed)
        assertNull("Component must be stripped from intent:// URIs", parsed!!.intent?.component)
        assertNull("Selector must be stripped from intent:// URIs", parsed.intent?.selector)
        assertTrue(parsed.intent?.hasCategory(Intent.CATEGORY_BROWSABLE) == true)
        assertEquals(
            "https://play.google.com/store/apps/details?id=org.cris.aikyam",
            parsed.fallbackHttpUrl,
        )

        // When target app isn't installed, resolveForUrl still returns the safe HTTP fallback URL
        val unresolved = ExternalAppLinkResolver.resolveForUrl(app, intentUriWithFallback)
        assertNotNull(unresolved)
        assertFalse(unresolved!!.hasMatchingApp)
        assertEquals(
            "https://play.google.com/store/apps/details?id=org.cris.aikyam",
            unresolved.fallbackHttpUrl,
        )

        // Malicious intent:// targeting Focal itself or file:// or javascript: fallback must be blocked
        val selfTarget = "intent://open#Intent;scheme=https;package=${app.packageName};end"
        assertNull(ExternalAppLinkResolver.parseAndSanitizeIntentUri(selfTarget, app.packageName))

        val fileTarget = "intent:///etc/passwd#Intent;scheme=file;end"
        assertNull(ExternalAppLinkResolver.parseAndSanitizeIntentUri(fileTarget, app.packageName))

        val jsFallback =
            "intent://open#Intent;scheme=custom;S.browser_fallback_url=javascript%3Aalert(1);end"
        val jsFallbackParsed = ExternalAppLinkResolver.parseAndSanitizeIntentUri(jsFallback, app.packageName)
        assertNull("Non-HTTP browser_fallback_url must be ignored", jsFallbackParsed?.fallbackHttpUrl)
    }

    @Test
    fun hostComparisonAndSchemeGuards_distinguishPlayStoreFromGoogleSearchAndBlockUnsafeSchemes() {
        // Cross-subdomain distinction: google.com (Search) != play.google.com (Play Store)
        assertFalse(
            ExternalAppLinkResolver.isSameSiteHost(
                "https://www.google.com/search?q=aikyam",
                "https://play.google.com/store/apps/details?id=org.cris.aikyam",
            ),
        )
        assertFalse(
            ExternalAppLinkResolver.isSameSiteHost(
                "https://www.google.com/search?q=coffee",
                "https://maps.google.com/?q=coffee",
            ),
        )
        // Mobile / www aliases on same domain stay same-site
        assertTrue(
            ExternalAppLinkResolver.isSameSiteHost(
                "https://m.youtube.com/watch?v=1",
                "https://www.youtube.com/watch?v=2",
            ),
        )

        // Dangerous schemes blocked, legitimate app schemes allowed
        for (blocked in listOf(
            "javascript:alert(1)",
            "file:///etc/hosts",
            "content://media/external/1",
            "data:text/html,hi",
            "blob:https://example.com/1",
            "about:blank",
            "focal-pair://v1?secret=abc",
        )) {
            assertTrue("Should block $blocked", ExternalAppLinkResolver.isBlockedExternalScheme(blocked))
        }
        for (allowed in listOf(
            "market://details?id=org.cris.aikyam",
            "mailto:hello@example.com",
            "tel:+15551234567",
            "upi://pay?pa=merchant@bank",
            "https://play.google.com/store/apps/details?id=org.cris.aikyam",
        )) {
            assertFalse("Should allow $allowed", ExternalAppLinkResolver.isBlockedExternalScheme(allowed))
        }
    }

    @Test
    fun multipleNonBrowserApps_producesGenericOpenInAppLabel() {
        registerBrowserHandler("com.android.chrome", "Chrome")
        registerAppLinkHandler("com.google.android.youtube", "YouTube", "https", "youtu.be")
        registerAppLinkHandler("org.schabi.newpipe", "NewPipe", "https", "youtu.be")

        val resolution = ExternalAppLinkResolver.resolveForUrl(app, "https://youtu.be/dQw4w9WgXcQ")
        assertNotNull(resolution)
        assertEquals(2, resolution!!.candidates.size)
        assertEquals("Open in App", resolution.actionLabel)
        assertEquals("Open in App", resolution.pillLabel)
        assertFalse(resolution.candidates.any { it.packageName == "com.android.chrome" })
    }

    @Test
    fun intentUri_reconstructsFreshIntentDroppingExtrasTypesFlagsNullDataAndroidAppAndBrowserPkg() {
        registerBrowserHandler("com.android.chrome", "Chrome")

        // Arbitrary extras, MIME type, and dangerous flags must be dropped completely
        val dirtyIntentUri =
            "intent://details?id=org.cris.aikyam#Intent;scheme=market;package=com.android.vending;" +
                "type=text/html;launchFlags=0x10000003;" +
                "S.injected_token=evil_secret;i.admin_flag=1;" +
                "S.browser_fallback_url=https%3A%2F%2Fplay.google.com%2Fstore;end"
        val sanitized = ExternalAppLinkResolver.parseAndSanitizeIntentUri(
            rawUrl = dirtyIntentUri,
            ownPackageName = app.packageName,
            excludedBrowserPackages = setOf("com.android.chrome"),
        )
        assertNotNull(sanitized)
        val cleanIntent = sanitized!!.intent!!
        assertEquals(Intent.ACTION_VIEW, cleanIntent.action)
        assertEquals("market://details?id=org.cris.aikyam", cleanIntent.dataString)
        assertEquals("com.android.vending", cleanIntent.`package`)
        assertNull("Arbitrary MIME type must be stripped", cleanIntent.type)
        assertNull("Arbitrary extras must be stripped", cleanIntent.extras)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, cleanIntent.flags)
        assertEquals("https://play.google.com/store", sanitized.fallbackHttpUrl)

        // Null-data intent (no scheme/data URI) must not produce a launchable Intent
        val nullDataIntent =
            "intent:#Intent;package=com.some.app;S.browser_fallback_url=https%3A%2F%2Fexample.com;end"
        val nullDataParsed = ExternalAppLinkResolver.parseAndSanitizeIntentUri(nullDataIntent, app.packageName)
        assertNotNull(nullDataParsed)
        assertNull("Null-data intent:// must not produce an Intent", nullDataParsed!!.intent)
        assertEquals("https://example.com", nullDataParsed.fallbackHttpUrl)

        // android-app:// scheme must be blocked both directly and inside intent://
        assertTrue(ExternalAppLinkResolver.isBlockedExternalScheme("android-app://com.android.settings"))
        val androidAppIntent = "intent://com.android.settings#Intent;scheme=android-app;end"
        assertNull(ExternalAppLinkResolver.parseAndSanitizeIntentUri(androidAppIntent, app.packageName))

        // Browser package target inside intent:// must NOT be applied to setPackage()
        val browserTargetIntent = "intent://example.com/page#Intent;scheme=https;package=com.android.chrome;end"
        val strippedBrowser = ExternalAppLinkResolver.parseAndSanitizeIntentUri(
            rawUrl = browserTargetIntent,
            ownPackageName = app.packageName,
            excludedBrowserPackages = setOf("com.android.chrome"),
        )
        assertNotNull(strippedBrowser)
        assertNull("Browser package must not be applied via setPackage", strippedBrowser!!.intent?.`package`)
    }

    @Test
    fun resolveForUrl_cachesRepeatLookupsWithinTtlAndClearsOnInvalidation() {
        registerBrowserHandler("com.android.chrome", "Chrome")
        registerAppLinkHandler(
            packageName = "com.android.vending",
            label = "Google Play Store",
            scheme = "https",
            host = "play.google.com",
            pathPrefix = "/store",
        )

        val url = "https://play.google.com/store/apps/details?id=org.cris.aikyam"
        val first = ExternalAppLinkResolver.resolveForUrl(app, url)
        val second = ExternalAppLinkResolver.resolveForUrl(app, "https://PLAY.GOOGLE.COM/store/apps/details?id=org.cris.aikyam")
        assertNotNull(first)
        assertTrue("Normalized repeat lookup should hit 60s TTL cache", first === second)

        ExternalAppLinkResolver.invalidateBrowserCacheForTests()
        val afterEvict = ExternalAppLinkResolver.resolveForUrl(app, url)
        assertNotNull(afterEvict)
        assertFalse("Cache eviction must force fresh resolution", first === afterEvict)
    }
}
