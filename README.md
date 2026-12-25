# Focal Browser

**Focal** is a fast, privacy-first native Android browser built with **Kotlin**, **Jetpack Compose**, **AGSL RuntimeShaders**, and **Rust** (`adblock-rust` over JNI) — designed around **Achromatic Optical Smoked Glass**, `120Hz` physics-driven gestures, built-in ad, tracker & cookie-banner blocking, on-device summarization, and seamless **in-app self-updates**.

> [**Website**](https://oupadhyay.github.io/focal/) · [**Press Kit**](https://oupadhyay.github.io/focal/press/) · [**Latest Release**](https://github.com/oupadhyay/focal/releases/latest) · [Roadmap (`TODO.md`)](TODO.md) · [Privacy Policy & Network Manifest](PRIVACY.md) · [Security Policy](SECURITY.md) · [Credits & Licenses](CREDITS.md) · [Apache-2.0 License](LICENSE)

---

## Verified Benchmarks (Android 16 KVM Head-to-Head)

Measured head-to-head on **Android 16 (Pixel 6 AVD, 4-core KVM, 4 GB RAM, ART `speed-profile`)** comparing **Focal** (runtime metrics measured on `v0.2.8`; APK size is the `v0.4.4` arm64 release, `10.12 MiB` / `10,607,290` bytes; System WebView 133, RAM-scaled 4-tab live cap on 4 GB RAM, `RGB_565` previews, adblock & cookie shield ON), **Chrome 133**, **Brave 1.100**, and **Firefox 161**:

| Metric | **Focal** | Chrome 133 | Brave 1.100 | Firefox 161 |
| :--- | :---: | :---: | :---: | :---: |
| **APK Size (`arm64-v8a`)** | **10.12 MiB** (#1) | ~210 MB | 203 MB | 131 MB |
| **Cold Launch (`TTID`, 5-trial median)** | **532 ms** (#1) | 1,107 ms | 729 ms | 959 ms |
| **8-Tab Total RAM (`PSS`, incl. WebView)** | **389 MB** (#1) | 680 MB | 785 MB | 918 MB |
| **Warm Tab Open (median of 5 sites)** | **356 ms** (#1) | 1,020 ms | 1,213 ms | 789 ms |
| **Page First Paint (median of 4 HTTPS sites)** | **1.53 s** (#1) | 3.50 s | 3.29 s | 2.32 s |
| **Speedometer 3.1 (higher is better)** | **4.64 ± 0.27** | 3.82 ± 0.17 | 4.59 ± 0.08 | 5.67 ± 0.36 |

*Full benchmark methodology, per-metric details, and visual captures live on the [**Focal Website**](https://oupadhyay.github.io/focal/) and [**Press Kit**](https://oupadhyay.github.io/focal/press/).*

---

## Highlights

- **Instant Cold Launch & Achromatic Optical Smoked Glass UI (`120Hz`)**:
  - Zero-jump Search-First Frame-1 launch shell with deferred startup initialization, ART Baseline + Startup Profiles, and luminance-adaptive frosted obsidian & light alabaster chrome driven by off-thread `PixelCopy` surface sampling.
- **Physics-Driven Tab & Bar Gestures**:
  - Continuous-`focus` GPU momentum/spring tab switcher deck — flick across multiple tabs smoothly, catch mid-fling with your thumb, swipe up to close, or long-press and drag tabs between Spaces.
  - Three tab switcher layouts (`Stack`, two-column `Grid`, compact `List`), switched from the header or `Settings → Appearance → Tab View`, with the same close, Undo, and drag-to-Space actions in each.
  - Bottom-anchored 3-part floating dock (`[Tabs]` · `[Search / Domain Pill]` · `[··· Menu]`) with `VelocityTracker` horizontal pill flicks to switch tabs and vertical swipe-up for Spaces & Bookmarks, leaving left/right `24dp` edges clear for native Android Predictive Back.
- **Search-First Launch & Inline Intelligence**:
  - Opens directly above your keyboard with Double-Space site chips (`im␣␣`, `gh␣␣`, `hn␣␣`, `wi␣␣`), instant offline math/unit/date evaluation, local bookmark/history suggestions, and a 1-tap inline Default Search Engine switcher (`DuckDuckGo`, `Google`, `Google AI`, `Kagi`, `Brave`, `Perplexity`, `Custom`).
  - Optional live search suggestions (off by default, never in private tabs) and **Hide AI Answers** for DuckDuckGo, Google, and Brave.
  - Search all open tabs across Spaces from the tab switcher. Open links from other apps in a **Quick Window** that adds no tab.
  - **Snooze** a tab until later, search in Settings, and choose the order of the Page Menu.
  - Add a site to your Home Screen as a **web app** in its own window, with its own icon and entry in recent apps.
  - Choose the name and folder of a download before it is saved, with optional AI file names (off by default).
  - Long-press the address pill to **Paste and Search**, or to open a copied link.
  - **Zoom on Every Page**: pinch to zoom even on sites that block it (off by default).
- **Built-In Rust Adblocker, HTTPS-First Mode & 4-Layer Cookie Banner Shield**:
  - Brave's [`adblock-rust`](https://github.com/brave/adblock-rust) compiled via `cargo-ndk` (`opt-level = 3`, zero-copy JNI) with daily auto-updating community filter lists (`EasyList`, `EasyPrivacy`, `EasyList Cookie`, custom URLs), pre-paint cosmetic hiding, interactive **Element Zapper**, automatic tracking-parameter stripping, `Sec-GPC: 1`, default-ON **HTTPS-First Mode** (automatic `http://` → `https://` upgrades with silent fallback and an isolated 1 h RAM-only HTTP-only host cache), and a **4-layer Cookie Banner Shield** (CMP network blocking, pre-paint CSS suppression, automated Reject-All dismissal, and scroll-lock recovery).
- **Per-Site Themes & Saved Site Settings**:
  - Set any site to `Auto`, `Light`, or `Dark` from `··· → Site Settings → Site Theme`. Theme, zoom, JavaScript, adblock, font, and Reader choices are saved per site, survive restarts, and are kept when you clear browsing data. Changes made in Private Aperture stay in RAM only.
- **Home-Screen Widgets & App Icons**:
  - Two native Android widgets that follow your system light/dark theme and Material You colors: a 4×1 search bar and a 4×2 search bar with up to five pinned sites, both with a Private Aperture button and no network access during updates.
  - Six vector app icons (`Obsidian`, `Alabaster`, `Coral`, `Cobalt`, `Emerald`, `Blueprint`) under `Settings → Appearance → App Icon`, with Android themed-icon support.
- **Private Aperture (`◎`) & On-Demand Permissions**:
  - Isolated ephemeral WebView profile (`focal_ephemeral`) with zero SQLite history/tab writes, zero disk thumbnail/favicon caching, zero background update checks, and optional biometric/device-credential lock.
  - Camera, Microphone, and Location permissions are strictly on-demand — requested from Android only after you explicitly approve a site's origin prompt inside Focal.
- **Reader Mode, On-Device AI, Custom Tabs, Passkeys & Translation**:
  - Clean distraction-free Reader Mode (`Allo Variable` + `Switzer Variable`) with distinct display headings, ruled blockquotes, and hanging numbered and bulleted lists, **Listen** with on-device voices, and Copy as Markdown, two-finger **Hourglass Pinch** on-device summarization with tap-to-highlight source grounding (plus optional BYOK Gemini / OpenRouter `:free` follow-up Q&A), minimal **Android Custom Tabs** (opening links inside calling apps' tasks with Focal's adblock and privacy protections), Android 14+ Credential Manager passkeys, and optional offline in-place page translation.
- **Background Media & Native In-App Self-Updates**:
  - Swipeable background media mini-player with `Media3` lockscreen controls & Picture-in-Picture (automatic when you leave a playing video), plus quiet daily GitHub Release update checks, `SHA256SUMS.txt` + signing-certificate verification, and native `PackageInstaller.Session` self-installation.

> **Note on Multi-Device Sync & Desktop Bridge**: The zero-account E2EE Sync Relay (`sync-relay/`) and companion MV3 Desktop Extension (`desktop-extension/`) are currently disabled in release builds (`FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED = false`) and deferred while we focus on the core Android browser experience. See [`TODO.md`](TODO.md) for the post-`v0.2.0` roadmap.

---

## Download & In-App Updates

1. Download the latest `focal-arm64-v8a.apk` (most modern Android phones) or `focal-x86_64.apk` from [**GitHub Releases**](https://github.com/oupadhyay/focal/releases/latest) and install it once.
2. Going forward, Focal checks GitHub Releases quietly once a day (or on-demand via `··· → Settings → About → Check for Updates`) and displays a compact Smoked Glass update pill when a new version is ready.
3. Tap **Update** — Focal streams the signed APK, verifies its SHA-256 checksum & signing certificate, and installs the upgrade directly via Android's native `PackageInstaller` (after a one-time **"Allow from this source"** grant on Android).

---

## Repository Structure

| Path | Description |
| :--- | :--- |
| [`app/`](app/) | Main Android application (`BrowserActivity`, `FocalComposeHost`, `BrowserSessionViewModel`, `FocalReleaseUpdater`, `PackageInstaller` receiver, home-screen widgets, alternate app icons, ART Baseline & Startup Profiles, Robolectric UI harness & API 34 emulator instrumentation tests). |
| [`core/adblock-rust/`](core/adblock-rust/) | Native Rust `adblock-rust` crate + zero-copy JNI bridge (`libfocal_adblock.so`), community filter-list manager, and URL tracker cleaner. |
| [`core/engine-api/`](core/engine-api/) & [`core/engine-webview/`](core/engine-webview/) | Pluggable `BrowserEngine` abstraction + `androidx.webkit` System WebView implementation (BFCache, Speculative Loading, 4-layer Cookie Banner Shield, Element Zapper, DOM translation, ephemeral Private Aperture profile). |
| [`core/designsystem/`](core/designsystem/) | Optical Smoked Glass theme tokens, `AdaptiveGlassController`, AGSL `RuntimeShader`s (`SmokedGlassShader`, `HourglassPinchShader`), `Allo` + `Switzer` typography, favicon & `WebP` thumbnail caches, and settings store. |
| [`core/database/`](core/database/) | Room v8 SQLite schema (`spaces`, `tab_metadata`, `bookmarks`, `origin_overrides`, `history_entries`, `downloads`) with composite indices and migrations. |
| [`core/ai-summarizer/`](core/ai-summarizer/) | On-device summarization + DOM paragraph grounding, plus opt-in free Gemini / OpenRouter (`:free`) summaries & follow-up Q&A. |
| [`core/sync-e2ee/`](core/sync-e2ee/) | Zero-account QR pairing, SAS verification, `HKDF-SHA256` + `AES-256-GCM` E2EE crypto, and `AndroidKeyStore` session manager *(disabled by feature flag in `v0.2.0`; see [`TODO.md`](TODO.md))*. |
| [`feature/`](feature/) | Modular Compose UI features: `browser`, `search`, `tabs`, `spaces`, `reader`, and `media`. |
| [`website/`](website/) | Static product website & Press Kit deployed via GitHub Pages (`https://oupadhyay.github.io/focal/`). |
| [`desktop-extension/`](desktop-extension/) & [`sync-relay/`](sync-relay/) | Companion MV3 desktop extension and Cloudflare Worker WebSocket relay *(deferred in `v0.2.0`; see [`TODO.md`](TODO.md))*. |
| [`docs/`](docs/) & [`design/`](design/) | Architecture notes, AGSL shader documentation, font licenses, and interactive design prototype. |

---

## Building From Source

### Prerequisites
- **JDK 17**, **Gradle 8.11.1**, **Android SDK (API 36)**, and **Android NDK**
- **Rust stable** + `cargo-ndk` (`rustup target add aarch64-linux-android x86_64-linux-android`)
- **Node.js 24 LTS** (optional, for `desktop-extension/` and `sync-relay/`)

### 1. Build Native Rust Adblock Engine (`libfocal_adblock.so`)
```bash
cd core/adblock-rust/rust
cargo test --locked
cargo ndk -t arm64-v8a -t x86_64 -o ../src/main/jniLibs build --release --locked
```

### 2. Build & Test Android App
```bash
gradle :app:assembleRelease :app:assembleDebug testDebugUnitTest --no-daemon
```
Signed APKs are emitted under `app/build/outputs/apk/release/` (`app-arm64-v8a-release.apk` and `app-x86_64-release.apk`).

### 3. Build & Test Deferred Desktop Extension & Sync Relay (Optional)
```bash
(cd desktop-extension && npm ci && npm test)
(cd sync-relay && npm ci && npm test)
```

---

## Privacy, Security & Licensing

- **Privacy**: Zero telemetry, zero accounts, and full outbound network transparency — see [`PRIVACY.md`](PRIVACY.md).
- **Security**: E2EE protocol details, in-app update verification, and the release signing key — see [`SECURITY.md`](SECURITY.md).
- **Roadmap**: Post-`v0.2.0` backlog — see [`TODO.md`](TODO.md).
- **Credits & Third-Party Licenses**: Full acknowledgments for Lens Browser, YAB, Brave `adblock-rust`, `Allo Variable` (SIL OFL 1.1), `Switzer Variable` (ITF FFL), and all open-source libraries — see [`CREDITS.md`](CREDITS.md).
- **License**: Focal's original source code is licensed under the **[Apache License 2.0](LICENSE)**.
