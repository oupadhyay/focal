package app.focal.engine.webview

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * URL and MIME classification rules for renderer-side `blob:` and `data:` downloads.
 *
 * Kept pure Kotlin (no Android `Uri` dependency) so both runtime WebView sessions and
 * fast JVM unit tests verify identical behavior.
 */
object WebViewDownloadUrlRules {
    private val DOWNLOADABLE_DATA_MIMES: Set<String> = setOf(
        "application/pdf",
        "application/octet-stream",
        "binary/octet-stream",
        "application/zip",
        "application/x-zip-compressed",
        "application/gzip",
        "application/x-gzip",
        "application/vnd.android.package-archive",
        "application/json",
        "application/xml",
        "application/msword",
        "application/rtf",
        "text/csv",
        "text/plain",
        "text/calendar",
        "image/png",
        "image/jpeg",
        "image/jpg",
        "image/webp",
        "image/gif",
        "image/avif",
    )

    private val BLOCKED_NAVIGATION_DATA_MIMES: Set<String> = setOf(
        "text/html",
        "application/xhtml+xml",
        "text/javascript",
        "application/javascript",
        "image/svg+xml",
    )

    fun isBlobUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim() ?: return false
        if (!trimmed.startsWith("blob:", ignoreCase = true)) return false
        if (trimmed.length !in 6..2048) return false
        return trimmed.none { it.isWhitespace() || it.code < 0x20 }
    }

    fun isDataUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim() ?: return false
        if (!trimmed.startsWith("data:", ignoreCase = true)) return false
        return trimmed.indexOf(',') > 4
    }

    /**
     * Returns `true` when a `data:` URI encountered during main-frame navigation (e.g., an anchor
     * without a `download` attribute or `window.open`) carries a downloadable document/binary MIME
     * rather than active HTML/JS/SVG content.
     */
    fun isDownloadableDataUriForNavigation(rawUrl: String?): Boolean {
        if (!isDataUrl(rawUrl)) return false
        val trimmed = rawUrl!!.trim()
        val commaIdx = trimmed.indexOf(',')
        val header = trimmed.substring(5, commaIdx)
        val mime = header.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (mime.isEmpty() || mime in BLOCKED_NAVIGATION_DATA_MIMES) return false
        return mime in DOWNLOADABLE_DATA_MIMES ||
            mime.startsWith("application/vnd.") ||
            mime.startsWith("audio/") ||
            mime.startsWith("video/")
    }

    /**
     * Extracts the display host from a `blob:https://myaadhaar.uidai.gov.in/<uuid>` URL,
     * falling back to [fallbackUrl] when the blob origin is opaque (`blob:null/...`).
     */
    fun extractOriginDomainFromBlobUrl(blobUrl: String, fallbackUrl: String): String {
        val trimmed = blobUrl.trim()
        if (trimmed.startsWith("blob:", ignoreCase = true)) {
            val inner = trimmed.substring(5)
            val blobHost = parseHostOrNull(inner)
            if (!blobHost.isNullOrBlank()) {
                return blobHost.removePrefix("www.")
            }
        }
        return parseHostOrNull(fallbackUrl)?.removePrefix("www.").orEmpty()
    }

    /**
     * Compact key matching the document-start `<a download>` filename hint for `data:` URIs
     * without copying megabytes of base64 text across the JS bridge.
     */
    fun dataUriHintKey(dataUrl: String): String {
        val prefix = if (dataUrl.length <= 128) dataUrl else dataUrl.substring(0, 128)
        return "$prefix#${dataUrl.length}"
    }

    private fun parseHostOrNull(rawUrl: String): String? {
        if (rawUrl.isBlank()) return null
        return runCatching {
            URI(rawUrl.trim()).host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}

/**
 * Reassembles chunked base64 `blob:` payloads streamed over `focalBridge` directly into bounded
 * temporary files on disk so encrypted PDFs (such as e-Aadhaar) and large SPA blobs never blow
 * WebView IPC limits or keep large byte arrays on the main thread.
 *
 * Security invariants:
 * - Only accepts chunks for a `transferId` allocated by Chromium's trusted `DownloadListener` or
 *   main-frame navigation handler — unsolicited guest-page bridge frames are ignored.
 * - Binds each transfer to the first frame (`ownerFrameId`) that streams chunk `0` and requires
 *   strict sequential chunk ordering (`0..totalChunks-1`).
 * - Enforces [MAX_BLOB_DOWNLOAD_BYTES] (64 MiB), [MAX_CONCURRENT_TRANSFERS], and TTL cleanup.
 */
internal class BlobTransferAssembler(
    private val tempDir: File,
    private val maxBytes: Long = MAX_BLOB_DOWNLOAD_BYTES,
    private val maxConcurrentTransfers: Int = MAX_CONCURRENT_TRANSFERS,
    private val transferTtlMs: Long = TRANSFER_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val MAX_BLOB_DOWNLOAD_BYTES: Long = 64L * 1024L * 1024L
        const val MAX_CONCURRENT_TRANSFERS: Int = 4
        const val MAX_TOTAL_CHUNKS: Int = 512
        const val TRANSFER_TTL_MS: Long = 45_000L

        private val GENERIC_MIMES = setOf(
            "",
            "application/octet-stream",
            "binary/octet-stream",
            "application/unknown",
            "*/*",
        )
    }

    sealed interface ChunkResult {
        data object InProgress : ChunkResult
        data object Ignored : ChunkResult
        data class Completed(
            val tempFile: File,
            val fileName: String?,
            val mimeType: String?,
            val originDomain: String,
            val byteCount: Long,
        ) : ChunkResult

        data class Failed(
            val fileName: String?,
            val reason: String,
        ) : ChunkResult
    }

    private class PendingTransfer(
        val transferId: String,
        val blobUrl: String,
        val originDomain: String,
        val tempFile: File,
        val createdAtMs: Long,
        var fileName: String?,
        var mimeType: String?,
        var ownerFrameId: String? = null,
        var nextChunkIndex: Int = 0,
        var expectedTotalChunks: Int = -1,
        var bytesWritten: Long = 0L,
        var outputStream: BufferedOutputStream? = null,
    ) {
        fun closeQuietly() {
            runCatching { outputStream?.flush() }
            runCatching { outputStream?.close() }
            outputStream = null
        }

        fun abortAndDelete() {
            closeQuietly()
            runCatching { tempFile.delete() }
        }
    }

    private val lock = Any()
    private val activeTransfers = LinkedHashMap<String, PendingTransfer>()

    fun beginTransfer(
        blobUrl: String,
        suggestedFileName: String?,
        mimeType: String?,
        originDomain: String,
    ): String = synchronized(lock) {
        val now = clockMs()
        purgeExpiredLocked(now)
        while (activeTransfers.size >= maxConcurrentTransfers) {
            val oldestId = activeTransfers.keys.firstOrNull() ?: break
            activeTransfers.remove(oldestId)?.abortAndDelete()
        }
        if (!tempDir.exists()) {
            runCatching { tempDir.mkdirs() }
        }
        val transferId = UUID.randomUUID().toString().replace("-", "")
        val tempFile = File(tempDir, "blob-$transferId.part")
        activeTransfers[transferId] = PendingTransfer(
            transferId = transferId,
            blobUrl = blobUrl,
            originDomain = originDomain,
            tempFile = tempFile,
            createdAtMs = now,
            fileName = suggestedFileName?.trim()?.takeIf { it.isNotEmpty() },
            mimeType = mimeType?.trim()?.takeIf { it.isNotEmpty() },
        )
        transferId
    }

    fun appendChunk(
        transferId: String,
        frameId: String,
        chunkIndex: Int,
        totalChunks: Int,
        base64Data: String,
        reportedFileName: String?,
        reportedMimeType: String?,
    ): ChunkResult = synchronized(lock) {
        val transfer = activeTransfers[transferId] ?: return@synchronized ChunkResult.Ignored
        if (frameId.isBlank()) return@synchronized ChunkResult.Ignored
        if (totalChunks !in 1..MAX_TOTAL_CHUNKS) {
            return@synchronized failLocked(transferId, "Download exceeded transfer limits")
        }

        if (transfer.ownerFrameId == null) {
            if (chunkIndex != 0) return@synchronized ChunkResult.Ignored
            transfer.ownerFrameId = frameId
            transfer.expectedTotalChunks = totalChunks
        } else if (transfer.ownerFrameId != frameId) {
            // Another frame also tried to answer after the owning frame already claimed the transfer.
            return@synchronized ChunkResult.Ignored
        }

        if (chunkIndex != transfer.nextChunkIndex || totalChunks != transfer.expectedTotalChunks) {
            return@synchronized failLocked(transferId, "Corrupted download stream")
        }

        val cleanName = reportedFileName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanName != null && transfer.fileName.isNullOrBlank()) {
            transfer.fileName = cleanName
        }
        val cleanMime = reportedMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!cleanMime.isNullOrEmpty() && cleanMime !in GENERIC_MIMES) {
            val existing = transfer.mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (existing in GENERIC_MIMES) {
                transfer.mimeType = cleanMime
            }
        }

        val decoded = try {
            if (base64Data.isEmpty()) {
                ByteArray(0)
            } else {
                Base64.getMimeDecoder().decode(base64Data)
            }
        } catch (_: IllegalArgumentException) {
            return@synchronized failLocked(transferId, "Invalid download data")
        }

        if (transfer.bytesWritten + decoded.size > maxBytes) {
            return@synchronized failLocked(transferId, "File exceeds 64 MB limit")
        }

        try {
            val stream = transfer.outputStream ?: BufferedOutputStream(
                FileOutputStream(transfer.tempFile, false),
                32 * 1024,
            ).also { transfer.outputStream = it }
            if (decoded.isNotEmpty()) {
                stream.write(decoded)
                transfer.bytesWritten += decoded.size
            }
        } catch (_: Exception) {
            return@synchronized failLocked(transferId, "Could not write temporary file")
        }

        transfer.nextChunkIndex = chunkIndex + 1
        if (transfer.nextChunkIndex >= transfer.expectedTotalChunks) {
            transfer.closeQuietly()
            activeTransfers.remove(transferId)
            return@synchronized ChunkResult.Completed(
                tempFile = transfer.tempFile,
                fileName = transfer.fileName,
                mimeType = transfer.mimeType,
                originDomain = transfer.originDomain,
                byteCount = transfer.bytesWritten,
            )
        }
        ChunkResult.InProgress
    }

    fun reportError(
        transferId: String,
        frameId: String,
        reason: String,
        fatal: Boolean,
    ): ChunkResult.Failed? = synchronized(lock) {
        val transfer = activeTransfers[transferId] ?: return@synchronized null
        if (!fatal) return@synchronized null
        if (transfer.ownerFrameId != null && transfer.ownerFrameId != frameId) {
            return@synchronized null
        }
        val failed = failLocked(transferId, reason.ifBlank { "Download failed" })
        failed as? ChunkResult.Failed
    }

    fun cancelIfSkipped(transferId: String, frameId: String) = synchronized(lock) {
        val transfer = activeTransfers[transferId] ?: return@synchronized
        if (transfer.ownerFrameId == null || transfer.ownerFrameId == frameId) {
            activeTransfers.remove(transferId)?.abortAndDelete()
        }
    }

    fun failIfUnstarted(transferId: String, reason: String): ChunkResult.Failed? = synchronized(lock) {
        val transfer = activeTransfers[transferId] ?: return@synchronized null
        if (transfer.ownerFrameId != null) return@synchronized null
        failLocked(transferId, reason) as? ChunkResult.Failed
    }

    fun failIfStillPending(transferId: String, reason: String): ChunkResult.Failed? = synchronized(lock) {
        if (!activeTransfers.containsKey(transferId)) return@synchronized null
        failLocked(transferId, reason) as? ChunkResult.Failed
    }

    fun hasPendingTransfer(transferId: String): Boolean = synchronized(lock) {
        activeTransfers.containsKey(transferId)
    }

    fun cancelAll() = synchronized(lock) {
        activeTransfers.values.forEach { it.abortAndDelete() }
        activeTransfers.clear()
    }

    private fun failLocked(transferId: String, reason: String): ChunkResult {
        val transfer = activeTransfers.remove(transferId) ?: return ChunkResult.Ignored
        val name = transfer.fileName
        transfer.abortAndDelete()
        return ChunkResult.Failed(fileName = name, reason = reason)
    }

    private fun purgeExpiredLocked(nowMs: Long) {
        val expiredIds = activeTransfers.values
            .filter { nowMs - it.createdAtMs > transferTtlMs }
            .map { it.transferId }
        for (id in expiredIds) {
            activeTransfers.remove(id)?.abortAndDelete()
        }
    }
}

/**
 * Document-start JavaScript hook embedded inside `WebViewSession`'s private `focalBridge` IIFE.
 *
 * Captures `Blob` / `File` objects created via `URL.createObjectURL`, delays `URL.revokeObjectURL`
 * briefly to eliminate synchronous click-then-revoke race conditions (used by UIDAI myAadhaar and
 * modern React/Angular SPAs), preserves `<a download="...">` filenames, promotes oversized
 * `>1.4 MB` `<a download href="data:...">` links into `blob:` URLs before Chromium's 2 MB GURL
 * cap truncates them, converts `window.open(pdfBlobUrl)` into a clean download trigger, and
 * streams blobs in 384 KiB base64 chunks using `FileReader.readAsDataURL` (immune to `CSP connect-src`).
 */
internal const val FOCAL_BLOB_DOWNLOAD_HOOK_JS: String = """
  const OrigURL = window.URL || window.webkitURL;
  const origCreateObjectURL = OrigURL && typeof OrigURL.createObjectURL === 'function' ? OrigURL.createObjectURL : null;
  const origRevokeObjectURL = OrigURL && typeof OrigURL.revokeObjectURL === 'function' ? OrigURL.revokeObjectURL : null;
  const OrigBlob = typeof window.Blob === 'function' ? window.Blob : null;
  const OrigFileReader = typeof window.FileReader === 'function' ? window.FileReader : null;
  const origBlobSlice = OrigBlob && OrigBlob.prototype && typeof OrigBlob.prototype.slice === 'function' ? OrigBlob.prototype.slice : null;
  const origAnchorClick = (typeof HTMLAnchorElement !== 'undefined' && HTMLAnchorElement.prototype && typeof HTMLAnchorElement.prototype.click === 'function')
    ? HTMLAnchorElement.prototype.click : null;
  const origFetch = typeof window.fetch === 'function' ? window.fetch : null;
  const origSetTimeout = typeof window.setTimeout === 'function' ? window.setTimeout : setTimeout;
  const origClearTimeout = typeof window.clearTimeout === 'function' ? window.clearTimeout : clearTimeout;
  const origWindowOpen = typeof window.open === 'function' ? window.open : null;
  const origAtob = typeof window.atob === 'function' ? window.atob : null;

  // Pages that check for bots (Cloudflare) and some sites reject replaced browser functions. A Proxy
  // keeps the original name, length and "[native code]" text.
  function wrapNative(original, handler) {
    return new Proxy(original, {
      apply: function(target, self, args) { return handler(self, args); }
    });
  }

  const FRAME_ID = Math.random().toString(36).slice(2) + '_' + Date.now().toString(36);
  const BLOB_CHUNK_BYTES = 393216;
  const MAX_BLOB_BYTES = 67108864;
  const MAX_TRACKED_BLOBS = 24;
  const MAX_TRACKED_TOTAL_BYTES = 33554432;
  const blobMap = new Map();
  const downloadNames = new Map();
  let trackedBytes = 0;
  let hiddenClearTimer = null;

  function clearTrackedBlobs() {
    blobMap.clear();
    downloadNames.clear();
    trackedBytes = 0;
  }

  try {
    window.addEventListener('pagehide', function() {
      if (hiddenClearTimer !== null) {
        origClearTimeout(hiddenClearTimer);
        hiddenClearTimer = null;
      }
      clearTrackedBlobs();
    }, true);
    document.addEventListener('visibilitychange', function() {
      if (document.hidden) {
        if (hiddenClearTimer !== null) origClearTimeout(hiddenClearTimer);
        hiddenClearTimer = origSetTimeout(function() {
          hiddenClearTimer = null;
          if (document.hidden) clearTrackedBlobs();
        }, 2500);
      } else if (hiddenClearTimer !== null) {
        origClearTimeout(hiddenClearTimer);
        hiddenClearTimer = null;
      }
    }, true);
  } catch (_) {}

  function rememberDownloadName(href, name) {
    if (!href || !name) return;
    const clean = String(name).trim();
    if (!clean) return;
    if (href.indexOf('blob:') === 0) {
      downloadNames.set(href, clean);
      if (downloadNames.size > 48) {
        const firstKey = downloadNames.keys().next().value;
        if (firstKey !== undefined) downloadNames.delete(firstKey);
      }
    } else if (href.indexOf('data:') === 0) {
      const hintKey = href.slice(0, 128) + '#' + href.length;
      downloadNames.set(hintKey, clean);
      postBridge({ type: 'download_hint', frameId: FRAME_ID, hintKey: hintKey, fileName: clean });
    }
  }

  function trackBlob(url, blob) {
    if (!url || !blob || !OrigBlob || !(blob instanceof OrigBlob)) return;
    const size = typeof blob.size === 'number' && blob.size >= 0 ? blob.size : 0;
    if (size === 0 || size > MAX_BLOB_BYTES) return;
    while (blobMap.size >= MAX_TRACKED_BLOBS || (trackedBytes + size > MAX_TRACKED_TOTAL_BYTES && blobMap.size > 0)) {
      const oldestKey = blobMap.keys().next().value;
      if (oldestKey === undefined) break;
      const oldest = blobMap.get(oldestKey);
      if (oldest) trackedBytes = Math.max(0, trackedBytes - oldest.size);
      blobMap.delete(oldestKey);
    }
    const name = (typeof blob.name === 'string' && blob.name) ? blob.name : '';
    const type = (typeof blob.type === 'string' && blob.type) ? blob.type : '';
    const entry = { blob: blob, size: size, type: type, name: name };
    blobMap.set(url, entry);
    trackedBytes += size;
    if (size > MAX_TRACKED_TOTAL_BYTES) {
      origSetTimeout(function() {
        try {
          if (blobMap.get(url) === entry) {
            trackedBytes = Math.max(0, trackedBytes - entry.size);
            blobMap.delete(url);
          }
        } catch (_) {}
      }, 5000);
    }
  }

  if (origCreateObjectURL && OrigURL) {
    try {
      OrigURL.createObjectURL = wrapNative(origCreateObjectURL, function(self, args) {
        const obj = args[0];
        const url = Reflect.apply(origCreateObjectURL, self, args);
        try {
          if (typeof url === 'string' && url.indexOf('blob:') === 0 && OrigBlob && obj instanceof OrigBlob) {
            trackBlob(url, obj);
          }
        } catch (_) {}
        return url;
      });
    } catch (_) {}
  }

  if (origRevokeObjectURL && OrigURL) {
    try {
      OrigURL.revokeObjectURL = wrapNative(origRevokeObjectURL, function(self, args) {
        const url = args[0];
        if (typeof url === 'string' && blobMap.has(url)) {
          const targetUrl = url;
          origSetTimeout(function() {
            try { origRevokeObjectURL.call(OrigURL, targetUrl); } catch (_) {}
          }, 2000);
          origSetTimeout(function() {
            try {
              const entry = blobMap.get(targetUrl);
              if (entry) {
                trackedBytes = Math.max(0, trackedBytes - entry.size);
                blobMap.delete(targetUrl);
              }
            } catch (_) {}
          }, 5000);
          return;
        }
        return Reflect.apply(origRevokeObjectURL, self, args);
      });
    } catch (_) {}
  }

  function dataUriToBlob(dataUrl) {
    try {
      const comma = dataUrl.indexOf(',');
      if (comma < 5) return null;
      const meta = dataUrl.slice(5, comma);
      if (!/;base64/i.test(meta) || !origAtob || !OrigBlob) return null;
      const mime = (meta.split(';')[0] || 'application/octet-stream').trim() || 'application/octet-stream';
      const clean = dataUrl.slice(comma + 1).replace(/%0[ad]|%20|\s+/gi, '');
      const parts = [];
      const step = 1048576;
      for (let pos = 0; pos < clean.length; pos += step) {
        const bin = origAtob(clean.slice(pos, pos + step));
        const arr = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
        parts.push(arr);
      }
      return new OrigBlob(parts, { type: mime });
    } catch (_) {
      return null;
    }
  }

  function prepareAnchorForDownload(anchor) {
    if (!anchor) return;
    const href = anchor.getAttribute('href') || anchor.href || '';
    const dl = anchor.getAttribute('download') || anchor.download || '';
    if (!href || (href.indexOf('blob:') !== 0 && href.indexOf('data:') !== 0)) return;
    if (dl) rememberDownloadName(href, dl);
    if (href.indexOf('data:') === 0 && href.length > 1400000 && anchor.hasAttribute('download') && origCreateObjectURL) {
      const promotedBlob = dataUriToBlob(href);
      if (promotedBlob) {
        const promotedUrl = origCreateObjectURL.call(OrigURL, promotedBlob);
        trackBlob(promotedUrl, promotedBlob);
        if (dl) rememberDownloadName(promotedUrl, dl);
        anchor.href = promotedUrl;
      }
    }
  }

  if (origAnchorClick) {
    try {
      HTMLAnchorElement.prototype.click = wrapNative(origAnchorClick, function(self, args) {
        try { prepareAnchorForDownload(self); } catch (_) {}
        return Reflect.apply(origAnchorClick, self, args);
      });
    } catch (_) {}
  }

  document.addEventListener('click', function(e) {
    if (!e || !e.isTrusted) return;
    try {
      const t = e.target;
      const a = t && typeof t.closest === 'function' ? t.closest('a[href]') : null;
      if (a) prepareAnchorForDownload(a);
    } catch (_) {}
  }, true);

  if (origWindowOpen && origAnchorClick) {
    try {
      window.open = wrapNative(origWindowOpen, function(self, args) {
        const rawUrl = args[0];
        try {
          if (typeof rawUrl === 'string' && (rawUrl.indexOf('blob:') === 0 || rawUrl.indexOf('data:application/pdf') === 0)) {
            const entry = rawUrl.indexOf('blob:') === 0 ? blobMap.get(rawUrl) : null;
            const mime = (entry && entry.type)
              ? entry.type.toLowerCase()
              : (rawUrl.indexOf('data:application/pdf') === 0 ? 'application/pdf' : '');
            const isHtml = mime === 'text/html' || mime === 'application/xhtml+xml';
            if (!isHtml && (entry || rawUrl.indexOf('data:application/pdf') === 0)) {
              const a = document.createElement('a');
              a.href = rawUrl;
              const suggested = downloadNames.get(rawUrl) || (entry && entry.name) || (mime === 'application/pdf' ? 'document.pdf' : 'download');
              a.setAttribute('download', suggested);
              a.style.display = 'none';
              const host = document.body || document.documentElement;
              if (host) {
                host.appendChild(a);
                HTMLAnchorElement.prototype.click.call(a);
                origSetTimeout(function() { try { a.remove(); } catch (_) {} }, 150);
                return null;
              }
            }
          }
        } catch (_) {}
        return Reflect.apply(origWindowOpen, self, args);
      });
    } catch (_) {}
  }

  function isHtmlMime(mime) {
    const m = String(mime || '').split(';')[0].trim().toLowerCase();
    return m === 'text/html' || m === 'application/xhtml+xml';
  }

  function streamBlobToBridge(transferId, blob, fileNameHint, mimeHint, requireNonHtml) {
    const resolvedMime = (mimeHint || (blob && blob.type) || '').trim();
    if (requireNonHtml && isHtmlMime(resolvedMime)) {
      postBridge({ type: 'blob_skip', frameId: FRAME_ID, transferId: transferId });
      return;
    }
    const totalBytes = typeof blob.size === 'number' ? blob.size : 0;
    if (totalBytes > MAX_BLOB_BYTES) {
      postBridge({ type: 'blob_error', frameId: FRAME_ID, transferId: transferId, fatal: true, reason: 'File exceeds 64 MB limit' });
      return;
    }
    if (!OrigFileReader) {
      postBridge({ type: 'blob_error', frameId: FRAME_ID, transferId: transferId, fatal: true, reason: 'FileReader unavailable' });
      return;
    }
    if (totalBytes === 0) {
      postBridge({
        type: 'blob_chunk',
        frameId: FRAME_ID,
        transferId: transferId,
        index: 0,
        total: 1,
        fileName: fileNameHint || '',
        mimeType: resolvedMime,
        data: ''
      });
      return;
    }
    const totalChunks = Math.ceil(totalBytes / BLOB_CHUNK_BYTES);
    let chunkIndex = 0;
    function sendNext() {
      const start = chunkIndex * BLOB_CHUNK_BYTES;
      const end = Math.min(start + BLOB_CHUNK_BYTES, totalBytes);
      const slice = origBlobSlice ? origBlobSlice.call(blob, start, end) : blob.slice(start, end);
      const reader = new OrigFileReader();
      reader.onload = function() {
        try {
          const res = typeof reader.result === 'string' ? reader.result : '';
          const comma = res.indexOf(',');
          const b64 = comma >= 0 ? res.slice(comma + 1) : '';
          postBridge({
            type: 'blob_chunk',
            frameId: FRAME_ID,
            transferId: transferId,
            index: chunkIndex,
            total: totalChunks,
            fileName: chunkIndex === 0 ? (fileNameHint || '') : '',
            mimeType: chunkIndex === 0 ? resolvedMime : '',
            data: b64
          });
          chunkIndex++;
          if (chunkIndex < totalChunks) {
            sendNext();
          }
        } catch (_) {
          postBridge({ type: 'blob_error', frameId: FRAME_ID, transferId: transferId, fatal: true, reason: 'Failed to encode download' });
        }
      };
      reader.onerror = function() {
        postBridge({ type: 'blob_error', frameId: FRAME_ID, transferId: transferId, fatal: true, reason: 'Failed to read blob data' });
      };
      reader.readAsDataURL(slice);
    }
    sendNext();
  }

  function handleExportBlob(transferId, blobUrl, requireNonHtml) {
    const entry = blobMap.get(blobUrl);
    if (entry && entry.blob) {
      const fileName = downloadNames.get(blobUrl) || entry.name || '';
      streamBlobToBridge(transferId, entry.blob, fileName, entry.type || entry.blob.type || '', requireNonHtml);
      return;
    }
    let blobOrigin = '';
    try {
      blobOrigin = new OrigURL(blobUrl.slice(5)).origin;
    } catch (_) {}
    if (origFetch && (!blobOrigin || blobOrigin === 'null' || blobOrigin === location.origin)) {
      origSetTimeout(function() {
        try {
          origFetch(blobUrl).then(function(resp) {
            if (!resp || !resp.ok) throw new Error('fetch failed');
            return resp.blob();
          }).then(function(blob) {
            const fileName = downloadNames.get(blobUrl) || '';
            streamBlobToBridge(transferId, blob, fileName, blob.type || '', requireNonHtml);
          }).catch(function() {
            postBridge({ type: 'blob_miss', frameId: FRAME_ID, transferId: transferId });
          });
        } catch (_) {
          postBridge({ type: 'blob_miss', frameId: FRAME_ID, transferId: transferId });
        }
      }, 75);
    } else {
      postBridge({ type: 'blob_miss', frameId: FRAME_ID, transferId: transferId });
    }
  }
"""
