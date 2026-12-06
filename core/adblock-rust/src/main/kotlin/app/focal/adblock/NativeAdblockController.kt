package app.focal.adblock

import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Production [AdblockController] backed by `libfocal_adblock.so` via [RustAdblockBridge].
 *
 * Thread-safe across Android's UI thread, background coroutine dispatchers, and Chromium's
 * `shouldInterceptRequest` network I/O thread pool. Implements [AutoCloseable] to deterministically
 * release the native `Arc<FocalAdblockEngine>` handle when the application/engine scope tears down.
 */
class NativeAdblockController(
    autoLoadNativeLibrary: Boolean = true,
) : AdblockController, AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val engineHandle = AtomicLong(0L)
    private val blockedCounter = AtomicLong(0L)
    private val cacheBootstrapMutex = Mutex()

    /**
     * Bounded lock-free cache of `ALLOW` decisions only, keyed by
     * `"$resourceTypeCode|$cbInt|$sourceHost|$requestUrl"`.
     *
     * Blocked decisions are NEVER cached so [totalBlockedCount] remains 100% exact on every
     * intercepted subresource. Cleared atomically whenever [filterRulesGeneration] advances,
     * the native engine handle changes, size exceeds [MAX_ALLOW_CACHE_ENTRIES], or [close] runs.
     */
    private val allowDecisionCache = ConcurrentHashMap<String, Boolean>(256)

    private val _totalBlockedCount = MutableStateFlow(0L)
    override val totalBlockedCount: StateFlow<Long> = _totalBlockedCount.asStateFlow()

    private val _filterRulesGeneration = MutableStateFlow(0L)
    override val filterRulesGeneration: StateFlow<Long> = _filterRulesGeneration.asStateFlow()

    /** `true` when backed by the live native Rust engine (`libfocal_adblock.so`). */
    val isNativeEngineActive: Boolean
        get() = engineHandle.get() > 0L && !closed.get()

    init {
        if (autoLoadNativeLibrary && RustAdblockBridge.ensureLibraryLoaded()) {
            val createdHandle = RustAdblockBridge.nativeCreateEngine()
            if (createdHandle > 0L) {
                engineHandle.set(createdHandle)
            }
        }
    }

    /**
     * Bootstraps or refreshes the native engine on [Dispatchers.IO] using Brave's compact `.dat`
     * binary snapshot derived from [cacheFile] with an explicit ruleset version suffix
     * (e.g. `focal_adblock_engine_v3.dat`):
     * - When the versioned cache file exists and is valid, deserializes the `.dat` snapshot in
     *   `< 5ms` without re-parsing text rules.
     * - When missing, outdated, or corrupt, compiles starter rules off the UI thread, atomically
     *   persists the versioned `.dat` snapshot, and cleans up legacy unversioned cache files
     *   (such as `focal_adblock_engine.dat`) so bundled ruleset updates take effect cleanly across
     *   app upgrades.
     */
    suspend fun initializeOrLoadCache(cacheFile: File) {
        if (closed.get()) return
        withContext(Dispatchers.IO) {
            cacheBootstrapMutex.withLock {
                if (closed.get() || !RustAdblockBridge.ensureLibraryLoaded()) return@withLock

                val targetCacheFile = resolveVersionedCacheFile(cacheFile)
                val existingHandle = engineHandle.get()
                val cachedBytes = if (targetCacheFile.isFile && targetCacheFile.length() > 0L) {
                    try {
                        targetCacheFile.readBytes()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }

                if (existingHandle <= 0L) {
                    if (cachedBytes != null && cachedBytes.isNotEmpty()) {
                        val restoredHandle = RustAdblockBridge.nativeCreateEngineFromDat(cachedBytes)
                        if (restoredHandle > 0L) {
                            if (!closed.get() && engineHandle.compareAndSet(0L, restoredHandle)) {
                                allowDecisionCache.clear()
                                cleanupLegacyCacheFiles(cacheFile, targetCacheFile)
                                return@withLock
                            } else {
                                RustAdblockBridge.nativeDestroyEngine(restoredHandle)
                                return@withLock
                            }
                        }
                        try {
                            targetCacheFile.delete()
                        } catch (_: Exception) {
                        }
                    }

                    val createdHandle = RustAdblockBridge.nativeCreateEngine()
                    if (createdHandle <= 0L) return@withLock
                    if (closed.get() || !engineHandle.compareAndSet(0L, createdHandle)) {
                        RustAdblockBridge.nativeDestroyEngine(createdHandle)
                        return@withLock
                    }
                    allowDecisionCache.clear()

                    val serialized = RustAdblockBridge.nativeSerializeDat(createdHandle)
                    if (serialized != null && serialized.isNotEmpty()) {
                        writeBytesAtomically(targetCacheFile, serialized)
                    }
                    cleanupLegacyCacheFiles(cacheFile, targetCacheFile)
                } else {
                    if (cachedBytes != null && cachedBytes.isNotEmpty()) {
                        if (RustAdblockBridge.nativeLoadSerializedDat(existingHandle, cachedBytes)) {
                            _filterRulesGeneration.update { it + 1L }
                            allowDecisionCache.clear()
                            cleanupLegacyCacheFiles(cacheFile, targetCacheFile)
                            return@withLock
                        }
                        try {
                            targetCacheFile.delete()
                        } catch (_: Exception) {
                        }
                    }

                    val serialized = RustAdblockBridge.nativeSerializeDat(existingHandle)
                    if (serialized != null && serialized.isNotEmpty()) {
                        writeBytesAtomically(targetCacheFile, serialized)
                    }
                    cleanupLegacyCacheFiles(cacheFile, targetCacheFile)
                }
            }
        }
    }

    override fun checkNetworkRequest(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
    ): BlockDecision = checkNetworkRequest(
        requestUrl = requestUrl,
        sourceUrl = sourceUrl,
        resourceType = resourceType,
        includeCookieBanners = true,
    )

    override fun checkNetworkRequest(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
        includeCookieBanners: Boolean,
    ): BlockDecision {
        if (requestUrl.isBlank() || closed.get()) return BlockDecision.ALLOW

        val resourceTypeCode = RustAdblockBridge.resourceTypeToCode(resourceType)
        val cbInt = if (includeCookieBanners) 1 else 0
        val allowCacheKey = if (requestUrl.length <= MAX_ALLOW_CACHE_URL_LENGTH) {
            val sourceHost = extractHostLowercase(sourceUrl)
            "$resourceTypeCode|$cbInt|$sourceHost|$requestUrl"
        } else {
            null
        }
        if (allowCacheKey != null && allowDecisionCache.containsKey(allowCacheKey)) {
            return BlockDecision.ALLOW
        }

        val handle = engineHandle.get()
        val genBefore = _filterRulesGeneration.value

        if (handle <= 0L) {
            if (includeCookieBanners && matchesCookieCmpFallback(requestUrl, sourceUrl, resourceTypeCode)) {
                recordBlockedSubresource()
                return BlockDecision.BLOCK
            }
            if (allowCacheKey != null) {
                cacheAllowDecision(allowCacheKey, expectedHandle = 0L, expectedGeneration = genBefore)
            }
            return BlockDecision.ALLOW
        }

        val encodedDecision = RustAdblockBridge.nativeCheckNetworkRequestV2(
            handle = handle,
            requestUrl = requestUrl,
            sourceUrl = sourceUrl,
            resourceTypeCode = resourceTypeCode,
            includeCookieBanners = includeCookieBanners,
        )
        if (encodedDecision == null) {
            if (allowCacheKey != null) {
                cacheAllowDecision(allowCacheKey, expectedHandle = handle, expectedGeneration = genBefore)
            }
            return BlockDecision.ALLOW
        }

        recordBlockedSubresource()
        return decodeBlockDecisionV2(encodedDecision)
    }

    /**
     * Ultra-low-overhead boolean check for callers that only need a yes/no block signal
     * without `$redirect` surrogate inspection.
     */
    fun shouldBlock(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String = "other",
    ): Boolean = shouldBlock(requestUrl, sourceUrl, resourceType, includeCookieBanners = true)

    /**
     * Boolean block check with explicit cookie-banner toggle.
     */
    fun shouldBlock(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
        includeCookieBanners: Boolean,
    ): Boolean = checkNetworkRequest(requestUrl, sourceUrl, resourceType, includeCookieBanners).matched

    /**
     * Evaluates a subresource request and directly returns a zero-allocation [WebResourceResponse]
     * when blocked (or `null` when allowed).
     */
    fun interceptWebRequest(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
    ): WebResourceResponse? = interceptWebRequest(
        requestUrl = requestUrl,
        sourceUrl = sourceUrl,
        resourceType = resourceType,
        includeCookieBanners = true,
    )

    /**
     * Evaluates a subresource request with explicit cookie-banner toggle and directly returns
     * a zero-allocation [WebResourceResponse] when blocked (or `null` when allowed).
     */
    fun interceptWebRequest(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
        includeCookieBanners: Boolean,
    ): WebResourceResponse? {
        val decision = checkNetworkRequest(requestUrl, sourceUrl, resourceType, includeCookieBanners)
        return AdblockWebResponses.toWebResourceResponse(decision)
    }

    override fun cosmeticCssForUrl(url: String): String =
        cosmeticCssForUrl(url, includeCookieBanners = true)

    override fun cosmeticCssForUrl(url: String, includeCookieBanners: Boolean): String {
        if (url.isBlank() || closed.get()) return ""
        val handle = engineHandle.get()
        if (handle <= 0L) {
            return if (includeCookieBanners && isHttpOrHttpsUrl(url)) {
                FALLBACK_COOKIE_COSMETIC_CSS
            } else {
                ""
            }
        }
        return RustAdblockBridge.nativeCosmeticCssForUrlWithOptions(
            handle = handle,
            url = url,
            includeCookieBanners = includeCookieBanners,
        )
    }

    override fun cosmeticCssForClassesAndIds(
        url: String,
        classes: List<String>,
        ids: List<String>,
    ): String = cosmeticCssForClassesAndIds(
        url = url,
        classes = classes,
        ids = ids,
        includeCookieBanners = true,
    )

    override fun cosmeticCssForClassesAndIds(
        url: String,
        classes: List<String>,
        ids: List<String>,
        includeCookieBanners: Boolean,
    ): String {
        if (url.isBlank() || (classes.isEmpty() && ids.isEmpty()) || closed.get()) return ""
        val handle = engineHandle.get()
        if (handle <= 0L) {
            if (!includeCookieBanners || !isHttpOrHttpsUrl(url)) return ""
            return cosmeticCookieCssForClassesAndIdsFallback(classes, ids)
        }

        val cleanClasses = filterNonBlankTokens(classes)
        val cleanIds = filterNonBlankTokens(ids)
        if (cleanClasses.isEmpty() && cleanIds.isEmpty()) return ""

        return RustAdblockBridge.nativeCosmeticCssForClassesAndIdsWithOptions(
            handle = handle,
            url = url,
            classes = cleanClasses,
            ids = cleanIds,
            includeCookieBanners = includeCookieBanners,
        )
    }

    override fun cleanTrackingUrl(rawUrl: String): CleanedUrlResult {
        if (rawUrl.isBlank()) {
            return CleanedUrlResult(cleanUrl = rawUrl, strippedParams = emptyList())
        }
        // Zero-allocation fast-path: clean URLs without query or fragment cannot carry tracking
        // query params; skip JNI and parsing completely.
        if ('?' !in rawUrl && '#' !in rawUrl) {
            return CleanedUrlResult(cleanUrl = rawUrl, strippedParams = emptyList())
        }

        // Never trigger synchronous System.loadLibrary on the UI thread before the native engine
        // finishes initializing on Dispatchers.IO; only cross JNI when isNativeEngineActive is true.
        if (isNativeEngineActive) {
            val resultArray = RustAdblockBridge.nativeCleanUrl(rawUrl)
            if (resultArray != null && resultArray.isNotEmpty()) {
                val cleanUrl = resultArray[0]
                if (cleanUrl != null) {
                    val stripped = if (resultArray.size > 1) {
                        buildList(resultArray.size - 1) {
                            for (i in 1 until resultArray.size) {
                                resultArray[i]?.let(::add)
                            }
                        }
                    } else {
                        emptyList()
                    }
                    return CleanedUrlResult(cleanUrl = cleanUrl, strippedParams = stripped)
                }
            }
        }

        return cleanTrackingUrlJvmFallback(rawUrl)
    }

    /**
     * Hot-swaps the native engine's filter set from Brave's serialized `.dat` bytes (`< 10ms`).
     */
    fun loadSerializedDat(datBytes: ByteArray): Boolean {
        if (datBytes.isEmpty()) return false
        val handle = engineHandle.get()
        if (handle <= 0L || closed.get()) return false
        val loaded = RustAdblockBridge.nativeLoadSerializedDat(handle, datBytes)
        if (loaded) {
            _filterRulesGeneration.update { it + 1L }
            allowDecisionCache.clear()
        }
        return loaded
    }

    /**
     * Serializes the currently loaded filter set into `.dat` bytes for fast cold-start disk caching.
     */
    fun serializeDat(): ByteArray? {
        val handle = engineHandle.get()
        if (handle <= 0L || closed.get()) return null
        return RustAdblockBridge.nativeSerializeDat(handle)
    }

    /**
     * Reloads the native engine with custom Adblock Plus / uBlock filter rules.
     */
    fun loadCustomRules(rulesText: String, includeStarterRules: Boolean = true): Boolean {
        val handle = engineHandle.get()
        if (handle <= 0L || closed.get()) return false
        val loaded = RustAdblockBridge.nativeLoadCustomRules(handle, rulesText, includeStarterRules)
        if (loaded) {
            _filterRulesGeneration.update { it + 1L }
            allowDecisionCache.clear()
        }
        return loaded
    }

    /**
     * Compiles community/custom filter rules on [Dispatchers.IO] into the live native Rust engine,
     * atomically persists the refreshed `.dat` binary cache for fast cold launches, and increments
     * [filterRulesGeneration] so active WebViews flush stale cosmetic CSS caches immediately.
     */
    suspend fun reloadAndPersistCustomRules(
        rulesText: String,
        cacheFile: File,
        includeStarterRules: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext false
        cacheBootstrapMutex.withLock {
            if (closed.get() || !RustAdblockBridge.ensureLibraryLoaded()) return@withLock false
            var handle = engineHandle.get()
            if (handle <= 0L) {
                val created = RustAdblockBridge.nativeCreateEngine()
                if (created <= 0L) return@withLock false
                if (closed.get() || !engineHandle.compareAndSet(0L, created)) {
                    RustAdblockBridge.nativeDestroyEngine(created)
                    return@withLock false
                }
                handle = created
            }
            val loaded = RustAdblockBridge.nativeLoadCustomRules(handle, rulesText, includeStarterRules)
            if (!loaded) return@withLock false

            val serialized = RustAdblockBridge.nativeSerializeDat(handle)
            if (serialized != null && serialized.isNotEmpty()) {
                val targetFile = resolveVersionedCacheFile(cacheFile)
                writeBytesAtomically(targetFile, serialized)
                cleanupLegacyCacheFiles(cacheFile, targetFile)
            }
            _filterRulesGeneration.update { it + 1L }
            allowDecisionCache.clear()
            true
        }
    }

    private fun cacheAllowDecision(cacheKey: String, expectedHandle: Long, expectedGeneration: Long) {
        if (allowDecisionCache.size >= MAX_ALLOW_CACHE_ENTRIES) {
            allowDecisionCache.clear()
        }
        if (engineHandle.get() != expectedHandle || _filterRulesGeneration.value != expectedGeneration) {
            return
        }
        allowDecisionCache[cacheKey] = java.lang.Boolean.TRUE
        if (engineHandle.get() != expectedHandle || _filterRulesGeneration.value != expectedGeneration) {
            allowDecisionCache.clear()
        }
    }

    internal fun allowCacheSizeForTesting(): Int = allowDecisionCache.size

    private fun recordBlockedSubresource() {
        val next = blockedCounter.incrementAndGet()
        _totalBlockedCount.update { current -> if (next > current) next else current }
    }

    /**
     * Idempotently releases the underlying native Rust engine handle.
     * Safe to invoke multiple times or concurrently with background queries.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            allowDecisionCache.clear()
            val handle = engineHandle.getAndSet(0L)
            if (handle > 0L) {
                RustAdblockBridge.nativeDestroyEngine(handle)
            }
        }
    }

    companion object {
        const val ENGINE_CACHE_VERSION: Int = 3
        const val LEGACY_CACHE_FILENAME: String = "focal_adblock_engine.dat"
        const val VERSIONED_CACHE_FILENAME: String = "focal_adblock_engine_v$ENGINE_CACHE_VERSION.dat"

        internal const val MAX_ALLOW_CACHE_ENTRIES: Int = 2048
        private const val MAX_ALLOW_CACHE_URL_LENGTH: Int = 512

        private val VERSION_SUFFIX_REGEX = Regex("_v\\d+$", RegexOption.IGNORE_CASE)

        internal fun resolveVersionedCacheFile(cacheFile: File): File {
            val name = cacheFile.name
            val expectedSuffix = "_v$ENGINE_CACHE_VERSION.dat"
            if (name.endsWith(expectedSuffix, ignoreCase = true)) {
                return cacheFile
            }
            val versionedName = if (name.endsWith(".dat", ignoreCase = true)) {
                val stem = name.substring(0, name.length - 4).replace(VERSION_SUFFIX_REGEX, "")
                "${stem}$expectedSuffix"
            } else {
                "${name}_v$ENGINE_CACHE_VERSION"
            }
            return File(cacheFile.parentFile, versionedName)
        }

        internal fun cleanupLegacyCacheFiles(requestedFile: File, versionedFile: File) {
            val parent = versionedFile.parentFile ?: return
            val candidates = buildSet {
                if (requestedFile.absolutePath != versionedFile.absolutePath) {
                    add(requestedFile)
                }
                val legacyDefault = File(parent, LEGACY_CACHE_FILENAME)
                if (legacyDefault.absolutePath != versionedFile.absolutePath) {
                    add(legacyDefault)
                }
                val suffix = "_v$ENGINE_CACHE_VERSION.dat"
                if (versionedFile.name.endsWith(suffix, ignoreCase = true)) {
                    val stem = versionedFile.name.substring(0, versionedFile.name.length - suffix.length)
                    for (oldVersion in 1 until ENGINE_CACHE_VERSION) {
                        add(File(parent, "${stem}_v$oldVersion.dat"))
                    }
                }
            }
            for (stale in candidates) {
                try {
                    if (stale.isFile) stale.delete()
                } catch (_: Exception) {
                }
            }
        }

        internal fun encodeTabSeparatedTokens(tokens: List<String>): String {
            if (tokens.isEmpty()) return ""
            return buildString {
                for (raw in tokens) {
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) continue
                    if (isNotEmpty()) append('\t')
                    append(trimmed)
                }
            }
        }

        private fun writeBytesAtomically(targetFile: File, bytes: ByteArray) {
            try {
                val parent = targetFile.parentFile
                if (parent != null && !parent.exists()) {
                    parent.mkdirs()
                }
                val tempFile = File(parent ?: File("."), "${targetFile.name}.tmp")
                tempFile.writeBytes(bytes)
                try {
                    Files.move(
                        tempFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    Files.move(
                        tempFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } catch (_: Exception) {
                // Best-effort disk cache persistence; in-memory engine remains active.
            }
        }
        private val FALLBACK_PREFIXES = arrayOf("utm_", "mtm_", "hsa_")
        private val FALLBACK_EXACT_TRACKERS = setOf(
            "fbclid", "gclid", "dclid", "gbraid", "wbraid", "gclsrc", "gad_source",
            "gad_campaignid", "srsltid", "msclkid", "mc_cid", "mc_eid", "igshid", "igsh",
            "si", "twclid", "yclid", "ymclid", "ttclid", "sccid", "epik", "li_fat_id",
            "rdt_cid", "qclid", "_hsenc", "_hsmi", "__hssc", "__hstc", "__hsfp",
            "mkt_tok", "oly_anon_id", "oly_enc_id", "vero_id", "vero_conv", "wickedid",
            "spm", "scm", "_ga", "_gl", "ef_id", "s_kwcid", "tblci", "dicbo", "irclickid",
        )

        /**
         * Pure-JVM fallback canonicalizer used only when `libfocal_adblock.so` is absent
         * (e.g., Compose `@Preview` or pure-JVM unit tests without `-Djava.library.path`).
         */
        internal fun cleanTrackingUrlJvmFallback(rawUrl: String): CleanedUrlResult {
            val trimmed = rawUrl.trim()
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return CleanedUrlResult(rawUrl, emptyList())
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                return CleanedUrlResult(trimmed, emptyList())
            }
            val rawQuery = uri.rawQuery
            if (rawQuery.isNullOrEmpty()) {
                return CleanedUrlResult(trimmed, emptyList())
            }

            val kept = ArrayList<String>()
            val stripped = ArrayList<String>()

            for (segment in rawQuery.split('&')) {
                if (segment.isEmpty()) continue
                val rawKey = segment.substringBefore('=')
                val decodedKey = try {
                    URLDecoder.decode(rawKey, Charsets.UTF_8.name())
                } catch (_: Exception) {
                    rawKey
                }
                val lowerKey = decodedKey.lowercase()
                val isTracker = FALLBACK_PREFIXES.any { lowerKey.startsWith(it) && lowerKey.length > it.length } ||
                    lowerKey in FALLBACK_EXACT_TRACKERS

                if (isTracker) {
                    stripped.add(lowerKey)
                } else {
                    kept.add(segment)
                }
            }

            if (stripped.isEmpty()) {
                return CleanedUrlResult(trimmed, emptyList())
            }

            val fragmentSuffix = uri.rawFragment?.let { "#$it" }.orEmpty()
            val baseBeforeQuery = trimmed.substringBefore('#').substringBefore('?')
            val rebuilt = if (kept.isEmpty()) {
                "$baseBeforeQuery$fragmentSuffix"
            } else {
                "$baseBeforeQuery?${kept.joinToString("&")}$fragmentSuffix"
            }
            return CleanedUrlResult(rebuilt, stripped)
        }

        internal fun decodeBlockDecisionV2(encodedDecision: String): BlockDecision {
            val isImportant = encodedDecision.startsWith('1')
            val redirectBody = if (encodedDecision.length > 2 && encodedDecision[1] == '|') {
                encodedDecision.substring(2)
            } else {
                null
            }
            return when {
                redirectBody != null -> BlockDecision(
                    matched = true,
                    important = isImportant,
                    redirectBody = redirectBody,
                )
                isImportant -> BlockDecision.BLOCK_IMPORTANT
                else -> BlockDecision.BLOCK
            }
        }

        private fun filterNonBlankTokens(tokens: List<String>): Array<String> {
            val out = ArrayList<String>(tokens.size)
            for (raw in tokens) {
                val trimmed = raw.trim()
                if (trimmed.isNotEmpty()) out.add(trimmed)
            }
            return out.toTypedArray()
        }

        private fun isHttpOrHttpsUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trimStart()
            return trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
        }

        private fun isSupportedNetworkScheme(rawUrl: String): Boolean {
            val trimmed = rawUrl.trimStart()
            return trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("wss://", ignoreCase = true) ||
                trimmed.startsWith("ws://", ignoreCase = true)
        }

        internal fun extractHostLowercase(url: String): String {
            val trimmed = url.trim()
            val schemeIdx = trimmed.indexOf("://")
            if (schemeIdx <= 0) return ""
            val authorityStart = schemeIdx + 3
            if (authorityStart >= trimmed.length) return ""

            var authorityEnd = trimmed.length
            for (i in authorityStart until trimmed.length) {
                val c = trimmed[i]
                if (c == '/' || c == '?' || c == '#') {
                    authorityEnd = i
                    break
                }
            }
            val atIdx = trimmed.indexOf('@', authorityStart)
            val hostStart = if (atIdx in authorityStart until authorityEnd) atIdx + 1 else authorityStart
            if (hostStart >= authorityEnd) return ""

            val hostEnd = if (trimmed[hostStart] == '[') {
                val closeBracket = trimmed.indexOf(']', hostStart)
                if (closeBracket in (hostStart + 1) until authorityEnd) closeBracket + 1 else authorityEnd
            } else {
                val colonIdx = trimmed.indexOf(':', hostStart)
                if (colonIdx in hostStart until authorityEnd) colonIdx else authorityEnd
            }
            if (hostEnd <= hostStart) return ""
            return trimmed.substring(hostStart, hostEnd).trimEnd('.').lowercase(Locale.US)
        }

        private fun extractPathLowercase(url: String): String {
            val trimmed = url.trim()
            val schemeIdx = trimmed.indexOf("://")
            if (schemeIdx <= 0) return ""
            val pathStart = trimmed.indexOf('/', schemeIdx + 3)
            if (pathStart < 0) return "/"
            var pathEnd = trimmed.length
            for (i in pathStart until trimmed.length) {
                val c = trimmed[i]
                if (c == '?' || c == '#') {
                    pathEnd = i
                    break
                }
            }
            return trimmed.substring(pathStart, pathEnd).lowercase(Locale.US)
        }

        private val TWO_PART_PUBLIC_SUFFIXES: Set<String> = setOf(
            "co.uk", "org.uk", "gov.uk", "ac.uk", "com.au", "net.au", "org.au",
            "co.jp", "ne.jp", "or.jp", "co.in", "net.in", "org.in", "com.br",
            "co.nz", "co.za", "co.kr", "com.mx", "com.sg", "com.tr", "co.il",
            "com.ar", "com.tw", "com.hk", "co.id", "com.my", "com.ph", "co.th",
            "com.vn", "com.ua", "com.co", "com.pe", "com.ng", "co.ke",
        )

        private fun registrableDomain(host: String): String {
            if (host.isEmpty()) return ""
            val parts = host.split('.')
            if (parts.size <= 2) return host
            val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
            return if (lastTwo in TWO_PART_PUBLIC_SUFFIXES && parts.size >= 3) {
                "${parts[parts.size - 3]}.$lastTwo"
            } else {
                lastTwo
            }
        }

        private fun isThirdPartyHost(requestHost: String, sourceHost: String): Boolean {
            if (requestHost.isEmpty() || sourceHost.isEmpty()) return false
            if (requestHost == sourceHost) return false
            return registrableDomain(requestHost) != registrableDomain(sourceHost)
        }

        private data class CookiePathRule(
            val host: String,
            val pathPrefix: String,
            val scriptOnly: Boolean,
        )

        /** Pure-Kotlin fallback CMP third-party host set mirroring Rust `COOKIE_STARTER_RULES`. */
        private val FALLBACK_COOKIE_THIRD_PARTY_HOSTS: Set<String> = setOf(
            "cdn.cookielaw.org",
            "cdn-ukwest.onetrust.com",
            "cdn-apac.onetrust.com",
            "cdn-emea.onetrust.com",
            "cdn.onetrust.com",
            "geolocation.onetrust.com",
            "privacyportal.onetrust.com",
            "optanon.blob.core.windows.net",
            "cookie-cdn.cookiepro.com",
            "cookiepro.blob.core.windows.net",
            "consent.cookiebot.com",
            "consentcdn.cookiebot.com",
            "consent.cookiebot.eu",
            "consentcdn.cookiebot.eu",
            "sdk.privacy-center.org",
            "api.privacy-center.org",
            "cdn.privacy-center.org",
            "cdn.didomi.io",
            "cmp.quantcast.com",
            "quantcast.mgr.consensu.org",
            "choice.inmobi.com",
            "cmp.inmobi.com",
            "consent.trustarc.com",
            "consent-pref.trustarc.com",
            "consent-st.trustarc.com",
            "choices.trustarc.com",
            "choices.truste.com",
            "cdn.privacy-mgmt.com",
            "mms.sp-prod.net",
            "wrapper-api.sp-prod.net",
            "ccpa.sp-prod.net",
            "sourcepoint.mgr.consensu.org",
            "app.usercentrics.eu",
            "web.cmp.usercentrics.eu",
            "privacy-proxy.usercentrics.eu",
            "api.usercentrics.eu",
            "aggregator.service.usercentrics.eu",
            "v1.api.service.cmp.usercentrics.eu",
            "cdn-cookieyes.com",
            "client.cookieyes.com",
            "log.cookieyes.com",
            "directory.cookieyes.com",
            "cmp.osano.com",
            "tattle.api.osano.com",
            "cs.iubenda.com",
            "idb.iubenda.com",
            "global.ketchcdn.com",
            "cdn.ketchjs.com",
            "cc.cdn.civiccomputing.com",
            "apikeys.civiccomputing.com",
            "cdn.cookie-script.com",
            "geo.cookie-script.com",
            "report.cookie-script.com",
            "static.axept.io",
            "client.axept.io",
            "api.axept.io",
            "consentmanager.net",
            "cdn.consentmanager.net",
            "delivery.consentmanager.net",
            "consentmanager.mgr.consensu.org",
            "fundingchoicesmessages.google.com",
            "fundingchoices.google.com",
            "cdn.cookiefirst.com",
            "consent.cookiefirst.com",
            "consent.trustcommander.net",
            "cdn.trustcommander.net",
            "cmp.uniconsent.com",
            "consent.cookiehub.net",
        )

        private val FALLBACK_COOKIE_SCRIPT_ONLY_HOSTS: Set<String> = setOf(
            "cdn.complianz.io",
            "cdn.borlabs.io",
        )

        private val FALLBACK_COOKIE_PATH_RULES: List<CookiePathRule> = listOf(
            CookiePathRule("cdn.iubenda.com", "/cs/", scriptOnly = false),
            CookiePathRule("app.termly.io", "/embed.min.js", scriptOnly = true),
            CookiePathRule("app.termly.io", "/resource-blocker/", scriptOnly = true),
            CookiePathRule("transcend-cdn.com", "/cm/", scriptOnly = false),
            CookiePathRule("cdn.transcend.io", "/cm/", scriptOnly = false),
            CookiePathRule("cdn.kiprotect.com", "/klaro/", scriptOnly = true),
            CookiePathRule("cdn.jsdelivr.net", "/npm/klaro", scriptOnly = true),
            CookiePathRule("unpkg.com", "/klaro", scriptOnly = true),
            CookiePathRule("complianz.io", "/wp-content/plugins/complianz-gdpr/", scriptOnly = true),
            CookiePathRule("tarteaucitron.io", "/load.js", scriptOnly = true),
            CookiePathRule("cdn.jsdelivr.net", "/npm/tarteaucitronjs", scriptOnly = true),
            CookiePathRule("cdnjs.cloudflare.com", "/ajax/libs/tarteaucitronjs/", scriptOnly = true),
            CookiePathRule("cdn.jsdelivr.net", "/npm/cookieconsent", scriptOnly = true),
            CookiePathRule("cdnjs.cloudflare.com", "/ajax/libs/cookieconsent/", scriptOnly = true),
            CookiePathRule("cdnjs.cloudflare.com", "/ajax/libs/cookieconsent2/", scriptOnly = true),
        )

        private fun matchesHostOrSubdomain(host: String, candidates: Set<String>): Boolean {
            if (host in candidates) return true
            var dotIdx = host.indexOf('.')
            while (dotIdx >= 0 && dotIdx + 1 < host.length) {
                if (host.substring(dotIdx + 1) in candidates) return true
                dotIdx = host.indexOf('.', dotIdx + 1)
            }
            return false
        }

        private fun matchesPathPrefixWithBoundary(path: String, prefix: String): Boolean {
            if (!path.startsWith(prefix)) return false
            if (prefix.endsWith('/') || prefix.endsWith(".js") || path.length == prefix.length) return true
            val next = path[prefix.length]
            return next == '/' || next == '@'
        }

        internal fun matchesCookieCmpFallback(
            requestUrl: String,
            sourceUrl: String,
            resourceTypeCode: Int,
        ): Boolean {
            if (!isSupportedNetworkScheme(requestUrl)) return false
            val requestHost = extractHostLowercase(requestUrl)
            val sourceHost = extractHostLowercase(sourceUrl)
            if (!isThirdPartyHost(requestHost, sourceHost)) return false

            if (matchesHostOrSubdomain(requestHost, FALLBACK_COOKIE_THIRD_PARTY_HOSTS)) {
                return true
            }
            if (resourceTypeCode == RustAdblockBridge.RESOURCE_TYPE_SCRIPT &&
                matchesHostOrSubdomain(requestHost, FALLBACK_COOKIE_SCRIPT_ONLY_HOSTS)
            ) {
                return true
            }
            val path = extractPathLowercase(requestUrl)
            for (rule in FALLBACK_COOKIE_PATH_RULES) {
                if (rule.scriptOnly && resourceTypeCode != RustAdblockBridge.RESOURCE_TYPE_SCRIPT) {
                    continue
                }
                if ((requestHost == rule.host || requestHost.endsWith(".${rule.host}")) &&
                    matchesPathPrefixWithBoundary(path, rule.pathPrefix)
                ) {
                    return true
                }
            }
            return false
        }

        private val FALLBACK_COOKIE_IDS: Set<String> = linkedSetOf(
            "onetrust-consent-sdk",
            "onetrust-banner-sdk",
            "onetrust-pc-sdk",
            "CybotCookiebotDialog",
            "CybotCookiebotDialogBodyUnderlay",
            "didomi-host",
            "didomi-popup",
            "didomi-notice",
            "truste-consent-track",
            "consent_blackbar",
            "usercentrics-root",
            "cmplz-cookiebanner-container",
            "klaro",
            "iubenda-cs-banner",
            "cookie-law-info-bar",
            "cookiescript_injected",
            "cookiescript_injected_wrapper",
            "BorlabsCookieBox",
            "axeptio_overlay",
            "tarteaucitronRoot",
            "tarteaucitronAlertBig",
            "cmpwrapper",
            "cmpbox",
            "ccc-notify",
            "moove_gdpr_cookie_info_bar",
        )

        private val FALLBACK_COOKIE_CLASSES: Set<String> = linkedSetOf(
            "onetrust-pc-dark-filter",
            "didomi-popup-backdrop",
            "qc-cmp2-container",
            "qc-cmp2-ui",
            "truste_overlay",
            "truste_box_overlay",
            "cky-consent-container",
            "cky-overlay",
            "cmplz-cookiebanner",
            "cmplz-overlay",
            "osano-cm-window",
            "osano-cm-dialog",
            "fc-consent-root",
            "fc-dialog-overlay",
            "cc-window",
        )

        private val FALLBACK_COOKIE_COSMETIC_CSS: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
            buildList(FALLBACK_COOKIE_IDS.size + FALLBACK_COOKIE_CLASSES.size) {
                for (id in FALLBACK_COOKIE_IDS) add("#$id { display: none !important; }")
                for (cls in FALLBACK_COOKIE_CLASSES) add(".$cls { display: none !important; }")
            }.joinToString("\n")
        }

        private fun cosmeticCookieCssForClassesAndIdsFallback(
            classes: List<String>,
            ids: List<String>,
        ): String {
            val matched = LinkedHashSet<String>()
            for (raw in classes) {
                val token = raw.trim()
                if (token.isNotEmpty() && token in FALLBACK_COOKIE_CLASSES) {
                    matched.add(".$token { display: none !important; }")
                }
            }
            for (raw in ids) {
                val token = raw.trim()
                if (token.isNotEmpty() && token in FALLBACK_COOKIE_IDS) {
                    matched.add("#$token { display: none !important; }")
                }
            }
            return if (matched.isEmpty()) "" else matched.joinToString("\n")
        }
    }
}
