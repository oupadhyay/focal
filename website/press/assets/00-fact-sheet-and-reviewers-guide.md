# Focal Browser — Press Fact Sheet & Reviewer’s Guide

**Release:** v0.1.96 (December 2026)  
**Repository & APK:** https://github.com/oupadhyay/focal/releases/latest  
**License:** Apache-2.0 (Open Source)  
**Privacy & Network Manifest:** https://github.com/oupadhyay/focal/blob/main/PRIVACY.md  

---

## Boilerplates

### One-Liner (18 words)
Focal is a 9.38 MB open-source Android browser built with 120Hz optical smoked glass, Rust adblocking, and zero telemetry.

### Short Description (50 words)
Focal is a fast, privacy-first native Android browser built with Kotlin, Jetpack Compose, AGSL shaders, and Brave’s Rust adblocker. Weighing 9.38 MB, it pairs thumb-arc 120Hz gestures, pinch-to-summarize grounded AI, and zero-account end-to-end encrypted desktop sync — with zero accounts, zero analytics SDKs, and Apache-2.0 open source.

### Timely Angle (Arc Search Dec 22 Sunset)
With Arc Search leaving Google Play on December 22, 2026 — and most new indie browsers launching Mac- and iOS-only — Focal gives Android users a calm, gesture-first home built natively for 120Hz displays, complete with Pinch-to-Summarize, Spaces, built-in Rust adblocking, and QR-paired desktop continuity with Chrome, Brave, Firefox, or Zen.

---

## Key Facts

| Attribute | Detail |
| :--- | :--- |
| **Platform** | Native Android 10+ (`arm64-v8a`, `x86_64`) + Companion Desktop MV3 Extension |
| **Package Size** | `9.38 MiB` (`arm64-v8a` R8 release APK) |
| **Stack** | Kotlin, Jetpack Compose, AGSL `RuntimeShader`s, Rust (`adblock-rust` over JNI) |
| **Visual System** | Achromatic Optical Smoked Glass (`Allo Variable` + `Switzer Variable`) |
| **Privacy** | Zero accounts, zero analytics/crash SDKs, `Sec-GPC: 1`, SafeBrowsing disabled, audited `PRIVACY.md` |
| **AI Model** | On-device summarization first; optional free BYOK Gemini / OpenRouter `:free` with `§` paragraph citations |
| **Desktop Sync** | Zero-account QR + SAS verification (`HKDF-SHA256` + `AES-256-GCM`) via stateless WebSocket relay |
| **Updates** | Native in-app `PackageInstaller` self-updates with `SHA256SUMS.txt` + signing-certificate verification |

---

## Verified Head-to-Head Benchmarks (Android 16)

Measured on Android 16 (Pixel 6 AVD, 4-core KVM, 4 GB RAM) comparing **Focal v0.1.96** (System WebView 133), **Chrome 133**, **Brave 1.100.62**, and **Firefox 161.0.1**. Focal’s RAM figure includes the full Android System WebView sandboxed renderer PSS.

| Metric | **Focal 0.1.96** | **Chrome 133** | **Brave 1.100** | **Firefox 161** |
| :--- | :---: | :---: | :---: | :---: |
| **Disk (arm64 release APK)** | **9.38 MB** | ~210 MB | 203 MB | 131 MB |
| **RAM — 8 Open Tabs (Total PSS)** | **377 MB** | 672 MB | 709 MB | 914 MB |
| **Warm Tab Open (median of 5 sites)** | **309 ms** | 810 ms | 718 ms | 600 ms |
| **Page First Paint (median of 4 live HTTPS sites)** | **1.27 s** | 2.57 s | 2.68 s | 2.08 s |
| **Speedometer 3.1 (higher is better)** | **6.40 ± 0.39** | 4.87 ± 0.35 | 6.36 ± 0.20 | 7.42 ± 0.57 |

---

## 5-Minute Reviewer’s Guide

1. **Install (`30s`)**: Grab `focal-arm64-v8a.apk` (`9.38 MiB`) from GitHub Releases. Notice cold launch opens straight into the search sheet above your keyboard with zero onboarding walls or sign-in prompts.
2. **Test Double-Space Site Search (`30s`)**: Type `gh  ` (two spaces), `im  `, or `wi  ` to morph into a scoped site chip; try `180 lbs in kg` for instant offline evaluation.
3. **Feel Adaptive Smoked Glass (`60s`)**: Open any bright article, then a dark site. Watch the floating 3-part bottom dock (`[Tabs]` · `[Domain]` · `[···]`) smoothly crossfade between Light Alabaster and Dark Smoked OLED in `180ms`.
4. **Pinch-to-Summarize (`60s`)**: On any long article, pinch two fingers inward past 68% to trigger the AGSL hourglass warp into a grounded summary sheet. Tap any `§` citation pill to jump directly to the source paragraph.
5. **120Hz Tab Deck & Spaces (`60s`)**: Tap `[Tabs]` to flick across cards with critically damped springs, swipe up to close, switch `Personal` / `Work` / `Reading` Spaces, or tap `◎ Private` for an ephemeral RAM-only session.
6. **Rust Adblock & Site Controls (`45s`)**: Tap `···` → **Site Settings** to see live blocked tracker counts from `adblock-rust` or tap **Hide Elements** to zap any nagging newsletter modal permanently.
7. **Zero-Account E2EE Bridge (`45s`)**: Load `desktop-extension/` in Chrome, Brave, Firefox, or Zen, scan the QR code from **Settings → Sync & Devices**, and watch live desktop tabs appear inside Focal’s Bookmarks sheet.
