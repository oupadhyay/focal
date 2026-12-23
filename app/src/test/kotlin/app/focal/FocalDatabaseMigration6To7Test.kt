package app.focal

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import app.focal.database.FocalDatabase
import app.focal.database.OriginHiddenSelectorsCodec
import app.focal.database.OriginOverrideEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FocalDatabaseMigration6To7Test {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun migrateV6ToV7_realFileBackedRoomMigration_preservesAllTablesNormalizesAndMergesDuplicates() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(tempFolder.root, "focal_v6_full.db")

        seedV6DatabaseFile(dbFile) { sqlite ->
            // Seed non-origin_overrides tables to confirm full preservation across migration
            sqlite.execSQL(
                "INSERT INTO `spaces` (`id`, `name`, `ambientHex`, `sortOrder`, `updatedAtEpochMs`, `autoTidyEnabled`) " +
                    "VALUES ('work', 'Work', '#94A3B8', 1, 1000, 0)",
            )
            sqlite.execSQL(
                "INSERT INTO `bookmarks` (`id`, `spaceId`, `parentFolderId`, `isFolder`, `isPinnedSquircle`, `shortCode`, `title`, `url`, `subtitle`, `sortOrder`, `createdAtEpochMs`, `updatedAtEpochMs`) " +
                    "VALUES ('bm-1', 'work', NULL, 0, 1, 'GH', 'GitHub', 'https://github.com', NULL, 0, 1000, 1000)",
            )
            sqlite.execSQL(
                "INSERT INTO `tab_metadata` (`id`, `spaceId`, `url`, `domain`, `title`, `lastActiveEpochMs`, `createdAtEpochMs`, `hasUnsentFormDraft`, `isArchived`, `archivedAtEpochMs`, `scrollYRatio`, `blockedTrackersCount`) " +
                    "VALUES ('tab-1', 'work', 'https://arstechnica.com/story', 'arstechnica.com', 'Ars Story', 2000, 1000, 1, 0, NULL, 0.25, 7)",
            )
            sqlite.execSQL(
                "INSERT INTO `history_entries` (`id`, `url`, `domain`, `title`, `visitedAtEpochMs`, `visitCount`) " +
                    "VALUES ('hist-1', 'https://arstechnica.com/story', 'arstechnica.com', 'Ars Story', 2000, 3)",
            )
            sqlite.execSQL(
                "INSERT INTO `download_records` (`id`, `url`, `fileName`, `mimeType`, `originDomain`, `downloadManagerId`, `createdAtEpochMs`, `status`, `bytesDownloaded`, `totalBytes`, `localUri`, `failureReason`) " +
                    "VALUES ('dl-1', 'https://example.com/spec.pdf', 'spec.pdf', 'application/pdf', 'example.com', 42, 3000, 'COMPLETED', 1024, 1024, 'content://dl/1', NULL)",
            )

            // 1. Standalone dark row with all nullable columns populated
            insertV6Override(
                sqlite = sqlite,
                origin = "dark.example",
                blockAdsAndTrackers = 0,
                forceDarkWebSurface = 1,
                overridePublisherFonts = 1,
                pageZoomPercent = 125,
                javascriptEnabled = 0,
                desktopSite = 1,
                autoReaderMode = 1,
                readerThemeId = "obsidian",
                readerUseSerif = 1,
                readerFontSizeSp = 21,
                readerLineHeight = 1.75f,
                updatedAtEpochMs = 4_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".sticky-cta")),
            )

            // 2. Standalone auto row with all optional columns NULL
            insertV6Override(
                sqlite = sqlite,
                origin = "plain.example",
                forceDarkWebSurface = 0,
                updatedAtEpochMs = 1_500L,
            )

            // 3. 3-way mixed-case / www. collision with tricky CSS selectors (quotes, backslashes, commas, Unicode)
            val trickySelectorsNewest = listOf(
                """section[data-label='promo, "featured"']""",
                """aside[aria-label="広告 — 关闭"]""",
                ".shared-banner",
            )
            val trickySelectorsMid = listOf(
                """div[data-path="C:\\temp\\overlay"]""",
                ".shared-banner",
            )
            val trickySelectorsOldest = listOf(
                """a[href="https://ads.example.com/click?a=1&b=2"]""",
                """section[data-label='promo, "featured"']""",
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "  WWW.News.COM  ",
                forceDarkWebSurface = 0,
                pageZoomPercent = 90,
                updatedAtEpochMs = 1_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(trickySelectorsOldest),
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "NEWS.COM",
                forceDarkWebSurface = 1,
                pageZoomPercent = 135,
                desktopSite = 1,
                updatedAtEpochMs = 3_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(trickySelectorsNewest),
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "www.news.com",
                forceDarkWebSurface = 0,
                pageZoomPercent = 110,
                updatedAtEpochMs = 2_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(trickySelectorsMid),
            )

            // 4. Equal-timestamp tie: already-normalized key wins over www. variant
            insertV6Override(
                sqlite = sqlite,
                origin = "www.normtie.example",
                forceDarkWebSurface = 0,
                pageZoomPercent = 85,
                updatedAtEpochMs = 5_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".from-www")),
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "normtie.example",
                forceDarkWebSurface = 1,
                pageZoomPercent = 150,
                updatedAtEpochMs = 5_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".from-norm")),
            )

            // 5. Equal-timestamp tie between two non-normalized keys ("TIE.EXAMPLE" vs "www.tie.example")
            insertV6Override(
                sqlite = sqlite,
                origin = "www.tie.example",
                forceDarkWebSurface = 0,
                pageZoomPercent = 95,
                updatedAtEpochMs = 6_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".from-lower-www")),
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "TIE.EXAMPLE",
                forceDarkWebSurface = 1,
                pageZoomPercent = 120,
                updatedAtEpochMs = 6_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".from-upper")),
            )

            // 6. Malformed JSON with valid sibling + sole malformed JSON row
            insertV6Override(
                sqlite = sqlite,
                origin = "corrupt.example",
                forceDarkWebSurface = 0,
                pageZoomPercent = 105,
                updatedAtEpochMs = 2_500L,
                hiddenCssSelectorsJson = "[\"unterminated",
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "www.corrupt.example",
                forceDarkWebSurface = 1,
                pageZoomPercent = 100,
                updatedAtEpochMs = 1_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".valid-ad")),
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "sole-corrupt.example",
                forceDarkWebSurface = 0,
                updatedAtEpochMs = 1_000L,
                hiddenCssSelectorsJson = "not-json",
            )

            // 7. Degenerate blank / bare www. legacy keys skipped safely
            insertV6Override(sqlite = sqlite, origin = "", updatedAtEpochMs = 100L)
            insertV6Override(sqlite = sqlite, origin = "   ", updatedAtEpochMs = 100L)
            insertV6Override(sqlite = sqlite, origin = "www.", updatedAtEpochMs = 100L)
            insertV6Override(sqlite = sqlite, origin = "  WWW. ", updatedAtEpochMs = 100L)
        }

        // Open with real Room builder using production *ALL_MIGRATIONS and NO fallbackToDestructiveMigration()!
        val db = Room.databaseBuilder(context, FocalDatabase::class.java, dbFile.absolutePath)
            .addMigrations(*FocalDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val writable = db.openHelper.writableDatabase

            // Verify user_version is the current version
            writable.query("PRAGMA user_version").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(8, cursor.getInt(0))
            }

            // Verify PRAGMA table_info(origin_overrides) has siteThemeMode with DEFAULT 'AUTO' and no forceDarkWebSurface
            val columns = LinkedHashMap<String, Triple<String, Int, String?>>()
            writable.query("PRAGMA table_info(`origin_overrides`)").use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1)
                    val type = cursor.getString(2)
                    val notNull = cursor.getInt(3)
                    val dflt = if (cursor.isNull(4)) null else cursor.getString(4)
                    columns[name] = Triple(type, notNull, dflt)
                }
            }
            assertEquals(14, columns.size)
            assertFalse("Legacy forceDarkWebSurface column must be removed", columns.containsKey("forceDarkWebSurface"))
            val siteThemeCol = columns["siteThemeMode"]
            assertNotNull("siteThemeMode column must exist", siteThemeCol)
            assertEquals("TEXT", siteThemeCol!!.first)
            assertEquals(1, siteThemeCol.second)
            assertEquals("'AUTO'", siteThemeCol.third)

            // Verify SQL DEFAULT 'AUTO' populates siteThemeMode when omitted in raw INSERT
            writable.execSQL(
                "INSERT INTO `origin_overrides` (`origin`, `blockAdsAndTrackers`, `overridePublisherFonts`, `pageZoomPercent`, `javascriptEnabled`, `desktopSite`, `updatedAtEpochMs`) " +
                    "VALUES ('default.example', 1, 0, 100, 1, 0, 1234)",
            )
            val defaultRow = db.originOverrideDao().getOverrideForOrigin("WWW.Default.EXAMPLE")
            assertNotNull(defaultRow)
            assertEquals("AUTO", defaultRow!!.siteThemeMode)
            assertFalse(defaultRow.autoReaderMode)

            // Verify all migrated rows via DAO
            val allByOrigin = db.originOverrideDao().getAllOverridesOnce().associateBy { it.origin }
            assertEquals(
                setOf(
                    "dark.example",
                    "plain.example",
                    "news.com",
                    "normtie.example",
                    "tie.example",
                    "corrupt.example",
                    "sole-corrupt.example",
                    "default.example",
                ),
                allByOrigin.keys,
            )

            val dark = allByOrigin.getValue("dark.example")
            assertEquals("DARK", dark.siteThemeMode)
            assertFalse(dark.blockAdsAndTrackers)
            assertTrue(dark.overridePublisherFonts)
            assertEquals(125, dark.pageZoomPercent)
            assertFalse(dark.javascriptEnabled)
            assertTrue(dark.desktopSite)
            assertTrue(dark.autoReaderMode)
            assertEquals("obsidian", dark.readerThemeId)
            assertEquals(true, dark.readerUseSerif)
            assertEquals(21, dark.readerFontSizeSp)
            assertEquals(1.75f, dark.readerLineHeight ?: 0f, 0.001f)
            assertEquals(listOf(".sticky-cta"), OriginHiddenSelectorsCodec.decode(dark.hiddenCssSelectorsJson))

            val plain = allByOrigin.getValue("plain.example")
            assertEquals("AUTO", plain.siteThemeMode)
            assertNull(plain.readerThemeId)
            assertNull(plain.readerUseSerif)
            assertNull(plain.readerFontSizeSp)
            assertNull(plain.readerLineHeight)
            assertNull(plain.hiddenCssSelectorsJson)

            val news = db.originOverrideDao().getOverrideForOrigin("  WWW.News.COM  ")
            assertNotNull(news)
            assertEquals("news.com", news!!.origin)
            assertEquals("DARK", news.siteThemeMode)
            assertEquals(135, news.pageZoomPercent)
            assertTrue(news.desktopSite)
            assertEquals(3_000L, news.updatedAtEpochMs)
            assertEquals(
                listOf(
                    """section[data-label='promo, "featured"']""",
                    """aside[aria-label="広告 — 关闭"]""",
                    ".shared-banner",
                    """div[data-path="C:\\temp\\overlay"]""",
                    """a[href="https://ads.example.com/click?a=1&b=2"]""",
                ),
                OriginHiddenSelectorsCodec.decode(news.hiddenCssSelectorsJson),
            )

            val normTie = allByOrigin.getValue("normtie.example")
            assertEquals("DARK", normTie.siteThemeMode)
            assertEquals(150, normTie.pageZoomPercent)
            assertEquals(
                listOf(".from-norm", ".from-www"),
                OriginHiddenSelectorsCodec.decode(normTie.hiddenCssSelectorsJson),
            )

            val tie = allByOrigin.getValue("tie.example")
            assertEquals("DARK", tie.siteThemeMode)
            assertEquals(120, tie.pageZoomPercent)
            assertEquals(
                listOf(".from-upper", ".from-lower-www"),
                OriginHiddenSelectorsCodec.decode(tie.hiddenCssSelectorsJson),
            )

            val corrupt = allByOrigin.getValue("corrupt.example")
            assertEquals("AUTO", corrupt.siteThemeMode)
            assertEquals(105, corrupt.pageZoomPercent)
            assertEquals(listOf(".valid-ad"), OriginHiddenSelectorsCodec.decode(corrupt.hiddenCssSelectorsJson))

            val soleCorrupt = allByOrigin.getValue("sole-corrupt.example")
            assertNull(soleCorrupt.hiddenCssSelectorsJson)

            // Verify DAO write/read/delete normalization round-trip on migrated v7 DB
            db.originOverrideDao().upsertOverride(
                OriginOverrideEntity(
                    origin = "  WWW.Fresh.COM  ",
                    siteThemeMode = "LIGHT",
                    pageZoomPercent = 115,
                    updatedAtEpochMs = 9_000L,
                ),
            )
            val fresh = db.originOverrideDao().observeOverrideForOrigin("FRESH.COM").first()
            assertNotNull(fresh)
            assertEquals("fresh.com", fresh!!.origin)
            assertEquals("LIGHT", fresh.siteThemeMode)
            db.originOverrideDao().deleteOverride("www.fresh.com")
            assertNull(db.originOverrideDao().getOverrideForOrigin("fresh.com"))

            // Verify all 5 other tables survived intact
            assertEquals(1, db.spaceDao().getAllSpacesOnce().size)
            assertEquals("work", db.spaceDao().getSpaceByIdOnce("work")?.id)
            assertEquals(false, db.spaceDao().getSpaceByIdOnce("work")?.autoTidyEnabled)
            assertEquals(1, db.bookmarkDao().getAllBookmarksOnce().size)
            assertEquals("tab-1", db.tabMetadataDao().getAllActiveTabsOnce().single().id)
            assertEquals(null, db.tabMetadataDao().getAllActiveTabsOnce().single().snoozedUntilEpochMs)
            assertEquals("hist-1", db.historyDao().observeRecentHistory().first().single().id)
            assertEquals("dl-1", db.downloadRecordDao().observeRecentDownloads().first().single().id)
        } finally {
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db.close()
        }
    }

    @Test
    fun migrateV6ToV7_emptyOriginOverridesTable_succeedsAndPassesRoomValidation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(tempFolder.root, "focal_v6_empty.db")

        seedV6DatabaseFile(dbFile) { /* intentionally empty origin_overrides */ }

        val db = Room.databaseBuilder(context, FocalDatabase::class.java, dbFile.absolutePath)
            .addMigrations(*FocalDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            writable.query("PRAGMA user_version").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(8, cursor.getInt(0))
            }
            assertTrue(db.originOverrideDao().getAllOverridesOnce().isEmpty())
        } finally {
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db.close()
        }
    }

    @Test
    fun migrateV6ToV7_sqlite328SafetyGuard_usesTableRebuildWithZeroDropColumn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(tempFolder.root, "focal_v6_ddl_guard.db")

        seedV6DatabaseFile(dbFile) { sqlite ->
            insertV6Override(
                sqlite = sqlite,
                origin = "WWW.Guard.Example",
                forceDarkWebSurface = 1,
                pageZoomPercent = 125,
                updatedAtEpochMs = 2_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".a")),
            )
            insertV6Override(
                sqlite = sqlite,
                origin = "guard.example",
                forceDarkWebSurface = 0,
                pageZoomPercent = 100,
                updatedAtEpochMs = 1_000L,
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".b")),
            )
        }

        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbFile.absolutePath)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                },
            )
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        try {
            val realDb = helper.writableDatabase
            val recordingDb = SqlRecordingSupportSQLiteDatabase(realDb)
            assertFalse("Standalone test runs outside active transaction", realDb.inTransaction())

            FocalDatabase.MIGRATION_6_7.migrate(recordingDb)

            assertFalse("MIGRATION_6_7 must close any transaction it started", realDb.inTransaction())
            assertTrue(
                "Expected CREATE TABLE for origin_overrides_new",
                recordingDb.executedSql.any {
                    it.contains("CREATE TABLE", ignoreCase = true) &&
                        it.contains("origin_overrides_new", ignoreCase = true)
                },
            )
            assertTrue(
                "Expected DROP TABLE origin_overrides",
                recordingDb.executedSql.any {
                    it.contains("DROP TABLE", ignoreCase = true) &&
                        it.contains("origin_overrides", ignoreCase = true)
                },
            )
            assertTrue(
                "Expected ALTER TABLE origin_overrides_new RENAME TO origin_overrides",
                recordingDb.executedSql.any {
                    it.contains("ALTER TABLE", ignoreCase = true) &&
                        it.contains("RENAME TO", ignoreCase = true)
                },
            )
            assertTrue(
                "SQLite 3.28 (minSdk=29) does NOT support ALTER TABLE DROP COLUMN",
                recordingDb.executedSql.none { it.contains("DROP COLUMN", ignoreCase = true) },
            )

            // Verify real SQLite data migrated cleanly inside delegate
            realDb.query(
                "SELECT origin, siteThemeMode, pageZoomPercent, hiddenCssSelectorsJson FROM origin_overrides",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("guard.example", cursor.getString(0))
                assertEquals("DARK", cursor.getString(1))
                assertEquals(125, cursor.getInt(2))
                assertEquals(
                    listOf(".a", ".b"),
                    OriginHiddenSelectorsCodec.decode(cursor.getString(3)),
                )
                assertFalse("Duplicate keys must collapse into a single row", cursor.moveToNext())
            }
        } finally {
            helper.close()
        }
    }

    private fun seedV6DatabaseFile(
        file: File,
        seedBlock: (SQLiteDatabase) -> Unit,
    ) {
        val sqlite = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            // Verbatim 19-statement Room v6 DDL baseline (FocalDatabase_Impl.java:48-66)
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `spaces` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `ambientHex` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `autoTidyEnabled` INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(`id`))",
            )
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `bookmarks` (`id` TEXT NOT NULL, `spaceId` TEXT NOT NULL, `parentFolderId` TEXT, `isFolder` INTEGER NOT NULL, `isPinnedSquircle` INTEGER NOT NULL, `shortCode` TEXT, `title` TEXT NOT NULL, `url` TEXT, `subtitle` TEXT, `sortOrder` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_spaceId_sortOrder` ON `bookmarks` (`spaceId`, `sortOrder`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_parentFolderId` ON `bookmarks` (`parentFolderId`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_isPinnedSquircle` ON `bookmarks` (`isPinnedSquircle`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_isPinnedSquircle_sortOrder` ON `bookmarks` (`isPinnedSquircle`, `sortOrder`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `tab_metadata` (`id` TEXT NOT NULL, `spaceId` TEXT NOT NULL, `url` TEXT NOT NULL, `domain` TEXT NOT NULL, `title` TEXT NOT NULL, `lastActiveEpochMs` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `hasUnsentFormDraft` INTEGER NOT NULL, `isArchived` INTEGER NOT NULL, `archivedAtEpochMs` INTEGER, `scrollYRatio` REAL NOT NULL, `blockedTrackersCount` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_tab_metadata_spaceId_isArchived_lastActiveEpochMs` ON `tab_metadata` (`spaceId`, `isArchived`, `lastActiveEpochMs`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_tab_metadata_isArchived_hasUnsentFormDraft_lastActiveEpochMs` ON `tab_metadata` (`isArchived`, `hasUnsentFormDraft`, `lastActiveEpochMs`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_tab_metadata_isArchived_lastActiveEpochMs` ON `tab_metadata` (`isArchived`, `lastActiveEpochMs`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_tab_metadata_isArchived_archivedAtEpochMs` ON `tab_metadata` (`isArchived`, `archivedAtEpochMs`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `origin_overrides` (`origin` TEXT NOT NULL, `blockAdsAndTrackers` INTEGER NOT NULL, `forceDarkWebSurface` INTEGER NOT NULL, `overridePublisherFonts` INTEGER NOT NULL, `pageZoomPercent` INTEGER NOT NULL, `javascriptEnabled` INTEGER NOT NULL, `desktopSite` INTEGER NOT NULL, `autoReaderMode` INTEGER NOT NULL DEFAULT 0, `readerThemeId` TEXT, `readerUseSerif` INTEGER, `readerFontSizeSp` INTEGER, `readerLineHeight` REAL, `updatedAtEpochMs` INTEGER NOT NULL, `hiddenCssSelectorsJson` TEXT, PRIMARY KEY(`origin`))",
            )
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `history_entries` (`id` TEXT NOT NULL, `url` TEXT NOT NULL, `domain` TEXT NOT NULL, `title` TEXT NOT NULL, `visitedAtEpochMs` INTEGER NOT NULL, `visitCount` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_history_entries_visitedAtEpochMs` ON `history_entries` (`visitedAtEpochMs`)")
            sqlite.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entries_url` ON `history_entries` (`url`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `download_records` (`id` TEXT NOT NULL, `url` TEXT NOT NULL, `fileName` TEXT NOT NULL, `mimeType` TEXT, `originDomain` TEXT NOT NULL, `downloadManagerId` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `status` TEXT NOT NULL DEFAULT 'COMPLETED', `bytesDownloaded` INTEGER NOT NULL DEFAULT 0, `totalBytes` INTEGER NOT NULL DEFAULT -1, `localUri` TEXT, `failureReason` TEXT, PRIMARY KEY(`id`))",
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_download_records_createdAtEpochMs` ON `download_records` (`createdAtEpochMs`)")
            sqlite.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            sqlite.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'd7d08210ddcc299bbb4b7ffadccaa7fb')")
            sqlite.execSQL("PRAGMA user_version = 6")

            seedBlock(sqlite)
        } finally {
            sqlite.close()
        }
    }

    private fun insertV6Override(
        sqlite: SQLiteDatabase,
        origin: String,
        blockAdsAndTrackers: Int = 1,
        forceDarkWebSurface: Int = 0,
        overridePublisherFonts: Int = 0,
        pageZoomPercent: Int = 100,
        javascriptEnabled: Int = 1,
        desktopSite: Int = 0,
        autoReaderMode: Int = 0,
        readerThemeId: String? = null,
        readerUseSerif: Int? = null,
        readerFontSizeSp: Int? = null,
        readerLineHeight: Float? = null,
        updatedAtEpochMs: Long,
        hiddenCssSelectorsJson: String? = null,
    ) {
        sqlite.execSQL(
            """
            INSERT INTO `origin_overrides` (
                `origin`,
                `blockAdsAndTrackers`,
                `forceDarkWebSurface`,
                `overridePublisherFonts`,
                `pageZoomPercent`,
                `javascriptEnabled`,
                `desktopSite`,
                `autoReaderMode`,
                `readerThemeId`,
                `readerUseSerif`,
                `readerFontSizeSp`,
                `readerLineHeight`,
                `updatedAtEpochMs`,
                `hiddenCssSelectorsJson`
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any?>(
                origin,
                blockAdsAndTrackers,
                forceDarkWebSurface,
                overridePublisherFonts,
                pageZoomPercent,
                javascriptEnabled,
                desktopSite,
                autoReaderMode,
                readerThemeId,
                readerUseSerif,
                readerFontSizeSp,
                readerLineHeight,
                updatedAtEpochMs,
                hiddenCssSelectorsJson,
            ),
        )
    }

    private class SqlRecordingSupportSQLiteDatabase(
        private val delegate: SupportSQLiteDatabase,
    ) : SupportSQLiteDatabase by delegate {
        val executedSql = mutableListOf<String>()

        override fun execSQL(sql: String) {
            executedSql += sql
            delegate.execSQL(sql)
        }

        override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
            executedSql += sql
            delegate.execSQL(sql, bindArgs)
        }

        override fun compileStatement(sql: String): SupportSQLiteStatement {
            executedSql += sql
            return delegate.compileStatement(sql)
        }
    }
}
