package app.focal.design

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import java.net.URLEncoder

/**
 * Supported default search engine presets for Focal's address bar and search sheet.
 */
enum class SearchEnginePreset(
    val id: String,
    val displayName: String,
    val urlTemplate: String,
    val homeUrl: String,
    /** The engine's own address for results without AI answers, or `null` if it has none. */
    val noAiUrlTemplate: String? = null,
) {
    DUCKDUCKGO(
        id = "duckduckgo",
        displayName = "DuckDuckGo",
        urlTemplate = "https://duckduckgo.com/?q=%s",
        homeUrl = "https://duckduckgo.com",
        noAiUrlTemplate = "https://noai.duckduckgo.com/?q=%s",
    ),
    GOOGLE(
        id = "google",
        displayName = "Google",
        urlTemplate = "https://www.google.com/search?q=%s",
        homeUrl = "https://www.google.com",
        noAiUrlTemplate = "https://www.google.com/search?udm=14&q=%s",
    ),
    GOOGLE_AI(
        id = "google_ai",
        displayName = "Google AI",
        urlTemplate = "https://www.google.com/search?udm=50&q=%s",
        homeUrl = "https://www.google.com",
    ),
    KAGI(
        id = "kagi",
        displayName = "Kagi",
        urlTemplate = "https://kagi.com/search?q=%s",
        homeUrl = "https://kagi.com",
    ),
    BRAVE(
        id = "brave",
        displayName = "Brave",
        urlTemplate = "https://search.brave.com/search?q=%s",
        homeUrl = "https://search.brave.com",
        noAiUrlTemplate = "https://noai.search.brave.com/search?q=%s",
    ),
    PERPLEXITY(
        id = "perplexity",
        displayName = "Perplexity",
        urlTemplate = "https://www.perplexity.ai/search?q=%s",
        homeUrl = "https://www.perplexity.ai",
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom",
        urlTemplate = "https://duckduckgo.com/?q=%s",
        homeUrl = "",
    ),
    ;

    companion object {
        fun fromId(rawId: String?): SearchEnginePreset {
            if (rawId.isNullOrBlank()) return DUCKDUCKGO
            return entries.firstOrNull { it.id.equals(rawId.trim(), ignoreCase = true) }
                ?: DUCKDUCKGO
        }
    }
}

/**
 * Controls how Focal hands off supported links (e.g., Google Play Store, YouTube, Spotify, Maps,
 * `market://`, `intent://`) to their respective installed Android apps.
 */
enum class ExternalAppLinksMode(
    val id: String,
    val label: String,
) {
    ASK(id = "ask", label = "Ask"),
    ALWAYS(id = "always", label = "Always"),
    NEVER(id = "never", label = "Never"),
    ;

    companion object {
        fun fromId(rawId: String?): ExternalAppLinksMode {
            if (rawId.isNullOrBlank()) return ASK
            return entries.firstOrNull { it.id.equals(rawId.trim(), ignoreCase = true) } ?: ASK
        }
    }
}

/**
 * Tab Switcher layout mode selectable from the Tab Switcher header and `Settings → Appearance → Tab View`.
 */
enum class TabSwitcherViewMode(
    val id: String,
    val label: String,
) {
    STACK(id = "stack", label = "Stack"),
    GRID(id = "grid", label = "Grid"),
    LIST(id = "list", label = "List"),
    ;

    fun next(): TabSwitcherViewMode = when (this) {
        STACK -> GRID
        GRID -> LIST
        LIST -> STACK
    }

    companion object {
        fun fromId(rawId: String?): TabSwitcherViewMode {
            if (rawId.isNullOrBlank()) return STACK
            return entries.firstOrNull { it.id.equals(rawId.trim(), ignoreCase = true) } ?: STACK
        }
    }
}

/**
 * Immutable snapshot of user-configurable browser settings persisted by [FocalSettingsStore].
 */
@Immutable
data class FocalBrowserSettings(
    val searchEngine: SearchEnginePreset = SearchEnginePreset.DUCKDUCKGO,
    val customSearchTemplate: String = "",
    val globalPrivacyControlEnabled: Boolean = true,
    val biometricPrivateLockEnabled: Boolean = false,
    val fullHideBottomBarOnScroll: Boolean = true,
    val autoCheckUpdatesEnabled: Boolean = true,
    val externalAppLinksMode: ExternalAppLinksMode = ExternalAppLinksMode.ASK,
    val deAmpEnabled: Boolean = true,
    val passkeysEnabled: Boolean = true,
    val blockCookieBanners: Boolean = true,
    val autoUpdateFilterListsEnabled: Boolean = true,
    val httpsFirstEnabled: Boolean = true,
    val tabSwitcherViewMode: TabSwitcherViewMode = TabSwitcherViewMode.STACK,
    /** Off by default: typed text goes to the search engine before the user submits it. */
    val searchSuggestionsEnabled: Boolean = false,
    val hideAiSearchAnswers: Boolean = false,
    /** Opens links from other apps in a separate window that adds no tab and no history entry. */
    val quickWindowForExternalLinks: Boolean = false,
    /** Keeps a playing fullscreen video in a small window when the user leaves Focal. */
    val autoPictureInPicture: Boolean = true,
    val pageMenuLayout: PageMenuLayout = PageMenuLayout(),
    /** Shows a sheet with the name and folder before a file is saved. */
    val askBeforeSaving: Boolean = true,
    /** Off by default: the file name, page title and link text go to the user's AI provider. */
    val aiFileNames: Boolean = false,
    /** Folder from Android's folder picker. Empty means Downloads. */
    val downloadFolderUri: String = "",
    /** Lets the user pinch to zoom on pages that turn it off. */
    val zoomOnEveryPage: Boolean = false,
) {
    /**
     * Resolves the effective `%s` search URL template, falling back cleanly to
     * [SearchEnginePreset.DUCKDUCKGO] whenever [SearchEnginePreset.CUSTOM] is selected with an
     * invalid or non-HTTP(S) template.
     */
    fun effectiveSearchTemplate(): String {
        if (searchEngine == SearchEnginePreset.CUSTOM) {
            val candidate = customSearchTemplate.trim()
            if (isValidCustomTemplate(candidate)) {
                return candidate
            }
            return SearchEnginePreset.DUCKDUCKGO.urlTemplate
        }
        return searchEngine.noAiUrlTemplate?.takeIf { hideAiSearchAnswers } ?: searchEngine.urlTemplate
    }

    /**
     * Builds a search URL for [rawQuery] using UTF-8 URL encoding and literal `%s` substitution.
     */
    fun buildSearchUrl(rawQuery: String): String {
        val trimmed = rawQuery.trim()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return effectiveSearchTemplate().replace("%s", encoded)
    }

    companion object {
        fun isValidCustomTemplate(template: String): Boolean {
            val candidate = template.trim()
            if (candidate.isEmpty()) return false
            if (candidate.any { it.isWhitespace() }) return false
            val hasHttpScheme = candidate.startsWith("https://", ignoreCase = true) ||
                candidate.startsWith("http://", ignoreCase = true)
            return hasHttpScheme && candidate.contains("%s")
        }
    }
}

/**
 * Local preference store persisting [FocalBrowserSettings] across launches.
 */
class FocalSettingsStore internal constructor(
    private val prefs: SharedPreferences,
) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    fun read(): FocalBrowserSettings {
        val defaults = FocalBrowserSettings()
        return FocalBrowserSettings(
            searchEngine = SearchEnginePreset.fromId(
                prefs.getString(KEY_SEARCH_ENGINE, defaults.searchEngine.id),
            ),
            customSearchTemplate = prefs.getString(
                KEY_CUSTOM_SEARCH_TEMPLATE,
                defaults.customSearchTemplate,
            ).orEmpty(),
            globalPrivacyControlEnabled = prefs.getBoolean(
                KEY_GLOBAL_PRIVACY_CONTROL,
                defaults.globalPrivacyControlEnabled,
            ),
            biometricPrivateLockEnabled = prefs.getBoolean(
                KEY_BIOMETRIC_PRIVATE_LOCK,
                defaults.biometricPrivateLockEnabled,
            ),
            fullHideBottomBarOnScroll = prefs.getBoolean(
                KEY_FULL_HIDE_BOTTOM_BAR_ON_SCROLL,
                defaults.fullHideBottomBarOnScroll,
            ),
            autoCheckUpdatesEnabled = prefs.getBoolean(
                KEY_AUTO_CHECK_UPDATES,
                defaults.autoCheckUpdatesEnabled,
            ),
            externalAppLinksMode = ExternalAppLinksMode.fromId(
                prefs.getString(KEY_EXTERNAL_APP_LINKS_MODE, defaults.externalAppLinksMode.id),
            ),
            deAmpEnabled = prefs.getBoolean(
                KEY_DE_AMP_ENABLED,
                defaults.deAmpEnabled,
            ),
            passkeysEnabled = prefs.getBoolean(
                KEY_PASSKEYS_ENABLED,
                defaults.passkeysEnabled,
            ),
            blockCookieBanners = prefs.getBoolean(
                KEY_BLOCK_COOKIE_BANNERS,
                defaults.blockCookieBanners,
            ),
            autoUpdateFilterListsEnabled = prefs.getBoolean(
                KEY_AUTO_UPDATE_FILTER_LISTS,
                defaults.autoUpdateFilterListsEnabled,
            ),
            httpsFirstEnabled = prefs.getBoolean(
                KEY_HTTPS_FIRST,
                defaults.httpsFirstEnabled,
            ),
            tabSwitcherViewMode = TabSwitcherViewMode.fromId(
                prefs.getString(KEY_TAB_SWITCHER_VIEW_MODE, defaults.tabSwitcherViewMode.id),
            ),
            searchSuggestionsEnabled = prefs.getBoolean(
                KEY_SEARCH_SUGGESTIONS,
                defaults.searchSuggestionsEnabled,
            ),
            hideAiSearchAnswers = prefs.getBoolean(KEY_HIDE_AI_ANSWERS, defaults.hideAiSearchAnswers),
            quickWindowForExternalLinks = prefs.getBoolean(
                KEY_QUICK_WINDOW,
                defaults.quickWindowForExternalLinks,
            ),
            autoPictureInPicture = prefs.getBoolean(KEY_AUTO_PIP, defaults.autoPictureInPicture),
            pageMenuLayout = PageMenuLayout.decode(
                order = prefs.getString(KEY_PAGE_MENU_ORDER, null),
                hidden = prefs.getString(KEY_PAGE_MENU_HIDDEN, null),
            ),
            askBeforeSaving = prefs.getBoolean(KEY_ASK_BEFORE_SAVING, defaults.askBeforeSaving),
            aiFileNames = prefs.getBoolean(KEY_AI_FILE_NAMES, defaults.aiFileNames),
            downloadFolderUri = prefs.getString(KEY_DOWNLOAD_FOLDER, null).orEmpty(),
            zoomOnEveryPage = prefs.getBoolean(KEY_ZOOM_ON_EVERY_PAGE, defaults.zoomOnEveryPage),
        )
    }

    fun write(settings: FocalBrowserSettings) {
        prefs.edit()
            .putString(KEY_SEARCH_ENGINE, settings.searchEngine.id)
            .putString(KEY_CUSTOM_SEARCH_TEMPLATE, settings.customSearchTemplate.trim())
            .putBoolean(KEY_GLOBAL_PRIVACY_CONTROL, settings.globalPrivacyControlEnabled)
            .putBoolean(KEY_BIOMETRIC_PRIVATE_LOCK, settings.biometricPrivateLockEnabled)
            .putBoolean(KEY_FULL_HIDE_BOTTOM_BAR_ON_SCROLL, settings.fullHideBottomBarOnScroll)
            .putBoolean(KEY_AUTO_CHECK_UPDATES, settings.autoCheckUpdatesEnabled)
            .putString(KEY_EXTERNAL_APP_LINKS_MODE, settings.externalAppLinksMode.id)
            .putBoolean(KEY_DE_AMP_ENABLED, settings.deAmpEnabled)
            .putBoolean(KEY_PASSKEYS_ENABLED, settings.passkeysEnabled)
            .putBoolean(KEY_BLOCK_COOKIE_BANNERS, settings.blockCookieBanners)
            .putBoolean(KEY_AUTO_UPDATE_FILTER_LISTS, settings.autoUpdateFilterListsEnabled)
            .putBoolean(KEY_HTTPS_FIRST, settings.httpsFirstEnabled)
            .putString(KEY_TAB_SWITCHER_VIEW_MODE, settings.tabSwitcherViewMode.id)
            .putBoolean(KEY_SEARCH_SUGGESTIONS, settings.searchSuggestionsEnabled)
            .putBoolean(KEY_HIDE_AI_ANSWERS, settings.hideAiSearchAnswers)
            .putBoolean(KEY_QUICK_WINDOW, settings.quickWindowForExternalLinks)
            .putBoolean(KEY_AUTO_PIP, settings.autoPictureInPicture)
            .putString(KEY_PAGE_MENU_ORDER, settings.pageMenuLayout.encodeOrder())
            .putString(KEY_PAGE_MENU_HIDDEN, settings.pageMenuLayout.encodeHidden())
            .putBoolean(KEY_ASK_BEFORE_SAVING, settings.askBeforeSaving)
            .putBoolean(KEY_AI_FILE_NAMES, settings.aiFileNames)
            .putString(KEY_DOWNLOAD_FOLDER, settings.downloadFolderUri)
            .putBoolean(KEY_ZOOM_ON_EVERY_PAGE, settings.zoomOnEveryPage)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "focal_browser_settings"
        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_CUSTOM_SEARCH_TEMPLATE = "custom_search_template"
        private const val KEY_GLOBAL_PRIVACY_CONTROL = "global_privacy_control_enabled"
        private const val KEY_BIOMETRIC_PRIVATE_LOCK = "biometric_private_lock_enabled"
        private const val KEY_FULL_HIDE_BOTTOM_BAR_ON_SCROLL = "full_hide_bottom_bar_on_scroll"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates_enabled"
        private const val KEY_EXTERNAL_APP_LINKS_MODE = "external_app_links_mode"
        private const val KEY_DE_AMP_ENABLED = "de_amp_enabled"
        private const val KEY_PASSKEYS_ENABLED = "passkeys_enabled"
        private const val KEY_BLOCK_COOKIE_BANNERS = "block_cookie_banners_enabled"
        private const val KEY_AUTO_UPDATE_FILTER_LISTS = "auto_update_filter_lists_enabled"
        private const val KEY_HTTPS_FIRST = "https_first_enabled"
        private const val KEY_TAB_SWITCHER_VIEW_MODE = "tab_switcher_view_mode"
        private const val KEY_SEARCH_SUGGESTIONS = "search_suggestions_enabled"
        private const val KEY_HIDE_AI_ANSWERS = "hide_ai_search_answers"
        private const val KEY_QUICK_WINDOW = "quick_window_for_external_links"
        private const val KEY_AUTO_PIP = "auto_picture_in_picture"
        private const val KEY_PAGE_MENU_ORDER = "page_menu_order"
        private const val KEY_PAGE_MENU_HIDDEN = "page_menu_hidden"
        private const val KEY_ASK_BEFORE_SAVING = "ask_before_saving"
        private const val KEY_AI_FILE_NAMES = "ai_file_names"
        private const val KEY_DOWNLOAD_FOLDER = "download_folder_uri"
        private const val KEY_ZOOM_ON_EVERY_PAGE = "zoom_on_every_page"
    }
}
