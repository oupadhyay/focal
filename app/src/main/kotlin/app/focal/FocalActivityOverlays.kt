package app.focal

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.database.DownloadRecordEntity
import app.focal.database.OriginHiddenSelectorsCodec
import app.focal.database.OriginOverrideEntity
import app.focal.design.FocalGlyphs
import app.focal.design.FocalTheme
import app.focal.design.consumeClicks
import app.focal.design.shaders.SmokedGlassBox
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.SiteThemeMode
import app.focal.feature.reader.UpdateBannerState
import java.util.Locale

internal data class PendingExternalAppPrompt(
    val resolution: ExternalAppResolution,
    val onStayInBrowser: () -> Unit,
)

/**
 * Explicit user confirmation sheet for `focal-pair://` deep links (`P0-6`), preventing zero-click
 * E2EE session hijacks by requiring visual verification of the 4-part SAS code and relay host.
 */
@Composable
internal fun IncomingPairingConfirmationModal(
    request: PendingPairingRequest,
    onConfirmAndPair: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val sheetTint = rememberUpdatedState(colors.effectiveSheetGlass)
    val preview = request.preview

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.48f))
            .clickable(onClick = onCancel),
        contentAlignment = Alignment.BottomCenter,
    ) {
        SmokedGlassBox(
            shape = RoundedCornerShape(26.dp),
            glassTintState = sheetTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = if (preview != null) "Confirm Focal Bridge Pairing" else "Blocked Pairing Link",
                    style = typography.sheetTitle,
                    color = colors.inkPrimary,
                )

                if (preview == null) {
                    Text(
                        text = request.errorMessage ?: "Invalid or insecure focal-pair:// URI.",
                        style = typography.bodyCompact,
                        color = colors.inkSecondary,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(colors.surfacePillActive)
                            .clickable(onClick = onCancel)
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Dismiss",
                            style = typography.controlPillLabel,
                            color = colors.inkOnPillActive,
                        )
                    }
                } else {
                    Text(
                        text = "Verify that the 4-part Short Authentication String below matches your Desktop Focal Bridge extension before pairing.",
                        style = typography.bodyCompact,
                        color = colors.inkSecondary,
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.surfacePillSubtle)
                            .border(1.dp, colors.borderSpecular, RoundedCornerShape(16.dp))
                            .padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "SHORT AUTHENTICATION STRING (SAS)",
                            style = typography.captionMetadata,
                            color = colors.inkFaint,
                        )
                        Text(
                            text = preview.sas,
                            style = typography.cardTitle,
                            color = colors.inkPrimary,
                        )
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.surfacePillSubtle)
                            .border(1.dp, colors.borderSpecular, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (preview.isCustomRelay) {
                                "⚠ CUSTOM RELAY HOST · VERIFY TRUST"
                            } else {
                                "TLS RELAY ENDPOINT"
                            },
                            style = typography.captionMetadata,
                            color = if (preview.isCustomRelay) colors.inkPrimary else colors.inkFaint,
                        )
                        Text(
                            text = "${preview.relayHost} · room ${preview.roomIdShort}…",
                            style = typography.urlDomainPill,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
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
                                .border(1.dp, colors.borderSpecular, CircleShape)
                                .clickable(onClick = onCancel)
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Cancel",
                                style = typography.controlPillLabel,
                                color = colors.inkPrimary,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(colors.surfacePillActive)
                                .clickable(onClick = onConfirmAndPair)
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Confirm & Pair",
                                style = typography.controlPillLabel,
                                color = colors.inkOnPillActive,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun copyTextToClipboard(
    context: Context,
    label: String,
    text: String,
    isSensitive: Boolean,
) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    cm.setPrimaryClip(clip)
}

internal fun inferImageMimeType(url: String): String? {
    val path = runCatching { Uri.parse(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
    return when {
        path.endsWith(".png") -> "image/png"
        path.endsWith(".webp") -> "image/webp"
        path.endsWith(".gif") -> "image/gif"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".avif") -> "image/avif"
        path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
        else -> null
    }
}

internal fun OriginOverrideEntity.toEngineOverrides(): OriginOverrides = OriginOverrides(
    origin = OriginKeyNormalizer.normalize(origin),
    blockAdsAndTrackers = blockAdsAndTrackers,
    siteThemeMode = SiteThemeMode.fromStorage(siteThemeMode),
    overridePublisherFonts = overridePublisherFonts,
    pageZoomPercent = pageZoomPercent,
    javascriptEnabled = javascriptEnabled,
    desktopSite = desktopSite,
    autoReaderMode = autoReaderMode,
    readerThemeId = readerThemeId,
    readerUseSerif = readerUseSerif,
    readerFontSizeSp = readerFontSizeSp,
    readerLineHeight = readerLineHeight,
    hiddenCssSelectors = OriginHiddenSelectorsCodec.decode(hiddenCssSelectorsJson),
)

internal fun OriginOverrides.toEntity(updatedAtEpochMs: Long): OriginOverrideEntity = OriginOverrideEntity(
    origin = OriginKeyNormalizer.normalize(origin),
    blockAdsAndTrackers = blockAdsAndTrackers,
    siteThemeMode = siteThemeMode.name,
    overridePublisherFonts = overridePublisherFonts,
    pageZoomPercent = pageZoomPercent,
    javascriptEnabled = javascriptEnabled,
    desktopSite = desktopSite,
    autoReaderMode = autoReaderMode,
    readerThemeId = readerThemeId,
    readerUseSerif = readerUseSerif,
    readerFontSizeSp = readerFontSizeSp,
    readerLineHeight = readerLineHeight,
    updatedAtEpochMs = updatedAtEpochMs,
    hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(hiddenCssSelectors),
)

@Composable
internal fun FocalUpdateAvailablePill(
    updateState: UpdateBannerState,
    onStartUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onGrantPermission: () -> Unit,
    onDismissPill: (tagName: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (updateState !is UpdateBannerState.Available &&
        updateState !is UpdateBannerState.Downloading &&
        updateState !is UpdateBannerState.Verifying &&
        updateState !is UpdateBannerState.PermissionRequired &&
        updateState !is UpdateBannerState.Installing
    ) {
        return
    }
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val pillShape = RoundedCornerShape(24.dp)

    val pillTint = rememberUpdatedState(colors.effectiveSheetGlass)

    SmokedGlassBox(
        shape = pillShape,
        glassTintState = pillTint,
        borderSpecular = colors.borderSpecular,
        modifier = modifier
            .consumeClicks()
            .testTag("floating_update_pill"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = FocalGlyphs.Aperture,
                    contentDescription = null,
                    tint = colors.inkPrimary,
                    modifier = Modifier.size(15.dp),
                )

                when (updateState) {
                    is UpdateBannerState.Available -> {
                        Text(
                            text = "Focal ${updateState.tagName} ready",
                            style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.surfacePillActive)
                                .clickable(onClick = onStartUpdate)
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Update",
                                style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.inkOnPillActive,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable { onDismissPill(updateState.tagName) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Close,
                                contentDescription = "Dismiss update notice",
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    is UpdateBannerState.Downloading -> {
                        val pct = (updateState.progress.coerceIn(0f, 1f) * 100f).toInt()
                        Text(
                            text = "Updating ${updateState.tagName} · $pct%",
                            style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.inkPrimary,
                            maxLines = 1,
                        )
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onCancelUpdate),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Close,
                                contentDescription = "Cancel update",
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    is UpdateBannerState.Verifying -> {
                        Text(
                            text = "Verifying ${updateState.tagName}…",
                            style = typography.controlPillLabel.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                            maxLines = 1,
                        )
                    }

                    is UpdateBannerState.PermissionRequired -> {
                        Text(
                            text = "Allow Focal updates",
                            style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.inkPrimary,
                            maxLines = 1,
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.surfacePillActive)
                                .clickable(onClick = onGrantPermission)
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Allow",
                                style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.inkOnPillActive,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable { onDismissPill(updateState.tagName) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Close,
                                contentDescription = "Dismiss update notice",
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    is UpdateBannerState.Installing -> {
                        Text(
                            text = "Installing ${updateState.tagName}…",
                            style = typography.controlPillLabel.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                            maxLines = 1,
                        )
                    }

                    else -> Unit
                }
            }

            if (updateState is UpdateBannerState.Downloading) {
                Box(
                    modifier = Modifier
                        .width(190.dp)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(updateState.progress.coerceIn(0.03f, 1f))
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(colors.inkPrimary),
                    )
                }
            }
        }
    }
}

/**
 * Pure intent-URL extraction and download MIME/extension resolution helpers so external
 * `ACTION_VIEW` (including GitHub Release asset downloads with explicit MIME types) and
 * `ACTION_SEND` shared links open cleanly and keep their real `.apk`/`.zip`/`.pdf` metadata.
 */
internal object FocalExternalIntentAndDownloadMath {
    private val HTTP_URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private val DISPOSITION_EXT_FILENAME_REGEX = Regex(
        """filename\*\s*=\s*(?:[^']*''?)([^;\r\n]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val DISPOSITION_FILENAME_REGEX = Regex(
        """filename\s*=\s*(?:"([^"\r\n]+)"|([^;\r\n]+))""",
        RegexOption.IGNORE_CASE,
    )
    private val GENERIC_MIMES = setOf(
        "application/octet-stream",
        "binary/octet-stream",
        "application/unknown",
        "*/*",
    )

    fun isLaunchedFromHistory(intentFlags: Int): Boolean =
        (intentFlags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0

    fun scrubConsumedLaunchIntent(source: Intent, extraLaunchModeKey: String): Intent {
        return Intent(source).apply {
            if (action == Intent.ACTION_VIEW || action == Intent.ACTION_SEND) {
                action = Intent.ACTION_MAIN
                setDataAndType(null, null)
            }
            val clearedText = runCatching { removeExtra(Intent.EXTRA_TEXT) }.isSuccess
            val clearedMode = runCatching { removeExtra(extraLaunchModeKey) }.isSuccess
            if (!clearedText || !clearedMode) {
                replaceExtras(null as android.os.Bundle?)
            }
        }
    }

    fun normalizeExternalUrlKey(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val uri = Uri.parse(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return@runCatching null
            if (scheme != "https" && scheme != "http") return@runCatching null
            val host = uri.host
                ?.lowercase(Locale.ROOT)
                ?.removePrefix("www.")
                ?.takeIf { it.isNotEmpty() }
                ?: return@runCatching null
            val port = uri.port
            val defaultPort = if (scheme == "https") 443 else 80
            val portPart = if (port > 0 && port != defaultPort) ":$port" else ""
            val userInfoPart = uri.encodedUserInfo
                ?.takeIf { it.isNotEmpty() }
                ?.let { "$it@" }
                .orEmpty()
            val pathPart = uri.encodedPath.orEmpty().trimEnd('/')
            val queryPart = uri.encodedQuery
                ?.takeIf { it.isNotEmpty() }
                ?.let { "?$it" }
                .orEmpty()
            val fragmentPart = uri.encodedFragment
                ?.takeIf { it.isNotEmpty() }
                ?.let { "#$it" }
                .orEmpty()
            "$userInfoPart$host$portPart$pathPart$queryPart$fragmentPart"
        }.getOrNull()
    }

    fun isSameExternalDestination(existingUrl: String?, incomingUrl: String?): Boolean {
        val existingKey = normalizeExternalUrlKey(existingUrl) ?: return false
        val incomingKey = normalizeExternalUrlKey(incomingUrl) ?: return false
        return existingKey == incomingKey
    }

    fun extractLaunchUrl(
        action: String?,
        dataString: String?,
        sharedText: String?,
        intentFlags: Int = 0,
    ): String? {
        if (isLaunchedFromHistory(intentFlags)) return null
        val direct = dataString?.trim().orEmpty()
        if (direct.startsWith("https://", ignoreCase = true) ||
            direct.startsWith("http://", ignoreCase = true) ||
            direct.startsWith("focal-pair://", ignoreCase = true)
        ) {
            return direct
        }
        if (action == Intent.ACTION_SEND && !sharedText.isNullOrBlank()) {
            val match = HTTP_URL_REGEX.find(sharedText)?.value ?: return null
            return match.trimEnd('.', ',', ';', ':', ')', ']', '}')
        }
        return null
    }

    fun extractContentDispositionFileName(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrBlank()) return null
        val extMatch = DISPOSITION_EXT_FILENAME_REGEX.find(contentDisposition)?.groupValues?.getOrNull(1)
        val rawName = if (!extMatch.isNullOrBlank()) {
            runCatching { Uri.decode(extMatch.trim().trim('"', '\'')) }.getOrNull() ?: extMatch.trim()
        } else {
            val stdMatch = DISPOSITION_FILENAME_REGEX.find(contentDisposition)
            (stdMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: stdMatch?.groupValues?.getOrNull(2))
                ?.trim()
                ?.trim('"', '\'')
        }
        return rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith(".") }
    }

    fun resolveDownloadMimeType(
        url: String,
        fileNameHint: String?,
        serverMimeType: String?,
    ): String? {
        val cleanedServer = serverMimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        if (cleanedServer != null && cleanedServer !in GENERIC_MIMES) {
            return cleanedServer
        }
        val inferred = inferMimeFromNameOrUrl(fileNameHint) ?: inferMimeFromNameOrUrl(url)
        return inferred ?: cleanedServer
    }

    fun preserveKnownFileExtension(
        url: String,
        guessedFileName: String,
        contentDispositionFileName: String? = null,
    ): String {
        if (!guessedFileName.endsWith(".bin", ignoreCase = true)) return guessedFileName
        val withoutBin = guessedFileName.dropLast(4)
        if (KNOWN_EXTENSIONS.any { withoutBin.endsWith(it, ignoreCase = true) }) {
            return withoutBin
        }
        val dispositionExt = contentDispositionFileName?.let { name ->
            KNOWN_EXTENSIONS.firstOrNull { name.endsWith(it, ignoreCase = true) }
        }
        val pathSegment = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val knownExt = dispositionExt
            ?: KNOWN_EXTENSIONS.firstOrNull { pathSegment.endsWith(it, ignoreCase = true) }
            ?: return guessedFileName
        return "$withoutBin$knownExt"
    }

    private fun inferMimeFromNameOrUrl(raw: String?): String? {
        val candidate = raw
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?: return null
        return when {
            candidate.endsWith(".apk") -> "application/vnd.android.package-archive"
            candidate.endsWith(".zip") -> "application/zip"
            candidate.endsWith(".pdf") -> "application/pdf"
            candidate.endsWith(".txt") || candidate.endsWith(".log") || candidate.endsWith(".md") -> "text/plain"
            candidate.endsWith(".json") -> "application/json"
            candidate.endsWith(".csv") -> "text/csv"
            candidate.endsWith(".png") -> "image/png"
            candidate.endsWith(".jpg") || candidate.endsWith(".jpeg") -> "image/jpeg"
            candidate.endsWith(".webp") -> "image/webp"
            candidate.endsWith(".gif") -> "image/gif"
            candidate.endsWith(".svg") -> "image/svg+xml"
            candidate.endsWith(".mp4") -> "video/mp4"
            candidate.endsWith(".webm") -> "video/webm"
            candidate.endsWith(".mp3") -> "audio/mpeg"
            else -> null
        }
    }

    private val KNOWN_EXTENSIONS = listOf(
        ".apk",
        ".zip",
        ".pdf",
        ".txt",
        ".json",
        ".csv",
        ".png",
        ".jpg",
        ".jpeg",
        ".webp",
        ".gif",
        ".svg",
        ".mp4",
        ".webm",
        ".mp3",
    )
}

internal data class DownloadBannerNotice(
    val fileName: String,
    val isCompleted: Boolean = false,
    val isInProgress: Boolean = false,
    val savedRecord: DownloadRecordEntity? = null,
    val errorMessage: String? = null,
    val customMessage: String? = null,
)

@Composable
internal fun FocalDownloadStartedPill(
    notice: DownloadBannerNotice,
    showDownloadsButton: Boolean,
    onOpenFile: (DownloadRecordEntity) -> Unit,
    onOpenDownloads: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val pillShape = RoundedCornerShape(24.dp)
    val pillTint = rememberUpdatedState(colors.effectiveSheetGlass)
    val isCustomNotice = notice.customMessage != null
    val labelText = when {
        notice.customMessage != null -> notice.customMessage
        notice.errorMessage != null -> "Couldn't save ${notice.fileName}"
        notice.isCompleted -> "Saved ${notice.fileName}"
        else -> "Downloading ${notice.fileName}"
    }

    SmokedGlassBox(
        shape = pillShape,
        glassTintState = pillTint,
        borderSpecular = colors.borderSpecular,
        modifier = modifier
            .consumeClicks()
            .testTag("download_started_pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (isCustomNotice) FocalGlyphs.Send else FocalGlyphs.Download,
                contentDescription = null,
                tint = colors.inkPrimary,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = labelText,
                style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            val savedRecord = notice.savedRecord
            if (!isCustomNotice && notice.errorMessage == null && notice.isCompleted && savedRecord != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.surfacePillActive)
                        .clickable { onOpenFile(savedRecord) }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                        .testTag("download_open_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Open",
                        style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.inkOnPillActive,
                    )
                }
            } else if (!isCustomNotice && notice.errorMessage == null && showDownloadsButton) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.surfacePillActive)
                        .clickable(onClick = onOpenDownloads)
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Downloads",
                        style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.inkOnPillActive,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = FocalGlyphs.Close,
                    contentDescription = "Dismiss download notice",
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}
