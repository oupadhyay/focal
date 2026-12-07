package app.focal

/**
 * Compile-time product feature gates for Focal runtime surfaces.
 *
 * Keeping disabled surfaces behind a single flag preserves core modules and unit tests cleanly
 * while preventing live UI entry points or background network sockets from activating until ready.
 */
internal object FocalFeatureFlags {
    /**
     * Cloudflare Worker E2EE Sync Relay (`sync-relay/` & `desktop-extension/`) is deferred past
     * v0.2.0 (see `TODO.md`). When `false`, Focal never opens relay WebSockets and hides Sync UI
     * entry points in Settings, Bookmarks, Tab Switcher, Page Menu, and Sidebar.
     */
    const val CLOUD_SYNC_RELAY_ENABLED: Boolean = false
}
