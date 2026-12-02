package app.focal

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import app.focal.database.DownloadRecordDao
import app.focal.database.DownloadRecordStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Observes Android's system [DownloadManager] for active downloads enqueued by Focal and persists
 * live progress, completion URIs, pause states, and failure reasons into Room (`download_records`).
 *
 * Battery-safe by design: polling runs ONLY while at least one active `DownloadManager` record
 * exists in Room, stopping immediately once all system downloads reach a terminal state.
 */
internal class DownloadProgressMonitor(
    context: Context,
    private val downloadRecordDao: DownloadRecordDao,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private var receiverRegistered = false
    private var pollJob: Job? = null

    private val completeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            scope.launch(Dispatchers.IO) {
                if (completedId >= 0L) {
                    syncDownloadIds(listOf(completedId))
                } else {
                    syncActiveDownloadsOnce()
                }
            }
        }
    }

    fun start() {
        if (!receiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    completeReceiver,
                    IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                receiverRegistered = true
            }
        }
        ensurePollingActive()
    }

    fun notifyDownloadEnqueued() {
        ensurePollingActive()
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(completeReceiver) }
            receiverRegistered = false
        }
    }

    private fun ensurePollingActive() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val stillActive = syncActiveDownloadsOnce()
                if (!stillActive) break
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    internal suspend fun syncActiveDownloadsOnce(): Boolean {
        val activeRecords = runCatching {
            downloadRecordDao.getActiveDownloadManagerRecordsOnce()
        }.getOrDefault(emptyList())
        if (activeRecords.isEmpty()) return false
        val ids = activeRecords.map { it.downloadManagerId }.filter { it >= 0L }
        if (ids.isEmpty()) return false
        return syncDownloadIds(ids)
    }

    private suspend fun syncDownloadIds(downloadManagerIds: List<Long>): Boolean {
        val dm = appContext.getSystemService(DownloadManager::class.java) ?: return false
        val foundIds = HashSet<Long>(downloadManagerIds.size)
        var anyStillActive = false

        val query = DownloadManager.Query().setFilterById(*downloadManagerIds.toLongArray())
        var querySucceeded = false
        runCatching {
            dm.query(query)?.use { cursor ->
                querySucceeded = true
                val idCol = cursor.getColumnIndex(DownloadManager.COLUMN_ID)
                val statusCol = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val reasonCol = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                val downloadedCol = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalCol = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val localUriCol = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)

                while (cursor.moveToNext()) {
                    if (idCol < 0 || statusCol < 0) continue
                    val dmId = cursor.getLong(idCol)
                    foundIds.add(dmId)
                    val dmStatus = cursor.getInt(statusCol)
                    val dmReason = if (reasonCol >= 0) cursor.getInt(reasonCol) else 0
                    val bytesDown = if (downloadedCol >= 0) cursor.getLong(downloadedCol).coerceAtLeast(0L) else 0L
                    val totalBytes = if (totalCol >= 0) cursor.getLong(totalCol) else -1L
                    val localUri = if (localUriCol >= 0) cursor.getString(localUriCol).orEmpty() else ""

                    val (mappedStatus, failureReason) = mapDownloadManagerStatus(dmStatus, dmReason)
                    if (mappedStatus == DownloadRecordStatus.PENDING ||
                        mappedStatus == DownloadRecordStatus.RUNNING ||
                        mappedStatus == DownloadRecordStatus.PAUSED
                    ) {
                        anyStillActive = true
                    }
                    val resolvedUri = if (mappedStatus == DownloadRecordStatus.COMPLETED) {
                        runCatching { dm.getUriForDownloadedFile(dmId)?.toString() }.getOrNull()
                            ?.takeIf { it.isNotBlank() }
                            ?: localUri.takeIf { it.isNotBlank() }
                    } else {
                        localUri.takeIf { it.isNotBlank() }
                    }
                    downloadRecordDao.updateByDownloadManagerId(
                        downloadManagerId = dmId,
                        status = mappedStatus,
                        bytesDownloaded = bytesDown,
                        totalBytes = totalBytes,
                        localUri = resolvedUri,
                        failureReason = failureReason,
                    )
                }
            }
        }

        if (!querySucceeded) {
            // Transient DownloadManager IPC failure: keep polling rather than falsely cancelling active rows
            return true
        }

        // Downloads removed from Android's DownloadManager outside Focal are marked CANCELLED
        for (dmId in downloadManagerIds) {
            if (!foundIds.contains(dmId)) {
                downloadRecordDao.updateByDownloadManagerId(
                    downloadManagerId = dmId,
                    status = DownloadRecordStatus.CANCELLED,
                    bytesDownloaded = 0L,
                    totalBytes = -1L,
                    localUri = null,
                    failureReason = "",
                )
            }
        }
        return anyStillActive
    }

    companion object {
        private const val POLL_INTERVAL_MS = 700L

        internal fun mapDownloadManagerStatus(
            dmStatus: Int,
            dmReason: Int = 0,
        ): Pair<String, String> = when (dmStatus) {
            DownloadManager.STATUS_PENDING -> DownloadRecordStatus.PENDING to ""
            DownloadManager.STATUS_RUNNING -> DownloadRecordStatus.RUNNING to ""
            DownloadManager.STATUS_PAUSED -> DownloadRecordStatus.PAUSED to ""
            DownloadManager.STATUS_SUCCESSFUL -> DownloadRecordStatus.COMPLETED to ""
            DownloadManager.STATUS_FAILED -> DownloadRecordStatus.FAILED to formatFailureReason(dmReason)
            else -> DownloadRecordStatus.FAILED to "Download interrupted"
        }

        internal fun formatFailureReason(dmReason: Int): String = when (dmReason) {
            DownloadManager.ERROR_CANNOT_RESUME -> "Cannot resume"
            DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Storage unavailable"
            DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "File already exists"
            DownloadManager.ERROR_FILE_ERROR -> "Storage write error"
            DownloadManager.ERROR_HTTP_DATA_ERROR -> "Network transfer error"
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage space"
            DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Too many redirects"
            DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Server rejected download"
            in 400..599 -> "Server returned HTTP $dmReason"
            else -> "Download failed"
        }
    }
}
