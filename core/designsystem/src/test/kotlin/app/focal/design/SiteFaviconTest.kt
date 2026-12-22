package app.focal.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress

class SiteFaviconTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `normalizeHost extracts clean domain across URLs, search templates, and mobile subdomains`() {
        assertEquals("imdb.com", FaviconCache.normalizeHost("https://www.imdb.com/find/?q=%s"))
        assertEquals("en.wikipedia.org", FaviconCache.normalizeHost("https://en.wikipedia.org/w/index.php?search=%s"))
        assertEquals("youtube.com", FaviconCache.normalizeHost("https://m.youtube.com"))
        assertEquals("news.ycombinator.com", FaviconCache.normalizeHost("https://news.ycombinator.com"))
        assertEquals("developer.android.com", FaviconCache.normalizeHost("https://developer.android.com/jetpack"))
        assertEquals("google.com", FaviconCache.normalizeHost("google.com"))
        assertEquals("", FaviconCache.normalizeHost("about:blank"))
        assertEquals("", FaviconCache.normalizeHost("focal-pair://v1?secret=abc"))
    }

    @Test
    fun `resolveBuiltInMark maps seeded pins and double-space shortcuts accurately`() {
        assertEquals(BuiltInFaviconMark.IMDB, FaviconCache.resolveBuiltInMark("https://www.imdb.com"))
        assertEquals(BuiltInFaviconMark.GITHUB, FaviconCache.resolveBuiltInMark("https://github.com"))
        assertEquals(BuiltInFaviconMark.HACKER_NEWS, FaviconCache.resolveBuiltInMark("https://news.ycombinator.com"))
        assertEquals(BuiltInFaviconMark.HACKER_NEWS, FaviconCache.resolveBuiltInMark("https://hn.algolia.com/?q=%s"))
        assertEquals(BuiltInFaviconMark.WIKIPEDIA, FaviconCache.resolveBuiltInMark("https://en.wikipedia.org"))
        assertEquals(BuiltInFaviconMark.ANDROID_DEV, FaviconCache.resolveBuiltInMark("https://developer.android.com"))
        assertEquals(BuiltInFaviconMark.REDDIT, FaviconCache.resolveBuiltInMark("https://www.reddit.com"))
        assertEquals(BuiltInFaviconMark.YOUTUBE, FaviconCache.resolveBuiltInMark("https://m.youtube.com"))
        assertEquals(BuiltInFaviconMark.ARS_TECHNICA, FaviconCache.resolveBuiltInMark("https://arstechnica.com"))
        assertEquals(BuiltInFaviconMark.RUST_DOCS, FaviconCache.resolveBuiltInMark("https://docs.rs"))
        assertEquals(BuiltInFaviconMark.GOOGLE, FaviconCache.resolveBuiltInMark("https://www.google.com"))
        assertNull(FaviconCache.resolveBuiltInMark("https://linear.app"))
    }

    @Test
    fun `buildOriginIconCandidates prioritizes explicit iconUrl and apple-touch-icon before favicon_ico`() {
        val candidates = FaviconCache.buildOriginIconCandidates(
            host = "linear.app",
            explicitIconUrl = "https://linear.app/static/apple-touch-icon.png",
        )
        assertEquals("https://linear.app/static/apple-touch-icon.png", candidates[0])
        assertEquals("https://linear.app/apple-touch-icon.png", candidates[1])
        assertEquals("https://linear.app/favicon.ico", candidates[2])
        assertTrue(candidates.contains("https://www.linear.app/favicon.ico"))
    }

    @Test
    fun `findEmbeddedPngOffset locates PNG signature inside multi-entry ICO byte buffer`() {
        val fakeIcoHeader = ByteArray(22) { 0x00 }
        val pngMagic = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
        val combined = fakeIcoHeader + pngMagic
        assertEquals(22, FaviconCache.findEmbeddedPngOffset(combined))
        assertEquals(-1, FaviconCache.findEmbeddedPngOffset(ByteArray(32) { 0x11 }))
    }

    @Test
    fun `SSRF guard blocks private, loopback, link-local, CGNAT, ULA, multicast, 0_0_0_0_8, and IPv4-mapped IPv6`() {
        val blockedIps = listOf(
            byteArrayOf(0, 0, 0, 0), // 0.0.0.0/8
            byteArrayOf(0, 1, 2, 3), // 0.0.0.0/8
            byteArrayOf(10, 0, 0, 1), // RFC 1918
            byteArrayOf(100, 64, 0, 1), // CGNAT start
            byteArrayOf(100, 127, 255.toByte(), 254.toByte()), // CGNAT end
            byteArrayOf(127, 0, 0, 1), // Loopback
            byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()), // Metadata / link-local
            byteArrayOf(172.toByte(), 16, 0, 1), // RFC 1918
            byteArrayOf(192.toByte(), 168.toByte(), 1, 1), // RFC 1918
            byteArrayOf(224.toByte(), 0, 0, 1), // Multicast
            byteArrayOf(240.toByte(), 0, 0, 1), // Reserved
            // IPv6 loopback ::1
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            // IPv6 ULA fc00::1 and fd12::1
            byteArrayOf(0xFC.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            byteArrayOf(0xFD.toByte(), 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            // IPv6 link-local fe80::1
            byteArrayOf(0xFE.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            // IPv6 multicast ff02::1
            byteArrayOf(0xFF.toByte(), 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            // IPv4-mapped IPv6 ::ffff:127.0.0.1
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1),
            // IPv4-mapped IPv6 ::ffff:100.64.0.1 (CGNAT)
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 100, 64, 0, 1),
            // IPv4-mapped IPv6 ::ffff:169.254.169.254
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(),
                169.toByte(), 254.toByte(), 169.toByte(), 254.toByte(),
            ),
        )
        for (raw in blockedIps) {
            assertTrue("Expected blocked IP bytes ${raw.contentToString()}", FaviconCache.isPrivateOrReservedIpBytes(raw))
            assertTrue(
                "Expected blocked InetAddress ${raw.contentToString()}",
                FaviconCache.isPrivateOrReservedAddress(InetAddress.getByAddress(raw)),
            )
        }

        val publicIps = listOf(
            byteArrayOf(1, 1, 1, 1),
            byteArrayOf(8, 8, 8, 8),
            byteArrayOf(100, 128.toByte(), 0, 1), // Just outside CGNAT 100.64.0.0/10
            byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
            // Public IPv6 2606:4700:4700::1111
            byteArrayOf(0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0x11, 0x11),
            // IPv4-mapped public IPv6 ::ffff:93.184.216.34
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 93, 184.toByte(), 216.toByte(), 34),
        )
        for (raw in publicIps) {
            assertFalse("Expected public IP bytes allowed ${raw.contentToString()}", FaviconCache.isPrivateOrReservedIpBytes(raw))
            assertFalse(
                "Expected public InetAddress allowed ${raw.contentToString()}",
                FaviconCache.isPrivateOrReservedAddress(InetAddress.getByAddress(raw)),
            )
        }

        // Local hostnames & numeric private literals must be blocked directly
        assertTrue(FaviconCache.isBlockedHost("localhost"))
        assertTrue(FaviconCache.isBlockedHost("sub.localhost"))
        assertTrue(FaviconCache.isBlockedHost("printer.local"))
        assertTrue(FaviconCache.isBlockedHost("metadata.google.internal"))
        assertTrue(FaviconCache.isBlockedHost("127.0.0.1"))
        assertTrue(FaviconCache.isBlockedHost("[::1]"))
        assertTrue(FaviconCache.isBlockedHost("100.64.0.1"))
        assertTrue(FaviconCache.isBlockedHost("[fc00::1]"))
        assertFalse(FaviconCache.isBlockedHost("1.1.1.1"))
    }

    @Test
    fun `redirect protocol check blocks HTTPS to HTTP downgrades and non-HTTP schemes`() {
        assertTrue(FaviconCache.isAllowedRedirectProtocolTransition("https", "https"))
        assertTrue(FaviconCache.isAllowedRedirectProtocolTransition("http", "https"))
        assertTrue(FaviconCache.isAllowedRedirectProtocolTransition("http", "http"))
        assertFalse(FaviconCache.isAllowedRedirectProtocolTransition("https", "http"))
        assertFalse(FaviconCache.isAllowedRedirectProtocolTransition("https", "file"))
        assertFalse(FaviconCache.isAllowedRedirectProtocolTransition("http", "javascript"))
    }

    @Test
    fun `pruneDiskCacheIfNeeded caps PNG count by oldest lastModified and preserves in-flight tmp files`() {
        val dir = File(tempFolder.root, "favicons").apply { mkdirs() }
        val baseTime = 1_700_000_000_000L
        for (i in 0 until 8) {
            File(dir, "icon_$i.png").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(baseTime + i * 1_000L)
            }
        }
        val activeTmp = File(dir, "icon_new.png.uuid.tmp").apply { writeBytes(byteArrayOf(4, 5)) }

        FaviconCache.pruneDiskCacheIfNeeded(dir, maxFiles = 3)

        val remainingPngs = dir.listFiles { f -> f.name.endsWith(".png") }?.map { it.name }?.sorted()
        assertEquals(listOf("icon_5.png", "icon_6.png", "icon_7.png"), remainingPngs)
        assertTrue("Active .tmp file must not be pruned", activeTmp.exists())

        val key1 = FaviconCache.buildExplicitCacheKey("example.com", "https://example.com/icon-a.png")
        val key2 = FaviconCache.buildExplicitCacheKey("example.com", "https://example.com/icon-b.png")
        assertNotEquals(key1, key2)
        assertTrue(key1.startsWith("example.com#"))
    }

    @Test
    fun `diskFileNameForHost returns deterministic 32-hex SHA-256 png names normalized across URLs`() {
        val f1 = FaviconCache.diskFileNameForHost("linear.app")
        val f2 = FaviconCache.diskFileNameForHost("https://www.linear.app/issues")
        val f3 = FaviconCache.diskFileNameForHost("stripe.com")
        assertEquals(f1, f2)
        assertNotEquals(f1, f3)
        assertTrue("Expected 32 hex chars + .png; got $f1", Regex("^[0-9a-f]{32}\\.png$").matches(f1))
    }

    @Test
    fun `BuiltInFaviconBitmapRenderer resolveMonogramText prefers shortCode then title then host safely on pure JVM`() {
        assertEquals(
            "HN",
            BuiltInFaviconBitmapRenderer.resolveMonogramText(
                title = "Hacker News",
                urlOrDomain = "https://news.ycombinator.com",
                shortCode = "hn",
            ),
        )
        assertEquals(
            "AT",
            BuiltInFaviconBitmapRenderer.resolveMonogramText(
                title = "Ars Technica",
                urlOrDomain = "https://arstechnica.com",
            ),
        )
        assertEquals(
            "LI",
            BuiltInFaviconBitmapRenderer.resolveMonogramText(
                title = "Linear",
                urlOrDomain = "https://linear.app",
            ),
        )
        assertEquals(
            "EX",
            BuiltInFaviconBitmapRenderer.resolveMonogramText(
                title = "   ",
                urlOrDomain = "https://www.example.org/docs",
            ),
        )
        assertEquals(
            "•",
            BuiltInFaviconBitmapRenderer.resolveMonogramText(
                title = "---",
                urlOrDomain = "about:blank",
            ),
        )
    }
}
