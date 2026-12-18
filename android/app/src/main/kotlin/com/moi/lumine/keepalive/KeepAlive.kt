package com.moi.lumine.keepalive

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.moi.lumine.LumineVpnService
import com.moi.lumine.repository.ConfigRepository

object KeepAlive {

    private fun repository(context: Context): ConfigRepository {
        return ConfigRepository.get(context.applicationContext)
    }

    fun shouldRun(context: Context): Boolean =
        repository(context).shouldVpnBeRunning()

    fun tryRestart(context: Context): Boolean {
        if (!shouldRun(context)) return false
        if (LumineVpnService.isServiceRunning) return true
        try {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context.applicationContext, LumineVpnService::class.java)
            )
            Log.d("KeepAlive", "已拉起 Lumine 代理服务")
            return true
        } catch (e: Exception) {
            Log.w("KeepAlive", "拉起服务失败: ${e.message}")
            return false
        }
    }

    fun recover(context: Context): Boolean {
        if (!shouldRun(context)) return false
        if (LumineVpnService.isServiceRunning) {
            ServiceRestartReceiver.resetRetries()
            return true
        }
        val accepted = tryRestart(context)
        if (accepted) {
            ServiceRestartReceiver.resetRetries()
        } else {
            ServiceRestartReceiver.scheduleRetry(context)
        }
        return accepted
    }

    fun scheduleAll(context: Context) {
        KeepAliveJobService.schedule(context)
    }

    fun cancelAll(context: Context) {
        ServiceRestartReceiver.cancelAlarm(context)
        KeepAliveJobService.cancel(context)
    }
}
