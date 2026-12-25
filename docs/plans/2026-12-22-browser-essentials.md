# Browser Essentials: Improvement List and Status

**Date:** 2026-12-22
**Baseline:** Focal `v0.3.2` (`d677eed`)
**Release:** `v0.3.3`

## Method

1. Used `v0.3.2` on an Android emulator and wrote down what failed or felt slow.
2. Compared it with Chrome, Safari, Firefox, Brave and Vivaldi on Android and iOS (links at the end).
   Then compared it with the newer browsers that followed Arc: Lens, Search, Ardia, Zen, Quiche, Surf, Candy, Ark and others.
3. Fixed broken web behaviour first, then added the features that most other browsers have.

Status: **Done** = built and tested for this release. **Next** = recommended. **Later** = useful, lower value or higher cost.

## What was broken in v0.3.2

| # | Area | Problem | Fix | Status |
| :-- | :-- | :-- | :-- | :-- |
| 1 | Usability | The fullscreen button in web video did nothing | Real fullscreen with hidden system bars. Rotates to match the video. Back exits | Done |
| 2 | Usability | `window.open` and `target=_blank` replaced the current page, which breaks many sign-in and payment pages | Pages open a real tab with a working `opener`. `window.close()` and Back return to the first page | Done |
| 3 | Privacy | No pop-up ad handling was possible | Windows opened by script are checked against the ad blocker before they show | Done |
| 4 | Usability | Sites with an HTTP password (routers, NAS, staging sites) could not be opened | Sign-in sheet, with a warning on unencrypted pages | Done |
| 5 | Design | Page dialogs used the grey system style | Smoked Glass sheet. The third dialog in a row offers "Block more dialogs" | Done |
| 6 | Design | White pages had a black bar behind the status icons | The strip and icons follow the page | Done |
| 7 | Usability | Search offered to "Switch" to the tab already on screen | The current tab is left out | Done |
| 37 | Usability | A file link opened from another app could show an empty tab and never download (also in v0.3.2) | Downloads wait until the tab is ready to receive them. The empty tab closes afterwards | Done |
| 38 | Design | In a custom tab, the page could paint over the toolbar (Android 35) | The toolbar draws above the page | Done |
| 39 | Design | About 450 ms of black when a pop-up closed (found while building this release) | The page colour stays until the first page draws | Done |

## Performance

| # | Improvement | Seen in | Status |
| :-- | :-- | :-- | :-- |
| 8 | Back/forward page cache for the visible tab: 0 to 2 pages by device memory, dropped after 3 minutes, in the background, and under memory pressure | Chrome, Safari, Firefox | Done, see "Tests" |
| 9 | One copy of the 98 KB theme script in the app instead of several | Own finding | Done |
| 10 | `androidx.webkit` 1.13 to 1.18: supported async start-up, per-site data deletion | Platform | Done |
| 11 | Prerender the top search result or typed address | Chrome | Later: extra data use and ad-block timing risk |
| 12 | Startup and scroll benchmarks on a real phone for each release | Own finding | Next |

## Usability

| # | Improvement | Seen in | Status |
| :-- | :-- | :-- | :-- |
| 13 | Search all open tabs, across Spaces, from the tab switcher | Chrome, Safari, Firefox | Done |
| 14 | Live search suggestions (off by default, never in private tabs) | All | Done |
| 15 | Long-press Back or Forward for a history list | Chrome, Safari, Firefox | Done |
| 16 | Stop button while a page loads | All | Done |
| 17 | Clear cookies and storage for one site | Brave (Shred), Firefox | Done |
| 18 | Add to Home Screen | All | Done |
| 19 | Listen to an article in Reader, with on-device voices first | Safari, Chrome, Edge | Done |
| 20 | "Set as Default Browser" shortcut in Settings | All | Done |
| 21 | Long-press the tab button: New Tab, New Private Tab, Reopen Closed Tab, Close | Chrome, Safari, Firefox | Done |
| 22 | Pinned tabs that auto-tidy never closes | Chrome 144, Vivaldi | Not planned: the owner does not find it useful |
| 23 | Rename a download and choose its folder | Firefox 153 | Done in v0.4.2, with opt-in AI names |
| 24 | Search inside Settings | Brave | Done in v0.4.0 |
| 25 | Filter history by site | Chrome (in development) | Later |
| 26 | Voice and QR code input in search | Chrome, Firefox | Later: needs a camera flow |
| 27 | Automatic picture-in-picture when leaving fullscreen video | Brave, Chrome | Done in v0.4.0 |
| 28 | Installed web apps in their own window | Chrome, Safari 26 | Done in v0.4.3 |
| 29 | "Notify me" when a page changes | Safari 27 | Later: background work costs battery |

## Design

| # | Improvement | Seen in | Status |
| :-- | :-- | :-- | :-- |
| 30 | Rounded, bordered pop-up menus that stand apart from the sheet below | Own finding | Done |
| 31 | Reader highlights the paragraph being read and scrolls to it | Edge, Safari | Done |
| 32 | Reader control row stays on one line on 412 dp phones | Own finding | Done |
| 33 | Choose which actions appear in the page menu | Brave, Firefox 155 | Next |
| 34 | Force zoom on pages that block it (accessibility) | Chrome, Firefox, Samsung | Done in v0.4.4, off by default |
| 35 | Vertical tab list on tablets | Chrome (in development) | Later: Focal has an adaptive sidebar already |
| 36 | Automatic tab topics | Safari 27 | Later: Spaces cover the main need |

## What the newer browsers do

**Arc Search leaves Google Play on December 22, 2026.** Installed copies become basic browsers without AI or sync. Focal already has its main ideas on Android: search first, pinch to summarize, tabs that tidy themselves. Focal has no Arc import.

| # | Idea | Seen in | Status in Focal |
| :-- | :-- | :-- | :-- |
| 40 | Small window for links from other apps | Arc, Zen, Ardia, Search, Surf, Candy | Done: Quick Window, off by default |
| 41 | Copy an article as Markdown | Lens | Done, in Reader |
| 42 | Hide AI answers on result pages | Quiche | Done for DuckDuckGo, Google and Brave, off by default |
| 43 | Keep tabs with a half-filled form out of auto-tidy | Lens | Already in Focal |
| 44 | Preview a link before opening it | Arc, Zen, Ardia, Lens, Candy | Already in Focal: Link Peek |
| 45 | Hide page elements for good | Arc, Zen, Lens | Already in Focal: Hide Elements |
| 46 | Snooze a tab until a chosen time | Candy | Next |
| 47 | Paste and Search, Scroll to Bottom on a long press | Quiche | Paste and Search done in v0.4.4. Scroll to Bottom is not planned |
| 48 | Private full-text search of pages you visited | Candy | Not planned: the owner finds it too privacy invasive |
| 49 | Your own CSS for a site | Arc, Zen, Lens, Search | Later |
| 50 | Rules that open some sites in a chosen Space | Arc, Search, Ardia | Later |
| 51 | Two pages side by side on tablets and foldables | Zen, Ardia, Search, Surf, Dejavu | Later |
| 52 | Extensions | Candy, Ark (both use Firefox's engine) | Not possible with Android System WebView |

"Search" and Ardia are mainly desktop browsers. Search has an iPhone beta. Ardia has an iPhone beta and an early Android build. Zen has no phone app of its own, but Dejavu and Sideraven bring its layout to Android.

## Kept out on purpose

- Site-colour chrome, extra font packs, Sync, Desktop Bridge and bookmark import/export (owner decisions in [`AGENTS.md`](../../AGENTS.md)).
- Suggestions on by default. Text would leave the device before the user submits it.

## Design notes

- **Page dialogs never use the event flow.** They go through `EngineSessionUiHost`, which only the visible tab has. `PagePromptQueue` answers every prompt exactly once. A missed answer would freeze the page.
- **The page cache is on only for the visible regular tab.** It is off for private tabs, so a closed private page is not kept.
- **On-device voices.** Google's "default for this language" voices report offline use but can go online. `ReaderVoiceChoice` skips them. Private articles use an on-device voice or none.
- **Quick Window reuses the custom tab screen** in its own task. The link router has an empty `taskAffinity`, otherwise Android brings Focal's own window forward and Back does not return to the calling app.
- **Downloads use `downloadRequests`, not `events`.** `events` drops anything sent before the screen listens.
- **Bar colour sampling waits for `whenReadyToDraw`** and samples again after 900 ms, so it never keeps a colour taken during a fade.
- **Features that need a recent WebView** (page cache, per-site deletion) check for support first and fall back.

## Tests

Emulators: Android 15 (WebView 124) and Android 17 (WebView 149).

| Check | Result |
| :-- | :-- |
| Unit and Robolectric tests | 527 passed, 0 failed, 0 compiler warnings |
| R8 release build | Builds. 15 KB smaller than v0.3.2 (x86_64), with all of the above included |
| Back to a cached page (Wikipedia, one run, WebView 149) | 44 ms. Reloads took 224 and 439 ms |
| File link from another app | 8 of 8 downloaded (cold and warm, fast and slow server). Before: the fast ones failed |
| Pop-up closes | One black frame in 1 of the last 10 runs. Before: about 450 ms every time |
| Quick Window | Opens, Back returns to the calling app, "Open in Focal" keeps the page |
| Hide AI Answers | DuckDuckGo result page loads without the AI answer |
| Copy as Markdown, Listen, tab search, sign-in, page dialogs, fullscreen video, Add to Home Screen, Clear Site Data | Work |

Not tested:

- A real phone. Emulator timings only show the direction.
- The page cache with two pages. Both emulators have 4 GB, which allows one.
- Listen in a private tab, and the arrow that copies a suggestion into the search field.
- Google and Brave result pages with Hide AI Answers. Their addresses respond, but only DuckDuckGo was checked on screen.

WebView 124 has no page cache, so Focal reloads there as before.

## Sources

- Chrome: [pinned tabs](https://www.androidauthority.com/google-chrome-android-pinned-tabs-3640703/), [vertical tabs and smaller address bar](https://www.androidheadlines.com/2026/10/chrome-for-android-is-quietly-preparing-vertical-tabs-and-a-smaller-address-bar.html), [Chrome 139](https://9to5google.com/2025/08/14/chrome-139-android/)
- Safari: [iOS 26](https://www.macrumors.com/guide/ios-26-safari-features/), [iOS 27](https://www.macrumors.com/guide/ios-27-safari/)
- Firefox for Android: [151](https://www.firefox.com/firefox/android/151.0/releasenotes/), [152](https://www.firefox.com/firefox/android/152.0/releasenotes/), [153](https://www.firefox.com/firefox/android/153.0/releasenotes/), [155](https://www.firefox.com/firefox/android/155.0/releasenotes/)
- [Brave for Android](https://brave.com/whats-new/android/)
- [Vivaldi for Android](https://vivaldi.com/blog/android/)
- Newer browsers: [byearc comparison](https://byearc.com/), [Lens](https://apps.apple.com/us/app/lens-simple-private-browser/id6817076945), [Search](https://byearc.com/browsers/search-browser), [Ardia](https://byearc.com/browsers/ardia), [Zen release notes](https://zen-browser.app/release-notes/), [Quiche](https://quiche.industries/browser/whatsnew/), [Candy](https://github.com/sk2andy/candy-browser), [Ark](https://byearc.com/browsers/ark)
- [Arc sunset dates](https://resources.arc.net/hc/en-us/articles/44412972248471-Arc-Sunset-Key-Dates-and-What-to-Expect)
- [Brave Search without AI](https://cybernews.com/news/brave-search-ai-free-safe-search-options/)
- [AndroidX WebKit releases](https://developer.android.com/jetpack/androidx/releases/webkit)
