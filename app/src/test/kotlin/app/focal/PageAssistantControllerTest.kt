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
        var cloudCalls = 0
        val transport = StubTransport(
            onStream = {
                cloudCalls++
                listOf(
                    """data: {"choices":[{"delta":{"content":"TL;DR: Consented private summary [p1].\n\n## Ask next\n? Next question?"}}]}""",
                    "data: [DONE]",
                )
            },
        )
        val store = InMemoryCloudAiSettingsStore().apply {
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
        assertEquals(0, cloudCalls)
        assertFalse(controller.uiState.value.isCloud)
        assertNotNull(controller.uiState.value.localSummary)
        assertNotNull(controller.uiState.value.privateConsentProviderLabel)
        assertFalse(controller.uiState.value.canAskFollowUp)

        // Attempted follow-up before consent is blocked
        controller.askFollowUp("Should be ignored")
        advanceUntilIdle()
        assertEquals(0, cloudCalls)

        // One-tap consent runs cloud summary and unlocks follow-ups for this page only
        controller.consentPrivateCloudOnce()
        advanceUntilIdle()
        assertEquals(1, cloudCalls)
        assertTrue(controller.uiState.value.isCloud)
        assertNull(controller.uiState.value.privateConsentProviderLabel)
        assertTrue(controller.uiState.value.canAskFollowUp)

        controller.askFollowUp("Explain more")
        advanceUntilIdle()
        assertEquals(2, cloudCalls)
        assertEquals(1, controller.uiState.value.turns.size)
        assertFalse(controller.uiState.value.turns.first().response.isEmpty)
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
        private val onStream: () -> List<String> = { emptyList() },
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
                onStream().forEach { if (!isCancelled()) onLine(it) }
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
