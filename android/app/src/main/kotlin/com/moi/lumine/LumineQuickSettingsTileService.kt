package com.moi.lumine

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.moi.lumine.repository.ConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class LumineQuickSettingsTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listenJob: Job? = null
    private var lastRenderedState = -1
    private var lastActionAt = 0L

    override fun onTileAdded() {
        super.onTileAdded()
        renderState()
    }

    override fun onStartListening() {
        super.onStartListening()
        renderState()
        listenJob?.cancel()
        listenJob = scope.launch {
            combine(VpnRuntimeState.status, VpnRuntimeState.isVpnActive) { status, active ->
                status.phase to active
            }.collect { renderState() }
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        listenJob?.cancel()
        listenJob = null
    }

    override fun onDestroy() {
        listenJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastActionAt < MIN_ACTION_INTERVAL_MS) {
            return
        }
        lastActionAt = now
        if (ToggleCooldown.acquire() != ToggleCooldown.Result.ALLOWED) {
            return
        }

        val status = VpnRuntimeState.status.value
        val running = VpnRuntimeState.isVpnActive.value
        val busy = status.phase == "starting" ||
            status.phase == "stopping" ||
            status.phase == "authorizing"
        if (busy) {
            return
        }

        val context = applicationContext
        val repository = ConfigRepository.get(context)

        if (running) {
            val stop = Intent(context, LumineVpnService::class.java).apply {
                action = LumineVpnService.ACTION_STOP
            }
            val stopRequested = runCatching {
                ContextCompat.startForegroundService(context, stop)
            }.isSuccess
            if (!stopRequested) {
                openMainActivity()
            }
            renderState()
            return
        }

        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            val authorize = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(LumineVpnService.EXTRA_REQUEST_VPN_PERMISSION, true)
            }
            startActivityAndCollapseCompat(authorize)
            return
        }

        val start = Intent(context, LumineVpnService::class.java).apply {
            putExtra(LumineVpnService.EXTRA_CONFIG_NAME, repository.getSelectedConfigName())
        }
        val started = runCatching {
            ContextCompat.startForegroundService(context, start)
        }
        if (started.isFailure) {
            openMainActivity()
        }
        renderState()
    }

    private fun openMainActivity() {
        startActivityAndCollapseCompat(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    private fun renderState() {
        val tile = qsTile ?: return
        val status = VpnRuntimeState.status.value
        val running = VpnRuntimeState.isVpnActive.value
        val target = when {
            running || status.phase == "starting" -> Tile.STATE_ACTIVE
            status.phase == "authorizing" -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        if (target == lastRenderedState) {
            return
        }
        lastRenderedState = target
        tile.state = target
        tile.label = when (target) {
            Tile.STATE_ACTIVE -> "Lumine 运行中"
            Tile.STATE_UNAVAILABLE -> "Lumine 待授权"
            else -> "Lumine 已停止"
        }
        runCatching { tile.updateTile() }
    }

    companion object {
        private const val MIN_ACTION_INTERVAL_MS = 500L
    }

    @Suppress("DEPRECATION")
    private fun startActivityAndCollapseCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
