package app.focal.ai.cloud

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class CloudAiSuiteTest {

    // ── Free-only model catalog guardrails ──────────────────────────────────────────────────────

    @Test
    fun openRouterFreeGuard_acceptsOnlySafeFreeSlugsAndRejectsBillableVariants() {
        assertTrue(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma-4-31b-it:free"))
        assertTrue(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma-4-26b-a4b-it:free"))
        assertTrue(CloudAiCatalog.isFreeOpenRouterModelId("meta-llama/llama-3.3-70b-instruct:free"))

        // Reject paid, auto-router, online search, alias, or malformed slugs
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma-4-31b-it"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma-4-31b-it:online"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma-4-31b-it:free:online"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("openrouter/auto:free"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma-4~latest:free"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("google/gemma 4:free"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId("gemma:free"))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId(""))
        assertFalse(CloudAiCatalog.isFreeOpenRouterModelId(null))
    }

    @Test
    fun geminiAllowlist_permitsHydrogenOnlyAndBlocksPaidTiers() {
        assertTrue(CloudAiCatalog.isAllowedGeminiModelId("gemini-4-hydrogen"))
        assertFalse(CloudAiCatalog.isAllowedGeminiModelId("gemini-4-carbon"))
        assertFalse(CloudAiCatalog.isAllowedGeminiModelId("gemini-4-argon"))
        assertFalse(CloudAiCatalog.isAllowedGeminiModelId("gemini-4-neon"))
        assertFalse(CloudAiCatalog.isAllowedGeminiModelId("gemini-2.5-pro"))
    }

    @Test
    fun resolveModel_fallsBackToFreeDefaultWhenStoredIdIsPaid() {
        val openRouter = CloudAiCatalog.resolveModel(CloudAiProvider.OPENROUTER, "anthropic/claude-opus-4")
        assertEquals(CloudAiCatalog.OPENROUTER_GEMMA_4_31B_FREE_ID, openRouter.modelId)

        val gemini = CloudAiCatalog.resolveModel(CloudAiProvider.GEMINI, "gemini-4-neon")
        assertEquals(CloudAiCatalog.GEMINI_HYDROGEN_ID, gemini.modelId)

        val customFree = CloudAiCatalog.resolveModel(CloudAiProvider.OPENROUTER, "qwen/qwen3-32b:free")
        assertEquals("qwen/qwen3-32b:free", customFree.modelId)
    }

    @Test
    fun cloudAiTarget_masksApiKeyInToString() {
        val target = CloudAiTarget(CloudAiCatalog.GEMINI_HYDROGEN, "AIzaSySecretKeyDoNotLog1234567890")
        assertFalse(target.toString().contains("SecretKey"))
        assertTrue(target.toString().contains("***"))
    }

    // ── PageContextFormatter ────────────────────────────────────────────────────────────────────

    @Test
    fun pageContextFormatter_rendersHeadingsAndCitationsAndTruncatesWithinBudget() {
        val page = PageContext(
            title = "Statement on Lattice PQC",
            url = "https://cirg.org/statements/1/",
            blocks = listOf(
                PageBlock(0, "NIST structured-lattice PQC standards.", "h2"),
                PageBlock(1, "Lattice-based standards deserve conservative scrutiny.", "p"),
                PageBlock(2, "Recommendations.", "h2"),
                PageBlock(3, "Adopt hybrid deployments and keep backup algorithms ready.", "li"),
            ),
        )
        val full = PageContextFormatter.format(page, charBudget = 10_000)
        assertTrue(full.contains("[p0] ### NIST structured-lattice PQC standards."))
        assertTrue(full.contains("[p1] Lattice-based standards deserve conservative scrutiny."))
        assertTrue(full.contains("[p3] Adopt hybrid deployments"))
        assertFalse(full.contains("[Page truncated:"))

        val tiny = PageContextFormatter.format(page, charBudget = 130)
        assertTrue(tiny.contains("[Page truncated:"))
        assertEquals(2, page.bodyBlocks.size) // excludes h2 headings
    }

    // ── AssistantResponseParser ─────────────────────────────────────────────────────────────────

    @Test
    fun responseParser_extractsTldrSectionsCitationsAndFollowUpQuestions() {
        val raw = """
            TL;DR: CIRG recommends pairing NIST lattice PQC with conservative backups [p1][p3].

            ## Key points
            - Structured-lattice assumptions are newer than classic primitives [p1, p2].
            - Hybrid key exchange mitigates single-assumption breaks [p3].
            - Citation to nonexistent block is filtered out [p99].

            ## Context
            - Authors call for continued cryptanalysis [p2].

            ## Ask next
            ? Which NIST algorithms use structured lattices?
            ? What does hybrid key exchange mean in practice?
            ? Which non-lattice backups does CIRG suggest?
        """.trimIndent()

        val parsed = AssistantResponseParser.parse(raw, validParaIds = setOf(0, 1, 2, 3))
        assertEquals(7, parsed.blocks.size)
        assertEquals(AssistantBlock.Kind.TLDR, parsed.blocks[0].kind)
        assertEquals(listOf(1, 3), parsed.blocks[0].citations)
        assertFalse(parsed.blocks[0].text.contains("[p1]"))

        assertEquals(AssistantBlock.Kind.HEADING, parsed.blocks[1].kind)
        assertEquals("Key points", parsed.blocks[1].text)

        assertEquals(AssistantBlock.Kind.BULLET, parsed.blocks[2].kind)
        assertEquals(listOf(1, 2), parsed.blocks[2].citations)

        assertEquals(emptyList<Int>(), parsed.blocks[4].citations) // [p99] filtered out

        assertEquals(3, parsed.suggestedQuestions.size)
        assertEquals("Which NIST algorithms use structured lattices?", parsed.suggestedQuestions[0])
    }

    // ── CloudPageAssistant streaming, free-only headers/body, and error mapping ────────────────

    @Test
    fun cloudPageAssistant_enforcesMaxPriceZeroForOpenRouterAndStreamsTokens() = runTest {
        var capturedUrl = ""
        var capturedHeaders = emptyMap<String, String>()
        var capturedBody = ""
        val transport = FakeTransport(
            streamLines = listOf(
                ": OPENROUTER PROCESSING",
                """data: {"choices":[{"delta":{"content":"TL;DR: Hybrid PQC "}}]}""",
                """data: {"choices":[{"delta":{"content":"reduces risk [p0].\n\n## Ask next\n? Why hybrid?"}}]}""",
                "data: [DONE]",
            ),
            onPostStream = { url, headers, body ->
                capturedUrl = url
                capturedHeaders = headers
                capturedBody = body
            },
        )
        val assistant = CloudPageAssistant(transport)
        val target = CloudAiTarget(CloudAiCatalog.OPENROUTER_GEMMA_4_31B, "sk-or-v1-testkey123456789012345")
        val page = PageContext("CIRG", "https://cirg.org/statements/1/", listOf(PageBlock(0, "Body text about hybrid PQC standards.")))

        val partials = mutableListOf<String>()
        val final = assistant.summarize(target, page) { partials += it }

        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, capturedUrl)
        assertEquals("Bearer sk-or-v1-testkey123456789012345", capturedHeaders["Authorization"])
        assertEquals(CloudPageAssistant.APP_REFERER, capturedHeaders["HTTP-Referer"])
        assertTrue(capturedBody.contains(""""max_price":{"prompt":0,"completion":0}"""))
        assertTrue(capturedBody.contains(""""model":"google/gemma-4-31b-it:free""""))
        assertTrue(capturedBody.contains(""""max_tokens":${CloudPageAssistant.SUMMARY_MAX_TOKENS}"""))
        assertTrue(capturedBody.contains(""""reasoning":{"effort":"low","exclude":true}"""))
        assertEquals(2, partials.size)
        assertTrue(final.startsWith("TL;DR: Hybrid PQC reduces risk [p0]."))
    }

    @Test
    fun cloudPageAssistant_openRouterRetriesWithReasoningDisabledWhenLengthExhaustsHiddenThinking() = runTest {
        val capturedBodies = mutableListOf<String>()
        val transport = object : CloudHttpTransport {
            override fun get(url: String, headers: Map<String, String>) = CloudHttpResponse(200, "")
            override fun post(url: String, headers: Map<String, String>, jsonBody: String) = CloudHttpResponse(200, "")
            override fun postStreaming(
                url: String,
                headers: Map<String, String>,
                jsonBody: String,
                isCancelled: () -> Boolean,
                onLine: (String) -> Unit,
            ): CloudHttpResponse {
                capturedBodies += jsonBody
                if (capturedBodies.size == 1) {
                    // Attempt 1: reasoning model burns all tokens in delta.reasoning and hits length
                    onLine("""data: {"choices":[{"delta":{"reasoning":"Let me think carefully..."},"finish_reason":null}]}""")
                    onLine("""data: {"choices":[{"delta":{"content":""},"finish_reason":"length"}]}""")
                    onLine("data: [DONE]")
                } else {
                    // Attempt 2: reasoning disabled -> emits clean visible summary
                    onLine("""data: {"choices":[{"delta":{"content":"TL;DR: Concise summary [p0].\n\n## Ask next\n? Next?"}}]}""")
                    onLine("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""")
                    onLine("data: [DONE]")
                }
                return CloudHttpResponse(200, "")
            }
        }
        val assistant = CloudPageAssistant(transport)
        val ember = CloudAiTarget(
            CloudAiCatalog.resolveModel(CloudAiProvider.OPENROUTER, "meta/muse-ember-1.1:free"),
            "sk-or-v1-testkey123456789012345",
        )
        val page = PageContext("Science", "https://science.org/article", listOf(PageBlock(0, "Article body paragraph.")))

        val partials = mutableListOf<String>()
        val result = assistant.summarize(ember, page) { partials += it }

        assertEquals(2, capturedBodies.size)
        assertTrue(capturedBodies[0].contains(""""reasoning":{"effort":"low","exclude":true}"""))
        assertTrue(capturedBodies[1].contains(""""reasoning":{"enabled":false}"""))
        assertTrue(result.startsWith("TL;DR: Concise summary [p0]."))
        assertEquals(1, partials.size)
    }

    @Test
    fun cloudPageAssistant_openRouterMandatoryReasoningExhaustionMapsToReasoningBudgetExhausted() = runTest {
        var calls = 0
        val transport = object : CloudHttpTransport {
            override fun get(url: String, headers: Map<String, String>) = CloudHttpResponse(200, "")
            override fun post(url: String, headers: Map<String, String>, jsonBody: String) = CloudHttpResponse(200, "")
            override fun postStreaming(
                url: String,
                headers: Map<String, String>,
                jsonBody: String,
                isCancelled: () -> Boolean,
                onLine: (String) -> Unit,
            ): CloudHttpResponse {
                calls++
                return if (calls == 1) {
                    onLine("""data: {"choices":[{"index":0,"finish_reason":"length"}]}""")
                    onLine("data: [DONE]")
                    CloudHttpResponse(200, "")
                } else {
                    CloudHttpResponse(
                        400,
                        """{"error":{"message":"Reasoning is mandatory for this endpoint and cannot be disabled."}}""",
                    )
                }
            }
        }
        val assistant = CloudPageAssistant(transport)
        val target = CloudAiTarget(
            CloudAiCatalog.resolveModel(CloudAiProvider.OPENROUTER, "meta/muse-ember-1.1:free"),
            "sk-or-v1-testkey123456789012345",
        )
        val page = PageContext("Science", "https://science.org/article", listOf(PageBlock(0, "Article body paragraph.")))

        try {
            assistant.summarize(target, page) {}
            fail("Expected ReasoningBudgetExhausted")
        } catch (e: CloudAssistantException) {
            assertEquals(CloudAssistantError.ReasoningBudgetExhausted, e.error)
        }
        assertEquals(2, calls)
    }

    @Test
    fun cloudPageAssistant_openRouterEmptyStopDoesNotRetryAndThrowsEmptyResponse() = runTest {
        var calls = 0
        val transport = FakeTransport(
            streamLines = listOf(
                """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                "data: [DONE]",
            ),
            onPostStream = { _, _, _ -> calls++ },
        )
        val assistant = CloudPageAssistant(transport)
        val target = CloudAiTarget(CloudAiCatalog.OPENROUTER_GEMMA_4_31B, "sk-or-v1-testkey123456789012345")
        val page = PageContext("Science", "https://science.org/article", listOf(PageBlock(0, "Article body paragraph.")))

        try {
            assistant.summarize(target, page) {}
            fail("Expected EmptyResponse")
        } catch (e: CloudAssistantException) {
            assertEquals(CloudAssistantError.EmptyResponse, e.error)
        }
        assertEquals(1, calls)
    }

    @Test
    fun suggestFileName_sendsOnlyTheFactsAndReturnsTheAnswer() = runTest {
        var body = ""
        val transport = FakeTransport(
            streamLines = listOf("""data: {"choices":[{"delta":{"content":"Rent November"}}]}""", "data: [DONE]"),
            onPostStream = { _, _, json -> body = json },
        )
        val target = CloudAiTarget(CloudAiCatalog.OPENROUTER_GEMMA_4_31B, "sk-or-v1-testkey123456789012345")
        val facts = FileNameFacts(originalName = "x81.pdf", pageTitle = "Payments", linkText = "November")
        assertEquals("Rent November", CloudPageAssistant(transport).suggestFileName(target, facts))
        assertTrue(body.contains("Original name: x81.pdf\\nPage title: Payments\\nLink and the text around it: November"))
        assertFalse(body.contains("Website:"))
    }

    @Test
    fun fileNameFacts_needMoreThanANameAndType() {
        assertFalse(FileNameFacts(originalName = "x7.pdf", mimeType = "application/pdf", pageTitle = " ").describesTheFile)
        assertTrue(FileNameFacts(originalName = "x7.pdf", site = "maple.test").describesTheFile)
    }

    @Test
    fun cloudPageAssistant_setsReasoningEffortLowForGeminiHydrogenAndRefusesPaidModel() = runTest {
        var capturedBody = ""
        val transport = FakeTransport(
            streamLines = listOf("""data: {"choices":[{"delta":{"content":"Direct answer [p0]."}}]}""", "data: [DONE]"),
            onPostStream = { _, _, body -> capturedBody = body },
        )
        val assistant = CloudPageAssistant(transport)
        val page = PageContext("CIRG", "https://cirg.org/statements/1/", listOf(PageBlock(0, "Body paragraph here with enough words.")))

        val hydrogen = CloudAiTarget(CloudAiCatalog.GEMINI_HYDROGEN, "AIzaSyValidTestKey12345678901234567890")
        assistant.askFollowUp(hydrogen, page, "Summary", emptyList(), "What are the recommendations?") {}
        assertTrue(capturedBody.contains(""""reasoning_effort":"low""""))
        assertTrue(capturedBody.contains(""""model":"gemini-4-hydrogen""""))

        // Refuses paid OpenRouter slug even if crafted manually
        val paid = CloudAiTarget(
            CloudAiModel(CloudAiProvider.OPENROUTER, "openai/gpt-5", "GPT-5", "GPT-5"),
            "sk-or-v1-testkey123456789012345",
        )
        try {
            assistant.summarize(paid, page) {}
            fail("Expected PaidModelBlocked")
        } catch (e: CloudAssistantException) {
            assertEquals(CloudAssistantError.PaidModelBlocked, e.error)
        }
    }

    @Test
    fun cloudPageAssistant_mapsHttpErrorsAndPreservesPartialOnMidStreamDrop() = runTest {
        val assistant = CloudPageAssistant(FakeTransport())
        assertEquals(CloudAssistantError.InvalidKey, assistant.mapHttpError(401, ""))
        assertEquals(CloudAssistantError.RateLimited, assistant.mapHttpError(429, ""))
        assertEquals(CloudAssistantError.PaidModelBlocked, assistant.mapHttpError(402, ""))
        assertEquals(
            CloudAssistantError.PrivacyPolicyRequired,
            assistant.mapHttpError(404, """{"error":{"message":"No endpoints found matching your data policy"}}"""),
        )

        // Mid-stream IO drop retains partial output
        val flakyTransport = object : CloudHttpTransport {
            override fun get(url: String, headers: Map<String, String>) = CloudHttpResponse(200, "")
            override fun post(url: String, headers: Map<String, String>, jsonBody: String) = CloudHttpResponse(200, "")
            override fun postStreaming(
                url: String,
                headers: Map<String, String>,
                jsonBody: String,
                isCancelled: () -> Boolean,
                onLine: (String) -> Unit,
            ): CloudHttpResponse {
                onLine("""data: {"choices":[{"delta":{"content":"Partial useful summary [p0]."}}]}""")
                throw IOException("connection reset")
            }
        }
        val partial = CloudPageAssistant(flakyTransport).summarize(
            CloudAiTarget(CloudAiCatalog.GEMINI_HYDROGEN, "AIzaSyValidTestKey12345678901234567890"),
            PageContext("Title", "https://example.com", listOf(PageBlock(0, "Long enough body paragraph text here."))),
        ) {}
        assertEquals("Partial useful summary [p0].", partial)
    }

    // ── CloudAiConnectionManager (PKCE & zero-quota validation) ────────────────────────────────

    @Test
    fun connectionManager_buildsPkceUrlParsesCallbackAndValidatesKeys() = runTest {
        val transport = FakeTransport(
            getHandler = { url, headers ->
                when {
                    url.contains("generativelanguage.googleapis.com") && headers["x-goog-api-key"] == "AIzaSyValidGeminiKey12345678901234567" ->
                        CloudHttpResponse(200, """{"name":"models/gemini-4-hydrogen"}""")
                    url.contains("openrouter.ai/api/v1/key") && headers["Authorization"] == "Bearer sk-or-v1-validkey123456789012345678" ->
                        CloudHttpResponse(200, """{"data":{"is_free_tier":true}}""")
                    else -> CloudHttpResponse(401, """{"error":"unauthorized"}""")
                }
            },
            postHandler = { _, _, _ -> CloudHttpResponse(200, """{"key":"sk-or-v1-exchangedkey12345678901234"}""") },
        )
        val manager = CloudAiConnectionManager(transport)

        val pkce = manager.createOpenRouterPkceRequest()
        assertTrue(pkce.authorizationUrl.startsWith("https://openrouter.ai/auth?"))
        assertTrue(pkce.authorizationUrl.contains("code_challenge_method=S256"))
        assertTrue(pkce.authorizationUrl.contains("limit=0.01"))
        assertTrue(pkce.authorizationUrl.contains("state=${pkce.state}"))

        // RFC 7636 S256 test vector
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            manager.s256Challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )

        val cb = "${CloudAiConnectionManager.OPENROUTER_CALLBACK_URL}?code=abc123&state=${pkce.state}"
        assertTrue(CloudAiConnectionManager.isOpenRouterCallbackUrl(cb))
        assertEquals("abc123" to pkce.state, CloudAiConnectionManager.parseCallback(cb))

        val exchanged = manager.exchangeOpenRouterCode("abc123", pkce.codeVerifier)
        assertEquals("sk-or-v1-exchangedkey12345678901234", exchanged.getOrNull())

        val validGemini = manager.validateKey(CloudAiProvider.GEMINI, "AIzaSyValidGeminiKey12345678901234567")
        assertTrue(validGemini is KeyValidationResult.Valid)

        val validOr = manager.validateKey(CloudAiProvider.OPENROUTER, "sk-or-v1-validkey123456789012345678")
        assertTrue(validOr is KeyValidationResult.Valid)

        val badOr = manager.validateKey(CloudAiProvider.OPENROUTER, "not-an-openrouter-key")
        assertTrue(badOr is KeyValidationResult.Invalid)
    }

    @Test
    fun inMemorySettingsStore_resolvesActiveTargetAndRespectsOnDeviceOnly() {
        val store = InMemoryCloudAiSettingsStore()
        assertNull(store.resolveActiveTarget())

        store.setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345")
        val target = store.resolveActiveTarget()
        assertNotNull(target)
        assertEquals(CloudAiProvider.OPENROUTER, target!!.provider)
        assertEquals(CloudAiCatalog.OPENROUTER_GEMMA_4_31B_FREE_ID, target.model.modelId)

        store.writePreferences(store.readPreferences().copy(engineMode = AssistantEngineMode.ON_DEVICE_ONLY))
        assertNull(store.resolveActiveTarget())
    }

    @Test
    fun cloudPageAssistant_deepAnalyzeUsesMediumReasoningAndDeepPromptWhileSummarizeUsesLow() = runTest {
        val capturedBodies = mutableListOf<String>()
        val transport = FakeTransport(
            streamLines = listOf(
                """data: {"choices":[{"delta":{"content":"TL;DR: Deep analysis [p0].\n\n## Core claims & evidence\n- Claim [p0]."}}]}""",
                "data: [DONE]",
            ),
            onPostStream = { _, _, body -> capturedBodies += body },
        )
        val assistant = CloudPageAssistant(transport)
        val hydrogen = CloudAiTarget(CloudAiCatalog.GEMINI_HYDROGEN, "AIzaSyValidTestKey12345678901234567890")
        val page = PageContext("CIRG", "https://cirg.org/statements/1/", listOf(PageBlock(0, "Structured-lattice standards require hybrid backups.")))

        assistant.summarize(hydrogen, page) {}
        assistant.deepAnalyze(hydrogen, page) {}
        assistant.askFollowUp(hydrogen, page, "Summary", emptyList(), "What are the gaps?", deepReasoning = true) {}

        assertEquals(3, capturedBodies.size)
        assertTrue(capturedBodies[0].contains(""""reasoning_effort":"low""""))
        assertTrue(capturedBodies[1].contains(""""reasoning_effort":"medium""""))
        assertTrue(capturedBodies[1].contains("Core claims & evidence"))
        assertTrue(capturedBodies[1].contains("Gaps, tradeoffs & implications"))
        assertTrue(capturedBodies[2].contains(""""reasoning_effort":"medium""""))
    }

    @Test
    fun reserveGeminiForDeepAnalysis_keepsEverydayOffHydrogenAndTracksDailyPacificBudget() {
        val store = InMemoryCloudAiSettingsStore()
        assertTrue(store.readPreferences().reserveGeminiForDeepAnalysis)

        // Only Gemini connected while reserved -> everyday stays null (on-device), deep target resolves Hydrogen
        store.setApiKey(CloudAiProvider.GEMINI, "AIzaSyValidTestKey12345678901234567890")
        assertNull(store.resolveActiveTarget())
        assertEquals(CloudAiProvider.GEMINI, store.resolveDeepAnalysisTarget()?.provider)

        // Add OpenRouter -> everyday resolves OpenRouter Gemma 4, deep still resolves Hydrogen
        store.setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345")
        assertEquals(CloudAiProvider.OPENROUTER, store.resolveActiveTarget()?.provider)
        assertEquals(CloudAiProvider.GEMINI, store.resolveDeepAnalysisTarget()?.provider)

        // Turning off reservation allows Gemini as everyday provider when explicitly selected
        store.writePreferences(
            store.readPreferences().copy(
                reserveGeminiForDeepAnalysis = false,
                activeProvider = CloudAiProvider.GEMINI,
            ),
        )
        assertEquals(CloudAiProvider.GEMINI, store.resolveActiveTarget()?.provider)

        // Pacific date daily quota counter increments and resets cleanly on midnight PT rollover
        assertEquals(0, store.readGeminiUsageToday("2026-12-01"))
        assertEquals(1, store.recordGeminiUsage("2026-12-01"))
        assertEquals(2, store.recordGeminiUsage("2026-12-01"))
        assertEquals(2, store.readGeminiUsageToday("2026-12-01"))
        assertEquals(0, store.readGeminiUsageToday("2026-12-02"))
        assertEquals(1, store.recordGeminiUsage("2026-12-02"))

        // ON_DEVICE_ONLY disables both everyday and deep targets
        store.writePreferences(store.readPreferences().copy(engineMode = AssistantEngineMode.ON_DEVICE_ONLY))
        assertNull(store.resolveActiveTarget())
        assertNull(store.resolveDeepAnalysisTarget())
    }

    private class FakeTransport(
        private val streamLines: List<String> = emptyList(),
        private val onPostStream: (String, Map<String, String>, String) -> Unit = { _, _, _ -> },
        private val getHandler: (String, Map<String, String>) -> CloudHttpResponse = { _, _ -> CloudHttpResponse(200, "") },
        private val postHandler: (String, Map<String, String>, String) -> CloudHttpResponse = { _, _, _ -> CloudHttpResponse(200, "") },
    ) : CloudHttpTransport {
        override fun get(url: String, headers: Map<String, String>): CloudHttpResponse =
            getHandler(url, headers)

        override fun post(url: String, headers: Map<String, String>, jsonBody: String): CloudHttpResponse =
            postHandler(url, headers, jsonBody)

        override fun postStreaming(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            isCancelled: () -> Boolean,
            onLine: (String) -> Unit,
        ): CloudHttpResponse {
            onPostStream(url, headers, jsonBody)
            streamLines.forEach { if (!isCancelled()) onLine(it) }
            return CloudHttpResponse(200, "")
        }
    }
}
