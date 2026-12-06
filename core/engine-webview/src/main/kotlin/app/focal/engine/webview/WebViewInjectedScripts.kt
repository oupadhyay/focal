package app.focal.engine.webview

import android.content.MutableContextWrapper
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import app.focal.engine.api.EngineSession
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
    key(webSession.sessionId) {
        val ownParentRef = androidx.compose.runtime.remember { arrayOfNulls<android.view.ViewParent>(1) }
        AndroidView(
            modifier = modifier,
            factory = {
                val view = webSession.webView
                (view.parent as? ViewGroup)?.removeView(view)
                val unwrappedHost = (hostContext as? MutableContextWrapper)?.baseContext ?: hostContext
                (view.context as? MutableContextWrapper)?.let { wrapper ->
                    if (wrapper.baseContext !== unwrappedHost) {
                        wrapper.baseContext = unwrappedHost
                    }
                }
                view.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                view
            },
            update = { view ->
                ownParentRef[0] = view.parent
                val unwrappedHost = (hostContext as? MutableContextWrapper)?.baseContext ?: hostContext
                (view.context as? MutableContextWrapper)?.let { wrapper ->
                    if (wrapper.baseContext !== unwrappedHost) {
                        wrapper.baseContext = unwrappedHost
                    }
                }
            },
            onRelease = { view ->
                val ownParent = ownParentRef[0]
                ownParentRef[0] = null
                // Only detach Activity baseContext when the WebView has NOT been reparented into
                // a newly promoted live host (e.g. LinkPeekSheet -> BrowserViewportScreen).
                val stillOwnedOrDetached = view.parent == null || view.parent === ownParent
                if (stillOwnedOrDetached) {
                    (view.context as? MutableContextWrapper)?.baseContext = view.context.applicationContext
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

internal fun extractHostDomain(url: String): String {
    if (url.isBlank()) return ""
    return try {
        Uri.parse(url).host?.removePrefix("www.").orEmpty()
    } catch (_: Exception) {
        ""
    }
}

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

internal fun unwrapEvaluateJavascriptString(raw: String?): String {
    if (raw.isNullOrBlank() || raw == "null") return "{}"
    return if (raw.startsWith("\"") && raw.endsWith("\"")) {
        JSONArray("[$raw]").getString(0)
    } else {
        raw
    }
}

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

internal fun buildSetMediaPlayingJs(playing: Boolean): String {
    val cmd = if (playing) "m.play().catch(function(){});" else "m.pause();"
    return """
(function() {
  const media = document.querySelectorAll('video, audio');
  media.forEach(function(m) { $cmd });
})();
""".trimIndent()
}

internal const val FOCAL_REQUEST_PIP_JS = """
(function() {
  const v = document.querySelector('video');
  if (v && v.requestPictureInPicture) {
    v.requestPictureInPicture().catch(function(){});
  }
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

    window.__focalPreferredPlaybackRate = window.__focalPreferredPlaybackRate || 1.0;
    function isRealMediaElement(el) {
      if (!el || !el.tagName) return false;
      const tag = el.tagName.toLowerCase();
      if (tag !== 'video' && tag !== 'audio') return false;
      if (typeof HTMLMediaElement !== 'undefined' && !(el instanceof HTMLMediaElement)) return false;
      return document.contains(el);
    }
    function reportMedia(el, playing) {
      if (!isRealMediaElement(el)) return;
      if (window.__focalPreferredPlaybackRate && Math.abs(el.playbackRate - window.__focalPreferredPlaybackRate) > 0.02) {
        el.playbackRate = window.__focalPreferredPlaybackRate;
      }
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
        if (isRealMediaElement(m) && !m.paused && !m.ended && m.readyState > 0) {
          reportMedia(m, true);
          return;
        }
      }
      postBridge({ type: 'media_state', active: false, playing: false });
    }
    document.addEventListener('play', function(e) {
      if (isRealMediaElement(e.target)) reportMedia(e.target, true);
    }, true);
    document.addEventListener('pause', function(e) {
      if (isRealMediaElement(e.target)) reportMedia(e.target, false);
    }, true);
    document.addEventListener('ratechange', function(e) {
      if (isRealMediaElement(e.target)) reportMedia(e.target, !e.target.paused);
    }, true);
    document.addEventListener('ended', function(e) {
      const t = (e.target && e.target.tagName || '').toLowerCase();
      if (t === 'video' || t === 'audio') reportMediaInactive();
    }, true);
    document.addEventListener('emptied', function(e) {
      const t = (e.target && e.target.tagName || '').toLowerCase();
      if (t === 'video' || t === 'audio') reportMediaInactive();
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
  const candidates = Array.from(document.querySelectorAll('article, main, [role="main"], .post-content, .article-body'));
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
  const paras = [];
  const SKIP = 'nav, aside, footer, form, [role="navigation"], [aria-hidden="true"], [hidden]';
  if (bestRoot) {
    bestRoot.querySelectorAll('h1, h2, h3, h4, p, li, blockquote').forEach(function(el) {
      try { if (el.closest(SKIP)) return; } catch (_) {}
      const tag = (el.tagName || 'p').toLowerCase();
      if ((tag === 'li' || tag === 'blockquote') && el.querySelector('p, li, blockquote')) return;
      const isHeading = tag.length === 2 && tag.charAt(0) === 'h';
      const t = (el.innerText || '').replace(/\s+/g, ' ').trim();
      if (isHeading ? (t.length >= 3 && t.length <= 200) : t.length >= 30) {
        paras.push(tag === 'li' ? ('• ' + t) : t);
      }
    });
  }
  const bylineMeta = document.querySelector('meta[name="author"], [rel="author"], .byline, .author');
  const siteMeta = document.querySelector('meta[property="og:site_name"]');
  return JSON.stringify({
    title: document.title || '',
    byline: bylineMeta ? (bylineMeta.getAttribute('content') || bylineMeta.innerText || '').trim() : '',
    siteName: siteMeta ? (siteMeta.getAttribute('content') || '').trim() : location.hostname.replace(/^www\./, ''),
    paragraphs: paras
  });
})();
"""
