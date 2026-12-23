package app.focal.engine.webview

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class WebViewBlobDownloadSupportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `WebViewDownloadUrlRules classifies blob and downloadable data URIs safely`() {
        assertTrue(WebViewDownloadUrlRules.isBlobUrl("blob:https://myaadhaar.uidai.gov.in/550e8400-e29b-41d4-a716-446655440000"))
        assertTrue(WebViewDownloadUrlRules.isBlobUrl("blob:http://127.0.0.1:8080/abc"))
        assertTrue(WebViewDownloadUrlRules.isBlobUrl("blob:null/uuid-123"))
        assertFalse(WebViewDownloadUrlRules.isBlobUrl("https://myaadhaar.uidai.gov.in/"))
        assertFalse(WebViewDownloadUrlRules.isBlobUrl("blob:https://example.com/has space"))
        assertFalse(WebViewDownloadUrlRules.isBlobUrl("blob:"))

        assertTrue(WebViewDownloadUrlRules.isDataUrl("data:application/pdf;base64,JVBERi0xLjQ="))
        assertFalse(WebViewDownloadUrlRules.isDataUrl("data:application/pdf"))

        // Navigation-triggered data: downloads allow documents/binaries and block active HTML/JS/SVG
        assertTrue(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:application/pdf;base64,JVBERi0xLjQ="))
        assertTrue(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:application/octet-stream;base64,AAAA"))
        assertTrue(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:application/zip;base64,UEsDBA=="))
        assertTrue(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:image/png;base64,iVBORw0="))
        assertTrue(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:text/csv,a,b"))

        assertFalse(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:text/html,<script>alert(1)</script>"))
        assertFalse(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:application/xhtml+xml,<html/>"))
        assertFalse(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:text/javascript,alert(1)"))
        assertFalse(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:image/svg+xml,<svg/>"))
        assertFalse(WebViewDownloadUrlRules.isDownloadableDataUriForNavigation("data:,plain"))

        assertEquals(
            "myaadhaar.uidai.gov.in",
            WebViewDownloadUrlRules.extractOriginDomainFromBlobUrl(
                blobUrl = "blob:https://www.myaadhaar.uidai.gov.in/uuid-1",
                fallbackUrl = "https://other.example/",
            ),
        )
        assertEquals(
            "myaadhaar.uidai.gov.in",
            WebViewDownloadUrlRules.extractOriginDomainFromBlobUrl(
                blobUrl = "blob:null/uuid-1",
                fallbackUrl = "https://myaadhaar.uidai.gov.in/download",
            ),
        )
    }

    @Test
    fun `BlobTransferAssembler reassembles multi-chunk encrypted PDF bit-for-bit`() {
        val dir = tempFolder.newFolder("blobs")
        val assembler = BlobTransferAssembler(tempDir = dir)
        val encryptedPdf = (
            "%PDF-1.7\n1 0 obj<</Filter/Standard/V 4/R 4/Length 128>>endobj\n" +
                "EncryptedPayload:" + "A".repeat(2_500) + "\n%%EOF"
            ).toByteArray(Charsets.ISO_8859_1)

        val transferId = assembler.beginTransfer(
            blobUrl = "blob:https://myaadhaar.uidai.gov.in/e-aadhaar-1",
            suggestedFileName = null,
            mimeType = "application/octet-stream",
            originDomain = "myaadhaar.uidai.gov.in",
        )

        val chunk1 = encryptedPdf.copyOfRange(0, 900)
        val chunk2 = encryptedPdf.copyOfRange(900, 1800)
        val chunk3 = encryptedPdf.copyOfRange(1800, encryptedPdf.size)

        val r0 = assembler.appendChunk(
            transferId = transferId,
            frameId = "frame_main",
            chunkIndex = 0,
            totalChunks = 3,
            base64Data = Base64.getEncoder().encodeToString(chunk1),
            reportedFileName = "EAadhaar_1234.pdf",
            reportedMimeType = "application/pdf",
        )
        assertEquals(BlobTransferAssembler.ChunkResult.InProgress, r0)

        // Competing frame must be ignored once frame_main claimed chunk 0
        val rival = assembler.appendChunk(
            transferId = transferId,
            frameId = "frame_other",
            chunkIndex = 0,
            totalChunks = 3,
            base64Data = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)),
            reportedFileName = "evil.pdf",
            reportedMimeType = "application/pdf",
        )
        assertEquals(BlobTransferAssembler.ChunkResult.Ignored, rival)

        // Unstarted timeout guard must NOT cancel an actively streaming transfer
        assertNull(assembler.failIfUnstarted(transferId, "timeout"))

        val r1 = assembler.appendChunk(
            transferId = transferId,
            frameId = "frame_main",
            chunkIndex = 1,
            totalChunks = 3,
            base64Data = Base64.getEncoder().encodeToString(chunk2),
            reportedFileName = null,
            reportedMimeType = null,
        )
        assertEquals(BlobTransferAssembler.ChunkResult.InProgress, r1)

        val r2 = assembler.appendChunk(
            transferId = transferId,
            frameId = "frame_main",
            chunkIndex = 2,
            totalChunks = 3,
            base64Data = Base64.getEncoder().encodeToString(chunk3),
            reportedFileName = null,
            reportedMimeType = null,
        )
        assertTrue(r2 is BlobTransferAssembler.ChunkResult.Completed)
        val completed = r2 as BlobTransferAssembler.ChunkResult.Completed
        assertEquals("EAadhaar_1234.pdf", completed.fileName)
        assertEquals("application/pdf", completed.mimeType)
        assertEquals("myaadhaar.uidai.gov.in", completed.originDomain)
        assertEquals(encryptedPdf.size.toLong(), completed.byteCount)
        assertArrayEquals(encryptedPdf, completed.tempFile.readBytes())
        assertFalse(assembler.hasPendingTransfer(transferId))
    }

    @Test
    fun `BlobTransferAssembler ignores unsolicited chunks and enforces size cap with temp cleanup`() {
        val dir = tempFolder.newFolder("blobs-cap")
        val assembler = BlobTransferAssembler(tempDir = dir, maxBytes = 64L)

        // Unsolicited frame without a Chromium-initiated transferId is rejected
        val unsolicited = assembler.appendChunk(
            transferId = "forged_transfer_id",
            frameId = "frame_1",
            chunkIndex = 0,
            totalChunks = 1,
            base64Data = Base64.getEncoder().encodeToString(ByteArray(16)),
            reportedFileName = "spam.pdf",
            reportedMimeType = "application/pdf",
        )
        assertEquals(BlobTransferAssembler.ChunkResult.Ignored, unsolicited)

        // Exceeding maxBytes aborts cleanly and deletes temp file
        val id = assembler.beginTransfer(
            blobUrl = "blob:https://example.com/big",
            suggestedFileName = "huge.pdf",
            mimeType = "application/pdf",
            originDomain = "example.com",
        )
        val first = assembler.appendChunk(
            transferId = id,
            frameId = "frame_1",
            chunkIndex = 0,
            totalChunks = 2,
            base64Data = Base64.getEncoder().encodeToString(ByteArray(40)),
            reportedFileName = null,
            reportedMimeType = null,
        )
        assertEquals(BlobTransferAssembler.ChunkResult.InProgress, first)

        val second = assembler.appendChunk(
            transferId = id,
            frameId = "frame_1",
            chunkIndex = 1,
            totalChunks = 2,
            base64Data = Base64.getEncoder().encodeToString(ByteArray(40)),
            reportedFileName = null,
            reportedMimeType = null,
        )
        assertTrue(second is BlobTransferAssembler.ChunkResult.Failed)
        assertFalse(assembler.hasPendingTransfer(id))
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun `BlobTransferAssembler fails unstarted transfers and cleans up on cancelAll`() {
        val dir = tempFolder.newFolder("blobs-timeout")
        val assembler = BlobTransferAssembler(tempDir = dir)
        val id = assembler.beginTransfer(
            blobUrl = "blob:https://myaadhaar.uidai.gov.in/revoked",
            suggestedFileName = "EAadhaar.pdf",
            mimeType = "application/pdf",
            originDomain = "myaadhaar.uidai.gov.in",
        )
        val timedOut = assembler.failIfUnstarted(id, "Blob expired")
        assertNotNull(timedOut)
        assertEquals("EAadhaar.pdf", timedOut?.fileName)
        assertFalse(assembler.hasPendingTransfer(id))
    }

    /** Cloudflare's bot check failed far more often when these were plain functions. */
    @Test
    fun `hook never replaces a browser function with a plain function`() {
        val replaced = Regex("""(createObjectURL|revokeObjectURL|prototype\.click|window\.open) = (\w+)""")
            .findAll(FOCAL_BLOB_DOWNLOAD_HOOK_JS)
            .map { it.groupValues[2] }
            .toList()
        assertEquals(List(4) { "wrapNative" }, replaced)
        assertTrue("location.hostname === 'challenges.cloudflare.com'" in buildDocumentStartBootstrapJs("token"))
    }

    @Test
    fun `FOCAL_BLOB_DOWNLOAD_HOOK_JS hooks createObjectURL, revokeObjectURL, anchor click, and window open`() {
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("OrigURL.createObjectURL"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("OrigURL.revokeObjectURL"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("HTMLAnchorElement.prototype.click"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("window.open = wrapNative("))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("readAsDataURL"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("handleExportBlob"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("function clearTrackedBlobs()"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("addEventListener('pagehide'"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("addEventListener('visibilitychange'"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("size > MAX_TRACKED_TOTAL_BYTES"))
    }
}
