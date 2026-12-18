package com.moi.lumine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.repository.AppRoutingMode
import com.moi.lumine.repository.ConfigRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import mobile.Mobile // This will be available after gomobile bind

class LumineVpnService : VpnService() {

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var coreTunFd: Int? = null
    @Volatile private var configName: String = "config" // Default config name
    private val transitionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumine-lifecycle").apply { isDaemon = false }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + transitionExecutor.asCoroutineDispatcher())
    private val repository by lazy { ConfigRepository.get(applicationContext) }
    private val transitionLock = Any()
    @Volatile private var logPumpJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var isStarting = false
    @Volatile private var isStopping = false
    @Volatile private var coreStarted = false
    @Volatile private var coreOwnsTunFd = false
    @Volatile private var pendingStopRequested = false
    @Volatile private var coreStopIssued = false
    @Volatile private var suppressAutoRestart = false
    @Volatile private var lastWatchdogRecoveryAt = 0L
    private var watchdogRecoveryAttempts = 0 // 仅 watchdog 协程内读写

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        if (repository.recordCrashRestart()) {
            suppressAutoRestart = true
            Log.w("LumineVpn", "Too many rapid restarts, suppressing auto-recovery")
            serviceScope.launch {
                FdDiag.dump(filesDir, "restart", "auto-recovery suppressed")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            startForeground(NOTIFICATION_ID, buildNotification("正在停止代理"))
            repository.resetCrashCounter()
            suppressAutoRestart = false
            clearShouldRun()
            VpnRuntimeState.setStatus("stopping", "正在停止代理")
            stopVpn()
            return START_NOT_STICKY
        }

        val requestedConfig = intent?.getStringExtra(EXTRA_CONFIG_NAME)?.takeIf { it.isNotBlank() }
        val shouldRecover = requestedConfig == null && repository.shouldVpnBeRunning()
        val targetConfig = requestedConfig ?: if (shouldRecover) repository.getLastRunningConfigName() else null

        if (requestedConfig != null) {
            repository.resetCrashCounter()
            suppressAutoRestart = false
        }

        if (shouldRecover && suppressAutoRestart) {
            Log.w("LumineVpn", "Suppressing auto-recovery after repeated crashes")
            startForeground(NOTIFICATION_ID, buildNotification("已停止自动恢复"))
            clearShouldRun()
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("idle", "多次异常退出，已停止自动恢复代理")
            stopSelf()
            return START_NOT_STICKY
        }

        if (shouldRecover && VpnService.prepare(this) != null) {
            Log.i("LumineVpn", "VPN permission lost, requesting re-authorization")
            startForeground(NOTIFICATION_ID, buildNotification("等待 VPN 授权"))
            VpnRuntimeState.setStatus("authorizing", "需要重新授权 VPN 权限")
            requestVpnPermissionFromUi()
            return START_STICKY
        }

        if (targetConfig == null) {
            Log.i("LumineVpn", "Ignoring sticky restart without persisted running state")
            startForeground(NOTIFICATION_ID, buildNotification("待机"))
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (!Mobile.isRunning() && VpnRuntimeState.status.value.phase != "error") {
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("idle", "点此启动服务")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        configName = targetConfig
        repository.setSelectedConfigName(configName)
        repository.setVpnShouldRun(true, configName)
        if (shouldRecover) {
            VpnRuntimeState.setStatus("starting", "正在恢复代理")
            Log.i("LumineVpn", "Recovering VPN after service restart with config: $configName")
        }
        startVpn()
        return START_STICKY
    }

    private fun requestVpnPermissionFromUi() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_REQUEST_VPN_PERMISSION, true)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w("LumineVpn", "无法打开授权页面: ${e.message}")
        }
    }

    private fun startVpn() {
        synchronized(transitionLock) {
            if (isStarting || isStopping || coreStarted || vpnInterface != null || coreTunFd != null) {
                Log.i("LumineVpn", "Ignoring duplicate start request")
                return
            }
            isStarting = true
            pendingStopRequested = false
            coreStopIssued = false
        }

        try {
            VpnRuntimeState.clearLogs()
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("starting", "正在建立 VPN")
            startForeground(NOTIFICATION_ID, buildNotification("正在启动代理"))

            val builder = Builder()
                .setSession("Lumine")
                .setMtu(1500)
                .addAddress("172.19.0.1", 30) // Virtual IP
                .addAddress("fd66:6c75:6d69::1", 64) // Virtual IPv6
                .addDnsServer("172.19.0.2")   // Lumine hijacked DNS
                .addRoute("0.0.0.0", 0)       // Global IPv4 proxy
                .addRoute("::", 0)            // Global IPv6 proxy

            // Keep the app's own sockets out of the VPN to avoid proxy self-loops.
            applyAppRouting(builder)

            val established = builder.establish()
            vpnInterface = established

            if (established != null) {
                val pfd = established
                val fd = pfd.fd
                Log.i("LumineVpn", "Established TUN FD: $fd")
                VpnRuntimeState.setStatus("starting", "VPN 已建立，正在启动核心")

                serviceScope.launch {
                    try {
                        ensureConfigFile(configName)
                        if (consumePendingStopRequest()) {
                            closePendingTunFd()
                            VpnRuntimeState.setActive(false)
                            VpnRuntimeState.setStatus("idle", "点此启动服务")
                            return@launch
                        }

                        Mobile.setWorkingDir(filesDir.absolutePath)
                        synchronized(transitionLock) {
                            if (pendingStopRequested) {
                                closePendingTunFd()
                                VpnRuntimeState.setActive(false)
                                VpnRuntimeState.setStatus("idle", "点此启动服务")
                                return@launch
                            }
                            coreOwnsTunFd = true
                        }
                        val error = Mobile.startLumine(fd.toLong(), configName)
                        closePendingTunFd()
                        if (error.isNotEmpty()) {
                            coreOwnsTunFd = false
                            Log.e("LumineVpn", "Go core failed: $error")
                            updateNotification("启动失败: $error")
                            VpnRuntimeState.setActive(false)
                            VpnRuntimeState.setStatus("error", "启动失败: $error")
                            clearShouldRun()
                            stopVpn()
                        } else {
                            coreStarted = true
                            Log.i("LumineVpn", "Lumine started successfully")
                            FdDiag.dump(filesDir, "start", "original_fd=$fd engine=dup-close")
                            VpnRuntimeState.setActive(true)
                            VpnRuntimeState.setStatus("running", "代理运行中")
                            updateNotification("代理运行中")
                            KeepAlive.scheduleAll(this@LumineVpnService)
                            startLogPump()
                            startWatchdog()
                            if (consumePendingStopRequest()) {
                                stopVpn()
                            }
                        }
                    } catch (e: Exception) {
                        closePendingTunFd()
                        Log.e("LumineVpn", "Failed to initialize Go core", e)
                        VpnRuntimeState.setActive(false)
                        VpnRuntimeState.setStatus("error", "核心初始化失败")
                        clearShouldRun()
                        stopVpn()
                    } finally {
                        isStarting = false
                    }
                }
            } else {
                isStarting = false
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("error", "VPN 建立失败")
                clearShouldRun()
                serviceScope.launch {
                    stopServiceShell()
                }
            }
        } catch (e: Exception) {
            Log.e("LumineVpn", "Failed to start VPN", e)
            isStarting = false
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("error", e.message?.let { "启动失败：$it" } ?: "启动 VPN 失败")
            clearShouldRun()
            serviceScope.launch {
                stopServiceShell()
            }
        }
    }

    private fun stopVpn(idleMessage: String = DEFAULT_IDLE_MESSAGE) {
        val stopShellImmediately = synchronized(transitionLock) {
            if (isStopping) {
                Log.i("LumineVpn", "Ignoring duplicate stop request")
                return@synchronized false
            }
            if (!isStarting && !coreStarted && vpnInterface == null && coreTunFd == null) {
                true
            } else {
                pendingStopRequested = true
                isStopping = true
                false
            }
        }
        if (stopShellImmediately) {
            serviceScope.launch {
                stopWatchdog()
                stopServiceShell(idleMessage)
            }
            return
        }
        serviceScope.launch {
            try {
                stopWatchdog()
                stopLogPump()
                performCoreShutdownIfNeeded()
                FdDiag.dump(filesDir, "stop", "engine stopped")
                pendingStopRequested = false
                VpnRuntimeState.setActive(false)

                val tun = synchronized(transitionLock) {
                    val t = vpnInterface
                    vpnInterface = null
                    t
                }
                runCatching { tun?.close() }

                withContext(Dispatchers.Main) {
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(true)
                        }
                    }
                    stopSelf()
                    if (VpnRuntimeState.status.value.phase != "error") {
                        VpnRuntimeState.setStatus("idle", idleMessage)
                    }
                }
            } finally {
                isStarting = false
                isStopping = false
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i("LumineVpn", "Task removed, keeping VPN service alive")
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        Log.w("LumineVpn", "VPN permission revoked or taken over by another VPN")
        clearShouldRun()
        VpnRuntimeState.setActive(false)
        VpnRuntimeState.setStatus("idle", "VPN 权限已撤销或被其它 VPN 接管")
        stopVpn("VPN 权限已撤销或被其它 VPN 接管")
        super.onRevoke()
    }

    override fun onDestroy() {
        isServiceRunning = false
        stopWatchdog()
        stopLogPump()
        transitionExecutor.execute {
            performCoreShutdownIfNeeded()
        }
        serviceScope.cancel()
        transitionExecutor.shutdown()
        pendingStopRequested = false
        VpnRuntimeState.setActive(false)
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        isStarting = false
        isStopping = false
        if (VpnRuntimeState.status.value.phase != "error") {
            VpnRuntimeState.setStatus("idle", DEFAULT_IDLE_MESSAGE)
        }
        super.onDestroy()
    }

    private fun applyAppRouting(builder: Builder) {
        val mode = repository.getAppRoutingMode()
        val packages = repository.getAppRoutingPackages()
            .filter { it.isNotBlank() && it != packageName }
            .distinct()
        when (mode) {
            AppRoutingMode.WHITELIST -> {
                if (packages.isEmpty()) {
                    throw IllegalStateException("白名单模式未选择任何应用")
                }
                var added = 0
                val rejected = mutableListOf<String>()
                packages.forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onSuccess { added += 1 }
                        .onFailure { rejected += pkg }
                }
                if (added == 0) {
                    Log.e("LumineVpn", "Whitelist app routing has no valid packages: $rejected")
                    throw IllegalStateException("白名单所选应用均不可用（未安装或系统不允许加入白名单）")
                }
                if (rejected.isNotEmpty()) {
                    Log.w("LumineVpn", "Ignoring unavailable whitelist packages: $rejected")
                }
            }
            AppRoutingMode.BYPASS -> {
                val rejected = mutableListOf<String>()
                (packages + packageName).distinct().forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                        .onFailure { rejected += pkg }
                }
                if (rejected.isNotEmpty()) {
                    Log.w("LumineVpn", "Ignoring unavailable bypass packages: $rejected")
                }
            }
            AppRoutingMode.ALL -> builder.addDisallowedApplication(packageName)
        }
    }

    private fun ensureConfigFile(name: String) {
        val target = File(filesDir, "$name.json")
        if (target.exists()) {
            return
        }

        if (name == "config") {
            val tmp = File.createTempFile("$name.json.", ".tmp", filesDir)
            try {
                assets.open("config_default.json").use { input ->
                    tmp.outputStream().use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                }
                Os.rename(tmp.absolutePath, target.absolutePath)
            } finally {
                if (tmp.exists()) {
                    tmp.delete()
                }
            }
            Log.i("LumineVpn", "Created default config at ${target.absolutePath}")
            return
        }

        throw IllegalStateException("Config file not found: $name.json")
    }

    private fun startLogPump() {
        if (logPumpJob?.isActive == true) {
            return
        }
        logPumpJob = serviceScope.launch {
            VpnRuntimeState.isLogCaptureEnabled.collectLatest { enabled ->
                if (!enabled) {
                    return@collectLatest
                }
                // 丢弃开启捕捉前积压在 Go 侧的历史日志。
                runCatching { Mobile.getLogs() }
                while (isActive && VpnRuntimeState.isLogCaptureEnabled.value) {
                    publishPendingLogs()
                    delay(300)
                }
            }
        }
    }

    private fun stopLogPump() {
        logPumpJob?.cancel()
        logPumpJob = null
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) {
            return
        }
        watchdogJob = serviceScope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)

                if (!repository.shouldVpnBeRunning() || isStarting || isStopping || pendingStopRequested) {
                    continue
                }

                val coreRunning = runCatching { Mobile.isRunning() }.getOrDefault(false)
                if (coreRunning) {
                    continue
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastWatchdogRecoveryAt > WATCHDOG_STABLE_RESET_MS) {
                    watchdogRecoveryAttempts = 0
                }
                if (now - lastWatchdogRecoveryAt < WATCHDOG_RECOVERY_COOLDOWN_MS) {
                    continue
                }
                lastWatchdogRecoveryAt = now

                Log.w("LumineVpn", "Watchdog detected core/service desync, restarting VPN")
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("starting", "检测到核心退出，正在恢复")
                recoverVpnFromWatchdog()
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun publishPendingLogs() {
        val newLogs = Mobile.getLogs()
        if (newLogs.isBlank()) {
            return
        }
        val lines = newLogs
            .lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .toList()
        VpnRuntimeState.appendLogs(lines)
    }

    private fun consumePendingStopRequest(): Boolean {
        synchronized(transitionLock) {
            if (!pendingStopRequested) {
                return false
            }
            pendingStopRequested = false
            return true
        }
    }

    private fun closePendingTunFd() {
        val pfd = synchronized(transitionLock) {
            coreTunFd = null
            val pending = vpnInterface
            vpnInterface = null
            pending
        }
        runCatching { pfd?.close() }
    }

    private suspend fun recoverVpnFromWatchdog() {
        val attempts = ++watchdogRecoveryAttempts

        if (repository.recordCrashRestart()) {
            giveUpWatchdogRecovery("多次快速恢复，已停止自动恢复代理")
            return
        }
        if (attempts > WATCHDOG_MAX_RECOVERY_ATTEMPTS) {
            giveUpWatchdogRecovery("自动恢复次数达到上限，已停止恢复")
            return
        }

        val claimed = synchronized(transitionLock) {
            if (isStarting || isStopping || pendingStopRequested) {
                false
            } else {
                isStopping = true
                true
            }
        }
        if (!claimed) {
            return
        }

        try {
            stopLogPump()
            performCoreShutdownIfNeeded()

            val tun = synchronized(transitionLock) {
                val t = vpnInterface
                vpnInterface = null
                t
            }
            runCatching { tun?.close() }

            closePendingTunFd()
            coreStarted = false
            coreOwnsTunFd = false
            pendingStopRequested = false
        } finally {
            isStarting = false
            isStopping = false
        }

        if (!repository.shouldVpnBeRunning()) {
            stopServiceShell()
            return
        }

        val backoffMs = minOf(
            WATCHDOG_BACKOFF_BASE_MS shl (attempts - 1),
            WATCHDOG_BACKOFF_MAX_MS
        )
        delay(backoffMs)

        if (!repository.shouldVpnBeRunning()) {
            stopServiceShell()
            return
        }
        startVpn()
    }

    private suspend fun giveUpWatchdogRecovery(reason: String) {
        Log.w("LumineVpn", "Watchdog recovery giving up: $reason")
        suppressAutoRestart = true
        clearShouldRun()
        VpnRuntimeState.setActive(false)
        VpnRuntimeState.setStatus("error", reason)
        stopServiceShell()
    }

    private fun performCoreShutdownIfNeeded() {
        val shouldStopCore = synchronized(transitionLock) {
            if (coreStopIssued) {
                return@synchronized false
            }
            coreStopIssued = true
            coreOwnsTunFd || coreStarted
        }

        if (shouldStopCore) {
            runCatching { Mobile.stopLumine() }
        } else {
            closePendingTunFd()
        }

        if (VpnRuntimeState.isLogCaptureEnabled.value) {
            publishPendingLogs()
        }
        coreStarted = false
        coreOwnsTunFd = false
        coreTunFd = null
    }

    private suspend fun stopServiceShell(idleMessage: String = DEFAULT_IDLE_MESSAGE) {
        VpnRuntimeState.setActive(false)
        withContext(Dispatchers.Main) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
            stopSelf()
            if (VpnRuntimeState.status.value.phase != "error") {
                VpnRuntimeState.setStatus("idle", idleMessage)
            }
        }
    }

    private fun clearShouldRun() {
        repository.setVpnShouldRun(false)
        KeepAlive.cancelAll(this)
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(contentText: String): Notification {
        createNotificationChannel()

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_OPEN_REQUEST_CODE,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, LumineVpnService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, NOTIFICATION_STOP_REQUEST_CODE, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, NOTIFICATION_STOP_REQUEST_CODE, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        return builder
            .setContentTitle("Lumine")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "断开连接",
                stopPendingIntent
            )
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Lumine VPN",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_STOP = "STOP"
        const val EXTRA_CONFIG_NAME = "CONFIG_NAME"
        const val EXTRA_REQUEST_VPN_PERMISSION = "REQUEST_VPN_PERMISSION"
        private const val NOTIFICATION_CHANNEL_ID = "lumine_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_OPEN_REQUEST_CODE = 1002
        private const val NOTIFICATION_STOP_REQUEST_CODE = 1003
        private const val DEFAULT_IDLE_MESSAGE = "点此启动服务"
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val WATCHDOG_RECOVERY_COOLDOWN_MS = 15_000L
        private const val WATCHDOG_BACKOFF_BASE_MS = 5_000L
        private const val WATCHDOG_BACKOFF_MAX_MS = 5 * 60_000L
        private const val WATCHDOG_MAX_RECOVERY_ATTEMPTS = 6
        private const val WATCHDOG_STABLE_RESET_MS = 5 * 60_000L

        @Volatile
        var isServiceRunning = false
    }
}
