package app.focal

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import app.focal.engine.api.EngineSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Handles one-tap page export actions from Focal's Page Menu & keyboard shortcuts (`Ctrl+P`):
 * - **Save as PDF / Print** via Android's system [PrintManager] + `WebView.createPrintDocumentAdapter`.
 * - **Full-Page Screenshot** stitched off-thread into a lossless PNG in `Pictures/Focal` via MediaStore.
 */
internal object BrowserPageExportManager {

    private val ILLEGAL_FILENAME_CHARS = Regex("""[<>:"/\\|?*\u0000-\u001F\u007F]""")
    private val WHITESPACE_RUN = Regex("""\s+""")

    fun sanitizeExportTitle(rawTitle: String?, defaultName: String = "Focal Page"): String {
        val cleaned = rawTitle
            ?.let { ILLEGAL_FILENAME_CHARS.replace(it, "_") }
            ?.let { WHITESPACE_RUN.replace(it, " ") }
            ?.trim()
            ?.trimStart('.')
            ?.trim('_')
            ?.take(64)
            .orEmpty()
        return cleaned.ifBlank { defaultName }
    }

    /**
     * Launches Android's system Print / Save as PDF dialog for [session].
     * Must be called on the main thread with an [Activity] context.
     */
    fun printOrSavePdf(
        activity: Activity,
        session: EngineSession,
        pageTitle: String?,
    ): Boolean {
        val printManager = activity.getSystemService(PrintManager::class.java) ?: return false
        val jobName = sanitizeExportTitle(pageTitle, defaultName = "Focal Page")
        val adapter = runCatching { session.createPrintAdapter(jobName) }.getOrNull() ?: return false
        return runCatching {
            val attrs = PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.NA_LETTER)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .build()
            printManager.print(jobName, adapter, attrs)
            true
        }.getOrDefault(false)
    }

    /**
     * Encodes [bitmap] as a lossless PNG into `Pictures/Focal` via [MediaStore.Images.Media] on
     * [Dispatchers.IO] and recycles [bitmap] when finished.
     */
    suspend fun saveFullPageScreenshot(
        context: Context,
        bitmap: Bitmap,
        pageTitle: String?,
    ): SavedDownloadFile? = withContext(Dispatchers.IO) {
        try {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@withContext null
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val base = sanitizeExportTitle(pageTitle, defaultName = "Focal_Page")
                .replace(' ', '_')
                .take(40)
            val fileName = "${base}_${timestamp}.png"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Focal")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val insertedUri = runCatching {
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrNull() ?: return@withContext null

            try {
                var writtenBytes = 0L
                val compressed = resolver.openOutputStream(insertedUri, "w")?.use { rawOut ->
                    val countingOut = object : java.io.FilterOutputStream(rawOut) {
                        override fun write(b: Int) {
                            out.write(b)
                            writtenBytes += 1
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            out.write(b, off, len)
                            writtenBytes += len
                        }
                    }
                    val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, countingOut)
                    countingOut.flush()
                    ok
                } ?: false
                if (!compressed) {
                    throw IOException("PNG compression failed")
                }

                resolver.update(
                    insertedUri,
                    ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                    null,
                    null,
                )

                SavedDownloadFile(
                    contentUri = insertedUri.toString(),
                    displayName = fileName,
                    byteCount = writtenBytes,
                )
            } catch (_: Throwable) {
                runCatching { resolver.delete(insertedUri, null, null) }
                null
            }
        } finally {
            runCatching {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }
    }

    fun openSavedImage(context: Context, contentUri: String): Boolean {
        val uri = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/png")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun shareSavedImage(context: Context, contentUri: String, displayName: String) {
        val uri = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(shareIntent, null))
        }
    }
}
