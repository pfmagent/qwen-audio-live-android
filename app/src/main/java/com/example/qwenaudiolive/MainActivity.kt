package com.example.qwenaudiolive

import android.graphics.Color as AColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import com.example.qwenaudiolive.core.protocol.Appearance
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.ui.AppRoot
import com.example.qwenaudiolive.ui.theme.QwenTheme
import com.example.qwenaudiolive.ui.theme.edgeToEdgeFor

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val graph = QwenLiveApp.graph
        setContent {
            val config by graph.settings.config.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val dark = when (config.appearance) {
                Appearance.LIGHT -> false
                Appearance.DARK -> true
                Appearance.SYSTEM -> systemDark
            }
            DisposableEffect(dark) {
                enableEdgeToEdge(edgeToEdgeFor(dark), edgeToEdgeFor(dark))
                window.decorView.setBackgroundColor(Theme.P.background.resolve(dark).toArgb())
                onDispose {}
            }
            QwenTheme(dark = dark) {
                AppRoot(graph)
            }
        }
    }
}
