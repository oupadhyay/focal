package app.focal

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.focal.database.DownloadRecordEntity
import app.focal.database.DownloadRecordStatus
import app.focal.database.FocalDatabase
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** Takes a page's download from the request to the saved file. Used by every window that shows pages. */
internal class DownloadFlow(
    private val context: Context,
    private val scope: CoroutineScope,
    private val planner: DownloadPlanner,
    private val database: () -> FocalDatabase,
    private val asksBeforeSaving: () -> Boolean,
    private val onNotice: (DownloadBannerNotice) -> Unit,
    /** Android's own downloader took over. */
    private val onEnqueued: () -> Unit,
) {
    /** Downloads that Focal itself transfers, by record id. */
    val activeJobs = ConcurrentHashMap<String, Job>()

    /** A failed download that is started again goes to the folder chosen the first time. */
    val folders = ConcurrentHashMap<String, DownloadFolder>()

    fun cancelAll() {
        for ((_, job) in activeJobs) job.cancel()
        activeJobs.clear()
    }

    /** Call on the main thread. [closeEmptyTab] runs on it too, if the tab has nothing else to show. */
    fun start(
        session: EngineSession,
        event: EngineSessionEvent.DownloadRequested,
        isPrivate: Boolean,
        closeEmptyTab: () -> Unit,
    ) {
        val url = event.url.trim()
        val proposedName = BrowserDownloadManager.proposeFileName(event)
        val isInlineData = url.startsWith("data:", ignoreCase = true)
        val showProgress = { name: String -> onNotice(DownloadBannerNotice(fileName = name, isInProgress = true)) }
        if (!isInlineData && !asksBeforeSaving()) showProgress(proposedName)
        val recordId = "dl-${UUID.randomUUID()}"
        val originDomain = runCatching {
            Uri.parse(url).host?.removePrefix("www.").orEmpty()
        }.getOrDefault("")
        // Not earlier than the end: a closed session no longer supplies cookies.
        val closesTab = event.isFromEmptyTab && !isPrivate
        val job = scope.launch(Dispatchers.IO) {
            try {
                val plan = withContext(Dispatchers.Main.immediate) {
                    planner.plan(
                        request = DownloadPlanRequest(
                            proposedName = proposedName,
                            mimeType = event.mimeType,
                            sizeBytes = event.contentLength,
                            url = url.takeUnless { isInlineData }.orEmpty(),
                            sourceDomain = originDomain.ifBlank { session.state.value.domain },
                            isPrivate = isPrivate,
                        ),
                        session = session,
                    ).also { if (it != null && !isInlineData) showProgress(it.fileName ?: proposedName) }
                }
                if (plan == null) {
                    if (closesTab) withContext(Dispatchers.Main.immediate) { closeEmptyTab() }
                    return@launch
                }
                val initialName = plan.fileName ?: proposedName
                folders[recordId] = plan.folder
                val hasSessionCookies = !isInlineData && !session.getCookieHeader(url).isNullOrBlank()
                if (!isPrivate && !isInlineData && hasSessionCookies) {
                    database().downloadRecordDao().upsert(
                        DownloadRecordEntity(
                            id = recordId,
                            url = url,
                            fileName = initialName,
                            mimeType = event.mimeType,
                            originDomain = originDomain,
                            downloadManagerId = -1L,
                            createdAtEpochMs = System.currentTimeMillis(),
                            status = DownloadRecordStatus.RUNNING,
                            bytesDownloaded = 0L,
                            totalBytes = event.contentLength,
                        ),
                    )
                }
                val outcome = BrowserDownloadManager.handleDownloadRequest(
                    context = context,
                    event = event,
                    cookieProvider = { targetUrl -> session.getCookieHeader(targetUrl) },
                    isPrivateSession = isPrivate,
                    plan = plan,
                    recordId = recordId,
                    onProgress = if (!isPrivate && !isInlineData) {
                        { bytesDown, totalBytes ->
                            scope.launch(Dispatchers.IO) {
                                database().downloadRecordDao().updateRunningProgress(
                                    id = recordId,
                                    bytesDownloaded = bytesDown,
                                    totalBytes = totalBytes,
                                )
                            }
                        }
                    } else {
                        null
                    },
                    isCancelled = { !coroutineContext.isActive },
                )
                if (outcome is BrowserDownloadOutcome.Failed && !isPrivate && !isInlineData) {
                    database().downloadRecordDao().upsert(
                        DownloadRecordEntity(
                            id = recordId,
                            url = url,
                            fileName = outcome.fileName.orEmpty().ifBlank { initialName },
                            mimeType = event.mimeType,
                            originDomain = originDomain,
                            downloadManagerId = -1L,
                            createdAtEpochMs = System.currentTimeMillis(),
                            status = DownloadRecordStatus.FAILED,
                            failureReason = outcome.reason,
                        ),
                    )
                }
                report(outcome, isPrivate, initialName)
                if (closesTab && outcome !is BrowserDownloadOutcome.Failed) {
                    withContext(Dispatchers.Main.immediate) { closeEmptyTab() }
                }
            } catch (ce: CancellationException) {
                if (!isPrivate) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        database().downloadRecordDao().updateProgressAndStatus(
                            id = recordId,
                            status = DownloadRecordStatus.CANCELLED,
                            bytesDownloaded = 0L,
                            totalBytes = -1L,
                        )
                    }
                }
                throw ce
            } finally {
                activeJobs.remove(recordId)
            }
        }
        activeJobs[recordId] = job
    }

    /** Saves a file that the page made itself and that is already in a temporary file. */
    fun saveInline(session: EngineSession, event: EngineSessionEvent.InlineDownloadReady, isPrivate: Boolean) {
        scope.launch(Dispatchers.IO) {
            val plan = withContext(Dispatchers.Main.immediate) {
                planner.plan(
                    request = DownloadPlanRequest(
                        proposedName = DownloadFileNameSanitizer.sanitizeAndResolve(
                            preferredName = event.fileName,
                            mimeType = event.mimeType,
                        ),
                        mimeType = event.mimeType,
                        sizeBytes = event.byteCount,
                        url = "",
                        sourceDomain = event.originDomain,
                        isPrivate = isPrivate,
                    ),
                    session = session,
                )
            }
            if (plan == null) {
                runCatching { File(event.tempFilePath).delete() }
                return@launch
            }
            report(
                outcome = BrowserDownloadManager.handleInlineBlobReady(context = context, event = event, plan = plan),
                isPrivate = isPrivate,
                fallbackName = "file",
            )
        }
    }

    private suspend fun report(outcome: BrowserDownloadOutcome, isPrivate: Boolean, fallbackName: String) {
        val notice = when (outcome) {
            is BrowserDownloadOutcome.Started -> {
                if (!isPrivate) {
                    database().downloadRecordDao().upsert(outcome.record)
                    onEnqueued()
                }
                DownloadBannerNotice(fileName = outcome.record.fileName)
            }
            is BrowserDownloadOutcome.Completed -> {
                if (!isPrivate) database().downloadRecordDao().upsert(outcome.record)
                DownloadBannerNotice(
                    fileName = outcome.record.fileName,
                    isCompleted = true,
                    savedRecord = outcome.record,
                )
            }
            is BrowserDownloadOutcome.Failed -> DownloadBannerNotice(
                fileName = outcome.fileName.orEmpty().ifBlank { fallbackName },
                errorMessage = outcome.reason,
            )
        }
        withContext(Dispatchers.Main.immediate) { onNotice(notice) }
    }
}

/** Android's folder picker for downloads. [keepUri] is the default folder, which must stay remembered. */
@Composable
internal fun rememberDownloadFolderPicker(keepUri: () -> String): (onPicked: (treeUri: String) -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<((treeUri: String) -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val onPicked = pending
        pending = null
        if (uri != null && onPicked != null) onPicked(DownloadFolders.remember(context, uri, keep = keepUri()))
    }
    return { onPicked ->
        pending = onPicked
        runCatching { launcher.launch(null) }.onFailure { pending = null }
    }
}

/** The Save File sheet for the download that waits for an answer, if any. */
@Composable
internal fun DownloadPromptHost(
    prompts: DownloadPromptQueue,
    pickFolder: (onPicked: (treeUri: String) -> Unit) -> Unit,
) {
    val prompt = prompts.current ?: return
    val context = LocalContext.current
    val remembered = remember(prompt) { DownloadFolders.remembered(context).map { it.second } }
    DownloadSaveSheet(
        prompt = prompt,
        waitingCount = prompts.waitingCount,
        rememberedFolders = remembered,
        onPickFolder = { onPicked -> pickFolder { onPicked(DownloadFolders.resolve(context, it)) } },
        onAnswer = prompts::answer,
        onCancelAll = prompts::cancelAll,
    )
}
