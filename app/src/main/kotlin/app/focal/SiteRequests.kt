package app.focal

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import app.focal.engine.api.EngineSessionEvent

// What a page can ask of the window that shows it. Every request must get exactly one answer.

/** Android's file picker for `<input type="file">`. */
@Composable
internal fun rememberFileChooser(): (EngineSessionEvent.FileChooserRequested) -> Unit {
    var pending by remember { mutableStateOf<((List<Uri>?) -> Unit)?>(null) }
    val complete: (List<Uri>?) -> Unit = { uris ->
        val callback = pending
        pending = null
        callback?.invoke(uris)
    }
    val single = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        complete(uri?.let(::listOf))
    }
    val multiple = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        complete(uris.takeIf { it.isNotEmpty() })
    }
    DisposableEffect(Unit) {
        onDispose { complete(null) }
    }
    return { event ->
        complete(null)
        pending = event.onResult
        val mimeTypes = event.mimeTypes
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf("*/*") }
            .toTypedArray()
        runCatching { (if (event.allowMultiple) multiple else single).launch(mimeTypes) }
            .onFailure { complete(null) }
    }
}

/** Camera, microphone, location and protected media: the site's question first, then Android's own. */
internal class SitePermissionPrompts(private val context: Context) {
    var pending by mutableStateOf<EngineSessionEvent.SitePermissionRequested?>(null)
        private set
    private var waitingForAndroid: EngineSessionEvent.SitePermissionRequested? = null
    internal var launchAndroidPrompt: (Array<String>) -> Unit = {}

    fun onRequest(event: EngineSessionEvent.SitePermissionRequested) {
        cancel()
        pending = event
    }

    fun resolve(allow: Boolean) {
        val request = pending ?: return
        pending = null
        if (!allow) {
            request.onDecision(false)
            return
        }
        val missing = SiteRuntimePermissionMath.missingAndroidPermissions(request.resources, ::isGranted)
        if (missing.isEmpty()) {
            request.onDecision(true)
            return
        }
        cancelWaiting()
        waitingForAndroid = request
        runCatching { launchAndroidPrompt(missing.toTypedArray()) }.onFailure { cancelWaiting() }
    }

    internal fun onAndroidAnswer(results: Map<String, Boolean>) {
        val request = waitingForAndroid ?: return
        waitingForAndroid = null
        request.onDecision(
            SiteRuntimePermissionMath.areSiteResourcesSatisfied(request.resources) { results[it] == true || isGranted(it) },
        )
    }

    /** The page left the screen, or asked for something else. */
    fun cancel() {
        val request = pending
        pending = null
        request?.onDecision?.invoke(false)
        cancelWaiting()
    }

    private fun cancelWaiting() {
        val request = waitingForAndroid
        waitingForAndroid = null
        request?.onDecision?.invoke(false)
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

@Composable
internal fun rememberSitePermissionPrompts(): SitePermissionPrompts {
    val context = LocalContext.current
    val prompts = remember(context) { SitePermissionPrompts(context) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
        prompts::onAndroidAnswer,
    )
    prompts.launchAndroidPrompt = { launcher.launch(it) }
    return prompts
}
