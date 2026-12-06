package app.focal.adblock

/**
 * Low-level JNI bindings to `libfocal_adblock.so` (`rust/src/jni_bridge.rs`).
 *
 * Every native function on the Rust side is guarded by `std::panic::catch_unwind` and backed
 * by a generation-safe `Arc<FocalAdblockEngine>` handle registry so invalid or concurrently
 * closed handles cannot cause Undefined Behavior across FFI. Every object-returning JNI
 * declaration uses a nullable Kotlin return type so `NULL` fallbacks on panic/OOM never trigger
 * `Intrinsics.checkNotNullExpressionValue` NPEs.
 */
object RustAdblockBridge {
    private const val LIBRARY_NAME = "focal_adblock"

    private val isLibraryLoaded: Boolean by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try {
            System.loadLibrary(LIBRARY_NAME)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Loads `libfocal_adblock.so` at most once using synchronized lazy initialization so
     * concurrent worker threads wait for `System.loadLibrary` completion rather than observing
     * a premature `false` while linking is still in progress.
     *
     * @return `true` when the native library is linked and ready; `false` in pure-JVM preview
     *         or unit test environments where `.so` binaries are not on `java.library.path`.
     */
    fun ensureLibraryLoaded(): Boolean = isLibraryLoaded

    /** Creates a native `FocalAdblockEngine` preloaded with starter rules; returns handle `> 0L` or `0L`. */
    @JvmStatic
    external fun nativeCreateEngine(): Long

    /**
     * Creates a native `FocalAdblockEngine` directly from Brave's compact `.dat` binary cache
     * (`< 5ms`) without compiling text starter rules first; returns handle `> 0L` or `0L`.
     */
    @JvmStatic
    external fun nativeCreateEngineFromDat(datBytes: ByteArray): Long

    /** Releases a native engine handle (`0L` or already-destroyed handles are safe no-ops). */
    @JvmStatic
    external fun nativeDestroyEngine(enginePtr: Long)

    /** Hot-swaps the active engine from Brave's compact binary `.dat` format. */
    @JvmStatic
    external fun nativeLoadSerializedDat(enginePtr: Long, datBytes: ByteArray): Boolean

    /** Serializes the active engine's filter set into Brave's compact `.dat` format. */
    @JvmStatic
    external fun nativeSerializeDat(enginePtr: Long): ByteArray?

    /** Rebuilds the active engine from newline-delimited Adblock Plus / uBlock filter rules. */
    @JvmStatic
    external fun nativeLoadCustomRules(
        enginePtr: Long,
        rulesText: String,
        includeStarter: Boolean,
    ): Boolean

    /** Fast-path boolean network check (`true` = block) for `WebViewClient.shouldInterceptRequest`. */
    @JvmStatic
    external fun nativeShouldBlock(
        enginePtr: Long,
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
    ): Boolean

    /**
     * Rich network check returning `null` when allowed (zero JNI heap allocation on the common
     * allow path), or a 2-element `Array<String?>` `[importantFlag ("1"|"0"), redirectBodyOrNull]`
     * when blocked.
     */
    @JvmStatic
    external fun nativeCheckNetworkRequest(
        enginePtr: Long,
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
    ): Array<String?>?

    /**
     * Fast-path V2 network check accepting an integer [resourceTypeCode] (eliminating 1 of 3
     * UTF-8 JNI string allocations per subresource) and an [includeCookieBanners] toggle.
     *
     * Returns `null` when allowed (zero JNI heap allocation on the common allow path), or a
     * compact string when blocked (`"0"`, `"1"`, `"0|<redirectBody>"`, or `"1|<redirectBody>"`).
     */
    @JvmStatic
    external fun nativeCheckNetworkRequestV2(
        handle: Long,
        requestUrl: String,
        sourceUrl: String,
        resourceTypeCode: Int,
        includeCookieBanners: Boolean,
    ): String?

    /**
     * Returns pre-paint CSS hide selectors (`selector { display: none !important; }`) for `url`,
     * or `null` if a JNI panic/allocation fallback occurred.
     */
    @JvmStatic
    external fun nativeGetCosmeticCss(enginePtr: Long, url: String): String?

    /**
     * Returns pre-paint CSS hide selectors (`selector { display: none !important; }`) for [url],
     * optionally including curated cookie-banner CMP rules when [includeCookieBanners] is `true`.
     */
    @JvmStatic
    external fun nativeCosmeticCssForUrlWithOptions(
        handle: Long,
        url: String,
        includeCookieBanners: Boolean,
    ): String

    /**
     * Evaluates generic cosmetic hide rules against tab-separated DOM `class` and `id` tokens on
     * `url`, returning `selector { display: none !important; }` rules (or `null` on fallback).
     */
    @JvmStatic
    external fun nativeHiddenClassIdSelectors(
        enginePtr: Long,
        url: String,
        classesTabSeparated: String,
        idsTabSeparated: String,
    ): String?

    /**
     * Evaluates generic cosmetic hide rules against DOM [classes] and [ids] observed on [url],
     * optionally including curated cookie-banner CMP rules when [includeCookieBanners] is `true`.
     */
    @JvmStatic
    external fun nativeCosmeticCssForClassesAndIdsWithOptions(
        handle: Long,
        url: String,
        classes: Array<String>,
        ids: Array<String>,
        includeCookieBanners: Boolean,
    ): String

    /**
     * Strips 95+ known tracking query parameters from `rawUrl`.
     * Returns `[cleanUrl, strippedParam1, strippedParam2, ...]`, or `null` on JNI fallback.
     */
    @JvmStatic
    external fun nativeCleanUrl(rawUrl: String): Array<String?>?

    /** Returns cumulative atomic blocked network count for `enginePtr`. */
    @JvmStatic
    external fun nativeGetBlockedCount(enginePtr: Long): Long

    const val RESOURCE_TYPE_OTHER: Int = 0
    const val RESOURCE_TYPE_SCRIPT: Int = 1
    const val RESOURCE_TYPE_IMAGE: Int = 2
    const val RESOURCE_TYPE_STYLESHEET: Int = 3
    const val RESOURCE_TYPE_XMLHTTPREQUEST: Int = 4
    const val RESOURCE_TYPE_SUBDOCUMENT: Int = 5
    const val RESOURCE_TYPE_DOCUMENT: Int = 6
    const val RESOURCE_TYPE_FONT: Int = 7
    const val RESOURCE_TYPE_MEDIA: Int = 8
    const val RESOURCE_TYPE_WEBSOCKET: Int = 9
    const val RESOURCE_TYPE_PING: Int = 10
    const val RESOURCE_TYPE_OBJECT: Int = 11
    const val RESOURCE_TYPE_FETCH: Int = 12

    /**
     * Zero-allocation case-insensitive mapping from content-policy string to the integer
     * `resourceTypeCode` expected by [nativeCheckNetworkRequestV2] (`jni_bridge.rs`).
     */
    fun resourceTypeToCode(resourceType: String): Int {
        val len = resourceType.length
        if (len == 0) return RESOURCE_TYPE_OTHER
        return when {
            resourceType.equals("script", ignoreCase = true) -> RESOURCE_TYPE_SCRIPT
            resourceType.equals("image", ignoreCase = true) ||
                resourceType.equals("imageset", ignoreCase = true) -> RESOURCE_TYPE_IMAGE
            resourceType.equals("stylesheet", ignoreCase = true) ||
                resourceType.equals("css", ignoreCase = true) -> RESOURCE_TYPE_STYLESHEET
            resourceType.equals("xmlhttprequest", ignoreCase = true) ||
                resourceType.equals("xhr", ignoreCase = true) -> RESOURCE_TYPE_XMLHTTPREQUEST
            resourceType.equals("subdocument", ignoreCase = true) ||
                resourceType.equals("sub_frame", ignoreCase = true) ||
                resourceType.equals("iframe", ignoreCase = true) -> RESOURCE_TYPE_SUBDOCUMENT
            resourceType.equals("document", ignoreCase = true) ||
                resourceType.equals("main_frame", ignoreCase = true) -> RESOURCE_TYPE_DOCUMENT
            resourceType.equals("font", ignoreCase = true) -> RESOURCE_TYPE_FONT
            resourceType.equals("media", ignoreCase = true) -> RESOURCE_TYPE_MEDIA
            resourceType.equals("websocket", ignoreCase = true) -> RESOURCE_TYPE_WEBSOCKET
            resourceType.equals("ping", ignoreCase = true) ||
                resourceType.equals("beacon", ignoreCase = true) -> RESOURCE_TYPE_PING
            resourceType.equals("object", ignoreCase = true) ||
                resourceType.equals("object_subrequest", ignoreCase = true) -> RESOURCE_TYPE_OBJECT
            resourceType.equals("fetch", ignoreCase = true) -> RESOURCE_TYPE_FETCH
            else -> {
                val trimmed = resourceType.trim()
                if (trimmed.length != len) resourceTypeToCode(trimmed) else RESOURCE_TYPE_OTHER
            }
        }
    }
}
