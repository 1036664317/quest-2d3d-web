package com.quest3dbrowser.app.vr

import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.quest3dbrowser.app.data.SniffedVideo
import com.quest3dbrowser.app.data.Vr3dSettings
import com.quest3dbrowser.app.data.Vr3dSettingsStore
import com.quest3dbrowser.app.engine.Vr3dHttpServer

@OptIn(UnstableApi::class)
class OpenXrCinemaActivity : ComponentActivity() {

  companion object {
    init {
      System.loadLibrary("quest3d_openxr")
    }

    private const val ACTION_TOGGLE_PLAY = 1
    private const val ACTION_NEXT_VIDEO = 2
    private const val ACTION_PREV_VIDEO = 3
    private const val ACTION_SEEK_FORWARD = 4
    private const val ACTION_SEEK_BACK = 5
    private const val ACTION_CYCLE_DEPTH = 6
    private const val ACTION_EXIT_CINEMA = 7
    private const val ACTION_RECENTER = 8
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private var exoPlayer: ExoPlayer? = null
  private var aiDepthEngine: NativeAiDepthEngine? = null

  @Volatile
  private var surfaceTexture: SurfaceTexture? = null
  private var videoSurface: Surface? = null
  @Volatile
  private var fallbackTriggered = false

  private var currentSettings = Vr3dSettings()
  private val depthPresets = listOf(10, 16, 22, 28)

  private external fun nativeStart(activity: OpenXrCinemaActivity)
  private external fun nativeStop()
  private external fun nativeSetVideoSize(width: Int, height: Int)
  private external fun nativeSetStereoParams(
    depthScale: Float,
    convergence: Float,
    depthContrast: Float,
    swapEyes: Boolean,
    useAiDepth: Boolean,
    aiMaxDim: Int,
  )
  private external fun nativeUploadAiDepth(bytes: ByteArray, width: Int, height: Int)
  private external fun nativeRecenter()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    val initialVideo = OpenXrCinemaSession.currentVideo()
    if (initialVideo == null) {
      Toast.makeText(this, "未选择可播放的视频", Toast.LENGTH_SHORT).show()
      finish()
      return
    }

    currentSettings = Vr3dSettingsStore.load(applicationContext)
    syncSettingsToNative()

    aiDepthEngine = NativeAiDepthEngine(applicationContext) { bytes, w, h ->
      nativeUploadAiDepth(bytes, w, h)
    }
    if (currentSettings.engineMode != "optical") {
      aiDepthEngine?.start()
    }

    Toast.makeText(
      this,
      "手势：轻捏=暂停/播｜捏住上划=下一集｜下划=上一集｜左右划=快进退｜长捏=回正｜中指长捏=退出",
      Toast.LENGTH_LONG,
    ).show()

    nativeStart(this)
  }

  private fun syncSettingsToNative() {
    nativeSetStereoParams(
      depthScale = currentSettings.parallax / 1000f,
      convergence = currentSettings.convergence / 100f,
      depthContrast = currentSettings.depthContrast / 100f,
      swapEyes = currentSettings.swapEyes,
      useAiDepth = currentSettings.engineMode != "optical",
      aiMaxDim = currentSettings.aiMaxDim,
    )
  }

  // Called from C++ OpenXR GL thread
  @Suppress("unused")
  fun onGlReady(oesTexId: Int) {
    val st = SurfaceTexture(oesTexId).apply {
      setDefaultBufferSize(1920, 1080)
    }
    surfaceTexture = st
    val surf = Surface(st)
    videoSurface = surf

    mainHandler.post {
      if (isFinishing || isDestroyed) return@post
      val video = OpenXrCinemaSession.currentVideo() ?: return@post
      playVideoOnExoPlayer(video, surf)
    }
  }

  // Called from C++ OpenXR GL thread
  @Suppress("unused")
  fun updateVideoTexture(outMatrix: FloatArray): Boolean {
    val st = surfaceTexture ?: return false
    return try {
      st.updateTexImage()
      st.getTransformMatrix(outMatrix)
      true
    } catch (_: Throwable) {
      false
    }
  }

  // Called from C++ OpenXR GL thread
  @Suppress("unused")
  fun onAiCaptureFrame(rgbaBytes: ByteArray, width: Int, height: Int) {
    aiDepthEngine?.submitRgbaFrame(rgbaBytes, width, height)
  }

  // Called from C++ OpenXR GL thread when runtime is missing / non-VR device
  @Suppress("unused")
  fun onOpenXrFailed(reason: String) {
    mainHandler.post {
      if (fallbackTriggered) return@post
      fallbackTriggered = true
      val video = OpenXrCinemaSession.currentVideo()
      Toast.makeText(
        this,
        "$reason，已自动改用 Quest 浏览器 3D 播放",
        Toast.LENGTH_LONG,
      ).show()
      if (video != null) {
        Vr3dHttpServer.launchOrPushQuestBrowser(
          context = this,
          video = video,
          forceNewTab = false,
        )
      }
      finish()
    }
  }

  // Called from C++ OpenXR GL thread
  @Suppress("unused")
  fun onGestureAction(actionId: Int) {
    mainHandler.post {
      val player = exoPlayer ?: return@post
      when (actionId) {
        ACTION_TOGGLE_PLAY -> {
          if (player.isPlaying) {
            player.pause()
            showToast("已暂停")
          } else {
            player.play()
            showToast("继续播放")
          }
        }
        ACTION_NEXT_VIDEO -> switchPlaylist(1)
        ACTION_PREV_VIDEO -> switchPlaylist(-1)
        ACTION_SEEK_FORWARD -> {
          val target = (player.currentPosition + 10_000L).coerceAtMost(player.duration.coerceAtLeast(0L))
          player.seekTo(target)
          showToast("快进 +10s")
        }
        ACTION_SEEK_BACK -> {
          val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
          player.seekTo(target)
          showToast("快退 -10s")
        }
        ACTION_CYCLE_DEPTH -> {
          val curIdx = depthPresets.indexOfFirst { it >= currentSettings.parallax }.let { if (it < 0) 0 else it }
          val nextDepth = depthPresets[(curIdx + 1) % depthPresets.size]
          currentSettings = currentSettings.copy(parallax = nextDepth)
          Vr3dSettingsStore.save(applicationContext, currentSettings)
          syncSettingsToNative()
          showToast("3D 立体强度: $nextDepth")
        }
        ACTION_RECENTER -> {
          nativeRecenter()
          showToast("已重新居中巨幕")
        }
        ACTION_EXIT_CINEMA -> {
          finish()
        }
      }
    }
  }

  // Called from C++ OpenXR GL thread
  @Suppress("unused")
  fun onSessionEnded() {
    mainHandler.post {
      if (!isFinishing && !isDestroyed) {
        finish()
      }
    }
  }

  private fun switchPlaylist(delta: Int) {
    val next = OpenXrCinemaSession.step(delta)
    if (next == null) {
      showToast(if (delta < 0) "已经是第一个视频" else "没有更多视频了")
      return
    }
    val surf = videoSurface ?: return
    val (pos, total) = OpenXrCinemaSession.currentPositionInfo()
    showToast("切换 ($pos/$total): ${next.title}")
    playVideoOnExoPlayer(next, surf)
  }

  private fun playVideoOnExoPlayer(video: SniffedVideo, surface: Surface) {
    releasePlayerOnly()

    val httpFactory = DefaultHttpDataSource.Factory()
      .setAllowCrossProtocolRedirects(true)
      .apply {
        val cleanHeaders = video.headers.filterKeys {
          !it.equals("Range", ignoreCase = true) && !it.equals("Host", ignoreCase = true)
        }
        if (cleanHeaders.isNotEmpty()) {
          setDefaultRequestProperties(cleanHeaders)
          val ua = cleanHeaders.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
          if (!ua.isNullOrBlank()) setUserAgent(ua)
        }
      }

    val playUri = if (video.url.startsWith("data:", ignoreCase = true)) {
      val port = Vr3dHttpServer.ensureStarted(applicationContext)
      val key = Vr3dHttpServer.registerVideoHeaders(video.url, video.headers, video.mimeType)
      "http://127.0.0.1:$port/video_stream_3D_SBS.mp4?key=$key"
    } else {
      video.url
    }

    val dataSourceFactory = DefaultDataSource.Factory(applicationContext, httpFactory)
    val player = ExoPlayer.Builder(applicationContext)
      .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
      .build()
      .apply {
        val item = MediaItem.Builder()
          .setUri(playUri)
          .apply {
            if (video.mimeType.isNotBlank()) setMimeType(video.mimeType)
          }
          .build()
        setMediaItem(item)
        repeatMode = if (currentSettings.autoNext) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        addListener(object : Player.Listener {
          override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
              nativeSetVideoSize(videoSize.width, videoSize.height)
            }
          }

          override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && currentSettings.autoNext) {
              val next = OpenXrCinemaSession.step(1)
              if (next != null) {
                playVideoOnExoPlayer(next, surface)
              } else {
                seekTo(0L)
                play()
              }
            }
          }

          override fun onPlayerError(error: PlaybackException) {
            showToast("播放失败: ${error.errorCodeName}")
          }
        })
        setVideoSurface(surface)
        playWhenReady = true
        prepare()
      }

    exoPlayer = player
  }

  private fun showToast(msg: String) {
    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
  }

  private fun releasePlayerOnly() {
    exoPlayer?.let { p ->
      try {
        p.clearVideoSurface()
        p.release()
      } catch (_: Throwable) {
      }
    }
    exoPlayer = null
  }

  override fun onDestroy() {
    nativeStop()
    releasePlayerOnly()
    aiDepthEngine?.release()
    aiDepthEngine = null
    videoSurface?.release()
    videoSurface = null
    surfaceTexture?.release()
    surfaceTexture = null
    super.onDestroy()
  }
}
