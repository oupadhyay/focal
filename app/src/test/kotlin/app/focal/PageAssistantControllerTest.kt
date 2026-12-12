package app.focal

import app.focal.ai.GroundedBullet
import app.focal.ai.GroundedPageSummary
import app.focal.ai.IndexedParagraph
import app.focal.ai.LocalSummarizer
import app.focal.ai.LocalSummarizerBackend
import app.focal.ai.cloud.CloudAiCatalog
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.ai.cloud.CloudAiProvider
import app.focal.ai.cloud.CloudHttpResponse
import app.focal.ai.cloud.CloudHttpTransport
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.ai.cloud.InMemoryCloudAiSettingsStore
import app.focal.ai.cloud.resolveActiveTarget
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.EngineTelemetryState
import app.focal.engine.api.FindInPageState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.feature.browser.AssistantNoticeAction
import app.focal.feature.browser.PageAssistantUiState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PageAssistantControllerTest {

    @Test
    fun privateTab_neverSendsToCloudWithoutExplicitPerPageConsent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calledUrls = mutableListOf<String>()
        val transport = StubTransport(
            onStream = { url, _ ->
                calledUrls += url
                listOf(
                    """data: {"choices":[{"delta":{"content":"TL;DR: Consented private summary [p1].\n\n## Ask next\n? Next question?"}}]}""",
                    "data: [DONE]",
                )
            },
        )
        val store = InMemoryCloudAiSettingsStore().apply {
            setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345678")
            setApiKey(CloudAiProvider.GEMINI, "AIzaSyValidTestKey12345678901234567890")
        }
        val controller = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = store,
        )

        val privateSession = FakeAssistantSession(isPrivate = true)
        controller.startForSession(privateSession)
        advanceUntilIdle()

        // Zero network calls in Private mode before consent; on-device summary shown with consent card
        assertEquals(0, calledUrls.size)
        assertFalse(controller.uiState.value.isCloud)
        assertNotNull(controller.uiState.value.localSummary)
        assertEquals(CloudAiCatalog.OPENROUTER_GEMMA_4_31B.shortLabel, controller.uiState.value.privateConsentProviderLabel)
        assertFalse(controller.uiState.value.canAskFollowUp)

        // Attempted follow-up before consent is blocked
        controller.askFollowUp("Should be ignored")
        advanceUntilIdle()
        assertEquals(0, calledUrls.size)

        // One-tap consent runs OpenRouter everyday summary (NOT Hydrogen) and unlocks follow-ups
        controller.consentPrivateCloudOnce()
        advanceUntilIdle()
        assertEquals(1, calledUrls.size)
        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, calledUrls.last())
        assertTrue(controller.uiState.value.isCloud)
        assertNull(controller.uiState.value.privateConsentProviderLabel)
        assertTrue(controller.uiState.value.canAskFollowUp)
        assertEquals(0, store.readGeminiUsageToday())

        controller.askFollowUp("Explain more")
        advanceUntilIdle()
        assertEquals(2, calledUrls.size)
        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, calledUrls.last())
        assertEquals(1, controller.uiState.value.turns.size)
        assertFalse(controller.uiState.value.turns.first().response.isEmpty)

        // Private tab with ONLY Gemini connected (reserved by default): stays on-device with zero
        // cloud prompt until user taps Deep Analysis, which then requires explicit Private consent!
        val geminiOnlyStore = InMemoryCloudAiSettingsStore().apply {
            setApiKey(CloudAiProvider.GEMINI, "AIzaSyValidTestKey12345678901234567890")
        }
        val geminiOnlyController = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = geminiOnlyStore,
        )
        geminiOnlyController.startForSession(FakeAssistantSession(isPrivate = true))
        advanceUntilIdle()
        assertEquals(2, calledUrls.size)
        assertNull(geminiOnlyController.uiState.value.privateConsentProviderLabel)
        assertTrue(geminiOnlyController.uiState.value.canRunDeepAnalysis)

        // Tapping Deep Analysis on a Private tab prompts consent first (still 0 Hydrogen calls)
        geminiOnlyController.runDeepAnalysis()
        advanceUntilIdle()
        assertEquals(2, calledUrls.size)
        assertEquals(CloudAiCatalog.GEMINI_HYDROGEN_DEEP_LABEL, geminiOnlyController.uiState.value.privateConsentProviderLabel)

        // Explicit 1-tap consent runs Deep Analysis on Hydrogen once
        geminiOnlyController.consentPrivateCloudOnce()
        advanceUntilIdle()
        assertEquals(3, calledUrls.size)
        assertEquals(CloudAiProvider.GEMINI.chatCompletionsUrl, calledUrls.last())
        assertTrue(geminiOnlyController.uiState.value.isDeepAnalysis)
        assertEquals(1, geminiOnlyStore.readGeminiUsageToday())
    }

    @Test
    fun hydrogenReservedForOneOffDeepAnalysis_preservesDailyBudgetAcrossEverydayAndFollowUps() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = mutableListOf<Pair<String, String>>()
        val transport = StubTransport(
            onStream = { url, body ->
                calls += url to body
                listOf(
                    """data: {"choices":[{"delta":{"content":"TL;DR: Grounded response [p1].\n\n## Ask next\n? Next?"}}]}""",
                    "data: [DONE]",
                )
            },
        )
        val store = InMemoryCloudAiSettingsStore().apply {
            setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345678")
            setApiKey(CloudAiProvider.GEMINI, "AIzaSyValidTestKey12345678901234567890")
        }
        val controller = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = store,
        )

        // 1. Everyday pinch uses OpenRouter Gemma 4 (0 Hydrogen calls) and offers Deep Analysis + 1x Deep toggle
        controller.startForSession(FakeAssistantSession(isPrivate = false))
        advanceUntilIdle()
        assertEquals(1, calls.size)
        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, calls[0].first)
        assertFalse(controller.uiState.value.isDeepAnalysis)
        assertTrue(controller.uiState.value.canRunDeepAnalysis)
        assertTrue(controller.uiState.value.canToggleOneOffHydrogenFollowUp)
        assertEquals(0, controller.uiState.value.geminiUsageToday)

        // 2. Default follow-up uses OpenRouter Gemma 4 (still 0 Hydrogen calls)
        controller.askFollowUp("Summarize the main risk")
        advanceUntilIdle()
        assertEquals(2, calls.size)
        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, calls[1].first)
        assertNull(controller.uiState.value.turns.last().engineBadge)
        assertEquals(0, store.readGeminiUsageToday())

        // 3. Explicit one-off Deep Analysis invokes Gemini 4 Hydrogen with reasoning_effort = "medium"
        controller.runDeepAnalysis()
        advanceUntilIdle()
        assertEquals(3, calls.size)
        assertEquals(CloudAiProvider.GEMINI.chatCompletionsUrl, calls[2].first)
        assertTrue(calls[2].second.contains(""""reasoning_effort":"medium""""))
        assertTrue(controller.uiState.value.isDeepAnalysis)
        assertFalse(controller.uiState.value.canRunDeepAnalysis)
        assertEquals(CloudAiCatalog.GEMINI_HYDROGEN_DEEP_LABEL, controller.uiState.value.engineLabel)
        assertEquals(1, controller.uiState.value.geminiUsageToday)
        assertEquals(1, controller.settingsUiState.value.geminiUsageToday)

        // 4. Subsequent default follow-up STILL uses OpenRouter Gemma 4 (does not burn Hydrogen!)
        controller.askFollowUp("What else should I know?")
        advanceUntilIdle()
        assertEquals(4, calls.size)
        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, calls[3].first)
        assertEquals(1, store.readGeminiUsageToday())

        // 5. Arming 1x Deep toggle sends exactly ONE follow-up to Hydrogen (medium) and auto-resets
        controller.toggleOneOffHydrogenFollowUp()
        assertTrue(controller.uiState.value.useHydrogenForNextFollowUp)
        assertEquals("Ask Hydrogen (1× deep)…", controller.uiState.value.followUpPlaceholder)

        controller.askFollowUp("Critique the lattice security margin")
        advanceUntilIdle()
        assertEquals(5, calls.size)
        assertEquals(CloudAiProvider.GEMINI.chatCompletionsUrl, calls[4].first)
        assertTrue(calls[4].second.contains(""""reasoning_effort":"medium""""))
        assertEquals("Gemini 4 Hydrogen · 1× Deep", controller.uiState.value.turns.last().engineBadge)
        assertFalse(controller.uiState.value.useHydrogenForNextFollowUp)
        assertEquals(2, controller.uiState.value.geminiUsageToday)

        // 6. Follow-up immediately after 1x Deep automatically returns to OpenRouter Gemma 4
        controller.askFollowUp("Quick follow-up")
        advanceUntilIdle()
        assertEquals(6, calls.size)
        assertEquals(CloudAiProvider.OPENROUTER.chatCompletionsUrl, calls[5].first)
        assertEquals(2, store.readGeminiUsageToday())
    }

    @Test
    fun connectingGeminiWhileReserved_doesNotHijackEverydayOpenRouterAndKeepsGeminiOnlyOnDevice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var cloudCalls = 0
        val transport = StubTransport(
            onStream = { _, _ ->
                cloudCalls++
                listOf("""data: {"choices":[{"delta":{"content":"TL;DR: Deep [p1]."}}]}""", "data: [DONE]")
            },
            getResponse = CloudHttpResponse(200, """{"name":"models/gemini-4-hydrogen"}"""),
        )
        val store = InMemoryCloudAiSettingsStore().apply {
            setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345678")
            writePreferences(readPreferences().copy(activeProvider = CloudAiProvider.OPENROUTER))
        }
        val controller = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = store,
        )

        controller.connectGeminiKey("AIzaSyValidTestKey12345678901234567890")
        advanceUntilIdle()

        assertTrue(controller.settingsUiState.value.geminiConnected)
        assertTrue(controller.settingsUiState.value.reserveGeminiForDeepAnalysis)
        assertEquals(CloudAiProvider.OPENROUTER.id, controller.settingsUiState.value.activeProviderId)
        assertEquals(CloudAiProvider.OPENROUTER, store.resolveActiveTarget()?.provider)

        // Disconnecting OpenRouter leaves only reserved Gemini -> everyday pinch stays on-device (0 cloud calls)
        controller.disconnectOpenRouter()
        controller.startForSession(FakeAssistantSession(isPrivate = false))
        advanceUntilIdle()
        assertEquals(0, cloudCalls)
        assertFalse(controller.uiState.value.isCloud)
        assertNotNull(controller.uiState.value.localSummary)
        assertTrue(controller.uiState.value.canRunDeepAnalysis)
    }

    @Test
    fun openRouterPrivacyPolicy404_fallsBackToOnDeviceWithActionableNotice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = StubTransport(
            streamStatus = 404,
            streamErrorBody = """{"error":{"message":"No endpoints found matching your data policy"}}""",
        )
        val store = InMemoryCloudAiSettingsStore().apply {
            setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345678")
        }
        val controller = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = store,
        )

        controller.startForSession(FakeAssistantSession(isPrivate = false))
        advanceUntilIdle()

        val ui = controller.uiState.value
        assertEquals(PageAssistantUiState.Phase.READY, ui.phase)
        assertNotNull(ui.localSummary)
        assertEquals(AssistantNoticeAction.OPEN_OPENROUTER_PRIVACY, ui.noticeAction)
        assertTrue(ui.notice.orEmpty().contains("openrouter.ai/settings/privacy"))
    }

    @Test
    fun openRouterReasoningExhausted_fallsBackToOnDeviceWithAiSettingsAction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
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
                    onLine("""data: {"choices":[{"delta":{},"finish_reason":"length"}]}""")
                    onLine("data: [DONE]")
                    CloudHttpResponse(200, "")
                } else {
                    CloudHttpResponse(400, """{"error":{"message":"Reasoning is mandatory"}}""")
                }
            }
        }
        val store = InMemoryCloudAiSettingsStore().apply {
            setApiKey(CloudAiProvider.OPENROUTER, "sk-or-v1-testkey123456789012345678")
            writePreferences(readPreferences().copy(openRouterModelId = "meta/muse-ember-1.1:free"))
        }
        val controller = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = store,
        )

        controller.startForSession(FakeAssistantSession(isPrivate = false))
        advanceUntilIdle()

        val ui = controller.uiState.value
        assertEquals(2, calls)
        assertEquals(PageAssistantUiState.Phase.READY, ui.phase)
        assertNotNull(ui.localSummary)
        assertEquals(AssistantNoticeAction.OPEN_AI_SETTINGS, ui.noticeAction)
        assertTrue(ui.notice.orEmpty().contains("reasoning", ignoreCase = true))
    }

    @Test
    fun openRouterOAuthAndModelSelection_enforceStateCheckAndFreeOnlySlugs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = StubTransport(
            postResponse = CloudHttpResponse(200, """{"key":"sk-or-v1-oauthkey12345678901234567"}"""),
            getResponse = CloudHttpResponse(200, """{"data":{"is_free_tier":true}}"""),
        )
        val store = InMemoryCloudAiSettingsStore()
        val controller = PageAssistantController(
            scope = this,
            localSummarizer = StubLocalSummarizer(),
            cloudAssistant = CloudPageAssistant(transport, ioDispatcher = dispatcher),
            connectionManager = CloudAiConnectionManager(transport, ioDispatcher = dispatcher),
            settingsStore = store,
        )

        // Rejects paid model slug
        controller.selectOpenRouterModel("anthropic/claude-opus-4")
        assertTrue(controller.settingsUiState.value.openRouterStatusIsError)
        assertEquals(CloudAiCatalog.OPENROUTER_GEMMA_4_31B_FREE_ID, store.readPreferences().openRouterModelId)

        // Accepts :free model slug
        controller.selectOpenRouterModel("google/gemma-4-26b-a4b-it:free")
        assertFalse(controller.settingsUiState.value.openRouterStatusIsError)
        assertEquals("google/gemma-4-26b-a4b-it:free", store.readPreferences().openRouterModelId)

        // CSRF state mismatch rejected
        val authUrl = controller.startOpenRouterOAuth()
        val state = authUrl.substringAfter("state=").substringBefore("&")
        var badResult: Boolean? = null
        controller.handleOpenRouterCallback(
            "${CloudAiConnectionManager.OPENROUTER_CALLBACK_URL}?code=abc&state=wrong-state",
        ) { badResult = it }
        assertEquals(false, badResult)
        assertNull(store.getApiKey(CloudAiProvider.OPENROUTER))

        // Valid OAuth callback stores key & updates UI
        val authUrl2 = controller.startOpenRouterOAuth()
        val state2 = authUrl2.substringAfter("state=").substringBefore("&")
        var okResult: Boolean? = null
        controller.handleOpenRouterCallback(
            "${CloudAiConnectionManager.OPENROUTER_CALLBACK_URL}?code=goodcode&state=$state2",
        ) { okResult = it }
        advanceUntilIdle()
        assertEquals(true, okResult)
        assertEquals("sk-or-v1-oauthkey12345678901234567", store.getApiKey(CloudAiProvider.OPENROUTER))
        assertTrue(controller.settingsUiState.value.openRouterConnected)
    }

    private class StubLocalSummarizer : LocalSummarizer {
        override fun detectActiveBackend() = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR
        override suspend fun summarizeAndGround(
            pageTitle: String,
            paragraphs: List<IndexedParagraph>,
            targetBullets: Int,
        ) = GroundedPageSummary(
            headline = pageTitle,
            bullets = persistentListOf(
                GroundedBullet("On-device key point.", 1, 1f, 1f, 1f, "Source snippet"),
            ),
            backend = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR,
            latencyMs = 2L,
        )
    }

    private class StubTransport(
        private val streamStatus: Int = 200,
        private val streamErrorBody: String = "",
        private val onStream: (url: String, body: String) -> List<String> = { _, _ -> emptyList() },
        private val getResponse: CloudHttpResponse = CloudHttpResponse(200, "{}"),
        private val postResponse: CloudHttpResponse = CloudHttpResponse(200, "{}"),
    ) : CloudHttpTransport {
        override fun get(url: String, headers: Map<String, String>) = getResponse
        override fun post(url: String, headers: Map<String, String>, jsonBody: String) = postResponse
        override fun postStreaming(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            isCancelled: () -> Boolean,
            onLine: (String) -> Unit,
        ): CloudHttpResponse {
            if (streamStatus in 200..299) {
                onStream(url, jsonBody).forEach { if (!isCancelled()) onLine(it) }
            }
            return CloudHttpResponse(streamStatus, streamErrorBody)
        }
    }

    private class FakeAssistantSession(override val isPrivate: Boolean) : EngineSession {
        override val sessionId: String = "sess-ai-1"
        override val spaceId: String = "personal"
        override val state: StateFlow<EngineSessionState> = MutableStateFlow(
            EngineSessionState(
                sessionId = sessionId,
                spaceId = spaceId,
                isPrivate = isPrivate,
                url = "https://cirg.org/statements/1/",
                title = "CIRG Statement 1",
                domain = "cirg.org",
            ),
        )
        override val telemetry: StateFlow<EngineTelemetryState> = MutableStateFlow(EngineTelemetryState())
        override val events: SharedFlow<EngineSessionEvent> = MutableSharedFlow()
        override fun loadUrl(url: String, headers: Map<String, String>) = Unit
        override fun reload() = Unit
        override fun stopLoading() = Unit
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun setSiteOverrides(overrides: OriginOverrides) = Unit
        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) = Unit
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) {
            onResult(
                listOf(
                    IndexedDomParagraph(0, "Recommendations.", "h2"),
                    IndexedDomParagraph(1, "Adopt hybrid post-quantum deployments alongside classical schemes for resilience.", "p"),
                ),
            )
        }
        override fun scrollToGroundedParagraph(paraId: Int) = Unit
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) = Unit
        override fun setMediaPlaying(playing: Boolean) = Unit
        override fun requestElementFullscreenOrPip() = Unit
        override fun findInPage(query: String) = Unit
        override fun clearFindInPage() = Unit
        override fun dispose() = Unit
    }
}
