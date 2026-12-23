package app.focal.adblock

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Metadata for an enabled or available community/custom Adblock Plus / uBlock filter list.
 */
data class AdblockFilterListEntry(
    val id: String,
    val name: String,
    val url: String,
    val isBuiltIn: Boolean,
    val isEnabled: Boolean,
    val ruleCount: Int = 0,
    val lastUpdatedEpochMs: Long = 0L,
    val etag: String? = null,
    val lastError: String? = null,
)

data class AdblockFilterListsState(
    val lists: List<AdblockFilterListEntry> = emptyList(),
    val isUpdating: Boolean = false,
    val lastRefreshEpochMs: Long = 0L,
    val totalCustomRuleCount: Int = 0,
    val lastError: String? = null,
)

data class FilterListRefreshSummary(
    val updatedCount: Int,
    val failedCount: Int,
    val totalRulesCompiled: Int,
    val engineReloaded: Boolean,
    val firstError: String? = null,
)

/**
 * Pluggable network fetcher for [AdblockFilterListManager] so JVM unit tests verify downloading,
 * ETag 304 caching, size limits, HTML error rejection, and `.dat` compilation without network I/O.
 */
fun interface FilterListFetcher {
    fun fetch(url: String, etag: String?): FilterListFetchResponse
}

sealed interface FilterListFetchResponse {
    data class Content(val text: String, val etag: String? = null) : FilterListFetchResponse
    data object NotModified : FilterListFetchResponse
    data class Failure(val reason: String) : FilterListFetchResponse
}

/**
 * Manages community adblock filter lists (EasyList, EasyPrivacy, uBlock Origin Filters, Peter Lowe)
 * and user-added custom HTTPS filter list URLs, compiling enabled lists into Focal's native Rust
 * `libfocal_adblock.so` `.dat` binary cache off the UI thread.
 */
class AdblockFilterListManager internal constructor(
    private val prefs: SharedPreferences?,
    private val listsDirProvider: (() -> File)?,
    private val datCacheFileProvider: (() -> File)?,
    private val onCompileRules: suspend (combinedRulesText: String, datCacheFile: File) -> Boolean,
    private val fetcher: FilterListFetcher = DefaultHttpsFilterListFetcher,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val prefsProvider: (() -> SharedPreferences)? = null,
    private val appContext: Context? = null,
    private val explicitDatCacheFile: File? = null,
) {
    internal constructor(
        prefs: SharedPreferences?,
        listsDir: File,
        datCacheFile: File,
        onCompileRules: suspend (combinedRulesText: String, datCacheFile: File) -> Boolean,
        fetcher: FilterListFetcher = DefaultHttpsFilterListFetcher,
        nowProvider: () -> Long = { System.currentTimeMillis() },
    ) : this(
        prefs = prefs,
        listsDirProvider = { listsDir },
        datCacheFileProvider = { datCacheFile },
        onCompileRules = onCompileRules,
        fetcher = fetcher,
        nowProvider = nowProvider,
        prefsProvider = null,
        appContext = null,
        explicitDatCacheFile = datCacheFile,
    )

    constructor(
        context: Context,
        adblockController: NativeAdblockController,
        datCacheFile: File? = null,
    ) : this(
        prefs = null,
        listsDirProvider = null,
        datCacheFileProvider = null,
        onCompileRules = { rulesText, cacheFile ->
            adblockController.reloadAndPersistCustomRules(
                rulesText = rulesText,
                cacheFile = cacheFile,
                includeStarterRules = true,
            )
        },
        prefsProvider = null,
        appContext = context.applicationContext,
        explicitDatCacheFile = datCacheFile,
    )

    private val hasDeferredPrefsSource: Boolean = prefs == null && (prefsProvider != null || appContext != null)

    private val resolvedPrefs: SharedPreferences? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        prefs
            ?: runCatching { prefsProvider?.invoke() }.getOrNull()
            ?: runCatching { appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
    }
    private val listsDir: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        listsDirProvider?.invoke()
            ?: File(requireNotNull(appContext).filesDir, "adblock_filter_lists")
    }
    private val datCacheFile: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        explicitDatCacheFile
            ?: datCacheFileProvider?.invoke()
            ?: File(requireNotNull(appContext).cacheDir, NativeAdblockController.VERSIONED_CACHE_FILENAME)
    }

    private val mutex = Mutex()
    private val persistedStateHydrated = AtomicBoolean(!hasDeferredPrefsSource)
    private val hydrationScheduled = AtomicBoolean(!hasDeferredPrefsSource)
    private var pendingRecompile: Boolean = false
    private val _state = MutableStateFlow(
        if (prefs != null) {
            loadPersistedState(prefs)
        } else {
            buildUiState(DEFAULT_BUILT_IN_LISTS, isUpdating = false, lastRefreshEpochMs = 0L)
        },
    )
    private val _stateAsFlow: StateFlow<AdblockFilterListsState> = _state.asStateFlow()

    val state: StateFlow<AdblockFilterListsState>
        get() {
            scheduleBackgroundHydrationIfNeeded()
            return _stateAsFlow
        }

    /**
     * Hydrates persisted filter-list state from [SharedPreferences] on [Dispatchers.IO] at most
     * once so `Application.onCreate()` never performs synchronous disk I/O on the main thread.
     */
    suspend fun ensureLoaded() {
        if (persistedStateHydrated.get()) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                hydratePersistedStateLocked()
            }
        }
    }

    private fun scheduleBackgroundHydrationIfNeeded() {
        if (!persistedStateHydrated.get() && hydrationScheduled.compareAndSet(false, true)) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                ensureLoaded()
            }
        }
    }

    private fun hydratePersistedStateLocked() {
        hydrationScheduled.set(true)
        if (persistedStateHydrated.compareAndSet(false, true)) {
            val loadedPrefs = resolvedPrefs ?: return
            _state.value = loadPersistedState(loadedPrefs)
        }
    }

    /**
     * Validates and adds a user-supplied custom HTTPS filter list URL.
     */
    suspend fun addCustomList(name: String?, rawUrl: String): Result<AdblockFilterListEntry> =
        withContext(Dispatchers.IO) {
            val normalizedUrl = validateFilterListUrl(rawUrl)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Enter a valid public https:// filter list URL"),
                )

            mutex.withLock {
                hydratePersistedStateLocked()
                val current = _state.value.lists
                val customCount = current.count { !it.isBuiltIn }
                if (customCount >= MAX_CUSTOM_LISTS) {
                    return@withLock Result.failure(
                        IllegalStateException("Up to $MAX_CUSTOM_LISTS custom filter lists are supported"),
                    )
                }
                if (current.any { it.url.equals(normalizedUrl, ignoreCase = true) }) {
                    return@withLock Result.failure(
                        IllegalArgumentException("This filter list URL is already added"),
                    )
                }

                val displayName = name?.trim()?.take(48)?.takeIf { it.isNotEmpty() }
                    ?: deriveNameFromUrl(normalizedUrl)
                val entry = AdblockFilterListEntry(
                    id = "custom-${UUID.randomUUID().toString().take(8)}",
                    name = displayName,
                    url = normalizedUrl,
                    isBuiltIn = false,
                    isEnabled = true,
                )
                val updated = current + entry
                persistEntries(updated, _state.value.lastRefreshEpochMs)
                _state.value = buildUiState(updated, isUpdating = false, lastRefreshEpochMs = _state.value.lastRefreshEpochMs)
                Result.success(entry)
            }
        }

    /**
     * Enables or disables a built-in or custom filter list and recompiles cached rules cleanly.
     */
    suspend fun setListEnabled(listId: String, enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                hydratePersistedStateLocked()
                val current = _state.value.lists
                if (current.none { it.id == listId }) return@withLock false
                val updated = current.map { entry ->
                    if (entry.id == listId) entry.copy(isEnabled = enabled) else entry
                }
                persistEntries(updated, _state.value.lastRefreshEpochMs)
                _state.value = buildUiState(updated, isUpdating = false, lastRefreshEpochMs = _state.value.lastRefreshEpochMs)
                recompileEnabledCachedListsLocked(updated)
            }
        }

    /**
     * Removes a user-added custom filter list, deletes its local file, and recompiles remaining lists.
     */
    suspend fun removeCustomList(listId: String): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                hydratePersistedStateLocked()
                val current = _state.value.lists
                val target = current.firstOrNull { it.id == listId && !it.isBuiltIn } ?: return@withLock false
                runCatching { listBodyFile(target.id).delete() }
                val updated = current.filterNot { it.id == listId }
                persistEntries(updated, _state.value.lastRefreshEpochMs)
                _state.value = buildUiState(updated, isUpdating = false, lastRefreshEpochMs = _state.value.lastRefreshEpochMs)
                recompileEnabledCachedListsLocked(updated)
                true
            }
        }

    /**
     * Recompiles the lists that are already on the device when the engine cache does not contain them,
     * for example after an app update raised [NativeAdblockController.ENGINE_CACHE_VERSION]. Needs no
     * network. Without this, only the built-in rules apply until a list changes on its server, because
     * a `304 Not Modified` reply causes no compilation. Returns `true` if it compiled.
     */
    suspend fun recompileCachedListsIfEngineOutdated(): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                hydratePersistedStateLocked()
                val lists = _state.value.lists
                if (isEngineCurrent() || lists.none { it.isEnabled && listBodyFile(it.id).length() > 0L }) {
                    return@withLock false
                }
                recompileEnabledCachedListsLocked(lists)
            }
        }

    private fun isEngineCurrent(): Boolean =
        resolvedPrefs?.getInt(KEY_COMPILED_ENGINE_VERSION, 0) == NativeAdblockController.ENGINE_CACHE_VERSION

    /**
     * Downloads all enabled filter lists over HTTPS (with `ETag` conditional caching and strict
     * size/content validation), compiles them with Focal's starter rules into the native Rust
     * engine, and atomically updates the `.dat` binary cache.
     */
    suspend fun refreshEnabledLists(): FilterListRefreshSummary =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                hydratePersistedStateLocked()
                val initialLists = _state.value.lists
                _state.value = _state.value.copy(isUpdating = true, lastError = null)

                if (!listsDir.exists()) {
                    listsDir.mkdirs()
                }

                var updatedCount = 0
                var failedCount = 0
                var anyContentChanged = false
                var firstError: String? = null
                val now = nowProvider()

                val refreshedLists = initialLists.map { entry ->
                    if (!entry.isEnabled) return@map entry

                    val bodyFile = listBodyFile(entry.id)
                    val etagToSend = entry.etag.takeIf { bodyFile.isFile && bodyFile.length() > 0L }

                    when (val response = runCatching { fetcher.fetch(entry.url, etagToSend) }
                        .getOrElse { FilterListFetchResponse.Failure(it.message ?: "Network error") }
                    ) {
                        is FilterListFetchResponse.NotModified -> {
                            updatedCount++
                            entry.copy(lastUpdatedEpochMs = now, lastError = null)
                        }
                        is FilterListFetchResponse.Content -> {
                            val sanitized = sanitizeFilterListBody(response.text)
                            if (sanitized == null) {
                                failedCount++
                                val err = "${entry.name}: invalid or HTML response"
                                if (firstError == null) firstError = err
                                entry.copy(lastError = "Invalid filter list format")
                            } else {
                                val sanitizedBytes = sanitized.text.toByteArray(StandardCharsets.UTF_8)
                                val unchangedOnDisk = bodyFile.isFile &&
                                    bodyFile.length() == sanitizedBytes.size.toLong() &&
                                    runCatching { bodyFile.readBytes().contentEquals(sanitizedBytes) }
                                        .getOrDefault(false)
                                if (unchangedOnDisk) {
                                    updatedCount++
                                    entry.copy(
                                        ruleCount = sanitized.ruleCount,
                                        lastUpdatedEpochMs = now,
                                        etag = response.etag ?: entry.etag,
                                        lastError = null,
                                    )
                                } else {
                                    val writeResult = runCatching {
                                        bodyFile.parentFile?.mkdirs()
                                        val tmp = File(bodyFile.parentFile, "${bodyFile.name}.tmp")
                                        tmp.writeBytes(sanitizedBytes)
                                        if (!tmp.renameTo(bodyFile)) {
                                            tmp.copyTo(bodyFile, overwrite = true)
                                            tmp.delete()
                                        }
                                    }
                                    if (writeResult.isFailure) {
                                        failedCount++
                                        val reason = writeResult.exceptionOrNull()?.message ?: "Storage write error"
                                        val err = "${entry.name}: $reason"
                                        if (firstError == null) firstError = err
                                        entry.copy(lastError = "Storage write error")
                                    } else {
                                        anyContentChanged = true
                                        updatedCount++
                                        entry.copy(
                                            ruleCount = sanitized.ruleCount,
                                            lastUpdatedEpochMs = now,
                                            etag = response.etag ?: entry.etag,
                                            lastError = null,
                                        )
                                    }
                                }
                            }
                        }
                        is FilterListFetchResponse.Failure -> {
                            failedCount++
                            val err = "${entry.name}: ${response.reason}"
                            if (firstError == null) firstError = err
                            entry.copy(lastError = response.reason)
                        }
                    }
                }

                val resolvedDat = NativeAdblockController.resolveVersionedCacheFile(datCacheFile)
                val hasCompiledDat = resolvedDat.isFile && resolvedDat.length() > 0L
                val reloaded = if (anyContentChanged || pendingRecompile || !hasCompiledDat) {
                    recompileEnabledCachedListsLocked(refreshedLists)
                } else {
                    false
                }
                val totalRules = refreshedLists
                    .filter { it.isEnabled }
                    .sumOf { it.ruleCount }
                persistEntries(refreshedLists, now)
                _state.value = buildUiState(
                    lists = refreshedLists,
                    isUpdating = false,
                    lastRefreshEpochMs = now,
                    lastError = firstError,
                )

                FilterListRefreshSummary(
                    updatedCount = updatedCount,
                    failedCount = failedCount,
                    totalRulesCompiled = totalRules,
                    engineReloaded = reloaded,
                    firstError = firstError,
                )
            }
        }

    private suspend fun recompileEnabledCachedListsLocked(lists: List<AdblockFilterListEntry>): Boolean {
        val combined = StringBuilder()
        var totalChars = 0
        for (entry in lists) {
            if (!entry.isEnabled) continue
            val file = listBodyFile(entry.id)
            if (!file.isFile || file.length() <= 0L) continue
            val text = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: continue
            if (totalChars + text.length > MAX_COMBINED_RULE_CHARS) {
                break
            }
            if (combined.isNotEmpty()) combined.append('\n')
            combined.append(text)
            totalChars += text.length
        }
        val compiled = onCompileRules(combined.toString(), datCacheFile)
        setPendingRecompile(!compiled)
        if (compiled && !isEngineCurrent()) {
            resolvedPrefs?.edit()
                ?.putInt(KEY_COMPILED_ENGINE_VERSION, NativeAdblockController.ENGINE_CACHE_VERSION)
                ?.apply()
        }
        return compiled
    }

    private fun setPendingRecompile(pending: Boolean) {
        val persistedMatches = resolvedPrefs?.getBoolean(KEY_PENDING_RECOMPILE, false) == pending
        if (pendingRecompile == pending && (resolvedPrefs == null || persistedMatches)) {
            return
        }
        pendingRecompile = pending
        resolvedPrefs?.edit()?.putBoolean(KEY_PENDING_RECOMPILE, pending)?.apply()
    }

    private fun listBodyFile(listId: String): File {
        val safeId = listId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(listsDir, "$safeId.txt")
    }

    private fun loadPersistedState(targetPrefs: SharedPreferences? = resolvedPrefs): AdblockFilterListsState {
        pendingRecompile = targetPrefs?.getBoolean(KEY_PENDING_RECOMPILE, false) ?: false
        val raw = targetPrefs?.getString(KEY_LISTS_SERIALIZED, null)
        val lastRefresh = targetPrefs?.getLong(KEY_LAST_REFRESH_MS, 0L) ?: 0L
        val entries = if (raw.isNullOrBlank()) {
            DEFAULT_BUILT_IN_LISTS
        } else {
            val merged = mergeWithBuiltIns(deserializeEntries(raw))
            if (!targetPrefs.getBoolean(KEY_MIGRATED_EASYLIST_COOKIE_DEFAULT_V1, false)) {
                val migrated = applyEasyListCookieDefaultMigration(merged)
                val editor = targetPrefs.edit()
                    .putBoolean(KEY_MIGRATED_EASYLIST_COOKIE_DEFAULT_V1, true)
                if (migrated !== merged) {
                    editor.putString(KEY_LISTS_SERIALIZED, serializeEntries(migrated))
                }
                editor.apply()
                migrated
            } else {
                merged
            }
        }
        return buildUiState(entries, isUpdating = false, lastRefreshEpochMs = lastRefresh)
    }

    private fun applyEasyListCookieDefaultMigration(
        entries: List<AdblockFilterListEntry>,
    ): List<AdblockFilterListEntry> {
        val idx = entries.indexOfFirst { it.id == EASYLIST_COOKIE_ID }
        if (idx < 0) return entries
        val existing = entries[idx]
        val neverFetched = existing.ruleCount == 0 &&
            existing.lastUpdatedEpochMs == 0L &&
            existing.etag == null
        if (existing.isEnabled || !neverFetched) return entries
        return entries.toMutableList().apply {
            this[idx] = existing.copy(isEnabled = true)
        }
    }

    private fun persistEntries(entries: List<AdblockFilterListEntry>, lastRefreshEpochMs: Long) {
        resolvedPrefs?.edit()
            ?.putString(KEY_LISTS_SERIALIZED, serializeEntries(entries))
            ?.putLong(KEY_LAST_REFRESH_MS, lastRefreshEpochMs)
            ?.putBoolean(KEY_MIGRATED_EASYLIST_COOKIE_DEFAULT_V1, true)
            ?.apply()
    }

    private fun buildUiState(
        lists: List<AdblockFilterListEntry>,
        isUpdating: Boolean,
        lastRefreshEpochMs: Long,
        lastError: String? = null,
    ): AdblockFilterListsState {
        return AdblockFilterListsState(
            lists = lists,
            isUpdating = isUpdating,
            lastRefreshEpochMs = lastRefreshEpochMs,
            totalCustomRuleCount = lists.filter { it.isEnabled }.sumOf { it.ruleCount },
            lastError = lastError,
        )
    }

    private fun mergeWithBuiltIns(persisted: List<AdblockFilterListEntry>): List<AdblockFilterListEntry> {
        val byId = persisted.associateBy { it.id }
        val builtIns = DEFAULT_BUILT_IN_LISTS.map { def ->
            val saved = byId[def.id]
            if (saved != null) {
                def.copy(
                    isEnabled = saved.isEnabled,
                    ruleCount = saved.ruleCount,
                    lastUpdatedEpochMs = saved.lastUpdatedEpochMs,
                    etag = saved.etag,
                    lastError = saved.lastError,
                )
            } else {
                def
            }
        }
        val builtInIds = DEFAULT_BUILT_IN_LISTS.map { it.id }.toSet()
        val customs = persisted.filter { !it.isBuiltIn && it.id !in builtInIds }
        return builtIns + customs
    }

    private data class SanitizedFilterBody(
        val text: String,
        val ruleCount: Int,
    )

    companion object {
        private const val PREFS_NAME = "focal_adblock_filter_lists"
        private const val KEY_LISTS_SERIALIZED = "lists_v1"
        private const val KEY_LAST_REFRESH_MS = "last_refresh_epoch_ms"
        private const val KEY_MIGRATED_EASYLIST_COOKIE_DEFAULT_V1 = "migrated_easylist_cookie_default_v1"
        private const val KEY_PENDING_RECOMPILE = "pending_recompile_v1"
        private const val KEY_COMPILED_ENGINE_VERSION = "compiled_engine_version"
        private const val EASYLIST_COOKIE_ID = "easylist_cookie"
        const val MAX_CUSTOM_LISTS: Int = 16
        const val MAX_LIST_BYTES: Int = 12 * 1024 * 1024 // 12 MiB per list
        const val MAX_COMBINED_RULE_CHARS: Int = 28 * 1024 * 1024 // 28M chars cap across all lists

        val DEFAULT_BUILT_IN_LISTS: List<AdblockFilterListEntry> = listOf(
            AdblockFilterListEntry(
                id = "easylist",
                name = "EasyList",
                url = "https://easylist.to/easylist/easylist.txt",
                isBuiltIn = true,
                isEnabled = true,
            ),
            AdblockFilterListEntry(
                id = "easyprivacy",
                name = "EasyPrivacy",
                url = "https://easylist.to/easylist/easyprivacy.txt",
                isBuiltIn = true,
                isEnabled = true,
            ),
            AdblockFilterListEntry(
                id = "ublock_filters",
                name = "uBlock Origin Filters",
                url = "https://ublockorigin.github.io/uAssets/filters/filters.txt",
                isBuiltIn = true,
                isEnabled = false,
            ),
            AdblockFilterListEntry(
                id = "peter_lowe",
                name = "Peter Lowe's Trackers",
                url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0&mimetype=plaintext",
                isBuiltIn = true,
                isEnabled = true,
            ),
            AdblockFilterListEntry(
                id = EASYLIST_COOKIE_ID,
                name = "EasyList Cookie",
                url = "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt",
                isBuiltIn = true,
                isEnabled = true,
            ),
        )

        /**
         * Strictly validates a user-supplied custom filter list URL: requires public `https://`
         * with no whitespace, embedded credentials, loopback, or private-network hosts.
         */
        fun validateFilterListUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return null
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (!AmpUrlCleaner.isSafePublicHttpTarget(uri)) return null
            if (uri.port != -1 && uri.port != 443) return null
            return trimmed
        }

        internal fun deriveNameFromUrl(url: String): String {
            return runCatching {
                val uri = URI(url)
                val lastSegment = uri.path.orEmpty()
                    .trimEnd('/')
                    .substringAfterLast('/')
                    .removeSuffix(".txt")
                    .removeSuffix(".list")
                when {
                    lastSegment.isNotBlank() -> lastSegment.replace('-', ' ').replace('_', ' ')
                        .replaceFirstChar { it.titlecase(Locale.US) }
                        .take(40)
                    !uri.host.isNullOrBlank() -> uri.host.removePrefix("www.").take(40)
                    else -> "Custom Filter List"
                }
            }.getOrDefault("Custom Filter List")
        }

        private fun sanitizeFilterListBody(rawBody: String): SanitizedFilterBody? {
            if (rawBody.isBlank()) return null
            val trimmedStart = rawBody.trimStart().take(128).lowercase(Locale.US)
            if (trimmedStart.startsWith("<!doctype html") || trimmedStart.startsWith("<html")) {
                return null
            }
            val out = StringBuilder(minOf(rawBody.length, MAX_LIST_BYTES))
            var ruleCount = 0
            rawBody.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith('!') || line.startsWith("[Adblock")) {
                    return@forEach
                }
                if (out.isNotEmpty()) out.append('\n')
                out.append(line)
                ruleCount++
            }
            if (ruleCount == 0) return null
            return SanitizedFilterBody(text = out.toString(), ruleCount = ruleCount)
        }

        private fun serializeEntries(entries: List<AdblockFilterListEntry>): String {
            return entries.joinToString("\n") { e ->
                listOf(
                    escapeField(e.id),
                    escapeField(e.name),
                    escapeField(e.url),
                    if (e.isBuiltIn) "1" else "0",
                    if (e.isEnabled) "1" else "0",
                    e.ruleCount.toString(),
                    e.lastUpdatedEpochMs.toString(),
                    escapeField(e.etag.orEmpty()),
                    escapeField(e.lastError.orEmpty()),
                ).joinToString("\t")
            }
        }

        private fun deserializeEntries(raw: String): List<AdblockFilterListEntry> {
            return raw.lineSequence()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    val cols = line.split('\t')
                    if (cols.size < 7) return@mapNotNull null
                    val id = unescapeField(cols[0])
                    val name = unescapeField(cols[1])
                    val url = unescapeField(cols[2])
                    if (id.isBlank() || url.isBlank()) return@mapNotNull null
                    AdblockFilterListEntry(
                        id = id,
                        name = name.ifBlank { deriveNameFromUrl(url) },
                        url = url,
                        isBuiltIn = cols[3] == "1",
                        isEnabled = cols[4] == "1",
                        ruleCount = cols[5].toIntOrNull() ?: 0,
                        lastUpdatedEpochMs = cols[6].toLongOrNull() ?: 0L,
                        etag = cols.getOrNull(7)?.let(::unescapeField)?.takeIf { it.isNotEmpty() },
                        lastError = cols.getOrNull(8)?.let(::unescapeField)?.takeIf { it.isNotEmpty() },
                    )
                }
                .toList()
        }

        private fun escapeField(value: String): String =
            value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

        private fun unescapeField(value: String): String {
            val sb = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch == '\\' && i + 1 < value.length) {
                    when (value[i + 1]) {
                        't' -> { sb.append('\t'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        else -> { sb.append(ch); i++ }
                    }
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
    }
}

private object DefaultHttpsFilterListFetcher : FilterListFetcher {
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 3

    override fun fetch(url: String, etag: String?): FilterListFetchResponse {
        var currentUrl = url
        for (hop in 0..MAX_REDIRECTS) {
            val validated = AdblockFilterListManager.validateFilterListUrl(currentUrl)
                ?: return FilterListFetchResponse.Failure("Blocked unsafe redirect URL")

            val targetUri = runCatching { URI(validated) }.getOrNull()
                ?: return FilterListFetchResponse.Failure("Malformed filter list URL")
            val host = targetUri.host
                ?: return FilterListFetchResponse.Failure("Missing host in filter list URL")
            val resolvedAddrs = runCatching { java.net.InetAddress.getAllByName(host) }.getOrNull()
            if (resolvedAddrs.isNullOrEmpty() || resolvedAddrs.any { !AmpUrlCleaner.isPublicInetAddress(it) }) {
                return FilterListFetchResponse.Failure("Blocked private or non-public filter list host")
            }

            val conn = (URL(validated).openConnection() as? HttpURLConnection)
                ?: return FilterListFetchResponse.Failure("Unsupported HTTP transport")
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", "text/plain, */*;q=0.5")
            conn.setRequestProperty("User-Agent", "FocalBrowser/1.0")
            if (!etag.isNullOrBlank()) {
                conn.setRequestProperty("If-None-Match", etag)
            }

            try {
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    return FilterListFetchResponse.NotModified
                }
                if (code in 301..308) {
                    val location = conn.getHeaderField("Location")
                        ?: return FilterListFetchResponse.Failure("Redirect missing Location")
                    currentUrl = URI(validated).resolve(location).toString()
                    continue
                }
                if (code !in 200..299) {
                    return FilterListFetchResponse.Failure("HTTP $code")
                }

                val declaredLength = conn.contentLengthLong
                if (declaredLength > AdblockFilterListManager.MAX_LIST_BYTES) {
                    return FilterListFetchResponse.Failure("Filter list exceeds 12 MB limit")
                }

                val sb = StringBuilder()
                var totalBytes = 0
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    val chunk = CharArray(8192)
                    while (true) {
                        val read = reader.read(chunk)
                        if (read < 0) break
                        totalBytes += read
                        if (totalBytes > AdblockFilterListManager.MAX_LIST_BYTES) {
                            return FilterListFetchResponse.Failure("Filter list exceeds 12 MB limit")
                        }
                        sb.append(chunk, 0, read)
                    }
                }
                val newEtag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                return FilterListFetchResponse.Content(text = sb.toString(), etag = newEtag)
            } catch (t: Throwable) {
                return FilterListFetchResponse.Failure(t.message ?: "Download failed")
            } finally {
                conn.disconnect()
            }
        }
        return FilterListFetchResponse.Failure("Too many redirects")
    }
}
