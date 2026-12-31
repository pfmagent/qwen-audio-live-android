package com.example.qwenaudiolive

import android.content.Context
import com.example.qwenaudiolive.core.session.LiveController
import com.example.qwenaudiolive.data.SettingsStore
import com.example.qwenaudiolive.data.UsageRepository
import com.example.qwenaudiolive.data.VoiceCloneApi
import com.example.qwenaudiolive.data.VoiceRepository
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.LogLevel
import com.example.qwenaudiolive.support.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/** Manual object graph, in the spirit of Alma's application-scoped AppModel. */
class AppGraph(context: Context) {
    val appContext: Context = context.applicationContext
    /** App-scoped work (voice polling/delete) that must survive tab switches and sheet dismissal. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settings = SettingsStore(appContext)
    val usage = UsageRepository(File(appContext.filesDir, "usage"))
    val voices = VoiceRepository(appContext.filesDir)
    val voiceApi = VoiceCloneApi()
    val live = LiveController(settings, usage)

    init {
        Diag.info("app", "graph.ready", "应用对象图初始化完成", data = com.example.qwenaudiolive.support.JsonValue.of(
            "data_dir" to appContext.filesDir.absolutePath,
            "min_level" to Diag.minLevel.key,
            "recovered_draft" to (usage.recoveredDraft != null),
        ))
    }
}
