package app.focal

import android.app.ActivityManager
import android.graphics.Rect
import android.os.Bundle
import android.view.Window
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.focal.design.AdaptiveGlassController
import app.focal.design.FocalTheme
import app.focal.design.consumeClicks
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A site from the Home Screen in its own window: its own entry in the list of recent apps, no tabs
 * and no address bar. Only Focal's own shortcuts can start it. `documentLaunchMode="intoExisting"`
 * brings back the open window of the same address instead of loading the site again.
 */
class FocalWebAppActivity : FocalCustomTabActivity() {

    private val webApp: WebApp? by lazy {
        val fromIntent = WebApp.fromIntent(intent)
        if (fromIntent == null || intent.hasExtra(WebApp.EXTRA_SCOPE)) {
            fromIntent
        } else {
            FocalHomeScreenShortcut.pinnedApp(this, fromIntent.startUrl) ?: fromIntent
        }
    }

    override fun readWebApp(): WebApp? = webApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = webApp ?: return
        lifecycleScope.launch {
            val icon = withContext(Dispatchers.IO) { WebAppIcons.load(this@FocalWebAppActivity, app)?.let(WebAppIcons::round) }
            // The replacement for this constructor takes only icons that are part of the app itself.
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(app.name, icon))
        }
    }
}

/** The icon and name of the app until its page has something to show. */
@Composable
internal fun WebAppSplash(app: WebApp, session: EngineSession) {
    var isDone by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(initialValue = null, app) {
        value = withContext(Dispatchers.IO) { WebAppIcons.load(context, app)?.asImageBitmap() }
    }
    LaunchedEffect(session) {
        withTimeoutOrNull(MAX_SPLASH_MS) {
            session.state.first { it.loadError != null || (WebApp.isWebUrl(it.url) && (!it.isLoading || it.loadProgress >= 70)) }
            CompletableDeferred<Unit>().also { drawn -> session.whenReadyToDraw { drawn.complete(Unit) } }.await()
        }
        isDone = true
    }
    AnimatedVisibility(
        visible = !isDone,
        enter = EnterTransition.None,
        exit = fadeOut(tween(durationMillis = 160)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(FocalTheme.colors.canvasBackground)
                .consumeClicks()
                .testTag("web_app_splash"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        ) {
            icon?.let {
                Image(
                    bitmap = it,
                    contentDescription = null,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp)),
                )
            }
            Text(text = app.name, style = FocalTheme.typography.sheetTitle, color = FocalTheme.colors.inkPrimary)
        }
    }
}

/**
 * Whether the top of the page is dark, so that the strip behind the status icons can match it. Like
 * the rest of Focal, the strip is only ever dark or light and never takes a colour of the site.
 */
@Composable
internal fun rememberPageIsDark(window: Window, session: EngineSession, isEnabled: Boolean, initial: Boolean): Boolean {
    val glass = remember { AdaptiveGlassController(initialDarkGlass = initial) }
    DisposableEffect(glass) {
        onDispose { glass.close() }
    }
    val state by glass.state.collectAsStateWithLifecycle()
    val topPx by rememberUpdatedState(WindowInsets.safeDrawing.getTop(LocalDensity.current))
    LaunchedEffect(session, isEnabled) {
        if (!isEnabled) return@LaunchedEffect
        val sample = {
            val width = window.decorView.width
            if (width > 0) glass.onNavigationCommitted(window, Rect(width / 20, topPx + 4, width - width / 20, topPx + 4 + SAMPLE_HEIGHT_PX))
        }
        delay(SETTLE_MS)
        sample()
        session.events
            .filter { it is EngineSessionEvent.NavigationCommitted || it is EngineSessionEvent.PageLoaded }
            .collectLatest {
                delay(SETTLE_MS)
                sample()
                // Many apps draw their header with a script after the page has loaded.
                delay(LATE_MS)
                sample()
            }
    }
    return state.isDarkGlass
}

private const val MAX_SPLASH_MS = 8_000L
private const val SETTLE_MS = 250L
private const val LATE_MS = 1_200L
private const val SAMPLE_HEIGHT_PX = 32
