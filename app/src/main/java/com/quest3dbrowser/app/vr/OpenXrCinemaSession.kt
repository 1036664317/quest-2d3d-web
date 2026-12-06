package com.quest3dbrowser.app.vr

import com.quest3dbrowser.app.data.SniffedVideo
import java.util.concurrent.atomic.AtomicInteger

object OpenXrCinemaSession {
  @Volatile
  private var playlist: List<SniffedVideo> = emptyList()

  private val currentIndex = AtomicInteger(0)

  fun setSession(videos: List<SniffedVideo>, selected: SniffedVideo) {
    val deduped = (if (videos.isNotEmpty()) videos else listOf(selected)).distinctBy { it.url }
    val finalList = if (deduped.any { it.url == selected.url }) deduped else listOf(selected) + deduped
    playlist = finalList
    val idx = finalList.indexOfFirst { it.url == selected.url }.coerceAtLeast(0)
    currentIndex.set(idx)
  }

  fun currentVideo(): SniffedVideo? {
    val list = playlist
    if (list.isEmpty()) return null
    val idx = currentIndex.get().coerceIn(0, list.lastIndex)
    return list[idx]
  }

  fun step(delta: Int): SniffedVideo? {
    val list = playlist
    if (list.isEmpty()) return null
    val target = currentIndex.get() + delta
    if (target !in list.indices) return null
    currentIndex.set(target)
    return list[target]
  }

  fun currentPositionInfo(): Pair<Int, Int> {
    val list = playlist
    if (list.isEmpty()) return 0 to 0
    return (currentIndex.get().coerceIn(0, list.lastIndex) + 1) to list.size
  }
}
