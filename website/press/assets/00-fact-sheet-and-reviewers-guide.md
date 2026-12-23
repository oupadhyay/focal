# Focal Browser — Press Fact Sheet & Reviewer’s Guide

**Release:** v0.4.0 (December 2026)  
**Repository & APK:** https://github.com/oupadhyay/focal/releases/latest  
**License:** Apache-2.0 (Open Source)  
**Privacy & Network Manifest:** https://github.com/oupadhyay/focal/blob/main/PRIVACY.md  
**Post-v0.4.0 Roadmap:** https://github.com/oupadhyay/focal/blob/main/TODO.md  

---

## Boilerplates

### One-Liner (21 words)
Focal is a 10.02 MB open-source Android browser built with 120Hz optical smoked glass, Rust adblocking, automatic cookie banner removal, and zero telemetry.

### Short Description (52 words)
Focal is a fast, privacy-first native Android browser targeting Android 16, built with Kotlin, Jetpack Compose, AGSL shaders, and Brave’s Rust adblocker. Weighing 10.02 MB, it pairs thumb-arc 120Hz gestures, 4-layer cookie banner removal, Spaces, and pinch-to-summarize grounded AI — with zero accounts, zero analytics SDKs, and Apache-2.0 open source.

### Timely Angle (Arc Search Dec 22 Sunset)
With Arc Search leaving Google Play on December 22, 2026 — and most new indie browsers launching Mac- and iOS-only — Focal gives Android users a calm, gesture-first home built natively for 120Hz displays, complete with Pinch-to-Summarize, Spaces, native Android passkeys, and built-in Rust adblocking and cookie banner removal.

---

## Key Facts

| Attribute | Detail |
| :--- | :--- |
| **Platform** | Native Android 10–16 (`compileSdk 36` / `targetSdk 36`; `arm64-v8a`, `x86_64`), including minimal Android Custom Tabs |
| **Package Size** | `10.02 MiB` (`10,510,195` bytes — `arm64-v8a` R8 release APK with embedded ART Baseline & Startup Profile) |
| **Stack** | Kotlin, Jetpack Compose, AGSL `RuntimeShader`s, Rust (`adblock-rust` over JNI) |
| **Visual System** | Achromatic Optical Smoked Glass (`Allo Variable` + `Switzer Variable`) |
| **Privacy** | Zero accounts, zero analytics/crash SDKs, HTTPS-First Mode (default ON, silent fallback with 1 h RAM-only LRU cache), `Sec-GPC: 1`, 4-layer Cookie Banner Shield, on-demand Camera/Mic/Location runtime permissions, SafeBrowsing disabled, audited `PRIVACY.md` |
| **Tabs** | `Stack`, `Grid`, and `List` tab switcher views with Spaces, auto-tidy, and Undo |
| **Site Settings** | Per-site `Auto / Light / Dark` theme, zoom, JavaScript, adblock, fonts, and Reader settings, saved across restarts (RAM-only in Private Aperture) |
| **Personalization** | Native 4×1 search and 4×2 pinned-sites widgets (light, dark, and Material You), plus 6 vector app icons |
| **AI Model** | On-device summarization first; optional free BYOK Gemini / OpenRouter `:free` with `§` paragraph citations |
| **Updates** | Native in-app `PackageInstaller` self-updates with `SHA256SUMS.txt` + signing-certificate verification |
| **Roadmap (`TODO.md`)** | Bookmarks HTML/JSON import/export, and E2EE Sync Relay / Desktop Bridge |

---

## Verified Head-to-Head Benchmarks (Android 16)

Measured on Android 16 (Pixel 6 AVD, 4-core KVM, 4 GB RAM, ART `speed-profile` compiled across all 4 browsers) comparing **Focal** (runtime metrics measured on `v0.2.8`; disk size is the `v0.4.0` arm64 release APK, `10.02 MiB` / `10,510,195` bytes; System WebView 133, adblock & cookie banner removal ON), **Chrome 133**, **Brave 1.100.62**, and **Firefox 161.0.1**. Cold launch is the 5-trial median (`am start -W` TTID; Compose `reportFullyDrawn()` median `614 ms`; `653 ms` TTID in the 3-trial run inside the heavier head-to-head session); `Focal` RAM includes full System WebView sandboxed renderer PSS with `v0.2.8` RAM-scaled live-tab retention (4 live tabs on this 4 GB AVD; 3–12 tabs across 3–16 GB devices) and `RGB_565` tab previews. Brave and Firefox Speedometer 3.1 scores were read from end-of-run screenshots.

| Metric | **Focal** | **Chrome 133** | **Brave 1.100** | **Firefox 161** |
| :--- | :---: | :---: | :---: | :---: |
| **Disk (arm64 release APK, v0.4.0)** | **10.02 MiB** | ~210 MB | 203 MB | 131 MB |
| **Cold Launch (5-trial median TTID)** | **532 ms** | 1,107 ms | 729 ms | 959 ms |
| **RAM — 1 / 5 / 8 Tabs (Total PSS)** | **253 / 411 / 389 MB** | 282 / 572 / 680 MB | 370 / 641 / 785 MB | 457 / 800 / 918 MB |
| **Warm Tab Open (median of 5 sites)** | **356 ms** | 1,020 ms | 1,213 ms | 789 ms |
| **Page First Paint (median of 4 live HTTPS sites)** | **1.53 s** | 3.50 s | 3.29 s | 2.32 s |
| **Speedometer 3.1 (higher is better)** | **4.64 ± 0.27** | 3.82 ± 0.17 | 4.59 ± 0.08 | 5.67 ± 0.36 |
| **Automatic Cookie Banner Removal** | **Built-in (4-layer, default ON)** | None | Shields | Partial |

---

## 5-Minute Reviewer’s Guide

1. **Install (`30s`)**: Grab `focal-arm64-v8a.apk` (`10.02 MiB`) from GitHub Releases. Notice cold launch opens straight into the native Smoked Glass search sheet above your keyboard with zero onboarding walls or sign-in prompts — 2.08× faster than Chrome and 1.37× faster than Brave.
2. **Test Double-Space Site Search (`30s`)**: Type `gh  ` (two spaces), `im  `, or `wi  ` to morph into a scoped site chip; try `180 lbs in kg` for instant offline evaluation.
3. **Feel Adaptive Smoked Glass & Cookie Shield (`60s`)**: Open `worksinprogress.co` and watch Focal automatically reject the cookie consent banner with zero scroll-lock, then open a dark site to see the 180ms Alabaster ↔ Smoked OLED crossfade.
4. **Pinch-to-Summarize (`60s`)**: On any long article, pinch two fingers inward past 68% to trigger the AGSL hourglass warp into a grounded summary sheet. Tap any `§` citation pill to jump directly to the source paragraph.
5. **120Hz Tab Deck & Spaces (`60s`)**: Tap `[Tabs]` to flick across cards with critically damped springs, swipe up to close, tap the view icon in the header to cycle `Stack`, `Grid`, and `List`, switch `Personal` / `Work` / `Reading` Spaces, or tap `◎ Private` for an ephemeral RAM-only session.
6. **Rust Adblock, Element Zapper & On-Demand Permissions (`45s`)**: Tap `···` → **Site Settings** to inspect live blocked tracker counts from `adblock-rust`, set **Site Theme** to `Light` or `Dark`, tap **Hide Elements** to zap any nagging modal permanently, and verify that Camera, Microphone, and Location permissions are requested from Android strictly on demand after you approve a site's prompt inside Focal.
7. **Widgets & App Icons (`30s`)**: Long-press the home screen and add Focal's 4×2 widget to open pinned sites in one tap, then pick one of six icons in **Settings → Appearance → App Icon**.
