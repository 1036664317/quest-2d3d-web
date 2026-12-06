package com.quest3dbrowser.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ThreeDRotation
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quest3dbrowser.app.data.SniffedVideo
import java.net.URI
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoSnifferSheet(
  videos: List<SniffedVideo>,
  isWebConnected: Boolean,
  onPlayInAppOpenXr: (video: SniffedVideo) -> Unit,
  onPlayBrowser3d: (video: SniffedVideo, forceNewTab: Boolean) -> Unit,
  onPlayAllOpenXr: () -> Unit,
  onRescan: () -> Unit,
  onClearList: () -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = Color(0xFF141923),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .navigationBarsPadding()
        .padding(horizontal = 16.dp)
        .padding(bottom = 20.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "嗅探到的网页视频 (${videos.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = Color.White,
          )
          Text(
            text = "推荐点「App内3D」，无需跳出即可在本 App 内启动 OpenXR 真 3D 影院",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF9FB0C7),
          )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
          IconButton(onClick = onRescan) {
            Icon(Icons.Default.Refresh, contentDescription = "重新扫描网页视频", tint = MaterialTheme.colorScheme.primary)
          }
          if (videos.isNotEmpty()) {
            Surface(
              color = Color(0xFF263042),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.clickable(onClick = onClearList),
            ) {
              Text(
                text = "清空",
                color = Color(0xFFD0DCEB),
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
              )
            }
          }
        }
      }

      if (videos.size > 1) {
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
          onClick = onPlayAllOpenXr,
          modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
          shape = RoundedCornerShape(10.dp),
        ) {
          Icon(Icons.Default.PlaylistPlay, contentDescription = null)
          Spacer(Modifier.width(6.dp))
          Text("全部加入 App 内 3D 影院连播 (${videos.size} 个)", fontWeight = FontWeight.SemiBold)
        }
      }

      Spacer(Modifier.height(12.dp))

      if (videos.isEmpty()) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp),
          contentAlignment = Alignment.Center,
        ) {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
              imageVector = Icons.Default.ThreeDRotation,
              contentDescription = null,
              tint = Color(0xFF566882),
              modifier = Modifier.size(44.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
              text = "暂未嗅探到视频流",
              color = Color.White,
              fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
              text = "请先在网页中点击播放视频，播放器加载视频流后会自动出现在这里",
              color = Color(0xFF8FA2BC),
              fontSize = 12.sp,
            )
          }
        }
      } else {
        LazyColumn(
          modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          items(videos, key = { it.url }) { video ->
            SniffedVideoRow(
              video = video,
              isWebConnected = isWebConnected,
              onPlayInApp = { onPlayInAppOpenXr(video) },
              onPlayBrowser = { onPlayBrowser3d(video, false) },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SniffedVideoRow(
  video: SniffedVideo,
  isWebConnected: Boolean,
  onPlayInApp: () -> Unit,
  onPlayBrowser: () -> Unit,
) {
  val host = try {
    URI(video.url).host ?: ""
  } catch (_: Exception) {
    ""
  }

  Surface(
    color = Color(0xFF1B2230),
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Surface(
            color = if (video.formatLabel == "HLS") Color(0xFF0070F3) else Color(0xFF0F766E),
            shape = RoundedCornerShape(4.dp),
          ) {
            Text(
              text = video.formatLabel,
              color = Color.White,
              fontSize = 10.sp,
              fontWeight = FontWeight.Bold,
              modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
          }
          if (video.resolutionLabel.isNotEmpty()) {
            Surface(color = Color(0xFF283448), shape = RoundedCornerShape(4.dp)) {
              Text(
                text = video.resolutionLabel,
                color = Color(0xFF9CE8FF),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
          }
          if (video.durationSec > 1.0) {
            Text(
              text = formatSeconds(video.durationSec),
              color = Color(0xFF9FB0C7),
              fontSize = 11.sp,
            )
          }
        }
        Text(
          text = video.title,
          color = Color.White,
          fontSize = 13.sp,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "$host · ${video.url}",
          color = Color(0xFF8FA2BC),
          fontSize = 11.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Surface(
          color = if (isWebConnected) Color(0xFF00A86B) else Color(0xFF283448),
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier
            .heightIn(min = 40.dp)
            .clickable(onClick = onPlayBrowser),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Icon(
              imageVector = Icons.Default.OpenInBrowser,
              contentDescription = "Quest 浏览器 3D",
              tint = Color.White,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = if (isWebConnected) "推到网页" else "浏览器",
              color = Color.White,
              fontSize = 11.sp,
              fontWeight = FontWeight.Medium,
            )
          }
        }

        Button(
          onClick = onPlayInApp,
          colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0088CC)),
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.heightIn(min = 40.dp),
        ) {
          Text(
            text = "App内3D",
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
          )
        }
      }
    }
  }
}

private fun formatSeconds(sec: Double): String {
  val total = sec.roundToInt().coerceAtLeast(0)
  val h = total / 3600
  val m = (total % 3600) / 60
  val s = total % 60
  return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}
