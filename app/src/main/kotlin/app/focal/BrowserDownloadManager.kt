package app.focal

import android.app.DownloadManager
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.URLUtil
import app.focal.database.DownloadRecordEntity
import app.focal.database.DownloadRecordStatus
import app.focal.engine.api.EngineSessionEvent
import kotlinx.coroutines.CancellationException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.UUID

internal sealed interface BrowserDownloadOutcome {
    data class Started(val record: DownloadRecordEntity) : BrowserDownloadOutcome
    data class Completed(val record: DownloadRecordEntity) : BrowserDownloadOutcome
    data class Failed(val fileName: String?, val reason: String) : BrowserDownloadOutcome
}

internal data class SavedDownloadFile(
    val contentUri: String,
    val displayName: String,
    val byteCount: Long,
)

internal fun interface DownloadDestinationSink {
    fun saveStream(
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Long,
    ): SavedDownloadFile?
}

internal class AndroidMediaStoreDownloadSink(
    private val context: Context,
    private val subPath: String = "",
) : DownloadDestinationSink {
    override fun saveStream(
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Long,
    ): SavedDownloadFile? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                if (subPath.isEmpty()) Environment.DIRECTORY_DOWNLOADS else "${Environment.DIRECTORY_DOWNLOADS}/$subPath",
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val insertedUri = runCatching {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return null

        return try {
            val written = resolver.openOutputStream(insertedUri, "w")?.use { out ->
                writer(out).also { out.flush() }
            } ?: throw IOException("Could not open MediaStore output stream")

            val completeValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(insertedUri, completeValues, null, null)

            val actualDisplayName = runCatching {
                resolver.query(
                    insertedUri,
                    arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: fileName

            SavedDownloadFile(
                contentUri = insertedUri.toString(),
                displayName = actualDisplayName,
                byteCount = written,
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            runCatching { resolver.delete(insertedUri, null, null) }
            throw ce
        } catch (_: Throwable) {
            runCatching { resolver.delete(insertedUri, null, null) }
            null
        }
    }
}

/**
 * Pure-Kotlin RFC 2397 `data:` URI decoder supporting base64 (including whitespace/URL-escaped
 * newlines emitted by portals) and percent-encoded payloads with strict memory-cap enforcement.
 */
internal object DataUriDownloadParser {
    const val DEFAULT_MAX_BYTES: Int = 64 * 1024 * 1024

    data class ParsedDataUri(
        val mimeType: String?,
        val bytes: ByteArray,
    )

    fun parse(rawUrl: String, maxBytes: Int = DEFAULT_MAX_BYTES): ParsedDataUri? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("data:", ignoreCase = true)) return null
        val commaIdx = trimmed.indexOf(',')
        if (commaIdx < 5) return null

        val meta = trimmed.substring(5, commaIdx)
        val metaParts = meta.split(';')
        val rawMime = metaParts.firstOrNull()?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val isBase64 = metaParts.drop(1).any { it.trim().equals("base64", ignoreCase = true) }
        val payload = trimmed.substring(commaIdx + 1)

        val bytes = if (isBase64) {
            decodeBase64Payload(payload, maxBytes) ?: return null
        } else {
            decodePercentEncodedPayload(payload, maxBytes) ?: return null
        }
        return ParsedDataUri(mimeType = rawMime, bytes = bytes)
    }

    private fun decodeBase64Payload(payload: String, maxBytes: Int): ByteArray? {
        // Strip percent-encoded whitespace (%20, %0A, %0D) and literal whitespace cleanly.
        val cleaned = StringBuilder(payload.length)
        var i = 0
        while (i < payload.length) {
            val ch = payload[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (ch == '%' && i + 2 < payload.length) {
                val hex = payload.substring(i + 1, i + 3)
                if (hex.equals("20", true) || hex.equals("0A", true) || hex.equals("0D", true) || hex.equals("09", true)) {
                    i += 3
                    continue
                }
            }
            cleaned.append(ch)
            i++
        }
        val b64 = cleaned.toString()
        if (b64.isEmpty()) return ByteArray(0)
        val estimatedBytes = (b64.length.toLong() * 3L) / 4L
        if (estimatedBytes > maxBytes.toLong() + 3L) return null
        val decoded = try {
            Base64.getMimeDecoder().decode(b64)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.size > maxBytes) return null
        return decoded
    }

    private fun decodePercentEncodedPayload(payload: String, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(payload.length, 64 * 1024))
        var i = 0
        while (i < payload.length) {
            val ch = payload[i]
            if (ch == '%' && i + 2 < payload.length) {
                val hi = Character.digit(payload[i + 1], 16)
                val lo = Character.digit(payload[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    if (out.size() > maxBytes) return null
                    i += 3
                    continue
                }
            }
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(utf8)
            if (out.size() > maxBytes) return null
            i++
        }
        return out.toByteArray()
    }
}

/**
 * Sniffs leading magic bytes so password-protected PDFs (which still start with `%PDF-`), images,
 * and archives receive accurate MIME types and extensions even when servers/blobs send
 * `application/octet-stream` or empty types.
 */
internal object MagicByteMimeSniffer {
    fun sniff(bytes: ByteArray, length: Int = bytes.size): String? {
        val len = minOf(bytes.size, length)
        if (len >= 5 &&
            bytes[0] == 0x25.toByte() && // %
            bytes[1] == 0x50.toByte() && // P
            bytes[2] == 0x44.toByte() && // D
            bytes[3] == 0x46.toByte() && // F
            bytes[4] == 0x2D.toByte()    // -
        ) {
            return "application/pdf"
        }
        if (len >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (len >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (len >= 6 &&
            bytes[0] == 0x47.toByte() && // G
            bytes[1] == 0x49.toByte() && // I
            bytes[2] == 0x46.toByte() && // F
            bytes[3] == 0x38.toByte() && // 8
            (bytes[4] == 0x37.toByte() || bytes[4] == 0x39.toByte()) &&
            bytes[5] == 0x61.toByte()    // a
        ) {
            return "image/gif"
        }
        if (len >= 12 &&
            bytes[0] == 0x52.toByte() && // R
            bytes[1] == 0x49.toByte() && // I
            bytes[2] == 0x46.toByte() && // F
            bytes[3] == 0x46.toByte() && // F
            bytes[8] == 0x57.toByte() && // W
            bytes[9] == 0x45.toByte() && // E
            bytes[10] == 0x42.toByte() && // B
            bytes[11] == 0x50.toByte()    // P
        ) {
            return "image/webp"
        }
        if (len >= 2 &&
            bytes[0] == 0x1F.toByte() &&
            bytes[1] == 0x8B.toByte()
        ) {
            return "application/gzip"
        }
        if (len >= 4 &&
            bytes[0] == 0x50.toByte() && // P
            bytes[1] == 0x4B.toByte() && // K
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
        ) {
            return "application/zip"
        }
        return null
    }

    fun extensionForMime(mimeType: String?): String? {
        val clean = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
        return when (clean) {
            "application/pdf" -> ".pdf"
            "application/vnd.android.package-archive" -> ".apk"
            "application/zip", "application/x-zip-compressed" -> ".zip"
            "application/gzip", "application/x-gzip" -> ".gz"
            "application/json" -> ".json"
            "text/csv" -> ".csv"
            "text/plain" -> ".txt"
            "text/calendar" -> ".ics"
            "image/png" -> ".png"
            "image/jpeg", "image/jpg" -> ".jpg"
            "image/webp" -> ".webp"
            "image/gif" -> ".gif"
            "image/avif" -> ".avif"
            "image/svg+xml" -> ".svg"
            "audio/mpeg" -> ".mp3"
            "video/mp4" -> ".mp4"
            "video/webm" -> ".webm"
            else -> null
        }
    }

    /**
     * Guards against saving an HTML login/error page as a corrupted `.pdf` when an authenticated
     * download session expired or rejected a `GET` replay.
     */
    fun isUnexpectedHtmlForExpectedPdf(
        expectedMime: String?,
        expectedFileName: String?,
        responseMime: String?,
        firstBytes: ByteArray,
        firstLen: Int,
    ): Boolean {
        val expectsPdf = expectedMime?.substringBefore(';')?.trim().equals("application/pdf", ignoreCase = true) ||
            expectedFileName?.trim()?.endsWith(".pdf", ignoreCase = true) == true
        if (!expectsPdf) return false
        val respClean = responseMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (respClean != "text/html" && respClean != "application/xhtml+xml") return false
        return sniff(firstBytes, firstLen) != "application/pdf"
    }
}

internal object DownloadFileNameSanitizer {
    private val ILLEGAL_CHARS = Regex("""[<>:"/\\|?*\u0000-\u001F\u007F]""")
    private val WHITESPACE_RUN = Regex("""\s+""")

    // Invisible direction marks can make "exe.fdp" read as "pdf.exe" and the other way around.
    private val DIRECTION_MARKS = Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069]")

    fun cleanCharacters(name: String): String = name
        .let { DIRECTION_MARKS.replace(it, "") }
        .let { ILLEGAL_CHARS.replace(it, "_") }
        .let { WHITESPACE_RUN.replace(it, " ") }
        .trim()
        .trimStart('.')

    fun sanitizeAndResolve(
        preferredName: String?,
        mimeType: String?,
        defaultBaseName: String = "download",
    ): String {
        val raw = preferredName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.let(::cleanCharacters)
            .orEmpty()

        val expectedExt = MagicByteMimeSniffer.extensionForMime(mimeType)
        var candidate = raw.ifBlank {
            if (expectedExt == ".pdf") "document.pdf" else defaultBaseName
        }

        if (candidate.endsWith(".bin", ignoreCase = true) && expectedExt != null) {
            val stripped = candidate.dropLast(4)
            candidate = if (stripped.endsWith(expectedExt, ignoreCase = true)) {
                stripped
            } else {
                "$stripped$expectedExt"
            }
        } else if (expectedExt != null && !candidate.endsWith(expectedExt, ignoreCase = true)) {
            val lastDot = candidate.lastIndexOf('.')
            val hasKnownExtension = lastDot > 0 && (candidate.length - lastDot) in 2..6
            if (!hasKnownExtension || (expectedExt == ".pdf" && candidate.endsWith(".bin", ignoreCase = true))) {
                candidate = "$candidate$expectedExt"
            }
        }

        if (candidate.length > 120) {
            val dot = candidate.lastIndexOf('.')
            candidate = if (dot > 0 && candidate.length - dot <= 8) {
                val ext = candidate.substring(dot)
                candidate.substring(0, 120 - ext.length) + ext
            } else {
                candidate.substring(0, 120)
            }
        }
        return candidate
    }
}

internal object StrictOriginRefererPolicy {
    /**
     * Computes `strict-origin-when-cross-origin` Referer header so authenticated portals that
     * validate `Referer` succeed without leaking paths cross-origin or downgrading HTTPS -> HTTP.
     */
    fun computeReferer(refererUrl: String?, targetUrl: String): String? {
        if (refererUrl.isNullOrBlank()) return null
        val ref = runCatching { URI(refererUrl.trim()) }.getOrNull() ?: return null
        val tgt = runCatching { URI(targetUrl.trim()) }.getOrNull() ?: return null
        val refScheme = ref.scheme?.lowercase(Locale.ROOT) ?: return null
        val tgtScheme = tgt.scheme?.lowercase(Locale.ROOT) ?: return null
        if ((refScheme != "http" && refScheme != "https") || (tgtScheme != "http" && tgtScheme != "https")) {
            return null
        }
        if (refScheme == "https" && tgtScheme == "http") {
            return null
        }
        val refHost = ref.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        val tgtHost = tgt.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        val refPort = effectivePort(refScheme, ref.port)
        val tgtPort = effectivePort(tgtScheme, tgt.port)
        return if (refScheme == tgtScheme && refHost == tgtHost && refPort == tgtPort) {
            refererUrl.trim().substringBefore('#')
        } else {
            val defaultPort = (refScheme == "https" && refPort == 443) || (refScheme == "http" && refPort == 80)
            if (defaultPort) "$refScheme://$refHost/" else "$refScheme://$refHost:$refPort/"
        }
    }

    private fun effectivePort(scheme: String, port: Int): Int = when {
        port > 0 -> port
        scheme == "https" -> 443
        else -> 80
    }
}

/**
 * Chrome-grade browser download pipeline supporting:
 * 1. `blob:` downloads streamed out of WebView (e.g., UIDAI myAadhaar encrypted PDFs, React/Angular SPAs).
 * 2. `data:` URI downloads (base64 & percent-encoded PDFs/images/documents).
 * 3. Cookie-authenticated HTTP(S) downloads via manual per-hop redirect handling (fetching fresh
 *    cookies per hop from the active tab's CookieManager so cookies NEVER leak cross-origin,
 *    preserving Security P1-1 and Private Aperture `◎` isolation).
 * 4. Public unauthenticated HTTP(S) downloads via Android `DownloadManager` with automatic
 *    `MediaStore.Downloads` fallback.
 */
internal object BrowserDownloadManager {
    private const val MAX_HTTP_REDIRECTS = 10
    private const val MAX_IN_APP_HTTP_BYTES = 512L * 1024L * 1024L
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 30_000

    private val GENERIC_MIMES = setOf(
        "",
        "application/octet-stream",
        "binary/octet-stream",
        "application/unknown",
        "*/*",
    )

    fun handleDownloadRequest(
        context: Context,
        event: EngineSessionEvent.DownloadRequested,
        cookieProvider: (String) -> String?,
        isPrivateSession: Boolean,
        plan: DownloadPlan = DownloadPlan(fileName = null, folder = DownloadFolder.Downloads()),
        sink: DownloadDestinationSink = downloadSinkFor(context, plan.folder),
        recordId: String = "dl-${UUID.randomUUID()}",
        onProgress: ((bytesDownloaded: Long, totalBytes: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
    ): BrowserDownloadOutcome {
        val rawUrl = event.url.trim()
        if (rawUrl.startsWith("data:", ignoreCase = true)) {
            return saveDataUriDownload(event = event, sink = sink, recordId = recordId, chosenName = plan.fileName)
        }
        if (!rawUrl.startsWith("https://", ignoreCase = true) && !rawUrl.startsWith("http://", ignoreCase = true)) {
            return BrowserDownloadOutcome.Failed(event.suggestedFileName, "Unsupported download URL")
        }

        val hasCookies = !cookieProvider(rawUrl).isNullOrBlank()
        // Use in-app cookie-aware MediaStore downloader when:
        // - Private Aperture is active (never write private URLs into Android's global DownloadManager DB), OR
        // - The target host has session cookies (authenticated bank/govt/portal PDFs that fail without cookies), OR
        // - The user picked a folder outside Downloads, where DownloadManager cannot write.
        val publicFolder = plan.folder as? DownloadFolder.Downloads
        if (isPrivateSession || hasCookies || publicFolder == null) {
            return downloadHttpToMediaStore(
                event = event,
                cookieProvider = cookieProvider,
                sink = sink,
                recordId = recordId,
                onProgress = onProgress,
                isCancelled = isCancelled,
                chosenName = plan.fileName,
            )
        }

        // Public unauthenticated downloads in normal sessions use system DownloadManager for
        // background system notifications, falling back to MediaStore if DownloadManager fails.
        val systemStarted = enqueueSystemDownloadManager(
            context = context,
            event = event,
            isPrivateSession = false,
            recordId = recordId,
            chosenName = plan.fileName,
            subPath = publicFolder.subPath,
        )
        if (systemStarted != null) {
            return BrowserDownloadOutcome.Started(systemStarted)
        }
        return downloadHttpToMediaStore(
            event = event,
            cookieProvider = cookieProvider,
            sink = sink,
            recordId = recordId,
            onProgress = onProgress,
            isCancelled = isCancelled,
            chosenName = plan.fileName,
        )
    }

    /** The name a download gets when nobody changes it, as far as it is known before the transfer. */
    fun proposeFileName(event: EngineSessionEvent.DownloadRequested): String {
        val dispositionName = FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(
            event.contentDisposition,
        )
        val name = event.suggestedFileName?.takeIf { it.isNotBlank() }
            ?: if (event.url.trim().startsWith("data:", ignoreCase = true)) dispositionName else guessHttpFileName(event)
        return DownloadFileNameSanitizer.sanitizeAndResolve(preferredName = name, mimeType = event.mimeType)
    }

    private fun guessHttpFileName(event: EngineSessionEvent.DownloadRequested): String {
        val rawUrl = event.url.trim()
        val dispositionFileName = FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(
            event.contentDisposition,
        )
        val initialMime = FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
            url = rawUrl,
            fileNameHint = dispositionFileName,
            serverMimeType = event.mimeType,
        )
        val guessedName = URLUtil.guessFileName(
            rawUrl,
            event.contentDisposition?.takeIf { it.isNotBlank() },
            initialMime?.takeIf { it.isNotBlank() },
        )
        return FocalExternalIntentAndDownloadMath.preserveKnownFileExtension(
            url = rawUrl,
            guessedFileName = guessedName,
            contentDispositionFileName = dispositionFileName,
        )
    }

    fun cancelSystemDownload(context: Context, downloadManagerId: Long): Boolean {
        if (downloadManagerId < 0L) return false
        val dm = context.getSystemService(DownloadManager::class.java) ?: return false
        return runCatching { dm.remove(downloadManagerId) > 0 }.getOrDefault(false)
    }

    fun handleInlineBlobReady(
        context: Context,
        event: EngineSessionEvent.InlineDownloadReady,
        plan: DownloadPlan = DownloadPlan(fileName = null, folder = DownloadFolder.Downloads()),
        sink: DownloadDestinationSink = downloadSinkFor(context, plan.folder),
    ): BrowserDownloadOutcome = handleInlineBlobReady(event = event, sink = sink, chosenName = plan.fileName)

    internal fun handleInlineBlobReady(
        event: EngineSessionEvent.InlineDownloadReady,
        sink: DownloadDestinationSink,
        chosenName: String? = null,
    ): BrowserDownloadOutcome {
        val tempFile = File(event.tempFilePath)
        try {
            if (!tempFile.exists() || !tempFile.isFile) {
                return BrowserDownloadOutcome.Failed(event.fileName, "Temporary download missing")
            }
            val header = ByteArray(32)
            val headerLen = FileInputStream(tempFile).use { input ->
                input.read(header).coerceAtLeast(0)
            }
            val sniffedMime = MagicByteMimeSniffer.sniff(header, headerLen)
            val effectiveMime = resolveEffectiveMime(
                url = "",
                fileNameHint = event.fileName,
                serverMimeType = event.mimeType,
                sniffedMimeType = sniffedMime,
            )
            val finalFileName = DownloadFileNameSanitizer.sanitizeAndResolve(
                preferredName = chosenName ?: event.fileName,
                mimeType = effectiveMime,
            )

            val saved = sink.saveStream(finalFileName, effectiveMime) { output ->
                FileInputStream(tempFile).use { input ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        total += read
                    }
                    total
                }
            } ?: return BrowserDownloadOutcome.Failed(finalFileName, "Could not save file to Downloads")

            return BrowserDownloadOutcome.Completed(
                DownloadRecordEntity(
                    id = "dl-${UUID.randomUUID()}",
                    url = saved.contentUri,
                    fileName = saved.displayName,
                    mimeType = effectiveMime,
                    originDomain = event.originDomain,
                    downloadManagerId = -1L,
                    createdAtEpochMs = System.currentTimeMillis(),
                    status = DownloadRecordStatus.COMPLETED,
                    bytesDownloaded = saved.byteCount,
                    totalBytes = saved.byteCount,
                    localUri = saved.contentUri,
                ),
            )
        } catch (_: Throwable) {
            return BrowserDownloadOutcome.Failed(event.fileName, "Could not save downloaded file")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    internal fun saveDataUriDownload(
        event: EngineSessionEvent.DownloadRequested,
        sink: DownloadDestinationSink,
        recordId: String = "dl-${UUID.randomUUID()}",
        chosenName: String? = null,
    ): BrowserDownloadOutcome {
        val parsed = DataUriDownloadParser.parse(event.url)
            ?: return BrowserDownloadOutcome.Failed(event.suggestedFileName, "Invalid or oversized inline download")
        val dispositionName = FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(
            event.contentDisposition,
        )
        val rawNameHint = chosenName ?: event.suggestedFileName?.takeIf { it.isNotBlank() } ?: dispositionName
        val sniffedMime = MagicByteMimeSniffer.sniff(parsed.bytes)
        val effectiveMime = resolveEffectiveMime(
            url = "",
            fileNameHint = rawNameHint,
            serverMimeType = parsed.mimeType ?: event.mimeType,
            sniffedMimeType = sniffedMime,
        )
        val finalFileName = DownloadFileNameSanitizer.sanitizeAndResolve(
            preferredName = rawNameHint,
            mimeType = effectiveMime,
        )
        val saved = sink.saveStream(finalFileName, effectiveMime) { output ->
            output.write(parsed.bytes)
            parsed.bytes.size.toLong()
        } ?: return BrowserDownloadOutcome.Failed(finalFileName, "Could not save file to Downloads")

        val originDomain = extractOriginDomain(event.refererUrl.orEmpty())
        return BrowserDownloadOutcome.Completed(
            DownloadRecordEntity(
                id = recordId,
                url = saved.contentUri,
                fileName = saved.displayName,
                mimeType = effectiveMime,
                originDomain = originDomain,
                downloadManagerId = -1L,
                createdAtEpochMs = System.currentTimeMillis(),
                status = DownloadRecordStatus.COMPLETED,
                bytesDownloaded = saved.byteCount,
                totalBytes = saved.byteCount,
                localUri = saved.contentUri,
            ),
        )
    }

    internal fun downloadHttpToMediaStore(
        event: EngineSessionEvent.DownloadRequested,
        cookieProvider: (String) -> String?,
        sink: DownloadDestinationSink,
        connectionOpener: (URL) -> HttpURLConnection = { url -> url.openConnection() as HttpURLConnection },
        recordId: String = "dl-${UUID.randomUUID()}",
        onProgress: ((bytesDownloaded: Long, totalBytes: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
        chosenName: String? = null,
    ): BrowserDownloadOutcome {
        val initialDispositionName = FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(
            event.contentDisposition,
        )
        val fallbackDisplayName = chosenName
            ?: event.suggestedFileName
            ?: initialDispositionName
            ?: extractUrlPathName(event.url)

        var currentUrl = event.url.trim()
        var connection: HttpURLConnection? = null
        try {
            var redirects = 0
            while (true) {
                if (isCancelled?.invoke() == true) {
                    throw CancellationException("Download cancelled")
                }
                if (!currentUrl.startsWith("https://", ignoreCase = true) &&
                    !currentUrl.startsWith("http://", ignoreCase = true)
                ) {
                    return BrowserDownloadOutcome.Failed(fallbackDisplayName, "Blocked unsafe redirect")
                }

                val conn = connectionOpener(URL(currentUrl)).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Accept", "*/*")
                    event.userAgent?.takeIf { it.isNotBlank() }?.let { ua ->
                        setRequestProperty("User-Agent", ua)
                    }
                    StrictOriginRefererPolicy.computeReferer(event.refererUrl, currentUrl)?.let { ref ->
                        setRequestProperty("Referer", ref)
                    }
                    // Security P1-1: query cookies freshly for THIS exact hop URL so Origin A's
                    // cookies are never forwarded to a cross-origin redirect target.
                    cookieProvider(currentUrl)?.takeIf { it.isNotBlank() }?.let { cookie ->
                        setRequestProperty("Cookie", cookie)
                    }
                }
                connection = conn
                val status = conn.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")?.trim()
                    conn.disconnect()
                    connection = null
                    if (location.isNullOrEmpty() || redirects >= MAX_HTTP_REDIRECTS) {
                        return BrowserDownloadOutcome.Failed(fallbackDisplayName, "Too many redirects")
                    }
                    currentUrl = runCatching { URL(URL(currentUrl), location).toString() }.getOrNull()
                        ?: return BrowserDownloadOutcome.Failed(fallbackDisplayName, "Invalid redirect URL")
                    redirects++
                    continue
                }
                if (status !in 200..299) {
                    return BrowserDownloadOutcome.Failed(fallbackDisplayName, "Server returned HTTP $status")
                }

                val respDisposition = conn.getHeaderField("Content-Disposition")
                val respContentType = conn.getHeaderField("Content-Type")
                val expectedTotalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: -1L
                val respDispositionName = FocalExternalIntentAndDownloadMath.extractContentDispositionFileName(
                    respDisposition,
                )
                val preferredName = respDispositionName
                    ?: event.suggestedFileName?.takeIf { it.isNotBlank() }
                    ?: initialDispositionName
                    ?: extractUrlPathName(currentUrl)
                    ?: extractUrlPathName(event.url)

                val input = BufferedInputStream(conn.inputStream, 32 * 1024)
                val firstBuf = ByteArray(32 * 1024)
                var firstRead = 0
                while (firstRead < 32) {
                    val n = input.read(firstBuf, firstRead, firstBuf.size - firstRead)
                    if (n <= 0) break
                    firstRead += n
                }
                if (
                    MagicByteMimeSniffer.isUnexpectedHtmlForExpectedPdf(
                        expectedMime = event.mimeType,
                        expectedFileName = preferredName,
                        responseMime = respContentType,
                        firstBytes = firstBuf,
                        firstLen = firstRead,
                    )
                ) {
                    return BrowserDownloadOutcome.Failed(
                        preferredName,
                        "Session expired or login page returned instead of PDF",
                    )
                }

                val sniffedMime = MagicByteMimeSniffer.sniff(firstBuf, firstRead)
                val effectiveMime = resolveEffectiveMime(
                    url = currentUrl,
                    fileNameHint = preferredName,
                    serverMimeType = respContentType ?: event.mimeType,
                    sniffedMimeType = sniffedMime,
                )
                val finalFileName = DownloadFileNameSanitizer.sanitizeAndResolve(
                    preferredName = chosenName ?: preferredName,
                    mimeType = effectiveMime,
                )

                var lastProgressMs = 0L
                val saved = sink.saveStream(finalFileName, effectiveMime) { output ->
                    var total = 0L
                    if (firstRead > 0) {
                        output.write(firstBuf, 0, firstRead)
                        total += firstRead
                        onProgress?.invoke(total, expectedTotalBytes)
                    }
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (isCancelled?.invoke() == true) {
                            throw CancellationException("Download cancelled")
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_IN_APP_HTTP_BYTES) {
                            throw IOException("Download exceeds 512 MB limit")
                        }
                        output.write(buf, 0, read)
                        if (onProgress != null) {
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastProgressMs >= 200L) {
                                lastProgressMs = nowMs
                                onProgress(total, expectedTotalBytes)
                            }
                        }
                    }
                    total
                } ?: return BrowserDownloadOutcome.Failed(finalFileName, "Could not save file to Downloads")

                val originDomain = extractOriginDomain(event.url).ifBlank {
                    extractOriginDomain(currentUrl)
                }
                return BrowserDownloadOutcome.Completed(
                    DownloadRecordEntity(
                        id = recordId,
                        url = event.url.trim(),
                        fileName = saved.displayName,
                        mimeType = effectiveMime,
                        originDomain = originDomain,
                        downloadManagerId = -1L,
                        createdAtEpochMs = System.currentTimeMillis(),
                        status = DownloadRecordStatus.COMPLETED,
                        bytesDownloaded = saved.byteCount,
                        totalBytes = saved.byteCount,
                        localUri = saved.contentUri,
                    ),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return BrowserDownloadOutcome.Failed(fallbackDisplayName, "Download failed")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun enqueueSystemDownloadManager(
        context: Context,
        event: EngineSessionEvent.DownloadRequested,
        isPrivateSession: Boolean,
        recordId: String = "dl-${UUID.randomUUID()}",
        chosenName: String? = null,
        subPath: String = "",
    ): DownloadRecordEntity? {
        val rawUrl = event.url.trim()
        val dm = context.getSystemService(DownloadManager::class.java) ?: return null
        return try {
            val uri = Uri.parse(rawUrl)
            val fileName = chosenName ?: guessHttpFileName(event)
            val effectiveMime = FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
                url = rawUrl,
                fileNameHint = fileName,
                serverMimeType = event.mimeType,
            )
            val visibility = if (isPrivateSession) {
                DownloadManager.Request.VISIBILITY_VISIBLE
            } else {
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            }
            val request = DownloadManager.Request(uri)
                .setTitle(fileName)
                .setNotificationVisibility(visibility)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    if (subPath.isEmpty()) fileName else "$subPath/$fileName",
                )

            if (!effectiveMime.isNullOrBlank()) {
                request.setMimeType(effectiveMime)
            }
            if (!event.userAgent.isNullOrBlank()) {
                request.addRequestHeader("User-Agent", event.userAgent)
            }
            // Security P1-1: never attach static Cookie headers to DownloadManager requests because
            // Android's DownloadManager replays custom headers verbatim across cross-origin redirects.
            val downloadId = dm.enqueue(request)
            if (downloadId < 0L) return null
            DownloadRecordEntity(
                id = recordId,
                url = rawUrl,
                fileName = fileName,
                mimeType = effectiveMime,
                originDomain = uri.host?.removePrefix("www.").orEmpty(),
                downloadManagerId = downloadId,
                createdAtEpochMs = System.currentTimeMillis(),
                status = DownloadRecordStatus.RUNNING,
                bytesDownloaded = 0L,
                totalBytes = -1L,
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun openDownloadedFileOrFallback(
        context: Context,
        record: DownloadRecordEntity,
    ): Boolean {
        val localUri = resolveReadableLocalUri(context, record)
        if (localUri != null) {
            val dm = context.getSystemService(DownloadManager::class.java)
            val resolvedType = runCatching { context.contentResolver.getType(localUri) }.getOrNull()
                ?: if (dm != null && record.downloadManagerId >= 0L) {
                    runCatching { dm.getMimeTypeForDownloadedFile(record.downloadManagerId) }.getOrNull()
                } else {
                    null
                }
            val mime = FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
                url = record.url,
                fileNameHint = record.fileName,
                serverMimeType = record.mimeType ?: resolvedType,
            ) ?: "*/*"
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(localUri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { context.startActivity(viewIntent) }.isSuccess) {
                return true
            }
        }
        return runCatching {
            context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }.isSuccess
    }

    /** Renames the saved file and returns the updated record, or `null` when Android refuses. */
    fun renameDownloadedFile(context: Context, record: DownloadRecordEntity, newName: String): DownloadRecordEntity? {
        val localUri = mediaStoreUriOf(context, record) ?: record.effectiveLocalUri ?: return null
        val renamed = DownloadRenamer.rename(context, localUri, newName) ?: return null
        return record.copy(
            fileName = renamed.fileName,
            localUri = renamed.localUri,
            url = if (record.url == record.localUri) renamed.localUri else record.url,
            // Android's download list still points to the old file name.
            downloadManagerId = -1L,
        )
    }

    private fun mediaStoreUriOf(context: Context, record: DownloadRecordEntity): String? {
        if (record.downloadManagerId < 0L) return null
        val dm = context.getSystemService(DownloadManager::class.java) ?: return null
        return runCatching {
            dm.query(DownloadManager.Query().setFilterById(record.downloadManagerId))?.use { cursor ->
                val column = cursor.getColumnIndex(DownloadManager.COLUMN_MEDIAPROVIDER_URI)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun shareDownloadedFileOrUrl(
        context: Context,
        record: DownloadRecordEntity,
    ) {
        val localUri = resolveReadableLocalUri(context, record)
        val shareIntent = if (localUri != null) {
            val mime = FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
                url = record.url,
                fileNameHint = record.fileName,
                serverMimeType = record.mimeType ?: runCatching { context.contentResolver.getType(localUri) }.getOrNull(),
            ) ?: "*/*"
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, localUri)
                clipData = ClipData.newUri(context.contentResolver, record.fileName, localUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else if (
            record.url.startsWith("https://", ignoreCase = true) ||
            record.url.startsWith("http://", ignoreCase = true)
        ) {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, record.url)
            }
        } else {
            return
        }
        runCatching {
            context.startActivity(Intent.createChooser(shareIntent, null))
        }
    }

    private fun resolveReadableLocalUri(context: Context, record: DownloadRecordEntity): Uri? {
        val candidateUri = record.effectiveLocalUri
        if (!candidateUri.isNullOrBlank() && candidateUri.startsWith("content://", ignoreCase = true)) {
            val uri = runCatching { Uri.parse(candidateUri) }.getOrNull()
            if (uri != null && isReadableContentUri(context, uri)) {
                return uri
            }
        }
        val dm = context.getSystemService(DownloadManager::class.java)
        if (dm != null && record.downloadManagerId >= 0L) {
            val dmUri = runCatching { dm.getUriForDownloadedFile(record.downloadManagerId) }.getOrNull()
            if (dmUri != null) {
                return dmUri
            }
        }
        return null
    }

    private fun isReadableContentUri(context: Context, uri: Uri): Boolean =
        runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)

    private fun resolveEffectiveMime(
        url: String,
        fileNameHint: String?,
        serverMimeType: String?,
        sniffedMimeType: String?,
    ): String {
        // Explicit %PDF- magic bytes always win over missing/generic or text/plain headers.
        if (sniffedMimeType == "application/pdf") {
            return "application/pdf"
        }
        val fromNameOrServer = FocalExternalIntentAndDownloadMath.resolveDownloadMimeType(
            url = url,
            fileNameHint = fileNameHint,
            serverMimeType = serverMimeType,
        )?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!fromNameOrServer.isNullOrEmpty() && fromNameOrServer !in GENERIC_MIMES) {
            return fromNameOrServer
        }
        if (!sniffedMimeType.isNullOrBlank()) {
            return sniffedMimeType
        }
        return fromNameOrServer?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    }

    private fun extractOriginDomain(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        return runCatching {
            URI(rawUrl.trim()).host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
        }.getOrDefault("")
    }

    private fun extractUrlPathName(rawUrl: String): String? {
        val cleaned = rawUrl.substringBefore('?').substringBefore('#')
        val last = cleaned.substringAfterLast('/').trim()
        if (last.isEmpty() || last.contains("://")) return null
        return runCatching { Uri.decode(last) }.getOrNull()?.takeIf { it.isNotBlank() } ?: last
    }
}
