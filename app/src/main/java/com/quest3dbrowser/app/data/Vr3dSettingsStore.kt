package com.quest3dbrowser.app.data

import android.content.Context
import org.json.JSONObject

data class Vr3dSettings(
  val parallax: Int = 14,
  val convergence: Int = 72,
  val depthContrast: Int = 110,
  val swapEyes: Boolean = false,
  val engineMode: String = "auto",
  val aiMaxDim: Int = 168,
  val outputFormat: String = "half_sbs",
  val outputQuality: String = "1080p",
  val autoNext: Boolean = true,
) {
  fun normalized(): Vr3dSettings = copy(
    parallax = parallax.coerceIn(0, 35),
    convergence = convergence.coerceIn(20, 95),
    depthContrast = depthContrast.coerceIn(50, 180),
    engineMode = if (engineMode in listOf("auto", "webgpu", "optical")) engineMode else "auto",
    aiMaxDim = when (aiMaxDim) {
      168, 224, 280 -> aiMaxDim
      364 -> 280
      else -> 168
    },
    outputFormat = if (outputFormat in listOf("half_sbs", "full_sbs", "anaglyph", "depth_debug")) outputFormat else "half_sbs",
    outputQuality = if (outputQuality == "720p") "720p" else "1080p",
  )
}

object Vr3dSettingsStore {
  private const val PREF_NAME = "vr3d_settings"
  private const val KEY_PARALLAX = "parallax"
  private const val KEY_CONVERGENCE = "convergence"
  private const val KEY_DEPTH_CONTRAST = "depth_contrast"
  private const val KEY_SWAP_EYES = "swap_eyes"
  private const val KEY_ENGINE_MODE = "engine_mode"
  private const val KEY_AI_MAX_DIM = "ai_max_dim"
  private const val KEY_OUTPUT_FORMAT = "output_format"
  private const val KEY_OUTPUT_QUALITY = "output_quality"
  private const val KEY_AUTO_NEXT = "auto_next"

  @Synchronized
  fun load(context: Context): Vr3dSettings {
    val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    return Vr3dSettings(
      parallax = prefs.getInt(KEY_PARALLAX, 14),
      convergence = prefs.getInt(KEY_CONVERGENCE, 72),
      depthContrast = prefs.getInt(KEY_DEPTH_CONTRAST, 110),
      swapEyes = prefs.getBoolean(KEY_SWAP_EYES, false),
      engineMode = prefs.getString(KEY_ENGINE_MODE, "auto") ?: "auto",
      aiMaxDim = prefs.getInt(KEY_AI_MAX_DIM, 168),
      outputFormat = prefs.getString(KEY_OUTPUT_FORMAT, "half_sbs") ?: "half_sbs",
      outputQuality = prefs.getString(KEY_OUTPUT_QUALITY, "1080p") ?: "1080p",
      autoNext = prefs.getBoolean(KEY_AUTO_NEXT, true),
    ).normalized()
  }

  @Synchronized
  fun save(context: Context, settings: Vr3dSettings) {
    val clean = settings.normalized()
    context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .edit()
      .putInt(KEY_PARALLAX, clean.parallax)
      .putInt(KEY_CONVERGENCE, clean.convergence)
      .putInt(KEY_DEPTH_CONTRAST, clean.depthContrast)
      .putBoolean(KEY_SWAP_EYES, clean.swapEyes)
      .putString(KEY_ENGINE_MODE, clean.engineMode)
      .putInt(KEY_AI_MAX_DIM, clean.aiMaxDim)
      .putString(KEY_OUTPUT_FORMAT, clean.outputFormat)
      .putString(KEY_OUTPUT_QUALITY, clean.outputQuality)
      .putBoolean(KEY_AUTO_NEXT, clean.autoNext)
      .apply()
  }

  fun toJson(settings: Vr3dSettings): JSONObject = JSONObject().apply {
    put("parallax", settings.parallax)
    put("convergence", settings.convergence)
    put("depthContrast", settings.depthContrast)
    put("swapEyes", settings.swapEyes)
    put("engineMode", settings.engineMode)
    put("aiMaxDim", settings.aiMaxDim)
    put("outputFormat", settings.outputFormat)
    put("outputQuality", settings.outputQuality)
    put("autoNext", settings.autoNext)
  }
}
