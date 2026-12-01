package app.focal

import app.focal.ai.LocalSummarizer
import app.focal.ai.cloud.AssistantChatTurn
import app.focal.ai.cloud.AssistantEngineMode
import app.focal.ai.cloud.AssistantResponseParser
import app.focal.ai.cloud.CloudAiCatalog
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.ai.cloud.CloudAiProvider
import app.focal.ai.cloud.CloudAiSettingsStore
import app.focal.ai.cloud.CloudAiTarget
import app.focal.ai.cloud.CloudAssistantError
import app.focal.ai.cloud.CloudAssistantException
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.ai.cloud.KeyValidationResult
import app.focal.ai.cloud.OpenRouterPkceRequest
import app.focal.ai.cloud.PageBlock
import app.focal.ai.cloud.PageContext
import app.focal.ai.cloud.PageContextFormatter
import app.focal.ai.cloud.connectedProviders
import app.focal.ai.cloud.resolveActiveTarget
import app.focal.engine.api.EngineSession
import app.focal.feature.browser.AssistantNoticeAction
import app.focal.feature.browser.AssistantTurnUi
import app.focal.feature.browser.PageAssistantUiState
import app.focal.feature.reader.AiModelOptionUi
import app.focal.feature.reader.AiSettingsUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates Focal's Pinch-to-Summarize & Follow-Up Q&A sheet plus `Settings › AI` connections.
 *
 * Privacy & cost guarantees:
 * - On-device summarization runs in RAM with zero network calls.
 * - Cloud calls only execute when the user has connected their own free Gemini / OpenRouter key
 *   and explicitly triggered summarize or asked a follow-up.
 * - Private tabs always run on-device first and require explicit one-tap per-page consent before
 *   sending page text to any cloud provider; consent is never persisted across pages.
 * - OpenRouter enforces `:free` slugs + `max_price = 0`; Gemini restricts to `gemini-4-hydrogen`.
 */
class PageAssistantController(
    private val scope: CoroutineScope,
    private val localSummarizer: LocalSummarizer,
    private val cloudAssistant: CloudPageAssistant,
    private val connectionManager: CloudAiConnectionManager,
    private val settingsStore: CloudAiSettingsStore,
) {
    private val _uiState = MutableStateFlow(PageAssistantUiState())
    val uiState: StateFlow<PageAssistantUiState> = _uiState.asStateFlow()

    private val _settingsUiState = MutableStateFlow(buildSettingsUiState())
    val settingsUiState: StateFlow<AiSettingsUiState> = _settingsUiState.asStateFlow()

    private var activeJob: Job? = null
    private var generation: Int = 0
    private var turnIdCounter: Int = 0
    private var currentSessionId: String? = null
    private var currentPage: PageContext? = null
    private var currentPageIsPrivate: Boolean = false
    private var privateCloudConsentedForCurrentPage: Boolean = false
    private var lastSummaryPlainText: String? = null

    @Volatile
    private var pendingPkce: OpenRouterPkceRequest? = null

    private var geminiStatusMessage: String? = null
    private var geminiStatusError: Boolean = false
    private var geminiBusy: Boolean = false
    private var openRouterStatusMessage: String? = null
    private var openRouterStatusError: Boolean = false
    private var openRouterBusy: Boolean = false

    /** Starts a fresh summary session for [session] (triggered by two-finger pinch or Page Menu). */
    fun startForSession(session: EngineSession) {
        cancelActiveWork()
        val myGeneration = ++generation
        val stateSnapshot = session.state.value
        currentSessionId = session.sessionId
        currentPage = null
        currentPageIsPrivate = session.isPrivate
        privateCloudConsentedForCurrentPage = false
        lastSummaryPlainText = null

        val activeTarget = settingsStore.resolveActiveTarget()
        val initialEngineLabel = when {
            session.isPrivate -> localSummarizer.detectActiveBackend().badgeLabel
            activeTarget != null -> activeTarget.model.shortLabel
            else -> localSummarizer.detectActiveBackend().badgeLabel
        }

        _uiState.value = PageAssistantUiState(
            pageTitle = stateSnapshot.title.ifBlank { stateSnapshot.domain },
            pageDomain = stateSnapshot.domain,
            engineLabel = initialEngineLabel,
            isCloud = !session.isPrivate && activeTarget != null,
            phase = PageAssistantUiState.Phase.EXTRACTING,
            hasConnectedProvider = settingsStore.connectedProviders().isNotEmpty(),
            canSwitchToOnDevice = activeTarget != null,
        )

        session.indexDomParagraphs { domParas ->
            if (generation != myGeneration || currentSessionId != session.sessionId) {
                return@indexDomParagraphs
            }
            val blocks = domParas.map { PageBlock(paraId = it.paraId, text = it.text, tag = it.tagName) }
            val page = PageContext(
                title = stateSnapshot.title.ifBlank { stateSnapshot.domain },
                url = stateSnapshot.url,
                blocks = blocks,
            )
            currentPage = page
            val formattedLengthExceeded = PageContextFormatter.format(page).contains("[Page truncated:")
            val target = settingsStore.resolveActiveTarget()

            _uiState.update {
                it.copy(
                    paragraphCount = blocks.size,
                    wasTruncated = formattedLengthExceeded,
                    phase = PageAssistantUiState.Phase.LOADING,
                )
            }

            when {
                session.isPrivate && target != null -> {
                    runOnDeviceSummary(
                        myGeneration = myGeneration,
                        page = page,
                        privateConsentProvider = target.model.shortLabel,
                    )
                }

                target != null && page.hasReadableText -> {
                    runCloudSummary(myGeneration = myGeneration, target = target, page = page)
                }

                else -> {
                    runOnDeviceSummary(
                        myGeneration = myGeneration,
                        page = page,
                        privateConsentProvider = null,
                    )
                }
            }
        }
    }

    /** User tapped "Send once" on the Private tab consent card (applies only to current page). */
    fun consentPrivateCloudOnce() {
        val page = currentPage ?: return
        val target = settingsStore.resolveActiveTarget() ?: return
        if (!page.hasReadableText) return
        privateCloudConsentedForCurrentPage = true
        cancelActiveWork()
        val myGeneration = ++generation
        _uiState.update {
            it.copy(
                privateConsentProviderLabel = null,
                engineLabel = target.model.shortLabel,
                isCloud = true,
                phase = PageAssistantUiState.Phase.LOADING,
                notice = null,
                noticeActionLabel = null,
                noticeAction = AssistantNoticeAction.NONE,
            )
        }
        runCloudSummary(myGeneration = myGeneration, target = target, page = page)
    }

    /** User chose "Stay on-device" on the Private tab consent card. */
    fun declinePrivateCloud() {
        privateCloudConsentedForCurrentPage = false
        _uiState.update { it.copy(privateConsentProviderLabel = null) }
    }

    /** Switches the current summary sheet to instant on-device extraction. */
    fun useOnDevice() {
        val page = currentPage ?: return
        cancelActiveWork()
        val myGeneration = ++generation
        _uiState.update {
            it.copy(
                isCloud = false,
                canAskFollowUp = false,
                privateConsentProviderLabel = null,
                notice = null,
                noticeActionLabel = null,
                noticeAction = AssistantNoticeAction.NONE,
                phase = PageAssistantUiState.Phase.LOADING,
            )
        }
        runOnDeviceSummary(myGeneration = myGeneration, page = page, privateConsentProvider = null)
    }

    /** Retries the summary with the currently configured engine. */
    fun retrySummary() {
        val page = currentPage ?: return
        val target = settingsStore.resolveActiveTarget()
        cancelActiveWork()
        val myGeneration = ++generation
        if (target != null && page.hasReadableText && (!currentPageIsPrivate || privateCloudConsentedForCurrentPage)) {
            runCloudSummary(myGeneration = myGeneration, target = target, page = page)
        } else {
            runOnDeviceSummary(myGeneration = myGeneration, page = page, privateConsentProvider = null)
        }
    }

    /** Sends a grounded follow-up question in the active cloud session. */
    fun askFollowUp(rawQuestion: String) {
        val question = rawQuestion.trim()
        if (question.isEmpty()) return
        val page = currentPage ?: return
        val target = settingsStore.resolveActiveTarget() ?: return
        if (currentPageIsPrivate && !privateCloudConsentedForCurrentPage) return
        if (_uiState.value.isAnswering) return

        val myGeneration = generation
        val turnId = ++turnIdCounter
        val completedHistory = _uiState.value.turns
            .filter { !it.isStreaming && it.error == null && !it.response.isEmpty }
            .map { AssistantChatTurn(it.question, it.response.toPlainText()) }

        val newTurn = AssistantTurnUi(id = turnId, question = question, isStreaming = true)
        _uiState.update {
            it.copy(
                turns = it.turns + newTurn,
                isAnswering = true,
            )
        }

        launchFollowUpJob(
            myGeneration = myGeneration,
            turnId = turnId,
            target = target,
            page = page,
            history = completedHistory,
            question = question,
        )
    }

    /** Retries a failed follow-up turn in place. */
    fun retryTurn(turnId: Int) {
        val page = currentPage ?: return
        val target = settingsStore.resolveActiveTarget() ?: return
        if (currentPageIsPrivate && !privateCloudConsentedForCurrentPage) return
        if (_uiState.value.isAnswering) return

        val existingIndex = _uiState.value.turns.indexOfFirst { it.id == turnId }
        if (existingIndex < 0) return
        val question = _uiState.value.turns[existingIndex].question
        val history = _uiState.value.turns.take(existingIndex)
            .filter { !it.isStreaming && it.error == null && !it.response.isEmpty }
            .map { AssistantChatTurn(it.question, it.response.toPlainText()) }

        _uiState.update { state ->
            state.copy(
                isAnswering = true,
                turns = state.turns.map {
                    if (it.id == turnId) it.copy(isStreaming = true, error = null) else it
                },
            )
        }

        launchFollowUpJob(
            myGeneration = generation,
            turnId = turnId,
            target = target,
            page = page,
            history = history,
            question = question,
        )
    }

    fun collapseForCitation(paraId: Int) {
        _uiState.update { it.copy(isCollapsedForCitation = true, activeCitationParaId = paraId) }
    }

    fun restoreFromCitation() {
        _uiState.update { it.copy(isCollapsedForCitation = false) }
    }

    fun dismissConnectPrompt() {
        settingsStore.setAiPromptDismissed(true)
        _uiState.update { it.copy(showConnectPrompt = false) }
    }

    fun cancelAll() {
        generation++
        cancelActiveWork()
        currentSessionId = null
        currentPage = null
        privateCloudConsentedForCurrentPage = false
        _uiState.update { it.copy(isCollapsedForCitation = false, isAnswering = false) }
    }

    // ────────────────────────────────────────────────────────────────────────────────────────────
    // Settings › AI actions
    // ────────────────────────────────────────────────────────────────────────────────────────────

    fun setEngineModeCloud(useCloud: Boolean) {
        val prefs = settingsStore.readPreferences()
        settingsStore.writePreferences(
            prefs.copy(
                engineMode = if (useCloud) AssistantEngineMode.CLOUD_WHEN_CONNECTED else AssistantEngineMode.ON_DEVICE_ONLY,
            ),
        )
        refreshSettingsUi()
    }

    fun setActiveProvider(providerId: String) {
        val provider = CloudAiProvider.fromId(providerId) ?: return
        if (settingsStore.getApiKey(provider).isNullOrBlank()) return
        val prefs = settingsStore.readPreferences()
        settingsStore.writePreferences(
            prefs.copy(
                activeProvider = provider,
                engineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED,
            ),
        )
        refreshSettingsUi()
    }

    fun connectGeminiKey(rawKey: String) {
        val key = rawKey.trim()
        if (key.isEmpty() || geminiBusy) return
        geminiBusy = true
        geminiStatusMessage = "Verifying with Google AI Studio…"
        geminiStatusError = false
        refreshSettingsUi()

        scope.launch {
            val result = connectionManager.validateKey(CloudAiProvider.GEMINI, key)
            geminiBusy = false
            when (result) {
                is KeyValidationResult.Valid -> {
                    settingsStore.setApiKey(CloudAiProvider.GEMINI, key)
                    val prefs = settingsStore.readPreferences()
                    settingsStore.writePreferences(
                        prefs.copy(
                            activeProvider = CloudAiProvider.GEMINI,
                            engineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED,
                        ),
                    )
                    geminiStatusMessage = "Connected · ${result.statusLine}"
                    geminiStatusError = false
                }
                is KeyValidationResult.Invalid -> {
                    geminiStatusMessage = result.message
                    geminiStatusError = true
                }
            }
            refreshSettingsUi()
        }
    }

    fun disconnectGemini() {
        settingsStore.setApiKey(CloudAiProvider.GEMINI, null)
        reconcileActiveProviderAfterDisconnect(CloudAiProvider.GEMINI)
        geminiStatusMessage = null
        geminiStatusError = false
        refreshSettingsUi()
    }

    fun startOpenRouterOAuth(): String {
        val pkce = connectionManager.createOpenRouterPkceRequest()
        pendingPkce = pkce
        openRouterBusy = true
        openRouterStatusMessage = "Finish sign-in in the OpenRouter tab…"
        openRouterStatusError = false
        refreshSettingsUi()
        return pkce.authorizationUrl
    }

    /**
     * Handles the intercepted `http://localhost:51735/focal/openrouter/callback?...` navigation.
     * Invokes [onFinished] with `true` when a key was stored and validated, or `false` on error.
     */
    fun handleOpenRouterCallback(callbackUrl: String, onFinished: (Boolean) -> Unit) {
        val pkce = pendingPkce
        pendingPkce = null
        if (pkce == null) {
            openRouterBusy = false
            openRouterStatusMessage = "Sign-in session expired. Try again."
            openRouterStatusError = true
            refreshSettingsUi()
            onFinished(false)
            return
        }

        val (code, returnedState) = CloudAiConnectionManager.parseCallback(callbackUrl)
        if (code.isNullOrBlank()) {
            openRouterBusy = false
            openRouterStatusMessage = "OpenRouter sign-in was cancelled."
            openRouterStatusError = true
            refreshSettingsUi()
            onFinished(false)
            return
        }
        if (returnedState != null && returnedState != pkce.state) {
            openRouterBusy = false
            openRouterStatusMessage = "Security check failed (state mismatch). Please retry."
            openRouterStatusError = true
            refreshSettingsUi()
            onFinished(false)
            return
        }

        openRouterBusy = true
        openRouterStatusMessage = "Completing OpenRouter sign-in…"
        openRouterStatusError = false
        refreshSettingsUi()

        scope.launch {
            val exchange = connectionManager.exchangeOpenRouterCode(code, pkce.codeVerifier)
            val key = exchange.getOrNull()
            if (key == null) {
                openRouterBusy = false
                openRouterStatusMessage = exchange.exceptionOrNull()?.message ?: "OpenRouter sign-in failed."
                openRouterStatusError = true
                refreshSettingsUi()
                onFinished(false)
                return@launch
            }
            val validation = connectionManager.validateKey(CloudAiProvider.OPENROUTER, key)
            openRouterBusy = false
            when (validation) {
                is KeyValidationResult.Valid -> {
                    settingsStore.setApiKey(CloudAiProvider.OPENROUTER, key)
                    val prefs = settingsStore.readPreferences()
                    settingsStore.writePreferences(
                        prefs.copy(
                            activeProvider = CloudAiProvider.OPENROUTER,
                            engineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED,
                        ),
                    )
                    openRouterStatusMessage = "Connected · ${validation.statusLine}"
                    openRouterStatusError = false
                    refreshSettingsUi()
                    onFinished(true)
                }
                is KeyValidationResult.Invalid -> {
                    openRouterStatusMessage = validation.message
                    openRouterStatusError = true
                    refreshSettingsUi()
                    onFinished(false)
                }
            }
        }
    }

    fun connectOpenRouterKey(rawKey: String) {
        val key = rawKey.trim()
        if (key.isEmpty() || openRouterBusy) return
        openRouterBusy = true
        openRouterStatusMessage = "Verifying with OpenRouter…"
        openRouterStatusError = false
        refreshSettingsUi()

        scope.launch {
            val result = connectionManager.validateKey(CloudAiProvider.OPENROUTER, key)
            openRouterBusy = false
            when (result) {
                is KeyValidationResult.Valid -> {
                    settingsStore.setApiKey(CloudAiProvider.OPENROUTER, key)
                    val prefs = settingsStore.readPreferences()
                    settingsStore.writePreferences(
                        prefs.copy(
                            activeProvider = CloudAiProvider.OPENROUTER,
                            engineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED,
                        ),
                    )
                    openRouterStatusMessage = "Connected · ${result.statusLine}"
                    openRouterStatusError = false
                }
                is KeyValidationResult.Invalid -> {
                    openRouterStatusMessage = result.message
                    openRouterStatusError = true
                }
            }
            refreshSettingsUi()
        }
    }

    fun disconnectOpenRouter() {
        settingsStore.setApiKey(CloudAiProvider.OPENROUTER, null)
        reconcileActiveProviderAfterDisconnect(CloudAiProvider.OPENROUTER)
        openRouterStatusMessage = null
        openRouterStatusError = false
        refreshSettingsUi()
    }

    fun selectOpenRouterModel(rawModelId: String) {
        val trimmed = rawModelId.trim()
        if (!CloudAiCatalog.isFreeOpenRouterModelId(trimmed)) {
            openRouterStatusMessage = "Only :free OpenRouter model IDs (e.g. google/gemma-4-31b-it:free) are allowed."
            openRouterStatusError = true
            refreshSettingsUi()
            return
        }
        val prefs = settingsStore.readPreferences()
        settingsStore.writePreferences(prefs.copy(openRouterModelId = trimmed))
        openRouterStatusMessage = "Using $trimmed (\$0 cap active)"
        openRouterStatusError = false
        refreshSettingsUi()
    }

    fun refreshSettingsUi() {
        _settingsUiState.value = buildSettingsUiState()
    }

    // ────────────────────────────────────────────────────────────────────────────────────────────
    // Internal runners
    // ────────────────────────────────────────────────────────────────────────────────────────────

    private fun runCloudSummary(
        myGeneration: Int,
        target: CloudAiTarget,
        page: PageContext,
    ) {
        activeJob = scope.launch {
            _uiState.update {
                it.copy(
                    engineLabel = target.model.shortLabel,
                    isCloud = true,
                    phase = PageAssistantUiState.Phase.LOADING,
                    cloudSummary = null,
                    notice = null,
                    noticeActionLabel = null,
                    noticeAction = AssistantNoticeAction.NONE,
                    canSwitchToOnDevice = true,
                )
            }
            try {
                val finalRaw = cloudAssistant.summarize(target, page) { partial ->
                    if (generation != myGeneration) return@summarize
                    val parsed = AssistantResponseParser.parse(partial, page.validParaIds)
                    _uiState.update {
                        it.copy(
                            phase = PageAssistantUiState.Phase.STREAMING,
                            cloudSummary = parsed,
                        )
                    }
                }
                if (generation != myGeneration) return@launch
                val parsed = AssistantResponseParser.parse(finalRaw, page.validParaIds)
                lastSummaryPlainText = parsed.toPlainText()
                _uiState.update {
                    it.copy(
                        phase = PageAssistantUiState.Phase.READY,
                        cloudSummary = parsed,
                        suggestedQuestions = parsed.suggestedQuestions,
                        canAskFollowUp = true,
                        hasConnectedProvider = true,
                        showConnectPrompt = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != myGeneration) return@launch
                val err = (e as? CloudAssistantException)?.error
                    ?: CloudAssistantError.Server(0, e.message)
                val (actionLabel, actionType) = mapErrorAction(err)
                val fallbackLocal = runCatching {
                    localSummarizer.summarizeAndGround(
                        pageTitle = page.title,
                        paragraphs = page.bodyBlocks,
                    )
                }.getOrNull()
                if (generation != myGeneration) return@launch
                _uiState.update {
                    it.copy(
                        phase = if (fallbackLocal != null) {
                            PageAssistantUiState.Phase.READY
                        } else {
                            PageAssistantUiState.Phase.ERROR
                        },
                        isCloud = false,
                        engineLabel = fallbackLocal?.backend?.badgeLabel ?: target.model.shortLabel,
                        localSummary = fallbackLocal,
                        notice = err.userMessage,
                        noticeActionLabel = actionLabel,
                        noticeAction = actionType,
                        canAskFollowUp = false,
                    )
                }
            }
        }
    }

    private fun runOnDeviceSummary(
        myGeneration: Int,
        page: PageContext,
        privateConsentProvider: String?,
    ) {
        activeJob = scope.launch {
            val result = runCatching {
                localSummarizer.summarizeAndGround(
                    pageTitle = page.title,
                    paragraphs = page.bodyBlocks,
                )
            }
            if (generation != myGeneration) return@launch
            val summary = result.getOrNull()
            val hasProvider = settingsStore.connectedProviders().isNotEmpty()
            val showConnect = !hasProvider && !settingsStore.isAiPromptDismissed() && privateConsentProvider == null
            _uiState.update {
                if (summary != null) {
                    it.copy(
                        engineLabel = summary.backend.badgeLabel,
                        isCloud = false,
                        phase = PageAssistantUiState.Phase.READY,
                        localSummary = summary,
                        privateConsentProviderLabel = privateConsentProvider,
                        hasConnectedProvider = hasProvider,
                        showConnectPrompt = showConnect,
                        canAskFollowUp = false,
                    )
                } else {
                    it.copy(
                        isCloud = false,
                        phase = PageAssistantUiState.Phase.ERROR,
                        notice = "Could not extract readable text from this page.",
                        noticeActionLabel = "Retry",
                        noticeAction = AssistantNoticeAction.RETRY,
                        hasConnectedProvider = hasProvider,
                        showConnectPrompt = showConnect,
                        canAskFollowUp = false,
                    )
                }
            }
        }
    }

    private fun launchFollowUpJob(
        myGeneration: Int,
        turnId: Int,
        target: CloudAiTarget,
        page: PageContext,
        history: List<AssistantChatTurn>,
        question: String,
    ) {
        activeJob = scope.launch {
            try {
                val finalRaw = cloudAssistant.askFollowUp(
                    target = target,
                    page = page,
                    summaryText = lastSummaryPlainText,
                    history = history,
                    question = question,
                ) { partial ->
                    if (generation != myGeneration) return@askFollowUp
                    val parsed = AssistantResponseParser.parse(partial, page.validParaIds)
                    _uiState.update { state ->
                        state.copy(
                            turns = state.turns.map {
                                if (it.id == turnId) it.copy(response = parsed, isStreaming = true) else it
                            },
                        )
                    }
                }
                if (generation != myGeneration) return@launch
                val parsed = AssistantResponseParser.parse(finalRaw, page.validParaIds)
                _uiState.update { state ->
                    state.copy(
                        isAnswering = false,
                        suggestedQuestions = if (parsed.suggestedQuestions.isNotEmpty()) {
                            parsed.suggestedQuestions
                        } else {
                            state.suggestedQuestions.filterNot { it.equals(question, ignoreCase = true) }
                        },
                        turns = state.turns.map {
                            if (it.id == turnId) it.copy(response = parsed, isStreaming = false, error = null) else it
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != myGeneration) return@launch
                val message = (e as? CloudAssistantException)?.error?.userMessage
                    ?: "Couldn't get an answer. Try again."
                _uiState.update { state ->
                    state.copy(
                        isAnswering = false,
                        turns = state.turns.map {
                            if (it.id == turnId) it.copy(isStreaming = false, error = message) else it
                        },
                    )
                }
            }
        }
    }

    private fun cancelActiveWork() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun mapErrorAction(error: CloudAssistantError): Pair<String, AssistantNoticeAction> = when (error) {
        CloudAssistantError.InvalidKey -> "Fix in Settings" to AssistantNoticeAction.OPEN_AI_SETTINGS
        CloudAssistantError.PrivacyPolicyRequired -> "Privacy settings" to AssistantNoticeAction.OPEN_OPENROUTER_PRIVACY
        CloudAssistantError.PaidModelBlocked -> "AI settings" to AssistantNoticeAction.OPEN_AI_SETTINGS
        CloudAssistantError.RateLimited,
        CloudAssistantError.Offline,
        CloudAssistantError.Timeout,
        CloudAssistantError.EmptyResponse,
        is CloudAssistantError.Server,
        -> "Retry" to AssistantNoticeAction.RETRY
    }

    private fun reconcileActiveProviderAfterDisconnect(disconnected: CloudAiProvider) {
        val prefs = settingsStore.readPreferences()
        if (prefs.activeProvider == disconnected) {
            val fallback = settingsStore.connectedProviders().firstOrNull()
            settingsStore.writePreferences(prefs.copy(activeProvider = fallback))
        }
    }

    private fun buildSettingsUiState(): AiSettingsUiState {
        val prefs = settingsStore.readPreferences()
        val geminiKey = settingsStore.getApiKey(CloudAiProvider.GEMINI)
        val openRouterKey = settingsStore.getApiKey(CloudAiProvider.OPENROUTER)
        val resolvedTarget = settingsStore.resolveActiveTarget()
        val summarySubtitle = when {
            prefs.engineMode == AssistantEngineMode.ON_DEVICE_ONLY -> "On-device only"
            resolvedTarget != null -> resolvedTarget.model.shortLabel
            else -> "On-device · Connect free AI"
        }
        return AiSettingsUiState(
            engineModeCloud = prefs.engineMode == AssistantEngineMode.CLOUD_WHEN_CONNECTED,
            activeProviderId = resolvedTarget?.provider?.id ?: prefs.activeProvider?.id,
            geminiConnected = !geminiKey.isNullOrBlank(),
            geminiKeyHint = maskKey(geminiKey),
            geminiModelLabel = CloudAiCatalog.GEMINI_HYDROGEN.displayName,
            geminiBusy = geminiBusy,
            geminiStatus = geminiStatusMessage,
            geminiStatusIsError = geminiStatusError,
            openRouterConnected = !openRouterKey.isNullOrBlank(),
            openRouterKeyHint = maskKey(openRouterKey),
            openRouterSelectedModelId = prefs.openRouterModelId,
            openRouterPresetModels = CloudAiCatalog.openRouterModels.map {
                AiModelOptionUi(id = it.modelId, label = it.displayName)
            },
            openRouterBusy = openRouterBusy,
            openRouterStatus = openRouterStatusMessage,
            openRouterStatusIsError = openRouterStatusError,
            summarySubtitle = summarySubtitle,
        )
    }

    companion object {
        internal fun maskKey(key: String?): String? {
            val trimmed = key?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.length <= 10) return "••••••••"
            return "${trimmed.take(6)}••••${trimmed.takeLast(4)}"
        }
    }
}
