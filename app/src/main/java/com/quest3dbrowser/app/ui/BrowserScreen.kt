package com.quest3dbrowser.app.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quest3dbrowser.app.data.BrowserStorage
import com.quest3dbrowser.app.data.SniffedVideo
import com.quest3dbrowser.app.engine.VideoSniffer
import com.quest3dbrowser.app.engine.Vr3dHttpServer
import com.quest3dbrowser.app.vr.OpenXrCinemaActivity
import com.quest3dbrowser.app.vr.OpenXrCinemaSession
import java.net.URLEncoder

@Composable
fun BrowserScreen(initialUrl: String? = null) {
  val context = LocalContext.current
  val keyboard = LocalSoftwareKeyboardController.current
  val webController = remember { BrowserWebController() }

  var showHome by remember { mutableStateOf(initialUrl.isNullOrBlank()) }
  var currentUrl by remember { mutableStateOf(initialUrl.orEmpty()) }
  var addressInput by remember { mutableStateOf(initialUrl.orEmpty()) }
  var pageTitle by remember { mutableStateOf("首页") }
  var isLoading by remember { mutableStateOf(false) }
  var loadProgress by remember { mutableIntStateOf(0) }
  var canGoBack by remember { mutableStateOf(false) }
  var canGoForward by remember { mutableStateOf(false) }

  var desktopMode by remember { mutableStateOf(BrowserStorage.isDesktopMode(context)) }
  var bookmarks by remember { mutableStateOf(BrowserStorage.loadBookmarks(context)) }
  var history by remember { mutableStateOf(BrowserStorage.loadHistory(context)) }

  val sniffedVideos = remember { mutableStateListOf<SniffedVideo>() }
  var showSnifferSheet by remember { mutableStateOf(false) }

  val isWebConnected by Vr3dHttpServer.isWebClientConnected.collectAsStateWithLifecycle()
  val autoPushEnabled by Vr3dHttpServer.autoPushToWebEnabled.collectAsStateWithLifecycle()
  val activeWebTitle by Vr3dHttpServer.activeWebVideoTitle.collectAsStateWithLifecycle()

  fun addOrUpdateSniffedVideo(candidate: SniffedVideo) {
    val existingIdx = sniffedVideos.indexOfFirst { it.url == candidate.url }
    if (existingIdx >= 0) {
      val prev = sniffedVideos[existingIdx]
      val preferCandidateFormat =
        (prev.formatLabel == "VIDEO" && candidate.formatLabel != "VIDEO") ||
          candidate.mimeType.contains("mpegurl", ignoreCase = true)
      val merged = prev.copy(
        title = if (candidate.title.isNotBlank() && candidate.title != candidate.url) candidate.title else prev.title,
        width = maxOf(prev.width, candidate.width),
        height = maxOf(prev.height, candidate.height),
        durationSec = if (candidate.durationSec > 0.0) candidate.durationSec else prev.durationSec,
        headers = if (candidate.headers.size >= prev.headers.size) candidate.headers else prev.headers,
        formatLabel = if (preferCandidateFormat) candidate.formatLabel else prev.formatLabel,
        mimeType = if (preferCandidateFormat) candidate.mimeType.ifBlank { prev.mimeType } else prev.mimeType.ifBlank { candidate.mimeType },
      )
      sniffedVideos[existingIdx] = merged
    } else {
      sniffedVideos.add(0, candidate)
      // 限制单页列表最多保留 40 条，优先展示高分与 HLS
      if (sniffedVideos.size > 40) {
        sniffedVideos.removeAt(sniffedVideos.lastIndex)
      }
    }
    Vr3dHttpServer.setPlaylist(sortSniffedVideos(sniffedVideos))
  }

  fun navigateTo(rawInput: String) {
    val url = normalizeUrlOrSearch(rawInput)
    keyboard?.hide()
    val wasHome = showHome
    showHome = false
    currentUrl = url
    addressInput = url
    sniffedVideos.clear()
    if (!wasHome) {
      webController.loadUrl(url)
    }
  }

  fun playInOpenXr(video: SniffedVideo, customPlaylist: List<SniffedVideo> = emptyList()) {
    webController.pauseAllVideos()
    val sorted = customPlaylist.ifEmpty { sortSniffedVideos(sniffedVideos) }.ifEmpty { listOf(video) }
    OpenXrCinemaSession.setSession(sorted, video)
    context.startActivity(Intent(context, OpenXrCinemaActivity::class.java))
  }

  fun playInBrowser3d(video: SniffedVideo, forceNewTab: Boolean = false) {
    webController.pauseAllVideos()
    val sorted = sortSniffedVideos(sniffedVideos).ifEmpty { listOf(video) }
    Vr3dHttpServer.launchOrPushQuestBrowser(
      context = context,
      video = video,
      allVideos = sorted,
      forceNewTab = forceNewTab,
    )
  }

  fun playDirectUrl3d(rawVideoUrl: String) {
    val clean = rawVideoUrl.trim()
    if (!clean.startsWith("http://", ignoreCase = true) && !clean.startsWith("https://", ignoreCase = true)) {
      Toast.makeText(context, "请输入 http:// 或 https:// 开头的视频链接", Toast.LENGTH_SHORT).show()
      return
    }
    val match = VideoSniffer.classifyUrl(clean) ?: VideoSniffer.VideoMatch("VIDEO", "video/mp4")
    val video = VideoSniffer.createSniffedVideo(
      url = clean,
      match = match,
      pageTitle = "直链 3D 视频",
      pageUrl = clean,
      headers = VideoSniffer.buildHeaders(clean, emptyMap(), clean, if (desktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT),
      source = "direct",
    )
    playInOpenXr(video, listOf(video))
  }

  LaunchedEffect(initialUrl) {
    if (!initialUrl.isNullOrBlank()) {
      navigateTo(initialUrl)
    }
  }

  BackHandler(enabled = !showHome) {
    if (!webController.goBack()) {
      showHome = true
      addressInput = ""
    }
  }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding(),
  ) {
    // 顶部浏览器导航 + 视频嗅探 3D 入口栏
    Surface(
      color = MaterialTheme.colorScheme.surface,
      tonalElevation = 2.dp,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        IconButton(
          onClick = { showHome = true },
          modifier = Modifier.size(40.dp),
        ) {
          Icon(Icons.Default.Home, contentDescription = "主页", tint = MaterialTheme.colorScheme.onSurface)
        }

        IconButton(
          onClick = {
            if (!showHome && !webController.goBack()) showHome = true
          },
          enabled = !showHome && (canGoBack || true),
          modifier = Modifier.size(40.dp),
        ) {
          Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = "后退",
            tint = if (!showHome) MaterialTheme.colorScheme.onSurface else Color(0xFF4B5A70),
          )
        }

        IconButton(
          onClick = {
            if (showHome && currentUrl.isNotEmpty()) {
              showHome = false
            } else {
              webController.goForward()
            }
          },
          enabled = (!showHome && canGoForward) || (showHome && currentUrl.isNotEmpty()),
          modifier = Modifier.size(40.dp),
        ) {
          Icon(
            Icons.AutoMirrored.Filled.ArrowForward,
            contentDescription = "前进",
            tint = if ((!showHome && canGoForward) || (showHome && currentUrl.isNotEmpty())) MaterialTheme.colorScheme.onSurface else Color(0xFF4B5A70),
          )
        }

        IconButton(
          onClick = {
            if (showHome && currentUrl.isNotEmpty()) {
              showHome = false
            } else if (isLoading) {
              webController.stopLoading()
            } else {
              webController.reload()
            }
          },
          enabled = !showHome || currentUrl.isNotEmpty(),
          modifier = Modifier.size(40.dp),
        ) {
          Icon(
            imageVector = if (isLoading) Icons.Default.Close else Icons.Default.Refresh,
            contentDescription = if (isLoading) "停止" else "刷新",
            tint = MaterialTheme.colorScheme.onSurface,
          )
        }

        // 地址栏 / 搜索框
        Surface(
          color = Color(0xFF0B0E14),
          shape = RoundedCornerShape(20.dp),
          modifier = Modifier
            .weight(1f)
            .heightIn(min = 40.dp),
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            BasicTextField(
              value = addressInput,
              onValueChange = { addressInput = it },
              singleLine = true,
              textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
              cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
              keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
              keyboardActions = KeyboardActions(
                onGo = {
                  if (addressInput.isNotBlank()) navigateTo(addressInput)
                }
              ),
              decorationBox = { innerTextField ->
                if (addressInput.isEmpty()) {
                  Text("输入网址或关键词搜索 (自动嗅探页面视频转 3D)", color = Color(0xFF6B7E99), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                innerTextField()
              },
              modifier = Modifier.weight(1f),
            )
            if (addressInput.isNotEmpty()) {
              Spacer(Modifier.width(4.dp))
              Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "清除地址",
                tint = Color(0xFF7B8DA6),
                modifier = Modifier
                  .size(18.dp)
                  .clickable { addressInput = "" },
              )
            }
          }
        }

        // 收藏当前网页
        val isBookmarked = !showHome && currentUrl.isNotEmpty() && bookmarks.any { it.url == currentUrl }
        IconButton(
          onClick = {
            if (!showHome && currentUrl.isNotEmpty()) {
              bookmarks = BrowserStorage.toggleBookmark(context, currentUrl, pageTitle)
              Toast.makeText(
                context,
                if (bookmarks.any { it.url == currentUrl }) "已加入书签" else "已取消书签",
                Toast.LENGTH_SHORT,
              ).show()
            }
          },
          enabled = !showHome && currentUrl.isNotEmpty(),
          modifier = Modifier.size(38.dp),
        ) {
          Icon(
            imageVector = if (isBookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
            contentDescription = "收藏",
            tint = if (isBookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
          )
        }

        // 桌面版 / 移动版 UA 切换
        Surface(
          color = Color(0xFF20293A),
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier
            .heightIn(min = 36.dp)
            .clickable {
              val next = !desktopMode
              desktopMode = next
              BrowserStorage.setDesktopMode(context, next)
              Toast.makeText(context, if (next) "已切换为桌面版网页" else "已切换为移动版网页", Toast.LENGTH_SHORT).show()
            },
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Icon(
              imageVector = if (desktopMode) Icons.Default.DesktopWindows else Icons.Default.PhoneAndroid,
              contentDescription = "切换网页模式",
              tint = Color(0xFFC8D7EA),
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = if (desktopMode) "PC" else "Mobile",
              color = Color(0xFFC8D7EA),
              fontSize = 11.sp,
              fontWeight = FontWeight.Medium,
            )
          }
        }

        // 嗅探视频列表 & 一键转 3D 主按钮
        val sortedCount = sniffedVideos.size
        val pillColor = when {
          isWebConnected -> Color(0xFF00A86B)
          sortedCount > 0 -> Color(0xFF0088CC)
          else -> Color(0xFF253042)
        }
        Surface(
          color = pillColor,
          shape = RoundedCornerShape(16.dp),
          modifier = Modifier
            .heightIn(min = 38.dp)
            .clickable {
              if (!showHome) webController.rescanVideos()
              showSnifferSheet = true
            },
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
          ) {
            Icon(
              imageVector = Icons.Default.ViewInAr,
              contentDescription = "3D 嗅探视频",
              tint = Color.White,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = when {
                isWebConnected && sortedCount > 0 -> "推到3D ($sortedCount)"
                isWebConnected -> "全屏3D已连"
                sortedCount > 0 -> "转3D ($sortedCount)"
                else -> "嗅探3D"
              },
              color = Color.White,
              fontSize = 12.sp,
              fontWeight = FontWeight.Bold,
            )
          }
        }
      }
    }

    if (!showHome && isLoading) {
      LinearProgressIndicator(
        progress = { (loadProgress.coerceIn(5, 100)) / 100f },
        modifier = Modifier.fillMaxWidth().height(2.dp),
        color = MaterialTheme.colorScheme.primary,
      )
    }

    // 全屏 3D 网页在线时的遥控条
    if (isWebConnected) {
      RemoteWeb3dBanner(
        activeTitle = activeWebTitle,
        autoPushEnabled = autoPushEnabled,
        onPrev = { Vr3dHttpServer.pushRelativeVideoToWeb(-1, context) },
        onNext = { Vr3dHttpServer.pushRelativeVideoToWeb(1, context) },
        onToggleAutoPush = { Vr3dHttpServer.setAutoPushToWebEnabled(!autoPushEnabled) },
      )
    }

    // 主体内容区域
    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
      if (showHome) {
        HomeStartPage(
          bookmarks = bookmarks,
          history = history,
          onOpenUrl = { navigateTo(it) },
          onPlayDirectVideo3d = { playDirectUrl3d(it) },
          onRemoveBookmark = { bookmarks = BrowserStorage.removeBookmark(context, it) },
          onClearHistory = {
            BrowserStorage.clearHistory(context)
            history = emptyList()
          },
        )
      } else {
        BrowserWebView(
          initialUrl = currentUrl,
          controller = webController,
          desktopMode = desktopMode,
          onPageStarted = { url ->
            isLoading = true
            loadProgress = 10
            if (url.startsWith("http")) {
              if (url.trimEnd('/') != currentUrl.trimEnd('/')) {
                sniffedVideos.clear()
              }
              currentUrl = url
              addressInput = url
            }
          },
          onPageFinished = { url, title, back, forward ->
            isLoading = false
            loadProgress = 100
            canGoBack = back
            canGoForward = forward
            if (url.startsWith("http")) {
              currentUrl = url
              addressInput = url
              pageTitle = title
              history = BrowserStorage.recordHistory(context, url, title)
            }
          },
          onProgressChanged = { p ->
            loadProgress = p
            isLoading = p in 1..99
          },
          onTitleChanged = { t -> pageTitle = t },
          onNavigationStateChanged = { back, forward ->
            canGoBack = back
            canGoForward = forward
          },
          onVideoSniffed = { video -> addOrUpdateSniffedVideo(video) },
          modifier = Modifier.fillMaxSize(),
        )
      }
    }
  }

  if (showSnifferSheet) {
    val sorted = sortSniffedVideos(sniffedVideos)
    VideoSnifferSheet(
      videos = sorted,
      isWebConnected = isWebConnected,
      onPlayInAppOpenXr = { video ->
        showSnifferSheet = false
        playInOpenXr(video, sorted)
      },
      onPlayBrowser3d = { video, forceNewTab ->
        showSnifferSheet = false
        playInBrowser3d(video, forceNewTab)
      },
      onPlayAllOpenXr = {
        if (sorted.isNotEmpty()) {
          showSnifferSheet = false
          playInOpenXr(sorted.first(), sorted)
        }
      },
      onRescan = {
        if (!showHome) {
          webController.rescanVideos()
          Toast.makeText(context, "正在重新扫描页面视频...", Toast.LENGTH_SHORT).show()
        }
      },
      onClearList = { sniffedVideos.clear() },
      onDismiss = { showSnifferSheet = false },
    )
  }
}

@Composable
private fun RemoteWeb3dBanner(
  activeTitle: String?,
  autoPushEnabled: Boolean,
  onPrev: () -> Unit,
  onNext: () -> Unit,
  onToggleAutoPush: () -> Unit,
) {
  Surface(
    color = if (autoPushEnabled) Color(0xFF0F2D22) else Color(0xFF2B2618),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Box(
        modifier = Modifier
          .size(8.dp)
          .background(if (autoPushEnabled) Color(0xFF27E08E) else Color(0xFFF5A623), RoundedCornerShape(50)),
      )
      Text(
        text = if (autoPushEnabled) "全屏 3D 网页已连接 · ${activeTitle ?: "可直接在当前页切换视频"}" else "全屏 3D 联动已暂停",
        color = Color.White,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Surface(
        color = Color(0xFF263445),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.heightIn(min = 34.dp).clickable(onClick = onPrev),
      ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
          Text("上一集", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
      }
      Surface(
        color = Color(0xFF263445),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.heightIn(min = 34.dp).clickable(onClick = onNext),
      ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
          Text("下一集", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
      }
      Surface(
        color = if (autoPushEnabled) Color(0xFF00A86B) else Color(0xFF555E6B),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.heightIn(min = 34.dp).clickable(onClick = onToggleAutoPush),
      ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
          Text(if (autoPushEnabled) "联动中" else "开启联动", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

private fun sortSniffedVideos(list: List<SniffedVideo>): List<SniffedVideo> {
  return list.sortedWith(
    compareByDescending<SniffedVideo> { it.height * it.width }
      .thenByDescending { if (it.formatLabel == "HLS") 2 else 1 }
      .thenByDescending { it.detectedAtMs }
  )
}

private fun normalizeUrlOrSearch(raw: String): String {
  val trimmed = raw.trim()
  if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
    return trimmed
  }
  val looksLikeDomain = !trimmed.contains(' ') && trimmed.contains('.')
  if (looksLikeDomain) {
    return "https://$trimmed"
  }
  return "https://www.bing.com/search?q=" + URLEncoder.encode(trimmed, "UTF-8")
}
