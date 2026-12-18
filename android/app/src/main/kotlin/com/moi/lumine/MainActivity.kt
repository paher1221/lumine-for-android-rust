package com.moi.lumine

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.repository.ConfigRepository
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.screens.*
import com.moi.lumine.ui.theme.LumineTheme
import mobile.Mobile

class MainActivity : ComponentActivity() {
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    private val vpnPermissionRequest = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consumeVpnPermissionRequest(intent)
        requestNotificationPermissionIfNeeded()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        setContent {
            LumineTheme {
                val darkTheme = isSystemInDarkTheme()
                SideEffect {
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !darkTheme
                        isAppearanceLightNavigationBars = !darkTheme
                    }
                }
                MainContainer(
                    vpnPermissionRequest = vpnPermissionRequest.intValue
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeVpnPermissionRequest(intent)
    }

    private fun consumeVpnPermissionRequest(intent: Intent?) {
        if (intent?.getBooleanExtra(LumineVpnService.EXTRA_REQUEST_VPN_PERMISSION, false) == true) {
            intent.removeExtra(LumineVpnService.EXTRA_REQUEST_VPN_PERMISSION)
            vpnPermissionRequest.intValue += 1
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("lumine_prefs", MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) return
        prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
    }
}

@Composable
fun MainContainer(vpnPermissionRequest: Int = 0) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val viewModel: ConfigViewModel = viewModel()
    val vpnStatus by viewModel.vpnStatus.collectAsState()
    var toggleLocked by rememberSaveable { mutableStateOf(false) }
    var lastToggleAt by rememberSaveable { mutableLongStateOf(0L) }
    val cooldownUntil by ToggleCooldown.cooldownUntil.collectAsState()
    var cooldownNow by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var pendingStartConfig by remember { mutableStateOf<String?>(viewModel.selectedConfigName.value) }
    val repository = remember { ConfigRepository.get(context) }

    LaunchedEffect(vpnStatus.phase) {
        if (vpnStatus.phase != "authorizing" && vpnStatus.phase != "starting" && vpnStatus.phase != "stopping") {
            kotlinx.coroutines.delay(650)
            toggleLocked = false
        }
    }

    LaunchedEffect(cooldownUntil) {
        cooldownNow = SystemClock.elapsedRealtime()
        if (cooldownUntil <= cooldownNow) return@LaunchedEffect
        while (true) {
            val now = SystemClock.elapsedRealtime()
            cooldownNow = now
            if (now >= cooldownUntil) break
            kotlinx.coroutines.delay(250)
        }
    }
    val cooldownNotice = if (cooldownUntil > cooldownNow) {
        val seconds = (((cooldownUntil - cooldownNow) + 999L) / 1000L).toInt().coerceAtLeast(1)
        "点击频率过高，请 $seconds 秒后再试"
    } else {
        null
    }

    fun clearAutoRestart() {
        repository.setVpnShouldRun(false)
        KeepAlive.cancelAll(context)
        toggleLocked = false
    }

    fun startService(configName: String?): Boolean {
        VpnRuntimeState.setStatus("starting", "正在启动服务")
        val intent = Intent(context, LumineVpnService::class.java).apply {
            if (configName != null) {
                putExtra(LumineVpnService.EXTRA_CONFIG_NAME, configName)
            }
        }
        return runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { e ->
            VpnRuntimeState.setStatus("error", e.message?.let { "启动失败：$it" } ?: "启动服务失败")
            repository.setVpnShouldRun(false)
            KeepAlive.cancelAll(context)
            toggleLocked = false
        }.isSuccess
    }
    
    val vpnRequestLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            VpnRuntimeState.setStatus("starting", "权限已授予，正在启动服务")
            startService(pendingStartConfig)
        } else {
            VpnRuntimeState.setStatus("idle", "VPN 权限未授予")
            clearAutoRestart()
        }
    }

    LaunchedEffect(vpnPermissionRequest) {
        val requestVpnPermission = vpnPermissionRequest > 0
        val shouldRun = repository.shouldVpnBeRunning()
        val shouldAutoRecover = requestVpnPermission ||
            (shouldRun && !LumineVpnService.isServiceRunning)
        if (!shouldAutoRecover) return@LaunchedEffect

        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            VpnRuntimeState.setStatus("authorizing", "需要重新授权 VPN 权限")
            pendingStartConfig = if (shouldRun) null else viewModel.selectedConfigName.value
            vpnRequestLauncher.launch(vpnIntent)
        } else {
            VpnRuntimeState.setStatus("starting", "正在恢复代理")
            startService(if (shouldRun) null else viewModel.selectedConfigName.value)
        }
    }

    fun startVpn() {
        val now = SystemClock.elapsedRealtime()
        if (toggleLocked || now - lastToggleAt < 650L) {
            return
        }
        toggleLocked = true
        lastToggleAt = now
        pendingStartConfig = viewModel.selectedConfigName.value
        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            VpnRuntimeState.setStatus("authorizing", "等待 VPN 权限授权")
            vpnRequestLauncher.launch(vpnIntent)
        } else {
            startService(pendingStartConfig)
        }
    }

    fun stopVpn() {
        val now = SystemClock.elapsedRealtime()
        if (toggleLocked || now - lastToggleAt < 650L) {
            return
        }
        toggleLocked = true
        lastToggleAt = now
        VpnRuntimeState.setStatus("stopping", "正在停止代理")
        val intent = Intent(context, LumineVpnService::class.java).apply {
            action = LumineVpnService.ACTION_STOP
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure {
            VpnRuntimeState.setStatus("error", "停止服务失败")
            clearAutoRestart()
        }
    }

    fun handleToggle() {
        if (ToggleCooldown.acquire() != ToggleCooldown.Result.ALLOWED) {
            return
        }
        if (VpnRuntimeState.isVpnActive.value) {
            stopVpn()
        } else {
            startVpn()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Home.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Screen.Home.route) {
                HomeScreen(
                    navController = navController,
                    viewModel = viewModel,
                    onToggle = { handleToggle() },
                    notice = cooldownNotice
                )
            }
            composable(Screen.Subscriptions.route) { SubscriptionScreen(navController, viewModel) }
            composable(Screen.Rules.route) { RuleListScreen(navController, viewModel) }
            composable(
                Screen.RuleDetail.route,
                arguments = listOf(
                    navArgument("type") { type = NavType.StringType }
                )
            ) { backStackEntry ->
                val type = backStackEntry.arguments?.getString("type") ?: ""
                RuleEditorScreen(navController, viewModel, type)
            }
            composable(Screen.Settings.route) { GlobalSettingsScreen(navController, viewModel) }
            composable(Screen.Logs.route) { LogScreen(navController, viewModel) }
            composable(Screen.Proxies.route) { ProxiesScreen(navController, viewModel) }
            composable(Screen.Routing.route) { RoutingScreen(navController, viewModel) }
            composable(Screen.AppRouting.route) { AppRoutingScreen(navController, viewModel) }
            composable(Screen.Dns.route) { DnsScreen(navController, viewModel) }
            composable(Screen.Evolution.route) { EvolutionScreen(navController, viewModel) }
            composable(Screen.KeepAlive.route) {
                com.moi.lumine.keepalive.KeepAliveGuideScreen(navController)
            }
            composable(Screen.About.route) { AboutScreen(navController) }
        }
    }
}

@Composable
fun TestScreen(onStart: () -> Unit) {
    var version by remember { mutableStateOf("Loading...") }
    val spliceMsg = remember { Mobile.helloSplice() }

    LaunchedEffect(Unit) {
        version = Mobile.getVersion()
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = "Lumine Mobile", style = MaterialTheme.typography.headlineMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = "Version: $version")
        Text(text = "Syscall Test: $spliceMsg")
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = onStart) {
            Text("Start VPN")
        }
    }
}
