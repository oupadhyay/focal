package app.focal

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/** Returns an action that asks for the browser role, or null when Focal already holds it. */
@Composable
internal fun rememberDefaultBrowserRequest(): (() -> Unit)? {
    val context = LocalContext.current
    val roleManager = remember(context) { context.getSystemService(RoleManager::class.java) } ?: return null
    fun canAsk() = roleManager.isRoleAvailable(RoleManager.ROLE_BROWSER) &&
        !roleManager.isRoleHeld(RoleManager.ROLE_BROWSER)

    var shouldOffer by remember { mutableStateOf(canAsk()) }
    var requestedAtMs by remember { mutableLongStateOf(0L) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { shouldOffer = canAsk() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        shouldOffer = canAsk()
        // After two refusals Android closes the request at once without showing it.
        val wasSuppressed = result.resultCode != Activity.RESULT_OK &&
            SystemClock.elapsedRealtime() - requestedAtMs < SUPPRESSED_REQUEST_MS
        if (wasSuppressed) {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        }
    }
    if (!shouldOffer) return null
    return {
        requestedAtMs = SystemClock.elapsedRealtime()
        runCatching { launcher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_BROWSER)) }
    }
}

private const val SUPPRESSED_REQUEST_MS = 400L
