package app.focal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalSwitch
import app.focal.design.FocalTheme
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.SmokedGlassBox

/**
 * Smoked Glass confirmation sheet presented before handing a link off to an external Android app
 * (e.g., Google Play Store, YouTube, Spotify, Maps, or custom `market://` / `intent://` links).
 */
@Composable
fun ExternalAppPromptSheet(
    appName: String,
    displayUrl: String,
    isPrivateAperture: Boolean,
    canRememberAlways: Boolean = !isPrivateAperture,
    onOpenApp: (rememberAlways: Boolean) -> Unit,
    onStayInBrowser: () -> Unit,
    onDismiss: () -> Unit = onStayInBrowser,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val sheetTint = rememberUpdatedState(colors.effectiveSheetGlass)
    var rememberAlways by remember(appName, displayUrl) { mutableStateOf(false) }

    val safeAppName = appName.ifBlank { "App" }
    val titleText = if (safeAppName.equals("App", ignoreCase = true)) {
        "Open in another app?"
    } else {
        "Open in $safeAppName?"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.52f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .testTag("external_app_prompt_sheet"),
        contentAlignment = Alignment.BottomCenter,
    ) {
        SmokedGlassBox(
            shape = FocalGeometry.SheetOuterShape,
            glassTintState = sheetTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
                .focalSheetEntrance(riseDp = 18.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = FocalGeometry.SheetOuterShape,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f),
                )
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.ExternalArrow,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = titleText,
                            style = typography.sheetTitle,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (displayUrl.isNotBlank()) {
                            Text(
                                text = displayUrl,
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Text(
                    text = if (isPrivateAperture) {
                        "You are in Private Aperture. Opening this link will leave private browsing."
                    } else {
                        "Leave Focal and open this link in $safeAppName."
                    },
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )

                if (canRememberAlways && !isPrivateAperture) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FocalGeometry.TileShape)
                            .background(colors.surfacePillSubtle)
                            .clickable(
                                role = androidx.compose.ui.semantics.Role.Switch,
                            ) { rememberAlways = !rememberAlways }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "Always open links in apps (all sites)",
                                style = typography.controlPillLabel,
                                color = colors.inkPrimary,
                            )
                            Text(
                                text = "Change anytime in Settings › Appearance",
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FocalSwitch(
                            checked = rememberAlways,
                            onCheckedChange = null,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .clickable(onClick = onStayInBrowser)
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Stay in Focal",
                            style = typography.controlPillLabel,
                            color = colors.inkPrimary,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(colors.surfacePillActive)
                            .clickable { onOpenApp(rememberAlways && canRememberAlways && !isPrivateAperture) }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Open",
                            style = typography.controlPillLabel,
                            color = colors.inkOnPillActive,
                        )
                    }
                }
            }
        }
    }
}
