package app.focal.engine.webview

import android.content.res.Configuration
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import app.focal.engine.api.EngineSession
import app.focal.engine.api.OriginKeyNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Full-bleed Compose host for [WebViewSession].
 * Never resizes during scroll (`Modifier.fillMaxSize()`), preserving `0.0ms` layout pass at 120Hz.
 */
@Composable
fun WebEngineSurface(
    session: EngineSession,
    modifier: Modifier = Modifier,
) {
    val webSession = session as? WebViewSession ?: return
    val hostContext = LocalContext.current
    val hostNightMode = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK
    key(webSession.sessionId) {
        val ownParentRef = androidx.compose.runtime.remember { arrayOfNulls<android.view.ViewParent>(1) }
        AndroidView(
            modifier = modifier,
            factory = {
                val view = webSession.webView
                (view.parent as? ViewGroup)?.removeView(view)
                webSession.attachHostContext(hostContext)
                view.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                view
            },
            update = { view ->
                ownParentRef[0] = view.parent
                // Track host night-mode configuration changes so AUTO sessions re-sync live.
                @Suppress("UNUSED_EXPRESSION")
                hostNightMode
                webSession.attachHostContext(hostContext)
            },
            onRelease = { view ->
                val ownParent = ownParentRef[0]
                ownParentRef[0] = null
                // Only detach Activity baseContext when the WebView has NOT been reparented into
                // a newly promoted live host (e.g. LinkPeekSheet -> BrowserViewportScreen).
                val stillOwnedOrDetached = view.parent == null || view.parent === ownParent
                if (stillOwnedOrDetached) {
                    webSession.detachHostContext()
                }
            },
        )
    }
}

internal fun verifySameOriginUrl(
    reportedUrl: String,
    sourceOrigin: Uri,
    originScheme: String,
    originHost: String,
): String {
    if (reportedUrl.isNotBlank()) {
        try {
            val parsed = Uri.parse(reportedUrl)
            if (
                parsed.scheme.equals(originScheme, ignoreCase = true) &&
                parsed.host.equals(originHost, ignoreCase = true)
            ) {
                return reportedUrl
            }
        } catch (_: Exception) {
        }
    }
    return sourceOrigin.toString()
}

internal fun jsonArrayToStringList(arr: JSONArray?, limit: Int): List<String> {
    if (arr == null || arr.length() == 0) return emptyList()
    val count = minOf(arr.length(), limit)
    return buildList(count) {
        for (i in 0 until count) {
            val token = arr.optString(i).trim()
            if (token.isNotEmpty()) add(token)
        }
    }
}

internal fun extractHostDomain(url: String): String =
    OriginKeyNormalizer.normalizeFromUrl(url)

internal fun inferAdblockResourceType(request: WebResourceRequest): String {
    if (request.isForMainFrame) return "main_frame"
    val headers = request.requestHeaders
    val rawSecFetchDest = headers?.get("Sec-Fetch-Dest")
        ?: headers?.get("sec-fetch-dest")
        ?: headers?.entries
            ?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
            ?.value
    val secFetchDest = rawSecFetchDest
        ?.trim()
        ?.lowercase(Locale.ROOT)
    when (secFetchDest) {
        "document" -> return "main_frame"
        "iframe", "frame", "fencedframe", "object", "embed" -> return "subdocument"
        "script", "worker", "sharedworker", "serviceworker" -> return "script"
        "style" -> return "stylesheet"
        "image" -> return "image"
        "font" -> return "font"
        "audio", "video", "track" -> return "media"
        "empty" -> return "xmlhttprequest"
    }

    val rawAccept = headers?.get("Accept")
        ?: headers?.get("accept")
        ?: headers?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value
    val accept = rawAccept
        ?.lowercase(Locale.ROOT)
        .orEmpty()
    val path = request.url?.path?.lowercase(Locale.ROOT).orEmpty()
    return when {
        accept.contains("text/css") || path.endsWith(".css") -> "stylesheet"
        path.endsWith(".js") || path.endsWith(".mjs") || accept.contains("javascript") -> "script"
        path.endsWith(".woff2") || path.endsWith(".woff") || path.endsWith(".ttf") || path.endsWith(".otf") -> "font"
        path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".m3u8") ||
            path.endsWith(".mp3") || path.endsWith(".ogg") ||
            accept.contains("audio/") || accept.contains("video/") -> "media"
        path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
            path.endsWith(".avif") || path.endsWith(".ico") ||
            (accept.contains("image/") && !accept.contains("text/html")) -> "image"
        accept.contains("text/html") -> "subdocument"
        accept.contains("application/json") ||
            headers?.containsKey("X-Requested-With") == true ||
            headers?.containsKey("x-requested-with") == true ||
            headers?.keys?.any { it.equals("X-Requested-With", ignoreCase = true) } == true -> "xmlhttprequest"
        else -> "other"
    }
}

internal fun unwrapEvaluateJavascriptString(raw: String?): String =
    ReadableDocumentParser.unwrapEvaluateJsString(raw)

internal fun <T> parseEvaluateJsJsonArray(
    raw: String?,
    mapper: (JSONObject) -> T,
): List<T> {
    return try {
        val unwrapped = unwrapEvaluateJavascriptString(raw)
        val arr = JSONArray(unwrapped)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(mapper(obj))
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

internal fun buildScrollToGroundedParagraphJs(paraId: Int): String = """
(function() {
  const target = document.querySelector('[data-focal-para-id="$paraId"]');
  if (!target) return false;
  target.scrollIntoView({ behavior: 'smooth', block: 'center' });
  const prevTransition = target.style.transition;
  const prevOutline = target.style.outline;
  const prevOutlineOffset = target.style.outlineOffset;
  const prevRadius = target.style.borderRadius;
  target.style.transition = 'outline-color 220ms ease, background-color 320ms ease';
  target.style.borderRadius = '8px';
  target.style.outlineOffset = '6px';
  target.style.outline = '1.5px solid rgba(245, 246, 248, 0.72)';
  target.style.backgroundColor = 'rgba(245, 246, 248, 0.10)';
  setTimeout(function() {
    target.style.outline = prevOutline;
    target.style.outlineOffset = prevOutlineOffset;
    target.style.borderRadius = prevRadius;
    target.style.backgroundColor = '';
    setTimeout(function() { target.style.transition = prevTransition; }, 350);
  }, 1200);
  return true;
})();
""".trimIndent()

internal fun buildSetPlaybackRateJs(clampedRate: Float): String = """
(function() {
  window.__focalPreferredPlaybackRate = $clampedRate;
  document.querySelectorAll('video, audio').forEach(function(m) {
    m.playbackRate = $clampedRate;
  });
})();
""".trimIndent()

/** Play resumes only the element Focal last reported. Pause stops everything that can make sound. */
internal fun buildSetMediaPlayingJs(playing: Boolean): String = """
(function() {
  const last = window.__focalActiveMedia;
  const active = last && last.isConnected ? last : null;
  const media = Array.from(document.querySelectorAll('video, audio'));
  if ($playing) {
    const m = active || media[0];
    if (m) m.play().catch(function(){});
    return;
  }
  media.forEach(function(m) { if (m === active || !m.muted) m.pause(); });
})();
""".trimIndent()

internal const val FOCAL_REQUEST_PIP_JS = """
(function() {
  const last = window.__focalActiveMedia;
  const v = last && last.isConnected && last.tagName === 'VIDEO' ? last : document.querySelector('video');
  if (v && v.requestPictureInPicture) {
    v.requestPictureInPicture().catch(function(){});
  }
})();
"""

/**
 * Stops the inline Admiral loader, which covers the page with "Disable your adblocker" (techcrunch.com
 * and more than 100 other sites). The loader is part of the page itself, so no network rule can block it,
 * and its text changes on each load. It always starts with a call that passes `window`, the encoded word
 * "admiral" and `decodeURI`, so reading `decodeURI` from such a script throws and the script ends there.
 * All other code gets the normal function, and the original property is back when the page has loaded.
 * EasyPrivacy has the same rule for a list of sites (`##+js(aost, decodeURI, ...)`).
 */
internal const val FOCAL_AD_WALL_GUARD_JS = """
(function() {
  if (window !== window.top || (location.protocol !== 'https:' && location.protocol !== 'http:')) return;
  const native = window.decodeURI;
  const loader = /\(window,\s*(['"`])((?:%[\da-f]{2}|[a-z\d])+)\1,\s*decodeURI\)/i;
  function isAdWallLoader(script) {
    if (!script || script.src) return false;
    const match = loader.exec((script.textContent || '').slice(0, 600));
    if (!match) return false;
    let name = match[2];
    try {
      for (let i = 0; i < 4 && name.indexOf('%') >= 0; i++) name = native(name);
    } catch (_) {}
    return name === 'admiral';
  }
  function restore(value) {
    Object.defineProperty(window, 'decodeURI', { value: value, writable: true, enumerable: false, configurable: true });
  }
  try {
    Object.defineProperty(window, 'decodeURI', {
      configurable: true,
      enumerable: false,
      get: function() {
        if (isAdWallLoader(document.currentScript)) {
          // Sites call this queue, for example to report a sign-in. Nothing reads it.
          if (!window.admiral) window.admiral = function() {};
          throw new ReferenceError('decodeURI is not defined');
        }
        return native;
      },
      set: restore
    });
    window.addEventListener('load', function() {
      const own = Object.getOwnPropertyDescriptor(window, 'decodeURI');
      if (own && own.get) restore(native);
    }, { once: true });
  } catch (_) {}
})();
"""

/**
 * Removes the two viewport settings that stop pinch zoom (`user-scalable` and `maximum-scale`) and keeps
 * the rest, so the layout stays the same. The observer also covers sites that set them again later.
 *
 * On a page that is already open, WebView keeps the old limits until the layout width changes. The script
 * makes the width one pixel larger and puts it back before the next frame, so nothing moves on screen.
 */
internal const val FOCAL_ZOOM_ON_EVERY_PAGE_JS = """
(function() {
  if (window !== window.top || (location.protocol !== 'https:' && location.protocol !== 'http:')) return;
  const limits = /(^|[,;\s])(?:user-scalable|maximum-scale)\s*=\s*[^,;\s]*/gi;
  let isOpenPage = document.readyState !== 'loading';
  function allowZoom(node) {
    if (node.nodeName !== 'META' || (node.getAttribute('name') || '').trim().toLowerCase() !== 'viewport') return;
    const content = node.getAttribute('content') || '';
    const zoomable = content.replace(limits, '$1');
    if (zoomable === content) return;
    if (isOpenPage) {
      node.setAttribute('content', 'width=' + (window.innerWidth + 1));
      void document.documentElement.offsetWidth; // Applies the width now
    }
    node.setAttribute('content', zoomable);
  }
  function allowZoomEverywhere() {
    document.querySelectorAll('meta[name]').forEach(allowZoom);
  }
  let observedHead = null;
  function observeHead() {
    if (!document.head || document.head === observedHead) return;
    observedHead = document.head;
    new MutationObserver(allowZoomEverywhere)
      .observe(observedHead, { childList: true, subtree: true, attributes: true, attributeFilter: ['content', 'name'] });
    allowZoomEverywhere();
  }
  // <html> and <head> may not exist yet, because this script runs before the page
  const early = new MutationObserver(observeRoot);
  function observeRoot() {
    if (document.documentElement) early.observe(document.documentElement, { childList: true });
    observeHead();
  }
  early.observe(document, { childList: true });
  observeRoot();
  isOpenPage = false;
  document.addEventListener('DOMContentLoaded', function() {
    observeHead();
    allowZoomEverywhere();
  }, { once: true });
})();
"""

internal const val FOCAL_EPHEMERAL_COOKIE_SHIELD_JS = """
(function() {
  if (location.protocol !== 'https:' && location.protocol !== 'http:') return;
  try {
    Object.defineProperty(document, 'cookie', {
      get: function() { return ''; },
      set: function() { return true; },
      configurable: false
    });
  } catch (_) {}
})();
"""

private fun quoteJsString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
    append('"')
}

internal fun buildDocumentStartBootstrapJs(sessionToken: String): String {
    val quotedToken = quoteJsString(sessionToken)
    return """
(function() {
  const bridge = window.focalBridge;
  if (!bridge) return;
  try { delete window.focalBridge; } catch (_) {}
  if (location.protocol !== 'https:' && location.protocol !== 'http:') return;
  // Cloudflare's bot check. It has nothing to download, and changed functions can fail the check.
  if (location.hostname === 'challenges.cloudflare.com') return;
  const TOKEN = $quotedToken;

  function postBridge(payload) {
    try {
      payload.token = TOKEN;
      bridge.postMessage(JSON.stringify(payload));
    } catch (_) {}
  }

$FOCAL_BLOB_DOWNLOAD_HOOK_JS

  bridge.onmessage = function(event) {
    try {
      const msg = JSON.parse(event.data);
      if (msg.type === 'cosmetic_css' && msg.css) {
        let style = document.getElementById('focal-cosmetic-css');
        if (!style) {
          style = document.createElement('style');
          style.id = 'focal-cosmetic-css';
          (document.head || document.documentElement).appendChild(style);
        }
        style.textContent = msg.css;
      } else if (msg.type === 'cosmetic_dynamic_css' && msg.css) {
        let style = document.getElementById('focal-cosmetic-dynamic-css');
        if (!style) {
          style = document.createElement('style');
          style.id = 'focal-cosmetic-dynamic-css';
          (document.head || document.documentElement).appendChild(style);
        }
        style.textContent = msg.css;
      } else if (msg.type === 'export_blob' && msg.transferId && msg.url) {
        handleExportBlob(msg.transferId, msg.url, !!msg.requireNonHtml);
      }
    } catch (_) {}
  };

  const isTopFrame = window === window.top;
  let isSameOriginSubframe = false;
  if (!isTopFrame) {
    try {
      isSameOriginSubframe = location.origin !== 'null' && window.top.location.origin === location.origin;
    } catch (_) {
      isSameOriginSubframe = false;
    }
  }
  if (isTopFrame || !isSameOriginSubframe) {
    postBridge({ type: 'doc_start', url: location.href, frameId: FRAME_ID });
  }

  if (window === window.top) {
    function runDeferredScan() {
      try {
        const paras = document.querySelectorAll('article p, main p, p');
        let chars = 0;
        for (let i = 0; i < Math.min(paras.length, 25); i++) {
          chars += (paras[i].textContent || '').trim().length;
        }
        const iconNode = document.querySelector(
          'link[rel="apple-touch-icon"], link[rel="apple-touch-icon-precomposed"], link[rel="icon"][sizes*="192"], link[rel="icon"][sizes*="128"], link[rel="icon"][sizes*="64"], link[rel="icon"][sizes*="32"], link[rel="icon"], link[rel="shortcut icon"]'
        );
        postBridge({
          type: 'page_meta',
          readerEligible: chars >= 480,
          lang: document.documentElement.lang || '',
          iconUrl: (iconNode && iconNode.href) ? iconNode.href : ''
        });

        const classSet = new Set();
        const idSet = new Set();
        const allEls = document.querySelectorAll('[class], [id]');
        for (let i = 0; i < Math.min(allEls.length, 1200); i++) {
          const el = allEls[i];
          if (el.id && idSet.size < 400) idSet.add(el.id);
          if (el.classList && classSet.size < 400) {
            for (let j = 0; j < el.classList.length && classSet.size < 400; j++) {
              classSet.add(el.classList[j]);
            }
          }
        }
        if (classSet.size > 0 || idSet.size > 0) {
          postBridge({
            type: 'dom_classes_ids',
            url: location.href,
            classes: Array.from(classSet),
            ids: Array.from(idSet)
          });
        }
      } catch (_) {}
    }

    document.addEventListener('DOMContentLoaded', function() {
      if (typeof window.requestIdleCallback === 'function') {
        window.requestIdleCallback(runDeferredScan, { timeout: 900 });
      } else {
        setTimeout(runDeferredScan, 150);
      }
    }, { once: true });

    // A page restored from the back/forward cache keeps its DOM but does not run this script
    // again, so its reader, language and draft state has to be reported once more.
    window.addEventListener('pageshow', function(e) {
      if (!e || !e.isTrusted || !e.persisted) return;
      postBridge({ type: 'doc_start', url: location.href, frameId: FRAME_ID });
      if (window.__focalFormDirty) postBridge({ type: 'form_dirty', dirty: true });
      runDeferredScan();
    });

    window.__focalFormDirty = false;
    function checkEditable(el) {
      if (!el) return false;
      const tag = (el.tagName || '').toLowerCase();
      if (tag === 'textarea') return (el.value || '').trim().length > 0;
      if (tag === 'input') {
        const t = (el.type || 'text').toLowerCase();
        if (['hidden', 'submit', 'button', 'checkbox', 'radio', 'range', 'reset', 'file', 'image', 'color'].indexOf(t) >= 0) return false;
        return (el.value || '').trim().length > 0;
      }
      if (el.isContentEditable) return (el.textContent || '').trim().length > 0;
      return false;
    }
    function scanAnyEditableDirty() {
      const nodes = document.querySelectorAll('textarea, input, [contenteditable=""], [contenteditable="true"], [contenteditable="plaintext-only"]');
      for (let i = 0; i < nodes.length; i++) {
        if (checkEditable(nodes[i])) return true;
      }
      return false;
    }
    function notifyDirty(val) {
      if (window.__focalFormDirty === val) return;
      window.__focalFormDirty = val;
      postBridge({ type: 'form_dirty', dirty: val });
    }
    function handleEditableMutation(e) {
      if (!e || !e.isTrusted) return;
      if (checkEditable(e.target)) {
        notifyDirty(true);
      } else if (window.__focalFormDirty) {
        notifyDirty(scanAnyEditableDirty());
      }
    }
    document.addEventListener('input', handleEditableMutation, { capture: true, passive: true });
    document.addEventListener('change', handleEditableMutation, { capture: true, passive: true });
    document.addEventListener('reset', function(e) {
      if (e && !e.isTrusted) return;
      setTimeout(function() { notifyDirty(scanAnyEditableDirty()); }, 0);
    }, { capture: true, passive: true });
    document.addEventListener('submit', function(e) {
      if (e && !e.isTrusted) return;
      notifyDirty(false);
    }, { capture: true, passive: true });

    // Set only when the user picks a speed in Focal, so a site's own speed menu keeps working.
    window.__focalPreferredPlaybackRate = window.__focalPreferredPlaybackRate || 0;
    function isRealMediaElement(el) {
      if (!el || !el.tagName) return false;
      const tag = el.tagName.toLowerCase();
      if (tag !== 'video' && tag !== 'audio') return false;
      if (typeof HTMLMediaElement !== 'undefined' && !(el instanceof HTMLMediaElement)) return false;
      return document.contains(el);
    }
    // Silent autoplay videos (banners, animated product pictures) are page decoration. A media
    // element counts as playback once it has made sound or filled the screen, and stays counted.
    const countedMedia = new WeakSet();
    function isCountedMedia(el) {
      if (countedMedia.has(el)) return true;
      const full = document.fullscreenElement;
      const isAudible = !el.muted && el.volume > 0 && !el.paused;
      if (!isAudible && !(full && (full === el || full.contains(el)))) return false;
      countedMedia.add(el);
      return true;
    }
    function reportMedia(el, playing) {
      if (!isRealMediaElement(el) || !isCountedMedia(el)) return;
      // A second element that only stops must not take over from the one still playing
      const last = window.__focalActiveMedia;
      if (!playing && last && last !== el && last.isConnected && !last.paused) return;
      window.__focalActiveMedia = el;
      postBridge({
        type: 'media_state',
        active: true,
        playing: playing,
        rate: el.playbackRate || 1.0,
        hasVideo: el.tagName.toLowerCase() === 'video',
        duration: Number.isFinite(el.duration) ? el.duration : 0,
        currentTime: el.currentTime || 0,
        title: document.title || ''
      });
    }
    function reportMediaInactive() {
      const all = document.querySelectorAll('video, audio');
      for (let i = 0; i < all.length; i++) {
        const m = all[i];
        if (isRealMediaElement(m) && isCountedMedia(m) && !m.paused && !m.ended && m.readyState > 0) {
          reportMedia(m, true);
          return;
        }
      }
      postBridge({ type: 'media_state', active: false, playing: false });
    }
    document.addEventListener('play', function(e) {
      const el = e.target;
      if (!isRealMediaElement(el)) return;
      const rate = window.__focalPreferredPlaybackRate;
      if (rate && Math.abs(el.playbackRate - rate) > 0.02) el.playbackRate = rate;
      reportMedia(el, true);
    }, true);
    document.addEventListener('volumechange', function(e) {
      const el = e.target;
      if (isRealMediaElement(el) && !el.paused && !countedMedia.has(el)) reportMedia(el, true);
    }, true);
    document.addEventListener('fullscreenchange', function() {
      const full = document.fullscreenElement;
      if (!full) return;
      const el = full.tagName === 'VIDEO' ? full : full.querySelector('video');
      if (el && !countedMedia.has(el)) reportMedia(el, !el.paused);
    }, true);
    document.addEventListener('pause', function(e) {
      if (isRealMediaElement(e.target)) reportMedia(e.target, false);
    }, true);
    document.addEventListener('ratechange', function(e) {
      const el = e.target;
      if (!isRealMediaElement(el)) return;
      // A change during playback comes from the page's own speed control, or from Focal itself
      if (window.__focalPreferredPlaybackRate && !el.paused && el.readyState > 1) {
        window.__focalPreferredPlaybackRate = el.playbackRate;
      }
      reportMedia(el, !el.paused);
    }, true);
    document.addEventListener('ended', function(e) {
      if (countedMedia.has(e.target)) reportMediaInactive();
    }, true);
    document.addEventListener('emptied', function(e) {
      if (countedMedia.has(e.target)) reportMediaInactive();
    }, true);

    window.addEventListener('__focal_zapper_event', function(e) {
      try {
        if (!window.__focalZapperActive) return;
        const sel = e && e.detail && typeof e.detail.selector === 'string' ? e.detail.selector : '';
        if (!sel) return;
        postBridge({ type: 'element_zapped', selector: sel });
      } catch (_) {}
    });
  }
})();
"""
}

/** Manifest, largest icon and app name of the page, as a JSON string. */
internal const val FOCAL_WEB_APP_LINKS_JS = """
(function() {
  try {
    var manifest = document.querySelector('link[rel~="manifest"]');
    var best = null, bestSize = -1;
    var icons = document.querySelectorAll('link[rel~="apple-touch-icon"], link[rel~="apple-touch-icon-precomposed"], link[rel~="icon"]');
    for (var i = 0; i < icons.length && i < 40; i++) {
      if (/svg/i.test(icons[i].type) || /\.svg(\?|$)/i.test(icons[i].href)) continue;
      var size = parseInt(icons[i].getAttribute('sizes'), 10) || (/apple/.test(icons[i].rel) ? 180 : 32);
      if (size > bestSize && size <= 1024) { best = icons[i]; bestSize = size; }
    }
    var meta = document.querySelector('meta[name="apple-mobile-web-app-title"], meta[name="application-name"]');
    return JSON.stringify({
      manifest: manifest ? manifest.href : '',
      icon: best ? best.href : '',
      name: meta ? (meta.content || '').trim().slice(0, 60) : ''
    });
  } catch (e) { return '{}'; }
})();
"""

/** Text of the link to [url], or of the focused control when a script started the download. */
internal fun describeLinkJs(url: String): String = """
(function(url) {
  try {
    var el = null;
    for (var i = 0; i < document.links.length && i < 5000; i++) {
      if (document.links[i].href === url) { el = document.links[i]; break; }
    }
    if (!el) {
      var active = document.activeElement;
      if (active && /^(A|BUTTON)$/.test(active.tagName)) el = active;
    }
    if (!el) return '';
    var clean = function(text) { return (text || '').replace(/\s+/g, ' ').trim(); };
    var own = clean(el.innerText || el.getAttribute('aria-label') || el.title).slice(0, 160);
    var row = el.closest('tr, li, p, article, section');
    var around = row ? clean(row.innerText).slice(0, 240) : '';
    return around && around !== own ? own + ' | ' + around : own;
  } catch (e) { return ''; }
})(${org.json.JSONObject.quote(url)});
"""

/** Size of the fullscreen video. An embedded player in a cross-origin frame counts as widescreen. */
internal const val FOCAL_FULLSCREEN_SIZE_JS = """
(function() {
  const el = document.fullscreenElement || document.webkitFullscreenElement;
  if (!el) return '';
  if (el.tagName === 'IFRAME') return '16x9';
  const video = el.tagName === 'VIDEO' ? el : el.querySelector('video');
  if (video && video.videoWidth) return video.videoWidth + 'x' + video.videoHeight;
  return el.querySelector('iframe') ? '16x9' : '';
})();
"""

internal const val FOCAL_INDEX_PARAGRAPHS_JS = """
(function() {
  try {
    document.querySelectorAll('[data-focal-para-id]').forEach(function(el) {
      el.removeAttribute('data-focal-para-id');
    });
  } catch (_) {}
  const body = document.body;
  if (!body) return JSON.stringify([]);
  const candidates = Array.from(document.querySelectorAll('article, main, [role="main"], .post-content, .article-body, .entry-content'));
  let root = body;
  let bestScore = -1;
  candidates.forEach(function(el) {
    const textLen = (el.innerText || '').length;
    if (textLen < 200) return;
    const linkLen = Array.from(el.querySelectorAll('a')).reduce(function(acc, a) {
      return acc + (a.innerText || '').length;
    }, 0);
    const density = textLen > 0 ? (linkLen / textLen) : 1;
    const score = textLen * (1 - Math.min(density, 0.85));
    if (score > bestScore) { bestScore = score; root = el; }
  });
  const SKIP = 'nav, aside, footer, header nav, form, button, [role="navigation"], [role="complementary"], [aria-hidden="true"], [hidden], script, style, noscript, template, .byline, .share, .social, .related, .comments, #comments';
  const selector = 'h1, h2, h3, h4, p, li, blockquote, pre, figcaption, dd, td';
  const nodes = root.querySelectorAll(selector);
  const results = [];
  let nextId = 0;
  let totalChars = 0;
  const MAX_BLOCKS = 400;
  const MAX_CHARS = 200000;
  for (let i = 0; i < nodes.length && nextId < MAX_BLOCKS && totalChars < MAX_CHARS; i++) {
    const el = nodes[i];
    const tag = (el.tagName || 'p').toLowerCase();
    try {
      if (el.closest(SKIP)) continue;
    } catch (_) {}
    if ((tag === 'li' || tag === 'blockquote' || tag === 'dd' || tag === 'td') && el.querySelector('p, li, blockquote, pre')) continue;
    if (el.offsetParent === null && getComputedStyle(el).position !== 'fixed') continue;
    const isHeading = tag.length === 2 && tag.charAt(0) === 'h';
    const text = (el.innerText || '').replace(/\s+/g, ' ').trim();
    if (isHeading ? text.length < 3 || text.length > 200 : text.length < 24) continue;
    el.setAttribute('data-focal-para-id', String(nextId));
    results.push({ id: nextId, text: text.slice(0, 4000), tag: tag });
    totalChars += Math.min(text.length, 4000);
    nextId++;
  }
  return JSON.stringify(results);
})();
"""

internal const val FOCAL_EXTRACT_READABLE_JS = """
(function() {
  const candidates = Array.from(document.querySelectorAll('article, main, [role="main"], .post-content, .article-body, .entry-content'));
  let bestRoot = candidates[0] || document.body;
  let bestScore = -1;
  candidates.forEach(function(el) {
    const textLen = (el.innerText || '').length;
    const linkLen = Array.from(el.querySelectorAll('a')).reduce(function(acc, a) {
      return acc + (a.innerText || '').length;
    }, 0);
    const linkDensity = textLen > 0 ? (linkLen / textLen) : 1;
    const score = textLen * (1 - Math.min(linkDensity, 0.85));
    if (score > bestScore) {
      bestScore = score;
      bestRoot = el;
    }
  });
  const SKIP = 'nav, aside, footer, form, [role="navigation"], [aria-hidden="true"], [hidden], script, style, noscript, template';
  function normalizeCompare(raw) {
    return (raw || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  }
  function extractOwnLiText(li) {
    if (!li.querySelector('ul, ol')) {
      return (li.innerText || li.textContent || '').replace(/\s+/g, ' ').trim();
    }
    const clone = li.cloneNode(true);
    clone.querySelectorAll('ul, ol, nav, script, style, noscript, template').forEach(function(sub) {
      sub.remove();
    });
    return (clone.textContent || '').replace(/\s+/g, ' ').trim();
  }
  const ogTitleMeta = document.querySelector('meta[property="og:title"]');
  const ogTitle = ogTitleMeta ? (ogTitleMeta.getAttribute('content') || '').trim() : '';
  const firstH1 = bestRoot ? bestRoot.querySelector('h1') : null;
  const firstH1Text = (firstH1 && !(function(){ try { return !!firstH1.closest(SKIP); } catch(_) { return false; } })())
    ? (firstH1.innerText || firstH1.textContent || '').replace(/\s+/g, ' ').trim()
    : '';
  const resolvedTitle = (firstH1Text.length >= 3 && firstH1Text.length <= 200)
    ? firstH1Text
    : (ogTitle || (document.title || '').trim());
  const normResolvedTitle = normalizeCompare(resolvedTitle);
  const normDocTitlePrefix = normalizeCompare((document.title || '').split(/\s+[|\-–—·:]\s+/)[0] || '');

  const blocks = [];
  const paras = [];
  const olCounters = new WeakMap();
  if (bestRoot) {
    bestRoot.querySelectorAll('h1, h2, h3, h4, p, li, blockquote').forEach(function(el) {
      try { if (el.closest(SKIP)) return; } catch (_) {}
      const tag = (el.tagName || 'p').toLowerCase();
      if (tag !== 'blockquote') {
        try { if (el.closest('blockquote')) return; } catch (_) {}
      } else {
        try {
          if (el.parentElement && el.parentElement.closest('blockquote')) return;
        } catch (_) {}
      }
      if (tag === 'p') {
        try { if (el.closest('li')) return; } catch (_) {}
      }
      const isHeading = tag.length === 2 && tag.charAt(0) === 'h';
      const t = (tag === 'li')
        ? extractOwnLiText(el)
        : (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
      if (isHeading) {
        if (t.length < 3 || t.length > 200) return;
        if (tag === 'h1' && blocks.length === 0) {
          const normH1 = normalizeCompare(t);
          if (normH1 && (normH1 === normResolvedTitle || normH1 === normDocTitlePrefix)) {
            return;
          }
        }
        const kind = (tag === 'h1') ? 'HEADING_1' : ((tag === 'h2') ? 'HEADING_2' : 'HEADING_3');
        blocks.push({ kind: kind, text: t });
        paras.push(t);
      } else if (tag === 'blockquote') {
        if (t.length < 2) return;
        blocks.push({ kind: 'QUOTE', text: t });
        paras.push(t);
      } else if (tag === 'li') {
        if (t.length < 2) return;
        const parentList = el.parentElement && (el.parentElement.tagName === 'OL' || el.parentElement.tagName === 'UL')
          ? el.parentElement
          : (function(){ try { return el.closest('ol, ul'); } catch(_) { return null; } })();
        if (parentList && parentList.tagName === 'OL') {
          let nextIdx = olCounters.has(parentList)
            ? olCounters.get(parentList)
            : (parseInt(parentList.getAttribute('start') || '1', 10) || 1);
          const explicitVal = parseInt(el.getAttribute('value') || '', 10);
          if (!isNaN(explicitVal) && explicitVal > 0) {
            nextIdx = explicitVal;
          }
          olCounters.set(parentList, nextIdx + 1);
          blocks.push({ kind: 'ORDERED_LIST_ITEM', text: t, orderIndex: nextIdx });
          paras.push(nextIdx + '. ' + t);
        } else {
          blocks.push({ kind: 'LIST_ITEM', text: t });
          paras.push('• ' + t);
        }
      } else if (t.length >= 30) {
        blocks.push({ kind: 'PARAGRAPH', text: t });
        paras.push(t);
      }
    });
  }
  const bylineMeta = document.querySelector('meta[name="author"], [rel="author"], .byline, .author');
  const siteMeta = document.querySelector('meta[property="og:site_name"]');
  return JSON.stringify({
    title: resolvedTitle,
    byline: bylineMeta ? (bylineMeta.getAttribute('content') || bylineMeta.innerText || '').trim() : '',
    siteName: siteMeta ? (siteMeta.getAttribute('content') || '').trim() : location.hostname.replace(/^www\./, ''),
    paragraphs: paras,
    blocks: blocks
  });
})();
"""
