# HTTPS-First Mode & UX-Preserving Performance (`v0.2.8`) Plan

> **For Claude:** Execute task-by-task using TDD (`test-driven-development`) and verify before claiming completion (`verification-before-completion`).

**Goal:** Add default-ON **HTTPS-First Mode** (Option A: silent auto-fallback with 3 s timeout and bounded RAM-only TTL exception cache) and apply UX-preserving performance optimizations (guided by the `v0.2.6` Android 16 KVM baseline & `meminfo_focal_8tab.txt`, plus `RGB_565` tab preview bitmaps) without reverting `v0.2.6`'s RAM-scaled live-tab retention.

**Baseline (`v0.2.6`, 4 GB Android 16 KVM, 4-tab live cap):** Cold launch `746 ms` (5-trial median, `835 ms` fully drawn), 1/5/8-tab RAM `256.3 / 407.3 / 381.1 MB` (`app.focal` `124.8 MB`, renderer `250.4 MB`, `webview_service` `5.9 MB`), warm tab open `280 ms`, first paint `1,458 ms`, Speedometer 3.1 `6.56 ± 0.41` (+30% vs Chrome 133).

**Architecture:**
- **HTTPS-First (`core:engine-api`, `core:engine-webview`, `core:designsystem`, `feature:reader`, `app`):** Pure-JVM `HttpsFirstPolicy` (no `InetAddress` DNS lookups) upgrades eligible `http://` GET navigations to `https://` (dropping explicit `:80`, skipping `localhost`, `.localhost`, `.local`, single-label hosts, loopback/RFC1918/link-local/CGNAT IPv4, loopback/unspecified/link-local/ULA/IPv4-mapped-private IPv6, and explicit non-80 ports). `WebViewBrowserEngine` maintains two separate in-memory-only `HttpOnlyHostCache` instances (256-entry LRU, 1 h TTL): one for regular tabs and one for Private Aperture (wiped in `clearEphemeralData()`; both wiped in `clearHttpsFirstExceptions()` and `shutdown()`). `WebViewSession` tracks an active `PendingUpgrade` + 3 s timeout coroutine and silently falls back to the original `http://` URL (marking the host HTTP-only) on connection/TLS/SSL/empty-response/redirect-loop errors, timeout, or redirect back to `http://` on the same host (or `www.` alias) — **never** on `OFFLINE`, `DNS_FAILURE`, `ERR_NETWORK_CHANGED`, `ERR_ABORTED`, or originally `https://` URLs.
- **UX-Preserving Perf:**
  1. `CookieBannerRemoverScripts`: single-pass `CMP_SEL.join(',')` fast-exit guard in `stageA()`; in `stageB()`, run cheap dialog/visibility/position/attribute guards before `querySelector` & `getBoundingClientRect()`, skip `el.innerText` when `textContent.trim().length < 20`, and lazily compute `bodyLen` only after `VOCAB_RE.test(txt)` matches.
  2. `WebViewBlobDownloadSupport`: clear `blobMap` / `downloadNames` on `pagehide` and after a 2.5 s debounce on `visibilitychange` when `document.hidden`; auto-evict oversized single blobs (`> MAX_TRACKED_TOTAL_BYTES`) after 5 s so large downloads remain usable without permanent pinning.
  3. `WebViewBrowserEngine.trimMemory`: preserve `sharedCosmeticCssCache` on `TRIM_MEMORY_UI_HIDDEN` and `TRIM_MEMORY_RUNNING_MODERATE`; evict only on `TRIM_MEMORY_BACKGROUND`+, `TRIM_MEMORY_RUNNING_LOW`, or `TRIM_MEMORY_RUNNING_CRITICAL`.
  4. `WebViewSession`: lazily allocate `blobIoDispatcher` and `blobTransferAssembler` (checking `isInitialized()` in `dispose()`).
  5. `app/src/main/baselineProfiles/startup-prof.txt`: remove deferred/disabled classes (`BrowserSyncCoordinator`, `BrowserUpdaterCoordinator`, `DownloadProgressMonitor`, `ExternalAppLinkResolver`, `PageAssistantController`, `FocalDatabase*`, Room/SQLite, and `NativeAdblockController*`) from the primary startup DEX set (keeping them in `baseline-prof.txt`).
  6. `RGB_565` tab previews: switch `WebViewSession.capturePreviewBitmap` and `TabThumbnailDiskCache.load` from `ARGB_8888` to `RGB_565` (halving tab-switcher preview RAM/GPU upload bandwidth and matching `PRIVACY.md`).

**Tech Stack:** Kotlin 2.1.10, Coroutines, System `WebView` (`androidx.webkit:1.13.0`), Jetpack Compose, JUnit 4 + Robolectric 4.14.1.

---

### Tasks (TDD)
1. **RED:** Add `HttpsFirstPolicyTest`, `HttpsFirstAndPerfRobolectricTest`, and extend `FocalSettingsStoreTest`, `CookieBannerRemoverScriptsTest`, `WebViewBlobDownloadSupportTest`, `FocalWaveNextTest`, `FocalWaveNextComposeTest`, and `FocalCustomTabsTest`. Run Gradle compile/test and confirm RED.
2. **GREEN (HTTPS-First):** Implement `HttpsFirstPolicy` + `HttpOnlyHostCache`, wire `BrowserEngine`/`EngineSession`, `WebViewBrowserEngine`, `WebViewSession`, `FocalSettingsStore`, `BrowserSessionViewModel`, `FocalComposeHost`, `FocalCustomTabActivity`, `SettingsSubPages`, `GlobalSettingsSheet`, `PRIVACY.md`, and `SECURITY.md`.
3. **GREEN (Perf):** Update `CookieBannerRemoverScripts`, `WebViewBlobDownloadSupport`, `WebViewBrowserEngine`, `WebViewSession`, `TabThumbnailDiskCache`, and `startup-prof.txt`. Bump `focal.versionName=0.2.8`.
4. **Verify & Ship:** Run `gradle testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:compileReleaseKotlin :app:processReleaseMainManifest --console=plain`, wait for `v0.2.7` CI (`50251299152`) to succeed, fast-forward merge `feat/v028-https-first-perf` into `main`, push `v0.2.8`, confirm CI green, run Android 16 KVM head-to-head + cold-launch benchmarks on `v0.2.8`, clean up temporary `bench/*` branch, and sync `README.md`, `website/`, and `focal-press-kit.zip` with exact measured `v0.2.8` results.
