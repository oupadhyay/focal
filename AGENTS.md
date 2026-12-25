# Focal — Agent Working Guide

Operational invariants, owner product preferences, and CI/release guardrails for `oupadhyay/focal`.
Read this alongside `TODO.md` and recent specs in `docs/plans/` rather than relying on assumptions.

## Current Baseline (`main`)
- **Latest published release:** `v0.4.4` (`gradle.properties` is the single source of truth for `focal.versionName`; `versionCode = 100 + git rev-list --count HEAD` in `app/build.gradle.kts`).
- **Key recent milestones already shipped:**
  - `v0.2.7`–`v0.2.9`: Minimal Android Custom Tabs (`FocalIntentRouterActivity` → `FocalCustomTabActivity`), HTTPS-First mode, RAM-scaled live WebView LRU (no tab reloads on switch), external intent burst dedup (`ORN-758`).
  - `v0.3.0`: Persistent `OriginOverrideRepository` + Room `v6 → v7` (`MIGRATION_6_7`), per-site `Auto / Light / Dark` web theme (`SiteThemeMode`), Reader Mode semantic blocks + display typography, Tab Switcher `Stack / Grid / List` views + animated Concept 2 header.
  - `v0.3.1`: Adaptive Material You / Light / Dark native `RemoteViews` widgets (4×1 `FocalQuickLaunchWidget` + 4×2 `FocalPinnedSitesWidget`) and 6 pure-vector alternate app icons with upgrade-safe `.BrowserActivity` / `.MainActivity` `<activity-alias>` switching.
  - `v0.3.2`: Per-site Light/Dark theme applied at document start (`FocalDarkReaderEngine.buildDocumentStartScript`, no white flash on reload; `onPageCommitVisible` injection stays as the fallback) and widget layouts without empty space (single-pill 4×1, equal-width pinned tiles on 4×2).
  - `v0.3.3`: Fullscreen video, real `window.open()` tabs, HTTP sign-in and Smoked Glass page dialogs, back/forward page cache, tab search, opt-in search suggestions, Reader Listen and Markdown copy, Quick Window, Hide AI Answers, and downloads from links opened by other apps. List and test results: `docs/plans/2026-12-22-browser-essentials.md`.
  - `v0.4.0`: Snoozed tabs, automatic picture-in-picture, settings search, page menu customization, support for the private signing key (switch still off), and 12 fixes from a 145-site bug hunt. List and test results: `docs/plans/2026-12-23-v0.4.0-reliability-and-features.md`.
  - `v0.4.1`: First release signed with the private key. No app changes.
  - `v0.4.2` (never published alone, part of the `v0.4.3` release): Save File sheet (name and folder before saving), Rename in Downloads, a Downloads settings page, and opt-in AI file names. Fixes: every tab switch built the whole screen twice, and taps on an empty tab group reached the page behind it.
  - `v0.4.3`: Web apps. Add to Home Screen reads the site's manifest and can open it in its own window (`FocalWebAppActivity`). Links opened from other apps in a Custom Tab or the Quick Window now support uploads, camera and location, and reload when the connection returns.
  - `v0.4.4`: Zoom on Every Page (`Settings → Appearance`, off by default) and Paste and Search / Paste and Go on a long press of the address pill. After a page is laid out with zoom blocked, WebView keeps the old limits until the layout width changes; `FOCAL_ZOOM_ON_EVERY_PAGE_JS` handles that.

## Owner Product Preferences & Deferred Scope
- **Visual identity:** Achromatic Optical Smoked Glass. Do **not** add site-color chrome tinting (per-site web theming is strictly `Auto / Light / Dark`).
- **Tab Switcher header (Concept 2):** Keep right-side controls as compact icon-only state indicators (not permanent text pills). Tapping toggles immediately and animates an expanding spring label that auto-collapses; enforce single-pill mutual exclusion and keep `Tidied` / `Devices` in a zero-height contextual sub-row when empty.
- **Reader Mode & Fonts:** Maintain distinct typographic hierarchy (display headings vs body prose, ruled blockquotes, hanging lists). Editorial Fonts toggle already exists — do not add extra web font packs.
- **Native Widgets:** Pure Android `RemoteViews` + XML resources only. Do **not** add `androidx.glance` or perform network I/O during widget updates.
- **Intentionally held off (do not build unless explicitly un-held):**
  - Multi-device Sync + Desktop Bridge (`FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED` stays off; keep sync relay & extension tests green).
  - Bookmarks HTML/JSON import & export or extra bookmark features.
- **Rejected by the owner (do not propose again):** pinned tabs (not useful) and full-text search of visited pages (too privacy invasive).
- **Repo hygiene:** Preserve `TODO.md` and unrelated comments/docstrings verbatim unless asked.

## Non-Negotiable Architecture Invariants & Landmines
1. **Cold-Start Frame-1 Isolation:**
   - `app/src/main/kotlin/app/focal/BrowserActivity.kt` must remain **100% free** of `androidx.compose.*`, `kotlinx.coroutines.*`, `androidx.room.*`, `app.focal.database.*`, and `app.focal.design.*` imports.
   - `FocalInstantLaunchShellView` must stay decoupled from `:core:designsystem`.
   - `FocalApplication.onCreate()` must perform zero blocking work (async `getSharedPreferences` pre-warms only).
   - Widget providers must **never** call `FocalApplication.ensureInteractiveServicesStarted()`.
   - Keep `app/src/main/baseline-prof.txt` and `app/src/main/baselineProfiles/startup-prof.txt` synced if startup classes change.
2. **Launcher Icon Aliases & Custom Tabs Task Affinity:**
   - Concrete single-activity host is `.BrowserActivity` (`singleTask`). Launcher entry points are 6 `<activity-alias>` entries targeting `.BrowserActivity` (`.MainActivity` enabled by default so upgrading users keep home-screen icons). Every alias must declare **both** `android:icon` and `android:roundIcon` plus `@xml/shortcuts`.
   - `FocalAppIconManager` must always enable the target alias **before** disabling the remaining 5 (`PackageManager.DONT_KILL_APP`) so Android never sees zero `LAUNCHER` entries.
   - **Never** move `http`/`https` `ACTION_VIEW` filters off `.FocalIntentRouterActivity` (`Theme.NoDisplay`, `standard`) onto `singleTask` `.BrowserActivity`, or Android Custom Tabs will break caller task affinity.
3. **Private Aperture (`◎`) & `clearBrowsingData()` Isolation:**
   - Private tabs and per-site overrides are strictly RAM-only (`PrivateOriginOverrideStore`): zero Room `origin_overrides` reads/writes, zero `FaviconCache` or `TabThumbnailDiskCache` disk writes.
   - `BrowserSessionViewModel.clearBrowsingData()` must continue to preserve `origin_overrides`, `spaces`, and `bookmarks`.
4. **Cleartext HTTP Compatibility:**
   - `android:usesCleartextTraffic="true"` in `AndroidManifest.xml` is intentional so non-HSTS `http://` → `https://` redirects (e.g., `http://openrouter.ai/universe`), localhost/LAN pages, and captive portals do not fail with `ERR_CLEARTEXT_NOT_PERMITTED`. Default HTTPS upgrades are enforced in code via HTTPS-First mode.
5. **SQLite, Compose, & Robolectric Pitfalls:**
   - **SQLite 3.28 compatibility:** Never use `ALTER TABLE ... DROP COLUMN` in Room migrations; use table-rebuild migrations (see `MIGRATION_6_7`).
   - **Bookmark quick-search pin determinism:** Keep `ORDER BY sortOrder ASC, rowid ASC` on `BookmarkDao.observeQuickSearchPins` / `getQuickSearchPinsOnce` (preserves index scan and seeded `[IMDb, GitHub, HN, Wikipedia, Android]` order expected by `FocalEmulatorVerificationTest`).
   - **Robolectric Room teardown race:** Always touch `db.openHelper.writableDatabase` *before* constructing `BrowserSessionViewModel`. In `@After` / `finally`, cancel `viewModelScope`, poll `Job.isCompleted` while pumping `ShadowLooper.idleMainLooper()`, then call `db.close()` — otherwise in-flight Room `TransactionExecutor` calls leak `UncaughtExceptionsBeforeTest` into subsequent Compose tests.
   - **Compose modal scrims:** Render backdrop dismiss scrims as a **sibling `Box`** behind `SmokedGlassBox` (never wrap `SmokedGlassBox` inside a `.clickable()` parent `Box`, whose `mergeDescendants = true` swallows non-clickable descendant `testTag`s).
   - **Pure-JVM `:core:designsystem` tests:** `:core:designsystem` runs pure JUnit without Robolectric; avoid eager top-level Android `Paint`/`Path`/`Color` static `<clinit>` fields on classes invoked by pure-JVM tests.
   - **Values that change must not go into `compositionLocalOf`:** Provide a `State` and write it in a `SideEffect`, as `FocalTheme` does. Otherwise Compose can keep closed tabs and their WebViews in memory (`FocalThemeRetentionTest`).
   - **Never use `key(sessionId) { … }` for its value** (`val x = key(id) { flow.collectAsState().value }`). On a tab switch Compose then builds everything after that line twice, and the copy's effects can take downloads and other events. Use `collectForSelectedTab()` or `remember(sessionId)` (`switchingTabs_buildsTheScreenOnce`). `key` around emitted UI is fine.
6. **Page Prompts, Downloads & Page Cache:**
   - Blocking page prompts (dialogs, HTTP sign-in) go through `EngineSessionUiHost` and `PagePromptQueue`, never through `EngineSession.events`. Every prompt must be answered exactly once, or the page freezes.
   - Hosts collect downloads from `EngineSession.downloadRequests`. `events` has no replay and drops anything sent before the host collects.
   - Every download goes through `DownloadPlanner` (settings, optional AI name, Save File sheet). A rename never changes the file type. AI names are off by default, never run in private tabs, and send only the file name, type, site, page title and link text.
   - `FocalWebAppActivity` extends `FocalCustomTabActivity`, so a change there affects Custom Tabs, the Quick Window and web apps. Keep it `exported="false"`, `documentLaunchMode="intoExisting"` and `taskAffinity=""`: one window for each start address.
   - Android drops the extras of a web app window when it starts again after an update. Read its name and scope through `FocalWebAppActivity.readWebApp()`, which falls back to the pinned shortcut. Keep the shortcut ids `app:<start address>` and `page:<address>`.
   - The strip behind the status icons of a web app is only dark or light. It never takes the site's `theme_color`.
   - The back/forward page cache is on only for the visible regular tab. Never enable it for private tabs.
   - Search Suggestions stay opt-in and never run in private tabs. Private Reader Listen uses on-device voices only.
   - Keep `android:taskAffinity=""` on `.FocalIntentRouterActivity`. Without it, Back from a Quick Window returns to Focal instead of the calling app.
   - Every `WebChromeClient` must return `DefaultVideoPoster.provide()`. WebView's own default can block all page loads in the app.
   - Raise `NativeAdblockController.ENGINE_CACHE_VERSION` when built-in filter rules change. Never add a built-in hiding rule that is broader than EasyList: check it on real sites first.
7. **Snoozed Tabs, Page Menu & Settings Search:**
   - A snoozed tab is a `tab_metadata` row with `isArchived = 1` and `snoozedUntilEpochMs` set (Room v8). Queries and deletes for tidied tabs must exclude it. Private tabs cannot be snoozed.
   - In the `pendingLaunchMode` effect, call `onLaunchModeConsumed()` after any suspending work. It restarts the effect and cancels what is still running.
   - `PageMenuLayout` decides page menu order. Add new `PageMenuAction` entries at the end of their card, keep their `id` forever, and keep Settings visible without scrolling at Pixel 6 size.
   - Each `SettingsSearchIndex` title must equal its row title. `SettingsSearchAndPageMenuLayoutComposeTest` checks every entry.
8. **Release Signing:**
   - `app/focal-dev.keystore` is public. The private release key is never in the repo; `focal.signWithReleaseKey` turns it on for CI (`scripts/sign-release.sh`, publish job only). It is `true` since `v0.4.1` and must stay `true`: installed copies refuse a dev-signed APK. Read "Release Signing Key" in `SECURITY.md`.
   - Local builds are dev-signed, so they cannot install over a published release. On the owner's phone, test with a different `applicationId` and never uninstall `app.focal`.
   - `FocalReleaseUpdater.getArchivePackageInfo` needs `GET_SIGNATURES` before Android 13. Without it, Android 10 finds no certificates and refuses every update.

## Local Verification, CI & Release Guardrails
- **Canonical local verification gate** (zero compiler warnings tolerated; `:app:assembleRelease` requires Rust `cargo-ndk` + Android NDK and is built in CI):
  ```bash
  gradle testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:compileReleaseKotlin :app:processReleaseMainManifest --console=plain
  ```
  *(If `gradle` is not on PATH locally, use the repo's matching Gradle 8.11.1+ installation; note there is no checked-in `./gradlew`.)*
- **CI Pipeline (`.github/workflows/ci.yml`):**
  - 4 jobs on push to `main`: `android-and-rust` (Rust `cargo test` + `cargo-ndk` JNI + unit tests + debug & R8 release APKs), `desktop-extension-and-relay`, `android-emulator-smoke` (KVM API 34 Pixel 6 emulator running `FocalEmulatorVerificationTest` plus debug → R8 in-place upgrade checks on `app.focal/.MainActivity` and explicit `ACTION_VIEW` on `app.focal/.BrowserActivity`), and `publish-release`.
- **CRITICAL — Prevent Release Asset Clobbering on `main`:**
  - Every push to `main` (without `[skip ci]`) runs `publish-release`, which executes `gh release upload v<focal.versionName> ... --clobber` if that tag already exists.
  - **Rules:**
    1. Docs-only commits pushed directly to `main` **must include `[skip ci]`** in the commit message.
    2. To run KVM API 34 emulator CI before cutting a release, push a **feature branch and open a PR** (`publish-release` only triggers on `refs/heads/main`).
    3. To ship a release, bump `focal.versionName` in `gradle.properties`, commit `Release vX.Y.Z: ...`, push `main`, and let CI create the tag and GitHub Release — never pre-create git tags or draft releases manually.
    4. Staging hygiene: always stage explicit paths (`git add <paths>`) rather than `git add -A` so local untracked scratch/agent state is never committed.
