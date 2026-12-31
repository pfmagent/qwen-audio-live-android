@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.qwenaudiolive.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.ui.diag.LogScreen
import com.example.qwenaudiolive.ui.live.ConfigSheet
import com.example.qwenaudiolive.ui.live.LabSheet
import com.example.qwenaudiolive.ui.live.LiveScreen
import com.example.qwenaudiolive.ui.settings.SettingsScreen
import com.example.qwenaudiolive.ui.usage.UsageScreen
import com.example.qwenaudiolive.ui.voices.CloneSheet
import com.example.qwenaudiolive.ui.voices.VoicesScreen
import com.example.qwenaudiolive.ui.theme.T

private enum class Tab(val label: String, val icon: ImageVector) {
    LIVE("对话", Icons.Rounded.GraphicEq),
    USAGE("用量", Icons.Rounded.BarChart),
    VOICES("音色", Icons.Rounded.RecordVoiceOver),
    SETTINGS("设置", Icons.Rounded.Settings),
}

@Composable
fun AppRoot(graph: AppGraph) {
    val live by graph.live.state.collectAsState()
    val usage by graph.usage.records.collectAsState()
    val config by graph.settings.config.collectAsState()
    var tab by remember { mutableStateOf(Tab.LIVE) }
    var configOpen by remember { mutableStateOf(false) }
    var labOpen by remember { mutableStateOf(false) }
    var cloneOpen by remember { mutableStateOf(false) }
    var logOpen by remember { mutableStateOf(false) }
    var logTrace by remember { mutableStateOf<String?>(null) }

    fun openLogs(trace: String?) {
        logTrace = trace
        logOpen = true
    }

    BackHandler(enabled = logOpen) {
        logOpen = false
        logTrace = null
    }

    if (logOpen) {
        LogScreen(graph, initialTrace = logTrace, onClose = { logOpen = false; logTrace = null })
        return
    }

    Box(Modifier.fillMaxSize().background(Theme.Surface.background)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) {
                when (tab) {
                    Tab.LIVE -> LiveScreen(
                        graph = graph, state = live,
                        onOpenConfig = { configOpen = true },
                        onOpenLab = { labOpen = true },
                        onOpenLogs = { trace -> openLogs(trace) },
                    )
                    Tab.USAGE -> UsageScreen(graph, live, onOpenLive = { tab = Tab.LIVE })
                    Tab.VOICES -> VoicesScreen(graph, live, onCloneNew = { cloneOpen = true })
                    Tab.SETTINGS -> SettingsScreen(graph, live, onOpenConfig = { configOpen = true }, onOpenLogs = { openLogs(null) })
                }
            }
            // When the soft keyboard is open, hide the bottom tabs so the chat input sits right
            // above the IME instead of being pushed off screen.
            val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            if (!imeVisible) BottomNav(tab, liveActive = live.active, usageCount = usage.size, onPick = { tab = it })
        }
    }

    if (configOpen) {
        ConfigSheet(graph, live, onDismiss = { configOpen = false })
    }
    if (labOpen) {
        LabSheet(graph, live, onDismiss = { labOpen = false }, onOpenLogs = { trace -> openLogs(trace) })
    }
    if (cloneOpen) {
        CloneSheet(graph, onDismiss = { cloneOpen = false })
    }
}

@Composable
private fun BottomNav(tab: Tab, liveActive: Boolean, usageCount: Int, onPick: (Tab) -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    Column(Modifier.fillMaxWidth().background(Theme.P.card.resolve(dark))) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Theme.P.line2.resolve(dark)))
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().height(60.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (t in Tab.entries) {
                val on = t == tab
                val tint = if (on) Theme.P.primary.resolve(dark) else Theme.P.mutedForeground.resolve(dark)
                Column(
                    Modifier.weight(1f).fillMaxHeight()
                        .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onPick(t) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box {
                        Icon(t.icon, contentDescription = t.label, tint = tint, modifier = Modifier.size(23.dp))
                        if (t == Tab.LIVE && liveActive) {
                            Box(Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-2).dp).size(8.dp).clip(CircleShape).background(Color(0xFF3F8F72)))
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    T(t.label, IosFont.caption2.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), tint, maxLines = 1)
                }
            }
        }
    }
}
