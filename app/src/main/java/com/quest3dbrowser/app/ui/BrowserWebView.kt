package com.quest3dbrowser.app.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.quest3dbrowser.app.data.SniffedVideo
import com.quest3dbrowser.app.engine.VideoSniffer

const val DESKTOP_USER_AGENT =
  "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

const val MOBILE_USER_AGENT =
  "Mozilla/5.0 (Linux; Android 13; Quest 2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

class BrowserWebController {
  internal var webView: WebView? = null
  internal var currentUserAgent: String = DESKTOP_USER_AGENT

  fun loadUrl(url: String) {
    webView?.loadUrl(url)
  }

  fun goBack(): Boolean {
    val wv = webView ?: return false
    return if (wv.canGoBack()) {
      wv.goBack()
      true
    } else {
      false
    }
  }

  fun goForward(): Boolean {
    val wv = webView ?: return false
    return if (wv.canGoForward()) {
      wv.goForward()
      true
    } else {
      false
    }
  }

  fun reload() {
    webView?.reload()
  }

  fun stopLoading() {
    webView?.stopLoading()
  }

  fun rescanVideos() {
    webView?.evaluateJavascript(VideoSniffer.SNIFFER_INJECT_JS, null)
  }

  fun pauseAllVideos() {
    webView?.post {
      webView?.evaluateJavascript(VideoSniffer.PAUSE_ALL_VIDEOS_JS, null)
    }
  }
}

private class SnifferJsBridge(
  private val onSniffed: (SniffedVideo) -> Unit,
  private val getPageUrl: () -> String,
  private val getUserAgent: () -> String,
) {
  private val mainHandler = Handler(Looper.getMainLooper())

  @JavascriptInterface
  fun onVideoFound(
    url: String?,
    mime: String?,
    title: String?,
    width: Int,
    height: Int,
    durationSec: Double,
    sourceTag: String?,
  ) {
    val rawUrl = url?.trim().orEmpty()
    if (rawUrl.isEmpty()) return
    val pageUrl = getPageUrl()
    val headers = VideoSniffer.buildHeaders(
      requestUrl = rawUrl,
      pageUrl = pageUrl,
      userAgent = getUserAgent(),
    )
    val directMatch = VideoSniffer.classifyUrl(rawUrl, mime.orEmpty())
    if (directMatch != null) {
      val video = VideoSniffer.createSniffedVideo(
        url = rawUrl,
        match = directMatch,
        pageTitle = title.orEmpty(),
        pageUrl = pageUrl,
        headers = headers,
        width = width,
        height = height,
        durationSec = durationSec,
        source = sourceTag ?: "dom",
      )
      mainHandler.post { onSniffed(video) }
      return
    }

    if (sourceTag in setOf("video-el", "source-el", "media-src") &&
      rawUrl.startsWith("http", ignoreCase = true)
    ) {
      val fallbackVideo = VideoSniffer.createSniffedVideo(
        url = rawUrl,
        match = VideoSniffer.VideoMatch(formatLabel = "VIDEO", mimeType = ""),
        pageTitle = title.orEmpty(),
        pageUrl = pageUrl,
        headers = headers,
        width = width,
        height = height,
        durationSec = durationSec,
        source = sourceTag ?: "dom",
      )
      mainHandler.post { onSniffed(fallbackVideo) }

      VideoSniffer.probeUrlAsync(rawUrl, headers) { resolvedUrl, probedMatch ->
        val refined = VideoSniffer.createSniffedVideo(
          url = resolvedUrl,
          match = probedMatch,
          pageTitle = title.orEmpty(),
          pageUrl = pageUrl,
          headers = headers,
          width = width,
          height = height,
          durationSec = durationSec,
          source = "probe",
        )
        mainHandler.post { onSniffed(refined) }
      }
    }
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserWebView(
  initialUrl: String,
  controller: BrowserWebController,
  desktopMode: Boolean,
  onPageStarted: (url: String) -> Unit,
  onPageFinished: (url: String, title: String, canGoBack: Boolean, canGoForward: Boolean) -> Unit,
  onProgressChanged: (Int) -> Unit,
  onTitleChanged: (String) -> Unit,
  onNavigationStateChanged: (canGoBack: Boolean, canGoForward: Boolean) -> Unit,
  onVideoSniffed: (SniffedVideo) -> Unit,
  modifier: Modifier = Modifier,
) {
  val mainHandler = Handler(Looper.getMainLooper())

  AndroidView(
    factory = { ctx ->
      WebView(ctx).apply {
        layoutParams = ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setBackgroundColor(AndroidColor.parseColor("#0B0E14"))

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(this, true)

        settings.apply {
          javaScriptEnabled = true
          domStorageEnabled = true
          databaseEnabled = true
          mediaPlaybackRequiresUserGesture = false
          allowContentAccess = true
          allowFileAccess = false
          useWideViewPort = true
          loadWithOverviewMode = true
          builtInZoomControls = true
          displayZoomControls = false
          mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
          userAgentString = if (desktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
        }

        var currentPageUrl = ""
        var currentPageTitle = ""
        var lastInjectTimeMs = 0L
        controller.currentUserAgent = settings.userAgentString

        val bridge = SnifferJsBridge(
          onSniffed = onVideoSniffed,
          getPageUrl = { currentPageUrl },
          getUserAgent = { controller.currentUserAgent },
        )
        addJavascriptInterface(bridge, "Quest3DSniffer")

        webChromeClient = object : WebChromeClient() {
          override fun onProgressChanged(view: WebView?, newProgress: Int) {
            onProgressChanged(newProgress)
          }

          override fun onReceivedTitle(view: WebView?, title: String?) {
            val t = title?.trim().orEmpty()
            if (t.isNotEmpty()) {
              currentPageTitle = t
              onTitleChanged(t)
            }
          }
        }

        webViewClient = object : WebViewClient() {
          override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            val scheme = uri.scheme?.lowercase().orEmpty()
            return scheme != "http" && scheme != "https"
          }

          override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            val u = url.orEmpty()
            currentPageUrl = u
            onPageStarted(u)
            lastInjectTimeMs = System.currentTimeMillis()
            view?.evaluateJavascript(VideoSniffer.SNIFFER_INJECT_JS, null)
            if (view != null) {
              onNavigationStateChanged(view.canGoBack(), view.canGoForward())
            }
          }

          override fun onLoadResource(view: WebView?, url: String?) {
            super.onLoadResource(view, url)
            val now = System.currentTimeMillis()
            if (now - lastInjectTimeMs > 800L) {
              lastInjectTimeMs = now
              view?.evaluateJavascript(VideoSniffer.SNIFFER_INJECT_JS, null)
            }
          }

          override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            val u = url.orEmpty()
            if (u.isNotEmpty()) {
              currentPageUrl = u
              lastInjectTimeMs = System.currentTimeMillis()
              view?.evaluateJavascript(VideoSniffer.SNIFFER_INJECT_JS, null)
            }
            if (view != null) {
              onNavigationStateChanged(view.canGoBack(), view.canGoForward())
            }
          }

          override fun onPageFinished(view: WebView?, url: String?) {
            val u = url.orEmpty()
            currentPageUrl = u
            val t = view?.title?.trim().orEmpty()
            if (t.isNotEmpty()) currentPageTitle = t
            lastInjectTimeMs = System.currentTimeMillis()
            view?.evaluateJavascript(VideoSniffer.SNIFFER_INJECT_JS, null)
            onPageFinished(
              u,
              currentPageTitle.ifBlank { u },
              view?.canGoBack() == true,
              view?.canGoForward() == true,
            )
          }

          override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
          ): WebResourceResponse? {
            val req = request ?: return null
            val reqUrl = req.url?.toString().orEmpty()
            val reqHeaders = req.requestHeaders ?: emptyMap()
            val accept = reqHeaders.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value.orEmpty()
            val secFetchDest = reqHeaders.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }?.value.orEmpty()
            val pageUrl = currentPageUrl
            val pageTitle = currentPageTitle
            val match = VideoSniffer.classifyUrl(reqUrl, accept)
            if (match != null) {
              val headers = VideoSniffer.buildHeaders(
                requestUrl = reqUrl,
                requestHeaders = reqHeaders,
                pageUrl = pageUrl,
                userAgent = controller.currentUserAgent,
              )
              val video = VideoSniffer.createSniffedVideo(
                url = reqUrl,
                match = match,
                pageTitle = pageTitle,
                pageUrl = pageUrl,
                headers = headers,
                source = "network",
              )
              mainHandler.post { onVideoSniffed(video) }
            } else if (secFetchDest.equals("video", ignoreCase = true)) {
              val headers = VideoSniffer.buildHeaders(
                requestUrl = reqUrl,
                requestHeaders = reqHeaders,
                pageUrl = pageUrl,
                userAgent = controller.currentUserAgent,
              )
              val fallbackVideo = VideoSniffer.createSniffedVideo(
                url = reqUrl,
                match = VideoSniffer.VideoMatch(formatLabel = "VIDEO", mimeType = ""),
                pageTitle = pageTitle,
                pageUrl = pageUrl,
                headers = headers,
                source = "network",
              )
              mainHandler.post { onVideoSniffed(fallbackVideo) }
              VideoSniffer.probeUrlAsync(reqUrl, headers) { resolvedUrl, probedMatch ->
                val refined = VideoSniffer.createSniffedVideo(
                  url = resolvedUrl,
                  match = probedMatch,
                  pageTitle = pageTitle,
                  pageUrl = pageUrl,
                  headers = headers,
                  source = "probe",
                )
                mainHandler.post { onVideoSniffed(refined) }
              }
            } else if (VideoSniffer.shouldProbeCandidate(reqUrl, req.method, req.isForMainFrame, reqHeaders)) {
              val headers = VideoSniffer.buildHeaders(
                requestUrl = reqUrl,
                requestHeaders = reqHeaders,
                pageUrl = pageUrl,
                userAgent = controller.currentUserAgent,
              )
              VideoSniffer.probeUrlAsync(reqUrl, headers) { resolvedUrl, probedMatch ->
                val video = VideoSniffer.createSniffedVideo(
                  url = resolvedUrl,
                  match = probedMatch,
                  pageTitle = pageTitle,
                  pageUrl = pageUrl,
                  headers = headers,
                  source = "probe",
                )
                mainHandler.post { onVideoSniffed(video) }
              }
            }
            return null
          }
        }

        controller.webView = this
        if (initialUrl.isNotBlank()) {
          currentPageUrl = initialUrl
          loadUrl(initialUrl)
        }
      }
    },
    update = { webView ->
      val desiredUa = if (desktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
      controller.currentUserAgent = desiredUa
      if (webView.settings.userAgentString != desiredUa) {
        webView.settings.userAgentString = desiredUa
        webView.reload()
      }
      controller.webView = webView
    },
    onRelease = { webView ->
      controller.webView = null
      webView.stopLoading()
      webView.destroy()
    },
    modifier = modifier,
  )
}
