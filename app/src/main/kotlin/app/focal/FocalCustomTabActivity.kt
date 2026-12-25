package app.focal

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.focal.design.ExternalAppLinksMode
import app.focal.design.FocalAppearanceStore
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGlyphs
import app.focal.design.FocalSettingsStore
import app.focal.design.FocalTheme
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.ExternalAppNavigationRequest
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.webview.WebEngineSurface
import app.focal.feature.browser.FocalPullToRefreshPuck
import app.focal.feature.browser.NetworkErrorRecoveryUi
import app.focal.feature.browser.PageLoadErrorRecoveryCanvas
import app.focal.feature.browser.rememberPullToRefreshState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Holds a single ephemeral (non-Room) regular [EngineSession] for [FocalCustomTabActivity] so
 * configuration changes (e.g. font scale, locale) keep the loaded page intact without reloading.
 */
internal open class FocalCustomTabViewModel(
    private val browserEngine: BrowserEngine,
    private val originOverrideRepository: OriginOverrideRepository? = null,
    private val initialHydrationTimeoutMs: Long = OriginOverrideRepository.DEFAULT_HYDRATION_TIMEOUT_MS,
) : ViewModel() {

    var session: EngineSession? = null
        private set

    /** Windows that the page of a web app opened, the visible one last. */
    val popups = mutableStateListOf<EngineSession>()

    private var pendingInitialLoadJob: Job? = null

    /** From now on, new windows of [target] open on top of it and can talk to it, as sign-in pages need. */
    fun acceptPopups(target: EngineSession, settings: () -> FocalBrowserSettings) {
        target.setPopupWindowHandler { popup ->
            applySettings(popup, settings())
            acceptPopups(popup, settings)
            popup.setForegroundActive(true)
            popups += popup
        }
    }

    fun closePopup(popup: EngineSession) {
        if (popups.remove(popup)) popup.dispose()
    }

    fun ensureSession(initialUrl: String, settings: FocalBrowserSettings): EngineSession {
        session?.let { return it }
        val created = browserEngine.createSession(isPrivate = false, spaceId = null)
        applySettings(created, settings)
        session = created
        val repo = originOverrideRepository
        if (repo == null || repo.isHydrated) {
            created.loadUrl(initialUrl)
        } else {
            pendingInitialLoadJob?.cancel()
            pendingInitialLoadJob = viewModelScope.launch {
                val hydrated = repo.awaitInitialHydration(timeoutMs = initialHydrationTimeoutMs)
                if (session !== created) return@launch
                val liveUrl = created.state.value.url
                if (liveUrl.isNotBlank() && !liveUrl.equals("about:blank", ignoreCase = true)) {
                    return@launch
                }
                created.loadUrl(initialUrl)
                if (!hydrated) {
                    val lateHydrated = repo.awaitInitialHydration(timeoutMs = LATE_HYDRATION_FOLLOWUP_TIMEOUT_MS)
                    if (!lateHydrated || session !== created) return@launch
                    val currentUrl = created.state.value.url
                        .takeIf { it.isNotBlank() && !it.equals("about:blank", ignoreCase = true) }
                        ?: initialUrl
                    val currentOrigin = OriginKeyNormalizer.normalizeFromUrl(currentUrl)
                    if (currentOrigin.isNotEmpty()) {
                        repo.getOverridesForOrigin(currentOrigin)?.let(created::setSiteOverrides)
                    }
                }
            }
        }
        return created
    }

    internal fun applySettings(target: EngineSession, settings: FocalBrowserSettings) {
        target.setGlobalPrivacyControl(settings.globalPrivacyControlEnabled)
        target.setDeAmpEnabled(settings.deAmpEnabled)
        target.setPasskeysEnabled(settings.passkeysEnabled)
        target.setBlockCookieBanners(settings.blockCookieBanners)
        target.setHttpsFirstEnabled(settings.httpsFirstEnabled)
        target.setZoomOnEveryPage(settings.zoomOnEveryPage)
    }

    override fun onCleared() {
        pendingInitialLoadJob?.cancel()
        pendingInitialLoadJob = null
        while (popups.isNotEmpty()) closePopup(popups.last())
        session?.dispose()
        session = null
        super.onCleared()
    }

    companion object {
        private const val LATE_HYDRATION_FOLLOWUP_TIMEOUT_MS = 5_000L

        fun factory(app: FocalApplication): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return FocalCustomTabViewModel(
                        browserEngine = app.browserEngine,
                        originOverrideRepository = app.originOverrideRepository,
                    ) as T
                }
            }
    }
}

/**
 * Minimal v1 Android Custom Tab host.
 *
 * Runs inside the calling app's task (`launchMode="standard"`, `exported="false"`), launched solely
 * via [FocalIntentRouterActivity]. Uses a single regular [EngineSession] (shared cookies, Rust
 * adblock, GPC, De-AMP, passkeys, Cookie Banner Shield; no Room tab entry) with a compact Smoked
 * Glass top bar (`Close`, security lock + title/domain + progress bar, `Share`, `Open in Focal`).
 *
 * [FocalWebAppActivity] shows a site from the Home Screen with the same parts. It has the bar only
 * while the user is outside that site.
 */
open class FocalCustomTabActivity : ComponentActivity() {

    private val vmDelegate = viewModels<FocalCustomTabViewModel> {
        FocalCustomTabViewModel.factory(application as FocalApplication)
    }
    private var countedAsForeground: Boolean = false
    private var handoffToMainStarted: Boolean = false

    internal open fun readWebApp(): WebApp? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.auto(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
        )
        super.onCreate(savedInstanceState)

        val webApp = readWebApp()
        val initialUrl = if (webApp != null) {
            savedInstanceState?.getString(STATE_URL) ?: webApp.startUrl
        } else {
            FocalIntentRouting.extractHttpUri(intent)?.toString()
        }
        if (initialUrl.isNullOrBlank()) {
            finish()
            return
        }

        val focalApp = application as FocalApplication
        focalApp.ensureInteractiveServicesStarted(immediateAdblock = true)

        val settingsStore = FocalSettingsStore(this)
        val initialSettings = settingsStore.read()
        val appearanceTheme = FocalAppearanceStore(this).readTheme()
        val windowVm = vmDelegate.value
        val mainSession = windowVm.ensureSession(initialUrl, initialSettings)

        setContent {
            val darkUi = appearanceTheme.resolveDarkUi(isSystemInDarkTheme())
            var currentSettings by remember { mutableStateOf(initialSettings) }
            val latestSettings by rememberUpdatedState(currentSettings)
            val session = windowVm.popups.lastOrNull() ?: mainSession
            val isPopup = session !== mainSession

            val mainState by mainSession.state.collectAsStateWithLifecycle()
            val isInsideApp = webApp != null && !isPopup && (!WebApp.isWebUrl(mainState.url) || webApp.contains(mainState.url))
            val pageIsDark = rememberPageIsDark(window, session, isEnabled = isInsideApp, initial = darkUi)
            val darkChrome = if (isInsideApp) pageIsDark else darkUi

            val view = LocalView.current
            LaunchedEffect(darkChrome, view) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkChrome
                controller.isAppearanceLightNavigationBars = !darkChrome
            }

            var pendingExternalAppPrompt by remember { mutableStateOf<ExternalAppResolution?>(null) }
            var pendingExternalFallbackUrl by remember { mutableStateOf<String?>(null) }

            val pageUiHost = remember { PageUiHostState() }
            DisposableEffect(session) {
                session.setUiHost(pageUiHost)
                onDispose {
                    session.setUiHost(null)
                    pageUiHost.reset()
                }
            }

            val openFileChooser = rememberFileChooser()
            val sitePermissions = rememberSitePermissionPrompts()
            DisposableEffect(session) {
                onDispose { sitePermissions.cancel() }
            }
            val pullToRefresh = rememberPullToRefreshState()
            LaunchedEffect(session, isInsideApp) {
                pullToRefresh.reset()
                session.setPullToRefreshEnabled(isInsideApp)
            }
            var notice by remember { mutableStateOf<DownloadBannerNotice?>(null) }
            LaunchedEffect(notice) {
                if (notice?.isInProgress == true) return@LaunchedEffect
                delay(NOTICE_MS)
                notice = null
            }
            val downloadPrompts = remember { DownloadPromptQueue() }
            val pickDownloadFolder = rememberDownloadFolderPicker(keepUri = { latestSettings.downloadFolderUri })
            val downloadScope = rememberCoroutineScope()
            val downloads = remember {
                DownloadFlow(
                    context = applicationContext,
                    scope = downloadScope,
                    planner = DownloadPlanner(
                        context = applicationContext,
                        scope = downloadScope,
                        queue = downloadPrompts,
                        settings = { settingsStore.read() },
                        aiSettings = { focalApp.cloudAiStore },
                        assistant = { focalApp.cloudPageAssistant },
                    ),
                    database = { focalApp.database },
                    asksBeforeSaving = { settingsStore.read().askBeforeSaving },
                    onNotice = { notice = it },
                    onEnqueued = {},
                )
            }

            LaunchedEffect(session) {
                session.downloadRequests.collect { request ->
                    if (webApp != null) {
                        downloads.start(session, request, isPrivate = false) { windowVm.closePopup(session) }
                    } else {
                        // The user can close this window before a large file is complete.
                        openInFocalAndFinish(request.url)
                    }
                }
            }
            LaunchedEffect(session) { session.reloadWhenOnline(AndroidNetworkConnectivityMonitor(applicationContext)) }
            LaunchedEffect(session) {
                session.events.collect { event ->
                    when (event) {
                        is EngineSessionEvent.FileChooserRequested -> openFileChooser(event)
                        is EngineSessionEvent.SitePermissionRequested -> sitePermissions.onRequest(event)
                        is EngineSessionEvent.InlineDownloadReady -> downloads.saveInline(session, event, isPrivate = false)
                        is EngineSessionEvent.DownloadFailed -> notice = DownloadBannerNotice(
                            fileName = event.fileName.orEmpty().ifBlank { "file" },
                            errorMessage = event.reason,
                        )
                        is EngineSessionEvent.PullToRefreshGesture ->
                            pullToRefresh.onGesture(event, session, reload = session::reload)
                        else -> Unit
                    }
                }
            }
            // A sign-in window closes itself while it is on screen, or just after another one covers it.
            windowVm.popups.forEach { popup ->
                key(popup) {
                    LaunchedEffect(Unit) {
                        popup.events.first { it == EngineSessionEvent.CloseWindowRequested }
                        windowVm.closePopup(popup)
                    }
                }
            }
            if (webApp != null) {
                LaunchedEffect(Unit) { windowVm.acceptPopups(mainSession) { latestSettings } }
                // Keep the page: the next tap on the icon continues where the user stopped.
                BackHandler { if (isPopup) windowVm.closePopup(session) else moveTaskToBack(true) }
            }

            DisposableEffect(session) {
                session.setExternalAppNavigationInterceptor { req ->
                    handleCustomTabNavigation(
                        req = req,
                        session = session,
                        mode = latestSettings.externalAppLinksMode,
                        onPrompt = { resolution ->
                            pendingExternalAppPrompt = resolution
                            pendingExternalFallbackUrl = resolution.fallbackHttpUrl
                        },
                    )
                }
                onDispose {
                    session.setExternalAppNavigationInterceptor(null)
                }
            }

            FocalTheme(darkGlass = darkChrome) {
                Box(modifier = Modifier.fillMaxSize()) {
                    FocalCustomTabScreen(
                        session = session,
                        fallbackUrl = if (isPopup) "" else initialUrl,
                        onClose = {
                            when {
                                webApp == null -> finish()
                                isPopup -> windowVm.closePopup(session)
                                else -> returnToWebApp(mainSession, webApp)
                            }
                        },
                        onShare = { url -> shareCleanUrl(focalApp, url) },
                        onOpenInFocal = { url -> if (webApp == null) openInFocalAndFinish(url) else openInFocal(url) },
                        showBar = !isInsideApp,
                    )
                    FocalPullToRefreshPuck(
                        pullProgressState = pullToRefresh.progress,
                        isRefreshing = pullToRefresh.isRefreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                    if (webApp != null && savedInstanceState == null) WebAppSplash(webApp, mainSession)
                    notice?.let { current ->
                        FocalDownloadStartedPill(
                            notice = current,
                            showDownloadsButton = false,
                            onOpenFile = { record ->
                                notice = null
                                BrowserDownloadManager.openDownloadedFileOrFallback(this@FocalCustomTabActivity, record)
                            },
                            onOpenDownloads = {},
                            onDismiss = { notice = null },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                .padding(top = if (isInsideApp) 10.dp else 62.dp, start = 16.dp, end = 16.dp),
                        )
                    }

                    val prompt = pendingExternalAppPrompt
                    if (prompt != null) {
                        BackHandler(enabled = true) {
                            val fallback = pendingExternalFallbackUrl
                            pendingExternalAppPrompt = null
                            pendingExternalFallbackUrl = null
                            if (!fallback.isNullOrBlank()) {
                                session.loadUrl(fallback)
                            }
                        }
                        ExternalAppPromptSheet(
                            appName = prompt.promptAppName,
                            displayUrl = ExternalAppLinkResolver.formatDisplayUrl(
                                rawUrl = prompt.url,
                                fallbackIntent = prompt.launchIntent,
                            ),
                            isPrivateAperture = false,
                            onOpenApp = { rememberAlways ->
                                if (rememberAlways) {
                                    val updated = latestSettings.copy(
                                        externalAppLinksMode = ExternalAppLinksMode.ALWAYS,
                                    )
                                    currentSettings = updated
                                    settingsStore.write(updated)
                                }
                                val fallback = pendingExternalFallbackUrl
                                pendingExternalAppPrompt = null
                                pendingExternalFallbackUrl = null
                                val launched = ExternalAppLinkResolver.launch(this@FocalCustomTabActivity, prompt)
                                if (!launched && !fallback.isNullOrBlank()) {
                                    session.loadUrl(fallback)
                                }
                            },
                            onStayInBrowser = {
                                val fallback = pendingExternalFallbackUrl
                                pendingExternalAppPrompt = null
                                pendingExternalFallbackUrl = null
                                if (!fallback.isNullOrBlank()) {
                                    session.loadUrl(fallback)
                                }
                            },
                        )
                    }

                    PageFullscreenLayer(activity = this@FocalCustomTabActivity, state = pageUiHost)
                    sitePermissions.pending?.let { request ->
                        SitePermissionPromptSheet(
                            origin = request.origin,
                            resources = request.resources,
                            onAllow = { sitePermissions.resolve(true) },
                            onDeny = { sitePermissions.resolve(false) },
                        )
                        BackHandler { sitePermissions.resolve(false) }
                    }
                    DownloadPromptHost(downloadPrompts, pickDownloadFolder)
                    BackHandler(enabled = downloadPrompts.current != null) { downloadPrompts.answer(null) }
                    pageUiHost.prompt?.let { request ->
                        PagePromptSheet(request = request, onAnswer = pageUiHost::answerPrompt)
                    }
                    BackHandler(enabled = pageUiHost.isBlocking) { pageUiHost.handleBack() }
                }
            }
        }
    }

    private fun handleCustomTabNavigation(
        req: ExternalAppNavigationRequest,
        session: EngineSession,
        mode: ExternalAppLinksMode,
        onPrompt: (ExternalAppResolution) -> Unit,
    ): Boolean {
        // Keep HTTP(S) navigation inside the Custom Tab (including OAuth IdP redirects).
        if (!req.isCustomScheme) return false

        val resolution = ExternalAppLinkResolver.resolveForUrl(this, req.url) ?: return true
        if (!resolution.hasMatchingApp) {
            val fallback = resolution.fallbackHttpUrl
            if (!fallback.isNullOrBlank()) {
                session.loadUrl(fallback)
            }
            return true
        }
        if (mode == ExternalAppLinksMode.NEVER && !req.hasUserGesture) {
            return true
        }
        if (mode == ExternalAppLinksMode.ALWAYS && req.hasUserGesture) {
            val launched = ExternalAppLinkResolver.launch(this, resolution)
            if (!launched && !resolution.fallbackHttpUrl.isNullOrBlank()) {
                session.loadUrl(resolution.fallbackHttpUrl)
            }
            return true
        }
        onPrompt(resolution)
        return true
    }

    private fun shareCleanUrl(focalApp: FocalApplication, url: String) {
        val safeUrl = url.trim().takeIf { isHttpOrHttps(it) } ?: return
        val cleaned = focalApp.adblockController.cleanTrackingUrl(safeUrl).cleanUrl
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, cleaned)
        }
        runCatching { startActivity(Intent.createChooser(shareIntent, null)) }
    }

    internal fun tryBeginMainHandoff(context: android.content.Context, url: String): Intent? {
        if (handoffToMainStarted || isFinishing || isDestroyed) return null
        val safeUrl = url.trim().takeIf { isHttpOrHttps(it) } ?: return null
        handoffToMainStarted = true
        return Intent(context, BrowserActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(safeUrl)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    internal fun resetMainHandoffAfterFailure() {
        handoffToMainStarted = false
    }

    /** Back to the last page that belongs to the app, or to its first page. */
    private fun returnToWebApp(session: EngineSession, webApp: WebApp) {
        val last = session.getNavigationHistory().lastOrNull { it.offset < 0 && webApp.contains(it.url) }
        if (last == null || !session.goToHistoryOffset(last.offset)) session.loadUrl(webApp.startUrl)
    }

    private fun openInFocal(url: String) {
        val safeUrl = url.trim().takeIf { isHttpOrHttps(it) } ?: return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl), this, BrowserActivity::class.java)
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (vmDelegate.isInitialized()) {
            val url = vmDelegate.value.session?.state?.value?.url.orEmpty()
            if (isHttpOrHttps(url)) outState.putString(STATE_URL, url)
        }
    }

    private fun openInFocalAndFinish(url: String) {
        val mainIntent = tryBeginMainHandoff(this, url) ?: return
        val launched = runCatching { startActivity(mainIntent) }.isSuccess
        if (launched) {
            finish()
        } else {
            resetMainHandoffAfterFailure()
        }
    }

    override fun onStart() {
        super.onStart()
        val focalApp = application as? FocalApplication
        if (!countedAsForeground && focalApp != null) {
            countedAsForeground = true
            focalApp.onCustomTabForegroundChanged(inForeground = true)
        }
        if (vmDelegate.isInitialized()) {
            val windowVm = vmDelegate.value
            windowVm.session?.let { active ->
                focalApp?.browserEngine?.setGlobalTimersPaused(paused = false)
                active.setForegroundActive(true)
            }
            windowVm.popups.forEach { it.setForegroundActive(true) }
        }
    }

    override fun onStop() {
        if (vmDelegate.isInitialized() && !isChangingConfigurations) {
            vmDelegate.value.session?.setForegroundActive(false)
            vmDelegate.value.popups.forEach { it.setForegroundActive(false) }
        }
        if (countedAsForeground) {
            countedAsForeground = false
            (application as? FocalApplication)?.onCustomTabForegroundChanged(inForeground = false)
        }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (vmDelegate.isInitialized()) {
            vmDelegate.value.session?.trimMemory()
            vmDelegate.value.popups.forEach { it.trimMemory() }
        }
    }

    private fun isHttpOrHttps(raw: String): Boolean =
        raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)

    private companion object {
        const val STATE_URL = "url"
        const val NOTICE_MS = 5_000L
    }
}

@Composable
internal fun FocalCustomTabScreen(
    session: EngineSession,
    fallbackUrl: String,
    onClose: () -> Unit,
    onShare: (String) -> Unit,
    onOpenInFocal: (String) -> Unit,
    modifier: Modifier = Modifier,
    showBar: Boolean = true,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val sessionState by session.state.collectAsStateWithLifecycle()
    val telemetry by session.telemetry.collectAsStateWithLifecycle()

    val activeUrl = sessionState.url
        .takeIf { it.isNotBlank() && !it.equals("about:blank", ignoreCase = true) }
        ?: fallbackUrl
    val displayDomain = remember(sessionState.domain, activeUrl) {
        OriginKeyNormalizer.normalize(sessionState.domain).ifBlank {
            OriginKeyNormalizer.normalizeFromUrl(activeUrl).ifBlank { activeUrl }
        }
    }
    val displayTitle = sessionState.title
        .trim()
        .takeIf { it.isNotBlank() && !it.equals(displayDomain, ignoreCase = true) }
        .orEmpty()
    val isHttps = if (sessionState.url.isNotBlank() && !sessionState.url.equals("about:blank", ignoreCase = true)) {
        sessionState.isHttps
    } else {
        fallbackUrl.startsWith("https://", ignoreCase = true)
    }
    val progress = telemetry.loadProgress.takeIf { it in 1..99 }
        ?: sessionState.loadProgress.takeIf { it in 1..99 }

    // Keep BackHandler disabled at the root entry so Android 14–16 Predictive Back returns cleanly
    // to the calling app.
    BackHandler(enabled = sessionState.canGoBack) {
        session.goBack()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvasBackground),
    ) {
        Box(
            modifier = Modifier
                // The web surface can paint outside its own bounds and would cover this bar.
                .zIndex(1f)
                .fillMaxWidth()
                .background(colors.canvasBackground)
                .background(colors.effectiveBarGlass)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                ),
        ) {
            // Without the bar only the strip behind the status icons and the progress line stay.
            if (showBar) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Close",
                            onClick = onClose,
                        )
                        .testTag("custom_tab_close"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Close,
                        contentDescription = "Close",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (displayTitle.isNotEmpty()) {
                        Text(
                            text = displayTitle,
                            style = typography.urlDomainPill,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("custom_tab_title"),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (isHttps) FocalGlyphs.Lock else FocalGlyphs.Unlocked,
                            contentDescription = if (isHttps) "Secure connection" else "Not secure",
                            tint = colors.inkSecondary,
                            modifier = Modifier
                                .size(12.dp)
                                .testTag(
                                    if (isHttps) "custom_tab_lock_icon" else "custom_tab_unlocked_icon",
                                ),
                        )
                        Text(
                            text = displayDomain,
                            style = if (displayTitle.isNotEmpty()) {
                                typography.captionMetadata
                            } else {
                                typography.urlDomainPill
                            },
                            color = colors.inkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("custom_tab_domain"),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Share link",
                            onClick = { onShare(activeUrl) },
                        )
                        .testTag("custom_tab_share"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Share,
                        contentDescription = "Share link",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(19.dp),
                    )
                }

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Open in Focal",
                            onClick = { onOpenInFocal(activeUrl) },
                        )
                        .testTag("custom_tab_open_in_focal"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.ExternalArrow,
                        contentDescription = "Open in Focal",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            if (showBar) Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(colors.borderSpecular),
            )

            if (sessionState.isLoading && progress != null) {
                val fraction = (progress / 100f).coerceIn(0.05f, 1f)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(2.dp)
                        .testTag("custom_tab_progress"),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction)
                            .background(colors.inkPrimary),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
        ) {
            WebEngineSurface(
                session = session,
                modifier = Modifier.fillMaxSize(),
            )
            val loadError = sessionState.loadError
            if (loadError != null) {
                PageLoadErrorRecoveryCanvas(
                    recovery = NetworkErrorRecoveryUi(
                        url = loadError.url,
                        domain = loadError.domain,
                        effectiveKind = loadError.kind,
                        rawErrorName = loadError.rawErrorName,
                        isPostResubmission = loadError.isPostResubmission,
                        canGoBack = sessionState.canGoBack,
                    ),
                    isPrivateAperture = false,
                    onRetry = { session.retryFailedLoad(loadError.navigationGeneration) },
                    onCancelAutoReload = {},
                    onGoBack = { session.goBack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
