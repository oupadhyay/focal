package app.focal.engine.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieBannerRemoverScriptsTest {

    @Test
    fun `COOKIE_BANNER_REMOVER_JS is compact, has zero MutationObserver, and uses 4-pass self-terminating schedule`() {
        val script = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS
        val onceScript = CookieBannerRemoverScripts.RUN_COOKIE_BANNER_ONCE_JS

        assertTrue(
            "Expected compact document-start script (~8-12 KB), was ${script.length} chars",
            script.length in 7_500..12_500,
        )
        assertFalse(
            "Document-start cookie remover must NEVER install a persistent MutationObserver",
            script.contains("MutationObserver", ignoreCase = true),
        )
        assertFalse(
            "One-shot cookie remover must NEVER install a persistent MutationObserver",
            onceScript.contains("MutationObserver", ignoreCase = true),
        )
        assertTrue(script.contains("DOMContentLoaded"))
        assertTrue(script.contains("[50,450,1400,2800]"))
        assertTrue(script.contains("clearTimeout"))
        assertTrue(script.contains("window.__focalRunCookieRemoverOnce"))
        assertTrue(onceScript.contains("window.__focalRunCookieRemoverOnce"))
    }

    @Test
    fun `COOKIE_BANNER_REMOVER_JS gates execution to top frame and known CMP iframe hosts`() {
        val script = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS

        assertTrue(script.contains("window===window.top"))
        val expectedCmpHosts = listOf(
            "consent.trustarc.com",
            "cdn.privacy-mgmt.com",
            "consent.cookiebot.com",
            "cmp.quantcast.com",
            "sdk.privacy-center.org",
        )
        for (host in expectedCmpHosts) {
            assertTrue("Missing CMP iframe host allowlist entry: $host", script.contains(host))
        }
    }

    @Test
    fun `Stage A covers major CMP reject-all selectors and bounded 4-host Shadow DOM lookup`() {
        val script = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS

        val requiredSelectors = listOf(
            "#onetrust-reject-all-handler",
            "#CybotCookiebotDialogBodyButtonDecline",
            "#CybotCookiebotDialogBodyLevelButtonLevelOptinDeclineAll",
            "#didomi-notice-disagree-button",
            ".didomi-continue-without-agreeing",
            ".qc-cmp2-summary-buttons button[mode=\"secondary\"]",
            ".truste-decline-button",
            ".required",
            "button.sp_choice_type_13",
            ".cky-btn-reject",
            ".cmplz-deny",
            ".cn-decline",
            ".cm-btn-decline",
            ".osano-cm-denyAll",
            ".osano-cm-deny",
            ".iubenda-cs-reject-btn",
            ".fc-cta-do-not-consent",
            "#cookiescript_reject",
            "a[data-cookie-refuse]",
            "[data-testid=\"uc-deny-all-button\"]",
        )
        for (selector in requiredSelectors) {
            assertTrue("Missing Stage A CMP reject selector: $selector", script.contains(selector))
        }

        val requiredShadowHosts = listOf(
            "#usercentrics-root",
            "#cmpwrapper",
            "#didomi-host",
            "#axeptio_overlay",
        )
        for (host in requiredShadowHosts) {
            assertTrue("Missing bounded ShadowRoot host: $host", script.contains(host))
        }
        assertTrue(script.contains(".shadowRoot"))
    }

    @Test
    fun `Stage B enforces structural safety guards and first-party Deny auto-reject heuristic`() {
        val script = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS

        // Candidate scoping & 40-candidate cap
        assertTrue(script.contains("dialog[open]"))
        assertTrue(script.contains("[role=\"dialog\"]"))
        assertTrue(script.contains("[role=\"alertdialog\"]"))
        assertTrue(script.contains("[aria-modal=\"true\"]"))
        assertTrue(script.contains("MAX_CANDIDATES=40"))

        // Structural, size, length, and vocabulary guards
        assertTrue(script.contains("main,article,input[type=\"password\"]"))
        assertTrue(script.contains("rc.width<=80||rc.height<=24"))
        assertTrue(script.contains("txt.length<20||txt.length>2200"))
        assertTrue(script.contains("bodyLen*0.85"))
        assertTrue(script.contains("datenschutz"))
        assertTrue(script.contains("confidentialit"))
        assertTrue(script.contains("privacidad"))
        assertTrue(script.contains("consenso"))
        assertTrue(script.contains("privacybeleid"))

        // Reject-button allowlist (including worksinprogress.co 'Deny') and negative guard
        assertTrue(script.contains("deny"))
        assertTrue(script.contains("reject"))
        assertTrue(script.contains("decline"))
        assertTrue(script.contains("refuse"))
        assertTrue(script.contains("alle\\s+ablehnen"))
        assertTrue(script.contains("tout\\s+refuser"))
        assertTrue(script.contains("rechazar"))
        assertTrue(script.contains("rifiuta"))
        assertTrue(script.contains("weigeren"))
        assertTrue(script.contains("accept|allow|agree|delete|sign\\s*out|log\\s*out|unsubscribe|manage|settings|customize"))
    }

    @Test
    fun `Stage C includes +180ms fallback hide and strictly gated scroll-lock & backdrop recovery`() {
        val script = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS

        assertTrue(script.contains("},180);"))
        assertTrue(script.contains("setProperty('display','none','important')"))

        val scrollLockClasses = listOf(
            "onetrust-no-scroll",
            "didomi-popup-open",
            "qc-cmp2-showing",
            "sp-message-open",
            "cky-modal-open",
            "osano-cm-window--open",
            "iubenda-cs-visible",
            "modal-open",
            "no-scroll",
            "noscroll",
            "overflow-hidden",
        )
        for (cls in scrollLockClasses) {
            assertTrue("Missing scroll-lock recovery class: $cls", script.contains(cls))
        }
        assertTrue(script.contains("setProperty('overflow','auto','important')"))
        assertTrue(script.contains("setProperty('position','static','important')"))
        assertTrue(script.contains("setProperty('pointer-events','auto','important')"))
        assertTrue(script.contains("isEmptyOverlay(kids[k],999)"))
        assertTrue(script.contains("(window.innerWidth||1)*0.85"))
        assertTrue(script.contains("(window.innerHeight||1)*0.85"))
        assertTrue("the dimmed layer behind a removed dialog must go too", script.contains("if(box)clearBackdrop(box);"))
    }

    @Test
    fun `reject labels from real banners are recognized and accept labels are not`() {
        val script = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS
        val pattern = requireNotNull(Regex("var REJECT_RE=/(.+)/i;").find(script)).groupValues[1]
        val reject = Regex(pattern, RegexOption.IGNORE_CASE)
        listOf(
            "Reject additional cookies",
            "Reject all",
            "Reject all cookies",
            "Decline optional cookies",
            "Reject non-essential cookies",
            "Refuse",
            "Only necessary cookies",
        ).forEach { assertTrue(it, reject.containsMatchIn(it)) }
        listOf(
            "Accept additional cookies",
            "Accept necessary only",
            "Reject and pay",
            "Decline the invitation",
            "Cookies",
        ).forEach { assertFalse(it, reject.containsMatchIn(it)) }
    }

    @Test
    fun `Speedometer and memory guards stay intact in injected scripts, history store, and fragment detection`() {
        // Blob hook ignores synthetic untrusted clicks and caps tracked blobs to 32 MiB
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("if (!e || !e.isTrusted) return;"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("const MAX_TRACKED_TOTAL_BYTES = 33554432;"))
        assertTrue(FOCAL_BLOB_DOWNLOAD_HOOK_JS.contains("size === 0 || size > MAX_BLOB_BYTES"))

        // Stage A runs a single combined selector probe before looping through all CMP selectors,
        // and Stage B avoids unconditional bd.innerText layout thrash & getBoundingClientRect calls.
        val cookieJs = CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS
        assertTrue(cookieJs.contains("var CMP_SEL_ALL=CMP_SEL.join(',');"))
        val stageBStart = cookieJs.indexOf("function stageB(){")
        val stageBEnd = cookieJs.indexOf("function hasCmpLock(){")
        val stageBBody = cookieJs.substring(stageBStart, stageBEnd)
        assertTrue("Stage B must initialize bodyLen lazily (-1)", stageBBody.contains("bodyLen=-1"))
        val attrGuardIdx = stageBBody.indexOf("if(!dlg&&!ovp&&!ATTR_RE.test(sig))continue;")
        val rectIdx = stageBBody.indexOf("el.getBoundingClientRect()")
        val vocabIdx = stageBBody.indexOf("if(!VOCAB_RE.test(txt))continue;")
        val bodyInnerTextIdx = stageBBody.indexOf("bd.innerText")
        assertTrue("Cheap dlg/ovp/ATTR_RE guard must precede getBoundingClientRect()", attrGuardIdx in 0 until rectIdx)
        assertTrue("VOCAB_RE check must precede lazy bd.innerText layout read", vocabIdx in 0 until bodyInnerTextIdx)

        // Document-start bootstrap gates DOM listeners to top frame, skips same-origin subframe doc_start,
        // and defers DOMContentLoaded scan with requestIdleCallback
        val bootstrapJs = buildDocumentStartBootstrapJs("test-token-123")
        assertTrue(bootstrapJs.contains("if (window === window.top)"))
        assertTrue(bootstrapJs.contains("isSameOriginSubframe"))
        assertTrue(bootstrapJs.contains("requestIdleCallback(runDeferredScan, { timeout: 900 })"))

        // Fragment-only SPA transitions (e.g. Speedometer 3.1 #/active -> #/completed) detected cleanly
        assertTrue(
            WebViewSession.isFragmentOnlyChange(
                "https://browserbench.org/Speedometer3.1/#/active",
                "https://browserbench.org/Speedometer3.1/#/completed",
            ),
        )
        assertTrue(
            WebViewSession.isFragmentOnlyChange(
                "https://browserbench.org/Speedometer3.1/",
                "https://browserbench.org/Speedometer3.1/#/active",
            ),
        )
        assertFalse(
            WebViewSession.isFragmentOnlyChange(
                "https://example.com/a?x=1#top",
                "https://example.com/a?x=2#top",
            ),
        )
        assertFalse(
            WebViewSession.isFragmentOnlyChange(
                "https://example.com/page1",
                "https://example.com/page2",
            ),
        )
        assertFalse(
            WebViewSession.isFragmentOnlyChange(
                "https://example.com/page1#same",
                "https://example.com/page1#same",
            ),
        )
        assertFalse(WebViewSession.isFragmentOnlyChange("", "https://example.com/#a"))

        // Memory caps & crisp tab preview ceiling
        assertEquals(1, HistoryFrameStore.DEFAULT_MAX_ENTRIES)
        assertEquals(720, WebViewSnapshotHelper.THUMBNAIL_MAX_WIDTH_PX)
        assertEquals(360, WebViewSnapshotHelper.HISTORY_PREVIEW_MAX_WIDTH_PX)
    }
}
