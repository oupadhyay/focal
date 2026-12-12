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
import app.focal.ai.cloud.resolveDeepAnalysisTarget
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
 * - Everyday Pinch-to-Summarize uses OpenRouter (`:free` + `max_price = 0`) when connected,
 *   reserving Gemini 4 Hydrogen (~20 RPD free tier) for explicit one-off Deep Analysis unless
 *   the user turns off "Reserve for Deep Analysis only" in Settings › AI.
 * - Private tabs always run on-device first and require explicit one-tap per-page consent before
 *   sending page text to any cloud provider; consent is never persisted across pages.
 */
class PageAssistantController(
    private val scope: CoroutineScope,
    private val localSummarizer: LocalSummarizer,
    private val cloudAssistant: CloudPageAssistant,
    private val connectionManager: CloudAiConnectionManager,
    private val settingsStore: CloudAiSettingsStore,
    deferInitialSettingsLoad: Boolean = false,
) {
    private val _uiState = MutableStateFlow(PageAssistantUiState())
    val uiState: StateFlow<PageAssistantUiState> = _uiState.asStateFlow()

    private val _settingsUiState = MutableStateFlow(
        if (deferInitialSettingsLoad) AiSettingsUiState() else buildSettingsUiState(),
    )
    val settingsUiState: StateFlow<AiSettingsUiState> = _settingsUiState.asStateFlow()

    private var activeJob: Job? = null
    private var generation: Int = 0
    private var turnIdCounter: Int = 0
    private var currentSessionId: String? = null
    private var currentPage: PageContext? = null
    private var currentPageIsPrivate: Boolean = false
    private var privateCloudConsentedForCurrentPage: Boolean = false
    private var pendingDeepAnalysisAfterPrivateConsent: Boolean = false
    private var lastSummaryPlainText: String? = null
    private val turnDeepFlags = mutableMapOf<Int, Boolean>()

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
        pendingDeepAnalysisAfterPrivateConsent = false
        lastSummaryPlainText = null
        turnDeepFlags.clear()

        val everydayTarget = settingsStore.resolveActiveTarget()
        val deepTarget = settingsStore.resolveDeepAnalysisTarget()
        val geminiUsageToday = settingsStore.readGeminiUsageToday()
        val initialEngineLabel = when {
            session.isPrivate -> localSummarizer.detectActiveBackend().badgeLabel
            everydayTarget != null -> everydayTarget.model.shortLabel
            else -> localSummarizer.detectActiveBackend().badgeLabel
        }

        _uiState.value = PageAssistantUiState(
            pageTitle = stateSnapshot.title.ifBlank { stateSnapshot.domain },
            pageDomain = stateSnapshot.domain,
            engineLabel = initialEngineLabel,
            isCloud = !session.isPrivate && everydayTarget != null,
            isDeepAnalysis = false,
            canRunDeepAnalysis = deepTarget != null,
            geminiUsageToday = geminiUsageToday,
            geminiDailyLimitHint = CloudAiCatalog.GEMINI_FREE_DAILY_BUDGET_HINT,
            canToggleOneOffHydrogenFollowUp = everydayTarget != null &&
                everydayTarget.provider != CloudAiProvider.GEMINI &&
                deepTarget != null,
            useHydrogenForNextFollowUp = false,
            followUpPlaceholder = defaultFollowUpPlaceholder(everydayTarget, deepTarget, isDeepSession = false),
            phase = PageAssistantUiState.Phase.EXTRACTING,
            hasConnectedProvider = settingsStore.connectedProviders().isNotEmpty(),
            canSwitchToOnDevice = everydayTarget != null,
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
            val deep = settingsStore.resolveDeepAnalysisTarget()

            _uiState.update {
                it.copy(
                    paragraphCount = blocks.size,
                    wasTruncated = formattedLengthExceeded,
                    canRunDeepAnalysis = deep != null && page.hasReadableText,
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
                    runCloudSummary(
                        myGeneration = myGeneration,
                        target = target,
                        page = page,
                        isDeepAnalysis = false,
                    )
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

    /**
     * Runs an explicit one-off Deep Analysis on the current page using Gemini 4 Hydrogen
     * (`reasoning_effort = "medium"`), without changing the user's everyday summary provider.
     */
    fun runDeepAnalysis() {
        val page = currentPage ?: return
        if (!page.hasReadableText) return
        val deepTarget = settingsStore.resolveDeepAnalysisTarget() ?: return

        if (currentPageIsPrivate && !privateCloudConsentedForCurrentPage) {
            pendingDeepAnalysisAfterPrivateConsent = true
            _uiState.update {
                it.copy(privateConsentProviderLabel = CloudAiCatalog.GEMINI_HYDROGEN_DEEP_LABEL)
            }
            return
        }

        cancelActiveWork()
        val myGeneration = ++generation
        runCloudSummary(
            myGeneration = myGeneration,
            target = deepTarget,
            page = page,
            isDeepAnalysis = true,
        )
    }

    /** Arms or disarms Gemini 4 Hydrogen for the next single follow-up question only. */
    fun toggleOneOffHydrogenFollowUp() {
        val current = _uiState.value
        if (!current.canToggleOneOffHydrogenFollowUp || current.isAnswering) return
        val nextArmed = !current.useHydrogenForNextFollowUp
        _uiState.update {
            it.copy(
                useHydrogenForNextFollowUp = nextArmed,
                followUpPlaceholder = if (nextArmed) {
                    "Ask Hydrogen (1× deep)…"
                } else {
                    "Ask a follow-up…"
                },
            )
        }
    }

    /** User tapped "Send once" on the Private tab consent card (applies only to current page). */
    fun consentPrivateCloudOnce() {
        val page = currentPage ?: return
        if (!page.hasReadableText) return
        val runDeep = pendingDeepAnalysisAfterPrivateConsent
        pendingDeepAnalysisAfterPrivateConsent = false
        val target = if (runDeep) {
            settingsStore.resolveDeepAnalysisTarget()
        } else {
            settingsStore.resolveActiveTarget()
        } ?: return

        privateCloudConsentedForCurrentPage = true
        cancelActiveWork()
        val myGeneration = ++generation
        _uiState.update {
            it.copy(
                privateConsentProviderLabel = null,
                engineLabel = if (runDeep) CloudAiCatalog.GEMINI_HYDROGEN_DEEP_LABEL else target.model.shortLabel,
                isCloud = true,
                isDeepAnalysis = runDeep,
                phase = PageAssistantUiState.Phase.LOADING,
                notice = null,
                noticeActionLabel = null,
                noticeAction = AssistantNoticeAction.NONE,
            )
        }
        runCloudSummary(
            myGeneration = myGeneration,
            target = target,
            page = page,
            isDeepAnalysis = runDeep,
        )
    }

    /** User chose "Stay on-device" on the Private tab consent card. */
    fun declinePrivateCloud() {
        pendingDeepAnalysisAfterPrivateConsent = false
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
                isDeepAnalysis = false,
                canAskFollowUp = false,
                useHydrogenForNextFollowUp = false,
                privateConsentProviderLabel = null,
                notice = null,
                noticeActionLabel = null,
                noticeAction = AssistantNoticeAction.NONE,
                phase = PageAssistantUiState.Phase.LOADING,
            )
        }
        runOnDeviceSummary(myGeneration = myGeneration, page = page, privateConsentProvider = null)
    }

    /** Retries the summary with the currently configured engine (or Deep Analysis if active). */
    fun retrySummary() {
        val page = currentPage ?: return
        val retryingDeep = _uiState.value.isDeepAnalysis
        val target = if (retryingDeep) {
            settingsStore.resolveDeepAnalysisTarget()
        } else {
            settingsStore.resolveActiveTarget()
        }
        cancelActiveWork()
        val myGeneration = ++generation
        if (target != null && page.hasReadableText && (!currentPageIsPrivate || privateCloudConsentedForCurrentPage)) {
            runCloudSummary(
                myGeneration = myGeneration,
                target = target,
                page = page,
                isDeepAnalysis = retryingDeep,
            )
        } else {
            runOnDeviceSummary(myGeneration = myGeneration, page = page, privateConsentProvider = null)
        }
    }

    /** Sends a grounded follow-up question in the active cloud session. */
    fun askFollowUp(rawQuestion: String) {
        val question = rawQuestion.trim()
        if (question.isEmpty()) return
        val page = currentPage ?: return
        if (currentPageIsPrivate && !privateCloudConsentedForCurrentPage) return
        if (_uiState.value.isAnswering) return

        val everydayTarget = settingsStore.resolveActiveTarget()
        val deepTarget = settingsStore.resolveDeepAnalysisTarget()
        val useOneOffDeep = _uiState.value.useHydrogenForNextFollowUp && deepTarget != null
        val target = when {
            useOneOffDeep -> deepTarget
            everydayTarget != null -> everydayTarget
            _uiState.value.isDeepAnalysis -> deepTarget
            else -> null
        } ?: return

        val isDeepTurn = useOneOffDeep || (everydayTarget == null && target.provider == CloudAiProvider.GEMINI)
        val myGeneration = generation
        val turnId = ++turnIdCounter
        turnDeepFlags[turnId] = isDeepTurn
        val completedHistory = _uiState.value.turns
            .filter { !it.isStreaming && it.error == null && !it.response.isEmpty }
            .map { AssistantChatTurn(it.question, it.response.toPlainText()) }

        val badge = if (target.provider == CloudAiProvider.GEMINI && everydayTarget != null) {
            "Gemini 4 Hydrogen · 1× Deep"
        } else {
            null
        }
        val newTurn = AssistantTurnUi(
            id = turnId,
            question = question,
            isStreaming = true,
            engineBadge = badge,
        )
        _uiState.update {
            it.copy(
                turns = it.turns + newTurn,
                isAnswering = true,
                // Always reset 1-shot Deep toggle immediately so subsequent turns return to Gemma 4.
                useHydrogenForNextFollowUp = false,
                followUpPlaceholder = defaultFollowUpPlaceholder(everydayTarget, deepTarget, it.isDeepAnalysis),
            )
        }

        launchFollowUpJob(
            myGeneration = myGeneration,
            turnId = turnId,
            target = target,
            page = page,
            history = completedHistory,
            question = question,
            deepReasoning = isDeepTurn,
        )
    }

    /** Retries a failed follow-up turn in place using the same model mode as the original turn. */
    fun retryTurn(turnId: Int) {
        val page = currentPage ?: return
        if (currentPageIsPrivate && !privateCloudConsentedForCurrentPage) return
        if (_uiState.value.isAnswering) return

        val isDeepTurn = turnDeepFlags[turnId] == true
        val everydayTarget = settingsStore.resolveActiveTarget()
        val deepTarget = settingsStore.resolveDeepAnalysisTarget()
        val target = if (isDeepTurn) {
            deepTarget ?: everydayTarget
        } else {
            everydayTarget ?: if (_uiState.value.isDeepAnalysis) deepTarget else null
        } ?: return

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
            deepReasoning = isDeepTurn,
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
        pendingDeepAnalysisAfterPrivateConsent = false
        turnDeepFlags.clear()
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

    fun setReserveGeminiForDeepAnalysis(reserve: Boolean) {
        val prefs = settingsStore.readPreferences()
        val hasOpenRouter = !settingsStore.getApiKey(CloudAiProvider.OPENROUTER).isNullOrBlank()
        val nextActive = when {
            reserve && prefs.activeProvider == CloudAiProvider.GEMINI ->
                if (hasOpenRouter) CloudAiProvider.OPENROUTER else null
            !reserve && prefs.activeProvider == null && !settingsStore.getApiKey(CloudAiProvider.GEMINI).isNullOrBlank() ->
                if (hasOpenRouter) CloudAiProvider.OPENROUTER else CloudAiProvider.GEMINI
            else -> prefs.activeProvider
        }
        settingsStore.writePreferences(
            prefs.copy(
                reserveGeminiForDeepAnalysis = reserve,
                activeProvider = nextActive,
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
                reserveGeminiForDeepAnalysis = if (provider == CloudAiProvider.GEMINI) {
                    false
                } else {
                    prefs.reserveGeminiForDeepAnalysis
                },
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
                    if (prefs.reserveGeminiForDeepAnalysis) {
                        // Keep everyday summaries on OpenRouter (or on-device) so the ~20/day
                        // Hydrogen quota is strictly preserved for one-off Deep Analysis.
                        settingsStore.writePreferences(
                            prefs.copy(engineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED),
                        )
                        geminiStatusMessage = "Connected for one-off Deep Analysis (~20/day)"
                    } else {
                        settingsStore.writePreferences(
                            prefs.copy(
                                activeProvider = CloudAiProvider.GEMINI,
                                engineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED,
                            ),
                        )
                        geminiStatusMessage = "Connected · ${result.statusLine}"
                    }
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
        isDeepAnalysis: Boolean,
    ) {
        activeJob = scope.launch {
            val everydayTarget = settingsStore.resolveActiveTarget()
            val deepTarget = settingsStore.resolveDeepAnalysisTarget()
            val updatedGeminiUsage = if (target.provider == CloudAiProvider.GEMINI) {
                settingsStore.recordGeminiUsage().also { refreshSettingsUi() }
            } else {
                settingsStore.readGeminiUsageToday()
            }

            _uiState.update {
                it.copy(
                    engineLabel = if (isDeepAnalysis) {
                        CloudAiCatalog.GEMINI_HYDROGEN_DEEP_LABEL
                    } else {
                        target.model.shortLabel
                    },
                    isCloud = true,
                    isDeepAnalysis = isDeepAnalysis,
                    canRunDeepAnalysis = !isDeepAnalysis && deepTarget != null && page.hasReadableText,
                    geminiUsageToday = updatedGeminiUsage,
                    canToggleOneOffHydrogenFollowUp = everydayTarget != null &&
                        everydayTarget.provider != CloudAiProvider.GEMINI &&
                        deepTarget != null,
                    useHydrogenForNextFollowUp = false,
                    followUpPlaceholder = defaultFollowUpPlaceholder(everydayTarget, deepTarget, isDeepAnalysis),
                    phase = PageAssistantUiState.Phase.LOADING,
                    cloudSummary = null,
                    notice = null,
                    noticeActionLabel = null,
                    noticeAction = AssistantNoticeAction.NONE,
                    canSwitchToOnDevice = true,
                )
            }
            try {
                val onPartial: (String) -> Unit = { partial ->
                    if (generation == myGeneration) {
                        val parsed = AssistantResponseParser.parse(partial, page.validParaIds)
                        _uiState.update {
                            it.copy(
                                phase = PageAssistantUiState.Phase.STREAMING,
                                cloudSummary = parsed,
                            )
                        }
                    }
                }
                val finalRaw = if (isDeepAnalysis) {
                    cloudAssistant.deepAnalyze(target, page, onPartial)
                } else {
                    cloudAssistant.summarize(target, page, onPartial)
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
                        isDeepAnalysis = false,
                        canRunDeepAnalysis = deepTarget != null && page.hasReadableText,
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
            val deepTarget = settingsStore.resolveDeepAnalysisTarget()
            val showConnect = !hasProvider && !settingsStore.isAiPromptDismissed() && privateConsentProvider == null
            _uiState.update {
                if (summary != null) {
                    it.copy(
                        engineLabel = summary.backend.badgeLabel,
                        isCloud = false,
                        isDeepAnalysis = false,
                        canRunDeepAnalysis = deepTarget != null && page.hasReadableText,
                        geminiUsageToday = settingsStore.readGeminiUsageToday(),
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
                        isDeepAnalysis = false,
                        canRunDeepAnalysis = false,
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
        deepReasoning: Boolean,
    ) {
        activeJob = scope.launch {
            if (target.provider == CloudAiProvider.GEMINI) {
                val updatedUsage = settingsStore.recordGeminiUsage()
                _uiState.update { it.copy(geminiUsageToday = updatedUsage) }
                refreshSettingsUi()
            }
            try {
                val finalRaw = cloudAssistant.askFollowUp(
                    target = target,
                    page = page,
                    summaryText = lastSummaryPlainText,
                    history = history,
                    question = question,
                    deepReasoning = deepReasoning,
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

    private fun defaultFollowUpPlaceholder(
        everydayTarget: CloudAiTarget?,
        deepTarget: CloudAiTarget?,
        isDeepSession: Boolean,
    ): String = when {
        everydayTarget != null -> "Ask a follow-up…"
        isDeepSession && deepTarget != null -> "Ask Hydrogen (uses 1/${CloudAiCatalog.GEMINI_FREE_DAILY_BUDGET_HINT})…"
        else -> "Ask a follow-up…"
    }

    private fun cancelActiveWork() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun mapErrorAction(error: CloudAssistantError): Pair<String, AssistantNoticeAction> = when (error) {
        CloudAssistantError.InvalidKey -> "Fix in Settings" to AssistantNoticeAction.OPEN_AI_SETTINGS
        CloudAssistantError.PrivacyPolicyRequired -> "Privacy settings" to AssistantNoticeAction.OPEN_OPENROUTER_PRIVACY
        CloudAssistantError.PaidModelBlocked,
        CloudAssistantError.ReasoningBudgetExhausted,
        -> "AI settings" to AssistantNoticeAction.OPEN_AI_SETTINGS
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
            val fallback = settingsStore.connectedProviders()
                .firstOrNull { !(prefs.reserveGeminiForDeepAnalysis && it == CloudAiProvider.GEMINI) }
            settingsStore.writePreferences(prefs.copy(activeProvider = fallback))
        }
    }

    private fun buildSettingsUiState(): AiSettingsUiState {
        val prefs = settingsStore.readPreferences()
        val geminiKey = settingsStore.getApiKey(CloudAiProvider.GEMINI)
        val openRouterKey = settingsStore.getApiKey(CloudAiProvider.OPENROUTER)
        val everydayTarget = settingsStore.resolveActiveTarget()
        val deepTarget = settingsStore.resolveDeepAnalysisTarget()
        val geminiUsage = settingsStore.readGeminiUsageToday()
        val summarySubtitle = when {
            prefs.engineMode == AssistantEngineMode.ON_DEVICE_ONLY -> "On-device only"
            everydayTarget != null && deepTarget != null && prefs.reserveGeminiForDeepAnalysis ->
                "${everydayTarget.model.displayName} · Hydrogen deep"
            everydayTarget != null -> everydayTarget.model.shortLabel
            deepTarget != null && prefs.reserveGeminiForDeepAnalysis -> "On-device · Hydrogen deep"
            else -> "On-device · Connect free AI"
        }
        return AiSettingsUiState(
            engineModeCloud = prefs.engineMode == AssistantEngineMode.CLOUD_WHEN_CONNECTED,
            activeProviderId = everydayTarget?.provider?.id ?: prefs.activeProvider?.id,
            geminiConnected = !geminiKey.isNullOrBlank(),
            geminiKeyHint = maskKey(geminiKey),
            geminiModelLabel = CloudAiCatalog.GEMINI_HYDROGEN.displayName,
            reserveGeminiForDeepAnalysis = prefs.reserveGeminiForDeepAnalysis,
            geminiUsageToday = geminiUsage,
            geminiDailyLimitHint = CloudAiCatalog.GEMINI_FREE_DAILY_BUDGET_HINT,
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
