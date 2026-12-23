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
                        url.contains("fanboy-cookiemonster.txt") ->
                            FilterListFetchResponse.Content(
                                text = "##.cookie-banner-test\n",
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
            assertEquals(4, summary.updatedCount)
            assertEquals(1, summary.failedCount)
            assertEquals(5, summary.totalRulesCompiled)
            assertTrue(compiledPayloads.last().contains("||tracker.custom.example^"))
            assertTrue(compiledPayloads.last().contains("||ads.example.net^"))
            assertTrue(compiledPayloads.last().contains("##.cookie-banner-test"))

            // Second refresh hits ETag 304 NotModified for custom list
            val secondSummary = manager.refreshEnabledLists()
            assertEquals(4, secondSummary.updatedCount)

            // Remove custom list recompiles without custom rules
            assertTrue(manager.removeCustomList(customEntry.id))
            assertFalse(compiledPayloads.last().contains("||tracker.custom.example^"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun filterListManager_enablesEasyListCookieByDefaultAndDefersPrefsProviderOutOfConstructor() = runBlocking {
        val defaults = AdblockFilterListManager.DEFAULT_BUILT_IN_LISTS
        assertEquals(4, defaults.count { it.isEnabled })

        val cookieList = defaults.firstOrNull { it.id == "easylist_cookie" }
        assertNotNull(cookieList)
        assertEquals("EasyList Cookie", cookieList!!.name)
        assertEquals("https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", cookieList.url)
        assertTrue(cookieList.isBuiltIn)
        assertTrue(cookieList.isEnabled)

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
    fun filterListManager_skipsRecompileWhenEnabledListsUnchangedAndDatExists() = runBlocking {
        val tempDir = Files.createTempDirectory("focal-filters-skip-test").toFile()
        try {
            val prefs = InMemorySharedPreferences()
            val datFile = File(tempDir, NativeAdblockController.VERSIONED_CACHE_FILENAME)
            var compileCount = 0
            var nextCompileResult = true
            var easyListBody = "||ads-v1.example^\n"
            var easyListEtag = "etag-el-1"

            val manager = AdblockFilterListManager(
                prefs = prefs,
                listsDir = File(tempDir, "lists"),
                datCacheFile = datFile,
                onCompileRules = { _, target ->
                    compileCount++
                    if (nextCompileResult) {
                        target.parentFile?.mkdirs()
                        target.writeBytes(byteArrayOf(1, 2, 3, 4))
                    }
                    nextCompileResult
                },
                fetcher = FilterListFetcher { url, etag ->
                    when {
                        url.contains("easylist.txt") && etag == easyListEtag ->
                            FilterListFetchResponse.NotModified
                        url.contains("easylist.txt") ->
                            FilterListFetchResponse.Content(easyListBody, etag = easyListEtag)
                        url.contains("easyprivacy.txt") ->
                            FilterListFetchResponse.Content("||privacy.example^\n")
                        url.contains("fanboy-cookiemonster.txt") ->
                            FilterListFetchResponse.Content("##.cookie-wall\n")
                        else ->
                            FilterListFetchResponse.Content("||peter.example^\n")
                    }
                },
                nowProvider = { 1_760_000_000_000L },
            )

            // Initial download writes lists + compiles .dat
            val first = manager.refreshEnabledLists()
            assertTrue(first.engineReloaded)
            assertEquals(1, compileCount)
            assertEquals(4, first.updatedCount)
            assertEquals(4, first.totalRulesCompiled)

            // Repeat refresh with 304 + identical 200 bodies (no ETag) skips recompile while .dat exists
            val second = manager.refreshEnabledLists()
            assertFalse(second.engineReloaded)
            assertEquals(1, compileCount)
            assertEquals(4, second.updatedCount)
            assertEquals(0, second.failedCount)
            assertEquals(4, second.totalRulesCompiled)

            // Deleting .dat forces recompile even when all lists are unchanged
            assertTrue(datFile.delete())
            val third = manager.refreshEnabledLists()
            assertTrue(third.engineReloaded)
            assertEquals(2, compileCount)

            // Updating a list body triggers recompile
            easyListBody = "||ads-v2.example^\n||ads-extra.example^\n"
            easyListEtag = "etag-el-2"
            val fourth = manager.refreshEnabledLists()
            assertTrue(fourth.engineReloaded)
            assertEquals(3, compileCount)
            assertEquals(5, fourth.totalRulesCompiled)

            // Failed compile marks pending recompile so next unchanged refresh retries compilation
            nextCompileResult = false
            easyListBody = "||ads-v3.example^\n"
            easyListEtag = "etag-el-3"
            val fifth = manager.refreshEnabledLists()
            assertFalse(fifth.engineReloaded)
            assertEquals(4, compileCount)

            nextCompileResult = true
            val sixth = manager.refreshEnabledLists()
            assertTrue(sixth.engineReloaded)
            assertEquals(5, compileCount)

            // Once succeeded, subsequent unchanged refresh skips again
            val seventh = manager.refreshEnabledLists()
            assertFalse(seventh.engineReloaded)
            assertEquals(5, compileCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** An app update that changes the engine version must not drop the downloaded lists. */
    @Test
    fun filterListManager_recompilesStoredListsOnceWithoutNetworkAfterEngineVersionChange() = runBlocking {
        val tempDir = Files.createTempDirectory("focal-filters-version-test").toFile()
        try {
            val prefs = InMemorySharedPreferences()
            val compiledTexts = mutableListOf<String>()
            var fetchCount = 0
            fun newManager() = AdblockFilterListManager(
                prefs = prefs,
                listsDir = File(tempDir, "lists"),
                datCacheFile = File(tempDir, NativeAdblockController.VERSIONED_CACHE_FILENAME),
                onCompileRules = { text, _ -> compiledTexts.add(text) },
                fetcher = FilterListFetcher { _, _ ->
                    fetchCount++
                    FilterListFetchResponse.Content("||ads.example^\n")
                },
            )

            // Nothing is downloaded yet, so there is nothing to compile
            assertFalse(newManager().recompileCachedListsIfEngineOutdated())

            newManager().refreshEnabledLists()
            val fetchesAfterRefresh = fetchCount
            assertFalse(newManager().recompileCachedListsIfEngineOutdated())
            assertEquals(1, compiledTexts.size)

            // Installations from before the version was recorded, and older versions, compile once
            prefs.edit().remove("compiled_engine_version").apply()
            assertTrue(newManager().recompileCachedListsIfEngineOutdated())
            assertFalse(newManager().recompileCachedListsIfEngineOutdated())
            assertEquals(2, compiledTexts.size)
            assertTrue(compiledTexts.last().contains("||ads.example^"))
            assertEquals(fetchesAfterRefresh, fetchCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun filterListManager_migratesLegacyDisabledEasyListCookieOnceWithoutOverridingOptOut() = runBlocking {
        val tempDir = Files.createTempDirectory("focal-filters-migrate-test").toFile()
        try {
            fun newManager(prefs: android.content.SharedPreferences) = AdblockFilterListManager(
                prefs = prefs,
                listsDir = File(tempDir, "lists"),
                datCacheFile = File(tempDir, NativeAdblockController.VERSIONED_CACHE_FILENAME),
                onCompileRules = { _, _ -> true },
            )

            // A) Legacy persisted entry: disabled and never fetched -> auto-enabled once
            val legacyPrefs = InMemorySharedPreferences()
            legacyPrefs.edit()
                .putString(
                    "lists_v1",
                    "easylist_cookie\tEasyList Cookie\thttps://secure.fanboy.co.nz/fanboy-cookiemonster.txt\t1\t0\t0\t0\t\t",
                )
                .apply()
            val migrated = newManager(legacyPrefs)
            assertTrue(migrated.state.value.lists.first { it.id == "easylist_cookie" }.isEnabled)

            // Turning it off afterwards must persist across reloads
            assertTrue(migrated.setListEnabled("easylist_cookie", false))
            val reloadedAfterOptOut = newManager(legacyPrefs)
            assertFalse(reloadedAfterOptOut.state.value.lists.first { it.id == "easylist_cookie" }.isEnabled)

            // B) Legacy persisted entry: previously fetched, then disabled -> stay disabled
            val optedOutPrefs = InMemorySharedPreferences()
            optedOutPrefs.edit()
                .putString(
                    "lists_v1",
                    "easylist_cookie\tEasyList Cookie\thttps://secure.fanboy.co.nz/fanboy-cookiemonster.txt\t1\t0\t420\t1700000000000\tetag-1\t",
                )
                .apply()
            val preservedOptOut = newManager(optedOutPrefs)
            assertFalse(preservedOptOut.state.value.lists.first { it.id == "easylist_cookie" }.isEnabled)

            // C) Fresh install where user immediately disables EasyList Cookie -> stay disabled on reload
            val freshPrefs = InMemorySharedPreferences()
            val fresh = newManager(freshPrefs)
            assertTrue(fresh.state.value.lists.first { it.id == "easylist_cookie" }.isEnabled)
            assertTrue(fresh.setListEnabled("easylist_cookie", false))
            val freshReloaded = newManager(freshPrefs)
            assertFalse(freshReloaded.state.value.lists.first { it.id == "easylist_cookie" }.isEnabled)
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

    private class InMemorySharedPreferences : android.content.SharedPreferences {
        private val values = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = (values[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (values[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (values[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (values[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (values[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): android.content.SharedPreferences.Editor =
            object : android.content.SharedPreferences.Editor {
                private val staged = LinkedHashMap<String, Any?>()
                private val removals = LinkedHashSet<String>()
                private var clearAll = false

                override fun putString(key: String?, value: String?) = apply { if (key != null) staged[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) =
                    apply { if (key != null) staged[key] = values?.toMutableSet() }

                override fun putInt(key: String?, value: Int) = apply { if (key != null) staged[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) staged[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) staged[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) staged[key] = value }
                override fun remove(key: String?) = apply { if (key != null) removals += key }
                override fun clear() = apply { clearAll = true }
                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (clearAll) values.clear()
                    removals.forEach { values.remove(it) }
                    values.putAll(staged)
                }
            }

        override fun registerOnSharedPreferenceChangeListener(
            listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }
}
