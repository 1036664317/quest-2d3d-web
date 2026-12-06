package com.quest3dbrowser.app.vr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class NativeAiDepthEngine(
  private val context: Context,
  private val onDepthReady: (bytes: ByteArray, width: Int, height: Int) -> Unit,
) {
  companion object {
    private const val TAG = "NativeAiDepthEngine"
    private const val MODEL_FILE_NAME = "model_quantized.onnx"
    private const val MIN_VALID_MODEL_BYTES = 1_000_000L
    private const val MIN_SUBMIT_INTERVAL_MS = 50L
    private val MODEL_MIRRORS = listOf(
      "https://huggingface.co/onnx-community/depth-anything-v2-small/resolve/main/onnx/$MODEL_FILE_NAME",
      "https://hf-mirror.com/onnx-community/depth-anything-v2-small/resolve/main/onnx/$MODEL_FILE_NAME",
    )
  }

  private val worker = Executors.newSingleThreadExecutor { r ->
    Thread(r, "OpenXrAiDepthWorker").apply { isDaemon = true }
  }
  private val loaderExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "OpenXrAiModelLoader").apply { isDaemon = true }
  }
  private val started = AtomicBoolean(false)
  private val released = AtomicBoolean(false)
  private val workerBusy = AtomicBoolean(false)

  @Volatile
  private var ortEnv: OrtEnvironment? = null

  @Volatile
  private var ortSession: OrtSession? = null

  @Volatile
  private var inputName: String = "pixel_values"

  @Volatile
  private var lastSubmitTimeMs = 0L

  private var workerInputCopy: ByteArray? = null
  private var inputChwBuffer: FloatArray? = null
  private var prevLumaThumb: FloatArray? = null
  private var rawValsBuf: FloatArray? = null
  private var emaDepthBuf: FloatArray? = null
  private var outByteBuf: ByteArray? = null
  private val histBuf = IntArray(256)
  private var smoothMin = 0f
  private var smoothMax = 1f
  private var hasSmoothRange = false

  fun start() {
    if (!started.compareAndSet(false, true)) return
    loaderExecutor.execute {
      try {
        val modelFile = ensureModelDownloaded() ?: return@execute
        if (released.get()) return@execute

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
          setIntraOpNumThreads(min(3, max(2, Runtime.getRuntime().availableProcessors() / 2)))
          setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val session = env.createSession(modelFile.absolutePath, opts)
        if (released.get()) {
          session.close()
          opts.close()
          return@execute
        }
        ortEnv = env
        ortSession = session
        inputName = session.inputNames.firstOrNull() ?: "pixel_values"
        Log.i(TAG, "Native ONNX Depth Anything V2 ready")
      } catch (t: Throwable) {
        Log.w(TAG, "AI 深度初始化失败，继续使用 60fps 光学景深: ${t.message}")
      }
    }
  }

  fun submitRgbaFrame(rgbaBytes: ByteArray, width: Int, height: Int) {
    if (released.get() || ortSession == null) return
    val needed = width * height * 4
    if (rgbaBytes.size < needed) return
    val now = System.currentTimeMillis()
    if (now - lastSubmitTimeMs < MIN_SUBMIT_INTERVAL_MS) return
    if (!workerBusy.compareAndSet(false, true)) return
    lastSubmitTimeMs = now

    var copy = workerInputCopy
    if (copy == null || copy.size != needed) {
      copy = ByteArray(needed)
      workerInputCopy = copy
    }
    System.arraycopy(rgbaBytes, 0, copy, 0, needed)

    worker.execute {
      try {
        inferFrame(copy, width, height)
      } finally {
        workerBusy.set(false)
      }
    }
  }

  fun release() {
    if (!released.compareAndSet(false, true)) return
    loaderExecutor.shutdownNow()
    worker.shutdownNow()
    try {
      ortSession?.close()
    } catch (_: Throwable) {
    }
    ortSession = null
  }

  private fun ensureModelDownloaded(): File? {
    val cacheDir = File(context.cacheDir, "ai_models").apply { mkdirs() }
    val cachedFile = File(cacheDir, MODEL_FILE_NAME)
    if (cachedFile.isFile && cachedFile.length() > MIN_VALID_MODEL_BYTES) {
      return cachedFile
    }

    for (mirrorUrl in MODEL_MIRRORS) {
      if (released.get()) return null
      var conn: HttpURLConnection? = null
      val tmpFile = File(cacheDir, "$MODEL_FILE_NAME.xr.tmp")
      try {
        conn = (URL(mirrorUrl).openConnection() as HttpURLConnection).apply {
          connectTimeout = 15000
          readTimeout = 60000
          instanceFollowRedirects = true
          setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        if (conn.responseCode !in 200..299) continue

        val contentLength = conn.contentLengthLong
        var totalRead = 0L
        conn.inputStream.use { input ->
          FileOutputStream(tmpFile).use { fos ->
            val buf = ByteArray(64 * 1024)
            while (!released.get()) {
              val n = input.read(buf)
              if (n == -1) break
              fos.write(buf, 0, n)
              totalRead += n
            }
          }
        }
        if (released.get()) {
          tmpFile.delete()
          return null
        }
        val complete =
          (contentLength <= 0 && totalRead > MIN_VALID_MODEL_BYTES) ||
            (contentLength > 0 && totalRead == contentLength)
        if (complete) {
          if (cachedFile.exists()) cachedFile.delete()
          if (tmpFile.renameTo(cachedFile) || cachedFile.isFile) return cachedFile
        }
        tmpFile.delete()
      } catch (e: Exception) {
        tmpFile.delete()
        Log.w(TAG, "下载 AI 模型失败 ($mirrorUrl): ${e.message}")
      } finally {
        conn?.disconnect()
      }
    }
    return null
  }

  private fun inferFrame(rgbaBytes: ByteArray, width: Int, height: Int) {
    val env = ortEnv ?: return
    val session = ortSession ?: return
    val plane = width * height
    if (rgbaBytes.size < plane * 4) return

    var inputTensor: OnnxTensor? = null
    var result: OrtSession.Result? = null

    try {
      var chw = inputChwBuffer
      if (chw == null || chw.size != plane * 3) {
        chw = FloatArray(plane * 3)
        inputChwBuffer = chw
        prevLumaThumb = FloatArray(plane)
      }
      val prevLuma = prevLumaThumb!!

      val meanR = 0.485f
      val meanG = 0.456f
      val meanB = 0.406f
      val invStdR = 1f / 0.229f
      val invStdG = 1f / 0.224f
      val invStdB = 1f / 0.225f

      var lumaDiffSum = 0f
      // glReadPixels row 0 = bottom -> flip Y so row 0 = top for ViT
      for (y in 0 until height) {
        val srcRowOffset = (height - 1 - y) * width * 4
        val dstRowOffset = y * width
        for (x in 0 until width) {
          val si = srcRowOffset + x * 4
          val dp = dstRowOffset + x
          val rf = (rgbaBytes[si].toInt() and 0xFF) / 255f
          val gf = (rgbaBytes[si + 1].toInt() and 0xFF) / 255f
          val bf = (rgbaBytes[si + 2].toInt() and 0xFF) / 255f

          val luma = rf * 0.299f + gf * 0.587f + bf * 0.114f
          lumaDiffSum += abs(luma - prevLuma[dp])
          prevLuma[dp] = luma

          chw[dp] = (rf - meanR) * invStdR
          chw[dp + plane] = (gf - meanG) * invStdG
          chw[dp + plane * 2] = (bf - meanB) * invStdB
        }
      }

      val isSceneCut = (lumaDiffSum / plane) > 0.18f

      inputTensor = OnnxTensor.createTensor(
        env,
        FloatBuffer.wrap(chw),
        longArrayOf(1L, 3L, height.toLong(), width.toLong()),
      )
      result = session.run(Collections.singletonMap(inputName, inputTensor))
      val outTensor = result.get(0) as OnnxTensor
      val shape = outTensor.info.shape
      val outH = if (shape.size >= 2) shape[shape.size - 2].toInt() else height
      val outW = if (shape.size >= 1) shape[shape.size - 1].toInt() else width
      val outLen = outW * outH
      val outBuf = outTensor.floatBuffer

      var rawVals = rawValsBuf
      if (rawVals == null || rawVals.size != outLen) {
        rawVals = FloatArray(outLen)
        rawValsBuf = rawVals
      }
      var dMin = Float.POSITIVE_INFINITY
      var dMax = Float.NEGATIVE_INFINITY
      for (i in 0 until outLen) {
        val v = outBuf.get()
        rawVals[i] = v
        if (v < dMin) dMin = v
        if (v > dMax) dMax = v
      }

      val span = max(1e-5f, dMax - dMin)
      histBuf.fill(0)
      for (i in 0 until outLen) {
        val bin = (((rawVals[i] - dMin) / span) * 255f).toInt().coerceIn(0, 255)
        histBuf[bin]++
      }

      val lowCut = outLen * 0.02f
      val highCut = outLen * 0.98f
      var acc = 0
      var bLow = 0
      var bHigh = 255
      for (b in 0 until 256) {
        acc += histBuf[b]
        if (acc <= lowCut) bLow = b
        if (acc >= highCut) {
          bHigh = b
          break
        }
      }

      val pLow = dMin + (bLow / 255f) * span
      val pHigh = max(pLow + 1e-4f, dMin + (bHigh / 255f) * span)
      if (!hasSmoothRange || isSceneCut) {
        smoothMin = pLow
        smoothMax = pHigh
        hasSmoothRange = true
      } else {
        smoothMin = smoothMin * 0.85f + pLow * 0.15f
        smoothMax = smoothMax * 0.85f + pHigh * 0.15f
      }

      val invRange = 1f / max(1e-4f, smoothMax - smoothMin)
      var ema = emaDepthBuf
      var outBytes = outByteBuf
      if (ema == null || ema.size != outLen || outBytes == null || outBytes.size != outLen) {
        ema = FloatArray(outLen)
        outBytes = ByteArray(outLen)
        emaDepthBuf = ema
        outByteBuf = outBytes
      }

      val alpha = if (isSceneCut) 1f else 0.45f
      val keep = 1f - alpha

      // Flip back to OpenGL FBO bottom=0 coordinate system
      for (y in 0 until outH) {
        val srcRow = y * outW
        val dstRow = (outH - 1 - y) * outW
        for (x in 0 until outW) {
          val si = srcRow + x
          val di = dstRow + x
          val norm = ((rawVals[si] - smoothMin) * invRange).coerceIn(0f, 1f)
          val smoothed = ema[si] * keep + norm * alpha
          ema[si] = smoothed
          outBytes[di] = (smoothed * 255f).toInt().coerceIn(0, 255).toByte()
        }
      }

      onDepthReady(outBytes, outW, outH)
    } catch (t: Throwable) {
      Log.w(TAG, "AI 推理帧异常: ${t.message}")
    } finally {
      try {
        inputTensor?.close()
      } catch (_: Throwable) {
      }
      try {
        result?.close()
      } catch (_: Throwable) {
      }
    }
  }
}
