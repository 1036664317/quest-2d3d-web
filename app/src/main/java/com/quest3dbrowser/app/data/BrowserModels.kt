package com.quest3dbrowser.app.data

data class SniffedVideo(
  val id: String,
  val url: String,
  val title: String,
  val pageUrl: String,
  val headers: Map<String, String> = emptyMap(),
  val mimeType: String = "",
  val formatLabel: String = "MP4",
  val width: Int = 0,
  val height: Int = 0,
  val durationSec: Double = 0.0,
  val detectedAtMs: Long = System.currentTimeMillis(),
  val source: String = "network",
) {
  val stableKey: String
    get() = url

  val resolutionLabel: String
    get() = if (width > 0 && height > 0) "${width}×${height}" else ""
}

data class BookmarkItem(
  val url: String,
  val title: String,
  val addedAtMs: Long = System.currentTimeMillis(),
)

data class HistoryItem(
  val url: String,
  val title: String,
  val visitedAtMs: Long = System.currentTimeMillis(),
)
