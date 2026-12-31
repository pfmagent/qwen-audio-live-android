package com.example.qwenaudiolive

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.example.qwenaudiolive.support.CrashLog
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.Platform

class QwenLiveApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // First: an uncaught exception leaves a report for the next launch.
        CrashLog.install(this)
        Platform.init(this)
        Diag.init(this)
        CrashLog.carryIntoLog()
        graph = AppGraph(this)
        Diag.info("app", "app.start", "应用启动 · ${Diag.deviceLine}")
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                Diag.debug("app", "app.foreground", "应用进入前台")
            }

            override fun onStop(owner: LifecycleOwner) {
                Diag.debug("app", "app.background", "应用进入后台")
            }
        })
    }

    companion object {
        /** Created in onCreate, like Alma's application-scoped AppModel. */
        lateinit var graph: AppGraph
            private set
    }
}
