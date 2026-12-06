package com.quest3dbrowser.app.engine

import android.webkit.CookieManager
import com.quest3dbrowser.app.data.SniffedVideo
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object VideoSniffer {

  private val segmentExtensions = setOf(
    ".ts", ".m4s", ".aac", ".mp3", ".ogg", ".wav", ".flac", ".key",
  )

  private val ignoredExtensions = setOf(
    ".js", ".mjs", ".css", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".ico",
    ".svg", ".woff", ".woff2", ".ttf", ".otf", ".eot", ".vtt", ".srt", ".ass",
    ".json", ".xml", ".txt", ".html", ".htm", ".wasm", ".onnx", ".map",
    ".pdf", ".zip", ".gz", ".br",
  ) + segmentExtensions

  private val staticProbeRejectExtensions = ignoredExtensions

  private val analyticsSubstrings = listOf(
    "favicon", "doubleclick", "googlesyndication", "google-analytics",
    "googletagmanager", "facebook.com/tr", "beacon", "/log?", "/telemetry",
    "hm.baidu", "cnzz", "sentry", "clarity.ms",
  )

  private val segmentSubstrings = listOf(
    "seg-", "chunk_", "chunk-", "fragment", ".ts?", ".m4s?",
  )

  private val nonVideoApiHints = listOf(
    "/user", "/login", "/auth", "/comment", "/danmu", "/barrage",
    "/search", "/recommend", "/history", "/favorite", "/collect",
    "/config", "/setting", "/notice", "/banner", "/hot", "/rank",
    "/category", "/home", "/profile", "/stat", "/report", "/ping",
    "/heartbeat", "/captcha",
  )

  private val streamUrlHints = listOf(
    "m3u", "hls", "mp4", "mpd", "flv", "stream", "video", "play", "vod",
    "media", "manifest", "master", "playlist", "proxy", "parse",
    "chunklist", "av_", "episode", "movie", "clip",
  )

  private val rejectedSecFetchDest = setOf(
    "document", "iframe", "script", "style", "image", "font", "manifest",
    "worker", "sharedworker", "serviceworker", "audio", "track", "object", "embed",
  )

  private val m3u8Regex = Regex("""\.m3u8?(?:$|[\?&#/])""")
  private val mp4Regex = Regex("""\.(?:mp4|m4v|mov)(?:$|[\?&#])""")
  private val webmRegex = Regex("""\.webm(?:$|[\?&#])""")
  private val mpdRegex = Regex("""\.mpd(?:$|[\?&#])""")
  private val flvRegex = Regex("""\.flv(?:$|[\?&#])""")

  private val probeExecutor = Executors.newFixedThreadPool(4) { r ->
    Thread(r, "Quest3D-SniffProbe").apply { isDaemon = true }
  }
  private val probedUrls = ConcurrentHashMap<String, Long>()
  private const val PROBE_TTL_MS = 60_000L

  data class VideoMatch(
    val formatLabel: String,
    val mimeType: String,
  )

  private fun safeDecodeLower(raw: String): String {
    val lower = raw.lowercase(Locale.ROOT)
    return try {
      URLDecoder.decode(raw, "UTF-8").lowercase(Locale.ROOT)
    } catch (_: Exception) {
      lower
    }
  }

  private fun headerValueIgnoreCase(headers: Map<String, String>, name: String): String {
    return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
  }

  fun classifyUrl(rawUrl: String, hintedMime: String = ""): VideoMatch? {
    val trimmed = rawUrl.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith("data:application/vnd.apple.mpegurl;base64,") ||
      lower.startsWith("data:application/x-mpegurl;base64,")
    ) {
      return VideoMatch(formatLabel = "HLS", mimeType = "application/x-mpegURL")
    }

    if (!trimmed.startsWith("http://", ignoreCase = true) &&
      !trimmed.startsWith("https://", ignoreCase = true)
    ) {
      return null
    }

    val lowerMime = hintedMime.lowercase(Locale.ROOT)

    if (lower.contains("127.0.0.1") || lower.contains("localhost")) {
      return null
    }

    // Ignore audio-only and raw MPEG-TS segment streams
    if (lowerMime.startsWith("audio/") ||
      lowerMime.contains("video/mp2t") ||
      lowerMime.contains("mp2t") ||
      lower.contains("mime=audio") ||
      lower.contains("mime%3daudio")
    ) {
      return null
    }

    if (analyticsSubstrings.any { lower.contains(it) }) {
      return null
    }

    val pathWithoutQuery = lower.substringBefore("?").substringBefore("#")
    val decodedLower = safeDecodeLower(trimmed)

    // 1. MIME-first classification (covers extensionless or .txt/.png-disguised streams)
    if (lowerMime.contains("mpegurl")) {
      return VideoMatch(formatLabel = "HLS", mimeType = "application/x-mpegURL")
    }
    if (lowerMime.contains("dash+xml")) {
      return VideoMatch(formatLabel = "DASH", mimeType = "application/dash+xml")
    }
    if (lowerMime.startsWith("video/")) {
      if (segmentExtensions.any { pathWithoutQuery.endsWith(it) }) {
        return null
      }
      val cleanMime = hintedMime.substringBefore(";").trim()
      return when {
        lowerMime.contains("video/mp4") -> VideoMatch(formatLabel = "MP4", mimeType = "video/mp4")
        lowerMime.contains("video/webm") -> VideoMatch(formatLabel = "WEBM", mimeType = "video/webm")
        lowerMime.contains("video/x-flv") -> VideoMatch(formatLabel = "FLV", mimeType = "video/x-flv")
        else -> VideoMatch(formatLabel = "VIDEO", mimeType = cleanMime)
      }
    }

    // 2. HLS URL patterns (checked before segmentSubstrings so playlists containing "chunk"/"fragment" are kept)
    val isHlsUrl = m3u8Regex.containsMatchIn(lower) ||
      m3u8Regex.containsMatchIn(decodedLower) ||
      lower.contains("format=m3u8") ||
      lower.contains("type=m3u8") ||
      lower.contains("/m3u8/") ||
      (lower.contains("/hls/") && !ignoredExtensions.any { pathWithoutQuery.endsWith(it) })
    if (isHlsUrl) {
      if (segmentExtensions.any { pathWithoutQuery.endsWith(it) }) {
        return null
      }
      return VideoMatch(formatLabel = "HLS", mimeType = "application/x-mpegURL")
    }

    if (segmentSubstrings.any { lower.contains(it) }) {
      return null
    }
    if (ignoredExtensions.any { pathWithoutQuery.endsWith(it) }) {
      return null
    }

    // 3. DASH (.mpd)
    if (mpdRegex.containsMatchIn(lower) || mpdRegex.containsMatchIn(decodedLower)) {
      return VideoMatch(formatLabel = "DASH", mimeType = "application/dash+xml")
    }

    // 4. Progressive video (.mp4 / .m4v / .mov / .webm / .flv / .ogv)
    if (mp4Regex.containsMatchIn(lower) ||
      mp4Regex.containsMatchIn(decodedLower) ||
      decodedLower.contains("mime=video/mp4")
    ) {
      return VideoMatch(formatLabel = "MP4", mimeType = "video/mp4")
    }
    if (webmRegex.containsMatchIn(lower) ||
      webmRegex.containsMatchIn(decodedLower) ||
      decodedLower.contains("mime=video/webm")
    ) {
      return VideoMatch(formatLabel = "WEBM", mimeType = "video/webm")
    }
    if (flvRegex.containsMatchIn(lower) || flvRegex.containsMatchIn(decodedLower)) {
      return VideoMatch(formatLabel = "FLV", mimeType = "video/x-flv")
    }
    if (pathWithoutQuery.endsWith(".ogv")) {
      return VideoMatch(formatLabel = "OGV", mimeType = "video/ogg")
    }

    return null
  }

  fun shouldProbeCandidate(
    rawUrl: String,
    method: String?,
    isForMainFrame: Boolean,
    requestHeaders: Map<String, String>,
  ): Boolean {
    if (!method.equals("GET", ignoreCase = true) || isForMainFrame) {
      return false
    }
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
      !trimmed.startsWith("https://", ignoreCase = true)
    ) {
      return false
    }
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.contains("127.0.0.1") || lower.contains("localhost")) {
      return false
    }
    if (analyticsSubstrings.any { lower.contains(it) }) {
      return false
    }

    val secFetchDest = headerValueIgnoreCase(requestHeaders, "Sec-Fetch-Dest").lowercase(Locale.ROOT)
    if (secFetchDest == "video") {
      return true
    }
    if (secFetchDest in rejectedSecFetchDest) {
      return false
    }

    val pathWithoutQuery = lower.substringBefore("?").substringBefore("#")
    if (staticProbeRejectExtensions.any { pathWithoutQuery.endsWith(it) }) {
      return false
    }
    if (segmentSubstrings.any { lower.contains(it) }) {
      return false
    }

    val rangeHeader = headerValueIgnoreCase(requestHeaders, "Range")
    if (rangeHeader.isNotBlank()) {
      return true
    }

    if (nonVideoApiHints.any { pathWithoutQuery.contains(it) }) {
      return false
    }

    if (streamUrlHints.any { lower.contains(it) }) {
      return true
    }

    val lastSegment = pathWithoutQuery.substringAfterLast('/')
    return lower.contains("?") && lastSegment.isNotEmpty() && !lastSegment.contains('.')
  }

  fun probeUrlAsync(
    rawUrl: String,
    headers: Map<String, String>,
    onMatch: (resolvedUrl: String, match: VideoMatch) -> Unit,
  ) {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
      !trimmed.startsWith("https://", ignoreCase = true)
    ) {
      return
    }
    val now = System.currentTimeMillis()
    val prev = probedUrls[trimmed]
    if (prev != null && (now - prev) < PROBE_TTL_MS) {
      return
    }
    if (probedUrls.size > 400) {
      probedUrls.entries.removeIf { (now - it.value) > PROBE_TTL_MS }
    }
    probedUrls[trimmed] = now

    probeExecutor.execute {
      var conn: HttpURLConnection? = null
      try {
        var currentUrl = trimmed
        for (hop in 0 until 5) {
          val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 3500
            readTimeout = 3500
            requestMethod = "GET"
            headers.forEach { (k, v) ->
              if (!k.equals("Host", ignoreCase = true) &&
                !k.equals("Content-Length", ignoreCase = true) &&
                !k.equals("Accept-Encoding", ignoreCase = true) &&
                !k.equals("Range", ignoreCase = true)
              ) {
                setRequestProperty(k, v)
              }
            }
            setRequestProperty("Range", "bytes=0-1023")
            setRequestProperty("Accept-Encoding", "identity")
          }
          val code = c.responseCode
          if (code in 300..399) {
            val loc = c.getHeaderField("Location")
            c.disconnect()
            if (loc.isNullOrBlank()) return@execute
            currentUrl = URL(URL(currentUrl), loc).toString()
            continue
          }
          conn = c
          break
        }

        val activeConn = conn ?: return@execute
        val code = activeConn.responseCode
        if (code !in 200..299) return@execute

        val contentType = activeConn.contentType.orEmpty().lowercase(Locale.ROOT)
        if (contentType.contains("mp2t") ||
          contentType.startsWith("audio/") ||
          contentType.startsWith("image/") ||
          contentType.contains("text/html") ||
          contentType.contains("javascript") ||
          contentType.contains("text/css") ||
          contentType.startsWith("font/")
        ) {
          return@execute
        }

        val directMatch = classifyUrl(currentUrl, contentType)
        if (directMatch != null) {
          onMatch(currentUrl, directMatch)
          return@execute
        }

        val buf = ByteArray(2048)
        var totalRead = 0
        activeConn.inputStream?.use { input ->
          while (totalRead < buf.size) {
            val n = input.read(buf, totalRead, buf.size - totalRead)
            if (n <= 0) break
            totalRead += n
          }
        }
        if (totalRead <= 0) return@execute

        val textPrefix = String(buf, 0, totalRead, Charsets.UTF_8)
          .removePrefix("\uFEFF")
          .trimStart()
        if (textPrefix.startsWith("#EXTM3U", ignoreCase = true) &&
          (textPrefix.contains("#EXT-X-", ignoreCase = true) ||
            textPrefix.contains("#EXTINF", ignoreCase = true) ||
            textPrefix.contains("http", ignoreCase = true) ||
            textPrefix.contains(".ts", ignoreCase = true))
        ) {
          onMatch(currentUrl, VideoMatch(formatLabel = "HLS", mimeType = "application/x-mpegURL"))
          return@execute
        }
        if (textPrefix.take(512).contains("<MPD", ignoreCase = true)) {
          onMatch(currentUrl, VideoMatch(formatLabel = "DASH", mimeType = "application/dash+xml"))
          return@execute
        }

        // Binary container magic signatures: MP4 ('ftyp'), WebM (EBML 0x1A45DFA3), FLV ('FLV')
        if (totalRead >= 12 &&
          buf[4] == 'f'.code.toByte() &&
          buf[5] == 't'.code.toByte() &&
          buf[6] == 'y'.code.toByte() &&
          buf[7] == 'p'.code.toByte()
        ) {
          onMatch(currentUrl, VideoMatch(formatLabel = "MP4", mimeType = "video/mp4"))
          return@execute
        }
        if (totalRead >= 4 &&
          buf[0] == 0x1A.toByte() &&
          buf[1] == 0x45.toByte() &&
          buf[2] == 0xDF.toByte() &&
          buf[3] == 0xA3.toByte()
        ) {
          onMatch(currentUrl, VideoMatch(formatLabel = "WEBM", mimeType = "video/webm"))
          return@execute
        }
        if (totalRead >= 4 &&
          buf[0] == 'F'.code.toByte() &&
          buf[1] == 'L'.code.toByte() &&
          buf[2] == 'V'.code.toByte()
        ) {
          onMatch(currentUrl, VideoMatch(formatLabel = "FLV", mimeType = "video/x-flv"))
          return@execute
        }
      } catch (_: Exception) {
      } finally {
        try {
          conn?.disconnect()
        } catch (_: Exception) {
        }
      }
    }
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
      val refererUrl = headerValueIgnoreCase(result, "Referer")
      val cookie = cm?.getCookie(requestUrl)?.takeIf { it.isNotBlank() }
        ?: refererUrl.takeIf { it.startsWith("http", ignoreCase = true) }?.let { cm?.getCookie(it) }?.takeIf { it.isNotBlank() }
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
    if (url.startsWith("data:", ignoreCase = true)) {
      return "合成 HLS 视频流"
    }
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
      var MEDIA_URL_RE = /\.(m3u8?|mp4|webm|m4v|mov|mpd|flv)(\?|#|&|${'$'})|format=m3u8|mime=video|\/m3u8\/|\/hls\//i;
      var NON_MEDIA_TEXT_RE = /\.(ts|m4s|png|jpe?g|webp|gif|svg|css|js|woff2?)(\?|#|${'$'})/i;

      function toAbsUrl(u, base) {
        if (!u || typeof u !== 'string') return '';
        if (/^data:application\/(vnd\.apple\.|x-)mpegurl;base64,/i.test(u)) return u;
        try {
          return new URL(u, base || window.location.href).href;
        } catch (_) {
          return u;
        }
      }

      function looksLikeMediaUrl(u) {
        if (!u || typeof u !== 'string') return false;
        if (MEDIA_URL_RE.test(u)) return true;
        try {
          var dec = decodeURIComponent(u);
          if (dec !== u && MEDIA_URL_RE.test(dec)) return true;
        } catch (_) {}
        return false;
      }

      function report(url, mime, w, h, dur, srcTag) {
        if (!url || typeof url !== 'string') return;
        var abs = toAbsUrl(url);
        if (!/^https?:\/\//i.test(abs) && !/^data:application\/(vnd\.apple\.|x-)mpegurl;base64,/i.test(abs)) return;
        try {
          var bridge = window.Quest3DSniffer || (window.top && window.top.Quest3DSniffer);
          if (bridge && bridge.onVideoFound) {
            bridge.onVideoFound(
              abs,
              mime || '',
              (window.top && window.top.document && window.top.document.title) || document.title || '',
              Math.round(w || 0),
              Math.round(h || 0),
              Number.isFinite(dur) ? dur : 0,
              srcTag || 'dom'
            );
          }
        } catch (_) {}
      }

      function inspectTextForMedia(text, respUrl, ct, srcTag) {
        var lowCt = (ct || '').toLowerCase();
        if (lowCt.indexOf('mpegurl') !== -1) {
          report(respUrl, 'application/x-mpegURL', 0, 0, 0, srcTag);
          return;
        }
        if (lowCt.indexOf('dash+xml') !== -1) {
          report(respUrl, 'application/dash+xml', 0, 0, 0, srcTag);
          return;
        }
        if (/^video\//i.test(lowCt) && lowCt.indexOf('mp2t') === -1) {
          report(respUrl, lowCt.split(';')[0], 0, 0, 0, srcTag);
          return;
        }
        if (!text || typeof text !== 'string') return;
        var trimmed = text.replace(/^\uFEFF/, '').trimStart();
        if (trimmed.indexOf('#EXTM3U') === 0) {
          report(respUrl, 'application/x-mpegURL', 0, 0, 0, srcTag + '-m3u8');
          return;
        }
        if (trimmed.slice(0, 512).indexOf('<MPD') !== -1) {
          report(respUrl, 'application/dash+xml', 0, 0, 0, srcTag + '-mpd');
          return;
        }
        if (text.length <= 300000 && (lowCt.indexOf('json') !== -1 || lowCt.indexOf('text/plain') !== -1 || !lowCt)) {
          if (lowCt.indexOf('html') !== -1 || lowCt.indexOf('javascript') !== -1 || lowCt.indexOf('css') !== -1) return;
          var normalized = text.replace(/\\\//g, '/').replace(/\\u0026/gi, '&');
          var matches = normalized.match(/https?:\/\/[^\s"'<>\\]+/g);
          if (matches) {
            var reportedCount = 0;
            for (var i = 0; i < matches.length && reportedCount < 6; i++) {
              var cand = matches[i];
              if (looksLikeMediaUrl(cand) && !NON_MEDIA_TEXT_RE.test(cand)) {
                report(cand, '', 0, 0, 0, 'api-json');
                reportedCount++;
              }
            }
          }
        }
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

      function installOnWindow(win, doc) {
        if (!win || !doc) return;
        try {
          if (win.__q3dSnifferInstalled) return;
          win.__q3dSnifferInstalled = true;
        } catch (_) {
          return;
        }

        try {
          doc.addEventListener('play', function(ev) {
            if (ev && ev.target && ev.target.tagName === 'VIDEO') inspectVideoEl(ev.target);
          }, true);
          doc.addEventListener('loadedmetadata', function(ev) {
            if (ev && ev.target && ev.target.tagName === 'VIDEO') inspectVideoEl(ev.target);
          }, true);
        } catch (_) {}

        try {
          if (win.HTMLMediaElement && win.HTMLMediaElement.prototype) {
            var srcDesc = Object.getOwnPropertyDescriptor(win.HTMLMediaElement.prototype, 'src');
            if (srcDesc && srcDesc.set) {
              Object.defineProperty(win.HTMLMediaElement.prototype, 'src', {
                configurable: true,
                enumerable: srcDesc.enumerable,
                get: srcDesc.get,
                set: function(val) {
                  try {
                    if (typeof val === 'string' && /^https?:\/\//i.test(toAbsUrl(val, doc.location && doc.location.href))) {
                      report(toAbsUrl(val, doc.location && doc.location.href), '', this.videoWidth || 0, this.videoHeight || 0, this.duration || 0, 'media-src');
                    }
                  } catch (_) {}
                  return srcDesc.set.call(this, val);
                }
              });
            }
            var origSetAttr = win.HTMLMediaElement.prototype.setAttribute;
            win.HTMLMediaElement.prototype.setAttribute = function(name, value) {
              try {
                if (typeof name === 'string' && name.toLowerCase() === 'src' && typeof value === 'string') {
                  var absAttr = toAbsUrl(value, doc.location && doc.location.href);
                  if (/^https?:\/\//i.test(absAttr)) {
                    report(absAttr, '', this.videoWidth || 0, this.videoHeight || 0, this.duration || 0, 'media-src');
                  }
                }
              } catch (_) {}
              return origSetAttr.apply(this, arguments);
            };
          }
        } catch (_) {}

        try {
          if (win.fetch) {
            var origFetch = win.fetch;
            win.fetch = function(input, init) {
              var reqUrl = '';
              try {
                reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                if (reqUrl && looksLikeMediaUrl(reqUrl)) {
                  report(toAbsUrl(reqUrl, doc.location && doc.location.href), '', 0, 0, 0, 'fetch');
                }
              } catch (_) {}
              var promise = origFetch.apply(this, arguments);
              try {
                if (promise && promise.then) {
                  promise.then(function(res) {
                    try {
                      if (!res) return;
                      var respUrl = res.url || toAbsUrl(reqUrl, doc.location && doc.location.href);
                      var ct = (res.headers && res.headers.get) ? (res.headers.get('content-type') || '') : '';
                      var lowCt = ct.toLowerCase();
                      if (lowCt.indexOf('mpegurl') !== -1 || lowCt.indexOf('dash+xml') !== -1 || (/^video\//i.test(lowCt) && lowCt.indexOf('mp2t') === -1)) {
                        inspectTextForMedia('', respUrl, ct, 'fetch-ct');
                        return;
                      }
                      if (/^(image|audio|font)\/|video\/mp2t|wasm|pdf|zip|html|css|javascript/i.test(lowCt)) return;
                      if (!res.clone) return;
                      var cl = res.headers && res.headers.get ? parseInt(res.headers.get('content-length') || '0', 10) : 0;
                      if (cl > 300000) return;
                      var cloned = res.clone();
                      if (cloned.body && cloned.body.getReader) {
                        var reader = cloned.body.getReader();
                        var decoder = new TextDecoder('utf-8');
                        var textAcc = '';
                        function readMore() {
                          return reader.read().then(function(chunk) {
                            if (chunk && chunk.value) {
                              textAcc += decoder.decode(chunk.value, { stream: !chunk.done });
                            }
                            if ((chunk && chunk.done) || textAcc.length >= 32768) {
                              if (chunk && !chunk.done) {
                                try { reader.cancel(); } catch (_) {}
                              }
                              inspectTextForMedia(textAcc, respUrl, ct, 'fetch-body');
                              return;
                            }
                            return readMore();
                          }).catch(function() {});
                        }
                        readMore();
                      } else if (cloned.text) {
                        cloned.text().then(function(txt) {
                          inspectTextForMedia(txt, respUrl, ct, 'fetch-body');
                        }).catch(function() {});
                      }
                    } catch (_) {}
                  }).catch(function() {});
                }
              } catch (_) {}
              return promise;
            };
          }
        } catch (_) {}

        try {
          if (win.XMLHttpRequest && win.XMLHttpRequest.prototype) {
            var origOpen = win.XMLHttpRequest.prototype.open;
            var origSend = win.XMLHttpRequest.prototype.send;
            win.XMLHttpRequest.prototype.open = function(method, url) {
              try {
                this._q3dUrl = (typeof url === 'string') ? toAbsUrl(url, doc.location && doc.location.href) : '';
                if (this._q3dUrl && looksLikeMediaUrl(this._q3dUrl)) {
                  report(this._q3dUrl, '', 0, 0, 0, 'xhr');
                }
              } catch (_) {}
              return origOpen.apply(this, arguments);
            };
            win.XMLHttpRequest.prototype.send = function() {
              try {
                var xhr = this;
                if (!xhr._q3dHooked) {
                  xhr._q3dHooked = true;
                  xhr.addEventListener('load', function() {
                    try {
                      var respUrl = xhr.responseURL || xhr._q3dUrl || '';
                      var ct = (xhr.getResponseHeader && xhr.getResponseHeader('content-type')) || '';
                      var lowCt = ct.toLowerCase();
                      if (lowCt.indexOf('mpegurl') !== -1 || lowCt.indexOf('dash+xml') !== -1 || (/^video\//i.test(lowCt) && lowCt.indexOf('mp2t') === -1)) {
                        inspectTextForMedia('', respUrl, ct, 'xhr-ct');
                        return;
                      }
                      if (xhr.responseType === '' || xhr.responseType === 'text') {
                        inspectTextForMedia(xhr.responseText || '', respUrl, ct, 'xhr-body');
                      } else if (xhr.responseType === 'arraybuffer' && xhr.response && xhr.response.byteLength >= 20 && xhr.response.byteLength <= 524288) {
                        var headBytes = new Uint8Array(xhr.response, 0, Math.min(256, xhr.response.byteLength));
                        var headStr = new TextDecoder('utf-8').decode(headBytes).replace(/^\uFEFF/, '').trimStart();
                        if (headStr.indexOf('#EXTM3U') === 0) {
                          report(respUrl, 'application/x-mpegURL', 0, 0, 0, 'xhr-ab-m3u8');
                        }
                      }
                    } catch (_) {}
                  });
                }
              } catch (_) {}
              return origSend.apply(this, arguments);
            };
          }
        } catch (_) {}

        try {
          if (win.URL && win.URL.createObjectURL) {
            var origCreateObjUrl = win.URL.createObjectURL;
            win.URL.createObjectURL = function(obj) {
              var out = origCreateObjUrl.apply(this, arguments);
              try {
                if (obj && typeof obj.text === 'function' && obj.size > 20 && obj.size <= 524288) {
                  obj.text().then(function(txt) {
                    if (!txt) return;
                    var trimmed = txt.replace(/^\uFEFF/, '').trimStart();
                    if (trimmed.indexOf('#EXTM3U') === 0 && /https?:\/\//i.test(trimmed)) {
                      var b64 = btoa(unescape(encodeURIComponent(txt)));
                      report('data:application/vnd.apple.mpegurl;base64,' + b64, 'application/x-mpegURL', 0, 0, 0, 'blob-m3u8');
                    }
                  }).catch(function() {});
                }
              } catch (_) {}
              return out;
            };
          }
        } catch (_) {}

        try {
          if (win.PerformanceObserver) {
            var pObs = new win.PerformanceObserver(function(list) {
              try {
                var entries = list.getEntries ? list.getEntries() : [];
                for (var i = 0; i < entries.length; i++) {
                  var n = entries[i] && entries[i].name;
                  if (n && looksLikeMediaUrl(n)) {
                    report(n, '', 0, 0, 0, 'perf');
                  }
                }
              } catch (_) {}
            });
            pObs.observe({ type: 'resource', buffered: true });
          }
        } catch (_) {}

        try {
          if (win.MutationObserver && doc.documentElement) {
            var obs = new win.MutationObserver(function() { scanDom(doc); });
            obs.observe(doc.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
          }
        } catch (_) {}
      }

      function scanDom(root) {
        if (!root) return;
        try {
          var videos = root.querySelectorAll ? root.querySelectorAll('video') : [];
          for (var i = 0; i < videos.length; i++) {
            inspectVideoEl(videos[i]);
          }
          var sources = root.querySelectorAll ? root.querySelectorAll('source[src]') : [];
          for (var j = 0; j < sources.length; j++) {
            var s = sources[j];
            if (s.src && /^https?:\/\//i.test(s.src)) {
              report(s.src, s.type || '', 0, 0, 0, 'source-el');
            }
          }
          var allEls = root.querySelectorAll ? root.querySelectorAll('*') : [];
          for (var k = 0; k < allEls.length; k++) {
            if (allEls[k].shadowRoot) {
              scanDom(allEls[k].shadowRoot);
            }
          }
          var frames = root.querySelectorAll ? root.querySelectorAll('iframe') : [];
          for (var f = 0; f < frames.length; f++) {
            try {
              var fDoc = frames[f].contentDocument;
              var fWin = frames[f].contentWindow;
              if (fWin && fDoc) {
                installOnWindow(fWin, fDoc);
                scanDom(fDoc);
              }
            } catch (_) {}
          }
        } catch (_) {}
      }

      function scanPerformance() {
        try {
          if (!window.performance || !window.performance.getEntriesByType) return;
          var entries = window.performance.getEntriesByType('resource');
          for (var i = 0; i < entries.length; i++) {
            var n = entries[i] && entries[i].name;
            if (n && looksLikeMediaUrl(n)) {
              report(n, '', 0, 0, 0, 'perf');
            }
          }
        } catch (_) {}
      }

      window.__q3dScanDom = function() {
        scanDom(document);
        scanPerformance();
      };
      window.__q3dPauseAllVideos = function() {
        try {
          var vids = document.querySelectorAll('video');
          for (var i = 0; i < vids.length; i++) {
            try { vids[i].pause(); vids[i].muted = true; } catch (_) {}
          }
        } catch (_) {}
      };

      installOnWindow(window, document);
      scanDom(document);
      scanPerformance();
    })();
  """.trimIndent()
}
