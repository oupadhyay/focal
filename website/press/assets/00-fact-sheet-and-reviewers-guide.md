# Focal Browser — Press Fact Sheet & Reviewer’s Guide

**Release:** v0.2.6 (December 2026)  
**Repository & APK:** https://github.com/oupadhyay/focal/releases/latest  
**License:** Apache-2.0 (Open Source)  
**Privacy & Network Manifest:** https://github.com/oupadhyay/focal/blob/main/PRIVACY.md  
**Post-v0.2.6 Roadmap:** https://github.com/oupadhyay/focal/blob/main/TODO.md  

---

## Boilerplates

### One-Liner (21 words)
Focal is a 9.61 MB open-source Android browser built with 120Hz optical smoked glass, Rust adblocking, automatic cookie banner removal, and zero telemetry.

### Short Description (52 words)
Focal is a fast, privacy-first native Android browser targeting Android 16, built with Kotlin, Jetpack Compose, AGSL shaders, and Brave’s Rust adblocker. Weighing 9.61 MB, it pairs thumb-arc 120Hz gestures, 4-layer cookie banner removal, Spaces, and pinch-to-summarize grounded AI — with zero accounts, zero analytics SDKs, and Apache-2.0 open source.

### Timely Angle (Arc Search Dec 22 Sunset)
With Arc Search leaving Google Play on December 22, 2026 — and most new indie browsers launching Mac- and iOS-only — Focal gives Android users a calm, gesture-first home built natively for 120Hz displays, complete with Pinch-to-Summarize, Spaces, native Android passkeys, and built-in Rust adblocking and cookie banner removal.

---

## Key Facts

| Attribute | Detail |
| :--- | :--- |
| **Platform** | Native Android 10–16 (`compileSdk 36` / `targetSdk 36`; `arm64-v8a`, `x86_64`) |
| **Package Size** | `9.61 MiB` (`10,078,779` bytes — `arm64-v8a` R8 release APK with embedded ART Baseline & Startup Profile) |
| **Stack** | Kotlin, Jetpack Compose, AGSL `RuntimeShader`s, Rust (`adblock-rust` over JNI) |
| **Visual System** | Achromatic Optical Smoked Glass (`Allo Variable` + `Switzer Variable`) |
| **Privacy** | Zero accounts, zero analytics/crash SDKs, `Sec-GPC: 1`, 4-layer Cookie Banner Shield, on-demand Camera/Mic/Location runtime permissions, SafeBrowsing disabled, audited `PRIVACY.md` |
| **AI Model** | On-device summarization first; optional free BYOK Gemini / OpenRouter `:free` with `§` paragraph citations |
| **Updates** | Native in-app `PackageInstaller` self-updates with `SHA256SUMS.txt` + signing-certificate verification |
| **Roadmap (`TODO.md`)** | Bookmarks HTML/JSON import/export, Custom Tabs, and E2EE Sync Relay / Desktop Bridge |

---

## Verified Head-to-Head Benchmarks (Android 16)

Measured on Android 16 (Pixel 6 AVD, 4-core KVM, 4 GB RAM, ART `speed-profile` compiled across all 4 browsers) comparing **Focal** (`v0.2.6` arm64 release APK `9.61 MiB`; runtime metrics from the full 4-browser head-to-head session on the same System WebView 133 + startup path with adblock & cookie banner removal ON), **Chrome 133**, **Brave 1.100.62**, and **Firefox 161.0.1**. Cold launch is the 5-trial median (`am start -W` TTID; Compose `reportFullyDrawn()` in `966 ms`, and `649 ms` TTID / `769 ms` fully drawn on uncontested KVM nodes); `Focal` RAM includes full System WebView sandboxed renderer PSS (measured under the prior 2-tab LRU cap before `v0.2.6` scaled live-tab retention by device RAM to 3–12 tabs).

| Metric | **Focal** | **Chrome 133** | **Brave 1.100** | **Firefox 161** |
| :--- | :---: | :---: | :---: | :---: |
| **Disk (arm64 release APK, v0.2.6)** | **9.61 MiB** | ~210 MB | 203 MB | 131 MB |
| **Cold Launch (5-trial median TTID)** | **795 ms** | 1,550 ms | 1,077 ms | 1,338 ms |
| **RAM — 1 / 5 / 8 Tabs (Total PSS)** | **255 / 388 / 447 MB** | 294 / 584 / 700 MB | 366 / 625 / 736 MB | 483 / 803 / 910 MB |
| **Warm Tab Open (median of 5 sites)** | **393 ms** | 979 ms | 722 ms | 455 ms |
| **Page First Paint (median of 4 live HTTPS sites)** | **1.52 s** | 2.96 s | 2.77 s | 1.85 s |
| **Speedometer 3.1 (higher is better)** | **5.33 ± 0.27** | 4.71 ± 0.31 | 5.90 ± 0.18 | 7.15 ± 0.37 |
| **Automatic Cookie Banner Removal** | **Built-in (4-layer, default ON)** | None | Shields | Partial |

---

## 5-Minute Reviewer’s Guide

1. **Install (`30s`)**: Grab `focal-arm64-v8a.apk` (`9.61 MiB`) from GitHub Releases. Notice cold launch opens straight into the native Smoked Glass search sheet above your keyboard with zero onboarding walls or sign-in prompts — 1.95× faster than Chrome and 1.35× faster than Brave.
2. **Test Double-Space Site Search (`30s`)**: Type `gh  ` (two spaces), `im  `, or `wi  ` to morph into a scoped site chip; try `180 lbs in kg` for instant offline evaluation.
3. **Feel Adaptive Smoked Glass & Cookie Shield (`60s`)**: Open `worksinprogress.co` and watch Focal automatically reject the cookie consent banner with zero scroll-lock, then open a dark site to see the 180ms Alabaster ↔ Smoked OLED crossfade.
4. **Pinch-to-Summarize (`60s`)**: On any long article, pinch two fingers inward past 68% to trigger the AGSL hourglass warp into a grounded summary sheet. Tap any `§` citation pill to jump directly to the source paragraph.
5. **120Hz Tab Deck & Spaces (`60s`)**: Tap `[Tabs]` to flick across cards with critically damped springs, swipe up to close, switch `Personal` / `Work` / `Reading` Spaces, or tap `◎ Private` for an ephemeral RAM-only session.
6. **Rust Adblock, Element Zapper & On-Demand Permissions (`45s`)**: Tap `···` → **Site Settings** to inspect live blocked tracker counts from `adblock-rust`, tap **Hide Elements** to zap any nagging modal permanently, and verify that Camera, Microphone, and Location permissions are requested from Android strictly on demand after you approve a site's prompt inside Focal.
