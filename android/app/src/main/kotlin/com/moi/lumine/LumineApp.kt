package com.moi.lumine

import android.app.Application
import android.util.Log
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.network.NetworkMonitor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import mobile.Mobile

class LumineApp : Application() {
    override fun onCreate() {
        super.onCreate()
        configureFdsan()
        quarantineFdsanTags()
        installCrashLogHandler()

        if (KeepAlive.shouldRun(this)) {
            KeepAlive.scheduleAll(this)
        }

        NetworkMonitor.start(this)
    }

    private fun quarantineFdsanTags() {
        runCatching { Mobile.quarantineStaleFdsanTags() }
            .onSuccess { summary ->
                if (summary.isNotEmpty()) Log.w("LumineApp", "fdsan: $summary")
            }
            .onFailure { Log.e("LumineApp", "quarantineStaleFdsanTags failed: ${it.message}") }
    }

    private fun configureFdsan() {
        val flag = File(filesDir, "fdsan_warn").exists()
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (flag || debuggable) {
            Log.w("LumineApp", "fdsan warn-always enabled (flag=$flag debuggable=$debuggable)")
            runCatching { Mobile.setFdsanWarnOnly(true) }
                .onFailure { Log.e("LumineApp", "setFdsanWarnOnly failed: ${it.message}") }
            return
        }

        // The Adreno Vulkan driver on Android 17 calls plain close(2) on a
        // syncobj descriptor that still carries a unique_fd tag, aborting in
        // fdsan during RenderThread frame submission. Warn once instead of
        // aborting in release; the existing quarantine still handles stale
        // tags left on free descriptor numbers.
        runCatching { Mobile.setFdsanWarnOnce() }
            .onSuccess { Log.w("LumineApp", "fdsan warn-once enabled (release safety net)") }
            .onFailure { Log.e("LumineApp", "setFdsanWarnOnce failed: ${it.message}") }
    }

    private fun installCrashLogHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val dir = File(filesDir, "logs").apply { mkdirs() }
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val crashFile = File(dir, "crash_$stamp.txt")
                val recent = VpnRuntimeState.logSnapshot.value.entries.takeLast(150)
                val fdSnap = FdDiag.dump(filesDir, "java_crash", thread.name)
                crashFile.writeText(
                    buildString {
                        appendLine("Crash time: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                        appendLine("Thread: ${thread.name}")
                        appendLine("Phase: ${VpnRuntimeState.status.value.phase}")
                        appendLine("Active: ${VpnRuntimeState.isVpnActive.value}")
                        fdSnap?.let { appendLine("Fd snapshot: ${it.name}") }
                        appendLine()
                        appendLine("Recent log lines: ${recent.size}")
                        recent.forEach { appendLine(it.raw) }
                        appendLine()
                        appendLine("Stack trace:")
                        appendLine(Log.getStackTraceString(throwable))
                    }
                )
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

}
