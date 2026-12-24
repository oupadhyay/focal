package app.focal.feature.browser

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import app.focal.design.FocalMotion
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Turns the page's pull gesture into the progress of [FocalPullToRefreshPuck] and a reload. */
class PullToRefreshState internal constructor(
    private val scope: CoroutineScope,
    private val haptics: HapticFeedback,
) {
    val progress = mutableFloatStateOf(0f)
    var isRefreshing by mutableStateOf(false)
        private set
    private var animation: Job? = null
    private var hapticSent = false

    fun reset() {
        animation?.cancel()
        hapticSent = false
        isRefreshing = false
        progress.floatValue = 0f
    }

    fun onGesture(event: EngineSessionEvent.PullToRefreshGesture, session: EngineSession, reload: () -> Unit) {
        animation?.cancel()
        if (event.isActive) {
            isRefreshing = false
            val pulled = PullToRefreshPhysics.progressForRawPullDp(event.rawPullDp)
            progress.floatValue = pulled
            if (pulled >= 1f && !hapticSent) {
                hapticSent = true
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            } else if (pulled < 0.88f) {
                hapticSent = false
            }
            return
        }
        hapticSent = false
        isRefreshing = event.released && PullToRefreshPhysics.shouldTriggerRefresh(event.rawPullDp)
        if (isRefreshing) reload()
        animation = scope.launch {
            if (isRefreshing) {
                animateTo(PullToRefreshPhysics.REFRESH_HOLD_PROGRESS)
                val startMs = SystemClock.uptimeMillis()
                delay(420L)
                while (session.state.value.isLoading && SystemClock.uptimeMillis() - startMs < 4_500L) {
                    delay(90L)
                }
            }
            animateTo(0f)
            isRefreshing = false
        }
    }

    private suspend fun animateTo(target: Float) {
        Animatable(progress.floatValue).animateTo(target, FocalMotion.smartPillSpring()) {
            progress.floatValue = value
        }
    }
}

@Composable
fun rememberPullToRefreshState(): PullToRefreshState {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    return remember(scope, haptics) { PullToRefreshState(scope, haptics) }
}
