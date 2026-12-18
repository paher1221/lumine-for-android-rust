package com.moi.lumine.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.navigation.NavController
import com.moi.lumine.repository.AppRoutingMode
import com.moi.lumine.repository.ConfigRepository
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.RadioOptionRow
import com.moi.lumine.ui.components.SectionHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class RoutingAppInfo(val label: String, val packageName: String)

private object AppIconCache {
    private val cache = object : LruCache<String, ImageBitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }

    fun get(packageName: String): ImageBitmap? = cache.get(packageName)
    fun put(packageName: String, icon: ImageBitmap) {
        cache.put(packageName, icon)
    }
}

private fun loadAppIcon(context: Context, packageName: String): ImageBitmap? {
    AppIconCache.get(packageName)?.let { return it }
    return runCatching {
        val pm = context.packageManager
        val drawable = pm.getApplicationIcon(packageName)
        val px = (36f * context.resources.displayMetrics.density).toInt().coerceAtLeast(32)
        drawable.toBitmap(px, px, Bitmap.Config.ARGB_8888).asImageBitmap().also {
            AppIconCache.put(packageName, it)
        }
    }.getOrNull()
}

/**
 * Loads every installed application visible to Lumine. On Android 11+ the
 * manifest's QUERY_ALL_PACKAGES permission is what makes the full list
 * available (some ROMs additionally require an "应用列表" permission in
 * system settings).
 */
private fun loadInstalledApps(context: Context): List<RoutingAppInfo>? {
    val pm = context.packageManager
    val selfPackage = context.packageName
    return runCatching {
        @Suppress("DEPRECATION")
        val installed = pm.getInstalledApplications(0)
        installed.asSequence()
            .filter { it.packageName != selfPackage }
            .map { info ->
                val label = runCatching { info.loadLabel(pm).toString() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: info.packageName
                RoutingAppInfo(label = label, packageName = info.packageName)
            }
            .distinctBy { it.packageName }
            .sortedWith(
                compareBy<RoutingAppInfo, String>(String.CASE_INSENSITIVE_ORDER) { it.label }
                    .thenBy { it.packageName }
            )
            .toList()
    }.getOrElse {
        Log.w("LumineAppRouting", "Failed to load installed applications", it)
        null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoutingScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val repository = remember { ConfigRepository.get(context) }
    val scope = rememberCoroutineScope()

    var mode by remember { mutableStateOf(repository.getAppRoutingMode()) }
    var checked by remember { mutableStateOf(repository.getAppRoutingPackages()) }
    var manualPackages by remember { mutableStateOf(repository.getAppRoutingManualPackages()) }
    var query by remember { mutableStateOf("") }
    var manualInput by remember { mutableStateOf("") }
    var appList by remember { mutableStateOf<List<RoutingAppInfo>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var appsLoaded by remember { mutableStateOf(false) }
    var loadInFlight by remember { mutableStateOf(false) }
    var reloadPending by remember { mutableStateOf(false) }
    var cleanupNotice by remember { mutableStateOf<String?>(null) }

    suspend fun reloadApps() {
        if (loadInFlight) {
            reloadPending = true
            return
        }
        loadInFlight = true
        isLoading = true
        try {
            val apps = withContext(Dispatchers.IO) { loadInstalledApps(context) }
            if (apps != null) {
                appList = apps
                if (apps.isEmpty()) {
                    // 拿不到任何已安装应用时无法判断包是否已卸载，避免误删已选配置。
                    appsLoaded = false
                    cleanupNotice = null
                } else {
                    appsLoaded = true
                    val installed = apps.mapTo(HashSet(apps.size)) { it.packageName }
                    val currentChecked = repository.getAppRoutingPackages()
                    val currentManual = repository.getAppRoutingManualPackages()
                    val nextManual = currentManual.filterTo(LinkedHashSet()) {
                        it !in installed && it in currentChecked
                    }
                    val nextChecked = currentChecked.filterTo(LinkedHashSet()) {
                        it in installed || it in nextManual
                    }
                    if (nextChecked != currentChecked || nextManual != currentManual) {
                        repository.setAppRoutingSelection(nextChecked, nextManual)
                    }
                    checked = nextChecked
                    manualPackages = nextManual
                    cleanupNotice = (currentChecked.size - nextChecked.size)
                        .takeIf { it > 0 }
                        ?.let { "已自动移除 $it 个已卸载应用" }
                }
            }
        } finally {
            loadInFlight = false
            isLoading = false
        }
        if (reloadPending) {
            reloadPending = false
            scope.launch { reloadApps() }
        }
    }

    LaunchedEffect(Unit) { reloadApps() }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_PACKAGE_REMOVED &&
                    intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                ) {
                    return
                }
                if (isLoading || loadInFlight) {
                    reloadPending = true
                } else {
                    scope.launch { reloadApps() }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    fun refreshApps() {
        if (isLoading || loadInFlight) return
        scope.launch { reloadApps() }
    }

    val keyword = query.trim()
    val filtered = remember(appList, keyword) {
        if (keyword.isEmpty()) {
            appList
        } else {
            appList.filter {
                it.label.contains(keyword, ignoreCase = true) ||
                    it.packageName.contains(keyword, ignoreCase = true)
            }
        }
    }
    val installedPackages = remember(appList) {
        appList.mapTo(HashSet(appList.size)) { it.packageName }
    }
    val manualCandidates = when {
        appsLoaded -> manualPackages
        isLoading -> emptySet()
        else -> checked
    }
    val manualApps = remember(checked, manualCandidates, installedPackages, keyword) {
        manualCandidates.asSequence()
            .filter { pkg -> pkg in checked && pkg !in installedPackages }
            .filter { keyword.isEmpty() || it.contains(keyword, ignoreCase = true) }
            .map { RoutingAppInfo(label = it, packageName = it) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.packageName })
            .toList()
    }
    val modeLabel = when (mode) {
        AppRoutingMode.WHITELIST -> "白名单：仅所选应用走代理"
        AppRoutingMode.BYPASS -> "绕过名单：所选应用直连"
        AppRoutingMode.ALL -> "代理全部应用"
    }

    fun applyMode(nextMode: AppRoutingMode) {
        if (nextMode == mode) return
        repository.setAppRoutingMode(nextMode)
        mode = nextMode
        cleanupNotice = null
    }

    fun updateSelection(nextChecked: Set<String>, nextManual: Set<String>) {
        repository.setAppRoutingSelection(nextChecked, nextManual)
        checked = nextChecked
        manualPackages = nextManual
        cleanupNotice = null
    }

    fun addManualPackages() {
        val additions = manualInput.split(Regex("[\\s,;，；]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()
        if (additions.isEmpty()) {
            return
        }
        val nextManual = manualPackages + (additions - installedPackages)
        updateSelection(checked + additions, nextManual)
        manualInput = ""
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("分应用路由") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { refreshApps() }, enabled = !isLoading) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新应用列表")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            SectionHeader(
                text = "路由方式",
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
            )
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    RadioOptionRow(
                        label = "代理全部应用",
                        description = "所有应用流量经 Lumine 隧道转发",
                        selected = mode == AppRoutingMode.ALL,
                        onClick = { applyMode(AppRoutingMode.ALL) }
                    )
                    RadioOptionRow(
                        label = "白名单模式",
                        description = "仅列表中选中的应用走代理，其余应用直连",
                        selected = mode == AppRoutingMode.WHITELIST,
                        onClick = { applyMode(AppRoutingMode.WHITELIST) }
                    )
                    RadioOptionRow(
                        label = "绕过模式",
                        description = "列表中选中的应用直连，其余应用走代理",
                        selected = mode == AppRoutingMode.BYPASS,
                        onClick = { applyMode(AppRoutingMode.BYPASS) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "分应用路由在 VPN 建立连接时生效，修改后请重启 VPN 连接。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (mode != AppRoutingMode.ALL) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "当前：$modeLabel · 已选 ${checked.size} 个应用",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                cleanupNotice?.let { notice ->
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("搜索应用") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        TextButton(
                            onClick = {
                                val additions = filtered.mapTo(HashSet()) { it.packageName }
                                updateSelection(checked + additions, manualPackages - additions)
                            }
                        ) {
                            Text("全选")
                        }
                        TextButton(
                            onClick = {
                                val removed = filtered.mapTo(HashSet()) { it.packageName }
                                updateSelection(checked - removed, manualPackages - removed)
                            }
                        ) {
                            Text("取消选择")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("手动添加包名") },
                        placeholder = { Text("com.example.app，支持空格/逗号批量") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = { addManualPackages() },
                        enabled = manualInput.isNotBlank()
                    ) {
                        Text("添加")
                    }
                }

                if (!isLoading && appList.isNotEmpty()) {
                    Text(
                        text = "列表中缺少应用？请确认系统已允许 Lumine 获取应用列表，再点右上角刷新。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (mode == AppRoutingMode.WHITELIST && checked.isEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "白名单模式至少选择 1 个应用，否则无法启动 VPN。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (!isLoading && appList.isEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "未获取到应用列表：请为 Lumine 开启系统的「获取应用列表」/「读取已安装应用」权限后点击右上角刷新，或在下方手动输入包名。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                if (isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (manualApps.isNotEmpty()) {
                            item(key = "manual_header") {
                                Text(
                                    text = if (appsLoaded) {
                                        "手动添加（当前未安装）"
                                    } else {
                                        "已选应用（应用列表不可用）"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            items(items = manualApps, key = { "manual:" + it.packageName }) { app ->
                                RoutingAppRow(
                                    app = app,
                                    selected = app.packageName in checked,
                                    onClick = {
                                        updateSelection(
                                            checked - app.packageName,
                                            manualPackages - app.packageName
                                        )
                                    }
                                )
                            }
                        }
                        items(items = filtered, key = { it.packageName }) { app ->
                            RoutingAppRow(
                                app = app,
                                selected = app.packageName in checked,
                                onClick = {
                                    val pkg = app.packageName
                                    val nextChecked = if (pkg in checked) {
                                        checked - pkg
                                    } else {
                                        checked + pkg
                                    }
                                    updateSelection(nextChecked, manualPackages - pkg)
                                }
                            )
                        }
                        if (appList.isNotEmpty() && filtered.isEmpty()) {
                            item(key = "no_match") {
                                Text(
                                    text = "没有匹配的应用",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoutingAppRow(app: RoutingAppInfo, selected: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(
        initialValue = AppIconCache.get(app.packageName),
        key1 = app.packageName
    ) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                loadAppIcon(context.applicationContext, app.packageName)
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(36.dp),
            contentAlignment = Alignment.Center
        ) {
            val currentIcon = icon
            if (currentIcon != null) {
                Image(
                    bitmap = currentIcon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(32.dp)
                        .padding(0.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = app.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Checkbox(checked = selected, onCheckedChange = null)
    }
}
