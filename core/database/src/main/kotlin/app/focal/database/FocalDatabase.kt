package app.focal.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SpaceEntity::class,
        BookmarkEntity::class,
        TabMetadataEntity::class,
        OriginOverrideEntity::class,
        HistoryEntryEntity::class,
        DownloadRecordEntity::class,
    ],
    version = 8,
    exportSchema = false,
)
abstract class FocalDatabase : RoomDatabase() {
    abstract fun spaceDao(): SpaceDao
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun tabMetadataDao(): TabMetadataDao
    abstract fun originOverrideDao(): OriginOverrideDao
    abstract fun historyDao(): HistoryDao
    abstract fun downloadRecordDao(): DownloadRecordDao

    companion object {
        private const val DB_NAME = "focal_browser.db"

        /**
         * Non-destructive migration adding per-domain sticky Reader Mode settings to
         * `origin_overrides` without losing existing spaces, bookmarks, tabs, or overrides.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE origin_overrides ADD COLUMN autoReaderMode INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE origin_overrides ADD COLUMN readerThemeId TEXT",
                )
                db.execSQL(
                    "ALTER TABLE origin_overrides ADD COLUMN readerUseSerif INTEGER",
                )
                db.execSQL(
                    "ALTER TABLE origin_overrides ADD COLUMN readerFontSizeSp INTEGER",
                )
                db.execSQL(
                    "ALTER TABLE origin_overrides ADD COLUMN readerLineHeight REAL",
                )
            }
        }

        /**
         * Non-destructive migration adding browsing history (`history_entries`), download records
         * (`download_records`), and per-origin Element Zapper selectors
         * (`origin_overrides.hiddenCssSelectorsJson`) without losing existing user data.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `history_entries` (
                        `id` TEXT NOT NULL,
                        `url` TEXT NOT NULL,
                        `domain` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `visitedAtEpochMs` INTEGER NOT NULL,
                        `visitCount` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_history_entries_visitedAtEpochMs` ON `history_entries` (`visitedAtEpochMs`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entries_url` ON `history_entries` (`url`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `download_records` (
                        `id` TEXT NOT NULL,
                        `url` TEXT NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `mimeType` TEXT,
                        `originDomain` TEXT NOT NULL,
                        `downloadManagerId` INTEGER NOT NULL,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_download_records_createdAtEpochMs` ON `download_records` (`createdAtEpochMs`)",
                )
                db.execSQL(
                    "ALTER TABLE origin_overrides ADD COLUMN hiddenCssSelectorsJson TEXT",
                )
            }
        }

        /**
         * Non-destructive migration adding composite indices on `tab_metadata` and `bookmarks`
         * to eliminate full-table scans and temp B-tree sorts on active tabs, archived tabs, and
         * quick-search pinned squircles.
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tab_metadata_isArchived_lastActiveEpochMs` ON `tab_metadata` (`isArchived`, `lastActiveEpochMs`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tab_metadata_isArchived_archivedAtEpochMs` ON `tab_metadata` (`isArchived`, `archivedAtEpochMs`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_bookmarks_isPinnedSquircle_sortOrder` ON `bookmarks` (`isPinnedSquircle`, `sortOrder`)",
                )
            }
        }

        /**
         * Non-destructive migration adding per-category (`SpaceEntity.autoTidyEnabled`) opt-out
         * for 24h automatic tab tidying without losing existing spaces, tabs, or bookmarks.
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE spaces ADD COLUMN autoTidyEnabled INTEGER NOT NULL DEFAULT 1",
                )
            }
        }

        /**
         * Non-destructive migration adding live download progress/status tracking columns to
         * `download_records` without losing existing download history.
         */
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE download_records ADD COLUMN status TEXT NOT NULL DEFAULT 'COMPLETED'",
                )
                db.execSQL(
                    "ALTER TABLE download_records ADD COLUMN bytesDownloaded INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE download_records ADD COLUMN totalBytes INTEGER NOT NULL DEFAULT -1",
                )
                db.execSQL(
                    "ALTER TABLE download_records ADD COLUMN localUri TEXT",
                )
                db.execSQL(
                    "ALTER TABLE download_records ADD COLUMN failureReason TEXT",
                )
            }
        }

        /**
         * SQLite 3.28-safe (`minSdk = 29`, no `ALTER TABLE DROP COLUMN`) table-rebuild migration
         * upgrading `origin_overrides` from `forceDarkWebSurface` (`INTEGER`) to tri-state
         * `siteThemeMode` (`TEXT NOT NULL DEFAULT 'AUTO'`) while normalizing legacy mixed-case /
         * `www.` origin keys and merging duplicate rows deterministically.
         */
        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val startedTransaction = !db.inTransaction()
                if (startedTransaction) {
                    db.beginTransaction()
                }
                try {
                    val legacyRows = mutableListOf<LegacyV6OriginOverrideRow>()
                    db.query(
                        """
                        SELECT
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
                            hiddenCssSelectorsJson
                        FROM origin_overrides
                        """.trimIndent(),
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            legacyRows += LegacyV6OriginOverrideRow(
                                rawOrigin = cursor.getString(0),
                                blockAdsAndTrackers = cursor.getInt(1),
                                forceDarkWebSurface = cursor.getInt(2),
                                overridePublisherFonts = cursor.getInt(3),
                                pageZoomPercent = cursor.getInt(4),
                                javascriptEnabled = cursor.getInt(5),
                                desktopSite = cursor.getInt(6),
                                autoReaderMode = cursor.getInt(7),
                                readerThemeId = if (cursor.isNull(8)) null else cursor.getString(8),
                                readerUseSerif = if (cursor.isNull(9)) null else cursor.getInt(9),
                                readerFontSizeSp = if (cursor.isNull(10)) null else cursor.getInt(10),
                                readerLineHeight = if (cursor.isNull(11)) null else cursor.getFloat(11),
                                updatedAtEpochMs = cursor.getLong(12),
                                hiddenCssSelectorsJson = if (cursor.isNull(13)) null else cursor.getString(13),
                            )
                        }
                    }

                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `origin_overrides_new` (
                            `origin` TEXT NOT NULL,
                            `blockAdsAndTrackers` INTEGER NOT NULL,
                            `siteThemeMode` TEXT NOT NULL DEFAULT 'AUTO',
                            `overridePublisherFonts` INTEGER NOT NULL,
                            `pageZoomPercent` INTEGER NOT NULL,
                            `javascriptEnabled` INTEGER NOT NULL,
                            `desktopSite` INTEGER NOT NULL,
                            `autoReaderMode` INTEGER NOT NULL DEFAULT 0,
                            `readerThemeId` TEXT,
                            `readerUseSerif` INTEGER,
                            `readerFontSizeSp` INTEGER,
                            `readerLineHeight` REAL,
                            `updatedAtEpochMs` INTEGER NOT NULL,
                            `hiddenCssSelectorsJson` TEXT,
                            PRIMARY KEY(`origin`)
                        )
                        """.trimIndent(),
                    )

                    val migratedRows = mergeLegacyV6OriginOverrideRows(legacyRows)
                    for (row in migratedRows) {
                        db.execSQL(
                            """
                            INSERT INTO `origin_overrides_new` (
                                `origin`,
                                `blockAdsAndTrackers`,
                                `siteThemeMode`,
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
                                row.origin,
                                row.blockAdsAndTrackers,
                                row.siteThemeMode,
                                row.overridePublisherFonts,
                                row.pageZoomPercent,
                                row.javascriptEnabled,
                                row.desktopSite,
                                row.autoReaderMode,
                                row.readerThemeId,
                                row.readerUseSerif,
                                row.readerFontSizeSp,
                                row.readerLineHeight,
                                row.updatedAtEpochMs,
                                row.hiddenCssSelectorsJson,
                            ),
                        )
                    }

                    db.execSQL("DROP TABLE `origin_overrides`")
                    db.execSQL("ALTER TABLE `origin_overrides_new` RENAME TO `origin_overrides`")

                    if (startedTransaction) {
                        db.setTransactionSuccessful()
                    }
                } finally {
                    if (startedTransaction) {
                        db.endTransaction()
                    }
                }
            }
        }

        /** Adds the return time of snoozed tabs without touching existing tabs. */
        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tab_metadata ADD COLUMN snoozedUntilEpochMs INTEGER")
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
        )

        @Volatile
        private var instance: FocalDatabase? = null

        fun getInstance(context: Context): FocalDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    FocalDatabase::class.java,
                    DB_NAME,
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
        }
    }
}

internal data class LegacyV6OriginOverrideRow(
    val rawOrigin: String,
    val blockAdsAndTrackers: Int,
    val forceDarkWebSurface: Int,
    val overridePublisherFonts: Int,
    val pageZoomPercent: Int,
    val javascriptEnabled: Int,
    val desktopSite: Int,
    val autoReaderMode: Int,
    val readerThemeId: String?,
    val readerUseSerif: Int?,
    val readerFontSizeSp: Int?,
    val readerLineHeight: Float?,
    val updatedAtEpochMs: Long,
    val hiddenCssSelectorsJson: String?,
)

internal data class MigratedV7OriginOverrideRow(
    val origin: String,
    val blockAdsAndTrackers: Int,
    val siteThemeMode: String,
    val overridePublisherFonts: Int,
    val pageZoomPercent: Int,
    val javascriptEnabled: Int,
    val desktopSite: Int,
    val autoReaderMode: Int,
    val readerThemeId: String?,
    val readerUseSerif: Int?,
    val readerFontSizeSp: Int?,
    val readerLineHeight: Float?,
    val updatedAtEpochMs: Long,
    val hiddenCssSelectorsJson: String?,
)

internal fun mergeLegacyV6OriginOverrideRows(
    rows: List<LegacyV6OriginOverrideRow>,
): List<MigratedV7OriginOverrideRow> {
    val grouped = LinkedHashMap<String, MutableList<LegacyV6OriginOverrideRow>>()
    for (row in rows) {
        val normalized = normalizeOriginKey(row.rawOrigin)
        if (normalized.isEmpty()) continue
        grouped.getOrPut(normalized) { mutableListOf() }.add(row)
    }

    val comparator = compareByDescending<LegacyV6OriginOverrideRow> { it.updatedAtEpochMs }
        .thenByDescending { it.rawOrigin == normalizeOriginKey(it.rawOrigin) }
        .thenBy { it.rawOrigin }

    return grouped.map { (normalizedOrigin, groupRows) ->
        val sorted = groupRows.sortedWith(comparator)
        val winner = sorted[0]
        val mergedSelectors = LinkedHashSet<String>()
        for (row in sorted) {
            mergedSelectors.addAll(OriginHiddenSelectorsCodec.decode(row.hiddenCssSelectorsJson))
        }
        MigratedV7OriginOverrideRow(
            origin = normalizedOrigin,
            blockAdsAndTrackers = if (winner.blockAdsAndTrackers != 0) 1 else 0,
            siteThemeMode = if (winner.forceDarkWebSurface != 0) "DARK" else "AUTO",
            overridePublisherFonts = if (winner.overridePublisherFonts != 0) 1 else 0,
            pageZoomPercent = winner.pageZoomPercent,
            javascriptEnabled = if (winner.javascriptEnabled != 0) 1 else 0,
            desktopSite = if (winner.desktopSite != 0) 1 else 0,
            autoReaderMode = if (winner.autoReaderMode != 0) 1 else 0,
            readerThemeId = winner.readerThemeId,
            readerUseSerif = winner.readerUseSerif?.let { if (it != 0) 1 else 0 },
            readerFontSizeSp = winner.readerFontSizeSp,
            readerLineHeight = winner.readerLineHeight,
            updatedAtEpochMs = winner.updatedAtEpochMs,
            hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(mergedSelectors.toList()),
        )
    }
}

object FocalDatabaseDefaults {
    suspend fun seedIfEmpty(db: FocalDatabase, nowEpochMs: Long = System.currentTimeMillis()) {
        if (db.spaceDao().countSpaces() > 0) return

        db.spaceDao().upsertAll(
            listOf(
                SpaceEntity(
                    id = "personal",
                    name = "Personal",
                    ambientHex = "#F4725E",
                    sortOrder = 0,
                    updatedAtEpochMs = nowEpochMs,
                ),
                SpaceEntity(
                    id = "work",
                    name = "Work",
                    ambientHex = "#94A3B8",
                    sortOrder = 1,
                    updatedAtEpochMs = nowEpochMs,
                ),
                SpaceEntity(
                    id = "reading",
                    name = "Reading",
                    ambientHex = "#4ADE80",
                    sortOrder = 2,
                    updatedAtEpochMs = nowEpochMs,
                ),
            ),
        )

        db.bookmarkDao().upsertAll(
            listOf(
                BookmarkEntity(
                    id = "pin-imdb",
                    spaceId = "personal",
                    isPinnedSquircle = true,
                    shortCode = "IM",
                    title = "IMDb",
                    url = "https://www.imdb.com",
                    sortOrder = 0,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-wiki",
                    spaceId = "personal",
                    isPinnedSquircle = true,
                    shortCode = "WI",
                    title = "Wikipedia",
                    url = "https://en.wikipedia.org",
                    sortOrder = 1,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-youtube",
                    spaceId = "personal",
                    isPinnedSquircle = true,
                    shortCode = "YT",
                    title = "Watch",
                    url = "https://m.youtube.com",
                    sortOrder = 2,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-reddit",
                    spaceId = "personal",
                    isPinnedSquircle = true,
                    shortCode = "RD",
                    title = "Reddit",
                    url = "https://www.reddit.com",
                    sortOrder = 3,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-github",
                    spaceId = "work",
                    isPinnedSquircle = true,
                    shortCode = "GH",
                    title = "GitHub",
                    url = "https://github.com",
                    sortOrder = 0,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-android",
                    spaceId = "work",
                    isPinnedSquircle = true,
                    shortCode = "DV",
                    title = "Android",
                    url = "https://developer.android.com",
                    sortOrder = 1,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-docsrs",
                    spaceId = "work",
                    isPinnedSquircle = true,
                    shortCode = "RS",
                    title = "Docs.rs",
                    url = "https://docs.rs",
                    sortOrder = 2,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-hn",
                    spaceId = "reading",
                    isPinnedSquircle = true,
                    shortCode = "HN",
                    title = "HN",
                    url = "https://news.ycombinator.com",
                    sortOrder = 0,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "pin-ars",
                    spaceId = "reading",
                    isPinnedSquircle = true,
                    shortCode = "AR",
                    title = "Ars",
                    url = "https://arstechnica.com",
                    sortOrder = 1,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "folder-watchlist",
                    spaceId = "personal",
                    isFolder = true,
                    title = "Watchlist",
                    subtitle = "Dune Messiah · Severance · Nosferatu",
                    sortOrder = 10,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "folder-shaders",
                    spaceId = "work",
                    isFolder = true,
                    title = "AGSL & 120Hz Shaders",
                    subtitle = "RuntimeShader · RenderEffect · PixelCopy",
                    sortOrder = 10,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
                BookmarkEntity(
                    id = "folder-longform",
                    spaceId = "reading",
                    isFolder = true,
                    title = "Longform Queue",
                    subtitle = "Browser engines · Optical typography",
                    sortOrder = 10,
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
            ),
        )
    }
}
