package app.focal.adblock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AdblockControllerTest {

    @Test
    fun `BlockDecision defaults and singleton constants match public contract`() {
        val defaultAllow = BlockDecision(matched = false)
        assertEquals(BlockDecision.ALLOW, defaultAllow)
        assertFalse(defaultAllow.important)
        assertNull(defaultAllow.redirectBody)

        val defaultBlock = BlockDecision(matched = true)
        assertEquals(BlockDecision.BLOCK, defaultBlock)
        assertFalse(defaultBlock.important)
        assertNull(defaultBlock.redirectBody)
    }

    @Test
    fun `ZeroAllocationEmptyInputStream is reusable and lock-free across closes`() {
        val stream = AdblockWebResponses.ZeroAllocationEmptyInputStream
        assertEquals(0, stream.available())
        assertEquals(-1, stream.read())
        assertEquals(0, stream.read(ByteArray(8), 0, 0))
        assertEquals(-1, stream.read(ByteArray(8), 0, 8))
        stream.close()
        // Remains reusable after close() across concurrent WebView worker threads
        assertEquals(-1, stream.read())
        assertEquals(0, AdblockWebResponses.EMPTY_RESPONSE_BYTES.size)
    }

    /** An empty `200 OK` made nba.com parse nothing as JSON and throw. */
    @Test
    fun `blocked requests fail for the page, and blocked frames stay empty`() {
        assertEquals(403, AdblockWebResponses.blockedStatus(isFrame = false).first)
        assertEquals(200, AdblockWebResponses.blockedStatus(isFrame = true).first)
        assertTrue(
            "with this header, fetch and XHR would report success",
            AdblockWebResponses.BLOCKED_HEADERS.keys.none { it.equals("Access-Control-Allow-Origin", ignoreCase = true) },
        )
        assertEquals("*", AdblockWebResponses.SURROGATE_HEADERS["Access-Control-Allow-Origin"])
    }

    @Test
    fun `parseBase64DataUri decodes surrogate redirect payloads accurately`() {
        val parsed = AdblockWebResponses.parseBase64DataUri(
            "data:application/javascript;base64,KGZ1bmN0aW9uKCl7fSkoKTs=",
        )
        assertNotNull(parsed)
        assertEquals("application/javascript", parsed!!.first)
        assertArrayEquals("(function(){})();".toByteArray(Charsets.UTF_8), parsed.second)
    }

    @Test
    fun `NativeAdblockController supports idempotent AutoCloseable lifecycle and URL canonicalization`() {
        val controller = NativeAdblockController(autoLoadNativeLibrary = false)
        assertEquals(0L, controller.totalBlockedCount.value)

        val cleaned = controller.cleanTrackingUrl(
            "https://focal.app:8443/blog/120hz?id=7&utm_source=x&fbclid=abc123#benchmarks",
        )
        assertEquals("https://focal.app:8443/blog/120hz?id=7#benchmarks", cleaned.cleanUrl)
        assertEquals(listOf("utm_source", "fbclid"), cleaned.strippedParams)

        assertEquals(
            "",
            controller.cosmeticCssForClassesAndIds(
                url = "https://focal.app/",
                classes = listOf("ad-slot", "sponsored-content"),
                ids = listOf("ad-leaderboard"),
            ),
        )

        // Idempotent close()
        controller.close()
        controller.close()

        assertEquals(
            BlockDecision.ALLOW,
            controller.checkNetworkRequest(
                "https://doubleclick.net/ad.js",
                "https://focal.app/",
                "script",
            ),
        )
        assertEquals("", controller.cosmeticCssForUrl("https://focal.app/"))
    }

    @Test
    fun `AdblockController default cosmeticCssForClassesAndIds keeps test doubles source compatible`() {
        val stub = object : AdblockController {
            override val totalBlockedCount: StateFlow<Long> = MutableStateFlow(0L)
            override fun checkNetworkRequest(
                requestUrl: String,
                sourceUrl: String,
                resourceType: String,
            ): BlockDecision = BlockDecision.ALLOW

            override fun cosmeticCssForUrl(url: String): String = ""
            override fun cleanTrackingUrl(rawUrl: String): CleanedUrlResult =
                CleanedUrlResult(rawUrl, emptyList())
        }

        assertEquals(
            "",
            stub.cosmeticCssForClassesAndIds(
                url = "https://example.org/",
                classes = listOf("ad-banner"),
                ids = listOf("google_ads_frame"),
            ),
        )
    }

    @Test
    fun `encodeTabSeparatedTokens and initializeOrLoadCache handle edge cases safely`() = runTest {
        assertEquals("", NativeAdblockController.encodeTabSeparatedTokens(emptyList()))
        assertEquals("", NativeAdblockController.encodeTabSeparatedTokens(listOf("", "   ")))
        assertEquals(
            "ad-slot\tsponsor-box\tpromo",
            NativeAdblockController.encodeTabSeparatedTokens(
                listOf("  ad-slot ", "", "sponsor-box", "   ", "promo"),
            ),
        )

        val tempDir = Files.createTempDirectory("focal-adblock-test").toFile()
        try {
            val cacheFile = tempDir.resolve("engine_snapshot.dat")
            val controller = NativeAdblockController(autoLoadNativeLibrary = false)
            controller.initializeOrLoadCache(cacheFile)
            controller.close()
            // Calling initializeOrLoadCache after close() is a safe no-op
            controller.initializeOrLoadCache(cacheFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ENGINE_CACHE_VERSION is 4 and resolves versioned v4 cache filenames`() {
        assertEquals(4, NativeAdblockController.ENGINE_CACHE_VERSION)
        assertEquals("focal_adblock_engine_v4.dat", NativeAdblockController.VERSIONED_CACHE_FILENAME)
        assertEquals(
            "focal_adblock_engine_v4.dat",
            NativeAdblockController.resolveVersionedCacheFile(File("focal_adblock_engine_v2.dat")).name,
        )
        assertEquals(
            "focal_adblock_engine_v4.dat",
            NativeAdblockController.resolveVersionedCacheFile(File("focal_adblock_engine.dat")).name,
        )
    }

    @Test
    fun `AdblockController includeCookieBanners overloads remain backward-compatible for existing mocks`() {
        val stub = object : AdblockController {
            override val totalBlockedCount: StateFlow<Long> = MutableStateFlow(0L)
            override fun checkNetworkRequest(
                requestUrl: String,
                sourceUrl: String,
                resourceType: String,
            ): BlockDecision = BlockDecision.BLOCK

            override fun cosmeticCssForUrl(url: String): String = ".stub { display: none !important; }"
            override fun cleanTrackingUrl(rawUrl: String): CleanedUrlResult =
                CleanedUrlResult(rawUrl, emptyList())
        }

        assertEquals(
            BlockDecision.BLOCK,
            stub.checkNetworkRequest(
                requestUrl = "https://cdn.cookielaw.org/otSDKStub.js",
                sourceUrl = "https://example.org/",
                resourceType = "script",
                includeCookieBanners = false,
            ),
        )
        assertEquals(
            ".stub { display: none !important; }",
            stub.cosmeticCssForUrl("https://example.org/", includeCookieBanners = false),
        )
        assertEquals(
            "",
            stub.cosmeticCssForClassesAndIds(
                url = "https://example.org/",
                classes = listOf("qc-cmp2-container"),
                ids = listOf("onetrust-consent-sdk"),
                includeCookieBanners = true,
            ),
        )
    }

    @Test
    fun `NativeAdblockController JVM fallback blocks third-party cookie CMPs, respects toggle and first-party, and bounds allow cache`() {
        val controller = NativeAdblockController(autoLoadNativeLibrary = false)
        try {
            // Third-party CMP scripts blocked when includeCookieBanners = true
            val didomi = controller.checkNetworkRequest(
                requestUrl = "https://sdk.privacy-center.org/loader.js",
                sourceUrl = "https://news.example.com/story",
                resourceType = "script",
                includeCookieBanners = true,
            )
            assertTrue(didomi.matched)

            val cookiebot = controller.checkNetworkRequest(
                requestUrl = "https://consent.cookiebot.com/uc.js",
                sourceUrl = "https://blog.example.org/post",
                resourceType = "script",
                includeCookieBanners = true,
            )
            assertTrue(cookiebot.matched)

            // Sites can wait for the main OneTrust script, so only its banner is hidden
            assertFalse(
                controller.checkNetworkRequest(
                    requestUrl = "https://cdn.cookielaw.org/scripttemplates/otSDKStub.js",
                    sourceUrl = "https://news.example.com/story",
                    resourceType = "script",
                    includeCookieBanners = true,
                ).matched,
            )

            // Repeated identical blocked request must NOT be cached -> totalBlockedCount increments exactly
            assertTrue(
                controller.checkNetworkRequest(
                    requestUrl = "https://sdk.privacy-center.org/loader.js",
                    sourceUrl = "https://news.example.com/story",
                    resourceType = "script",
                    includeCookieBanners = true,
                ).matched,
            )
            assertEquals(3L, controller.totalBlockedCount.value)

            // Toggling includeCookieBanners = false allows those exact requests without incrementing counter
            assertFalse(
                controller.checkNetworkRequest(
                    requestUrl = "https://sdk.privacy-center.org/loader.js",
                    sourceUrl = "https://news.example.com/story",
                    resourceType = "script",
                    includeCookieBanners = false,
                ).matched,
            )
            assertFalse(
                controller.checkNetworkRequest(
                    requestUrl = "https://consent.cookiebot.com/uc.js",
                    sourceUrl = "https://blog.example.org/post",
                    resourceType = "script",
                    includeCookieBanners = false,
                ).matched,
            )
            assertEquals(3L, controller.totalBlockedCount.value)

            // First-party request on CMP vendor site must NEVER be blocked
            assertFalse(
                controller.checkNetworkRequest(
                    requestUrl = "https://cdn-ukwest.onetrust.com/scripttemplates/otSDKStub.js",
                    sourceUrl = "https://www.onetrust.com/products/",
                    resourceType = "script",
                    includeCookieBanners = true,
                ).matched,
            )

            // Script-only CMP rule respects resource type
            assertTrue(
                controller.checkNetworkRequest(
                    requestUrl = "https://app.termly.io/embed.min.js",
                    sourceUrl = "https://shop.example.com/",
                    resourceType = "script",
                    includeCookieBanners = true,
                ).matched,
            )
            assertFalse(
                controller.checkNetworkRequest(
                    requestUrl = "https://app.termly.io/embed.min.js",
                    sourceUrl = "https://shop.example.com/",
                    resourceType = "image",
                    includeCookieBanners = true,
                ).matched,
            )

            // Cosmetic CSS fallback honors includeCookieBanners toggle
            val cssWithCookies = controller.cosmeticCssForUrl("https://news.example.com/", includeCookieBanners = true)
            assertTrue(cssWithCookies.contains("#onetrust-consent-sdk { display: none !important; }"))
            assertTrue(cssWithCookies.contains(".qc-cmp2-container { display: none !important; }"))
            assertEquals("", controller.cosmeticCssForUrl("https://news.example.com/", includeCookieBanners = false))

            val dynamicWithCookies = controller.cosmeticCssForClassesAndIds(
                url = "https://news.example.com/",
                classes = listOf("qc-cmp2-container", "benign-class"),
                ids = listOf("onetrust-banner-sdk"),
                includeCookieBanners = true,
            )
            assertTrue(dynamicWithCookies.contains(".qc-cmp2-container { display: none !important; }"))
            assertTrue(dynamicWithCookies.contains("#onetrust-banner-sdk { display: none !important; }"))
            assertEquals(
                "",
                controller.cosmeticCssForClassesAndIds(
                    url = "https://news.example.com/",
                    classes = listOf("qc-cmp2-container"),
                    ids = listOf("onetrust-banner-sdk"),
                    includeCookieBanners = false,
                ),
            )

            // Bounded allowlist cache evicts cleanly once reaching MAX_ALLOW_CACHE_ENTRIES
            for (i in 0 until NativeAdblockController.MAX_ALLOW_CACHE_ENTRIES + 50) {
                assertFalse(
                    controller.checkNetworkRequest(
                        requestUrl = "https://cdn.example.com/static/chunk-$i.js",
                        sourceUrl = "https://app.example.com/home",
                        resourceType = "script",
                        includeCookieBanners = true,
                    ).matched,
                )
            }
            assertTrue(controller.allowCacheSizeForTesting() in 1..NativeAdblockController.MAX_ALLOW_CACHE_ENTRIES)
        } finally {
            controller.close()
        }
        assertEquals(0, controller.allowCacheSizeForTesting())
    }

    @Test
    fun `RustAdblockBridge resourceTypeToCode and decodeBlockDecisionV2 match native protocol`() {
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_OTHER, RustAdblockBridge.resourceTypeToCode(""))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_OTHER, RustAdblockBridge.resourceTypeToCode("other"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_SCRIPT, RustAdblockBridge.resourceTypeToCode("SCRIPT"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_IMAGE, RustAdblockBridge.resourceTypeToCode("image"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_STYLESHEET, RustAdblockBridge.resourceTypeToCode("stylesheet"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_XMLHTTPREQUEST, RustAdblockBridge.resourceTypeToCode("xhr"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_SUBDOCUMENT, RustAdblockBridge.resourceTypeToCode("sub_frame"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_DOCUMENT, RustAdblockBridge.resourceTypeToCode("main_frame"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_FONT, RustAdblockBridge.resourceTypeToCode("font"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_MEDIA, RustAdblockBridge.resourceTypeToCode("media"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_WEBSOCKET, RustAdblockBridge.resourceTypeToCode("websocket"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_PING, RustAdblockBridge.resourceTypeToCode("beacon"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_OBJECT, RustAdblockBridge.resourceTypeToCode("object"))
        assertEquals(RustAdblockBridge.RESOURCE_TYPE_FETCH, RustAdblockBridge.resourceTypeToCode("fetch"))

        assertEquals(BlockDecision.BLOCK, NativeAdblockController.decodeBlockDecisionV2("0"))
        assertEquals(BlockDecision.BLOCK_IMPORTANT, NativeAdblockController.decodeBlockDecisionV2("1"))
        assertEquals(
            BlockDecision(matched = true, important = false, redirectBody = "data:application/javascript;base64,e30="),
            NativeAdblockController.decodeBlockDecisionV2("0|data:application/javascript;base64,e30="),
        )
        assertEquals(
            BlockDecision(matched = true, important = true, redirectBody = "data:text/plain;base64,"),
            NativeAdblockController.decodeBlockDecisionV2("1|data:text/plain;base64,"),
        )
    }
}
