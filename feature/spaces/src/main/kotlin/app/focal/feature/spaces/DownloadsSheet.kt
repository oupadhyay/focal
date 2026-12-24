package app.focal.feature.spaces

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.database.DownloadRecordEntity
import app.focal.database.DownloadRecordStatus
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMotion
import app.focal.design.FocalSheetGrabber
import app.focal.design.FocalTheme
import app.focal.design.GestureLeaseOwner
import app.focal.design.GestureLeaseToken
import app.focal.design.LocalGestureLeaseController
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.SmokedGlassBox
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DownloadsCardTopShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
private val DownloadsCardBottomShape = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)

private fun downloadsGroupedRowShape(index: Int, totalCount: Int): Shape = when {
    totalCount <= 1 -> FocalGeometry.CardShape
    index == 0 -> DownloadsCardTopShape
    index == totalCount - 1 -> DownloadsCardBottomShape
    else -> RectangleShape
}

internal fun formatDownloadRelativeTime(
    createdAtEpochMs: Long,
    nowEpochMs: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val diffMs = (nowEpochMs - createdAtEpochMs).coerceAtLeast(0L)
    return when {
        diffMs < 60_000L -> "Just now"
        diffMs < 3_600_000L -> "${diffMs / 60_000L}m ago"
        diffMs < 86_400_000L -> "${diffMs / 3_600_000L}h ago"
        diffMs < 7L * 86_400_000L -> "${diffMs / 86_400_000L}d ago"
        else -> {
            val date = Instant.ofEpochMilli(createdAtEpochMs).atZone(zoneId).toLocalDate()
            val nowDate = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
            val pattern = if (date.year == nowDate.year) "MMM d" else "MMM d, yyyy"
            date.format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()))
        }
    }
}

fun formatDownloadByteSize(bytes: Long): String {
    if (bytes < 0L) return ""
    return when {
        bytes < 1_024L -> "$bytes B"
        bytes < 1_024L * 1_024L -> String.format(Locale.US, "%.1f KB", bytes / 1_024.0)
        bytes < 1_024L * 1_024L * 1_024L -> String.format(Locale.US, "%.1f MB", bytes / (1_024.0 * 1_024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1_024.0 * 1_024.0 * 1_024.0))
    }
}

/**
 * In-App Downloads Sheet rendered in Focal's achromatic Smoked Glass.
 *
 * Lists active, completed, and failed downloads in a borderless [FocalGroupedCard] with live
 * progress bars, 1-tap open, quick share, cancel/retry controls, single-item removal, clear-all
 * control, and drag-down-to-dismiss with critically-damped cancel settle.
 */
@Composable
fun DownloadsSheet(
    downloads: ImmutableList<DownloadRecordEntity>,
    onOpenDownload: (DownloadRecordEntity) -> Unit,
    onShareDownload: (DownloadRecordEntity) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onCancelDownload: ((DownloadRecordEntity) -> Unit)? = null,
    onRetryDownload: ((DownloadRecordEntity) -> Unit)? = null,
    onRenameDownload: ((DownloadRecordEntity) -> Unit)? = null,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val gestureLease = LocalGestureLeaseController.current
    val sheetBaseTint = rememberUpdatedState(colors.effectiveSheetGlass)

    var internalDismissDragPx by remember { mutableFloatStateOf(0f) }
    val dismissSettleScope = rememberCoroutineScope()
    val dismissSettleAnim = remember { Animatable(0f) }

    val orderedDownloads = remember(downloads) {
        downloads.sortedByDescending { it.createdAtEpochMs }
    }
    val activeCount = remember(orderedDownloads) {
        orderedDownloads.count { it.isActive }
    }
    val nowEpochMs = remember(orderedDownloads) { System.currentTimeMillis() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.52f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        SmokedGlassBox(
            shape = FocalGeometry.SheetOuterShape,
            glassTintState = sheetBaseTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .navigationBarsPadding()
                .imePadding()
                .testTag("downloads_sheet")
                .focalSheetEntrance(riseDp = 18.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = FocalGeometry.SheetOuterShape,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f),
                )
                .graphicsLayer {
                    translationY = (internalDismissDragPx + dismissSettleAnim.value).coerceAtLeast(0f)
                }
                .pointerInput(gestureLease) {
                    var dragLeaseToken: GestureLeaseToken? = null
                    try {
                        detectVerticalDragGestures(
                            onDragStart = {
                                dragLeaseToken = gestureLease?.tryAcquire(GestureLeaseOwner.SHEET_DRAG)
                            },
                            onDragEnd = {
                                val stillValid = gestureLease == null || gestureLease.isValid(dragLeaseToken)
                                gestureLease?.release(dragLeaseToken)
                                dragLeaseToken = null
                                val dragged = internalDismissDragPx
                                internalDismissDragPx = 0f
                                if (stillValid && dragged > 120.dp.toPx()) {
                                    onDismiss()
                                } else if (dragged > 0f) {
                                    dismissSettleScope.launch {
                                        dismissSettleAnim.snapTo(dragged)
                                        dismissSettleAnim.animateTo(
                                            targetValue = 0f,
                                            animationSpec = FocalMotion.spacesSheetSpring(),
                                        )
                                    }
                                }
                            },
                            onDragCancel = {
                                gestureLease?.release(dragLeaseToken)
                                dragLeaseToken = null
                                val dragged = internalDismissDragPx
                                internalDismissDragPx = 0f
                                if (dragged > 0f) {
                                    dismissSettleScope.launch {
                                        dismissSettleAnim.snapTo(dragged)
                                        dismissSettleAnim.animateTo(
                                            targetValue = 0f,
                                            animationSpec = FocalMotion.spacesSheetSpring(),
                                        )
                                    }
                                }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                if (gestureLease != null && !gestureLease.isValid(dragLeaseToken)) {
                                    internalDismissDragPx = 0f
                                    return@detectVerticalDragGestures
                                }
                                if (dragAmount > 0f || internalDismissDragPx > 0f) {
                                    change.consume()
                                    internalDismissDragPx = (internalDismissDragPx + dragAmount).coerceAtLeast(0f)
                                }
                            },
                        )
                    } finally {
                        gestureLease?.release(dragLeaseToken)
                    }
                }
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FocalSheetGrabber(
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )

                // Header Row (`Downloads` · `Clear`)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Download,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Downloads",
                            style = typography.sheetTitle,
                            color = colors.inkPrimary,
                        )
                    }

                    if (orderedDownloads.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.surfacePillSubtle)
                                .clickable(onClick = onClearAll)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = "Clear",
                                style = typography.controlPillLabel,
                                color = colors.inkSecondary,
                            )
                        }
                    }
                }

                // Scrollable Downloads List or Calm Empty State (virtualized LazyColumn)
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                ) {
                    if (orderedDownloads.isEmpty()) {
                        item(key = "downloads_empty", contentType = "empty_state") {
                            FocalGroupedCard {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 18.dp, vertical = 28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(colors.surfacePillSubtle),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = FocalGlyphs.Download,
                                            contentDescription = null,
                                            tint = colors.inkSecondary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = "No downloads yet",
                                        style = typography.cardTitle,
                                        color = colors.inkPrimary,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        text = "Files and saved images appear here",
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    } else {
                        itemsIndexed(
                            items = orderedDownloads,
                            key = { _, record -> "download_${record.id}" },
                            contentType = { _, _ -> "download_row" },
                        ) { index, record ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(downloadsGroupedRowShape(index, orderedDownloads.size))
                                    .background(colors.surfacePillSubtle),
                            ) {
                                if (index > 0) {
                                    FocalHairlineDivider(insetStart = 60.dp)
                                }
                                DownloadRecordRow(
                                    record = record,
                                    nowEpochMs = nowEpochMs,
                                    onOpen = { onOpenDownload(record) },
                                    onShare = { onShareDownload(record) },
                                    onDelete = { onDeleteDownload(record.id) },
                                    onCancel = onCancelDownload?.let { cb -> { cb(record) } },
                                    onRetry = onRetryDownload?.let { cb -> { cb(record) } },
                                    onRename = onRenameDownload?.let { cb -> { cb(record) } },
                                )
                            }
                        }
                    }
                }

                // Footer Bar (count metadata + Done Pill)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (orderedDownloads.isNotEmpty()) {
                        val footerSummary = when {
                            activeCount > 0 -> "$activeCount downloading · ${orderedDownloads.size} total"
                            orderedDownloads.size == 1 -> "1 saved file"
                            else -> "${orderedDownloads.size} saved files"
                        }
                        Text(
                            text = footerSummary,
                            style = typography.captionMetadata,
                            color = colors.inkFaint,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    } else {
                        Spacer(Modifier.size(1.dp))
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Done",
                            style = typography.controlPillLabel,
                            color = colors.inkSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadRecordRow(
    record: DownloadRecordEntity,
    nowEpochMs: Long,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onCancel: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val displayFileName = remember(record.fileName, record.url) {
        record.fileName.ifBlank {
            record.url
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('/')
                .ifBlank { "Download" }
        }
    }
    val displayDomain = remember(record.originDomain, record.url) {
        record.originDomain.ifBlank {
            if (record.url.startsWith("http://", ignoreCase = true) ||
                record.url.startsWith("https://", ignoreCase = true)
            ) {
                record.url
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .removePrefix("www.")
                    .substringBefore('/')
            } else {
                ""
            }
        }
    }
    val relativeTime = remember(record.createdAtEpochMs, nowEpochMs) {
        formatDownloadRelativeTime(
            createdAtEpochMs = record.createdAtEpochMs,
            nowEpochMs = nowEpochMs,
        )
    }
    val metadataLine = remember(
        record.status,
        record.bytesDownloaded,
        record.totalBytes,
        record.failureReason,
        displayDomain,
        relativeTime,
    ) {
        when (record.status) {
            DownloadRecordStatus.PENDING -> {
                if (displayDomain.isNotBlank()) "Queued · $displayDomain" else "Queued"
            }

            DownloadRecordStatus.RUNNING -> {
                when {
                    record.totalBytes > 0L -> {
                        val pct = ((record.bytesDownloaded * 100L) / record.totalBytes).coerceIn(0L, 100L)
                        "${formatDownloadByteSize(record.bytesDownloaded)} / ${formatDownloadByteSize(record.totalBytes)} · $pct%"
                    }

                    record.bytesDownloaded > 0L -> {
                        "${formatDownloadByteSize(record.bytesDownloaded)} · Downloading"
                    }

                    else -> "Downloading…"
                }
            }

            DownloadRecordStatus.PAUSED -> {
                val byteProgress = if (record.totalBytes > 0L) {
                    " · ${formatDownloadByteSize(record.bytesDownloaded)} / ${formatDownloadByteSize(record.totalBytes)}"
                } else {
                    ""
                }
                "Paused$byteProgress"
            }

            DownloadRecordStatus.FAILED -> {
                if (!record.failureReason.isNullOrBlank()) {
                    "Failed · ${record.failureReason}"
                } else {
                    "Download failed"
                }
            }

            DownloadRecordStatus.CANCELLED -> {
                if (displayDomain.isNotBlank()) "Cancelled · $displayDomain" else "Cancelled"
            }

            else -> {
                val sizePart = if (record.totalBytes > 0L) formatDownloadByteSize(record.totalBytes) else ""
                listOf(displayDomain, sizePart, relativeTime)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = record.isCompleted, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfacePillSubtle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (record.isFailedOrCancelled) FocalGlyphs.Reload else FocalGlyphs.Download,
                contentDescription = null,
                tint = if (record.isFailedOrCancelled) colors.inkSecondary else colors.inkPrimary,
                modifier = Modifier.size(17.dp),
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = displayFileName,
                style = typography.bodyCompact.copy(
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.5.sp,
                ),
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = metadataLine,
                style = typography.captionMetadata,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (record.isActive) {
                val trackColor = colors.inkPrimary.copy(alpha = 0.14f)
                if (record.totalBytes > 0L) {
                    val fraction = (record.bytesDownloaded.toFloat() / record.totalBytes.toFloat())
                        .coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .testTag("download_progress_${record.id}"),
                        color = colors.inkPrimary,
                        trackColor = trackColor,
                        strokeCap = StrokeCap.Round,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .testTag("download_progress_${record.id}"),
                        color = colors.inkPrimary,
                        trackColor = trackColor,
                        strokeCap = StrokeCap.Round,
                    )
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (record.isActive && onCancel != null) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .clickable(onClick = onCancel),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Close,
                        contentDescription = "Cancel $displayFileName",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(12.dp),
                    )
                }
            } else {
                if (record.isFailedOrCancelled && onRetry != null) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .clickable(onClick = onRetry),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Reload,
                            contentDescription = "Retry $displayFileName",
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                } else if (record.isCompleted) {
                    if (onRename != null) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(colors.surfacePillSubtle)
                                .clickable(onClick = onRename),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Pencil,
                                contentDescription = "Rename $displayFileName",
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .clickable(onClick = onShare),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Share,
                            contentDescription = "Share $displayFileName",
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .clickable(onClick = onDelete),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Close,
                        contentDescription = "Remove $displayFileName",
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}
