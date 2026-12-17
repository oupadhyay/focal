# Core Android Browser Features — Design

**Date:** 2026-12-16  
**Baseline:** Focal `v0.2.4` (`77581f3`)  
**Status:** Approved to proceed (phased v1 scope)

## Goal

Complete the three core Android browser items in `TODO.md` without regressing Focal's cold-launch speed (`TTID`), APK footprint, or privacy guarantees:

1. **Phase 1 (`v0.2.5`) — Automatic Background Adblock Filter-List Updates** (+ `EasyList Cookie` default-on migration).
2. **Phase 2 (`v0.2.6`) — Bookmarks Import & Export** (Netscape HTML + Focal JSON in `BookmarksSheet`).
3. **Phase 3 (`v0.2.7`) — Minimal Android Custom Tabs (`CustomTabsService`)**.

Shipping in three phased releases isolates risk from smallest/most self-contained to largest, avoids bundling a manifest/intent-filter change with filter-list or bookmark changes, and gives each release an independent CI + KVM emulator check.

---

## Phase 1 (`v0.2.5`): Automatic Background Adblock Filter-List Updates

### Architecture & Reuse
- **No parallel engine compilation path needed.** `NativeAdblockController.reloadAndPersistCustomRules` already acquires `cacheBootstrapMutex`, calls `RustAdblockBridge.ensureLibraryLoaded()`, lazily creates the native handle if headless, compiles rules into the live engine, writes the versioned `.dat` file atomically (`Files.move` with `ATOMIC_MOVE` and `REPLACE_EXISTING` fallback), increments `filterRulesGeneration`, and clears `allowDecisionCache`.
- **No duplicate concurrency layer.** `AdblockFilterListManager` already guards reads/writes with `mutex` and writes per-list `.txt` files atomically via `.tmp`.
- Because `WorkManager` runs `AdblockFilterListUpdateWorker` inside the application process, the worker invokes `(applicationContext as FocalApplication).adblockFilterListManager.refreshEnabledLists()`. On a headless wakeup, `FocalApplication.onCreate()` only pre-warms SharedPreferences asynchronously and never calls `ensureInteractiveServicesStarted()`, so WebView, Room, and sync are untouched.

### Components & Data Flow
1. **`AdblockFilterListManager` (`core/adblock-rust`)**:
   - **Skip redundant recompiles:** Inside `refreshEnabledLists()`, track whether any enabled list body actually changed on disk (either `Content` with differing UTF-8 bytes or a previously missing file). When `changedCount == 0`, no prior compile failed, and `NativeAdblockController.resolveVersionedCacheFile(datCacheFile)` already exists and is non-empty, skip calling `recompileEnabledCachedListsLocked()` and return `engineReloaded = false`. Headless `304 Not Modified` wakeups therefore avoid loading `libfocal_adblock.so` or rebuilding `.dat`.
   - **`EasyList Cookie` default-on + one-time migration:** Flip `easylist_cookie` in `DEFAULT_BUILT_IN_LISTS` to `isEnabled = true`. For existing installs with persisted `lists_v1`, gate a one-time migration behind `migrated_easylist_cookie_default_v1` in `focal_adblock_filter_lists`: if not yet migrated and the persisted `easylist_cookie` entry is disabled and was never previously fetched (`ruleCount == 0 && lastUpdatedEpochMs == 0L && etag == null`), enable it and persist both the updated entries and the migration flag immediately. Fresh installs and `persistEntries()` also stamp `migrated_easylist_cookie_default_v1 = true` so an explicit user opt-out is always preserved.
   - **Preserve deferred `SharedPreferences` hydration:** Constructor remains free of synchronous disk I/O.
2. **`FocalBrowserSettings` & `FocalSettingsStore` (`core/designsystem`)**:
   - Add `val autoUpdateFilterListsEnabled: Boolean = true`, persisted under `auto_update_filter_lists_enabled` in `focal_browser_settings`.
3. **`AdblockFilterListUpdateWorker` (`app`)**:
   - Mirrors `AutoArchiveTabsWorker` (`CoroutineWorker`).
   - Unique work name: `focal_adblock_filter_lists_auto_update_v1`.
   - Schedule: `24` hours repeat, `4` hours flex, `15` minutes initial delay (so a fresh install or newly enabled toggle refreshes promptly on unmetered Wi-Fi without running synchronously during launch), `ExistingPeriodicWorkPolicy.KEEP` (avoids churning WorkManager SQLite or resetting cadence on every launch), exponential backoff (`30` minutes base).
   - Constraints: `NetworkType.UNMETERED` + `setRequiresBatteryNotLow(true)`. Intentionally omits `setRequiresDeviceIdle(true)` so daily-driver phones actually refresh within ~24h.
   - Execution (`doWork()`): re-reads `FocalSettingsStore.read().autoUpdateFilterListsEnabled` (returns `Result.success()` if disabled); ensures filter-list state is loaded and skips refresh if no list is enabled; calls `refreshEnabledLists()`; returns `Result.retry()` only when `failedCount > 0 && updatedCount == 0 && runAttemptCount < MAX_RETRY_ATTEMPTS` (3), otherwise `Result.success()` (partial success is persisted and retried next day, preventing retry loops on a dead custom URL).
4. **Scheduling & Settings UI (`app`, `feature/reader`)**:
   - `FocalApplication.ensureInteractiveServicesStarted`: inside the existing `delay(10_000L)` WorkManager coroutine (zero cold-start impact), read `FocalSettingsStore(this@FocalApplication).read().autoUpdateFilterListsEnabled` and call `AdblockFilterListUpdateWorker.syncSchedule(this@FocalApplication, enabled)`.
   - `AdblockFiltersSubPage`: add a `FocalToggleRow` (`Auto-Update Filter Lists`, subtitle `Daily refresh over Wi-Fi when battery isn't low`, icon `FocalGlyphs.Reload`, testTag `settings_auto_update_filters_toggle`) inside the `Link Cleaning & Filter Engine` card.
   - `FocalComposeHost`: when `updateBrowserSettings` changes `autoUpdateFilterListsEnabled`, call `AdblockFilterListUpdateWorker.syncSchedule(context, updated.autoUpdateFilterListsEnabled)` on `Dispatchers.IO` (never on Frame 1). Also display `"All lists up to date (N rules)"` when manual refresh returns `totalRulesCompiled > 0 && !engineReloaded`.
5. **Documentation (`PRIVACY.md`, `TODO.md`)**:
   - Update `PRIVACY.md` row for community adblock filter lists (and `SharedPreferences` / `Last Updated`) to document the optional daily unmetered Wi-Fi background refresh, `If-None-Match` ETags, zero per-site data, the `secure.fanboy.co.nz` / `ublockorigin.github.io` hosts, and the settings opt-out toggle.
   - Check off the adblock filter-list auto-update item in `TODO.md`.

### Testing (TDD)
- `AmpAndFilterListTest` (`core/adblock-rust`): update default-enabled assertions for `EasyList Cookie`; add tests for one-time migration on legacy persisted prefs (never-fetched disabled -> enabled, previously fetched disabled -> stays disabled, subsequent manual disable stays disabled, fresh-install immediate disable stays disabled); add tests verifying `refreshEnabledLists()` skips `onCompileRules` on all-`304` and identical-body `200` when `.dat` exists, and still compiles when `.dat` is missing or a list changed.
- `FocalSettingsStoreTest` (`core/designsystem`): verify `autoUpdateFilterListsEnabled` defaults to `true` and round-trips `false`.
- `AdblockFilterListUpdateWorkerTest` (`app`, Robolectric): verify work request interval/flex/constraints (`UNMETERED`, `batteryNotLow`, `!deviceIdle`, `KEEP`), `executeRefresh` behavior (disabled no-op, zero enabled lists no-op, full failure retries up to cap then succeeds, partial success returns success), and `syncSchedule` enqueue/cancel via `WorkManager`.
- `FocalWaveNextComposeTest` (`app`, Robolectric Compose): verify `settings_auto_update_filters_toggle` toggles `autoUpdateFilterListsEnabled`.

---

## Phase 2 (`v0.2.6`): Bookmarks Import & Export

- Pure-JVM `BookmarkPortabilityCodec` in `:feature:spaces` (explicit `implementation(libs.kotlinx.serialization.json)` plus `testImplementation(libs.junit)`).
- **Formats (v1):** Netscape Bookmark HTML (`<!DOCTYPE NETSCAPE-Bookmark-file-1>`) and Focal JSON v1 (`Json.parseToJsonElement` / `buildJsonObject`, no `@Serializable` codegen or R8 keep rules). Firefox/Chromium proprietary JSON backups deferred until requested.
- **Safety & limits:** 10 MiB input cap, 20,000 items cap, depth 32 traversal cap, `http://` and `https://` URLs only, HTML entity decode/escape.
- **Folder flattening (v1):** Flatten nested imported folder paths to single-level folder titles joined by `" / "` (e.g., `Toolbar / Dev`), reusing matching folders in the target Space and skipping duplicate normalized URLs. Avoids nested-folder UI churn and requires no DAO/schema changes (`BookmarkDao.deleteBookmark` already deletes a folder and its direct children).
- **UI:** `Import / Export` pill in `BookmarksSheet` header opening a compact inline card with SAF `OpenDocument` (`Import File…`) and `CreateDocument` (`Export HTML` → `focal-bookmarks-YYYYMMDD.html`, `Export JSON` → `focal-bookmarks-YYYYMMDD.json`), plus status summary.

---

## Phase 3 (`v0.2.7`): Minimal Android Custom Tabs

- Add `androidx.browser:browser:1.9.0` to `gradle/libs.versions.toml` and `:app`.
- **Correction from earlier review draft (task affinity / `singleTask`):** `MainActivity` declares `android:launchMode="singleTask"`. Keeping `ACTION_VIEW` `http`/`https` intent filters directly on `MainActivity` would pull Custom Tabs launches into Focal's existing task instead of the calling app's task, breaking Back-to-caller, OAuth return flows, and Recents. Therefore:
  - Keep `ACTION_MAIN` / `CATEGORY_LAUNCHER`, `CATEGORY_APP_BROWSER`, `ACTION_SEND`, and `focal-pair://` directly on `MainActivity` (**zero** extra hop on launcher cold start).
  - Move `ACTION_VIEW` `http`/`https` (including `mimeType="*/*"`) filters to a lightweight, non-Compose `FocalIntentRouterActivity` (`standard` launch mode, `android:theme="@android:style/Theme.NoDisplay"`, `excludeFromRecents="true"`). In `onCreate()` (calling `finish()` unconditionally in `finally`), if the intent carries `CustomTabsIntent.EXTRA_SESSION` and an `http`/`https` URL, start `FocalCustomTabActivity` inside the caller's task; otherwise forward to `MainActivity` with `FLAG_ACTIVITY_NEW_TASK`.
  - Update `FocalEmulatorVerificationTest` `ACTION_VIEW` resolution assertion to match `FocalIntentRouterActivity`.
- `FocalCustomTabsService`: exported service with `android.support.customtabs.action.CustomTabsService` intent filter; `warmup()` warms the engine and `mayLaunchUrl()` prefetches `https://` URLs only when no private session is active and the device is not low-memory.
- `FocalCustomTabActivity` (minimal v1): single regular `EngineSession` (shared cookies, adblock, GPC, De-AMP, passkeys, Cookie Banner Shield; no Room tab entry), top Smoked Glass bar (`×` close, lock + title/domain + progress bar, Share, Open in Focal), system Back wired to `goBack()` before `finish()`. Caller-supplied action buttons, custom menu items, toolbar tinting, navigation callbacks, and partial-height sheets are deferred beyond v1.
