package app.focal.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.util.UUID

@Dao
interface SpaceDao {
    @Query("SELECT * FROM spaces ORDER BY sortOrder ASC")
    fun observeSpaces(): Flow<List<SpaceEntity>>

    @Query("SELECT * FROM spaces ORDER BY sortOrder ASC")
    suspend fun getAllSpacesOnce(): List<SpaceEntity>

    @Query("SELECT COUNT(*) FROM spaces")
    suspend fun countSpaces(): Int

    @Upsert
    suspend fun upsertSpace(space: SpaceEntity)

    @Upsert
    suspend fun upsertAll(spaces: List<SpaceEntity>)

    @Query("SELECT * FROM spaces WHERE id = :spaceId LIMIT 1")
    suspend fun getSpaceByIdOnce(spaceId: String): SpaceEntity?

    @Query("UPDATE spaces SET autoTidyEnabled = :enabled, updatedAtEpochMs = :nowEpochMs WHERE id = :spaceId")
    suspend fun updateAutoTidyEnabled(spaceId: String, enabled: Boolean, nowEpochMs: Long)

    @Query("UPDATE spaces SET name = :name, ambientHex = :ambientHex, autoTidyEnabled = :autoTidyEnabled, updatedAtEpochMs = :nowEpochMs WHERE id = :spaceId")
    suspend fun updateSpaceDetails(
        spaceId: String,
        name: String,
        ambientHex: String,
        autoTidyEnabled: Boolean,
        nowEpochMs: Long,
    )

    @Query("UPDATE spaces SET sortOrder = :sortOrder, updatedAtEpochMs = :nowEpochMs WHERE id = :spaceId")
    suspend fun updateSortOrder(spaceId: String, sortOrder: Int, nowEpochMs: Long)

    @Query("DELETE FROM spaces WHERE id = :spaceId")
    suspend fun deleteSpace(spaceId: String)

    @Transaction
    suspend fun reorderSpaces(orderedIds: List<String>, nowEpochMs: Long) {
        orderedIds.forEachIndexed { index, spaceId ->
            updateSortOrder(spaceId = spaceId, sortOrder = index, nowEpochMs = nowEpochMs)
        }
    }
}

@Dao
interface BookmarkDao {
    @Query(
        """
        SELECT * FROM bookmarks
        WHERE spaceId = :spaceId AND isPinnedSquircle = 1
        ORDER BY sortOrder ASC
        """,
    )
    fun observePinnedBySpace(spaceId: String): Flow<List<BookmarkEntity>>

    @Query(
        """
        SELECT * FROM bookmarks
        WHERE spaceId = :spaceId AND isPinnedSquircle = 0
        ORDER BY isFolder DESC, sortOrder ASC, updatedAtEpochMs DESC
        """,
    )
    fun observeItemsBySpace(spaceId: String): Flow<List<BookmarkEntity>>

    @Query(
        """
        SELECT * FROM bookmarks
        WHERE isPinnedSquircle = 1 AND url IS NOT NULL
        ORDER BY sortOrder ASC, rowid ASC
        LIMIT :limit
        """,
    )
    fun observeQuickSearchPins(limit: Int = 5): Flow<List<BookmarkEntity>>

    @Query(
        """
        SELECT * FROM bookmarks
        WHERE isPinnedSquircle = 1 AND url IS NOT NULL
        ORDER BY sortOrder ASC, rowid ASC
        LIMIT :limit
        """,
    )
    suspend fun getQuickSearchPinsOnce(limit: Int = 5): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks ORDER BY sortOrder ASC, updatedAtEpochMs DESC")
    fun observeAllBookmarks(): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks")
    suspend fun getAllBookmarksOnce(): List<BookmarkEntity>

    @Upsert
    suspend fun upsertBookmark(bookmark: BookmarkEntity)

    @Upsert
    suspend fun upsertAll(bookmarks: List<BookmarkEntity>)

    @Query("UPDATE bookmarks SET spaceId = :targetSpaceId, updatedAtEpochMs = :nowEpochMs WHERE spaceId = :fromSpaceId")
    suspend fun reassignSpace(fromSpaceId: String, targetSpaceId: String, nowEpochMs: Long)

    @Query("DELETE FROM bookmarks WHERE id = :bookmarkId OR parentFolderId = :bookmarkId")
    suspend fun deleteBookmark(bookmarkId: String)
}

@Dao
interface TabMetadataDao {
    @Query(
        """
        SELECT * FROM tab_metadata
        WHERE spaceId = :spaceId AND isArchived = 0
        ORDER BY lastActiveEpochMs DESC
        """,
    )
    fun observeActiveTabsForSpace(spaceId: String): Flow<List<TabMetadataEntity>>

    @Query(
        """
        SELECT * FROM tab_metadata
        WHERE isArchived = 0
        ORDER BY lastActiveEpochMs DESC
        """,
    )
    fun observeAllActiveTabs(): Flow<List<TabMetadataEntity>>

    @Query(
        """
        SELECT * FROM tab_metadata
        WHERE isArchived = 0
        ORDER BY lastActiveEpochMs DESC
        """,
    )
    suspend fun getAllActiveTabsOnce(): List<TabMetadataEntity>

    @Query("SELECT id FROM tab_metadata WHERE isArchived = 1")
    fun observeArchivedTabIds(): Flow<List<String>>

    @Query(
        """
        SELECT * FROM tab_metadata
        WHERE isArchived = 1
          AND snoozedUntilEpochMs IS NULL
          AND (archivedAtEpochMs IS NULL OR archivedAtEpochMs >= :sinceEpochMs)
        ORDER BY archivedAtEpochMs DESC
        """,
    )
    fun observeArchivedTabs(sinceEpochMs: Long): Flow<List<TabMetadataEntity>>

    /**
     * Finds tabs idle past [cutoffEpochMs] (`now - 24h`) while strictly excluding any tab
     * where `hasUnsentFormDraft == 1` (`true`) or whose category (`spaces.autoTidyEnabled == 0`)
     * has tab tidying turned off.
     */
    @Query(
        """
        SELECT * FROM tab_metadata
        WHERE isArchived = 0
          AND hasUnsentFormDraft = 0
          AND lastActiveEpochMs <= :cutoffEpochMs
          AND spaceId NOT IN (SELECT id FROM spaces WHERE autoTidyEnabled = 0)
        ORDER BY lastActiveEpochMs ASC
        """,
    )
    suspend fun findTabsEligibleForAutoArchive(cutoffEpochMs: Long): List<TabMetadataEntity>

    /**
     * Atomically sweeps idle tabs (`lastActiveEpochMs <= :cutoffEpochMs`) into the 24h Tidied Tray
     * while **never** auto-closing tabs with unsent `<input>/<textarea>/[contenteditable]` drafts
     * (`hasUnsentFormDraft == 0`) or tabs in categories with `autoTidyEnabled == 0`.
     */
    @Query(
        """
        UPDATE tab_metadata
        SET isArchived = 1,
            archivedAtEpochMs = :nowEpochMs
        WHERE isArchived = 0
          AND hasUnsentFormDraft = 0
          AND lastActiveEpochMs <= :cutoffEpochMs
          AND spaceId NOT IN (SELECT id FROM spaces WHERE autoTidyEnabled = 0)
        """,
    )
    suspend fun autoArchiveIdleTabsExcludingDrafts(
        cutoffEpochMs: Long,
        nowEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE tab_metadata
        SET isArchived = 0,
            archivedAtEpochMs = NULL,
            snoozedUntilEpochMs = NULL,
            lastActiveEpochMs = :nowEpochMs
        WHERE id = :tabId
        """,
    )
    suspend fun restoreArchivedTab(tabId: String, nowEpochMs: Long)

    @Query("SELECT * FROM tab_metadata WHERE snoozedUntilEpochMs IS NOT NULL ORDER BY snoozedUntilEpochMs ASC")
    fun observeSnoozedTabs(): Flow<List<TabMetadataEntity>>

    @Query("SELECT MIN(snoozedUntilEpochMs) FROM tab_metadata")
    suspend fun nextSnoozeWakeTime(): Long?

    @Query("SELECT * FROM tab_metadata WHERE snoozedUntilEpochMs <= :nowEpochMs ORDER BY snoozedUntilEpochMs ASC")
    suspend fun findDueSnoozedTabs(nowEpochMs: Long): List<TabMetadataEntity>

    /** Reopens every tab whose snooze has ended. One transaction, so two callers never return the same tab. */
    @Transaction
    suspend fun wakeDueSnoozedTabs(nowEpochMs: Long): List<TabMetadataEntity> {
        val due = findDueSnoozedTabs(nowEpochMs)
        due.forEach { restoreArchivedTab(it.id, nowEpochMs) }
        return due
    }

    @Query(
        """
        UPDATE tab_metadata
        SET hasUnsentFormDraft = :hasUnsentFormDraft
        WHERE id = :tabId
        """,
    )
    suspend fun updateUnsentFormDraft(tabId: String, hasUnsentFormDraft: Boolean)

    @Query(
        """
        UPDATE tab_metadata
        SET lastActiveEpochMs = :nowEpochMs
        WHERE id = :tabId
        """,
    )
    suspend fun touchTab(tabId: String, nowEpochMs: Long)

    @Query(
        """
        UPDATE tab_metadata
        SET lastActiveEpochMs = :nowEpochMs
        WHERE spaceId = :spaceId
          AND isArchived = 0
          AND lastActiveEpochMs < :nowEpochMs
        """,
    )
    suspend fun touchActiveTabsInSpace(spaceId: String, nowEpochMs: Long)

    @Query(
        """
        UPDATE tab_metadata
        SET spaceId = :targetSpaceId,
            lastActiveEpochMs = :nowEpochMs
        WHERE id = :tabId
        """,
    )
    suspend fun moveTabToSpace(tabId: String, targetSpaceId: String, nowEpochMs: Long)

    @Query(
        """
        UPDATE tab_metadata
        SET spaceId = :targetSpaceId
        WHERE spaceId = :fromSpaceId
        """,
    )
    suspend fun reassignSpace(fromSpaceId: String, targetSpaceId: String)

    @Query("SELECT id FROM tab_metadata WHERE isArchived = 1 AND snoozedUntilEpochMs IS NULL")
    suspend fun getArchivedTabIdsOnce(): List<String>

    @Query("DELETE FROM tab_metadata WHERE id = :tabId AND isArchived = 1")
    suspend fun deleteArchivedTab(tabId: String): Int

    @Query("DELETE FROM tab_metadata WHERE isArchived = 1 AND snoozedUntilEpochMs IS NULL")
    suspend fun deleteAllArchivedTabs(): Int

    @Query(
        """
        DELETE FROM tab_metadata
        WHERE isArchived = 1
          AND snoozedUntilEpochMs IS NULL
          AND archivedAtEpochMs IS NOT NULL
          AND archivedAtEpochMs < :olderThanEpochMs
        """,
    )
    suspend fun purgeExpiredArchives(olderThanEpochMs: Long): Int

    @Upsert
    suspend fun upsertTab(tab: TabMetadataEntity)

    @Upsert
    suspend fun upsertAll(tabs: List<TabMetadataEntity>)

    @Query("DELETE FROM tab_metadata WHERE id = :tabId")
    suspend fun deleteTab(tabId: String)
}

@Dao
abstract class OriginOverrideDao {
    @Query("SELECT * FROM origin_overrides ORDER BY origin ASC")
    abstract fun observeAllOverrides(): Flow<List<OriginOverrideEntity>>

    @Query("SELECT * FROM origin_overrides ORDER BY origin ASC")
    abstract suspend fun getAllOverridesOnce(): List<OriginOverrideEntity>

    @Query("SELECT * FROM origin_overrides WHERE origin = :origin LIMIT 1")
    protected abstract fun observeOverrideForOriginRaw(origin: String): Flow<OriginOverrideEntity?>

    @Query("SELECT * FROM origin_overrides WHERE origin = :origin LIMIT 1")
    protected abstract suspend fun getOverrideForOriginRaw(origin: String): OriginOverrideEntity?

    @Upsert
    protected abstract suspend fun upsertOverrideRaw(overrideEntity: OriginOverrideEntity)

    @Query("DELETE FROM origin_overrides WHERE origin = :origin")
    protected abstract suspend fun deleteOverrideRaw(origin: String)

    fun observeOverrideForOrigin(origin: String): Flow<OriginOverrideEntity?> {
        val normalized = normalizeOriginKey(origin)
        if (normalized.isEmpty()) return flowOf(null)
        return observeOverrideForOriginRaw(normalized)
    }

    suspend fun getOverrideForOrigin(origin: String): OriginOverrideEntity? {
        val normalized = normalizeOriginKey(origin)
        if (normalized.isEmpty()) return null
        return getOverrideForOriginRaw(normalized)
    }

    suspend fun upsertOverride(overrideEntity: OriginOverrideEntity) {
        val normalized = normalizeOriginKey(overrideEntity.origin)
        if (normalized.isEmpty()) return
        val normalizedEntity = if (overrideEntity.origin == normalized) {
            overrideEntity
        } else {
            overrideEntity.copy(origin = normalized)
        }
        upsertOverrideRaw(normalizedEntity)
    }

    suspend fun deleteOverride(origin: String) {
        val normalized = normalizeOriginKey(origin)
        if (normalized.isEmpty()) return
        deleteOverrideRaw(normalized)
    }
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history_entries ORDER BY visitedAtEpochMs DESC LIMIT :limit")
    fun observeRecentHistory(limit: Int = 200): Flow<List<HistoryEntryEntity>>

    @Query(
        """
        SELECT * FROM history_entries
        WHERE title LIKE '%' || :escapedQuery || '%' ESCAPE '\'
           OR domain LIKE '%' || :escapedQuery || '%' ESCAPE '\'
           OR url LIKE '%' || :escapedQuery || '%' ESCAPE '\'
        ORDER BY visitedAtEpochMs DESC
        LIMIT :limit
        """,
    )
    fun observeMatchingHistory(
        escapedQuery: String,
        limit: Int = 200,
    ): Flow<List<HistoryEntryEntity>>

    @Query("SELECT * FROM history_entries WHERE url = :url LIMIT 1")
    suspend fun getByUrl(url: String): HistoryEntryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: HistoryEntryEntity)

    /**
     * Atomically records a browsing history visit inside a single SQLite transaction so
     * concurrent navigations to the same URL cannot lose `visitCount` increments or create
     * duplicate-key read/write races.
     */
    @Transaction
    suspend fun recordHistoryVisit(
        url: String,
        domain: String,
        title: String,
        visitedAtEpochMs: Long = System.currentTimeMillis(),
    ) {
        val existing = getByUrl(url)
        val resolvedTitle = title.trim()
            .ifBlank { existing?.title?.takeIf { it.isNotBlank() } ?: domain.ifBlank { url } }
        upsert(
            HistoryEntryEntity(
                id = existing?.id ?: "hist-${UUID.randomUUID()}",
                url = url,
                domain = domain,
                title = resolvedTitle,
                visitedAtEpochMs = visitedAtEpochMs,
                visitCount = (existing?.visitCount ?: 0) + 1,
            ),
        )
    }

    @Query("DELETE FROM history_entries WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM history_entries")
    suspend fun clearAll()
}

@Dao
interface DownloadRecordDao {
    @Query("SELECT * FROM download_records ORDER BY createdAtEpochMs DESC LIMIT :limit")
    fun observeRecentDownloads(limit: Int = 100): Flow<List<DownloadRecordEntity>>

    @Query("SELECT * FROM download_records WHERE id = :id LIMIT 1")
    suspend fun getByIdOnce(id: String): DownloadRecordEntity?

    @Query(
        """
        SELECT * FROM download_records
        WHERE downloadManagerId >= 0
          AND status IN ('PENDING', 'RUNNING', 'PAUSED')
        ORDER BY createdAtEpochMs DESC
        """,
    )
    suspend fun getActiveDownloadManagerRecordsOnce(): List<DownloadRecordEntity>

    @Query(
        """
        UPDATE download_records
        SET status = :status,
            bytesDownloaded = :bytesDownloaded,
            totalBytes = :totalBytes,
            localUri = COALESCE(:localUri, localUri),
            failureReason = :failureReason
        WHERE id = :id
        """,
    )
    suspend fun updateProgressAndStatus(
        id: String,
        status: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        localUri: String? = null,
        failureReason: String? = null,
    )

    @Query(
        """
        UPDATE download_records
        SET bytesDownloaded = :bytesDownloaded,
            totalBytes = :totalBytes
        WHERE id = :id
          AND status IN ('PENDING', 'RUNNING', 'PAUSED')
        """,
    )
    suspend fun updateRunningProgress(
        id: String,
        bytesDownloaded: Long,
        totalBytes: Long,
    )

    @Query(
        """
        UPDATE download_records
        SET status = :status,
            bytesDownloaded = :bytesDownloaded,
            totalBytes = :totalBytes,
            localUri = COALESCE(:localUri, localUri),
            failureReason = :failureReason
        WHERE downloadManagerId = :downloadManagerId
        """,
    )
    suspend fun updateByDownloadManagerId(
        downloadManagerId: Long,
        status: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        localUri: String? = null,
        failureReason: String? = null,
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: DownloadRecordEntity)

    @Query("DELETE FROM download_records WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM download_records")
    suspend fun clearAll()
}

/**
 * Escapes SQLite `LIKE` wildcard characters (`\`, `%`, `_`) so literal user search queries
 * cannot match unintended rows when bound to a `LIKE ... ESCAPE '\'` clause.
 */
fun escapeSqlLikePattern(raw: String): String =
    raw.replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
