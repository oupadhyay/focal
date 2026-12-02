package app.focal.feature.reader

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalTheme
import app.focal.design.SiteFavicon
import app.focal.sync.PeerDevicePresence
import app.focal.sync.SyncConnectionStatus
import app.focal.sync.SyncRelaySessionManager
import app.focal.sync.SyncSessionUiState
import kotlinx.coroutines.delay

/**
 * Zero-Account E2EE Multi-Device Sync & Devices sub-page inside [GlobalSettingsSheet].
 *
 * Supports Android-to-Android and Android-to-Desktop live tab presence, pairing link copy/share,
 * in-app paste-and-join (routed through Focal's explicit SAS confirmation modal), editable device
 * display name, and self-hosted Cloudflare Worker custom `wss://` relay configuration.
 */
@Composable
internal fun SyncSettingsSubPage(
    syncState: SyncSessionUiState,
    statusMessage: String? = null,
    onStartOrRotatePairing: () -> Unit,
    onStageIncomingPairingUri: (String) -> Unit,
    onSetDeviceName: (String) -> Unit,
    onSetRelayUrl: (String) -> Unit,
    onReconnect: () -> Unit,
    onUnpair: () -> Unit,
    onOpenPeerTab: ((String) -> Unit)? = null,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current

    var joinUriInput by remember { mutableStateOf("") }
    var deviceNameInput by remember(syncState.deviceName) { mutableStateOf(syncState.deviceName) }
    var relayUrlInput by remember(syncState.relayBaseUrl) { mutableStateOf(syncState.relayBaseUrl) }
    var copiedFeedback by remember { mutableStateOf(false) }
    var confirmingUnpair by remember { mutableStateOf(false) }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(2_000L)
            copiedFeedback = false
        }
    }

    LaunchedEffect(confirmingUnpair) {
        if (confirmingUnpair) {
            delay(3_500L)
            confirmingUnpair = false
        }
    }

    val statusTitle = when (syncState.status) {
        SyncConnectionStatus.CONNECTED -> "Connected"
        SyncConnectionStatus.CONNECTING -> "Connecting…"
        SyncConnectionStatus.PAIRING_READY -> "Ready to Pair"
        SyncConnectionStatus.DISCONNECTED -> "Disconnected"
        SyncConnectionStatus.UNPAIRED -> "Not Paired"
    }

    val statusDotAlpha = when (syncState.status) {
        SyncConnectionStatus.CONNECTED -> 1.0f
        SyncConnectionStatus.CONNECTING,
        SyncConnectionStatus.PAIRING_READY,
        -> 0.55f
        SyncConnectionStatus.DISCONNECTED,
        SyncConnectionStatus.UNPAIRED,
        -> 0.22f
    }

    val statusSubtitle = when (syncState.status) {
        SyncConnectionStatus.UNPAIRED ->
            "Zero-account AES-256-GCM sync across your Android phones, tablets, and Desktop."
        SyncConnectionStatus.CONNECTED -> {
            val peerCount = syncState.peerDevices.size
            val tabCount = syncState.totalPeerTabsCount
            if (peerCount > 0) {
                "$peerCount paired device${if (peerCount == 1) "" else "s"} · $tabCount live tab${if (tabCount == 1) "" else "s"}"
            } else {
                "Encrypted room active · waiting for other paired devices"
            }
        }
        SyncConnectionStatus.CONNECTING -> "Authenticating HMAC v2 room on ${formatRelayHostLabel(syncState.relayBaseUrl)}"
        SyncConnectionStatus.PAIRING_READY -> "Share pairing link with another device to connect"
        SyncConnectionStatus.DISCONNECTED -> "Relay paused or unreachable (${formatRelayHostLabel(syncState.relayBaseUrl)})"
    }

    val copyPairingUri: (String) -> Unit = { uri ->
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText("Focal Sync Pairing Link", uri)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard?.setPrimaryClip(clip)
        copiedFeedback = true
    }

    val sharePairingUri: (String) -> Unit = { uri ->
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Focal E2EE Sync Pairing Link")
            putExtra(Intent.EXTRA_TEXT, uri)
        }
        runCatching {
            context.startActivity(Intent.createChooser(shareIntent, "Share Focal Pairing Link"))
        }
    }

    val submitJoinUri: () -> Unit = {
        val trimmed = joinUriInput.trim()
        if (trimmed.isNotEmpty()) {
            focusManager.clearFocus()
            onStageIncomingPairingUri(trimmed)
            joinUriInput = ""
        }
    }

    // 1. Live Sync Status & Verification Words
    SettingsSectionGroup(title = "Sync Status") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(colors.inkPrimary.copy(alpha = statusDotAlpha)),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = statusTitle,
                            style = typography.cardTitle,
                            color = colors.inkPrimary,
                            modifier = Modifier.testTag("sync_status_title"),
                        )
                        Text(
                            text = statusSubtitle,
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                        )
                    }
                }

                if (syncState.isPaired) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvasBackground.copy(alpha = 0.42f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "Verification words (compare on all devices)",
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = syncState.sasVerificationCode ?: "— · — · — · —",
                            style = typography.cardTitle,
                            color = colors.inkPrimary,
                            modifier = Modifier.testTag("sync_sas_code"),
                        )
                        syncState.roomIdShort?.let { roomShort ->
                            Text(
                                text = "Room $roomShort… · Private Aperture tabs never sync",
                                style = typography.captionMetadata,
                                color = colors.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (syncState.status != SyncConnectionStatus.CONNECTED) {
                            SettingsPillButton(
                                label = "Reconnect",
                                active = true,
                                onClick = onReconnect,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("sync_reconnect_button"),
                            )
                        }
                        SettingsPillButton(
                            label = if (confirmingUnpair) "Confirm Unpair" else "Unpair",
                            active = confirmingUnpair,
                            onClick = {
                                if (confirmingUnpair) {
                                    confirmingUnpair = false
                                    onUnpair()
                                } else {
                                    confirmingUnpair = true
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("sync_unpair_button"),
                        )
                    }
                } else {
                    SettingsPillButton(
                        label = "Start New Sync Room",
                        active = true,
                        onClick = onStartOrRotatePairing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sync_start_pairing_button"),
                    )
                }
            }
        }
    }

    // 2. Pair Another Device (Share/Copy Link OR Paste Link to Join)
    SettingsSectionGroup(title = "Pair Another Device") {
        FocalGroupedCard {
            val activePairingUri = syncState.pairingUri
            if (activePairingUri != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Send this link to your other Android phone or Desktop extension",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvasBackground.copy(alpha = 0.42f))
                            .clickable { copyPairingUri(activePairingUri) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = activePairingUri,
                            style = typography.captionMetadata,
                            color = colors.inkPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("sync_pairing_uri_preview"),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SettingsPillButton(
                            label = if (copiedFeedback) "Copied" else "Copy Link",
                            active = true,
                            onClick = { copyPairingUri(activePairingUri) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("sync_copy_link_button"),
                        )
                        SettingsPillButton(
                            label = "Share",
                            active = false,
                            onClick = { sharePairingUri(activePairingUri) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("sync_share_link_button"),
                        )
                        SettingsPillButton(
                            label = "Rotate",
                            active = false,
                            onClick = onStartOrRotatePairing,
                            modifier = Modifier.testTag("sync_rotate_key_button"),
                        )
                    }
                }
                FocalHairlineDivider()
            }

            // Join Existing Room via Pasted Pairing Link (Triggers Explicit SAS Modal)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Join existing sync room",
                    style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                    color = colors.inkPrimary,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.canvasBackground.copy(alpha = 0.42f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (joinUriInput.isEmpty()) {
                            Text(
                                text = "focal-pair://v1?secret=…",
                                style = typography.bodyCompact,
                                color = colors.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = joinUriInput,
                            onValueChange = { joinUriInput = it },
                            singleLine = true,
                            textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                            cursorBrush = SolidColor(colors.inkPrimary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { submitJoinUri() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sync_join_uri_input"),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsPillButton(
                        label = "Paste",
                        active = false,
                        onClick = {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            val pasted = clipboard?.primaryClip?.getItemAt(0)
                                ?.coerceToText(context)?.toString()?.trim().orEmpty()
                            if (pasted.isNotEmpty()) {
                                joinUriInput = pasted
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("sync_paste_uri_button"),
                    )
                    SettingsPillButton(
                        label = "Join Room",
                        active = true,
                        enabled = joinUriInput.trim().isNotEmpty(),
                        onClick = submitJoinUri,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("sync_join_uri_button"),
                    )
                }
            }
        }
    }

    // 3. Connected Peer Devices & Open Tabs
    if (syncState.isPaired) {
        SettingsSectionGroup(title = "Synced Devices") {
            FocalGroupedCard {
                if (syncState.peerDevices.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "No other devices seen yet",
                            style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                        )
                        Text(
                            text = "Pair another Android phone or Desktop extension to view its open tabs in the Tab Switcher.",
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                        )
                    }
                } else {
                    syncState.peerDevices.forEachIndexed { index, peer ->
                        if (index > 0) {
                            FocalHairlineDivider()
                        }
                        PeerDeviceSummaryBlock(
                            peer = peer,
                            onOpenPeerTab = onOpenPeerTab,
                        )
                    }
                }
            }
        }
    }

    // 4. Device Name & Self-Hosted Relay Configuration
    SettingsSectionGroup(title = "Device & Relay Server") {
        FocalGroupedCard {
            // Device Display Name
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "This device name",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvasBackground.copy(alpha = 0.42f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (deviceNameInput.isEmpty()) {
                            Text(
                                text = "Pixel 9",
                                style = typography.bodyCompact,
                                color = colors.inkFaint,
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = deviceNameInput,
                            onValueChange = {
                                if (it.length <= SyncRelaySessionManager.MAX_DEVICE_NAME_LENGTH) {
                                    deviceNameInput = it
                                }
                            },
                            singleLine = true,
                            textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                            cursorBrush = SolidColor(colors.inkPrimary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Words,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    focusManager.clearFocus()
                                    onSetDeviceName(deviceNameInput)
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sync_device_name_input"),
                        )
                    }
                    SettingsPillButton(
                        label = "Save",
                        active = deviceNameInput.trim() != syncState.deviceName,
                        onClick = {
                            focusManager.clearFocus()
                            onSetDeviceName(deviceNameInput)
                        },
                        modifier = Modifier.testTag("sync_save_device_name_button"),
                    )
                }
            }

            FocalHairlineDivider()

            // Custom Relay Server URL (Cloudflare Worker)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Sync relay URL (wss://)",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                    if (syncState.isCustomRelay) {
                        Text(
                            text = "Custom",
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.canvasBackground.copy(alpha = 0.42f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (relayUrlInput.isEmpty()) {
                        Text(
                            text = "wss://focal-sync-relay.your-subdomain.workers.dev",
                            style = typography.bodyCompact,
                            color = colors.inkFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = relayUrlInput,
                        onValueChange = { relayUrlInput = it },
                        singleLine = true,
                        textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                        cursorBrush = SolidColor(colors.inkPrimary),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                focusManager.clearFocus()
                                onSetRelayUrl(relayUrlInput)
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sync_relay_url_input"),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsPillButton(
                        label = "Save Relay",
                        active = true,
                        onClick = {
                            focusManager.clearFocus()
                            onSetRelayUrl(relayUrlInput)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("sync_save_relay_url_button"),
                    )
                    if (syncState.isCustomRelay) {
                        SettingsPillButton(
                            label = "Reset Default",
                            active = false,
                            onClick = {
                                focusManager.clearFocus()
                                relayUrlInput = SyncRelaySessionManager.DEFAULT_RELAY_BASE_URL
                                onSetRelayUrl("")
                            },
                            modifier = Modifier.testTag("sync_reset_relay_url_button"),
                        )
                    }
                }
                if (!statusMessage.isNullOrBlank()) {
                    Text(
                        text = statusMessage,
                        style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                        color = colors.inkPrimary,
                        modifier = Modifier.testTag("sync_status_feedback"),
                    )
                }
                Text(
                    text = "Self-host sync-relay/ on Cloudflare Workers for free. Generated pairing links automatically include your custom relay URL for other devices.",
                    style = typography.captionMetadata,
                    color = colors.inkFaint,
                )
            }
        }
    }
}

@Composable
private fun PeerDeviceSummaryBlock(
    peer: PeerDevicePresence,
    onOpenPeerTab: ((String) -> Unit)?,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val platformLabel = if (peer.isDesktop) "Desktop" else "Android"
    val tabCountLabel = if (peer.tabs.size == 1) "1 open tab" else "${peer.tabs.size} open tabs"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(14.dp)
            .testTag("sync_peer_device_${peer.senderId}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                imageVector = if (peer.isDesktop) FocalGlyphs.Laptop else FocalGlyphs.Smartphone,
                contentDescription = null,
                tint = colors.inkPrimary,
                modifier = Modifier.size(16.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peer.deviceName,
                    style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                    color = colors.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$platformLabel · $tabCountLabel",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
            }
        }

        if (peer.tabs.isNotEmpty() && onOpenPeerTab != null) {
            peer.tabs.take(4).forEach { tab ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button) { onOpenPeerTab(tab.url) }
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SiteFavicon(
                        urlOrDomain = tab.url,
                        size = 15.dp,
                        cornerRadius = 4.dp,
                    )
                    Text(
                        text = tab.title.ifBlank { tab.url },
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = FocalGlyphs.ExternalArrow,
                        contentDescription = "Open tab",
                        tint = colors.inkFaint,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
    }
}

internal fun formatSyncHubSubtitle(syncState: SyncSessionUiState): String = when (syncState.status) {
    SyncConnectionStatus.UNPAIRED -> "Pair Android & Desktop devices (E2EE)"
    SyncConnectionStatus.PAIRING_READY -> syncState.sasVerificationCode?.let { "Ready · $it" } ?: "Ready to pair"
    SyncConnectionStatus.CONNECTING -> "Connecting to relay…"
    SyncConnectionStatus.CONNECTED -> {
        val peers = syncState.peerDevices.size
        val tabs = syncState.totalPeerTabsCount
        when {
            peers > 0 && tabs > 0 -> "Connected · $peers device${if (peers == 1) "" else "s"} · $tabs tab${if (tabs == 1) "" else "s"}"
            peers > 0 -> "Connected · $peers device${if (peers == 1) "" else "s"}"
            else -> "Connected · ${syncState.deviceName.ifBlank { "Paired" }}"
        }
    }
    SyncConnectionStatus.DISCONNECTED -> "Disconnected · Paired"
}

private fun formatRelayHostLabel(relayUrl: String): String {
    return runCatching {
        val uri = java.net.URI(relayUrl)
        val host = uri.host.orEmpty()
        if (uri.port > 0) "$host:${uri.port}" else host
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: relayUrl
}
