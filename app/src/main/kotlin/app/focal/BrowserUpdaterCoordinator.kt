package app.focal

import android.content.Context
import app.focal.feature.reader.UpdateBannerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * ViewModel-owned coordinator managing Focal's native in-app GitHub Releases self-updater
 * lifecycle so download progress, SHA-256 verification, and unknown-sources permission handoff
 * survive Activity recreation cleanly.
 */
internal class BrowserUpdaterCoordinator(
    private val scope: CoroutineScope,
    private val isPrivateApertureProvider: () -> Boolean,
) {
    private val _updateBannerState = MutableStateFlow<UpdateBannerState>(UpdateBannerState.Idle)
    val updateBannerState: StateFlow<UpdateBannerState> = _updateBannerState.asStateFlow()

    @Volatile
    private var availableReleaseInfo: FocalReleaseInfo? = null

    @Volatile
    private var verifiedUpdateApk: File? = null

    @Volatile
    private var verifiedUpdateSha256: String? = null

    private var updateDownloadJob: Job? = null

    private fun FocalReleaseInfo.toAvailableState(): UpdateBannerState.Available =
        UpdateBannerState.Available(
            tagName = tagName,
            releaseName = releaseName,
            notes = notes,
            sizeBytes = apkAsset?.sizeBytes ?: 0L,
            isDownloading = false,
        )

    fun startInAppUpdate(context: Context) {
        val appContext = context.applicationContext
        val release = availableReleaseInfo ?: return
        val existingApk = verifiedUpdateApk
        if (existingApk != null && existingApk.isFile) {
            commitVerifiedUpdateApk(appContext, existingApk, release)
            return
        }
        updateDownloadJob?.cancel()
        val totalHint = release.apkAsset?.sizeBytes ?: 0L
        _updateBannerState.value = UpdateBannerState.Downloading(
            tagName = release.tagName,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = totalHint,
        )
        lateinit var currentJob: Job
        currentJob = scope.launch {
            try {
                val verified = FocalReleaseUpdater.downloadAndVerifyApk(
                    context = appContext,
                    release = release,
                    onProgress = { downloaded, total ->
                        if (updateDownloadJob !== currentJob) return@downloadAndVerifyApk
                        val safeTotal = total.coerceAtLeast(0L)
                        val fraction = if (safeTotal > 0L) {
                            (downloaded.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        if (_updateBannerState.value is UpdateBannerState.Downloading) {
                            _updateBannerState.value = UpdateBannerState.Downloading(
                                tagName = release.tagName,
                                progress = fraction,
                                downloadedBytes = downloaded,
                                totalBytes = safeTotal,
                            )
                        }
                    },
                    onVerifying = {
                        if (updateDownloadJob === currentJob && _updateBannerState.value is UpdateBannerState.Downloading) {
                            _updateBannerState.value = UpdateBannerState.Verifying(release.tagName)
                        }
                    },
                )
                if (updateDownloadJob !== currentJob) return@launch
                when (verified) {
                    is VerifiedApkResult.Ready -> {
                        verifiedUpdateApk = verified.apkFile
                        verifiedUpdateSha256 = verified.sha256
                        commitVerifiedUpdateApk(appContext, verified.apkFile, release)
                    }
                    is VerifiedApkResult.Failed -> {
                        verifiedUpdateApk = null
                        verifiedUpdateSha256 = null
                        _updateBannerState.value = UpdateBannerState.Error(verified.message)
                    }
                }
            } catch (ce: CancellationException) {
                if (updateDownloadJob === currentJob) {
                    _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
                }
                throw ce
            } finally {
                if (updateDownloadJob === currentJob) {
                    updateDownloadJob = null
                }
            }
        }
        updateDownloadJob = currentJob
    }

    private fun commitVerifiedUpdateApk(
        context: Context,
        apkFile: File,
        release: FocalReleaseInfo,
    ) {
        if (!FocalReleaseUpdater.canInstallPackages(context)) {
            _updateBannerState.value = UpdateBannerState.PermissionRequired(release.tagName)
        } else {
            _updateBannerState.value = UpdateBannerState.Installing(release.tagName)
            val expectedSha = verifiedUpdateSha256
            scope.launch {
                val result = FocalReleaseUpdater.commitPackageInstallerSession(
                    context = context,
                    apkFile = apkFile,
                    expectedSha256 = expectedSha,
                )
                result.onFailure { err ->
                    _updateBannerState.value = UpdateBannerState.Error(
                        err.message ?: "Unable to start in-app update installer",
                    )
                }
            }
        }
    }

    fun onInstallPermissionResult(context: Context) {
        val release = availableReleaseInfo ?: return
        val apkFile = verifiedUpdateApk
        if (FocalReleaseUpdater.canInstallPackages(context) && apkFile != null && apkFile.isFile) {
            commitVerifiedUpdateApk(context.applicationContext, apkFile, release)
        } else if (apkFile != null && apkFile.isFile) {
            _updateBannerState.value = UpdateBannerState.PermissionRequired(release.tagName)
        }
    }

    fun cancelInAppUpdate() {
        val jobToCancel = updateDownloadJob
        updateDownloadJob = null
        jobToCancel?.cancel()
        _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
    }

    fun dismissUpdateBannerToAvailable() {
        if (_updateBannerState.value is UpdateBannerState.PermissionRequired) {
            _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
        }
    }

    fun runManualUpdateCheck(context: Context, updateCheckStore: FocalUpdateCheckStore) {
        val appContext = context.applicationContext
        val prevJob = updateDownloadJob
        updateDownloadJob = null
        prevJob?.cancel()
        _updateBannerState.value = UpdateBannerState.Checking
        scope.launch {
            when (val result = FocalReleaseUpdater.checkLatestRelease(appContext)) {
                is ReleaseCheckResult.UpToDate -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    availableReleaseInfo = null
                    verifiedUpdateApk = null
                    verifiedUpdateSha256 = null
                    _updateBannerState.value = UpdateBannerState.UpToDate(result.currentVersion)
                }
                is ReleaseCheckResult.UpdateAvailable -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    if (availableReleaseInfo?.tagName != result.release.tagName) {
                        verifiedUpdateApk = null
                        verifiedUpdateSha256 = null
                    }
                    availableReleaseInfo = result.release
                    _updateBannerState.value = result.release.toAvailableState()
                }
                is ReleaseCheckResult.Failed -> {
                    _updateBannerState.value = UpdateBannerState.Error(result.message)
                }
            }
        }
    }

    fun runAutoUpdateCheckIfDue(
        context: Context,
        updateCheckStore: FocalUpdateCheckStore,
        autoCheckEnabled: Boolean,
    ) {
        if (!autoCheckEnabled || isPrivateApertureProvider()) return
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        if (!FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = autoCheckEnabled,
                isPrivateAperture = isPrivateApertureProvider(),
                lastCheckedEpochMs = updateCheckStore.readLastCheckEpochMs(),
                nowEpochMs = nowMs,
            )
        ) {
            return
        }
        val activeState = _updateBannerState.value
        if (activeState is UpdateBannerState.Downloading ||
            activeState is UpdateBannerState.Verifying ||
            activeState is UpdateBannerState.Installing
        ) {
            return
        }
        scope.launch {
            when (val result = FocalReleaseUpdater.checkLatestRelease(appContext)) {
                is ReleaseCheckResult.UpToDate -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    FocalReleaseUpdater.cleanupCachedUpdates(appContext)
                }
                is ReleaseCheckResult.UpdateAvailable -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    availableReleaseInfo = result.release
                    val curr = _updateBannerState.value
                    if (curr == UpdateBannerState.Idle || curr is UpdateBannerState.UpToDate) {
                        _updateBannerState.value = result.release.toAvailableState()
                    }
                }
                is ReleaseCheckResult.Failed -> Unit
            }
        }
    }

    fun onInstallStatusEvent(context: Context, event: FocalInstallEvent) {
        when (event) {
            FocalInstallEvent.Success -> {
                verifiedUpdateApk = null
                verifiedUpdateSha256 = null
                availableReleaseInfo = null
                _updateBannerState.value = UpdateBannerState.UpToDate(
                    FocalReleaseUpdater.currentAppVersionName(context),
                )
            }
            FocalInstallEvent.Cancelled -> {
                _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
            }
            is FocalInstallEvent.Failed -> {
                _updateBannerState.value = UpdateBannerState.Error(event.message)
            }
            is FocalInstallEvent.PendingUserAction -> Unit
        }
    }

    fun reportUpdateError(message: String) {
        _updateBannerState.value = UpdateBannerState.Error(message)
    }

    fun clear() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
    }
}
