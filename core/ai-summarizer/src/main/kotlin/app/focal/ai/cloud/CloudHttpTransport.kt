package app.focal.ai.cloud

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/** Raw HTTP outcome. For successful streaming POSTs [body] is empty (lines went to the callback). */
data class CloudHttpResponse(
    val status: Int,
    val body: String,
) {
    val isSuccess: Boolean get() = status in 200..299
}

/**
 * Minimal blocking HTTP seam so the assistant logic stays pure-JVM testable with fakes.
 * Implementations must be called from a background dispatcher.
 */
interface CloudHttpTransport {
    fun get(url: String, headers: Map<String, String>): CloudHttpResponse

    fun post(url: String, headers: Map<String, String>, jsonBody: String): CloudHttpResponse

    /**
     * POSTs [jsonBody] and, on a 2xx status, invokes [onLine] for every response line as it
     * arrives (Server-Sent Events). Non-2xx responses return their full error body instead.
     * [isCancelled] is polled between lines so coroutine cancellation closes the socket promptly.
     */
    fun postStreaming(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        isCancelled: () -> Boolean,
        onLine: (String) -> Unit,
    ): CloudHttpResponse
}

/** Dependency-free [HttpURLConnection] transport (respects the system proxy / user CAs). */
class UrlConnectionCloudTransport(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 75_000,
) : CloudHttpTransport {

    override fun get(url: String, headers: Map<String, String>): CloudHttpResponse {
        val conn = open(url, "GET", headers)
        return try {
            val status = conn.responseCode
            CloudHttpResponse(status, readFully(conn, status))
        } finally {
            conn.disconnect()
        }
    }

    override fun post(url: String, headers: Map<String, String>, jsonBody: String): CloudHttpResponse {
        val conn = open(url, "POST", headers)
        return try {
            writeBody(conn, jsonBody)
            val status = conn.responseCode
            CloudHttpResponse(status, readFully(conn, status))
        } finally {
            conn.disconnect()
        }
    }

    override fun postStreaming(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        isCancelled: () -> Boolean,
        onLine: (String) -> Unit,
    ): CloudHttpResponse {
        val conn = open(url, "POST", headers + ("Accept" to "text/event-stream"))
        try {
            writeBody(conn, jsonBody)
            val status = conn.responseCode
            if (status !in 200..299) {
                return CloudHttpResponse(status, readFully(conn, status))
            }
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (!isCancelled()) {
                    val line = reader.readLine() ?: break
                    onLine(line)
                }
            }
            return CloudHttpResponse(status, "")
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String, method: String, headers: Map<String, String>): HttpURLConnection {
        require(url.startsWith("https://")) { "Cloud AI requests must use HTTPS" }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        conn.instanceFollowRedirects = false
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    private fun writeBody(conn: HttpURLConnection, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
    }

    private fun readFully(conn: HttpURLConnection, status: Int): String {
        val stream = try {
            if (status in 200..299) conn.inputStream else conn.errorStream
        } catch (_: IOException) {
            conn.errorStream
        } ?: return ""
        return stream.use { input ->
            val maxBytes = 64_000
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4_096)
            var remaining = maxBytes
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
            out.toString(StandardCharsets.UTF_8.name())
        }
    }
}
