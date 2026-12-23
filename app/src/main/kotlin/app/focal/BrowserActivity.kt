package app.focal

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle

/**
 * Single-activity host for Focal.
 *
 * Kept intentionally free of Jetpack Compose, Material3, Coroutines, and Room imports so that
 * cold launcher startups render Frame 1 immediately via pure Android framework views
 * ([FocalInstantLaunchShellView]) and mount [attachFocalComposeContent] strictly after
 * SurfaceFlinger commits Frame 1 (`registerFrameCommitCallback`).
 *
 * Launcher entry points are declared as `<activity-alias>` components targeting this concrete
 * activity (with `.MainActivity` enabled by default for seamless upgrades and alternate app icon
 * switching without breaking internal deep links or shortcuts).
 */
class BrowserActivity : ComponentActivity() {

    private var pendingExternalUriValue: String? = null
    private var pendingLaunchModeValue: String? = null
    private var isInPipModeValue: Boolean = false
    private var autoPipAspect: Rational? = null
    private var isAppInForegroundValue: Boolean = true

    @Volatile
    private var hardwareKeyboardHandler: ((FocalKeyboardAction) -> Boolean)? = null

    @Volatile
    private var textInputSheetOpenForKeyboard: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootContainer: FrameLayout? = null
    private var instantShellView: FocalInstantLaunchShellView? = null
    private var composeHostBridge: FocalComposeHostBridge? = null
    private var composeAttached: Boolean = false
    private var firstFrameDrawObserved: Boolean = false
    private var initialSkipFirstFrameDeferral: Boolean = false
    private var pendingFirstFrameDrawListener: ViewTreeObserver.OnDrawListener? = null

    private val attachComposeRunnable = Runnable {
        ensureComposeAttached(skipFirstFrameDeferral = initialSkipFirstFrameDeferral)
    }

    private val sessionVmDelegate = viewModels<BrowserSessionViewModel> {
        BrowserSessionViewModel.factory(application as FocalApplication)
    }
    private val sessionVm: BrowserSessionViewModel
        get() = sessionVmDelegate.value

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.auto(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
            ),
        )
        super.onCreate(savedInstanceState)

        val incomingIntent = intent
        val launchedFromHistory = FocalExternalIntentAndDownloadMath.isLaunchedFromHistory(
            incomingIntent?.flags ?: 0,
        )
        val initialLaunchUrl = if (savedInstanceState == null && !launchedFromHistory) {
            FocalExternalIntentAndDownloadMath.extractLaunchUrl(
                action = incomingIntent?.action,
                dataString = incomingIntent?.dataString,
                sharedText = runCatching { incomingIntent?.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull(),
                intentFlags = incomingIntent?.flags ?: 0,
            )
        } else {
            null
        }
        val initialLaunchMode = if (savedInstanceState == null && !launchedFromHistory) {
            runCatching { incomingIntent?.getStringExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE) }.getOrNull()
        } else {
            null
        }
        if (savedInstanceState == null && !launchedFromHistory) {
            pendingExternalUriValue = initialLaunchUrl
            pendingLaunchModeValue = initialLaunchMode
        }
        if (incomingIntent != null && (initialLaunchUrl != null || initialLaunchMode != null || launchedFromHistory)) {
            setIntent(
                FocalExternalIntentAndDownloadMath.scrubConsumedLaunchIntent(
                    source = incomingIntent,
                    extraLaunchModeKey = FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE,
                ),
            )
        }
        isInPipModeValue = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        initialSkipFirstFrameDeferral = initialLaunchUrl != null

        val focalApp = application as FocalApplication
        val immediateAdblock = initialLaunchUrl != null &&
            !initialLaunchUrl.trim().startsWith("focal-pair://", ignoreCase = true)
        if (initialLaunchUrl != null) {
            focalApp.ensureInteractiveServicesStarted(immediateAdblock = immediateAdblock)
        }

        val container = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootContainer = container

        val useInstantNativeLaunchShell = savedInstanceState == null &&
            initialLaunchUrl == null &&
            pendingLaunchModeValue != FocalQuickLaunchWidget.LAUNCH_MODE_PRIVATE &&
            pendingLaunchModeValue?.startsWith(FocalQuickLaunchWidget.LAUNCH_MODE_TAB_PREFIX) != true

        if (useInstantNativeLaunchShell) {
            val shell = FocalInstantLaunchShellView(
                context = this,
                onEarlyInteraction = {
                    ensureComposeAttached(skipFirstFrameDeferral = false)
                },
            )
            instantShellView = shell
            container.background = null
            container.addView(shell)
            setContentView(container)
            // Eliminate redundant DecorView full-screen fill behind opaque Frame-1 shell
            window.setBackgroundDrawable(null)

            // Match system bar icon contrast immediately on Frame 1
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.isAppearanceLightStatusBars = !shell.isDarkAppearance
            insetsController.isAppearanceLightNavigationBars = !shell.isDarkAppearance

            schedulePostFirstFrameComposeAttach(shell)
        } else {
            container.setBackgroundColor(0xFF0A0B0D.toInt())
            setContentView(container)
            ensureComposeAttached(skipFirstFrameDeferral = initialSkipFirstFrameDeferral)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // WindowManagerService transitions focus to the entering activity immediately after
        // ViewRootImpl.reportDrawFinished() (TTID / Displayed), providing a universal post-Frame-1
        // trigger even on GPU stacks where FrameCommitCallback is not dispatched.
        if (hasFocus && firstFrameDrawObserved && !composeAttached) {
            mainHandler.removeCallbacks(attachComposeRunnable)
            mainHandler.post {
                mainHandler.post(attachComposeRunnable)
            }
        }
    }

    private fun schedulePostFirstFrameComposeAttach(shell: FocalInstantLaunchShellView) {
        val listener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                if (firstFrameDrawObserved) return
                firstFrameDrawObserved = true
                pendingFirstFrameDrawListener = null
                mainHandler.post {
                    val vto = shell.viewTreeObserver
                    if (vto.isAlive) {
                        vto.removeOnDrawListener(this)
                    }
                }
                val isHardware = shell.isHardwareAccelerated && window.decorView.isHardwareAccelerated
                if (isHardware) {
                    // Wait strictly until RenderThread finishes rasterizing Frame 1 and commits it
                    // to SurfaceFlinger, then double-post so ViewRootImpl.reportDrawFinished() always
                    // signals ActivityTaskManager (TTID) BEFORE Compose hydration starts.
                    val decorVto = window.decorView.viewTreeObserver
                    if (decorVto.isAlive) {
                        decorVto.registerFrameCommitCallback {
                            mainHandler.removeCallbacks(attachComposeRunnable)
                            mainHandler.post {
                                mainHandler.post(attachComposeRunnable)
                            }
                        }
                    }
                    // Safety net strictly for unfocused/split-screen launches on ROMs without FrameCommitCallback.
                    mainHandler.postDelayed(attachComposeRunnable, 1_500L)
                } else {
                    // Software/Robolectric canvas never emits hardware FrameCommitCallbacks.
                    mainHandler.postDelayed(attachComposeRunnable, 32L)
                }
            }
        }
        pendingFirstFrameDrawListener = listener
        shell.viewTreeObserver.addOnDrawListener(listener)
    }

    private fun ensureComposeAttached(skipFirstFrameDeferral: Boolean) {
        if (composeAttached || isFinishing || isDestroyed) return
        val container = rootContainer ?: return
        composeAttached = true
        mainHandler.removeCallbacks(attachComposeRunnable)

        val focalApp = application as FocalApplication
        val shell = instantShellView
        val vm = sessionVm
        vm.onAppForegroundChanged(inForeground = isAppInForegroundValue)

        val pendingUri = pendingExternalUriValue
        val bridgeInitialExternalUri = if (
            pendingUri != null && !pendingUri.trim().startsWith("focal-pair://", ignoreCase = true)
        ) {
            pendingExternalUriValue = null
            vm.openExternalUrl(url = pendingUri)
            null
        } else {
            pendingUri
        }

        val bridge = FocalComposeHostBridge(
            initialExternalUri = bridgeInitialExternalUri,
            initialLaunchMode = pendingLaunchModeValue,
            initialInPipMode = isInPipModeValue,
            initialInForeground = isAppInForegroundValue,
            initialAllowSearchAutoFocus = shell == null,
        )
        composeHostBridge = bridge

        attachFocalComposeContent(
            activity = this,
            rootContainer = container,
            instantShell = shell,
            bridge = bridge,
            sessionVm = vm,
            focalApp = focalApp,
            skipFirstFrameDeferral = skipFirstFrameDeferral,
            onComposeFirstFrameRendered = {
                val activeShell = instantShellView
                if (activeShell != null) {
                    val captured = activeShell.consumePendingInput()
                    instantShellView = null
                    container.removeView(activeShell)
                    if (container.background == null) {
                        container.setBackgroundColor(0xFF0A0B0D.toInt())
                    }
                    if (captured.hasAnyAction) {
                        bridge.instantPendingInput = captured
                    }
                    bridge.allowSearchAutoFocus = true
                }
                runCatching { reportFullyDrawn() }
            },
            onEnterSystemPip = ::enterBrowserPipMode,
            onSetAutoPip = ::setAutoPip,
            onRegisterHardwareKeyboardHandler = { handler ->
                hardwareKeyboardHandler = handler
            },
            onSyncKeyboardTextInputFocus = { isTextInputOpen ->
                textInputSheetOpenForKeyboard = isTextInputOpen
            },
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val focused = currentFocus
        // WebView.onCheckIsTextEditor() always returns true even when reading an article, which
        // would break Alt+Left/Right navigation, while Compose BasicTextField lives inside
        // AndroidComposeView (onCheckIsTextEditor() == false). Track Compose text-entry surfaces explicitly.
        val hasTextInputFocus = focused is EditText || textInputSheetOpenForKeyboard
        val action = FocalKeyboardShortcuts.resolve(
            event = event,
            hasTextInputFocus = hasTextInputFocus,
        )
        if (action != null && hardwareKeyboardHandler?.invoke(action) == true) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        isAppInForegroundValue = true
        composeHostBridge?.isAppInForeground = true
        if (sessionVmDelegate.isInitialized()) {
            sessionVm.onAppForegroundChanged(inForeground = true)
        }
        (application as? FocalApplication)?.getSyncManagerIfInitialized()?.onAppForegroundChanged(inForeground = true)
    }

    override fun onStop() {
        isAppInForegroundValue = false
        composeHostBridge?.isAppInForeground = false
        if (sessionVmDelegate.isInitialized()) {
            val bridge = composeHostBridge
            if (bridge != null && bridge.biometricLockEnabledForStop && !isChangingConfigurations) {
                sessionVm.reLockPrivateApertureOnBackground(
                    biometricLockEnabled = true,
                    fallbackRegularTabs = bridge.latestRegularTabsForStop,
                )
            }
            sessionVm.onAppForegroundChanged(inForeground = false)
        }
        (application as? FocalApplication)?.getSyncManagerIfInitialized()?.onAppForegroundChanged(inForeground = false)
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(attachComposeRunnable)
        val listener = pendingFirstFrameDrawListener
        val shell = instantShellView
        if (listener != null && shell != null) {
            val vto = shell.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnDrawListener(listener)
            }
        }
        pendingFirstFrameDrawListener = null
        instantShellView = null
        rootContainer = null
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (sessionVmDelegate.isInitialized()) {
            sessionVm.onTrimMemory(level)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (
            isFinishing ||
            isDestroyed ||
            FocalExternalIntentAndDownloadMath.isLaunchedFromHistory(intent.flags)
        ) {
            return
        }
        val launchUrl = FocalExternalIntentAndDownloadMath.extractLaunchUrl(
            action = intent.action,
            dataString = intent.dataString,
            sharedText = runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull(),
            intentFlags = intent.flags,
        )
        val launchMode = runCatching {
            intent.getStringExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE)
        }.getOrNull()
        ensureComposeAttached(skipFirstFrameDeferral = true)

        if (launchUrl != null && !launchUrl.trim().startsWith("focal-pair://", ignoreCase = true)) {
            // Start navigation synchronously on the pooled WebView before onResume() with zero Compose frame hop
            pendingExternalUriValue = null
            composeHostBridge?.pendingExternalUri = null
            sessionVm.openExternalUrl(url = launchUrl)
        } else {
            pendingExternalUriValue = launchUrl
            composeHostBridge?.pendingExternalUri = launchUrl
        }
        pendingLaunchModeValue = launchMode
        composeHostBridge?.pendingLaunchMode = launchMode
        setIntent(
            if (launchUrl != null || launchMode != null) {
                FocalExternalIntentAndDownloadMath.scrubConsumedLaunchIntent(
                    source = intent,
                    extraLaunchModeKey = FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE,
                )
            } else {
                intent
            },
        )
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // Closing the small window stops the activity first. Expanding it keeps the activity started.
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            sessionVm.pauseActiveMedia()
        }
        isInPipModeValue = isInPictureInPictureMode
        composeHostBridge?.isInPipMode = isInPictureInPictureMode
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12 and later start picture-in-picture themselves (setAutoEnterEnabled).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && autoPipAspect != null) enterBrowserPipMode()
    }

    /**
     * Turns automatic picture-in-picture on for a playing fullscreen video of this size, or off when
     * either value is 0.
     */
    private fun setAutoPip(videoWidth: Int, videoHeight: Int) {
        val aspect = pipAspectRatio(videoWidth, videoHeight)
        if (aspect == autoPipAspect) return
        autoPipAspect = aspect
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val params = PictureInPictureParams.Builder().setAutoEnterEnabled(aspect != null)
        if (aspect != null) params.setAspectRatio(aspect)
        try {
            setPictureInPictureParams(params.build())
        } catch (_: IllegalStateException) {
            // This device or window does not support picture-in-picture
        }
    }

    private fun enterBrowserPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(autoPipAspect ?: Rational(16, 9))
                .build()
            try {
                enterPictureInPictureMode(params)
            } catch (_: IllegalStateException) {
                // Device or window configuration may disallow PiP
            }
        }
    }

    internal companion object {
        /** Android rejects windows wider than 2.39:1 or taller than 1:2.39. */
        private const val MAX_PIP_ASPECT = 2.39f

        fun pipAspectRatio(width: Int, height: Int): Rational? {
            if (width <= 0 || height <= 0) return null
            val ratio = width.toFloat() / height
            return when {
                ratio > MAX_PIP_ASPECT -> Rational(239, 100)
                ratio < 1f / MAX_PIP_ASPECT -> Rational(100, 239)
                else -> Rational(width, height)
            }
        }
    }
}
