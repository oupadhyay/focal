//! `focal_adblock` — Focal's native Rust ad/tracker blocker, pre-paint cosmetic CSS engine,
//! and `"Where Does This Go"` URL canonicalizer over zero-unwind JNI.
//!
//! Built on Brave's `adblock` engine (compiled in multi-threaded `Send + Sync` mode without
//! `single-thread`) for `< 0.2ms` subresource interception inside Android WebView's background
//! Chromium I/O worker pool while preserving Focal's 120Hz (`8.33ms`) frame budget.

pub mod jni_bridge;
pub mod url_cleaner;

pub use url_cleaner::{
    clean_tracking_url, clean_url, is_tracking_param, registered_exact_tracker_param_count,
    CleanedUrlResult,
};

use adblock::engine::DeserializationError;
use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::{MimeType, PermissionMask, Resource, ResourceType};
use adblock::Engine;
use std::collections::BTreeSet;
use std::fmt;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::RwLock;

/// Embedded starter EasyList + EasyPrivacy + Peter Lowe + uBlock Origin baseline rules.
///
/// Provides immediate zero-network-fetch protection on cold install before the background
/// filter updater downloads or deserializes an expanded `.dat` snapshot.
pub const STARTER_FILTER_RULES: &[&str] = &[
    // --- Major Ad Exchanges, Programmatic SSPs & Ad Servers (EasyList / Peter Lowe) ---
    "||doubleclick.net^",
    "||googlesyndication.com^",
    "||googleadservices.com^",
    "||adservice.google.com^",
    "||moatads.com^",
    "||adnxs.com^",
    "||adsrvr.org^",
    "||criteo.com^",
    "||criteo.net^",
    "||rubiconproject.com^",
    "||pubmatic.com^",
    "||openx.net^",
    "||casalemedia.com^",
    "||indexexchange.com^",
    "||smartadserver.com^",
    "||adform.net^",
    "||amazon-adsystem.com^",
    "||media.net^",
    "||yieldmo.com^",
    "||sharethrough.com^",
    "||triplelift.com^",
    "||33across.com^",
    "||sovrn.com^",
    "||lijit.com^",
    "||bidswitch.net^",
    "||teads.tv^",
    "||taboola.com^",
    "||trc.taboola.com^",
    "||outbrain.com^",
    "||widgets.outbrain.com^",
    "||mgid.com^",
    "||revcontent.com^",
    "||zedo.com^",
    "||serving-sys.com^",
    "||2mdn.net^",
    "||adroll.com^",
    "||PopAds.net^",
    // --- Cross-Site Analytics, Session Replay & Behavioral Trackers (EasyPrivacy) ---
    "||google-analytics.com^",
    "||googletagmanager.com^",
    "||googletagservices.com^",
    "||scorecardresearch.com^",
    "||quantserve.com^",
    "||hotjar.com^",
    "||static.hotjar.com^",
    "||fullstory.com^",
    "||rs.fullstory.com^",
    "||mouseflow.com^",
    "||crazyegg.com^",
    "||clarity.ms^",
    "||mixpanel.com^",
    "||api-js.mixpanel.com^",
    "||cdn.segment.com^",
    "||api.segment.io^",
    "||amplitude.com^",
    "||cdn.amplitude.com^",
    "||heapanalytics.com^",
    "||logrocket.io^",
    "||bugsnag.com^$third-party",
    "||bat.bing.com^",
    "||connect.facebook.net/*/fbevents.js$script,third-party",
    "||facebook.com/tr^$image,ping,xmlhttprequest,third-party",
    "||analytics.tiktok.com^",
    "||static.ads-twitter.com^",
    "||ads-api.twitter.com^",
    "||snap.licdn.com^",
    "||px.ads.linkedin.com^",
    "||sc-static.net/scevent.min.js$script,third-party",
    "||ct.pinterest.com^",
    "||events.redditmedia.com^",
    "||alb.reddit.com/snoo.gif",
    "||omtrdc.net^$third-party",
    "||2o7.net^$third-party",
    "||demdex.net^$third-party",
    "||everesttech.net^$third-party",
    "||krxd.net^$third-party",
    "||bluekai.com^$third-party",
    "||exelator.com^$third-party",
    "||rlcdn.com^$third-party",
    "||tapad.com^$third-party",
    "||branch.io^$third-party",
    "||app.link^$ping,xmlhttprequest,third-party",
    // --- Generic Path / Resource-Specific Network Rules ---
    "/pagead/js/adsbygoogle.js",
    "/ads/ad-banner.$image,script,subdocument",
    "/adserver/impression?$image,ping,xmlhttprequest,third-party",
    "/pixel/tracker.gif$image,third-party",
    // --- Exceptions to the community lists ---
    // The OneTrust script loads, so its country lookup must work too. Without an answer it never
    // reports a consent state, and parts of sites that wait for it fail (npr.org audio player).
    "@@||geolocation.onetrust.com/cookieconsentpub/",
    // --- Pre-Paint Cosmetic Hide Rules (Generic + Attribute Selectors) ---
    "##.ad-slot",
    "##.ad-banner",
    "##.ad-container",
    "##.advertisement",
    "##.sponsored-content",
    "##.taboola-widget",
    "##.outbrain-tm",
    "###ad-leaderboard",
    "###google_ads_frame",
    "##[id^=\"google_ads_iframe\"]",
    // No bare `[data-ad-slot]` or `[data-ad-client]` rule: nba.com puts `data-ad-slot` on the
    // container of its whole main column. `ins.adsbygoogle` covers the AdSense units.
    "##ins.adsbygoogle",
    "##iframe[src*=\"doubleclick.net\"]",
    // EasyList hides the ad in this box but leaves its close button on the page.
    "techcrunch.com##.wp-block-group--ads-footer",
];

/// Curated, high-precision Consent Management Platform (CMP) & cookie-banner filter rules.
///
/// Compiled once into a dedicated immutable `cookie_engine` inside [`FocalAdblockEngine`] so
/// toggling `include_cookie_banners` is strictly `O(1)` without recompiling `.dat` snapshots.
///
/// Safety & performance invariants:
/// - Every network rule is strictly scoped with `$third-party` so visiting first-party CMP vendor
///   sites (e.g. `onetrust.com`, `cookiebot.com`, `iubenda.com`) is never broken.
/// - Every cosmetic rule is an `O(1)` `#id` or unique CMP `.class` selector (zero `:has()`,
///   zero `*`, zero attribute-substring selectors) to preserve Focal's 120Hz pre-paint budget.
pub const COOKIE_STARTER_RULES: &[&str] = &[
    // --- OneTrust / Optanon / CookiePro ($third-party) ---
    // `cdn.cookielaw.org` and `cookie-cdn.cookiepro.com` are not here on purpose. Sites can
    // wait for this script, so EasyList Cookie blocks it only on listed sites. The cosmetic rules
    // below hide the banner instead.
    "||cdn-ukwest.onetrust.com^$third-party",
    "||cdn-apac.onetrust.com^$third-party",
    "||cdn-emea.onetrust.com^$third-party",
    "||cdn.onetrust.com^$third-party",
    "||privacyportal.onetrust.com^$third-party",
    "||optanon.blob.core.windows.net^$third-party",
    "||cookiepro.blob.core.windows.net^$third-party",
    // --- Cookiebot ($third-party) ---
    "||consent.cookiebot.com^$third-party",
    "||consentcdn.cookiebot.com^$third-party",
    "||consent.cookiebot.eu^$third-party",
    "||consentcdn.cookiebot.eu^$third-party",
    // --- Didomi ($third-party) ---
    "||sdk.privacy-center.org^$third-party",
    "||api.privacy-center.org^$third-party",
    "||cdn.privacy-center.org^$third-party",
    "||cdn.didomi.io^$third-party",
    // --- Quantcast Choice / InMobi CMP ($third-party) ---
    "||cmp.quantcast.com^$third-party",
    "||quantcast.mgr.consensu.org^$third-party",
    "||choice.inmobi.com^$third-party",
    "||cmp.inmobi.com^$third-party",
    // --- TrustArc / TRUSTe ($third-party) ---
    "||consent.trustarc.com^$third-party",
    "||consent-pref.trustarc.com^$third-party",
    "||consent-st.trustarc.com^$third-party",
    "||choices.trustarc.com^$third-party",
    "||choices.truste.com^$third-party",
    // --- Sourcepoint ($third-party) ---
    "||cdn.privacy-mgmt.com^$third-party",
    "||mms.sp-prod.net^$third-party",
    "||wrapper-api.sp-prod.net^$third-party",
    "||ccpa.sp-prod.net^$third-party",
    "||sourcepoint.mgr.consensu.org^$third-party",
    // --- Usercentrics ($third-party) ---
    "||app.usercentrics.eu^$third-party",
    "||web.cmp.usercentrics.eu^$third-party",
    "||privacy-proxy.usercentrics.eu^$third-party",
    "||api.usercentrics.eu^$third-party",
    "||aggregator.service.usercentrics.eu^$third-party",
    "||v1.api.service.cmp.usercentrics.eu^$third-party",
    // --- CookieYes ($third-party) ---
    "||cdn-cookieyes.com^$third-party",
    "||client.cookieyes.com^$third-party",
    "||log.cookieyes.com^$third-party",
    "||directory.cookieyes.com^$third-party",
    // --- Osano ($third-party) ---
    "||cmp.osano.com^$third-party",
    "||tattle.api.osano.com^$third-party",
    // --- Iubenda ($third-party) ---
    "||cdn.iubenda.com/cs/$third-party",
    "||cs.iubenda.com^$third-party",
    "||idb.iubenda.com^$third-party",
    // --- Termly ($script,third-party) ---
    "||app.termly.io/embed.min.js$script,third-party",
    "||app.termly.io/resource-blocker/$script,third-party",
    // --- Transcend ($third-party) ---
    "||transcend-cdn.com/cm/$third-party",
    "||cdn.transcend.io/cm/$third-party",
    // --- Ketch ($third-party) ---
    "||global.ketchcdn.com^$third-party",
    "||cdn.ketchjs.com^$third-party",
    // --- Civic Cookie Control ($third-party) ---
    "||cc.cdn.civiccomputing.com^$third-party",
    "||apikeys.civiccomputing.com^$third-party",
    // --- CookieScript ($third-party) ---
    "||cdn.cookie-script.com^$third-party",
    "||geo.cookie-script.com^$third-party",
    "||report.cookie-script.com^$third-party",
    // --- Axeptio ($third-party) ---
    "||static.axept.io^$third-party",
    "||client.axept.io^$third-party",
    "||api.axept.io^$third-party",
    // --- ConsentManager ($third-party) ---
    "||consentmanager.net^$third-party",
    "||cdn.consentmanager.net^$third-party",
    "||delivery.consentmanager.net^$third-party",
    "||consentmanager.mgr.consensu.org^$third-party",
    // --- Google Funding Choices ($third-party) ---
    "||fundingchoicesmessages.google.com^$third-party",
    "||fundingchoices.google.com^$third-party",
    // --- Klaro / Complianz / Borlabs / Tarteaucitron & Major Third-Party CMP Scripts ---
    "||cdn.kiprotect.com/klaro/$script,third-party",
    "||cdn.jsdelivr.net/npm/klaro^$script,third-party",
    "||unpkg.com/klaro^$script,third-party",
    "||complianz.io/wp-content/plugins/complianz-gdpr/$script,third-party",
    "||cdn.complianz.io^$script,third-party",
    "||cdn.borlabs.io^$script,third-party",
    "||tarteaucitron.io/load.js$script,third-party",
    "||cdn.jsdelivr.net/npm/tarteaucitronjs^$script,third-party",
    "||cdnjs.cloudflare.com/ajax/libs/tarteaucitronjs/$script,third-party",
    "||cdn.jsdelivr.net/npm/cookieconsent^$script,third-party",
    "||cdnjs.cloudflare.com/ajax/libs/cookieconsent/$script,third-party",
    "||cdnjs.cloudflare.com/ajax/libs/cookieconsent2/$script,third-party",
    "||cdn.cookiefirst.com^$third-party",
    "||consent.cookiefirst.com^$third-party",
    "||consent.trustcommander.net^$third-party",
    "||cdn.trustcommander.net^$third-party",
    "||cmp.uniconsent.com^$third-party",
    "||consent.cookiehub.net^$third-party",
    // --- O(1) Pre-Paint Cosmetic Hide Rules (Unique CMP #id and .class only) ---
    "###onetrust-consent-sdk",
    "###onetrust-banner-sdk",
    "###onetrust-pc-sdk",
    "##.onetrust-pc-dark-filter",
    "###CybotCookiebotDialog",
    "###CybotCookiebotDialogBodyUnderlay",
    "###didomi-host",
    "###didomi-popup",
    "###didomi-notice",
    "##.didomi-popup-backdrop",
    "##.qc-cmp2-container",
    "##.qc-cmp2-ui",
    "###truste-consent-track",
    "###consent_blackbar",
    "##.truste_overlay",
    "##.truste_box_overlay",
    "###usercentrics-root",
    "##.cky-consent-container",
    "##.cky-overlay",
    "###cmplz-cookiebanner-container",
    "##.cmplz-cookiebanner",
    "##.cmplz-overlay",
    "###klaro",
    "##.osano-cm-window",
    "##.osano-cm-dialog",
    "###iubenda-cs-banner",
    "##.fc-consent-root",
    "##.fc-dialog-overlay",
    "###cookie-law-info-bar",
    "###cookiescript_injected",
    "###cookiescript_injected_wrapper",
    "###BorlabsCookieBox",
    "##.cc-window",
    "###axeptio_overlay",
    "###tarteaucitronRoot",
    "###tarteaucitronAlertBig",
    "###cmpwrapper",
    "###cmpbox",
    "###ccc-notify",
    "###moove_gdpr_cookie_info_bar",
];


/// Outcome of evaluating a subresource or navigation URL against [`FocalAdblockEngine`].
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct BlockDecision {
    /// `true` when the request should be blocked (or replaced by `redirect_body`).
    pub matched: bool,
    /// `true` when matched by an `$important` rule (cannot be overridden by `@@` exceptions).
    pub important: bool,
    /// Optional data-URI / stub payload when matched by a `$redirect=` rule.
    pub redirect_body: Option<String>,
    /// `true` when an `@@` exception rule explicitly allowlisted the request.
    pub has_exception: bool,
}

impl BlockDecision {
    /// Returns an allow decision (`matched = false`).
    #[inline]
    pub const fn allow() -> Self {
        Self {
            matched: false,
            important: false,
            redirect_body: None,
            has_exception: false,
        }
    }
}

/// Errors returned when deserializing binary `.dat` filter snapshots.
#[derive(Debug)]
pub enum AdblockError {
    /// Provided `.dat` byte slice was empty.
    EmptyDatBuffer,
    /// Underlying Brave `adblock` FlatBuffer / SeaHash verification failed.
    DeserializeFailed(DeserializationError),
}

impl fmt::Display for AdblockError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            AdblockError::EmptyDatBuffer => write!(f, "serialized .dat buffer is empty"),
            AdblockError::DeserializeFailed(err) => {
                write!(f, "failed to deserialize adblock .dat buffer: {err}")
            }
        }
    }
}

impl std::error::Error for AdblockError {}

struct EngineState {
    engine: Engine,
    generic_classes: Vec<String>,
    generic_ids: Vec<String>,
}

/// Thread-safe native ad/tracker blocking and cosmetic CSS engine.
///
/// Safe to share across WebView's concurrent background network I/O threads (`Send + Sync`).
/// Network and cosmetic queries acquire a shared read lock on the inner [`adblock::Engine`],
/// while `.dat` or custom-rule hot reloads swap the [`EngineState`] under a brief write lock.
///
/// A dedicated immutable `cookie_engine` built once from [`COOKIE_STARTER_RULES`] lets callers
/// toggle cookie-banner blocking in `O(1)` per query without recompiling `.dat` snapshots.
pub struct FocalAdblockEngine {
    state: RwLock<EngineState>,
    cookie_engine: Engine,
    cookie_generic_classes: Vec<String>,
    cookie_generic_ids: Vec<String>,
    blocked_count: AtomicU64,
}

impl Default for FocalAdblockEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl FocalAdblockEngine {
    /// Creates a new [`FocalAdblockEngine`] initialized with [`STARTER_FILTER_RULES`] and
    /// built-in `$redirect` surrogate stubs.
    pub fn new() -> Self {
        Self::from_rules(&[], true)
    }

    /// Creates a new [`FocalAdblockEngine`] from custom Adblock Plus / uBlock rules, optionally
    /// layered on top of [`STARTER_FILTER_RULES`].
    pub fn from_rules(custom_rules: &[&str], include_starter: bool) -> Self {
        let allow_small_standalone_probes =
            !include_starter && custom_rules.len() <= MAX_STANDALONE_CUSTOM_PROBE_RULES;
        let state = build_engine_state(custom_rules, include_starter, allow_small_standalone_probes);
        let (cookie_engine, cookie_generic_classes, cookie_generic_ids) = build_cookie_engine();
        Self {
            state: RwLock::new(state),
            cookie_engine,
            cookie_generic_classes,
            cookie_generic_ids,
            blocked_count: AtomicU64::new(0),
        }
    }

    /// Creates a [`FocalAdblockEngine`] directly from Brave's compact binary `.dat` format.
    pub fn from_serialized_dat(dat: &[u8]) -> Result<Self, AdblockError> {
        if dat.is_empty() {
            return Err(AdblockError::EmptyDatBuffer);
        }
        let mut engine = Engine::default();
        engine
            .deserialize(dat)
            .map_err(AdblockError::DeserializeFailed)?;
        engine.use_resources(default_redirect_resources());

        let (generic_classes, generic_ids) = extract_generic_class_id_probes(STARTER_FILTER_RULES);
        let (cookie_engine, cookie_generic_classes, cookie_generic_ids) = build_cookie_engine();
        Ok(Self {
            state: RwLock::new(EngineState {
                engine,
                generic_classes,
                generic_ids,
            }),
            cookie_engine,
            cookie_generic_classes,
            cookie_generic_ids,
            blocked_count: AtomicU64::new(0),
        })
    }

    /// Atomically replaces the active filter engine from a serialized `.dat` snapshot without
    /// resetting cumulative `blocked_count` or blocking concurrent readers until swap time.
    pub fn load_serialized_dat(&self, dat: &[u8]) -> Result<(), AdblockError> {
        if dat.is_empty() {
            return Err(AdblockError::EmptyDatBuffer);
        }
        let mut next_engine = Engine::default();
        next_engine
            .deserialize(dat)
            .map_err(AdblockError::DeserializeFailed)?;
        next_engine.use_resources(default_redirect_resources());

        let (generic_classes, generic_ids) = extract_generic_class_id_probes(STARTER_FILTER_RULES);
        let mut guard = self
            .state
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = EngineState {
            engine: next_engine,
            generic_classes,
            generic_ids,
        };
        Ok(())
    }

    /// Serializes the active filter engine into Brave's `.dat` binary cache format.
    pub fn serialize_dat(&self) -> Vec<u8> {
        let guard = self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.engine.serialize()
    }

    /// Rebuilds and hot-swaps the active engine with `custom_rules` (and optionally starter rules).
    ///
    /// Pre-paint generic class/ID probes remain strictly bounded to [`STARTER_FILTER_RULES`] so
    /// loading large community filter lists (EasyList/EasyPrivacy) never emits thousands of
    /// generic selectors on every navigation.
    pub fn reload_with_rules(&self, custom_rules: &[&str], include_starter: bool) {
        let next_state = build_engine_state(custom_rules, include_starter, false);
        let mut guard = self
            .state
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = next_state;
    }

    /// Evaluates whether a network subresource or navigation request should be blocked
    /// (with cookie-banner CMP blocking enabled by default).
    ///
    /// - `req_url`: Full URL of the network request (e.g. `https://doubleclick.net/ad.js`).
    /// - `source_url`: Document / frame origin initiating the request (used for `$third-party` and `$domain=`).
    /// - `resource_type`: Content policy type (`"script"`, `"image"`, `"xmlhttprequest"`, `"sub_frame"`, `"stylesheet"`, `"other"`, etc.).
    pub fn check_network_request(
        &self,
        req_url: &str,
        source_url: &str,
        resource_type: &str,
    ) -> BlockDecision {
        self.check_network_request_with_options(req_url, source_url, resource_type, true)
    }

    /// Evaluates whether a network subresource or navigation request should be blocked,
    /// optionally evaluating Focal's dedicated CMP/cookie-banner engine when `include_cookie_banners`
    /// is `true`.
    pub fn check_network_request_with_options(
        &self,
        request_url: &str,
        source_url: &str,
        resource_type: &str,
        include_cookie_banners: bool,
    ) -> BlockDecision {
        let trimmed_req = request_url.trim();
        if trimmed_req.is_empty() || !is_supported_network_scheme(trimmed_req) {
            return BlockDecision::allow();
        }

        let normalized_type = normalize_resource_type(resource_type);
        let effective_source = source_url.trim();

        let Ok(request) = Request::new(trimmed_req, effective_source, normalized_type, "get")
        else {
            return BlockDecision::allow();
        };

        let main_result = {
            let guard = self
                .state
                .read()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.engine.check_network_request(&request)
        };

        if main_result.should_block() {
            self.blocked_count.fetch_add(1, Ordering::Relaxed);
            return BlockDecision {
                matched: true,
                important: main_result.important,
                redirect_body: main_result.redirect,
                has_exception: main_result.exception.is_some(),
            };
        }

        // Honor explicit `@@` allowlist exceptions in the primary engine before checking CMP rules.
        if include_cookie_banners && main_result.exception.is_none() {
            let cookie_result = self.cookie_engine.check_network_request(&request);
            if cookie_result.should_block() {
                self.blocked_count.fetch_add(1, Ordering::Relaxed);
                return BlockDecision {
                    matched: true,
                    important: cookie_result.important,
                    redirect_body: cookie_result.redirect,
                    has_exception: cookie_result.exception.is_some(),
                };
            }
        }

        BlockDecision {
            matched: false,
            important: main_result.important,
            redirect_body: None,
            has_exception: main_result.exception.is_some(),
        }
    }

    /// Computes pre-paint CSS hide rules for `url` (including cookie-banner hide rules), formatted
    /// as one rule per line: `selector { display: none !important; }`
    ///
    /// Isolating each selector into its own CSS rule guarantees that an exotic selector
    /// unsupported by an older System WebView never invalidates sibling selectors in the sheet.
    pub fn cosmetic_css_for_url(&self, url: &str) -> String {
        self.cosmetic_css_for_url_with_options(url, true)
    }

    /// Computes pre-paint CSS hide rules for `url`, optionally including curated O(1) cookie-banner
    /// CMP hide selectors when `include_cookie_banners` is `true`.
    pub fn cosmetic_css_for_url_with_options(
        &self,
        url: &str,
        include_cookie_banners: bool,
    ) -> String {
        let trimmed = url.trim();
        if trimmed.is_empty() || !is_http_or_https(trimmed) {
            return String::new();
        }

        let (mut combined, main_generichide, main_exceptions) = {
            let guard = self
                .state
                .read()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let resources = guard.engine.url_cosmetic_resources(trimmed);
            let mut set: BTreeSet<String> = resources
                .hide_selectors
                .into_iter()
                .filter(|s| !s.trim().is_empty())
                .collect();

            if !resources.generichide {
                let generic_matches = guard.engine.hidden_class_id_selectors(
                    &guard.generic_classes,
                    &guard.generic_ids,
                    &resources.exceptions,
                );
                for sel in generic_matches {
                    if !sel.trim().is_empty() {
                        set.insert(sel);
                    }
                }
            }
            (set, resources.generichide, resources.exceptions)
        };

        if include_cookie_banners && !main_generichide {
            let cookie_resources = self.cookie_engine.url_cosmetic_resources(trimmed);
            for sel in cookie_resources.hide_selectors {
                if !sel.trim().is_empty() && !main_exceptions.contains(&sel) {
                    combined.insert(sel);
                }
            }
            if !cookie_resources.generichide {
                let cookie_matches = if main_exceptions.is_empty() {
                    self.cookie_engine.hidden_class_id_selectors(
                        &self.cookie_generic_classes,
                        &self.cookie_generic_ids,
                        &cookie_resources.exceptions,
                    )
                } else if cookie_resources.exceptions.is_empty() {
                    self.cookie_engine.hidden_class_id_selectors(
                        &self.cookie_generic_classes,
                        &self.cookie_generic_ids,
                        &main_exceptions,
                    )
                } else {
                    let mut merged_exceptions = cookie_resources.exceptions;
                    merged_exceptions.extend(main_exceptions);
                    self.cookie_engine.hidden_class_id_selectors(
                        &self.cookie_generic_classes,
                        &self.cookie_generic_ids,
                        &merged_exceptions,
                    )
                };
                for sel in cookie_matches {
                    if !sel.trim().is_empty() {
                        combined.insert(sel);
                    }
                }
            }
        }

        format_hide_selectors_css(combined.iter().map(String::as_str))
    }

    /// Queries additional generic CSS hide selectors dynamically when DOM classes/IDs are observed.
    ///
    /// Evaluates `adblock::Engine::hidden_class_id_selectors` against the engine's serialized
    /// `CosmeticFilterCache` while honoring `$generichide` and domain `#@#` exceptions, ensuring
    /// generic cosmetic rules outside [`STARTER_FILTER_RULES`] work seamlessly after `.dat` reloads.
    pub fn hidden_class_id_selectors(
        &self,
        url: &str,
        classes: &[&str],
        ids: &[&str],
    ) -> Vec<String> {
        self.hidden_class_id_selectors_with_options(url, classes, ids, true)
    }

    /// Queries generic CSS hide selectors for observed DOM `classes` and `ids` on `url`,
    /// optionally merging matching CMP selectors when `include_cookie_banners` is `true`.
    pub fn hidden_class_id_selectors_with_options(
        &self,
        url: &str,
        classes: &[&str],
        ids: &[&str],
        include_cookie_banners: bool,
    ) -> Vec<String> {
        let trimmed = url.trim();
        if trimmed.is_empty() || !is_http_or_https(trimmed) {
            return Vec::new();
        }
        let clean_classes: Vec<&str> = classes
            .iter()
            .map(|c| c.trim())
            .filter(|c| !c.is_empty())
            .collect();
        let clean_ids: Vec<&str> = ids
            .iter()
            .map(|i| i.trim())
            .filter(|i| !i.is_empty())
            .collect();
        if clean_classes.is_empty() && clean_ids.is_empty() {
            return Vec::new();
        }

        let (raw_selectors, main_exceptions) = {
            let guard = self
                .state
                .read()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let resources = guard.engine.url_cosmetic_resources(trimmed);
            if resources.generichide {
                return Vec::new();
            }
            let matched = guard.engine.hidden_class_id_selectors(
                &clean_classes,
                &clean_ids,
                &resources.exceptions,
            );
            (matched, resources.exceptions)
        };

        let mut deduped: BTreeSet<String> = raw_selectors
            .into_iter()
            .filter(|s| !s.trim().is_empty())
            .collect();

        if include_cookie_banners {
            let cookie_resources = self.cookie_engine.url_cosmetic_resources(trimmed);
            if !cookie_resources.generichide {
                let cookie_selectors = if main_exceptions.is_empty() {
                    self.cookie_engine.hidden_class_id_selectors(
                        &clean_classes,
                        &clean_ids,
                        &cookie_resources.exceptions,
                    )
                } else if cookie_resources.exceptions.is_empty() {
                    self.cookie_engine.hidden_class_id_selectors(
                        &clean_classes,
                        &clean_ids,
                        &main_exceptions,
                    )
                } else {
                    let mut merged_exceptions = cookie_resources.exceptions;
                    merged_exceptions.extend(main_exceptions);
                    self.cookie_engine.hidden_class_id_selectors(
                        &clean_classes,
                        &clean_ids,
                        &merged_exceptions,
                    )
                };
                for sel in cookie_selectors {
                    if !sel.trim().is_empty() {
                        deduped.insert(sel);
                    }
                }
            }
        }

        deduped.into_iter().collect()
    }

    /// Computes newline-delimited `selector { display: none !important; }` rules for observed
    /// DOM `classes` and `ids` on `url` (or `""` when none match or `$generichide` applies).
    pub fn cosmetic_css_for_classes_and_ids(
        &self,
        url: &str,
        classes: &[&str],
        ids: &[&str],
    ) -> String {
        let selectors = self.hidden_class_id_selectors_with_options(url, classes, ids, true);
        format_hide_selectors_css(selectors.iter().map(String::as_str))
    }

    /// Computes newline-delimited `selector { display: none !important; }` rules for observed
    /// DOM `classes` and `ids` on `url`, optionally including cookie-banner CMP hide rules.
    pub fn cosmetic_css_for_classes_and_ids_with_options(
        &self,
        url: &str,
        classes: &[String],
        ids: &[String],
        include_cookie_banners: bool,
    ) -> String {
        let class_refs: Vec<&str> = classes.iter().map(String::as_str).collect();
        let id_refs: Vec<&str> = ids.iter().map(String::as_str).collect();
        let selectors = self.hidden_class_id_selectors_with_options(
            url,
            &class_refs,
            &id_refs,
            include_cookie_banners,
        );
        format_hide_selectors_css(selectors.iter().map(String::as_str))
    }

    /// Total number of network requests blocked by this engine instance since creation or reset.
    #[inline]
    pub fn blocked_count(&self) -> u64 {
        self.blocked_count.load(Ordering::Relaxed)
    }

    /// Resets the cumulative atomic blocked counter back to `0`.
    #[inline]
    pub fn reset_blocked_count(&self) {
        self.blocked_count.store(0, Ordering::Relaxed);
    }
}

/// Upper bound on standalone (`include_starter = false`) custom rulesets eligible for eager
/// pre-paint class/ID probing; larger lists and all `reload_with_rules` calls probe strictly
/// [`STARTER_FILTER_RULES`] so community lists never flood pre-paint CSS.
const MAX_STANDALONE_CUSTOM_PROBE_RULES: usize = 64;

fn build_engine_state(
    custom_rules: &[&str],
    include_starter: bool,
    allow_small_standalone_probes: bool,
) -> EngineState {
    let mut filter_set = FilterSet::new(false);

    if include_starter {
        let starter_list = STARTER_FILTER_RULES.join("\n");
        filter_set.add_filter_list(starter_list, ParseOptions::default());
    }
    if !custom_rules.is_empty() {
        let custom_list = custom_rules.join("\n");
        filter_set.add_filter_list(custom_list, ParseOptions::default());
    }

    let mut engine = Engine::new_with_filter_set(filter_set);
    engine.use_resources(default_redirect_resources());

    // CRITICAL PERF INVARIANT: extract pre-paint generic class/ID probes ONLY from
    // `STARTER_FILTER_RULES` (never dumping 10,000+ generic EasyList selectors during
    // `reload_with_rules`), preserving small standalone test rulesets when `include_starter == false`.
    let (generic_classes, generic_ids) = if allow_small_standalone_probes {
        extract_generic_class_id_probes(custom_rules)
    } else {
        extract_generic_class_id_probes(STARTER_FILTER_RULES)
    };
    EngineState {
        engine,
        generic_classes,
        generic_ids,
    }
}

fn build_cookie_engine() -> (Engine, Vec<String>, Vec<String>) {
    let mut filter_set = FilterSet::new(false);
    filter_set.add_filter_list(COOKIE_STARTER_RULES.join("\n"), ParseOptions::default());
    let mut engine = Engine::new_with_filter_set(filter_set);
    engine.use_resources(default_redirect_resources());
    let (generic_classes, generic_ids) = extract_generic_class_id_probes(COOKIE_STARTER_RULES);
    (engine, generic_classes, generic_ids)
}

/// Extracts leading class (`##.foo`) and ID (`###bar`) tokens from generic cosmetic rules so
/// pre-paint `cosmetic_css_for_url` can emit baseline class/ID hide selectors while still
/// honoring domain `#@#` exceptions and `$generichide` via `adblock::Engine::hidden_class_id_selectors`.
fn extract_generic_class_id_probes(rules: &[&str]) -> (Vec<String>, Vec<String>) {
    let mut classes = BTreeSet::new();
    let mut ids = BTreeSet::new();

    for raw_rule in rules {
        let rule = raw_rule.trim();
        if let Some(rest) = rule.strip_prefix("##.") {
            let ident = take_css_ident(rest);
            if !ident.is_empty() {
                classes.insert(ident.to_string());
            }
        } else if let Some(rest) = rule.strip_prefix("###") {
            let ident = take_css_ident(rest);
            if !ident.is_empty() {
                ids.insert(ident.to_string());
            }
        }
    }

    (classes.into_iter().collect(), ids.into_iter().collect())
}

fn format_hide_selectors_css<'a, I>(selectors: I) -> String
where
    I: IntoIterator<Item = &'a str>,
{
    let mut iter = selectors.into_iter().peekable();
    if iter.peek().is_none() {
        return String::new();
    }
    let mut css = String::new();
    for (idx, selector) in iter.enumerate() {
        if idx > 0 {
            css.push('\n');
        }
        css.push_str(selector);
        css.push_str(" { display: none !important; }");
    }
    css
}

#[inline]
fn take_css_ident(input: &str) -> &str {
    let end = input
        .find(|c: char| !(c.is_ascii_alphanumeric() || c == '-' || c == '_'))
        .unwrap_or(input.len());
    &input[..end]
}

#[inline]
fn is_supported_network_scheme(url: &str) -> bool {
    let bytes = url.as_bytes();
    url_starts_with_ignore_case(bytes, b"https://")
        || url_starts_with_ignore_case(bytes, b"http://")
        || url_starts_with_ignore_case(bytes, b"wss://")
        || url_starts_with_ignore_case(bytes, b"ws://")
}

#[inline]
fn is_http_or_https(url: &str) -> bool {
    let bytes = url.as_bytes();
    url_starts_with_ignore_case(bytes, b"https://")
        || url_starts_with_ignore_case(bytes, b"http://")
}

#[inline]
fn url_starts_with_ignore_case(haystack: &[u8], prefix_lower: &[u8]) -> bool {
    haystack.len() >= prefix_lower.len()
        && haystack[..prefix_lower.len()].eq_ignore_ascii_case(prefix_lower)
}

#[inline]
fn normalize_resource_type(raw: &str) -> &str {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        "other"
    } else {
        trimmed
    }
}

/// Standard lightweight surrogate resources for `$redirect=` filter rules.
fn default_redirect_resources() -> [Resource; 5] {
    [
        Resource {
            name: "noop.js".to_string(),
            aliases: vec!["noopjs".to_string()],
            kind: ResourceType::Mime(MimeType::ApplicationJavascript),
            // "(function(){})();"
            content: "KGZ1bmN0aW9uKCl7fSkoKTs=".to_string(),
            dependencies: vec![],
            permission: PermissionMask::default(),
        },
        Resource {
            name: "noop.txt".to_string(),
            aliases: vec!["nooptext".to_string(), "empty".to_string()],
            kind: ResourceType::Mime(MimeType::TextPlain),
            content: String::new(),
            dependencies: vec![],
            permission: PermissionMask::default(),
        },
        Resource {
            name: "noop.json".to_string(),
            aliases: vec!["noopjson".to_string()],
            kind: ResourceType::Mime(MimeType::ApplicationJson),
            // "{}"
            content: "e30=".to_string(),
            dependencies: vec![],
            permission: PermissionMask::default(),
        },
        Resource {
            name: "noop.html".to_string(),
            aliases: vec!["noopframe".to_string()],
            kind: ResourceType::Mime(MimeType::TextHtml),
            // "<!DOCTYPE html><html></html>"
            content: "PCFET0NUWVBFIGh0bWw+PGh0bWw+PC9odG1sPg==".to_string(),
            dependencies: vec![],
            permission: PermissionMask::default(),
        },
        Resource {
            name: "1x1.gif".to_string(),
            aliases: vec!["1x1-transparent.gif".to_string()],
            kind: ResourceType::Mime(MimeType::ImageGif),
            // Standard 43-byte 1x1 transparent GIF
            content: "R0lGODlhAQABAAAAACH5BAEKAAEALAAAAAABAAEAAAICTAEAOw==".to_string(),
            dependencies: vec![],
            permission: PermissionMask::default(),
        },
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::thread;

    #[test]
    fn engine_is_send_and_sync() {
        fn assert_send_sync<T: Send + Sync>() {}
        assert_send_sync::<FocalAdblockEngine>();
    }

    #[test]
    fn starter_rules_block_known_ad_and_tracker_networks_and_increment_counter() {
        let engine = FocalAdblockEngine::new();
        assert_eq!(engine.blocked_count(), 0);

        let blocked_cases = [
            (
                "https://securepubads.g.doubleclick.net/tag/js/gpt.js",
                "https://www.theverge.com/tech",
                "script",
            ),
            (
                "https://www.google-analytics.com/g/collect?v=2&tid=G-1234",
                "https://blog.example.com/post",
                "xmlhttprequest",
            ),
            (
                "https://connect.facebook.net/en_US/fbevents.js",
                "https://shop.example.com/checkout",
                "script",
            ),
            (
                "https://trc.taboola.com/example-publisher/load.js",
                "https://news.example.com/world",
                "script",
            ),
            (
                "https://static.hotjar.com/c/hotjar-999999.js?sv=6",
                "https://saas.example.com/pricing",
                "script",
            ),
        ];

        for (req, src, rtype) in blocked_cases {
            let decision = engine.check_network_request(req, src, rtype);
            assert!(decision.matched, "Expected {req} to be blocked");
        }
        assert_eq!(engine.blocked_count(), blocked_cases.len() as u64);

        // Legitimate first-party and CDN requests must NOT be blocked or increment counter.
        let allowed_cases = [
            (
                "https://www.theverge.com/static/app.bundle.js",
                "https://www.theverge.com/tech",
                "script",
            ),
            (
                "https://images.unsplash.com/photo-1234?w=1200",
                "https://blog.example.com/post",
                "image",
            ),
        ];

        for (req, src, rtype) in allowed_cases {
            let decision = engine.check_network_request(req, src, rtype);
            assert!(!decision.matched, "Expected {req} to be allowed");
        }
        assert_eq!(engine.blocked_count(), blocked_cases.len() as u64);

        engine.reset_blocked_count();
        assert_eq!(engine.blocked_count(), 0);
    }

    #[test]
    fn respects_third_party_vs_first_party_matching() {
        let custom_rules = &[
            "||analytics-cdn.example.net/sdk.js$script,third-party",
            "||firstparty-only-ad.example.org/promo.png$~third-party,image",
        ];
        let engine = FocalAdblockEngine::from_rules(custom_rules, false);

        // Cross-origin (third-party): blocked!
        let third_party_decision = engine.check_network_request(
            "https://analytics-cdn.example.net/sdk.js",
            "https://reader-news.com/article/42",
            "script",
        );
        assert!(third_party_decision.matched);

        // Same eTLD+1 (first-party subdomain -> parent domain): allowed!
        let first_party_decision = engine.check_network_request(
            "https://analytics-cdn.example.net/sdk.js",
            "https://app.example.net/dashboard",
            "script",
        );
        assert!(!first_party_decision.matched);

        // ~third-party rule: blocked ONLY on first-party, allowed on third-party!
        let fp_promo = engine.check_network_request(
            "https://firstparty-only-ad.example.org/promo.png",
            "https://www.example.org/home",
            "image",
        );
        assert!(fp_promo.matched);

        let tp_promo = engine.check_network_request(
            "https://firstparty-only-ad.example.org/promo.png",
            "https://external-blog.io/",
            "image",
        );
        assert!(!tp_promo.matched);
    }

    #[test]
    fn handles_exception_allowlists_important_overrides_and_redirects() {
        let rules = &[
            "||ads.partner.example.com^",
            "@@||ads.partner.example.com/allowlisted-consent.js$script",
            "||ads.partner.example.com/forced-beacon.js$script,important",
            "@@||ads.partner.example.com/forced-beacon.js$script",
            "||tracker.example.com/analytics.js$script,redirect=noopjs",
        ];
        let engine = FocalAdblockEngine::from_rules(rules, false);

        // Normal path on blocked host -> blocked
        let normal_block = engine.check_network_request(
            "https://ads.partner.example.com/banner.js",
            "https://site.example.org/",
            "script",
        );
        assert!(normal_block.matched);
        assert!(!normal_block.important);

        // @@ exception allowlist -> allowed, with has_exception = true
        let allowlisted = engine.check_network_request(
            "https://ads.partner.example.com/allowlisted-consent.js",
            "https://site.example.org/",
            "script",
        );
        assert!(!allowlisted.matched);
        assert!(allowlisted.has_exception);

        // $important rule overrides @@ exception!
        let important_block = engine.check_network_request(
            "https://ads.partner.example.com/forced-beacon.js",
            "https://site.example.org/",
            "script",
        );
        assert!(important_block.matched);
        assert!(important_block.important);

        // $redirect=noopjs populates redirect_body with a JS data URI surrogate
        let redirected = engine.check_network_request(
            "https://tracker.example.com/analytics.js",
            "https://site.example.org/",
            "script",
        );
        assert!(redirected.matched);
        let body = redirected
            .redirect_body
            .expect("Expected redirect_body for $redirect=noopjs");
        assert!(
            body.starts_with("data:application/javascript;base64,"),
            "Unexpected redirect body: {body}"
        );
    }

    #[test]
    fn generates_cosmetic_css_with_domain_scoping_and_exceptions() {
        let rules = &[
            "##.ad-slot",
            "###ad-top-banner",
            "##[data-ad-unit]",
            "dailyplanet.example.com##.paywall-upsell",
            "allowlisted.example.com#@#.ad-slot",
            "@@||cleanview.example.com^$generichide",
            "cleanview.example.com##.site-specific-sponsor",
        ];
        let engine = FocalAdblockEngine::from_rules(rules, false);

        // Standard site gets generic rules + attribute rules, NOT dailyplanet's rule
        let generic_css = engine.cosmetic_css_for_url("https://techblog.org/review");
        assert!(generic_css.contains(".ad-slot { display: none !important; }"));
        assert!(generic_css.contains("#ad-top-banner { display: none !important; }"));
        assert!(generic_css.contains("[data-ad-unit] { display: none !important; }"));
        assert!(!generic_css.contains(".paywall-upsell"));

        // Subdomain of dailyplanet.example.com gets both generic AND domain-specific rule
        let planet_css =
            engine.cosmetic_css_for_url("https://edition.dailyplanet.example.com/story/1");
        assert!(planet_css.contains(".paywall-upsell { display: none !important; }"));
        assert!(planet_css.contains(".ad-slot { display: none !important; }"));

        // allowlisted.example.com has #@#.ad-slot exception -> omits .ad-slot, keeps others
        let excepted_css = engine.cosmetic_css_for_url("https://allowlisted.example.com/index.html");
        assert!(!excepted_css.contains(".ad-slot { display: none !important; }"));
        assert!(excepted_css.contains("#ad-top-banner { display: none !important; }"));

        // cleanview.example.com has $generichide -> omits generic rules, keeps domain-specific rule
        let generichide_css = engine.cosmetic_css_for_url("https://cleanview.example.com/article");
        assert!(!generichide_css.contains(".ad-slot { display: none !important; }"));
        assert!(!generichide_css.contains("[data-ad-unit] { display: none !important; }"));
        assert!(generichide_css.contains(".site-specific-sponsor { display: none !important; }"));
    }

    #[test]
    fn serializes_and_deserializes_dat_snapshots_and_rejects_corrupt_bytes() {
        let custom_engine = FocalAdblockEngine::from_rules(
            &[
                "||custom-ad-network.example.io^",
                "journal.example.com##.floating-video-ad",
            ],
            false,
        );
        let dat_bytes = custom_engine.serialize_dat();
        assert!(!dat_bytes.is_empty());

        // Cold load from .dat
        let restored =
            FocalAdblockEngine::from_serialized_dat(&dat_bytes).expect("valid .dat must load");
        assert!(
            restored
                .check_network_request(
                    "https://custom-ad-network.example.io/bid.json",
                    "https://journal.example.com/",
                    "xmlhttprequest"
                )
                .matched
        );
        let restored_css = restored.cosmetic_css_for_url("https://journal.example.com/live");
        assert!(restored_css.contains(".floating-video-ad { display: none !important; }"));

        // Hot-swap into an existing engine + verify corrupt .dat fails safely without losing rules
        let live_engine = FocalAdblockEngine::from_rules(&[], false);
        assert!(
            !live_engine
                .check_network_request(
                    "https://custom-ad-network.example.io/bid.json",
                    "https://journal.example.com/",
                    "xmlhttprequest"
                )
                .matched
        );
        live_engine
            .load_serialized_dat(&dat_bytes)
            .expect("hot-swap .dat must succeed");

        assert!(live_engine.load_serialized_dat(&[]).is_err());
        assert!(live_engine.load_serialized_dat(b"corrupt-not-a-valid-dat").is_err());

        // Engine still enforces previously loaded .dat after failed load!
        assert!(
            live_engine
                .check_network_request(
                    "https://custom-ad-network.example.io/bid.json",
                    "https://journal.example.com/",
                    "xmlhttprequest"
                )
                .matched
        );
    }

    #[test]
    fn ignores_non_network_and_malformed_urls_gracefully() {
        let engine = FocalAdblockEngine::new();
        for non_http in [
            "",
            "   ",
            "about:blank",
            "data:text/html,<h1>Hello</h1>",
            "blob:https://example.com/550e8400-e29b-41d4-a716-446655440000",
            "javascript:void(0)",
            ":::not_a_url:::",
        ] {
            let decision = engine.check_network_request(non_http, "https://example.com", "other");
            assert!(!decision.matched);
            assert_eq!(engine.cosmetic_css_for_url(non_http), "");
        }
        assert_eq!(engine.blocked_count(), 0);
    }

    #[test]
    fn concurrent_multithreaded_queries_are_race_free_and_count_accurately() {
        let engine = Arc::new(FocalAdblockEngine::new());
        let threads: Vec<_> = (0..6)
            .map(|_| {
                let shared = Arc::clone(&engine);
                thread::spawn(move || {
                    for _ in 0..100 {
                        assert!(
                            shared
                                .check_network_request(
                                    "https://ad.doubleclick.net/ddm/ad/123",
                                    "https://news.example.com/",
                                    "image",
                                )
                                .matched
                        );
                        assert!(
                            !shared
                                .check_network_request(
                                    "https://news.example.com/assets/logo.svg",
                                    "https://news.example.com/",
                                    "image",
                                )
                                .matched
                        );
                        let css = shared.cosmetic_css_for_url("https://news.example.com/");
                        assert!(css.contains(".ad-slot { display: none !important; }"));
                    }
                })
            })
            .collect();

        for handle in threads {
            handle.join().expect("worker must not panic");
        }
        assert_eq!(engine.blocked_count(), 600);
    }

    #[test]
    fn hidden_class_id_selectors_resolves_non_starter_generic_rules_after_dat_reload() {
        // Generic class/ID rules NOT present in STARTER_FILTER_RULES, plus domain exceptions & $generichide
        let source_engine = FocalAdblockEngine::from_rules(
            &[
                "##.dynamic-sponsor-card",
                "###interstitial-ad-modal",
                "##.promo-rail > .sticky-box",
                "allowlisted.example.com#@#.dynamic-sponsor-card",
                "@@||cleanview.example.com^$generichide",
            ],
            false,
        );
        let dat_bytes = source_engine.serialize_dat();

        // 1. Cold-load from .dat snapshot
        let cold_restored =
            FocalAdblockEngine::from_serialized_dat(&dat_bytes).expect("valid .dat must load");

        // 2. Hot-swap into an unrelated live engine
        let hot_reloaded = FocalAdblockEngine::from_rules(&[], false);
        hot_reloaded
            .load_serialized_dat(&dat_bytes)
            .expect("hot-swap .dat must load");

        for engine in [&cold_restored, &hot_reloaded] {
            let css = engine.cosmetic_css_for_classes_and_ids(
                "https://reader-magazine.example.org/story",
                &[
                    "dynamic-sponsor-card",
                    "promo-rail",
                    "dynamic-sponsor-card", // duplicate token must be deduplicated
                    "benign-article-body",
                    "   ",
                ],
                &["interstitial-ad-modal", "article-heading", ""],
            );

            assert!(css.contains(".dynamic-sponsor-card { display: none !important; }"));
            assert!(css.contains("#interstitial-ad-modal { display: none !important; }"));
            assert!(css.contains(".promo-rail > .sticky-box { display: none !important; }"));
            assert!(!css.contains("benign-article-body"));
            assert!(!css.contains("article-heading"));
            assert_eq!(
                css.matches(".dynamic-sponsor-card { display: none !important; }")
                    .count(),
                1,
                "Duplicate DOM class tokens must not produce duplicate CSS rules"
            );

            // Domain #@# exception suppresses .dynamic-sponsor-card while keeping #interstitial-ad-modal
            let excepted_css = engine.cosmetic_css_for_classes_and_ids(
                "https://allowlisted.example.com/story",
                &["dynamic-sponsor-card", "promo-rail"],
                &["interstitial-ad-modal"],
            );
            assert!(!excepted_css.contains(".dynamic-sponsor-card"));
            assert!(excepted_css.contains("#interstitial-ad-modal { display: none !important; }"));
            assert!(
                excepted_css.contains(".promo-rail > .sticky-box { display: none !important; }")
            );

            // $generichide disables all generic class/ID rules on cleanview.example.com
            let generichide_css = engine.cosmetic_css_for_classes_and_ids(
                "https://cleanview.example.com/story",
                &["dynamic-sponsor-card", "promo-rail"],
                &["interstitial-ad-modal"],
            );
            assert_eq!(generichide_css, "");

            // Empty tokens or non-HTTP schemes safely return empty string
            assert_eq!(
                engine.cosmetic_css_for_classes_and_ids("https://example.org/", &[], &[]),
                ""
            );
            assert_eq!(
                engine.cosmetic_css_for_classes_and_ids(
                    "about:blank",
                    &["dynamic-sponsor-card"],
                    &["interstitial-ad-modal"]
                ),
                ""
            );
        }
    }

    #[test]
    fn cookie_starter_rules_meet_precision_and_selector_invariants() {
        assert!(
            (110..=130).contains(&COOKIE_STARTER_RULES.len()),
            "Expected 110..=130 curated CMP rules, found {}",
            COOKIE_STARTER_RULES.len()
        );

        let mut seen = BTreeSet::new();
        let mut cosmetic_count = 0usize;
        let mut network_count = 0usize;

        for &rule in COOKIE_STARTER_RULES {
            assert!(
                seen.insert(rule),
                "Duplicate rule in COOKIE_STARTER_RULES: {rule}"
            );
            assert!(
                adblock::lists::parse_filter(rule, false, ParseOptions::default()).is_ok(),
                "COOKIE_STARTER_RULES entry failed to parse in adblock crate: {rule}"
            );
            assert!(!rule.contains(":has("), "Disallowed :has() selector: {rule}");
            assert!(!rule.contains('*'), "Disallowed wildcard selector: {rule}");
            assert!(
                !rule.contains('['),
                "Disallowed attribute selector in COOKIE_STARTER_RULES: {rule}"
            );

            if let Some(rest) = rule.strip_prefix("###") {
                cosmetic_count += 1;
                assert_eq!(
                    take_css_ident(rest),
                    rest,
                    "Cosmetic ID rule must be a single O(1) #id token: {rule}"
                );
            } else if let Some(rest) = rule.strip_prefix("##.") {
                cosmetic_count += 1;
                assert_eq!(
                    take_css_ident(rest),
                    rest,
                    "Cosmetic class rule must be a single O(1) .class token: {rule}"
                );
            } else {
                network_count += 1;
                assert!(
                    rule.contains("third-party"),
                    "CMP network rule must be scoped with $third-party: {rule}"
                );
            }
        }

        assert!(
            (30..=45).contains(&cosmetic_count),
            "Expected ~30-40 cosmetic CMP rules, found {cosmetic_count}"
        );
        assert!(
            network_count >= 75,
            "Expected >= 75 third-party CMP network rules, found {network_count}"
        );
    }

    #[test]
    fn cookie_banner_network_blocking_respects_third_party_scoping_and_toggle() {
        let engine = FocalAdblockEngine::new();

        let third_party_cmp_requests = [
            (
                "https://cdn-ukwest.onetrust.com/scripttemplates/202601.1.0/otBannerSdk.js",
                "https://shop.example.co.uk/",
                "script",
            ),
            (
                "https://consent.cookiebot.com/uc.js?cbid=1234",
                "https://blog.example.org/post",
                "script",
            ),
            (
                "https://sdk.privacy-center.org/loader.js",
                "https://media.example.fr/",
                "script",
            ),
            (
                "https://cmp.quantcast.com/choice/abc/example.com/choice.js",
                "https://forum.example.com/",
                "script",
            ),
            (
                "https://cdn.iubenda.com/cs/iubenda_cs.js",
                "https://recipes.example.it/",
                "script",
            ),
            (
                "https://app.termly.io/embed.min.js",
                "https://saas.example.io/",
                "script",
            ),
            (
                "https://transcend-cdn.com/cm/1234/airgap.js",
                "https://fintech.example.com/",
                "script",
            ),
            (
                "https://fundingchoicesmessages.google.com/i/pub-1234",
                "https://publisher.example.com/",
                "script",
            ),
            (
                "https://cdn.kiprotect.com/klaro/v0.7/klaro.js",
                "https://docs.example.de/",
                "script",
            ),
        ];

        for (req, src, rtype) in third_party_cmp_requests {
            let blocked = engine.check_network_request_with_options(req, src, rtype, true);
            assert!(
                blocked.matched,
                "Expected third-party CMP request {req} to be blocked when include_cookie_banners=true"
            );

            let allowed_when_toggled_off =
                engine.check_network_request_with_options(req, src, rtype, false);
            assert!(
                !allowed_when_toggled_off.matched,
                "Expected third-party CMP request {req} to be allowed when include_cookie_banners=false"
            );
        }

        // A page can put ad attributes on its main container (nba.com), so they hide nothing alone
        let pre_paint_css = engine.cosmetic_css_for_url_with_options("https://www.nba.com/", true);
        assert!(!pre_paint_css.contains("[data-ad-slot]"));
        assert!(!pre_paint_css.contains("[data-ad-client]"));
        assert!(pre_paint_css.contains("ins.adsbygoogle"));

        // Sites can wait for the main OneTrust script, so it loads and only its banner is hidden
        for req in [
            "https://cdn.cookielaw.org/scripttemplates/otSDKStub.js",
            "https://cookie-cdn.cookiepro.com/scripttemplates/otSDKStub.js",
        ] {
            let decision =
                engine.check_network_request_with_options(req, "https://news.example.com/", "script", true);
            assert!(!decision.matched, "{req} must load");
        }
        assert!(engine
            .cosmetic_css_for_url_with_options("https://news.example.com/", true)
            .contains("#onetrust-consent-sdk"));

        // Its country lookup works even with the EasyList Cookie rule that blocks it
        let with_list = FocalAdblockEngine::from_rules(&["||geolocation.onetrust.com^$third-party"], true);
        let lookup = with_list.check_network_request_with_options(
            "https://geolocation.onetrust.com/cookieconsentpub/v1/geo/location",
            "https://www.npr.org/",
            "xhr",
            true,
        );
        assert!(!lookup.matched);

        // First-party requests on CMP vendor domains must NEVER be blocked!
        let first_party_cmp_requests = [
            (
                "https://cdn-ukwest.onetrust.com/scripttemplates/otSDKStub.js",
                "https://www.onetrust.com/products/cookie-consent/",
                "script",
            ),
            (
                "https://cdn.cookielaw.org/scripttemplates/otSDKStub.js",
                "https://www.cookielaw.org/docs/",
                "script",
            ),
            (
                "https://consent.cookiebot.com/uc.js",
                "https://www.cookiebot.com/en/",
                "script",
            ),
            (
                "https://app.termly.io/embed.min.js",
                "https://app.termly.io/dashboard",
                "script",
            ),
        ];

        for (req, src, rtype) in first_party_cmp_requests {
            let decision = engine.check_network_request_with_options(req, src, rtype, true);
            assert!(
                !decision.matched,
                "First-party CMP request {req} on {src} must NOT be blocked"
            );
        }

        // Explicit `@@` allowlist exception in the primary engine (e.g., from an enabled community
        // list or custom override matching a rule) takes precedence over `cookie_engine`.
        let custom_allowlist = FocalAdblockEngine::from_rules(
            &[
                "||cdn.cookielaw.org^$third-party",
                "@@||cdn.cookielaw.org^$domain=trusted-bank.example.com",
            ],
            true,
        );
        let allowlisted = custom_allowlist.check_network_request_with_options(
            "https://cdn.cookielaw.org/scripttemplates/otSDKStub.js",
            "https://trusted-bank.example.com/login",
            "script",
            true,
        );
        assert!(!allowlisted.matched);
        assert!(allowlisted.has_exception);
    }

    #[test]
    fn cosmetic_css_with_options_toggles_cookie_banner_selectors_and_respects_exceptions() {
        let engine = FocalAdblockEngine::from_rules(
            &[
                "allow-onetrust.example.com#@##onetrust-consent-sdk",
                "@@||cleanview.example.com^$generichide",
            ],
            true,
        );

        let with_cookies =
            engine.cosmetic_css_for_url_with_options("https://news.example.com/", true);
        assert!(with_cookies.contains("#onetrust-consent-sdk { display: none !important; }"));
        assert!(with_cookies.contains("#CybotCookiebotDialog { display: none !important; }"));
        assert!(with_cookies.contains(".qc-cmp2-container { display: none !important; }"));
        assert!(with_cookies.contains(".ad-slot { display: none !important; }"));

        let without_cookies =
            engine.cosmetic_css_for_url_with_options("https://news.example.com/", false);
        assert!(!without_cookies.contains("#onetrust-consent-sdk"));
        assert!(!without_cookies.contains("#CybotCookiebotDialog"));
        assert!(!without_cookies.contains(".qc-cmp2-container"));
        assert!(without_cookies.contains(".ad-slot { display: none !important; }"));

        // Main-engine #@##onetrust-consent-sdk exception suppresses it even from cookie_engine
        let excepted = engine
            .cosmetic_css_for_url_with_options("https://allow-onetrust.example.com/", true);
        assert!(!excepted.contains("#onetrust-consent-sdk"));
        assert!(excepted.contains("#CybotCookiebotDialog { display: none !important; }"));

        // $generichide disables both ad and cookie generic cosmetic rules
        let generichide =
            engine.cosmetic_css_for_url_with_options("https://cleanview.example.com/", true);
        assert!(!generichide.contains("#onetrust-consent-sdk"));
        assert!(!generichide.contains(".ad-slot"));

        // Dynamic class/ID lookup respects include_cookie_banners toggle
        let classes = vec!["qc-cmp2-container".to_string(), "benign-box".to_string()];
        let ids = vec!["onetrust-banner-sdk".to_string()];
        let dynamic_with = engine.cosmetic_css_for_classes_and_ids_with_options(
            "https://news.example.com/",
            &classes,
            &ids,
            true,
        );
        assert!(dynamic_with.contains(".qc-cmp2-container { display: none !important; }"));
        assert!(dynamic_with.contains("#onetrust-banner-sdk { display: none !important; }"));

        let dynamic_without = engine.cosmetic_css_for_classes_and_ids_with_options(
            "https://news.example.com/",
            &classes,
            &ids,
            false,
        );
        assert_eq!(dynamic_without, "");
    }

    #[test]
    fn reload_with_rules_never_dumps_community_generic_selectors_into_pre_paint_probes() {
        let engine = FocalAdblockEngine::new();
        let bulk_rules_owned: Vec<String> = (0..1_200)
            .map(|i| format!("##.easylist-bulk-generic-{i}"))
            .collect();
        let bulk_rule_refs: Vec<&str> = bulk_rules_owned.iter().map(String::as_str).collect();

        engine.reload_with_rules(&bulk_rule_refs, true);

        // Pre-paint CSS must stay strictly bounded to starter rules (never 1,200 bulk selectors!)
        let pre_paint = engine.cosmetic_css_for_url_with_options("https://example.org/", false);
        assert!(pre_paint.contains(".ad-slot { display: none !important; }"));
        assert!(!pre_paint.contains(".easylist-bulk-generic-0"));
        assert!(!pre_paint.contains(".easylist-bulk-generic-999"));
        assert!(
            pre_paint.lines().count() < 50,
            "Pre-paint CSS unexpectedly bloated to {} rules",
            pre_paint.lines().count()
        );

        // Dynamic DOM observation still matches those 1,200 bulk selectors on demand!
        let dynamic = engine.cosmetic_css_for_classes_and_ids_with_options(
            "https://example.org/",
            &["easylist-bulk-generic-777".to_string()],
            &[],
            false,
        );
        assert_eq!(
            dynamic,
            ".easylist-bulk-generic-777 { display: none !important; }"
        );
    }
}
