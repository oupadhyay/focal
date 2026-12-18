# Minimal Android Custom Tabs (`v0.2.7`) Implementation Plan

> **For Claude:** Execute task-by-task using TDD (`test-driven-development`) and verify before claiming completion (`verification-before-completion`).

**Goal:** Add minimal Android Custom Tabs v1 (`FocalIntentRouterActivity`, `FocalCustomTabsService`, and `FocalCustomTabActivity`) so third-party apps open links in a lightweight Smoked Glass Focal sheet inside the caller's task without adding any hop to `MainActivity` cold launcher starts.

**Architecture:** `MainActivity` keeps `launchMode="singleTask"` along with `ACTION_MAIN`/`LAUNCHER`, `CATEGORY_APP_BROWSER`, `ACTION_SEND`, `focal-pair://`, and app shortcuts. Only `ACTION_VIEW` `http`/`https` (with and without `mimeType="*/*"`) moves to a non-Compose `FocalIntentRouterActivity` (`standard`, `Theme.NoDisplay`, `excludeFromRecents="true"`, `noHistory="true"`) that inspects `hasExtra(CustomTabsIntent.EXTRA_SESSION)` (safely guarding against bad caller parcelables), strips all caller extras, and dispatches either `FocalCustomTabActivity` (inside the caller's task, `exported="false"`) or `MainActivity` (`FLAG_ACTIVITY_NEW_TASK`) before calling `finish()` in `finally`. `FocalCustomTabsService` delegates `warmup()` and `mayLaunchUrl()` (`https://` only, gated off when private tabs exist or memory is low) to `BrowserEngine`.

**Tech Stack:** Kotlin 2.1.10, AndroidX Browser `1.8.0` (1.9.0 requires AGP 8.9.1+; repo uses AGP 8.8.1), Jetpack Compose + `FocalTheme`/`SmokedGlassBox`, `Lifecycle` `ViewModel`, `BrowserEngine`/`EngineSession` (`WebViewSession`), JUnit 4 + Robolectric 4.14.1.

**Approved Spec:** `docs/plans/2026-12-16-core-browser-features-design.md` (Phase 3, lines 65–74).

**Future-Self Debt Audit:** Caller-supplied toolbar colors, custom action buttons, custom menu items, navigation callbacks, and partial-height sheets are intentionally omitted in v1 per spec. `otherLikelyBundles` in `mayLaunchUrl()` is ignored to avoid speculative prefetch bursts. Custom-scheme redirects inside `FocalCustomTabActivity` reuse `ExternalAppPromptSheet` (requiring confirmation unless `ExternalAppLinksMode.ALWAYS` + user gesture) to preserve Security P1-5 without relying on unverified referrer chains across the router hop.

---

### Task 1: Add AndroidX Browser dependency & write failing tests (RED)

**Files:**
- Modify: `gradle/libs.versions.toml`
- Modify: `app/build.gradle.kts`
- Create: `app/src/test/kotlin/app/focal/FocalCustomTabsTest.kt`
- Create: `app/src/test/kotlin/app/focal/FocalCustomTabsComposeTest.kt`
- Modify: `app/src/test/kotlin/app/focal/FocalExternalIntentAndDownloadTest.kt`
- Modify: `app/src/androidTest/kotlin/app/focal/FocalEmulatorVerificationTest.kt`

1. Add `browser = "1.8.0"` and `androidx-browser` to `gradle/libs.versions.toml`, and `implementation(libs.androidx.browser)` to `app/build.gradle.kts`.
2. Write unit/Robolectric tests covering manifest resolution & flags, `FocalIntentRouterActivity` (Custom Tab session with/without null binder, normal `ACTION_VIEW`, disallowed schemes, stripped extras, bad parcelable), `FocalCustomTabsPolicy` & `FocalCustomTabsService` (`warmup`, `newSession`, `mayLaunchUrl` HTTPS/private/hibernated-private/low-memory gates), `FocalCustomTabViewModel` (settings propagation, single load, disposal), and `FocalCustomTabScreen` Compose UI (title/domain/lock/unlocked/progress/actions/error recovery).
3. Update `FocalExternalIntentAndDownloadTest` and `FocalEmulatorVerificationTest` `ACTION_VIEW` `http`/`https` resolution assertions to expect `FocalIntentRouterActivity` (plus `CustomTabsService` resolution in the emulator test).
4. Run `gradle :app:testDebugUnitTest --tests "app.focal.FocalCustomTabsTest" --tests "app.focal.FocalCustomTabsComposeTest" --tests "app.focal.FocalExternalIntentAndDownloadTest" --console=plain` and confirm RED (missing production symbols/manifest entries).

### Task 2: Track private-tab presence on `FocalApplication` & `BrowserSessionViewModel`

**Files:**
- Modify: `app/src/main/kotlin/app/focal/FocalApplication.kt`
- Modify: `app/src/main/kotlin/app/focal/BrowserSessionViewModel.kt`

1. Add `AtomicBoolean` `hasPrivateTabs` + `setHasPrivateTabs(Boolean)` on `FocalApplication` (zero cold-start cost).
2. Wire an `onHasPrivateTabsChanged: (Boolean) -> Unit = {}` callback in `BrowserSessionViewModel` (connected to `app::setHasPrivateTabs` in `factory`), invoked on private-tab upsert/remove/clear, `updatePrivateApertureState`, and `onCleared()`.

### Task 3: Implement `FocalIntentRouterActivity`, `FocalCustomTabsService`, and `FocalCustomTabActivity` (GREEN)

**Files:**
- Create: `app/src/main/kotlin/app/focal/FocalIntentRouterActivity.kt`
- Create: `app/src/main/kotlin/app/focal/FocalCustomTabsService.kt`
- Create: `app/src/main/kotlin/app/focal/FocalCustomTabActivity.kt`
- Modify: `feature/browser/src/main/kotlin/app/focal/feature/browser/BrowserViewportScreen.kt` (expose `PageLoadErrorRecoveryCanvas` as `public`)
- Modify: `app/src/main/AndroidManifest.xml`
- Modify: `TODO.md`

1. Implement `FocalIntentRouting` + `FocalIntentRouterActivity` (zero Compose/Room/Coroutines imports, `finish()` in `finally`).
2. Implement `FocalCustomTabsPolicy` + `FocalCustomTabsService`.
3. Expose `PageLoadErrorRecoveryCanvas` and implement `FocalCustomTabViewModel`, `FocalCustomTabActivity`, and `FocalCustomTabScreen` (Smoked Glass top bar, `Close`, `Lock`/`Unlocked`, title/domain, thin achromatic progress bar, `Share`, `Open in Focal`, predictive-back `BackHandler(canGoBack)`, `ExternalAppNavigationInterceptor` + `ExternalAppPromptSheet`, lifecycle foreground sync, and `PageLoadErrorRecoveryCanvas`).
4. Update `AndroidManifest.xml` and inspect merged manifest for unexpected providers/permissions.
5. Check off the Android Custom Tabs item in `TODO.md` (noting minimal v1 scope) and bump `focal.versionName=0.2.7` in `gradle.properties`.

### Task 4: Verify, release `v0.2.7`, and confirm CI + emulator smoke

1. Run `gradle testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:compileReleaseKotlin :app:processReleaseMainManifest --console=plain` and verify 0 failures, 0 errors, 0 Kotlin warnings, and clean merged manifests.
2. Inspect `git status` and `git diff`, commit cleanly as `Release v0.2.7: add minimal Android Custom Tabs`, push to `origin main`, and wait for `ci.yml` (`android-and-rust`, `android-emulator-smoke`, `desktop-extension-and-relay`, `publish-release`) to finish green.
