package app.focal.database

import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Locale

class FocalDatabaseSchemaTest {

    @Test
    fun originHiddenSelectorsCodec_emptyBlankAndMalformedInputsReturnEmpty() {
        assertNull(OriginHiddenSelectorsCodec.encode(emptyList()))
        assertNull(OriginHiddenSelectorsCodec.encode(listOf("", "   ", "\t\n")))

        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode(null))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode(""))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode("   "))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode("[]"))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode(" [  ] "))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode("not-json"))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode("[\"unterminated"))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode("[\".ad\",]"))
        assertEquals(emptyList<String>(), OriginHiddenSelectorsCodec.decode("[123]"))
    }

    @Test
    fun originHiddenSelectorsCodec_roundTripsComplexCssSelectorsCleanly() {
        val selectors = listOf(
            ".ad-banner",
            "#cookie-consent-wall",
            """a[href="https://ads.example.com/click?a=1&b=2"]""",
            """section[data-label='promo, "featured"'], div > span:nth-child(2n + 1)""",
            """div[data-path="C:\\temp\\overlay"]""",
            """aside[aria-label="広告 — 关闭"]""",
            "main > article:has(> .sponsored-slot) + aside",
        )

        val encoded = OriginHiddenSelectorsCodec.encode(selectors)
        assertTrue("Encoded JSON array must start with '[' and end with ']'", encoded != null && encoded.startsWith("[") && encoded.endsWith("]"))
        assertEquals(selectors, OriginHiddenSelectorsCodec.decode(encoded))
    }

    @Test
    fun originHiddenSelectorsCodec_trimsDeduplicatesAndHandlesEscapes() {
        val encoded = OriginHiddenSelectorsCodec.encode(
            listOf("  .banner  ", "", ".banner", "   ", "#modal", "#modal"),
        )
        assertEquals(listOf(".banner", "#modal"), OriginHiddenSelectorsCodec.decode(encoded))

        val withControlChars = listOf("div[data-note=\"line1\nline2\tindented\r\"]")
        val encodedControl = OriginHiddenSelectorsCodec.encode(withControlChars)
        assertEquals(withControlChars, OriginHiddenSelectorsCodec.decode(encodedControl))

        val unicodeEscaped = """["div\u0020.promo", "span[title=\"a\/b\"]"]"""
        assertEquals(listOf("div .promo", """span[title="a/b"]"""), OriginHiddenSelectorsCodec.decode(unicodeEscaped))
    }

    @Test
    fun migrations_exposeExpectedVersionStepsAndNonDestructiveDdl() {
        assertEquals(1, FocalDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, FocalDatabase.MIGRATION_1_2.endVersion)
        assertEquals(2, FocalDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, FocalDatabase.MIGRATION_2_3.endVersion)

        val statementsV1ToV2 = captureMigrationSql { FocalDatabase.MIGRATION_1_2.migrate(it) }
        assertEquals(5, statementsV1ToV2.size)
        assertTrue(statementsV1ToV2.all { it.startsWith("ALTER TABLE origin_overrides ADD COLUMN ") })

        val statementsV2ToV3 = captureMigrationSql { FocalDatabase.MIGRATION_2_3.migrate(it) }
        assertTrue(
            "Expected CREATE TABLE for history_entries",
            statementsV2ToV3.any { it.contains("CREATE TABLE IF NOT EXISTS `history_entries`") },
        )
        assertTrue(
            "Expected index on history_entries.visitedAtEpochMs",
            statementsV2ToV3.any {
                it.contains("CREATE INDEX IF NOT EXISTS `index_history_entries_visitedAtEpochMs`") &&
                    it.contains("ON `history_entries` (`visitedAtEpochMs`)")
            },
        )
        assertTrue(
            "Expected unique index on history_entries.url",
            statementsV2ToV3.any {
                it.contains("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entries_url`") &&
                    it.contains("ON `history_entries` (`url`)")
            },
        )
        assertTrue(
            "Expected CREATE TABLE for download_records",
            statementsV2ToV3.any { it.contains("CREATE TABLE IF NOT EXISTS `download_records`") },
        )
        assertTrue(
            "Expected index on download_records.createdAtEpochMs",
            statementsV2ToV3.any {
                it.contains("CREATE INDEX IF NOT EXISTS `index_download_records_createdAtEpochMs`") &&
                    it.contains("ON `download_records` (`createdAtEpochMs`)")
            },
        )
        assertTrue(
            "Expected ALTER TABLE adding hiddenCssSelectorsJson to origin_overrides",
            statementsV2ToV3.any {
                it.trim() == "ALTER TABLE origin_overrides ADD COLUMN hiddenCssSelectorsJson TEXT"
            },
        )
        assertTrue(
            "Migration v2->v3 must remain non-destructive (no DROP TABLE)",
            statementsV2ToV3.none { it.contains("DROP TABLE", ignoreCase = true) },
        )
    }

    @Test
    fun v3Entities_haveExpectedDefaults() {
        val history = HistoryEntryEntity(
            id = "h-1",
            url = "https://arstechnica.com/gadgets/",
            domain = "arstechnica.com",
            title = "Ars Technica",
            visitedAtEpochMs = 1_700_000_000_000L,
        )
        assertEquals(1, history.visitCount)

        val download = DownloadRecordEntity(
            id = "d-1",
            url = "https://example.com/report.pdf",
            fileName = "report.pdf",
            mimeType = null,
            originDomain = "example.com",
            createdAtEpochMs = 1_700_000_000_000L,
        )
        assertEquals(-1L, download.downloadManagerId)
        assertNull(download.mimeType)

        val override = OriginOverrideEntity(
            origin = "example.com",
            updatedAtEpochMs = 1_700_000_000_000L,
        )
        assertEquals("AUTO", override.siteThemeMode)
        assertNull(override.hiddenCssSelectorsJson)

        val space = SpaceEntity(
            id = "reading",
            name = "Reading",
            ambientHex = "#4ADE80",
            sortOrder = 2,
            updatedAtEpochMs = 1_700_000_000_000L,
        )
        assertTrue("SpaceEntity.autoTidyEnabled must default to true", space.autoTidyEnabled)
    }

    @Test
    fun migration4To5_addsAutoTidyEnabledToSpacesNonDestructively() {
        assertEquals(4, FocalDatabase.MIGRATION_4_5.startVersion)
        assertEquals(5, FocalDatabase.MIGRATION_4_5.endVersion)

        val statements = captureMigrationSql { FocalDatabase.MIGRATION_4_5.migrate(it) }
        assertEquals(1, statements.size)
        assertEquals(
            "ALTER TABLE spaces ADD COLUMN autoTidyEnabled INTEGER NOT NULL DEFAULT 1",
            statements.single().trim(),
        )
        assertTrue(
            "MIGRATION_4_5 must remain non-destructive",
            statements.none { it.contains("DROP TABLE", ignoreCase = true) },
        )
    }

    @Test
    fun migration5To6_addsLiveDownloadTrackingColumnsNonDestructively() {
        assertEquals(5, FocalDatabase.MIGRATION_5_6.startVersion)
        assertEquals(6, FocalDatabase.MIGRATION_5_6.endVersion)

        val statements = captureMigrationSql { FocalDatabase.MIGRATION_5_6.migrate(it) }
        assertEquals(5, statements.size)
        assertTrue(statements.all { it.startsWith("ALTER TABLE download_records ADD COLUMN ") })
        assertTrue(statements.any { it.contains("status TEXT NOT NULL DEFAULT 'COMPLETED'") })
        assertTrue(statements.any { it.contains("bytesDownloaded INTEGER NOT NULL DEFAULT 0") })
        assertTrue(statements.any { it.contains("totalBytes INTEGER NOT NULL DEFAULT -1") })
        assertTrue(statements.any { it.contains("localUri TEXT") })
        assertTrue(statements.any { it.contains("failureReason TEXT") })
        assertTrue(
            "MIGRATION_5_6 must remain non-destructive",
            statements.none { it.contains("DROP TABLE", ignoreCase = true) },
        )
    }

    @Test
    fun allMigrations_exposesAllSixOrderedVersionStepsIncludingV6ToV7() {
        assertEquals(6, FocalDatabase.MIGRATION_6_7.startVersion)
        assertEquals(7, FocalDatabase.MIGRATION_6_7.endVersion)

        val steps = FocalDatabase.ALL_MIGRATIONS.map { it.startVersion to it.endVersion }
        assertEquals(
            listOf(1 to 2, 2 to 3, 3 to 4, 4 to 5, 5 to 6, 6 to 7),
            steps,
        )
    }

    @Test
    fun normalizeOriginKey_handlesTrimCaseLocaleAndSingleWwwPrefix() {
        assertEquals("", normalizeOriginKey(null))
        assertEquals("", normalizeOriginKey(""))
        assertEquals("", normalizeOriginKey("   \t\n "))
        assertEquals("", normalizeOriginKey("www."))
        assertEquals("", normalizeOriginKey("  WWW.  "))
        assertEquals("example.com", normalizeOriginKey("  WWW.Example.COM  "))
        assertEquals("www.example.com", normalizeOriginKey("www.www.example.com"))
        assertEquals("mywww.example.com", normalizeOriginKey("mywww.example.com"))
        assertEquals("sub.www.example.com", normalizeOriginKey("sub.www.example.com"))
        assertEquals("news.ycombinator.com", normalizeOriginKey("News.YCombinator.COM"))

        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("istanbul.com", normalizeOriginKey("  WWW.ISTANBUL.COM  "))
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun originOverrideDao_concreteWrappersNormalizeKeysAndGuardBlanks() = runBlocking {
        val observedArgs = mutableListOf<String>()
        val getArgs = mutableListOf<String>()
        val upserted = mutableListOf<OriginOverrideEntity>()
        val deletedArgs = mutableListOf<String>()
        val store = LinkedHashMap<String, OriginOverrideEntity>()

        val dao = object : OriginOverrideDao() {
            override fun observeAllOverrides(): Flow<List<OriginOverrideEntity>> =
                flowOf(store.values.sortedBy { it.origin })

            override suspend fun getAllOverridesOnce(): List<OriginOverrideEntity> =
                store.values.sortedBy { it.origin }

            override fun observeOverrideForOriginRaw(origin: String): Flow<OriginOverrideEntity?> {
                observedArgs += origin
                return flowOf(store[origin])
            }

            override suspend fun getOverrideForOriginRaw(origin: String): OriginOverrideEntity? {
                getArgs += origin
                return store[origin]
            }

            override suspend fun upsertOverrideRaw(overrideEntity: OriginOverrideEntity) {
                upserted += overrideEntity
                store[overrideEntity.origin] = overrideEntity
            }

            override suspend fun deleteOverrideRaw(origin: String) {
                deletedArgs += origin
                store.remove(origin)
            }
        }

        // Blank / bare www. keys must never reach raw SQL methods
        assertNull(dao.observeOverrideForOrigin("").first())
        assertNull(dao.observeOverrideForOrigin("  WWW. ").first())
        assertNull(dao.getOverrideForOrigin("   "))
        assertNull(dao.getOverrideForOrigin("www."))
        dao.upsertOverride(OriginOverrideEntity(origin = "  WWW. ", updatedAtEpochMs = 100L))
        dao.deleteOverride("   ")
        dao.deleteOverride("www.")
        assertTrue(observedArgs.isEmpty())
        assertTrue(getArgs.isEmpty())
        assertTrue(upserted.isEmpty())
        assertTrue(deletedArgs.isEmpty())

        // Mixed-case / www. keys normalize transparently on upsert, get, observe, and delete
        val rawEntity = OriginOverrideEntity(
            origin = "  WWW.Example.COM  ",
            siteThemeMode = "DARK",
            pageZoomPercent = 125,
            updatedAtEpochMs = 1_000L,
        )
        dao.upsertOverride(rawEntity)
        assertEquals(listOf("example.com"), upserted.map { it.origin })

        val fetched = dao.getOverrideForOrigin("EXAMPLE.COM")
        assertNotNull(fetched)
        assertEquals("example.com", fetched!!.origin)
        assertEquals("DARK", fetched.siteThemeMode)
        assertEquals(listOf("example.com"), getArgs)

        val observed = dao.observeOverrideForOrigin("www.example.com").first()
        assertNotNull(observed)
        assertEquals(125, observed!!.pageZoomPercent)
        assertEquals(listOf("example.com"), observedArgs)

        dao.deleteOverride("  WWW.EXAMPLE.COM ")
        assertEquals(listOf("example.com"), deletedArgs)
        assertTrue(dao.getAllOverridesOnce().isEmpty())
    }

    @Test
    fun mergeLegacyV6OriginOverrideRows_mergesCollisionsBreaksTiesAndSkipsDegenerateKeys() {
        fun legacyRow(
            origin: String,
            forceDark: Int = 0,
            zoom: Int = 100,
            desktop: Int = 0,
            updatedAt: Long,
            selectors: String? = null,
            readerThemeId: String? = null,
            readerUseSerif: Int? = null,
            readerFontSizeSp: Int? = null,
            readerLineHeight: Float? = null,
        ) = LegacyV6OriginOverrideRow(
            rawOrigin = origin,
            blockAdsAndTrackers = 1,
            forceDarkWebSurface = forceDark,
            overridePublisherFonts = 0,
            pageZoomPercent = zoom,
            javascriptEnabled = 1,
            desktopSite = desktop,
            autoReaderMode = 0,
            readerThemeId = readerThemeId,
            readerUseSerif = readerUseSerif,
            readerFontSizeSp = readerFontSizeSp,
            readerLineHeight = readerLineHeight,
            updatedAtEpochMs = updatedAt,
            hiddenCssSelectorsJson = selectors,
        )

        val rows = listOf(
            // Degenerate blank / bare www. keys must be skipped
            legacyRow(origin = "", updatedAt = 100L),
            legacyRow(origin = "   ", updatedAt = 100L),
            legacyRow(origin = "  WWW. ", updatedAt = 100L),
            // 3-way collision: newest wins scalar settings; newest-first deduped selector union
            legacyRow(
                origin = "  WWW.News.COM  ",
                forceDark = 0,
                zoom = 90,
                updatedAt = 1_000L,
                selectors = OriginHiddenSelectorsCodec.encode(listOf(".old-only", ".shared")),
            ),
            legacyRow(
                origin = "NEWS.COM",
                forceDark = 1,
                zoom = 130,
                desktop = 1,
                updatedAt = 3_000L,
                selectors = OriginHiddenSelectorsCodec.encode(listOf(".newest", ".shared")),
                readerThemeId = "sepia",
                readerUseSerif = 1,
                readerFontSizeSp = 20,
                readerLineHeight = 1.7f,
            ),
            legacyRow(
                origin = "www.news.com",
                forceDark = 0,
                zoom = 110,
                updatedAt = 2_000L,
                selectors = OriginHiddenSelectorsCodec.encode(listOf(".mid", ".newest")),
            ),
            // Equal-timestamp tie: already-normalized key beats non-normalized key
            legacyRow(
                origin = "www.normtie.example",
                forceDark = 0,
                zoom = 95,
                updatedAt = 5_000L,
                selectors = OriginHiddenSelectorsCodec.encode(listOf(".from-www")),
            ),
            legacyRow(
                origin = "normtie.example",
                forceDark = 1,
                zoom = 140,
                updatedAt = 5_000L,
                selectors = OriginHiddenSelectorsCodec.encode(listOf(".from-norm")),
            ),
            // Malformed JSON + valid sibling keeps valid selectors; sole malformed yields null
            legacyRow(
                origin = "corrupt.example",
                forceDark = 0,
                zoom = 105,
                updatedAt = 2_000L,
                selectors = "[\"unterminated",
            ),
            legacyRow(
                origin = "www.corrupt.example",
                forceDark = 1,
                zoom = 100,
                updatedAt = 1_000L,
                selectors = OriginHiddenSelectorsCodec.encode(listOf(".valid-ad")),
            ),
            legacyRow(
                origin = "sole-corrupt.example",
                forceDark = 0,
                zoom = 100,
                updatedAt = 1_000L,
                selectors = "not-json",
            ),
        )

        val migrated = mergeLegacyV6OriginOverrideRows(rows).associateBy { it.origin }
        assertEquals(setOf("news.com", "normtie.example", "corrupt.example", "sole-corrupt.example"), migrated.keys)

        val news = migrated.getValue("news.com")
        assertEquals("DARK", news.siteThemeMode)
        assertEquals(130, news.pageZoomPercent)
        assertEquals(1, news.desktopSite)
        assertEquals(3_000L, news.updatedAtEpochMs)
        assertEquals("sepia", news.readerThemeId)
        assertEquals(1, news.readerUseSerif)
        assertEquals(20, news.readerFontSizeSp)
        assertEquals(1.7f, news.readerLineHeight)
        assertEquals(
            listOf(".newest", ".shared", ".mid", ".old-only"),
            OriginHiddenSelectorsCodec.decode(news.hiddenCssSelectorsJson),
        )

        val normTie = migrated.getValue("normtie.example")
        assertEquals("DARK", normTie.siteThemeMode)
        assertEquals(140, normTie.pageZoomPercent)
        assertEquals(
            listOf(".from-norm", ".from-www"),
            OriginHiddenSelectorsCodec.decode(normTie.hiddenCssSelectorsJson),
        )

        val corrupt = migrated.getValue("corrupt.example")
        assertEquals("AUTO", corrupt.siteThemeMode)
        assertEquals(105, corrupt.pageZoomPercent)
        assertEquals(listOf(".valid-ad"), OriginHiddenSelectorsCodec.decode(corrupt.hiddenCssSelectorsJson))

        val soleCorrupt = migrated.getValue("sole-corrupt.example")
        assertNull(soleCorrupt.hiddenCssSelectorsJson)
        assertNull(soleCorrupt.readerThemeId)
        assertNull(soleCorrupt.readerUseSerif)
        assertNull(soleCorrupt.readerFontSizeSp)
        assertNull(soleCorrupt.readerLineHeight)

        // Equal-timestamp tie between two non-normalized keys is deterministic across permutations
        val tieA = legacyRow(origin = "TIE.EXAMPLE", forceDark = 1, zoom = 120, updatedAt = 7_000L, selectors = "[\".a\"]")
        val tieB = legacyRow(origin = "www.tie.example", forceDark = 0, zoom = 85, updatedAt = 7_000L, selectors = "[\".b\"]")
        val mergedAB = mergeLegacyV6OriginOverrideRows(listOf(tieA, tieB)).single()
        val mergedBA = mergeLegacyV6OriginOverrideRows(listOf(tieB, tieA)).single()
        assertEquals(mergedAB, mergedBA)
        assertEquals("tie.example", mergedAB.origin)
        assertEquals("DARK", mergedAB.siteThemeMode)
        assertEquals(120, mergedAB.pageZoomPercent)
        assertEquals(listOf(".a", ".b"), OriginHiddenSelectorsCodec.decode(mergedAB.hiddenCssSelectorsJson))
    }

    private fun captureMigrationSql(block: (SupportSQLiteDatabase) -> Unit): List<String> {
        val executed = mutableListOf<String>()
        val proxyDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executed += args[0] as String
            }
            null
        } as SupportSQLiteDatabase
        block(proxyDb)
        return executed
    }
}
