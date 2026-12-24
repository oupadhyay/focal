# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability in Focal (Android app, Rust JNI adblock engine, MV3 Desktop Extension, or E2EE Sync Relay), please report it responsibly via **[GitHub Security Advisories](https://github.com/oupadhyay/focal/security/advisories/new)** on `oupadhyay/focal` rather than opening a public issue.

Please include:
- A clear description of the issue and affected component/version.
- Steps to reproduce or a minimal proof of concept.
- Potential impact (e.g., Private Aperture data leak, E2EE bypass, intent hijacking, native memory safety).

---

## Security Architecture Highlights

### 1. In-App Self-Update Verification
When Focal updates itself in-app from GitHub Releases (`FocalReleaseUpdater`):
- **HTTPS-only transport**: Every API call, asset download, and redirect hop strictly enforces `https://`.
- **SHA-256 verification**: Downloads are hashed on-the-fly and verified against the release's `SHA256SUMS.txt` manifest before staging.
- **On-device package & signature check**: Before committing to Android's `PackageInstaller.Session`, Focal inspects the downloaded APK via `PackageManager.getPackageArchiveInfo` to confirm `packageName == "app.focal"`, monotonic `longVersionCode > installedVersionCode`, and a signing certificate that is either the installed one or the Focal release certificate with the installed one in its signed key history.

### 2. Zero-Account E2EE Continuity (`Focal Bridge`)
> *Note: Disabled in `v0.2.0` release builds (`FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED = false`) and deferred in [`TODO.md`](TODO.md).*
- Pairing secrets are 256-bit CSPRNG values (`focal-pair://v1?secret=<base64url>`) verified out-of-band via an explicit 4-part Short Authentication String (SAS) confirmation modal before joining any relay room.
- Session keys and opaque room IDs are derived via `HKDF-SHA256`.
- Every message is encrypted with `AES-256-GCM` bound to `AAD = roomId` with per-sender monotonic anti-replay counters.
- Cleartext `ws://` / `http://` relays are rejected; Android stores the pairing secret sealed under `AndroidKeyStore`.

### 3. Rust JNI FFI Safety
- Every JNI entrypoint in [`core/adblock-rust/rust/src/jni_bridge.rs`](core/adblock-rust/rust/src/jni_bridge.rs) wraps Rust execution in `std::panic::catch_unwind` with `panic = "unwind"` so native panics never abort the Android process across the C-ABI boundary.

### 4. WebView Hardening
- `allowFileAccess = false`, `allowContentAccess = false`, `allowFileAccessFromFileURLs = false`, and `allowUniversalAccessFromFileURLs = false` are enforced on every WebView instance.
- Private Aperture (`◎`) uses an isolated ephemeral WebView profile (`focal_ephemeral`) with zero Room/disk persistence.
- **HTTPS-First Mode (default ON)**: Eligible `http://` GET navigations (excluding `localhost`, `.localhost`, `.local`, single-label hosts, private/loopback/link-local/CGNAT IPs, and non-80 ports) are opportunistically upgraded to `https://` in [`HttpsFirstPolicy.kt`](core/engine-webview/src/main/kotlin/app/focal/engine/webview/HttpsFirstPolicy.kt) and [`WebViewSession.kt`](core/engine-webview/src/main/kotlin/app/focal/engine/webview/WebViewSession.kt). On connection/TLS/SSL error, 3 s timeout, or redirect-back loop, Focal silently falls back to the original `http://` URL (never on `OFFLINE`, `DNS_FAILURE`, or `ERR_NETWORK_CHANGED`) and remembers the host strictly in RAM (256-entry LRU, 1 h TTL, isolated between regular and Private Aperture sessions, wiped on exit and Clear Browsing Data). Originally `https://` URLs remain strictly fail-closed and **never** downgrade or bypass TLS errors.
- `android:usesCleartextTraffic="true"` is enabled solely for user-initiated web browsing inside WebView (`http://` links, HTTPS-First fallbacks on HTTP-only hosts, `localhost`/LAN devices, and captive portals) and user-initiated downloads. Every first-party control-plane client (`FocalReleaseUpdater`, `AdblockFilterListManager`, `UrlConnectionCloudTransport`, and `SyncRelaySessionManager`) enforces `https://` / `wss://` in code with automatic redirect following disabled, and `FaviconCache` blocks `https://` → `http://` redirect downgrades.

---

## Release Signing Key

Releases up to and including `v0.4.0` are signed with the public dev keystore described below. Anyone can sign an APK with that key, so it proves nothing about who built an APK. Releases from `v0.4.1` on are signed with a private release key:

- **SHA-256 fingerprint of the release certificate**: `eafb09527274364b0270e90045982330d298d0a769a1bd9443cabb49003826ab`
- **Key history**: `app/focal-release.lineage` is a public file, signed by both keys, that lets Android install a release-key APK over a dev-key APK and keep its data. After that, Android refuses APKs signed with the dev key.
- **Order**: the updater in versions before `v0.4.0` refuses any change of certificate. `v0.4.0` still uses the dev key but accepts the new one. `v0.4.1` is the first release with `focal.signWithReleaseKey=true` in `gradle.properties`. A person who skips `v0.4.0` must install the newer APK from GitHub once by hand; Android keeps their data.
- **Storage**: the private key and its password are secrets (`FOCAL_RELEASE_KEYSTORE_BASE64`, `FOCAL_RELEASE_KEYSTORE_PASSWORD`) of the `release` GitHub environment. Only the publish job reads them. That job runs `scripts/sign-release.sh` and no build tools.
- **Never go back**: keep `focal.signWithReleaseKey=true` and do not publish a dev-signed APK again. Installed copies would refuse it.

---

## Important Note on the Repository Signing Keystore (`app/focal-dev.keystore`)

To enable reproducible CI builds and seamless in-place upgrades across community/dev releases, this repository intentionally includes a **public deterministic development signing keystore** at `app/focal-dev.keystore`:

- **Certificate DN**: `CN=Focal Dev Debug, O=Focal Browser, C=US`
- **SHA-256 Fingerprint**: `1376db20cd4ca10c52d0a50dd6e078fc1b8c30f6145f82ed3ef40c3e03203b1f`

Because this dev keystore is public in the repository:
- **Official builds** from `oupadhyay/focal` GitHub Releases should only be installed directly from [`github.com/oupadhyay/focal/releases`](https://github.com/oupadhyay/focal/releases) (or via Focal's verified in-app updater).
- **Production forks / Play Store / F-Droid maintainers** should generate and inject their own private release signing keystore (never committed to git — `*.jks` and `*.keystore` are ignored by `.gitignore` except `app/focal-dev.keystore`).
