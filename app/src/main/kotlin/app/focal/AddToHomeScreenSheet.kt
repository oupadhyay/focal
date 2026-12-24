package app.focal

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.focal.design.FocalTheme
import app.focal.design.FocalToggleRow
import app.focal.engine.api.EngineSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The page that was open when the user chose Add to Home Screen. */
internal class HomeScreenRequest(
    val session: EngineSession?,
    val pageUrl: String,
    val title: String,
    val favicon: Bitmap?,
)

@Composable
internal fun AddToHomeScreenSheet(
    request: HomeScreenRequest,
    onClose: () -> Unit,
    load: suspend (HomeScreenRequest) -> WebAppDetails = {
        WebAppLoader.load(it.session, it.pageUrl, it.title, it.favicon)
    },
    onAdd: suspend (app: WebApp, icon: Bitmap, ownWindow: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val start = remember(request) {
        val app = WebApp(request.title.trim(), request.pageUrl, WebApp.siteOf(request.pageUrl))
        WebAppDetails(app, request.favicon, isMaskable = false)
    }
    var details by remember(request) { mutableStateOf(start) }
    var isLoading by remember(request) { mutableStateOf(true) }
    var typedName by remember(request) { mutableStateOf<String?>(null) }
    var ownWindow by remember(request) { mutableStateOf(true) }
    LaunchedEffect(request) {
        details = load(request)
        isLoading = false
    }

    // An app is known by its own name. A single page is better described by its title.
    val suggestedName = if (ownWindow) details.app.name else request.title.trim().ifBlank { details.app.name }
    val name = typedName ?: suggestedName
    val opens = if (ownWindow) details.app.startUrl else request.pageUrl
    val icon = remember(details) {
        FocalHomeScreenShortcut.renderIcon(details.app.name.ifBlank { request.pageUrl }, details.icon, details.isMaskable)
    }
    val add = {
        if (name.isNotBlank() && !isLoading) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    onAdd(details.app.copy(name = name.trim(), startUrl = opens), icon, ownWindow)
                }
                onClose()
            }
        }
    }

    PromptScaffold(
        title = "Add to Home Screen",
        message = opens.removePrefix("https://").removePrefix("www.").removeSuffix("/").take(MAX_ADDRESS_LENGTH),
        confirmLabel = "Add",
        cancelLabel = "Cancel",
        confirmEnabled = name.isNotBlank() && !isLoading,
        onConfirm = { add() },
        onCancel = onClose,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(
                bitmap = remember(icon) { FocalHomeScreenShortcut.visiblePart(icon).asImageBitmap() },
                contentDescription = null,
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, FocalTheme.colors.borderSpecular, RoundedCornerShape(14.dp)),
            )
            PromptTextField(
                value = name,
                onValueChange = { typedName = it },
                placeholder = "Name",
                imeAction = ImeAction.Done,
                onDone = { add() },
                modifier = Modifier
                    .weight(1f)
                    .testTag("home_screen_name"),
            )
        }
        FocalToggleRow(
            title = "Open in Its Own Window",
            subtitle = "Like an app, without tabs or an address bar",
            checked = ownWindow,
            onCheckedChange = { ownWindow = it },
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(FocalTheme.colors.surfacePillSubtle)
                .testTag("home_screen_own_window"),
        )
    }
}

private const val MAX_ADDRESS_LENGTH = 90
