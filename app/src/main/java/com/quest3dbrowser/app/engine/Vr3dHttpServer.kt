package com.quest3dbrowser.app.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import com.quest3dbrowser.app.data.SniffedVideo
import com.quest3dbrowser.app.data.Vr3dSettings
import com.quest3dbrowser.app.data.Vr3dSettingsStore
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

object Vr3dHttpServer {
  private const val TAG = "Vr3dHttpServer"
  private const val DEFAULT_PORT = 8888
  private const val WEB_CLIENT_TTL_MS = 4_500L

  private var serverSocket: ServerSocket? = null
  @Volatile
  private var isRunning = false
  @Volatile
  private var appContext: Context? = null
  private val executor = Executors.newCachedThreadPool()

  private data class StreamData(
    val url: String,
    val headers: Map<String, String>,
    val mimeType: String = "",
  )

  private data class RemotePushPayload(
    val version: Long,
    val index: Int,
    val total: Int,
    val key: String,
    val stableKey: String,
    val title: String,
    val resolution: String,
    val rawUrl: String,
    val mimeType: String,
    val proxyUrl: String,
  ) {
    fun toVideoJson(): JSONObject {
      return JSONObject().apply {
        put("index", index)
        put("total", total)
        put("canLoadMore", false)
        put("key", key)
        put("stableKey", stableKey)
        put("title", title)
        put("author", resolution)
        put("duration", "")
        put("rawUrl", rawUrl)
        put("mimeType", mimeType)
        put("proxyUrl", proxyUrl)
      }
    }
  }

  private val streamHeaderMap = ConcurrentHashMap<String, StreamData>()
  private val modelLocks = ConcurrentHashMap<String, Any>()
  private val allowedModels = setOf("model_fp16.onnx", "model_quantized.onnx")

  private val playlist = CopyOnWriteArrayList<SniffedVideo>()
  private val currentIndex = AtomicInteger(0)
  private val playlistLock = Any()

  private val _webSwitchedVideoEvents = MutableSharedFlow<SniffedVideo>(extraBufferCapacity = 4)
  val webSwitchedVideoEvents: SharedFlow<SniffedVideo> = _webSwitchedVideoEvents.asSharedFlow()

  private val lastWebHeartbeatMs = AtomicLong(0L)
  private val watchdogStarted = AtomicBoolean(false)
  private val _isWebClientConnected = MutableStateFlow(false)
  val isWebClientConnected: StateFlow<Boolean> = _isWebClientConnected.asStateFlow()

  private val _autoPushToWebEnabled = MutableStateFlow(true)
  val autoPushToWebEnabled: StateFlow<Boolean> = _autoPushToWebEnabled.asStateFlow()

  private val _activeWebVideoTitle = MutableStateFlow<String?>(null)
  val activeWebVideoTitle: StateFlow<String?> = _activeWebVideoTitle.asStateFlow()

  private val remoteCommandVersion = AtomicLong(0L)
  @Volatile
  private var latestRemotePayload: RemotePushPayload? = null
  private val pushTargetStableKey = AtomicReference<String?>(null)

  fun isWebPlayerActive(): Boolean =
    isRunning && (System.currentTimeMillis() - lastWebHeartbeatMs.get()) <= WEB_CLIENT_TTL_MS

  fun setAutoPushToWebEnabled(enabled: Boolean) {
    _autoPushToWebEnabled.value = enabled
  }

  fun currentPushedStableKey(): String? = pushTargetStableKey.get()

  private fun markWebHeartbeat() {
    lastWebHeartbeatMs.set(System.currentTimeMillis())
    _isWebClientConnected.value = true
  }

  fun markWebDisconnected() {
    lastWebHeartbeatMs.set(0L)
    _isWebClientConnected.value = false
  }

  private fun showMainToast(context: Context?, message: String) {
    val ctx = (context ?: appContext)?.applicationContext ?: return
    Handler(Looper.getMainLooper()).post {
      Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }
  }

  fun ensureStarted(context: Context): Int {
    appContext = context.applicationContext
    if (isRunning && serverSocket != null && !serverSocket!!.isClosed) {
      return serverSocket!!.localPort
    }
    try {
      serverSocket = ServerSocket(DEFAULT_PORT)
    } catch (_: Exception) {
      try {
        serverSocket = ServerSocket(0)
      } catch (ex: Exception) {
        Log.e(TAG, "启动本地 HTTP 服务失败", ex)
        return DEFAULT_PORT
      }
    }
    isRunning = true
    val port = serverSocket!!.localPort
    Log.i(TAG, "Vr3dHttpServer listening on 127.0.0.1:$port")

    executor.execute {
      while (isRunning && serverSocket != null && !serverSocket!!.isClosed) {
        try {
          val client = serverSocket!!.accept()
          executor.execute { handleClient(client) }
        } catch (_: Exception) {
          if (!isRunning) break
        }
      }
    }

    if (watchdogStarted.compareAndSet(false, true)) {
      executor.execute {
        while (isRunning) {
          try {
            Thread.sleep(1500L)
          } catch (_: InterruptedException) {
            break
          }
          if (_isWebClientConnected.value && !isWebPlayerActive()) {
            _isWebClientConnected.value = false
          }
        }
        watchdogStarted.set(false)
      }
    }
    return port
  }

  fun setPlaylist(videos: List<SniffedVideo>, selectedUrl: String? = null) {
    if (videos.isEmpty()) return
    synchronized(playlistLock) {
      val activeUrl = selectedUrl ?: playlist.getOrNull(currentIndex.get())?.url
      playlist.clear()
      val deduped = videos.distinctBy { it.url }
      playlist.addAll(deduped)
      deduped.forEach { v -> registerVideoHeaders(v.url, v.headers, v.mimeType) }
      val idx = if (activeUrl != null) playlist.indexOfFirst { it.url == activeUrl } else 0
      currentIndex.set(if (idx >= 0) idx else 0)
    }
  }

  fun syncCurrentVideo(video: SniffedVideo) {
    registerVideoHeaders(video.url, video.headers, video.mimeType)
    synchronized(playlistLock) {
      val idx = playlist.indexOfFirst { it.url == video.url }
      if (idx >= 0) {
        playlist[idx] = video
        currentIndex.set(idx)
      } else {
        playlist.add(0, video)
        currentIndex.set(0)
      }
    }
  }

  fun registerVideoHeaders(
    url: String,
    headers: Map<String, String>,
    mimeType: String = "",
  ): String {
    val key = URLEncoder.encode(url, "UTF-8").hashCode().toString()
    streamHeaderMap[key] = StreamData(url, headers, mimeType)
    return key
  }

  fun pushVideoToWeb(video: SniffedVideo, context: Context? = null): Long {
    context?.applicationContext?.let { appContext = it }
    syncCurrentVideo(video)
    val key = registerVideoHeaders(video.url, video.headers, video.mimeType)
    val idx = currentIndex.get().coerceIn(0, (playlist.size - 1).coerceAtLeast(0))
    val total = playlist.size.coerceAtLeast(1)

    pushTargetStableKey.set(video.stableKey)
    _activeWebVideoTitle.value = video.title

    val ver = remoteCommandVersion.incrementAndGet()
    latestRemotePayload = RemotePushPayload(
      version = ver,
      index = idx,
      total = total,
      key = key,
      stableKey = video.stableKey,
      title = video.title,
      resolution = video.resolutionLabel.ifBlank { video.formatLabel },
      rawUrl = video.url,
      mimeType = video.mimeType,
      proxyUrl = "/video_stream_3D_SBS.mp4?key=$key",
    )
    return ver
  }

  fun pushRelativeVideoToWeb(delta: Int, context: Context? = null) {
    context?.applicationContext?.let { appContext = it }
    val targetIdx = currentIndex.get() + delta
    if (playlist.isEmpty() || targetIdx !in 0 until playlist.size) {
      showMainToast(context ?: appContext, if (targetIdx < 0) "已经是列表第一个视频" else "没有更多嗅探视频了")
      return
    }
    val target = playlist[targetIdx]
    pushVideoToWeb(target, context = context ?: appContext)
    showMainToast(context ?: appContext, "已切换到: ${target.title}")
  }

  fun launchOrPushQuestBrowser(
    context: Context,
    video: SniffedVideo,
    allVideos: List<SniffedVideo> = emptyList(),
    forceNewTab: Boolean = false,
  ) {
    val port = ensureStarted(context)
    if (allVideos.isNotEmpty()) {
      setPlaylist(allVideos, selectedUrl = video.url)
    }
    val cv = pushVideoToWeb(video, context = context)

    if (!forceNewTab && isWebPlayerActive()) {
      Toast.makeText(context, "已联动推送到当前全屏 3D 播放器", Toast.LENGTH_SHORT).show()
      return
    }

    val key = registerVideoHeaders(video.url, video.headers, video.mimeType)
    val ip = getLocalIpAddress(context)

    val localUrl = "http://127.0.0.1:$port/play_video_3D_SBS.html?key=" + key +
      "&video=" + URLEncoder.encode(video.url, "UTF-8") +
      "&mime=" + URLEncoder.encode(video.mimeType, "UTF-8") +
      "&title=" + URLEncoder.encode(video.title + " _3D_SBS", "UTF-8") +
      "&cv=" + cv
    val lanUrl = "http://$ip:$port/play_video_3D_SBS.html?key=" + key +
      "&video=" + URLEncoder.encode(video.url, "UTF-8") +
      "&mime=" + URLEncoder.encode(video.mimeType, "UTF-8") +
      "&title=" + URLEncoder.encode(video.title + " _3D_SBS", "UTF-8") +
      "&cv=" + cv

    try {
      val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      clipboard.setPrimaryClip(ClipData.newPlainText("Quest 3D Player URL", lanUrl))
    } catch (_: Exception) {}

    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(localUrl)).apply {
      setPackage("com.oculus.browser")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    try {
      context.startActivity(intent)
      Toast.makeText(context, "已启动 Quest 3D 立体播放器", Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
      try {
        val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(lanUrl)).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(fallbackIntent)
        Toast.makeText(context, "已用默认浏览器打开 3D 播放器 (链接已复制)", Toast.LENGTH_LONG).show()
      } catch (_: Exception) {
        Toast.makeText(context, "无法打开浏览器，请粘贴链接: $lanUrl", Toast.LENGTH_LONG).show()
      }
    }
  }

  @Suppress("DEPRECATION")
  fun getLocalIpAddress(context: Context): String {
    try {
      val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val ipInt = wifiManager.connectionInfo.ipAddress
      if (ipInt != 0) {
        return String.format(
          "%d.%d.%d.%d",
          ipInt and 0xff,
          ipInt shr 8 and 0xff,
          ipInt shr 16 and 0xff,
          ipInt shr 24 and 0xff,
        )
      }
    } catch (_: Exception) {}

    try {
      val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
      for (intf in interfaces) {
        val addrs = Collections.list(intf.inetAddresses)
        for (addr in addrs) {
          if (!addr.isLoopbackAddress) {
            val sAddr = addr.hostAddress
            if (sAddr != null && sAddr.indexOf(':') < 0) {
              return sAddr
            }
          }
        }
      }
    } catch (_: Exception) {}
    return "127.0.0.1"
  }

  private fun handleClient(client: Socket) {
    try {
      client.soTimeout = 15000
      val reader = BufferedReader(InputStreamReader(client.getInputStream()))
      val headerLines = mutableListOf<String>()
      var line: String? = reader.readLine()
      while (!line.isNullOrEmpty()) {
        headerLines.add(line)
        line = reader.readLine()
      }
      if (headerLines.isEmpty()) return

      val parts = headerLines[0].split(" ")
      if (parts.size < 2) return
      val method = parts[0].uppercase()
      val pathWithQuery = parts[1]
      val isHead = method == "HEAD"
      val output = client.getOutputStream()

      if (method == "OPTIONS") {
        val corsResp = "HTTP/1.1 204 No Content\r\n" +
          "Access-Control-Allow-Origin: *\r\n" +
          "Access-Control-Allow-Methods: GET, POST, HEAD, OPTIONS\r\n" +
          "Access-Control-Allow-Headers: *\r\n" +
          "Cross-Origin-Resource-Policy: cross-origin\r\n" +
          "Connection: close\r\n\r\n"
        output.write(corsResp.toByteArray(Charsets.UTF_8))
        output.flush()
        return
      }

      client.soTimeout = 60000

      when {
        pathWithQuery.startsWith("/play_video_3D_SBS.html") || pathWithQuery.startsWith("/player_3D_SBS.html") ->
          servePlayerHtml(pathWithQuery, output, isHead)
        pathWithQuery.startsWith("/api/remote_state") ->
          serveRemoteStateJson(pathWithQuery, output)
        pathWithQuery.startsWith("/api/remote_disconnect") ->
          serveRemoteDisconnect(output)
        pathWithQuery.startsWith("/api/playlist") ->
          servePlaylistJson(output)
        pathWithQuery.startsWith("/api/video") ->
          serveSwitchVideoJson(pathWithQuery, output)
        pathWithQuery.startsWith("/api/settings/save") ->
          serveSaveSettingsJson(pathWithQuery, output)
        pathWithQuery.startsWith("/api/settings") ->
          serveGetSettingsJson(output)
        pathWithQuery.startsWith("/video_stream_3D_SBS.mp4") || pathWithQuery.startsWith("/stream_proxy_3D_SBS") ->
          serveStreamProxy(pathWithQuery, headerLines, output, isHead)
        pathWithQuery.startsWith("/video_segment_proxy") ->
          serveSegmentProxy(pathWithQuery, headerLines, output, isHead)
        pathWithQuery.startsWith("/ai_model/") ->
          serveModelProxy(pathWithQuery, output)
        else -> {
          output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
        }
      }
      output.flush()
    } catch (_: Exception) {
    } finally {
      try { client.close() } catch (_: Exception) {}
    }
  }

  private fun openConnectionWithRedirects(
    startUrl: String,
    headers: Map<String, String>,
    clientRange: String?,
    method: String = "GET",
  ): Pair<HttpURLConnection, String> {
    var currentUrl = startUrl
    for (hop in 0 until 6) {
      val conn = URL(currentUrl).openConnection() as HttpURLConnection
      conn.connectTimeout = 12000
      conn.readTimeout = 20000
      conn.requestMethod = method
      conn.instanceFollowRedirects = false
      headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
      if (clientRange != null) {
        conn.setRequestProperty("Range", clientRange)
      }
      val code = conn.responseCode
      if (code in listOf(301, 302, 303, 307, 308)) {
        val location = conn.getHeaderField("Location")
        conn.disconnect()
        if (location.isNullOrBlank()) {
          throw IllegalStateException("Redirect without Location ($code)")
        }
        currentUrl = URL(URL(currentUrl), location).toString()
        continue
      }
      return conn to currentUrl
    }
    throw IllegalStateException("Too many HTTP redirects")
  }

  private fun extractRangeHeader(requestHeaders: List<String>): String? {
    for (h in requestHeaders) {
      if (h.startsWith("Range:", ignoreCase = true)) {
        return h.substringAfter(":").trim()
      }
    }
    return null
  }

  private fun serveStreamProxy(
    pathWithQuery: String,
    requestHeaders: List<String>,
    output: OutputStream,
    isHead: Boolean,
  ) {
    var key = ""
    if (pathWithQuery.contains("?")) {
      for (param in pathWithQuery.substringAfter("?").split("&")) {
        val kv = param.split("=")
        if (kv.size == 2 && kv[0] == "key") {
          key = kv[1]
        }
      }
    }

    val streamData = streamHeaderMap[key]
    if (streamData == null) {
      output.write("HTTP/1.1 404 Stream Key Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
      return
    }

    val targetUrlStr = streamData.url
    if (targetUrlStr.startsWith("data:", ignoreCase = true)) {
      val commaIdx = targetUrlStr.indexOf(',')
      if (commaIdx > 0) {
        val payload = targetUrlStr.substring(commaIdx + 1)
        val decoded = String(Base64.decode(payload, Base64.DEFAULT), Charsets.UTF_8)
        val rewritten = rewriteM3u8Playlist(decoded, "http://127.0.0.1/", key)
        val bytes = rewritten.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
          "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
          "Content-Length: ${bytes.size}\r\n" +
          "Access-Control-Allow-Origin: *\r\n" +
          "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        if (!isHead) output.write(bytes)
        return
      }
    }

    val clientRange = extractRangeHeader(requestHeaders)
    var conn: HttpURLConnection? = null
    try {
      val pair = openConnectionWithRedirects(
        startUrl = targetUrlStr,
        headers = streamData.headers,
        clientRange = clientRange,
        method = if (isHead) "HEAD" else "GET",
      )
      conn = pair.first
      val finalUrl = pair.second
      val responseCode = conn.responseCode
      val contentType = conn.contentType ?: streamData.mimeType.ifBlank { "video/mp4" }
      val cleanFinalPath = finalUrl.substringBefore("?")

      if (!isHead && responseCode in 200..299 &&
        (contentType.contains("mpegurl", ignoreCase = true) ||
          streamData.mimeType.contains("mpegurl", ignoreCase = true) ||
          cleanFinalPath.endsWith(".m3u8", ignoreCase = true) ||
          cleanFinalPath.endsWith(".m3u", ignoreCase = true))
      ) {
        val rawPlaylist = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val rewrittenPlaylist = rewriteM3u8Playlist(rawPlaylist, finalUrl, key)
        val bytes = rewrittenPlaylist.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
          "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
          "Content-Length: ${bytes.size}\r\n" +
          "Access-Control-Allow-Origin: *\r\n" +
          "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        return
      }

      val contentLength = conn.contentLengthLong
      val sb = StringBuilder()
      sb.append(if (responseCode == 206) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
      sb.append("Content-Type: $contentType\r\n")
      if (contentLength > 0) sb.append("Content-Length: $contentLength\r\n")
      conn.getHeaderField("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
      sb.append("Accept-Ranges: bytes\r\n")
      sb.append("Access-Control-Allow-Origin: *\r\n")
      sb.append("Access-Control-Allow-Headers: *\r\n")
      sb.append("Connection: close\r\n\r\n")
      output.write(sb.toString().toByteArray(Charsets.UTF_8))
      output.flush()

      if (!isHead) {
        val inputStream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        if (inputStream != null) {
          val buffer = ByteArray(32 * 1024)
          var bytesRead: Int
          while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            output.write(buffer, 0, bytesRead)
          }
          inputStream.close()
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "代理主视频流异常: ${e.message}")
    } finally {
      try { conn?.disconnect() } catch (_: Exception) {}
    }
  }

  private fun serveSegmentProxy(
    pathWithQuery: String,
    requestHeaders: List<String>,
    output: OutputStream,
    isHead: Boolean,
  ) {
    var segmentUrl = ""
    var key = ""
    if (pathWithQuery.contains("?")) {
      for (param in pathWithQuery.substringAfter("?").split("&")) {
        val kv = param.split("=")
        if (kv.size == 2) {
          if (kv[0] == "url") segmentUrl = URLDecoder.decode(kv[1], "UTF-8")
          if (kv[0] == "key") key = kv[1]
        }
      }
    }

    if (segmentUrl.isEmpty()) {
      output.write("HTTP/1.1 400 Empty Segment URL\r\n\r\n".toByteArray())
      return
    }

    val headersToUse = streamHeaderMap[key]?.headers ?: emptyMap()
    val clientRange = extractRangeHeader(requestHeaders)
    var conn: HttpURLConnection? = null

    try {
      val pair = openConnectionWithRedirects(
        startUrl = segmentUrl,
        headers = headersToUse,
        clientRange = clientRange,
        method = if (isHead) "HEAD" else "GET",
      )
      conn = pair.first
      val finalUrl = pair.second
      val responseCode = conn.responseCode
      val contentType = conn.contentType ?: "video/mp2t"
      val cleanSegPath = finalUrl.substringBefore("?")

      if (!isHead && responseCode in 200..299 &&
        (contentType.contains("mpegurl", ignoreCase = true) ||
          cleanSegPath.endsWith(".m3u8", ignoreCase = true) ||
          cleanSegPath.endsWith(".m3u", ignoreCase = true))
      ) {
        val rawPlaylist = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val rewrittenPlaylist = rewriteM3u8Playlist(rawPlaylist, finalUrl, key)
        val bytes = rewrittenPlaylist.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
          "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
          "Content-Length: ${bytes.size}\r\n" +
          "Access-Control-Allow-Origin: *\r\n" +
          "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        return
      }

      val contentLength = conn.contentLengthLong
      val sb = StringBuilder()
      sb.append(if (responseCode == 206) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
      sb.append("Content-Type: $contentType\r\n")
      if (contentLength > 0) sb.append("Content-Length: $contentLength\r\n")
      conn.getHeaderField("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
      sb.append("Accept-Ranges: bytes\r\n")
      sb.append("Access-Control-Allow-Origin: *\r\n")
      sb.append("Access-Control-Allow-Headers: *\r\n")
      sb.append("Connection: close\r\n\r\n")
      output.write(sb.toString().toByteArray(Charsets.UTF_8))
      output.flush()

      if (!isHead) {
        val inputStream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        if (inputStream != null) {
          val buffer = ByteArray(32 * 1024)
          var bytesRead: Int
          while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            output.write(buffer, 0, bytesRead)
          }
          inputStream.close()
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "代理 HLS 切片异常: ${e.message}")
    } finally {
      try { conn?.disconnect() } catch (_: Exception) {}
    }
  }

  private fun rewriteM3u8Playlist(rawPlaylist: String, baseUrlStr: String, key: String): String {
    val baseUrl = URL(if (baseUrlStr.startsWith("http")) baseUrlStr else "http://127.0.0.1/")
    val sb = StringBuilder()

    for (line in rawPlaylist.lines()) {
      val trimmed = line.trim()
      if (trimmed.isEmpty()) {
        sb.append("\n")
        continue
      }
      if (trimmed.startsWith("#")) {
        if (trimmed.contains("URI=\"")) {
          val uriStart = trimmed.indexOf("URI=\"") + 5
          val uriEnd = trimmed.indexOf("\"", uriStart)
          if (uriEnd > uriStart) {
            val rawUri = trimmed.substring(uriStart, uriEnd)
            val absUri = try {
              URL(baseUrl, rawUri).toString()
            } catch (_: Exception) {
              rawUri
            }
            val proxiedUri = "/video_segment_proxy?url=" + URLEncoder.encode(absUri, "UTF-8") + "&key=" + key
            sb.append(trimmed.substring(0, uriStart)).append(proxiedUri).append(trimmed.substring(uriEnd)).append("\n")
            continue
          }
        }
        sb.append(line).append("\n")
      } else {
        val absSegmentUrl = try {
          URL(baseUrl, trimmed).toString()
        } catch (_: Exception) {
          trimmed
        }
        val proxiedSegmentUrl = "/video_segment_proxy?url=" + URLEncoder.encode(absSegmentUrl, "UTF-8") + "&key=" + key
        sb.append(proxiedSegmentUrl).append("\n")
      }
    }
    return sb.toString()
  }

  private fun serveModelProxy(pathWithQuery: String, output: OutputStream) {
    val fileName = pathWithQuery.substringAfter("/ai_model/").substringBefore("?")
    if (fileName !in allowedModels) {
      output.write("HTTP/1.1 404 Model Not Allowed\r\nContent-Length: 0\r\n\r\n".toByteArray())
      return
    }
    val ctx = appContext
    if (ctx == null) {
      output.write("HTTP/1.1 503 Context Not Ready\r\nContent-Length: 0\r\n\r\n".toByteArray())
      return
    }

    val cacheDir = File(ctx.cacheDir, "ai_models").apply { mkdirs() }
    val cachedFile = File(cacheDir, fileName)
    val lock = modelLocks.computeIfAbsent(fileName) { Any() }

    synchronized(lock) {
      if (cachedFile.isFile && cachedFile.length() > 1_000_000L) {
        val header = "HTTP/1.1 200 OK\r\n" +
          "Content-Type: application/octet-stream\r\n" +
          "Content-Length: ${cachedFile.length()}\r\n" +
          "Access-Control-Allow-Origin: *\r\n" +
          "Cross-Origin-Resource-Policy: cross-origin\r\n" +
          "Cache-Control: public, max-age=604800\r\n" +
          "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.flush()
        FileInputStream(cachedFile).use { fis ->
          val buf = ByteArray(64 * 1024)
          var n: Int
          while (fis.read(buf).also { n = it } != -1) {
            output.write(buf, 0, n)
          }
        }
        return
      }

      val mirrors = listOf(
        "https://huggingface.co/onnx-community/depth-anything-v2-small/resolve/main/onnx/$fileName",
        "https://hf-mirror.com/onnx-community/depth-anything-v2-small/resolve/main/onnx/$fileName",
      )

      var activeConn: HttpURLConnection? = null
      for (mirrorUrl in mirrors) {
        try {
          val pair = openConnectionWithRedirects(
            startUrl = mirrorUrl,
            headers = mapOf("User-Agent" to "Mozilla/5.0"),
            clientRange = null,
          )
          if (pair.first.responseCode in 200..299) {
            activeConn = pair.first
            break
          }
          pair.first.disconnect()
        } catch (e: Exception) {
          Log.w(TAG, "AI 模型镜像连接失败 ($mirrorUrl): ${e.message}")
        }
      }

      if (activeConn == null) {
        output.write("HTTP/1.1 502 Bad Gateway\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\n\r\n".toByteArray())
        return
      }

      val tmpFile = File(cacheDir, "$fileName.tmp")
      try {
        val contentLength = activeConn.contentLengthLong
        val sb = StringBuilder()
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: application/octet-stream\r\n")
        if (contentLength > 0) sb.append("Content-Length: $contentLength\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Cross-Origin-Resource-Policy: cross-origin\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        output.flush()

        var totalRead = 0L
        activeConn.inputStream.use { input ->
          FileOutputStream(tmpFile).use { fos ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
              fos.write(buf, 0, n)
              output.write(buf, 0, n)
              totalRead += n
            }
          }
        }
        val complete = (contentLength <= 0 && totalRead > 1_000_000L) || (contentLength > 0 && totalRead == contentLength)
        if (complete) {
          if (cachedFile.exists()) cachedFile.delete()
          tmpFile.renameTo(cachedFile)
        } else {
          tmpFile.delete()
        }
      } catch (e: Exception) {
        tmpFile.delete()
        Log.e(TAG, "缓存 AI 模型异常: ${e.message}")
      } finally {
        activeConn.disconnect()
      }
    }
  }

  private fun serveRemoteStateJson(pathWithQuery: String, output: OutputStream) {
    markWebHeartbeat()
    var clientVer = 0L
    if (pathWithQuery.contains("?")) {
      for (param in pathWithQuery.substringAfter("?").split("&")) {
        val kv = param.split("=")
        if (kv.size == 2 && kv[0] == "v") {
          clientVer = kv[1].toLongOrNull() ?: 0L
        }
      }
    }

    val payload = latestRemotePayload
    val serverVer = remoteCommandVersion.get()
    val safeIndex = currentIndex.get().coerceIn(0, (playlist.size - 1).coerceAtLeast(0))

    val json = JSONObject().apply {
      put("commandVersion", serverVer)
      put("currentIndex", safeIndex)
      put("total", playlist.size)
      put("canLoadMore", false)
      if (payload != null && payload.version > clientVer) {
        put("video", payload.toVideoJson())
      }
    }
    writeJsonResponse(output, "200 OK", json.toString())
  }

  private fun serveRemoteDisconnect(output: OutputStream) {
    markWebDisconnected()
    val resp = "HTTP/1.1 204 No Content\r\n" +
      "Access-Control-Allow-Origin: *\r\n" +
      "Cache-Control: no-store\r\n" +
      "Connection: close\r\n\r\n"
    output.write(resp.toByteArray(Charsets.UTF_8))
  }

  private fun servePlaylistJson(output: OutputStream) {
    markWebHeartbeat()
    val snapshot = playlist.toList()
    val itemsArr = JSONArray()
    snapshot.forEachIndexed { idx, v ->
      itemsArr.put(
        JSONObject().apply {
          put("index", idx)
          put("stableKey", v.stableKey)
          put("title", v.title)
          put("author", v.resolutionLabel.ifBlank { v.formatLabel })
          put("duration", "")
        }
      )
    }
    val json = JSONObject().apply {
      put("commandVersion", remoteCommandVersion.get())
      put("currentIndex", currentIndex.get().coerceIn(0, (snapshot.size - 1).coerceAtLeast(0)))
      put("total", snapshot.size)
      put("canLoadMore", false)
      put("items", itemsArr)
    }
    writeJsonResponse(output, "200 OK", json.toString())
  }

  private fun serveSwitchVideoJson(pathWithQuery: String, output: OutputStream) {
    markWebHeartbeat()
    var targetIndex = currentIndex.get()
    if (pathWithQuery.contains("?")) {
      for (param in pathWithQuery.substringAfter("?").split("&")) {
        val kv = param.split("=")
        if (kv.size == 2 && kv[0] == "index") {
          targetIndex = kv[1].toIntOrNull() ?: targetIndex
        }
      }
    }

    if (playlist.isEmpty() || targetIndex !in 0 until playlist.size) {
      val errJson = JSONObject().apply {
        put("error", if (targetIndex < 0) "已经是第一个视频" else "没有更多视频了")
        put("total", playlist.size)
        put("canLoadMore", false)
      }
      writeJsonResponse(output, "404 Not Found", errJson.toString())
      return
    }

    val video = playlist[targetIndex]
    val key = registerVideoHeaders(video.url, video.headers, video.mimeType)
    currentIndex.set(targetIndex)
    pushTargetStableKey.set(video.stableKey)
    _activeWebVideoTitle.value = video.title

    val ver = remoteCommandVersion.incrementAndGet()
    val payload = RemotePushPayload(
      version = ver,
      index = targetIndex,
      total = playlist.size,
      key = key,
      stableKey = video.stableKey,
      title = video.title,
      resolution = video.resolutionLabel.ifBlank { video.formatLabel },
      rawUrl = video.url,
      mimeType = video.mimeType,
      proxyUrl = "/video_stream_3D_SBS.mp4?key=$key",
    )
    latestRemotePayload = payload
    _webSwitchedVideoEvents.tryEmit(video)

    val json = payload.toVideoJson().apply {
      put("commandVersion", ver)
    }
    writeJsonResponse(output, "200 OK", json.toString())
  }

  private fun serveGetSettingsJson(output: OutputStream) {
    val ctx = appContext
    val settings = if (ctx != null) Vr3dSettingsStore.load(ctx) else Vr3dSettings()
    writeJsonResponse(output, "200 OK", Vr3dSettingsStore.toJson(settings).toString())
  }

  private fun serveSaveSettingsJson(pathWithQuery: String, output: OutputStream) {
    val ctx = appContext
    if (ctx == null) {
      writeJsonResponse(output, "503 Service Unavailable", """{"error":"context_not_ready"}""")
      return
    }
    val prev = Vr3dSettingsStore.load(ctx)
    var parallax = prev.parallax
    var convergence = prev.convergence
    var depthContrast = prev.depthContrast
    var swapEyes = prev.swapEyes
    var engineMode = prev.engineMode
    var aiMaxDim = prev.aiMaxDim
    var outputFormat = prev.outputFormat
    var outputQuality = prev.outputQuality
    var autoNext = prev.autoNext

    if (pathWithQuery.contains("?")) {
      for (param in pathWithQuery.substringAfter("?").split("&")) {
        val kv = param.split("=")
        if (kv.size == 2) {
          val k = kv[0]
          val v = URLDecoder.decode(kv[1], "UTF-8")
          when (k) {
            "parallax" -> parallax = v.toIntOrNull() ?: parallax
            "convergence" -> convergence = v.toIntOrNull() ?: convergence
            "depthContrast" -> depthContrast = v.toIntOrNull() ?: depthContrast
            "swapEyes" -> swapEyes = (v == "1" || v.equals("true", ignoreCase = true))
            "engineMode" -> engineMode = v
            "aiMaxDim" -> aiMaxDim = v.toIntOrNull() ?: aiMaxDim
            "outputFormat" -> outputFormat = v
            "outputQuality" -> outputQuality = v
            "autoNext" -> autoNext = (v == "1" || v.equals("true", ignoreCase = true))
          }
        }
      }
    }

    val updated = Vr3dSettings(
      parallax = parallax,
      convergence = convergence,
      depthContrast = depthContrast,
      swapEyes = swapEyes,
      engineMode = engineMode,
      aiMaxDim = aiMaxDim,
      outputFormat = outputFormat,
      outputQuality = outputQuality,
      autoNext = autoNext,
    ).normalized()
    Vr3dSettingsStore.save(ctx, updated)
    writeJsonResponse(output, "200 OK", Vr3dSettingsStore.toJson(updated).toString())
  }

  private fun servePlayerHtml(pathWithQuery: String, output: OutputStream, isHead: Boolean) {
    markWebHeartbeat()
    var title = "Quest 3D 视差视频"
    if (pathWithQuery.contains("?")) {
      for (param in pathWithQuery.substringAfter("?").split("&")) {
        val kv = param.split("=")
        if (kv.size == 2 && kv[0] == "title") {
          title = URLDecoder.decode(kv[1], "UTF-8")
        }
      }
    }

    val templateHtml = try {
      appContext?.assets?.open("vr3d/player_3d_sbs.html")?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    } catch (e: Exception) {
      Log.e(TAG, "读取 player_3d_sbs.html 失败", e)
      null
    }

    if (templateHtml == null) {
      output.write("HTTP/1.1 500 Player Asset Missing\r\nContent-Length: 0\r\n\r\n".toByteArray())
      return
    }

    val html = templateHtml.replace("__VIDEO_TITLE__", escapeHtml(title))
    val bytes = html.toByteArray(Charsets.UTF_8)
    val header = "HTTP/1.1 200 OK\r\n" +
      "Content-Type: text/html; charset=utf-8\r\n" +
      "Content-Length: ${bytes.size}\r\n" +
      "Cross-Origin-Opener-Policy: same-origin\r\n" +
      "Cross-Origin-Embedder-Policy: credentialless\r\n" +
      "Cache-Control: no-store\r\n" +
      "Access-Control-Allow-Origin: *\r\n" +
      "Connection: close\r\n\r\n"

    output.write(header.toByteArray(Charsets.UTF_8))
    if (!isHead) output.write(bytes)
  }

  private fun writeJsonResponse(output: OutputStream, statusLine: String, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val header = "HTTP/1.1 $statusLine\r\n" +
      "Content-Type: application/json; charset=utf-8\r\n" +
      "Content-Length: ${bytes.size}\r\n" +
      "Cache-Control: no-store\r\n" +
      "Access-Control-Allow-Origin: *\r\n" +
      "Connection: close\r\n\r\n"
    output.write(header.toByteArray(Charsets.UTF_8))
    output.write(bytes)
  }

  private fun escapeHtml(text: String): String {
    return text
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&#39;")
  }
}
