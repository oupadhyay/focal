# Focal Roadmap & Post-v0.2.0 TODO

Planned features and improvements intentionally deferred beyond `v0.2.0` to keep the release focused, fast, and clean:

## Browsing & Migration
- [ ] **Bookmarks Import & Export**: Standard Netscape HTML and JSON bookmark import/export inside [`BookmarksSheet`](feature/spaces/src/main/kotlin/app/focal/feature/spaces/BookmarksSheet.kt) for migrating from Chrome, Brave, Firefox, and Arc Search.
- [x] **Android Custom Tabs (`CustomTabsService`)**: Minimal v1 in-app Custom Tabs host (`FocalIntentRouterActivity`, `FocalCustomTabsService`, `FocalCustomTabActivity`) so links tapped in third-party apps open inside a lightweight Smoked Glass Focal sheet in the caller's task — shipped in `v0.2.7` *(caller toolbar tinting, custom action buttons/menu items, navigation callbacks, and partial-height sheets remain deferred)*.

## Adblock & Privacy
- [x] **Automatic Background Adblock Filter-List Updates**: Periodic idle/unmetered `WorkManager` refresh for enabled community lists in [`AdblockFilterListManager`](core/adblock-rust/src/main/kotlin/app/focal/adblock/AdblockFilterListManager.kt) (daily over unmetered Wi-Fi when battery isn't low, skipping unchanged `.dat` recompiles, toggleable in settings, with `EasyList Cookie` enabled by default alongside the built-in 4-layer Cookie Banner Shield — shipped in `v0.2.5`).

## Multi-Device Sync & Desktop Bridge (Deferred)
- [ ] **Cloudflare Worker E2EE Sync Relay**: Re-enable [`FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED`](app/src/main/kotlin/app/focal/FocalFeatureFlags.kt) once a hosted relay (or guided self-host setup flow for [`sync-relay/`](sync-relay/README.md)) is deployed.
- [ ] **Desktop Bridge (`desktop-extension/`) Store Listings**: Bump `desktop-extension/manifest.json` and publish to Chrome Web Store and Firefox Add-ons (AMO) instead of manual `.zip` sideloading.

## Distribution (Optional / Future)
- [x] **Private Release Signing Key**: CI signs releases with a private key instead of `app/focal-dev.keystore` — shipped in `v0.4.1` (see "Release Signing Key" in [`SECURITY.md`](SECURITY.md)).
- [ ] **Store Flavors**: If opening up public multi-user Play Store or F-Droid distribution, evaluate splitting optional Google ML Kit / Play Services Credential Manager into a non-FOSS flavor.
