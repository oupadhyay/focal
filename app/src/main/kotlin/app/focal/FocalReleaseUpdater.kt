package app.focal

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

data class ReleaseAssetInfo(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L,
)

data class FocalReleaseInfo(
    val tagName: String,
    val releaseName: String,
    val notes: String,
    val htmlUrl: String,
    val apkAsset: ReleaseAssetInfo?,
    val checksumAsset: ReleaseAssetInfo? = null,
)

sealed interface ReleaseCheckResult {
    data class UpToDate(val currentVersion: String) : ReleaseCheckResult
    data class UpdateAvailable(val currentVersion: String, val release: FocalReleaseInfo) : ReleaseCheckResult
    data class Failed(val message: String) : ReleaseCheckResult
}

sealed interface VerifiedApkResult {
    data class Ready(val apkFile: File, val sha256: String? = null) : VerifiedApkResult
    data class Failed(val message: String) : VerifiedApkResult
}

/**
 * Pure JVM version comparison, checksum parsing, asset selection, host allowlisting,
 * signer-set comparison, and daily check-cadence rules for [FocalReleaseUpdater].
 */
object FocalReleaseVersionMath {
    const val DEFAULT_AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1_000L
    const val MAX_APK_DOWNLOAD_BYTES: Long = 150L * 1024L * 1024L

    /** SHA-256 of the private release signing certificate that replaces the public development key. */
    const val RELEASE_SIGNER_SHA256 = "eafb09527274364b0270e90045982330d298d0a769a1bd9443cabb49003826ab"

    val ALLOWED_RELEASE_HOSTS: Set<String> = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val KNOWN_ABI_TOKENS: List<String> = listOf(
        "arm64-v8a",
        "armeabi-v7a",
        "x86_64",
        "x86",
    )

    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    fun normalizeVersionTuple(rawVersion: String): List<Int> {
        val stripped = rawVersion.trim().removePrefix("v").removePrefix("V")
        val core = stripped.substringBefore('-').substringBefore('+')
        return core.split('.').mapNotNull { part -> part.toIntOrNull() }
    }

    fun isNewerVersion(candidateTag: String, currentVersion: String): Boolean {
        val cand = normalizeVersionTuple(candidateTag)
        val curr = normalizeVersionTuple(currentVersion)
        if (cand.isEmpty() || curr.isEmpty()) return false
        val maxLen = maxOf(cand.size, curr.size)
        for (i in 0 until maxLen) {
            val c = cand.getOrElse(i) { 0 }
            val r = curr.getOrElse(i) { 0 }
            if (c != r) return c > r
        }
        return false
    }

    /**
     * Validates that [rawUrl] uses strict `https://`, contains no embedded credentials (`userInfo`),
     * and targets an exact allowlisted GitHub Releases host.
     */
    fun isAllowedReleaseUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("https", ignoreCase = true)) return false
        if (!parsed.userInfo.isNullOrEmpty()) return false
        val host = parsed.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return false
        return host in ALLOWED_RELEASE_HOSTS
    }

    /**
     * Matches an Android ABI identifier on strict filename token boundaries so `x86` never falsely
     * matches `x86_64`.
     */
    fun matchesAbiToken(fileName: String, abi: String): Boolean {
        val normalizedAbi = abi.trim().lowercase(Locale.ROOT)
        if (normalizedAbi.isEmpty()) return false
        val escaped = Regex.escape(normalizedAbi)
        val pattern = if (normalizedAbi == "x86") {
            Regex("(^|[-_.])$escaped(?![-_]?64)([-_.]|$)", RegexOption.IGNORE_CASE)
        } else {
            Regex("(^|[-_.])$escaped([-_.]|$)", RegexOption.IGNORE_CASE)
        }
        return pattern.containsMatchIn(fileName)
    }

    fun containsAnyKnownAbiToken(fileName: String): Boolean {
        return KNOWN_ABI_TOKENS.any { abi -> matchesAbiToken(fileName, abi) }
    }

    /**
     * Fail-closed signer set comparison requiring both current `apkContentsSigners` sets to be
     * non-empty and strictly identical.
     */
    fun areSignerDigestSetsMatching(
        installedSigners: Set<String>,
        archiveSigners: Set<String>,
    ): Boolean {
        if (installedSigners.isEmpty() || archiveSigners.isEmpty()) return false
        return installedSigners == archiveSigners
    }

    /**
     * Accepts an update signed with the installed key, or one moved to [RELEASE_SIGNER_SHA256] whose
     * signed key history contains the installed key.
     *
     * The old dev key is public, so anyone can build a valid key history that starts with it. Android
     * accepts such an APK over a dev-signed install. Only this exact new certificate is trusted here.
     */
    fun isUpdateSignerAccepted(
        installedSigners: Set<String>,
        archiveSigners: Set<String>,
        archiveSignerHistory: Set<String>,
    ): Boolean {
        if (areSignerDigestSetsMatching(installedSigners, archiveSigners)) return true
        return archiveSigners == setOf(RELEASE_SIGNER_SHA256) &&
            installedSigners.size == 1 &&
            archiveSignerHistory.containsAll(installedSigners)
    }

    fun selectBestApkAsset(
        assets: List<ReleaseAssetInfo>,
        supportedAbis: List<String>,
    ): ReleaseAssetInfo? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) &&
                isAllowedReleaseUrl(it.downloadUrl)
        }
        if (apks.isEmpty()) return null

        // Preserve device ABI order while ensuring x86_64 is always evaluated ahead of x86
        val normalizedAbis = supportedAbis
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
        val prioritizedAbis = if ("x86_64" in normalizedAbis && "x86" in normalizedAbis) {
            val idx64 = normalizedAbis.indexOf("x86_64")
            val idx32 = normalizedAbis.indexOf("x86")
            if (idx32 < idx64) {
                normalizedAbis.toMutableList().apply {
                    removeAt(idx64)
                    add(idx32, "x86_64")
                }
            } else {
                normalizedAbis
            }
        } else {
            normalizedAbis
        }

        for (abi in prioritizedAbis) {
            apks.firstOrNull { matchesAbiToken(it.name, abi) }?.let { return it }
        }

        // Only fall back to ABI-neutral (universal) APKs; never pick an incompatible ABI build
        val abiNeutralApks = apks.filterNot { containsAnyKnownAbiToken(it.name) }
        return abiNeutralApks.firstOrNull { it.name.contains("universal", ignoreCase = true) }
            ?: abiNeutralApks.firstOrNull()
    }

    fun selectChecksumAsset(assets: List<ReleaseAssetInfo>): ReleaseAssetInfo? {
        return assets.firstOrNull {
            it.name.equals("SHA256SUMS.txt", ignoreCase = true) &&
                isAllowedReleaseUrl(it.downloadUrl)
        }
    }

    /**
     * Parses a standard `sha256sum` manifest (`<64-hex>  <filename>` or `<64-hex> *<filename>`)
     * and returns the expected lowercase 64-char SHA-256 digest for [targetFileName], or `null`
     * if no valid entry matches.
     */
    fun parseExpectedSha256(sumsText: String, targetFileName: String): String? {
        val normalizedTarget = targetFileName.trim().substringAfterLast('/')
        if (normalizedTarget.isEmpty()) return null

        for (rawLine in sumsText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val firstWhitespace = line.indexOfFirst { it.isWhitespace() }
            if (firstWhitespace <= 0) continue
            val hash = line.substring(0, firstWhitespace).trim()
            if (!SHA256_HEX_REGEX.matches(hash)) continue
            val fileToken = line.substring(firstWhitespace)
                .trim()
                .removePrefix("*")
                .removePrefix("./")
                .substringAfterLast('/')
            if (fileToken.equals(normalizedTarget, ignoreCase = true)) {
                return hash.lowercase()
            }
        }
        return null
    }

    /**
     * Decides whether Focal's quiet daily background update check should fire.
     * Strictly disabled while Private Aperture (`◎`) is active or auto-check is turned off.
     */
    fun shouldAutoCheck(
        autoCheckEnabled: Boolean,
        isPrivateAperture: Boolean,
        lastCheckedEpochMs: Long,
        nowEpochMs: Long,
        intervalMs: Long = DEFAULT_AUTO_CHECK_INTERVAL_MS,
    ): Boolean {
        if (!autoCheckEnabled || isPrivateAperture) return false
        if (lastCheckedEpochMs <= 0L) return true
        val elapsed = nowEpochMs - lastCheckedEpochMs
        return elapsed < 0L || elapsed >= intervalMs
    }
}

/**
 * Minimal local metadata store for Focal's quiet daily update checker.
 * Stores strictly two fields (`last_check_epoch_ms` and `dismissed_tag_name`) — zero URLs or
 * browsing history, never modified inside Private Aperture (`◎`).
 */
class FocalUpdateCheckStore private constructor(
    private val prefsProvider: () -> SharedPreferences,
) {
    private val prefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        prefsProvider()
    }

    internal constructor(prefs: SharedPreferences) : this({ prefs })

    constructor(context: Context) : this({
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    })

    fun readLastCheckEpochMs(): Long = prefs.getLong(KEY_LAST_CHECK_MS, 0L)

    fun recordCheckTimestamp(epochMs: Long) {
        prefs.edit().putLong(KEY_LAST_CHECK_MS, epochMs).apply()
    }

    fun readDismissedTag(): String = prefs.getString(KEY_DISMISSED_TAG, "").orEmpty()

    fun dismissTag(tagName: String) {
        prefs.edit().putString(KEY_DISMISSED_TAG, tagName.trim()).apply()
    }

    companion object {
        private const val PREFS_NAME = "focal_update_check_state"
        private const val KEY_LAST_CHECK_MS = "last_check_epoch_ms"
        private const val KEY_DISMISSED_TAG = "dismissed_tag_name"
    }
}

/**
 * Native in-app GitHub Releases self-updater (`oupadhyay/focal`) powered by Android's
 * [PackageInstaller.Session].
 *
 * - Queries `https://api.github.com/repos/oupadhyay/focal/releases/latest` (zero tokens required)
 *   with strict GitHub HTTPS host allowlisting on every redirect hop.
 * - Streams the exact-ABI matching APK (capped at 150 MB) with real-time progress and clean socket
 *   cancellation.
 * - Fails closed unless `SHA256SUMS.txt` is present and matches the downloaded APK digest AND
 *   on-device `packageName`, `longVersionCode`, and exact `apkContentsSigners` set match the
 *   installed Focal app — re-verifying both signature and streamed SHA-256 before `session.commit()`.
 * - Uses [PackageInstaller.Session] with `USER_ACTION_NOT_REQUIRED` on Android 12+ so repeat
 *   in-app updates install seamlessly without leaving Focal or opening a file manager.
 */
object FocalReleaseUpdater {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/oupadhyay/focal/releases/latest"
    private const val FALLBACK_RELEASES_HTML = "https://github.com/oupadhyay/focal/releases"
    private const val USER_AGENT = "Focal-Android-Updater/2.0"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_JSON_RESPONSE_BYTES = 1024 * 1024
    private const val MAX_CHECKSUM_RESPONSE_BYTES = 256 * 1024
    private const val STALE_PART_MAX_AGE_MS = 10L * 60L * 1000L
    private const val UPDATES_SUBDIR = "updates"

    private val verifiedSha256ByCanonicalPath = ConcurrentHashMap<String, String>()

    fun currentAppVersionName(context: Context): String {
        return getInstalledPackageInfo(context, flags = 0)?.versionName ?: "0.1.0"
    }

    fun currentAppVersionCode(context: Context): Long {
        val info = getInstalledPackageInfo(context, flags = 0) ?: return 0L
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    }

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        )
    }

    fun cleanupCachedUpdates(context: Context) {
        verifiedSha256ByCanonicalPath.clear()
        runCatching {
            val updatesDir = File(context.cacheDir, UPDATES_SUBDIR)
            if (updatesDir.isDirectory) {
                updatesDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    suspend fun checkLatestRelease(context: Context): ReleaseCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = currentAppVersionName(context)
        try {
            val body = withCancellableConnection(
                rawUrl = LATEST_RELEASE_API,
                acceptHeader = "application/vnd.github+json",
                readTimeoutMs = READ_TIMEOUT_MS,
            ) { conn ->
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@withCancellableConnection null
                }
                if (code !in 200..299) {
                    throw IllegalStateException("GitHub returned HTTP $code")
                }
                readBoundedUtf8Text(conn, MAX_JSON_RESPONSE_BYTES)
            } ?: return@withContext ReleaseCheckResult.UpToDate(currentVersion)

            val json = org.json.JSONObject(body)
            val tagName = json.optString("tag_name").trim()
            if (tagName.isBlank() || !FocalReleaseVersionMath.isNewerVersion(tagName, currentVersion)) {
                return@withContext ReleaseCheckResult.UpToDate(currentVersion)
            }

            val assetsJson = json.optJSONArray("assets")
            val parsedAssets = buildList {
                if (assetsJson != null) {
                    for (i in 0 until assetsJson.length()) {
                        val obj = assetsJson.optJSONObject(i) ?: continue
                        val name = obj.optString("name")
                        val url = obj.optString("browser_download_url")
                        val size = obj.optLong("size", 0L)
                        if (name.isNotBlank() && url.isNotBlank()) {
                            add(ReleaseAssetInfo(name = name, downloadUrl = url, sizeBytes = size))
                        }
                    }
                }
            }
            val bestApk = FocalReleaseVersionMath.selectBestApkAsset(
                assets = parsedAssets,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
            )
            val checksumAsset = FocalReleaseVersionMath.selectChecksumAsset(parsedAssets)
            val rawHtmlUrl = json.optString("html_url").trim()
            val safeHtmlUrl = rawHtmlUrl.takeIf { FocalReleaseVersionMath.isAllowedReleaseUrl(it) }
                ?: FALLBACK_RELEASES_HTML

            ReleaseCheckResult.UpdateAvailable(
                currentVersion = currentVersion,
                release = FocalReleaseInfo(
                    tagName = tagName,
                    releaseName = json.optString("name").ifBlank { tagName },
                    notes = json.optString("body").trim().take(600),
                    htmlUrl = safeHtmlUrl,
                    apkAsset = bestApk,
                    checksumAsset = checksumAsset,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            ReleaseCheckResult.Failed(e.message ?: "Unable to reach GitHub Releases")
        }
    }

    /**
     * Downloads the release APK with live streaming progress, fails closed unless `SHA256SUMS.txt`
     * is present and matches the downloaded digest, enforces a 150 MB cap and strict GitHub HTTPS
     * host allowlist across all redirects, and validates on-device package identity + exact signing
     * certificate set match against the currently installed Focal app.
     */
    suspend fun downloadAndVerifyApk(
        context: Context,
        release: FocalReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onVerifying: () -> Unit = {},
    ): VerifiedApkResult = withContext(Dispatchers.IO) {
        val asset = release.apkAsset
            ?: return@withContext VerifiedApkResult.Failed("No compatible APK asset found in ${release.tagName}")

        if (!FocalReleaseVersionMath.isAllowedReleaseUrl(asset.downloadUrl)) {
            return@withContext VerifiedApkResult.Failed("Refusing untrusted update download URL")
        }
        if (asset.sizeBytes > FocalReleaseVersionMath.MAX_APK_DOWNLOAD_BYTES) {
            return@withContext VerifiedApkResult.Failed("Update APK exceeds 150 MB size limit")
        }

        // Fail-closed SHA-256: require SHA256SUMS.txt and a valid entry for this exact APK asset
        val checksumAsset = release.checksumAsset
            ?: return@withContext VerifiedApkResult.Failed(
                "Release ${release.tagName} is missing required SHA256SUMS.txt verification manifest",
            )
        if (!FocalReleaseVersionMath.isAllowedReleaseUrl(checksumAsset.downloadUrl)) {
            return@withContext VerifiedApkResult.Failed("Refusing untrusted checksum manifest URL")
        }
        val expectedSha256 = fetchExpectedSha256(checksumAsset.downloadUrl, asset.name)
            ?: return@withContext VerifiedApkResult.Failed(
                "Unable to verify SHA-256 checksum for ${asset.name}",
            )

        val updatesDir = File(context.cacheDir, UPDATES_SUBDIR).apply { mkdirs() }
        val safeTag = release.tagName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeName = "${safeTag}_${asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
        val targetFile = File(updatesDir, safeName)
        val tmpFile = File(updatesDir, "$safeName.${UUID.randomUUID()}.part")

        // Prune stale update files and stale .part files from older/aborted attempts
        val nowMs = System.currentTimeMillis()
        updatesDir.listFiles()?.forEach { file ->
            val isTarget = file.name == safeName
            val isRecentSameVersionPart = file.name.endsWith(".part") &&
                file.name != "$safeName.part" &&
                file.name.startsWith("$safeName.") &&
                (nowMs - file.lastModified()) in 0L..STALE_PART_MAX_AGE_MS
            if (!isTarget && !isRecentSameVersionPart) {
                file.delete()
            }
        }

        // Reuse an already-downloaded file only if it passes full size, SHA-256, and exact signature verification
        if (targetFile.isFile && targetFile.length() in 1L..FocalReleaseVersionMath.MAX_APK_DOWNLOAD_BYTES) {
            onVerifying()
            val cachedDigest = computeFileSha256(targetFile)
            val hashMatches = expectedSha256.equals(cachedDigest, ignoreCase = true)
            if (hashMatches && verifyApkMatchesInstalledFocal(context, targetFile) == null) {
                runCatching { targetFile.canonicalPath }.getOrNull()?.let { path ->
                    verifiedSha256ByCanonicalPath[path] = expectedSha256
                }
                return@withContext VerifiedApkResult.Ready(targetFile, expectedSha256)
            }
            targetFile.delete()
        } else if (targetFile.exists()) {
            targetFile.delete()
        }

        try {
            val actualSha256 = withCancellableConnection(
                rawUrl = asset.downloadUrl,
                acceptHeader = "application/octet-stream",
                readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS,
            ) { conn ->
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }

                val contentLength = conn.contentLengthLong
                if (contentLength > FocalReleaseVersionMath.MAX_APK_DOWNLOAD_BYTES) {
                    throw IllegalStateException("Update APK exceeds 150 MB size limit")
                }

                val totalBytes = contentLength.takeIf { it > 0L } ?: asset.sizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastReportedBytes = 0L
                var lastReportedMs = 0L
                val buffer = ByteArray(32 * 1024)

                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            downloaded += read
                            if (downloaded > FocalReleaseVersionMath.MAX_APK_DOWNLOAD_BYTES) {
                                throw IllegalStateException("Update APK exceeds 150 MB size limit")
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            val now = System.currentTimeMillis()
                            if (downloaded - lastReportedBytes >= 64 * 1024 || now - lastReportedMs >= 60L) {
                                lastReportedBytes = downloaded
                                lastReportedMs = now
                                onProgress(downloaded, totalBytes)
                            }
                        }
                        output.fd.sync()
                    }
                }
                onProgress(downloaded, totalBytes.coerceAtLeast(downloaded))
                digest.digest().toLowerHex()
            }

            onVerifying()
            if (!expectedSha256.equals(actualSha256, ignoreCase = true)) {
                tmpFile.delete()
                return@withContext VerifiedApkResult.Failed("Download verification failed (SHA-256 mismatch)")
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.delete()
                return@withContext VerifiedApkResult.Failed("Unable to stage downloaded update")
            }

            val signatureError = verifyApkMatchesInstalledFocal(context, targetFile)
            if (signatureError != null) {
                targetFile.delete()
                return@withContext VerifiedApkResult.Failed(signatureError)
            }

            runCatching { targetFile.canonicalPath }.getOrNull()?.let { path ->
                verifiedSha256ByCanonicalPath[path] = expectedSha256
            }
            VerifiedApkResult.Ready(targetFile, expectedSha256)
        } catch (ce: CancellationException) {
            tmpFile.delete()
            throw ce
        } catch (e: Exception) {
            tmpFile.delete()
            VerifiedApkResult.Failed(e.message ?: "Failed to download update")
        }
    }

    /**
     * Re-verifies package identity and exact signer match, streams [apkFile] into an Android
     * [PackageInstaller.Session] while computing its SHA-256 digest, verifies the streamed digest
     * against [expectedSha256] (or the verified digest recorded during [downloadAndVerifyApk])
     * prior to `session.commit()`, and commits with [FocalUpdateInstallReceiver] as callback.
     */
    suspend fun commitPackageInstallerSession(
        context: Context,
        apkFile: File,
        expectedSha256: String? = null,
    ): Result<Int> = withContext(Dispatchers.IO) {
        val apkLength = apkFile.length()
        if (!apkFile.isFile || apkLength <= 0L) {
            return@withContext Result.failure(IllegalStateException("Verified update APK is missing"))
        }
        if (apkLength > FocalReleaseVersionMath.MAX_APK_DOWNLOAD_BYTES) {
            return@withContext Result.failure(SecurityException("Update APK exceeds 150 MB size limit"))
        }

        val canonicalPath = runCatching { apkFile.canonicalPath }.getOrNull()
        val pinnedSha256 = expectedSha256?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: canonicalPath?.let { verifiedSha256ByCanonicalPath[it] }

        // Re-verify package name, version monotonicity, and exact signing certificates immediately before install
        val preInstallSignatureError = verifyApkMatchesInstalledFocal(context, apkFile)
        if (preInstallSignatureError != null) {
            return@withContext Result.failure(SecurityException(preInstallSignatureError))
        }

        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkLength)
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }

        var sessionId = -1
        var session: PackageInstaller.Session? = null
        try {
            sessionId = packageInstaller.createSession(params)
            session = packageInstaller.openSession(sessionId)
            val streamDigest = MessageDigest.getInstance("SHA-256")
            var totalWritten = 0L

            session.openWrite("focal_update.apk", 0L, apkLength).use { out ->
                FileInputStream(apkFile).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        totalWritten += read
                        if (totalWritten > FocalReleaseVersionMath.MAX_APK_DOWNLOAD_BYTES) {
                            throw SecurityException("Update APK exceeded 150 MB size limit while staging")
                        }
                        out.write(buf, 0, read)
                        streamDigest.update(buf, 0, read)
                    }
                }
                session.fsync(out)
            }

            val streamedSha256 = streamDigest.digest().toLowerHex()
            if (pinnedSha256 != null) {
                if (!pinnedSha256.equals(streamedSha256, ignoreCase = true)) {
                    throw SecurityException("Update APK failed stream-time SHA-256 verification")
                }
            } else {
                // Close TOCTOU window if caller invoked commit without prior downloadAndVerifyApk digest
                val postStreamFileSha = computeFileSha256(apkFile)
                if (!postStreamFileSha.equals(streamedSha256, ignoreCase = true)) {
                    throw SecurityException("Update APK changed during install session staging")
                }
                val postStreamSigError = verifyApkMatchesInstalledFocal(context, apkFile)
                if (postStreamSigError != null) {
                    throw SecurityException(postStreamSigError)
                }
            }

            val callbackIntent = Intent(context, FocalUpdateInstallReceiver::class.java).apply {
                action = FocalUpdateInstallReceiver.ACTION_INSTALL_RESULT
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val statusReceiver = PendingIntent.getBroadcast(
                context,
                sessionId,
                callbackIntent,
                pendingFlags,
            ).intentSender

            session.commit(statusReceiver)
            session.close()
            session = null
            Result.success(sessionId)
        } catch (ce: CancellationException) {
            runCatching { session?.abandon() }
            runCatching { session?.close() }
            if (sessionId != -1) runCatching { packageInstaller.abandonSession(sessionId) }
            throw ce
        } catch (e: Exception) {
            runCatching { session?.abandon() }
            runCatching { session?.close() }
            if (sessionId != -1) runCatching { packageInstaller.abandonSession(sessionId) }
            Result.failure(e)
        }
    }

    private suspend fun fetchExpectedSha256(checksumUrl: String, apkFileName: String): String? {
        return try {
            val text = withCancellableConnection(
                rawUrl = checksumUrl,
                acceptHeader = "text/plain",
                readTimeoutMs = READ_TIMEOUT_MS,
            ) { conn ->
                val code = conn.responseCode
                if (code !in 200..299) {
                    return@withCancellableConnection null
                }
                readBoundedUtf8Text(conn, MAX_CHECKSUM_RESPONSE_BYTES)
            } ?: return null
            FocalReleaseVersionMath.parseExpectedSha256(text, apkFileName)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun readBoundedUtf8Text(conn: HttpURLConnection, maxBytes: Int): String {
        val contentLength = conn.contentLengthLong
        if (contentLength > maxBytes.toLong()) {
            throw IllegalStateException("Update metadata response exceeded size limit")
        }
        val out = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        val buf = ByteArray(4 * 1024)
        var total = 0
        conn.inputStream.use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException("Update metadata response exceeded size limit")
                }
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private suspend fun <T> withCancellableConnection(
        rawUrl: String,
        acceptHeader: String,
        readTimeoutMs: Int,
        block: suspend (HttpURLConnection) -> T,
    ): T {
        val conn = openHttpsConnection(
            rawUrl = rawUrl,
            acceptHeader = acceptHeader,
            readTimeoutMs = readTimeoutMs,
        )
        val cancelHandle: DisposableHandle? = coroutineContext[Job]?.invokeOnCompletion {
            runCatching { conn.disconnect() }
        }
        return try {
            coroutineContext.ensureActive()
            block(conn)
        } finally {
            cancelHandle?.dispose()
            runCatching { conn.disconnect() }
        }
    }

    /**
     * Opens an HTTPS connection following up to [MAX_REDIRECTS] hops while enforcing strict `https://`
     * and GitHub Releases host allowlisting ([FocalReleaseVersionMath.ALLOWED_RELEASE_HOSTS]) on
     * every redirect hop, disconnecting immediately on coroutine cancellation.
     */
    private suspend fun openHttpsConnection(
        rawUrl: String,
        acceptHeader: String,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        var currentUrl = rawUrl
        repeat(MAX_REDIRECTS + 1) {
            coroutineContext.ensureActive()
            require(FocalReleaseVersionMath.isAllowedReleaseUrl(currentUrl)) {
                "Refusing untrusted or non-HTTPS update URL"
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val cancelHandle: DisposableHandle? = coroutineContext[Job]?.invokeOnCompletion {
                runCatching { conn.disconnect() }
            }
            val status = try {
                conn.responseCode
            } catch (t: Throwable) {
                cancelHandle?.dispose()
                runCatching { conn.disconnect() }
                throw t
            }
            if (status in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")?.trim()
                cancelHandle?.dispose()
                runCatching { conn.disconnect() }
                require(!location.isNullOrBlank()) { "Redirect missing Location header" }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                cancelHandle?.dispose()
                return conn
            }
        }
        throw IllegalStateException("Too many redirects while fetching update")
    }

    internal fun verifyApkMatchesInstalledFocal(context: Context, apkFile: File): String? {
        val archiveInfo = getArchivePackageInfo(context, apkFile)
            ?: return "Downloaded APK could not be parsed"
        if (archiveInfo.packageName != context.packageName) {
            return "Downloaded APK package (${archiveInfo.packageName}) does not match Focal"
        }
        val candidateCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode.toLong()
        }
        val installedCode = currentAppVersionCode(context)
        if (installedCode > 0L && candidateCode <= installedCode) {
            return "Downloaded build ($candidateCode) is not newer than installed ($installedCode)"
        }

        val installedCerts = extractSignerDigests(
            getInstalledPackageInfo(context, PackageManager.GET_SIGNING_CERTIFICATES),
        )
        val archiveCerts = extractSignerDigests(archiveInfo)
        if (installedCerts.isEmpty() || archiveCerts.isEmpty()) {
            return "Unable to verify update signing certificate"
        }
        val archiveHistory = extractSignerDigests(archiveInfo, includePastSigners = true)
        if (!FocalReleaseVersionMath.isUpdateSignerAccepted(installedCerts, archiveCerts, archiveHistory)) {
            return "Update signing certificate does not match installed Focal build"
        }
        return null
    }

    private fun getInstalledPackageInfo(context: Context, flags: Int): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, flags)
            }
        }.getOrNull()
    }

    private fun getArchivePackageInfo(context: Context, apkFile: File): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                // Android 10 reads no certificates from an APK file unless GET_SIGNATURES is also set.
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES,
                )
            }
        }.getOrNull()
    }

    private fun extractSignerDigests(info: PackageInfo?, includePastSigners: Boolean = false): Set<String> {
        val signingInfo = info?.signingInfo ?: return emptySet()
        val signatures = if (includePastSigners) {
            signingInfo.signingCertificateHistory
        } else {
            signingInfo.apkContentsSigners
        }
        if (signatures.isNullOrEmpty()) return emptySet()
        return signatures.mapTo(LinkedHashSet()) { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).toLowerHex()
        }
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toLowerHex()
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
