package app.focal

import app.focal.engine.api.EngineSessionEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

class BrowserDownloadManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class RecordingSink : DownloadDestinationSink {
        var savedFileName: String? = null
        var savedMimeType: String? = null
        var savedBytes: ByteArray? = null
        var saveCount: Int = 0

        override fun saveStream(
            fileName: String,
            mimeType: String,
            writer: (java.io.OutputStream) -> Long,
        ): SavedDownloadFile {
            val out = ByteArrayOutputStream()
            val count = writer(out)
            saveCount++
            savedFileName = fileName
            savedMimeType = mimeType
            savedBytes = out.toByteArray()
            return SavedDownloadFile(
                contentUri = "content://media/external/downloads/${100 + saveCount}",
                displayName = fileName,
                byteCount = count,
            )
        }
    }

    /**
     * Simulates split TCP reads (returning 2 bytes per read) to verify magic-byte sniffing handles
     * fragmented network buffers accurately.
     */
    private class SplitChunkInputStream(private val data: ByteArray, private val step: Int = 2) : InputStream() {
        private var pos = 0
        override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val count = minOf(step, len, data.size - pos)
            System.arraycopy(data, pos, b, off, count)
            pos += count
            return count
        }
    }

    private class FakeHttpURLConnection(
        url: URL,
        private val status: Int,
        private val headers: Map<String, String>,
        private val body: ByteArray,
    ) : HttpURLConnection(url) {
        val capturedRequestHeaders = LinkedHashMap<String, String>()

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) {
                capturedRequestHeaders[key] = value
            }
            super.setRequestProperty(key, value)
        }

        override fun getResponseCode(): Int = status
        override fun getHeaderField(name: String?): String? {
            if (name == null) return null
            return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }

        override fun getInputStream(): InputStream = SplitChunkInputStream(body, step = 2)
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
    }

    @Test
    fun `DataUriDownloadParser decodes encrypted PDF base64 with whitespace and percent-encoded breaks`() {
        val encryptedPdf = "%PDF-1.7\n1 0 obj<</Encrypt 2 0 R>>endobj\n\u0000\u00FF\u007Fbinary\n%%EOF"
            .toByteArray(Charsets.ISO_8859_1)
        val b64 = Base64.getEncoder().encodeToString(encryptedPdf)
        val noisy = b64.substring(0, 12) + "%0A" + b64.substring(12, 24) + " \n" + b64.substring(24)

        val parsed = DataUriDownloadParser.parse("data:application/pdf;base64,$noisy")
        assertNotNull(parsed)
        assertEquals("application/pdf", parsed!!.mimeType)
        assertArrayEquals(encryptedPdf, parsed.bytes)

        val csv = DataUriDownloadParser.parse("data:text/csv,name%2Cvalue%0Aalice%2C42")
        assertNotNull(csv)
        assertEquals("text/csv", csv!!.mimeType)
        assertEquals("name,value\nalice,42", csv.bytes.toString(Charsets.UTF_8))

        // Enforces size limit cleanly
        assertNull(DataUriDownloadParser.parse("data:application/pdf;base64,$b64", maxBytes = 8))
        assertNull(DataUriDownloadParser.parse("https://example.com/file.pdf"))
    }

    @Test
    fun `MagicByteMimeSniffer identifies encrypted PDF header and blocks HTML masquerading as PDF`() {
        val pdfBytes = "%PDF-1.6\nencrypted-stream".toByteArray(Charsets.ISO_8859_1)
        assertEquals("application/pdf", MagicByteMimeSniffer.sniff(pdfBytes))
        assertEquals("image/png", MagicByteMimeSniffer.sniff(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertEquals("image/jpeg", MagicByteMimeSniffer.sniff(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))

        val htmlBytes = "<!DOCTYPE html><html><body>Please sign in</body></html>".toByteArray()
        assertTrue(
            MagicByteMimeSniffer.isUnexpectedHtmlForExpectedPdf(
                expectedMime = "application/pdf",
                expectedFileName = "EAadhaar.pdf",
                responseMime = "text/html; charset=utf-8",
                firstBytes = htmlBytes,
                firstLen = htmlBytes.size,
            ),
        )
        assertFalse(
            MagicByteMimeSniffer.isUnexpectedHtmlForExpectedPdf(
                expectedMime = "application/pdf",
                expectedFileName = "EAadhaar.pdf",
                responseMime = "text/html",
                firstBytes = pdfBytes,
                firstLen = pdfBytes.size,
            ),
        )
    }

    @Test
    fun `DownloadFileNameSanitizer prevents traversal and enforces pdf extension`() {
        assertEquals(
            "EAadhaar_1234.pdf",
            DownloadFileNameSanitizer.sanitizeAndResolve("../../EAadhaar_1234.pdf", "application/pdf"),
        )
        assertEquals(
            "EAadhaar_1234.pdf",
            DownloadFileNameSanitizer.sanitizeAndResolve("EAadhaar_1234.bin", "application/pdf"),
        )
        assertEquals(
            "EAadhaar_1234.pdf",
            DownloadFileNameSanitizer.sanitizeAndResolve("EAadhaar_1234", "application/pdf"),
        )
        assertEquals(
            "document.pdf",
            DownloadFileNameSanitizer.sanitizeAndResolve("   ", "application/pdf"),
        )
    }

    @Test
    fun `StrictOriginRefererPolicy strips paths cross-origin and blocks HTTPS to HTTP downgrade`() {
        assertEquals(
            "https://myaadhaar.uidai.gov.in/download?step=2",
            StrictOriginRefererPolicy.computeReferer(
                refererUrl = "https://myaadhaar.uidai.gov.in/download?step=2#done",
                targetUrl = "https://myaadhaar.uidai.gov.in/api/pdf",
            ),
        )
        assertEquals(
            "https://myaadhaar.uidai.gov.in/",
            StrictOriginRefererPolicy.computeReferer(
                refererUrl = "https://myaadhaar.uidai.gov.in/secret/path?otp=123",
                targetUrl = "https://tathya.uidai.gov.in/downloadAadhaarService/api",
            ),
        )
        assertNull(
            StrictOriginRefererPolicy.computeReferer(
                refererUrl = "https://myaadhaar.uidai.gov.in/download",
                targetUrl = "http://insecure.example/file.pdf",
            ),
        )
    }

    @Test
    fun `saveDataUriDownload preserves encrypted e-Aadhaar PDF bytes and upgrades octet-stream to pdf`() {
        val sink = RecordingSink()
        val pdfBytes = "%PDF-1.7\n1 0 obj<</Encrypt 9 0 R>>endobj\n%%EOF".toByteArray(Charsets.ISO_8859_1)
        val dataUrl = "data:application/octet-stream;base64,${Base64.getEncoder().encodeToString(pdfBytes)}"

        val outcome = BrowserDownloadManager.saveDataUriDownload(
            event = EngineSessionEvent.DownloadRequested(
                url = dataUrl,
                mimeType = "application/octet-stream",
                contentLength = -1L,
                refererUrl = "https://myaadhaar.uidai.gov.in/portal",
                suggestedFileName = "EAadhaar_5678.bin",
            ),
            sink = sink,
        )

        assertTrue(outcome is BrowserDownloadOutcome.Completed)
        val record = (outcome as BrowserDownloadOutcome.Completed).record
        assertEquals("EAadhaar_5678.pdf", record.fileName)
        assertEquals("application/pdf", record.mimeType)
        assertEquals("myaadhaar.uidai.gov.in", record.originDomain)
        assertTrue(record.url.startsWith("content://media/external/downloads/"))
        assertEquals(-1L, record.downloadManagerId)
        assertArrayEquals(pdfBytes, sink.savedBytes)
    }

    @Test
    fun `handleInlineBlobReady sniffs encrypted PDF from untyped blob temp file and deletes temp file`() {
        val sink = RecordingSink()
        val pdfBytes = "%PDF-1.5\n/Filter /Standard\nEncryptedBodyBytes\n%%EOF".toByteArray(Charsets.ISO_8859_1)
        val tempFile = File(tempFolder.root, "blob-test.part").apply { writeBytes(pdfBytes) }

        val outcome = BrowserDownloadManager.handleInlineBlobReady(
            event = EngineSessionEvent.InlineDownloadReady(
                tempFilePath = tempFile.absolutePath,
                fileName = "EAadhaar_Masked",
                mimeType = "application/octet-stream",
                originDomain = "myaadhaar.uidai.gov.in",
                byteCount = pdfBytes.size.toLong(),
            ),
            sink = sink,
        )
        assertTrue(outcome is BrowserDownloadOutcome.Completed)
        val record = (outcome as BrowserDownloadOutcome.Completed).record
        assertEquals("EAadhaar_Masked.pdf", record.fileName)
        assertEquals("application/pdf", record.mimeType)
        assertEquals("myaadhaar.uidai.gov.in", record.originDomain)
        assertArrayEquals(pdfBytes, sink.savedBytes)
        assertFalse("Temp blob file must be deleted after saving to MediaStore", tempFile.exists())
    }

    @Test
    fun `downloadHttpToMediaStore sends same-origin cookies and NEVER leaks cookies across cross-origin redirect`() {
        val pdfBytes = "%PDF-1.7\n1 0 obj<</Encrypt 5 0 R>>endobj\n%%EOF".toByteArray(Charsets.ISO_8859_1)
        val recordedConnections = mutableListOf<FakeHttpURLConnection>()

        val opener: (URL) -> HttpURLConnection = { url ->
            val conn = when (url.toString()) {
                "https://myaadhaar.uidai.gov.in/start-download" -> FakeHttpURLConnection(
                    url = url,
                    status = 302,
                    headers = mapOf("Location" to "https://cdn-files.example.net/final-blob"),
                    body = ByteArray(0),
                )
                "https://cdn-files.example.net/final-blob" -> FakeHttpURLConnection(
                    url = url,
                    status = 200,
                    headers = mapOf(
                        "Content-Type" to "application/octet-stream",
                        "Content-Disposition" to "attachment; filename=\"EAadhaar_Auth.pdf\"",
                    ),
                    body = pdfBytes,
                )
                "https://myaadhaar.uidai.gov.in/expired-html" -> FakeHttpURLConnection(
                    url = url,
                    status = 200,
                    headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                    body = "<html><body>Session expired - login again</body></html>".toByteArray(),
                )
                else -> throw AssertionError("Unexpected URL: $url")
            }
            recordedConnections += conn
            conn
        }

        val cookieJar: (String) -> String? = { url ->
            if (url.startsWith("https://myaadhaar.uidai.gov.in/")) {
                "UIDAI_SESSION=secret_token_A"
            } else {
                null
            }
        }

        val sink = RecordingSink()
        val outcome = BrowserDownloadManager.downloadHttpToMediaStore(
            event = EngineSessionEvent.DownloadRequested(
                url = "https://myaadhaar.uidai.gov.in/start-download",
                mimeType = "application/pdf",
                contentLength = -1L,
                userAgent = "FocalTest/1.0",
                refererUrl = "https://myaadhaar.uidai.gov.in/dashboard/step2",
            ),
            cookieProvider = cookieJar,
            sink = sink,
            connectionOpener = opener,
        )

        assertTrue("Expected Completed, got $outcome", outcome is BrowserDownloadOutcome.Completed)
        val record = (outcome as BrowserDownloadOutcome.Completed).record
        assertEquals(2, recordedConnections.size)

        // Hop 1 (same origin): gets session cookie, full same-origin Referer, and disables auto-redirects
        val hop1 = recordedConnections[0]
        assertFalse(hop1.instanceFollowRedirects)
        assertEquals("UIDAI_SESSION=secret_token_A", hop1.capturedRequestHeaders["Cookie"])
        assertEquals("https://myaadhaar.uidai.gov.in/dashboard/step2", hop1.capturedRequestHeaders["Referer"])
        assertEquals("FocalTest/1.0", hop1.capturedRequestHeaders["User-Agent"])

        // Hop 2 (cross origin): NEVER receives Origin A's Cookie, Referer stripped to origin only
        val hop2 = recordedConnections[1]
        assertFalse(hop2.instanceFollowRedirects)
        assertNull("Origin A cookie must NEVER leak across cross-origin redirect", hop2.capturedRequestHeaders["Cookie"])
        assertEquals("https://myaadhaar.uidai.gov.in/", hop2.capturedRequestHeaders["Referer"])

        // Split-packet stream still sniffed %PDF- and saved exact bytes
        assertEquals("EAadhaar_Auth.pdf", record.fileName)
        assertEquals("application/pdf", record.mimeType)
        assertEquals("myaadhaar.uidai.gov.in", record.originDomain)
        assertArrayEquals(pdfBytes, sink.savedBytes)

        // Expired session returning HTML login page is rejected instead of saving broken .pdf
        val htmlSink = RecordingSink()
        val htmlOutcome = BrowserDownloadManager.downloadHttpToMediaStore(
            event = EngineSessionEvent.DownloadRequested(
                url = "https://myaadhaar.uidai.gov.in/expired-html",
                mimeType = "application/pdf",
                contentLength = -1L,
                suggestedFileName = "EAadhaar.pdf",
            ),
            cookieProvider = cookieJar,
            sink = htmlSink,
            connectionOpener = opener,
        )
        assertTrue("Expected Failed for HTML-instead-of-PDF, got $htmlOutcome", htmlOutcome is BrowserDownloadOutcome.Failed)
        assertEquals(0, htmlSink.saveCount)
    }

    @Test
    fun `a name the user chose wins over the server's name but keeps the real file type`() {
        val sink = RecordingSink()
        val outcome = BrowserDownloadManager.downloadHttpToMediaStore(
            event = EngineSessionEvent.DownloadRequested("https://a.example/get", "application/octet-stream", -1L),
            cookieProvider = { null },
            sink = sink,
            connectionOpener = { url ->
                FakeHttpURLConnection(
                    url = url,
                    status = 200,
                    headers = mapOf("Content-Disposition" to "attachment; filename=\"x81.pdf\""),
                    body = "%PDF-1.7 body".toByteArray(),
                )
            },
            chosenName = "Rent November.bin",
        )
        assertTrue("$outcome", outcome is BrowserDownloadOutcome.Completed)
        assertEquals("Rent November.pdf", sink.savedFileName)
    }
}
