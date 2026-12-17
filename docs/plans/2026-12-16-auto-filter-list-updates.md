# Automatic Background Adblock Filter-List Updates Implementation Plan

> **For Claude:** Follow TDD strictly (failing test first, watch fail, minimal implementation, watch pass). Keep `Application.onCreate()` and Frame 1 free of WorkManager and SharedPreferences disk I/O.

**Goal:** Add daily unmetered/battery-safe background refresh for enabled adblock filter lists, skip redundant `.dat` recompiles when lists are unchanged, enable `EasyList Cookie` by default with a one-time migration for existing installs, and expose an opt-out toggle in settings.

**Architecture:** Reuse `FocalApplication.adblockFilterListManager` (which already serializes access with a `Mutex` and delegates atomic `.dat` compilation + live engine reload to `NativeAdblockController.reloadAndPersistCustomRules`). Schedule a `CoroutineWorker` (`AdblockFilterListUpdateWorker`) via `WorkManager` inside `FocalApplication`'s existing 10-second deferred startup block and sync it on `Dispatchers.IO` whenever the user toggles `autoUpdateFilterListsEnabled`.

**Tech Stack:** Kotlin 2.1.10, Jetpack Compose, AndroidX WorkManager 2.10.0, JUnit 4, Robolectric 4.14.1, `kotlinx-coroutines-test`.

---

### Task 1: `AdblockFilterListManager` — `EasyList Cookie` default-on migration & skip-recompile optimization

**Files:**
- Modify: `core/adblock-rust/src/test/kotlin/app/focal/adblock/AmpAndFilterListTest.kt`
- Modify: `core/adblock-rust/src/main/kotlin/app/focal/adblock/AdblockFilterListManager.kt`

**Steps:**
1. Update/add unit tests in `AmpAndFilterListTest.kt`:
   - `DEFAULT_BUILT_IN_LISTS` has 4 enabled built-in lists including `easylist_cookie`.
   - `filterListManager_validatesUrlsDownloadsCompilesAndRemovesCustomLists` handles `fanboy-cookiemonster.txt` explicitly (4 updated, 1 failed, 5 rules).
   - `filterListManager_skipsRecompileWhenAllEnabledListsNotModifiedOrUnchangedAndDatExists`: returns `NotModified` (and identical-body `200` without ETag) when the versioned `.dat` file is non-empty -> `onCompileRules` not invoked and `engineReloaded == false`; when `.dat` is deleted or content changes or prior compile returned `false` -> `onCompileRules` IS invoked.
   - `filterListManager_migratesLegacyDisabledEasyListCookieOnceWithoutOverridingOptOut`:
     - Legacy `lists_v1` with `easylist_cookie` disabled & never fetched (`ruleCount=0, lastUpdatedEpochMs=0, etag=""`) -> migrated to enabled, persisted, flag set; subsequent `setListEnabled("easylist_cookie", false)` persists across reloads.
     - Legacy `lists_v1` with `easylist_cookie` disabled & previously fetched (`ruleCount=100, lastUpdatedEpochMs=1000, etag="e1"`) -> stays disabled, flag set.
     - Fresh install with empty prefs where user immediately calls `setListEnabled("easylist_cookie", false)` -> stays disabled across reloads.
2. Run `gradle :core:adblock-rust:testDebugUnitTest --console=plain` and confirm the new/updated tests fail.
3. Implement minimal changes in `AdblockFilterListManager.kt`:
   - Set `easylist_cookie` `isEnabled = true` in `DEFAULT_BUILT_IN_LISTS`.
   - Add `KEY_MIGRATED_EASYLIST_COOKIE_DEFAULT_V1 = "migrated_easylist_cookie_default_v1"` and `KEY_PENDING_RECOMPILE = "pending_recompile_v1"`.
   - Apply one-time migration in `loadPersistedState` when `raw` is non-blank and flag is false; write `lists_v1` + flag immediately. Always write flag `true` in `persistEntries`.
   - Track `contentChanged` per enabled entry in `refreshEnabledLists()` (only compare bytes when `bodyFile.isFile && bodyFile.length() == newBytes.size.toLong()`).
   - Skip `recompileEnabledCachedListsLocked` when `!anyContentChanged && !pendingRecompile && resolvedDat.isFile && resolvedDat.length() > 0L`. Persist `pendingRecompile = !reloaded` after `recompileEnabledCachedListsLocked` in `setListEnabled`, `removeCustomList`, and `refreshEnabledLists`.
4. Run `gradle :core:adblock-rust:testDebugUnitTest --console=plain` and verify all pass.

---

### Task 2: `FocalBrowserSettings` & `FocalSettingsStore` — `autoUpdateFilterListsEnabled`

**Files:**
- Modify: `core/designsystem/src/test/kotlin/app/focal/design/FocalSettingsStoreTest.kt`
- Modify: `core/designsystem/src/main/kotlin/app/focal/design/FocalSettingsStore.kt`

**Steps:**
1. Extend `FocalSettingsStoreTest` to assert `FocalBrowserSettings().autoUpdateFilterListsEnabled == true` and round-trip `false`.
2. Run `gradle :core:designsystem:testDebugUnitTest --console=plain` and confirm compile/test failure.
3. Add `val autoUpdateFilterListsEnabled: Boolean = true` to `FocalBrowserSettings` and persist under `KEY_AUTO_UPDATE_FILTER_LISTS = "auto_update_filter_lists_enabled"` in `FocalSettingsStore`.
4. Re-run `gradle :core:designsystem:testDebugUnitTest --console=plain` and verify pass.

---

### Task 3: `AdblockFilterListUpdateWorker` & scheduling

**Files:**
- Create: `app/src/test/kotlin/app/focal/AdblockFilterListUpdateWorkerTest.kt`
- Create: `app/src/main/kotlin/app/focal/AdblockFilterListUpdateWorker.kt`
- Modify: `app/src/main/kotlin/app/focal/FocalApplication.kt`

**Steps:**
1. Write `AdblockFilterListUpdateWorkerTest` (Robolectric, initialized `WorkManager` with inline `Executor { it.run() }`):
   - `buildWorkRequest()` has `24h` repeat, `4h` flex, `15m` initial delay, `NetworkType.UNMETERED`, `requiresBatteryNotLow() == true`, `requiresDeviceIdle() == false`.
   - `executeRefresh(...)` skips when `autoUpdateEnabled == false` -> `Result.success()`.
   - `executeRefresh(...)` skips when `enabledListCount == 0` -> `Result.success()`.
   - `executeRefresh(...)` returns `Result.retry()` when `failedCount > 0 && updatedCount == 0 && runAttemptCount < MAX_RETRY_ATTEMPTS`, and `Result.success()` once `runAttemptCount >= MAX_RETRY_ATTEMPTS`.
   - `executeRefresh(...)` returns `Result.success()` on partial success (`updatedCount > 0 && failedCount > 0`) or full success.
   - `syncSchedule(context, true)` enqueues unique periodic work (`ENQUEUED`) and `syncSchedule(context, false)` cancels it (`CANCELLED` / empty).
2. Run `gradle :app:testDebugUnitTest --tests "app.focal.AdblockFilterListUpdateWorkerTest" --console=plain` and confirm failure.
3. Implement `AdblockFilterListUpdateWorker` mirroring `AutoArchiveTabsWorker`, using `ExistingPeriodicWorkPolicy.KEEP`, exponential backoff (30 min), and delegating to `(applicationContext as FocalApplication).adblockFilterListManager`.
4. Wire `AdblockFilterListUpdateWorker.syncSchedule(this@FocalApplication, FocalSettingsStore(this@FocalApplication).read().autoUpdateFilterListsEnabled)` inside `FocalApplication.ensureInteractiveServicesStarted`'s existing `delay(10_000L)` coroutine.
5. Re-run `AdblockFilterListUpdateWorkerTest` and verify pass.

---

### Task 4: Settings UI & `FocalComposeHost` wiring

**Files:**
- Modify: `app/src/test/kotlin/app/focal/FocalWaveNextComposeTest.kt`
- Modify: `feature/reader/src/main/kotlin/app/focal/feature/reader/AdblockFiltersSubPage.kt`
- Modify: `app/src/main/kotlin/app/focal/FocalComposeHost.kt`

**Steps:**
1. Extend `globalSettings_adblockFiltersAndPasskeysDiagnostics_wireAllActions` in `FocalWaveNextComposeTest.kt` to verify `settings_auto_update_filters_toggle` flips `autoUpdateFilterListsEnabled` from `true` to `false`.
2. Run that test and confirm failure.
3. Add `FocalToggleRow` (`Auto-Update Filter Lists`, subtitle `Daily refresh over Wi-Fi when battery isn't low`, `FocalGlyphs.Reload`, testTag `settings_auto_update_filters_toggle`) to `AdblockFiltersSubPage.kt`.
4. Update `FocalComposeHost.kt`:
   - In `updateBrowserSettings`, sync `AdblockFilterListUpdateWorker.syncSchedule(context, updated.autoUpdateFilterListsEnabled)` on `Dispatchers.IO` only when the flag changed.
   - In `onRefreshFilterLists`, show `"All lists up to date (N rules)"` when `summary.totalRulesCompiled > 0 && !summary.engineReloaded`.
5. Update `PRIVACY.md` (network manifest row, SharedPreferences, Last Updated) and `TODO.md` (check off auto filter-list updates).
6. Run full verification:
   `gradle testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:compileReleaseKotlin --console=plain`
7. Bump `gradle.properties` `focal.versionName=0.2.5`, commit, push, watch CI to green, inspect `gh release view v0.2.5`, sync website/press/README (`[skip ci]` + `pages.yml`), and create `Focal v0.2.5 Release.url.json`.
