package app.focal.adblock

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AmpAndFilterListTest {

    @Test
    fun ampUrlCleaner_unwrapsGoogleAmpViewerCdnBingAndAmpQueryFlags() {
        val g1 = AmpUrlCleaner.deampUrl(
            "https://www.google.com/amp/s/arstechnica.com/gadgets/2026/11/review/?amp_js_v=a6&page=2#verdict",
        )
        assertTrue(g1.wasDeAmped)
        assertEquals("google_amp", g1.wrapperKind)
        assertEquals("https://arstechnica.com/gadgets/2026/11/review/?page=2#verdict", g1.url)

        val gRegional = AmpUrlCleaner.deampUrl(
            "https://www.google.co.uk/amp/s/www.bbc.co.uk/news/technology-1234",
        )
        assertTrue(gRegional.wasDeAmped)
        assertEquals("https://www.bbc.co.uk/news/technology-1234", gRegional.url)

        val cdn = AmpUrlCleaner.deampUrl(
            "https://www-theverge-com.cdn.ampproject.org/c/s/www.theverge.com/2026/article",
        )
        assertTrue(cdn.wasDeAmped)
        assertEquals("ampproject_cdn", cdn.wrapperKind)
        assertEquals("https://www.theverge.com/2026/article", cdn.url)

        val bing = AmpUrlCleaner.deampUrl(
            "https://example-org.bing-amp.com/c/s/example.org/post/1",
        )
        assertTrue(bing.wasDeAmped)
        assertEquals("bing_amp", bing.wrapperKind)
        assertEquals("https://example.org/post/1", bing.url)

        val queryFlag = AmpUrlCleaner.deampUrl(
            "https://publisher.example.com/story?id=9&amp=1&outputType=amp&amp_gsa=1",
        )
        assertTrue(queryFlag.wasDeAmped)
        assertEquals("amp_query", queryFlag.wrapperKind)
        assertEquals("https://publisher.example.com/story?id=9", queryFlag.url)

        // Normal non-AMP URLs remain untouched
        val untouched = AmpUrlCleaner.deampUrl("https://docs.rs/adblock/latest/adblock/")
        assertFalse(untouched.wasDeAmped)
        assertEquals("https://docs.rs/adblock/latest/adblock/", untouched.url)
    }

    @Test
    fun ampUrlCleaner_rejectsLoopbackPrivateAndNonHttpTargets() {
        for (blocked in listOf(
            "https://google.evil.com/amp/s/example.com/article",
            "https://www.google.com/amp/s/127.0.0.1/secret",
            "https://www.google.com/amp/s/127.0.0.2/secret",
            "https://www.google.com/amp/s/192.168.1.1/router",
            "https://www.google.com/amp/s/172.16.0.1/admin",
            "https://www.google.com/amp/s/100.64.0.1/cgnat",
            "https://www.google.com/amp/s/0.0.0.1/zero",
            "https://www.google.com/amp/s/[::ffff:127.0.0.1]/v4mapped",
            "https://www.google.com/amp/s/[::ffff:169.254.169.254]/meta",
            "https://www.google.com/amp/s/[fc00::1]/ula",
            "https://www.google.com/amp/s/[fe80::1]/linklocal",
            "javascript:alert(1)//amp=1",
        )) {
            assertFalse("Expected $blocked to be rejected", AmpUrlCleaner.deampUrl(blocked).wasDeAmped)
        }
        assertNull(AdblockFilterListManager.validateFilterListUrl("https://127.0.0.2/list.txt"))
        assertNull(AdblockFilterListManager.validateFilterListUrl("https://[::ffff:127.0.0.1]/list.txt"))
        assertNull(AdblockFilterListManager.validateFilterListUrl("https://100.64.0.1/list.txt"))
    }

    @Test
    fun filterListManager_validatesUrlsDownloadsCompilesAndRemovesCustomLists() = runBlocking {
        assertNull(AdblockFilterListManager.validateFilterListUrl("http://insecure.example.com/list.txt"))
        assertNull(AdblockFilterListManager.validateFilterListUrl("https://127.0.0.1/list.txt"))
        assertNull(AdblockFilterListManager.validateFilterListUrl("https://user:pass@example.com/list.txt"))
        assertNotNull(AdblockFilterListManager.validateFilterListUrl("https://filters.example.com/custom.txt"))

        val tempDir = Files.createTempDirectory("focal-filters-test").toFile()
        try {
            val compiledPayloads = mutableListOf<String>()
            val manager = AdblockFilterListManager(
                prefs = null,
                listsDir = File(tempDir, "lists"),
                datCacheFile = File(tempDir, "focal_adblock_engine_v2.dat"),
                onCompileRules = { rules, _ ->
                    compiledPayloads += rules
                    true
                },
                fetcher = FilterListFetcher { url, etag ->
                    when {
                        url.contains("custom-ads.txt") && etag == "etag-custom-1" ->
                            FilterListFetchResponse.NotModified
                        url.contains("custom-ads.txt") ->
                            FilterListFetchResponse.Content(
                                text = "! Title: Custom\n||tracker.custom.example^\n##.custom-ad\n",
                                etag = "etag-custom-1",
                            )
                        url.contains("easylist.txt") ->
                            FilterListFetchResponse.Content(
                                text = "[Adblock Plus 2.0]\n! EasyList\n||ads.example.net^\n",
                                etag = "etag-el-1",
                            )
                        url.contains("easyprivacy.txt") ->
                            FilterListFetchResponse.Content(
                                text = "<!DOCTYPE html><html><body>502 Bad Gateway</body></html>",
                            )
                        else ->
                            FilterListFetchResponse.Content(
                                text = "||telemetry.example.org^\n",
                            )
                    }
                },
                nowProvider = { 1_760_000_000_000L },
            )

            // Add custom list
            val added = manager.addCustomList("My Custom List", "https://filters.example.com/custom-ads.txt")
            assertTrue(added.isSuccess)
            val customEntry = added.getOrThrow()
            assertEquals("My Custom List", customEntry.name)

            // Reject duplicate URL
            assertTrue(manager.addCustomList("Dup", "https://filters.example.com/custom-ads.txt").isFailure)

            // Refresh enabled lists (rejects HTML error page on EasyPrivacy, compiles valid lists)
            val summary = manager.refreshEnabledLists()
            assertTrue(summary.engineReloaded)
            assertEquals(3, summary.updatedCount)
            assertEquals(1, summary.failedCount)
            assertEquals(4, summary.totalRulesCompiled)
            assertTrue(compiledPayloads.last().contains("||tracker.custom.example^"))
            assertTrue(compiledPayloads.last().contains("||ads.example.net^"))

            // Second refresh hits ETag 304 NotModified for custom list
            val secondSummary = manager.refreshEnabledLists()
            assertEquals(3, secondSummary.updatedCount)

            // Remove custom list recompiles without custom rules
            assertTrue(manager.removeCustomList(customEntry.id))
            assertFalse(compiledPayloads.last().contains("||tracker.custom.example^"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun filterListManager_includesDisabledEasyListCookieBuiltInAndDefersPrefsProviderOutOfConstructor() = runBlocking {
        val defaults = AdblockFilterListManager.DEFAULT_BUILT_IN_LISTS
        assertEquals(3, defaults.count { it.isEnabled })

        val cookieList = defaults.firstOrNull { it.id == "easylist_cookie" }
        assertNotNull(cookieList)
        assertEquals("EasyList Cookie", cookieList!!.name)
        assertEquals("https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", cookieList.url)
        assertTrue(cookieList.isBuiltIn)
        assertFalse(cookieList.isEnabled)

        val tempDir = Files.createTempDirectory("focal-lazy-prefs-test").toFile()
        try {
            var prefsLookupCount = 0
            val manager = AdblockFilterListManager(
                prefs = null,
                listsDirProvider = { File(tempDir, "lists") },
                datCacheFileProvider = { File(tempDir, NativeAdblockController.VERSIONED_CACHE_FILENAME) },
                onCompileRules = { _, _ -> true },
                prefsProvider = {
                    prefsLookupCount++
                    throw UnsupportedOperationException("Simulated headless SharedPreferences unavailable")
                },
            )
            // Constructing AdblockFilterListManager must NOT touch SharedPreferences synchronously!
            assertEquals(0, prefsLookupCount)

            // Hydrating off main thread invokes prefsProvider lazily and safely recovers on failure
            manager.ensureLoaded()
            assertEquals(1, prefsLookupCount)
            assertEquals(defaults.size, manager.state.value.lists.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ampUrlCleaner_handlesUppercaseAmpAndUsqpFastPath() {
        val upper = AmpUrlCleaner.deampUrl(
            "https://publisher.example.com/story?id=5&AMP=1&USQP=mq331AQK",
        )
        assertTrue(upper.wasDeAmped)
        assertEquals("amp_query", upper.wrapperKind)
        assertEquals("https://publisher.example.com/story?id=5", upper.url)
    }
}
