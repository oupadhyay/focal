package app.focal

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.focal.design.consumeClicks
import app.focal.engine.api.EngineSessionUiHost
import app.focal.engine.api.PagePromptRequest

/** Compose-observable [EngineSessionUiHost] shared by the main window and Custom Tabs. */
@Stable
internal class PageUiHostState : EngineSessionUiHost {
    data class Fullscreen(val view: View, val requestExit: () -> Unit)

    var fullscreen by mutableStateOf<Fullscreen?>(null)
        private set
    /** Width and height of the fullscreen video. `null` for fullscreen content without a video. */
    var fullscreenVideoSize by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    val fullscreenLandscape: Boolean?
        get() = fullscreenVideoSize?.let { (width, height) -> width > height }
    var prompt by mutableStateOf<PagePromptRequest?>(null)
        private set

    val isBlocking: Boolean
        get() = prompt != null || fullscreen != null

    override fun onEnterFullscreen(view: View, requestExit: () -> Unit) {
        fullscreenVideoSize = null
        fullscreen = Fullscreen(view, requestExit)
    }

    override fun onFullscreenVideoSize(width: Int, height: Int) {
        if (fullscreen != null) fullscreenVideoSize = width to height
    }

    override fun onExitFullscreen() {
        fullscreen = null
        fullscreenVideoSize = null
    }

    override fun onPagePrompt(request: PagePromptRequest) {
        prompt = request
    }

    /** Clears the visible prompt first, because answering it can show the next one at once. */
    fun answerPrompt(answer: (PagePromptRequest) -> Unit) {
        val current = prompt ?: return
        prompt = null
        answer(current)
    }

    /** Back and Escape: cancels the prompt, or else leaves fullscreen. */
    fun handleBack(): Boolean {
        if (prompt != null) {
            answerPrompt { it.dismiss() }
            return true
        }
        val active = fullscreen ?: return false
        active.requestExit()
        return true
    }

    /** The tab left the screen. The session has already cancelled its open prompts. */
    fun reset() {
        prompt = null
        onExitFullscreen()
    }
}

/** Page content that covers the whole window: hidden system bars, screen kept on, video rotated. */
@Composable
internal fun PageFullscreenLayer(
    activity: Activity,
    state: PageUiHostState,
    isInPictureInPictureMode: Boolean = false,
) {
    val fullscreen = state.fullscreen ?: return
    val landscape = state.fullscreenLandscape

    DisposableEffect(fullscreen) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        val previousBehavior = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = previousBehavior
        }
    }
    if (landscape != null && !isInPictureInPictureMode) {
        DisposableEffect(fullscreen, landscape) {
            val previousOrientation = activity.requestedOrientation
            activity.requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
            onDispose { activity.requestedOrientation = previousOrientation }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .consumeClicks()
            .testTag("page_fullscreen_layer"),
    ) {
        key(fullscreen) {
            AndroidView(
                factory = { context ->
                    FrameLayout(context).apply {
                        keepScreenOn = true
                        (fullscreen.view.parent as? ViewGroup)?.removeView(fullscreen.view)
                        addView(
                            fullscreen.view,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                },
                onRelease = { it.removeAllViews() },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
