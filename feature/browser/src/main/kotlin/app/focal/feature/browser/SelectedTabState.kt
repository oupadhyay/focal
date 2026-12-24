package app.focal.feature.browser

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.StateFlow

// State that belongs to the selected tab and must never show the previous tab's value.
//
// Do not write `val x = key(sessionId) { flow.collectAsState().value }` for this. When the key
// changes, Compose builds everything after that line a second time and drops the copy one frame
// later. The copy has its own `remember` values and effects, and can take the tab's events.

/** The current value of a flow that can be replaced by the flow of another tab. */
@Composable
fun <T : Any> StateFlow<T>?.collectForSelectedTab(): T? {
    val flow = this
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latest = remember(flow) { mutableStateOf(flow?.value) }
    LaunchedEffect(flow, lifecycle) {
        if (flow == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { flow.collect { latest.value = it } }
    }
    return latest.value
}

/** Animates color changes of one tab, and starts at once with the color of the next tab. */
@Composable
internal fun animateColorForSelectedTab(sessionId: String?, target: Color): State<Color> {
    val color = remember(sessionId) { Animatable(target) }
    LaunchedEffect(color, target) {
        color.animateTo(target, tween(durationMillis = 110, easing = FastOutSlowInEasing))
    }
    return remember(color) { color.asState() }
}
