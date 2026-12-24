package app.focal

import android.content.Context
import app.focal.ai.cloud.CloudAiProvider
import app.focal.ai.cloud.CloudAiSettingsStore
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.ai.cloud.FileNameFacts
import app.focal.ai.cloud.resolveActiveTarget
import app.focal.design.FocalBrowserSettings
import app.focal.engine.api.EngineSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class DownloadPlanRequest(
    val proposedName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    /** Empty for a file that the page made itself (`blob:` and `data:`). */
    val url: String,
    val sourceDomain: String,
    val isPrivate: Boolean,
)

/** Decides the name and folder of a download: the user's settings, an optional AI name, then the sheet. */
internal class DownloadPlanner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val queue: DownloadPromptQueue,
    private val settings: () -> FocalBrowserSettings,
    private val aiSettings: () -> CloudAiSettingsStore,
    private val assistant: () -> CloudPageAssistant,
) {
    /** Call on the main thread. Returns `null` when the user cancels. */
    suspend fun plan(request: DownloadPlanRequest, session: EngineSession?): DownloadPlan? {
        val current = settings()
        val original = DownloadNaming.split(request.proposedName)
        val naming = if (current.aiFileNames && !request.isPrivate && session?.isPrivate != true) {
            // Read now: the user can leave the page while the sheet is open.
            val facts = FileNameFacts(
                originalName = original.full,
                mimeType = request.mimeType,
                site = session?.state?.value?.domain ?: request.sourceDomain,
                pageTitle = session?.state?.value?.title,
            )
            scope.async { suggestName(original, facts, request.url, session) }
        } else {
            null
        }
        try {
            val folder = withContext(Dispatchers.IO) { DownloadFolders.resolve(context, current.downloadFolderUri) }
            if (!current.askBeforeSaving) {
                return DownloadPlan(withTimeoutOrNull(SILENT_NAMING_TIMEOUT_MS) { naming?.await() }, folder)
            }
            val prompt = DownloadPrompt(original, request.sizeBytes, request.sourceDomain, folder)
            if (naming != null) {
                prompt.isNaming = true
                scope.launch {
                    prompt.aiName = runCatching { naming.await() }.getOrNull()
                    prompt.isNaming = false
                }
            }
            return queue.ask(prompt)
        } finally {
            naming?.cancel()
        }
    }

    private suspend fun suggestName(
        original: DownloadFileName,
        facts: FileNameFacts,
        url: String,
        session: EngineSession?,
    ): String? = try {
        val linkText = if (session == null) null else withTimeoutOrNull(LINK_TEXT_TIMEOUT_MS) {
            CompletableDeferred<String?>().also { result -> session.describeLink(url) { result.complete(it) } }.await()
        }
        val allFacts = facts.copy(linkText = linkText)
        withContext(Dispatchers.IO) {
            if (!allFacts.describesTheFile) return@withContext null
            val store = aiSettings()
            val target = store.resolveActiveTarget() ?: return@withContext null
            if (target.provider == CloudAiProvider.GEMINI) store.recordGeminiUsage()
            DownloadNaming.fromAiAnswer(original, assistant().suggestFileName(target, allFacts))
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        // No network, no quota, or a bad answer: the original name is always good enough.
        null
    }

    private companion object {
        const val SILENT_NAMING_TIMEOUT_MS = 8_000L
        const val LINK_TEXT_TIMEOUT_MS = 800L
    }
}
