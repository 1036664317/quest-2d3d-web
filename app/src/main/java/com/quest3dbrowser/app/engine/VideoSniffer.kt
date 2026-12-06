package com.quest3dbrowser.app.engine

import android.webkit.CookieManager
import com.quest3dbrowser.app.data.SniffedVideo
import java.net.URI
import java.util.Locale

object VideoSniffer {

  private val ignoredExtensions = setOf(
    ".js", ".mjs", ".css", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".ico",
    ".svg", ".woff", ".woff2", ".ttf", ".otf", ".eot", ".vtt", ".srt", ".ass",
    ".json", ".xml", ".txt", ".html", ".htm", ".wasm", ".onnx",
    ".ts", ".m4s", ".aac", ".mp3", ".ogg", ".wav", ".flac",
  )

  private val ignoredSubstrings = listOf(
    "favicon", "doubleclick", "googlesyndication", "google-analytics",
    "googletagmanager", "facebook.com/tr", "beacon", "/log?", "/telemetry",
    "seg-", "chunk_", "chunk-", "fragment", ".ts?", ".m4s?",
  )

  data class VideoMatch(
    val formatLabel: String,
    val mimeType: String,
  )

  fun classifyUrl(rawUrl: String, hintedMime: String = ""): VideoMatch? {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
      !trimmed.startsWith("https://", ignoreCase = true)
    ) {
      return null
    }

    val lower = trimmed.lowercase(Locale.ROOT)
    val lowerMime = hintedMime.lowercase(Locale.ROOT)

    if (lower.contains("127.0.0.1") || lower.contains("localhost")) {
      return null
    }

    if (ignoredSubstrings.any { lower.contains(it) }) {
      return null
    }

    val pathWithoutQuery = lower.substringBefore("?").substringBefore("#")
    if (ignoredExtensions.any { pathWithoutQuery.endsWith(it) }) {
      return null
    }

    // Ignore audio-only streams
    if (lowerMime.startsWith("audio/") || lower.contains("mime=audio") || lower.contains("mime%3daudio")) {
      return null
    }

    // HLS (.m3u8)
    if (pathWithoutQuery.endsWith(".m3u8") ||
      lowerMime.contains("mpegurl") ||
      lower.contains(".m3u8?") ||
      lower.contains(".m3u8&") ||
      lower.contains("format=m3u8") ||
      lower.contains("/playlist.m3u8")
    ) {
      return VideoMatch(formatLabel = "HLS", mimeType = "application/x-mpegURL")
    }

    // Progressive video (.mp4 / .webm / .mov / .m4v)
    if (pathWithoutQuery.endsWith(".mp4") || lowerMime.contains("video/mp4") || lower.contains("mime=video/mp4") || lower.contains("mime%3dvideo%2fmp4")) {
      return VideoMatch(formatLabel = "MP4", mimeType = "video/mp4")
    }
    if (pathWithoutQuery.endsWith(".webm") || lowerMime.contains("video/webm") || lower.contains("mime=video/webm") || lower.contains("mime%3dvideo%2fwebm")) {
      return VideoMatch(formatLabel = "WEBM", mimeType = "video/webm")
    }
    if (pathWithoutQuery.endsWith(".m4v") || pathWithoutQuery.endsWith(".mov")) {
      return VideoMatch(formatLabel = "MP4", mimeType = "video/mp4")
    }
    if (pathWithoutQuery.endsWith(".ogv")) {
      return VideoMatch(formatLabel = "OGV", mimeType = "video/ogg")
    }
    if (lowerMime.startsWith("video/")) {
      return VideoMatch(formatLabel = "VIDEO", mimeType = hintedMime.ifBlank { "video/mp4" })
    }

    return null
  }

  fun buildHeaders(
    requestUrl: String,
    requestHeaders: Map<String, String> = emptyMap(),
    pageUrl: String = "",
    userAgent: String = "",
  ): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    requestHeaders.forEach { (k, v) ->
      if (k.isNotBlank() && v.isNotBlank()) {
        result[k] = v
      }
    }

    if (result.keys.none { it.equals("User-Agent", ignoreCase = true) } && userAgent.isNotBlank()) {
      result["User-Agent"] = userAgent
    }
    if (result.keys.none { it.equals("Referer", ignoreCase = true) } && pageUrl.startsWith("http", ignoreCase = true)) {
      result["Referer"] = pageUrl
      try {
        val uri = URI(pageUrl)
        if (!uri.scheme.isNullOrBlank() && !uri.authority.isNullOrBlank()) {
          result.putIfAbsent("Origin", "${uri.scheme}://${uri.authority}")
        }
      } catch (_: Exception) {}
    }

    if (result.keys.none { it.equals("Cookie", ignoreCase = true) }) {
      val cm = try {
        CookieManager.getInstance()
      } catch (_: Exception) {
        null
      }
      val cookie = cm?.getCookie(requestUrl)?.takeIf { it.isNotBlank() }
        ?: pageUrl.takeIf { it.startsWith("http", ignoreCase = true) }?.let { cm?.getCookie(it) }
      if (!cookie.isNullOrBlank()) {
        result["Cookie"] = cookie
      }
    }

    return result
  }

  fun createSniffedVideo(
    url: String,
    match: VideoMatch,
    pageTitle: String,
    pageUrl: String,
    headers: Map<String, String>,
    width: Int = 0,
    height: Int = 0,
    durationSec: Double = 0.0,
    source: String = "network",
  ): SniffedVideo {
    val cleanTitle = pageTitle
      .trim()
      .ifBlank { extractFallbackName(url) }
      .take(120)
    return SniffedVideo(
      id = url,
      url = url,
      title = cleanTitle,
      pageUrl = pageUrl,
      headers = headers,
      mimeType = match.mimeType,
      formatLabel = match.formatLabel,
      width = width,
      height = height,
      durationSec = durationSec,
      source = source,
    )
  }

  private fun extractFallbackName(url: String): String {
    return try {
      val path = URI(url).path ?: ""
      path.substringAfterLast('/').substringBefore('?').ifBlank { URI(url).host ?: "网页视频" }
    } catch (_: Exception) {
      "网页视频"
    }
  }

  const val PAUSE_ALL_VIDEOS_JS: String = """
    (function() {
      function pauseInDoc(doc) {
        if (!doc) return;
        try {
          var list = doc.querySelectorAll('video');
          for (var i = 0; i < list.length; i++) {
            try { list[i].pause(); list[i].muted = true; } catch (_) {}
          }
          var frames = doc.querySelectorAll('iframe');
          for (var j = 0; j < frames.length; j++) {
            try { pauseInDoc(frames[j].contentDocument); } catch (_) {}
          }
        } catch (_) {}
      }
      pauseInDoc(document);
    })();
  """

  val SNIFFER_INJECT_JS: String = """
    (function() {
      function report(url, mime, w, h, dur, srcTag) {
        if (!url || typeof url !== 'string') return;
        if (!/^https?:\/\//i.test(url)) return;
        try {
          if (window.Quest3DSniffer && window.Quest3DSniffer.onVideoFound) {
            window.Quest3DSniffer.onVideoFound(
              url,
              mime || '',
              document.title || '',
              Math.round(w || 0),
              Math.round(h || 0),
              Number.isFinite(dur) ? dur : 0,
              srcTag || 'dom'
            );
          }
        } catch (_) {}
      }

      function inspectVideoEl(v) {
        if (!v) return;
        var cand = v.currentSrc || v.src || '';
        var w = v.videoWidth || 0;
        var h = v.videoHeight || 0;
        var d = v.duration || 0;
        if (cand && /^https?:\/\//i.test(cand)) {
          report(cand, '', w, h, d, 'video-el');
        }
        var sources = v.querySelectorAll ? v.querySelectorAll('source') : [];
        for (var i = 0; i < sources.length; i++) {
          var s = sources[i];
          if (s && s.src && /^https?:\/\//i.test(s.src)) {
            report(s.src, s.type || '', w, h, d, 'source-el');
          }
        }
      }

      function scanDom() {
        try {
          var videos = document.querySelectorAll('video');
          for (var i = 0; i < videos.length; i++) {
            inspectVideoEl(videos[i]);
          }
          var sources = document.querySelectorAll('source[src]');
          for (var j = 0; j < sources.length; j++) {
            var s = sources[j];
            if (s.src && /^https?:\/\//i.test(s.src)) {
              report(s.src, s.type || '', 0, 0, 0, 'source-el');
            }
          }
        } catch (_) {}
      }

      window.__q3dScanDom = scanDom;
      window.__q3dPauseAllVideos = function() {
        try {
          var vids = document.querySelectorAll('video');
          for (var i = 0; i < vids.length; i++) {
            try { vids[i].pause(); vids[i].muted = true; } catch (_) {}
          }
        } catch (_) {}
      };

      if (window.__q3dSnifferInstalled) {
        scanDom();
        return;
      }
      window.__q3dSnifferInstalled = true;

      document.addEventListener('play', function(ev) {
        if (ev && ev.target && ev.target.tagName === 'VIDEO') inspectVideoEl(ev.target);
      }, true);
      document.addEventListener('loadedmetadata', function(ev) {
        if (ev && ev.target && ev.target.tagName === 'VIDEO') inspectVideoEl(ev.target);
      }, true);

      if (window.fetch) {
        var origFetch = window.fetch;
        window.fetch = function(input, init) {
          try {
            var reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
            if (reqUrl && /\.(m3u8|mp4|webm|m4v)(\?|#|${'$'})|mime=video/i.test(reqUrl)) {
              report(reqUrl, '', 0, 0, 0, 'fetch');
            }
          } catch (_) {}
          return origFetch.apply(this, arguments);
        };
      }

      if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
        var origOpen = window.XMLHttpRequest.prototype.open;
        window.XMLHttpRequest.prototype.open = function(method, url) {
          try {
            if (typeof url === 'string' && /\.(m3u8|mp4|webm|m4v)(\?|#|${'$'})|mime=video/i.test(url)) {
              var absUrl = new URL(url, window.location.href).href;
              report(absUrl, '', 0, 0, 0, 'xhr');
            }
          } catch (_) {}
          return origOpen.apply(this, arguments);
        };
      }

      if (window.MutationObserver && document.documentElement) {
        var obs = new MutationObserver(function() { scanDom(); });
        obs.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
      }

      scanDom();
    })();
  """.trimIndent()
}
