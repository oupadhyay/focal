package app.focal.design

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Disk-backed WebP thumbnail cache for non-private browser tabs.
 *
 * Private Aperture tabs are strictly excluded: [save] is an unconditional no-op when
 * `isPrivate == true`, ensuring zero thumbnail artifacts are ever written to storage for
 * private browsing sessions.
 */
class TabThumbnailDiskCache(
    private val cacheDir: File,
    private val legacyCacheDirsToPurge: List<File> = emptyList(),
) {

    private val legacyPurged = AtomicBoolean(false)

    constructor(
        cacheDir: File,
        legacyCacheDirToPurge: File?,
    ) : this(
        cacheDir = cacheDir,
        legacyCacheDirsToPurge = listOfNotNull(legacyCacheDirToPurge),
    )

    constructor(context: Context) : this(
        cacheDir = File(context.cacheDir, DEFAULT_DIR_NAME),
        legacyCacheDirsToPurge = listOf(
            File(context.cacheDir, LEGACY_DIR_NAME),
            File(context.cacheDir, LEGACY_V2_DIR_NAME),
        ),
    )

    private fun purgeLegacyCacheIfNeeded() {
        if (legacyCacheDirsToPurge.isEmpty()) return
        if (!legacyPurged.compareAndSet(false, true)) return
        val activeCanonical = runCatching { cacheDir.canonicalFile }.getOrNull()
        for (legacy in legacyCacheDirsToPurge) {
            runCatching {
                if (legacy.exists() && legacy.canonicalFile != activeCanonical) {
                    legacy.deleteRecursively()
                }
            }
        }
    }

    /**
     * Returns a filesystem-safe filename stem for [tabId].
     *
     * Accepts short alphanumeric/`_`/`-` IDs verbatim; hashes blank, overly long, or
     * non-alphanumeric IDs (including path traversal sequences like `../`) with SHA-256 so
     * generated paths can never escape [cacheDir] or collide with clean IDs.
     */
    internal fun safeKey(tabId: String): String {
        if (
            tabId.isNotEmpty() &&
            tabId.length <= MAX_DIRECT_KEY_LENGTH &&
            tabId.all { it.isSafeKeyChar() }
        ) {
            return tabId
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(tabId.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(HASH_HEX_LENGTH + 2)
        hex.append("h_")
        for (i in 0 until HASH_BYTE_COUNT) {
            val b = digest[i].toInt() and 0xFF
            hex.append(HEX_DIGITS[b ushr 4])
            hex.append(HEX_DIGITS[b and 0x0F])
        }
        return hex.toString()
    }

    internal fun fileForTab(tabId: String): File = File(cacheDir, "${safeKey(tabId)}$FILE_EXTENSION")

    /**
     * Atomically writes [bitmap] as lossy WebP (quality 88) into `cacheDir/<safeKey>.webp`.
     * Strictly no-op when [isPrivate] is `true`.
     */
    @Suppress("DEPRECATION")
    fun save(tabId: String, bitmap: Bitmap, isPrivate: Boolean) {
        if (isPrivate) return
        if (bitmap.isRecycled) return
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        saveEncoded(tabId = tabId, isPrivate = false) { out ->
            bitmap.compress(format, WEBP_QUALITY, out)
        }
    }

    /**
     * Atomic temp-file-and-rename write helper shared by [save] so pure JVM tests can verify
     * the private-mode guard and atomic file semantics without Android Bitmap runtime stubs.
     */
    internal fun saveEncoded(
        tabId: String,
        isPrivate: Boolean,
        writer: (OutputStream) -> Boolean,
    ): Boolean {
        if (isPrivate) return false
        purgeLegacyCacheIfNeeded()
        val targetFile = fileForTab(tabId)
        val parent = targetFile.parentFile ?: cacheDir
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            return false
        }
        val tempFile = File(parent, "${targetFile.name}.${System.nanoTime()}.tmp")
        return try {
            val wrote = FileOutputStream(tempFile).use { stream ->
                val ok = writer(stream)
                stream.flush()
                ok
            }
            if (!wrote) {
                tempFile.delete()
                return false
            }
            if (!tempFile.renameTo(targetFile)) {
                targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.delete()
                    return false
                }
            }
            true
        } catch (_: Throwable) {
            tempFile.delete()
            false
        }
    }

    fun load(tabId: String): Bitmap? {
        purgeLegacyCacheIfNeeded()
        val file = fileForTab(tabId)
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = DECODE_BITMAP_CONFIG
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
            if (isEffectivelyBlankThumbnail(decoded)) {
                decoded.recycle()
                file.delete()
                return null
            }
            decoded
        } catch (_: Throwable) {
            null
        }
    }

    internal fun isEffectivelyBlankThumbnail(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < MIN_BLANK_CHECK_DIM_PX || h < MIN_BLANK_CHECK_DIM_PX) return false
        val startX = (w * 0.08f).toInt().coerceIn(0, w - 1)
        val endX = (w * 0.92f).toInt().coerceIn(startX, w - 1)
        val startY = (h * 0.08f).toInt().coerceIn(0, h - 1)
        val endY = (h * 0.92f).toInt().coerceIn(startY, h - 1)
        val cols = 16
        val rows = 24
        var minR = 255
        var maxR = 0
        var minG = 255
        var maxG = 0
        var minB = 255
        var maxB = 0
        for (row in 0 until rows) {
            val y = if (rows == 1) startY else startY + (endY - startY) * row / (rows - 1)
            for (col in 0 until cols) {
                val x = if (cols == 1) startX else startX + (endX - startX) * col / (cols - 1)
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val maxCh = maxOf(r, maxOf(g, b))
                val minCh = minOf(r, minOf(g, b))
                if ((maxCh - minCh) > BLANK_CHROMA_TOLERANCE) {
                    return false
                }
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (g < minG) minG = g
                if (g > maxG) maxG = g
                if (b < minB) minB = b
                if (b > maxB) maxB = b
                if (
                    (maxR - minR) > BLANK_CHANNEL_TOLERANCE ||
                    (maxG - minG) > BLANK_CHANNEL_TOLERANCE ||
                    (maxB - minB) > BLANK_CHANNEL_TOLERANCE
                ) {
                    return false
                }
            }
        }
        return true
    }

    fun loadAllForTabs(tabIds: Collection<String>): Map<String, Bitmap> {
        purgeLegacyCacheIfNeeded()
        if (tabIds.isEmpty() || !cacheDir.isDirectory) return emptyMap()
        val result = LinkedHashMap<String, Bitmap>(tabIds.size)
        for (tabId in tabIds) {
            if (result.containsKey(tabId)) continue
            val bitmap = load(tabId)
            if (bitmap != null) {
                result[tabId] = bitmap
            }
        }
        return result
    }

    /**
     * Decodes at most [maxCount] existing thumbnail files following [orderedTabIds] priority order
     * (typically most-recently-active tabs first) using [Bitmap.Config.RGB_565] to bound cold-start
     * I/O and halve thumbnail RAM footprint.
     */
    fun loadRecentForTabs(
        orderedTabIds: List<String>,
        maxCount: Int = DEFAULT_RECENT_LOAD_LIMIT,
    ): Map<String, Bitmap> {
        purgeLegacyCacheIfNeeded()
        if (orderedTabIds.isEmpty() || maxCount <= 0 || !cacheDir.isDirectory) return emptyMap()
        val result = LinkedHashMap<String, Bitmap>(minOf(orderedTabIds.size, maxCount))
        for (tabId in orderedTabIds) {
            if (result.size >= maxCount) break
            if (result.containsKey(tabId)) continue
            val bitmap = load(tabId)
            if (bitmap != null) {
                result[tabId] = bitmap
            }
        }
        return result
    }

    fun delete(tabId: String) {
        val file = fileForTab(tabId)
        if (file.exists()) {
            file.delete()
        }
    }

    fun pruneExcept(activeTabIds: Set<String>) {
        if (!cacheDir.isDirectory) return
        val keepNames = activeTabIds.mapTo(HashSet(activeTabIds.size)) {
            "${safeKey(it)}$FILE_EXTENSION"
        }
        val children = cacheDir.listFiles() ?: return
        for (child in children) {
            if (child.isFile && !child.name.endsWith(".tmp") && child.name !in keepNames) {
                child.delete()
            }
        }
    }

    fun clearAll() {
        purgeLegacyCacheIfNeeded()
        if (!cacheDir.isDirectory) return
        val children = cacheDir.listFiles() ?: return
        for (child in children) {
            child.deleteRecursively()
        }
    }

    private fun Char.isSafeKeyChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_' || this == '-'

    companion object {
        val DECODE_BITMAP_CONFIG: Bitmap.Config = Bitmap.Config.RGB_565
        internal const val LEGACY_DIR_NAME = "tab_thumbs"
        internal const val LEGACY_V2_DIR_NAME = "tab_thumbs_v2"
        internal const val DEFAULT_DIR_NAME = "tab_thumbs_v3"
        private const val FILE_EXTENSION = ".webp"
        private const val WEBP_QUALITY = 88
        private const val DEFAULT_RECENT_LOAD_LIMIT = 16
        private const val MAX_DIRECT_KEY_LENGTH = 64
        private const val HASH_BYTE_COUNT = 16
        private const val HASH_HEX_LENGTH = HASH_BYTE_COUNT * 2
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val MIN_BLANK_CHECK_DIM_PX = 32
        private const val BLANK_CHANNEL_TOLERANCE = 10
        private const val BLANK_CHROMA_TOLERANCE = 12
    }
}
