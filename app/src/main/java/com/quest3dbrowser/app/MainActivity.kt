package com.quest3dbrowser.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.quest3dbrowser.app.engine.Vr3dHttpServer
import com.quest3dbrowser.app.ui.BrowserScreen
import com.quest3dbrowser.app.ui.theme.Quest3DBrowserTheme

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Vr3dHttpServer.ensureStarted(applicationContext)
    enableEdgeToEdge()

    val launchUrl = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.dataString
    setContent {
      Quest3DBrowserTheme {
        BrowserScreen(initialUrl = launchUrl)
      }
    }
  }
}
