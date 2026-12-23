# Focal Browser — Privacy Policy & Network Manifest

**Last Updated:** 2026-12-22

Focal is built to be **private by architecture**, not just by policy. There are no user accounts, no analytics SDKs, no crash-reporting SDKs, no advertising IDs, and no telemetry endpoints operated by Focal.

Every outbound network connection Focal can make is documented below and verifiable directly in this repository.

---

## 1. Zero-Collection Guarantees

- **No accounts or sign-in required**: Browsing, Spaces, bookmarks, adblocking, cookie-banner suppression, reader mode, and on-device summarization work out of the box without creating an account or providing an email address.
- **No telemetry, analytics, or crash reporters**: Focal contains zero Firebase Analytics, Sentry, Crashlytics, Mixpanel, or telemetry beacons.
- **No Google SafeBrowsing lookups**: Android WebView SafeBrowsing (`android.webkit.WebView.EnableSafeBrowsing`) is explicitly disabled in [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml) and [`WarmWebViewPool.kt`](core/engine-webview/src/main/kotlin/app/focal/engine/webview/WarmWebViewPool.kt); ad/tracker blocking runs 100% locally via Rust [`adblock-rust`](core/adblock-rust/).
- **HTTPS-First Mode, Global Privacy Control (`Sec-GPC: 1`), & 4-Layer Cookie Banner Shield enabled by default**: Focal automatically upgrades eligible `http://` GET navigations (skipping `localhost`, `.localhost`, `.local`, single-label hosts, private/loopback/link-local/CGNAT IPs, and non-80 ports) to `https://` and silently falls back to the original `http://` URL (showing an unlocked indicator) on connection/TLS/SSL error, 3 s timeout, or redirect-back loop. Focal never falls back to `http://` for originally `https://` URLs. HTTP-only fallback hosts are cached strictly in RAM (bounded 256-entry LRU, 1 h TTL), isolated between regular browsing and Private Aperture (`◎`), never written to disk, and wiped on Private Aperture exit or Clear Browsing Data. Focal also signals `Sec-GPC: 1` (HTTP header & `navigator.globalPrivacyControl`) and suppresses cookie/consent walls locally across network rules, pre-paint cosmetic selectors, consent-rejection automation, and scroll-lock cleanup — all configurable in **Settings → Privacy & Security**.
- **What sites can see about your phone**: Focal sends the short user agent that Chromium browsers use. It has no phone model and no Android build number. Android's WebView also adds the header `X-Requested-With: app.focal` to page requests, so sites can see that you use Focal. WebView gives apps no working way to turn this off.
- **On-device AI summarization & inline answers by default**: Pinch-to-Summarize, unit/currency/math/date evaluations (`InlineFieldEvaluator`), and local bookmark/history search suggestions run strictly on your phone out of the box. Page text is never uploaded to a Focal server. Optional cloud AI (Google Gemini free tier or OpenRouter `:free` models) only runs if you explicitly connect your own key in **Settings → AI**.

---

## 2. Complete Outbound Network Manifest

Focal initiates network traffic **only** for the following purposes:

| Purpose | Destination | When It Runs | Private Aperture (`◎`) Behavior | User Control |
| :--- | :--- | :--- | :--- | :--- |
| **Web Browsing** | Websites you navigate to | When you enter a URL, tap a link, or open a bookmark | Isolated Chromium ephemeral profile (`focal_ephemeral`) | Standard browsing + per-site overrides & JS/Adblock/Cookie Shield toggles |
| **Web Search** | Your chosen search engine (default: **DuckDuckGo**; presets: Google, Google AI, Kagi, Brave, Perplexity, Custom) | Only when you submit a search query, unless you turn on Search Suggestions (next row) | Same selected search engine; zero local history saved | 1-tap switcher in Search Bar or **Settings → Search Engine** |
| **Search Suggestions (opt-in)** | The suggestion endpoint of your chosen search engine (DuckDuckGo, Google, Kagi, or Brave) | **Off by default.** When on, the text you type in the search bar is sent after a short pause. Web addresses are not sent | **Strictly disabled** | Toggle **Settings → Search Engine → Search Suggestions** |
| **Reader Listen** | No connection made by Focal. Your phone's text-to-speech engine reads the article | Only when you tap **Listen** in Reader Mode. Focal picks an on-device voice first. If your phone has none for that language, its speech engine may use an online voice | On-device voices only; otherwise Listen is unavailable | Unused unless you tap Listen |
| **In-App Update Checks & Downloads** | `https://api.github.com/repos/oupadhyay/focal/releases/latest` & GitHub Release HTTPS assets | Quietly at most once every 24 hours (deferred after launch) or manually via **Settings → About** | **Strictly disabled** (never checks inside Private Aperture) | Toggle **Settings → About → Auto-Check for Updates** OFF for 100% manual-only checks |
| **Community & Custom Adblock Filter Lists** | Upstream HTTPS filter-list hosts (`easylist.to`, `pgl.yoyo.org`, `secure.fanboy.co.nz`, `ublockorigin.github.io`, `raw.githubusercontent.com`, or a user-supplied custom HTTPS list URL) | Quietly soon after installation and then once every 24 hours, over unmetered Wi-Fi when battery isn't low (deferred `WorkManager` job using `If-None-Match` ETags; skips recompiling when unchanged), or manually when you tap **Update Lists** in **Settings → Privacy & Security → Adblock Filter Lists** (built-in core rules run 100% offline; `EasyList`, `EasyPrivacy`, `Peter Lowe's Trackers`, and `EasyList Cookie` are enabled by default) | Filter lists are applied read-only; no per-site or browsing data is sent | Toggle **Auto-Update Filter Lists** OFF for manual-only refreshes, or toggle individual lists off |
| **Site Favicons** | Site `/favicon.ico` or `apple-touch-icon` directly from the visited origin | Only when a domain has no built-in vector mark and no cached icon | Cached strictly in-memory only; never written to disk | Cached locally in app cache; cleared on Clear Browsing Data |
| **On-Device Page Translation Models** | Google ML Kit model CDN (via `com.google.mlkit:translate`) | **Only** when you explicitly tap **Translate Page** in the `···` menu and a language pack is not yet on disk | Translation runs locally once the model is downloaded | Completely unused unless you invoke Translate Page |
| **Opt-In Cloud AI Summaries & Follow-Up Q&A** | `https://generativelanguage.googleapis.com` (Gemini free tier) or `https://openrouter.ai` (`:free` models only, `max_price = 0`) | **Only** after you explicitly connect your own key in **Settings → AI** AND invoke **Summarize Page** / Pinch-to-Summarize or ask a follow-up question | **Always summarizes on-device first** and asks for explicit one-tap per-page consent before sending any private page text; never remembered across pages | Switch to **On-device only** or disconnect keys anytime in **Settings → AI** |
| **E2EE Sync Relay (`Focal Bridge`)** | *(Disabled in `v0.2.0`)* | **Inactive by default** (`FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED = false`); zero relay sockets are opened or paired in `v0.2.0` (deferred to [`TODO.md`](TODO.md)) | Strictly excluded even when re-enabled | Disabled in release builds until a hosted or guided self-hosted relay is shipped |

---

## 3. Private Aperture (`◎`) Isolation

When Private Aperture (`◎`) is active:
- WebViews run in Android WebView's dedicated ephemeral profile (`focal_ephemeral`) rather than the default persistent profile.
- **Zero SQLite writes**: Visited URLs, tab metadata, browsing history, and per-origin overrides are kept strictly in RAM and never written to Room (`FocalDatabase`).
- **Zero disk caches**: Tab preview thumbnails and favicons are never persisted to disk, and speculative URL prefetching is disabled.
- **Zero background update checks**: Daily update checks are skipped while in Private Aperture.
- **Explicit confirmation before external app handoff**: Even if **Settings → Appearance → Open Links in Apps** is set to **Always**, Private Aperture always asks before leaving private browsing to open a link in another Android app.
- **Explicit per-page confirmation before Cloud AI**: Even if a free cloud AI provider is connected, Private Aperture summarizes on-device first and requires one-tap confirmation per page before sending page text to the provider.
- **Optional Biometric Lock**: Enable **Settings → Privacy & Security → Lock Private Tabs** to require device biometrics/PIN before switching into Private Aperture.
- Closing a Private Aperture tab or exiting Private Aperture immediately destroys its in-memory session, isolated HTTPS-First HTTP-only exception cache, and ephemeral WebView state.

---

## 4. Data Stored Locally on Your Device

All personal browsing state remains strictly on your device inside Focal's private Android app sandbox (`android:allowBackup="false"` prevents automatic cloud backups):

- **Room SQLite (`focal_browser.db`)**: Active/archived non-private tabs, Spaces, bookmarks/quick pins, local browsing history, download metadata, and per-site settings (adblock exceptions, zapped CSS selectors, reader preferences, force-dark/zoom).
- **Snoozed tabs**: Stored in the same database until they return. The return notification shows the page title and site name on your phone only. Private tabs cannot be snoozed.
- **SharedPreferences**: Selected search engine, Search Suggestions, Hide AI Answers & Quick Window toggles, theme mode, scroll-hide preference, external app links preference (`Ask` / `Always` / `Never`), HTTPS-First Mode, GPC & Cookie Banner Shield toggles, biometric lock preference, auto-update toggle, auto-update filter-lists toggle, AI engine mode & selected `:free` model ID, last update-check timestamp, last dismissed update tag, and anonymous portrait/landscape keyboard height pixels (`LaunchKeyboardStore`) for zero-jump keyboard layout.
- **Encrypted Keys (`AndroidKeyStore`)**: Any user-connected Gemini / OpenRouter API keys (and future sync secrets when re-enabled) are sealed with hardware-backed `AES-256-GCM` inside Android Keystore and excluded from backups.
- **App Cache & Internal Filter Storage (`cacheDir` / `filesDir`)**: Serialized Rust adblock `.dat` engine cache, user-enabled community filter lists, `RGB_565` tab preview thumbnails, site favicons, and temporary update APKs (automatically deleted after installation).

**Settings → Privacy & Security → Clear Browsing Data** wipes local browsing history, disk-cached tab thumbnails, cached favicons, in-memory HTTPS-First HTTP-only fallback exceptions, Private Aperture ephemeral data, WebView cookies, and WebStorage.

---

## 5. Android Permissions Explained

| Permission | Why Focal Requests It |
| :--- | :--- |
| `INTERNET` | Required for web browsing, search, and user-initiated updates or filter-list downloads. |
| `ACCESS_NETWORK_STATE` | Used locally to detect offline/online transitions so failed tabs auto-recover cleanly when connectivity returns. |
| `CAMERA`, `RECORD_AUDIO`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` | **Strictly on-demand runtime permissions** — never requested at app launch. Requested only when a website explicitly asks for camera, microphone, or location access AND you first tap **Allow** on Focal's own per-origin confirmation prompt. All three hardware features are declared `android:required="false"`. |
| `CREDENTIAL_MANAGER_SET_ORIGIN` & `CREDENTIAL_MANAGER_SET_ALLOWED_PROVIDERS` | Android 14+ browser passkey / WebAuthn integration allowing third-party password managers (Bitwarden, 1Password, Proton Pass, Google Password Manager) to sign you into websites via Android Credential Manager. |
| `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Keeps background audio/video playback alive with lockscreen & notification controls (`Media3`) when playing media from a tab. |
| `POST_NOTIFICATIONS` | Optional runtime permission to display media playback and download notifications on Android 13+. |
| `USE_BIOMETRIC` | Optional device biometric/credential prompt when **Lock Private Aperture** is enabled. |
| `REQUEST_INSTALL_PACKAGES` | Used strictly when you confirm an in-app Focal update (`PackageInstaller.Session`) so you can update directly inside Focal without downloading APKs manually. |
| `UPDATE_PACKAGES_WITHOUT_USER_ACTION` | Standard Android 12+ permission allowing Focal to complete repeat in-app self-updates seamlessly after your initial one-time install-source grant. |
| `QUERY_ALL_PACKAGES` | Standard Android 11+ web-browser permission used strictly on-device to detect whether a link you visit or tap has a matching native app installed (e.g., Google Play Store, YouTube, Maps, banking/UPI apps) for **Open in App** handoff. Focal never enumerates, stores, or transmits your list of installed apps. |
