package app.focal

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.OutputStream

/** A file name in two parts, so that a rename can never change the file type. */
internal data class DownloadFileName(val base: String, val extension: String) {
    val full: String get() = base + extension
}

internal object DownloadNaming {
    private const val MAX_BASE_LENGTH = 100
    private val DOUBLE_EXTENSIONS = listOf(".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst")
    private val COLON = Regex("""\s*:\s+""")
    private val EXTENSION = Regex("""\.[A-Za-z0-9]{1,8}$""")

    fun split(fileName: String): DownloadFileName {
        val name = fileName.trim()
        val extension = DOUBLE_EXTENSIONS.firstOrNull { name.endsWith(it, ignoreCase = true) }
            ?.let { name.takeLast(it.length) }
            ?: EXTENSION.find(name)?.value.orEmpty()
        val base = name.dropLast(extension.length)
        return if (base.isBlank()) DownloadFileName(name, "") else DownloadFileName(base, extension)
    }

    /** Returns `null` when nothing usable is left, so the caller keeps the original name. */
    fun withBase(original: DownloadFileName, typedBase: String): String? {
        val base = DownloadFileNameSanitizer.cleanCharacters(typedBase)
            .let { if (original.extension.isEmpty()) it else it.removeSuffixIgnoreCase(original.extension) }
            .take(MAX_BASE_LENGTH)
            .trim()
            .trimEnd('.')
        return if (base.isBlank()) null else base + original.extension
    }

    /** The answer comes from a model that read page text, so only a plain name may pass. */
    fun fromAiAnswer(original: DownloadFileName, answer: String): String? {
        val line = answer.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val name = line.trim('"', '\'', '`', '*').removePrefix("Filename:").removePrefix("File name:")
            .replace(COLON, " ").trim()
        if (name.length !in 2..MAX_BASE_LENGTH || "://" in name) return null
        // "Report.pdf" for an .apk file would look like a document.
        val base = split(name).let { if (it.extension.drop(1).any(Char::isLetter)) it.base else name }
        return withBase(original, base)?.takeUnless { it.equals(original.full, ignoreCase = true) }
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this
}

/** Where a download goes. */
internal sealed interface DownloadFolder {
    val label: String

    /** The public Downloads folder, or a folder inside it. Android's own downloader can write here. */
    data class Downloads(val subPath: String = "") : DownloadFolder {
        override val label: String get() = subPath.substringAfterLast('/').ifEmpty { "Downloads" }
    }

    /** A folder elsewhere, which the user picked in Android's folder picker. */
    data class Tree(val treeUri: String, override val label: String) : DownloadFolder
}

/** Folders that the user picked. Android keeps the list as persisted URI permissions. */
internal object DownloadFolders {
    private const val MAX_REMEMBERED = 4
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    fun fromTree(authority: String?, documentId: String, treeUri: String): DownloadFolder {
        val path = documentId.substringAfter(':', documentId).trim('/')
        if (authority == EXTERNAL_STORAGE_AUTHORITY && documentId.startsWith("primary:")) {
            val root = Environment.DIRECTORY_DOWNLOADS
            if (path == root) return DownloadFolder.Downloads()
            if (path.startsWith("$root/")) return DownloadFolder.Downloads(path.removePrefix("$root/"))
        }
        return DownloadFolder.Tree(treeUri, path.substringAfterLast('/').ifEmpty { "Storage" })
    }

    /** Most recent first, without the default Downloads folder. */
    fun remembered(context: Context): List<Pair<String, DownloadFolder>> =
        runCatching {
            context.contentResolver.persistedUriPermissions
                .filter { it.isWritePermission && DocumentsContract.isTreeUri(it.uri) }
                .sortedByDescending { it.persistedTime }
                .map { it.uri.toString() to parse(it.uri) }
                .filter { it.second != DownloadFolder.Downloads() }
        }.getOrDefault(emptyList())

    /** The saved default folder, or Downloads when it is gone (an SD card that was removed, for example). */
    fun resolve(context: Context, treeUri: String): DownloadFolder {
        if (treeUri.isBlank()) return DownloadFolder.Downloads()
        val folder = remembered(context).firstOrNull { it.first == treeUri }?.second
        return if (folder != null && exists(context, treeUri)) folder else DownloadFolder.Downloads()
    }

    /** Keeps access to a folder from the picker. Returns its URI, or an empty string for Downloads itself. */
    fun remember(context: Context, uri: Uri, keep: String): String {
        val resolver = context.contentResolver
        if (runCatching { resolver.takePersistableUriPermission(uri, ACCESS) }.isFailure) return ""
        remembered(context).map { it.first }
            .filter { it != keep && it != uri.toString() }
            .drop(MAX_REMEMBERED - 1)
            .forEach { old -> runCatching { resolver.releasePersistableUriPermission(Uri.parse(old), ACCESS) } }
        return if (parse(uri) == DownloadFolder.Downloads()) "" else uri.toString()
    }

    private fun parse(uri: Uri): DownloadFolder =
        fromTree(uri.authority, DocumentsContract.getTreeDocumentId(uri), uri.toString())

    private fun exists(context: Context, treeUri: String): Boolean = runCatching {
        val tree = Uri.parse(treeUri)
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver
            .query(document, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } == true
    }.getOrDefault(false)
}

/** Writes into a folder from Android's folder picker. */
internal class DocumentTreeDownloadSink(
    private val context: Context,
    private val treeUri: String,
) : DownloadDestinationSink {
    override fun saveStream(
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Long,
    ): SavedDownloadFile? {
        val resolver = context.contentResolver
        val created = runCatching {
            val tree = Uri.parse(treeUri)
            val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            DocumentsContract.createDocument(resolver, folder, mimeType, fileName)
        }.getOrNull() ?: return null
        return try {
            val written = resolver.openOutputStream(created, "w")?.use { out ->
                writer(out).also { out.flush() }
            } ?: throw IOException("Could not open the chosen folder")
            SavedDownloadFile(
                contentUri = created.toString(),
                displayName = queryDisplayName(context, created) ?: fileName,
                byteCount = written,
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw ce
        } catch (_: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            null
        }
    }
}

internal fun downloadSinkFor(context: Context, folder: DownloadFolder): DownloadDestinationSink = when (folder) {
    is DownloadFolder.Downloads -> AndroidMediaStoreDownloadSink(context, folder.subPath)
    is DownloadFolder.Tree -> DocumentTreeDownloadSink(context, folder.treeUri)
}

internal data class RenamedDownload(val localUri: String, val fileName: String)

internal object DownloadRenamer {
    /** Renames a saved file on disk. [localUri] is the address that Focal stored for it. */
    fun rename(context: Context, localUri: String, newName: String): RenamedDownload? {
        val resolver = context.contentResolver
        return runCatching {
            val uri = Uri.parse(localUri)
            if (uri.authority != MediaStore.AUTHORITY && "document" in uri.pathSegments) {
                val renamed = DocumentsContract.renameDocument(resolver, uri, newName) ?: uri
                return@runCatching RenamedDownload(renamed.toString(), queryDisplayName(context, renamed) ?: newName)
            }
            if (uri.authority != MediaStore.AUTHORITY) return@runCatching null
            val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
            if (resolver.update(uri, values, null, null) <= 0) return@runCatching null
            // Android adds " (1)" when the folder already has a file with this name.
            RenamedDownload(localUri, queryDisplayName(context, uri) ?: newName)
        }.getOrNull()
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull()?.takeIf { it.isNotBlank() }

/** What the user decided for one download. [fileName] is `null` to keep the name from the server. */
internal data class DownloadPlan(val fileName: String?, val folder: DownloadFolder)

@Stable
internal class DownloadPrompt(
    val proposedName: DownloadFileName,
    val sizeBytes: Long,
    val sourceDomain: String,
    val folder: DownloadFolder,
) {
    internal val answer = CompletableDeferred<DownloadPlan?>()

    /** `true` while the AI provider is still working on a name. */
    var isNaming by mutableStateOf(false)
    var aiName by mutableStateOf<String?>(null)
}

/** Shows one "Save File" sheet at a time. Later downloads wait for their turn. */
@Stable
internal class DownloadPromptQueue {
    private val turn = Mutex()
    private var cancelledUpTo = 0L
    private var nextTicket = 0L

    var current by mutableStateOf<DownloadPrompt?>(null)
        private set
    var waitingCount by mutableIntStateOf(0)
        private set

    /** Call on the main thread. Returns `null` when the user cancels. */
    suspend fun ask(prompt: DownloadPrompt): DownloadPlan? {
        val ticket = ++nextTicket
        waitingCount++
        var isWaiting = true
        try {
            return turn.withLock {
                waitingCount--
                isWaiting = false
                if (ticket <= cancelledUpTo) return@withLock null
                current = prompt
                try {
                    prompt.answer.await()
                } finally {
                    current = null
                }
            }
        } finally {
            if (isWaiting) waitingCount--
        }
    }

    fun answer(plan: DownloadPlan?) {
        current?.answer?.complete(plan)
    }

    /** A page can start many downloads at once. This refuses all that have been asked for so far. */
    fun cancelAll() {
        cancelledUpTo = nextTicket
        answer(null)
    }
}
